package com.kaoyan.studio.modules.ai.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.AiService;
import com.kaoyan.studio.modules.ai.MemoryService;
import com.kaoyan.studio.modules.ai.TutorService;
import com.kaoyan.studio.modules.ai.capability.CapabilityExecutor;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import com.kaoyan.studio.modules.ai.v2.ActionIntentService;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.ai.v2.CapabilitySchemaValidator;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.daily.DailyService;
import com.kaoyan.studio.modules.governance.SharePackService;
import com.kaoyan.studio.modules.kb.KbIndexService;
import com.kaoyan.studio.modules.kb.KbSearchService;
import com.kaoyan.studio.modules.kb.KbService;
import com.kaoyan.studio.modules.kb.KbSourceExtractor;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import com.kaoyan.studio.modules.kb.v2.HybridRetriever;
import com.kaoyan.studio.modules.kb.v2.LocalVectorIndexGateway;
import com.kaoyan.studio.modules.kb.v2.VectorIndexGatewayRouter;
import com.kaoyan.studio.modules.note.NoteService;
import com.kaoyan.studio.modules.ops.BackgroundTaskService;
import com.kaoyan.studio.modules.subsystem.SubsystemService;
import com.kaoyan.studio.modules.undo.UndoService;
import com.kaoyan.studio.security.OwnershipGuard;
import com.kaoyan.studio.security.PermissionCatalog;
import com.kaoyan.studio.security.StudioPrincipal;
import com.kaoyan.studio.security.StudioUserDetailsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 切片 3 持久化 AI 运行时契约测试（真实 MySQL 13307 沙箱 + 真实 CapabilityExecutor / ActionIntent / NoteService / 模型网关台账）。
 *
 * <p>覆盖完成标准：Copilot「查依据 → 生成笔记草稿 → 确认保存 → 查看结果」全链路、取消补偿（无副作用完全回退 /
 * 已有写入明确 PARTIAL 不假报撤回）、重试三态区分（从未执行 / FAILED / OUTCOME_UNKNOWN，写步骤绝不重复写）、
 * Worker 崩溃租约接管与 schemaVersion 门禁、越权 run 不可见不可操作、PlanValidator / IntentRouter 拒绝非法计划、
 * BackgroundTaskService 统一投影（CANCELLED 不进最近完成）与旧新共存。仅在 13307 沙箱开启时运行。</p>
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class AiRunRuntimeContractMySqlTest {

    private static final String DB = "bg_ai_run_contract";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";
    private static final List<String> ALICE_AUTH = List.of("ai:use", "study:self", "kb:read");
    private static final List<String> BOB_AUTH = List.of("ai:use", "study:self", "kb:read");
    private static final String GOOD_JSON = "{\"title\":\"进程调度笔记\",\"contentMd\":\"# 进程调度\\nFCFS 与 RR 的区别。\"}";

    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;
    private ObjectMapper om = new ObjectMapper();
    private AiEngine engine;
    private AiService aiService;
    private AiModelGateway gateway;
    private EmbeddingService embedding;
    private HybridRetriever retriever;
    private CapabilityRegistry registry;
    private CapabilityExecutor executor;
    private CapabilitySchemaValidator schemaValidator;
    private ActionIntentService intents;
    private PlanValidator planValidator;
    private IntentRouter router;
    private StudioUserDetailsService userDetailsService;
    private TutorService tutorServiceMock;

    private long qAlice1;
    private long qAlice2;
    private long qBob;

    private String url(String db) {
        return BASE + db + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
    }

    @BeforeEach
    void setUp() throws Exception {
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            st.execute("CREATE DATABASE `" + DB + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        for (String res : List.of("db/init/01-schema.sql", "db/init/02-seed.sql")) {
            String sql;
            try (var in = new ClassPathResource(res).getInputStream()) {
                sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
            }
            try (Connection c = DriverManager.getConnection(url(DB), "root", ""); Statement st = c.createStatement()) {
                st.execute(sql);
            }
        }
        ds = new SingleConnectionDataSource(url(DB), "root", "", true);
        jdbc = new JdbcTemplate(ds);

        jdbc.update("INSERT INTO studio_sys_user(id, username, password_hash, display_name, status) VALUES(?,?,?,?, 'ACTIVE')",
                "alice", "alice", "x", "Alice");
        jdbc.update("INSERT INTO studio_sys_user(id, username, password_hash, display_name, status) VALUES(?,?,?,?, 'ACTIVE')",
                "bob", "bob", "x", "Bob");
        jdbc.update("INSERT INTO studio_sys_user_role(user_id, role_id) VALUES('alice', 3)");
        jdbc.update("INSERT INTO studio_sys_user_role(user_id, role_id) VALUES('bob', 3)");

        qAlice1 = question("alice", "Q-A1", "进程调度的先来先服务算法特点是什么？");
        qAlice2 = question("alice", "Q-A2", "时间片轮转算法的平均周转时间？");
        qBob = question("bob", "Q-B1", "Bob 的私有题目机密标记");

        kbDoc("alice", "Alice进程调度笔记", "FCFS 先来先服务按到达顺序调度，周转时间受长作业影响明显。");
        kbDoc("bob", "Bob私有笔记", "FCFS 进程调度的机密笔记不应被 Alice 检索到。");

        engine = mock(AiEngine.class);
        com.kaoyan.studio.modules.ai.AiServiceProviderHolder gatewayHolder =
                mock(com.kaoyan.studio.modules.ai.AiServiceProviderHolder.class);
        when(gatewayHolder.activeProviderForUid(anyString())).thenReturn(
                new AiEngine.ProviderConfig(1L, "mock-provider", "https://api.example.com", "sk-secret", "mock-model"));
        gateway = new AiModelGateway(gatewayHolder, engine, jdbc, new com.kaoyan.studio.modules.ai.v2.ContextAssembler());

        embedding = new EmbeddingService();
        VectorIndexGatewayRouter vectorRouter = new VectorIndexGatewayRouter(new LocalVectorIndexGateway(jdbc), true);
        retriever = new HybridRetriever(jdbc, vectorRouter, embedding);

        OwnershipGuard guard = new OwnershipGuard(jdbc);
        UndoService undoService = mock(UndoService.class);
        NoteService noteService = new NoteService(jdbc, guard, mock(BankService.class), undoService);
        registry = new CapabilityRegistry(jdbc,
                mock(QuestionService.class), noteService,
                mock(SubsystemService.class), mock(KbService.class), mock(KbIndexService.class),
                mock(KbSearchService.class), mock(KbSourceExtractor.class), mock(MemoryService.class),
                mock(SharePackService.class), guard, undoService);
        executor = new CapabilityExecutor(registry, jdbc);
        tutorServiceMock = mock(TutorService.class);
        registry.setTutorService(tutorServiceMock);
        schemaValidator = new CapabilitySchemaValidator(om);
        intents = new ActionIntentService(jdbc, registry, executor, schemaValidator, om);
        planValidator = new PlanValidator(registry, schemaValidator);
        router = new IntentRouter(List.of(new CopilotNoteDraftScenario(retriever, gateway, jdbc, om),
                new CopilotExplainScenario(gateway, jdbc), new CopilotEvidenceScenario(retriever),
                new CopilotActionScenario(gateway, jdbc, om, registry, planValidator),
                new CopilotBackgroundTaskScenario()));
        userDetailsService = new StudioUserDetailsService(jdbc);
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        if (ds != null) ds.destroy();
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
    }

    // ==================== 1. 全链路：查依据 → 草稿 → 确认保存 → 查看结果 ====================

    @Test
    void copilotFullChainConfirmSaveViewAndIdempotentCreate() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenAnswer(inv -> {
            modelCalls.incrementAndGet();
            return new AiEngine.RichChatResult(GOOD_JSON, null, "stop", false, "mock-model");
        });

        AiRunService runs = service(Runnable::run);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("question", "FCFS 进程调度");
        ctx.put("questionIds", List.of(qAlice1));
        ctx.put("scope", "all");

        RunHandle h = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "进程调度草稿", ctx, "create-idem-1", false);
        assertEquals(AiRunState.WAITING_CONFIRM, h.state(), "L2 写步骤到达确认点必须暂停");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "用户确认前不得写入任何笔记");

        Map<String, Object> detail = runs.detail("alice", h.runId());
        assertEquals("SUCCESS", stateOfStep(detail, "evidence"));
        assertEquals("SUCCESS", stateOfStep(detail, "draft"));
        assertEquals("WAITING_CONFIRM", stateOfStep(detail, "save"));
        assertNotNull(detail.get("retrievalId"), "运行必须回写 retrievalId 供引用卡重新鉴权");

        Map<String, Object> evidence = stepOutput(detail, "evidence");
        String cites = om.writeValueAsString(evidence.get("citations"));
        assertFalse(cites.contains("Bob私有笔记"), "检索依据必须权限下推，绝不混入他人私有文档");
        assertTrue(cites.contains("Alice进程调度笔记"), "应检索到本人已入库的依据文档");

        // 事件游标断线恢复：全局自增 id 单调递增，从 lastId 继续不丢不重
        Map<String, Object> page1 = runs.events("alice", h.runId(), 0);
        List<Map<String, Object>> ev1 = castList(page1.get("events"));
        assertFalse(ev1.isEmpty());
        long lastId = ((Number) ev1.get(ev1.size() - 1).get("id")).longValue();
        long nextSince = ((Number) page1.get("nextSince")).longValue();
        assertEquals(lastId, nextSince);
        jdbc.update("INSERT INTO studio_ai_run_event(run_id, type, payload_json) VALUES(?, 'LOG', JSON_OBJECT('note','resume'))",
                h.runId()); // 追加一条后断线重连
        Map<String, Object> page2 = runs.events("alice", h.runId(), nextSince);
        List<Map<String, Object>> ev2 = castList(page2.get("events"));
        assertEquals(1, ev2.size(), "since 之后只增量返回新事件");
        assertTrue(((Number) ev2.get(0).get("id")).longValue() > lastId);

        // 确认前结果在任务中心 active 可见，且不在最近完成
        loginAs("alice", ALICE_AUTH);
        BackgroundTaskService tasks = taskService(runs);
        assertTrue(tasks.active().stream().anyMatch(t -> t.get("key").equals("ai-run-" + h.runId())
                && "ai_run".equals(t.get("kind"))));
        assertTrue(tasks.recent(20, null, "ai_run").isEmpty(), "未完成的运行不得进入最近完成");

        // 参数篡改：错误 argsHash 不能换到确认令牌
        assertThrows(BizException.class, () -> runs.confirm("alice", ALICE_AUTH, h.runId(), "bad-hash", false));
        assertEquals("WAITING_CONFIRM", runs.detail("alice", h.runId()).get("state"));

        // 正常确认保存
        String argsHash = String.valueOf(stepOf(detail, "save").get("argsHash"));
        Map<String, Object> confirmed = runs.confirm("alice", ALICE_AUTH, h.runId(), argsHash, false);
        assertEquals("SUCCESS", confirmed.get("state"));
        String resultRef = String.valueOf(confirmed.get("resultRef"));
        assertTrue(resultRef.startsWith("note:"), "结果卡必须给出 note:id 定位，不复制正文");
        long noteId = Long.parseLong(resultRef.substring(5));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE id=" + noteId + " AND uid='alice'"));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=" + noteId + " AND question_id=" + qAlice1));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "保存必须且仅产生一篇笔记");

        // 相同创建幂等键重复提交 → 复用原运行，不重跑模型、不重复写笔记
        RunHandle dup = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "进程调度草稿", ctx, "create-idem-1", false);
        assertEquals(h.runId(), dup.runId());
        assertEquals(1, modelCalls.get(), "重复创建不得再次调用模型");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"));

        // 最近完成出现 SUCCESS，resultRef 可查（查看结果）
        List<Map<String, Object>> recent = tasks.recent(20, "SUCCESS", "ai_run");
        assertEquals(1, recent.size());
        assertTrue(String.valueOf(recent.get(0).get("subtitle")).contains(resultRef));
    }

    // ==================== 2. 越权 run 与越权资源 ====================

    @Test
    void crossUserRunAndQuestionAreStrictlyIsolated() throws Exception {
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenReturn(
                new AiEngine.RichChatResult(GOOD_JSON, null, "stop", false, "mock-model"));
        AiRunService runs = service(Runnable::run);
        RunHandle h = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "Alice草稿",
                Map.of("question", "FCFS", "questionIds", List.of(qAlice1)), "idem-x", false);
        String hash = String.valueOf(stepOf(runs.detail("alice", h.runId()), "save").get("argsHash"));

        assertEquals(404, codeOf(() -> runs.detail("bob", h.runId())));
        assertEquals(404, codeOf(() -> runs.events("bob", h.runId(), 0)));
        assertEquals(404, codeOf(() -> runs.confirm("bob", BOB_AUTH, h.runId(), hash, false)));
        assertEquals(404, codeOf(() -> runs.cancel("bob", h.runId())));
        assertEquals(404, codeOf(() -> runs.retry("bob", BOB_AUTH, h.runId(), false)));
        assertEquals("WAITING_CONFIRM", runs.detail("alice", h.runId()).get("state"));

        // 意图层同样不可被 Bob 确认或执行
        long intentId = ((Number) stepOf(runs.detail("alice", h.runId()), "save").get("intentId")).longValue();
        assertEquals(ActionIntentService.ExecStatus.REJECTED, intents.confirm("bob", BOB_AUTH, intentId, hash).status());
        assertEquals(ActionIntentService.ExecStatus.REJECTED,
                intents.execute("bob", BOB_AUTH, intentId, "forged-token", Map.of(), "idem-hack", null).status());

        // Alice 在 context 里伪造 Bob 的私有 questionId：确认执行时 OwnershipGuard 拦截，0 篇笔记落库
        RunHandle forged = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "越权题",
                Map.of("question", "FCFS", "questionIds", List.of(qBob)), "idem-forge", false);
        assertEquals(AiRunState.WAITING_CONFIRM, forged.state());
        Map<String, Object> fd = runs.detail("alice", forged.runId());
        String fhash = String.valueOf(stepOf(fd, "save").get("argsHash"));
        Map<String, Object> out = runs.confirm("alice", ALICE_AUTH, forged.runId(), fhash, false);
        assertEquals("FAILED", out.get("state"), "伪造他人题目引用确认后必须失败，不得落库");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"));
    }

    // ==================== 3. 取消补偿：无副作用完全回退 + 有副作用 PARTIAL ====================

    @Test
    void cancelWithoutSideEffectFullyRevertsAndNeverEntersRecentCompleted() throws Exception {
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenReturn(
                new AiEngine.RichChatResult(GOOD_JSON, null, "stop", false, "mock-model"));
        AiRunService runs = service(Runnable::run);
        RunHandle h = runs.create("alice", ALICE_AUTH, null, "笔记草稿", "取消用例",
                Map.of("question", "FCFS", "questionIds", List.of(qAlice1)), "idem-cancel", false);
        assertEquals(AiRunState.WAITING_CONFIRM, h.state());

        RunHandle cancelled = runs.cancel("alice", h.runId());
        assertEquals(AiRunState.CANCELLED, cancelled.state());
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_ai_action_intent WHERE exec_status IS NOT NULL"));
        assertEquals("SKIPPED", stateOfStep(runs.detail("alice", h.runId()), "save"), "未执行写步骤必须标记跳过");

        loginAs("alice", ALICE_AUTH);
        BackgroundTaskService tasks = taskService(runs);
        assertTrue(tasks.recent(50, null, "ai_run").isEmpty(), "CANCELLED 只留内部审计，不得污染用户最近完成");
        assertTrue(tasks.active().stream().noneMatch(t -> t.get("key").equals("ai-run-" + h.runId())));

        // 通过统一任务中心取消另一条运行也走同一合同
        RunHandle h2 = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "任务中心取消",
                Map.of("question", "FCFS", "questionIds", List.of(qAlice1)), "idem-cancel-2", false);
        Map<String, Object> tc = tasks.cancel("ai_run", String.valueOf(h2.runId()));
        assertEquals("CANCELLED", tc.get("status"));
        assertTrue(tasks.recent(50, null, "ai_run").isEmpty());
    }

    @Test
    void cancelWithCommittedWriteReportsPartialAndNeverClaimsUndo() throws Exception {
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenReturn(
                new AiEngine.RichChatResult(GOOD_JSON, null, "stop", false, "mock-model"));
        // 自定义测试场景：写保存笔记 → 下一步触发取消标记，模拟「写已提交后用户取消剩余步骤」
        AiRunScenario twoStage = new AiRunScenario() {
            @Override public String kind() { return "test_two_stage"; }
            @Override public int schemaVersion() { return 1; }
            @Override public List<StepDef> steps() {
                return List.of(StepDef.write("save", "note.create.confirmed"), StepDef.read("tail"));
            }
            @Override public StepResult executeReadStep(RunContext ctx, StepDef step) {
                jdbc.update("UPDATE studio_ai_run SET cancel_requested=1 WHERE id=?", ctx.runId());
                return StepResult.ok(Map.of("done", true));
            }
            @Override public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) {
                return Map.of("title", "已落库草稿", "contentMd", "正文内容", "questionIds", List.of(qAlice1));
            }
        };
        IntentRouter customRouter = new IntentRouter(List.of(twoStage));
        AiRunService runs = new AiRunService(jdbc, om, customRouter, planValidator, intents, Runnable::run, userDetailsService);

        RunHandle h = runs.create("alice", ALICE_AUTH, "test_two_stage", null, "部分副作用", Map.of(), "idem-partial", false);
        assertEquals(AiRunState.WAITING_CONFIRM, h.state());
        String hash = String.valueOf(stepOf(runs.detail("alice", h.runId()), "save").get("argsHash"));
        Map<String, Object> out = runs.confirm("alice", ALICE_AUTH, h.runId(), hash, false);

        assertEquals("PARTIAL", out.get("state"), "已有写入后取消后续步骤必须返回 PARTIAL");
        assertEquals(Boolean.TRUE, out.get("partial"));
        assertTrue(String.valueOf(out.get("error")).contains("未被自动撤销"), "不得假报完全撤回");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "已提交的笔记不得被自动删除或重复写入");

        loginAs("alice", ALICE_AUTH);
        List<Map<String, Object>> failedView = taskService(runs).recent(20, "FAILED", "ai_run");
        assertEquals(1, failedView.size(), "PARTIAL 在任务中心归并到失败视图");
        assertEquals(Boolean.TRUE, failedView.get(0).get("partial"));
    }

    // ==================== 4. 模型失败重试：不重复检索、不重复写 ====================

    @Test
    void retryAfterModelFailureSkipsSuccessStepsAndWritesOnce() throws Exception {
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean()))
                .thenThrow(new RuntimeException("rate limit 429"))
                .thenReturn(new AiEngine.RichChatResult(GOOD_JSON, null, "stop", false, "mock-model"));
        AiRunService runs = service(Runnable::run);
        RunHandle h = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "失败重试",
                Map.of("question", "FCFS", "questionIds", List.of(qAlice1)), "idem-retry1", false);
        assertEquals(AiRunState.FAILED, h.state());
        assertEquals(1, count("SELECT COUNT(*) FROM studio_ai_model_call_ledger WHERE outcome='FAILED'"));
        Map<String, Object> before = runs.detail("alice", h.runId());
        int evidenceAttempts = ((Number) stepOf(before, "evidence").get("attempts")).intValue();
        int retrievals = count("SELECT COUNT(*) FROM studio_kb_retrieval");

        RunHandle retried = runs.retry("alice", ALICE_AUTH, h.runId(), false);
        assertEquals(AiRunState.WAITING_CONFIRM, retried.state(), "429 属于明确失败，重试可重新发起模型调用");
        assertEquals(2, count("SELECT COUNT(*) FROM studio_ai_model_call_ledger"), "重试必须使用新模型幂等键而非被 409 拦截");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"));

        Map<String, Object> after = runs.detail("alice", h.runId());
        assertEquals(evidenceAttempts, ((Number) stepOf(after, "evidence").get("attempts")).intValue(),
                "SUCCESS 的只读步骤绝不重跑");
        assertEquals(retrievals, count("SELECT COUNT(*) FROM studio_kb_retrieval"), "重试不得重复检索");

        String hash = String.valueOf(stepOf(after, "save").get("argsHash"));
        assertEquals("SUCCESS", runs.confirm("alice", ALICE_AUTH, h.runId(), hash, false).get("state"));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"));
    }

    // ==================== 5. 写步骤失败后重试：重新预演新意图且不重复写 ====================

    @Test
    void retryAfterFailedWriteRepreviewsAndNeverDuplicatesNote() throws Exception {
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenReturn(
                new AiEngine.RichChatResult(GOOD_JSON, null, "stop", false, "mock-model"));
        AiRunService runs = service(Runnable::run);
        RunHandle h = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "写失败重试",
                Map.of("question", "FCFS", "questionIds", List.of(qAlice1)), "idem-wfail", false);
        Map<String, Object> d = runs.detail("alice", h.runId());
        long oldIntentId = ((Number) stepOf(d, "save").get("intentId")).longValue();
        String hash = String.valueOf(stepOf(d, "save").get("argsHash"));

        // 让第一次确认时的归属校验失败：目标题暂时改为 SYSTEM（不属于 alice 的私有题）
        jdbc.update("UPDATE studio_question SET scope_type='SYSTEM' WHERE id=?", qAlice1);
        Map<String, Object> failed = runs.confirm("alice", ALICE_AUTH, h.runId(), hash, false);
        assertEquals("FAILED", failed.get("state"), "写步骤失败后运行必须落 FAILED 以便重试，不能卡死在 WAITING_CONFIRM");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "事务回滚后不得残留半成品笔记");

        jdbc.update("UPDATE studio_question SET scope_type='USER', uid='alice' WHERE id=?", qAlice1);
        RunHandle retried = runs.retry("alice", ALICE_AUTH, h.runId(), false);
        assertEquals(AiRunState.WAITING_CONFIRM, retried.state(), "旧令牌已消费，重试必须重新预演并回到用户确认");
        Map<String, Object> rd = runs.detail("alice", h.runId());
        long newIntentId = ((Number) stepOf(rd, "save").get("intentId")).longValue();
        assertTrue(newIntentId != oldIntentId, "必须生成新的冻结意图");

        String newHash = String.valueOf(stepOf(rd, "save").get("argsHash"));
        assertEquals("SUCCESS", runs.confirm("alice", ALICE_AUTH, h.runId(), newHash, false).get("state"));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "重试后业务只写入一篇笔记");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_ai_action_intent WHERE uid='alice' AND exec_status='EXECUTED'"));
    }

    // ==================== 6. 结果未知（OUTCOME_UNKNOWN）：禁止盲目重放，显式授权才可重试 ====================

    @Test
    void outcomeUnknownModelCallBlocksBlindRetryUntilExplicitlyAllowed() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenAnswer(inv -> {
            int n = calls.incrementAndGet();
            if (n == 1) throw new RuntimeException("Read timed out");
            return new AiEngine.RichChatResult(GOOD_JSON, null, "stop", false, "mock-model");
        });
        AiRunService runs = service(Runnable::run);
        RunHandle h = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "超时未知",
                Map.of("question", "FCFS", "questionIds", List.of(qAlice1)), "idem-unk", false);
        assertEquals(AiRunState.FAILED, h.state());
        assertEquals("OUTCOME_UNKNOWN", jdbc.queryForObject(
                "SELECT outcome FROM studio_ai_model_call_ledger WHERE uid='alice' LIMIT 1", String.class));

        RunHandle r1 = runs.retry("alice", ALICE_AUTH, h.runId(), false, false);
        assertEquals(AiRunState.FAILED, r1.state(), "OUTCOME_UNKNOWN 默认不盲目重放模型调用");
        assertEquals(1, calls.get(), "默认重试不得再次触发模型调用");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"));

        RunHandle r2 = runs.retry("alice", ALICE_AUTH, h.runId(), false, true);
        assertEquals(AiRunState.WAITING_CONFIRM, r2.state(), "用户显式确认允许后才可重试未知结果调用");
        assertEquals(2, calls.get());
    }

    // ==================== 7. Worker 崩溃租约恢复与 schemaVersion 门禁 ====================

    @Test
    void crashedWorkerLeaseIsReclaimedAndUnknownSchemaVersionIgnored() throws Exception {
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenReturn(
                new AiEngine.RichChatResult(GOOD_JSON, null, "stop", false, "mock-model"));

        // 用「只排队不执行」的 Executor 模拟创建后立刻崩溃的进程
        List<Runnable> abandoned = new ArrayList<>();
        AiRunService queuedRuns = service(abandoned::add);
        RunHandle h = queuedRuns.create("alice", ALICE_AUTH, "copilot_note_draft", null, "崩溃恢复",
                Map.of("question", "FCFS", "questionIds", List.of(qAlice1)), "idem-crash", true);
        assertEquals(1, abandoned.size(), "任务已交给队列但 JVM 崩溃，永远没人消费");

        // 另一个 Worker 的租约尚未过期：不得被抢占
        jdbc.update("UPDATE studio_ai_run SET state='RUNNING', worker_id='alive-worker', "
                + "lease_until=DATE_ADD(NOW(3), INTERVAL 300 SECOND) WHERE id=?", h.runId());

        AiRunWorker worker = new AiRunWorker(service(Runnable::run), true, 5);
        worker.tick();
        assertEquals("RUNNING", jdbc.queryForObject("SELECT state FROM studio_ai_run WHERE id=?", String.class, h.runId()),
                "有效租约内不得被其他 Worker 抢占");

        // 模拟持租 Worker 已死亡超过租约期（心跳超时）
        jdbc.update("UPDATE studio_ai_run SET lease_until=DATE_SUB(NOW(3), INTERVAL 30 SECOND) WHERE id=?", h.runId());
        worker.tick();
        Map<String, Object> d = service(Runnable::run).detail("alice", h.runId());
        assertEquals("WAITING_CONFIRM", d.get("state"), "租约过期后新 Worker 必须接管并推进到待确认点");

        String hash = String.valueOf(stepOf(d, "save").get("argsHash"));
        assertEquals("SUCCESS", service(Runnable::run).confirm("alice", ALICE_AUTH, h.runId(), hash, false).get("state"));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "崩溃接管绝不产生第二篇笔记");

        // schemaVersion=99 的运行 Worker 不执行
        RunHandle unknownVer = service(Runnable::run).create("alice", ALICE_AUTH, "copilot_note_draft", null, "未来版本",
                Map.of("question", "FCFS", "questionIds", List.of(qAlice1)), "idem-v99", false);
        jdbc.update("UPDATE studio_ai_run SET schema_version=99, state='RUNNING', worker_id=NULL, lease_until=NULL WHERE id=?",
                unknownVer.runId());
        int n = service(Runnable::run).reclaimExpired(10);
        assertEquals(0, n, "schemaVersion 不认识的运行不应被认领");
        assertEquals("RUNNING", jdbc.queryForObject("SELECT state FROM studio_ai_run WHERE id=?",
                String.class, unknownVer.runId()));
    }

    // ==================== 8. PlanValidator / IntentRouter 防线 ====================

    @Test
    void planValidatorAndIntentRouterRejectUnsafePlans() {
        AiRunService runs = service(Runnable::run);
        assertEquals(400, codeOf(() -> runs.create("alice", ALICE_AUTH, "evil_kind", null, "x", Map.of(), null, false)));
        assertEquals(400, codeOf(() -> runs.create("alice", ALICE_AUTH, null, "删除全站用户", "x", Map.of(), null, false)));
        assertEquals("copilot_note_draft", router.route(null, "笔记草稿").kind(), "注册别名可正常路由");

        // 超过最大步数 / 重复步骤键 / 未注册能力 / 权限不足 / 参数越界
        assertThrows(BizException.class, () -> planValidator.validate(fakeScenario(nSteps(PlanValidator.MAX_STEPS + 1)),
                ALICE_AUTH, Map.of()));
        assertThrows(BizException.class, () -> planValidator.validate(fakeScenario(List.of(
                AiRunScenario.StepDef.read("a"), AiRunScenario.StepDef.read("a"))), ALICE_AUTH, Map.of()));
        assertThrows(BizException.class, () -> planValidator.validate(fakeScenario(List.of(
                AiRunScenario.StepDef.write("x", "sys.delete.all.users"))), ALICE_AUTH, Map.of()));
        BizException permErr = assertThrows(BizException.class, () -> planValidator.validate(
                router.require("copilot_note_draft"), List.of("ai:use"), Map.of()));
        assertEquals(403, permErr.getCode(), "无 study:self 权限不得通过写步骤计划校验");

        AiRunScenario.StepDef saveDef = router.require("copilot_note_draft").steps().get(2);
        assertThrows(BizException.class, () -> planValidator.validateWriteArgs(saveDef,
                Map.of("title", "t", "contentMd", "字".repeat(2001), "questionIds", List.of(qAlice1))));

        List<Object> tooMany = new ArrayList<>();
        for (int i = 1; i <= PlanValidator.MAX_RESOURCE_IDS + 1; i++) tooMany.add((long) i);
        assertEquals(400, codeOf(() -> runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "x",
                Map.of("questionIds", tooMany), null, false)));

        // 缺少关联题目在查依据前即明确失败，不调用模型
        RunHandle emptyQ = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "缺题",
                Map.of("question", "FCFS"), null, false);
        assertEquals(AiRunState.FAILED, emptyQ.state());
        verify(engine, never()).callRich(any(), anyString(), anyString(), anyList(), anyBoolean());
    }

    // ==================== 9. 旧新共存：V1 能力执行通道与 V2 运行互不干扰 ====================

    @Test
    void v1CapabilityChannelAndV2RunCoexistWithoutParallelBusinessLogic() throws Exception {
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenReturn(
                new AiEngine.RichChatResult(GOOD_JSON, null, "stop", false, "mock-model"));
        loginAs("alice", ALICE_AUTH);

        // V1 通道：note.create 为 L1（直接执行），L2 的 note.create.confirmed 在 V1 confirmed=false 时同样只预演不写
        Map<String, Object> v1Args = Map.of("title", "V1笔记", "contentMd", "V1 通道正文", "questionIds", List.of(qAlice2));
        CapabilityExecutor.Outcome l2Preview = executor.execute("note.create.confirmed", v1Args, null, false);
        assertTrue(l2Preview.ok());
        assertTrue(l2Preview.needConfirm());
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "L2 能力在 V1 未 confirmed 时不得直写");
        assertTrue(executor.execute("note.create", v1Args, null, false).ok(), "V1 L1 通道语义保持兼容");
        CapabilityExecutor.Outcome v1Exec = executor.execute("note.create", v1Args, null, true);
        assertTrue(v1Exec.ok(), String.valueOf(v1Exec.error()));

        // V2 通道：note.create 不可绕过确认（V2 ActionIntent 对 L1 走 token，note.create.confirmed 强制 L2）
        assertTrue(registry.find("note.create.confirmed").needConfirm());
        AiRunService runs = service(Runnable::run);
        RunHandle h = runs.create("alice", ALICE_AUTH, "copilot_note_draft", null, "V2笔记",
                Map.of("question", "时间片轮转", "questionIds", List.of(qAlice2)), "idem-v2", false);
        assertEquals(AiRunState.WAITING_CONFIRM, h.state());
        String hash = String.valueOf(stepOf(runs.detail("alice", h.runId()), "save").get("argsHash"));
        runs.confirm("alice", ALICE_AUTH, h.runId(), hash, false);

        // 上面 V1 L1 已写 1 篇 + confirmed=true 又写 1 篇 + V2 写 1 篇 = 3 篇（各走各的显式调用，均落同一个 NoteService）
        assertEquals(3, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "V1 与 V2 均复用同一 NoteService，互不干扰");
        assertTrue(count("SELECT COUNT(*) FROM studio_ai_tool_log WHERE uid='alice' AND capability_key='note.create.confirmed'") >= 1,
                "V2 写入同样落入统一工具审计");
    }

    // ==================== 9. 全站 Copilot 只读模式：只解释 / 检索依据 ====================

    @Test
    void copilotExplainAndEvidenceReadOnlyRunsFinishWithoutAnyBusinessWrite() throws Exception {
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenReturn(
                new AiEngine.RichChatResult("# FCFS 讲解\n\n先来先服务按到达顺序调度。", null, "stop", false, "mock-model"));
        AiRunService runs = service(Runnable::run);

        // 只解释：单一只读步骤，完成后直接 SUCCESS，不写任何业务表
        RunHandle explain = runs.create("alice", ALICE_AUTH, "copilot_explain", null, "解释 FCFS",
                Map.of("question", "FCFS 特点"), "explain-e2e", false);
        assertEquals(AiRunState.SUCCESS, explain.state(), "只解释无写步骤，完成即 SUCCESS");
        Map<String, Object> explainDetail = runs.detail("alice", explain.runId());
        assertEquals("SUCCESS", stateOfStep(explainDetail, "explain"));
        assertTrue(String.valueOf(stepOutput(explainDetail, "explain").get("answerMd")).contains("FCFS"));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_ai_model_call_ledger WHERE uid='alice' AND run_id=? "
                + "AND step_id='explain' AND purpose='COPILOT' AND outcome='OK'", explain.runId()),
                "只解释必须经统一模型网关并落调用台账");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_ai_run_step WHERE run_id=? AND capability_key IS NOT NULL",
                explain.runId()), "只读运行不得声明任何写能力");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "只解释不得产生笔记写入");

        // 检索依据：不调用模型，走统一混合检索并回写 retrievalId，权限过滤仍生效
        RunHandle evidence = runs.create("alice", ALICE_AUTH, null, "检索依据", "查依据",
                Map.of("question", "FCFS 进程调度"), "evidence-alias", false);
        assertEquals("copilot_evidence", evidence.kind(), "中文意图别名必须路由到注册场景");
        assertEquals(AiRunState.SUCCESS, evidence.state());
        Map<String, Object> evidenceDetail = runs.detail("alice", evidence.runId());
        String retrievalId = String.valueOf(evidenceDetail.get("retrievalId"));
        assertNotNull(retrievalId);
        assertFalse("null".equals(retrievalId));
        Map<String, Object> ev = stepOutput(evidenceDetail, "evidence");
        assertEquals(retrievalId, ev.get("retrievalId"), "运行详情与步骤输出的 retrievalId 必须一致");
        String cites = om.writeValueAsString(ev.get("citations"));
        assertTrue(cites.contains("Alice进程调度笔记"));
        assertFalse(cites.contains("Bob私有笔记"), "检索依据不得混入他人私有文档");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"));
        // 只解释 + 检索依据都不应新增模型调用（检索依据无模型调用），模型台账仍只有 explain 一条
        assertEquals(1, count("SELECT COUNT(*) FROM studio_ai_model_call_ledger WHERE uid='alice' AND purpose='COPILOT'"));
    }

    // ==================== 10. 切片 11：Copilot「执行操作」/「发起后台任务」 ====================

    @Test
    void copilotActionModePlansConfirmsAndSavesNoteWithDynamicCapability() throws Exception {
        when(engine.callRich(any(), anyString(), anyString(), anyList(), anyBoolean())).thenReturn(
                new AiEngine.RichChatResult("{\"operation\":\"note.create.confirmed\",\"args\":{\"title\":\"调度对比\","
                                + "\"contentMd\":\"FCFS 与 RR 对比正文\",\"questionIds\":[999]},\"summary\":\"保存调度对比笔记\"}",
                        null, "stop", false, "mock-model"));
        AiRunService runs = service(Runnable::run);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("question", "把这段内容保存为笔记：FCFS 与 RR 对比正文");
        ctx.put("questionIds", List.of(qAlice1));
        RunHandle h = runs.create("alice", ALICE_AUTH, CopilotActionScenario.KIND, null, "执行操作", ctx, "action-idem-1", false);
        assertEquals(AiRunState.WAITING_CONFIRM, h.state(), "动态能力写步骤同样必须经过 L2 确认暂停");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE uid='alice'"), "确认前不得保存笔记");

        Map<String, Object> detail = runs.detail("alice", h.runId());
        Map<String, Object> planOut = stepOutput(detail, "plan");
        assertEquals("note.create.confirmed", planOut.get("capabilityKey"));
        Map<?, ?> plannedArgs = (Map<?, ?>) planOut.get("args");
        List<?> plannedQids = (List<?>) plannedArgs.get("questionIds");
        assertEquals(1, plannedQids.size(), "执行操作保存笔记的题目关联只取页面上下文");
        assertEquals(qAlice1, ((Number) plannedQids.get(0)).longValue());
        Map<String, Object> execStep = stepOf(detail, "execute");
        assertEquals("note.create.confirmed", execStep.get("capabilityKey"), "解析后的动态能力键必须落库供审计");
        assertEquals("WAITING_CONFIRM", execStep.get("state"));

        String argsHash = String.valueOf(execStep.get("argsHash"));
        Map<String, Object> confirmed = runs.confirm("alice", ALICE_AUTH, h.runId(), argsHash, false);
        assertEquals("SUCCESS", confirmed.get("state"));
        String ref = String.valueOf(confirmed.get("resultRef"));
        assertTrue(ref.startsWith("note:"), "执行操作结果引用按能力分类为 note:<id>：" + ref);
        Map<String, Object> note = jdbc.queryForMap("SELECT title, content_md FROM studio_note WHERE uid='alice'");
        assertEquals("调度对比", note.get("title"));
        assertTrue(String.valueOf(note.get("content_md")).contains("FCFS 与 RR 对比正文"));
    }

    @Test
    void copilotBackgroundTaskStartsTutorTaskOnlyAfterConfirmAndReusesTaskCenter() {
        when(tutorServiceMock.startRun(eq(qAlice1), any())).thenReturn(
                Map.of("runId", 77, "state", "RUNNING", "scope", "single", "model", "mock-model"));
        AiRunService runs = service(Runnable::run);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("question", "重点讲解时间片轮转");
        ctx.put("questionIds", List.of(qAlice1));
        RunHandle h = runs.create("alice", ALICE_AUTH, CopilotBackgroundTaskScenario.KIND, null, "发起后台任务", ctx, "bg-idem-1", false);
        assertEquals(AiRunState.WAITING_CONFIRM, h.state(), "发起 AI 精讲后台任务必须经 L2 确认");
        verify(tutorServiceMock, never()).startRun(anyLong(), any());

        Map<String, Object> detail = runs.detail("alice", h.runId());
        Map<String, Object> startStep = stepOf(detail, "start");
        assertEquals("tutor.start", startStep.get("capabilityKey"));
        assertEquals("WAITING_CONFIRM", startStep.get("state"));
        Map<?, ?> preview = (Map<?, ?>) stepOutput(detail, "start").get("preview");
        assertTrue(String.valueOf(preview.get("summary")).contains("1 道题"), String.valueOf(preview.get("summary")));

        String argsHash = String.valueOf(startStep.get("argsHash"));
        Map<String, Object> confirmed = runs.confirm("alice", ALICE_AUTH, h.runId(), argsHash, false);
        assertEquals("SUCCESS", confirmed.get("state"));
        verify(tutorServiceMock).startRun(eq(qAlice1), any());
        assertEquals("tutor-run:77", confirmed.get("resultRef"), "后台任务结果引用指向单题精讲运行，供任务中心打开结果");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_ai_model_call_ledger WHERE uid='alice' AND run_id=" + h.runId()),
                "发起后台任务模式本身只负责入队，不额外调用模型");
    }

    // ==================== 辅助 ====================

    private AiRunService service(Executor executor) {
        return new AiRunService(jdbc, om, router, planValidator, intents, executor, userDetailsService);
    }

    private BackgroundTaskService taskService(AiRunService runs) {
        return new BackgroundTaskService(jdbc, om, mock(DailyService.class), mock(TutorService.class), runs);
    }

    private void loginAs(String uid, Collection<String> perms) {
        StudioPrincipal p = new StudioPrincipal(uid, uid, uid, "", true, List.copyOf(perms));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private long question(String uid, String qid, String stem) {
        jdbc.update("INSERT INTO studio_question(qid, q_type, stem_md, answer_md, subject_code, max_score, scope_type, uid, created_by) "
                + "VALUES(?,?,?,?, '408', 2, 'USER', ?, ?)", qid, "choice", stem, "A", uid, uid);
        Long id = jdbc.queryForObject("SELECT id FROM studio_question WHERE qid=?", Long.class, qid);
        return id == null ? 0 : id;
    }

    private void kbDoc(String uid, String title, String body) {
        jdbc.update("INSERT INTO studio_kb_document(uid, scope_type, title, source_type, status, content_md, content_hash, delete_state) "
                        + "VALUES(?, 'USER', ?, 'PASTE', 'READY', ?, ?, 'NORMAL')",
                uid, title, body, com.kaoyan.studio.modules.kb.v2.EmbeddingService.sha256(body));
        Long docId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("INSERT INTO studio_kb_chunk(doc_id, ord, kind, heading, text, char_len) VALUES(?,0,'TEXT',?,?,?)",
                docId, title, body, body.length());
    }

    private List<AiRunScenario.StepDef> nSteps(int n) {
        List<AiRunScenario.StepDef> list = new ArrayList<>();
        for (int i = 0; i < n; i++) list.add(AiRunScenario.StepDef.read("s" + i));
        return list;
    }

    private AiRunScenario fakeScenario(List<AiRunScenario.StepDef> steps) {
        return new AiRunScenario() {
            @Override public String kind() { return "fake_test"; }
            @Override public int schemaVersion() { return 1; }
            @Override public List<StepDef> steps() { return steps; }
            @Override public StepResult executeReadStep(RunContext ctx, StepDef step) { return StepResult.ok(Map.of()); }
            @Override public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) { return Map.of(); }
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stepOf(Map<String, Object> detail, String key) {
        for (Map<String, Object> s : (List<Map<String, Object>>) detail.get("steps")) {
            if (key.equals(s.get("key"))) return s;
        }
        throw new AssertionError("找不到步骤 " + key);
    }

    private static String stateOfStep(Map<String, Object> detail, String key) {
        return String.valueOf(stepOf(detail, key).get("state"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stepOutput(Map<String, Object> detail, String key) {
        Object o = stepOf(detail, key).get("output");
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        return (List<Map<String, Object>>) o;
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private int codeOf(Runnable r) {
        try {
            r.run();
            return 0;
        } catch (BizException e) {
            return e.getCode();
        }
    }
}
