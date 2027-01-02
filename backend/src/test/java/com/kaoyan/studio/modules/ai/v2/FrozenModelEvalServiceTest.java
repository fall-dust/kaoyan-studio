package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 切片 21：冻结真实模型输出的 AI 精讲 / 主观判分量化离线评测契约测试。 */
class FrozenModelEvalServiceTest {

    @Test
    void frozenExplainAndSubjectiveMetricsAreMeasuredNumbers() {
        FrozenModelEvalService svc = new FrozenModelEvalService(new ObjectMapper());
        assertTrue(svc.available(), "仓库应包含冻结真实模型输出样本");

        Map<String, Object> explain = svc.evaluateAiExplain();
        assertEquals("MEASURED", explain.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> em = (Map<String, Object>) explain.get("metrics");
        for (String k : List.of("conditionCoverage", "conclusionCorrectness", "formulaDiagramValidity", "hardConstraintSatisfaction")) {
            assertInstanceOf(Number.class, em.get(k), k + " 应为量化数值");
            double v = ((Number) em.get(k)).doubleValue();
            assertTrue(v >= 0 && v <= 1, k + " 应在 0..1，实际=" + v);
        }
        assertEquals("deepseek-flash", em.get("model"));
        assertTrue(((Number) em.get("sampleCount")).intValue() >= 4);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cases = (List<Map<String, Object>>) explain.get("cases");
        assertEquals(4, cases.size());
        // EXP-1 结论「左根右」必须被判正确；EXP-4 极限公式必须有效
        assertTrue((Boolean) cases.get(0).get("conclusionCorrect"));
        assertTrue((Boolean) cases.get(3).get("formulaDiagramValid"));
        assertFalse(String.valueOf(em).contains("NOT_MEASURED"));

        Map<String, Object> sub = svc.evaluateSubjectiveGrading();
        assertEquals("MEASURED", sub.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> sm = (Map<String, Object>) sub.get("metrics");
        for (String k : List.of("anchorCoverage", "repeatConsistency", "totalScoreCheck", "noNegativeDeduction")) {
            assertInstanceOf(Number.class, sm.get(k), k + " 应为量化数值");
            double v = ((Number) sm.get(k)).doubleValue();
            assertTrue(v >= 0 && v <= 1, k + " 应在 0..1，实际=" + v);
        }
        assertEquals(1.0, ((Number) sm.get("totalScoreCheck")).doubleValue());
        assertEquals(1.0, ((Number) sm.get("noNegativeDeduction")).doubleValue());
        assertEquals(3, ((Number) sm.get("sampleCount")).intValue());
        assertEquals(6, ((Number) sm.get("runCount")).intValue());
        assertFalse(String.valueOf(sm).contains("NOT_MEASURED"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subCases = (List<Map<String, Object>>) sub.get("cases");
        assertEquals(3, subCases.size());
    }

    @Test
    void genericDimensionRolloutChoosesCanaryByWhitelistAndStableBucket() {
        org.springframework.jdbc.core.JdbcTemplate jdbc = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        ObjectMapper om = new ObjectMapper();
        String canaryKey = "ai.rollout.retrieval.canary";
        // 激活指针缺省；金丝雀命中 weighted-rrf-v2；存在该版本；配置可从表读取
        org.mockito.Mockito.when(jdbc.queryForList(
                org.mockito.ArgumentMatchers.eq("SELECT setting_value FROM studio_sys_setting WHERE setting_key=?"),
                org.mockito.ArgumentMatchers.eq("ai.rollout.retrieval.active")))
                .thenReturn(List.of());
        org.mockito.Mockito.when(jdbc.queryForList(
                org.mockito.ArgumentMatchers.eq("SELECT setting_value FROM studio_sys_setting WHERE setting_key=?"),
                org.mockito.ArgumentMatchers.eq(canaryKey)))
                .thenReturn(List.of(Map.of("setting_value", "{\"versionKey\":\"weighted-rrf-v2\",\"percent\":0,\"canaryUids\":[\"vip\"]}")));
        org.mockito.Mockito.when(jdbc.queryForObject(
                org.mockito.ArgumentMatchers.contains("FROM studio_ai_rollout_version WHERE dimension=? AND version_key=?"),
                org.mockito.ArgumentMatchers.eq(Long.class),
                org.mockito.ArgumentMatchers.eq("RETRIEVAL"), org.mockito.ArgumentMatchers.eq("weighted-rrf-v2")))
                .thenReturn(1L);
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("rrfK", 40);
        cfg.put("lexicalWeight", 0.6);
        cfg.put("semanticWeight", 1.4);
        cfg.put("candidateMultiplier", 4);
        try {
            org.mockito.Mockito.when(jdbc.queryForList(
                    org.mockito.ArgumentMatchers.contains("SELECT config_json FROM studio_ai_rollout_version"),
                    org.mockito.ArgumentMatchers.eq("RETRIEVAL"), org.mockito.ArgumentMatchers.eq("weighted-rrf-v2")))
                    .thenReturn(List.of(Map.of("config_json", om.writeValueAsString(cfg))));
        } catch (Exception e) {
            fail(e);
        }
        AiRolloutService svc = new AiRolloutService(jdbc, om, new com.kaoyan.studio.modules.kb.v2.EmbeddingService());

        AiRolloutService.Decision hit = svc.choose(AiRolloutService.DIM_RETRIEVAL, "vip");
        assertEquals("hybrid-rrf-v1", hit.activeVersion());
        assertEquals("weighted-rrf-v2", hit.chosenVersion());
        assertTrue(hit.canaryHit());
        assertEquals(40, hit.config().get("rrfK"));

        AiRolloutService.Decision miss = svc.choose(AiRolloutService.DIM_RETRIEVAL, "ordinary");
        assertEquals("hybrid-rrf-v1", miss.chosenVersion());
        assertFalse(miss.canaryHit());
    }
}
