package com.kaoyan.studio.modules.study.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.MemoryService;
import com.kaoyan.studio.modules.ai.TutorService;
import com.kaoyan.studio.modules.ai.capability.CapabilityExecutor;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import com.kaoyan.studio.modules.ai.run.AiRunScenario;
import com.kaoyan.studio.modules.ai.run.AiRunService;
import com.kaoyan.studio.modules.ai.run.IntentRouter;
import com.kaoyan.studio.modules.ai.run.PlanValidator;
import com.kaoyan.studio.modules.ai.run.StudyPlanScenario;
import com.kaoyan.studio.modules.ai.v2.ActionIntentService;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.ai.v2.CapabilitySchemaValidator;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.kb.KbIndexService;
import com.kaoyan.studio.modules.kb.KbSearchService;
import com.kaoyan.studio.modules.kb.KbService;
import com.kaoyan.studio.modules.kb.KbSourceExtractor;
import com.kaoyan.studio.modules.note.NoteService;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 切片 4 学习闭环契约测试（真实 MySQL 13307 沙箱）：
 * 证据化薄弱诊断（证据不足给不确定、证据链可回链、随新证据更新非永久标签、周期复评 delta）、
 * AI 诊断防编造引用与模型故障降级、study_plan 场景「预演 → 用户确认 → 生效」无平行写入、
 * 推荐理由与证据完整、run 幂等与归属隔离、越权计划生效被硬拒绝。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class LearningLoopMySqlTest {

    private static final String DB = "bg_slice4_learning";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";
    private static final List<String> ALICE_AUTH = List.of("ai:use", "study:self", "library:own");
    private static final List<String> BOB_AUTH = List.of("ai:use", "study:self", "library:own");

    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;
    private final ObjectMapper om = new ObjectMapper();
    private MasteryService masteryService;
    private StudyPlanService studyPlanService;
    private CapabilityRegistry registry;
    private AiRunService runs;
    private AiModelGateway gateway;
    private StudioUserDetailsService userDetailsService;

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

        Integer learnerRole = jdbc.queryForObject("SELECT id FROM studio_sys_role WHERE code='LEARNER'", Integer.class);
        for (String u : List.of("alice", "bob")) {
            jdbc.update("INSERT INTO studio_sys_user(id, username, password_hash, display_name, status) VALUES(?,?,?,?, 'ACTIVE')",
                    u, u, "x", u);
            jdbc.update("INSERT INTO studio_sys_user_role(user_id, role_id) VALUES(?,?)", u, learnerRole);
        }

        masteryService = new MasteryService(jdbc, om);
        studyPlanService = new StudyPlanService(jdbc, om, masteryService);
        OwnershipGuard guard = new OwnershipGuard(jdbc);
        registry = new CapabilityRegistry(jdbc, mock(QuestionService.class),
                new NoteService(jdbc, guard, mock(BankService.class), mock(UndoService.class)),
                mock(SubsystemService.class), mock(KbService.class), mock(KbIndexService.class),
                mock(KbSearchService.class), mock(KbSourceExtractor.class), mock(MemoryService.class),
                mock(com.kaoyan.studio.modules.governance.SharePackService.class), guard, mock(UndoService.class));
        registry.setStudyPlanService(studyPlanService);

        CapabilityExecutor executor = new CapabilityExecutor(registry, jdbc);
        CapabilitySchemaValidator schemaValidator = new CapabilitySchemaValidator(om);
        ActionIntentService intents = new ActionIntentService(jdbc, registry, executor, schemaValidator, om);
        IntentRouter router = new IntentRouter(List.of(new StudyPlanScenario(masteryService, studyPlanService)));
        PlanValidator planValidator = new PlanValidator(registry, schemaValidator);
        userDetailsService = new StudioUserDetailsService(jdbc);
        gateway = mock(AiModelGateway.class);

        runs = new AiRunService(jdbc, om, router, planValidator, intents, Runnable::run, userDetailsService);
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

    @Test
    void insufficientEvidenceProducesNullMasteryAndVerifiableEvidenceChain() {
        long q1 = question("alice", "T1", "树与二叉树", 4);
        long q2 = question("alice", "T2", "树与二叉树", 4);
        answer("alice", q1, 4, 4);
        answer("alice", q2, 3, 4);

        List<Map<String, Object>> states = masteryService.recomputeAndSave("alice");
        assertEquals(1, states.size());
        Map<String, Object> s = states.get(0);
        assertEquals("INSUFFICIENT", s.get("status"));
        assertNull(s.get("masteryScore"), "证据不足时绝不强行输出精确掌握度");
        assertEquals("LOW", s.get("confidence"));
        assertTrue(String.valueOf(s.get("statusLabel")).contains("不确定"));

        List<Map<String, Object>> ev = castList(s.get("evidence"));
        assertEquals(2, ev.size(), "证据不足也应完整给出观测证据");
        for (Map<String, Object> e : ev) {
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_session_item i "
                    + "JOIN studio_study_session ss ON ss.id=i.session_id "
                    + "WHERE i.id=? AND i.session_id=? AND i.question_id=? AND ss.uid='alice'",
                    Integer.class, e.get("itemId"), e.get("sessionId"), e.get("questionId"));
            assertEquals(1, n, "每条证据必须能回链到具体作答批次与条目");
        }
    }

    @Test
    void masteryIsUpdatableWithNewEvidenceAndReviewComputesDelta() {
        long q1 = question("alice", "OS1", "进程调度", 4);
        long q2 = question("alice", "OS2", "进程调度", 4);
        long q3 = question("alice", "OS3", "进程调度", 4);
        answer("alice", q1, 0, 4);
        answer("alice", q2, 0, 4);
        answer("alice", q3, 0, 4);

        List<Map<String, Object>> s1 = masteryService.recomputeAndSave("alice");
        Map<String, Object> weak = s1.get(0);
        assertEquals("WEAK", weak.get("status"));
        double weakScore = ((Number) weak.get("masteryScore")).doubleValue();
        long rowId = jdbc.queryForObject("SELECT id FROM studio_ai_mastery_state WHERE uid='alice' AND kp_key=?",
                Long.class, weak.get("kpKey"));

        // 新证据：后续 9 次作答全满分 → 状态应改善而非永久薄弱标签
        for (int i = 0; i < 9; i++) answer("alice", i % 3 == 0 ? q1 : (i % 3 == 1 ? q2 : q3), 4, 4);
        Map<String, Object> review = masteryService.review("alice");
        List<Map<String, Object>> items = castList(review.get("items"));
        assertEquals(1, items.size());
        Map<String, Object> after = items.get(0);
        assertNotEquals("WEAK", after.get("status"), "新证据加入后薄弱状态必须可更新");
        assertEquals(weakScore, ((Number) after.get("prevMasteryScore")).doubleValue(), 0.01);
        assertNotNull(after.get("delta"));
        assertTrue(((Number) after.get("delta")).doubleValue() > 0, "满分新证据后 delta 应为正");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_mastery_state WHERE uid='alice'", Integer.class),
                "重算必须 UPSERT 同一行而不是堆积快照行");
        assertEquals(rowId, jdbc.queryForObject("SELECT id FROM studio_ai_mastery_state WHERE uid='alice'", Long.class));
    }

    @Test
    void aiDiagnosisDropsHallucinatedCitationsAndSurvivesModelFailure() {
        long q1 = question("alice", "DS1", "死锁", 5);
        answer("alice", q1, 1, 5);
        answer("alice", q1, 0, 5);
        long q2 = question("alice", "DS2", "死锁", 5);
        answer("alice", q2, 1, 5);
        Map<String, Object> prog = masteryService.recomputeAndSave("alice").get(0);
        String kpKey = String.valueOf(prog.get("kpKey"));

        when(gateway.call(any())).thenReturn(new AiModelGateway.ModelCallResult(
                "{\"items\":[{\"kpKey\":\"" + kpKey + "\",\"summary\":\"死锁条件理解不牢，建议重练资源分配题\","
                        + "\"citedQuestionIds\":[" + q1 + ", 999999]}]}",
                "stop", "mock", "mock", 12, false, null, "OK", "t-1"));

        Map<String, Object> res = masteryService.diagnoseWithAi("alice", null, gateway);
        assertEquals(true, res.get("aiDiagnosed"));
        assertTrue(((Number) res.get("droppedCitations")).intValue() >= 1, "编造的题目 id 必须被剔除并计数");
        Map<String, Object> item = castList(res.get("items")).get(0);
        assertEquals(List.of((int) q1).stream().map(Number::longValue).toList(), toLongList(item.get("citedQuestionIds")));
        assertEquals(prog.get("masteryScore"), item.get("masteryScore"), "AI 解释不得覆盖程序掌握度");
        assertEquals(prog.get("masteryScore"), masteryService.listStates("alice").get(0).get("masteryScore"));
        assertNotNull(masteryService.listStates("alice").get(0).get("aiSummary"));

        // 模型故障不拖垮核心学习诊断
        reset(gateway);
        when(gateway.call(any())).thenThrow(new RuntimeException("provider timeout sk-secretvalue123456789"));
        Map<String, Object> degraded = masteryService.diagnoseWithAi("alice", null, gateway);
        assertEquals(false, degraded.get("aiDiagnosed"));
        assertNotNull(degraded.get("aiError"));
        assertFalse(String.valueOf(degraded.get("aiError")).contains("sk-secretvalue123456789"), "错误信息必须脱敏");
        assertEquals(prog.get("masteryScore"), castList(degraded.get("items")).get(0).get("masteryScore"));
    }

    @Test
    void studyPlanRunPreviewsConfirmsOnceWithEvidenceAndReasonsAndIsolatesUsers() {
        long w1 = question("alice", "AL1", "链表", 4);
        long w2 = question("alice", "AL2", "链表", 4);
        long clean = question("alice", "AL3", "链表", 4);
        // 构造「链表」薄弱证据（3 题 4 次作答得分率 25%）
        answer("alice", w1, 0, 4);
        answer("alice", w2, 1, 4);
        answer("alice", clean, 0, 4);
        answer("alice", w1, 0, 4);
        // 一道在错题池中的本人题 + Bob 的同章节题（绝不能被选进 Alice 的计划）
        jdbc.update("INSERT INTO studio_wrong_pool_item(uid, question_id, status, source, wrong_count) VALUES('alice',?,'IN','STUDY_WRONG',2)", w1);
        long bobQ = question("bob", "B1", "链表", 4);
        long aliceOtherKp = question("alice", "NET1", "网络层", 4);

        loginAs("alice", ALICE_AUTH);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("limit", 6);
        ctx.put("title", "链表补强计划");
        Map<String, Object> h = runs.create("alice", ALICE_AUTH, "study_plan", null, "链表补强", ctx, "plan-run-1", false).toMap();

        assertEquals("WAITING_CONFIRM", h.get("state"));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_ai_study_plan WHERE uid='alice'"), "未确认绝不落学习计划");

        Map<String, Object> detail = runs.detail("alice", (Long) h.get("runId"));
        String argsHash = String.valueOf(stepOf(detail, "save").get("argsHash"));
        Map<String, Object> recOut = stepOf(detail, "recommend").get("output") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        assertEquals(false, recOut.get("insufficientOnly"));
        List<Map<String, Object>> previewItems = castList(recOut.get("items"));
        assertFalse(previewItems.isEmpty());
        assertEquals(w1, ((Number) previewItems.get(0).get("questionId")).longValue(), "错题池题目应优先推荐");
        for (Map<String, Object> it : previewItems) {
            assertFalse(String.valueOf(it.get("reason")).isBlank(), "每条推荐必须写明为什么推荐");
            assertFalse(castOrMap(it.get("evidence")).isEmpty(), "每条推荐必须带证据引用");
            assertNotEquals(bobQ, ((Number) it.get("questionId")).longValue(), "不得推荐他人私有题");
        }

        // 防篡改哈希、他人确认均被拒
        assertThrows(BizException.class, () -> runs.confirm("alice", ALICE_AUTH, (Long) h.get("runId"), "forged-hash", false));
        assertEquals(404, codeOf(() -> runs.confirm("bob", BOB_AUTH, (Long) h.get("runId"), argsHash, false)));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_ai_study_plan"));

        // 正常确认生效
        Map<String, Object> confirmed = runs.confirm("alice", ALICE_AUTH, (Long) h.get("runId"), argsHash, false);
        assertEquals("SUCCESS", confirmed.get("state"));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_ai_study_plan WHERE uid='alice' AND state='ACTIVE'"));
        long planId = jdbc.queryForObject("SELECT id FROM studio_ai_study_plan WHERE uid='alice'", Long.class);
        assertEquals("plan:" + planId, confirmed.get("resultRef"), "学习计划生效后 resultRef 应指向 plan:<id>");
        Object rawSaveOut = stepOf(runs.detail("alice", (Long) h.get("runId")), "save").get("output");
        Map<?, ?> saveOut = rawSaveOut instanceof Map<?, ?> m ? m : Map.of();
        Object rawIntentRes = saveOut.get("intentResult");
        Map<?, ?> intentRes = rawIntentRes instanceof Map<?, ?> m ? m : Map.of();
        Object rawData = intentRes.get("data");
        Map<?, ?> dataMap = rawData instanceof Map<?, ?> m ? m : intentRes;
        assertEquals(planId, ((Number) dataMap.get("planId")).longValue());

        Map<String, Object> planDetail = studyPlanService.detail("alice", planId);
        List<Map<String, Object>> savedItems = castList(planDetail.get("items"));
        assertFalse(savedItems.isEmpty());
        for (Map<String, Object> it : savedItems) {
            assertFalse(String.valueOf(it.get("reason")).isEmpty());
            assertFalse(castOrMap(it.get("evidence")).isEmpty());
            Integer owned = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question WHERE id=? AND uid='alice' AND scope_type='USER'",
                    Integer.class, it.get("questionId"));
            assertEquals(1, owned);
        }
        assertEquals(404, codeOf(() -> studyPlanService.detail("bob", planId)), "他人计划详情不可见");
        assertEquals(0, studyPlanService.list("bob").size(), "他人计划列表不可见");
        assertEquals(404, codeOf(() -> runs.detail("bob", (Long) h.get("runId"))));

        // run 级幂等：同一 runId 再次 activate 直接复用原 plan
        Map<String, Object> again = studyPlanService.activate("alice", (Long) h.get("runId"), "链表补强计划", "goal",
                savedItems, "summary");
        assertEquals(true, again.get("reused"));
        assertEquals(planId, ((Number) again.get("planId")).longValue());
        assertEquals(1, count("SELECT COUNT(*) FROM studio_ai_study_plan WHERE uid='alice'"));
        // 已完成的 run 再 confirm 也不重复写
        assertThrows(BizException.class, () -> runs.confirm("alice", ALICE_AUTH, (Long) h.get("runId"), argsHash, false));
        assertEquals(savedItems.size(), count("SELECT COUNT(*) FROM studio_ai_study_plan_item WHERE plan_id=" + planId));
    }

    @Test
    void crossUserQuestionInPlanActivationIsRejectedBeforeAnyInsert() {
        long bobQ = question("bob", "BX1", "信号", 2);
        List<Map<String, Object>> evil = List.of(new HashMap<>(Map.of("questionId", bobQ, "kpKey", "408:信号", "reason", "x")));
        assertEquals(403, codeOf(() -> studyPlanService.activate("alice", 888L, "恶意计划", "", evil, "")));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_ai_study_plan"), "归属校验失败前不能产生半截计划");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_ai_study_plan_item"));

        // 证据不足用户的推荐诚实标 insufficientOnly
        question("bob", "B2", "信号", 2);
        Map<String, Object> rec = studyPlanService.recommend("bob", 4);
        assertEquals(true, rec.get("insufficientOnly"));
        assertFalse(castList(rec.get("items")).isEmpty());
        assertTrue(String.valueOf(castList(rec.get("items")).get(0).get("reason")).contains("证据"));
        assertNotEquals(bobQ, 0L);
    }

    /* ==================== helpers ==================== */

    private long question(String uid, String qid, String chapter, double maxScore) {
        jdbc.update("INSERT INTO studio_question(qid, q_type, stem_md, answer_md, chapter_name, subject_code, max_score, scope_type, uid, created_by) "
                        + "VALUES(?,?,?,?,?, '408', ?, 'USER', ?, ?)",
                qid, "choice", "题干：" + qid + " 内容", "A", chapter, maxScore, uid, uid);
        return jdbc.queryForObject("SELECT id FROM studio_question WHERE qid=?", Long.class, qid);
    }

    private void answer(String uid, long qid, double got, double max) {
        jdbc.update("INSERT INTO studio_study_session(uid, title, kind, status, max_score, total_score) VALUES(?,?, 'STUDY', 'GRADED', ?, ?)",
                uid, "测试作答", max, got);
        Long sid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("INSERT INTO studio_study_session_item(session_id, question_id, seq_no, q_type, max_score, got_score, is_ok, judged_at, user_answer) "
                        + "VALUES(?,?,1,'choice',?,?,?,NOW(3),'A')",
                sid, qid, max, got, got >= max ? 1 : 0);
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
    private static List<Map<String, Object>> castList(Object o) {
        return o instanceof List<?> ? (List<Map<String, Object>>) o : List.of();
    }

    private static Map<?, ?> castOrMap(Object o) { return o instanceof Map<?, ?> m ? m : Map.of(); }

    private static List<Long> toLongList(Object o) {
        List<Long> out = new ArrayList<>();
        for (Object x : (List<?>) o) out.add(((Number) x).longValue());
        return out;
    }
}
