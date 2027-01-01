package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.BizException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 端到端统一追踪查询（方案 14.1、19.4，切片 4）：按 traceId / 判卷 sessionId /
 * 精讲 runId / 通用 AI runId 聚合模型调用台账、判卷追踪、步骤与能力确认记录。
 * 所有查询均限定 uid 本人，他人 run / session / trace 返回空集或 404，绝不跨账号泄露。
 */
@Service
public class AiTraceService {

    private final JdbcTemplate jdbc;

    public AiTraceService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> byTraceId(String uid, String traceId) {
        List<Map<String, Object>> models = jdbc.queryForList(
                "SELECT id, trace_id, run_id, step_id, purpose, model, prompt_key, prompt_version_id, "
                        + "finish_reason, outcome, error_category, latency_ms, vision_used, created_at "
                        + "FROM studio_ai_model_call_ledger WHERE uid=? AND trace_id=? ORDER BY id", uid, traceId);
        List<Map<String, Object>> grades = jdbc.queryForList(
                "SELECT * FROM studio_ai_grade_trace WHERE uid=? AND trace_id=? ORDER BY id", uid, traceId);
        return map("scope", "TRACE", "traceId", traceId, "modelCalls", models, "gradeTraces", grades,
                "modelCallCount", models.size(), "gradeTraceCount", grades.size());
    }

    public Map<String, Object> bySession(String uid, long sessionId) {
        List<Map<String, Object>> grades = jdbc.queryForList(
                "SELECT * FROM studio_ai_grade_trace WHERE uid=? AND session_id=? ORDER BY id", uid, sessionId);
        int scored = 0, errors = 0, modelScoreDivergedFromProgram = 0;
        for (Map<String, Object> g : grades) {
            if ("SCORED".equals(g.get("outcome"))) scored++;
            if ("ERROR".equals(g.get("outcome"))) errors++;
            Object raw = g.get("ai_raw_score");
            Object fin = g.get("final_score");
            String k = String.valueOf(g.get("grading_kind"));
            if (raw instanceof Number rn && fin instanceof Number fn
                    && (k.startsWith("CHOICE") || k.startsWith("FILL"))
                    && Math.abs(rn.doubleValue() - fn.doubleValue()) > 0.001) {
                modelScoreDivergedFromProgram++;
            }
        }
        Map<String, Object> out = map("scope", "SESSION", "sessionId", sessionId, "gradeTraces", grades,
                "traceCount", grades.size(), "scoredCount", scored, "errorCount", errors,
                "objectiveModelRawScoreDivergedCount", modelScoreDivergedFromProgram,
                "boundaryNote", "objectiveModelRawScoreDivergedCount 表示模型自报分与程序判分不一致的次数：程序分从未采用模型自报分");
        return out;
    }

    public Map<String, Object> byTutorRun(String uid, long runId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_tutor_run WHERE id=?", runId);
        if (rows.isEmpty() || !uid.equals(String.valueOf(rows.get(0).get("uid")))) {
            throw new BizException(404, "精讲运行不存在");
        }
        Map<String, Object> run = rows.get(0);
        List<Map<String, Object>> steps = jdbc.queryForList(
                "SELECT id, step_key, title, state, model, error_msg, started_at, finished_at FROM studio_tutor_step "
                        + "WHERE run_id=? ORDER BY step_order, id", runId);
        List<Map<String, Object>> models = jdbc.queryForList(
                "SELECT id, trace_id, step_id, model, finish_reason, outcome, error_category, latency_ms, vision_used, created_at "
                        + "FROM studio_ai_model_call_ledger WHERE uid=? AND purpose='TUTOR' AND run_id=? ORDER BY id",
                uid, String.valueOf(runId));
        long failedCalls = models.stream().filter(m -> !"OK".equals(m.get("outcome"))).count();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("runId", runId);
        summary.put("questionId", run.get("question_id"));
        summary.put("state", run.get("state"));
        summary.put("model", run.get("model"));
        summary.put("docVersionId", run.get("doc_version_id"));
        summary.put("currentStep", run.get("current_step"));
        summary.put("errorMsg", run.get("error_msg"));
        summary.put("stepCount", steps.size());
        return map("scope", "TUTOR_RUN", "tutorRun", summary, "steps", steps, "modelCalls", models,
                "modelCallCount", models.size(), "failedModelCallCount", failedCalls);
    }

    public Map<String, Object> byAiRun(String uid, long runId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_run WHERE id=? AND uid=?", runId, uid);
        if (rows.isEmpty()) throw new BizException(404, "AI 运行不存在");
        Map<String, Object> run = rows.get(0);
        String traceId = run.get("trace_id") == null ? "" : String.valueOf(run.get("trace_id"));
        List<Map<String, Object>> steps = jdbc.queryForList(
                "SELECT id, step_key, capability_key, state, intent_id, error_msg FROM studio_ai_run_step WHERE run_id=? ORDER BY ord",
                runId);
        List<Map<String, Object>> models = jdbc.queryForList(
                "SELECT id, trace_id, step_id, model, purpose, outcome, latency_ms, created_at FROM studio_ai_model_call_ledger "
                        + "WHERE uid=? AND (trace_id=? OR run_id=?) ORDER BY id", uid, traceId, String.valueOf(runId));
        List<Map<String, Object>> intents = jdbc.queryForList(
                "SELECT i.id, i.capability_key, i.risk, i.status, i.exec_status, i.confirmed_at, i.executed_at, i.idempotency_key "
                        + "FROM studio_ai_run_step s JOIN studio_ai_action_intent i ON i.id=s.intent_id WHERE s.run_id=? ORDER BY i.id", runId);
        return map("scope", "AI_RUN", "runId", runId, "kind", run.get("kind"), "state", run.get("state"),
                "traceId", traceId, "steps", steps, "modelCalls", models, "actionIntents", intents);
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }
}
