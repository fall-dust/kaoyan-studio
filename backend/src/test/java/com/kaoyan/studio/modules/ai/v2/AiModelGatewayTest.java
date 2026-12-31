package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.AiService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 模型网关：唯一入口、脱敏台账、OUTCOME_UNKNOWN 与不无限重放。 */
class AiModelGatewayTest {

    private static final String KEY = "sk-live-SECRET-ABCDEFGHIJKLMNOP";

    private AiService aiService;
    private AiEngine engine;
    private JdbcTemplate jdbc;
    private AiModelGateway gateway;
    private AiEngine.ProviderConfig cfg;

    @BeforeEach
    void setUp() {
        aiService = mock(AiService.class);
        engine = mock(AiEngine.class);
        jdbc = mock(JdbcTemplate.class);
        gateway = new AiModelGateway(aiService, engine, jdbc);
        cfg = new AiEngine.ProviderConfig(1L, "我的提供商", "https://api.example.com", KEY, "model-x");
        when(aiService.activeProviderForUid("u1")).thenReturn(cfg);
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
}
