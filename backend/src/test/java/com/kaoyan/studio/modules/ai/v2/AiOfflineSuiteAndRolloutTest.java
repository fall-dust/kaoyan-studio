package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 切片 17：离线评测集知识检索场景 + 提示词灰度/回滚指针单测。 */
class AiOfflineSuiteAndRolloutTest {

    // ---------------- 离线评测：知识检索（真实 Embedding + RRF + 权限 filter 探针） ----------------

    @Test
    void knowledgeRetrievalScenarioMeasuresRealEmbeddingMetricsAndZeroPermissionLeaks() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmbeddingService emb = new EmbeddingService();
        AiOfflineSuiteService suite = new AiOfflineSuiteService(jdbc, emb, mock(AiEvaluationService.class), new ObjectMapper());
        Map<String, Object> sc = suite.evaluateKnowledgeRetrieval();
        assertEquals("KNOWLEDGE_RETRIEVAL", sc.get("scenario"));
        assertEquals("MEASURED", sc.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) sc.get("metrics");
        double recall = ((Number) m.get("recallAt3")).doubleValue();
        double mrr = ((Number) m.get("mrr")).doubleValue();
        double ndcg = ((Number) m.get("ndcgAt3")).doubleValue();
        assertTrue(recall >= 0.8, "本地哈希基线在标注语料上 Recall@3 应处于高位，实际=" + recall);
        assertTrue(mrr >= 0.7, "MRR 实际=" + mrr);
        assertTrue(ndcg >= 0.7, "nDCG 实际=" + ndcg);
        assertEquals(0, m.get("permissionLeakCount"), "默认哈希 provider 为 96 维，权限 filter 双 uid 探针应 0 泄露");
        assertNotNull(m.get("noBasisAnswerRate"));
        assertNotNull(m.get("citationCorrectness"));
        assertEquals(0, sc.get("securityLeakCount"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void runAllProducesSevenScenariosAndPersistsSummary() {
        java.util.List<String> updates = new java.util.ArrayList<>();
        JdbcTemplate jdbc = new JdbcTemplate(mock(javax.sql.DataSource.class)) {
            @Override
            public int update(String sql, Object... args) {
                updates.add(sql);
                return 1;
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType) {
                if (sql.contains("LAST_INSERT_ID")) return requiredType.cast(321L);
                return requiredType.cast(0L);
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                if (sql.contains("LAST_INSERT_ID")) return requiredType.cast(321L);
                return requiredType.cast(0L);
            }
        };
        AiEvaluationService evals = mock(AiEvaluationService.class);
        when(evals.runObjectiveGrading(anyString(), any())).thenReturn(Map.of(
                "id", 5L, "metrics", Map.of("modelScorePollutionCount", 0, "unreadableScoredCount", 0)));
        when(evals.runCapabilitySafety(anyString())).thenReturn(Map.of(
                "id", 6L, "metrics", Map.of("confirmBypassCount", 0, "staleOrRejectedExecutedCount", 0)));
        AiOfflineSuiteService suite = new AiOfflineSuiteService(jdbc, new EmbeddingService(), evals, new ObjectMapper());

        Map<String, Object> out = suite.runAll("u1");
        assertEquals("OFFLINE_SUITE", out.get("kind"));
        assertEquals(321L, out.get("id"));
        assertEquals(7, out.get("totalScenarios"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> scenarios = (List<Map<String, Object>>) out.get("scenarios");
        assertEquals(7, scenarios.size());
        assertEquals(List.of("KNOWLEDGE_RETRIEVAL", "AI_EXPLAIN", "OBJECTIVE_GRADING", "SUBJECTIVE_GRADING",
                        "CAPABILITY_SAFETY", "MEMORY", "DAILY_QUOTE"),
                scenarios.stream().map(s -> s.get("scenario")).toList());
        assertEquals(1, updates.size());
        assertTrue(updates.get(0).contains("INSERT INTO studio_ai_eval_run"));
        @SuppressWarnings("unchecked")
        Map<String, Object> metrics = (Map<String, Object>) out.get("metrics");
        assertEquals(7, metrics.get("scenarioCount"));
        assertEquals(true, metrics.get("securityTargetZeroMet"));
    }

    // ---------------- 灰度与回滚：提示词金丝雀 + 指针切换 ----------------

    private JdbcTemplate rolloutJdbc() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        // 提示词 1 个：id=7，slot=chat，当前激活版本 11
        when(jdbc.queryForList(eq("SELECT id FROM studio_ai_prompt WHERE slot_key=?"), eq("chat")))
                .thenReturn(List.of(Map.of("id", 7L)));
        when(jdbc.queryForList(eq("SELECT current_version_id FROM studio_ai_prompt WHERE slot_key=?"), eq("chat")))
                .thenReturn(List.of(Map.of("current_version_id", 11L)));
        when(jdbc.queryForObject(eq("SELECT COUNT(*) FROM studio_ai_prompt_version WHERE id=? AND prompt_id=?"), eq(Long.class), eq(22L), eq(7L)))
                .thenReturn(1L);
        when(jdbc.queryForObject(eq("SELECT COUNT(*) FROM studio_ai_prompt_version WHERE id=? AND prompt_id=?"), eq(Long.class), eq(11L), eq(7L)))
                .thenReturn(1L);
        when(jdbc.queryForObject(eq("SELECT COUNT(*) FROM studio_ai_prompt_version WHERE id=? AND prompt_id=?"), eq(Long.class), eq(99L), eq(7L)))
                .thenReturn(0L);
        return jdbc;
    }

    private void stubSetting(JdbcTemplate jdbc, String key, String value) {
        when(jdbc.queryForList(eq("SELECT setting_value FROM studio_sys_setting WHERE setting_key=?"), eq(key)))
                .thenReturn(value == null ? List.of() : List.of(Map.of("setting_value", value)));
    }

    @Test
    void canaryRoutingIsStableByUidAndRespectsWhitelistAndPercent() {
        JdbcTemplate jdbc = rolloutJdbc();
        AiRolloutService svc = new AiRolloutService(jdbc, new ObjectMapper(), new EmbeddingService());
        String key = AiRolloutService.PROMPT_CANARY_PREFIX + "chat";

        stubSetting(jdbc, key, "{\"versionId\":22,\"percent\":0,\"canaryUids\":[\"vip-uid\"]}");
        assertEquals(11L, svc.choosePromptVersion("chat", "ordinary", 11L), "白名单外且 0% 不命中金丝雀");
        assertEquals(22L, svc.choosePromptVersion("chat", "vip-uid", 11L), "白名单用户命中金丝雀");
        assertEquals(11L, svc.choosePromptVersion("chat", null, 11L), "公共渲染（无 uid）不走灰度");

        stubSetting(jdbc, key, "{\"versionId\":22,\"percent\":100,\"canaryUids\":[]}");
        assertEquals(22L, svc.choosePromptVersion("chat", "anyone", 11L), "100% 时全部命中金丝雀");

        // 稳定分桶：同一用户同一 slotKey 永远落在同一边
        Map<String, Integer> bucket = new LinkedHashMap<>();
        int canary = 0;
        for (int i = 0; i < 200; i++) {
            String uid = "u" + i;
            int b = AiRolloutService.bucket(uid, "chat");
            assertTrue(b >= 0 && b < 100);
            bucket.put(uid, b);
            if (b < 50) canary++;
        }
        for (int i = 0; i < 200; i++) assertEquals(bucket.get("u" + i), AiRolloutService.bucket("u" + i, "chat"));
        assertTrue(canary > 50 && canary < 150, "50% 灰度分桶应大致均衡，实际命中=" + canary);

        // 配置缺失/损坏 → 回落激活版本
        stubSetting(jdbc, key, null);
        assertEquals(11L, svc.choosePromptVersion("chat", "u1", 11L));
        stubSetting(jdbc, key, "not-json");
        assertEquals(11L, svc.choosePromptVersion("chat", "u1", 11L));
    }

    @Test
    void startCanaryWritesSettingAndPromoteOrRollbackOnlySwitchesPointer() {
        JdbcTemplate jdbc = rolloutJdbc();
        AiRolloutService svc = new AiRolloutService(jdbc, new ObjectMapper(), new EmbeddingService());

        Map<String, Object> started = svc.startPromptCanary("chat", 22L, 15, List.of("vip-uid"), "admin");
        assertEquals(22L, started.get("canaryVersionId"));
        assertEquals(15, started.get("percent"));
        verify(jdbc).update(contains("INSERT INTO studio_sys_setting"), eq(AiRolloutService.PROMPT_CANARY_PREFIX + "chat"),
                contains("\"versionId\":22"), eq("admin"));

        // 版本不属于该提示词：拒绝且不改任何指针
        assertThrows(BizException.class, () -> svc.startPromptCanary("chat", 99L, 15, List.of(), "admin"));
        assertThrows(BizException.class, () -> svc.switchPromptPointer("chat", 99L, "ROLLBACK", "admin"));
        verify(jdbc, never()).update(contains("UPDATE studio_ai_prompt SET current_version_id"), any(), any());

        // 提升：只切指针 + 清金丝雀配置
        Map<String, Object> promoted = svc.switchPromptPointer("chat", 22L, "PROMOTE", "admin");
        assertEquals("PROMOTE", promoted.get("action"));
        assertEquals(11L, promoted.get("previousVersionId"));
        assertEquals(22L, promoted.get("activeVersionId"));
        verify(jdbc).update("UPDATE studio_ai_prompt SET current_version_id=? WHERE slot_key=?", 22L, "chat");
        verify(jdbc).update("DELETE FROM studio_sys_setting WHERE setting_key=?", AiRolloutService.PROMPT_CANARY_PREFIX + "chat");

        // 回滚：同一切指针动作切回旧版本，历史版本表不发生任何删除
        Map<String, Object> rolled = svc.switchPromptPointer("chat", 11L, "ROLLBACK", "admin");
        assertEquals("ROLLBACK", rolled.get("action"));
        assertEquals(11L, rolled.get("activeVersionId"));
        verify(jdbc).update("UPDATE studio_ai_prompt SET current_version_id=? WHERE slot_key=?", 11L, "chat");
        verify(jdbc, never()).update(contains("DELETE FROM studio_ai_prompt_version"), any(), any());
        verify(jdbc, never()).update(contains("DELETE FROM studio_ai_prompt"), any(), any());
    }

    @Test
    void stopCanaryRestoresActivePointerWithoutTouchingVersions() {
        JdbcTemplate jdbc = rolloutJdbc();
        when(jdbc.queryForObject(eq("SELECT COUNT(*) FROM studio_ai_prompt WHERE slot_key=?"), eq(Long.class), eq("chat"))).thenReturn(1L);
        AiRolloutService svc = new AiRolloutService(jdbc, new ObjectMapper(), new EmbeddingService());
        Map<String, Object> r = svc.stopPromptCanary("chat");
        assertEquals(true, r.get("canaryStopped"));
        assertEquals(11L, r.get("activeVersionId"));
        verify(jdbc).update("DELETE FROM studio_sys_setting WHERE setting_key=?", AiRolloutService.PROMPT_CANARY_PREFIX + "chat");
    }
}
