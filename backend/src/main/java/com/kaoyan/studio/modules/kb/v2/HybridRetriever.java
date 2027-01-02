package com.kaoyan.studio.modules.kb.v2;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 统一混合检索门面（方案 9.3 / 9.5 / 9.6）：关键词 + 向量 → RRF → 去重 → 权限下推 → retrievalId。
 *
 * <p>三条铁律：
 * ① 可见性、软删除与激活版本条件直接写进 SQL / 向量 filter，绝不先取全局 Top-K 再在 Java 里过滤；
 * ② 重建中的 BUILDING 版本块（revision_id != active_revision_id）一律不可见，旧激活版本持续可用；
 * ③ 每次检索落 studio_kb_retrieval 台账，[K1]…[Kn] 与 retrieval_item 一一对应，引用点击重新鉴权。</p>
 *
 * <p>向量不可用时明确返回 DEGRADED_LEXICAL；两路都不可用返回 UNAVAILABLE，绝不伪称完整混合检索。</p>
 */
@Service
public class HybridRetriever {

    /** 检索台账有效期：历史 AI 消息不能成为访问原文的长期旁路。 */
    public static final long RETRIEVAL_TTL_MS = 24 * 60 * 60 * 1000L;

    public record Request(String uid, String query, String scope, Long subsystemId, int limit,
                          boolean knowledgeEnabled, boolean hasReadPermission) {
    }

    public record Hit(long chunkId, long docId, Long revisionId, String contentHash, String docTitle,
                      String heading, String text, String snippet, String refType, String refId,
                      String refName, double score, int no) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("no", "K" + no);
            m.put("chunkId", chunkId);
            m.put("docId", docId);
            if (revisionId != null) m.put("revisionId", revisionId);
            m.put("docTitle", docTitle);
            m.put("heading", heading);
            m.put("snippet", snippet);
            m.put("refType", refType == null || refType.isBlank() ? "DOC" : refType);
            m.put("refId", refId);
            m.put("refName", refName);
            m.put("score", Math.round(score * 1000) / 1000.0);
            return m;
        }
    }

    public record Result(KnowledgeStatus status, String retrievalId, List<Hit> hits,
                         String vectorGateway, String degradation,
                         String strategyVersion, String embeddingModel, String embeddingFallback) {
        /** 兼容既有 5 参构造（检索策略/Embedding 注记缺省）。 */
        public Result(KnowledgeStatus status, String retrievalId, List<Hit> hits,
                      String vectorGateway, String degradation) {
            this(status, retrievalId, hits, vectorGateway, degradation, "hybrid-rrf-v1", null, null);
        }
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", status.name());
            m.put("retrievalId", retrievalId);
            m.put("vectorGateway", vectorGateway);
            if (strategyVersion != null) m.put("strategyVersion", strategyVersion);
            if (embeddingModel != null) m.put("embeddingModel", embeddingModel);
            if (degradation != null) m.put("degradation", degradation);
            if (embeddingFallback != null) m.put("embeddingFallback", embeddingFallback);
            m.put("total", hits.size());
            m.put("items", hits.stream().map(Hit::toMap).toList());
            return m;
        }
    }

    /** 可见性 SQL：公共 OR 本人 OR 被共享（切片 20），分享的文档 id 来自服务端 studio_kb_share，绝不信任客户端。 */
    private static String visibleSql(Set<Long> sharedDocIds) {
        StringBuilder sb = new StringBuilder(" d.status='READY' AND d.delete_state='NORMAL' "
                + "AND (d.scope_type='SYSTEM' OR d.uid=? ");
        if (sharedDocIds != null && !sharedDocIds.isEmpty()) {
            sb.append("OR d.id IN (").append(String.join(",", sharedDocIds.stream().map(String::valueOf).toList())).append(") ");
        }
        sb.append(") AND (c.revision_id IS NULL OR c.revision_id=d.active_revision_id) ");
        return sb.toString();
    }

    private final JdbcTemplate jdbc;
    private final VectorIndexGateway vector;
    private final EmbeddingService embedding;
    private com.kaoyan.studio.modules.ai.v2.AiRolloutService rolloutService;

    public HybridRetriever(JdbcTemplate jdbc, VectorIndexGateway vector, EmbeddingService embedding) {
        this.jdbc = jdbc;
        this.vector = vector;
        this.embedding = embedding;
    }

    /** 请求级检索策略/Embedding 灰度服务（可选 setter 注入，单测缺省走默认策略）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRolloutService(com.kaoyan.studio.modules.ai.v2.AiRolloutService rolloutService) {
        this.rolloutService = rolloutService;
    }

    public Result retrieve(Request req) {
        int lim = Math.min(50, Math.max(1, req.limit()));
        if (req.uid() == null || req.uid().isBlank() || !req.hasReadPermission()) {
            return new Result(KnowledgeStatus.NO_PERMISSION, null, List.of(), vector.name(), "缺少 kb:read 权限");
        }
        if (!req.knowledgeEnabled()) {
            return new Result(KnowledgeStatus.DISABLED, null, List.of(), vector.name(), "用户已关闭知识");
        }
        String q = req.query() == null ? "" : req.query().trim();
        if (q.isEmpty()) return new Result(KnowledgeStatus.NO_EVIDENCE, null, List.of(), vector.name(), null);

        // 请求级检索策略灰度：按 uid 稳定分桶或白名单命中金丝雀版本，否则走当前激活策略
        String strategyVersion = "hybrid-rrf-v1";
        int rrfK = RrfFusion.DEFAULT_K;
        double lexicalWeight = 1.0, semanticWeight = 1.0;
        int candidateMultiplier = 3;
        String embeddingModel = embedding.model();
        String embeddingFallback = null;
        if (rolloutService != null) {
            try {
                com.kaoyan.studio.modules.ai.v2.AiRolloutService.Decision d =
                        rolloutService.choose(com.kaoyan.studio.modules.ai.v2.AiRolloutService.DIM_RETRIEVAL, req.uid());
                strategyVersion = d.chosenVersion();
                Map<String, Object> cfg = d.config() == null ? Map.of() : d.config();
                rrfK = Math.max(1, Math.min(1000, intVal(cfg.get("rrfK"), RrfFusion.DEFAULT_K)));
                lexicalWeight = clampWeight(cfg.get("lexicalWeight"), 1.0);
                semanticWeight = clampWeight(cfg.get("semanticWeight"), 1.0);
                candidateMultiplier = Math.max(1, Math.min(10, intVal(cfg.get("candidateMultiplier"), 3)));
            } catch (Exception ignored) {
                strategyVersion = "hybrid-rrf-v1";
            }
            try {
                com.kaoyan.studio.modules.ai.v2.AiRolloutService.Decision ed =
                        rolloutService.choose(com.kaoyan.studio.modules.ai.v2.AiRolloutService.DIM_EMBEDDING, req.uid());
                Map<String, Object> ecfg = ed.config() == null ? Map.of() : ed.config();
                String want = ecfg.get("model") != null && !String.valueOf(ecfg.get("model")).isBlank()
                        ? String.valueOf(ecfg.get("model")).trim() : ed.chosenVersion();
                if (want != null && !want.isBlank() && !want.equals(embedding.model())) {
                    boolean indexed = activeModelRevisionCount(want) > 0;
                    if (indexed && embedding.supportsModel(want) && embedding.dimOfModel(want) == embedding.dim()) {
                        embeddingModel = want;
                    } else {
                        embeddingFallback = "Embedding 灰度版本 " + want + " 暂无同维度可用索引，回落当前索引模型 "
                                + embedding.model();
                    }
                }
            } catch (Exception ignored) {
                embeddingFallback = "Embedding 灰度解析失败，回落当前索引模型 " + embedding.model();
            }
        }

        Set<Long> sharedDocIds = new LinkedHashSet<>();
        try {
            sharedDocIds.addAll(com.kaoyan.studio.modules.kb.KbShareService.sharedDocIds(jdbc, req.uid()));
        } catch (Exception ignored) {
        }

        // 1) 关键词候选：权限、软删除、激活版本条件全部下推到 SQL
        int candidateLimit = lim * candidateMultiplier;
        List<Long> lexical = new ArrayList<>();
        boolean lexicalOk = true;
        try {
            lexical.addAll(lexicalCandidates(req, q, candidateLimit, sharedDocIds));
        } catch (Exception e) {
            lexicalOk = false;
        }

        // 2) 向量候选：只查激活版本；故障明确降级
        List<Long> semantic = new ArrayList<>();
        boolean vectorOk = false;
        String degradation = null;
        try {
            if (!vector.available()) {
                degradation = vector.name() + " 健康检查失败";
            } else {
                Set<Long> active = activeRevisions(embeddingModel);
                float[] qv = embeddingModel.equals(embedding.model())
                        ? embedding.embed(q) : embedding.embedVectorWithModel(embeddingModel, q);
                VectorIndexGateway.VectorQuery vq = new VectorIndexGateway.VectorQuery(
                        req.uid(), qv, req.subsystemId(), active, true, sharedDocIds);
                for (VectorIndexGateway.VectorHit h : vector.search(vq, candidateLimit)) semantic.add(h.chunkId());
                vectorOk = true;
            }
        } catch (Exception e) {
            degradation = vector.name() + " 检索失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }

        if (!lexicalOk && !vectorOk) {
            return new Result(KnowledgeStatus.UNAVAILABLE, null, List.of(), vector.name(),
                    "关键词与向量均不可用" + (degradation == null ? "" : "；" + degradation),
                    strategyVersion, embeddingModel, embeddingFallback);
        }

        // 3) RRF/加权 RRF 融合 + 去重，再按权限重取正文（防止任何一路混入越权 id）
        Map<Long, Double> fused = RrfFusion.fuseWeighted(lexical, semantic, rrfK, lexicalWeight, semanticWeight);
        List<Long> ordered = new ArrayList<>(fused.keySet());
        List<Hit> hits = loadHits(req, ordered, fused, q, lim, sharedDocIds);

        KnowledgeStatus status = !vectorOk ? KnowledgeStatus.DEGRADED_LEXICAL
                : hits.isEmpty() ? KnowledgeStatus.NO_EVIDENCE : KnowledgeStatus.READY;

        // 4) 落检索台账：retrievalId 与 [K1]… 一一对应
        String retrievalId;
        try {
            retrievalId = persistRetrieval(req, q, status, hits);
        } catch (Exception e) {
            return new Result(KnowledgeStatus.UNAVAILABLE, null, List.of(), vector.name(), "检索台账不可用",
                    strategyVersion, embeddingModel, embeddingFallback);
        }
        return new Result(status, retrievalId, hits, vector.name(), vectorOk ? null : degradation,
                strategyVersion, embeddingModel, embeddingFallback);
    }

    private int activeModelRevisionCount(String model) {
        try {
            Long n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_kb_document d JOIN studio_kb_document_revision r ON r.id=d.active_revision_id "
                            + "WHERE d.status='READY' AND d.delete_state='NORMAL' AND r.embedding_model=?",
                    Long.class, model);
            return n == null ? 0 : n.intValue();
        } catch (Exception e) {
            return 0;
        }
    }

    private static int intVal(Object o, int def) {
        return o instanceof Number n ? n.intValue() : (o instanceof String s && s.matches("-?\\d+") ? Integer.parseInt(s) : def);
    }

    private static double clampWeight(Object o, double def) {
        double v = o instanceof Number n ? n.doubleValue() : (o instanceof String s && s.matches("-?\\d+(\\.\\d+)?") ? Double.parseDouble(s) : def);
        if (!Double.isFinite(v)) return def;
        return Math.max(0.0, Math.min(10.0, v));
    }

    private List<Long> lexicalCandidates(Request req, String q, int lim, Set<Long> sharedDocIds) {
        String scopeCond = switch (req.scope() == null ? "all" : req.scope().toLowerCase()) {
            case "doc" -> " AND c.meta_json IS NULL ";
            case "question" -> " AND JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refType'))='QUESTION' ";
            case "note" -> " AND JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refType'))='NOTE' ";
            default -> "";
        };
        String subCond = req.subsystemId() == null ? "" : " AND d.subsystem_id=" + req.subsystemId() + " ";
        List<Long> ids = new ArrayList<>();
        if (q.length() >= 2) {
            try {
                for (Map<String, Object> r : jdbc.queryForList(
                        "SELECT c.id AS chunkId FROM studio_kb_chunk c JOIN studio_kb_document d ON d.id=c.doc_id "
                                + "WHERE " + visibleSql(sharedDocIds) + "AND MATCH(c.heading,c.text) AGAINST (? IN NATURAL LANGUAGE MODE)"
                                + scopeCond + subCond + " ORDER BY MATCH(c.heading,c.text) AGAINST (? IN NATURAL LANGUAGE MODE) DESC, c.id DESC LIMIT ?",
                        req.uid(), q, q, lim)) {
                    ids.add(((Number) r.get("chunkId")).longValue());
                }
            } catch (Exception ignored) {
                // 全文索引异常降级为 LIKE（不阻断对话）
            }
        }
        if (ids.isEmpty()) {
            String like = "%" + q + "%";
            for (Map<String, Object> r : jdbc.queryForList(
                    "SELECT c.id AS chunkId FROM studio_kb_chunk c JOIN studio_kb_document d ON d.id=c.doc_id "
                            + "WHERE " + visibleSql(sharedDocIds) + "AND (c.text LIKE ? OR c.heading LIKE ?)" + scopeCond + subCond
                            + " ORDER BY LENGTH(c.text) ASC, c.id DESC LIMIT ?",
                    req.uid(), like, like, lim)) {
                ids.add(((Number) r.get("chunkId")).longValue());
            }
        }
        return ids;
    }

    private Set<Long> activeRevisions() {
        return activeRevisions(null);
    }

    private Set<Long> activeRevisions(String modelFilter) {
        Set<Long> ids = new HashSet<>();
        boolean filter = modelFilter != null && !modelFilter.isBlank() && !modelFilter.equals(embedding.model());
        String sql = "SELECT DISTINCT d.active_revision_id AS rid FROM studio_kb_document d "
                + "JOIN studio_kb_document_revision r ON r.id=d.active_revision_id "
                + "WHERE d.active_revision_id IS NOT NULL AND d.delete_state='NORMAL' AND d.status='READY'"
                + (filter ? " AND r.embedding_model=?" : "");
        List<Map<String, Object>> rows = filter ? jdbc.queryForList(sql, modelFilter) : jdbc.queryForList(sql);
        for (Map<String, Object> r : rows) {
            Object v = r.get("rid");
            if (v != null) ids.add(v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v)));
        }
        return ids;
    }

    private List<Hit> loadHits(Request req, List<Long> ordered, Map<Long, Double> fused, String q, int lim, Set<Long> sharedDocIds) {
        if (ordered.isEmpty()) return List.of();
        String placeholders = String.join(",", ordered.stream().map(x -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(req.uid());
        args.addAll(ordered);
        Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT c.id AS chunkId, c.doc_id AS docId, c.revision_id AS revisionId, c.text_hash AS contentHash, "
                        + "c.heading, c.text, d.title AS docTitle, "
                        + "JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refType')) AS refType, "
                        + "JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refId')) AS refId, "
                        + "JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refName')) AS refName "
                        + "FROM studio_kb_chunk c JOIN studio_kb_document d ON d.id=c.doc_id "
                        + "WHERE " + visibleSql(sharedDocIds) + "AND c.id IN (" + placeholders + ")", args.toArray())) {
            byId.put(((Number) r.get("chunkId")).longValue(), r);
        }
        List<Hit> out = new ArrayList<>();
        int no = 1;
        for (Long id : ordered) {
            Map<String, Object> r = byId.get(id);
            if (r == null) continue; // 权限重检未通过，直接丢弃
            String text = r.get("text") == null ? "" : String.valueOf(r.get("text"));
            out.add(new Hit(id,
                    ((Number) r.get("docId")).longValue(),
                    r.get("revisionId") == null ? null : ((Number) r.get("revisionId")).longValue(),
                    r.get("contentHash") == null ? null : String.valueOf(r.get("contentHash")),
                    str(r.get("docTitle")), str(r.get("heading")), text, snippet(text, q),
                    str(r.get("refType")), r.get("refId") == null ? null : str(r.get("refId")),
                    r.get("refName") == null ? null : str(r.get("refName")),
                    fused.getOrDefault(id, 0.0), no++));
            if (out.size() >= lim) break;
        }
        return out;
    }

    private String persistRetrieval(Request req, String q, KnowledgeStatus status, List<Hit> hits) {
        String rid = UUID.randomUUID().toString().replace("-", "");
        jdbc.update("INSERT INTO studio_kb_retrieval(retrieval_id, uid, query_hash, status, expires_at) "
                        + "VALUES(?,?,?,?,DATE_ADD(NOW(3), INTERVAL 1 DAY))",
                rid, req.uid(), EmbeddingService.sha256(q), status.name());
        for (Hit h : hits) {
            jdbc.update("INSERT INTO studio_kb_retrieval_item(retrieval_id, no, chunk_id, doc_id, revision_id, content_hash) "
                    + "VALUES(?,?,?,?,?,?)", rid, h.no(), h.chunkId(), h.docId(), h.revisionId(), h.contentHash());
        }
        return rid;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String snippet(String text, String query) {
        String flat = text.replace("\n", " ").replaceAll("\\s+", " ").trim();
        if (flat.length() <= 160) return flat;
        int idx = -1;
        for (String term : query.split("\\s+")) {
            if (term.isBlank()) continue;
            idx = flat.indexOf(term);
            if (idx >= 0) break;
        }
        if (idx < 0) return flat.substring(0, 160) + "…";
        int from = Math.max(0, idx - 70);
        int to = Math.min(flat.length(), idx + 90);
        return (from > 0 ? "…" : "") + flat.substring(from, to) + (to < flat.length() ? "…" : "");
    }
}
