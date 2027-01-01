package com.kaoyan.studio.modules.kb.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Qdrant 适配器（方案 9.2）：向量与 chunkId/revisionId/docId/uid/scopeType 等过滤 payload。
 *
 * <p>默认不启用；配置 {@code kaoyan.kb.qdrant.url} 后由 {@link VectorIndexGatewayRouter} 选用。
 * 权限 filter 是服务端强制的：should 里只允许「SYSTEM 公共」或「uid=当前用户 且 USER 私有」，
 * 并且 must 强制激活版本；浏览器/模型都无法绕过。</p>
 */
public class QdrantVectorIndexGateway implements VectorIndexGateway {

    private final String baseUrl;
    private final String collection;
    private final String apiKey;
    private final EmbeddingService embedding;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper mapper = new ObjectMapper();

    public QdrantVectorIndexGateway(String baseUrl, String collection, String apiKey, EmbeddingService embedding) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.collection = collection == null || collection.isBlank() ? "kaoyan_kb" : collection;
        this.apiKey = apiKey == null ? "" : apiKey;
        this.embedding = embedding;
    }

    @Override
    public String name() {
        return "qdrant";
    }

    /** 构造权限 filter：绝不接受「无 uid」「无激活版本」的查询。 */
    static Map<String, Object> permissionFilter(VectorQuery q) {
        Map<String, Object> filter = new LinkedHashMap<>();
        List<Object> should = new ArrayList<>();
        should.add(Map.of("key", "scopeType", "match", Map.of("value", "SYSTEM")));
        should.add(Map.of("must", List.of(
                Map.of("key", "uid", "match", Map.of("value", q.uid())),
                Map.of("key", "scopeType", "match", Map.of("value", "USER")))));
        filter.put("should", should);
        if (q.activeRevisionIds() == null || q.activeRevisionIds().isEmpty()) {
            // 空激活集合：用一个不可能命中的 must，等价于「不查询」
            filter.put("must", List.of(Map.of("key", "revisionId", "match", Map.of("value", -1L))));
        } else {
            filter.put("must", List.of(Map.of("key", "revisionId", "match",
                    Map.of("any", new ArrayList<>(q.activeRevisionIds())))));
        }
        return filter;
    }

    @Override
    public boolean available() {
        try {
            HttpRequest req = request("/collections").GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public List<VectorHit> search(VectorQuery q, int limit) throws VectorUnavailableException {
        if (q.activeRevisionIds() == null || q.activeRevisionIds().isEmpty()) return List.of();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("vector", toList(q.vector()));
            body.put("filter", permissionFilter(q));
            body.put("limit", limit);
            body.put("with_payload", true);
            HttpRequest req = request("/collections/" + collection + "/points/search")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) throw new VectorUnavailableException("Qdrant 检索失败");
            JsonNode root = mapper.readTree(resp.body());
            List<VectorHit> out = new ArrayList<>();
            for (JsonNode n : root.path("result")) {
                JsonNode p = n.path("payload");
                out.add(new VectorHit(p.path("chunkId").asLong(), p.path("docId").asLong(),
                        p.has("revisionId") ? p.path("revisionId").asLong() : null,
                        p.path("uid").asText(null), p.path("scopeType").asText(""), n.path("score").asDouble()));
            }
            return out;
        } catch (VectorUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new VectorUnavailableException("Qdrant 不可用");
        }
    }

    @Override
    public void upsert(List<VectorPoint> points) throws VectorUnavailableException {
        if (points.isEmpty()) return;
        try {
            List<Object> ps = new ArrayList<>();
            for (VectorPoint p : points) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("chunkId", p.chunkId());
                payload.put("revisionId", p.revisionId());
                payload.put("docId", p.docId());
                payload.put("uid", p.uid() == null ? "" : p.uid());
                payload.put("scopeType", p.scopeType());
                payload.put("sourceType", p.sourceType());
                payload.put("subjectCode", p.subjectCode());
                ps.add(Map.of("id", pointId(p), "vector", toList(p.vector()), "payload", payload));
            }
            HttpRequest req = request("/collections/" + collection + "/points?wait=true")
                    .PUT(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("points", ps)))).build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) throw new VectorUnavailableException("Qdrant 写入失败");
        } catch (VectorUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new VectorUnavailableException("Qdrant 不可用");
        }
    }

    @Override
    public void deleteRevision(long revisionId) {
        deleteBy("revisionId", revisionId);
    }

    @Override
    public void deleteDoc(long docId) {
        deleteBy("docId", docId);
    }

    private void deleteBy(String key, long value) {
        try {
            Map<String, Object> body = Map.of("filter", Map.of("must",
                    List.of(Map.of("key", key, "match", Map.of("value", value)))));
            HttpRequest req = request("/collections/" + collection + "/points/delete?wait=true")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {
            // 派生存储删除失败不影响 MySQL 事实源；下次重建会覆盖
        }
    }

    private static String pointId(VectorPoint p) {
        return UUID.nameUUIDFromBytes((p.chunkId() + ":" + p.revisionId()).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static List<Float> toList(float[] v) {
        List<Float> out = new ArrayList<>(v.length);
        for (float x : v) out.add(x);
        return out;
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json");
        if (!apiKey.isBlank()) b.header("api-key", apiKey);
        return b;
    }

    /** 仅供诊断，不写入日志与审计。 */
    public int dim() {
        return embedding.dim();
    }
}
