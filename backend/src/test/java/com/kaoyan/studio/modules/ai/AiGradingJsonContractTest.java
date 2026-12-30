package com.kaoyan.studio.modules.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.mapper.AiProviderMapper;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.bank.entity.Question;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * AI 判卷 JSON / score 解析契约：
 * - score 必须是合法有限数字（兼容字符串数字），夹取 [0,maxScore]；
 * - 非 JSON、缺 score、非法 score、非法 verdict 一律抛 BizException，绝不静默给 0 或满分；
 * - 图片判题返回 recognizedAnswer 供程序判选项字母。
 */
class AiGradingJsonContractTest {

    private AiEngine engine;
    private PromptService promptService;
    private AiService aiService;
    private Question q;

    @BeforeEach
    void setUp() {
        AiProviderMapper providerMapper = mock(AiProviderMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);
        engine = mock(AiEngine.class);
        promptService = mock(PromptService.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AuditService auditService = mock(AuditService.class);
        AiServiceProviderHolder holder = mock(AiServiceProviderHolder.class);
        aiService = new AiService(providerMapper, crypto, engine, promptService, jdbc, new ObjectMapper(), auditService, holder);

        when(promptService.render(anyString(), anyMap()))
                .thenReturn(new PromptService.RenderedPrompt(1L, 1L, 1, "grade_subjective", "sys", "user"));

        q = new Question();
        q.setMaxScore(new BigDecimal("10"));
        q.setStemMd("求极限");
        q.setAnswerMd("$\\dfrac{7}{12}$");
        q.setSubjectCode("MATH");
        q.setQType("fill");
    }

    @Test
    void subjectiveNumericStringScoreMustBeParsedNotZero() {
        when(engine.callText(anyString(), anyString(), anyInt())).thenReturn("{\"score\":\"7.5\",\"comment\":\"部分对\"}");
        Map<String, Object> r = aiService.gradeSubjective(q, "7/12", false);
        assertEquals(7.5, ((Number) r.get("score")).doubleValue(), 1e-9);
        assertEquals(10.0, ((Number) r.get("maxScore")).doubleValue(), 1e-9);
        assertEquals(false, r.get("isOk"));
    }

    @Test
    void subjectiveJsonWithSurroundingProseAndFenceParsesAndClamps() {
        when(engine.callText(anyString(), anyString(), anyInt()))
                .thenReturn("下面是判分结果：```json\n{\"score\":25,\"isOk\":false}\n``` 以上。");
        Map<String, Object> r = aiService.gradeSubjective(q, "7/12", false);
        assertEquals(10.0, ((Number) r.get("score")).doubleValue(), 1e-9);
        assertEquals(true, r.get("isOk"));

        when(engine.callText(anyString(), anyString(), anyInt())).thenReturn("{\"score\":-3}");
        Map<String, Object> r2 = aiService.gradeSubjective(q, "abc", false);
        assertEquals(0.0, ((Number) r2.get("score")).doubleValue(), 1e-9);
        assertEquals(false, r2.get("isOk"));
    }

    @Test
    void subjectiveNonJsonOrMissingOrBadScoreThrowsBizException() {
        for (String bad : List.of("无法判分，图片太模糊", "{}", "{\"comment\":\"漏分数\"}", "{\"score\":\"abc\"}",
                "{\"score\":null}", "{\"score\":\"NaN\"}", "{\"score\":true}", "[1,2,3]", "[]")) {
            when(engine.callText(anyString(), anyString(), anyInt())).thenReturn(bad);
            assertThrows(BizException.class, () -> aiService.gradeSubjective(q, "7/12", false),
                    "坏输出不应静默给分: " + bad);
        }
    }

    @Test
    void subjectiveVisionPathAlsoStrict() {
        when(engine.callVision(anyString(), anyString(), anyList(), anyInt())).thenReturn("{\"score\":\"8\"}");
        Map<String, Object> r = aiService.gradeSubjective(q, "", false, List.of("https://example.com/a.jpg"));
        assertEquals(8.0, ((Number) r.get("score")).doubleValue(), 1e-9);

        when(engine.callVision(anyString(), anyString(), anyList(), anyInt())).thenThrow(new RuntimeException("network timeout"));
        assertThrows(RuntimeException.class, () -> aiService.gradeSubjective(q, "", false, List.of("https://example.com/a.jpg")));
    }

    @Test
    void drillImagesMissingScoreNeverGivesFullOrZero() {
        // verdict=OK 但无 score：旧实现直接给满分 max，修复后必须抛异常
        when(engine.callVision(anyString(), anyString(), anyList(), anyInt()))
                .thenReturn("{\"verdict\":\"OK\",\"comment\":\"看着像对\"}");
        assertThrows(BizException.class, () -> aiService.gradeDrillImages(q, List.of("img"), ""));

        for (String bad : List.of("看不清", "{}", "{\"verdict\":\"WRONG\"}", "{\"verdict\":\"WRONG\",\"score\":\"abc\"}",
                "{\"verdict\":\"MAYBE\",\"score\":2}", "{\"verdict\":\"OK\",\"score\":\"NaN\"}")) {
            when(engine.callVision(anyString(), anyString(), anyList(), anyInt())).thenReturn(bad);
            assertThrows(BizException.class, () -> aiService.gradeDrillImages(q, List.of("img"), ""),
                    "坏输出不应静默给分: " + bad);
        }
    }

    @Test
    void drillImagesReturnsRecognizedAnswerAndNormalizedVerdict() {
        when(engine.callVision(anyString(), anyString(), anyList(), anyInt()))
                .thenReturn("{\"verdict\":\"ok\",\"score\":\"4\",\"recognizedAnswer\":\"ac\",\"comment\":\"选AC\"}");
        q.setQType("choice");
        q.setMaxScore(new BigDecimal("4"));
        Map<String, Object> r = aiService.gradeDrillImages(q, List.of("img"), "");
        assertEquals(4.0, ((Number) r.get("score")).doubleValue(), 1e-9);
        assertEquals("OK", r.get("verdict"));
        assertEquals("AC", r.get("recognizedAnswer"));
    }

    @Test
    void protocolFragmentsIncludeStrictJsonAndRecognizedAnswerRules() {
        Map<String, String> byKey = new java.util.HashMap<>();
        for (PromptDefaults.Def d : PromptDefaults.ALL) byKey.put(d.key(), d.defaultContent());
        assertTrue(byKey.get("frag_proto_drill").contains("recognizedAnswer"), "复现协议须要求输出 recognizedAnswer");
        assertTrue(byKey.get("frag_proto_grade_subjective").contains("重复扣分"), "通用主观题协议须约束不重复扣分");
        assertTrue(byKey.get("frag_proto_grade_english").contains("数字"), "英语协议须明确 score 数字要求");
    }
}
