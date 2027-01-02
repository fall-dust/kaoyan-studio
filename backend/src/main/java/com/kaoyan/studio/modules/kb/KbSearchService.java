package com.kaoyan.studio.modules.kb;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识检索：一期使用 MySQL 全文索引（ngram）自然语言模式 + LIKE 兜底。
 * 铁律「越权不检索」：可见性条件直接写进 SQL（公共文档或本人文档），不做检索后过滤。
 */
@Service
public class KbSearchService {

    public record Hit(long chunkId, long docId, String docTitle, String heading, String text, String snippet,
                      String refType, String refId, String refName, double score) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("chunkId", chunkId);
            m.put("docId", docId);
            m.put("docTitle", docTitle);
            m.put("heading", heading);
            m.put("snippet", snippet);
            m.put("refType", refType == null || refType.isBlank() ? "DOC" : refType);
            m.put("refId", refId);
            m.put("refName", refName);
            m.put("score", Math.round(score * 100) / 100.0);
            return m;
        }
    }

    private final JdbcTemplate jdbc;

    public KbSearchService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param query   检索词
     * @param scope   all / doc / question / note
     * @param limit   返回条数上限
     */
    public List<Hit> search(String query, String scope, Long subsystemId, int limit) {
        String uid = CurrentUser.uidOrNull();
        if (uid == null) throw new BizException(401, "请先登录");
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return List.of();
        int lim = Math.min(50, Math.max(1, limit));
        java.util.Set<Long> sharedIds = KbShareService.sharedDocIds(jdbc, uid);
        String sharedIn = sharedIds.isEmpty() ? "" : " OR d.id IN (" + String.join(",", sharedIds.stream().map(String::valueOf).toList()) + ") ";

        String scopeCond = switch (scope == null ? "all" : scope.toLowerCase()) {
            case "doc" -> " AND c.meta_json IS NULL ";
            case "question" -> " AND JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refType'))='QUESTION' ";
            case "note" -> " AND JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refType'))='NOTE' ";
            default -> "";
        };
        String subCond = subsystemId == null ? "" : " AND d.subsystem_id=" + subsystemId + " ";

        List<Hit> hits = new ArrayList<>();
        if (q.length() >= 2) {
            try {
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT c.id AS chunkId, c.doc_id AS docId, c.heading, c.text, d.title AS docTitle, " +
                                "MATCH(c.heading, c.text) AGAINST (? IN NATURAL LANGUAGE MODE) AS score, " +
                                "JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refType')) AS refType, " +
                                "JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refId')) AS refId, " +
                                "JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refName')) AS refName " +
                                "FROM studio_kb_chunk c JOIN studio_kb_document d ON d.id=c.doc_id " +
                                "WHERE d.status='READY' AND d.delete_state='NORMAL' AND (d.scope_type='SYSTEM' OR d.uid=?" + sharedIn + ") " +
                                "AND (c.revision_id IS NULL OR c.revision_id=d.active_revision_id) " +
                                "AND MATCH(c.heading, c.text) AGAINST (? IN NATURAL LANGUAGE MODE)" +
                                scopeCond + subCond +
                                " ORDER BY score DESC, c.id DESC LIMIT ?",
                        q, uid, q, lim);
                for (Map<String, Object> r : rows) hits.add(toHit(r, q));
            } catch (Exception ignored) {
                // 全文索引异常降级为 LIKE（不阻断对话）
            }
        }
        if (hits.isEmpty()) {
            String like = "%" + q + "%";
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT c.id AS chunkId, c.doc_id AS docId, c.heading, c.text, d.title AS docTitle, 0 AS score, " +
                            "JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refType')) AS refType, " +
                            "JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refId')) AS refId, " +
                            "JSON_UNQUOTE(JSON_EXTRACT(c.meta_json,'$.refName')) AS refName " +
                            "FROM studio_kb_chunk c JOIN studio_kb_document d ON d.id=c.doc_id " +
                            "WHERE d.status='READY' AND d.delete_state='NORMAL' AND (d.scope_type='SYSTEM' OR d.uid=?" + sharedIn + ") " +
                                "AND (c.revision_id IS NULL OR c.revision_id=d.active_revision_id) " +
                            "AND (c.text LIKE ? OR c.heading LIKE ?)" + scopeCond + subCond +
                            " ORDER BY LENGTH(c.text) ASC, c.id DESC LIMIT ?",
                    uid, like, like, lim);
            for (Map<String, Object> r : rows) hits.add(toHit(r, q));
        }
        return hits;
    }

    private Hit toHit(Map<String, Object> r, String query) {
        String text = r.get("text") == null ? "" : String.valueOf(r.get("text"));
        String heading = r.get("heading") == null ? "" : String.valueOf(r.get("heading"));
        double score = r.get("score") == null ? 0 : ((Number) r.get("score")).doubleValue();
        return new Hit(
                ((Number) r.get("chunkId")).longValue(),
                ((Number) r.get("docId")).longValue(),
                r.get("docTitle") == null ? "" : String.valueOf(r.get("docTitle")),
                heading,
                text,
                snippet(text, query),
                r.get("refType") == null ? null : String.valueOf(r.get("refType")),
                r.get("refId") == null ? null : String.valueOf(r.get("refId")),
                r.get("refName") == null ? null : String.valueOf(r.get("refName")),
                score);
    }

    /** 命中片段高亮上下文：按查询词定位，截取前后各 70 字。 */
    private String snippet(String text, String query) {
        String flat = text.replace("\n", " ").replaceAll("\\s+", " ").trim();
        if (flat.length() <= 160) return flat;
        int idx = -1;
        String[] terms = query.split("\\s+");
        for (String term : terms) {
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
