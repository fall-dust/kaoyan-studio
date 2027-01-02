package com.kaoyan.studio.modules.kb.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Embedding 门面（方案 9.1 / 12.2）：默认本地确定性哈希投影；配置 {@code kaoyan.kb.embedding.provider=bge-m3}
 * 后改用本地独立部署的 BGE-M3 服务（{@code tools/kb/bge_m3_server.py}，ONNX Runtime，1024 维，只走本机 HTTP）。
 *
 * <p>SENSITIVE 数据（作答历史、私人笔记、学习画像）默认本地向量化，不外发。
 * 本地哈希 provider：同一文本永远得到同一向量，语义相近文本因共享 n-gram 而有非零余弦相似度；
 * BGE-M3 provider：真实语义向量，CLS 池化 + L2 归一化，用于生产混合检索。</p>
 *
 * <p>可插拔：{@link EmbeddingProvider} 允许替换；替换只影响新索引（buildKey 内含 embeddingModel），
 * 向量/Embedding 故障明确降级为关键词检索，不影响知识原文。</p>
 */
@Service
public class EmbeddingService {

    public interface EmbeddingProvider {
        String model();

        int dim();

        float[] embed(String text);

        /** 批量向量化：默认逐条调用；HTTP provider 可覆写为分片批量请求。 */
        default List<float[]> embedAll(List<String> texts) {
            List<float[]> out = new ArrayList<>(texts.size());
            for (String t : texts) out.add(embed(t));
            return out;
        }

        /** 带进度回调的批量向量化（每完成一个分片回调一次已处理条数），供 Worker 续租心跳与进度展示。 */
        default List<float[]> embedAll(List<String> texts, java.util.function.IntConsumer onProgress) {
            List<float[]> out = embedAll(texts);
            if (onProgress != null) onProgress.accept(texts == null ? 0 : texts.size());
            return out;
        }
    }

    /** 默认 provider：本地哈希投影。 */
    public static class LocalHashEmbeddingProvider implements EmbeddingProvider {
        public static final String MODEL = "local-hash-v1";
        public static final String MODEL_1024 = "local-hash-1024-v1";
        public static final int DIM = 96;
        private final String model;
        private final int dim;

        public LocalHashEmbeddingProvider() {
            this(MODEL, DIM);
        }

        public LocalHashEmbeddingProvider(int dim) {
            this(dim == 1024 ? MODEL_1024 : MODEL, dim);
        }

        public LocalHashEmbeddingProvider(String model, int dim) {
            this.model = model == null || model.isBlank() ? MODEL : model;
            this.dim = dim > 0 ? dim : DIM;
        }

        @Override
        public String model() {
            return model;
        }

        @Override
        public int dim() {
            return dim;
        }

        @Override
        public float[] embed(String text) {
            float[] v = new float[dim];
            if (text == null || text.isBlank()) return v;
            String flat = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
            // 字符 unigram + bigram + trigram 混合投影，中文不依赖分词器
            project(v, flat, 1, 1.0f);
            project(v, flat, 2, 1.6f);
            project(v, flat, 3, 1.2f);
            return normalize(v);
        }

        private void project(float[] v, String s, int n, float weight) {
            int len = s.length();
            for (int i = 0; i + n <= len; i++) {
                String gram = s.substring(i, i + n);
                int h = gram.hashCode();
                int slot = Math.floorMod(h, v.length);
                int sign = (h >>> 31) == 0 ? 1 : -1; // 用高位做符号，降低哈希碰撞偏置
                v[slot] += sign * weight;
            }
        }

        private float[] normalize(float[] v) {
            double sum = 0;
            for (float x : v) sum += x * x;
            if (sum <= 0) return v;
            float norm = (float) Math.sqrt(sum);
            for (int i = 0; i < v.length; i++) v[i] /= norm;
            return v;
        }
    }

    /**
     * BGE-M3 独立服务 provider：POST {url}/embed {"texts":[...]} → {"vectors":[[...]],"dim":1024}。
     * 只访问本机/内网地址；任何超时、非 200、维度不符都抛 {@link EmbeddingUnavailableException}。
     */
    public static class BgeM3HttpProvider implements EmbeddingProvider {
        public static final String MODEL = "bge-m3";
        public static final int DIM = 1024;
        private static final int MAX_BATCH = 32;

        private final String baseUrl;
        private final String model;
        private final int dim;
        private final int batchTimeoutMs;
        private final HttpClient http;
        private final ObjectMapper mapper = new ObjectMapper();

        public BgeM3HttpProvider(String baseUrl, String model, int dim, int timeoutMs) {
            this(baseUrl, model, dim, timeoutMs, 180000);
        }

        public BgeM3HttpProvider(String baseUrl, String model, int dim, int timeoutMs, int batchTimeoutMs) {
            String u = baseUrl == null || baseUrl.isBlank() ? "http://127.0.0.1:8090" : baseUrl.trim();
            this.baseUrl = u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
            this.model = model == null || model.isBlank() ? MODEL : model.trim();
            this.dim = dim > 0 ? dim : DIM;
            this.batchTimeoutMs = batchTimeoutMs > 0 ? batchTimeoutMs : 180000;
            this.http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(Math.max(200, timeoutMs)))
                    .build();
        }

        @Override
        public String model() {
            return model;
        }

        @Override
        public int dim() {
            return dim;
        }

        @Override
        public float[] embed(String text) {
            return embedAll(List.of(text == null ? "" : text)).get(0);
        }

        @Override
        public List<float[]> embedAll(List<String> texts) {
            return embedAll(texts, null);
        }

        @Override
        public List<float[]> embedAll(List<String> texts, java.util.function.IntConsumer onProgress) {
            if (texts == null || texts.isEmpty()) return List.of();
            List<float[]> out = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i += MAX_BATCH) {
                out.addAll(requestBatch(texts.subList(i, Math.min(texts.size(), i + MAX_BATCH))));
                if (onProgress != null) onProgress.accept(Math.min(texts.size(), i + MAX_BATCH));
            }
            return out;
        }

        private List<float[]> requestBatch(List<String> batch) {
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("texts", batch);
                HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/embed"))
                        .timeout(Duration.ofMillis(batchTimeoutMs))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    throw new EmbeddingUnavailableException("Embedding 服务返回 " + resp.statusCode());
                }
                JsonNode root = mapper.readTree(resp.body());
                JsonNode vecs = root.path("vectors");
                if (!vecs.isArray() || vecs.size() != batch.size()) {
                    throw new EmbeddingUnavailableException("Embedding 服务返回数量不符");
                }
                List<float[]> out = new ArrayList<>(batch.size());
                for (JsonNode n : vecs) {
                    if (n.size() != dim) throw new EmbeddingUnavailableException("Embedding 维度不符：" + n.size());
                    float[] v = new float[dim];
                    for (int k = 0; k < dim; k++) v[k] = (float) n.get(k).asDouble();
                    out.add(v);
                }
                return out;
            } catch (EmbeddingUnavailableException e) {
                throw e;
            } catch (Exception e) {
                throw new EmbeddingUnavailableException("Embedding 服务不可用");
            }
        }
    }

    private final EmbeddingProvider provider;
    private final String configuredUrl;
    private final String configuredModel;
    private final int configuredTimeoutMs;
    private final int configuredBatchTimeoutMs;
    private final Map<String, EmbeddingProvider> modelProviders = new java.util.concurrent.ConcurrentHashMap<>();

    public EmbeddingService() {
        this(new LocalHashEmbeddingProvider());
    }

    /** 供测试与外部 provider 注入。 */
    public EmbeddingService(EmbeddingProvider provider) {
        this.provider = provider;
        this.configuredUrl = "http://127.0.0.1:8090";
        this.configuredModel = provider == null ? BgeM3HttpProvider.MODEL : provider.model();
        this.configuredTimeoutMs = 3000;
        this.configuredBatchTimeoutMs = 180000;
        if (provider != null) modelProviders.put(provider.model(), provider);
    }

    /** Spring 装配入口：按配置选择 provider（默认 hash；bge-m3 时连接本地独立 Embedding 服务）。 */
    public EmbeddingService(String providerName, String url, String model, int dim, int timeoutMs) {
        this(providerName, url, model, dim, timeoutMs, 180000);
    }

    @Autowired
    public EmbeddingService(@Value("${kaoyan.kb.embedding.provider:hash}") String providerName,
                            @Value("${kaoyan.kb.embedding.url:http://127.0.0.1:8090}") String url,
                            @Value("${kaoyan.kb.embedding.model:bge-m3}") String model,
                            @Value("${kaoyan.kb.embedding.dim:1024}") int dim,
                            @Value("${kaoyan.kb.embedding.timeout-ms:3000}") int timeoutMs,
                            @Value("${kaoyan.kb.embedding.batch-timeout-ms:180000}") int batchTimeoutMs) {
        String p = providerName == null ? "" : providerName.trim().toLowerCase(Locale.ROOT);
        this.configuredUrl = url == null || url.isBlank() ? "http://127.0.0.1:8090" : url.trim();
        this.configuredModel = model == null || model.isBlank() ? BgeM3HttpProvider.MODEL : model.trim();
        this.configuredTimeoutMs = timeoutMs > 0 ? timeoutMs : 3000;
        this.configuredBatchTimeoutMs = batchTimeoutMs > 0 ? batchTimeoutMs : 180000;
        if ("bge-m3".equals(p) || "bge_m3".equals(p) || "http".equals(p)) {
            this.provider = new BgeM3HttpProvider(url, model, dim, timeoutMs, batchTimeoutMs);
        } else {
            this.provider = new LocalHashEmbeddingProvider();
        }
        modelProviders.put(this.provider.model(), this.provider);
    }

    /** 按模型名返回可用 provider（供请求级 Embedding 灰度路由；未知模型返回 null）。 */
    public EmbeddingProvider providerForModel(String model) {
        if (model == null || model.isBlank()) return null;
        String m = model.trim();
        EmbeddingProvider cached = modelProviders.get(m);
        if (cached != null) return cached;
        if (m.equals(provider.model())) return provider;
        if (LocalHashEmbeddingProvider.MODEL_1024.equals(m)) return modelProviders.computeIfAbsent(m, k -> new LocalHashEmbeddingProvider(1024));
        if (LocalHashEmbeddingProvider.MODEL.equals(m)) return modelProviders.computeIfAbsent(m, k -> new LocalHashEmbeddingProvider(96));
        if (BgeM3HttpProvider.MODEL.equals(m)) {
            return modelProviders.computeIfAbsent(m, k -> new BgeM3HttpProvider(
                    configuredUrl, k, BgeM3HttpProvider.DIM, configuredTimeoutMs, configuredBatchTimeoutMs));
        }
        return null;
    }

    public boolean supportsModel(String model) {
        return providerForModel(model) != null;
    }

    public int dimOfModel(String model) {
        EmbeddingProvider p = providerForModel(model);
        return p == null ? -1 : p.dim();
    }

    /** 按指定模型生成查询向量（Embedding 请求级灰度路由用）。 */
    public float[] embedVectorWithModel(String model, String text) {
        EmbeddingProvider p = providerForModel(model);
        if (p == null) throw new EmbeddingUnavailableException("不支持的 Embedding 模型：" + model);
        float[] v = p.embed(text == null ? "" : text);
        if (v == null || v.length != p.dim()) throw new EmbeddingUnavailableException("Embedding 返回维度异常");
        return v;
    }

    public String model() {
        return provider.model();
    }

    public int dim() {
        return provider.dim();
    }

    public float[] embed(String text) {
        float[] v = provider.embed(text);
        if (v == null || v.length != provider.dim()) {
            throw new EmbeddingUnavailableException("Embedding 返回维度异常");
        }
        return v;
    }

    /** 批量向量化（Worker 建索引时一次提交，BGE-M3 provider 会分片走 HTTP 批量接口）。 */
    public List<float[]> embedAll(List<String> texts) {
        return embedAll(texts, null);
    }

    /** 带分片进度回调的批量向量化：回调参数为已处理条数。 */
    public List<float[]> embedAll(List<String> texts, java.util.function.IntConsumer onProgress) {
        List<float[]> out = provider.embedAll(texts, onProgress);
        if (out.size() != texts.size()) throw new EmbeddingUnavailableException("Embedding 批量返回数量异常");
        for (float[] v : out) {
            if (v == null || v.length != provider.dim()) throw new EmbeddingUnavailableException("Embedding 返回维度异常");
        }
        return out;
    }

    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return 0;
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
    }

    public static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** Embedding 故障只暂停新索引，不阻断关键词检索。 */
    public static class EmbeddingUnavailableException extends RuntimeException {
        public EmbeddingUnavailableException(String message) {
            super(message);
        }
    }
}
