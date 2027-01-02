package com.kaoyan.studio.modules.kb.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 单机可恢复阶段的默认向量索引：MySQL 派生表 studio_kb_vector（Qdrant point 的可替换实现）。
 *
 * <p>权限与激活版本条件写在 SQL 里（方案 9.3 第 2/3 条）：
 * 只查 {@code scope_type='SYSTEM' OR (uid=当前用户 AND scope_type='USER')}，
 * 且 revision_id 必须属于本次下发的激活版本集合；激活集合为空直接返回空，绝不查全局 Top-K。</p>
 */
public class LocalVectorIndexGateway implements VectorIndexGateway {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();

    public LocalVectorIndexGateway(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String name() {
        return "local-mysql";
    }

    @Override
    public boolean available() {
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public List<VectorHit> search(VectorQuery q, int limit) throws VectorUnavailableException {
        if (q.activeRevisionIds() == null || q.activeRevisionIds().isEmpty()) return List.of();
        String placeholders = String.join(",", q.activeRevisionIds().stream().map(x -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(q.uid());
        args.addAll(q.activeRevisionIds());
        if (q.subsystemId() != null) args.add(q.subsystemId());
        String sharedIn = "";
        if (q.sharedDocIds() != null && !q.sharedDocIds().isEmpty()) {
            sharedIn = " OR v.doc_id IN (" + String.join(",", q.sharedDocIds().stream().map(String::valueOf).toList()) + ") ";
        }
        String sql = "SELECT v.chunk_id AS chunkId, v.doc_id AS docId, v.revision_id AS revisionId, "
                + "v.uid AS uid, v.scope_type AS scopeType, v.vec_json AS vec, "
                + "d.subsystem_id AS subsystemId "
                + "FROM studio_kb_vector v JOIN studio_kb_document d ON d.id=v.doc_id "
                + "WHERE (v.scope_type='SYSTEM' OR (v.uid=? AND v.scope_type='USER')" + sharedIn + ") "
                + "AND v.revision_id IN (" + placeholders + ") "
                + "AND d.delete_state='NORMAL' "
                + (q.subsystemId() == null ? "" : "AND d.subsystem_id=? ");
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(sql, args.toArray());
        } catch (Exception e) {
            throw new VectorUnavailableException("本地向量索引不可用");
        }
        List<VectorHit> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            float[] vec = readVec(r.get("vec"));
            double score = EmbeddingService.cosine(q.vector(), vec);
            if (score <= 0) continue;
            out.add(new VectorHit(num(r.get("chunkId")), num(r.get("docId")), numOrNull(r.get("revisionId")),
                    r.get("uid") == null ? null : String.valueOf(r.get("uid")),
                    String.valueOf(r.get("scopeType")), score));
        }
        out.sort(Comparator.comparingDouble(VectorHit::score).reversed());
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    @Override
    public void upsert(List<VectorPoint> points) throws VectorUnavailableException {
        for (VectorPoint p : points) {
            try {
                jdbc.update("INSERT INTO studio_kb_vector(chunk_id, revision_id, doc_id, uid, scope_type, "
                                + "source_type, subject_code, embedding_model, dim, vec_json) "
                                + "VALUES(?,?,?,?,?,?,?,?,?,?) "
                                + "ON DUPLICATE KEY UPDATE vec_json=VALUES(vec_json), embedding_model=VALUES(embedding_model), dim=VALUES(dim)",
                        p.chunkId(), p.revisionId(), p.docId(), p.uid(), p.scopeType(),
                        p.sourceType(), p.subjectCode(), p.embeddingModel(), p.vector().length,
                        mapper.writeValueAsString(p.vector()));
            } catch (Exception e) {
                throw new VectorUnavailableException("写入本地向量失败");
            }
        }
    }

    @Override
    public void deleteRevision(long revisionId) {
        jdbc.update("DELETE FROM studio_kb_vector WHERE revision_id=?", revisionId);
    }

    @Override
    public void deleteDoc(long docId) {
        jdbc.update("DELETE FROM studio_kb_vector WHERE doc_id=?", docId);
    }

    private float[] readVec(Object raw) {
        if (raw == null) return new float[0];
        try {
            return mapper.readValue(String.valueOf(raw), float[].class);
        } catch (Exception e) {
            return new float[0];
        }
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }

    private static Long numOrNull(Object o) {
        return o == null ? null : num(o);
    }
}
