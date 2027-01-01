package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.AiService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 统一模型网关（方案 5.1）：所有模型调用的唯一入口。
 *
 * <p>现有 AiEngine 作为 Provider Adapter 保留（严格视觉与兼容处理不重写），
 * 由网关统一持有 ModelCallRequest、返回结果并写调用台账。API Key 只在
 * {@link AiService#activeProviderForUid(String)} 使用时解密，绝不进入 prompt、
 * 异常正文、trace、审计参数或前端日志。</p>
 *
 * <p>请求结果未知（连接中断/超时）记为 OUTCOME_UNKNOWN，由运行恢复器决定查询或重试，
 * 网关不无限重放；已发生业务写操作后的补偿不属于网关职责。</p>
 */
@Service
public class AiModelGateway {

    public record ModelCallRequest(
            String traceId, String runId, String stepId, String uid, String purpose,
            Long providerRef, List<String> requiredCapabilities, String privacyClass,
            String promptKey, Long promptVersionId, String contextSnapshotId,
            Integer maxTokens, Integer timeoutMs, Integer retryBudget, String reasoningEffort,
            String fallbackPolicy, String idempotencyKey,
            String systemPrompt, String userPrompt, List<String> imageUrls) {}

    public record ModelCallResult(
            String content, String finishReason, String model, String provider,
            long latencyMs, boolean visionUsed, String errorCategory, String outcome, String traceId) {
        public boolean ok() { return "OK".equals(outcome); }
    }

    private static final Set<String> PURPOSES = Set.of("CHAT", "TUTOR", "GRADE", "DAILY", "EMBEDDING", "RERANK", "COPILOT");

    private final AiService aiService;
    private final AiEngine engine;
    private final JdbcTemplate jdbc;

    public AiModelGateway(AiService aiService, AiEngine engine, JdbcTemplate jdbc) {
        this.aiService = aiService;
        this.engine = engine;
        this.jdbc = jdbc;
    }

    public ModelCallResult call(ModelCallRequest req) {
        if (req == null) throw new BizException(400, "缺少模型调用请求");
        String purpose = req.purpose() == null ? "" : req.purpose().toUpperCase(Locale.ROOT);
        if (!PURPOSES.contains(purpose)) throw new BizException(400, "未注册的模型调用用途：" + purpose);
        String privacy = req.privacyClass() == null ? "PRIVATE" : req.privacyClass().toUpperCase(Locale.ROOT);
        if ("SECRET".equals(privacy)) throw new BizException(403, "SECRET 级数据不得进入模型上下文");
        String traceId = req.traceId() == null || req.traceId().isBlank() ? UUID.randomUUID().toString() : req.traceId();
        // 幂等键已使用 → 不无限重放，交由运行恢复器按台账状态决定
        if (req.idempotencyKey() != null && !req.idempotencyKey().isBlank()
                && alreadyCalled(req.uid(), req.idempotencyKey())) {
            throw new BizException(409, "该幂等键的模型调用已发起，请查询运行状态后再决定重试");
        }

        String sys = AuditRedactor.redactText(req.systemPrompt());
        String user = AuditRedactor.redactText(req.userPrompt());
        List<String> images = req.imageUrls() == null ? List.of() : req.imageUrls();
        List<String> caps = req.requiredCapabilities() == null ? List.of("TEXT") : req.requiredCapabilities();
        boolean jsonMode = caps.stream().anyMatch(c -> "JSON".equalsIgnoreCase(c));
        boolean vision = caps.stream().anyMatch(c -> "VISION".equalsIgnoreCase(c)) || !images.isEmpty();

        AiEngine.ProviderConfig cfg = aiService.activeProviderForUid(req.uid());
        if (cfg == null) throw new BizException(400, AiEngine.NO_PRIVATE_KEY_MSG);

        long start = System.currentTimeMillis();
        try {
            AiEngine.RichChatResult rr = engine.callRich(cfg, sys, user, images, jsonMode);
            long cost = System.currentTimeMillis() - start;
            ModelCallResult out = new ModelCallResult(rr.content(), rr.finishReason(), rr.model(), cfg.name(),
                    cost, rr.visionUsed() || vision, null, "OK", traceId);
            ledger(req, traceId, cfg, out);
            return out;
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - start;
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            String category = categorize(msg);
            String outcome = "OUTCOME_UNKNOWN".equals(category) ? "OUTCOME_UNKNOWN" : "FAILED";
            ModelCallResult out = new ModelCallResult(null, null, cfg.model(), cfg.name(), cost, vision,
                    category, outcome, traceId);
            ledger(req, traceId, cfg, out);
            // 只回脱敏后的类别，不把异常正文（可能含密钥）带给调用方
            throw new BizException(502, "模型调用失败（" + category + "），traceId=" + traceId);
        }
    }

    private String categorize(String msg) {
        String m = msg == null ? "" : msg.toLowerCase(Locale.ROOT);
        if (m.contains("timed out") || m.contains("timeout") || m.contains("超时")
                || m.contains("connection reset") || m.contains("connectexception") || m.contains("broken pipe")) {
            return "OUTCOME_UNKNOWN";
        }
        if (m.contains("429") || m.contains("rate") || m.contains("限流")) return "RATE_LIMIT";
        if (m.contains("500") || m.contains("502") || m.contains("503") || m.contains("504")) return "SERVER";
        if (m.contains("400") || m.contains("401") || m.contains("403") || m.contains("参数")) return "CLIENT";
        return "UNKNOWN";
    }

    private boolean alreadyCalled(String uid, String idem) {
        try {
            return !jdbc.queryForList("SELECT id FROM studio_ai_model_call_ledger WHERE uid=? AND idempotency_key=?",
                    uid, idem).isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /** 台账只记录脱敏元数据，不写 prompt 正文、API Key 与异常正文。 */
    private void ledger(ModelCallRequest req, String traceId, AiEngine.ProviderConfig cfg, ModelCallResult out) {
        try {
            jdbc.update("INSERT INTO studio_ai_model_call_ledger(trace_id, run_id, step_id, uid, purpose, "
                            + "provider_ref, model, required_capabilities, privacy_class, prompt_key, prompt_version_id, "
                            + "context_snapshot_id, idempotency_key, finish_reason, error_category, outcome, latency_ms, vision_used) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    traceId, req.runId(), req.stepId(), req.uid(), req.purpose(), cfg.id(), cfg.model(),
                    req.requiredCapabilities() == null ? null : String.join(",", req.requiredCapabilities()),
                    req.privacyClass() == null ? "PRIVATE" : req.privacyClass(),
                    req.promptKey(), req.promptVersionId(), req.contextSnapshotId(), req.idempotencyKey(),
                    out.finishReason(), out.errorCategory(), out.outcome(), (int) out.latencyMs(),
                    out.visionUsed() ? 1 : 0);
        } catch (Exception ignored) {
            // 台账失败不得成为模型可用性的瓶颈
        }
    }
}
