package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.BizException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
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
                        + "finish_reason, outcome, error_category, latency_ms, vision_used, "
                        + "prompt_tokens, completion_tokens, total_tokens, cost_micros, cost_status, retry_count, "
                        + "retrieval_id, retrieval_degraded, retrieval_reason, citation_count, citation_refs, active_revision, "
                        + "created_at "
                        + "FROM studio_ai_model_call_ledger WHERE uid=? AND trace_id=? ORDER BY id", uid, traceId);
        List<Map<String, Object>> grades = jdbc.queryForList(
                "SELECT * FROM studio_ai_grade_trace WHERE uid=? AND trace_id=? ORDER BY id", uid, traceId);
        return map("scope", "TRACE", "traceId", traceId, "modelCalls", models, "gradeTraces", grades,
                "modelCallCount", models.size(), "gradeTraceCount", grades.size(),
                "usage", usageOf(models));
    }

    /** 台账用量汇总：token 合计、成本合计（仅统计 PRICED 的调用）、未计价与无用量调用数。 */
    public static Map<String, Object> usageOf(List<Map<String, Object>> calls) {
        long prompt = 0, completion = 0, total = 0, cost = 0;
        int priced = 0, unpriced = 0, noUsage = 0;
        for (Map<String, Object> c : calls == null ? List.<Map<String, Object>>of() : calls) {
            Object p = c.get("prompt_tokens");
            Object cp = c.get("completion_tokens");
            Object t = c.get("total_tokens");
            if (p instanceof Number pn) prompt += pn.longValue();
            if (cp instanceof Number cn) completion += cn.longValue();
            if (t instanceof Number tn) total += tn.longValue();
            Object cm = c.get("cost_micros");
            String status = c.get("cost_status") == null ? null : String.valueOf(c.get("cost_status"));
            if (cm instanceof Number mn) {
                cost += mn.longValue();
                if ("PRICED".equals(status)) priced++;
            } else if ("UNPRICED".equals(status)) {
                unpriced++;
            } else {
                noUsage++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("promptTokens", prompt);
        out.put("completionTokens", completion);
        out.put("totalTokens", total);
        out.put("costMicros", cost);
        out.put("costYuan", BigDecimal.valueOf(cost).movePointLeft(6).stripTrailingZeros().toPlainString());
        out.put("pricedCalls", priced);
        out.put("unpricedCalls", unpriced);
        out.put("noUsageCalls", noUsage);
        out.put("boundaryNote", "成本只统计已配置价格且提供商回报用量的调用；UNPRICED/NO_USAGE 的调用不参与合计，订单级账单以提供商后台为准");
        return out;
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
                "SELECT id, trace_id, step_id, model, purpose, outcome, latency_ms, "
                        + "prompt_tokens, completion_tokens, total_tokens, cost_micros, cost_status, retry_count, "
                        + "retrieval_id, retrieval_degraded, retrieval_reason, citation_count, citation_refs, active_revision, "
                        + "created_at FROM studio_ai_model_call_ledger "
                        + "WHERE uid=? AND (trace_id=? OR run_id=?) ORDER BY id", uid, traceId, String.valueOf(runId));
        List<Map<String, Object>> intents = jdbc.queryForList(
                "SELECT i.id, i.capability_key, i.risk, i.status, i.exec_status, i.confirmed_at, i.executed_at, i.idempotency_key "
                        + "FROM studio_ai_run_step s JOIN studio_ai_action_intent i ON i.id=s.intent_id WHERE s.run_id=? ORDER BY i.id", runId);
        return map("scope", "AI_RUN", "runId", runId, "kind", run.get("kind"), "state", run.get("state"),
                "traceId", traceId, "steps", steps, "modelCalls", models, "actionIntents", intents,
                "usage", usageOf(models));
    }

    /**
     * 把一次运行使用的知识检索事实补进该 run 的模型调用台账（方案 14.1：retrievalId、激活版本、引用 ID、降级状态）。
     * 引用与版本以 {@code studio_kb_retrieval_item} 为准（同一 retrievalId 的权威落库），不采信步骤输出的展示字段；
     * 只回填尚未回填过的行，重复调用不会覆盖已有事实。
     */
    public void enrichRetrieval(long runId, String retrievalId, Boolean degraded, String reason) {
        if (retrievalId == null || retrievalId.isBlank()) return;
        try {
            List<Map<String, Object>> items = jdbc.queryForList(
                    "SELECT no, doc_id, revision_id FROM studio_kb_retrieval_item WHERE retrieval_id=? ORDER BY no",
                    retrievalId);
            StringBuilder refs = new StringBuilder();
            long activeRevision = 0;
            for (Map<String, Object> it : items) {
                Object docId = it.get("doc_id");
                Object revId = it.get("revision_id");
                if (revId instanceof Number rn) activeRevision = Math.max(activeRevision, rn.longValue());
                String ref = docId + ":" + (revId == null ? "-" : revId);
                if (refs.indexOf(ref) >= 0) continue;
                if (refs.length() + ref.length() + 1 > 500) break;
                if (refs.length() > 0) refs.append(',');
                refs.append(ref);
            }
            jdbc.update("UPDATE studio_ai_model_call_ledger SET retrieval_id=?, retrieval_degraded=?, "
                            + "retrieval_reason=?, citation_count=?, citation_refs=?, active_revision=? "
                            + "WHERE run_id=? AND retrieval_id IS NULL",
                    retrievalId, degraded == null ? null : (degraded ? 1 : 0),
                    reason == null ? null : truncate(reason, 120),
                    items.size(), refs.length() == 0 ? null : refs.toString(),
                    activeRevision == 0 ? null : activeRevision,
                    String.valueOf(runId));
        } catch (Exception ignored) {
            // trace 补全失败不得影响运行业务本身
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }
}
