package com.kaoyan.studio.modules.ai.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.TutorService;
import com.kaoyan.studio.modules.ai.capability.Capability;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.ai.v2.CapabilitySchemaValidator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * 切片 11：全站 Copilot「执行操作」与「发起后台任务」模式契约。
 *
 * <p>锁定：别名路由、动态写能力白名单/权限/参数护栏、题目关联只取页面上下文、
 * tutor.start 需 L2 确认且 1 题走单题精讲 / 多题走批量精讲、后台任务场景不调用模型也不采信模型 ID。</p>
 */
class CopilotActionModesTest {

    private static final List<String> AUTH = List.of("ai:use", "study:self", "kb:write", "ai:memory");
    private static final ObjectMapper OM = new ObjectMapper();

    private static Map<String, String> schema(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static Capability cap(String key, String title, List<String> perms, int risk, Map<String, String> params) {
        return new Capability(key, title, title + "说明", perms, risk, params, a -> Map.of("data", Map.of()), null);
    }

    private static CapabilityRegistry mockRegistry() {
        CapabilityRegistry registry = mock(CapabilityRegistry.class);
        Map<String, Capability> caps = new HashMap<>();
        caps.put("note.create.confirmed", cap("note.create.confirmed", "保存 AI 笔记草稿（需确认）",
                List.of("study:self"), 2, schema("title", "string", "contentMd", "string!", "questionIds", "array!")));
        caps.put("note.update", cap("note.update", "修改笔记",
                List.of("study:self"), 1, schema("id", "number!", "title", "string", "contentMd", "string", "questionIds", "array")));
        caps.put("kb.doc.create", cap("kb.doc.create", "新建知识文档",
                List.of("kb:write"), 1, schema("title", "string!", "contentMd", "string!")));
        caps.put("memory.remember", cap("memory.remember", "记住这件事",
                List.of("ai:memory"), 1, schema("content", "string!", "kind", "string")));
        when(registry.find(anyString())).thenAnswer(inv -> caps.get(inv.getArgument(0)));
        return registry;
    }

    private static JdbcTemplate mockJdbc() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(0);
        return jdbc;
    }

    private static AiModelGateway gatewayReturning(String json) {
        AiModelGateway gateway = mock(AiModelGateway.class);
        when(gateway.call(any())).thenReturn(new AiModelGateway.ModelCallResult(
                json, "stop", "mock-model", "mock-provider", 10, false, null, "OK", "t-1"));
        return gateway;
    }

    private static AiRunScenario.RunContext ctx(long runId, String query, Map<String, Object> extra) {
        return ctx(runId, query, extra, AUTH);
    }

    private static AiRunScenario.RunContext ctx(long runId, String query, Map<String, Object> extra, List<String> auth) {
        Map<String, Object> context = new LinkedHashMap<>();
        if (query != null) context.put("question", query);
        if (extra != null) context.putAll(extra);
        return new AiRunScenario.RunContext(runId, "alice", auth, context, new LinkedHashMap<>());
    }

    private static CopilotActionScenario actionScenario(AiModelGateway gateway, JdbcTemplate jdbc, CapabilityRegistry registry) {
        PlanValidator validator = new PlanValidator(registry, new CapabilitySchemaValidator(OM));
        return new CopilotActionScenario(gateway, jdbc, OM, registry, validator);
    }

    // ==================== 路由与计划边界 ====================

    @Test
    void routerRoutesActionAndBackgroundTaskAliases() {
        IntentRouter router = new IntentRouter(List.of(
                new CopilotActionScenario(mock(AiModelGateway.class), mock(JdbcTemplate.class), OM, mockRegistry(),
                        new PlanValidator(mockRegistry(), new CapabilitySchemaValidator(OM))),
                new CopilotBackgroundTaskScenario()));
        assertEquals(CopilotActionScenario.KIND, router.route(null, "执行操作").kind());
        assertEquals(CopilotActionScenario.KIND, router.route(null, "action").kind());
        assertEquals(CopilotActionScenario.KIND, router.route(CopilotActionScenario.KIND, null).kind());
        assertEquals(CopilotBackgroundTaskScenario.KIND, router.route(null, "发起后台任务").kind());
        assertEquals(CopilotBackgroundTaskScenario.KIND, router.route(null, "后台任务").kind());
        assertEquals(CopilotBackgroundTaskScenario.KIND, router.route(CopilotBackgroundTaskScenario.KIND, null).kind());
    }

    @Test
    void actionScenarioDeclaresDynamicWhitelistAndBackgroundScenarioUsesStaticTutorStart() {
        CapabilityRegistry registry = mockRegistry();
        CopilotActionScenario action = actionScenario(mock(AiModelGateway.class), mockJdbc(), registry);
        assertEquals(2, action.steps().size());
        assertFalse(action.steps().get(0).write());
        assertEquals("plan", action.steps().get(0).key());
        assertTrue(action.steps().get(1).write());
        assertNull(action.steps().get(1).capabilityKey(), "执行操作为动态能力写步骤");
        assertTrue(action.allowedDynamicCapabilities().contains("note.create.confirmed"));
        assertTrue(action.allowedDynamicCapabilities().contains("note.update"));
        assertTrue(action.allowedDynamicCapabilities().contains("kb.doc.create"));
        assertTrue(action.allowedDynamicCapabilities().contains("memory.remember"));
        assertEquals(4, action.allowedDynamicCapabilities().size());
        assertEquals(AiRunService.SCHEMA_VERSION, action.schemaVersion());

        CopilotBackgroundTaskScenario bg = new CopilotBackgroundTaskScenario();
        assertEquals(2, bg.steps().size());
        assertEquals("prepare", bg.steps().get(0).key());
        assertFalse(bg.steps().get(0).write());
        assertEquals("start", bg.steps().get(1).key());
        assertTrue(bg.steps().get(1).write());
        assertEquals("tutor.start", bg.steps().get(1).capabilityKey());
    }

    // ==================== 执行操作：模型规划 + 服务端护栏 ====================

    @Test
    void actionPlanExtractsAllowlistedOperationAndForcesContextQuestionIds() {
        String modelJson = "```json\n{\"operation\":\"note.create.confirmed\",\"args\":{"
                + "\"title\":\"进程调度笔记\",\"contentMd\":\"FCFS 先来先服务\",\"questionIds\":[999]},"
                + "\"summary\":\"保存一篇进程调度笔记\"}\n```";
        AiModelGateway gateway = gatewayReturning(modelJson);
        JdbcTemplate jdbc = mockJdbc();
        CapabilityRegistry registry = mockRegistry();
        CopilotActionScenario scenario = actionScenario(gateway, jdbc, registry);
        AiRunScenario.StepResult r = scenario.executeReadStep(
                ctx(7L, "把这段内容保存为笔记：FCFS 先来先服务", Map.of("questionIds", List.of(101, 102))),
                scenario.steps().get(0));
        assertEquals("SUCCESS", r.status(), r.error());
        assertEquals("note.create.confirmed", r.output().get("capabilityKey"));
        assertEquals("保存一篇进程调度笔记", r.output().get("summary"));
        @SuppressWarnings("unchecked")
        Map<String, Object> args = (Map<String, Object>) r.output().get("args");
        assertEquals("进程调度笔记", args.get("title"));
        assertEquals("FCFS 先来先服务", args.get("contentMd"));
        assertEquals(List.of(101L, 102L), args.get("questionIds"), "题目关联只取页面上下文，不得采信模型生成的 999");

        ArgumentCaptor<AiModelGateway.ModelCallRequest> cap = ArgumentCaptor.forClass(AiModelGateway.ModelCallRequest.class);
        verify(gateway).call(cap.capture());
        AiModelGateway.ModelCallRequest req = cap.getValue();
        assertEquals("COPILOT", req.purpose());
        assertEquals("PRIVATE", req.privacyClass());
        assertEquals(CopilotActionScenario.PROMPT_KEY, req.promptKey());
        assertEquals("plan", req.stepId());
        assertEquals("run-7-plan-1", req.idempotencyKey());
        assertEquals(0, req.retryBudget());
        assertTrue(req.requiredCapabilities().contains("JSON"));
        assertTrue(req.userPrompt().contains("保存 AI 笔记草稿（需确认）"));

        // 上游输出解析真实能力键与执行参数
        AiRunScenario.RunContext downstream = new AiRunScenario.RunContext(7L, "alice", AUTH, Map.of(),
                Map.of("plan", r.output()));
        assertEquals("note.create.confirmed", scenario.resolveWriteCapability(downstream, scenario.steps().get(1)));
        assertEquals(args, scenario.buildWriteArgs(downstream, scenario.steps().get(1)));
    }

    @Test
    void actionPlanNormalizesNumericStringsAndBooleans() {
        String modelJson = "{\"operation\":\"note.update\",\"args\":{"
                + "\"id\":\"35\",\"title\":\"新标题\",\"questionIds\":[\"101\",102]},\"summary\":\"改标题\"}";
        CopilotActionScenario scenario = actionScenario(gatewayReturning(modelJson), mockJdbc(), mockRegistry());
        AiRunScenario.StepResult r = scenario.executeReadStep(
                ctx(8L, "把笔记 35 的标题改成 新标题，并关联题目 101、102", Map.of()), scenario.steps().get(0));
        assertEquals("SUCCESS", r.status(), r.error());
        @SuppressWarnings("unchecked")
        Map<String, Object> args = (Map<String, Object>) r.output().get("args");
        assertEquals(35L, args.get("id"));
        assertEquals(List.of(101L, 102L), args.get("questionIds"));
    }

    @Test
    void actionPlanRejectsNonAllowlistedOperation() {
        String modelJson = "{\"operation\":\"share.publish\",\"args\":{\"id\":1},\"summary\":\"发布共享包\"}";
        AiModelGateway gateway = gatewayReturning(modelJson);
        CopilotActionScenario scenario = actionScenario(gateway, mockJdbc(), mockRegistry());
        AiRunScenario.StepResult r = scenario.executeReadStep(
                ctx(9L, "帮我发布共享包", Map.of()), scenario.steps().get(0));
        assertEquals("FAILED", r.status());
        assertTrue(r.error().contains("不支持该操作"), r.error());
        assertTrue(r.error().contains("share.publish"), r.error());
    }

    @Test
    void actionPlanRejectsMissingArgsOverlongContentAndMissingContextQuestions() {
        CopilotActionScenario missing = actionScenario(gatewayReturning(
                "{\"operation\":\"note.create.confirmed\",\"args\":{\"title\":\"t\"}}"), mockJdbc(), mockRegistry());
        AiRunScenario.StepResult r1 = missing.executeReadStep(
                ctx(10L, "保存笔记", Map.of("questionIds", List.of(1))), missing.steps().get(0));
        assertEquals("FAILED", r1.status());
        assertTrue(r1.error().contains("contentMd"), r1.error());

        String longContent = "字".repeat(1901);
        String longJson = "{\"operation\":\"note.create.confirmed\",\"args\":{\"contentMd\":\"" + longContent + "\"}}";
        CopilotActionScenario tooLong = actionScenario(gatewayReturning(longJson), mockJdbc(), mockRegistry());
        AiRunScenario.StepResult r2 = tooLong.executeReadStep(
                ctx(11L, "保存长笔记", Map.of("questionIds", List.of(1))), tooLong.steps().get(0));
        assertEquals("FAILED", r2.status());
        assertTrue(r2.error().contains("1900"), r2.error());

        CopilotActionScenario noQid = actionScenario(gatewayReturning(
                "{\"operation\":\"note.create.confirmed\",\"args\":{\"contentMd\":\"正文\"}}"), mockJdbc(), mockRegistry());
        AiRunScenario.StepResult r3 = noQid.executeReadStep(
                ctx(12L, "保存笔记", Map.of()), noQid.steps().get(0));
        assertEquals("FAILED", r3.status());
        assertTrue(r3.error().contains("页面上下文题目"), r3.error());
    }

    @Test
    void actionPlanHonorsCurrentAccountPermission() {
        CopilotActionScenario scenario = actionScenario(gatewayReturning(
                "{\"operation\":\"note.update\",\"args\":{\"id\":5,\"title\":\"改标题\"}}"), mockJdbc(), mockRegistry());
        AiRunScenario.StepResult r = scenario.executeReadStep(
                ctx(13L, "修改笔记 5 标题", Map.of(), List.of("ai:use")), scenario.steps().get(0));
        assertEquals("FAILED", r.status());
        assertTrue(r.error().contains("权限"), r.error());
    }

    @Test
    void actionPlanRejectsInvalidJsonAndBlankInstructionWithoutCallingGateway() {
        JdbcTemplate jdbc = mockJdbc();
        AiModelGateway g1 = gatewayReturning("这不是 JSON");
        CopilotActionScenario scenario = actionScenario(g1, jdbc, mockRegistry());
        AiRunScenario.StepResult bad = scenario.executeReadStep(
                ctx(14L, "保存一条笔记", Map.of("questionIds", List.of(1))), scenario.steps().get(0));
        assertEquals("FAILED", bad.status());
        assertTrue(bad.error().contains("合法 JSON"), bad.error());

        AiModelGateway g2 = mock(AiModelGateway.class);
        CopilotActionScenario blank = actionScenario(g2, jdbc, mockRegistry());
        AiRunScenario.StepResult r2 = blank.executeReadStep(ctx(15L, "   ", Map.of()), blank.steps().get(0));
        assertEquals("FAILED", r2.status());
        verifyNoInteractions(g2);
    }

    @Test
    void actionPlanBlocksOutcomeUnknownRetryUnlessExplicitlyAllowed() {
        AiModelGateway gateway = gatewayReturning(
                "{\"operation\":\"memory.remember\",\"args\":{\"content\":\"我更容易在晚上集中注意力\"},\"summary\":\"记住作息偏好\"}");
        JdbcTemplate jdbc = mockJdbc();
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(Map.of("outcome", "OUTCOME_UNKNOWN")));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        CopilotActionScenario scenario = actionScenario(gateway, jdbc, mockRegistry());
        AiRunScenario.StepResult blocked = scenario.executeReadStep(
                ctx(16L, "记住我晚上效率更高", Map.of()), scenario.steps().get(0));
        assertEquals("FAILED", blocked.status());
        assertTrue(blocked.error().contains("OUTCOME_UNKNOWN"), blocked.error());
        verifyNoInteractions(gateway);

        AiRunScenario.StepResult allowed = scenario.executeReadStep(
                ctx(16L, "记住我晚上效率更高", Map.of("allowUnknownRetry", true)), scenario.steps().get(0));
        assertEquals("SUCCESS", allowed.status(), allowed.error());
    }

    // ==================== 发起后台任务 ====================

    @Test
    void backgroundTaskPreparesFromContextQuestionIdsAndFeedback() {
        CopilotBackgroundTaskScenario scenario = new CopilotBackgroundTaskScenario();
        AiRunScenario.RunContext ctx = ctx(20L, "重点讲解时间片轮转", Map.of("questionIds", List.of(11, "12", 11)));
        AiRunScenario.StepResult r = scenario.executeReadStep(ctx, scenario.steps().get(0));
        assertEquals("SUCCESS", r.status(), r.error());
        assertEquals(List.of(11L, 12L), r.output().get("questionIds"));
        assertEquals(2, r.output().get("count"));
        assertEquals("batch", r.output().get("taskType"));
        assertEquals("重点讲解时间片轮转", r.output().get("feedback"));

        AiRunScenario.RunContext downstream = new AiRunScenario.RunContext(20L, "alice", AUTH, ctx.context(),
                Map.of("prepare", r.output()));
        Map<String, Object> args = scenario.buildWriteArgs(downstream, scenario.steps().get(1));
        assertEquals(List.of(11L, 12L), args.get("questionIds"));
        assertEquals("重点讲解时间片轮转", args.get("feedback"));
    }

    @Test
    void backgroundTaskRejectsMissingOrTooManyQuestionIds() {
        CopilotBackgroundTaskScenario scenario = new CopilotBackgroundTaskScenario();
        AiRunScenario.StepResult none = scenario.executeReadStep(
                ctx(21L, "帮我精讲", Map.of()), scenario.steps().get(0));
        assertEquals("FAILED", none.status());
        assertTrue(none.error().contains("至少一道"), none.error());

        List<Integer> tooMany = new java.util.ArrayList<>();
        for (int i = 1; i <= 51; i++) tooMany.add(i);
        AiRunScenario.StepResult over = scenario.executeReadStep(
                ctx(22L, "", Map.of("questionIds", tooMany)), scenario.steps().get(0));
        assertEquals("FAILED", over.status());
        assertTrue(over.error().contains("50"), over.error());
    }

    @Test
    void tutorStartCapabilityRequiresConfirmAndDelegatesSingleOrBatch() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CapabilityRegistry registry = new CapabilityRegistry(jdbc,
                mock(com.kaoyan.studio.modules.bank.QuestionService.class),
                mock(com.kaoyan.studio.modules.note.NoteService.class),
                mock(com.kaoyan.studio.modules.subsystem.SubsystemService.class),
                mock(com.kaoyan.studio.modules.kb.KbService.class),
                mock(com.kaoyan.studio.modules.kb.KbIndexService.class),
                mock(com.kaoyan.studio.modules.kb.KbSearchService.class),
                mock(com.kaoyan.studio.modules.kb.KbSourceExtractor.class),
                mock(com.kaoyan.studio.modules.ai.MemoryService.class),
                mock(com.kaoyan.studio.modules.governance.SharePackService.class),
                mock(com.kaoyan.studio.security.OwnershipGuard.class),
                mock(com.kaoyan.studio.modules.undo.UndoService.class));
        TutorService tutor = mock(TutorService.class);
        registry.setTutorService(tutor);
        Capability cap = registry.find("tutor.start");
        assertNotNull(cap);
        assertTrue(cap.needConfirm(), "发起后台任务必须经 L2 用户确认");
        assertEquals(2, cap.risk());
        assertTrue(cap.perms().contains("ai:use"));
        assertTrue(cap.params().containsKey("questionIds"));

        Map<String, Object> preview = cap.reviewer().review(Map.of("questionIds", List.of(11L, 12L)));
        assertTrue(String.valueOf(preview.get("summary")).contains("2 道题"), String.valueOf(preview.get("summary")));
        assertEquals(1, registry.find("tutor.start").reviewer().review(Map.of("questionIds", List.of(11L))).get("count"));

        when(tutor.startRun(eq(11L), any())).thenReturn(Map.of("runId", 77, "state", "RUNNING"));
        Object single = cap.executor().execute(Map.of("questionIds", List.of(11L), "feedback", "重点讲调度"));
        assertEquals(77, ((Map<?, ?>) single).get("runId"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> bodyCap = ArgumentCaptor.forClass(Map.class);
        verify(tutor).startRun(eq(11L), bodyCap.capture());
        assertEquals("重点讲调度", bodyCap.getValue().get("feedback"));

        when(tutor.startBatch(any())).thenReturn(Map.of("id", 88, "state", "RUNNING"));
        Object batch = cap.executor().execute(Map.of("questionIds", List.of(11L, 12L), "feedback", "批量", "force", true));
        assertEquals(88, ((Map<?, ?>) batch).get("id"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> batchCap = ArgumentCaptor.forClass(Map.class);
        verify(tutor).startBatch(batchCap.capture());
        assertEquals(List.of(11L, 12L), batchCap.getValue().get("questionIds"));
        assertEquals(Boolean.TRUE, batchCap.getValue().get("force"));

        assertThrows(com.kaoyan.studio.common.BizException.class,
                () -> cap.executor().execute(Map.of("questionIds", List.of())));
    }
}
