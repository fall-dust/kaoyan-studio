package com.kaoyan.studio.modules.kb.v2;

import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 本地 Embedding（方案 9.1 / 12.2）：确定性、无网络、无外部模型依赖。
 *
 * <p>SENSITIVE 数据（作答历史、私人笔记、学习画像）默认本地向量化，不外发。
 * 实现为「字符 n-gram 哈希投影 + L2 归一化」：同一文本永远得到同一向量，
 * 语义相近文本因共享 n-gram 而有非零余弦相似度，可支撑单机可恢复阶段的混合检索与降级验证。</p>
 *
 * <p>可插拔：{@link EmbeddingProvider} 允许替换为 Ollama bge-m3 等本地模型或远端服务；
 * 替换只影响新索引，向量故障明确降级为关键词检索，不影响知识原文。</p>
 */
@Service
public class EmbeddingService {

    public interface EmbeddingProvider {
        String model();

        int dim();

        float[] embed(String text);
    }

    /** 默认 provider：本地哈希投影。 */
    public static class LocalHashEmbeddingProvider implements EmbeddingProvider {
        public static final String MODEL = "local-hash-v1";
        public static final int DIM = 96;

        @Override
        public String model() {
            return MODEL;
        }

        @Override
        public int dim() {
            return DIM;
        }

        @Override
        public float[] embed(String text) {
            float[] v = new float[DIM];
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

    private final EmbeddingProvider provider;

    public EmbeddingService() {
        this(new LocalHashEmbeddingProvider());
    }

    /** 供测试与外部 provider 注入。 */
    public EmbeddingService(EmbeddingProvider provider) {
        this.provider = provider;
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
            throw new EmbeddingUnavailableException("本地 Embedding 返回维度异常");
        }
        return v;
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
