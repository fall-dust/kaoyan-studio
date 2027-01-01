package com.kaoyan.studio.modules.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 切片 12 真实 MySQL 13307 沙箱：多实例心跳写入 studio_sys_setting 隔离命名空间，
 * 快照按数据库时钟给出 ONLINE/STALE/DISABLED，坏行忽略，超过保留期的历史实例在节流清理时删除。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class WorkerStatusMySqlTest {

    private static final String DB = "bg_slice12_worker_status";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";
    private final ObjectMapper om = new ObjectMapper();

    private static String url(String db) {
        return BASE + db + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
    }

    @Test
    void multiNodeHeartbeatsPersistSnapshotClassifyAndPruneOldInstances() throws Exception {
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            st.execute("CREATE DATABASE `" + DB + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        try {
            for (String res : List.of("db/init/01-schema.sql", "db/init/02-seed.sql")) {
                String sql;
                try (var in = new ClassPathResource(res).getInputStream()) {
                    sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
                }
                try (Connection c = DriverManager.getConnection(url(DB), "root", ""); Statement st = c.createStatement()) {
                    st.execute(sql);
                }
            }
            DriverManagerDataSource ds = new DriverManagerDataSource(url(DB), "root", "");
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            WorkerStatusService nodeA = new WorkerStatusService(jdbc, om, "node-A", 60_000L, 7);
            WorkerStatusService nodeB = new WorkerStatusService(jdbc, om, "node-B", 60_000L, 7);

            nodeA.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-aaaa0001", true, "SUCCESS", 12L,
                    Map.of("reclaimed", 2, "batchSize", 5), null);
            nodeA.heartbeat(WorkerStatusService.TYPE_KB_INDEX, "kbw-bbbb0001", true, "PARTIAL", 88L,
                    Map.of("drained", 1, "claimed", 1, "activated", 0, "degraded", 1, "failed", 0), null);
            nodeB.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-cccc0001", false, "DISABLED", 0L,
                    Map.of(), null);

            assertEquals(3, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_sys_setting WHERE setting_key LIKE 'runtime.worker.%' AND updated_by='system:worker'",
                    Integer.class));
            assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_sys_setting WHERE setting_key LIKE 'runtime.worker.%' AND CHAR_LENGTH(setting_value) > 500",
                    Integer.class), "心跳 JSON 不得超过 setting_value varchar(500)");
            String raw = jdbc.queryForObject(
                    "SELECT setting_value FROM studio_sys_setting WHERE setting_key='runtime.worker.ai-run.ai-run-aaaa0001'",
                    String.class);
            Map<String, Object> stored = om.readValue(raw, Map.class);
            assertEquals("node-A", stored.get("n"));
            assertEquals("SUCCESS", stored.get("st"));
            assertEquals("system:worker", jdbc.queryForObject(
                    "SELECT updated_by FROM studio_sys_setting WHERE setting_key='runtime.worker.ai-run.ai-run-aaaa0001'",
                    String.class));

            Map<String, Object> snap = nodeB.snapshot();
            Map<?, ?> summary = (Map<?, ?>) snap.get("summary");
            assertEquals(3, ((Number) summary.get("total")).intValue(), "实例 B 能看到实例 A 与本实例的全部心跳");
            assertEquals(2, ((Number) summary.get("online")).intValue());
            assertEquals(0, ((Number) summary.get("stale")).intValue());
            assertEquals(1, ((Number) summary.get("disabled")).intValue());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> workers = (List<Map<String, Object>>) snap.get("workers");
            assertEquals(3, workers.size());
            Map<String, Object> kb = workers.stream()
                    .filter(w -> String.valueOf(w.get("workerKey")).endsWith("kbw-bbbb0001")).findFirst().orElseThrow();
            assertEquals("ONLINE", kb.get("status"));
            assertEquals("PARTIAL", kb.get("lastOutcome"), "有降级/失败的本轮必须显示 PARTIAL 而非 SUCCESS");
            assertEquals(88L, ((Number) kb.get("durationMs")).longValue());
            assertEquals(1, ((Number) ((Map<?, ?>) kb.get("metrics")).get("degraded")).intValue());
            assertTrue(((Number) kb.get("heartbeatAgeMs")).longValue() >= 0L);
            Map<String, Object> disabled = workers.stream()
                    .filter(w -> String.valueOf(w.get("workerKey")).endsWith("ai-run-cccc0001")).findFirst().orElseThrow();
            assertEquals("DISABLED", disabled.get("status"));
            assertEquals("node-B", disabled.get("nodeId"));

            // 坏行不拖垮快照；心跳年龄超过阈值由数据库时钟判 STALE 并置顶
            jdbc.update("INSERT INTO studio_sys_setting(setting_key,setting_value,updated_by) VALUES(?,?,?)",
                    "runtime.worker.ai-run.broken-row", "{not-json", "system:worker");
            jdbc.update("UPDATE studio_sys_setting SET updated_at=DATE_SUB(NOW(3), INTERVAL 2 MINUTE) "
                    + "WHERE setting_key='runtime.worker.ai-run.ai-run-aaaa0001'");
            Map<String, Object> after = nodeA.snapshot();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> afterWorkers = (List<Map<String, Object>>) after.get("workers");
            assertEquals(3, afterWorkers.size(), "损坏行必须被忽略");
            assertEquals("STALE", afterWorkers.get(0).get("status"), "心跳过期实例必须排在最前");
            assertEquals("runtime.worker.ai-run.ai-run-aaaa0001", afterWorkers.get(0).get("workerKey"));
            assertEquals(1, ((Number) ((Map<?, ?>) after.get("summary")).get("stale")).intValue());

            // 超过保留期的历史实例行：新实例首轮心跳触发节流清理时删除
            jdbc.update("INSERT INTO studio_sys_setting(setting_key,setting_value,updated_by,updated_at) VALUES(?,?,?,DATE_SUB(NOW(3), INTERVAL 8 DAY))",
                    "runtime.worker.ai-run.legacy-row",
                    "{\"t\":\"ai-run\",\"n\":\"node-old\",\"i\":\"ai-run-legacy\",\"en\":true,\"st\":\"SUCCESS\",\"at\":\"2026-12-20T10:00:00.000+08:00\",\"ms\":1,\"f\":0}",
                    "system:worker");
            assertEquals(1, count(jdbc, "runtime.worker.ai-run.legacy-row"));
            WorkerStatusService fresh = new WorkerStatusService(jdbc, om, "node-A", 60_000L, 7);
            fresh.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-dddd0001", true, "SUCCESS", 5L, Map.of(), null);
            assertEquals(0, count(jdbc, "runtime.worker.ai-run.legacy-row"), "超过 7 天的历史实例心跳必须被清理");
            assertEquals(1, count(jdbc, "runtime.worker.ai-run.ai-run-dddd0001"));
        } finally {
            try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            }
        }
    }

    private static int count(JdbcTemplate jdbc, String key) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_sys_setting WHERE setting_key=?", Integer.class, key);
        return n == null ? 0 : n;
    }
}
