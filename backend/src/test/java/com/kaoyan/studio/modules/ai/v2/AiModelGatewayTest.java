package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.AiServiceProviderHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 模型网关：唯一入口、上下文信封与脱敏台账、OUTCOME_UNKNOWN 不重放、限流/5xx 有限重试。 */
class AiModelGatewayTest {

    private static final String KEY = "sk-live-SECRET-ABCDEFGHIJKLMNOP";

    private AiServiceProviderHolder holder;
    private AiEngine engine;
    private JdbcTemplate jdbc;
    private AiModelGateway gateway;
    private AiEngine.ProviderConfig cfg;

    @BeforeEach
    void setUp() {
        holder = mock(AiServiceProviderHolder.class);
        engine = mock(AiEngine.class);
        jdbc = mock(JdbcTemplate.class);
        gateway = new AiModelGateway(holder, engine, jdbc, new ContextAssembler());
        cfg = new AiEngine.ProviderConfig(1L, "我的提供商", "https://api.example.com", KEY, "model-x");
        when(holder.activeProviderForUid("u1")).thenReturn(cfg);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
    }

    private AiModelGateway.ModelCallRequest req(String purpose, String idem) {
        return new AiModelGateway.ModelCallRequest("t1", "r1", "s1", "u1", purpose, 1L,
                List.of("TEXT", "JSON"), "PRIVATE", "chat", 7L, "snap1",
                1024, 30000, 1, "low", "NONE", idem,
                "系统提示词", "用户正文", List.of());
    }

    @Test
    void ledgerNeverContainsApiKeyOrPromptBody() {
        when(engine.callRich(any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new AiEngine.RichChatResult("回答正文", null, "stop", false, "model-x"));
        var out = gateway.call(req("CHAT", "idem-1"));
        assertEquals("OK", out.outcome());
        assertTrue(out.ok());
        assertEquals("回答正文", out.content());

        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
        String persisted = Arrays.deepToString(cap.getValue());
        assertFalse(persisted.contains(KEY), "台账不得出现 API Key");
        assertFalse(persisted.contains("系统提示词"), "台账不得出现 prompt 正文");
        assertFalse(persisted.contains("回答正文"), "台账不得出现模型输出正文");
        assertTrue(persisted.contains("CHAT"));
        assertTrue(persisted.contains("OK"));
    }

    @Test
    void unknownOutcomeIsRecordedAndNotRetriedInfinitely() {
        when(engine.callRich(any(), any(), any(), any(), anyBoolean()))
                .thenThrow(new RuntimeException("java.net.http.HttpConnectTimeoutException: Read timed out"));
        assertThrows(BizException.class, () -> gateway.call(req("CHAT", "idem-2")));

        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
        Object[] a = cap.getValue();
        assertEquals("OUTCOME_UNKNOWN", a[14]);
        assertEquals("OUTCOME_UNKNOWN", a[15]);
        verify(engine, times(1)).callRich(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void reusedIdempotencyKeyIsNotReplayed() {
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(Map.of("id", 1L)));
        BizException e = assertThrows(BizException.class, () -> gateway.call(req("CHAT", "idem-3")));
        assertTrue(e.getMessage().contains("幂等键"));
        verify(engine, never()).callRich(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void secretPrivacyAndUnknownPurposeAreRefused() {
        assertThrows(BizException.class, () -> gateway.call(new AiModelGateway.ModelCallRequest(
                "t", null, null, "u1", "CHAT", 1L, List.of("TEXT"), "SECRET", null, null, null,
                null, null, null, null, null, null, "s", "u", List.of())));
        assertThrows(BizException.class, () -> gateway.call(req("ARBITRARY_PROXY", null)));
        verify(engine, never()).callRich(any(), any(), any(), any(), anyBoolean());
    }

    // ==================== 切片 6：统一收口契约 ====================

    @Test
    void everyCallGoesThroughContextEnvelopeWithoutTruncatingLongPrompts() {
        String longSystem = "系统规则".repeat(400) + " 密钥 sk-leaked-SECRET-12345678 结束";
        String longUser = "用户问题".repeat(400);
        AiModelGateway.ModelCallRequest r = new AiModelGateway.ModelCallRequest(
                "t-6", "r-6", "s-6", "u1", "TUTOR", cfg.id(), List.of("TEXT"), "PRIVATE",
                "tutor_write", 9L, null, null, null, 0, null, null, null, longSystem, longUser, List.of());
        when(engine.callRich(any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new AiEngine.RichChatResult("ok", null, "stop", false, "model-x"));

        gateway.call(r);

        ArgumentCaptor<String> sysCap = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> userCap = ArgumentCaptor.forClass(String.class);
        verify(engine).callRich(any(), sysCap.capture(), userCap.capture(), any(), anyBoolean());
        assertEquals(400 * 4 + " 密钥 *** 结束".length(), sysCap.getValue().length(), "长提示词不得被 500 字审计上限截断");
        assertTrue(sysCap.getValue().contains(AuditRedactor.MASK), "疑似密钥必须脱敏");
        assertFalse(sysCap.getValue().contains("sk-leaked"));
        assertEquals(longUser.length(), userCap.getValue().length());

        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
        Object snapshot = cap.getValue()[11];
        assertNotNull(snapshot, "未显式提供上下文快照时，台账必须记录 ContextEnvelope 快照哈希");
        assertEquals(64, String.valueOf(snapshot).length());
    }

    @Test
    void callRichPassesOptionsAndExplicitConfigForBackgroundTasks() {
        AiEngine.ProviderConfig bgCfg = new AiEngine.ProviderConfig(9L, "后台配置", "https://bg.example.com", "sk-bg-123456789", "bg-model");
        AiEngine.RichCallOptions opts = AiEngine.RichCallOptions.structuredFast();
        when(engine.callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class)))
                .thenReturn(new AiEngine.RichChatResult("{\"items\":[]}", "思考", "stop", false, "bg-model"));
        AiModelGateway.ModelCallRequest r = AiModelGateway.legacyRequest("u-bg", "DAILY", bgCfg, "sys", "usr", List.of());

        var out = gateway.callRich(r, opts, bgCfg);

        assertTrue(out.ok());
        assertEquals("{\"items\":[]}", out.content());
        assertEquals("思考", out.reasoning());
        verify(engine).callRich(eq(bgCfg), eq("sys"), eq("usr"), eq(List.of()), eq(false), same(opts));
        verify(holder, never()).activeProviderForUid(any());
    }

    @Test
    void callGradingUsesStrictGradingChannel() {
        AiEngine.RichCallOptions opts = new AiEngine.RichCallOptions(8192, "medium", null, 180, 0.0, 0);
        when(engine.callGradingJson(any(), any(), any(), anyList(), any(AiEngine.RichCallOptions.class)))
                .thenReturn(new AiEngine.RichChatResult("{\"score\":8}", null, "stop", true, "model-x"));
        AiModelGateway.ModelCallRequest r = AiModelGateway.legacyRequest(
                "u1", "GRADE", cfg, "grade-sys", "grade-user", List.of("/uploads/a.png"), true);

        var out = gateway.callGrading(r, opts, cfg);

        assertEquals("{\"score\":8}", out.content());
        assertTrue(out.visionUsed());
        verify(engine).callGradingJson(eq(cfg), eq("grade-sys"), eq("grade-user"), eq(List.of("/uploads/a.png")), same(opts));
        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
        assertTrue(Arrays.deepToString(cap.getValue()).contains("GRADE"));
    }

    @Test
    void callStreamRecordsLedgerAndPropagatesOriginalError() {
        AiModelGateway.ModelCallRequest r = new AiModelGateway.ModelCallRequest(
                "t-s", "42", "write_1", "u1", "TUTOR", cfg.id(), List.of("TEXT"), "PRIVATE",
                null, null, null, null, null, 0, null, null, null, "sys", "usr", List.of());
        when(engine.callRichStream(any(), any(), any(), anyList(), anyBoolean(), any(), any()))
                .thenReturn(new AiEngine.RichChatResult("讲义", "推理", "stop", false, "model-x"));
        var res = gateway.callStream(r, (a, b) -> {}, () -> false, cfg);
        assertEquals("讲义", res.content());
        ArgumentCaptor<Object[]> ok = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), ok.capture());
        assertEquals("TUTOR", ok.getValue()[4]);
        assertEquals("42", ok.getValue()[1]);
        assertEquals("write_1", ok.getValue()[2]);

        reset(jdbc);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        when(engine.callRichStream(any(), any(), any(), anyList(), anyBoolean(), any(), any()))
                .thenThrow(new RuntimeException("上游超时"));
        RuntimeException e = assertThrows(RuntimeException.class, () -> gateway.callStream(r, (a, b) -> {}, () -> false, cfg));
        assertEquals("上游超时", e.getMessage(), "精讲链路保留原异常语义");
        ArgumentCaptor<Object[]> fail = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), fail.capture());
        assertEquals("OUTCOME_UNKNOWN", fail.getValue()[15]);
    }

    @Test
    void streamChatWritesLedgerAndKeepsTokenCallback() {
        AiModelGateway.ModelCallRequest r = AiModelGateway.legacyRequest("u1", "CHAT", cfg, "sys", "usr", List.of());
        doAnswer(inv -> {
            java.util.function.Consumer<String> cb = inv.getArgument(4);
            cb.accept("你");
            cb.accept("好");
            return null;
        }).when(engine).streamChat(any(), any(), any(), anyInt(), any(), any());
        List<String> tokens = new ArrayList<>();
        gateway.streamChat(r, 512, tokens::add, () -> false, cfg);
        assertEquals(List.of("你", "好"), tokens);
        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
        assertEquals("CHAT", cap.getValue()[4]);
        assertEquals("OK", cap.getValue()[15]);
    }

    @Test
    void retryOnlyForRateLimitOrServerWithinBudget() {
        AiModelGateway.ModelCallRequest r = new AiModelGateway.ModelCallRequest(
                "t-r", null, null, "u1", "CHAT", cfg.id(), List.of("TEXT"), "PRIVATE",
                null, null, null, null, null, 2, null, null, null, "sys", "usr", List.of());
        AtomicInteger attempts = new AtomicInteger();
        when(engine.callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class)))
                .thenAnswer(inv -> {
                    if (attempts.incrementAndGet() < 3) throw new RuntimeException("HTTP 503 service unavailable");
                    return new AiEngine.RichChatResult("ok-after-retry", null, "stop", false, "model-x");
                });
        var out = gateway.callRich(r, AiEngine.RichCallOptions.defaults(), cfg);
        assertEquals("ok-after-retry", out.content());
        assertEquals(3, attempts.get(), "5xx 在 retryBudget=2 内共尝试 3 次");

        reset(engine);
        when(engine.callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class)))
                .thenThrow(new RuntimeException("HTTP 400 bad request"));
        RuntimeException be = assertThrows(RuntimeException.class, () -> gateway.callRich(r, AiEngine.RichCallOptions.defaults(), cfg));
        assertEquals("HTTP 400 bad request", be.getMessage(), "4xx 不重试且新入口保留原异常");
        verify(engine, times(1)).callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class));
    }

    @Test
    void providerTestPurposeAndMissingProviderAreRejectedCleanly() {
        AiEngine.ProviderConfig draft = new AiEngine.ProviderConfig(null, "draft", "https://api.example.com", "sk-draft-12345678", "m");
        when(engine.callTextWithConfig(any(), any(), any(), anyInt())).thenReturn("pong");
        var out = gateway.callText(AiModelGateway.legacyRequest("u1", "PROVIDER_TEST", draft, "s", "u", List.of()), 32, draft);
        assertEquals("pong", out.content());
        AiEngine.ProviderConfig noKey = new AiEngine.ProviderConfig(2L, "坏配置", "https://api.example.com", "  ", "m");
        BizException e = assertThrows(BizException.class, () -> gateway.callText(
                AiModelGateway.legacyRequest("u1", "PROVIDER_TEST", noKey, "s", "u", List.of()), 32, noKey));
        assertEquals(AiEngine.NO_PRIVATE_KEY_MSG, e.getMessage());
    }
}
