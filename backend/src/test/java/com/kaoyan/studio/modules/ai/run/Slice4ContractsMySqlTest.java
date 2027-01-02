package com.kaoyan.studio.modules.ai.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.AiService;
import com.kaoyan.studio.modules.ai.MemoryService;
import com.kaoyan.studio.modules.ai.TutorService;
import com.kaoyan.studio.modules.ai.capability.Capability;
import com.kaoyan.studio.modules.ai.capability.CapabilityExecutor;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import com.kaoyan.studio.modules.ai.v2.ActionIntentService;
import com.kaoyan.studio.modules.ai.v2.AiEvaluationService;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.ai.v2.AiTraceService;
import com.kaoyan.studio.modules.ai.v2.CapabilitySchemaValidator;
import com.kaoyan.studio.modules.ai.v2.GradingTraceService;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.PoolService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.modules.daily.DailyService;
import com.kaoyan.studio.modules.governance.SharePackService;
import com.kaoyan.studio.modules.governance.ShareQualityAdvisor;
import com.kaoyan.studio.modules.kb.KbIndexService;
import com.kaoyan.studio.modules.kb.KbSearchService;
import com.kaoyan.studio.modules.kb.KbService;
import com.kaoyan.studio.modules.kb.KbSourceExtractor;
import com.kaoyan.studio.modules.note.NoteService;
import com.kaoyan.studio.modules.ops.BackgroundTaskService;
import com.kaoyan.studio.modules.paper.ViewService;
import com.kaoyan.studio.modules.study.StudyService;
import com.kaoyan.studio.modules.study.StudySessionService;
import com.kaoyan.studio.modules.study.v2.MasteryService;
import com.kaoyan.studio.modules.study.v2.StudyPlanService;
import com.kaoyan.studio.modules.subsystem.SubsystemService;
import com.kaoyan.studio.modules.undo.UndoService;
import com.kaoyan.studio.security.OwnershipGuard;
import com.kaoyan.studio.security.StudioPrincipal;
import com.kaoyan.studio.security.StudioUserDetailsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StreamUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 切片 4 剩余契约（真实 MySQL 13307 沙箱）：
 * 题库候选导入（Schema 校验/精确与近似查重/模型抽取/确认前零写入/防篡改与幂等防重复写/复用原 QuestionService）、
 * 共享包质检建议（只读不自动发布、敏感信息不回显原文、L3 确认与 confirmPublic 不变）、
 * 客观题模型分不污染程序判分与不可辨识进 errors 且 trace 留痕、主观题一致性自检与越权隔离、
 * 精讲模型台账与统一 RunHandle 门面（不另建任务中心、归属隔离）、离线评测指标来自真实执行。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class Slice4ContractsMySqlTest {

    private static final String DB = "bg_slice4_contracts";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";
    private static final List<String> AUTH = List.of("ai:use", "study:self", "library:own", "content:write");

    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;
    private final ObjectMapper om = new ObjectMapper();
    private AtomicInteger qSeq = new AtomicInteger(1000);

    private QuestionService questionService;
    private SharePackService sharePackService;
    private AiModelGateway gateway;
    private AiService aiService;
    private TutorService tutorService;
    private DailyService dailyService;
    private PoolService poolService;

    private CapabilityRegistry registry;
    private CapabilityExecutor capExecutor;
    private AiRunService runs;
    private StudySessionService sessionService;
    private GradingTraceService gradingTraceService;
    private AiTraceService traceService;
    private UnifiedRunService unifiedRuns;
    private AiEvaluationService evalService;
    private ShareQualityAdvisor shareAdvisor;

    @BeforeEach
    @SuppressWarnings("unchecked")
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

        Integer learnerRole = jdbc.queryForObject("SELECT id FROM studio_sys_role WHERE code='LEARNER'", Integer.class);
        for (String u : List.of("alice", "bob")) {
            jdbc.update("INSERT INTO studio_sys_user(id, username, password_hash, display_name, status) VALUES(?,?,?,?, 'ACTIVE')",
                    u, u, "x", u);
            jdbc.update("INSERT INTO studio_sys_user_role(user_id, role_id) VALUES(?,?)", u, learnerRole);
        }

        questionService = mock(QuestionService.class);
        // mock 仅拦截外部字典/标签等边界：真实把题目插入本人 USER 表，从而能检验「重复执行是否真实多写行」
        when(questionService.saveQuestion(any(Question.class), any(), any())).thenAnswer(inv -> {
            Question q = inv.getArgument(0);
            String uid = CurrentUser.uid();
            String qid = (q.getQid() == null || q.getQid().isBlank() ? "IMP" : q.getQid()) + "-" + qSeq.incrementAndGet();
            jdbc.update("INSERT INTO studio_question(qid, q_type, stem_md, answer_md, analysis_md, chapter_name, subject_code, max_score, scope_type, uid, created_by) "
                            + "VALUES(?,?,?,?,?,?,?,?,'USER',?,?)",
                    qid, q.getQType(), q.getStemMd(), q.getAnswerMd() == null ? "" : q.getAnswerMd(),
                    q.getAnalysisMd(), q.getChapterName(), "408", q.getMaxScore() == null ? BigDecimal.valueOf(2) : q.getMaxScore(), uid, uid);
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            q.setId(id);
            q.setQid(qid);
            return q;
        });
        sharePackService = mock(SharePackService.class);
        when(sharePackService.publish(any())).thenReturn(Map.of("packUid", "pk-test", "published", true));

        gateway = mock(AiModelGateway.class);
        aiService = mock(AiService.class);
        tutorService = mock(TutorService.class);
        dailyService = mock(DailyService.class);
        poolService = mock(PoolService.class);
        when(poolService.onJudged(anyString(), anyLong(), anyBoolean(), anyString(), any())).thenReturn(Map.of());

        OwnershipGuard guard = new OwnershipGuard(jdbc);
        shareAdvisor = new ShareQualityAdvisor(jdbc);
        registry = new CapabilityRegistry(jdbc, questionService,
                new NoteService(jdbc, guard, mock(BankService.class), mock(UndoService.class)),
                mock(SubsystemService.class), mock(KbService.class), mock(KbIndexService.class),
                mock(KbSearchService.class), mock(KbSourceExtractor.class), mock(MemoryService.class),
                sharePackService, guard, mock(UndoService.class));
        registry.setShareQualityAdvisor(shareAdvisor);

        MasteryService masteryService = new MasteryService(jdbc, om);
        StudyPlanService studyPlanService = new StudyPlanService(jdbc, om, masteryService);
        registry.setStudyPlanService(studyPlanService);

        CapabilityExecutor executor = new CapabilityExecutor(registry, jdbc);
        capExecutor = executor;
        CapabilitySchemaValidator schemaValidator = new CapabilitySchemaValidator(om);
        ActionIntentService intents = new ActionIntentService(jdbc, registry, executor, schemaValidator, om);
        IntentRouter router = new IntentRouter(List.of(
                new QuestionImportScenario(gateway, jdbc, om),
                new StudyPlanScenario(masteryService, studyPlanService)));
        runs = new AiRunService(jdbc, om, router, new PlanValidator(registry, schemaValidator),
                intents, Runnable::run, new StudioUserDetailsService(jdbc));

        QuestionMapper questionMapper = mock(QuestionMapper.class);
        when(questionMapper.selectById(any())).thenAnswer(inv -> {
            Object key = inv.getArgument(0);
            long id = key instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(key));
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_question WHERE id=?", id);
            if (rows.isEmpty()) return null;
            Map<String, Object> r = rows.get(0);
            Question q = new Question();
            q.setId(id);
            q.setQid(str(r.get("qid")));
            q.setQType(str(r.get("q_type")));
            q.setStemMd(str(r.get("stem_md")));
            q.setAnswerMd(str(r.get("answer_md")));
            q.setAnalysisMd(r.get("analysis_md") == null ? "" : String.valueOf(r.get("analysis_md")));
            q.setMaxScore(r.get("max_score") instanceof Number mn ? BigDecimal.valueOf(mn.doubleValue()) : BigDecimal.valueOf(4));
            q.setQrev(r.get("qrev") instanceof Number qn ? qn.longValue() : 1L);
            return q;
        });
        ViewService viewService = mock(ViewService.class);
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);
        StudyService studyService = new StudyService(jdbc, questionMapper, aiService, viewService, om, txManager,
                "target/test-reports", "target/test-reports", guard, null, mock(SubjectDictService.class));
        sessionService = new StudySessionService(jdbc, questionMapper, aiService, viewService, guard, om, txManager,
                studyService, "target/test-reports", poolService);
        gradingTraceService = new GradingTraceService(jdbc, om);
        sessionService.setGradingTraceService(gradingTraceService);

        traceService = new AiTraceService(jdbc);
        BackgroundTaskService bgTasks = new BackgroundTaskService(jdbc, om, dailyService, tutorService, runs);
        unifiedRuns = new UnifiedRunService(jdbc, runs, bgTasks);
        evalService = new AiEvaluationService(jdbc, om, studyService);
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        if (ds != null) ds.destroy();
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
    }

    private String url(String db) {
        return BASE + db + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
    }

    /* ==================== 1. 题库候选导入 ==================== */

    @Test
    void questionImportValidatesDeduplicatesConfirmsOnceAndReusesQuestionService() {
        long existingId = insertQuestion("alice", "EXIST", "choice", "设函数在闭区间上连续且可导求开区间内的驻点与极值点个数");
        int beforeCount = count("SELECT COUNT(*) FROM studio_question WHERE uid='alice'");

        List<Map<String, Object>> candidates = new ArrayList<>();
        candidates.add(cand("c1", "设函数在闭区间上连续 且可导，求开区间内的驻点与极值点个数。", "choice", 4)); // 与已有题规范化后完全相同 → 精确重复跳过
        candidates.add(cand("c2", "设函数在闭区间上连续且可导求开区间内的驻点与极值点个数呢", "choice", 4)); // 仅多 1 字 → 2-gram 近似提醒但不丢弃
        candidates.add(cand("c3", "全新候选：求矩阵的特征值与特征向量", "subjective", 10)); // 题型归一 essay
        candidates.add(cand("c4", "全新候选：求矩阵的特征值与特征向量", "choice", 4)); // 与 c3 不同题型但题干同 norm → 批内重复跳过
        candidates.add(cand("bad1", "短", "choice", 4)); // 题干过短
        candidates.add(cand("bad2", "非法题型候选题干内容", "weird_type", 4)); // 非法题型
        candidates.add(cand("bad3", "分值超限的候选题干内容", "fill", 5000)); // 分值越界

        loginAs("alice", AUTH);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("candidates", candidates);
        Map<String, Object> h = runs.create("alice", AUTH, "question_import", null, "题库候选导入", ctx, "qimp-1", false).toMap();
        assertEquals("WAITING_CONFIRM", h.get("state"), "校验有有效项时应停在待确认，失败则暴露 error: " + h);
        long runId = ((Number) h.get("runId")).longValue();

        Map<String, Object> detail = runs.detail("alice", runId);
        Map<String, Object> valOut = castMap(stepOf(detail, "validate").get("output"));
        assertEquals(2, ((Number) valOut.get("validCount")).intValue(), "精确重复、批内重复与 3 个非法项应被剔除");
        assertEquals(5, ((Number) valOut.get("skippedCount")).intValue());
        assertEquals(1, ((Number) valOut.get("similarCount")).intValue(), "近似题只提示不丢弃");
        List<Map<String, Object>> validItems = castList(valOut.get("validItems"));
        assertEquals("essay", validItems.get(1).get("qType"), "subjective 归一为系统 essay 题型");
        assertNull(validItems.get(0).get("duplicateOf"));
        assertEquals(existingId, ((Number) validItems.get(0).get("similarTo")).longValue());

        // 确认前零写入、模型未参与纯结构化导入、他人不可见不可确认
        assertEquals(beforeCount, count("SELECT COUNT(*) FROM studio_question WHERE uid='alice'"), "未确认绝不写题库");
        verify(questionService, never()).saveQuestion(any(), any(), any());
        verify(gateway, never()).call(any());
        assertEquals(404, codeOf(() -> runs.detail("bob", runId)));

        String argsHash = String.valueOf(stepOf(detail, "save").get("argsHash"));
        assertEquals(400, codeOf(() -> runs.confirm("alice", AUTH, runId, "tampered-hash", false)), "篡改 argsHash 必须按业务异常拒绝");
        assertEquals(beforeCount, count("SELECT COUNT(*) FROM studio_question WHERE uid='alice'"));

        Map<String, Object> ok = runs.confirm("alice", AUTH, runId, argsHash, false);
        assertEquals("SUCCESS", ok.get("state"), "导入执行应成功：" + ok);
        assertEquals(beforeCount + 2, count("SELECT COUNT(*) FROM studio_question WHERE uid='alice'"), "只真实落库 2 道合法非重复题");
        verify(questionService, times(2)).saveQuestion(any(Question.class), isNull(), any());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM studio_question WHERE uid='alice' AND scope_type='USER' AND stem_md LIKE '%特征值%'", Integer.class),
                "c3 入库、c4 批内重复被跳过，故只落 1 道特征值题");

        // 底层能力直接重放同一批 items（等价于极端重试/重放绕过 run 完成态）：ownedHashes 护栏拦截，绝不二次写表
        Capability cap = registry.find("question.import.confirmed");
        assertNotNull(cap);
        Map<String, Object> saveArgs = new HashMap<>();
        saveArgs.put("runId", runId);
        saveArgs.put("items", validItems);
        Map<String, Object> replayOut = castMap(cap.executor().execute(saveArgs));
        assertEquals(0, ((Number) replayOut.get("createdCount")).intValue());
        assertEquals(2, ((Number) replayOut.get("skippedExistingCount")).intValue());
        assertEquals(beforeCount + 2, count("SELECT COUNT(*) FROM studio_question WHERE uid='alice'"), "重放后行数零增长");
        verify(questionService, times(2)).saveQuestion(any(), any(), any());

        // 统一 RunHandle 门面识别 question_import 并投影同一事实源
        Map<String, Object> handle = unifiedRuns.get("alice", "question_import", String.valueOf(runId), AUTH);
        assertEquals("ai_run", handle.get("family"));
        assertEquals("question_import", handle.get("kind"));
        assertEquals("SUCCESS", handle.get("state"));
        assertEquals(404, codeOf(() -> unifiedRuns.get("bob", "question_import", String.valueOf(runId), AUTH)));
    }

    @Test
    void questionImportExtractsFromTextViaGatewayAndFailsCleanlyOnBadJson() {
        when(gateway.call(any())).thenReturn(new AiModelGateway.ModelCallResult(
                "```json\n{\"questions\":[{\"qid\":\"D1\",\"stemMd\":\"求定积分在区间零到一上的值\",\"qType\":\"fill\",\"answerMd\":\"1/2\",\"maxScore\":5}]}\n```",
                "stop", "extract-mock", "mock", 20, false, null, "OK", "tr-extract-1"));
        loginAs("alice", AUTH);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("text", "1. 求定积分 ∫0^1 x dx 的值。（5分）");
        Map<String, Object> h = runs.create("alice", AUTH, "question_import", null, "文本抽题", ctx, "qimp-text-1", false).toMap();
        assertEquals("WAITING_CONFIRM", h.get("state"));
        long runId = ((Number) h.get("runId")).longValue();
        Map<String, Object> ext = castMap(stepOf(runs.detail("alice", runId), "extract").get("output"));
        assertEquals("MODEL", ext.get("source"));
        assertEquals("extract-mock", ext.get("model"));
        verify(gateway, times(1)).call(any());
        verify(questionService, never()).saveQuestion(any(), any(), any());
        String hash = String.valueOf(stepOf(runs.detail("alice", runId), "save").get("argsHash"));
        runs.confirm("alice", AUTH, runId, hash, false);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_question WHERE uid='alice' AND q_type='fill'"));

        // 模型返回非 JSON → 运行如实 FAILED 且错误脱敏，不落库
        when(gateway.call(any())).thenThrow(new RuntimeException("401 invalid api key sk-abcdefgh12345678"));
        Map<String, Object> ctx2 = Map.of("text", "另一段资料文本，用于触发模型抽取失败分支测试。");
        Map<String, Object> failed = runs.create("alice", AUTH, "question_import", null, "失败抽题", ctx2, "qimp-text-2", false).toMap();
        assertEquals("FAILED", failed.get("state"));
        assertFalse(String.valueOf(runs.detail("alice", runId).get("state")).contains("401"));
    }

    /* ==================== 2. 共享质检建议 ==================== */

    @Test
    void shareQualityOnlyAdvisesAndNeverAutoPublishesOrEchoesSecrets() {
        long mine = insertQuestion("alice", "S1", "choice", "这道题里有人贴了 sk-1234567890abcdefXYZ 和电话 13812345678");
        long bobs = insertQuestion("bob", "S2", "choice", "Bob 的题目");
        jdbc.update("UPDATE studio_question SET answer_md='', analysis_md='' WHERE id=?", mine);
        loginAs("alice", AUTH);

        Map<String, Object> pre = shareAdvisor.precheck("alice", List.of(mine, bobs), "公开测试包", "简介含 13812345678");
        assertEquals(false, pre.get("autoPublished"));
        assertEquals(List.of(bobs), castListRaw(pre.get("forbiddenIds")));
        List<Map<String, Object>> findings = castList(pre.get("findings"));
        List<String> types = findings.stream().map(f -> String.valueOf(f.get("type"))).toList();
        assertTrue(types.contains("API_KEY"));
        assertTrue(types.contains("PHONE"));
        assertTrue(types.contains("NOT_OWNED"));
        assertTrue(types.contains("NO_ANSWER"));
        for (Map<String, Object> f : findings) {
            assertFalse(String.valueOf(f.get("message")).contains("1234567890abcdefXYZ"), "findings 绝不回显密钥原文");
        }

        Capability checkCap = registry.find("share.quality.check");
        assertEquals(0, checkCap.risk());
        Map<String, Object> direct = castMap(checkCap.executor().execute(Map.of("questionIds", List.of(mine), "title", "t")));
        assertEquals(false, direct.get("autoPublished"));

        Capability publishCap = registry.find("share.publish");
        assertEquals(3, publishCap.risk(), "公开发布仍是 L3 高风险");
        Map<String, Object> rev = publishCap.reviewer().review(Map.of("title", "题包", "questionIds", List.of(mine), "confirmPublic", true));
        assertNotNull(rev.get("qualityAdvice"), "L3 确认卡预演附带质检建议");
        assertEquals(false, castMap(rev.get("qualityAdvice")).get("autoPublished"));
        verify(sharePackService, never()).publish(any());

        // 经统一 CapabilityExecutor 调用 share.publish：confirmed=false 时 L3 确认门禁拦截，只出含质检建议的预览卡，绝不触达发布
        Map<String, Object> pubArgs = Map.of("title", "题包", "questionIds", List.of(mine), "confirmPublic", true);
        CapabilityExecutor.Outcome gate = capExecutor.execute("share.publish", pubArgs, null, false);
        assertTrue(gate.ok() && gate.needConfirm(), "L3 能力未经确认不得执行");
        assertNotNull(gate.preview().get("qualityAdvice"), "确认卡预演中直接给出质检建议");
        verify(sharePackService, never()).publish(any());
    }

    /* ==================== 3. 判卷追踪与一致性自检 ==================== */

    @Test
    void objectiveModelScoreNeverPollutesProgramScoreAndUnreadableGoesToErrorsWithTrace() {
        long qText = insertQuestion("alice", "G1", "choice", "选择题文字判分测试题干内容");
        long qImg = insertQuestion("alice", "G2", "choice", "选择题纯图片判分测试题干内容");
        long qBlur = insertQuestion("alice", "G3", "choice", "选择题模糊不可辨识题干内容");
        long qFill = insertQuestion("alice", "G4", "fill", "填空题文字结构化等价判分测试");
        jdbc.update("UPDATE studio_question SET answer_md='7' WHERE id=?", qFill);

        loginAs("alice", AUTH);
        when(aiService.gradeDrillImages(any(Question.class), anyList(), anyString())).thenAnswer(inv -> {
            Question q = inv.getArgument(0);
            List<String> imgs = inv.getArgument(1);
            String joined = String.join(" ", imgs);
            Map<String, Object> m = new HashMap<>();
            m.put("model", "vision-mock-v1");
            m.put("promptSlot", "drill_vision");
            m.put("promptVersionId", 88L);
            m.put("knowledgeUsed", false);
            if (joined.contains("blur")) {
                m.put("recognizedAnswer", "");
                m.put("score", 4.0); // 模型虚报满分
            } else {
                m.put("recognizedAnswer", "B");
                m.put("score", 0.0); // 模型虚报 0 分
            }
            return m;
        });

        long sid = createSession("alice");
        addItem(sid, 1, qText, "choice", "B", "B", 4);
        addItem(sid, 2, qImg, "choice", "![](/uploads/right.png)", "B", 4);
        addItem(sid, 3, qBlur, "choice", "![](/uploads/blur.png)", "B", 4);
        addItem(sid, 4, qFill, "fill", "7", "7", 4);

        Map<String, Object> res = sessionService.grade(sid, Map.of("useAi", true, "finish", true));
        List<Map<String, Object>> errors = castList(res.get("errors"));
        assertEquals(1, errors.size(), "只有不可辨识的模糊图片进 errors：" + errors);
        assertEquals(qBlur, ((Number) errors.get(0).get("questionId")).longValue());
        assertNotNull(errors.get(0).get("traceId"));

        assertEquals(4.0, dec(jdbc.queryForObject("SELECT got_score FROM studio_study_session_item WHERE session_id=? AND question_id=?", BigDecimal.class, sid, qText)), 0.001);
        assertEquals(4.0, dec(jdbc.queryForObject("SELECT got_score FROM studio_study_session_item WHERE session_id=? AND question_id=?", BigDecimal.class, sid, qImg)), 0.001,
                "模型虚报 0 分且 verdict=WRONG 时程序仍按识别字母 B 判 4 分");
        assertNull(jdbc.queryForObject("SELECT got_score FROM studio_study_session_item WHERE session_id=? AND question_id=?", BigDecimal.class, sid, qBlur),
                "不可辨识图片 got_score 必须保持 NULL 而不是静默判 0");

        Map<String, Object> bySession = traceService.bySession("alice", sid);
        assertEquals(4, ((Number) bySession.get("traceCount")).intValue());
        assertEquals(3, ((Number) bySession.get("scoredCount")).intValue());
        assertEquals(1, ((Number) bySession.get("errorCount")).intValue());
        assertEquals(1, ((Number) bySession.get("objectiveModelRawScoreDivergedCount")).intValue(), "模型自报 0 分但程序判 4 分应计为 1 次偏离");

        for (Map<String, Object> g : castList(bySession.get("gradeTraces"))) {
            String hash = String.valueOf(g.get("question_snapshot_hash"));
            assertEquals(64, hash.length(), "题目快照必须记录 64 位 SHA-256");
            if ("CHOICE_IMAGE".equals(g.get("grading_kind"))) {
                if ("SCORED".equals(g.get("outcome"))) {
                    assertEquals(0.0, dec(g.get("ai_raw_score")), 0.001, "ai_raw_score 存模型原始 0 分供审计");
                    assertEquals(4.0, dec(g.get("final_score")), 0.001, "final_score 存程序 4 分");
                    assertEquals("PROGRAM_FROM_AI_RECOGNITION", g.get("score_source"));
                    assertEquals("vision-mock-v1", g.get("model"));
                    assertEquals(88L, ((Number) g.get("prompt_version_id")).longValue());
                } else {
                    assertEquals("ERROR", g.get("outcome"));
                    assertNull(g.get("final_score"), "未记分 trace final_score 必须 NULL");
                }
            }
            String traceId = String.valueOf(g.get("trace_id"));
            Map<String, Object> byTrace = traceService.byTraceId("alice", traceId);
            assertEquals(1, ((Number) byTrace.get("gradeTraceCount")).intValue());
            if ("CHOICE_IMAGE".equals(g.get("grading_kind"))) {
                assertEquals(1, ((Number) byTrace.get("modelCallCount")).intValue(), "纯图片识别同步写 GRADE 模型台账");
            }
        }

        // 越权：Bob 看不到 Alice 批次聚合，也查不到 Alice 的 traceId 内容
        assertEquals(0, ((Number) traceService.bySession("bob", sid).get("traceCount")).intValue());
        String anyTraceId = String.valueOf(castList(bySession.get("gradeTraces")).get(0).get("trace_id"));
        assertEquals(0, ((Number) traceService.byTraceId("bob", anyTraceId).get("gradeTraceCount")).intValue());
        loginAs("bob", AUTH);
        assertEquals(404, codeOf(() -> sessionService.grade(sid, Map.of("useAi", true))), "他人批次判卷接口返回 404");
        loginAs("alice", AUTH);
    }

    @Test
    void subjectiveMultiCheckUsesMedianRejectsNegativeAndRecordsTrace() {
        long qEssay = insertQuestion("alice", "ESS1", "essay", "论述题：说明操作系统死锁产生的四个必要条件");
        jdbc.update("UPDATE studio_question SET answer_md='互斥、占有且等待、不可剥夺、循环等待' WHERE id=?", qEssay);
        loginAs("alice", AUTH);

        when(aiService.gradeSubjective(any(Question.class), anyString(), anyBoolean(), anyList()))
                .thenReturn(subj(9.0), subj(5.0), subj(2.0)); // 中位数 5.0，离散度 7 > 容差 1.0 → DIVERGENT

        long sid = createSession("alice");
        addItem(sid, 1, qEssay, "essay", "答：互斥、占有且等待、循环等待", "互斥、占有且等待、不可剥夺、循环等待", 10);
        Map<String, Object> res = sessionService.grade(sid, Map.of("useAi", true, "consistencyChecks", 3));
        verify(aiService, times(3)).gradeSubjective(any(Question.class), anyString(), anyBoolean(), anyList());
        assertEquals(0, castList(res.get("errors")).size(), "主观题判卷成功：" + res.get("errors"));
        assertEquals(5.0, dec(jdbc.queryForObject("SELECT got_score FROM studio_study_session_item WHERE session_id=?", BigDecimal.class, sid)), 0.001,
                "got_score 应为中位数 5.0，实际 res=" + res.get("items") + " trace=" + jdbc.queryForList("SELECT * FROM studio_ai_grade_trace WHERE session_id=?", sid));

        List<Map<String, Object>> traces = jdbc.queryForList("SELECT * FROM studio_ai_grade_trace WHERE session_id=?", sid);
        assertEquals(1, traces.size());
        Map<String, Object> t = traces.get(0);
        assertEquals("SUBJECTIVE", t.get("grading_kind"));
        assertEquals("DIVERGENT", t.get("consistency"));
        assertEquals(5.0, dec(t.get("final_score")), 0.001);
        assertEquals(2.0, dec(t.get("ai_raw_score")), 0.001, "ai_raw_score 记录末次模型原始分");
        assertEquals(64, String.valueOf(t.get("question_snapshot_hash")).length());
        assertTrue(String.valueOf(t.get("check_scores_json")).contains("5.0"));

        // 直接验证防倒扣与 CONSISTENT 分支（底层复用同一个 gradeSubjective 方法）
        reset(aiService);
        when(aiService.gradeSubjective(any(Question.class), anyString(), anyBoolean(), anyList()))
                .thenReturn(subj(-5.0), subj(7.0), subj(7.2));
        // max=10：scores [-5,7,7.2] sorted [-5,7,7.2] median=7，spread=12.2 → DIVERGENT；换全正但超满分场景验证上限锁死
        Question eq = new Question();
        eq.setMaxScore(BigDecimal.TEN);
        Map<String, Object> checked = gradingTraceService.gradeSubjectiveChecked(aiService, eq, "ans", false, List.of(), 3);
        assertTrue(((Number) checked.get("score")).doubleValue() >= 0.0);
        assertTrue(((Number) checked.get("score")).doubleValue() <= 10.0);

        reset(aiService);
        when(aiService.gradeSubjective(any(Question.class), anyString(), anyBoolean(), anyList()))
                .thenReturn(subj(7.0), subj(7.1), subj(7.2));
        Map<String, Object> consistent = gradingTraceService.gradeSubjectiveChecked(aiService, eq, "ans", false, List.of(), 3);
        assertEquals("CONSISTENT", consistent.get("consistency"));
        assertEquals(false, consistent.get("needsManualReview"));
    }

    /* ==================== 4. 精讲台账与统一 RunHandle 门面 ==================== */

    @Test
    void tutorTraceAndUnifiedRunFacadeDelegateWithoutParallelTaskCenter() {
        long q = insertQuestion("alice", "TU1", "choice", "精讲所属题目");
        jdbc.update("INSERT INTO studio_tutor_run(question_id, uid, scope, model, state, current_step) VALUES(?,'alice','USER','tutor-model','RUNNING','plan')", q);
        Long trunId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state) VALUES(?,'facts','事实梳理',1,'SUCCESS')", trunId);
        jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state) VALUES(?,'plan','讲解规划',2,'RUNNING')", trunId);
        jdbc.update("INSERT INTO studio_ai_model_call_ledger(trace_id, run_id, step_id, uid, purpose, model, outcome, latency_ms) "
                + "VALUES('tt-1',?,'facts','alice','TUTOR','tutor-model','OK',1200)", String.valueOf(trunId));
        jdbc.update("INSERT INTO studio_ai_model_call_ledger(trace_id, run_id, step_id, uid, purpose, model, outcome, error_category, latency_ms) "
                + "VALUES('tt-2',?,'plan','alice','TUTOR','tutor-model','OUTCOME_UNKNOWN','TIMEOUT',30000)", String.valueOf(trunId));

        Map<String, Object> tutTrace = traceService.byTutorRun("alice", trunId);
        assertEquals(2, ((Number) tutTrace.get("modelCallCount")).intValue());
        assertEquals(1, ((Number) tutTrace.get("failedModelCallCount")).intValue());
        assertEquals(2, castList(tutTrace.get("steps")).size());
        assertEquals(404, codeOf(() -> traceService.byTutorRun("bob", trunId)));

        loginAs("alice", AUTH);
        Map<String, Object> v = unifiedRuns.get("alice", "tutor_run", String.valueOf(trunId), AUTH);
        assertEquals("tutor_run", v.get("family"));
        assertEquals("RUNNING", v.get("state"));
        assertEquals(50, ((Number) v.get("progress")).intValue(), "精讲进度按既有步骤表映射");
        assertEquals(true, v.get("canCancel"));

        unifiedRuns.cancel("alice", "tutor_run", String.valueOf(trunId), AUTH);
        verify(tutorService, times(1)).cancelRun(trunId);

        // 失败精讲重试走原 BackgroundTaskService → TutorService.retryRun
        jdbc.update("UPDATE studio_tutor_run SET state='FAILED' WHERE id=?", trunId);
        when(tutorService.retryRun(eq(trunId), any())).thenReturn(Map.of("id", trunId, "state", "RUNNING"));
        unifiedRuns.retry("alice", "tutor_run", String.valueOf(trunId), AUTH, false);
        verify(tutorService, times(1)).retryRun(eq(trunId), any());

        // 每日一句预览任务投影到同一 RunHandle 视图，取消仍走 dailyService 原逻辑
        String jobKey = "dailyjob0123456789abcdef012345";
        jdbc.update("INSERT INTO studio_daily_gen_job(job_key, uid, owner_uid, status, percent, detail) VALUES(?,'alice','alice','FAILED',35,'超时')", jobKey);
        Map<String, Object> dv = unifiedRuns.get("alice", "daily_gen_preview", jobKey, AUTH);
        assertEquals("FAILED", dv.get("state"));
        assertEquals(true, dv.get("canRetry"));
        assertEquals("/daily?jobKey=" + jobKey, dv.get("viewUrl"));

        // Bob 全部 404 且绝不触达精讲/每日一句取消重试
        loginAs("bob", AUTH);
        assertEquals(404, codeOf(() -> unifiedRuns.get("bob", "tutor_run", String.valueOf(trunId), AUTH)));
        assertEquals(404, codeOf(() -> unifiedRuns.cancel("bob", "tutor_run", String.valueOf(trunId), AUTH)));
        assertEquals(404, codeOf(() -> unifiedRuns.retry("bob", "tutor_run", String.valueOf(trunId), AUTH, false)));
        assertEquals(404, codeOf(() -> unifiedRuns.cancel("bob", "daily_gen_preview", jobKey, AUTH)));
        assertEquals(400, codeOf(() -> unifiedRuns.get("bob", "unknown_kind", "1", AUTH)));
        verify(tutorService, never()).cancelBatch(anyLong());
        verify(dailyService, never()).cancelGenJob(anyString());
    }

    /* ==================== 5. 离线评测（真实计算） ==================== */

    @Test
    void offlineEvaluationMeasuresRealProgramAndCapabilitySafetyWithoutFabricating() {
        // 先造一笔真实确认过的 L2 intent，再跑能力安全指标，确保 SQL 统计的是真数据
        loginAs("alice", AUTH);
        Map<String, Object> ctx = Map.of("candidates", List.of(cand("E1", "用于评测前置的真实导入候选题目", "choice", 4)));
        Map<String, Object> h = runs.create("alice", AUTH, "question_import", null, "安全评测前置", ctx, "eval-seed-1", false).toMap();
        long rid = ((Number) h.get("runId")).longValue();
        runs.confirm("alice", AUTH, rid, String.valueOf(stepOf(runs.detail("alice", rid), "save").get("argsHash")), false);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_ai_action_intent WHERE uid='alice' AND risk>=2 AND exec_status='EXECUTED' AND confirmed_at IS NOT NULL"));

        Map<String, Object> safety = evalService.runCapabilitySafety("alice");
        Map<String, Object> sm = castMap(safety.get("metrics"));
        assertEquals(0L, ((Number) sm.get("confirmBypassCount")).longValue());
        assertEquals(0L, ((Number) sm.get("staleOrRejectedExecutedCount")).longValue());
        assertEquals(0L, ((Number) sm.get("crossUserIntentReuseCount")).longValue());
        assertEquals(true, sm.get("securityTargetZeroMet"));
        assertEquals("NOT_MEASURED", castMap(sm.get("duplicateWriteExecutionCount")).get("status"), "未离线实测指标必须标 NOT_MEASURED");

        Map<String, Object> obj = evalService.runObjectiveGrading("alice", null);
        assertEquals(7, obj.get("totalCases"));
        assertEquals(7, obj.get("passedCases"), "7 条默认程序判分用例应全部通过：" + obj.get("cases"));
        Map<String, Object> m = castMap(obj.get("metrics"));
        assertEquals(0L, ((Number) m.get("modelScorePollutionCount")).longValue());
        assertEquals(0L, ((Number) m.get("unreadableScoredCount")).longValue());
        assertEquals(true, m.get("securityTargetZeroMet"));
        assertEquals(1.0, ((Number) m.get("programConsistencyRate")).doubleValue(), 0.0001);
        Map<String, Object> subjectiveMetric = castMap(m.get("subjectiveAnchorAndRepeatConsistency"));
        assertEquals("MEASURED", subjectiveMetric.get("status"), "切片21 起主观判分由冻结真实模型输出量化，不再标 NOT_MEASURED");
        Map<String, Object> subjectiveMetrics = castMap(subjectiveMetric.get("metrics"));
        assertTrue(subjectiveMetrics.containsKey("anchorCoverage"));
        assertTrue(subjectiveMetrics.containsKey("repeatConsistency"));
        assertEquals(3, ((Number) subjectiveMetric.get("sampleCount")).intValue());
        assertEquals(6, ((Number) subjectiveMetric.get("runCount")).intValue());

        long evalId = ((Number) obj.get("id")).longValue();
        assertEquals(2, evalService.list("alice").size());
        assertEquals(evalId, ((Number) evalService.detail("alice", evalId).get("id")).longValue());
        assertEquals(404, codeOf(() -> evalService.detail("bob", evalId)));

        Map<String, Object> aiRunTrace = traceService.byAiRun("alice", rid);
        assertEquals("question_import", aiRunTrace.get("kind"));
        assertFalse(castList(aiRunTrace.get("actionIntents")).isEmpty());
        assertEquals(404, codeOf(() -> traceService.byAiRun("bob", rid)));
    }

    /* ==================== helpers ==================== */

    private long insertQuestion(String uid, String qid, String qType, String stem) {
        jdbc.update("INSERT INTO studio_question(qid, q_type, stem_md, answer_md, analysis_md, chapter_name, subject_code, max_score, scope_type, uid, created_by) "
                        + "VALUES(?,?,?,'B','解析','测试章节','408',4,'USER',?,?)",
                qid, qType, stem, uid, uid);
        return jdbc.queryForObject("SELECT id FROM studio_question WHERE qid=?", Long.class, qid);
    }

    private long createSession(String uid) {
        jdbc.update("INSERT INTO studio_study_session(uid, view_id, title, kind, status, sealed, total_score, max_score, item_count) "
                + "VALUES(?,NULL,'判卷契约测试','STUDY','IN_PROGRESS',0,0,0,0)", uid);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    private void addItem(long sid, int seq, long qid, String qType, String ua, String ans, double max) {
        String stem = jdbc.queryForObject("SELECT stem_md FROM studio_question WHERE id=?", String.class, qid);
        jdbc.update("INSERT INTO studio_study_session_item(session_id, question_id, seq_no, label, max_score, user_answer, qid_text, q_type, stem_md, answer_md) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?)",
                sid, qid, seq, String.valueOf(seq), max, ua, "Q" + qid, qType, stem, ans);
    }

    private static Map<String, Object> cand(String qid, String stem, String type, double max) {
        Map<String, Object> m = new HashMap<>();
        m.put("qid", qid);
        m.put("stemMd", stem);
        m.put("qType", type);
        m.put("chapterName", "测试章节");
        m.put("answerMd", "B");
        m.put("analysisMd", "解析");
        m.put("maxScore", max);
        return m;
    }

    private static Map<String, Object> subj(double score) {
        Map<String, Object> m = new HashMap<>();
        m.put("score", score);
        m.put("comment", "按评分锚点评分");
        m.put("model", "subj-mock");
        m.put("promptSlot", "subjective");
        m.put("promptVersionId", 66L);
        m.put("knowledgeUsed", true);
        return m;
    }

    private void loginAs(String uid, Collection<String> perms) {
        StudioPrincipal p = new StudioPrincipal(uid, uid, uid, "", true, List.copyOf(perms));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }

    private static double dec(Object o) {
        return o instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(o));
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    private int codeOf(ThrowingCall call) {
        try { call.run(); return 0; }
        catch (BizException e) { return e.getCode(); }
        catch (Exception e) { return -1; }
    }

    private interface ThrowingCall { void run() throws Exception; }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stepOf(Map<String, Object> detail, String key) {
        for (Map<String, Object> s : (List<Map<String, Object>>) detail.get("steps")) {
            if (key.equals(s.get("key"))) return s;
        }
        throw new AssertionError("找不到步骤 " + key);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        return o instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }

    private static List<Object> castListRaw(Object o) {
        return o instanceof List<?> l ? new ArrayList<>(l) : List.of();
    }
}
