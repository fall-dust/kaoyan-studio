package com.kaoyan.studio.modules.ops;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.TutorService;
import com.kaoyan.studio.modules.daily.DailyService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 后台任务中心统一聚合与动作分发（四类：每日一句生成候选、每日一句自动核对、单题 AI 精讲、批量 AI 精讲）。
 * 设计要点：
 * - 复用各业务 Service 现有的查询/取消/重试/执行方法，不另写平行业务逻辑；
 * - CANCELLED 一律在 SQL 过滤且置于 LIMIT 之前，取消完全回退到发起前、不留已取消卡片；
 * - 最近完成的「删除记录/清空列表」只写 studio_bg_task_state.hidden=1 逻辑隐藏，绝不 DELETE 源业务行
 *   （避免 studio_tutor_doc.run_id ON DELETE CASCADE 连带删除已生成讲义）；
 * - 任务中心查询与取消/重试严格限定 CurrentUser.uid() 本人，即使管理员在任务中心也只操作本人任务。
 */
@Service
public class BackgroundTaskService {
    private static final Set<String> KINDS = Set.of("daily_gen_preview", "daily_auto_check", "tutor_run", "tutor_batch", "ai_run");
    private static final TypeReference<List<Map<String, Object>>> LIST_MAP = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final DailyService dailyService;
    private final TutorService tutorService;

    private final com.kaoyan.studio.modules.ai.run.AiRunService aiRunService;

    public BackgroundTaskService(JdbcTemplate jdbc, ObjectMapper om, DailyService dailyService, TutorService tutorService,
                                 com.kaoyan.studio.modules.ai.run.AiRunService aiRunService) {
        this.aiRunService = aiRunService;
        this.jdbc = jdbc;
        this.om = om;
        this.dailyService = dailyService;
        this.tutorService = tutorService;
    }

    /* ==================== 查询 ==================== */

    public List<Map<String, Object>> active() {
        List<Map<String, Object>> merged = new ArrayList<>();
        for (Map<String, Object> raw : dailyService.activeBackgroundTasks()) merged.add(normalizeActive(raw));
        for (Map<String, Object> raw : tutorService.activeBackgroundTasks()) merged.add(normalizeActive(raw));
        // 切片 3：通用 AI 运行接入同一任务中心投影（不另做任务中心）
        String uid = CurrentUser.uid();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT id, kind, title, state, progress, current_step, created_at FROM studio_ai_run "
                        + "WHERE uid=? AND state IN ('DRAFT','PLANNING','RUNNING','WAITING_CONFIRM','WAITING_INPUT') "
                        + "ORDER BY id DESC LIMIT 20", uid)) {
            Map<String, Object> t = new LinkedHashMap<>();
            long id = lnum(r.get("id"));
            String st = str(r.get("state"));
            t.put("key", "ai-run-" + id);
            t.put("kind", "ai_run");
            t.put("taskId", String.valueOf(id));
            t.put("status", "RUNNING");
            t.put("partial", false);
            t.put("seen", true);
            t.put("title", str(r.get("title")).isEmpty() ? "AI 学习助手 · " + str(r.get("kind")) : str(r.get("title")));
            t.put("subtitle", "WAITING_CONFIRM".equals(st) ? "等待你确认写入操作" : "正在执行：" + str(r.get("current_step")));
            t.put("detail", "");
            t.put("notice", "WAITING_CONFIRM".equals(st) ? "需要确认后继续" : "");
            t.put("error", "");
            t.put("percent", inum(r.get("progress")));
            t.put("done", 0);
            t.put("total", 0);
            t.put("startedAt", fmtTime(r.get("created_at")));
            t.put("finishedAt", "");
            t.put("canCancel", true);
            merged.add(t);
        }
        merged.sort((a, b) -> str(b.get("startedAt")).compareTo(str(a.get("startedAt"))));
        return merged;
    }

    private Map<String, Object> normalizeActive(Map<String, Object> raw) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("key", str(raw.get("key")));
        String kind = str(raw.get("kind"));
        t.put("kind", kind);
        Object rawTaskId = raw.get("taskId");
        t.put("taskId", rawTaskId == null ? "" : String.valueOf(rawTaskId));
        if (raw.get("jobId") != null) t.put("jobId", String.valueOf(raw.get("jobId")));
        if ("daily_gen_preview".equals(kind)) t.put("jobId", str(raw.get("taskId")));
        if (raw.get("questionId") instanceof Number n) t.put("questionId", n.longValue());
        t.put("status", "RUNNING");
        t.put("partial", false);
        t.put("seen", true);
        t.put("title", str(raw.get("title")));
        t.put("subtitle", str(raw.get("subtitle")));
        t.put("detail", str(raw.get("detail")));
        t.put("notice", str(raw.get("notice")));
        t.put("error", "");
        int pct = raw.get("percent") != null ? inum(raw.get("percent")) : inum(raw.get("progress"));
        t.put("percent", Math.max(0, Math.min(100, pct)));
        t.put("done", inum(raw.get("done")));
        t.put("total", inum(raw.get("total")));
        t.put("startedAt", fmtTime(raw.get("startedAt")));
        t.put("finishedAt", "");
        t.put("canCancel", true);
        return t;
    }

    public List<Map<String, Object>> recent(int limit, String statusFilter, String kindFilter) {
        int pageSize = clamp(limit, 1, 50);
        String sf = statusFilter == null ? "" : statusFilter.trim().toUpperCase();
        String kf = kindFilter == null ? "" : kindFilter.trim();
        if (!sf.isEmpty() && !"SUCCESS".equals(sf) && !"FAILED".equals(sf)) {
            throw new BizException(400, "不支持的状态筛选：" + statusFilter);
        }
        if (!kf.isEmpty() && !KINDS.contains(kf)) {
            throw new BizException(400, "不支持的任务类型筛选：" + kindFilter);
        }
        int fetch = Math.max(pageSize, 30);
        String uid = CurrentUser.uid();
        List<Map<String, Object>> merged = new ArrayList<>();
        // 类型筛选先跳过无关数据源；状态筛选下推到各源 SQL，先筛再 LIMIT
        // （否则「只看失败」会被大量近期成功任务挤占窗口，导致筛不出更早的失败记录）
        boolean wantGen = kf.isEmpty() || "daily_gen_preview".equals(kf);
        boolean wantRun = kf.isEmpty() || "tutor_run".equals(kf);
        boolean wantBatch = kf.isEmpty() || "tutor_batch".equals(kf);
        boolean wantCheck = kf.isEmpty() || "daily_auto_check".equals(kf);
        boolean wantAiRun = kf.isEmpty() || "ai_run".equals(kf);
        String runStateSql = sf.isEmpty() ? "state IN ('SUCCESS','FAILED')" : "state=?";
        String batchStateSql = "SUCCESS".equals(sf) ? "state='SUCCESS'"
                : "FAILED".equals(sf) ? "state IN ('FAILED','PARTIAL')"
                : "state IN ('SUCCESS','PARTIAL','FAILED')";
        String checkStateSql = sf.isEmpty() ? "status IN ('SUCCESS','FAILED')" : "status=?";

        if (wantGen) {
            for (Map<String, Object> t : dailyService.recentGenTasks(fetch, sf)) {
                t.put("partial", false);
                t.put("canCancel", false);
                merged.add(t);
            }
        }

        List<Map<String, Object>> runRows = wantRun ? (sf.isEmpty()
                ? jdbc.queryForList(
                        "SELECT id, uid, state, error_msg, started_at, finished_at, question_id, scope, doc_version_id "
                                + "FROM studio_tutor_run WHERE uid=? AND batch_id IS NULL AND " + runStateSql + " ORDER BY id DESC LIMIT ?",
                        uid, fetch)
                : jdbc.queryForList(
                        "SELECT id, uid, state, error_msg, started_at, finished_at, question_id, scope, doc_version_id "
                                + "FROM studio_tutor_run WHERE uid=? AND batch_id IS NULL AND " + runStateSql + " ORDER BY id DESC LIMIT ?",
                        uid, sf, fetch))
                : List.of();
        if (!runRows.isEmpty()) {
            List<Long> qids = new ArrayList<>();
            for (Map<String, Object> r : runRows) if (r.get("question_id") instanceof Number n) qids.add(n.longValue());
            Map<Long, Map<String, Object>> infoMap = TutorService.loadQuestionSummaries(jdbc, qids);
            for (Map<String, Object> r : runRows) {
                long runId = lnum(r.get("id"));
                String st = str(r.get("state"));
                Long qid = r.get("question_id") instanceof Number n ? n.longValue() : null;
                Map<String, Object> qi = qid != null ? infoMap.get(qid) : null;
                String qcode = qi != null && qi.get("qid") != null && !str(qi.get("qid")).isEmpty()
                        ? str(qi.get("qid")) : (qid != null ? "#" + qid : "");
                String err = str(r.get("error_msg"));
                boolean ok = "SUCCESS".equals(st);
                String scopeLabel = "SYSTEM".equals(str(r.get("scope"))) ? "全站共享版" : "我的个人版";
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("key", "tutor-run-" + runId);
                t.put("kind", "tutor_run");
                t.put("taskId", String.valueOf(runId));
                if (qid != null) t.put("questionId", qid);
                t.put("status", ok ? "SUCCESS" : "FAILED");
                t.put("partial", false);
                t.put("seen", false);
                t.put("title", qcode.isEmpty() ? "AI 精讲" : "AI 精讲 · " + qcode);
                t.put("subtitle", qi != null ? str(qi.get("stemBrief")) : "");
                t.put("detail", ok ? (scopeLabel + "讲义已生成，点击查看精讲")
                        : (err.isEmpty() ? "生成失败，可点击重试从失败步骤继续" : cut(err, 160)));
                t.put("notice", "");
                t.put("error", err);
                t.put("percent", ok ? 100 : 0);
                t.put("done", ok ? 1 : 0);
                t.put("total", 1);
                t.put("startedAt", fmtTime(r.get("started_at")));
                t.put("finishedAt", fmtTime(r.get("finished_at")));
                t.put("canCancel", false);
                merged.add(t);
            }
        }

        List<Map<String, Object>> batchRows = wantBatch ? jdbc.queryForList(
                "SELECT id, uid, scope, state, total_count, done_count, success_count, failed_count, skipped_count, detail_json, started_at, finished_at "
                        + "FROM studio_tutor_batch WHERE uid=? AND " + batchStateSql + " ORDER BY id DESC LIMIT ?",
                uid, fetch) : List.of();
        for (Map<String, Object> b : batchRows) {
            long bid = lnum(b.get("id"));
            String state = str(b.get("state"));
            boolean ok = "SUCCESS".equals(state);
            boolean partial = "PARTIAL".equals(state);
            int total = inum(b.get("total_count"));
            int success = inum(b.get("success_count"));
            int failed = inum(b.get("failed_count"));
            int skipped = inum(b.get("skipped_count"));
            List<Map<String, Object>> items = readJsonList(b.get("detail_json"));
            List<String> errMsgs = new ArrayList<>();
            for (Map<String, Object> it : items) {
                if ("FAILED".equals(str(it.get("status")))) {
                    String msg = str(it.get("message"));
                    if (!msg.isEmpty()) errMsgs.add(msg);
                }
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("key", "tutor-batch-" + bid);
            t.put("kind", "tutor_batch");
            t.put("taskId", String.valueOf(bid));
            t.put("batchId", bid);
            t.put("status", ok ? "SUCCESS" : "FAILED");
            t.put("partial", partial);
            t.put("seen", false);
            t.put("title", "批量 AI 精讲解析");
            t.put("subtitle", ("SYSTEM".equals(str(b.get("scope"))) ? "全站共享" : "我的个人") + " · 共 " + total + " 题");
            String detail = ok ? ("全部成功 " + success + " 题，点击查看批次详情")
                    : ("成功 " + success + " · 失败 " + failed + (skipped > 0 ? " · 跳过 " + skipped : "")
                        + (errMsgs.isEmpty() ? "" : "；" + cut(errMsgs.get(0), 80)));
            t.put("detail", detail);
            t.put("notice", "");
            t.put("error", ok ? "" : String.join("；", errMsgs).isEmpty() ? cut(detail, 160) : cut(String.join("；", errMsgs), 200));
            t.put("percent", ok ? 100 : 0);
            t.put("done", inum(b.get("done_count")));
            t.put("total", total);
            t.put("startedAt", fmtTime(b.get("started_at")));
            t.put("finishedAt", fmtTime(b.get("finished_at")));
            t.put("canCancel", false);
            merged.add(t);
        }

        List<Map<String, Object>> checkRows = wantCheck ? (sf.isEmpty()
                ? jdbc.queryForList(
                        "SELECT id, uid, status, total, done, percent, detail, error_message, started_at, finished_at "
                                + "FROM studio_daily_auto_check_job WHERE uid=? AND " + checkStateSql + " ORDER BY id DESC LIMIT ?",
                        uid, fetch)
                : jdbc.queryForList(
                        "SELECT id, uid, status, total, done, percent, detail, error_message, started_at, finished_at "
                                + "FROM studio_daily_auto_check_job WHERE uid=? AND " + checkStateSql + " ORDER BY id DESC LIMIT ?",
                        uid, sf, fetch))
                : List.of();
        for (Map<String, Object> r : checkRows) {
            long cid = lnum(r.get("id"));
            String st = str(r.get("status"));
            String err = str(r.get("error_message"));
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("key", "daily-check-" + cid);
            t.put("kind", "daily_auto_check");
            t.put("taskId", String.valueOf(cid));
            t.put("status", st);
            t.put("partial", false);
            t.put("seen", false);
            t.put("title", "每日一句 · 自动核对");
            t.put("subtitle", "我的专属句库 · 计划核对 " + inum(r.get("total")) + " 句");
            t.put("detail", str(r.get("detail")));
            t.put("notice", "");
            t.put("error", err);
            t.put("percent", "SUCCESS".equals(st) ? 100 : inum(r.get("percent")));
            t.put("done", inum(r.get("done")));
            t.put("total", inum(r.get("total")));
            t.put("startedAt", fmtTime(r.get("started_at")));
            t.put("finishedAt", fmtTime(r.get("finished_at")));
            t.put("canCancel", false);
            merged.add(t);
        }

        // 通用 AI 运行：CANCELLED 只留内部审计，不进入用户最近完成列表；PARTIAL 归并到失败筛选
        String aiStateSql = sf.isEmpty() ? "state IN ('SUCCESS','FAILED','PARTIAL')"
                : "SUCCESS".equals(sf) ? "state='SUCCESS'" : "state IN ('FAILED','PARTIAL')";
        List<Map<String, Object>> aiRows = wantAiRun ? jdbc.queryForList(
                "SELECT id, uid, kind, title, state, progress, result_ref, error_msg, created_at, finished_at "
                        + "FROM studio_ai_run WHERE uid=? AND " + aiStateSql + " ORDER BY id DESC LIMIT ?", uid, fetch)
                : List.of();
        for (Map<String, Object> r : aiRows) {
            long id = lnum(r.get("id"));
            String st = str(r.get("state"));
            boolean ok = "SUCCESS".equals(st);
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("key", "ai-run-" + id);
            t.put("kind", "ai_run");
            t.put("taskId", String.valueOf(id));
            t.put("status", ok ? "SUCCESS" : "FAILED");
            t.put("partial", "PARTIAL".equals(st));
            t.put("seen", false);
            t.put("title", str(r.get("title")).isEmpty() ? "AI 学习助手 · " + str(r.get("kind")) : str(r.get("title")));
            t.put("subtitle", str(r.get("result_ref")).isEmpty() ? "" : "结果：" + str(r.get("result_ref")));
            t.put("detail", "");
            t.put("notice", "");
            t.put("error", ok ? "" : str(r.get("error_msg")));
            t.put("percent", ok ? 100 : inum(r.get("progress")));
            t.put("done", 0);
            t.put("total", 0);
            t.put("startedAt", fmtTime(r.get("created_at")));
            t.put("finishedAt", fmtTime(r.get("finished_at")));
            t.put("canCancel", false);
            merged.add(t);
        }

        for (Map<String, Object> t : merged) {
            if (str(t.get("finishedAt")).isEmpty()) t.put("finishedAt", str(t.get("startedAt")));
        }
        Map<String, Map<String, Object>> stateMap = loadTaskStates(uid, merged);
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> t : merged) {
            String key = str(t.get("key"));
            Map<String, Object> st = stateMap.get(key);
            if (st != null && toBool(st.get("hidden"))) continue;
            boolean seen;
            if (st != null) {
                seen = toBool(st.get("seen"));
            } else {
                seen = "daily_gen_preview".equals(str(t.get("kind"))) && toBool(t.get("seen"));
            }
            t.put("seen", seen);
            String tStatus = str(t.get("status"));
            String tKind = str(t.get("kind"));
            if (!sf.isEmpty() && !sf.equals(tStatus)) continue;
            if (!kf.isEmpty() && !kf.equals(tKind)) continue;
            filtered.add(t);
        }
        filtered.sort((a, b) -> {
            int c = str(b.get("finishedAt")).compareTo(str(a.get("finishedAt")));
            return c != 0 ? c : str(b.get("key")).compareTo(str(a.get("key")));
        });
        return filtered.size() > pageSize ? new ArrayList<>(filtered.subList(0, pageSize)) : filtered;
    }

    /* ==================== 动作分发（复用各业务 Service） ==================== */

    public Map<String, Object> cancel(String kind, String taskId) {
        switch (requireKind(kind)) {
            case "daily_gen_preview" -> {
                Map<String, Object> out = dailyService.cancelGenJob(str(taskId));
                refreshTaskState("daily-gen-" + str(taskId), true);
                return out;
            }
            case "daily_auto_check" -> {
                Map<String, Object> out = dailyService.cancelAutoCheck(parseLongId(taskId, "核对任务"));
                refreshTaskState("daily-check-" + parseLongId(taskId, "核对任务"), true);
                return out;
            }
            case "tutor_run" -> {
                long runId = parseLongId(taskId, "精讲任务");
                Map<String, Object> row = ownRow("SELECT id, uid, state FROM studio_tutor_run WHERE id=?", runId);
                if ("CANCELLED".equals(str(row.get("state")))) return Map.of("status", "CANCELLED", "idempotent", true);
                if (!"RUNNING".equals(str(row.get("state")))) throw new BizException("任务已结束，无需取消");
                tutorService.cancelRun(runId);
                return Map.of("status", "CANCELLED");
            }
            case "tutor_batch" -> {
                long batchId = parseLongId(taskId, "批次任务");
                Map<String, Object> row = ownRow("SELECT id, uid, state FROM studio_tutor_batch WHERE id=?", batchId);
                if ("CANCELLED".equals(str(row.get("state")))) return Map.of("status", "CANCELLED", "idempotent", true);
                if (!"RUNNING".equals(str(row.get("state")))) throw new BizException("批次已结束，无需取消");
                tutorService.cancelBatch(batchId);
                return Map.of("status", "CANCELLED");
            }
            case "ai_run" -> {
                var handle = aiRunService.cancel(CurrentUser.uid(), parseLongId(taskId, "AI 运行"));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("status", handle.state().name());
                out.put("partial", handle.partial());
                out.put("idempotent", handle.state().terminal());
                return out;
            }
            default -> throw new BizException(400, "不支持的任务类型");
        }
    }

    public Map<String, Object> retry(String kind, String taskId) {
        switch (requireKind(kind)) {
            case "daily_gen_preview" -> {
                Map<String, Object> job = dailyService.getGenJob(str(taskId));
                if ("RUNNING".equals(str(job.get("status")))) throw new BizException(409, "任务正在运行中，无需重试");
                Map<String, Object> params = job.get("params") instanceof Map<?, ?> m ? toStringMap(m) : Map.of();
                Map<String, Object> body = new LinkedHashMap<>();
                Object cat = params.get("categoryCode") != null ? params.get("categoryCode") : params.get("effectiveCategoryCode");
                body.put("categoryCode", cat == null ? "" : str(cat));
                body.put("count", inum(params.get("count")) > 0 ? inum(params.get("count")) : 2);
                body.put("theme", str(params.get("theme")));
                String scope = "public".equals(str(params.get("targetScope"))) ? "public" : "mine";
                body.put("targetScope", scope);
                return dailyService.startGenJob(body, scope);
            }
            case "daily_auto_check" -> {
                return dailyService.retryAutoCheck(parseLongId(taskId, "核对任务"));
            }
            case "tutor_run" -> {
                long runId = parseLongId(taskId, "精讲任务");
                ownRow("SELECT id, uid, state FROM studio_tutor_run WHERE id=?", runId);
                return tutorService.retryRun(runId, Map.of());
            }
            case "tutor_batch" -> {
                long batchId = parseLongId(taskId, "批次任务");
                Map<String, Object> row = ownRow("SELECT id, uid, state, scope, feedback, detail_json FROM studio_tutor_batch WHERE id=?", batchId);
                if ("CANCELLED".equals(str(row.get("state")))) throw new BizException(400, "已取消的任务不可直接重试");
                if ("RUNNING".equals(str(row.get("state")))) throw new BizException(409, "批次正在运行中，无需重试");
                List<Long> failedQids = new ArrayList<>();
                for (Map<String, Object> it : readJsonList(row.get("detail_json"))) {
                    if ("FAILED".equals(str(it.get("status"))) && it.get("questionId") instanceof Number n) {
                        long qid = n.longValue();
                        if (!failedQids.contains(qid)) failedQids.add(qid);
                    }
                }
                if (failedQids.isEmpty()) throw new BizException("该批次没有可重试的失败题目");
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("questionIds", failedQids);
                body.put("feedback", row.get("feedback") == null ? "" : str(row.get("feedback")));
                body.put("share", "SYSTEM".equals(str(row.get("scope"))));
                Map<String, Object> created = tutorService.startBatch(body);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("retried", true);
                out.put("retriedCount", failedQids.size());
                out.put("batch", created);
                return out;
            }
            case "ai_run" -> {
                var handle = aiRunService.retry(CurrentUser.uid(), authoritiesOfCurrentUser(),
                        parseLongId(taskId, "AI 运行"), true);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("retried", true);
                out.put("status", handle.state().name());
                return out;
            }
            default -> throw new BizException(400, "不支持的任务类型");
        }
    }

    private java.util.Collection<String> authoritiesOfCurrentUser() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return List.of();
        return auth.getAuthorities().stream().map(a -> a.getAuthority()).toList();
    }

    public void markSeen(String kind, String taskId) {
        String key = toTaskKey(kind, taskId);
        String uid = CurrentUser.uid();
        jdbc.update("INSERT INTO studio_bg_task_state(uid, task_key, seen, hidden) VALUES(?, ?, 1, 0) "
                + "ON DUPLICATE KEY UPDATE seen=1", uid, key);
        if ("daily_gen_preview".equals(kind)) dailyService.markGenJobSeen(str(taskId));
    }

    public void markAllSeen() {
        String uid = CurrentUser.uid();
        List<String> keys = collectTerminalKeys(uid);
        upsertState(keys, uid, "seen");
        jdbc.update("UPDATE studio_daily_gen_job SET seen=1 WHERE uid=? AND status IN ('SUCCESS','FAILED')", uid);
    }

    public void hideRecent(String kind, String taskId) {
        String key = toTaskKey(kind, taskId);
        String uid = CurrentUser.uid();
        jdbc.update("INSERT INTO studio_bg_task_state(uid, task_key, seen, hidden) VALUES(?, ?, 1, 1) "
                + "ON DUPLICATE KEY UPDATE hidden=1, seen=1", uid, key);
        if ("daily_gen_preview".equals(kind)) dailyService.markGenJobSeen(str(taskId));
    }

    public void clearRecent() {
        String uid = CurrentUser.uid();
        upsertState(collectTerminalKeys(uid), uid, "hidden");
    }

    /* ==================== 内部工具 ==================== */

    private void refreshTaskState(String key, boolean seen) {
        String uid = CurrentUser.uid();
        jdbc.update("INSERT INTO studio_bg_task_state(uid, task_key, seen, hidden) VALUES(?, ?, ?, 0) "
                + "ON DUPLICATE KEY UPDATE seen=VALUES(seen)", uid, key, seen ? 1 : 0);
    }

    private static String toTaskKey(String kind, String taskId) {
        String id = taskId == null ? "" : taskId.trim();
        if (id.isEmpty()) throw new BizException(400, "任务ID不能为空");
        switch (kind == null ? "" : kind) {
            case "daily_gen_preview" -> { return "daily-gen-" + id; }
            case "daily_auto_check" -> { return "daily-check-" + id; }
            case "tutor_run" -> { return "tutor-run-" + id; }
            case "tutor_batch" -> { return "tutor-batch-" + id; }
            case "ai_run" -> { return "ai-run-" + id; }
            default -> throw new BizException(400, "不支持的任务类型");
        }
    }

    private static String requireKind(String kind) {
        String k = kind == null ? "" : kind.trim();
        if (!KINDS.contains(k)) throw new BizException(400, "不支持的任务类型：" + kind);
        return k;
    }

    private Map<String, Object> ownRow(String sql, long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, id);
        if (rows.isEmpty()) throw new BizException(404, "任务不存在");
        Map<String, Object> row = rows.get(0);
        if (!CurrentUser.uid().equals(str(row.get("uid")))) throw new BizException(404, "任务不存在");
        return row;
    }

    private Map<String, Map<String, Object>> loadTaskStates(String uid, List<Map<String, Object>> items) {
        Map<String, Map<String, Object>> out = new HashMap<>();
        if (items.isEmpty()) return out;
        List<Object> args = new ArrayList<>();
        args.add(uid);
        StringBuilder in = new StringBuilder();
        for (Map<String, Object> t : items) {
            if (in.length() > 0) in.append(',');
            in.append('?');
            args.add(str(t.get("key")));
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT task_key, seen, hidden FROM studio_bg_task_state WHERE uid=? AND task_key IN (" + in + ")", args.toArray());
        for (Map<String, Object> r : rows) out.put(str(r.get("task_key")), r);
        return out;
    }

    private List<String> collectTerminalKeys(String uid) {
        List<String> keys = new ArrayList<>();
        for (String jobKey : jdbc.queryForList("SELECT job_key FROM studio_daily_gen_job WHERE uid=? AND status IN ('SUCCESS','FAILED')", String.class, uid)) {
            keys.add("daily-gen-" + jobKey);
        }
        for (Long id : jdbc.queryForList("SELECT id FROM studio_tutor_run WHERE uid=? AND batch_id IS NULL AND state IN ('SUCCESS','FAILED')", Long.class, uid)) {
            keys.add("tutor-run-" + id);
        }
        for (Long id : jdbc.queryForList("SELECT id FROM studio_tutor_batch WHERE uid=? AND state IN ('SUCCESS','PARTIAL','FAILED')", Long.class, uid)) {
            keys.add("tutor-batch-" + id);
        }
        for (Long id : jdbc.queryForList("SELECT id FROM studio_daily_auto_check_job WHERE uid=? AND status IN ('SUCCESS','FAILED')", Long.class, uid)) {
            keys.add("daily-check-" + id);
        }
        return keys;
    }

    private void upsertState(List<String> keys, String uid, String mode) {
        int i = 0;
        while (i < keys.size()) {
            int end = Math.min(keys.size(), i + 400);
            StringBuilder vals = new StringBuilder();
            List<Object> args = new ArrayList<>();
            for (int j = i; j < end; j++) {
                if (vals.length() > 0) vals.append(',');
                vals.append("(?,?,?,?)");
                args.add(uid);
                args.add(keys.get(j));
                args.add(1);
                args.add("hidden".equals(mode) ? 1 : 0);
            }
            String sql = "INSERT INTO studio_bg_task_state(uid, task_key, seen, hidden) VALUES " + vals
                    + ("hidden".equals(mode) ? " ON DUPLICATE KEY UPDATE hidden=1, seen=1"
                                             : " ON DUPLICATE KEY UPDATE seen=1");
            jdbc.update(sql, args.toArray());
            i = end;
        }
    }

    private List<Map<String, Object>> readJsonList(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw);
        if (s.isBlank()) return List.of();
        try {
            List<Map<String, Object>> parsed = om.readValue(s, LIST_MAP);
            return parsed == null ? List.of() : parsed;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static long parseLongId(String taskId, String label) {
        try {
            return Long.parseLong(taskId == null ? "" : taskId.trim());
        } catch (NumberFormatException e) {
            throw new BizException(400, label + "ID不合法");
        }
    }

    private static Map<String, Object> toStringMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
        return out;
    }

    private static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }
    private static int inum(Object v) {
        if (v instanceof Number n) return n.intValue();
        try { return v == null ? 0 : Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return 0; }
    }
    private static long lnum(Object v) {
        if (v instanceof Number n) return n.longValue();
        try { return v == null ? 0L : Long.parseLong(String.valueOf(v).trim()); } catch (Exception e) { return 0L; }
    }
    private static String str(Object v) { return v == null ? "" : String.valueOf(v); }
    private static boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return "true".equalsIgnoreCase(String.valueOf(v)) || "1".equals(String.valueOf(v));
    }
    private static String fmtTime(Object v) {
        if (v == null) return "";
        String s = String.valueOf(v).replace('T', ' ');
        return s.length() >= 19 ? s.substring(0, 19) : s;
    }
    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
