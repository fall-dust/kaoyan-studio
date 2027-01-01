package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ops.BackgroundTaskService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一运行契约门面（方案 7.1，切片 4）：为「使用专用引擎的存量后台任务」提供统一 RunHandle 视图。
 *
 * <p>不迁移业务事实源：AI 通用运行仍以 studio_ai_run 为准；精讲仍以 studio_tutor_run / batch 为准；
 * 每日一句仍以现有 job 表为准。本门面只做统一状态映射与动作转发（取消/重试委托给既有
 * AiRunService 与 BackgroundTaskService），所有入口严格按 uid 校验归属，他人任务一律 404。</p>
 */
@Service
public class UnifiedRunService {

    private final JdbcTemplate jdbc;
    private final AiRunService aiRuns;
    private final BackgroundTaskService tasks;

    public UnifiedRunService(JdbcTemplate jdbc, AiRunService aiRuns, BackgroundTaskService tasks) {
        this.jdbc = jdbc;
        this.aiRuns = aiRuns;
        this.tasks = tasks;
    }

    public Map<String, Object> get(String uid, String kind, String id, Collection<String> auth) {
        String k = kind == null ? "" : kind.trim();
        switch (k) {
            case "ai_run", "copilot_note_draft", "study_plan", "question_import" -> {
                long rid = parseId(id);
                Map<String, Object> r = one("SELECT * FROM studio_ai_run WHERE id=? AND uid=?", rid, uid);
                if (r == null || (!"ai_run".equals(k) && !k.equals(str(r.get("kind"))))) {
                    throw new BizException(404, "AI 运行不存在");
                }
                return aiRunView(r);
            }
            case "tutor_run" -> {
                long rid = parseId(id);
                Map<String, Object> r = one("SELECT * FROM studio_tutor_run WHERE id=? AND uid=?", rid, uid);
                if (r == null) throw new BizException(404, "精讲任务不存在");
                return tutorView(r);
            }
            case "tutor_batch" -> {
                long bid = parseId(id);
                Map<String, Object> b = one("SELECT * FROM studio_tutor_batch WHERE id=? AND uid=?", bid, uid);
                if (b == null) throw new BizException(404, "批量精讲任务不存在");
                return batchView(b);
            }
            case "daily_gen_preview" -> {
                Map<String, Object> j = one("SELECT * FROM studio_daily_gen_job WHERE job_key=? AND uid=?", id, uid);
                if (j == null) throw new BizException(404, "每日一句生成任务不存在");
                return dailyGenView(j);
            }
            case "daily_auto_check" -> {
                long jid = parseId(id);
                Map<String, Object> j = one("SELECT * FROM studio_daily_auto_check_job WHERE id=? AND uid=?", jid, uid);
                if (j == null) throw new BizException(404, "每日一句核对任务不存在");
                Map<String, Object> v = base(jid, k, uid);
                String st = str(j.get("status"));
                v.put("state", st);
                v.put("progress", inum(j.get("percent")));
                v.put("currentStep", str(j.get("detail")));
                v.put("error", str(j.get("error_message")));
                v.put("resultRef", "daily-auto-check:" + jid);
                v.put("canCancel", "RUNNING".equals(st));
                v.put("canRetry", "FAILED".equals(st));
                v.put("viewUrl", "/daily");
                return v;
            }
            default -> throw new BizException(400, "不支持的运行 kind：" + kind);
        }
    }

    public Map<String, Object> cancel(String uid, String kind, String id, Collection<String> auth) {
        Map<String, Object> before = get(uid, kind, id, auth); // 先校验归属与存在性
        String realKind = str(before.get("kind"));
        if ("ai_run".equals(before.get("family"))) {
            aiRuns.cancel(uid, ((Number) before.get("runId")).longValue());
        } else {
            tasks.cancel(realKind, String.valueOf(before.get("taskId")));
        }
        return get(uid, kind, id, auth);
    }

    public Map<String, Object> retry(String uid, String kind, String id, Collection<String> auth, boolean allowUnknownRetry) {
        Map<String, Object> before = get(uid, kind, id, auth);
        String realKind = str(before.get("kind"));
        if ("ai_run".equals(before.get("family"))) {
            aiRuns.retry(uid, auth, ((Number) before.get("runId")).longValue(), true, allowUnknownRetry);
        } else {
            tasks.retry(realKind, String.valueOf(before.get("taskId")));
        }
        return get(uid, kind, id, auth);
    }

    private Map<String, Object> aiRunView(Map<String, Object> r) {
        long id = lnum(r.get("id"));
        Map<String, Object> v = base(id, str(r.get("kind")), str(r.get("uid")));
        v.put("family", "ai_run");
        v.put("taskId", String.valueOf(id));
        v.put("state", str(r.get("state")));
        v.put("progress", inum(r.get("progress")));
        v.put("currentStep", str(r.get("current_step")));
        v.put("resultRef", r.get("result_ref"));
        v.put("error", r.get("error_msg"));
        v.put("version", lnum(r.get("attempts")));
        String st = str(r.get("state"));
        v.put("canCancel", List.of("DRAFT", "PLANNING", "RUNNING", "WAITING_CONFIRM", "WAITING_INPUT").contains(st));
        v.put("canRetry", List.of("FAILED", "PARTIAL").contains(st));
        v.put("viewUrl", "/ai/chat?mode=draft&runId=" + id);
        return v;
    }

    private Map<String, Object> tutorView(Map<String, Object> r) {
        long id = lnum(r.get("id"));
        Map<String, Object> v = base(id, "tutor_run", str(r.get("uid")));
        v.put("family", "tutor_run");
        v.put("taskId", String.valueOf(id));
        v.put("state", str(r.get("state")));
        int total = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tutor_step WHERE run_id=?", Integer.class, id);
        int done = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tutor_step WHERE run_id=? AND state IN ('SUCCESS','SKIPPED')",
                Integer.class, id);
        v.put("progress", total > 0 ? done * 100 / total : ("SUCCESS".equals(r.get("state")) ? 100 : 0));
        v.put("currentStep", str(r.get("current_step")));
        v.put("resultRef", r.get("doc_version_id") != null ? "tutor_doc_version:" + r.get("doc_version_id") : null);
        v.put("docVersionId", r.get("doc_version_id") == null ? null : lnum(r.get("doc_version_id")));
        v.put("questionId", lnum(r.get("question_id")));
        v.put("error", str(r.get("error_msg")));
        String st = str(r.get("state"));
        v.put("canCancel", "RUNNING".equals(st) || "PENDING".equals(st));
        v.put("canRetry", "FAILED".equals(st));
        v.put("viewUrl", "/bank?questionId=" + lnum(r.get("question_id")) + "&tutor=1");
        return v;
    }

    private Map<String, Object> batchView(Map<String, Object> b) {
        long id = lnum(b.get("id"));
        Map<String, Object> v = base(id, "tutor_batch", str(b.get("uid")));
        v.put("family", "tutor_batch");
        v.put("taskId", String.valueOf(id));
        v.put("state", str(b.get("state")));
        int total = inum(b.get("total_count"));
        v.put("progress", total > 0 ? inum(b.get("done_count")) * 100 / total : 0);
        v.put("currentStep", "已完成 " + inum(b.get("done_count")) + "/" + total);
        v.put("resultRef", "tutor_batch:" + id);
        v.put("error", "FAILED".equals(str(b.get("state"))) ? "批量精讲存在失败题目，可重试" : "");
        String st = str(b.get("state"));
        v.put("canCancel", "RUNNING".equals(st));
        v.put("canRetry", "PARTIAL".equals(st) || "FAILED".equals(st));
        v.put("viewUrl", "/tutor");
        return v;
    }

    private Map<String, Object> dailyGenView(Map<String, Object> j) {
        Map<String, Object> v = base(0, "daily_gen_preview", str(j.get("uid")));
        v.put("family", "daily_gen_preview");
        v.put("runId", str(j.get("job_key")));
        v.put("taskId", str(j.get("job_key")));
        v.put("state", str(j.get("status")));
        v.put("progress", inum(j.get("percent")));
        v.put("currentStep", str(j.get("detail")));
        v.put("resultRef", "daily_gen_job:" + str(j.get("job_key")));
        v.put("error", str(j.get("error_message")));
        String st = str(j.get("status"));
        v.put("canCancel", "RUNNING".equals(st));
        v.put("canRetry", "FAILED".equals(st));
        v.put("viewUrl", "/daily?jobKey=" + str(j.get("job_key")));
        return v;
    }

    private static Map<String, Object> base(long runId, String kind, String uid) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", runId == 0 ? null : runId);
        m.put("kind", kind);
        m.put("uid", uid);
        m.put("state", "UNKNOWN");
        m.put("progress", 0);
        m.put("currentStep", "");
        m.put("resultRef", null);
        m.put("error", "");
        m.put("version", 1L);
        return m;
    }

    private Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> l = jdbc.queryForList(sql, args);
        return l.isEmpty() ? null : l.get(0);
    }

    private static long parseId(String s) {
        try { return Long.parseLong(String.valueOf(s).trim()); }
        catch (Exception e) { throw new BizException(400, "运行 id 必须为数字"); }
    }
    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static long lnum(Object o) { return o instanceof Number n ? n.longValue() : Long.parseLong(str(o)); }
    private static int inum(Object o) { return o instanceof Number n ? n.intValue() : Integer.parseInt(str(o).isEmpty() ? "0" : str(o)); }
}
