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

    private OpenAiChatModel buildModel(ProviderConfig cfg, int maxTokens, double temperature) {
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) throw new BizException("未配置可用的 AI API Key，请先在「AI 工坊 → 提供商」添加并激活一家模型提供商");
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
        ChatResponse resp = model.call(new Prompt(msgs, model.getDefaultOptions()));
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
        ChatResponse resp = model.call(new Prompt(msgs, model.getDefaultOptions()));
        return resp != null && resp.getResult() != null && resp.getResult().getOutput() != null
                ? resp.getResult().getOutput().getText() : "";
    }

    /** 在当前线程（虚拟线程）内同步读取 OpenAI 兼容 SSE 流，逐 token 回调，无额外线程与队列 */
    public void streamChat(String systemPrompt, String userPrompt, int maxTokens, java.util.function.Consumer<String> onToken) {
        streamChat(systemPrompt, userPrompt, maxTokens, onToken, null);
    }

    public void streamChat(String systemPrompt, String userPrompt, int maxTokens, java.util.function.Consumer<String> onToken, java.util.function.BooleanSupplier cancelled) {
        ProviderConfig cfg = holder.activeProvider();
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) throw new BizException("未配置可用的 AI API Key，请先在「AI 工坊 → 提供商」添加并激活一家模型提供商");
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
