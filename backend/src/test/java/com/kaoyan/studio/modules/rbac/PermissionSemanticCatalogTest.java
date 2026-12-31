package com.kaoyan.studio.modules.rbac;

import com.kaoyan.studio.security.PermissionCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 权限语义层契约（V66 起）：
 * - 权限字典的 label / descr / detail 在 Flyway 迁移与空库种子 02-seed.sql 中必须完全一致；
 * - 11 个权限码的语义分组固定为 5 组，防止分组漂移；
 * - 空库 schema 基线必须包含 label/detail 两列；
 * - 登录可读的权限字典接口必须是 isAuthenticated()，不得误收紧为管理权限。
 */
class PermissionSemanticCatalogTest {

    private static final Path RES = Path.of("src", "main", "resources", "db");
    /** 一行权限元组：('code', 'grp', 'label', 'descr', 'detail')，允许跨行与 \\n 转义。 */
    private static final Pattern TUPLE = Pattern.compile(
            "\\('([a-z]+:[a-z]+)',\\s*'([^']*)',\\s*'([^']*)',\\s*'([^']*)',\\s*'((?:[^']|\\\\')*)'\\s*\\)");

    private static final Map<String, String> EXPECTED_GRP = Map.ofEntries(
            Map.entry("system:admin", "平台治理"),
            Map.entry("role:manage", "平台治理"),
            Map.entry("user:manage", "平台治理"),
            Map.entry("audit:read", "监督与运维"),
            Map.entry("report:any", "监督与运维"),
            Map.entry("ops:system", "监督与运维"),
            Map.entry("content:read", "公共内容"),
            Map.entry("content:write", "公共内容"),
            Map.entry("study:self", "个人学习"),
            Map.entry("library:own", "个人学习"),
            Map.entry("ai:use", "智能能力"),
            Map.entry("kb:read", "智能能力"),
            Map.entry("kb:write", "智能能力"),
            Map.entry("kb:sync", "智能能力"),
            Map.entry("ai:memory", "智能能力"));

    private record PermRow(String grp, String label, String descr, String detail) {}

    @Test
    void migrationAndSeedCarryIdenticalCompleteSemanticCatalog() throws Exception {
        StringBuilder migrationSql = new StringBuilder();
        for (Path p : findSemanticMigrations()) {
            migrationSql.append(Files.readString(p, StandardCharsets.UTF_8)).append('\n');
        }
        String migrationText = migrationSql.toString();
        String seedSql = Files.readString(RES.resolve("init/02-seed.sql"), StandardCharsets.UTF_8);
        String seedSection = seedSql.substring(
                seedSql.indexOf("-- 2. 权限字典"), seedSql.indexOf("-- 3. 角色-权限矩阵"));

        Map<String, PermRow> mig = parseTuples(migrationText);
        Map<String, PermRow> seed = parseTuples(seedSection);

        assertEquals(PermissionCatalog.ALL_CODES.size(), mig.size(),
                "迁移权限元组数量必须为 " + PermissionCatalog.ALL_CODES.size());
        assertEquals(PermissionCatalog.ALL_CODES.size(), seed.size(),
                "种子权限元组数量必须为 " + PermissionCatalog.ALL_CODES.size());
        assertEquals(PermissionCatalog.ALL_CODES, mig.keySet(), "迁移权限码集合必须与 PermissionCatalog 一致");
        assertEquals(PermissionCatalog.ALL_CODES, seed.keySet(), "种子权限码集合必须与 PermissionCatalog 一致");

        for (String code : PermissionCatalog.ALL_CODES) {
            PermRow m = mig.get(code);
            PermRow s = seed.get(code);
            assertNotNull(m, "迁移缺少权限：" + code);
            assertNotNull(s, "种子缺少权限：" + code);
            assertFalse(m.label().isBlank(), code + " 缺少 label");
            assertFalse(m.descr().isBlank(), code + " 缺少 descr");
            assertTrue(m.detail().contains("可以做"), code + " detail 缺少「可以做」清单");
            assertTrue(m.detail().contains("边界"), code + " detail 缺少「边界」说明");
            assertEquals(EXPECTED_GRP.get(code), m.grp(), code + " 分组不符合语义契约");
            assertEquals(m, s, "迁移与空库种子的权限文案不一致：" + code);
        }

        // 迁移必须包含加列 DDL 与幂等 upsert
        assertTrue(migrationText.contains("studio_sys_permission") && migrationText.contains("label"));
        assertTrue(migrationText.contains("detail"));
        assertTrue(migrationText.contains("ON DUPLICATE KEY UPDATE"));
    }

    @Test
    void emptyDatabaseSchemaBaselineHasNewColumns() throws Exception {
        String schema = Files.readString(RES.resolve("init/01-schema.sql"), StandardCharsets.UTF_8);
        int start = schema.indexOf("CREATE TABLE `studio_sys_permission`");
        int end = schema.indexOf("ENGINE=", start);
        String ddl = schema.substring(start, end);
        assertTrue(ddl.contains("`label` varchar(40)"), "01-schema.sql 缺少 label 列定义");
        assertTrue(ddl.contains("`detail` text"), "01-schema.sql 缺少 detail 列定义");
    }

    @Test
    void publicCatalogEndpointIsAuthenticatedOnly() throws Exception {
        Method method = RbacController.class.getMethod("permissionCatalog");
        GetMapping mapping = method.getAnnotation(GetMapping.class);
        assertNotNull(mapping, "permissionCatalog 必须是 GET 接口");
        assertTrue(Stream.of(mapping.value()).anyMatch(v -> v.equals("/api/permissions/catalog")),
                "权限字典接口路径必须为 /api/permissions/catalog");
        PreAuthorize pre = method.getAnnotation(PreAuthorize.class);
        assertNotNull(pre, "权限字典接口必须显式声明鉴权");
        assertEquals("isAuthenticated()", pre.value(), "权限字典仅要求登录，不得误收紧为管理权限");
    }

    /** 权限语义可分布在多个 __permission_semantic_catalog 迁移中（V66 基础 11 码 + 后续增量），按 code 合并校验。 */
    private java.util.List<Path> findSemanticMigrations() throws Exception {
        try (Stream<Path> files = Files.list(RES.resolve("migration"))) {
            java.util.List<Path> list = files
                    .filter(p -> p.getFileName().toString().contains("permission_semantic_catalog"))
                    .sorted()
                    .toList();
            if (list.isEmpty()) throw new AssertionError("缺少 *_permission_semantic_catalog.sql 迁移");
            return list;
        }
    }

    private Map<String, PermRow> parseTuples(String sql) {
        Map<String, PermRow> out = new LinkedHashMap<>();
        Matcher m = TUPLE.matcher(sql);
        while (m.find()) {
            out.put(m.group(1), new PermRow(m.group(2), m.group(3), m.group(4), m.group(5)));
        }
        return out;
    }
}
