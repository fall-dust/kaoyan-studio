package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import org.springframework.ai.content.Media;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.UrlResource;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeTypeUtils;

import java.io.File;
import java.time.Duration;
import java.util.*;

@Component
public class AiEngine {
    private final AiServiceProviderHolder holder;
    private final String uploadDir;

    public AiEngine(AiServiceProviderHolder holder, @Value("${kaoyan.upload-dir}") String uploadDir) {
        this.holder = holder;
        this.uploadDir = uploadDir;
    }

    public record ProviderConfig(Long id, String name, String baseUrl, String apiKey, String model) {}

    /** 统一未配置密钥提示：每个用户必须使用自己的密钥，系统不提供公共密钥 */
    public static final String NO_PRIVATE_KEY_MSG = "尚未配置你自己的可用 AI 模型密钥，请先在「AI 工坊」（右上角齿轮菜单 → AI 工坊）添加并启用你自己的 API Key（系统不提供公共密钥）";

    private OpenAiChatModel buildModel(ProviderConfig cfg, int maxTokens, double temperature) {
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) throw new BizException(NO_PRIVATE_KEY_MSG);
        if (cfg.baseUrl() == null || cfg.baseUrl().isBlank()) throw new BizException("提供商缺少 baseUrl");
        String base = cfg.baseUrl().trim();
        try {
            OpenAIClient client = OpenAIOkHttpClient.builder()
                    .baseUrl(base)
                    .apiKey(cfg.apiKey())
                    .timeout(Duration.ofSeconds(300))
                    .maxRetries(0)
                    .build();
            OpenAiChatOptions options = OpenAiChatOptions.builder()
                    .baseUrl(base)
                    .apiKey(cfg.apiKey())
                    .model(cfg.model())
                    .maxTokens(maxTokens)
                    .temperature(temperature)
                    .build();
            return OpenAiChatModel.builder().openAiClient(client).options(options).build();
        } catch (Exception e) {
            throw new BizException("初始化模型客户端失败：" + e.getMessage());
        }
    }

    public String callText(String systemPrompt, String userPrompt, int maxTokens) {
        return callTextWithConfig(holder.activeProvider(), systemPrompt, userPrompt, maxTokens);
    }

    public String callTextWithConfig(ProviderConfig cfg, String systemPrompt, String userPrompt, int maxTokens) {
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) throw new BizException("该提供商未配置可用的 API Key");
        OpenAiChatModel model = buildModel(cfg, maxTokens, 0.3);
        List<org.springframework.ai.chat.messages.Message> msgs = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) msgs.add(new SystemMessage(systemPrompt));
        msgs.add(new UserMessage(userPrompt == null ? "" : userPrompt));
        ChatResponse resp = model.call(new Prompt(msgs));
        if (resp == null || resp.getResult() == null || resp.getResult().getOutput() == null) {
            throw new BizException("模型返回为空");
        }
        return resp.getResult().getOutput().getText();
    }

    public String callVision(String systemPrompt, String userPrompt, List<String> imageUrls, int maxTokens) {
        ProviderConfig cfg = holder.activeProvider();
        OpenAiChatModel model = buildModel(cfg, maxTokens, 0.2);
        List<Media> medias = new ArrayList<>();
        if (imageUrls != null) {
            for (String u : imageUrls) {
                try {
                    String localPath = u.startsWith("/uploads/") ? u.substring("/uploads/".length()) : null;
                    if (localPath != null) {
                        File f = new File(uploadDir, localPath);
                        if (f.exists()) {
                            medias.add(new Media(MimeTypeUtils.IMAGE_PNG, new FileSystemResource(f)));
                            continue;
                        }
                    }
                    medias.add(new Media(MimeTypeUtils.IMAGE_PNG, new UrlResource(u)));
                } catch (Exception ignored) {}
            }
        }
        UserMessage um = UserMessage.builder().text(userPrompt == null ? "" : userPrompt).media(medias).build();
        List<org.springframework.ai.chat.messages.Message> msgs = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) msgs.add(new SystemMessage(systemPrompt));
        msgs.add(um);
        ChatResponse resp = model.call(new Prompt(msgs));
        return resp != null && resp.getResult() != null && resp.getResult().getOutput() != null
                ? resp.getResult().getOutput().getText() : "";
    }

    /** 判卷专用：固定走 OpenAI 兼容 JSON mode，strictVision=true 时严禁丢图降级、严禁漏读本地图片。 */
    public RichChatResult callGradingJson(String systemPrompt, String userPrompt, List<String> imageUrls, RichCallOptions options) {
        return callRichInternal(holder.activeProvider(), systemPrompt, userPrompt, imageUrls, true, options, true);
    }

    public RichChatResult callGradingJson(ProviderConfig cfg, String systemPrompt, String userPrompt, List<String> imageUrls, RichCallOptions options) {
        return callRichInternal(cfg, systemPrompt, userPrompt, imageUrls, true, options, true);
    }

    /**
     * 单次模型调用的用量（方案 14.1：trace 必须带 token）。
     * 非流式按响应体 usage 累计（多轮续写逐轮相加）；流式请求默认不带 usage 统计口径，留 null 不伪造。
     */
    public record Usage(int promptTokens, int completionTokens) {
        public int totalTokens() { return promptTokens + completionTokens; }
    }

    public record RichChatResult(String content, String reasoning, String finishReason, boolean visionUsed,
                                 String model, Usage usage) {
        /** 兼容既有 5 参构造（无用量信息，例如流式调用与测试桩）。 */
        public RichChatResult(String content, String reasoning, String finishReason, boolean visionUsed, String model) {
            this(content, reasoning, finishReason, visionUsed, model, null);
        }
    }

    /**
     * 富文本调用可选参数：为「短 JSON 结构化任务」与「长篇思考/写作任务」提供不同开销边界。
     * 默认 defaults() 完全保持旧行为（不设 max_tokens、由模型默认思考强度、超时 600s、最多续写 4 次）；
     * structuredFast() 面向选句/拆条/核对等短 JSON 任务（限制 maxTokens、低思考强度、超时 90s、不续写），
     * 避免 DeepSeek 系模型默认 high 思考链在非流式请求里长考一分钟以上。
     */
    public record RichCallOptions(Integer maxTokens, String reasoningEffort, Boolean thinkingEnabled,
                                  Integer timeoutSeconds, Double temperature, Integer maxContinueRounds) {
        public static RichCallOptions defaults() {
            return new RichCallOptions(null, null, null, 600, null, 4);
        }
        public static RichCallOptions structuredFast() {
            return new RichCallOptions(4096, "low", null, 90, 0.3, 0);
        }
    }

    public RichChatResult callRich(ProviderConfig cfg, String systemPrompt, String userPrompt, List<String> imageUrls, boolean jsonMode) {
        return callRich(cfg, systemPrompt, userPrompt, imageUrls, jsonMode, RichCallOptions.defaults());
    }

    /**
     * 原生非流式富文本调用：默认不设 max_tokens 上限，保留 reasoning_content 思考过程；
     * Markdown 长文若触发 finish_reason=length 自动无缝续写（次数由 options.maxContinueRounds 控制）；
     * 遇到提供商不识别 thinking/reasoning_effort/max_tokens/temperature 参数时自动剥离该参数重试，保证跨厂商兼容。
     */
    public RichChatResult callRich(ProviderConfig cfg, String systemPrompt, String userPrompt, List<String> imageUrls,
                                   boolean jsonMode, RichCallOptions options) {
        return callRichInternal(cfg, systemPrompt, userPrompt, imageUrls, jsonMode, options, false);
    }

    private RichChatResult callRichInternal(ProviderConfig cfg, String systemPrompt, String userPrompt, List<String> imageUrls,
                                            boolean jsonMode, RichCallOptions options, boolean strictVision) {
        RichCallOptions opts = options == null ? RichCallOptions.defaults() : options;
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) {
            throw new BizException(NO_PRIVATE_KEY_MSG);
        }
        String base = cfg.baseUrl() == null ? "" : cfg.baseUrl().trim().replaceAll("/+$", "");
        if (base.isEmpty()) throw new BizException("提供商缺少 baseUrl");
        String url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(25))
                .build();

        List<com.fasterxml.jackson.databind.node.ObjectNode> baseMsgs = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            baseMsgs.add(mapper.createObjectNode().put("role", "system").put("content", systemPrompt));
        }

        com.fasterxml.jackson.databind.node.ArrayNode userContentArr = mapper.createArrayNode();
        userContentArr.addObject().put("type", "text").put("text", userPrompt == null ? "" : userPrompt);
        int attachedImages = 0;
        if (imageUrls != null) {
            for (String u : imageUrls) {
                try {
                    if (u == null || u.isBlank()) {
                        if (strictVision) throw new BizException("作答图片地址为空（本题未记分）");
                        continue;
                    }
                    if (u.startsWith("http://") || u.startsWith("https://")) {
                        if (strictVision) {
                            com.fasterxml.jackson.databind.node.ObjectNode iu = userContentArr.addObject().put("type", "image_url");
                            iu.putObject("image_url").put("url", u);
                            attachedImages++;
                        }
                        continue;
                    }
                    if (!u.startsWith("/uploads/")) {
                        if (strictVision) throw new BizException("作答图片格式不支持（本题未记分）：" + u.substring(0, Math.min(60, u.length())));
                        continue;
                    }
                    String rel = u.substring("/uploads/".length()).split("[?#]")[0];
                    File f = new File(uploadDir, rel);
                    String rootCanonical = new File(uploadDir).getCanonicalPath() + File.separator;
                    if (!f.getCanonicalPath().startsWith(rootCanonical) || !f.isFile()) {
                        if (strictVision) throw new BizException("作答图片不存在或路径越界（本题未记分）：" + rel);
                        continue;
                    }
                    String lower = f.getName().toLowerCase(Locale.ROOT);
                    if (lower.endsWith(".svg")) {
                        if (strictVision) throw new BizException("作答图片格式不支持 SVG（本题未记分）");
                        continue;
                    }
                    String mime = lower.endsWith(".jpg") || lower.endsWith(".jpeg") ? "image/jpeg"
                            : lower.endsWith(".webp") ? "image/webp"
                            : lower.endsWith(".gif") ? "image/gif" : "image/png";
                    String b64 = Base64.getEncoder().encodeToString(java.nio.file.Files.readAllBytes(f.toPath()));
                    com.fasterxml.jackson.databind.node.ObjectNode iu = userContentArr.addObject().put("type", "image_url");
                    iu.putObject("image_url").put("url", "data:" + mime + ";base64," + b64);
                    attachedImages++;
                } catch (BizException be) {
                    throw be;
                } catch (Exception e) {
                    if (strictVision) throw new BizException("作答图片读取失败（本题未记分）：" + e.getMessage());
                }
            }
        }

        if (strictVision && imageUrls != null && !imageUrls.isEmpty() && attachedImages != imageUrls.size()) {
            throw new BizException("部分作答图片未能加载（本题未记分），请检查图片文件");
        }

        boolean useImages = attachedImages > 0;
        List<com.fasterxml.jackson.databind.node.ObjectNode> initialMsgs = new ArrayList<>(baseMsgs);
        com.fasterxml.jackson.databind.node.ObjectNode um = mapper.createObjectNode().put("role", "user");
        if (useImages) um.set("content", userContentArr); else um.put("content", userPrompt == null ? "" : userPrompt);
        initialMsgs.add(um);

        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return executeRichLoop(http, url, cfg, mapper, initialMsgs, jsonMode, useImages, opts, strictVision);
            } catch (BizException be) {
                String msg = String.valueOf(be.getMessage());
                // strictVision 判卷绝不丢图降级：模型不支持图片输入就直接报错不记分
                if (!strictVision && useImages && attempt == 0
                        && (msg.contains("image") || msg.contains("vision") || msg.contains("400") || msg.contains("content"))) {
                    List<com.fasterxml.jackson.databind.node.ObjectNode> noImgMsgs = new ArrayList<>(baseMsgs);
                    noImgMsgs.add(mapper.createObjectNode().put("role", "user").put("content", userPrompt == null ? "" : userPrompt));
                    return executeRichLoop(http, url, cfg, mapper, noImgMsgs, jsonMode, false, opts, false);
                }
                if (jsonMode && attempt <= 1 && msg.contains("response_format")) {
                    // 剥离 response_format 时保留 initialMsgs（含图片），禁止退回纯文本瞎判
                    return executeRichLoop(http, url, cfg, mapper, initialMsgs, false, useImages, opts, strictVision);
                }
                throw be;
            }
        }
        throw new BizException("模型调用失败");
    }

    private List<com.fasterxml.jackson.databind.node.ObjectNode> buildPlainMsgs(com.fasterxml.jackson.databind.ObjectMapper mapper, String sys, String user) {
        List<com.fasterxml.jackson.databind.node.ObjectNode> list = new ArrayList<>();
        if (sys != null && !sys.isBlank()) list.add(mapper.createObjectNode().put("role", "system").put("content", sys));
        list.add(mapper.createObjectNode().put("role", "user").put("content", user == null ? "" : user));
        return list;
    }

    private RichChatResult executeRichLoop(java.net.http.HttpClient http, String url, ProviderConfig cfg,
                                           com.fasterxml.jackson.databind.ObjectMapper mapper,
                                           List<com.fasterxml.jackson.databind.node.ObjectNode> initialMsgs,
                                           boolean jsonMode, boolean visionUsed, RichCallOptions opts,
                                           boolean strictVision) {
        List<com.fasterxml.jackson.databind.node.ObjectNode> msgs = new ArrayList<>(initialMsgs);
        StringBuilder allContent = new StringBuilder();
        StringBuilder allReason = new StringBuilder();
        String finish = "stop";
        boolean vis = visionUsed;
        int maxContinue = opts.maxContinueRounds() != null ? Math.max(0, opts.maxContinueRounds()) : 4;
        int timeoutSec = opts.timeoutSeconds() != null && opts.timeoutSeconds() > 0 ? opts.timeoutSeconds() : 600;
        boolean useMaxTokens = opts.maxTokens() != null && opts.maxTokens() > 0;
        boolean useReasoningParams = opts.reasoningEffort() != null || opts.thinkingEnabled() != null;
        boolean useTemperature = opts.temperature() != null;
        boolean maxTokensAsCompletion = false;
        int promptTokens = 0;
        int completionTokens = 0;
        for (int round = 0; round <= maxContinue; round++) {
            try {
                java.net.http.HttpResponse<String> resp = null;
                for (int paramTry = 0; paramTry < 5; paramTry++) {
                    com.fasterxml.jackson.databind.node.ObjectNode req = mapper.createObjectNode();
                    req.put("model", cfg.model());
                    req.put("stream", false);
                    if (jsonMode) req.putObject("response_format").put("type", "json_object");
                    if (useMaxTokens) {
                        req.put(maxTokensAsCompletion ? "max_completion_tokens" : "max_tokens", opts.maxTokens());
                    }
                    if (useTemperature) req.put("temperature", opts.temperature());
                    if (useReasoningParams) {
                        if (opts.reasoningEffort() != null) req.put("reasoning_effort", opts.reasoningEffort());
                        if (opts.thinkingEnabled() != null) {
                            req.putObject("thinking").put("type", opts.thinkingEnabled() ? "enabled" : "disabled");
                        }
                    }
                    com.fasterxml.jackson.databind.node.ArrayNode arr = req.putArray("messages");
                    for (var m : msgs) arr.add(m);
                    byte[] payload = req.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    java.net.http.HttpRequest hreq = java.net.http.HttpRequest.newBuilder()
                            .uri(java.net.URI.create(url))
                            .header("Authorization", "Bearer " + cfg.apiKey())
                            .header("Content-Type", "application/json")
                            .timeout(Duration.ofSeconds(timeoutSec))
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(payload))
                            .build();
                    resp = http.send(hreq, java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
                    String errBody = resp.body() == null ? "" : resp.body();
                    if (resp.statusCode() == 400 && useReasoningParams
                            && (errBody.contains("reasoning_effort") || errBody.contains("thinking"))) {
                        useReasoningParams = false;
                        org.slf4j.LoggerFactory.getLogger(AiEngine.class)
                                .warn("模型提供商不识别 reasoning_effort/thinking 参数，已自动剥离后重试（model={}）", cfg.model());
                        continue;
                    }
                    if (resp.statusCode() == 400 && useMaxTokens && errBody.contains("max_tokens")) {
                        if (!maxTokensAsCompletion && errBody.contains("max_completion_tokens")) {
                            maxTokensAsCompletion = true;
                        } else {
                            useMaxTokens = false;
                        }
                        continue;
                    }
                    if (resp.statusCode() == 400 && useTemperature && errBody.contains("temperature")) {
                        useTemperature = false;
                        org.slf4j.LoggerFactory.getLogger(AiEngine.class)
                                .warn("模型提供商不支持自定义 temperature 参数，已自动剥离后重试（model={}）", cfg.model());
                        continue;
                    }
                    break;
                }
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    String body = resp.body() == null ? "" : resp.body();
                    if (jsonMode && jsonModeSupportRetryNeeded(body, resp.statusCode())) {
                        throw new BizException("__NO_JSON_FORMAT__" + body);
                    }
                    throw new BizException("模型接口 HTTP " + resp.statusCode() + "：" + body.substring(0, Math.min(280, body.length())));
                }
                com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(resp.body());
                com.fasterxml.jackson.databind.JsonNode c0 = root.path("choices").path(0);
                String content = c0.path("message").path("content").asText("");
                String reason = c0.path("message").path("reasoning_content").asText("");
                finish = c0.path("finish_reason").asText("stop");
                // 用量只取提供商真实返回的 usage（续写多轮逐轮累加），缺失就保持 0，不自算、不估猜
                com.fasterxml.jackson.databind.JsonNode usage = root.path("usage");
                if (usage.isObject()) {
                    promptTokens += usage.path("prompt_tokens").asInt(0);
                    completionTokens += usage.path("completion_tokens").asInt(0);
                }
                allContent.append(content);
                allReason.append(reason);
                if (!"length".equals(finish) || jsonMode || maxContinue == 0) break;
                msgs.add(mapper.createObjectNode().put("role", "assistant").put("content", content));
                msgs.add(mapper.createObjectNode().put("role", "user").put("content",
                        "请紧接着上文末尾继续输出剩余部分，直接从断点处续写，不要重复已经写过的任何句子，也不要加开场白。"));
            } catch (BizException be) {
                if (String.valueOf(be.getMessage()).startsWith("__NO_JSON_FORMAT__")) {
                    return executeRichLoop(http, url, cfg, mapper, initialMsgs, false, visionUsed,
                            new RichCallOptions(opts.maxTokens(), opts.reasoningEffort(), opts.thinkingEnabled(),
                                    opts.timeoutSeconds(), opts.temperature(), opts.maxContinueRounds()),
                            strictVision);
                }
                throw be;
            } catch (Exception e) {
                throw new BizException("AI 调用失败：" + e.getMessage());
            }
        }
        return new RichChatResult(allContent.toString(), allReason.toString(), finish, vis, cfg.model(),
                (promptTokens > 0 || completionTokens > 0) ? new Usage(promptTokens, completionTokens) : null);
    }

    private boolean jsonModeSupportRetryNeeded(String body, int status) {
        return status == 400 && (body.contains("response_format") || body.contains("json_object"));
    }

    /**
     * 流式富文本调用：OpenAI 兼容 SSE（stream:true），不设 max_tokens 上限；
     * 逐 token 累积 reasoning_content 与 content，并通过 onProgress（约 600ms 节流 + 每轮结束强制回调）实时回调当前快照；
     * 支持 finish_reason=length 自动续写、视觉/JSON 模式自动降级与外部取消检查。
     */
    public RichChatResult callRichStream(ProviderConfig cfg, String systemPrompt, String userPrompt, List<String> imageUrls,
                                         boolean jsonMode,
                                         java.util.function.BiConsumer<String, String> onProgress,
                                         java.util.function.BooleanSupplier cancelled) {
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) {
            throw new BizException(NO_PRIVATE_KEY_MSG);
        }
        String base = cfg.baseUrl() == null ? "" : cfg.baseUrl().trim().replaceAll("/+$", "");
        if (base.isEmpty()) throw new BizException("提供商缺少 baseUrl");
        String url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(25))
                .build();

        List<com.fasterxml.jackson.databind.node.ObjectNode> baseMsgs = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            baseMsgs.add(mapper.createObjectNode().put("role", "system").put("content", systemPrompt));
        }
        com.fasterxml.jackson.databind.node.ArrayNode userContentArr = mapper.createArrayNode();
        userContentArr.addObject().put("type", "text").put("text", userPrompt == null ? "" : userPrompt);
        int attachedImages = 0;
        if (imageUrls != null) {
            for (String u : imageUrls) {
                try {
                    if (u == null || !u.startsWith("/uploads/")) continue;
                    String rel = u.substring("/uploads/".length()).split("[?#]")[0];
                    File f = new File(uploadDir, rel);
                    if (!f.getCanonicalPath().startsWith(new File(uploadDir).getCanonicalPath())) continue;
                    if (!f.exists()) continue;
                    String lower = f.getName().toLowerCase(Locale.ROOT);
                    String mime = lower.endsWith(".jpg") || lower.endsWith(".jpeg") ? "image/jpeg" : lower.endsWith(".webp") ? "image/webp" : "image/png";
                    if (lower.endsWith(".svg")) continue;
                    String b64 = Base64.getEncoder().encodeToString(java.nio.file.Files.readAllBytes(f.toPath()));
                    com.fasterxml.jackson.databind.node.ObjectNode iu = userContentArr.addObject().put("type", "image_url");
                    iu.putObject("image_url").put("url", "data:" + mime + ";base64," + b64);
                    attachedImages++;
                } catch (Exception ignored) {}
            }
        }
        boolean useImages = attachedImages > 0;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                List<com.fasterxml.jackson.databind.node.ObjectNode> msgs = new ArrayList<>(baseMsgs);
                com.fasterxml.jackson.databind.node.ObjectNode um = mapper.createObjectNode().put("role", "user");
                if (useImages) um.set("content", userContentArr); else um.put("content", userPrompt == null ? "" : userPrompt);
                msgs.add(um);
                return executeRichStreamLoop(http, url, cfg, mapper, msgs, jsonMode, useImages, onProgress, cancelled);
            } catch (BizException be) {
                String msg = String.valueOf(be.getMessage());
                if ("__TUTOR_CANCELLED__".equals(msg)) throw be;
                if (useImages && attempt == 0 && (msg.contains("image") || msg.contains("vision") || msg.contains("400") || msg.contains("content"))) {
                    useImages = false;
                    continue;
                }
                if (jsonMode && attempt <= 1 && (msg.startsWith("__NO_JSON_FORMAT__") || msg.contains("response_format"))) {
                    return executeRichStreamLoop(http, url, cfg, mapper, buildPlainMsgs(mapper, systemPrompt, userPrompt), false, false, onProgress, cancelled);
                }
                throw be;
            }
        }
        throw new BizException("模型调用失败");
    }

    private RichChatResult executeRichStreamLoop(java.net.http.HttpClient http, String url, ProviderConfig cfg,
                                                 com.fasterxml.jackson.databind.ObjectMapper mapper,
                                                 List<com.fasterxml.jackson.databind.node.ObjectNode> initialMsgs,
                                                 boolean jsonMode, boolean visionUsed,
                                                 java.util.function.BiConsumer<String, String> onProgress,
                                                 java.util.function.BooleanSupplier cancelled) {
        List<com.fasterxml.jackson.databind.node.ObjectNode> msgs = new ArrayList<>(initialMsgs);
        StringBuilder allContent = new StringBuilder();
        StringBuilder allReason = new StringBuilder();
        String finish = "stop";
        for (int round = 0; round < 5; round++) {
            StringBuilder roundContent = new StringBuilder();
            StringBuilder roundReason = new StringBuilder();
            long[] lastFlush = { 0L };
            long[] lastCancelCheck = { 0L };
            try {
                com.fasterxml.jackson.databind.node.ObjectNode req = mapper.createObjectNode();
                req.put("model", cfg.model());
                req.put("stream", true);
                if (jsonMode) req.putObject("response_format").put("type", "json_object");
                com.fasterxml.jackson.databind.node.ArrayNode arr = req.putArray("messages");
                for (var m : msgs) arr.add(m);
                byte[] payload = req.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                java.net.http.HttpRequest hreq = java.net.http.HttpRequest.newBuilder()
                        .uri(java.net.URI.create(url))
                        .header("Authorization", "Bearer " + cfg.apiKey())
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .timeout(Duration.ofSeconds(600))
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(payload))
                        .build();
                java.net.http.HttpResponse<java.io.InputStream> resp = http.send(hreq, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
                try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(resp.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                        StringBuilder eb = new StringBuilder();
                        String eline;
                        while ((eline = reader.readLine()) != null && eb.length() < 4000) eb.append(eline).append('\n');
                        String body = eb.toString();
                        if (jsonMode && jsonModeSupportRetryNeeded(body, resp.statusCode())) {
                            throw new BizException("__NO_JSON_FORMAT__" + body);
                        }
                        throw new BizException("模型接口 HTTP " + resp.statusCode() + "：" + body.substring(0, Math.min(280, body.length())));
                    }
                    String line;
                    while ((line = reader.readLine()) != null) {
                        long now = System.currentTimeMillis();
                        if (cancelled != null && now - lastCancelCheck[0] >= 1000) {
                            lastCancelCheck[0] = now;
                            if (cancelled.getAsBoolean()) throw new BizException("__TUTOR_CANCELLED__");
                        }
                        String t = line.trim();
                        if (t.isEmpty() || t.startsWith(":")) continue;
                        if (t.startsWith("data:")) t = t.substring(5).trim();
                        if (t.equals("[DONE]")) break;
                        try {
                            com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(t);
                            if (root.has("error") && !root.get("error").isNull()) {
                                throw new BizException("模型服务错误：" + root.get("error").asText(String.valueOf(root.get("error"))));
                            }
                            com.fasterxml.jackson.databind.JsonNode choices = root.path("choices");
                            if (!choices.isArray() || choices.isEmpty()) continue;
                            com.fasterxml.jackson.databind.JsonNode ch0 = choices.get(0);
                            com.fasterxml.jackson.databind.JsonNode delta = ch0.path("delta");
                            String rc = delta.path("reasoning_content").asText("");
                            if (rc.isEmpty()) rc = delta.path("reasoning").asText("");
                            String cc = delta.path("content").asText("");
                            if (!rc.isEmpty()) roundReason.append(rc);
                            if (!cc.isEmpty()) roundContent.append(cc);
                            String fr = ch0.path("finish_reason").asText(null);
                            if (fr != null && !fr.isEmpty()) finish = fr;
                            if (onProgress != null && now - lastFlush[0] >= 600) {
                                lastFlush[0] = now;
                                onProgress.accept(allReason.toString() + roundReason, allContent.toString() + roundContent);
                            }
                        } catch (BizException be) {
                            throw be;
                        } catch (Exception parseErr) {
                            // 忽略非 JSON 的保活行
                        }
                    }
                }
                allContent.append(roundContent);
                allReason.append(roundReason);
                if (onProgress != null) onProgress.accept(allReason.toString(), allContent.toString());
                if (!"length".equals(finish) || jsonMode) break;
                msgs.add(mapper.createObjectNode().put("role", "assistant").put("content", roundContent.toString()));
                msgs.add(mapper.createObjectNode().put("role", "user").put("content",
                        "请紧接着上文末尾继续输出剩余部分，直接从断点处续写，不要重复已经写过的任何句子，也不要加开场白。"));
            } catch (BizException be) {
                if (String.valueOf(be.getMessage()).startsWith("__NO_JSON_FORMAT__")) {
                    return executeRichStreamLoop(http, url, cfg, mapper, initialMsgs, false, visionUsed, onProgress, cancelled);
                }
                throw be;
            } catch (Exception e) {
                throw new BizException("AI 流式调用失败：" + e.getMessage());
            }
        }
        return new RichChatResult(allContent.toString(), allReason.toString(), finish, visionUsed, cfg.model());
    }

    /** 在当前线程（虚拟线程）内同步读取 OpenAI 兼容 SSE 流，逐 token 回调，无额外线程与队列 */
    public void streamChat(String systemPrompt, String userPrompt, int maxTokens, java.util.function.Consumer<String> onToken) {
        streamChat(systemPrompt, userPrompt, maxTokens, onToken, null);
    }

    public void streamChat(String systemPrompt, String userPrompt, int maxTokens, java.util.function.Consumer<String> onToken, java.util.function.BooleanSupplier cancelled) {
        streamChat(holder.activeProvider(), systemPrompt, userPrompt, maxTokens, onToken, cancelled);
    }

    public void streamChat(ProviderConfig cfg, String systemPrompt, String userPrompt, int maxTokens, java.util.function.Consumer<String> onToken, java.util.function.BooleanSupplier cancelled) {
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) throw new BizException(NO_PRIVATE_KEY_MSG);
        if (cfg.baseUrl() == null || cfg.baseUrl().isBlank()) throw new BizException("提供商缺少 baseUrl");
        String base = cfg.baseUrl().trim().replaceAll("/+$", "");
        String url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";

        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.node.ObjectNode reqBody = mapper.createObjectNode();
            reqBody.put("model", cfg.model());
            reqBody.put("stream", true);
            reqBody.put("max_tokens", maxTokens);
            reqBody.put("temperature", 0.4);
            com.fasterxml.jackson.databind.node.ArrayNode msgs = reqBody.putArray("messages");
            if (systemPrompt != null && !systemPrompt.isBlank()) msgs.addObject().put("role", "system").put("content", systemPrompt);
            msgs.addObject().put("role", "user").put("content", userPrompt == null ? "" : userPrompt);
            byte[] jsonBytes = reqBody.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);

            java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                    .version(java.net.http.HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(20))
                    .build();
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(url))
                    .header("Authorization", "Bearer " + cfg.apiKey())
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .timeout(Duration.ofSeconds(300))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(jsonBytes))
                    .build();
            java.net.http.HttpResponse<java.io.InputStream> resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(resp.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    String errBody = reader.lines().reduce("", (a, b) -> a + b);
                    throw new BizException("模型接口返回 HTTP " + resp.statusCode() + "：" + errBody);
                }
                String line;
                while ((line = reader.readLine()) != null) {
                    if (cancelled != null && cancelled.getAsBoolean()) throw new BizException("__CHAT_CANCELLED__");
                    String t = line.trim();
                    if (t.isEmpty() || t.startsWith(":")) continue;
                    if (t.startsWith("data:")) t = t.substring(5).trim();
                    if (t.equals("[DONE]")) break;
                    try {
                        com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(t);
                        if (root.has("error") && !root.get("error").isNull()) {
                            throw new BizException("模型服务错误：" + root.get("error"));
                        }
                        com.fasterxml.jackson.databind.JsonNode choices = root.path("choices");
                        if (choices.isArray() && !choices.isEmpty()) {
                            com.fasterxml.jackson.databind.JsonNode content = choices.get(0).path("delta").path("content");
                            if (content.isTextual() && !content.asText().isEmpty()) onToken.accept(content.asText());
                        }
                    } catch (BizException be) {
                        throw be;
                    } catch (Exception parseErr) {
                        // 忽略非 JSON 的保活行
                    }
                }
            }
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("AI 流式调用失败：" + e.getMessage());
        }
    }
}
