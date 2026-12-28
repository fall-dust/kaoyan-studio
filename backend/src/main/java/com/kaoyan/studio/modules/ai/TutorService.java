package com.kaoyan.studio.modules.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.security.OwnershipGuard;
import jakarta.annotation.PostConstruct;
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
 * 3. 双层作用域：scope='USER' 个人精讲（任何登录学习者均可为自己生成，uid 隔离）；scope='SYSTEM' 全站共享精讲（仅 content:write 可发布）。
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
    private final Set<Long> runningIds = ConcurrentHashMap.newKeySet();
    private final Set<Long> activeBatchIds = ConcurrentHashMap.newKeySet();
    private final Object batchLock = new Object();

    private static final Pattern IMG_MD = Pattern.compile("!\\[[^\\]]*\\]\\(([^)\\s]+)\\)");
    private static final Pattern SVG_FENCED = Pattern.compile("(?is)```(?:svg|xml|html)?\\s*(<svg[\\s\\S]*?</svg>)\\s*```");
    private static final Pattern SVG_RAW = Pattern.compile("(?is)(<svg[\\s\\S]*?</svg>)");

    public TutorService(JdbcTemplate jdbc, QuestionMapper questionMapper, AiEngine engine, AiService aiService,
                        OwnershipGuard guard, ObjectMapper om, PlatformTransactionManager ptm) {
        this.jdbc = jdbc;
        this.questionMapper = questionMapper;
        this.engine = engine;
        this.aiService = aiService;
        this.guard = guard;
        this.om = om;
        this.tx = new TransactionTemplate(ptm);
    }

    @PostConstruct
    public void recoverStaleRuns() {
        try {
            jdbc.update("UPDATE studio_tutor_step SET state='FAILED', error_msg='服务重启导致中断，可点击重试从本步继续', finished_at=NOW(3) WHERE state IN ('RUNNING','PENDING') AND run_id IN (SELECT id FROM (SELECT id FROM studio_tutor_run WHERE state='RUNNING') t)");
            jdbc.update("UPDATE studio_tutor_run SET state='FAILED', error_msg='服务重启导致任务中断，可点击「继续重试」从断点继续' WHERE state='RUNNING'");
            try {
                List<Map<String, Object>> staleBatches = jdbc.queryForList("SELECT id, detail_json FROM studio_tutor_batch WHERE state='RUNNING'");
                for (Map<String, Object> sb : staleBatches) {
                    List<Map<String, Object>> items = readBatchItems(sb.get("detail_json"));
                    for (Map<String, Object> it : items) {
                        String st = String.valueOf(it.get("status"));
                        if ("QUEUED".equals(st) || "RUNNING".equals(st)) {
                            it.put("status", "FAILED");
                            it.put("message", "服务重启中断，可在卷页重新一键解析");
                        }
                    }
                    jdbc.update("UPDATE studio_tutor_batch SET state='FAILED', done_count=?, success_count=?, failed_count=?, detail_json=?, finished_at=NOW(3) WHERE id=?",
                            items.size(), countBatchItems(items, "SUCCESS"), countBatchItems(items, "FAILED"), writeJson(items), sb.get("id"));
                }
            } catch (Exception ignored) { /* V7 未就绪兜底 */ }
        } catch (Exception ignored) { /* Flyway 首次执行时序兜底 */ }
    }

    // ---------------- 查询 ----------------

    public Map<String, Object> overview(long questionId) {
        guard.assertQuestionReadable(questionId);
        String uid = CurrentUser.uid();
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> userActive = findActiveDoc(questionId, "USER", uid);
        Map<String, Object> sysActive = findActiveDoc(questionId, "SYSTEM", "");
        out.put("userActive", userActive);
        out.put("systemActive", sysActive);
        out.put("effective", userActive != null ? userActive : sysActive);
        out.put("effectiveSource", userActive != null ? "USER" : sysActive != null ? "SYSTEM" : "NONE");
        boolean canShare = guard.canManageContent() || guard.isAdmin();
        out.put("canShareGlobal", canShare);

        // 普通学习者只看「我的个人版本 + 当前上架的全站共享版」；未上架/已撤回的历史全站版仅内容管理员可见，用于重新上架。
        String verWhere = canShare ? "(d.scope='SYSTEM' OR (d.scope='USER' AND d.uid=?))" : "(d.scope='USER' AND d.uid=? OR (d.scope='SYSTEM' AND d.is_active=1))";
        List<Map<String, Object>> verRows = jdbc.queryForList(
                "SELECT d.id, d.question_id, d.version_no, d.scope, d.uid, d.run_id, d.label, d.model, d.is_active, d.created_at, " +
                        "COALESCE(NULLIF(u.display_name,''), u.username, IF(d.uid<>'', d.uid, d.created_by)) AS author_name, u.avatar_url AS author_avatar " +
                        "FROM studio_tutor_doc d LEFT JOIN studio_sys_user u ON u.id=COALESCE(NULLIF(d.uid,''), d.created_by) " +
                        "WHERE d.question_id=? AND " + verWhere + " ORDER BY d.id DESC LIMIT 40", questionId, uid);
        for (Map<String, Object> v : verRows) {
            v.put("mine", uid.equals(String.valueOf(v.get("uid"))));
            v.put("doc", readDocById(((Number) v.get("id")).longValue()));
            attachVersionRun(v, uid, canShare);
        }
        out.put("versions", verRows);
        if (userActive != null) attachVersionRun(userActive, uid, canShare);
        if (sysActive != null) attachVersionRun(sysActive, uid, canShare);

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

    /** 给版本附上其生成运行摘要（含步骤列表），使「生成链路」始终对应当前阅读的版本而非最近一次运行。 */
    private void attachVersionRun(Map<String, Object> v, String viewerUid, boolean canShare) {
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
        boolean isOwner = viewerUid.equals(String.valueOf(r.get("uid")));
        boolean publishedSystem = "SYSTEM".equals(String.valueOf(v.get("scope"))) && toBool(v.get("is_active"));
        if (!isOwner && !canShare && !publishedSystem) return;
        if (!isOwner && !canShare) r.put("feedback", ""); // 他人仅看共享版的过程时，不外泄原作者私人重编反馈
        r.put("steps", listStepSummaries(runId));
        v.put("run", r);
    }

    public Map<String, Object> stepDetail(long stepId) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT s.*, r.uid AS run_uid, r.question_id AS run_question_id FROM studio_tutor_step s JOIN studio_tutor_run r ON r.id=s.run_id WHERE s.id=?", stepId);
        if (rows.isEmpty()) throw new BizException(404, "步骤不存在");
        Map<String, Object> s = rows.get(0);
        Object runUid = s.get("run_uid");
        Object runQuestionId = s.get("run_question_id");
        s.remove("run_uid");
        s.remove("run_question_id");
        boolean isOwner = uid.equals(String.valueOf(runUid)) || guard.isAdmin();
        if (isOwner) return s;
        // 非本人查看「当前上架的全站共享版」对应步骤：允许看产出，但不公开含首刷档案/私人反馈的 Prompt 与思考原文
        Object runIdObj = s.get("run_id");
        Integer publishedCnt = runIdObj instanceof Number rn
                ? jdbc.queryForObject("SELECT COUNT(*) FROM studio_tutor_doc WHERE run_id=? AND scope='SYSTEM' AND is_active=1", Integer.class, rn.longValue())
                : 0;
        if (publishedCnt != null && publishedCnt > 0 && runQuestionId != null) {
            guard.assertQuestionReadable(((Number) runQuestionId).longValue());
            Map<String, Object> safe = new LinkedHashMap<>();
            for (String k : List.of("id", "run_id", "step_key", "title", "step_order", "state", "error_msg", "retry_count", "started_at", "finished_at", "model", "finish_reason", "raw_output_text", "output_text")) {
                safe.put(k, s.get(k));
            }
            safe.put("shared_redacted", true);
            return safe;
        }
        throw new BizException(403, "无权查看他人的生成过程记录");
    }

    public Map<String, Object> versionDetail(long versionId) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.*, COALESCE(NULLIF(u.display_name,''), u.username, IF(d.uid<>'', d.uid, d.created_by)) AS author_name, u.avatar_url AS author_avatar " +
                        "FROM studio_tutor_doc d LEFT JOIN studio_sys_user u ON u.id=COALESCE(NULLIF(d.uid,''), d.created_by) WHERE d.id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "版本不存在");
        Map<String, Object> v = rows.get(0);
        boolean mine = uid.equals(String.valueOf(v.get("uid")));
        if ("USER".equals(v.get("scope")) && !mine) throw new BizException(403, "只能查看本人的个人精讲版本");
        guard.assertQuestionReadable(((Number) v.get("question_id")).longValue());
        boolean canShare = guard.canManageContent() || guard.isAdmin();
        if ("SYSTEM".equals(v.get("scope")) && !toBool(v.get("is_active")) && !canShare) {
            throw new BizException(403, "该全站共享版本已下架");
        }
        v.put("mine", mine);
        v.put("doc", readDocById(versionId));
        attachVersionRun(v, uid, canShare);
        return v;
    }

    /** 把指定的个人版本快照直接发布为全站共享版（不重新调用模型、不消耗 token，原个人版保持不变）。 */
    public Map<String, Object> publishToSystem(long versionId) {
        if (!guard.canManageContent() && !guard.isAdmin()) throw new BizException(403, "发布全站共享精讲需要内容管理权限");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_tutor_doc WHERE id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "版本不存在");
        Map<String, Object> src = rows.get(0);
        guard.assertQuestionReadable(((Number) src.get("question_id")).longValue());
        if ("USER".equals(src.get("scope")) && !CurrentUser.uid().equals(String.valueOf(src.get("uid"))) && !guard.isAdmin()) {
            throw new BizException(403, "只能发布本人的个人精讲版本");
        }
        Map<String, Object> doc = readDocById(versionId);
        Map<String, Object> newDoc = new LinkedHashMap<>(doc);
        Map<String, Object> meta = new LinkedHashMap<>();
        Object mObj = doc.get("meta");
        if (mObj instanceof Map<?, ?> mm) for (Map.Entry<?, ?> e : mm.entrySet()) if (e.getKey() != null) meta.put(String.valueOf(e.getKey()), e.getValue());
        meta.put("scope", "SYSTEM");
        meta.put("publishedFromDocId", versionId);
        meta.put("publishedFromVersion", src.get("version_no"));
        newDoc.put("meta", meta);
        long questionId = ((Number) src.get("question_id")).longValue();
        final long[] newId = new long[1];
        tx.executeWithoutResult(st -> {
            Integer maxV = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM studio_tutor_doc WHERE question_id=? AND scope='SYSTEM' AND uid=''", Integer.class, questionId);
            int vno = (maxV == null ? 0 : maxV) + 1;
            jdbc.update("UPDATE studio_tutor_doc SET is_active=0 WHERE question_id=? AND scope='SYSTEM' AND uid=''", questionId);
            String label = "v" + vno + " · " + src.get("model") + ("USER".equals(src.get("scope")) ? "（发布自个人 v" + src.get("version_no") + "）" : "");
            jdbc.update("INSERT INTO studio_tutor_doc(question_id, version_no, scope, uid, run_id, label, model, doc_json, is_active, created_by) VALUES(?,?,'SYSTEM','',?,?,?,?,1,?)",
                    questionId, vno, src.get("run_id"), label, src.get("model"), writeJson(newDoc), CurrentUser.uid());
            newId[0] = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        });
        return versionDetail(newId[0]);
    }

    /** 撤回当前上架的全站共享版（不删除版本，管理员仍可预览或重新上架）。 */
    public void unpublishSystemVersion(long versionId) {
        if (!guard.canManageContent() && !guard.isAdmin()) throw new BizException(403, "撤回全站共享精讲需要内容管理权限");
        int n = jdbc.update("UPDATE studio_tutor_doc SET is_active=0 WHERE id=? AND scope='SYSTEM'", versionId);
        if (n == 0) throw new BizException("该版本不是全站共享版本，无法撤回共享");
    }

    private Map<String, Object> findActiveDoc(long questionId, String scope, String uidPart) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, question_id, version_no, scope, uid, run_id, label, model, is_active, created_at FROM studio_tutor_doc " +
                        "WHERE question_id=? AND scope=? AND uid=? AND is_active=1 ORDER BY version_no DESC LIMIT 1", questionId, scope, uidPart);
        if (rows.isEmpty()) return null;
        Map<String, Object> m = rows.get(0);
        m.put("doc", readDocById(((Number) m.get("id")).longValue()));
        return m;
    }
    // ---------------- 启动与异步执行 ----------------

    public Map<String, Object> startRun(long questionId, Map<String, Object> body) {
        guard.assertQuestionReadable(questionId);
        String uid = CurrentUser.uid();
        boolean share = Boolean.TRUE.equals(body.get("share"));
        if (share && !guard.canManageContent() && !guard.isAdmin()) throw new BizException(403, "共享到全站精讲需要内容管理权限");
        String scope = share ? "SYSTEM" : "USER";
        String uidPart = share ? "" : uid;

        // 同一题同一用户同一时间只允许一个运行中的任务（超过 30 分钟未推进的遗留任务自动标记中断）
        jdbc.update("UPDATE studio_tutor_step SET state='FAILED', error_msg='超时中断，可重试', finished_at=NOW(3) WHERE state IN ('PENDING','RUNNING') AND run_id IN (SELECT id FROM (SELECT id FROM studio_tutor_run WHERE question_id=? AND uid=? AND state='RUNNING' AND started_at < DATE_SUB(NOW(3), INTERVAL 30 MINUTE)) t)", questionId, uid);
        jdbc.update("UPDATE studio_tutor_run SET state='FAILED', error_msg='任务超时中断，可重试', finished_at=NOW(3) WHERE question_id=? AND uid=? AND state='RUNNING' AND started_at < DATE_SUB(NOW(3), INTERVAL 30 MINUTE)", questionId, uid);
        Integer doing = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tutor_run WHERE question_id=? AND uid=? AND state='RUNNING'", Integer.class, questionId, uid);
        if (doing != null && doing > 0) throw new BizException(409, "这道题已有一个正在生成的精讲任务，请稍候或在下方进度卡中取消");

        AiEngine.ProviderConfig cfg = aiService.activeProvider();
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) {
            throw new BizException(AiEngine.NO_PRIVATE_KEY_MSG);
        }
        Question q = questionMapper.selectById(questionId);
        if (q == null) throw new BizException(404, "题目不存在");

        String feedback = body.get("feedback") != null ? String.valueOf(body.get("feedback")).trim() : "";
        long runIdLong = insertRunRow(questionId, uid, scope, feedback, null, cfg);
        Long runId = runIdLong;

        runningIds.add(runId);
        Thread.ofVirtual().name("tutor-run-" + runId).start(() -> {
            try { executeRun(runId, cfg); }
            finally { runningIds.remove(runId); }
        });
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("runId", runId);
        r.put("state", "RUNNING");
        r.put("scope", scope);
        r.put("model", cfg.model());
        return r;
    }

    public void cancelRun(long runId) {
        Map<String, Object> r = ownedRun(runId);
        jdbc.update("UPDATE studio_tutor_run SET cancel_requested=1, state='CANCELLED', finished_at=NOW(3) WHERE id=? AND state='RUNNING'", r.get("id"));
        jdbc.update("UPDATE studio_tutor_step SET state='CANCELLED', finished_at=NOW(3) WHERE run_id=? AND state IN ('PENDING','RUNNING')", r.get("id"));
    }

    public Map<String, Object> retryRun(long runId, Map<String, Object> body) {
        Map<String, Object> r = ownedRun(runId);
        if (runningIds.contains(runId)) throw new BizException(409, "任务正在执行中，无需重复提交");
        String state = String.valueOf(r.get("state"));
        if ("SUCCESS".equals(state)) throw new BizException("该任务已生成成功，如需不同版本请点击「新建精讲」");
        if ("CANCELLED".equals(state)) throw new BizException("该任务已取消并回退，不能从断点继续；请点击「重编 / 优化」发起全新生成");
        String stepKey = body.get("stepKey") != null ? String.valueOf(body.get("stepKey")) : "";
        if (!stepKey.isBlank()) {
            jdbc.update("UPDATE studio_tutor_step SET state='PENDING', error_msg=NULL, retry_count=retry_count+1, finished_at=NULL WHERE run_id=? AND step_key=?", runId, stepKey);
            // 若重跑 plan，已写好的后续 write/fix 块可能过时，由 plan 执行器统一重建 write 步骤
        } else {
            jdbc.update("UPDATE studio_tutor_step SET state='PENDING', error_msg=NULL, retry_count=retry_count+1, finished_at=NULL WHERE run_id=? AND state='FAILED'", runId);
        }
        // 若剩余 PENDING 步为 0（例如最后一步失败且所有 PENDING 已处理完）则重新检查是否还有可推进的步
        jdbc.update("UPDATE studio_tutor_run SET state='RUNNING', error_msg=NULL, cancel_requested=0, finished_at=NULL WHERE id=?", runId);

        AiEngine.ProviderConfig cfg = aiService.activeProvider();
        if (cfg == null) throw new BizException(AiEngine.NO_PRIVATE_KEY_MSG);
        // 用最近一次运行时的 model 优先保持一致（若提供商被切换则用当前激活提供商并记录）
        runningIds.add(runId);
        Thread.ofVirtual().name("tutor-retry-" + runId).start(() -> {
            try { executeRun(runId, cfg); }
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
        boolean share = Boolean.TRUE.equals(body.get("share"));
        if (share && !guard.canManageContent() && !guard.isAdmin()) throw new BizException(403, "共享到全站精讲需要内容管理权限");
        String scope = share ? "SYSTEM" : "USER";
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
            if (!force && (findActiveDoc(qid, "USER", uid) != null || findActiveDoc(qid, "SYSTEM", "") != null)) {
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
        if (!activeBatchIds.add(batchId)) return;
        List<Map<String, Object>> initItems = readBatchItems(batchRow(batchId).get("detail_json"));
        int workCount = countBatchItems(initItems, "QUEUED");
        if (workCount <= 0) {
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
            if (!doing.isEmpty()) {
                runId = doing.get(0);
            } else {
                runId = insertRunRow(qid, uid, scope, feedback, batchId, cfg);
            }
            setBatchItemRunId(batchId, idx, runId);

            if (doing.isEmpty()) {
                runningIds.add(runId);
                try { executeRun(runId, cfg); }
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
        List<Map<String, Object>> rows = guard.isAdmin()
                ? jdbc.queryForList("SELECT * FROM studio_tutor_batch ORDER BY id DESC LIMIT " + lim)
                : jdbc.queryForList("SELECT * FROM studio_tutor_batch WHERE uid=? ORDER BY id DESC LIMIT " + lim, CurrentUser.uid());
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
        List<Map<String, Object>> rows = guard.isAdmin()
                ? jdbc.queryForList("SELECT id, question_id, batch_id, uid, scope, model, state, feedback, vision_used, doc_version_id, current_step, error_msg, started_at, finished_at, created_at FROM studio_tutor_run ORDER BY id DESC LIMIT " + lim)
                : jdbc.queryForList("SELECT id, question_id, batch_id, uid, scope, model, state, feedback, vision_used, doc_version_id, current_step, error_msg, started_at, finished_at, created_at FROM studio_tutor_run WHERE uid=? ORDER BY id DESC LIMIT " + lim, CurrentUser.uid());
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

    private void executeRun(long runId, AiEngine.ProviderConfig cfg) {
        try {
            while (true) {
                Map<String, Object> run = jdbc.queryForMap("SELECT * FROM studio_tutor_run WHERE id=?", runId);
                if (!"RUNNING".equals(String.valueOf(run.get("state"))) || toBool(run.get("cancel_requested"))) return;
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
                    // 步骤返回瞬间若已被取消，不再把该步标记 SUCCESS 或追加配图/后续步骤，直接按取消回退收尾
                    if (isRunCancelRequested(runId)) {
                        jdbc.update("UPDATE studio_tutor_step SET state='CANCELLED', finished_at=NOW(3) WHERE run_id=? AND state IN ('RUNNING','PENDING')", runId);
                        return;
                    }
                    jdbc.update("UPDATE studio_tutor_step SET state='SUCCESS', finished_at=NOW(3), error_msg=NULL WHERE id=?", stepId);
                    if (stepKey.startsWith("write_")) ensureDiagramStepIfNeeded(runId, step);
                } catch (Exception e) {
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
                jdbc.update("UPDATE studio_tutor_run SET state='FAILED', error_msg=?, finished_at=NOW(3) WHERE id=? AND state='RUNNING'",
                        "执行异常：" + String.valueOf(e.getMessage()).substring(0, Math.min(400, String.valueOf(e.getMessage()).length())), runId);
            } catch (Exception ignored) {}
        }
    }

    private void runStep(long runId, Map<String, Object> run, Question q, String stepKey, String stepTitle, AiEngine.ProviderConfig cfg) {
        String feedback = run.get("feedback") != null ? String.valueOf(run.get("feedback")) : "";
        List<String> imageUrls = extractImageUrls(q);
        String stemContext = buildQuestionContext(q, run, imageUrls, false);
        String contextHead = buildQuestionContext(q, run, imageUrls, true);

        switch (stepKey) {
            case "facts" -> {
                String sys = "你是严谨考研命题审题专家。只负责客观读题与事实锚定，不提前推导解法。必须输出严格 JSON。";
                String p = stemContext + "\n\n请只根据题干与题图（此时不提供官方答案，禁止猜测答案）输出 JSON（不要输出 markdown 代码围栏）：\n" +
                        "{\"facts\":[\"条件1：精确写出已知数值、符号、区间、单位或题干限定（逐条列出）\"], " +
                        "\"figureFacts\":[\"题图观察：写出图上能看清的坐标刻度、标注数字、区域面积数字、曲线走向与交点位置；若未附清晰图或某项看不清必须明确写未辨认清楚\"], " +
                        "\"asked\":\"本题要求解的目标量\", \"answerFormat\":\"最终答案应写成什么形式（如选择题选项字母 / 填空题带单位与精度 / 解答题结论形式）\", " +
                        "\"traps\":[\"本题题干中最容易误读的一处细节\"], \"figureClear\":true或false, \"conflicts\":[\"题干条件、题图读数之间有矛盾时逐条写出；没有就给空数组\"]}\n" +
                        "铁律：若附带了题图，图中数值只能写你真正从图上读到的；看不清宁可写“未辨认清楚”，严禁猜测编造数字。";
                saveInputPrompt(runId, stepKey, sys, p);
                AiEngine.RichChatResult res = callRichLive(runId, stepKey, cfg, sys, p, imageUrls, true);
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
                String personalCtx = "SYSTEM".equals(String.valueOf(run.get("scope")))
                        ? "（全站公共精讲：面向全体考生做通用讲解，不引用任何个人首刷得分、作答或私人评语）"
                        : personalAnswerContext(q.getId(), String.valueOf(run.get("uid")));
                String sys = "你是资深考研主讲老师。先完全独立推导题目得到你自己的答案（不得用官方答案倒推），再与官方答案核对。讲解结构必须因题制宜，绝不套用固定模板名。必须输出严格 JSON。";
                String p = contextHead + "\n\n【审题事实锚点（最高优先级，禁止违背）】\n" + factsJson +
                        "\n\n" + TUTOR_FACT_PRIORITY + "\n" +
                        "\n【该学习者本题首刷档案（用于针对性指出个人错因）】\n" + personalCtx +
                        (feedback.isBlank() ? "" : "\n【用户本次重编特别要求】\n" + feedback) +
                        "\n\n本题允许引用的原图 URL 列表（写作正文中如需对照原图只能用这里的 URL，严禁编造其它图片链接）：\n" + writeJson(imageUrls) + "\n" +
                        "\n请先独立推导并与官方答案核对，再为本题量身定制 3~5 个精讲块（body 讲义将按此顺序连续编排成一篇讲义）。\n" +
                        "输出 JSON（不要代码围栏）：{\"derivedAnswer\":\"你推导出的最终答案（简洁）\", \"officialMatch\":true或false, \"verifyNote\":\"与官方答案核对说明（如不一致必须写清原因，以数学推导与事实锚点为准）\", \"blocks\":[{\"title\":\"精炼贴题的中文小标题（6~14字，体现本题具体内容，不要泛泛叫模块一/举一反三）\", \"goal\":\"本块具体讲透什么（一句话概括：面向首刷卡壳的考生，用大白话点出要讲清的具体卡点）\", \"needsDiagram\":true或false, \"diagramReason\":\"一句话说明本块为何必须配图或为何不需要配图\", \"diagramSpec\":\"仅当 needsDiagram=true 时必填：图上必须画出哪些对象、区域、刻度、正负号、关键标注（数值只能取自事实锚点）；false 时填空字符串\"}]}\n" +
                        "块序列设计原则：覆盖审题突破口/核心推导主线（最详尽）/关键原理或图像关系说明（如需要）/逐项排除或易错边界（选择题或易混题）/本题独有的方法提炼。3~5 块之间内容不重叠，合并讲清同一知识链；块序按「先建立直觉 → 再展开推导 → 再对照易错/选项」由浅入深排列；原卷解析可参考但不能照抄堆砌，要用更通俗的话重新组织。\n" +
                        "【配图决策核心原则：图片不是必需品，但必要时必须有，且要灵活】\n" +
                        "1. 不设配图数量配额，整篇讲义允许 0 张原理图：纯靠公式、分步推导或 Markdown 对比表格就能讲清楚的，不要为好看硬配图。\n" +
                        "2. 满足以下「必要场景」的块必须标 needsDiagram=true：几何区域/阴影面积/正负面积累积（如速度时间图面积差、位移差）、旋转体体积与截面位置、曲线交点或临界参数下形态突变、需要辅助线/角度/法向才能看懂的几何关系；408 中链表指针重接拓扑、树旋转与堆调整前后形态、复杂图遍历/最短路径结构、非平凡进程状态迁移、分页/分段地址映射等纯文字极易脑补出错的结构。即使原题已有清晰题图，若需要额外标注面积正负、辅助线或局部原理拆解，也应标 true 画「标注辅助原理图」。\n" +
                        "3. 满足以下「非必要场景」通常标 needsDiagram=false：纯代数恒等变形、求导积分、Taylor 展开、行列式与矩阵初等变换、极限计算、简单概率公式代入、概念与优缺点辨析（优先 Markdown 表格）、指令执行或变量跟踪（优先步骤表格）、一句话能讲清的定义。\n" +
                        "4. 判断依据是「这张图能否显著降低理解或算错难度」，而不是图越多越好或越少越好。若本块属于分步骤执行的算法过程（如指针逐行重连、树旋转阶段、排序趟次、矩阵初等变换、几何分步构造）且配图确有必要，可在 diagramSpec 中注明『宜做分步演示图』并简述分为哪 3~6 步、每步重点展示什么；不是分步图需求就不要硬拆。";
                saveInputPrompt(runId, stepKey, sys, p);
                AiEngine.RichChatResult res = callRichLive(runId, stepKey, cfg, sys, p, imageUrls, true);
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
                                brief.append("  [原理图").append(k + 1).append(" 图上文字标注]: ")
                                        .append(String.join(" | ", svgTextLabels(String.valueOf(dm.get("svg"))))).append("\n");
                            }
                        }
                    }
                }
                String factsJson = run.get("facts_json") != null ? String.valueOf(run.get("facts_json")) : "{}";
                String derivedJsonStr = writeJson(readRunJsonMap(runId, "derived_json"));
                String sys = "你是严格的数学/专业课终审校对员。只检查硬性事实错误、公式计算错误、数值抄错（尤其与图上标注数字不符）、推导自相矛盾、必要配图块缺图或图上关键数值与事实锚点冲突，以及公式定界符错误、违规 # 标题这类客观格式问题；忽略措辞风格细节与图多图少偏好。输出严格 JSON。";
                String p = "题干：\n" + nvl(q.getStemMd()) + "\n\n官方答案：\n" + nvl(q.getAnswerMd()) +
                        "\n\n【独立推导结论（与官方答案不一致时以推导和事实锚点为准，不得把正确的推导判成错误）】\n" + derivedJsonStr +
                        "\n\n事实锚点：\n" + factsJson +
                        (feedback.isBlank() ? "" : "\n\n【用户本次重编特别要求（审校时不得与它冲突）】\n" + feedback) +
                        "\n\n" + TUTOR_FACT_PRIORITY +
                        "\n\n以下是整篇讲义各块正文与原理图上的文字标注，请核对：" +
                        "1) 数字、符号、答案与事实锚点和独立推导是否一致，各块之间有无前后矛盾；" +
                        "2) 规划为「必需」配图的块是否缺少原理图；" +
                        "3) 原理图文字标注里的数值、正负号、坐标是否与题干事实锚点冲突（若图内按步骤分了多层标注，不同步骤出现不同值是正常的，不要把「图上未画某辅助线」或跨步状态变化当硬伤，只报明确画错或缺必需图）；" +
                        "4) 客观格式错误：$ / $$ 定界符是否配对、$...$ 内侧是否夹了多余空格或跨行导致渲染失败、是否出现任何 # 标题行或最外层 ```markdown 围栏；" +
                        "5) 若官方答案与独立推导/事实锚点矛盾，禁止要求把正确推导改成错误答案，可在 instruction 中说明该矛盾供编者注记：\n" + brief +
                        "\n\n输出 JSON（不要代码围栏，最多列 5 个最重要的硬伤，无硬伤返回空数组）：{\"pass\":true, \"issues\":[{\"blockKey\":\"b1\", \"instruction\":\"明确指出哪一处数字/公式/图/格式错了以及应改成的正确内容\"}]}";
                saveInputPrompt(runId, stepKey, sys, p);
                AiEngine.RichChatResult res = callRichLive(runId, stepKey, cfg, sys, p, imageUrls, true);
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
                    String personalCtx = "SYSTEM".equals(String.valueOf(run.get("scope")))
                        ? "（全站公共精讲：面向全体考生做通用讲解，不引用任何个人首刷得分、作答或私人评语）"
                        : personalAnswerContext(q.getId(), String.valueOf(run.get("uid")));

                    String diagramSpec = spec != null ? String.valueOf(spec.getOrDefault("diagramSpec", "")) : "";
                    String diagramReason = spec != null ? String.valueOf(spec.getOrDefault("diagramReason", "")) : "";
                    String diaRule = needDia
                            ? "7. 【本块为必要配图块，必须配图】配图必要性已判定为必需（原因：" + diagramReason + "）。**必须**在正文最需要它的段落之后附至少 1 个 ```svg 代码块，不能只写文字或「见下图」而不给图。\n" +
                              "   图上必须表达的内容：" + (diagramSpec.isBlank() ? "本块核心几何/结构关系及事实锚点中的关键数值" : diagramSpec) + "\n   " + svgGuideSpec()
                            : "7. 【本块配图灵活可选，不强制也不硬凑】默认用严密公式、分步推导或 Markdown 对比表格讲清即可，**不需要配图时不要输出任何 SVG**。但若你在写作中发现某处结构/几何关系文字确实容易讲岔，允许灵活补 1 张简洁准确的原理示意图，放在对应段落后面；如确需配图，输出 1 个 ```svg 代码块（viewBox 640×320，浅底 #faf8f2 只画一次、主色 #224D48、强调 #B54736、所有文字显式 fill 且 font-size≥13、不重叠不出界，只用内联属性，严禁 <style>/<script>/事件属性，严禁重绘原题图）。";
                    String sys = "你是考研金牌主讲老师（数学与 408 通用），讲课像面对面带学生做题：先讲人话直觉，再给严格推导，通俗易懂但不失严谨、不丢得分点。只输出本块正文 Markdown，绝不输出任何 # 标题行。";
                    String p = contextHead + "\n\n【事实锚点（图上数值、题干条件，必须严格照此使用，禁止臆造数字）】\n" + factsJson +
                            "\n" + TUTOR_FACT_PRIORITY +
                            "\n【全篇独立推导结论（与官方答案不一致时以它为准）】\n" + derived +
                            "\n【本题允许引用的原图 URL（仅下列 URL 可用，严禁编造其他图片地址；如需对照原图可在正文写 ![原题题图](URL)）】\n" + writeJson(imageUrls) +
                            (prevCtx.length() > 0 ? "\n【前面块已经讲过的内容（只作衔接参考，本块不要重复展开，直接接着往深讲）】\n" + prevCtx : "") +
                            "\n【学习者首刷错因参考（如与本题相关，可用一句话自然点出该同学的具体失误；没有记录就忽略）】\n" + personalCtx +
                            (feedback.isBlank() ? "" : "\n【用户特别反馈要求（优先级高于默认风格）】\n" + feedback) +
                            "\n\n现在请撰写本块正文：标题《" + title + "》，本块目标：" + goal + "\n" +
                            "写作硬要求：\n" +
                            "1. 直接写正文内容，第一行不要出现「" + title + "」或任何以 # 开头的标题行；块内也不用 # 标题行分层（改用加粗小句、编号步骤或引用块）；不要使用 ```markdown 最外层围栏；结尾不要写「下一块我们将…」之类元话语。\n" +
                            tutorStyleRule() +
                            tutorRigorousRule() +
                            "4. 只准使用事实锚点与题干里的数字、条件、结论，不得编造锚点之外的数值或新条件；原卷解析仅供理解题意，严禁整段照抄，必须用你自己的话重新讲。\n" +
                            "5. 数学公式：行内用 $...$（$ 紧贴公式、内侧不留空格、不跨行）；独立公式 $$...$$ 独占段落且前后空行；多行推导可用 aligned 环境；可用列表、加粗、引用块或对比表格突出重点。\n" +
                            tutorTypeRule(q) +
                            diaRule;
                    saveInputPrompt(runId, stepKey, sys, p);
                    AiEngine.RichChatResult res = callRichLive(runId, stepKey, cfg, sys, p, imageUrls, false);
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
                    String title = String.valueOf(target.get("title"));
                    String goal = spec != null ? String.valueOf(spec.getOrDefault("goal", "")) : "";
                    String diagramSpec = spec != null ? String.valueOf(spec.getOrDefault("diagramSpec", "")) : "";
                    String reason = spec != null ? String.valueOf(spec.getOrDefault("diagramReason", "")) : "";
                    String body = String.valueOf(target.get("body"));
                    String factsJson = run.get("facts_json") != null ? String.valueOf(run.get("facts_json")) : "{}";
                    String sys = "你是考研讲义原理示意图绘制专家。只输出一个 ```svg 代码块（可在前面写一句不超过 30 字的看图引导语，不要任何 # 标题，不要复述整段正文，不要代码围栏包外层）。";
                    String p = contextHead + "\n\n【事实锚点（图上数值唯一来源）】\n" + factsJson +
                            "\n\n本块标题《" + title + "》，本块目标：" + goal + "\n必须配图的原因：" + reason +
                            "\n图上必须表达的内容：" + (diagramSpec.isBlank() ? "本块核心几何/结构关系及关键标注" : diagramSpec) +
                            "\n\n本块现有正文（供你理解图应放在哪段之后，正文本身不必重抄）：\n" + body +
                            "\n\n请只输出一个 ```svg 代码块，数值与刻度严格取自事实锚点（严禁编造）。遵守以下统一绘图规范：\n" + svgGuideSpec();
                    saveInputPrompt(runId, stepKey, sys, p);
                    AiEngine.RichChatResult res = callRichLive(runId, stepKey, cfg, sys, p, imageUrls, false);
                    Map<String, Object> c = cleanBlockMarkdown(title, res.content(), imageUrls);
                    List<?> newDiags = (List<?>) c.get("diagrams");
                    if (newDiags == null || newDiags.isEmpty()) {
                        throw new BizException("必要配图补齐未产出有效 SVG 原理图，请重试本步（或在 AI 工坊切换绘图更稳的模型）");
                    }
                    // 该步骤仅在目标块 diagrams 为空时插入，直接替换 diagrams 并内嵌正文，索引严格一一对应
                    target.put("diagrams", newDiags);
                    String lead = String.valueOf(c.get("body")).trim();
                    // 若补图模型只输出了 SVG（占位符独占一行）则补一句简短图注，避免图悬空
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
                    String sys = "你是讲义修订专家。只修正指出的错误，其余正确内容、篇幅与通俗易懂的表达风格保持不动（不得改写成更学术晦涩的版本），输出修订后的本块完整 Markdown 正文（不要任何 # 标题行，不要代码围栏包外层，不设字数上限，公式用 $...$ / $$...$$，行内 $ 内侧不留空格不跨行，独立公式 $$ 前后空行）。";
                    String p = "题干：\n" + nvl(q.getStemMd()) + "\n官方答案：" + nvl(q.getAnswerMd()) +
                            "\n\n【独立推导结论（与官方答案不一致时以推导和事实锚点为准）】\n" + derivedJsonStr +
                            "\n\n事实锚点：" + factsJson +
                            "\n" + TUTOR_FACT_PRIORITY + "\n" +
                            (feedback.isBlank() ? "" : "\n【用户之前提出的特别要求（本次修订不得与之冲突）】\n" + feedback + "\n") +
                            "\n本题允许引用的原图 URL（不得编造其它链接）：\n" + writeJson(imageUrls) +
                            "\n\n本块标题《" + bTitle + "》，" + (needDia ? "本块为【必要配图块】，修订后必须保留有效原理示意图。\n" : "") +
                            "审核指出的修改意见：\n" + instruction +
                            "\n\n修订要求：只做与修改意见直接相关的最小必要改动（建议同步修顺与改动处直接相连的句子），其余段落原样保留；保持原有的通俗讲法与排版；不得借修订新增未指出的内容或删减其他正确内容。\n" +
                            "\n配图处理规则：本块原先独立保存了 " + oldDiagrams.size() + " 张原理示意图。\n" +
                            "- 如果本次修改不涉及图、且你不输出任何新的 ```svg 代码块：程序会自动把原有的全部原理图保留下来，你不需要画图。\n" +
                            "- 如果审核要求重画错图或补图：请在本块正文的合适位置直接输出新的 ```svg 代码块（必须遵守下方的统一 SVG 规范），程序将使用你新画的图。规范：\n" + svgGuideSpec() + "\n" +
                            "\n\n本块原正文：\n" + oldBodyPlain + "\n\n请输出修订后的完整正文：";
                    saveInputPrompt(runId, stepKey, sys, p);
                    AiEngine.RichChatResult res = callRichLive(runId, stepKey, cfg, sys, p, imageUrls, false);
                    Map<String, Object> cleaned = cleanBlockMarkdown(bTitle, res.content(), imageUrls);
                    List<?> newD = (List<?>) cleaned.get("diagrams");
                    if ((newD == null || newD.isEmpty()) && !oldDiagrams.isEmpty()) {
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
        AiEngine.RichChatResult res = engine.callRichStream(cfg, sys, p, imageUrls, jsonMode,
                (reasonSoFar, contentSoFar) -> {
                    try {
                        jdbc.update("UPDATE studio_tutor_step SET reasoning_text=?, raw_output_text=?, model=? WHERE id=?",
                                reasonSoFar, contentSoFar, cfg.model(), sid);
                    } catch (Exception ignored) { /* 单帧快照写入失败不中断模型流，下一步完成时仍会完整落库 */ }
                },
                () -> isRunCancelRequested(runId));
        return res;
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
        jdbc.update("UPDATE studio_tutor_step SET output_text=?, raw_output_text=?, reasoning_text=?, finish_reason=?, model=? WHERE id=?",
                processedOutput,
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
            long questionId = ((Number) run.get("question_id")).longValue();
            String scope = String.valueOf(run.get("scope"));
            String uidPart = "SYSTEM".equals(scope) ? "" : String.valueOf(run.get("uid"));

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
            meta.put("scope", scope);
            meta.put("visionUsed", toBool(run.get("vision_used")));
            meta.put("derivedAnswer", derived.get("derivedAnswer"));
            meta.put("officialMatch", derived.get("officialMatch"));
            meta.put("verifyNote", derived.get("verifyNote"));
            meta.put("feedback", run.get("feedback"));
            doc.put("meta", meta);
            doc.put("blocks", ordered);

            Integer maxV = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM studio_tutor_doc WHERE question_id=? AND scope=? AND uid=?", Integer.class, questionId, scope, uidPart);
            int vno = (maxV == null ? 0 : maxV) + 1;
            jdbc.update("UPDATE studio_tutor_doc SET is_active=0 WHERE question_id=? AND scope=? AND uid=?", questionId, scope, uidPart);
            String label = "v" + vno + " · " + (String.valueOf(run.get("model"))) + (run.get("feedback") != null && !String.valueOf(run.get("feedback")).isBlank() ? " · 按反馈优化" : "");
            jdbc.update("INSERT INTO studio_tutor_doc(question_id, version_no, scope, uid, run_id, label, model, doc_json, is_active, created_by) VALUES(?,?,?,?,?,?,?,?,1,?)",
                    questionId, vno, scope, uidPart, runId, label, String.valueOf(run.get("model")), writeJson(doc), uidPart.isBlank() ? String.valueOf(run.get("uid")) : uidPart);
            Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            jdbc.update("UPDATE studio_tutor_run SET state='SUCCESS', doc_version_id=?, current_step='已完成', finished_at=NOW(3) WHERE id=?", vid, runId);
        });
    }

    public void activateVersion(long versionId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_tutor_doc WHERE id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "版本不存在");
        Map<String, Object> v = rows.get(0);
        String uid = CurrentUser.uid();
        String scope = String.valueOf(v.get("scope"));
        if ("SYSTEM".equals(scope)) {
            if (!guard.canManageContent() && !guard.isAdmin()) throw new BizException(403, "切换全站共享精讲需要内容管理权限");
        } else {
            if (!uid.equals(String.valueOf(v.get("uid")))) throw new BizException(403, "只能切换自己的个人精讲版本");
        }
        tx.executeWithoutResult(st -> {
            jdbc.update("UPDATE studio_tutor_doc SET is_active=0 WHERE question_id=? AND scope=? AND uid=?",
                    v.get("question_id"), scope, v.get("uid"));
            jdbc.update("UPDATE studio_tutor_doc SET is_active=1 WHERE id=?", versionId);
        });
    }

    // ---------------- 文本清洗与辅助 ----------------

    private Map<String, Object> cleanBlockMarkdown(String blockTitle, String raw, List<String> allowedImgs) {
        List<String> svgs = new ArrayList<>();
        String s = raw == null ? "" : raw.trim();
        // 去掉最外层 ```markdown 包裹（如果有）
        if (s.startsWith("```markdown") && s.endsWith("```")) s = s.substring(11, s.length() - 3).trim();
        // SVG 抽取后原位保留占位符 [[TUTOR_DIAG_k]]，前端按占位符位置交错渲染，避免图全部堆到块尾
        Matcher m1 = SVG_FENCED.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m1.find()) {
            String svg = validSvg(m1.group(1));
            String repl = "";
            if (svg != null && svgs.size() < 3) {
                svgs.add(svg);
                repl = "\n\n[[TUTOR_DIAG_" + (svgs.size() - 1) + "]]\n\n";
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
            if (svg != null && svgs.size() < 3) {
                svgs.add(svg);
                repl = "\n\n[[TUTOR_DIAG_" + (svgs.size() - 1) + "]]\n\n";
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
        List<Map<String, Object>> diagrams = new ArrayList<>();
        for (String svg : svgs) diagrams.add(Map.of("svg", svg));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("body", cleaned);
        out.put("diagrams", diagrams);
        return out;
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

    /** 全流程统一事实优先级，避免 plan / write / review / fix 各自表述打架 */
    private static final String TUTOR_FACT_PRIORITY =
            "【事实优先级（冲突时唯一裁决顺序）】题干原文与题图可辨认事实 ＞ 独立推导结论 ＞ 官方答案 ＞ 原卷解析（仅参考）。若独立推导与官方答案不一致：正文以严格推导与事实锚点为准，并如实说明分歧原因；禁止为迎合官方答案写出错误推导，也禁止篡改或编造官方答案。";

    /** 通俗易懂写作规范（write 步核心要求，所有需要重写正文的步骤保持一致口径） */
    private String tutorStyleRule() {
        return "2. 【通俗易懂（本讲义第一优先的表达风格）】读者是刚首刷完、记得基本定义但一做题就卡壳的考研同学，不是零基础科普也不是出题阅卷老师。必须做到：\n" +
                "   (1) 先人话、后公式：每个关键概念/公式先用一句大白话说清「它是什么、在算什么、为什么需要它」（可用贴切的生活化类比），再给严格定义或推导；类比只帮理解、不能代替定义，讲完立刻回到规范表述。\n" +
                "   (2) 不跳步：关键代数变形、换元、符号方向、判据条件一步一步写出来；除真正一步代入外，禁止用「显然」「易知」「同理可得」跳过关键步骤。\n" +
                "   (3) 符号说人话：新符号第一次出现时用中文说明它代表什么量、单位是什么；关键公式后面紧跟一句「翻译」（这个式子说明了什么关系）。\n" +
                "   (4) 抽象配具体：抽象条件或易混概念，配一个具体小例子/反例（优先用本题事实锚点里的数字）或对比表格，让人一眼看出差别。\n" +
                "   (5) 排版轻量：一段只说一件事，短段落 + 编号步骤 + 加粗要点 + 必要表格/引用块，拒绝大段文字墙；可用第二人称「你」直接点出错因，像面对面讲题。\n" +
                "   (6) 不写套话：禁止「综上所述」「由此可见」「不难发现」等八股过渡句，不卖萌不幼稚、不堆砌术语；通俗不等于口语化到失分。\n";
    }

    /** 严谨与信息密度底线 */
    private String tutorRigorousRule() {
        return "3. 【严谨与密度底线】通俗表达不能改变数学/专业含义；最终公式、结论、答案必须用规范术语和符号书写，得分点、边界条件一个不能少；篇幅按需、不设字数上限，但句句要有信息量，不写正确废话。\n";
    }

    /** 按题型追加差异化的写作硬要求 */
    private String tutorTypeRule(Question q) {
        String t = q.getQType() == null ? "" : q.getQType();
        if ("choice".equals(t)) {
            return "6. 【选择题专项】必须逐项讲：正确项为什么对、每个错误项具体错在哪（点出干扰手法：漏条件/边界错/概念混淆/公式误用等），不能只解释正确项就完事；最后明确写出正确选项字母。\n";
        }
        if ("fill".equals(t)) {
            return "6. 【填空题专项】必须完整推导到最终结果，写明单位与题干要求的作答格式（小数位、分数或根式等），并在结尾明确标出最终答案；不能只给过程不给结论。\n";
        }
        return "6. 【解答题专项】按得分点分步书写：每步先写依据（定理/定义/条件）再写结论，关键判据、边界与单位写全，结尾给出完整结论，方便按步骤给分。\n";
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

    /** 静态原理图 / 连续微动图 / PPT 式分步演示图三形态统一绘图规范（write、fixdia、fix 共用，确保一致） */
    private String svgGuideSpec() {
        return "【统一 SVG 规范：三种形态按需要三选一，不要混用堆砌】\n" +
                "基础要求（三种形态通用）：输出完整 <svg viewBox=\"0 0 640 320\" xmlns=\"http://www.w3.org/2000/svg\" width=\"640\" height=\"320\">...</svg>；最先画浅底背景矩形 <rect x=\"0\" y=\"0\" width=\"640\" height=\"320\" rx=\"10\" fill=\"#faf8f2\"/>（背景矩形全图只画一次）；主色深青 #224D48、当前变化/强调朱砂 #B54736、已完成/稳定状态青绿 #2e7d32、辅助线暖灰 #8a877e；所有文字显式写 fill（浅底上用 #1f2d3d 或 #224D48，深底色块上才用 #ffffff），font-size>=13，文字标签错开不重叠、不超出画布；只用 SVG 原生内联属性（fill/stroke/opacity/stroke-width/stroke-dasharray 等），严禁 <style>、<script>、<foreignObject>、任何 on 开头事件属性、<set> 标签或对 href 属性的动画。用箭头 marker 或 <polygon> 画箭头时，marker 必须在 <defs> 中定义且 id 唯一。严禁重绘或冒充原题题图！\n" +
                "形态A【静态原理图】：默认主力。适合一次性展示几何区域、截面或静态结构关系。\n" +
                "形态B【连续微动图】：仅当「连续变化过程」本身是理解难点时使用（如动点沿曲线移动、割线逼近切线、面积随参数扫掠）。在图形元素内部嵌 <animate> / <animateTransform> / <animateMotion>，只用时间轴 begin=\"0s\" + repeatCount=\"indefinite\" + dur=\"5s\"~\"9s\" 的无限循环（不要用单次 freeze 或点击触发）；被动画元素本身必须写好基础属性作为初始位置；文字标注放在静止图层里，不要跟着运动元素乱跑。连续微动图在一篇讲义里一般 0~1 处点睛即可（最多放在真正含连续运动的主图块），纯代数求导块、结论/易错点清单块不要硬配动图。\n" +
                "形态C【分步演示图：PPT 式上一步/下一步，算法/指针/代码执行/多步构造过程强烈推荐】：严格按以下分层语法写，程序会自动加步骤切换控制条：\n" +
                "  1) 整张图只写一个外层 <svg>，固定不变的底图（坐标轴、外框骨架、固定标题、背景 rect）放在不带 data-step 属性的普通 <g> 里（只在背景 rect 画一次，各步骤层里绝不要再画背景 rect 挡住下层！）。\n" +
                "  2) 第 k 步用户要看到的变化内容包在独立一层 <g data-step=\"k\" data-note=\"本步中文解说（一句话讲清这一步做了什么和为什么，40字以内，内部不要用英文双引号）\"> ... </g> 中，k 从 1 连续递增，共 3~6 步。\n" +
                "  3) 程序在第 k 步只显示「普通骨架组 + data-step=k 的那一层」，其余 data-step 层都会隐藏！所以每一层 data-step 里必须画全这一步应该看到的当前完整状态与连线（可在 <defs> 定义 <g id=\"nd\">...</g> 结点模板，各层用 <use href=\"#nd\" x=\"...\" y=\"...\"/> 复用，超省空间且位置精准）；不能只画增量导致上一步已经改好的指针或连线消失。\n" +
                "  4) 本步刚执行的动作/变化的指针箭头/移动后的元素用朱砂 #B54736 粗线或高亮框突出，未变的骨架用 #224D48 细线。\n" +
                "  5) 分步图若属于规划为「必需配图」的块，输出这一张包含多个 data-step 层的 SVG 即视为满足配图要求（不要再额外套第二张并列大图）。\n" +
                "形态C 标准骨架参考（照此结构按题替换内容与步数）：\n" +
                "```svg\n" +
                "<svg viewBox=\"0 0 640 320\" xmlns=\"http://www.w3.org/2000/svg\" width=\"640\" height=\"320\">\n" +
                "<rect x=\"0\" y=\"0\" width=\"640\" height=\"320\" rx=\"10\" fill=\"#faf8f2\"/>\n" +
                "<defs><marker id=\"arr\" viewBox=\"0 0 10 10\" refX=\"9\" refY=\"5\" markerWidth=\"7\" markerHeight=\"7\" orient=\"auto\"><path d=\"M0,0 L10,5 L0,10 z\" fill=\"#B54736\"/></marker><g id=\"nd\"><rect x=\"-28\" y=\"-20\" width=\"56\" height=\"40\" rx=\"6\" fill=\"#ffffff\" stroke=\"#224D48\" stroke-width=\"2\"/></g></defs>\n" +
                "<g font-size=\"14\" fill=\"#224D48\"><text x=\"24\" y=\"30\">示例标题：按步骤推进</text></g>\n" +
                "<g data-step=\"1\" data-note=\"第1步：初始指针指向第一个结点\"><use href=\"#nd\" x=\"120\" y=\"150\"/><use href=\"#nd\" x=\"260\" y=\"150\"/><text x=\"112\" y=\"104\" font-size=\"14\" fill=\"#B54736\">p</text></g>\n" +
                "<g data-step=\"2\" data-note=\"第2步：指针移到下一结点并保留连线\"><use href=\"#nd\" x=\"120\" y=\"150\"/><use href=\"#nd\" x=\"260\" y=\"150\"/><line x1=\"148\" y1=\"150\" x2=\"228\" y2=\"150\" stroke=\"#224D48\" stroke-width=\"2\"/><text x=\"252\" y=\"104\" font-size=\"14\" fill=\"#B54736\">p</text></g>\n" +
                "</svg>\n```\n";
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
