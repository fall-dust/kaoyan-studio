package com.kaoyan.studio.modules.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.common.NodeIdentity;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.security.OwnershipGuard;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 全新 AI 精讲引擎（从零设计，不沿用旧项目模块模板或双轨字段回填）。
 * 核心设计：
 * 1. 每次生成为固定 DAG：facts（读题+视觉读图锚点） → plan（独立推导+按本题定制块序列） → 各定制块写作（并行上下文摘要） → review（交叉核验+定点修订） → 成稿新版本并原子激活。
 * 2. 绝不写回 question.analysis_md / answer_md，原卷解析与 AI 精讲物理隔离；激活/回滚只翻转 is_active 指针，历史版本永不丢失。
 * 3. 单一作用域：scope='USER' 个人精讲（任何登录学习者均可为自己生成，uid 严格隔离）。题目本身私有、不对他人可见，
 *    因此精讲不存在「全站共享 / 发布到全站」形态；历史遗留的 scope='SYSTEM' 行已由迁移统一停用且不再被任何读取路径读取。
 * 4. 每步模型调用的 prompt / output / reasoning 全部落 studio_tutor_step，支持单步失败重试、中途取消、服务重启恢复。
 */
@Service
public class TutorService {
    private final JdbcTemplate jdbc;
    private final QuestionMapper questionMapper;
    private final AiEngine engine;
    private final AiService aiService;
    private final OwnershipGuard guard;
    private final ObjectMapper om;
    private final TransactionTemplate tx;
    private final PromptService promptService;
    private final KbContextService kbContextService;
    private final Set<Long> runningIds = ConcurrentHashMap.newKeySet();
    private final Set<Long> activeBatchIds = ConcurrentHashMap.newKeySet();
    /** 多节点执行租约：令牌每次执行唯一，防止旧线程心跳/收尾覆盖新持有者租约 */
    private final Map<Long, String> runLeaseTokens = new ConcurrentHashMap<>();
    private final Map<Long, String> batchLeaseTokens = new ConcurrentHashMap<>();
    @Value("${kaoyan.node.id:}")
    private String configuredNodeId;
    @Value("${kaoyan.tutor.lease-seconds:60}")
    private int tutorLeaseSeconds;
    private volatile java.util.concurrent.ScheduledExecutorService leaseHeartbeatExecutor;
    /** 契约校验自动重试的审计说明，键为 runId|stepKey，在步骤落库时写入 output_text 首行后即清除 */
    private final Map<String, String> CONTRACT_NOTES = new ConcurrentHashMap<>();
    private final Object batchLock = new Object();

    private static final Pattern IMG_MD = Pattern.compile("!\\[[^\\]]*\\]\\(([^)\\s]+)\\)");
    private static final Pattern SVG_FENCED = Pattern.compile("(?is)```(?:svg|xml|html)?\\s*(<svg[\\s\\S]*?</svg>)\\s*```");
    private static final Pattern SVG_RAW = Pattern.compile("(?is)(<svg[\\s\\S]*?</svg>)");
    /** 结构化配图（首选协议）：```diagram 里的 JSON，由前端确定性渲染，避免模型手写 SVG 的排版灾难 */
    private static final Pattern DIAGRAM_FENCED = Pattern.compile("(?is)```(?:diagram|diagram-json|spec)\\s*([\\s\\S]*?)```");
    /** 模型有时把结构化配图写成 ```json，同样尝试解析；解析失败时保留原文不删 */
    private static final Pattern JSON_FENCED = Pattern.compile("(?is)```json\\s*([\\s\\S]*?)```");

    public TutorService(JdbcTemplate jdbc, QuestionMapper questionMapper, AiEngine engine, AiService aiService,
                        OwnershipGuard guard, ObjectMapper om, PlatformTransactionManager ptm, PromptService promptService,
                        KbContextService kbContextService) {
        this.jdbc = jdbc;
        this.questionMapper = questionMapper;
        this.engine = engine;
        this.aiService = aiService;
        this.guard = guard;
        this.om = om;
        this.tx = new TransactionTemplate(ptm);
        this.promptService = promptService;
        this.kbContextService = kbContextService;
    }

    /**
     * 精讲前注入知识库上下文：让讲解优先引用用户自己的题解与笔记，而不是凭空发挥。
     * 无命中或检索失败时原样返回系统提示词，绝不阻断生成。
     */
    private String withKb(String systemPrompt, String query) {
        try {
            KbContextService.Context ctx = kbContextService.build("TUTOR", query, 900);
            return ctx.empty() ? systemPrompt : systemPrompt + "\n\n" + ctx.promptText();
        } catch (Exception e) {
            return systemPrompt;
        }
    }

    @PostConstruct
    public void recoverStaleRuns() {
        try {
            // 仅接管租约已失效（NULL=历史遗留或未租约运行，或已过期）的 RUNNING 记录；
            // 有效租约仍由其他实例持有，实例启动/重启绝不可误杀它们的任务。
            String staleCond = "state='RUNNING' AND (lease_until IS NULL OR lease_until < NOW(3))";
            jdbc.update("UPDATE studio_tutor_step SET state='FAILED', error_msg='原执行租约失效导致中断，可点击重试从本步继续', finished_at=NOW(3) WHERE state IN ('RUNNING','PENDING') AND run_id IN (SELECT id FROM (SELECT id FROM studio_tutor_run WHERE "
                    + staleCond + ") t)");
            jdbc.update("UPDATE studio_tutor_run SET state='FAILED', error_msg='原执行租约失效导致任务中断，可点击「继续重试」从断点继续', finished_at=NOW(3), lease_owner=NULL, lease_until=NULL WHERE "
                    + staleCond);
            try {
                List<Map<String, Object>> staleBatches = jdbc.queryForList(
                        "SELECT b.id, b.detail_json FROM studio_tutor_batch b WHERE b.state='RUNNING' "
                                + "AND (b.lease_until IS NULL OR b.lease_until < NOW(3)) "
                                + "AND NOT EXISTS (SELECT 1 FROM studio_tutor_run r WHERE r.batch_id=b.id AND r.state='RUNNING' AND r.lease_until >= NOW(3))");
                for (Map<String, Object> sb : staleBatches) {
                    List<Map<String, Object>> items = readBatchItems(sb.get("detail_json"));
                    for (Map<String, Object> it : items) {
                        String st = String.valueOf(it.get("status"));
                        if ("QUEUED".equals(st) || "RUNNING".equals(st)) {
                            it.put("status", "FAILED");
                            it.put("message", "原执行租约失效中断，可在卷页重新一键解析");
                        }
                    }
                    jdbc.update("UPDATE studio_tutor_batch SET state='FAILED', done_count=?, success_count=?, failed_count=?, detail_json=?, finished_at=NOW(3), lease_owner=NULL, lease_until=NULL WHERE id=? AND state='RUNNING' AND (lease_until IS NULL OR lease_until < NOW(3))",
                            items.size(), countBatchItems(items, "SUCCESS"), countBatchItems(items, "FAILED"), writeJson(items), sb.get("id"));
                }
            } catch (Exception ignored) { /* 历史批次字段差异兜底 */ }
        } catch (Exception ignored) { /* Flyway 首次执行时序兜底 */ }
        startLeaseHeartbeat();
    }

    private String nodeId() {
        return NodeIdentity.resolve(configuredNodeId);
    }

    private synchronized void startLeaseHeartbeat() {
        if (leaseHeartbeatExecutor != null) return;
        int leaseSec = Math.max(10, tutorLeaseSeconds);
        long beatMs = Math.max(2000L, leaseSec * 1000L / 4L);
        java.util.concurrent.ScheduledExecutorService ex = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tutor-lease-heartbeat");
            t.setDaemon(true);
            return t;
        });
        leaseHeartbeatExecutor = ex;
        ex.scheduleAtFixedRate(() -> {
            try {
                for (Map.Entry<Long, String> e : runLeaseTokens.entrySet()) {
                    heartbeatRunLease(e.getKey(), e.getValue());
                }
                for (Map.Entry<Long, String> e : batchLeaseTokens.entrySet()) {
                    heartbeatBatchLease(e.getKey(), e.getValue());
                }
            } catch (Exception ignored) { /* 心跳单轮失败下轮继续 */ }
        }, beatMs, beatMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void shutdownLeaseHeartbeat() {
        java.util.concurrent.ScheduledExecutorService ex = leaseHeartbeatExecutor;
        if (ex != null) {
            ex.shutdownNow();
            leaseHeartbeatExecutor = null;
        }
    }

    private boolean heartbeatRunLease(long runId, String token) {
        try {
            return jdbc.update("UPDATE studio_tutor_run SET heartbeat_at=NOW(3), "
                            + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND) WHERE id=? AND lease_owner=? AND lease_until > NOW(3)",
                    Math.max(10, tutorLeaseSeconds), runId, token) == 1;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean heartbeatBatchLease(long batchId, String token) {
        try {
            return jdbc.update("UPDATE studio_tutor_batch SET heartbeat_at=NOW(3), "
                            + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND) WHERE id=? AND lease_owner=? AND lease_until > NOW(3)",
                    Math.max(10, tutorLeaseSeconds), batchId, token) == 1;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isRunLeaseOwned(long runId, String token) {
        if (token == null) return true;
        try {
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tutor_run WHERE id=? AND lease_owner=? AND lease_until > NOW(3)",
                    Integer.class, runId, token);
            return c != null && c > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void releaseRunLease(long runId, String token) {
        try {
            jdbc.update("UPDATE studio_tutor_run SET lease_owner=NULL, lease_until=NULL WHERE id=? AND lease_owner=?", runId, token);
        } catch (Exception ignored) { }
    }

    private void releaseBatchLease(long batchId, String token) {
        try {
            jdbc.update("UPDATE studio_tutor_batch SET lease_owner=NULL, lease_until=NULL WHERE id=? AND lease_owner=?", batchId, token);
        } catch (Exception ignored) { }
    }

    // ---------------- 查询 ----------------

    public Map<String, Object> overview(long questionId) {
        guard.assertQuestionReadable(questionId);
        String uid = CurrentUser.uid();
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> userActive = findActiveDoc(questionId, uid);
        out.put("userActive", userActive);
        out.put("effective", userActive);
        out.put("effectiveSource", userActive != null ? "USER" : "NONE");

        // 精讲是严格私有的：题目本身不对他人可见，所以只列本人的个人版本，没有任何跨人共享形态。
        List<Map<String, Object>> verRows = jdbc.queryForList(
                "SELECT d.id, d.question_id, d.version_no, d.scope, d.uid, d.run_id, d.label, d.model, d.is_active, d.created_at " +
                        "FROM studio_tutor_doc d WHERE d.question_id=? AND d.scope='USER' AND d.uid=? ORDER BY d.id DESC LIMIT 40", questionId, uid);
        for (Map<String, Object> v : verRows) {
            v.put("mine", true);
            v.put("doc", readDocById(((Number) v.get("id")).longValue()));
            attachVersionRun(v);
        }
        out.put("versions", verRows);
        if (userActive != null) attachVersionRun(userActive);

        // 取消即完全回退：已取消的运行不再进入面板的最近运行，避免 latestRun 变成 CANCELLED 残留黄条/断点续跑入口；
        // 这样 latestRun 自然回退到生成前的上一次运行，「生成链路」与讲义版本重新对齐。历史审计行仍保留在库中供后台排查。
        List<Map<String, Object>> runRows = jdbc.queryForList(
                "SELECT id, question_id, uid, scope, model, state, feedback, vision_used, doc_version_id, current_step, error_msg, started_at, finished_at, created_at " +
                        "FROM studio_tutor_run WHERE question_id=? AND uid=? AND state<>'CANCELLED' ORDER BY id DESC LIMIT 6", questionId, uid);
        for (Map<String, Object> r : runRows) {
            r.put("steps", listStepSummaries(((Number) r.get("id")).longValue()));
        }
        out.put("recentRuns", runRows);
        return out;
    }

    public Map<String, Object> readDocById(long versionId) {
        List<String> rows = jdbc.query("SELECT doc_json FROM studio_tutor_doc WHERE id=?", (rs, i) -> rs.getString(1), versionId);
        if (rows.isEmpty()) return null;
        try { return om.readValue(rows.get(0), new TypeReference<Map<String, Object>>() {}); }
        catch (Exception e) { return Map.of("blocks", List.of()); }
    }

    public List<Map<String, Object>> listStepSummaries(long runId) {
        return jdbc.queryForList("SELECT id, step_key, title, step_order, state, error_msg, retry_count, started_at, finished_at, " +
                "CHAR_LENGTH(output_text) AS out_len, CHAR_LENGTH(reasoning_text) AS reason_len FROM studio_tutor_step WHERE run_id=? ORDER BY step_order ASC, id ASC", runId);
    }

    /** 给自己的个人版本附上其生成运行摘要（含步骤列表），使「生成链路」始终对应当前阅读的版本而非最近一次运行。 */
    private void attachVersionRun(Map<String, Object> v) {
        if (v == null) return;
        Long runId = v.get("run_id") instanceof Number n ? n.longValue() : null;
        if (runId == null) {
            Object docObj = v.get("doc");
            if (docObj instanceof Map<?, ?> dm && dm.get("meta") instanceof Map<?, ?> mm && mm.get("runId") instanceof Number rn) {
                runId = rn.longValue();
            }
        }
        if (runId == null) return;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, question_id, uid, scope, model, state, feedback, vision_used, doc_version_id, current_step, error_msg, started_at, finished_at, created_at FROM studio_tutor_run WHERE id=?",
                runId);
        if (rows.isEmpty()) return;
        Map<String, Object> r = rows.get(0);
        r.put("steps", listStepSummaries(runId));
        v.put("run", r);
    }

    public Map<String, Object> stepDetail(long stepId) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT s.*, r.uid AS run_uid FROM studio_tutor_step s JOIN studio_tutor_run r ON r.id=s.run_id WHERE s.id=?", stepId);
        if (rows.isEmpty()) throw new BizException(404, "步骤不存在");
        Map<String, Object> s = rows.get(0);
        Object runUid = s.get("run_uid");
        s.remove("run_uid");
        if (uid.equals(String.valueOf(runUid)) || guard.isAdmin()) return s;
        throw new BizException(403, "只能查看本人精讲生成过程的步骤详情");
    }

    public Map<String, Object> versionDetail(long versionId) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_tutor_doc WHERE id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "版本不存在");
        Map<String, Object> v = rows.get(0);
        boolean mine = uid.equals(String.valueOf(v.get("uid")));
        if (!mine && !guard.isAdmin()) throw new BizException(403, "只能查看本人的个人精讲版本");
        guard.assertQuestionReadable(((Number) v.get("question_id")).longValue());
        v.put("mine", mine);
        v.put("doc", readDocById(versionId));
        attachVersionRun(v);
        return v;
    }

    private Map<String, Object> findActiveDoc(long questionId, String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, question_id, version_no, scope, uid, run_id, label, model, is_active, created_at FROM studio_tutor_doc " +
                        "WHERE question_id=? AND scope='USER' AND uid=? AND is_active=1 ORDER BY version_no DESC LIMIT 1", questionId, uid);
        if (rows.isEmpty()) return null;
        Map<String, Object> m = rows.get(0);
        m.put("doc", readDocById(((Number) m.get("id")).longValue()));
        return m;
    }
    // ---------------- 启动与异步执行 ----------------

    public Map<String, Object> startRun(long questionId, Map<String, Object> body) {
        guard.assertQuestionReadable(questionId);
        String uid = CurrentUser.uid();

        AiEngine.ProviderConfig cfg = aiService.activeProvider();
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) {
            throw new BizException(AiEngine.NO_PRIVATE_KEY_MSG);
        }
        Question q = questionMapper.selectById(questionId);
        if (q == null) throw new BizException(404, "题目不存在");

        String feedback = body.get("feedback") != null ? String.valueOf(body.get("feedback")).trim() : "";
        // 前端选择的配图形式（静态/动态/分步）并入特别要求：下游模板均已注入 {{feedback}}，无需新增模板变量
        feedback = applyDiagramMode(feedback, body.get("diagramMode"));
        Long runId = insertRunGuarded(questionId, uid, "USER", feedback, null, cfg);

        runningIds.add(runId);
        Thread.ofVirtual().name("tutor-run-" + runId).start(() -> {
            try { executeRun(runId, cfg, null); }
            finally { runningIds.remove(runId); }
        });
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("runId", runId);
        r.put("state", "RUNNING");
        r.put("scope", "USER");
        r.put("model", cfg.model());
        return r;
    }

    /**
     * 把前端选择的配图形式偏好并入用户特别要求。
     * 生成链路的 facts/plan/write/fix/review 模板都注入了 {{feedback}} 并按「硬要求」核查落实，
     * 因此这里只需拼一段明确指令，不必新增模板变量或改 DAG。
     */
    static String applyDiagramMode(String feedback, Object modeRaw) {
        String mode = modeRaw == null ? "" : String.valueOf(modeRaw).trim().toLowerCase();
        String rule = switch (mode) {
            case "static" -> "【本题配图形式硬要求：静态示意图】所有配图一律画成静态示意图：禁止使用 "
                    + "<animate>/<animateTransform>/<animateMotion>，也禁止使用 data-step 分步分组；每块最多 1 张图，力求一次看清。";
            case "anim" -> "【本题配图形式硬要求：动态原理演示】凡涉及过程、指针移动、状态转移、迭代变化的内容，必须用一张带 SMIL 动画的 SVG 表达"
                    + "（<animate>/<animateTransform>/<animateMotion>，自动循环、时长 2~6 秒、不闪烁），被动画元素加 data-anim=\"1\"；不要改成分步图集。";
            case "steps" -> "【本题配图形式硬要求：分步演示图集】凡涉及多阶段推理或逐轮迭代的内容，必须在同一张 <svg> 同一坐标系内用并列的 "
                    + "<g data-step=\"n\" data-note=\"本步要点\"> 画出 3~6 帧；第 1 帧只画跨步不变的稳定骨架，后续帧只追加本步新增的箭头/标注/数值/高亮，"
                    + "严禁重复粘贴骨架或整张大图、严禁帧内再套卡片外框和帧标题（前端按累积播放，重复副本会变成重影）；不要使用 SMIL 动画。";
            default -> "";
        };
        if (rule.isBlank()) return feedback;
        return feedback.isBlank() ? rule : feedback + "\n" + rule;
    }

    public void cancelRun(long runId) {
        Map<String, Object> r = ownedRun(runId);
        jdbc.update("UPDATE studio_tutor_run SET cancel_requested=1, state='CANCELLED', finished_at=NOW(3), lease_owner=NULL, lease_until=NULL WHERE id=? AND state='RUNNING'", r.get("id"));
        jdbc.update("UPDATE studio_tutor_step SET state='CANCELLED', finished_at=NOW(3) WHERE run_id=? AND state IN ('PENDING','RUNNING')", r.get("id"));
    }

    public Map<String, Object> retryRun(long runId, Map<String, Object> body) {
        Map<String, Object> r = ownedRun(runId);
        if (runningIds.contains(runId)) throw new BizException(409, "任务正在执行中，无需重复提交");
        String state = String.valueOf(r.get("state"));
        if ("SUCCESS".equals(state)) throw new BizException("该任务已生成成功，如需不同版本请点击「新建精讲」");
        if ("CANCELLED".equals(state)) throw new BizException("该任务已取消并回退，不能从断点继续；请点击「重编 / 优化」发起全新生成");
        String stepKey = body.get("stepKey") != null ? String.valueOf(body.get("stepKey")) : "";
        // 若剩余 PENDING 步为 0（例如最后一步失败且所有 PENDING 已处理完）则重新检查是否还有可推进的步
        AiEngine.ProviderConfig cfg = aiService.activeProvider();
        if (cfg == null) throw new BizException(AiEngine.NO_PRIVATE_KEY_MSG);

        // 跨实例租约 CAS + 同题防双 RUNNING：短事务内锁题目父行，只有 FAILED 或租约已过期的 RUNNING 行能被重新抢占
        String token = NodeIdentity.newOwnerToken(nodeId());
        long questionId = ((Number) r.get("question_id")).longValue();
        String uidStr = String.valueOf(r.get("uid"));
        tx.executeWithoutResult(status -> {
            List<Long> locked = jdbc.queryForList("SELECT id FROM studio_question WHERE id=? FOR UPDATE", Long.class, questionId);
            if (locked.isEmpty()) throw new BizException(404, "题目不存在");
            Integer otherRunning = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tutor_run WHERE question_id=? AND uid=? AND state='RUNNING' AND id<>?", Integer.class, questionId, uidStr, runId);
            if (otherRunning != null && otherRunning > 0) {
                throw new BizException(409, "这道题已有一个正在生成的精讲任务，请勿重复重试");
            }
            int claimed = jdbc.update("UPDATE studio_tutor_run SET state='RUNNING', lease_owner=?, "
                            + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), heartbeat_at=NOW(3), "
                            + "error_msg=NULL, cancel_requested=0, finished_at=NULL "
                            + "WHERE id=? AND (state='FAILED' OR (state='RUNNING' AND (lease_until IS NULL OR lease_until < NOW(3))))",
                    token, Math.max(10, tutorLeaseSeconds), runId);
            if (claimed != 1) {
                throw new BizException(409, "任务正在其他实例执行中，请勿重复提交");
            }
            if (!stepKey.isBlank()) {
                jdbc.update("UPDATE studio_tutor_step SET state='PENDING', error_msg=NULL, retry_count=retry_count+1, finished_at=NULL WHERE run_id=? AND step_key=?", runId, stepKey);
                // 若重跑 plan，已写好的后续 write/fix 块可能过时，由 plan 执行器统一重建 write 步骤
            } else {
                jdbc.update("UPDATE studio_tutor_step SET state='PENDING', error_msg=NULL, retry_count=retry_count+1, finished_at=NULL WHERE run_id=? AND state IN ('FAILED','RUNNING')", runId);
            }
        });
        runningIds.add(runId);
        runLeaseTokens.put(runId, token);
        Thread.ofVirtual().name("tutor-retry-" + runId).start(() -> {
            try { executeRun(runId, cfg, token); }
            finally { runningIds.remove(runId); }
        });
        return ownedRun(runId);
    }

    private Map<String, Object> ownedRun(long runId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_tutor_run WHERE id=?", runId);
        if (rows.isEmpty()) throw new BizException(404, "生成任务不存在");
        Map<String, Object> r = rows.get(0);
        String uid = CurrentUser.uid();
        if (!uid.equals(String.valueOf(r.get("uid"))) && !guard.isAdmin()) throw new BizException(403, "无权操作他人的生成任务");
        return r;
    }


    // ---------------- 一键解析 / 批量精讲队列（并发 2，单题内 DAG 步串行） ----------------

    /**
     * 跨实例防重插入：短事务内锁题目父行（SELECT ... FOR UPDATE）序列化同题所有启动者，
     * 锁内完成超时扫尾、RUNNING 计数检查与插入。AI 生成在事务外异步执行，持锁仅毫秒级。
     * 注：不使用引用 question_id 的 STORED 生成列唯一键，避免破坏 fk_trun_question 的 ON DELETE CASCADE。
     */
    long insertRunGuarded(long questionId, String uid, String scope, String feedback, Long batchId, AiEngine.ProviderConfig cfg) {
        return tx.execute(status -> {
            List<Long> locked = jdbc.queryForList("SELECT id FROM studio_question WHERE id=? FOR UPDATE", Long.class, questionId);
            if (locked.isEmpty()) throw new BizException(404, "题目不存在");
            jdbc.update("UPDATE studio_tutor_step SET state='FAILED', error_msg='超时中断，可重试', finished_at=NOW(3) WHERE state IN ('PENDING','RUNNING') AND run_id IN (SELECT id FROM (SELECT id FROM studio_tutor_run WHERE question_id=? AND uid=? AND state='RUNNING' AND started_at < DATE_SUB(NOW(3), INTERVAL 30 MINUTE) AND (lease_until IS NULL OR lease_until < NOW(3))) t)", questionId, uid);
            jdbc.update("UPDATE studio_tutor_run SET state='FAILED', error_msg='任务超时中断，可重试', finished_at=NOW(3), lease_owner=NULL, lease_until=NULL WHERE question_id=? AND uid=? AND state='RUNNING' AND started_at < DATE_SUB(NOW(3), INTERVAL 30 MINUTE) AND (lease_until IS NULL OR lease_until < NOW(3))", questionId, uid);
            Integer doing = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tutor_run WHERE question_id=? AND uid=? AND state='RUNNING'", Integer.class, questionId, uid);
            if (doing != null && doing > 0) throw new BizException(409, "这道题已有一个正在生成的精讲任务，请稍候或在下方进度卡中取消");
            return insertRunRow(questionId, uid, scope, feedback, batchId, cfg);
        });
    }

    private long insertRunRow(long questionId, String uid, String scope, String feedback, Long batchId, AiEngine.ProviderConfig cfg) {
        jdbc.update("INSERT INTO studio_tutor_run(question_id, batch_id, uid, scope, model, provider_id, state, feedback, vision_used) VALUES(?,?,?,?,?,?,'RUNNING',?,0)",
                questionId, batchId, uid, scope, cfg.model(), cfg.id(), feedback);
        Long runId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state) VALUES(?,?,?,1,'PENDING')", runId, "facts", "读题与条件锚定（含读图）");
        jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state) VALUES(?,?,?,2,'PENDING')", runId, "plan", "独立推导与按题定制块序列");
        jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state) VALUES(?,?,?,500,'PENDING')", runId, "review", "交叉核验与一致性终审");
        return runId.longValue();
    }

    public Map<String, Object> startBatch(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        String scope = "USER";
        AiEngine.ProviderConfig cfg = aiService.activeProvider();
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) {
            throw new BizException(AiEngine.NO_PRIVATE_KEY_MSG);
        }
        boolean force = Boolean.TRUE.equals(body.get("force"));
        String feedback = body.get("feedback") != null ? String.valueOf(body.get("feedback")).trim() : "";
        if (feedback.length() > 1100) feedback = feedback.substring(0, 1100);

        List<Long> qIds = new ArrayList<>();
        Object rawIds = body.get("questionIds");
        if (rawIds instanceof List<?> l) {
            for (Object o : l) {
                if (o == null) continue;
                long qid = Long.parseLong(String.valueOf(o).trim());
                if (!qIds.contains(qid)) qIds.add(qid);
            }
        }
        if (qIds.isEmpty()) throw new BizException("当前范围内没有需要解析的题目");
        if (qIds.size() > 100) throw new BizException("单次一键解析最多 100 题，请分批进行");
        for (Long qid : qIds) guard.assertQuestionReadable(qid);

        List<Map<String, Object>> items = new ArrayList<>();
        for (Long qid : qIds) {
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("questionId", qid);
            it.put("runId", null);
            it.put("docVersionId", null);
            if (!force && findActiveDoc(qid, uid) != null) {
                it.put("status", "SKIPPED");
                it.put("message", "已有生效 AI 精讲");
            } else {
                it.put("status", "QUEUED");
                it.put("message", "");
            }
            items.add(it);
        }

        int skippedInit = countBatchItems(items, "SKIPPED");
        boolean immediateDone = skippedInit == items.size();
        jdbc.update("INSERT INTO studio_tutor_batch(uid, scope, state, total_count, done_count, success_count, failed_count, skipped_count, feedback, detail_json, started_at, finished_at) " +
                        "VALUES(?,?,?,?,?,0,0,?,?,?,NOW(3),IF(?,NOW(3),NULL))",
                uid, scope, immediateDone ? "SUCCESS" : "RUNNING", items.size(), skippedInit, skippedInit, feedback, writeJson(items), immediateDone);
        Long batchId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (!immediateDone) launchBatchWorkers(batchId.longValue(), cfg);
        return getBatch(batchId);
    }

    private void launchBatchWorkers(long batchId, AiEngine.ProviderConfig cfg) {
        String bToken = NodeIdentity.newOwnerToken(nodeId());
        int bClaimed = jdbc.update("UPDATE studio_tutor_batch SET lease_owner=?, "
                        + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), heartbeat_at=NOW(3) "
                        + "WHERE id=? AND state='RUNNING' AND (lease_until IS NULL OR lease_until < NOW(3))",
                bToken, Math.max(10, tutorLeaseSeconds), batchId);
        if (bClaimed != 1) return;
        if (!activeBatchIds.add(batchId)) {
            releaseBatchLease(batchId, bToken);
            return;
        }
        batchLeaseTokens.put(batchId, bToken);
        List<Map<String, Object>> initItems = readBatchItems(batchRow(batchId).get("detail_json"));
        int workCount = countBatchItems(initItems, "QUEUED");
        if (workCount <= 0) {
            batchLeaseTokens.remove(batchId);
            releaseBatchLease(batchId, bToken);
            activeBatchIds.remove(batchId);
            finishBatch(batchId);
            return;
        }
        int workerCount = Math.min(2, workCount);
        java.util.concurrent.atomic.AtomicInteger cursor = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger alive = new java.util.concurrent.atomic.AtomicInteger(workerCount);
        int itemCount = initItems.size();
        for (int k = 0; k < workerCount; k++) {
            Thread.ofVirtual().name("tutor-batch-" + batchId + "-" + k).start(() -> {
                try {
                    while (true) {
                        int idx = cursor.getAndIncrement();
                        if (idx >= itemCount) break;
                        processBatchItem(batchId, idx, cfg);
                    }
                } catch (Exception ignored) {
                } finally {
                    if (alive.decrementAndGet() == 0) {
                        batchLeaseTokens.remove(batchId);
                        releaseBatchLease(batchId, bToken);
                        activeBatchIds.remove(batchId);
                        finishBatch(batchId);
                    }
                }
            });
        }
    }

    private void processBatchItem(long batchId, int idx, AiEngine.ProviderConfig cfg) {
        long qid;
        String uid;
        String scope;
        String feedback;
        synchronized (batchLock) {
            Map<String, Object> b = batchRow(batchId);
            List<Map<String, Object>> items = readBatchItems(b.get("detail_json"));
            if (idx >= items.size()) return;
            Map<String, Object> it = items.get(idx);
            String st = String.valueOf(it.get("status"));
            if (!"QUEUED".equals(st)) return;
            uid = String.valueOf(b.get("uid"));
            scope = String.valueOf(b.get("scope"));
            feedback = b.get("feedback") == null ? "" : String.valueOf(b.get("feedback"));
            qid = ((Number) it.get("questionId")).longValue();
            if (toBool(b.get("cancel_requested"))) {
                it.put("status", "CANCELLED");
                it.put("message", "批量已取消");
                persistBatchProgressLocked(batchId, items, false);
                return;
            }
            it.put("status", "RUNNING");
            it.put("message", "");
            persistBatchProgressLocked(batchId, items, false);
        }

        Long runId = null;
        try {
            List<Long> doing = jdbc.queryForList("SELECT id FROM studio_tutor_run WHERE question_id=? AND uid=? AND state='RUNNING' ORDER BY id DESC LIMIT 1", Long.class, qid, uid);
            boolean joinedExisting = !doing.isEmpty();
            if (joinedExisting) {
                runId = doing.get(0);
            } else {
                try {
                    runId = insertRunGuarded(qid, uid, scope, feedback, batchId, cfg);
                } catch (BizException conflict) {
                    // 其他节点/手动任务并发插入同题 RUNNING（父行锁内判定 409）：复用并等待该运行收敛
                    if (conflict.getCode() != 409) throw conflict;
                    List<Long> raced = jdbc.queryForList("SELECT id FROM studio_tutor_run WHERE question_id=? AND uid=? AND state='RUNNING' ORDER BY id DESC LIMIT 1", Long.class, qid, uid);
                    if (raced.isEmpty()) throw conflict;
                    runId = raced.get(0);
                    joinedExisting = true;
                }
            }
            setBatchItemRunId(batchId, idx, runId);

            if (!joinedExisting) {
                runningIds.add(runId);
                try { executeRun(runId, cfg, null); }
                finally { runningIds.remove(runId); }
            } else {
                waitRunSettled(batchId, runId);
            }
        } catch (Exception e) {
            if (runId != null) {
                try {
                    jdbc.update("UPDATE studio_tutor_run SET state='FAILED', error_msg=?, finished_at=NOW(3) WHERE id=? AND state='RUNNING'",
                            String.valueOf(e.getMessage()).substring(0, Math.min(400, String.valueOf(e.getMessage()).length())), runId);
                } catch (Exception ignored) {}
            }
        }

        String finalState = "FAILED";
        String errMsg = "未能完成精讲生成";
        Long docVerId = null;
        if (runId != null) {
            List<Map<String, Object>> rr = jdbc.queryForList("SELECT state, doc_version_id, error_msg FROM studio_tutor_run WHERE id=?", runId);
            if (!rr.isEmpty()) {
                String st = String.valueOf(rr.get(0).get("state"));
                if ("SUCCESS".equals(st)) { finalState = "SUCCESS"; errMsg = ""; docVerId = rr.get(0).get("doc_version_id") instanceof Number n ? n.longValue() : null; }
                else if ("CANCELLED".equals(st)) { finalState = "CANCELLED"; errMsg = "已取消"; }
                else {
                    Object em = rr.get(0).get("error_msg");
                    errMsg = em == null || "null".equals(String.valueOf(em)) ? "生成未完成" : String.valueOf(em);
                }
            }
        }
        synchronized (batchLock) {
            List<Map<String, Object>> items = readBatchItems(batchRow(batchId).get("detail_json"));
            if (idx < items.size()) {
                Map<String, Object> it = items.get(idx);
                it.put("runId", runId);
                it.put("docVersionId", docVerId);
                it.put("status", finalState);
                it.put("message", errMsg);
                persistBatchProgressLocked(batchId, items, false);
            }
        }
    }

    private void setBatchItemRunId(long batchId, int idx, long runId) {
        synchronized (batchLock) {
            List<Map<String, Object>> items = readBatchItems(batchRow(batchId).get("detail_json"));
            if (idx < items.size()) {
                items.get(idx).put("runId", runId);
                jdbc.update("UPDATE studio_tutor_batch SET detail_json=? WHERE id=?", writeJson(items), batchId);
            }
        }
    }

    private void waitRunSettled(long batchId, long runId) {
        long deadline = System.currentTimeMillis() + 40L * 60 * 1000;
        while (System.currentTimeMillis() < deadline) {
            String st = jdbc.queryForObject("SELECT state FROM studio_tutor_run WHERE id=?", String.class, runId);
            if (!"RUNNING".equals(st)) return;
            Map<String, Object> b = batchRow(batchId);
            if (toBool(b.get("cancel_requested"))) {
                jdbc.update("UPDATE studio_tutor_run SET cancel_requested=1, state='CANCELLED', finished_at=NOW(3) WHERE id=? AND state='RUNNING'", runId);
                jdbc.update("UPDATE studio_tutor_step SET state='CANCELLED', finished_at=NOW(3) WHERE run_id=? AND state IN ('PENDING','RUNNING')", runId);
                return;
            }
            try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
        }
    }

    private Map<String, Object> batchRow(long batchId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_tutor_batch WHERE id=?", batchId);
        if (rows.isEmpty()) throw new BizException(404, "批量解析任务不存在");
        return rows.get(0);
    }

    private Map<String, Object> ownedBatch(long batchId) {
        Map<String, Object> b = batchRow(batchId);
        if (!guard.isAdmin() && !String.valueOf(b.get("uid")).equals(CurrentUser.uid())) throw new BizException(403, "无权查看他人的批量任务");
        return b;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readBatchItems(Object json) {
        if (json == null) return new ArrayList<>();
        try {
            List<Map<String, Object>> list = om.readValue(String.valueOf(json), new TypeReference<List<Map<String, Object>>>() {});
            return new ArrayList<>(list);
        } catch (Exception e) { return new ArrayList<>(); }
    }

    private int countBatchItems(List<Map<String, Object>> items, String status) {
        int n = 0;
        for (Map<String, Object> it : items) if (status.equals(String.valueOf(it.get("status")))) n++;
        return n;
    }

    private void persistBatchProgressLocked(long batchId, List<Map<String, Object>> items, boolean finished) {
        int total = items.size();
        int done = total - countBatchItems(items, "QUEUED") - countBatchItems(items, "RUNNING");
        int ok = countBatchItems(items, "SUCCESS");
        int fail = countBatchItems(items, "FAILED");
        int skip = countBatchItems(items, "SKIPPED");
        if (finished) {
            jdbc.update("UPDATE studio_tutor_batch SET total_count=?, done_count=?, success_count=?, failed_count=?, skipped_count=?, detail_json=?, finished_at=NOW(3) WHERE id=?",
                    total, done, ok, fail, skip, writeJson(items), batchId);
        } else {
            jdbc.update("UPDATE studio_tutor_batch SET total_count=?, done_count=?, success_count=?, failed_count=?, skipped_count=?, detail_json=? WHERE id=?",
                    total, done, ok, fail, skip, writeJson(items), batchId);
        }
    }

    private void finishBatch(long batchId) {
        synchronized (batchLock) {
            Map<String, Object> b = batchRow(batchId);
            if (!"RUNNING".equals(String.valueOf(b.get("state")))) return;
            List<Map<String, Object>> items = readBatchItems(b.get("detail_json"));
            boolean cancelled = toBool(b.get("cancel_requested"));
            int ok = countBatchItems(items, "SUCCESS");
            int fail = countBatchItems(items, "FAILED");
            int skip = countBatchItems(items, "SKIPPED");
            String finalState = cancelled ? "CANCELLED" : fail == 0 ? "SUCCESS" : (ok + skip > 0 ? "PARTIAL" : "FAILED");
            jdbc.update("UPDATE studio_tutor_batch SET state=?, done_count=?, success_count=?, failed_count=?, skipped_count=?, detail_json=?, finished_at=NOW(3) WHERE id=?",
                    finalState, items.size(), ok, fail, skip, writeJson(items), batchId);
        }
    }

    public Map<String, Object> getBatch(long batchId) {
        synchronized (batchLock) {
            Map<String, Object> b = ownedBatch(batchId);
            List<Map<String, Object>> items = readBatchItems(b.get("detail_json"));
            return toBatchOut(b, items);
        }
    }

    private Map<String, Object> toBatchOut(Map<String, Object> b, List<Map<String, Object>> items) {
        List<Long> qids = new ArrayList<>();
        for (Map<String, Object> it : items) if (it.get("questionId") != null) qids.add(((Number) it.get("questionId")).longValue());
        Map<Long, Map<String, Object>> infoMap = loadQuestionSummaries(jdbc, qids);
        for (Map<String, Object> it : items) {
            Object qiObj = it.get("questionId");
            if (qiObj instanceof Number n && infoMap.get(n.longValue()) != null) it.put("question", infoMap.get(n.longValue()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("batchId", ((Number) b.get("id")).longValue());
        out.put("id", b.get("id"));
        out.put("uid", b.get("uid"));
        out.put("scope", b.get("scope"));
        out.put("state", b.get("state"));
        out.put("cancelRequested", toBool(b.get("cancel_requested")));
        out.put("totalCount", b.get("total_count"));
        out.put("doneCount", b.get("done_count"));
        out.put("successCount", b.get("success_count"));
        out.put("failedCount", b.get("failed_count"));
        out.put("skippedCount", b.get("skipped_count"));
        out.put("feedback", b.get("feedback"));
        out.put("createdAt", b.get("created_at"));
        out.put("startedAt", b.get("started_at"));
        out.put("finishedAt", b.get("finished_at"));
        out.put("items", items);
        return out;
    }

    public List<Map<String, Object>> listBatches(int limit) {
        int lim = Math.min(Math.max(limit, 1), 50);
        String batchListSql = guard.isAdmin()
                ? "SELECT * FROM studio_tutor_batch WHERE state<>'CANCELLED' ORDER BY id DESC LIMIT " + lim
                : "SELECT * FROM studio_tutor_batch WHERE uid=? AND state<>'CANCELLED' ORDER BY id DESC LIMIT " + lim;
        List<Map<String, Object>> rows = guard.isAdmin()
                ? jdbc.queryForList(batchListSql)
                : jdbc.queryForList(batchListSql, CurrentUser.uid());
        List<Map<String, Object>> out = new ArrayList<>();
        synchronized (batchLock) {
            for (Map<String, Object> b : rows) out.add(toBatchOut(b, readBatchItems(b.get("detail_json"))));
        }
        return out;
    }

    public Map<String, Object> cancelBatch(long batchId) {
        ownedBatch(batchId);
        jdbc.update("UPDATE studio_tutor_batch SET cancel_requested=1 WHERE id=? AND state='RUNNING'", batchId);
        List<Long> runIds = new ArrayList<>(jdbc.queryForList("SELECT id FROM studio_tutor_run WHERE batch_id=? AND state='RUNNING'", Long.class, batchId));
        synchronized (batchLock) {
            List<Map<String, Object>> items = readBatchItems(batchRow(batchId).get("detail_json"));
            for (Map<String, Object> it : items) {
                if ("QUEUED".equals(String.valueOf(it.get("status")))) {
                    it.put("status", "CANCELLED");
                    it.put("message", "批量已取消");
                } else if ("RUNNING".equals(String.valueOf(it.get("status"))) && it.get("runId") instanceof Number n) {
                    if (!runIds.contains(n.longValue())) runIds.add(n.longValue());
                }
            }
            persistBatchProgressLocked(batchId, items, false);
        }
        for (Long rid : runIds) {
            jdbc.update("UPDATE studio_tutor_run SET cancel_requested=1, state='CANCELLED', finished_at=NOW(3) WHERE id=? AND state='RUNNING'", rid);
            jdbc.update("UPDATE studio_tutor_step SET state='CANCELLED', finished_at=NOW(3) WHERE run_id=? AND state IN ('PENDING','RUNNING')", rid);
        }
        if (!activeBatchIds.contains(batchId)) finishBatch(batchId);
        return getBatch(batchId);
    }

    public List<Map<String, Object>> listRuns(int limit) {
        int lim = Math.min(Math.max(limit, 1), 200);
        String runListSql = guard.isAdmin()
                ? "SELECT id, question_id, batch_id, uid, scope, model, state, feedback, vision_used, doc_version_id, current_step, error_msg, started_at, finished_at, created_at FROM studio_tutor_run WHERE state<>'CANCELLED' ORDER BY id DESC LIMIT " + lim
                : "SELECT id, question_id, batch_id, uid, scope, model, state, feedback, vision_used, doc_version_id, current_step, error_msg, started_at, finished_at, created_at FROM studio_tutor_run WHERE uid=? AND state<>'CANCELLED' ORDER BY id DESC LIMIT " + lim;
        List<Map<String, Object>> rows = guard.isAdmin()
                ? jdbc.queryForList(runListSql)
                : jdbc.queryForList(runListSql, CurrentUser.uid());
        List<Long> qids = new ArrayList<>();
        for (Map<String, Object> r : rows) if (r.get("question_id") instanceof Number n) qids.add(n.longValue());
        Map<Long, Map<String, Object>> infoMap = loadQuestionSummaries(jdbc, qids);
        for (Map<String, Object> r : rows) {
            long rid = ((Number) r.get("id")).longValue();
            List<Map<String, Object>> steps = listStepSummaries(rid);
            int ok = 0;
            for (Map<String, Object> s : steps) if ("SUCCESS".equals(String.valueOf(s.get("state")))) ok++;
            r.put("steps", steps);
            r.put("totalSteps", steps.size());
            r.put("doneSteps", ok);
            Long qid = r.get("question_id") instanceof Number n ? n.longValue() : null;
            Map<String, Object> qi = qid != null ? infoMap.get(qid) : null;
            r.put("question", qi);
            r.put("qid", qi != null ? qi.get("qid") : "");
            r.put("stemBrief", qi != null ? qi.get("stemBrief") : "");
            r.put("paperTitles", qi != null ? qi.get("paperTitles") : List.of());
            r.put("viewId", qi != null ? qi.get("viewId") : null);
        }
        return rows;
    }

    /**
     * 当前用户正在运行的后台耗时任务（供顶栏进度入口展示）：
     * - 批量 AI 精讲：按批次汇总 done/total，并列出正在进行中的题目；
     * - 单题 AI 精讲：按运行步骤汇总 done/total，并给出当前步骤。
     * 批量里的单题运行已包含在批次进度中，不重复列出。
     */
    public List<Map<String, Object>> activeBackgroundTasks() {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> out = new ArrayList<>();

        // 1) 运行中的批量任务
        List<Map<String, Object>> batches = jdbc.queryForList(
                "SELECT * FROM studio_tutor_batch WHERE uid=? AND state='RUNNING' ORDER BY id DESC", uid);
        for (Map<String, Object> b : batches) {
            long batchId = ((Number) b.get("id")).longValue();
            List<Map<String, Object>> items = readBatchItems(b.get("detail_json"));
            int total = toIntValue(b.get("total_count"));
            if (total <= 0) total = items.size();
            int done = toIntValue(b.get("done_count"));
            int success = toIntValue(b.get("success_count"));
            int failed = toIntValue(b.get("failed_count"));
            List<Long> runningQids = new ArrayList<>();
            for (Map<String, Object> it : items) {
                if ("RUNNING".equals(String.valueOf(it.get("status"))) && it.get("questionId") instanceof Number n) {
                    runningQids.add(n.longValue());
                }
            }
            Map<Long, Map<String, Object>> infoMap = loadQuestionSummaries(jdbc, runningQids);
            List<String> labels = new ArrayList<>();
            for (Long qid : runningQids) {
                Map<String, Object> qi = infoMap.get(qid);
                if (qi == null) {
                    labels.add("#" + qid);
                } else {
                    String qcode = qi.get("qid") != null ? String.valueOf(qi.get("qid")) : "#" + qid;
                    String stem = briefText(qi.get("stemBrief"), 28);
                    labels.add(stem.isEmpty() ? qcode : (qcode + " " + stem));
                }
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("key", "tutor-batch-" + batchId);
            t.put("kind", "tutor_batch");
            t.put("taskId", batchId);
            t.put("title", "批量 AI 精讲");
            t.put("subtitle", "共 " + total + " 题 · 成功 " + success + " · 失败 " + failed);
            t.put("detail", labels.isEmpty()
                    ? ("已完成 " + done + "/" + total + "，准备下一题…")
                    : ("正在生成：" + String.join("；", labels)));
            t.put("done", done);
            t.put("total", total);
            t.put("percent", total > 0 ? (int) Math.round(done * 100.0 / total) : 0);
            t.put("startedAt", b.get("started_at"));
            out.add(t);
        }

        // 2) 运行中的单题任务（不含批量内的子运行）
        List<Map<String, Object>> runs = jdbc.queryForList(
                "SELECT id, question_id, scope, current_step, started_at FROM studio_tutor_run " +
                        "WHERE uid=? AND state='RUNNING' AND batch_id IS NULL ORDER BY id DESC", uid);
        List<Long> qids = new ArrayList<>();
        for (Map<String, Object> r : runs) {
            if (r.get("question_id") instanceof Number n) qids.add(n.longValue());
        }
        Map<Long, Map<String, Object>> infoMap = loadQuestionSummaries(jdbc, qids);
        for (Map<String, Object> r : runs) {
            long runId = ((Number) r.get("id")).longValue();
            Long qid = r.get("question_id") instanceof Number n ? n.longValue() : null;
            Map<String, Object> qi = qid != null ? infoMap.get(qid) : null;
            List<Map<String, Object>> steps = listStepSummaries(runId);
            int done = 0;
            String runningStep = "";
            for (Map<String, Object> s : steps) {
                String st = String.valueOf(s.get("state"));
                if ("SUCCESS".equals(st)) done++;
                if ("RUNNING".equals(st) && runningStep.isEmpty() && s.get("title") != null) {
                    runningStep = String.valueOf(s.get("title"));
                }
            }
            if (runningStep.isEmpty() && r.get("current_step") != null) {
                runningStep = String.valueOf(r.get("current_step"));
            }
            int total = steps.size();
            String qcode = qi != null && qi.get("qid") != null ? String.valueOf(qi.get("qid")) : (qid != null ? "#" + qid : "");
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("key", "tutor-run-" + runId);
            t.put("kind", "tutor_run");
            t.put("taskId", runId);
            t.put("questionId", qid);
            t.put("title", qcode.isEmpty() ? "AI 精讲" : ("AI 精讲 · " + qcode));
            t.put("subtitle", qi != null ? String.valueOf(qi.getOrDefault("stemBrief", "")) : "");
            t.put("detail", total > 0
                    ? ("步骤 " + done + "/" + total + (runningStep.isEmpty() ? "" : " · 正在：" + runningStep))
                    : ("准备中" + (runningStep.isEmpty() ? "" : "：" + runningStep)));
            t.put("done", done);
            t.put("total", total);
            t.put("percent", total > 0 ? (int) Math.round(done * 100.0 / total) : 0);
            t.put("startedAt", r.get("started_at"));
            out.add(t);
        }
        return out;
    }

    private static int toIntValue(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    /** 共享的题目摘要与试卷/视图映射（静态方法，避免 AiService 与 TutorService 循环依赖） */
    public static Map<Long, Map<String, Object>> loadQuestionSummaries(JdbcTemplate jdbc, Collection<Long> questionIds) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (questionIds == null || questionIds.isEmpty()) return out;
        Set<Long> distinct = new LinkedHashSet<>();
        for (Long id : questionIds) if (id != null) distinct.add(id);
        if (distinct.isEmpty()) return out;
        List<Object> args = new ArrayList<>(distinct);
        String in = "(" + String.join(",", Collections.nCopies(args.size(), "?")) + ")";

        Map<Long, Set<String>> paperSets = new HashMap<>();
        Map<Long, Long> viewMap = new HashMap<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(
                    "SELECT vi.question_id AS qid, vd.id AS view_id, vd.name AS paper_title " +
                            "FROM studio_view_item vi JOIN studio_view_def vd ON vd.id=vi.view_id AND vd.enabled=1 " +
                            "WHERE vi.question_id IN " + in + " " +
                            "ORDER BY vd.id", args.toArray())) {
                Long qid = r.get("qid") instanceof Number n ? n.longValue() : null;
                if (qid == null) continue;
                if (r.get("paper_title") != null) {
                    paperSets.computeIfAbsent(qid, k -> new LinkedHashSet<>()).add(String.valueOf(r.get("paper_title")));
                }
                if (!viewMap.containsKey(qid) && r.get("view_id") instanceof Number vn) viewMap.put(qid, vn.longValue());
            }
        } catch (Exception ignored) {}

        for (Map<String, Object> q : jdbc.queryForList(
                "SELECT id, qid, q_type, chapter_name, book_name, max_score, LEFT(stem_md, 1200) AS stem_prefix FROM studio_question WHERE id IN " + in, args.toArray())) {
            Long id = ((Number) q.get("id")).longValue();
            String qt = String.valueOf(q.getOrDefault("q_type", ""));
            String qtLabel = switch (qt) { case "choice" -> "选择题"; case "fill" -> "填空题"; default -> "解答/综合"; };
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("questionId", id);
            m.put("qid", q.get("qid"));
            m.put("qType", qt);
            m.put("qTypeLabel", qtLabel);
            m.put("chapterName", q.get("chapter_name"));
            m.put("bookName", q.get("book_name"));
            m.put("maxScore", q.get("max_score"));
            m.put("stemBrief", briefText(q.get("stem_prefix"), 110));
            List<String> pt = paperSets.containsKey(id) ? new ArrayList<>(paperSets.get(id)).stream().limit(4).toList() : List.of();
            m.put("paperTitles", pt);
            m.put("paperTitle", pt.isEmpty() ? "" : pt.get(0));
            m.put("viewId", viewMap.get(id));
            out.put(id, m);
        }
        return out;
    }

    private static String briefText(Object raw, int max) {
        if (raw == null) return "";
        String s = String.valueOf(raw)
                .replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", " [题图] ")
                .replaceAll("<[^>]+>", " ")
                .replaceAll("```[a-zA-Z]*", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    // ---------------- DAG 执行循环 ----------------

    private void executeRun(long runId, AiEngine.ProviderConfig cfg, String preClaimedToken) {
        String token = preClaimedToken != null ? preClaimedToken : NodeIdentity.newOwnerToken(nodeId());
        if (preClaimedToken == null) {
            int claimed;
            try {
                claimed = jdbc.update("UPDATE studio_tutor_run SET lease_owner=?, "
                                + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), heartbeat_at=NOW(3) "
                                + "WHERE id=? AND state='RUNNING' AND cancel_requested=0 "
                                + "AND (lease_owner IS NULL OR lease_until IS NULL OR lease_until < NOW(3))",
                        token, Math.max(10, tutorLeaseSeconds), runId);
            } catch (Exception e) {
                return;
            }
            if (claimed != 1) return; // 租约已被其他实例持有
        } else if (!isRunLeaseOwned(runId, token)) {
            return;
        }
        runLeaseTokens.put(runId, token);
        try {
            while (true) {
                Map<String, Object> run = jdbc.queryForMap("SELECT * FROM studio_tutor_run WHERE id=?", runId);
                if (!"RUNNING".equals(String.valueOf(run.get("state"))) || toBool(run.get("cancel_requested"))) return;
                if (!token.equals(String.valueOf(run.get("lease_owner")))) return; // 租约已被其他节点接管
                long questionId = ((Number) run.get("question_id")).longValue();
                Question q = questionMapper.selectById(questionId);
                if (q == null) throw new BizException("题目已被删除");

                Integer failedEarlier = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tutor_step WHERE run_id=? AND state='FAILED'", Integer.class, runId);
                if (failedEarlier != null && failedEarlier > 0) {
                    Map<String, Object> firstFailed = jdbc.queryForMap("SELECT title, error_msg FROM studio_tutor_step WHERE run_id=? AND state='FAILED' ORDER BY step_order ASC LIMIT 1", runId);
                    jdbc.update("UPDATE studio_tutor_run SET state='FAILED', error_msg=?, finished_at=NOW(3) WHERE id=? AND state='RUNNING'",
                            firstFailed.get("title") + " 未完成：" + firstFailed.get("error_msg"), runId);
                    return;
                }

                List<Map<String, Object>> pending = jdbc.queryForList(
                        "SELECT * FROM studio_tutor_step WHERE run_id=? AND state='PENDING' ORDER BY step_order ASC, id ASC LIMIT 1", runId);
                if (pending.isEmpty()) {
                    assembleAndActivate(runId, cfg);
                    return;
                }
                Map<String, Object> step = pending.get(0);
                long stepId = ((Number) step.get("id")).longValue();
                String stepKey = String.valueOf(step.get("step_key"));
                String stepTitle = String.valueOf(step.get("title"));
                jdbc.update("UPDATE studio_tutor_step SET state='RUNNING', started_at=NOW(3), error_msg=NULL WHERE id=?", stepId);
                jdbc.update("UPDATE studio_tutor_run SET current_step=? WHERE id=?", stepTitle, runId);

                try {
                    runStep(runId, run, q, stepKey, stepTitle, cfg);
                    if (!isRunLeaseOwned(runId, token)) return; // 租约易主：迟到结果绝不写入
                    // 步骤返回瞬间若已被取消，不再把该步标记 SUCCESS 或追加配图/后续步骤，直接按取消回退收尾
                    if (isRunCancelRequested(runId)) {
                        jdbc.update("UPDATE studio_tutor_step SET state='CANCELLED', finished_at=NOW(3) WHERE run_id=? AND state IN ('RUNNING','PENDING')", runId);
                        return;
                    }
                    jdbc.update("UPDATE studio_tutor_step SET state='SUCCESS', finished_at=NOW(3), error_msg=NULL WHERE id=?", stepId);
                    if (stepKey.startsWith("write_")) ensureDiagramStepIfNeeded(runId, step);
                    else if ("review".equals(stepKey)) ensureFeedbackDiagramFallback(runId);
                } catch (Exception e) {
                    if (!isRunLeaseOwned(runId, token)) return; // 租约易主：不把运行改失败
                    String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    if (isRunCancelRequested(runId) || "__TUTOR_CANCELLED__".equals(msg)) {
                        jdbc.update("UPDATE studio_tutor_step SET state='CANCELLED', finished_at=NOW(3) WHERE id=? AND state IN ('RUNNING','PENDING')", stepId);
                        jdbc.update("UPDATE studio_tutor_step SET state='CANCELLED', finished_at=NOW(3) WHERE run_id=? AND state='PENDING'", runId);
                        return;
                    }
                    jdbc.update("UPDATE studio_tutor_step SET state='FAILED', error_msg=?, finished_at=NOW(3) WHERE id=?", msg.substring(0, Math.min(900, msg.length())), stepId);
                    jdbc.update("UPDATE studio_tutor_run SET state='FAILED', error_msg=?, finished_at=NOW(3) WHERE id=? AND state='RUNNING'",
                            (stepTitle + " 失败：" + msg).substring(0, Math.min(450, (stepTitle + " 失败：" + msg).length())), runId);
                    return;
                }
            }
        } catch (Exception e) {
            try {
                if (isRunLeaseOwned(runId, token)) {
                    jdbc.update("UPDATE studio_tutor_run SET state='FAILED', error_msg=?, finished_at=NOW(3) WHERE id=? AND state='RUNNING' AND lease_owner=?",
                            "执行异常：" + String.valueOf(e.getMessage()).substring(0, Math.min(400, String.valueOf(e.getMessage()).length())), runId, token);
                }
            } catch (Exception ignored) {}
        } finally {
            runLeaseTokens.remove(runId, token);
            releaseRunLease(runId, token);
        }
    }

    private void runStep(long runId, Map<String, Object> run, Question q, String stepKey, String stepTitle, AiEngine.ProviderConfig cfg) {
        String feedback = run.get("feedback") != null ? String.valueOf(run.get("feedback")) : "";
        List<String> imageUrls = extractImageUrls(q);
        String stemContext = buildQuestionContext(q, run, imageUrls, false);
        String contextHead = buildQuestionContext(q, run, imageUrls, true);
        String tutorLearnerUid = String.valueOf(run.get("uid"));

        switch (stepKey) {
            case "facts" -> {
                Map<String, Object> vars = new LinkedHashMap<>();
                vars.put("subjectCode", q.getSubjectCode());
                vars.put("questionContext", stemContext);
                vars.put("stem", nvl(q.getStemMd()));
                PromptService.RenderedPrompt rp = promptService.renderForLearner("tutor_facts", vars, tutorLearnerUid, true);
                String sys = withKb(rp.system(), stemContext);
                String p = rp.user();
                saveInputPrompt(runId, stepKey, sys, p);
                AiEngine.RichChatResult res = callWithContract(runId, stepKey, cfg, sys, p, imageUrls, true,
                        "只输出严格 JSON：{\"facts\":[...],\"figureFacts\":[...],\"asked\":\"...\",\"answerFormat\":\"...\",\"traps\":[...],\"figureClear\":true或false,\"conflicts\":[...]}，不要 Markdown 代码围栏。",
                        this::factsContract);
                String clean = extractJsonObject(res.content());
                Map<String, Object> factsMap = parseJsonMapSafe(clean);
                if (factsMap.isEmpty()) factsMap.put("raw", res.content());
                saveRunJson(runId, "facts_json", writeJson(factsMap));
                jdbc.update("UPDATE studio_tutor_run SET vision_used=? WHERE id=?", res.visionUsed() ? 1 : 0, runId);
                // 若请求带图但返回 visionUsed=false，说明模型不支持视觉已自动降级为纯文本，标记清楚方便前端提示
                saveStepResult(runId, stepKey, writeJson(factsMap), res);
                return;
            }
            case "plan" -> {
                String factsJson = run.get("facts_json") != null ? String.valueOf(run.get("facts_json")) : "{}";
                String personalCtx = personalAnswerContext(q.getId(), String.valueOf(run.get("uid")));
                Map<String, Object> vars = new LinkedHashMap<>();
                vars.put("subjectCode", q.getSubjectCode());
                vars.put("questionContext", contextHead);
                vars.put("stem", nvl(q.getStemMd()));
                vars.put("officialAnswer", nvl(q.getAnswerMd()));
                vars.put("factsJson", factsJson);
                vars.put("personalCtx", personalCtx);
                vars.put("feedback", feedback.isBlank() ? "无" : feedback);
                vars.put("imageUrlsJson", writeJson(imageUrls));
                PromptService.RenderedPrompt rp = promptService.renderForLearner("tutor_plan", vars, tutorLearnerUid, true);
                String sys = withKb(rp.system(), stemContext);
                String p = rp.user();
                saveInputPrompt(runId, stepKey, sys, p);
                AiEngine.RichChatResult res = callWithContract(runId, stepKey, cfg, sys, p, imageUrls, true,
                        "只输出严格 JSON：{\"derivedAnswer\":\"...\",\"officialMatch\":true或false,\"verifyNote\":\"...\",\"blocks\":[{\"title\":\"...\",\"goal\":\"...\",\"needsDiagram\":true或false,\"diagramReason\":\"...\",\"diagramSpec\":\"...\"}]}，blocks 为 3~5 个，不要 Markdown 代码围栏。",
                        this::planContract);
                Map<String, Object> planMap = parseJsonMapSafe(extractJsonObject(res.content()));
                List<Map<String, Object>> rawBlocks = new ArrayList<>();
                if (planMap.get("blocks") instanceof List<?> l) {
                    for (Object o : l) if (o instanceof Map<?, ?> m) rawBlocks.add(toStrMap(m));
                }
                if (rawBlocks.size() < 2) {
                    boolean hint = visualNecessityHint(q);
                    rawBlocks = new ArrayList<>();
                    Map<String, Object> b1 = new LinkedHashMap<>(); b1.put("title", "审题锚点与突破口"); b1.put("goal", "从已知条件提炼入手点"); b1.put("needsDiagram", false); b1.put("diagramReason", "审题条件以文字与公式列明即可"); b1.put("diagramSpec", ""); rawBlocks.add(b1);
                    Map<String, Object> b2 = new LinkedHashMap<>(); b2.put("title", "核心推导全过程"); b2.put("goal", "完整逐步推导出最终答案"); b2.put("needsDiagram", hint); b2.put("diagramReason", hint ? "题干涉及几何/结构关系需图示辅助" : "核心推导以公式与逻辑链为主"); b2.put("diagramSpec", hint ? "按题干与事实锚点画出核心几何或结构关系及关键标注" : ""); rawBlocks.add(b2);
                    Map<String, Object> b3 = new LinkedHashMap<>(); b3.put("title", "易错边界与验证"); b3.put("goal", "核对结果与常见失分点"); b3.put("needsDiagram", false); b3.put("diagramReason", "易错点用条目或表格对照更清晰"); b3.put("diagramSpec", ""); rawBlocks.add(b3);
                }
                if (rawBlocks.size() > 6) rawBlocks = new ArrayList<>(rawBlocks.subList(0, 6));
                List<Map<String, Object>> normBlocks = new ArrayList<>();
                for (int i = 0; i < rawBlocks.size(); i++) {
                    Map<String, Object> b = new LinkedHashMap<>();
                    b.put("key", "b" + (i + 1));
                    b.put("title", String.valueOf(rawBlocks.get(i).getOrDefault("title", "精讲 " + (i + 1))).trim());
                    b.put("goal", String.valueOf(rawBlocks.get(i).getOrDefault("goal", "讲透本段要点")).trim());
                    boolean nd = toBool(rawBlocks.get(i).get("needsDiagram"));
                    b.put("needsDiagram", nd);
                    b.put("diagramReason", String.valueOf(rawBlocks.get(i).getOrDefault("diagramReason", nd ? "本块关系需要图示辅助" : "本块以公式与文字推导为主")).trim());
                    b.put("diagramSpec", nd ? String.valueOf(rawBlocks.get(i).getOrDefault("diagramSpec", "画出本块核心关系与事实锚点中的关键标注")).trim() : "");
                    normBlocks.add(b);
                }
                planMap.put("blocks", normBlocks);

                // plan 重跑时清理旧的 write_/fix_ 步与草稿块，保证结构一致
                jdbc.update("DELETE FROM studio_tutor_step WHERE run_id=? AND (step_key LIKE 'write\\_%' OR step_key LIKE 'fix\\_%')", runId);
                saveRunJson(runId, "plan_json", writeJson(planMap));
                saveRunJson(runId, "derived_json", writeJson(Map.of(
                        "derivedAnswer", String.valueOf(planMap.getOrDefault("derivedAnswer", "")),
                        "officialMatch", planMap.get("officialMatch") == null || toBool(planMap.get("officialMatch")),
                        "verifyNote", String.valueOf(planMap.getOrDefault("verifyNote", "")))));
                saveRunJson(runId, "draft_blocks_json", "[]");
                for (int i = 0; i < normBlocks.size(); i++) {
                    Map<String, Object> b = normBlocks.get(i);
                    jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state) VALUES(?,?,?,?,'PENDING')",
                            runId, "write_" + b.get("key"), "撰写精讲：" + b.get("title"), 100 + i * 10);
                }
                saveStepResult(runId, stepKey, writeJson(planMap), res);
                return;
            }
            case "review" -> {
                List<Map<String, Object>> blocks = draftBlocks(runId);
                StringBuilder brief = new StringBuilder();
                for (Map<String, Object> b : blocks) {
                    Map<String, Object> spec = findPlanBlock(run, String.valueOf(b.get("key")));
                    boolean nd = spec != null && toBool(spec.get("needsDiagram"));
                    int dCount = (b.get("diagrams") instanceof List<?> dl) ? dl.size() : 0;
                    brief.append("\n--- blockKey=").append(b.get("key")).append(" 标题：").append(b.get("title"))
                            .append(" [规划配图：").append(nd ? "必需" : "可选").append("；当前原理图数：").append(dCount);
                    if (nd && spec != null) brief.append("；配图要求：").append(spec.getOrDefault("diagramSpec", ""));
                    brief.append("] ---\n");
                    brief.append(b.get("body")).append("\n");
                    if (b.get("diagrams") instanceof List<?> dl) {
                        for (int k = 0; k < dl.size(); k++) {
                            Object dg = dl.get(k);
                            if (dg instanceof Map<?, ?> dm) {
                                List<String> labels = dm.get("spec") instanceof Map<?, ?> sp
                                        ? specTextLabels(sp)
                                        : svgTextLabels(String.valueOf(dm.get("svg")));
                                brief.append("  [原理图").append(k + 1).append(" 图上文字标注]: ")
                                        .append(String.join(" | ", labels)).append("\n");
                            }
                        }
                    }
                }
                String factsJson = run.get("facts_json") != null ? String.valueOf(run.get("facts_json")) : "{}";
                String derivedJsonStr = writeJson(readRunJsonMap(runId, "derived_json"));
                Map<String, Object> vars = new LinkedHashMap<>();
                vars.put("subjectCode", q.getSubjectCode());
                vars.put("stem", nvl(q.getStemMd()));
                vars.put("officialAnswer", nvl(q.getAnswerMd()));
                vars.put("derivedJson", derivedJsonStr);
                vars.put("factsJson", factsJson);
                vars.put("feedback", feedback.isBlank() ? "无" : feedback);
                vars.put("blocksBrief", brief.toString());
                PromptService.RenderedPrompt rp = promptService.renderForLearner("tutor_review", vars, tutorLearnerUid, true);
                String sys = withKb(rp.system(), stemContext);
                String p = rp.user();
                saveInputPrompt(runId, stepKey, sys, p);
                AiEngine.RichChatResult res = callWithContract(runId, stepKey, cfg, sys, p, imageUrls, true,
                        "只输出严格 JSON：{\"pass\":true或false,\"issues\":[{\"blockKey\":\"b1\",\"instruction\":\"...\"}]}，不要 Markdown 代码围栏。",
                        this::reviewContract);
                Map<String, Object> revMap = parseJsonMapSafe(extractJsonObject(res.content()));
                Set<String> validKeys = new HashSet<>();
                for (Map<String, Object> b : blocks) validKeys.add(String.valueOf(b.get("key")));
                List<Map<String, Object>> fixes = new ArrayList<>();
                if (revMap.get("issues") instanceof List<?> l) {
                    for (Object o : l) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        Map<String, Object> fm = toStrMap(m);
                        String bk = String.valueOf(fm.getOrDefault("blockKey", ""));
                        if (validKeys.contains(bk) && !String.valueOf(fm.getOrDefault("instruction", "")).isBlank() && fixes.size() < 5) fixes.add(fm);
                    }
                }
                for (int i = 0; i < fixes.size(); i++) {
                    String bk = String.valueOf(fixes.get(i).get("blockKey"));
                    String title = findBlockTitle(blocks, bk);
                    String fkey = "fix_" + bk + "_" + (i + 1) + "_" + Math.abs(System.nanoTime() % 100000);
                    jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state) VALUES(?,?,?,?,'PENDING')",
                            runId, fkey, "终审修订：" + title, 600 + i);
                    // 把 fix 元信息通过 prompt_text 字段暂存，供执行 fix 步读取（支持任意 order 插入且重启可恢复）
                    jdbc.update("UPDATE studio_tutor_step SET prompt_text=? WHERE run_id=? AND step_key=?", writeJson(fixes.get(i)), runId, fkey);
                }
                saveStepResult(runId, stepKey, writeJson(revMap), res);
                return;
            }
            default -> {
                if (stepKey.startsWith("write_")) {
                    String bkey = stepKey.substring("write_".length());
                    Map<String, Object> spec = findPlanBlock(run, bkey);
                    String title = spec != null ? String.valueOf(spec.get("title")) : stepTitle.replaceFirst("^撰写精讲：", "");
                    String goal = spec != null ? String.valueOf(spec.get("goal")) : "完整讲透本部分";
                    boolean needDia = spec != null && toBool(spec.get("needsDiagram"));

                    // 前序块摘要：剥掉公式与图表代码后按纯文字截取，避免从 LaTeX/代码中间截断出残缺上下文
                    StringBuilder prevCtx = new StringBuilder();
                    for (Map<String, Object> b : draftBlocks(runId)) {
                        prevCtx.append("- 「").append(b.get("title")).append("」：").append(plainSummary(String.valueOf(b.get("body")), 140)).append("\n");
                    }
                    String factsJson = run.get("facts_json") != null ? String.valueOf(run.get("facts_json")) : "{}";
                    String derived = String.valueOf(readRunJsonMap(runId, "derived_json").getOrDefault("derivedAnswer", ""));
                    String personalCtx = personalAnswerContext(q.getId(), String.valueOf(run.get("uid")));

                    String diagramSpec = spec != null ? String.valueOf(spec.getOrDefault("diagramSpec", "")) : "";
                    String diagramReason = spec != null ? String.valueOf(spec.getOrDefault("diagramReason", "")) : "";
                    Map<String, Object> vars = new LinkedHashMap<>();
                vars.put("subjectCode", q.getSubjectCode());
                    vars.put("questionContext", contextHead);
                    vars.put("stem", nvl(q.getStemMd()));
                    vars.put("officialAnswer", nvl(q.getAnswerMd()));
                    vars.put("factsJson", factsJson);
                    vars.put("derivedAnswer", derived);
                    vars.put("imageUrlsJson", writeJson(imageUrls));
                    vars.put("prevSummary", prevCtx.length() > 0 ? prevCtx.toString().trim() : "暂无（本块为首个撰写块）");
                    vars.put("personalCtx", personalCtx);
                    vars.put("feedback", feedback.isBlank() ? "无" : feedback);
                    vars.put("title", title);
                    vars.put("goal", goal);
                    vars.put("qTypeLabel", switch (q.getQType() == null ? "" : q.getQType()) {
                        case "choice" -> "选择题";
                        case "fill" -> "填空题";
                        default -> "解答题";
                    });
                    vars.put("needDiagram", String.valueOf(needDia));
                    vars.put("diagramReason", diagramReason);
                    vars.put("diagramSpec", diagramSpec.isBlank() ? "本块核心几何/结构关系及事实锚点中的关键数值" : diagramSpec);
                    PromptService.RenderedPrompt rp = promptService.renderForLearner("tutor_write", vars, tutorLearnerUid, true);
                    String sys = withKb(rp.system(), stemContext);
                    String p = rp.user();
                    saveInputPrompt(runId, stepKey, sys, p);
                    AiEngine.RichChatResult res = callWithContract(runId, stepKey, cfg, sys, p, imageUrls, false,
                            needDia
                                    ? "只输出本块 Markdown 正文且不要 # 标题行；本块是必要配图块，必须包含 ```diagram 结构化图（首选）或 ```svg 代码块。"
                                    : "只输出本块 Markdown 正文且不要 # 标题行。",
                            content -> {
                                Map<String, Object> probe = cleanBlockMarkdown(title, content, imageUrls);
                                int dc = probe.get("diagrams") instanceof List<?> dl ? dl.size() : 0;
                                return validateWriteBody(String.valueOf(probe.get("body")), needDia, dc);
                            });
                    Map<String, Object> cleaned = cleanBlockMarkdown(title, res.content(), imageUrls);
                    upsertDraftBlock(runId, String.valueOf(spec != null ? spec.get("key") : bkey), title, cleaned);
                    saveStepResult(runId, stepKey, String.valueOf(cleaned.get("body")), res);
                    return;
                }
                if (stepKey.startsWith("fixdia_")) {
                    String fixPromptJson = String.valueOf(jdbc.queryForObject("SELECT prompt_text FROM studio_tutor_step WHERE run_id=? AND step_key=?", String.class, runId, stepKey));
                    Map<String, Object> meta = parseJsonMapSafe(fixPromptJson);
                    String bkey = String.valueOf(meta.getOrDefault("blockKey", ""));
                    Map<String, Object> spec = findPlanBlock(run, bkey);
                    Map<String, Object> target = null;
                    for (Map<String, Object> b : draftBlocks(runId)) {
                        if (bkey.equals(String.valueOf(b.get("key")))) { target = b; break; }
                    }
                    if (target == null) throw new BizException("必要配图补齐失败：未找到讲义块 " + bkey);
                    if (target.get("diagrams") instanceof List<?> existing && !existing.isEmpty()) {
                        // 终审修订等后续步骤可能已补上图，补图步骤不得覆盖已有原理图
                        saveStepResult(runId, stepKey, "该块已有原理图，补图步骤跳过。", null);
                        return;
                    }
                    String title = String.valueOf(target.get("title"));
                    String goal = spec != null ? String.valueOf(spec.getOrDefault("goal", "")) : "";
                    String diagramSpec = spec != null ? String.valueOf(spec.getOrDefault("diagramSpec", "")) : "";
                    String reason = spec != null ? String.valueOf(spec.getOrDefault("diagramReason", "")) : "";
                    String body = String.valueOf(target.get("body"));
                    String factsJson = run.get("facts_json") != null ? String.valueOf(run.get("facts_json")) : "{}";
                    Map<String, Object> vars = new LinkedHashMap<>();
                vars.put("subjectCode", q.getSubjectCode());
                    vars.put("questionContext", contextHead);
                    vars.put("stem", nvl(q.getStemMd()));
                    vars.put("factsJson", factsJson);
                    vars.put("title", title);
                    vars.put("goal", goal);
                    vars.put("diagramReason", reason);
                    vars.put("diagramSpec", resolveFixdiaSpec(diagramSpec, feedback));
                    vars.put("body", body);
                    vars.put("feedback", feedback.isBlank() ? "无" : feedback);
                    PromptService.RenderedPrompt rp = promptService.renderForLearner("tutor_fixdia", vars, tutorLearnerUid, true);
                    String sys = withKb(rp.system(), stemContext);
                    String p = rp.user();
                    saveInputPrompt(runId, stepKey, sys, p);
                    AiEngine.RichChatResult res = callWithContract(runId, stepKey, cfg, sys, p, imageUrls, false,
                            "只输出一张配图：首选 ```diagram 结构化图代码块（JSON），结构化图表达不了的精确几何/曲线/受力/电路才用 ```svg 代码块。",
                            content -> {
                                Map<String, Object> probe = cleanBlockMarkdown(title, content, imageUrls);
                                int dc = probe.get("diagrams") instanceof List<?> dl ? dl.size() : 0;
                                return validateDiagramOnly(dc);
                            });
                    Map<String, Object> c = cleanBlockMarkdown(title, res.content(), imageUrls);
                    List<?> newDiags = (List<?>) c.get("diagrams");
                    if (newDiags == null || newDiags.isEmpty()) {
                        throw new BizException("必要配图补齐未产出有效配图（```diagram 结构图或 ```svg 原理图），请重试本步（或在 AI 工坊切换绘图更稳的模型）");
                    }
                    // 该步骤仅在目标块 diagrams 为空时插入，直接替换 diagrams 并内嵌正文，索引严格一一对应
                    target.put("diagrams", newDiags);
                    String lead = String.valueOf(c.get("body")).trim();
                    // 若补图模型只输出了图（占位符独占一行）则补一句简短图注，避免图悬空
                    String cleanLead = lead.replace("[[TUTOR_DIAG_0]]", "").trim();
                    String diagSection = cleanLead.isEmpty()
                            ? "> 下图结合本块条件直观呈现上述关系（原理示意图，非原题题图）：\n\n[[TUTOR_DIAG_0]]"
                            : (lead.contains("[[TUTOR_DIAG_0]]") ? lead : lead + "\n\n[[TUTOR_DIAG_0]]");
                    target.put("body", insertAfterFirstParagraph(body, diagSection));
                    upsertDraftBlock(runId, bkey, title, target);
                    saveStepResult(runId, stepKey, "已补齐必要原理示意图。\n\n" + String.valueOf(c.get("body")), res);
                    return;
                }
                if (stepKey.startsWith("fix_")) {
                    String fixPromptJson = String.valueOf(jdbc.queryForObject("SELECT prompt_text FROM studio_tutor_step WHERE run_id=? AND step_key=?", String.class, runId, stepKey));
                    Map<String, Object> fixMeta = parseJsonMapSafe(fixPromptJson);
                    String bkey = String.valueOf(fixMeta.getOrDefault("blockKey", ""));
                    String instruction = String.valueOf(fixMeta.getOrDefault("instruction", ""));
                    String oldBody = "";
                    String bTitle = "";
                    List<Object> oldDiagrams = new ArrayList<>();
                    for (Map<String, Object> b : draftBlocks(runId)) {
                        if (bkey.equals(String.valueOf(b.get("key")))) {
                            oldBody = String.valueOf(b.get("body"));
                            bTitle = String.valueOf(b.get("title"));
                            if (b.get("diagrams") instanceof List<?> dl) oldDiagrams.addAll(dl);
                        }
                    }
                    if (oldBody.isEmpty()) return;
                    Map<String, Object> fSpec = findPlanBlock(run, bkey);
                    boolean needDia = fSpec != null && toBool(fSpec.get("needsDiagram"));
                    String factsJson = run.get("facts_json") != null ? String.valueOf(run.get("facts_json")) : "{}";
                    String derivedJsonStr = writeJson(readRunJsonMap(runId, "derived_json"));
                    String oldBodyPlain = oldBody.replaceAll("\\[\\[TUTOR_DIAG_\\d+\\]\\]", "").replaceAll("\n{3,}", "\n\n").trim();
                    Map<String, Object> vars = new LinkedHashMap<>();
                vars.put("subjectCode", q.getSubjectCode());
                    vars.put("stem", nvl(q.getStemMd()));
                    vars.put("officialAnswer", nvl(q.getAnswerMd()));
                    vars.put("derivedJson", derivedJsonStr);
                    vars.put("factsJson", factsJson);
                    vars.put("feedback", feedback.isBlank() ? "无" : feedback);
                    vars.put("imageUrlsJson", writeJson(imageUrls));
                    vars.put("title", bTitle);
                    vars.put("needDiagram", String.valueOf(needDia));
                    vars.put("instruction", instruction);
                    vars.put("oldDiagramCount", String.valueOf(oldDiagrams.size()));
                    vars.put("oldBody", oldBodyPlain);
                    PromptService.RenderedPrompt rp = promptService.renderForLearner("tutor_fix", vars, tutorLearnerUid, true);
                    String sys = withKb(rp.system(), stemContext);
                    String p = rp.user();
                    saveInputPrompt(runId, stepKey, sys, p);
                    final String fixTitle = bTitle;
                    final boolean fixNeedDia = needDia;
                    final boolean fixNoDiagYet = oldDiagrams.isEmpty();
                    AiEngine.RichChatResult res = callWithContract(runId, stepKey, cfg, sys, p, imageUrls, false,
                            "只输出修订后的本块完整 Markdown 正文，不要 # 标题行；若本块是必要配图块且当前无图，必须附带 ```diagram（首选）或 ```svg 配图。",
                            content -> {
                                Map<String, Object> probe = cleanBlockMarkdown(fixTitle, content, imageUrls);
                                int dc = probe.get("diagrams") instanceof List<?> dl ? dl.size() : 0;
                                return validateWriteBody(String.valueOf(probe.get("body")), fixNeedDia && fixNoDiagYet, dc);
                            });
                    Map<String, Object> cleaned = cleanBlockMarkdown(bTitle, res.content(), imageUrls);
                    List<?> newD = (List<?>) cleaned.get("diagrams");
                    boolean oldHadSpec = oldDiagrams.stream().anyMatch(o -> o instanceof Map<?, ?> m && m.get("spec") instanceof Map<?, ?>);
                    boolean newHasSpec = newD != null && newD.stream().anyMatch(o -> o instanceof Map<?, ?> m && m.get("spec") instanceof Map<?, ?>);
                    if (keepOldStructuredDiagram(oldHadSpec, newHasSpec, instruction)) {
                        // 结构化配图守门：审核意见只涉及文字时，不接受把已有的 diagram 结构图改写成模型手绘 SVG
                        String bodyNoDiag = String.valueOf(cleaned.get("body"))
                                .replaceAll("\\[\\[TUTOR_DIAG_\\d+\\]\\]", "").replaceAll("\n{3,}", "\n\n").trim();
                        StringBuilder tail = new StringBuilder(bodyNoDiag);
                        for (int j = 0; j < oldDiagrams.size(); j++) tail.append("\n\n[[TUTOR_DIAG_").append(j).append("]]");
                        cleaned.put("body", tail.toString().trim());
                        cleaned.put("diagrams", oldDiagrams);
                    } else if ((newD == null || newD.isEmpty()) && !oldDiagrams.isEmpty()) {
                        StringBuilder tail = new StringBuilder(String.valueOf(cleaned.get("body")).trim());
                        for (int j = 0; j < oldDiagrams.size(); j++) tail.append("\n\n[[TUTOR_DIAG_").append(j).append("]]");
                        cleaned.put("body", tail.toString().trim());
                        cleaned.put("diagrams", oldDiagrams);
                    }
                    upsertDraftBlock(runId, bkey, bTitle, cleaned);
                    saveStepResult(runId, stepKey, String.valueOf(cleaned.get("body")), res);
                    return;
                }
                throw new BizException("未知步骤类型：" + stepKey);
            }
        }
    }

    private void saveInputPrompt(long runId, String stepKey, String sys, String userPrompt) {
        String full = "【系统指令 System Prompt】\n" + sys + "\n\n【用户输入 User Prompt】\n" + userPrompt;
        jdbc.update("UPDATE studio_tutor_step SET input_prompt=? WHERE id=?", full, stepCurrentId(runId, stepKey));
    }

    /**
     * 流式执行当前步骤并节流实时落库：生成过程中 reasoning_text 写累积的思考原文快照、
     * raw_output_text 写累积的模型 content 原文快照（约 600ms 节流），步骤完成后由 saveStepResult 写最终完整原文。
     */
    private AiEngine.RichChatResult callRichLive(long runId, String stepKey, AiEngine.ProviderConfig cfg,
                                                 String sys, String p, List<String> imageUrls, boolean jsonMode) {
        long sid = stepCurrentId(runId, stepKey);
        jdbc.update("UPDATE studio_tutor_step SET reasoning_text=NULL, raw_output_text=NULL, finish_reason=NULL, error_msg=NULL WHERE id=?", sid);
        long callStart = System.currentTimeMillis();
        String traceId = java.util.UUID.randomUUID().toString();
        try {
            AiEngine.RichChatResult res = engine.callRichStream(cfg, sys, p, imageUrls, jsonMode,
                    (reasonSoFar, contentSoFar) -> {
                        try {
                            jdbc.update("UPDATE studio_tutor_step SET reasoning_text=?, raw_output_text=?, model=? WHERE id=?",
                                    reasonSoFar, contentSoFar, cfg.model(), sid);
                        } catch (Exception ignored) { /* 单帧快照写入失败不中断模型流，下一步完成时仍会完整落库 */ }
                    },
                    () -> isRunCancelRequested(runId));
            recordTutorLedger(traceId, runId, stepKey, cfg, res, imageUrls != null && !imageUrls.isEmpty(),
                    "OK", null, System.currentTimeMillis() - callStart);
            return res;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            String lower = msg.toLowerCase(java.util.Locale.ROOT);
            String cat = (lower.contains("timeout") || lower.contains("timed out") || msg.contains("超时")
                    || lower.contains("connection reset")) ? "OUTCOME_UNKNOWN" : "FAILED";
            recordTutorLedger(traceId, runId, stepKey, cfg, null, imageUrls != null && !imageUrls.isEmpty(),
                    cat, cat, System.currentTimeMillis() - callStart);
            throw e;
        }
    }

    /** 切片 4（方案 10.4）：精讲保留原 DAG 与流式机制，仅把模型调用纳入统一模型调用台账以便端到端追踪。 */
    private void recordTutorLedger(String traceId, long runId, String stepKey, AiEngine.ProviderConfig cfg,
                                   AiEngine.RichChatResult res, boolean vision, String outcome, String errCat, long latencyMs) {
        try {
            String uid = null;
            try {
                List<String> u = jdbc.queryForList("SELECT uid FROM studio_tutor_run WHERE id=?", String.class, runId);
                if (!u.isEmpty()) uid = u.get(0);
            } catch (Exception ignored) { }
            jdbc.update("INSERT INTO studio_ai_model_call_ledger(trace_id, run_id, step_id, uid, purpose, provider_ref, model, "
                            + "required_capabilities, privacy_class, finish_reason, error_category, outcome, latency_ms, vision_used) "
                            + "VALUES(?,?,?,?, 'TUTOR', ?, ?, ?, 'PRIVATE', ?, ?, ?, ?, ?)",
                    traceId, String.valueOf(runId), stepKey, uid, cfg.id(), res != null && res.model() != null ? res.model() : cfg.model(),
                    vision ? "TEXT,VISION" : "TEXT", res != null ? res.finishReason() : null, errCat, outcome,
                    (int) Math.max(0, latencyMs), vision ? 1 : 0);
        } catch (Exception ignored) {
            // 台账写入失败不得影响精讲主链路
        }
    }

    /**
     * 契约化调用：每次模型输出都先过机器校验（字段/结构/配图是否达标），不达标时把具体缺项反馈给模型自动重试一次；
     * 重试仍不达标则整步失败（可在生成链路里单步重试），绝不把不合格产出静默写进讲义。
     * 校验通过但曾重试过的步骤，会在 output_text 前面留一行审计说明，肉眼也能看出这一步修过。
     */
    private AiEngine.RichChatResult callWithContract(long runId, String stepKey, AiEngine.ProviderConfig cfg,
                                                     String sys, String prompt, List<String> imageUrls, boolean jsonMode,
                                                     String contractHint, java.util.function.Function<String, String> validator) {
        AiEngine.RichChatResult res = callRichLive(runId, stepKey, cfg, sys, prompt, imageUrls, jsonMode);
        String err = validator.apply(res.content());
        if (err == null) return res;
        String retryPrompt = prompt + "\n\n【上一次输出未通过机器契约校验，请修正后重新完整输出】\n未通过项：" + err
                + "\n" + contractHint + "\n只输出修正后的完整结果，不要解释、不要输出修改说明。";
        AiEngine.RichChatResult res2 = callRichLive(runId, stepKey, cfg, sys, retryPrompt, imageUrls, jsonMode);
        String err2 = validator.apply(res2.content());
        if (err2 != null) throw new BizException("输出未通过契约校验：" + err2 + "（已自动重试一次）");
        CONTRACT_NOTES.put(runId + "|" + stepKey, "【契约校验】首次输出未通过（" + err + "），已自动重试并修正。\n\n");
        return res2;
    }

    /** facts 步契约：必须给出求解目标与非空条件列表，否则后续所有推导都会建在空锚点上 */
    private String factsContract(String content) {
        Map<String, Object> m = parseJsonMapSafe(extractJsonObject(content));
        if (m.isEmpty()) return "输出不是可解析的 JSON 对象";
        if (!(m.get("facts") instanceof List<?> f) || f.isEmpty()) return "缺少 facts 条件列表（至少一条题干条件）";
        if (String.valueOf(m.getOrDefault("asked", "")).isBlank()) return "缺少 asked（本题要求解的目标量）";
        return null;
    }

    /** plan 步契约：独立推导结论与块规划必须齐备，块标题/目标不能为空 */
    private String planContract(String content) {
        Map<String, Object> m = parseJsonMapSafe(extractJsonObject(content));
        if (m.isEmpty()) return "输出不是可解析的 JSON 对象";
        if (String.valueOf(m.getOrDefault("derivedAnswer", "")).isBlank()) return "缺少 derivedAnswer（独立推导结论）";
        if (!(m.get("blocks") instanceof List<?> l) || l.size() < 2) return "blocks 少于 2 个（应为 3~5 个精讲块）";
        if (l.size() > 6) return "blocks 超过 6 个";
        for (int i = 0; i < l.size(); i++) {
            if (!(l.get(i) instanceof Map<?, ?> b)) return "blocks[" + i + "] 不是对象";
            if (specStr(b, "title").isBlank()) return "blocks[" + i + "] 缺少 title";
            if (specStr(b, "goal").isBlank()) return "blocks[" + i + "] 缺少 goal";
        }
        return null;
    }

    /** write 步契约：正文非空、不得出现 # 标题行；必要配图块必须真的带上配图（diagram 或 svg） */
    static String validateWriteBody(String body, boolean needDiagram, int diagramCount) {
        String b = body == null ? "" : body.trim();
        if (b.isEmpty()) return "正文为空";
        for (String line : b.split("\n")) {
            if (line.trim().matches("^#{1,6}\\s+.*")) return "正文出现 # 标题行（协议禁止）";
        }
        if (needDiagram && diagramCount <= 0) return "本块规划为必要配图块，但没有输出任何配图（```diagram 或 ```svg）";
        return null;
    }

    /** review 步契约：必须给出 pass 判定与 issues 数组，否则无法据此派发定点修订 */
    private String reviewContract(String content) {
        Map<String, Object> m = parseJsonMapSafe(extractJsonObject(content));
        if (m.isEmpty()) return "输出不是可解析的 JSON 对象";
        if (!m.containsKey("pass")) return "缺少 pass 判定";
        if (!(m.get("issues") instanceof List<?>)) return "缺少 issues 数组";
        return null;
    }

    /** fixdia 步契约：必须真的产出一张配图 */
    static String validateDiagramOnly(int diagramCount) {
        return diagramCount > 0 ? null : "没有输出任何配图（```diagram 或 ```svg）";
    }

    /**
     * 结构化配图守门：原有配图已是 diagram 结构图、本次修订没有产出新的结构图、且修订意见本身不涉及配图时，
     * 拒绝用模型手绘 SVG 覆盖结构图（SVG 只应作为兜底，而不是修订时的默认替换品）。
     */
    static boolean keepOldStructuredDiagram(boolean oldHadSpec, boolean newHasSpec, String instruction) {
        if (!oldHadSpec || newHasSpec) return false;
        String ins = instruction == null ? "" : instruction;
        return !ins.matches("(?s).*(?:示意图|原理图|结构图|配图|图注|图示|图里|图中|画|箭头|标注|重画|diagram|svg|Diagram|SVG).*");
    }

    private boolean isRunCancelRequested(long runId) {
        try {
            Integer flag = jdbc.queryForObject(
                    "SELECT CASE WHEN state<>'RUNNING' OR cancel_requested=1 THEN 1 ELSE 0 END FROM studio_tutor_run WHERE id=?",
                    Integer.class, runId);
            return flag == null || flag == 1;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 步骤落库：output_text 存程序处理后的文本（=真正写入讲义/后续步骤的内容），
     * raw_output_text 存模型 API 返回的 content 原文（逐字未清洗），reasoning_text 存 reasoning_content 原文，
     * finish_reason / model 原样记录，保证「模型思考过程与产出」可事实核对。
     */
    private void saveStepResult(long runId, String stepKey, String processedOutput, AiEngine.RichChatResult res) {
        String note = CONTRACT_NOTES.remove(runId + "|" + stepKey);
        jdbc.update("UPDATE studio_tutor_step SET output_text=?, raw_output_text=?, reasoning_text=?, finish_reason=?, model=? WHERE id=?",
                note == null ? processedOutput : note + processedOutput,
                res == null ? null : res.content(),
                res == null ? null : res.reasoning(),
                res == null ? null : res.finishReason(),
                res == null ? null : res.model(),
                stepCurrentId(runId, stepKey));
    }

    private Long stepCurrentId(long runId, String stepKey) {
        List<Long> ids = jdbc.query("SELECT id FROM studio_tutor_step WHERE run_id=? AND step_key=? ORDER BY id DESC LIMIT 1", (rs, i) -> rs.getLong(1), runId, stepKey);
        return ids.isEmpty() ? 0L : ids.get(0);
    }

    // ---------------- 成稿与版本管理 ----------------

    private void assembleAndActivate(long runId, AiEngine.ProviderConfig cfg) {
        tx.executeWithoutResult(status -> {
            Map<String, Object> run = jdbc.queryForMap("SELECT * FROM studio_tutor_run WHERE id=? FOR UPDATE", runId);
            if (!"RUNNING".equals(String.valueOf(run.get("state"))) || toBool(run.get("cancel_requested"))) return;
            String curToken = runLeaseTokens.get(runId);
            if (curToken != null && !curToken.equals(String.valueOf(run.get("lease_owner")))) return;
            long questionId = ((Number) run.get("question_id")).longValue();
            String uidPart = String.valueOf(run.get("uid"));

            List<Map<String, Object>> draft = draftBlocks(runId);
            Map<String, Object> plan = readRunJsonMap(runId, "plan_json");
            List<Map<String, Object>> planBlocks = new ArrayList<>();
            if (plan.get("blocks") instanceof List<?> l) {
                for (Object o : l) if (o instanceof Map<?, ?> m) planBlocks.add(toStrMap(m));
            }
            // 按 plan 顺序排列成稿块
            List<Map<String, Object>> ordered = new ArrayList<>();
            for (Map<String, Object> pb : planBlocks) {
                String k = String.valueOf(pb.get("key"));
                for (Map<String, Object> db : draft) {
                    if (k.equals(String.valueOf(db.get("key")))) { ordered.add(db); break; }
                }
            }
            if (ordered.size() != planBlocks.size() || ordered.isEmpty()) {
                throw new BizException("部分讲义块尚未生成完成，暂不组装版本（可在步骤列表重试失败步）");
            }
            for (int i = 0; i < planBlocks.size(); i++) {
                if (toBool(planBlocks.get(i).get("needsDiagram"))) {
                    Object di = ordered.get(i).get("diagrams");
                    if (!(di instanceof List<?> dl) || dl.isEmpty()) {
                        throw new BizException("讲义块《" + planBlocks.get(i).get("title") + "》被判定为必要配图，但缺少有效原理示意图，已拦截成稿（原生效版本未受影响）");
                    }
                }
            }

            Map<String, Object> derived = readRunJsonMap(runId, "derived_json");
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("version", 1);
            doc.put("title", "AI 精讲");
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("model", String.valueOf(run.get("model")));
            meta.put("runId", runId);
            meta.put("scope", "USER");
            meta.put("visionUsed", toBool(run.get("vision_used")));
            meta.put("derivedAnswer", derived.get("derivedAnswer"));
            meta.put("officialMatch", derived.get("officialMatch"));
            meta.put("verifyNote", derived.get("verifyNote"));
            meta.put("feedback", run.get("feedback"));
            doc.put("meta", meta);
            doc.put("blocks", ordered);

            Integer maxV = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM studio_tutor_doc WHERE question_id=? AND scope='USER' AND uid=?", Integer.class, questionId, uidPart);
            int vno = (maxV == null ? 0 : maxV) + 1;
            jdbc.update("UPDATE studio_tutor_doc SET is_active=0 WHERE question_id=? AND scope='USER' AND uid=?", questionId, uidPart);
            String label = "v" + vno + " · " + (String.valueOf(run.get("model"))) + (run.get("feedback") != null && !String.valueOf(run.get("feedback")).isBlank() ? " · 按反馈优化" : "");
            jdbc.update("INSERT INTO studio_tutor_doc(question_id, version_no, scope, uid, run_id, label, model, doc_json, is_active, created_by) VALUES(?,?,'USER',?,?,?,?,?,1,?)",
                    questionId, vno, uidPart, runId, label, String.valueOf(run.get("model")), writeJson(doc), uidPart);
            Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            jdbc.update("UPDATE studio_tutor_run SET state='SUCCESS', doc_version_id=?, current_step='已完成', finished_at=NOW(3) WHERE id=?", vid, runId);
        });
    }

    public void activateVersion(long versionId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_tutor_doc WHERE id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "版本不存在");
        Map<String, Object> v = rows.get(0);
        String uid = CurrentUser.uid();
        String scope = "USER";
        if (!uid.equals(String.valueOf(v.get("uid")))) throw new BizException(403, "只能切换自己的个人精讲版本");
        tx.executeWithoutResult(st -> {
            jdbc.update("UPDATE studio_tutor_doc SET is_active=0 WHERE question_id=? AND scope=? AND uid=?",
                    v.get("question_id"), scope, v.get("uid"));
            jdbc.update("UPDATE studio_tutor_doc SET is_active=1 WHERE id=?", versionId);
        });
    }

    // ---------------- 文本清洗与辅助 ----------------

    private Map<String, Object> cleanBlockMarkdown(String blockTitle, String raw, List<String> allowedImgs) {
        List<Map<String, Object>> diagrams = new ArrayList<>();
        String s = raw == null ? "" : raw.trim();
        // 去掉最外层 ```markdown 包裹（如果有）
        if (s.startsWith("```markdown") && s.endsWith("```")) s = s.substring(11, s.length() - 3).trim();
        // 一、结构化配图优先：```diagram JSON 就地转为可校验的图 spec；无法解析的 ```diagram 直接丢弃
        s = extractSpecDiagrams(s, diagrams, DIAGRAM_FENCED, true);
        // ```json 只在内容确实是合法图 spec 时才替换，避免误删正文里的普通 JSON 代码块
        s = extractSpecDiagrams(s, diagrams, JSON_FENCED, false);
        // 二、SVG 兜底：抽取后原位保留占位符 [[TUTOR_DIAG_k]]，前端按占位符位置交错渲染，避免图全部堆到块尾
        Matcher m1 = SVG_FENCED.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m1.find()) {
            String svg = validSvg(m1.group(1));
            String repl = "";
            if (svg != null && diagrams.size() < 3) {
                diagrams.add(Map.of("kind", "svg", "svg", svg));
                repl = "\n\n[[TUTOR_DIAG_" + (diagrams.size() - 1) + "]]\n\n";
            }
            m1.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m1.appendTail(sb);
        String rawCleaned = sb.toString();
        Matcher m2 = SVG_RAW.matcher(rawCleaned);
        StringBuffer sb2 = new StringBuffer();
        while (m2.find()) {
            String svg = validSvg(m2.group(1));
            String repl = "";
            if (svg != null && diagrams.size() < 3) {
                diagrams.add(Map.of("kind", "svg", "svg", svg));
                repl = "\n\n[[TUTOR_DIAG_" + (diagrams.size() - 1) + "]]\n\n";
            }
            m2.appendReplacement(sb2, Matcher.quoteReplacement(repl));
        }
        m2.appendTail(sb2);
        String cleaned = sb2.toString();

        // 原图引用白名单：只允许本题已核验的 /uploads/ 原图 URL，剔除模型幻觉图片地址（防破图/外链伪造）
        Matcher mi = IMG_MD.matcher(cleaned);
        StringBuffer ib = new StringBuffer();
        while (mi.find()) {
            String u = mi.group(1).trim();
            if (allowedImgs != null && allowedImgs.contains(u)) mi.appendReplacement(ib, Matcher.quoteReplacement(mi.group(0)));
            else mi.appendReplacement(ib, "");
        }
        mi.appendTail(ib);
        cleaned = ib.toString().replaceAll("\n{3,}", "\n\n").trim();

        // 去掉首行重复标题（# xxx 或 **xxx** 独占首行且等于块标题）
        String[] lines = cleaned.split("\n", -1);
        int idx = 0;
        while (idx < lines.length && lines[idx].trim().isEmpty()) idx++;
        if (idx < lines.length) {
            String first = lines[idx].trim().replaceAll("^#+\\s*", "").replaceAll("^\\*\\*", "").replaceAll("\\*\\*$", "");
            if (first.equals(blockTitle) || (blockTitle.length() >= 4 && first.equalsIgnoreCase(blockTitle))) {
                lines[idx] = "";
                StringBuilder rest = new StringBuilder();
                for (String l : lines) rest.append(l).append("\n");
                cleaned = rest.toString().trim();
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("body", cleaned);
        out.put("diagrams", diagrams);
        return out;
    }

    /**
     * 抽取结构化配图：```diagram（或能解析为合法 spec 的 ```json）就地替换为 [[TUTOR_DIAG_k]] 占位符。
     * dropInvalid=true 时，解析失败的围栏整段删除（避免把坏 JSON 漏进正文）；为 false 时原样保留。
     */
    private String extractSpecDiagrams(String s, List<Map<String, Object>> diagrams, Pattern p, boolean dropInvalid) {
        Matcher m = p.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Map<String, Object> spec = diagrams.size() < 3 ? normalizeDiagramSpec(parseJsonMapSafe(m.group(1))) : null;
            String repl;
            if (spec != null) {
                diagrams.add(Map.of("kind", "spec", "spec", spec));
                repl = "\n\n[[TUTOR_DIAG_" + (diagrams.size() - 1) + "]]\n\n";
            } else {
                repl = dropInvalid ? "" : m.group(0);
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * 结构化配图规范校验（唯一入口，前端只渲染这里能通过的字段）：
     * 支持 sequence（分步推进）与 flow（结构/关系流向）两种图型，字段全部白名单裁剪 + 长度截断。
     * 任一项不满足契约即返回 null，调用方按「本块没有有效配图」处理，交由补图步骤重试。
     */
    static Map<String, Object> normalizeDiagramSpec(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return null;
        String type = diagramType(specStr(raw, "type", "kind"));
        if (type.isEmpty()) {
            if (raw.get("steps") instanceof List<?>) type = "sequence";
            else if (raw.get("nodes") instanceof List<?>) type = "flow";
            else return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        String title = clipText(specStr(raw, "title"), 40);
        if (!title.isBlank()) out.put("title", title);
        String caption = clipText(specStr(raw, "caption", "note"), 80);
        if (!caption.isBlank()) out.put("caption", caption);
        if ("sequence".equals(type)) {
            List<Map<String, Object>> steps = new ArrayList<>();
            if (raw.get("steps") instanceof List<?> ls) {
                for (Object o : ls) {
                    if (steps.size() >= 8) break;
                    if (!(o instanceof Map<?, ?> sm)) continue;
                    Map<String, Object> st = new LinkedHashMap<>();
                    String label = clipText(specStr(sm, "label", "title"), 40);
                    if (label.isBlank()) continue;
                    st.put("label", label);
                    String note = clipText(specStr(sm, "note", "desc"), 80);
                    if (!note.isBlank()) st.put("note", note);
                    List<String> items = new ArrayList<>();
                    if (sm.get("items") instanceof List<?> it) {
                        for (Object x : it) {
                            if (x == null) continue;
                            String v = clipText(String.valueOf(x), 60);
                            if (!v.isBlank() && items.size() < 4) items.add(v);
                        }
                    }
                    if (!items.isEmpty()) st.put("items", items);
                    steps.add(st);
                }
            }
            if (steps.size() < 2) return null;
            out.put("steps", steps);
            return out;
        }
        // flow：节点 + 连线
        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        if (raw.get("nodes") instanceof List<?> ln) {
            for (Object o : ln) {
                if (nodes.size() >= 12) break;
                if (!(o instanceof Map<?, ?> nm)) continue;
                String id = clipText(specStr(nm, "id"), 20).trim();
                String label = clipText(specStr(nm, "label", "title"), 40);
                if (id.isBlank() || label.isBlank() || nodes.containsKey(id)) continue;
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("id", id);
                node.put("label", label);
                String desc = clipText(specStr(nm, "desc", "note"), 40);
                if (!desc.isBlank()) node.put("desc", desc);
                String tone = diagramTone(specStr(nm, "tone"));
                if (!tone.isBlank()) node.put("tone", tone);
                nodes.put(id, node);
            }
        }
        if (nodes.size() < 2) return null;
        List<Map<String, Object>> edges = new ArrayList<>();
        if (raw.get("edges") instanceof List<?> le) {
            for (Object o : le) {
                if (edges.size() >= 20) break;
                if (!(o instanceof Map<?, ?> em)) continue;
                String from = clipText(specStr(em, "from"), 20).trim();
                String to = clipText(specStr(em, "to"), 20).trim();
                if (!nodes.containsKey(from) || !nodes.containsKey(to) || from.equals(to)) continue;
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("from", from);
                e.put("to", to);
                String label = clipText(specStr(em, "label"), 20);
                if (!label.isBlank()) e.put("label", label);
                edges.add(e);
            }
        }
        if (edges.isEmpty()) return null;
        out.put("nodes", new ArrayList<>(nodes.values()));
        out.put("edges", edges);
        return out;
    }

    /** 从任意 Map 上按候选键取第一个非空字符串（兼容模型偶发的键名漂移） */
    private static String specStr(Map<?, ?> m, String... keys) {
        if (m == null) return "";
        for (String k : keys) {
            Object v = m.get(k);
            if (v == null) continue;
            String s = String.valueOf(v).trim();
            if (!s.isEmpty() && !"null".equals(s)) return s;
        }
        return "";
    }

    private static String diagramType(String raw) {
        String t = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (t.contains("seq") || t.contains("step") || t.contains("分步") || t.contains("过程") || t.contains("timeline")) return "sequence";
        if (t.contains("flow") || t.contains("graph") || t.contains("tree") || t.contains("结构") || t.contains("关系")) return "flow";
        return "";
    }

    private static String diagramTone(String raw) {
        String t = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (t) {
            case "main", "accent", "muted", "ok" -> t;
            default -> "";
        };
    }

    /** 单行文本裁剪：压掉换行与连续空白（前端按单行排版，不进 HTML），超长截断加省略号 */
    private static String clipText(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        if (t.length() <= max) return t;
        return t.substring(0, max) + "…";
    }

    /** 结构化配图上的全部文字（供终审核验数字，与 SVG 的文字标注同等对待） */
    private List<String> specTextLabels(Object specObj) {
        List<String> out = new ArrayList<>();
        if (!(specObj instanceof Map<?, ?> spec)) return out;
        for (String k : List.of("title", "caption")) {
            String v = specStr(spec, k);
            if (!v.isEmpty()) out.add(v);
        }
        if (spec.get("steps") instanceof List<?> steps) {
            for (Object o : steps) {
                if (!(o instanceof Map<?, ?> st)) continue;
                out.add(specStr(st, "label"));
                String note = specStr(st, "note");
                if (!note.isEmpty()) out.add(note);
                if (st.get("items") instanceof List<?> items) {
                    for (Object x : items) out.add(String.valueOf(x));
                }
            }
        }
        if (spec.get("nodes") instanceof List<?> nodes) {
            for (Object o : nodes) {
                if (!(o instanceof Map<?, ?> n)) continue;
                out.add((specStr(n, "label") + " " + specStr(n, "desc")).trim());
            }
        }
        if (spec.get("edges") instanceof List<?> edges) {
            for (Object o : edges) {
                if (!(o instanceof Map<?, ?> e)) continue;
                String label = specStr(e, "label");
                if (!label.isEmpty()) out.add(label);
            }
        }
        List<String> trimmed = new ArrayList<>();
        for (String x : out) if (!x.isBlank() && trimmed.size() < 60) trimmed.add(clipText(x, 60));
        return trimmed;
    }

    private String validSvg(String svg) {
        if (svg == null) return null;
        String s = svg.trim();
        if (!s.contains("<svg") || !s.contains("</svg>") || s.length() > 120000) return null;
        // 基础 XSS 清洗：剥离脚本、样式标签（防外链 CSS/选择器注入）、foreignObject 与所有 on* 事件属性
        s = s.replaceAll("(?is)<script[\\s\\S]*?</script>", "")
                .replaceAll("(?is)<style[\\s\\S]*?</style>", "")
                .replaceAll("(?is)<foreignObject[\\s\\S]*?</foreignObject>", "")
                .replaceAll("(?is)\\s+on[a-zA-Z0-9]+\\s*=\\s*\"[^\"]*\"", "")
                .replaceAll("(?is)\\s+on[a-zA-Z0-9]+\\s*=\\s*'[^']*'", "")
                .replaceAll("(?is)javascript\\s*:", "");
        // SMIL 动画安全收口：放行纯视觉 <animate>/<animateTransform>/<animateMotion>，封堵已知绕过向量：
        // 1) 删除 <set> 标签（可静态改写 href）；2) 删除针对 href / xlink:href 属性的 <animate>（SMIL javascript: 注入经典向量）
        s = s.replaceAll("(?is)<set\\b[^>]*/\\s*>", "")
                .replaceAll("(?is)<set\\b[^>]*>[\\s\\S]*?</set>", "")
                .replaceAll("(?is)<animate\\b[^>]*attributeName\\s*=\\s*\"(?:xlink:)?href\"[^>]*/\\s*>", "")
                .replaceAll("(?is)<animate\\b[^>]*attributeName\\s*=\\s*\"(?:xlink:)?href\"[^>]*>[\\s\\S]*?</animate>", "")
                .replaceAll("(?is)<animate\\b[^>]*attributeName\\s*=\\s*'(?:xlink:)?href'[^>]*/\\s*>", "");
        // href/xlink:href 仅允许 # 开头的内部引用（如 <use href="#node"/>），剔除外部链接防外链资源与跳转
        s = s.replaceAll("(?is)\\s+(?:xlink:)?href\\s*=\\s*\"(?!#)[^\"]*\"", "")
                .replaceAll("(?is)\\s+(?:xlink:)?href\\s*=\\s*'(?!#)[^']*'", "");
        String low = s.toLowerCase(Locale.ROOT);
        if (!low.contains("<svg") || low.contains("<script") || low.contains("<foreignobject")) return null;
        if (!low.contains("xmlns=")) s = s.replaceFirst("<svg", "<svg xmlns=\"http://www.w3.org/2000/svg\"");
        return s;
    }

    /** 前序块摘要用的纯文本压缩：剥掉代码块/公式/题图占位符后再截断，避免传出残缺 LaTeX */
    private String plainSummary(String md, int max) {
        if (md == null) return "";
        String s = md.replaceAll("(?s)```.*?```", " ")
                .replaceAll("(?s)\\$\\$.*?\\$\\$", "（公式）")
                .replaceAll("\\$[^$\\n]+\\$", "（公式）")
                .replaceAll("\\[\\[TUTOR_DIAG_\\d+\\]\\]", " ")
                .replaceAll("<[^>]+>", " ")
                .replaceAll("\\s+", " ").trim();
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    /**
     * review 步成功后的程序兜底：用户特别要求里明确提到配图（示意图/原理图/画图等），
     * 但计划没把任何块标成必要配图、全篇也没有产出任何原理图时，插入一个可见的补图步骤，
     * 不把「要不要按用户要求补图」全押在规划模型与终审模型的自觉上。
     */
    private void ensureFeedbackDiagramFallback(long runId) {
        String feedback = "";
        try {
            Object fb = jdbc.queryForObject("SELECT feedback FROM studio_tutor_run WHERE id=?", Object.class, runId);
            feedback = fb == null ? "" : String.valueOf(fb);
        } catch (Exception ignored) { return; }
        List<Map<String, Object>> blocks = draftBlocks(runId);
        int diagramCount = 0;
        for (Map<String, Object> b : blocks) {
            if (b.get("diagrams") instanceof List<?> dl) diagramCount += dl.size();
        }
        Integer fixdiaSteps = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_tutor_step WHERE run_id=? AND step_key LIKE 'fixdia\\_%'", Integer.class, runId);
        boolean fixdiaExists = fixdiaSteps != null && fixdiaSteps > 0;

        Map<String, Object> pick = pickFeedbackDiagramBlock(blocks);
        if (pick == null) return;
        if (!needsFeedbackDiagramFallback(feedback, diagramCount, fixdiaExists)) return;

        String bkey = String.valueOf(pick.get("key"));
        String title = String.valueOf(pick.get("title"));
        String fkey = "fixdia_" + bkey + "_" + Math.abs(System.nanoTime() % 10000);
        jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state, prompt_text) VALUES(?,?,?,?,'PENDING',?)",
                runId, fkey, "按特别要求补图：" + title, 700, writeJson(Map.of("blockKey", bkey)));
    }

    /** feedback 是否明确提出配图要求（与模板里的“特别要求落实核查”互为表里）。 */
    static boolean feedbackRequiresDiagram(String feedback) {
        if (feedback == null) return false;
        String t = feedback.trim();
        if (t.isEmpty() || "无".equals(t)) return false;
        return t.matches("(?s).*(示意图|示意|配图|原理图|结构图|流程图|受力图|受力分析图|图示|插图|画图|画一张|画个|补图|加图).*");
    }

    /** 是否需要在 review 后补插一个补图步骤：feedback 要求配图、全篇没有任何原理图、且此前没补过图。 */
    static boolean needsFeedbackDiagramFallback(String feedback, int diagramCount, boolean fixdiaStepExists) {
        return diagramCount <= 0 && !fixdiaStepExists && feedbackRequiresDiagram(feedback);
    }

    /** 补图时「图上必须表达的内容」的最终取值：计划没给、而用户明确要求配图时，把用户原话升格为该硬字段。 */
    static String resolveFixdiaSpec(String diagramSpec, String feedback) {
        if (diagramSpec != null && !diagramSpec.isBlank()) return diagramSpec;
        if (feedbackRequiresDiagram(feedback)) return "按用户特别要求绘制：" + feedback.trim();
        return "本块核心几何/结构关系及关键标注";
    }

    /** 补图目标块：优先核心推导/主线块（用户要的图多半是推导图），否则取第一个块。 */
    static Map<String, Object> pickFeedbackDiagramBlock(List<Map<String, Object>> blocks) {
        if (blocks == null || blocks.isEmpty()) return null;
        for (Map<String, Object> b : blocks) {
            String t = String.valueOf(b.get("title")) + String.valueOf(b.get("goal"));
            if (t.contains("推导") || t.contains("核心") || t.contains("主线") || t.contains("求解")) return b;
        }
        return blocks.get(0);
    }

    /** write 步成功后检查：规划为必要配图的块若未产出有效图，自动插入可见、可独立重试的 fixdia_ DAG 步骤 */
    private void ensureDiagramStepIfNeeded(long runId, Map<String, Object> writeStepRow) {
        String stepKey = String.valueOf(writeStepRow.get("step_key"));
        String bkey = stepKey.substring("write_".length());
        String pj = String.valueOf(jdbc.queryForObject("SELECT plan_json FROM studio_tutor_run WHERE id=?", String.class, runId));
        Map<String, Object> pm = parseJsonMapSafe(pj);
        Map<String, Object> spec = null;
        if (pm.get("blocks") instanceof List<?> l) {
            for (Object o : l) if (o instanceof Map<?, ?> m && bkey.equals(String.valueOf(m.get("key")))) spec = toStrMap(m);
        }
        if (spec == null || !toBool(spec.get("needsDiagram"))) return;
        Map<String, Object> target = null;
        for (Map<String, Object> b : draftBlocks(runId)) {
            if (bkey.equals(String.valueOf(b.get("key")))) { target = b; break; }
        }
        if (target == null) return;
        Object di = target.get("diagrams");
        if (di instanceof List<?> dl && !dl.isEmpty()) return;

        // 避免同一 write 步重跑时重复堆积 PENDING 的 fixdia 步
        Integer doing = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tutor_step WHERE run_id=? AND step_key LIKE ? AND state IN ('PENDING','RUNNING')",
                Integer.class, runId, "fixdia_" + bkey + "\\_%");
        if (doing != null && doing > 0) return;

        String fkey = "fixdia_" + bkey + "_" + Math.abs(System.nanoTime() % 10000);
        int order = ((Number) writeStepRow.get("step_order")).intValue() + 1;
        String title = String.valueOf(spec.getOrDefault("title", bkey));
        jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order, state, prompt_text) VALUES(?,?,?,?,'PENDING',?)",
                runId, fkey, "必要配图补齐：" + title, order, writeJson(Map.of("blockKey", bkey)));
    }

    private boolean visualNecessityHint(Question q) {
        String t = (q.getStemMd() == null ? "" : q.getStemMd()) + " " + (q.getChapterName() == null ? "" : q.getChapterName());
        String[] strong = {"面积", "阴影", "体积", "旋转体", "截面", "曲边梯形", "速度图", "位移图", "几何", "圆锥", "圆柱", "球体", "球体",
                "链表", "指针域", "二叉树", "平衡树", "树的旋转", "堆调整", "拓扑排序", "最短路径", "状态转换图", "页面置换", "页表"};
        for (String k : strong) if (t.contains(k)) return true;
        return false;
    }

    private List<String> svgTextLabels(String svg) {
        List<String> out = new ArrayList<>();
        if (svg == null) return out;
        Matcher m = Pattern.compile("(?is)<text[^>]*>([\\s\\S]*?)</text>").matcher(svg);
        while (m.find() && out.size() < 60) {
            String t = m.group(1).replaceAll("<[^>]+>", "").trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private String insertAfterFirstParagraph(String body, String insertText) {
        if (body == null) return insertText;
        int p = body.indexOf("\n\n");
        if (p > 0) return body.substring(0, p).trim() + "\n\n" + insertText + body.substring(p);
        return body.trim() + "\n\n" + insertText;
    }

    private List<String> extractImageUrls(Question q) {
        Set<String> urls = new LinkedHashSet<>();
        String stem = q.getStemMd() != null ? q.getStemMd() : "";
        Matcher m = IMG_MD.matcher(stem);
        while (m.find()) {
            String u = m.group(1).trim();
            if (u.startsWith("/uploads/")) urls.add(u);
        }
        if (q.getFigures() != null) {
            for (Map<String, Object> f : q.getFigures()) {
                Object u = f.get("url");
                if (u == null) u = f.get("src");
                if (u != null && String.valueOf(u).startsWith("/uploads/")) urls.add(String.valueOf(u));
            }
        }
        return new ArrayList<>(urls);
    }

    private String buildQuestionContext(Question q, Map<String, Object> run, List<String> imageUrls) {
        return buildQuestionContext(q, run, imageUrls, true);
    }

    /** includeAnswer=false 时只给题干与题图（facts 步独立读题读图用，避免被官方答案锚定答案） */
    private String buildQuestionContext(Question q, Map<String, Object> run, List<String> imageUrls, boolean includeAnswer) {
        String typeLabel = switch (q.getQType() == null ? "" : q.getQType()) {
            case "choice" -> "选择题"; case "fill" -> "填空题"; default -> "解答题";
        };
        StringBuilder sb = new StringBuilder();
        sb.append("【题型】").append(typeLabel).append("（满分 ").append(q.getMaxScore() != null ? q.getMaxScore() : "" ).append(" 分）");
        if (q.getChapterName() != null) sb.append(" ｜ 章节：").append(q.getChapterName());
        sb.append("\n【题干原文】\n").append(nvl(q.getStemMd())).append("\n");
        if (imageUrls.isEmpty()) sb.append("\n【题图】本题无独立图片附件（图可能以文字描述或内嵌 SVG 形式存在于题干中，请据题干文本作答）。\n");
        else sb.append("\n【题图附件】共附带 ").append(imageUrls.size()).append(" 张原卷题图（已随消息附上图片数据，请直接看图读取图上数字与坐标，不要靠猜）。\n");
        if (includeAnswer) {
            sb.append("\n【官方答案（对照参考；与独立推导或事实锚点冲突时按事实优先级规则处理，不得篡改或编造）】\n").append(nvl(q.getAnswerMd())).append("\n");
            if (q.getAnalysisMd() != null && !q.getAnalysisMd().isBlank()) {
                sb.append("\n【原卷参考解析（仅供理解命题意图，讲解时必须用更通俗的话重新组织，严禁整段照抄；与推导冲突时以推导和事实锚点为准）】\n").append(q.getAnalysisMd()).append("\n");
            }
        }
        return sb.toString();
    }

    private String personalAnswerContext(long questionId, String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT got_score, max_score, user_answer, note_md FROM studio_answer_record WHERE uid=? AND question_id=? ORDER BY judged_at DESC LIMIT 1", uid, questionId);
        if (rows.isEmpty()) return "该学习者暂无本题首刷判卷记录。";
        Map<String, Object> r = rows.get(0);
        Object ansObj = r.get("user_answer");
        String ans = ansObj == null ? "" : String.valueOf(ansObj).trim();
        if (ans.length() > 300) ans = ans.substring(0, 300) + "…";
        Object noteObj = r.get("note_md");
        String note = noteObj == null ? "" : String.valueOf(noteObj).trim();
        if (note.length() > 300) note = note.substring(0, 300) + "…";
        return "首刷得分 " + r.get("got_score") + "/" + r.get("max_score") +
                "；作答：" + (ans.isEmpty() ? "（未作答）" : ans) +
                "；首刷评语：" + (note.isEmpty() ? "（无评语）" : note);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> draftBlocks(long runId) {
        String s = jdbc.queryForObject("SELECT draft_blocks_json FROM studio_tutor_run WHERE id=?", String.class, runId);
        if (s == null || s.isBlank()) return new ArrayList<>();
        try {
            List<Map<String, Object>> l = om.readValue(s, new TypeReference<List<Map<String, Object>>>() {});
            return new ArrayList<>(l);
        } catch (Exception e) { return new ArrayList<>(); }
    }

    private void upsertDraftBlock(long runId, String key, String title, Map<String, Object> cleaned) {
        List<Map<String, Object>> list = draftBlocks(runId);
        boolean found = false;
        for (int i = 0; i < list.size(); i++) {
            if (key.equals(String.valueOf(list.get(i).get("key")))) {
                Map<String, Object> nb = new LinkedHashMap<>();
                nb.put("key", key); nb.put("title", title);
                nb.put("body", cleaned.get("body")); nb.put("diagrams", cleaned.get("diagrams"));
                list.set(i, nb); found = true; break;
            }
        }
        if (!found) {
            Map<String, Object> nb = new LinkedHashMap<>();
            nb.put("key", key); nb.put("title", title);
            nb.put("body", cleaned.get("body")); nb.put("diagrams", cleaned.get("diagrams"));
            list.add(nb);
        }
        saveRunJson(runId, "draft_blocks_json", writeJson(list));
    }

    private Map<String, Object> findPlanBlock(Map<String, Object> run, String bkey) {
        String pj = run.get("plan_json") != null ? String.valueOf(run.get("plan_json")) : "{}";
        Map<String, Object> pm = parseJsonMapSafe(pj);
        if (pm.get("blocks") instanceof List<?> l) {
            for (Object o : l) if (o instanceof Map<?, ?> m && bkey.equals(String.valueOf(m.get("key")))) return toStrMap(m);
        }
        return null;
    }

    private Map<String, Object> readRunJsonMap(long runId, String col) {
        String s = jdbc.queryForObject("SELECT " + col + " FROM studio_tutor_run WHERE id=?", String.class, runId);
        return parseJsonMapSafe(s);
    }

    private void saveRunJson(long runId, String col, String json) {
        jdbc.update("UPDATE studio_tutor_run SET " + col + " = CAST(? AS JSON) WHERE id=?", json, runId);
    }

    private String extractJsonObject(String s) {
        if (s == null) return "{}";
        String t = s.trim().replaceAll("(?s)^```(?:json)?\\s*", "").replaceAll("\\s*```$", "");
        int a = t.indexOf('{'), b = t.lastIndexOf('}');
        if (a >= 0 && b > a) return t.substring(a, b + 1);
        return "{}";
    }

    private Map<String, Object> parseJsonMapSafe(String s) {
        if (s == null || s.isBlank()) return new LinkedHashMap<>();
        try { return om.readValue(s, new TypeReference<Map<String, Object>>() {}); }
        catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private Map<String, Object> toStrMap(Map<?, ?> m) {
        Map<String, Object> r = new LinkedHashMap<>();
        for (var e : m.entrySet()) r.put(String.valueOf(e.getKey()), e.getValue());
        return r;
    }

    private String findBlockTitle(List<Map<String, Object>> blocks, String key) {
        for (Map<String, Object> b : blocks) if (key.equals(String.valueOf(b.get("key")))) return String.valueOf(b.get("title"));
        return key;
    }

    private String nvl(String s) { return s == null ? "" : s; }
    private String writeJson(Object o) { try { return om.writeValueAsString(o); } catch (Exception e) { return "{}"; } }
    private boolean toBool(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        return o != null && (String.valueOf(o).equalsIgnoreCase("true") || String.valueOf(o).equals("1"));
    }
}
