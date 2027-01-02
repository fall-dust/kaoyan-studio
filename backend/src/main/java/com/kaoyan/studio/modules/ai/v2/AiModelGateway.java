package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.AiServiceProviderHolder;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 统一模型网关（方案 5.1）：所有模型调用的唯一入口。
 *
 * <p>现有 AiEngine 作为 Provider Adapter 保留（严格视觉与兼容处理不重写），
 * 由网关统一持有 ModelCallRequest、返回结果并写调用台账。API Key 只在
 * {@link AiServiceProviderHolder#activeProviderForUid(String)} 使用时解密，绝不进入 prompt、
 * 异常正文、trace、审计参数或前端日志。</p>
 *
 * <p>每次调用都经 {@link ContextAssembler} 生成统一上下文信封（方案 6.1）：
 * 提示词过密钥脱敏且不截断、按隐私级别拒绝 SECRET、把信封快照哈希写入台账
 * {@code context_snapshot_id}。切片 6 起 Chat / AI 精讲 / 每日一句 / 智能判卷 /
 * 提示词沙盒 / 提供商连通性测试也全部改由本网关调用，业务类不再直接持有 AiEngine。</p>
 *
 * <p>重试边界（方案 5.3）：只有明确的限流（429）与服务端 5xx 才在 retryBudget 内有限重试；
 * 4xx 参数错误不重试；连接中断/超时归为 OUTCOME_UNKNOWN 记入台账后不盲目重放。
 * 切片 10 起网关自身强制执行单次调用墙钟硬超时（非流式默认 300 s、流式默认 600 s，可由配置覆盖）：
 * 超时立即中断底层调用线程、归还并发舱许可、按 OUTCOME_UNKNOWN 记台账并返回明确 504/502，
 * 不依赖底层 HTTP 客户端超时，也不对已超时调用做任何重试。</p>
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
            long latencyMs, boolean visionUsed, String errorCategory, String outcome, String traceId,
            String reasoning) {
        /** 兼容既有 9 参构造（reasoning 缺省为空）。 */
        public ModelCallResult(String content, String finishReason, String model, String provider,
                               long latencyMs, boolean visionUsed, String errorCategory, String outcome, String traceId) {
            this(content, finishReason, model, provider, latencyMs, visionUsed, errorCategory, outcome, traceId, null);
        }
        public boolean ok() { return "OK".equals(outcome); }
    }

    public static final Set<String> PURPOSES = Set.of(
            "CHAT", "TUTOR", "GRADE", "DAILY", "EMBEDDING", "RERANK", "COPILOT", "SANDBOX", "PROVIDER_TEST");

    private static final int MAX_RETRY_BUDGET = 2;

    private final AiServiceProviderHolder providerHolder;
    private final AiEngine engine;
    private final JdbcTemplate jdbc;
    private final ContextAssembler assembler;

    /** Provider 级熔断与并发舱配置（方案 5.3，按 provider + model 独立计数）。 */
    @Value("${kaoyan.ai.gateway.max-concurrency:8}")
    private int gatewayMaxConcurrency = 8;
    @Value("${kaoyan.ai.gateway.acquire-timeout-ms:3000}")
    private long gatewayAcquireTimeoutMs = 3000;
    @Value("${kaoyan.ai.gateway.circuit-failure-threshold:5}")
    private int gatewayCircuitFailureThreshold = 5;
    @Value("${kaoyan.ai.gateway.circuit-open-ms:30000}")
    private long gatewayCircuitOpenMs = 30000;
    /** 单次模型调用墙钟硬超时上限（非流式 / 流式），见方案 5.3。request.timeoutMs 只能更短，不能突破上限。 */
    @Value("${kaoyan.ai.gateway.call-timeout-ms:300000}")
    private long gatewayCallTimeoutMs = 300000;
    @Value("${kaoyan.ai.gateway.stream-timeout-ms:600000}")
    private long gatewayStreamTimeoutMs = 600000;
    private volatile ProviderCallGuard guard;
    private volatile ExecutorService callExecutor;
    /** 成本换算（切片 15）：setter 注入保持既有构造器签名不变，单测可缺省（缺省时成本记 UNPRICED）。 */
    private AiCostService costService;
    /** 请求级模型灰度（切片 21）：setter 可选注入，单测缺省时走用户当前激活模型。 */
    private AiRolloutService rolloutService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCostService(AiCostService costService) {
        this.costService = costService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRolloutService(AiRolloutService rolloutService) {
        this.rolloutService = rolloutService;
    }

    public AiModelGateway(AiServiceProviderHolder providerHolder, AiEngine engine, JdbcTemplate jdbc,
                          ContextAssembler assembler) {
        this.providerHolder = providerHolder;
        this.engine = engine;
        this.jdbc = jdbc;
        this.assembler = assembler;
    }

    @PostConstruct
    void initGuard() {
        guard = new ProviderCallGuard(gatewayMaxConcurrency, gatewayAcquireTimeoutMs,
                gatewayCircuitFailureThreshold, gatewayCircuitOpenMs);
    }

    /** 契约测试用：重建指定配置的熔断/并发舱（生产由 @Value + @PostConstruct 注入）。 */
    void configureGuardForTest(int maxConcurrency, long acquireTimeoutMs, int failureThreshold, long openMs) {
        this.gatewayMaxConcurrency = maxConcurrency;
        this.gatewayAcquireTimeoutMs = acquireTimeoutMs;
        this.gatewayCircuitFailureThreshold = failureThreshold;
        this.gatewayCircuitOpenMs = openMs;
        this.guard = null;
    }

    /** 契约测试用：缩短单次调用/流式调用的硬超时上限。 */
    void configureTimeoutsForTest(long callTimeoutMs, long streamTimeoutMs) {
        this.gatewayCallTimeoutMs = callTimeoutMs;
        this.gatewayStreamTimeoutMs = streamTimeoutMs;
    }

    private ExecutorService callExecutor() {
        ExecutorService ex = callExecutor;
        if (ex != null) return ex;
        synchronized (this) {
            if (callExecutor == null) {
                callExecutor = Executors.newCachedThreadPool(r -> {
                    Thread t = new Thread(r, "ai-gateway-call");
                    t.setDaemon(true);
                    return t;
                });
            }
            return callExecutor;
        }
    }

    /**
     * 网关层墙钟硬超时：把阻塞调用放进工作线程并限时等待。
     * 超时立即 cancel(true) 尝试中断底层调用，抛出包含「超时」的 BizException(504)，
     * 由调用方按 OUTCOME_UNKNOWN 记账、释放并发舱许可且不重试。
     */
    private <T> T callWithTimeout(long timeoutMs, Callable<T> task, String timeoutMessage) {
        Future<T> future = callExecutor().submit(task);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            throw new BizException(504, timeoutMessage);
        } catch (InterruptedException ie) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new BizException(503, "模型调用被中断（未确认上游是否已处理）");
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error er) throw er;
            throw new BizException(502, cause == null || cause.getMessage() == null
                    ? "模型调用失败" : AuditRedactor.redactSecrets(cause.getMessage()));
        }
    }

    private long effectiveCallTimeoutMs(ModelCallRequest req) {
        long ceiling = gatewayCallTimeoutMs > 0 ? gatewayCallTimeoutMs : 300000L;
        Integer requested = req.timeoutMs();
        if (requested != null && requested > 0) return Math.min(requested, ceiling);
        return ceiling;
    }

    private long streamTimeoutMs() {
        return gatewayStreamTimeoutMs > 0 ? gatewayStreamTimeoutMs : 600000L;
    }

    private AiEngine.RichChatResult invokeEngine(Prepared p, Kind kind, AiEngine.RichCallOptions options,
                                                 Integer maxTokens, ModelCallRequest req) {
        List<String> imgs = images(req);
        if (kind == Kind.TEXT) {
            String reply = engine.callTextWithConfig(p.cfg, p.safeSys, p.safeUser, maxTokens == null ? 1024 : maxTokens);
            return new AiEngine.RichChatResult(reply, null, "stop", false, p.cfg.model());
        }
        if (kind == Kind.GRADING) {
            return engine.callGradingJson(p.cfg, p.safeSys, p.safeUser, imgs, options);
        }
        if (kind == Kind.RICH_DEFAULT) {
            return engine.callRich(p.cfg, p.safeSys, p.safeUser, imgs, p.json);
        }
        return engine.callRich(p.cfg, p.safeSys, p.safeUser, imgs, p.json, options);
    }

    private ProviderCallGuard guard() {
        ProviderCallGuard g = guard;
        if (g != null) return g;
        synchronized (this) {
            if (guard == null) {
                guard = new ProviderCallGuard(gatewayMaxConcurrency, gatewayAcquireTimeoutMs,
                        gatewayCircuitFailureThreshold, gatewayCircuitOpenMs);
            }
            return guard;
        }
    }

    /** provider + model 维度：同一提供商的不同模型互不挤占并发舱与熔断计数。 */
    private static String guardKey(AiEngine.ProviderConfig cfg) {
        String provider = cfg.id() != null ? String.valueOf(cfg.id()) : "draft:" + cfg.name();
        return provider + ":" + cfg.model();
    }

    private static boolean trippable(String category) {
        return "RATE_LIMIT".equals(category) || "SERVER".equals(category) || "OUTCOME_UNKNOWN".equals(category);
    }

    /** 快速拒绝（熔断开启/并发舱满）时的统一收口：记脱敏台账并给出用户可读错误。 */
    private BizException rejectCall(ModelCallRequest req, Prepared p, ProviderCallGuard.Rejected rej, boolean wrapError) {
        ModelCallResult out = new ModelCallResult(null, null, p.cfg.model(), p.cfg.name(), 0, p.vision,
                rej.category, "FAILED", p.traceId, null);
        ledger(req, p.traceId, p.snapshotId, p.cfg, out);
        if (wrapError) {
            return new BizException(503, "模型调用失败（" + rej.category + "），traceId=" + p.traceId);
        }
        if (ProviderCallGuard.CIRCUIT_OPEN.equals(rej.category)) {
            return new BizException(503, "模型服务暂时不可用（连续失败已熔断），请稍后重试");
        }
        return new BizException(503, "模型服务繁忙（当前提供商并发调用已满），请稍后重试");
    }

    /** 为非 V2 场景（Chat / 精讲 / 每日一句 / 判卷 / 沙盒 / 连通性测试）构造最小调用请求。 */
    public static ModelCallRequest legacyRequest(String uid, String purpose, AiEngine.ProviderConfig cfg,
                                                 String systemPrompt, String userPrompt, List<String> images) {
        return legacyRequest(uid, purpose, cfg, systemPrompt, userPrompt, images, false);
    }

    public static ModelCallRequest legacyRequest(String uid, String purpose, AiEngine.ProviderConfig cfg,
                                                 String systemPrompt, String userPrompt, List<String> images,
                                                 boolean json) {
        boolean vision = images != null && !images.isEmpty();
        List<String> caps = new ArrayList<>();
        caps.add("TEXT");
        if (json) caps.add("JSON");
        if (vision) caps.add("VISION");
        return new ModelCallRequest(null, null, null, uid, purpose,
                cfg == null ? null : cfg.id(), List.copyOf(caps), "PRIVATE",
                null, null, null, null, null, 0, null, null, null,
                systemPrompt, userPrompt, images == null ? List.of() : images);
    }

    // ==================== 兼容入口（V2 场景原有语义） ====================

    public ModelCallResult call(ModelCallRequest req) {
        return doCall(req, null, Kind.RICH_DEFAULT, null, null, true);
    }

    // ==================== 统一收口后的新入口 ====================

    /** 富文本非流式调用（带 RichCallOptions；显式传入已解析的提供商配置，供后台任务使用）。 */
    public ModelCallResult callRich(ModelCallRequest req, AiEngine.RichCallOptions options,
                                    AiEngine.ProviderConfig explicitCfg) {
        return doCall(req, explicitCfg, Kind.RICH_OPTIONS, options, null, false);
    }

    /** 判卷专用：严格 JSON mode、严禁丢图降级（AiEngine.callGradingJson 的网关入口）。 */
    public ModelCallResult callGrading(ModelCallRequest req, AiEngine.RichCallOptions options,
                                       AiEngine.ProviderConfig explicitCfg) {
        return doCall(req, explicitCfg, Kind.GRADING, options, null, false);
    }

    /** 短文本调用（提供商连通性测试、能力决策）：AiEngine.callTextWithConfig 的网关入口。 */
    public ModelCallResult callText(ModelCallRequest req, int maxTokens, AiEngine.ProviderConfig explicitCfg) {
        return doCall(req, explicitCfg, Kind.TEXT, null, maxTokens, false);
    }

    /** 流式富文本调用（AI 精讲 DAG 的逐步生成）：保留原异常语义，台账由网关统一落。 */
    public AiEngine.RichChatResult callStream(ModelCallRequest req, BiConsumer<String, String> onProgress,
                                              BooleanSupplier cancelled, AiEngine.ProviderConfig explicitCfg) {
        Prepared p = prepare(req, explicitCfg);
        String key = guardKey(p.cfg);
        ProviderCallGuard.Lease lease;
        try {
            lease = guard().acquire(key);
        } catch (ProviderCallGuard.Rejected rej) {
            throw rejectCall(req, p, rej, false);
        }
        long start = System.currentTimeMillis();
        try {
            long timeoutMs = streamTimeoutMs();
            AiEngine.RichChatResult rr = callWithTimeout(timeoutMs,
                    () -> engine.callRichStream(p.cfg, p.safeSys, p.safeUser, images(req), p.json, onProgress, cancelled),
                    "模型流式调用超时（单次调用硬超时 " + timeoutMs + "ms），结果未知（OUTCOME_UNKNOWN）");
            guard().onHealthy(lease);
            ModelCallResult out = new ModelCallResult(rr.content(), rr.finishReason(), modelOf(rr, p.cfg), p.cfg.name(),
                    System.currentTimeMillis() - start, rr.visionUsed() || p.vision, null, "OK", p.traceId, rr.reasoning());
            ledger(req, p.traceId, p.snapshotId, p.cfg, out);
            return rr;
        } catch (Exception e) {
            settleFailure(lease, categorize(e.getMessage()));
            recordFailure(req, p, e, System.currentTimeMillis() - start);
            throw rethrow(e);
        } catch (Throwable t) {
            guard().onHealthy(lease);
            throw t;
        }
    }

    /** 对话 SSE 逐 token 流（AI 工作台普通问答）：保留原异常语义，台账由网关统一落。 */
    public void streamChat(ModelCallRequest req, int maxTokens, Consumer<String> onToken,
                           BooleanSupplier cancelled, AiEngine.ProviderConfig explicitCfg) {
        Prepared p = prepare(req, explicitCfg);
        String key = guardKey(p.cfg);
        ProviderCallGuard.Lease lease;
        try {
            lease = guard().acquire(key);
        } catch (ProviderCallGuard.Rejected rej) {
            throw rejectCall(req, p, rej, false);
        }
        long start = System.currentTimeMillis();
        try {
            long timeoutMs = streamTimeoutMs();
            callWithTimeout(timeoutMs,
                    () -> { engine.streamChat(p.cfg, p.safeSys, p.safeUser, maxTokens, onToken, cancelled); return null; },
                    "模型流式调用超时（单次调用硬超时 " + timeoutMs + "ms），结果未知（OUTCOME_UNKNOWN）");
            guard().onHealthy(lease);
            ModelCallResult out = new ModelCallResult(null, null, p.cfg.model(), p.cfg.name(),
                    System.currentTimeMillis() - start, p.vision, null, "OK", p.traceId, null);
            ledger(req, p.traceId, p.snapshotId, p.cfg, out);
        } catch (Exception e) {
            settleFailure(lease, categorize(e.getMessage()));
            recordFailure(req, p, e, System.currentTimeMillis() - start);
            throw rethrow(e);
        } catch (Throwable t) {
            guard().onHealthy(lease);
            throw t;
        }
    }

    // ==================== 内部统一实现 ====================

    private enum Kind { RICH_DEFAULT, RICH_OPTIONS, GRADING, TEXT }

    private record Prepared(ModelCallRequest req, String traceId, String snapshotId, AiEngine.ProviderConfig cfg,
                            String safeSys, String safeUser, boolean vision, boolean json) {}

    private ModelCallResult doCall(ModelCallRequest req, AiEngine.ProviderConfig explicitCfg, Kind kind,
                                   AiEngine.RichCallOptions options, Integer maxTokens, boolean wrapError) {
        Prepared p = prepare(req, explicitCfg);
        String key = guardKey(p.cfg);
        int budget = req.retryBudget() == null ? 0 : Math.max(0, Math.min(req.retryBudget(), MAX_RETRY_BUDGET));
        int attempt = 0;
        while (true) {
            long start = System.currentTimeMillis();
            ProviderCallGuard.Lease lease;
            try {
                lease = guard().acquire(key);
            } catch (ProviderCallGuard.Rejected rej) {
                throw rejectCall(req, p, rej, wrapError);
            }
            try {
                long attemptTimeoutMs = effectiveCallTimeoutMs(req);
                AiEngine.RichChatResult rr = callWithTimeout(attemptTimeoutMs,
                        () -> invokeEngine(p, kind, options, maxTokens, req),
                        "模型调用超时（单次调用硬超时 " + attemptTimeoutMs + "ms），结果未知（OUTCOME_UNKNOWN）");
                guard().onHealthy(lease);
                long cost = System.currentTimeMillis() - start;
                ModelCallResult out = new ModelCallResult(rr.content(), rr.finishReason(), modelOf(rr, p.cfg), p.cfg.name(),
                        cost, rr.visionUsed() || p.vision, null, "OK", p.traceId, rr.reasoning());
                ledger(req, p.traceId, p.snapshotId, p.cfg, out, rr.usage(), attempt);
                return out;
            } catch (Exception e) {
                long cost = System.currentTimeMillis() - start;
                String category = categorize(e.getMessage());
                settleFailure(lease, category);
                String outcome = "OUTCOME_UNKNOWN".equals(category) ? "OUTCOME_UNKNOWN" : "FAILED";
                ModelCallResult out = new ModelCallResult(null, null, p.cfg.model(), p.cfg.name(), cost,
                        p.vision, category, outcome, p.traceId, null);
                ledger(req, p.traceId, p.snapshotId, p.cfg, out, null, attempt);
                // 只有明确限流 / 5xx 且预算内才有限重试；OUTCOME_UNKNOWN 与 4xx 一律不重放
                if (attempt < budget && retryable(category)) {
                    attempt++;
                    continue;
                }
                if (wrapError) {
                    // 只回脱敏后的类别，不把异常正文（可能含密钥）带给调用方
                    throw new BizException(502, "模型调用失败（" + category + "），traceId=" + p.traceId);
                }
                throw rethrow(e);
            } catch (Throwable t) {
                // Error 等非 Exception 抛出也必须释放并发舱许可，避免槽位泄漏
                guard().onHealthy(lease);
                throw t;
            }
        }
    }

    private void settleFailure(ProviderCallGuard.Lease lease, String category) {
        if (trippable(category)) guard().onFailure(lease);
        else guard().onHealthy(lease);
    }

    private Prepared prepare(ModelCallRequest req, AiEngine.ProviderConfig explicitCfg) {
        if (req == null) throw new BizException(400, "缺少模型调用请求");
        String purpose = req.purpose() == null ? "" : req.purpose().toUpperCase(Locale.ROOT);
        if (!PURPOSES.contains(purpose)) throw new BizException(400, "未注册的模型调用用途：" + purpose);
        String privacy = req.privacyClass() == null ? "PRIVATE" : req.privacyClass().toUpperCase(Locale.ROOT);
        if ("SECRET".equals(privacy)) throw new BizException(403, "SECRET 级数据不得进入模型上下文");
        // 方案 5.3：不跨提供商自动故障转移私有内容；当前网关只接受 NONE（熔断/并发满时快速拒绝，由调用方决定是否同提供商重试）
        String fallback = req.fallbackPolicy() == null ? "NONE" : req.fallbackPolicy().trim().toUpperCase(Locale.ROOT);
        if (!fallback.isEmpty() && !"NONE".equals(fallback)) {
            throw new BizException(400, "模型网关不支持跨提供商自动故障转移，fallbackPolicy 仅支持 NONE");
        }
        String traceId = req.traceId() == null || req.traceId().isBlank() ? UUID.randomUUID().toString() : req.traceId();
        // 幂等键已使用 → 不无限重放，交由运行恢复器按台账状态决定
        if (req.idempotencyKey() != null && !req.idempotencyKey().isBlank()
                && alreadyCalled(req.uid(), req.idempotencyKey())) {
            throw new BizException(409, "该幂等键的模型调用已发起，请查询运行状态后再决定重试");
        }
        AiEngine.ProviderConfig cfg = explicitCfg != null ? explicitCfg : providerHolder.activeProviderForUid(req.uid());
        if (explicitCfg == null && rolloutService != null && cfg != null) {
            try {
                AiRolloutService.Decision d = rolloutService.choose(AiRolloutService.DIM_MODEL, req.uid());
                if (d.canaryHit()) {
                    AiEngine.ProviderConfig picked = resolveModelCanary(cfg, d.config(), req.uid());
                    if (picked != null) cfg = picked;
                }
            } catch (Exception ignored) {
                // 灰度配置异常绝不阻断主调用，回落用户当前激活模型
            }
        }
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) {
            throw new BizException(400, AiEngine.NO_PRIVATE_KEY_MSG);
        }
        // 统一上下文信封：脱敏（不截断）→ 优先级分层 → 校验隐私级别 → 计算快照哈希
        String sys = AuditRedactor.redactSecrets(req.systemPrompt());
        String user = AuditRedactor.redactSecrets(req.userPrompt());
        List<String> caps = req.requiredCapabilities() == null ? List.of("TEXT") : req.requiredCapabilities();
        ContextEnvelope env = assembler.assemble(new ContextAssembler.Request(
                req.uid(), purpose, null, List.of(), Map.of(), Map.of(),
                req.promptKey(), req.promptVersionId(), null, null, List.of(), null, List.of(),
                caps, req.maxTokens() == null ? 0 : req.maxTokens(), privacy,
                sys, null, null, user, null, null, traceId));
        String snapshotId = req.contextSnapshotId() != null && !req.contextSnapshotId().isBlank()
                ? req.contextSnapshotId() : env.snapshotId();
        boolean vision = caps.stream().anyMatch(c -> "VISION".equalsIgnoreCase(c)) || (req.imageUrls() != null && !req.imageUrls().isEmpty());
        boolean json = caps.stream().anyMatch(c -> "JSON".equalsIgnoreCase(c));
        return new Prepared(req, traceId, snapshotId, cfg, env.layers().get(0), env.layers().get(3), vision, json);
    }

    /**
     * 解析模型灰度版本 config：{@code providerName}（可选）+ {@code model}（可选）。
     * API Key 始终取该用户自己的私有 provider（按 providerName 查用户配置，找不到则回落当前激活提供商），
     * 绝不跨用户复用密钥；只覆盖同一提供商下的模型名或切换到用户自己配置过的其它提供商。
     */
    private AiEngine.ProviderConfig resolveModelCanary(AiEngine.ProviderConfig active, Map<String, Object> config, String uid) {
        if (config == null || config.isEmpty()) return null;
        String providerName = config.get("providerName") == null ? null : String.valueOf(config.get("providerName")).trim();
        String model = config.get("model") == null ? null : String.valueOf(config.get("model")).trim();
        if (providerName != null && !providerName.isEmpty()) {
            AiEngine.ProviderConfig other = providerHolder.providerForUidByName(uid, providerName);
            if (other == null) return null;
            String m = model == null || model.isEmpty() ? other.model() : model;
            return new AiEngine.ProviderConfig(other.id(), other.name(), other.baseUrl(), other.apiKey(), m);
        }
        if (model != null && !model.isEmpty()) {
            return new AiEngine.ProviderConfig(active.id(), active.name(), active.baseUrl(), active.apiKey(), model);
        }
        return null;
    }

    private static List<String> images(ModelCallRequest req) {
        return req.imageUrls() == null ? List.of() : req.imageUrls();
    }

    private static String modelOf(AiEngine.RichChatResult rr, AiEngine.ProviderConfig cfg) {
        return rr != null && rr.model() != null && !rr.model().isBlank() ? rr.model() : cfg.model();
    }

    private void recordFailure(ModelCallRequest req, Prepared p, Exception e, long cost) {
        String category = categorize(e.getMessage());
        String outcome = "OUTCOME_UNKNOWN".equals(category) ? "OUTCOME_UNKNOWN" : "FAILED";
        ModelCallResult out = new ModelCallResult(null, null, p.cfg.model(), p.cfg.name(), cost,
                p.vision, category, outcome, p.traceId, null);
        ledger(req, p.traceId, p.snapshotId, p.cfg, out);
    }

    private static boolean retryable(String category) {
        return "RATE_LIMIT".equals(category) || "SERVER".equals(category);
    }

    private static RuntimeException rethrow(Exception e) {
        if (e instanceof RuntimeException re) return re;
        return new BizException(502, e.getMessage() == null ? "模型调用失败" : AuditRedactor.redactSecrets(e.getMessage()));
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
    private void ledger(ModelCallRequest req, String traceId, String snapshotId, AiEngine.ProviderConfig cfg, ModelCallResult out) {
        ledger(req, traceId, snapshotId, cfg, out, null, 0);
    }

    /**
     * 台账写入：在脱敏元数据之外补齐 token 用量、成本与重试次数（方案 14.1）。
     * 用量与成本都只记「真实观察到的事实」：没回报用量记 NO_USAGE，没配价格记 UNPRICED，绝不估算。
     */
    private void ledger(ModelCallRequest req, String traceId, String snapshotId, AiEngine.ProviderConfig cfg,
                        ModelCallResult out, AiEngine.Usage usage, int retryCount) {
        try {
            Integer promptTokens = usage == null ? null : usage.promptTokens();
            Integer completionTokens = usage == null ? null : usage.completionTokens();
            Integer totalTokens = usage == null ? null : usage.totalTokens();
            AiCostService.Cost cost = costService == null
                    ? AiCostService.Cost.NO_USAGE
                    : costService.cost(cfg.model(), promptTokens, completionTokens);
            jdbc.update("INSERT INTO studio_ai_model_call_ledger(trace_id, run_id, step_id, uid, purpose, "
                            + "provider_ref, model, required_capabilities, privacy_class, prompt_key, prompt_version_id, "
                            + "context_snapshot_id, idempotency_key, finish_reason, error_category, outcome, latency_ms, vision_used, "
                            + "prompt_tokens, completion_tokens, total_tokens, cost_micros, cost_status, retry_count) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    traceId, req.runId(), req.stepId(), req.uid(), req.purpose(), cfg.id(), cfg.model(),
                    req.requiredCapabilities() == null ? null : String.join(",", req.requiredCapabilities()),
                    req.privacyClass() == null ? "PRIVATE" : req.privacyClass(),
                    req.promptKey(), req.promptVersionId(), snapshotId, req.idempotencyKey(),
                    out.finishReason(), out.errorCategory(), out.outcome(), (int) out.latencyMs(),
                    out.visionUsed() ? 1 : 0,
                    promptTokens, completionTokens, totalTokens, cost.costMicros(), cost.status(), retryCount);
        } catch (Exception ignored) {
            // 台账失败不得成为模型可用性的瓶颈
        }
    }
}
