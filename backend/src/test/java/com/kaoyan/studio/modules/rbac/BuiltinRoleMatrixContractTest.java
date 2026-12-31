package com.kaoyan.studio.modules.rbac;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内置角色矩阵契约（V65 起）：
 * <ul>
 *   <li>ADMIN「内容管理员」必须是纯内容编辑 5 码，不再捆绑 audit:read / report:any；</li>
 *   <li>GATE / LEARNER 矩阵保持不变，OWNER 保持 CROSS JOIN 全量；</li>
 *   <li>空库种子 02-seed.sql 与升级迁移 V65 口径一致，防止两条初始化路径漂移。</li>
 * </ul>
 * 权限字典与代码引用一致性由 {@link com.kaoyan.studio.security.PermissionCatalogContractTest} 负责。
 */
class BuiltinRoleMatrixContractTest {

    private static final Pattern QUOTED_PERM = Pattern.compile("'([a-z]+:[a-z]+)'");
    private static final String SEED_PATH = "src/main/resources/db/init/02-seed.sql";
    private static final String V65_RESOURCE = "/db/migration/V65__admin_role_minimize.sql";

    private static final Set<String> ADMIN_CODES = Set.of(
            "ai:memory", "ai:use", "content:read", "content:write", "kb:read", "kb:sync", "kb:write",
            "library:own", "study:self");
    private static final Set<String> GATE_CODES = Set.of(
            "ai:memory", "ai:use", "content:read", "content:write", "kb:read", "ops:system", "study:self");
    private static final Set<String> LEARNER_CODES = Set.of(
            "ai:memory", "ai:use", "content:read", "kb:read", "kb:sync", "kb:write", "library:own", "study:self");

    private String readSeed() throws Exception {
        Path path = Path.of(SEED_PATH);
        assertTrue(Files.exists(path), "缺少空库种子文件：" + SEED_PATH);
        return Files.readString(path, StandardCharsets.UTF_8);
    }

    /** 提取种子中某个角色矩阵 INSERT...SELECT 语句里的 IN 权限码（OWNER 为 CROSS JOIN，不适用）。 */
    private Set<String> seedCodesForRole(String seed, String roleCode) {
        Matcher m = Pattern.compile(
                "WHERE r\\.code = '" + roleCode + "'(.*?);", Pattern.DOTALL).matcher(seed);
        assertTrue(m.find(), "02-seed.sql 缺少角色矩阵语句：" + roleCode);
        Set<String> codes = new HashSet<>();
        Matcher q = QUOTED_PERM.matcher(m.group(1));
        while (q.find()) {
            codes.add(q.group(1));
        }
        return codes;
    }

    @Test
    void adminMatrixIsContentOnlyAfterV65() throws Exception {
        String seed = readSeed();
        Set<String> admin = seedCodesForRole(seed, "ADMIN");
        assertEquals(ADMIN_CODES, admin, "ADMIN 必须为纯内容编辑 5 码（V65 剥离 audit:read/report:any）");
        assertFalse(admin.contains("audit:read"), "ADMIN 不得内置安全审计权限");
        assertFalse(admin.contains("report:any"), "ADMIN 不得内置全量报告权限");

        // 角色说明同步更新，避免界面仍宣称可查看全部报告与审计日志
        assertTrue(seed.contains("'维护题库与公共学习内容"),
                "ADMIN 角色说明应更新为纯内容定位");
        assertFalse(seed.contains("查看全部报告与审计日志"),
                "ADMIN 旧说明（查看全部报告与审计日志）必须移除");
    }

    @Test
    void gateAndLearnerMatrixUnchanged() throws Exception {
        String seed = readSeed();
        assertEquals(GATE_CODES, seedCodesForRole(seed, "GATE"), "GATE 矩阵不得随 ADMIN 拆权变化");
        assertEquals(LEARNER_CODES, seedCodesForRole(seed, "LEARNER"), "LEARNER 矩阵不得随 ADMIN 拆权变化");
    }

    @Test
    void ownerKeepsFullCrossJoinMatrix() throws Exception {
        String seed = readSeed();
        assertTrue(Pattern.compile(
                        "CROSS JOIN studio_sys_permission p\\s*WHERE r\\.code = 'OWNER'",
                        Pattern.DOTALL)
                .matcher(seed).find(), "OWNER 必须保持 CROSS JOIN 全量权限种子");
    }

    @Test
    void v65MigrationStripsSameGrantsForExistingDatabases() throws Exception {
        try (InputStream in = BuiltinRoleMatrixContractTest.class.getResourceAsStream(V65_RESOURCE)) {
            assertNotNull(in, "缺少升级迁移 " + V65_RESOURCE);
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(sql.contains("'ADMIN'"), "V65 必须定位 ADMIN 角色");
            assertTrue(sql.contains("'audit:read'"), "V65 必须移除 ADMIN 的 audit:read 绑定");
            assertTrue(sql.contains("'report:any'"), "V65 必须移除 ADMIN 的 report:any 绑定");
            assertTrue(sql.toUpperCase().contains("DELETE"), "V65 必须包含幂等 DELETE 绑定语句");
            assertTrue(sql.toUpperCase().contains("UPDATE STUDIO_SYS_ROLE"),
                    "V65 必须同步更新 ADMIN 角色说明");
        }
    }
}
