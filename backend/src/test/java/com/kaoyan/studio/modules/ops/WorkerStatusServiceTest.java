package com.kaoyan.studio.modules.ops;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 切片 12：Worker 心跳与运行状态服务契约。
 *
 * <p>锁定：紧凑 JSON 落库且不超过 500 字符、失败保留上次成功时间并累计连续失败、关闭记 DISABLED、
 * 错误摘要脱敏、DB 时钟年龄判定 ONLINE/STALE/DISABLED 且异常实例置顶、心跳写入失败不影响 Worker、
 * 状态读取失败明确报错（不伪报空列表）、历史心跳清理节流、接口权限注解。</p>
 */
class WorkerStatusServiceTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private static class FakeJdbc extends JdbcTemplate {
        final Map<String, String> store = new LinkedHashMap<>();
        final List<Map<String, Object>> listRows = new ArrayList<>();
        final List<Object[]> upserts = new ArrayList<>();
        int deletes = 0;
        boolean failUpdate = false;
        boolean failList = false;

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
            if (sql.startsWith("SELECT setting_value")) {
                String key = String.valueOf(args[0]);
                String v = store.get(key);
                return v == null ? List.of() : (List<T>) (List<?>) List.of(v);
            }
            return List.of();
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            if (failList) throw new RuntimeException("db down");
            return new ArrayList<>(listRows);
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql) {
            if (failList) throw new RuntimeException("db down");
            return new ArrayList<>(listRows);
        }

        @Override
        public int update(String sql) {
            return update(sql, new Object[0]);
        }

        @Override
        public int update(String sql, Object... args) {
            if (failUpdate) throw new RuntimeException("write down");
            if (sql.startsWith("INSERT INTO studio_sys_setting")) {
                upserts.add(args.clone());
                store.put(String.valueOf(args[0]), String.valueOf(args[1]));
            } else if (sql.startsWith("DELETE FROM studio_sys_setting")) {
                deletes++;
            }
            return 1;
        }
    }

    private WorkerStatusService service(FakeJdbc jdbc, String nodeId) {
        return new WorkerStatusService(jdbc, OM, nodeId, 60_000L, 7);
    }

    private Map<String, Object> json(String raw) throws Exception {
        return OM.readValue(raw, new TypeReference<Map<String, Object>>() {});
    }

    @Test
    void heartbeatPersistsCompactJsonAndKeepsLastSuccessAcrossFailure() throws Exception {
        FakeJdbc jdbc = new FakeJdbc();
        WorkerStatusService svc = service(jdbc, "node-A");
        svc.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-abcd1234", true, "SUCCESS", 12L,
                Map.of("reclaimed", 2, "batchSize", 5), null);

        String key = "runtime.worker.ai-run.ai-run-abcd1234";
        assertTrue(jdbc.store.containsKey(key));
        String firstRaw = jdbc.store.get(key);
        assertTrue(firstRaw.length() <= WorkerStatusService.VALUE_MAX_CHARS);
        Map<String, Object> first = json(firstRaw);
        assertEquals("ai-run", first.get("t"));
        assertEquals("node-A", first.get("n"));
        assertEquals("ai-run-abcd1234", first.get("i"));
        assertEquals(Boolean.TRUE, first.get("en"));
        assertEquals("SUCCESS", first.get("st"));
        assertNotNull(first.get("at"));
        assertEquals(first.get("at"), first.get("ok"));
        assertEquals(0, ((Number) first.get("f")).intValue());
        assertEquals(2, ((Map<?, ?>) first.get("m")).get("reclaimed"));
        assertEquals("system:worker", jdbc.upserts.get(0)[2]);

        svc.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-abcd1234", true, "ERROR", 45L,
                Map.of("batchSize", 5),
                "connect jdbc:mysql://db:3306/x?password=secret123 failed\nsecond line token=abc999");

        String failRaw = jdbc.store.get(key);
        assertTrue(failRaw.length() <= WorkerStatusService.VALUE_MAX_CHARS);
        Map<String, Object> failed = json(failRaw);
        assertEquals("ERROR", failed.get("st"));
        assertEquals(first.get("at"), failed.get("ok"), "失败轮次不得覆盖上次成功时间");
        assertEquals(1, ((Number) failed.get("f")).intValue());
        String err = String.valueOf(failed.get("err"));
        assertFalse(err.contains("secret123"), "错误摘要必须脱敏密码");
        assertFalse(err.contains("abc999"), "错误摘要必须脱敏 token");
        assertFalse(err.contains("\n"));
        assertTrue(err.contains("password=***"));

        // 心跳时间取 LocalDateTime.now()，同一毫秒内连发两次会让「上次成功时间必须刷新」断言抖红；
        // 这里显式推进时钟，保证断言检验的是刷新行为而不是机器速度。
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("测试线程被中断");
        }
        svc.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-abcd1234", true, "SUCCESS", 8L,
                Map.of("reclaimed", 0), null);
        Map<String, Object> recovered = json(jdbc.store.get(key));
        assertEquals("SUCCESS", recovered.get("st"));
        assertEquals(0, ((Number) recovered.get("f")).intValue(), "成功后连续失败计数归零");
        assertNotEquals(first.get("at"), recovered.get("ok"));
    }

    @Test
    void heartbeatValueAlwaysFits500CharsEvenWithHugeNodeErrorAndMetrics() throws Exception {
        FakeJdbc jdbc = new FakeJdbc();
        WorkerStatusService svc = service(jdbc, "node-" + "x".repeat(200));
        Map<String, Object> metrics = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) metrics.put("metric_key_" + i, "值".repeat(40));
        svc.heartbeat("kb-index", "kbw-12345678", true, "ERROR", 999L, metrics,
                "错误".repeat(400) + " password=topsecret");
        String raw = jdbc.store.get("runtime.worker.kb-index.kbw-12345678");
        assertNotNull(raw);
        assertTrue(raw.length() <= WorkerStatusService.VALUE_MAX_CHARS,
                "setting_value 为 varchar(500)，超长会写库失败: " + raw.length());
        Map<String, Object> rec = json(raw);
        assertEquals("ERROR", rec.get("st"));
        assertTrue(String.valueOf(rec.get("n")).length() <= 48);
        assertFalse(raw.contains("topsecret"));
    }

    @Test
    void disabledHeartbeatIsRecordedAsDisabledWithoutFailureCount() throws Exception {
        FakeJdbc jdbc = new FakeJdbc();
        WorkerStatusService svc = service(jdbc, "node-A");
        svc.heartbeat(WorkerStatusService.TYPE_KB_INDEX, "kbw-00000001", false, "SUCCESS", 0L,
                Map.of(), "ignored when disabled");
        Map<String, Object> rec = json(jdbc.store.get("runtime.worker.kb-index.kbw-00000001"));
        assertEquals(Boolean.FALSE, rec.get("en"));
        assertEquals("DISABLED", rec.get("st"));
        assertEquals(0, ((Number) rec.get("f")).intValue());
        assertNull(rec.get("ok"));
    }

    @Test
    void snapshotClassifiesOnlineStaleDisabledSkipsCorruptAndSortsStaleFirst() throws Exception {
        FakeJdbc jdbc = new FakeJdbc();
        jdbc.listRows.add(row("runtime.worker.ai-run.old1",
                "{\"t\":\"ai-run\",\"n\":\"node-A\",\"i\":\"ai-run-old1\",\"en\":true,\"st\":\"ERROR\",\"at\":\"2027-01-01T10:00:00.000+08:00\",\"ok\":\"2027-01-01T09:59:00.000+08:00\",\"ms\":45,\"f\":3,\"err\":\"db timeout\"}",
                61_000L, "2027-01-01 10:00:00"));
        jdbc.listRows.add(row("runtime.worker.kb-index.kbw-new1",
                "{\"t\":\"kb-index\",\"n\":\"node-B\",\"i\":\"kbw-new1\",\"en\":true,\"st\":\"SUCCESS\",\"at\":\"2027-01-01T10:01:00.000+08:00\",\"ok\":\"2027-01-01T10:01:00.000+08:00\",\"ms\":880,\"f\":0,\"m\":{\"drained\":2,\"claimed\":1,\"activated\":1,\"degraded\":0,\"failed\":0}}",
                1_000L, "2027-01-01 10:01:00"));
        jdbc.listRows.add(row("runtime.worker.ai-run.off1",
                "{\"t\":\"ai-run\",\"n\":\"node-C\",\"i\":\"ai-run-off1\",\"en\":false,\"st\":\"DISABLED\",\"at\":\"2027-01-01T10:01:00.000+08:00\",\"ms\":0,\"f\":0}",
                100L, "2027-01-01 10:01:00"));
        jdbc.listRows.add(row("runtime.worker.ai-run.broken", "{not-json", 50L, "2027-01-01 10:01:00"));

        Map<String, Object> out = service(jdbc, "node-X").snapshot();
        assertEquals(60_000L, out.get("staleAfterMs"));
        Map<?, ?> summary = (Map<?, ?>) out.get("summary");
        assertEquals(3, ((Number) summary.get("total")).intValue());
        assertEquals(1, ((Number) summary.get("online")).intValue());
        assertEquals(1, ((Number) summary.get("stale")).intValue());
        assertEquals(1, ((Number) summary.get("disabled")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> workers = (List<Map<String, Object>>) out.get("workers");
        assertEquals(3, workers.size());
        Map<String, Object> stale = workers.get(0);
        assertEquals("STALE", stale.get("status"), "心跳过期实例必须置顶提醒");
        assertEquals("ERROR", stale.get("lastOutcome"));
        assertEquals(3, ((Number) stale.get("consecutiveFailures")).intValue());
        assertEquals("db timeout", stale.get("lastError"));
        assertEquals("2027-01-01T09:59:00.000+08:00", stale.get("lastSuccessAt"));
        assertEquals("通用 AI 运行 Worker", stale.get("label"));
        assertEquals(61_000L, ((Number) stale.get("heartbeatAgeMs")).longValue());

        Map<String, Object> online = workers.get(1);
        assertEquals("ONLINE", online.get("status"));
        assertEquals("知识索引 Worker", online.get("label"));
        assertEquals("node-B", online.get("nodeId"));
        assertEquals(880L, ((Number) online.get("durationMs")).longValue());
        assertEquals(1, ((Number) ((Map<?, ?>) online.get("metrics")).get("activated")).intValue());
        assertEquals("2027-01-01 10:01:00", online.get("updatedAt"));

        Map<String, Object> disabled = workers.get(2);
        assertEquals("DISABLED", disabled.get("status"));
        assertEquals(Boolean.FALSE, disabled.get("enabled"));
        assertNull(disabled.get("lastSuccessAt"));
    }

    @Test
    void heartbeatWriteFailureIsSwallowedButSnapshotFailureIsExplicit() {
        FakeJdbc jdbc = new FakeJdbc();
        WorkerStatusService svc = service(jdbc, "node-A");
        jdbc.failUpdate = true;
        assertDoesNotThrow(() -> svc.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-x", true,
                "SUCCESS", 1L, Map.of(), null));

        jdbc.failList = true;
        BizException ex = assertThrows(BizException.class, svc::snapshot);
        assertEquals(503, ex.getCode());
        assertTrue(ex.getMessage().contains("读取 Worker 状态失败"));
    }

    @Test
    void pruneRunsAtMostOncePerHourPerInstance() {
        FakeJdbc jdbc = new FakeJdbc();
        WorkerStatusService svc = service(jdbc, "node-A");
        svc.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-a", true, "SUCCESS", 1L, Map.of(), null);
        svc.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-a", true, "SUCCESS", 1L, Map.of(), null);
        svc.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-a", true, "SUCCESS", 1L, Map.of(), null);
        assertEquals(1, jdbc.deletes, "历史心跳清理每小时最多一次，避免每轮调度都做大范围删除");

        WorkerStatusService noRetention = new WorkerStatusService(jdbc, OM, "node-A", 60_000L, 0);
        noRetention.heartbeat(WorkerStatusService.TYPE_AI_RUN, "ai-run-b", true, "SUCCESS", 1L, Map.of(), null);
        assertEquals(1, jdbc.deletes, "retention-days=0 时不清理历史记录");
    }

    @Test
    void workerOpsControllerRequiresOpsSystemOrSystemAdminAndDelegatesSnapshot() throws Exception {
        Method m = WorkerOpsController.class.getMethod("workers");
        PreAuthorize p = m.getAnnotation(PreAuthorize.class);
        assertNotNull(p, "接口必须有权限注解");
        assertEquals("hasAuthority('ops:system') or hasAuthority('system:admin')", p.value());

        WorkerStatusService svc = mock(WorkerStatusService.class);
        Map<String, Object> snap = Map.of("summary", Map.of("total", 0));
        when(svc.snapshot()).thenReturn(snap);
        assertEquals(snap, new WorkerOpsController(svc).workers().data());
    }

    private static Map<String, Object> row(String key, String value, long ageMs, String updatedAt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("setting_key", key);
        m.put("setting_value", value);
        m.put("updatedAt", updatedAt);
        m.put("ageMs", ageMs);
        return m;
    }
}
