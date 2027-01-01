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

    // ==================== 切片 7：Provider 级熔断与并发舱 ====================

    @Test
    void bulkheadFullAndCircuitOpenFailFastWithoutCallingProvider() {
        gateway.configureGuardForTest(1, 30, 1, 60_000);
        when(engine.callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class)))
                .thenThrow(new RuntimeException("HTTP 503 service unavailable"));
        RuntimeException err = assertThrows(RuntimeException.class, () -> gateway.callRich(
                AiModelGateway.legacyRequest("u1", "DAILY", cfg, "s", "u", List.of()),
                AiEngine.RichCallOptions.defaults(), cfg));
        assertEquals("HTTP 503 service unavailable", err.getMessage());

        reset(engine);
        BizException open = assertThrows(BizException.class, () -> gateway.callRich(
                AiModelGateway.legacyRequest("u1", "DAILY", cfg, "s", "u", List.of()),
                AiEngine.RichCallOptions.defaults(), cfg));
        assertTrue(open.getMessage().contains("熔断"), "熔断开启后应快速拒绝且不触达上游：" + open.getMessage());
        verify(engine, never()).callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class));

        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, atLeastOnce()).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
        Object[] last = cap.getAllValues().get(cap.getAllValues().size() - 1);
        assertEquals("CIRCUIT_OPEN", last[14]);
        assertEquals("FAILED", last[15]);
        assertEquals(cfg.model(), last[6]);
    }

    @Test
    void bulkheadRejectionIsReportedAndPermitReturnedAfterStreamFinishes() throws Exception {
        gateway.configureGuardForTest(1, 30, 5, 60_000);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> {
            entered.countDown();
            release.await(2, java.util.concurrent.TimeUnit.SECONDS);
            return null;
        }).when(engine).streamChat(any(), any(), any(), anyInt(), any(), any());
        AiModelGateway.ModelCallRequest chatReq = AiModelGateway.legacyRequest("u1", "CHAT", cfg, "s", "u", List.of());
        Thread holder = new Thread(() -> gateway.streamChat(chatReq, 64, t -> {}, () -> false, cfg));
        holder.start();
        try {
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            AiModelGateway.ModelCallRequest dailyReq = AiModelGateway.legacyRequest("u1", "DAILY", cfg, "s", "u", List.of());
            BizException e = assertThrows(BizException.class,
                    () -> gateway.callRich(dailyReq, AiEngine.RichCallOptions.defaults(), cfg));
            assertTrue(e.getMessage().contains("并发调用已满"), e.getMessage());
            verify(engine, never()).callRich(any(), any(), any(), any(), anyBoolean(), any());
            ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
            verify(jdbc, atLeastOnce()).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
            Object[] last = cap.getAllValues().get(cap.getAllValues().size() - 1);
            assertEquals("BULKHEAD_FULL", last[14]);
        } finally {
            release.countDown();
            holder.join(3000);
        }
        when(engine.callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class)))
                .thenReturn(new AiEngine.RichChatResult("ok", null, "stop", false, "model-x"));
        assertTrue(gateway.callRich(AiModelGateway.legacyRequest("u1", "DAILY", cfg, "s", "u", List.of()),
                AiEngine.RichCallOptions.defaults(), cfg).ok());
    }

    @Test
    void streamExceptionReleasesBulkheadPermitForNextCall() {
        gateway.configureGuardForTest(1, 30, 5, 60_000);
        when(engine.callRichStream(any(), any(), any(), anyList(), anyBoolean(), any(), any()))
                .thenThrow(new RuntimeException("connection reset"));
        AiModelGateway.ModelCallRequest r = new AiModelGateway.ModelCallRequest(
                "t-s2", "43", "write_2", "u1", "TUTOR", cfg.id(), List.of("TEXT"), "PRIVATE",
                null, null, null, null, null, 0, null, null, null, "sys", "usr", List.of());
        assertThrows(RuntimeException.class, () -> gateway.callStream(r, (a, b) -> {}, () -> false, cfg));
        doReturn(new AiEngine.RichChatResult("讲义", null, "stop", false, "model-x"))
                .when(engine).callRichStream(any(), any(), any(), anyList(), anyBoolean(), any(), any());
        assertEquals("讲义", gateway.callStream(r, (a, b) -> {}, () -> false, cfg).content(), "流式异常后并发舱许可必须归还");
    }

    @Test
    void circuitOnlyCountsTrippableFailuresAndIgnoresClientErrors() {
        gateway.configureGuardForTest(4, 30, 2, 60_000);
        when(engine.callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class)))
                .thenThrow(new RuntimeException("HTTP 400 bad request"));
        AiModelGateway.ModelCallRequest r = AiModelGateway.legacyRequest("u1", "DAILY", cfg, "s", "u", List.of());
        for (int i = 0; i < 4; i++) {
            assertThrows(RuntimeException.class, () -> gateway.callRich(r, AiEngine.RichCallOptions.defaults(), cfg));
        }
        when(engine.callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class)))
                .thenReturn(new AiEngine.RichChatResult("still-ok", null, "stop", false, "model-x"));
        assertEquals("still-ok", gateway.callRich(r, AiEngine.RichCallOptions.defaults(), cfg).content(),
                "4xx 属于调用方参数错误，不应累计熔断失败");
    }

    @Test
    void crossProviderFallbackIsRefusedByPolicy() {
        AiModelGateway.ModelCallRequest r = new AiModelGateway.ModelCallRequest(
                "t-f", null, null, "u1", "CHAT", cfg.id(), List.of("TEXT"), "PRIVATE",
                null, null, null, null, null, 0, null, "OTHER_PROVIDER", null, "s", "u", List.of());
        BizException e = assertThrows(BizException.class, () -> gateway.call(r));
        assertTrue(e.getMessage().contains("跨提供商"), e.getMessage());
        verify(engine, never()).callRich(any(), any(), any(), any(), anyBoolean());
    }

    // ==================== 切片 10：单次调用墙钟硬超时 ====================

    @Test
    void hardTimeoutMarksOutcomeUnknownAndDoesNotRetry() {
        gateway.configureGuardForTest(4, 100, 5, 60_000);
        gateway.configureTimeoutsForTest(80, 60_000);
        AtomicInteger attempts = new AtomicInteger();
        when(engine.callRich(any(), any(), any(), any(), anyBoolean())).thenAnswer(inv -> {
            attempts.incrementAndGet();
            Thread.sleep(5000);
            return new AiEngine.RichChatResult("never", null, "stop", false, "model-x");
        });
        long t0 = System.currentTimeMillis();
        // req() 自带的 timeoutMs=30000 大于网关上限 80ms，必须被网关上限截断
        BizException e = assertThrows(BizException.class, () -> gateway.call(req("CHAT", "idem-timeout-1")));
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(e.getMessage().contains("OUTCOME_UNKNOWN"), e.getMessage());
        assertTrue(e.getMessage().contains("traceId=t1"), e.getMessage());
        assertTrue(elapsed < 3000, "request.timeoutMs 不能突破网关硬超时上限（80ms 上限应在毫秒级返回，而非等 5s 或按 30000ms 放行）：" + elapsed);
        assertEquals(1, attempts.get(), "超时归类 OUTCOME_UNKNOWN 不得重试（即使 retryBudget=1）");
        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
        assertEquals("OUTCOME_UNKNOWN", cap.getValue()[14]);
        assertEquals("OUTCOME_UNKNOWN", cap.getValue()[15]);
    }

    @Test
    void requestTimeoutMsCanOnlyShortenTheGatewayCeiling() {
        gateway.configureTimeoutsForTest(5000, 60_000);
        when(engine.callRich(any(), any(), any(), any(), anyBoolean(), any(AiEngine.RichCallOptions.class)))
                .thenAnswer(inv -> {
                    Thread.sleep(4000);
                    return new AiEngine.RichChatResult("late", null, "stop", false, "model-x");
                });
        AiModelGateway.ModelCallRequest shortReq = new AiModelGateway.ModelCallRequest(
                "t-short", null, null, "u1", "CHAT", cfg.id(), List.of("TEXT"), "PRIVATE",
                null, null, null, null, 60, 0, null, null, null, "sys", "usr", List.of());
        long t0 = System.currentTimeMillis();
        BizException e = assertThrows(BizException.class,
                () -> gateway.callRich(shortReq, AiEngine.RichCallOptions.defaults(), cfg));
        assertTrue(e.getMessage().contains("超时"), e.getMessage());
        assertTrue(e.getMessage().contains("硬超时 60ms"), e.getMessage());
        assertTrue(System.currentTimeMillis() - t0 < 2500, "单次请求的超时上限应生效");
    }

    @Test
    void streamHardTimeoutMarksOutcomeUnknownAndReleasesBulkheadPermit() {
        gateway.configureGuardForTest(1, 30, 5, 60_000);
        gateway.configureTimeoutsForTest(30000, 80);
        AtomicInteger attempts = new AtomicInteger();
        when(engine.callRichStream(any(), any(), any(), anyList(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> {
                    attempts.incrementAndGet();
                    Thread.sleep(5000);
                    return new AiEngine.RichChatResult("x", null, "stop", false, "model-x");
                });
        AiModelGateway.ModelCallRequest r = new AiModelGateway.ModelCallRequest(
                "t-st", "44", "write_3", "u1", "TUTOR", cfg.id(), List.of("TEXT"), "PRIVATE",
                null, null, null, null, null, 0, null, null, null, "sys", "usr", List.of());
        long t0 = System.currentTimeMillis();
        BizException e = assertThrows(BizException.class,
                () -> gateway.callStream(r, (a, b) -> {}, () -> false, cfg));
        assertTrue(e.getMessage().contains("流式调用超时"), e.getMessage());
        assertTrue(e.getMessage().contains("OUTCOME_UNKNOWN"), e.getMessage());
        assertTrue(System.currentTimeMillis() - t0 < 2500);
        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
        assertEquals("OUTCOME_UNKNOWN", cap.getValue()[15]);
        assertEquals(1, attempts.get(), "超时不得自动重放");
        doReturn(new AiEngine.RichChatResult("讲义", null, "stop", false, "model-x"))
                .when(engine).callRichStream(any(), any(), any(), anyList(), anyBoolean(), any(), any());
        assertEquals("讲义", gateway.callStream(r, (a, b) -> {}, () -> false, cfg).content(),
                "流式硬超时后并发舱许可必须归还");
    }

    @Test
    void streamChatHardTimeoutMarksOutcomeUnknownAndReleasesBulkheadPermit() {
        gateway.configureGuardForTest(1, 30, 5, 60_000);
        gateway.configureTimeoutsForTest(30000, 80);
        doAnswer(inv -> {
            Thread.sleep(5000);
            return null;
        }).when(engine).streamChat(any(), any(), any(), anyInt(), any(), any());
        AiModelGateway.ModelCallRequest chatReq = AiModelGateway.legacyRequest("u1", "CHAT", cfg, "s", "u", List.of());
        long t0 = System.currentTimeMillis();
        BizException e = assertThrows(BizException.class,
                () -> gateway.streamChat(chatReq, 256, t -> {}, () -> false, cfg));
        assertTrue(e.getMessage().contains("流式调用超时"), e.getMessage());
        assertTrue(System.currentTimeMillis() - t0 < 2500);
        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO studio_ai_model_call_ledger"), cap.capture());
        assertEquals("OUTCOME_UNKNOWN", cap.getValue()[15]);
        doNothing().when(engine).streamChat(any(), any(), any(), anyInt(), any(), any());
        assertDoesNotThrow(() -> gateway.streamChat(chatReq, 256, t -> {}, () -> false, cfg),
                "对话流硬超时后并发舱许可必须归还");
    }
}
