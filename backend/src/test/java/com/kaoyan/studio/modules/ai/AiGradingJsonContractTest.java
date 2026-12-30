package com.kaoyan.studio.modules.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.mapper.AiProviderMapper;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.bank.entity.Question;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * AI 判卷 JSON / score 解析契约（统一走 JSON mode 通道 callGradingJson）：
 * - 主观题 score 必须是合法有限数字（兼容字符串数字），夹取 [0,maxScore]；坏输出一律抛 BizException，绝不静默给 0 或满分；
 * - 客观识图 recognizedAnswer：选择题规范化大写字母，填空题保留原始大小写与 LaTeX 反斜杠，blanks 数组原序透传给程序按空判分；
 * - 模型正文为空（含思考耗尽 finish_reason=length）抛 BizException，不带入解析或给分。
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

    private void stubJson(String json) {
        when(engine.callGradingJson(anyString(), anyString(), anyList(), any(AiEngine.RichCallOptions.class)))
                .thenAnswer(inv -> {
                    List<String> imgs = inv.getArgument(2);
                    return new AiEngine.RichChatResult(json, "", "stop", imgs != null && !imgs.isEmpty(), "mock-model");
                });
    }

    @Test
    void subjectiveNumericStringScoreMustBeParsedNotZero() {
        stubJson("{\"score\":\"7.5\",\"comment\":\"部分对\"}");
        Map<String, Object> r = aiService.gradeSubjective(q, "7/12", false);
        assertEquals(7.5, ((Number) r.get("score")).doubleValue(), 1e-9);
        assertEquals(10.0, ((Number) r.get("maxScore")).doubleValue(), 1e-9);
        assertEquals(false, r.get("isOk"));
        verify(engine, never()).callText(anyString(), anyString(), anyInt());
    }

    @Test
    void subjectiveJsonWithSurroundingProseAndFenceParsesAndClamps() {
        stubJson("下面是判分结果：```json\n{\"score\":25,\"isOk\":false}\n``` 以上。");
        Map<String, Object> r = aiService.gradeSubjective(q, "7/12", false);
        assertEquals(10.0, ((Number) r.get("score")).doubleValue(), 1e-9);
        assertEquals(true, r.get("isOk"));

        stubJson("{\"score\":-3}");
        Map<String, Object> r2 = aiService.gradeSubjective(q, "abc", false);
        assertEquals(0.0, ((Number) r2.get("score")).doubleValue(), 1e-9);
        assertEquals(false, r2.get("isOk"));
    }

    @Test
    void subjectiveNonJsonOrMissingOrBadScoreThrowsBizException() {
        for (String bad : List.of("无法判分，图片太模糊", "{}", "{\"comment\":\"漏分数\"}", "{\"score\":\"abc\"}",
                "{\"score\":null}", "{\"score\":\"NaN\"}", "{\"score\":true}", "[1,2,3]", "[]")) {
            stubJson(bad);
            assertThrows(BizException.class, () -> aiService.gradeSubjective(q, "7/12", false),
                    "坏输出不应静默给分: " + bad);
        }
        verify(engine, never()).callText(anyString(), anyString(), anyInt());
    }

    @Test
    void subjectiveVisionPathUsesJsonModeWithVisionOptions() {
        stubJson("{\"score\":\"8\"}");
        Map<String, Object> r = aiService.gradeSubjective(q, "", false, List.of("/uploads/a.jpg"));
        assertEquals(8.0, ((Number) r.get("score")).doubleValue(), 1e-9);
        verify(engine, never()).callVision(anyString(), anyString(), anyList(), anyInt());
        ArgumentCaptor<AiEngine.RichCallOptions> cap = ArgumentCaptor.forClass(AiEngine.RichCallOptions.class);
        verify(engine).callGradingJson(anyString(), anyString(), eq(List.of("/uploads/a.jpg")), cap.capture());
        assertEquals(8192, cap.getValue().maxTokens());
        assertEquals("medium", cap.getValue().reasoningEffort());
        assertEquals(Integer.valueOf(0), cap.getValue().maxContinueRounds());
    }

    @Test
    void subjectiveEmptyContentOnLengthFinishThrowsClearBizException() {
        when(engine.callGradingJson(anyString(), anyString(), anyList(), any(AiEngine.RichCallOptions.class)))
                .thenReturn(new AiEngine.RichChatResult("", "很长思考", "length", false, "mock"));
        BizException ex = assertThrows(BizException.class, () -> aiService.gradeSubjective(q, "7/12", false));
        assertTrue(String.valueOf(ex.getMessage()).contains("未记分") || String.valueOf(ex.getMessage()).contains("未产出"));
    }

    @Test
    void drillImagesMissingScoreNeverGivesFullOrZero() {
        // verdict=OK 但无 score：协议仍要求 JSON 带合法 score 字段，坏输出一律报错
        stubJson("{\"verdict\":\"OK\",\"comment\":\"看着像对\"}");
        assertThrows(BizException.class, () -> aiService.gradeDrillImages(q, List.of("/uploads/img.jpg"), ""));

        for (String bad : List.of("看不清", "{}", "{\"verdict\":\"WRONG\"}", "{\"verdict\":\"WRONG\",\"score\":\"abc\"}",
                "{\"verdict\":\"MAYBE\",\"score\":2}", "{\"verdict\":\"OK\",\"score\":\"NaN\"}")) {
            stubJson(bad);
            assertThrows(BizException.class, () -> aiService.gradeDrillImages(q, List.of("/uploads/img.jpg"), ""),
                    "坏输出不应静默给分: " + bad);
        }
        verify(engine, never()).callVision(anyString(), anyString(), anyList(), anyInt());
    }

    @Test
    void drillImagesChoiceNormalizesLettersAndUsesLowReasoningOptions() {
        stubJson("{\"verdict\":\"ok\",\"score\":\"4\",\"recognizedAnswer\":\"ac\",\"comment\":\"选AC\"}");
        q.setQType("choice");
        q.setMaxScore(new BigDecimal("4"));
        Map<String, Object> r = aiService.gradeDrillImages(q, List.of("/uploads/a.jpg"), "");
        assertEquals("OK", r.get("verdict"));
        assertEquals("AC", r.get("recognizedAnswer"));
        ArgumentCaptor<AiEngine.RichCallOptions> cap = ArgumentCaptor.forClass(AiEngine.RichCallOptions.class);
        verify(engine).callGradingJson(anyString(), anyString(), anyList(), cap.capture());
        assertEquals(4096, cap.getValue().maxTokens());
        assertEquals("low", cap.getValue().reasoningEffort());
        assertEquals(Integer.valueOf(90), cap.getValue().timeoutSeconds());
    }

    @Test
    void drillImagesFillPreservesLatexCaseAndPassesBlanksArray() {
        // 填空识别绝不能把 \frac / 变量 x 大写成 \FRAC / X；blanks 数组保留位置顺序供 gradeFill 使用
        stubJson("{\"verdict\":\"OK\",\"score\":4,\"maxScore\":10,\"recognizedAnswer\":\"x\",\"blanks\":[\"x\",\"\\\\frac{7}{12}\",\"\"],\"comment\":\"ok\"}");
        q.setQType("fill");
        Map<String, Object> r = aiService.gradeDrillImages(q, List.of("/uploads/f.jpg"), "");
        assertEquals("x", r.get("recognizedAnswer"), "填空 recognizedAnswer 不得大写化");
        assertTrue(r.get("blanks") instanceof List<?> list && list.size() == 3
                && "x".equals(list.get(0)) && "\\frac{7}{12}".equals(list.get(1)) && "".equals(list.get(2)));
    }

    @Test
    void protocolFragmentsIncludeStrictJsonAndRecognizedAnswerRules() {
        Map<String, String> byKey = new java.util.HashMap<>();
        for (PromptDefaults.Def d : PromptDefaults.ALL) byKey.put(d.key(), d.defaultContent());
        assertTrue(byKey.get("frag_proto_drill").contains("recognizedAnswer"), "复现协议须要求输出 recognizedAnswer");
        assertTrue(byKey.get("frag_proto_drill").contains("blanks"), "复现协议须要求填空输出 blanks 数组");
        assertTrue(byKey.get("frag_proto_grade_subjective").contains("重复扣分"), "通用主观题协议须约束不重复扣分");
        assertTrue(byKey.get("frag_proto_grade_english").contains("数字"), "英语协议须明确 score 数字要求");
    }
}
