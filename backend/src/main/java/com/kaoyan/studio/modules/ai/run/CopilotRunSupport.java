package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.modules.kb.v2.HybridRetriever;
import com.kaoyan.studio.modules.kb.v2.KnowledgeStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全站学习 Copilot 只读场景的共用口径（只解释 / 检索依据 / 笔记草稿）：
 * 查询内容提取、知识库开关与权限判断、依据检索输出、OUTCOME_UNKNOWN 防盲放与幂等键递进。
 *
 * <p>多个场景必须复用同一套实现，避免同一上下文在不同模式下出现检索口径或重试语义分叉。</p>
 */
final class CopilotRunSupport {

    static final int DEFAULT_EVIDENCE_LIMIT = 5;
    static final String OUTCOME_UNKNOWN_MESSAGE =
            "上次模型调用结果未知（OUTCOME_UNKNOWN），为避免重复调用已暂停；"
                    + "确认未重复扣费后，可在上下文中设置 allowUnknownRetry=true 显式重试";

    private CopilotRunSupport() {
    }

    static String queryOf(AiRunScenario.RunContext ctx) {
        Map<String, Object> context = ctx.context();
        Object q = context == null ? null : context.get("question");
        if (q == null && context != null) q = context.get("query");
        if (q == null && context != null) q = context.get("title");
        return q == null ? "" : String.valueOf(q);
    }

    static boolean allowUnknownRetry(AiRunScenario.RunContext ctx) {
        Object v = ctx.context() == null ? null : ctx.context().get("allowUnknownRetry");
        return v != null && ("true".equalsIgnoreCase(String.valueOf(v)) || Boolean.TRUE.equals(v));
    }

    static boolean knowledgeEnabled(AiRunScenario.RunContext ctx) {
        Object v = ctx.context() == null ? null : ctx.context().get("knowledgeEnabled");
        return v == null || !"false".equalsIgnoreCase(String.valueOf(v));
    }

    static String scopeOf(AiRunScenario.RunContext ctx) {
        Object s = ctx.context() == null ? null : ctx.context().get("scope");
        return s == null ? "all" : String.valueOf(s);
    }

    /** 只认当前用户权限里的 kb:read 或超管，权限判断下推给检索器，不靠前端传参。 */
    static boolean canReadKnowledgeBase(AiRunScenario.RunContext ctx) {
        return ctx.auth() != null && (ctx.auth().contains("kb:read") || ctx.auth().contains("system:admin"));
    }

    /**
     * 统一依据检索输出：retrievalId、knowledgeStatus、degraded、citations、hasEvidence。
     * 无依据或降级必须显式标记，禁止上层伪称「已检索到依据」。
     */
    static Map<String, Object> retrieveEvidence(HybridRetriever retriever, AiRunScenario.RunContext ctx, int limit) {
        HybridRetriever.Result r = retriever.retrieve(new HybridRetriever.Request(
                ctx.uid(), queryOf(ctx), scopeOf(ctx), null, limit, knowledgeEnabled(ctx), canReadKnowledgeBase(ctx)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("retrievalId", r.retrievalId());
        out.put("knowledgeStatus", r.status().name());
        out.put("degraded", r.status() != KnowledgeStatus.READY);
        out.put("citations", r.hits().stream().map(HybridRetriever.Hit::toMap).toList());
        out.put("hasEvidence", r.status() == KnowledgeStatus.READY || r.status() == KnowledgeStatus.DEGRADED_LEXICAL);
        return out;
    }

    /** 上一步模型调用结果未知（OUTCOME_UNKNOWN）时不允许默认重放，需用户显式确认。 */
    static boolean outcomeUnknown(JdbcTemplate jdbc, AiRunScenario.RunContext ctx, String stepKey) {
        List<Map<String, Object>> priorCalls = jdbc.queryForList(
                "SELECT outcome FROM studio_ai_model_call_ledger WHERE uid=? AND run_id=? AND step_id=? ORDER BY id",
                ctx.uid(), String.valueOf(ctx.runId()), stepKey);
        return !priorCalls.isEmpty()
                && "OUTCOME_UNKNOWN".equals(String.valueOf(priorCalls.get(priorCalls.size() - 1).get("outcome")));
    }

    /** 网关按 idempotencyKey 去重：每次合法重试用已落台账次数递进生成新键，避免重放旧调用。 */
    static String nextIdempotencyKey(JdbcTemplate jdbc, AiRunScenario.RunContext ctx, String stepKey) {
        Integer calls = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_ai_model_call_ledger WHERE uid=? AND run_id=? AND step_id=?",
                Integer.class, ctx.uid(), String.valueOf(ctx.runId()), stepKey);
        int prior = calls == null ? 0 : calls;
        return "run-" + ctx.runId() + "-" + stepKey + "-" + (prior + 1);
    }
}
