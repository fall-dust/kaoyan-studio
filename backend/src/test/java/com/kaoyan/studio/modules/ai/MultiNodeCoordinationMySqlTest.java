package com.kaoyan.studio.modules.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.account.AccountCancelService;
import com.kaoyan.studio.modules.ai.capability.CapabilityExecutor;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import com.kaoyan.studio.modules.ai.v2.CapabilitySchemaValidator;
import com.kaoyan.studio.modules.ai.capability.CapabilityToolBridge;
import com.kaoyan.studio.modules.ai.v2.ActionIntentService;
import com.kaoyan.studio.modules.ai.run.AiRunScenario;
import com.kaoyan.studio.modules.ai.run.AiRunService;
import com.kaoyan.studio.modules.ai.run.IntentRouter;
import com.kaoyan.studio.modules.ai.run.PlanValidator;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.kb.KbIndexService;
import com.kaoyan.studio.modules.kb.KbSearchService;
import com.kaoyan.studio.modules.kb.KbService;
import com.kaoyan.studio.modules.kb.KbSourceExtractor;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import com.kaoyan.studio.modules.kb.KbChunkService;
import com.kaoyan.studio.modules.kb.v2.KbIndexWorker;
import com.kaoyan.studio.modules.kb.v2.KbOutboxService;
import com.kaoyan.studio.modules.kb.v2.KbRevisionService;
import com.kaoyan.studio.modules.kb.v2.VectorIndexGateway;
import com.kaoyan.studio.modules.kb.v2.VectorIndexGatewayRouter;
import com.kaoyan.studio.modules.kb.v2.VectorIndexGateway.VectorPoint;
import com.kaoyan.studio.modules.kb.v2.VectorIndexGateway.VectorQuery;
import com.kaoyan.studio.modules.kb.v2.VectorIndexGateway.VectorHit;
import com.kaoyan.studio.modules.note.NoteService;
import com.kaoyan.studio.modules.undo.UndoService;
import com.kaoyan.studio.modules.paper.ViewService;
import com.kaoyan.studio.modules.rbac.RbacService;
import com.kaoyan.studio.modules.setting.SystemSettingService;
import com.kaoyan.studio.modules.subsystem.SubsystemService;
import com.kaoyan.studio.security.OwnershipGuard;
import com.kaoyan.studio.security.StudioPrincipal;
import com.kaoyan.studio.security.StudioUserDetailsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.StreamUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 切片 5 多节点协调契约测试（真实 MySQL 13307 沙箱，两个独立 JdbcTemplate/服务实例模拟两个节点）：
 * 跨实例 SSE 流租约互斥与停止、租约丢失不误写；精讲启动恢复不误杀有效租约、RUNNING 唯一约束与重试租约 CAS；
 * AI run / KB worker 旧租约持有者迟到结果与收尾隔离；注销清理跨实例命名锁互斥。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class MultiNodeCoordinationMySqlTest {

    private static final String DB = "bg_slice5_multinode";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";
    private static final String UID_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa01";
    private static final String UID_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbb01";
    private static final String UID_P = "cccccccccccccccccccccccccccccc01";
    private static final List<String> AUTH = List.of("ai:use", "study:self", "library:own");

    private JdbcTemplate jdbcA;
    private JdbcTemplate jdbcB;
    private final ObjectMapper om = new ObjectMapper();

    private static String url(String db) {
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
        jdbcA = new JdbcTemplate(new DriverManagerDataSource(url(DB), "root", ""));
        jdbcB = new JdbcTemplate(new DriverManagerDataSource(url(DB), "root", ""));

        Integer learnerRole = jdbcA.queryForObject("SELECT id FROM studio_sys_role WHERE code='LEARNER'", Integer.class);
        for (String uid : List.of(UID_A, UID_B, UID_P)) {
            String uname = "user_" + uid.substring(uid.length() - 4);
            jdbcA.update("INSERT INTO studio_sys_user(id, username, password_hash, display_name, status) VALUES(?,?,?,?, 'ACTIVE')",
                    uid, uname, "x", uname);
            jdbcA.update("INSERT INTO studio_sys_user_role(user_id, role_id) VALUES(?,?)", uid, learnerRole);
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
    }

    private void loginAs(String uid) {
        StudioPrincipal p = new StudioPrincipal(uid, uid, uid, "", true, AUTH);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    /** DriverManagerDataSource 每次新开物理连接，必须用 GeneratedKeyHolder 在同一 Statement 上取自增主键 */
    private long insertId(JdbcTemplate jdbc, String sql, Object... args) {
        org.springframework.jdbc.support.GeneratedKeyHolder kh = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            java.sql.PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, kh);
        return kh.getKey().longValue();
    }

    private long newChatSession(String uid, String lastUser) {
        long sid = insertId(jdbcA, "INSERT INTO studio_ai_chat_session(uid, title) VALUES(?, '多节点测试会话')", uid);
        jdbcA.update("INSERT INTO studio_ai_chat_message(session_id, role, content) VALUES(?,?,?)", sid, "user", lastUser);
        return sid;
    }

    private ChatService newChatService(JdbcTemplate jdbc, AiEngine engine, AiService aiService,
                                       PromptService ps, SubsystemService sub) {
        when(ps.render(eq("chat"), any())).thenReturn(new PromptService.RenderedPrompt(1L, 1L, 1, "chat", "系统", "用户"));
        lenient().when(sub.listCurrentUserVisibleMenus()).thenReturn(List.of());
        lenient().when(sub.listVisible(any())).thenReturn(List.of());
        MemoryService mem = mock(MemoryService.class);
        lenient().when(mem.buildPromptBlock(anyInt())).thenReturn("");
        return new ChatService(jdbc, new com.kaoyan.studio.modules.ai.v2.AiModelGateway(mock(com.kaoyan.studio.modules.ai.AiServiceProviderHolder.class), engine, jdbc, new com.kaoyan.studio.modules.ai.v2.ContextAssembler()), aiService, ps, mock(ViewService.class), sub, mock(KbContextService.class),
                mem, mock(CapabilityToolBridge.class), mock(CapabilityExecutor.class));
    }

    @Test
    void chatStreamLeaseIsExclusiveAcrossInstancesAndStaleReleaseNeverClearsNewOwner() {
        loginAs(UID_A);
        long sid = newChatSession(UID_A, "多节点流锁测试");
        ChatService chatA = newChatService(jdbcA, mock(AiEngine.class), mock(AiService.class), mock(PromptService.class), mock(SubsystemService.class));
        ChatService chatB = newChatService(jdbcB, mock(AiEngine.class), mock(AiService.class), mock(PromptService.class), mock(SubsystemService.class));

        assertTrue(chatA.tryAcquireStream(sid), "节点 A 首次获取流租约成功");
        assertFalse(chatB.tryAcquireStream(sid), "节点 B 对同一会话并发获取流租约必须失败（DB 全局互斥）");

        // 节点 B 发起停止（模拟负载均衡把 /stop 路由到另一实例）：A 的轮询必须读到取消标记
        chatB.stopReply(sid);
        String tokenA = jdbcA.queryForObject("SELECT stream_owner FROM studio_ai_chat_session WHERE id=?", String.class, sid);
        assertEquals(1, chatA.checkStreamState(sid, tokenA), "跨实例停止应置 stream_cancel_requested=1 被 A 读到");

        // A 释放后 B 获取；再把 B 的租约改为过期让 A 接管，随后旧持有者 B 迟到释放不得清掉 A 的租约
        chatA.releaseStream(sid);
        assertNull(jdbcA.queryForObject("SELECT stream_owner FROM studio_ai_chat_session WHERE id=?", String.class, sid));
        assertTrue(chatB.tryAcquireStream(sid));
        String tokenB = jdbcA.queryForObject("SELECT stream_owner FROM studio_ai_chat_session WHERE id=?", String.class, sid);
        assertNotEquals(tokenA, tokenB, "每次获取必须生成新令牌，旧持有者无法冒充");

        jdbcA.update("UPDATE studio_ai_chat_session SET stream_lease_until=DATE_SUB(NOW(3), INTERVAL 5 SECOND) WHERE id=?", sid);
        assertTrue(chatA.tryAcquireStream(sid), "租约过期后其他实例可接管");
        assertEquals(2, chatB.checkStreamState(sid, tokenB), "旧持有者应立即识别自己已丢失租约");

        // B 迟到释放（模拟 B 的流 finally 延迟执行）
        chatB.releaseStream(sid);
        String ownerAfterBRelease = jdbcA.queryForObject("SELECT stream_owner FROM studio_ai_chat_session WHERE id=?", String.class, sid);
        assertNotEquals(tokenB, ownerAfterBRelease, "旧令牌释放绝不能清掉新持有者的流租约");
        assertEquals(0, chatA.checkStreamState(sid, jdbcA.queryForObject("SELECT stream_owner FROM studio_ai_chat_session WHERE id=?", String.class, sid)));
        chatA.releaseStream(sid);
    }

    @Test
    void chatStreamCrossNodeStopSavesPartialButLeaseLossDropsLateResult() throws Exception {
        loginAs(UID_A);
        AiEngine engine = mock(AiEngine.class);
        AiService aiService = mock(AiService.class);
        when(aiService.activeProvider()).thenReturn(new AiEngine.ProviderConfig(1L, "fake", "http://127.0.0.1:1/v1", "sk-test", "fake-model"));
        PromptService ps = mock(PromptService.class);
        when(ps.render(eq("chat"), any())).thenReturn(new PromptService.RenderedPrompt(1L, 1L, 1, "chat", "系统", "用户"));
        SubsystemService sub = mock(SubsystemService.class);
        when(sub.listCurrentUserVisibleMenus()).thenReturn(List.of());
        when(sub.listVisible(any())).thenReturn(List.of());

        // 模拟真实模型流：按 cancelled 供应商检查取消并逐 token 推送
        doAnswer(inv -> {
            java.util.function.Consumer<String> onToken = inv.getArgument(4);
            java.util.function.BooleanSupplier cancelled = inv.getArgument(5);
            for (int i = 0; i < 100; i++) {
                if (cancelled != null && cancelled.getAsBoolean()) return null;
                onToken.accept("片段" + i + " ");
                Thread.sleep(40);
            }
            return null;
        }).when(engine).streamChat(any(AiEngine.ProviderConfig.class), anyString(), anyString(), anyInt(), any(), any());

        ChatService chatA = newChatService(jdbcA, engine, aiService, ps, sub);
        ChatService chatB = newChatService(jdbcB, mock(AiEngine.class), aiService, ps, mock(SubsystemService.class));

        // 场景 1：节点 B 停止节点 A 上的流 → 部分回复保留且停止
        long sid1 = newChatSession(UID_A, "请写一篇长文");
        assertTrue(chatA.tryAcquireStream(sid1));
        Thread t1 = startStreamWithContext(chatA, sid1);
        Thread.sleep(350);
        chatB.stopReply(sid1);
        t1.join(5000);
        assertFalse(t1.isAlive(), "跨实例停止后流应在 5 秒内终止");
        List<String> parts = jdbcA.queryForList("SELECT content FROM studio_ai_chat_message WHERE session_id=? AND role='assistant'", String.class, sid1);
        assertEquals(1, parts.size(), "跨实例停止只保存一条部分回复");
        assertTrue(parts.get(0).contains("片段") && !parts.get(0).contains("片段99"), "部分回复不得是完整全文");
        assertNull(jdbcA.queryForObject("SELECT stream_owner FROM studio_ai_chat_session WHERE id=?", String.class, sid1));

        // 场景 2：节点 B 抢占流租约 → 旧流 A 迟到结束不得往会话写入迟到片段
        long sid2 = newChatSession(UID_A, "第二段长文");
        assertTrue(chatA.tryAcquireStream(sid2));
        Thread t2 = startStreamWithContext(chatA, sid2);
        Thread.sleep(350);
        jdbcB.update("UPDATE studio_ai_chat_session SET stream_lease_until=DATE_SUB(NOW(3), INTERVAL 5 SECOND) WHERE id=?", sid2);
        assertTrue(chatB.tryAcquireStream(sid2), "租约过期后节点 B 接管会话流");
        t2.join(5000);
        assertFalse(t2.isAlive(), "丢失租约的旧流应及时退出");
        Integer savedLate = jdbcA.queryForObject("SELECT COUNT(*) FROM studio_ai_chat_message WHERE session_id=? AND role='assistant'", Integer.class, sid2);
        assertEquals(0, savedLate, "丢失租约的旧流不得把迟到片段写入已属于新所有者的会话");
        chatB.releaseStream(sid2);
    }

    private Thread startStreamWithContext(ChatService svc, long sid) {
        org.springframework.security.core.context.SecurityContext sc =
                org.springframework.security.core.context.SecurityContextHolder.getContext();
        SseEmitter emitter = mock(SseEmitter.class);
        return Thread.ofVirtual().start(() -> {
            org.springframework.security.core.context.SecurityContextHolder.setContext(sc);
            try {
                svc.streamReply(sid, emitter, false);
            } finally {
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
            }
        });
    }

    @Test
    void crossUserStreamAcquireAndStopAreRejected() {
        loginAs(UID_A);
        long sid = newChatSession(UID_A, "私有会话");
        loginAs(UID_B);
        ChatService chatB = newChatService(jdbcB, mock(AiEngine.class), mock(AiService.class), mock(PromptService.class), mock(SubsystemService.class));
        BizException e1 = assertThrows(BizException.class, () -> chatB.tryAcquireStream(sid));
        assertEquals(404, e1.getCode());
        BizException e2 = assertThrows(BizException.class, () -> chatB.stopReply(sid));
        assertEquals(404, e2.getCode());
    }

    private long newQuestion(String qid, String uid) {
        return insertId(jdbcA, "INSERT INTO studio_question(qid, q_type, chapter_name, stem_md, max_score, scope_type, uid, created_by) "
                        + "VALUES(?, 'choice', '测试章节', '多节点测试题干内容', 2, 'USER', ?, ?)", qid, uid, uid);
    }

    @Test
    void tutorRecoveryOnlyTouchesExpiredLeaseAndParentRowLockBlocksDoubleRunning() throws Exception {
        long q1 = newQuestion("S5-TQ1", UID_A);
        long q2 = newQuestion("S5-TQ2", UID_A);
        long q3 = newQuestion("S5-TQ3", UID_A);

        TutorService tutorB = newTutorInstance(jdbcB, "nodeB");

        // run1：节点 A 持有未过期租约
        long run1 = insertId(jdbcA, "INSERT INTO studio_tutor_run(question_id, uid, scope, model, state, lease_owner, lease_until, heartbeat_at) "
                + "VALUES(?,?, 'USER', 'm', 'RUNNING', 'nodeA-owner-1', DATE_ADD(NOW(3), INTERVAL 60 SECOND), NOW(3))", q1, UID_A);
        jdbcA.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state) VALUES(?,?,?,1,'PENDING')", run1, "facts", "事实");

        // run2：租约已过期的遗留 RUNNING（不同题）
        long run2 = insertId(jdbcA, "INSERT INTO studio_tutor_run(question_id, uid, scope, model, state, lease_owner, lease_until, heartbeat_at) "
                + "VALUES(?,?, 'USER', 'm', 'RUNNING', 'nodeA-dead', DATE_SUB(NOW(3), INTERVAL 5 SECOND), NOW(3))", q2, UID_A);
        jdbcA.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state) VALUES(?,?,?,1,'RUNNING')", run2, "facts", "事实");

        tutorB.recoverStaleRuns();
        assertEquals("RUNNING", jdbcA.queryForObject("SELECT state FROM studio_tutor_run WHERE id=?", String.class, run1),
                "实例 B 启动恢复绝不可把实例 A 有效租约中的任务判为失败");
        assertEquals("PENDING", jdbcA.queryForObject("SELECT state FROM studio_tutor_step WHERE run_id=?", String.class, run1));
        assertEquals("FAILED", jdbcA.queryForObject("SELECT state FROM studio_tutor_run WHERE id=?", String.class, run2));
        assertEquals("FAILED", jdbcA.queryForObject("SELECT state FROM studio_tutor_step WHERE run_id=?", String.class, run2));

        // 取消 run1 后，同题可再次插入 RUNNING；跨实例并发启动由题目父行锁串行化，最多一个成功
        jdbcA.update("UPDATE studio_tutor_run SET state='CANCELLED', lease_owner=NULL, lease_until=NULL WHERE id=?", run1);
        TutorService tutorA = newTutorInstance(jdbcA, "nodeA");
        AiEngine.ProviderConfig cfg = new AiEngine.ProviderConfig(1L, "fake", "http://127.0.0.1:1", "k", "m");
        for (int round = 0; round < 6; round++) {
            long qTarget = newQuestion("S5-TQ4-R" + round, UID_A);
            List<Long> okIds = Collections.synchronizedList(new ArrayList<>());
            List<Integer> errCodes = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch startGate = new CountDownLatch(1);
            Thread ta = new Thread(() -> {
                try {
                    startGate.await();
                    okIds.add(tutorA.insertRunGuarded(qTarget, UID_A, "USER", "", null, cfg));
                } catch (Exception e) {
                    errCodes.add(e instanceof BizException be ? be.getCode() : -999);
                }
            });
            Thread tb = new Thread(() -> {
                try {
                    startGate.await();
                    okIds.add(tutorB.insertRunGuarded(qTarget, UID_A, "USER", "", null, cfg));
                } catch (Exception e) {
                    errCodes.add(e instanceof BizException be ? be.getCode() : -999);
                }
            });
            ta.start(); tb.start();
            startGate.countDown();
            ta.join(10000); tb.join(10000);
            assertEquals(1, okIds.size(), "第 " + round + " 轮跨实例并发启动必须恰好一个成功");
            assertEquals(List.of(409), errCodes, "第 " + round + " 轮另一实例必须收到 409 而非双 RUNNING");
            assertEquals(1, jdbcA.queryForObject("SELECT COUNT(*) FROM studio_tutor_run WHERE question_id=? AND uid=? AND state='RUNNING'", Integer.class, qTarget, UID_A).intValue());
        }
        assertDoesNotThrow(() -> jdbcB.update(
                "INSERT INTO studio_tutor_run(question_id, uid, scope, model, state) VALUES(?,?, 'USER', 'm', 'RUNNING')", q1, UID_A));
        // 保留 fk_trun_question 的 ON DELETE CASCADE：删除题目时级联清理精讲运行
        assertTrue(jdbcA.queryForObject("SELECT COUNT(*) FROM studio_tutor_run WHERE question_id=? AND state='RUNNING'", Integer.class, q1) >= 1);
        jdbcA.update("DELETE FROM studio_question WHERE id=?", q1);
        assertEquals(0, jdbcA.queryForObject("SELECT COUNT(*) FROM studio_tutor_run WHERE question_id=?", Integer.class, q1).intValue(),
                "fk_trun_question 的 ON DELETE CASCADE 必须保持有效");
    }

    private TutorService newTutorInstance(JdbcTemplate jdbc, String nodeName) {
        return newTutorInstance(jdbc, nodeName, mock(AiService.class), mock(QuestionMapper.class));
    }

    private TutorService newTutorInstance(JdbcTemplate jdbc, String nodeName, AiService aiService, QuestionMapper qm) {
        TutorService t = new TutorService(jdbc, qm, new com.kaoyan.studio.modules.ai.v2.AiModelGateway(mock(com.kaoyan.studio.modules.ai.AiServiceProviderHolder.class), mock(AiEngine.class), jdbc, new com.kaoyan.studio.modules.ai.v2.ContextAssembler()), aiService, new OwnershipGuard(jdbc),
                new ObjectMapper(), new DataSourceTransactionManager(jdbc.getDataSource()), mock(PromptService.class), mock(KbContextService.class));
        ReflectionTestUtils.setField(t, "configuredNodeId", nodeName);
        return t;
    }

    @Test
    void tutorRetryOnActivelyLeasedRunRejected409AcrossInstances() {
        loginAs(UID_A);
        long q3 = newQuestion("S5-TQ9", UID_A);
        long runId = insertId(jdbcA, "INSERT INTO studio_tutor_run(question_id, uid, scope, model, state, lease_owner, lease_until, cancel_requested) "
                        + "VALUES(?,?, 'USER', 'm', 'RUNNING', 'nodeA-active', DATE_ADD(NOW(3), INTERVAL 60 SECOND), 0)", q3, UID_A);
        AiService aiService = mock(AiService.class);
        when(aiService.activeProvider()).thenReturn(new AiEngine.ProviderConfig(1L, "fake", "http://127.0.0.1:1", "k", "m"));
        TutorService tutorB = newTutorInstance(jdbcB, "nodeB", aiService, mock(QuestionMapper.class));
        BizException e = assertThrows(BizException.class, () -> tutorB.retryRun(runId, Map.of()));
        assertEquals(409, e.getCode(), "持有有效租约的运行跨实例重复重试必须 409");
    }

    private AiRunService newAiRuns(JdbcTemplate jdbc, String workerName, AiRunScenario scenario) {
        CapabilityRegistry registry = new CapabilityRegistry(jdbc, mock(com.kaoyan.studio.modules.bank.QuestionService.class),
                new NoteService(jdbc, new OwnershipGuard(jdbc), mock(BankService.class), mock(UndoService.class)),
                mock(SubsystemService.class), mock(KbService.class), mock(KbIndexService.class),
                mock(KbSearchService.class), mock(KbSourceExtractor.class), mock(MemoryService.class),
                mock(com.kaoyan.studio.modules.governance.SharePackService.class), new OwnershipGuard(jdbc), mock(UndoService.class));
        CapabilitySchemaValidator sv = new CapabilitySchemaValidator(om);
        ActionIntentService intents = new ActionIntentService(jdbc, registry,
                new CapabilityExecutor(registry, jdbc), sv, om);
        AiRunService runs = new AiRunService(jdbc, om, new IntentRouter(List.of(scenario)),
                new PlanValidator(registry, sv), intents, Runnable::run, new StudioUserDetailsService(jdbc));
        ReflectionTestUtils.setField(runs, "workerId", workerName);
        return runs;
    }

    @Test
    void aiRunLateResultFromOldLeaseOwnerNeverOverwritesNewOwnerSuccess() throws Exception {
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();

        AiRunScenario slowScenario = new AiRunScenario() {
            @Override public String kind() { return "lease_test"; }
            @Override public int schemaVersion() { return 1; }
            @Override public List<StepDef> steps() { return List.of(StepDef.read("slowRead")); }
            @Override public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) { return Map.of(); }
            @Override public StepResult executeReadStep(RunContext ctx, StepDef step) {
                int n = calls.incrementAndGet();
                if (n == 1) {
                    slowStarted.countDown();
                    try { releaseSlow.await(8, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return StepResult.ok(Map.of("winner", "A-stale-late"));
                }
                return StepResult.ok(Map.of("winner", "B-lease-winner"));
            }
        };

        AiRunService runsA = newAiRuns(jdbcA, "ai-run-node-A", slowScenario);
        AiRunService runsB = newAiRuns(jdbcB, "ai-run-node-B", slowScenario);

        Thread threadA = new Thread(() -> {
            loginAs(UID_A);
            runsA.create(UID_A, AUTH, "lease_test", null, "租约竞态", Map.of(), "lease-race-001", true);
        }, "ai-run-thread-A");
        threadA.start();
        assertTrue(slowStarted.await(5, TimeUnit.SECONDS), "节点 A 应先拿到租约并进入慢读步骤");

        Long runId = jdbcB.queryForObject("SELECT MAX(id) FROM studio_ai_run WHERE kind='lease_test'", Long.class);
        // 模拟 A 的模型调用超过租约时长未续租 → B 的恢复 Worker 接管
        jdbcB.update("UPDATE studio_ai_run SET lease_until=DATE_SUB(NOW(3), INTERVAL 10 SECOND) WHERE id=?", runId);
        int reclaimed = runsB.reclaimExpired(5);
        assertEquals(1, reclaimed, "节点 B 应接管已过期租约并执行完成");

        releaseSlow.countDown();
        threadA.join(8000);
        assertFalse(threadA.isAlive());

        Map<String, Object> runRow = jdbcA.queryForMap("SELECT state, result_ref FROM studio_ai_run WHERE id=?", runId);
        assertEquals("SUCCESS", runRow.get("state"), "运行终态应为 B 完成后的 SUCCESS");
        String stepOut = jdbcA.queryForObject("SELECT CAST(output_json AS CHAR) FROM studio_ai_run_step WHERE run_id=?", String.class, runId);
        assertNotNull(stepOut);
        assertTrue(stepOut.contains("B-lease-winner"), "步骤输出必须保留 B 的结果");
        assertFalse(stepOut.contains("A-stale-late"), "失去租约的 A 迟到结果绝不能覆盖步骤输出");
    }

    @Test
    void kbWorkerOldLeaseOwnerHeartbeatAndFinishCannotOverwriteNewOwner() throws Exception {
        EmbeddingService embedding = new EmbeddingService();
        KbChunkService chunkService = new KbChunkService();
        KbOutboxService outbox = new KbOutboxService(jdbcA);

        CountDownLatch upsertStarted = new CountDownLatch(1);
        CountDownLatch releaseUpsert = new CountDownLatch(1);

        VectorIndexGateway blockingVector = new VectorIndexGateway() {
            private final AtomicInteger calls = new AtomicInteger();
            @Override public String name() { return "blocking-test-vector"; }
            @Override public boolean available() { return true; }
            @Override public List<VectorHit> search(VectorQuery q, int limit) { return List.of(); }
            @Override public void upsert(List<VectorPoint> points) {
                if (calls.incrementAndGet() == 1) {
                    upsertStarted.countDown();
                    try { releaseUpsert.await(8, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            }
            @Override public void deleteRevision(long revisionId) { }
            @Override public void deleteDoc(long docId) { }
        };

        VectorIndexGatewayRouter gateway = new VectorIndexGatewayRouter(blockingVector, true);
        KbRevisionService revisionsA = new KbRevisionService(jdbcA, gateway);
        KbIndexWorker workerA = new KbIndexWorker(jdbcA, new KbOutboxService(jdbcA), revisionsA, gateway, embedding, chunkService);

        String content = "多节点知识索引租约测试内容：矩阵的特征值与特征向量求解步骤与激活版本切换验证正文。";
        long docId = insertId(jdbcA, "INSERT INTO studio_kb_document(uid, scope_type, title, source_type, status, content_md, content_hash, delete_state) "
                + "VALUES(?, 'USER', '租约测试文档', 'PASTE', 'READY', ?, ?, 'NORMAL')",
                UID_A, content, EmbeddingService.sha256(content));
        outbox.emit(UID_A, docId, "UPSERT", EmbeddingService.sha256(content),
                KbRevisionService.buildKey(docId, EmbeddingService.sha256(content), embedding.model()));

        final KbIndexWorker.Report[] reportA = new KbIndexWorker.Report[1];
        Thread threadA = new Thread(() -> reportA[0] = workerA.tick(), "kb-worker-A");
        threadA.start();
        assertTrue(upsertStarted.await(5, TimeUnit.SECONDS), "Worker A 应已认领任务并进入向量写入");

        Map<String, Object> claimed = jdbcB.queryForMap("SELECT id, worker_id, state FROM studio_kb_index_job WHERE doc_id=?", docId);
        Long jobId = ((Number) claimed.get("id")).longValue();
        String workerIdA = String.valueOf(claimed.get("worker_id"));
        assertNotNull(workerIdA);

        // 模拟 Worker A 卡死、租约过期，节点 B 接管并持有有效租约
        jdbcB.update("UPDATE studio_kb_index_job SET worker_id='kbw-node-B-takeover', "
                + "lease_until=DATE_ADD(NOW(3), INTERVAL 60 SECOND) WHERE id=?", jobId);
        releaseUpsert.countDown();
        threadA.join(8000);
        assertFalse(threadA.isAlive());

        Map<String, Object> after = jdbcA.queryForMap("SELECT worker_id, state, lease_until > NOW(3) AS valid FROM studio_kb_index_job WHERE id=?", jobId);
        assertEquals("kbw-node-B-takeover", after.get("worker_id"), "旧 Worker A 不得覆盖或清空新持有者的 worker_id");
        assertEquals("RUNNING", after.get("state"), "旧 Worker A 不得把他人任务改为 DONE/ABANDONED/READY");
        assertEquals(1, ((Number) after.get("valid")).intValue(), "旧 Worker A 心跳不得干扰新租约到期时间");
        Integer activeRev = jdbcA.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Integer.class, docId);
        assertNull(activeRev, "失去租约后旧 Worker A 不得继续激活未验证完成的版本");

    }

    @Test
    void accountPurgeNamedLockSerializesAcrossInstancesAndSchedulerSkipsContendedUser() throws Exception {
        String uid = UID_P;
        jdbcA.update("UPDATE studio_sys_user SET cancel_effective_at=DATE_SUB(NOW(3), INTERVAL 1 HOUR) WHERE id=?", uid);
        SystemSettingService settings = mock(SystemSettingService.class);
        AccountCancelService svcB = new AccountCancelService(jdbcB, settings, new BCryptPasswordEncoder(),
                mock(AuditService.class), mock(RbacService.class));
        ReflectionTestUtils.setField(svcB, "uploadDir", "E:/0/ks-ha-slice5/drills/purge-uploads");

        String lockName = "kaoyan:purge-user:" + uid;
        // 节点 A 在独立物理连接上持有该用户注销命名锁
        try (Connection connA = DriverManager.getConnection(url(DB), "root", "")) {
            try (PreparedStatement ps = connA.prepareStatement("SELECT GET_LOCK(?, 0)")) {
                ps.setString(1, lockName);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next() && rs.getInt(1) == 1, "前置：模拟节点 A 成功持有注销锁");
                }
            }
            BizException e = assertThrows(BizException.class, () -> svcB.purgeUser(uid, "test", "跨实例并发注销"));
            assertEquals(409, e.getCode());
            assertEquals(1, (int) jdbcB.queryForObject("SELECT COUNT(*) FROM studio_sys_user WHERE id=?", Integer.class, uid));
            assertEquals(0, svcB.purgeDueUsers(10), "定时清理遇到其他节点正在处理的账号应安全跳过");

            try (PreparedStatement rel = connA.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                rel.setString(1, lockName);
                rel.execute();
            }
        }

        // 锁释放后节点 B 可正常清理并删除账号主行
        Map<String, Object> out = svcB.purgeUser(uid, "test", "锁释放后正常注销");
        assertNotNull(out);
        assertEquals(0, (int) jdbcB.queryForObject("SELECT COUNT(*) FROM studio_sys_user WHERE id=?", Integer.class, uid));
    }
}
