package com.kaoyan.studio.security;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.security.access.prepost.PreAuthorize;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 防止 RBAC 字典与代码脱节的自动契约：
 * - 所有 @PreAuthorize 中出现的权限码必须在字典常量中（无幽灵码）；
 * - 字典中每个权限码都必须在后端类文件中被真实引用（无死码）；
 * - 初始化种子 02-seed.sql 权限项与字典常量完全一致，且不包含已废弃权限码。
 */
class PermissionCatalogContractTest {
    private static final Pattern QUOTED_PERM = Pattern.compile("'([a-z]+:[a-z]+)'");

    @Test
    void preAuthorizeCodesAreSubsetOfCatalog() throws Exception {
        Set<String> preAuthCodes = new HashSet<>();
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        for (Resource r : resolver.getResources("classpath*:com/kaoyan/studio/modules/**/*.class")) {
            Class<?> cls = classFromResource(r);
            if (cls == null) continue;
            Set<PreAuthorize> annotations = new HashSet<>();
            if (cls.isAnnotationPresent(PreAuthorize.class)) annotations.add(cls.getAnnotation(PreAuthorize.class));
            for (Method m : cls.getDeclaredMethods()) {
                if (m.isAnnotationPresent(PreAuthorize.class)) annotations.add(m.getAnnotation(PreAuthorize.class));
            }
            for (PreAuthorize pa : annotations) {
                Matcher matcher = QUOTED_PERM.matcher(pa.value());
                while (matcher.find()) preAuthCodes.add(matcher.group(1));
            }
        }
        assertFalse(preAuthCodes.isEmpty(), "应扫描到控制器 @PreAuthorize 权限码");
        Set<String> ghost = new HashSet<>(preAuthCodes);
        ghost.removeAll(PermissionCatalog.ALL_CODES);
        assertTrue(ghost.isEmpty(), "存在权限字典之外的幽灵权限码：" + ghost);
    }

    @Test
    void everyCatalogCodeIsUsedInBackendClassesAndSeedSqlMatchesExactly() throws Exception {
        Path classesDir = Path.of(PermissionCatalog.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Set<String> classFilesText = new HashSet<>();
        StringBuilder allBinaryStrings = new StringBuilder();
        try (var walk = Files.walk(classesDir)) {
            for (Path p : walk.filter(p -> p.toString().endsWith(".class")).toList()) {
                byte[] bytes = Files.readAllBytes(p);
                allBinaryStrings.append(new String(bytes, StandardCharsets.ISO_8859_1)).append('\n');
            }
        }
        for (String code : PermissionCatalog.ALL_CODES) {
            assertTrue(allBinaryStrings.indexOf(code) >= 0, "字典权限码在后端字节码中零引用（疑似死码）：" + code);
        }
        for (String dead : Set.of("ai:admin", "report:self")) {
            assertFalse(PermissionCatalog.ALL_CODES.contains(dead), "废弃权限码不得留在字典常量中：" + dead);
        }

        Path seed = Path.of("src", "main", "resources", "db", "init", "02-seed.sql");
        String seedText = Files.readString(seed, StandardCharsets.UTF_8);
        assertFalse(seedText.contains("'ai:admin'"), "02-seed.sql 仍包含 ai:admin");
        assertFalse(seedText.contains("'report:self'"), "02-seed.sql 仍包含 report:self");
        Set<String> seedPermSection = new HashSet<>();
        String section = seedText.substring(seedText.indexOf("-- 2. 权限字典"), seedText.indexOf("-- 3. 角色-权限矩阵"));
        Matcher m = QUOTED_PERM.matcher(section);
        while (m.find()) seedPermSection.add(m.group(1));
        assertEquals(PermissionCatalog.ALL_CODES, seedPermSection, "02-seed.sql 权限字典必须与 PermissionCatalog 完全一致");
    }

    private Class<?> classFromResource(Resource r) {
        try (InputStream in = r.getInputStream()) {
            String uri = r.getURI().toString();
            int idx = uri.indexOf("com/kaoyan/studio/");
            if (idx < 0) return null;
            String name = uri.substring(idx).replace('/', '.');
            name = name.substring(0, name.length() - ".class".length());
            if (name.contains("$")) return null;
            return Class.forName(name, false, getClass().getClassLoader());
        } catch (Exception ignored) {
            return null;
        }
    }
}
