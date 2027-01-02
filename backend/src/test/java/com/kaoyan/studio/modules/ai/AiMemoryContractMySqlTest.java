package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 切片 13 记忆合同（方案 §6.3 与验收用例 11）真实 MySQL 13307 沙箱契约：
 * 四类记忆、候选确认前不注入、按用途白名单/过期/暂停过滤注入、内容哈希精确去重与替代谱系、
 * 遗忘置失效并连带派生记忆、跨用户归属隔离、提示词块按类型标签输出。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class AiMemoryContractMySqlTest {

    private static final String DB = "bg_ai_memory_contract";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";

    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;
    private MemoryService memory;

    @BeforeEach
    void setUp() throws Exception {
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            st.execute("CREATE DATABASE `" + DB + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        for (String res : List.of("db/init/01-schema.sql", "db/init/02-seed.sql")) {
            String sql;
            try (var in = new ClassPathResource(res).getInputStream()) {
                sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
            }
            try (Connection c = DriverManager.getConnection(url(DB), "root", ""); Statement st = c.createStatement()) {
                st.execute(sql);
            }
        }
        ds = new SingleConnectionDataSource(url(DB), "root", "", true);
        jdbc = new JdbcTemplate(ds);

        Integer learnerRole = jdbc.queryForObject("SELECT id FROM studio_sys_role WHERE code='LEARNER'", Integer.class);
        for (String u : List.of("alice", "bob")) {
            jdbc.update("INSERT INTO studio_sys_user(id, username, password_hash, display_name, status) VALUES(?,?,?,?, 'ACTIVE')",
                    u, u, "x", u);
            jdbc.update("INSERT INTO studio_sys_user_role(user_id, role_id) VALUES(?,?)", u, learnerRole);
        }

        memory = new MemoryService(jdbc);
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        if (ds != null) ds.destroy();
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
    }

    @Test
    void userDeclaredMemoryIsConfirmedAndInjectedWithTypeLabel() {
        loginAs("alice");
        Map<String, Object> r = memory.remember(body("喜欢先看例题再看讲解", "PREF", null));
        assertEquals("CONFIRMED", r.get("status"), "用户明确写入必须直接生效");
        assertEquals("USER", r.get("createdBy"));
        assertEquals(Boolean.FALSE, r.get("deduped"));

        long id = ((Number) r.get("id")).longValue();
        assertEquals("PREF", jdbc.queryForObject("SELECT memory_type FROM studio_ai_memory WHERE id=?", String.class, id));
        assertEquals("PREF", jdbc.queryForObject("SELECT kind FROM studio_ai_memory WHERE id=?", String.class, id),
                "旧 kind 兼容列必须同步双写");
        assertEquals(64, jdbc.queryForObject("SELECT CHAR_LENGTH(content_hash) FROM studio_ai_memory WHERE id=?", Integer.class, id));

        assertEquals(1, memory.recentForPrompt(6, "CHAT").size());
        String block = memory.buildPromptBlock(6);
        assertTrue(block.contains("[偏好] 喜欢先看例题再看讲解"), "注入块必须带类型标签：" + block);
    }

    @Test
    void autoExtractedMemoryStaysCandidateUntilUserConfirms() {
        loginAs("alice");
        Map<String, Object> r = memory.remember(body("最近连续做错二叉树递归边界题", "LEARNING_STATE", null,
                Map.of("createdBy", "AUTO")));
        long id = ((Number) r.get("id")).longValue();
        assertEquals("CANDIDATE", r.get("status"), "受控自动提取默认候选，不得直接生效");
        assertTrue(memory.recentForPrompt(6, "CHAT").isEmpty(), "候选记忆不能进入模型上下文");
        assertEquals(1, memory.list().size(), "候选仍要在管理列表里可见，等待本人确认");

        memory.confirm(id);
        assertEquals("CONFIRMED", jdbc.queryForObject("SELECT status FROM studio_ai_memory WHERE id=?", String.class, id));
        assertEquals("USER", jdbc.queryForObject("SELECT created_by FROM studio_ai_memory WHERE id=?", String.class, id));
        assertTrue(jdbc.queryForObject("SELECT confidence FROM studio_ai_memory WHERE id=?", Integer.class, id) >= 80);
        assertEquals(1, memory.recentForPrompt(6, "CHAT").size());

        // 已失效的记忆不允许确认
        memory.forget(id);
        BizException e = assertThrows(BizException.class, () -> memory.confirm(id));
        assertEquals(409, e.getCode());
    }

    @Test
    void purposeMaskExpiryAndPauseGatePromptInjection() {
        loginAs("alice");
        long tutorOnly = id(memory.remember(body("只在精讲里使用讲解顺序偏好", "PREF", "TUTOR")));
        long expired = id(memory.remember(body("已过期的阶段结论", "EPISODE_SUMMARY", null,
                Map.of("expiresAt", Timestamp.valueOf(LocalDateTime.now().minusDays(1)).toString()))));
        long paused = id(memory.remember(body("被暂停的偏好", "PREF", null)));
        memory.pause(paused, true);

        List<Map<String, Object>> chat = memory.recentForPrompt(10, "CHAT");
        assertEquals(List.of(), chat.stream().map(m -> m.get("id")).toList(),
                "用途不匹配、过期、暂停的记忆都不得注入 CHAT");
        assertTrue(memory.recentForPrompt(10, "TUTOR").stream().anyMatch(m -> tutorOnly == ((Number) m.get("id")).longValue()));
        assertTrue(memory.recentForPrompt(10, "GRADE").isEmpty());
        assertEquals("CONFIRMED", jdbc.queryForObject("SELECT status FROM studio_ai_memory WHERE id=?", String.class, expired),
                "过期只是不注入，不是失效，行仍保留生效状态供延期");
    }

    @Test
    void forgetInvalidatesMemoryAndDerivedMemoriesKeepLineage() {
        loginAs("alice");
        long base = id(memory.remember(body("目标是济宁学院计算机科学与技术", "PROFILE", null)));
        long derived = id(memory.remember(body("阶段结论：围绕济宁学院复试科目复习", "EPISODE_SUMMARY", null,
                Map.of("createdBy", "AUTO", "sourceType", "MEMORY_DERIVED", "sourceId", String.valueOf(base)))));
        memory.confirm(derived);

        memory.forget(base);
        assertEquals("INVALID", jdbc.queryForObject("SELECT status FROM studio_ai_memory WHERE id=?", String.class, base));
        assertEquals("FORGOTTEN", jdbc.queryForObject("SELECT invalid_reason FROM studio_ai_memory WHERE id=?", String.class, base));
        assertNotNull(jdbc.queryForObject("SELECT invalidated_at FROM studio_ai_memory WHERE id=?", Timestamp.class, base));
        assertEquals("INVALID", jdbc.queryForObject("SELECT status FROM studio_ai_memory WHERE id=?", String.class, derived),
                "以已遗忘记忆为来源的派生记忆必须同批失效");
        assertEquals("DERIVED_OF_FORGOTTEN",
                jdbc.queryForObject("SELECT invalid_reason FROM studio_ai_memory WHERE id=?", String.class, derived));

        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_memory WHERE uid='alice'", Integer.class),
                "遗忘不得物理删除，必须保留谱系行");
        assertTrue(memory.list().isEmpty(), "默认列表不展示失效行");
        assertEquals(2, memory.list(true).size(), "includeInvalid 时连失效谱系一起返回");
        assertTrue(memory.recentForPrompt(10, "CHAT").isEmpty());
        assertTrue(memory.buildPromptBlock(6).isEmpty());

        memory.forget(base); // 重复遗忘幂等
        assertEquals("FORGOTTEN", jdbc.queryForObject("SELECT invalid_reason FROM studio_ai_memory WHERE id=?", String.class, base));
    }

    @Test
    void contentHashDedupesUpgradesAndSupersedesWithoutCrossUserLeak() {
        loginAs("alice");
        long first = id(memory.remember(body("每天只学两小时", "PREF", null)));
        Map<String, Object> again = memory.remember(body("  每天只学两小时  ", "PREF", null));
        assertEquals(Boolean.TRUE, again.get("deduped"), "同一用户同一内容必须精确去重（含首尾空白归一）");
        assertEquals(first, ((Number) again.get("id")).longValue());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_memory WHERE uid='alice'", Integer.class));

        // 候选被用户明确写入同一内容时升级为生效，不新增行
        loginAs("bob");
        long candidate = id(memory.remember(body("目标分数 380", "PROFILE", null, Map.of("createdBy", "AUTO"))));
        Map<String, Object> upgraded = memory.remember(body("目标分数 380", "PROFILE", null));
        assertEquals(candidate, ((Number) upgraded.get("id")).longValue());
        assertEquals("CONFIRMED", upgraded.get("status"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_memory WHERE uid='bob'", Integer.class));

        // 跨用户相同内容不属于重复
        loginAs("alice");
        assertEquals(Boolean.FALSE, memory.remember(body("目标分数 380", "PROFILE", null)).get("deduped"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_memory WHERE content_hash IS NOT NULL "
                + "AND content_hash=(SELECT content_hash FROM studio_ai_memory WHERE uid='bob')", Integer.class));

        // 新事实替代旧事实：旧行失效并留谱系
        long oldId = id(memory.remember(body("目标院校待定", "PROFILE", null)));
        Map<String, Object> replaced = memory.remember(body("目标院校定为济宁学院", "PROFILE", null,
                Map.of("supersedes", List.of(oldId))));
        long newId = ((Number) replaced.get("id")).longValue();
        assertEquals("INVALID", jdbc.queryForObject("SELECT status FROM studio_ai_memory WHERE id=?", String.class, oldId));
        assertEquals("SUPERSEDED", jdbc.queryForObject("SELECT invalid_reason FROM studio_ai_memory WHERE id=?", String.class, oldId));
        assertEquals(newId, jdbc.queryForObject("SELECT superseded_by FROM studio_ai_memory WHERE id=?", Long.class, oldId));
        assertTrue(memory.recentForPrompt(10, "CHAT").stream().noneMatch(m -> oldId == ((Number) m.get("id")).longValue()));

        // 更新成与他人（本人另一条）相同内容必须 409，不得产生重复生效行
        long second = id(memory.remember(body("每周复盘一次", "PREF", null)));
        BizException dup = assertThrows(BizException.class, () -> memory.update(second, Map.of("content", "每天只学两小时", "weight", 60)));
        assertEquals(409, dup.getCode(), "改为与本人另一条生效记忆完全相同的内容应被拒绝");

        // 归属隔离：bob 不能管理 alice 的记忆
        loginAs("bob");
        assertEquals(403, assertThrows(BizException.class, () -> memory.update(first, Map.of("content", "改别人"))).getCode());
        assertEquals(403, assertThrows(BizException.class, () -> memory.forget(first)).getCode());
        assertEquals(403, assertThrows(BizException.class, () -> memory.confirm(first)).getCode());
        assertEquals("CONFIRMED", jdbc.queryForObject("SELECT status FROM studio_ai_memory WHERE id=?", String.class, first));
        assertTrue(memory.list().stream().allMatch(m -> "bob".equals(jdbc.queryForObject(
                "SELECT uid FROM studio_ai_memory WHERE id=?", String.class, ((Number) m.get("id")).longValue()))));
    }

    private Map<String, Object> body(String content, String type, String purposeMask) {
        return body(content, type, purposeMask, Map.of());
    }

    private Map<String, Object> body(String content, String type, String purposeMask, Map<String, Object> extra) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("content", content);
        b.put("memoryType", type);
        if (purposeMask != null) b.put("purposeMask", purposeMask);
        b.putAll(extra);
        return b;
    }

    private long id(Map<String, Object> r) {
        return ((Number) r.get("id")).longValue();
    }

    private void loginAs(String uid) {
        StudioPrincipal p = new StudioPrincipal(uid, uid, uid, "", true, List.of("ai:use", "ai:memory"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private String url(String db) {
        return BASE + db + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
    }
}
