package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.kb.v2.HybridRetriever;
import com.kaoyan.studio.modules.kb.v2.KnowledgeStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 切片 9：全站 Copilot「只解释」与「检索依据」只读模式契约。
 *
 * <p>锁定：注册与别名路由、只读步骤无写能力、纯解释不检索不写库并复用网关与 OUTCOME_UNKNOWN 门禁、
 * 依据检索与笔记草稿共用同一检索口径且权限/开关/降级如实透传。</p>
 */
class CopilotReadModesTest {

    private static final List<String> READ_AUTH = List.of("ai:use", "kb:read");

    // ==================== 路由与计划边界 ====================

    @Test
    void routerRoutesExplainAndEvidenceAliasesAndRejectsUnknownIntent() {
        AiModelGateway gateway = mock(AiModelGateway.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        HybridRetriever retriever = mock(HybridRetriever.class);
        IntentRouter router = new IntentRouter(List.of(
                new CopilotExplainScenario(gateway, jdbc),
                new CopilotEvidenceScenario(retriever)));

        assertEquals("copilot_explain", router.route(null, "只解释").kind());
        assertEquals("copilot_explain", router.route(null, "解释").kind());
        assertEquals("copilot_explain", router.route(null, "explain").kind());
        assertEquals("copilot_evidence", router.route(null, "检索依据").kind());
        assertEquals("copilot_evidence", router.route(null, "查依据").kind());
        assertEquals("copilot_evidence", router.route("copilot_evidence", null).kind());
        assertEquals("copilot_explain", router.route("copilot_explain", "检索依据").kind(), "显式 kind 优先于别名");

        BizException e = assertThrows(BizException.class, () -> router.route(null, "不认识的口令"));
        assertEquals(400, e.getCode());
        assertTrue(e.getMessage().contains("copilot_explain"));
        assertTrue(e.getMessage().contains("copilot_evidence"));
    }

    @Test
    void readOnlyScenariosDeclareOnlyReadSteps() {
        AiModelGateway gateway = mock(AiModelGateway.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        HybridRetriever retriever = mock(HybridRetriever.class);
        CopilotExplainScenario explain = new CopilotExplainScenario(gateway, jdbc);
        CopilotEvidenceScenario evidence = new CopilotEvidenceScenario(retriever);

        assertEquals(1, explain.steps().size());
        assertEquals("explain", explain.steps().get(0).key());
        assertFalse(explain.steps().get(0).write());
        assertEquals(null, explain.steps().get(0).capabilityKey());
        assertEquals(1, evidence.steps().size());
        assertEquals("evidence", evidence.steps().get(0).key());
        assertFalse(evidence.steps().get(0).write());
        assertEquals(AiRunService.SCHEMA_VERSION, explain.schemaVersion());
        assertEquals(AiRunService.SCHEMA_VERSION, evidence.schemaVersion());
    }

    // ==================== 只解释 ====================

    @Test
    void explainSuccessCallsGatewayOnceWithPrivatePromptAndReturnsMarkdown() {
        AiModelGateway gateway = mock(AiModelGateway.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(0);
        when(gateway.call(any())).thenReturn(new AiModelGateway.ModelCallResult(
                "# 讲解\n\nFCFS 先来先服务。", "stop", "mock-model", "mock", 12, false, null, "OK", "trace-1"));

        CopilotExplainScenario scenario = new CopilotExplainScenario(gateway, jdbc);
        AiRunScenario.RunContext ctx = ctx(7L, "alice", "FCFS 与 RR 的区别", Map.of());
        AiRunScenario.StepResult r = scenario.executeReadStep(ctx, scenario.steps().get(0));

        assertEquals("SUCCESS", r.status());
        assertEquals("# 讲解\n\nFCFS 先来先服务。", r.output().get("answerMd"));
        assertEquals("mock-model", r.output().get("model"));
        assertEquals("FCFS 与 RR 的区别", r.output().get("question"));
        assertEquals(Boolean.FALSE, r.output().get("citedKb"), "只解释模式不得声称引用了知识库");

        ArgumentCaptor<AiModelGateway.ModelCallRequest> cap = ArgumentCaptor.forClass(AiModelGateway.ModelCallRequest.class);
        verify(gateway).call(cap.capture());
        AiModelGateway.ModelCallRequest req = cap.getValue();
        assertEquals("COPILOT", req.purpose());
        assertEquals("7", req.runId());
        assertEquals("explain", req.stepId());
        assertEquals("alice", req.uid());
        assertEquals("PRIVATE", req.privacyClass());
        assertEquals("copilot_explain", req.promptKey());
        assertEquals(List.of("TEXT"), req.requiredCapabilities());
        assertEquals("run-7-explain-1", req.idempotencyKey());
        assertTrue(req.systemPrompt().contains("不执行任何写操作"));
        assertTrue(req.userPrompt().contains("FCFS 与 RR 的区别"));
    }

    @Test
    void explainUsesTitleAsFallbackQueryAndFailsWhenBlank() {
        AiModelGateway gateway = mock(AiModelGateway.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(0);
        when(gateway.call(any())).thenReturn(new AiModelGateway.ModelCallResult(
                "解释正文", "stop", "mock-model", "mock", 5, false, null, "OK", "t"));
        CopilotExplainScenario scenario = new CopilotExplainScenario(gateway, jdbc);

        AiRunScenario.StepResult byTitle = scenario.executeReadStep(
                ctx(8L, "alice", null, Map.of("title", "进程调度")), scenario.steps().get(0));
        assertEquals("SUCCESS", byTitle.status());
        assertEquals("进程调度", byTitle.output().get("question"));

        AiModelGateway gateway2 = mock(AiModelGateway.class);
        CopilotExplainScenario scenario2 = new CopilotExplainScenario(gateway2, jdbc);
        AiRunScenario.StepResult blank = scenario2.executeReadStep(
                ctx(9L, "alice", "   ", Map.of()), scenario2.steps().get(0));
        assertEquals("FAILED", blank.status());
        assertNotNull(blank.error());
        verifyNoInteractions(gateway2);
    }

    @Test
    void explainBlocksOutcomeUnknownRetryUnlessUserExplicitlyAllows() {
        AiModelGateway gateway = mock(AiModelGateway.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(Map.of("outcome", "OUTCOME_UNKNOWN")));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        when(gateway.call(any())).thenReturn(new AiModelGateway.ModelCallResult(
                "重试后的解释", "stop", "mock-model", "mock", 5, false, null, "OK", "t"));
        CopilotExplainScenario scenario = new CopilotExplainScenario(gateway, jdbc);

        AiRunScenario.StepResult blocked = scenario.executeReadStep(
                ctx(11L, "alice", "页面置换", Map.of()), scenario.steps().get(0));
        assertEquals("FAILED", blocked.status());
        assertTrue(blocked.error().contains("OUTCOME_UNKNOWN"));
        verifyNoInteractions(gateway);

        AiRunScenario.StepResult allowed = scenario.executeReadStep(
                ctx(11L, "alice", "页面置换", Map.of("allowUnknownRetry", true)), scenario.steps().get(0));
        assertEquals("SUCCESS", allowed.status());
        ArgumentCaptor<AiModelGateway.ModelCallRequest> cap = ArgumentCaptor.forClass(AiModelGateway.ModelCallRequest.class);
        verify(gateway).call(cap.capture());
        assertEquals("run-11-explain-2", cap.getValue().idempotencyKey(), "重试必须递进幂等键，不能沿用旧键");
    }

    @Test
    void explainGatewayFailureReturnsRetryableFailedStepWithRedactedMessage() {
        AiModelGateway gateway = mock(AiModelGateway.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(0);
        when(gateway.call(any())).thenThrow(new BizException(503, "模型服务暂时不可用（CIRCUIT_OPEN），请稍后重试"));
        CopilotExplainScenario scenario = new CopilotExplainScenario(gateway, jdbc);

        AiRunScenario.StepResult failed = scenario.executeReadStep(
                ctx(12L, "alice", "TCP 三次握手", Map.of()), scenario.steps().get(0));
        assertEquals("FAILED", failed.status());
        assertTrue(failed.error().contains("CIRCUIT_OPEN"));
    }

    // ==================== 检索依据 ====================

    @Test
    void evidenceReturnsCitationsAndPassesPermissionAndFlagsToRetriever() {
        HybridRetriever retriever = mock(HybridRetriever.class);
        HybridRetriever.Hit hit = new HybridRetriever.Hit(11L, 22L, 33L, "hash", "进程调度笔记", "FCFS",
                "先来先服务正文", "先来先服务片段", "DOC", null, null, 0.91, 1);
        when(retriever.retrieve(any())).thenReturn(new HybridRetriever.Result(
                KnowledgeStatus.READY, "rid-1", List.of(hit), "local-mysql", null));
        CopilotEvidenceScenario scenario = new CopilotEvidenceScenario(retriever);

        AiRunScenario.StepResult r = scenario.executeReadStep(
                ctx(21L, "alice", "FCFS 特点", Map.of("scope", "ALL")), scenario.steps().get(0));

        assertEquals("SUCCESS", r.status());
        assertEquals("rid-1", r.output().get("retrievalId"));
        assertEquals("READY", r.output().get("knowledgeStatus"));
        assertEquals(Boolean.FALSE, r.output().get("degraded"));
        assertEquals(Boolean.TRUE, r.output().get("hasEvidence"));
        assertEquals("FCFS 特点", r.output().get("query"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> citations = (List<Map<String, Object>>) r.output().get("citations");
        assertEquals(1, citations.size());
        assertEquals("K1", citations.get(0).get("no"));
        assertEquals("进程调度笔记", citations.get(0).get("docTitle"));

        ArgumentCaptor<HybridRetriever.Request> cap = ArgumentCaptor.forClass(HybridRetriever.Request.class);
        verify(retriever).retrieve(cap.capture());
        HybridRetriever.Request req = cap.getValue();
        assertEquals("alice", req.uid());
        assertEquals("FCFS 特点", req.query());
        assertEquals("ALL", req.scope());
        assertEquals(8, req.limit());
        assertTrue(req.knowledgeEnabled());
        assertTrue(req.hasReadPermission(), "账号含 kb:read 时检索请求必须带上读权限");
    }

    @Test
    void evidenceHonorsDisabledKnowledgeAndMissingPermissionAndDegradation() {
        HybridRetriever retriever = mock(HybridRetriever.class);
        when(retriever.retrieve(any())).thenReturn(new HybridRetriever.Result(
                KnowledgeStatus.DEGRADED_LEXICAL, "rid-2",
                List.of(new HybridRetriever.Hit(1L, 2L, 3L, "h", "文档", "节", "正文", "片段", "DOC", null, null, 0.5, 1)),
                "local-mysql", "向量后端不可用，已降级词法检索"));
        CopilotEvidenceScenario scenario = new CopilotEvidenceScenario(retriever);
        AiRunScenario.RunContext ctx = new AiRunScenario.RunContext(22L, "bob", List.of("ai:use"),
                Map.of("query", "混合检索", "knowledgeEnabled", false), Map.of());

        AiRunScenario.StepResult r = scenario.executeReadStep(ctx, scenario.steps().get(0));
        assertEquals("SUCCESS", r.status());
        assertEquals("DEGRADED_LEXICAL", r.output().get("knowledgeStatus"));
        assertEquals(Boolean.TRUE, r.output().get("degraded"));
        assertEquals(Boolean.TRUE, r.output().get("hasEvidence"), "词法降级仍有命中，可标有依据但必须标 degraded");

        ArgumentCaptor<HybridRetriever.Request> cap = ArgumentCaptor.forClass(HybridRetriever.Request.class);
        verify(retriever).retrieve(cap.capture());
        assertFalse(cap.getValue().knowledgeEnabled(), "显式关闭知识库时必须如实透传");
        assertFalse(cap.getValue().hasReadPermission(), "没有 kb:read 权限不得伪造读权限");
    }

    @Test
    void evidenceWithoutHitsReportsNoEvidenceAndBlankQueryFailsWithoutRetrieval() {
        HybridRetriever retriever = mock(HybridRetriever.class);
        when(retriever.retrieve(any())).thenReturn(new HybridRetriever.Result(
                KnowledgeStatus.NO_EVIDENCE, "rid-3", List.of(), "local-mysql", null));
        CopilotEvidenceScenario scenario = new CopilotEvidenceScenario(retriever);

        AiRunScenario.StepResult none = scenario.executeReadStep(
                ctx(23L, "alice", "不存在的主题", Map.of()), scenario.steps().get(0));
        assertEquals("SUCCESS", none.status());
        assertEquals(Boolean.FALSE, none.output().get("hasEvidence"));
        assertEquals("NO_EVIDENCE", none.output().get("knowledgeStatus"));

        HybridRetriever retriever2 = mock(HybridRetriever.class);
        CopilotEvidenceScenario scenario2 = new CopilotEvidenceScenario(retriever2);
        AiRunScenario.StepResult blank = scenario2.executeReadStep(
                ctx(24L, "alice", " ", Map.of()), scenario2.steps().get(0));
        assertEquals("FAILED", blank.status());
        assertNotNull(blank.error());
        verifyNoInteractions(retriever2);
    }

    // ==================== 工具 ====================

    private static AiRunScenario.RunContext ctx(long runId, String uid, String question, Map<String, Object> extra) {
        Map<String, Object> context = new HashMap<>();
        if (question != null) context.put("question", question);
        context.putAll(extra);
        return new AiRunScenario.RunContext(runId, uid, READ_AUTH, context, Map.of());
    }
}
