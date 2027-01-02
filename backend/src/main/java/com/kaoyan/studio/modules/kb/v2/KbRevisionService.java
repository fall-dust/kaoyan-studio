package com.kaoyan.studio.modules.kb.v2;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 不可变文档版本与原子激活（方案 9.2 / 9.4 / 9.7）。
 *
 * <p>唯一用户可见提交点：在一个 MySQL 事务里把 studio_kb_document.active_revision_id 切到 READY 版本。
 * 分块与向量只写未激活版本；构建前/中/激活前崩溃都保持完整旧版本；
 * 激活后 ACK 前崩溃由 {@code activate()} 的 ACTIVE 幂等分支覆盖，不产生第二个有效版本。</p>
 *
 * <p>版本幂等键 = docId + contentHash + parserVersion + chunkerVersion + embeddingModel，
 * 由 uk_kbrev_build 保证重复 Worker 不会创建第二个有效版本。</p>
 */
@Service
public class KbRevisionService {

    public static final String PARSER_VERSION = "parse-v1";
    public static final String CHUNKER_VERSION = "chunk-v1";
    /** 旧版本保留宽限期：覆盖最长查询超时后再物理清理。 */
    public static final long RETIRE_GRACE_MS = 30 * 60 * 1000L;
    /** 普通删除 7 天可恢复。 */
    public static final int DELETE_RECOVER_DAYS = 7;

    public record Revision(long id, long docId, int revisionNo, String contentHash, String state,
                           String buildKey, int chunkCount, int vectorCount) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("docId", docId);
            m.put("revisionNo", revisionNo);
            m.put("contentHash", contentHash);
            m.put("state", state);
            m.put("buildKey", buildKey);
            m.put("chunkCount", chunkCount);
            m.put("vectorCount", vectorCount);
            return m;
        }
    }

    public record Activation(boolean activated, long revisionId, long docId, String reason) {
    }

    private final JdbcTemplate jdbc;
    private final VectorIndexGateway vector;

    public KbRevisionService(JdbcTemplate jdbc, VectorIndexGateway vector) {
        this.jdbc = jdbc;
        this.vector = vector;
    }

    public static String buildKey(long docId, String contentHash, String embeddingModel) {
        return EmbeddingService.sha256(docId + "|" + contentHash + "|" + PARSER_VERSION + "|"
                + CHUNKER_VERSION + "|" + embeddingModel);
    }

    /** 幂等创建（或复用）BUILDING 版本；并发重复 Worker 只会拿到同一个版本。 */
    public Revision begin(long docId, String contentHash, String embeddingModel) {
        String key = buildKey(docId, contentHash, embeddingModel);
        List<Map<String, Object>> exist = jdbc.queryForList(
                "SELECT * FROM studio_kb_document_revision WHERE build_key=?", key);
        if (!exist.isEmpty()) return toRevision(exist.get(0));
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(revision_no),0) FROM studio_kb_document_revision WHERE doc_id=?",
                Integer.class, docId);
        try {
            jdbc.update("INSERT INTO studio_kb_document_revision(doc_id, revision_no, content_hash, "
                            + "parser_version, chunker_version, embedding_model, state, build_key) "
                            + "VALUES(?,?,?,?,?,?,'BUILDING',?)",
                    docId, (max == null ? 0 : max) + 1, contentHash, PARSER_VERSION, CHUNKER_VERSION,
                    embeddingModel, key);
        } catch (DuplicateKeyException ignored) {
            // 并发下另一个 Worker 已创建，复用即可
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_kb_document_revision WHERE build_key=?", key);
        if (rows.isEmpty()) throw new IllegalStateException("版本幂等键写入失败");
        return toRevision(rows.get(0));
    }

    /**
     * 校验分块数、向量数、哈希与定位信息后标记 READY。
     * 向量未写全（Qdrant 部分写入 / Embedding 故障）时拒绝 READY，旧版本持续可用。
     */
    public boolean markReady(long revisionId, int chunkCount, int vectorCount) {
        if (chunkCount <= 0 || vectorCount < chunkCount) return false;
        List<Map<String, Object>> hashes = jdbc.queryForList(
                "SELECT chunk_key, text_hash FROM studio_kb_chunk WHERE revision_id=? ORDER BY chunk_key", revisionId);
        if (hashes.size() != chunkCount) return false;
        StringBuilder sb = new StringBuilder(chunkCount).append("|").append(vectorCount);
        for (Map<String, Object> h : hashes) {
            if (h.get("chunk_key") == null || h.get("text_hash") == null) return false;
            sb.append("|").append(h.get("chunk_key")).append(":").append(h.get("text_hash"));
        }
        String checksum = EmbeddingService.sha256(sb.toString());
        return jdbc.update("UPDATE studio_kb_document_revision SET state='READY', chunk_count=?, "
                        + "vector_count=?, checksum=? WHERE id=? AND state='BUILDING'",
                chunkCount, vectorCount, checksum, revisionId) == 1;
    }

    /** 原子激活：切换 active_revision_id 与版本状态在同一事务内，旧版本转 RETIRED（不立即物理删）。 */
    @Transactional
    public Activation activate(long revisionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_kb_document_revision WHERE id=?", revisionId);
        if (rows.isEmpty()) return new Activation(false, revisionId, 0, "版本不存在");
        Revision rev = toRevision(rows.get(0));
        if ("ACTIVE".equals(rev.state())) {
            return new Activation(false, rev.id(), rev.docId(), "已激活，无需重复提交");
        }
        if (!"READY".equals(rev.state())) {
            return new Activation(false, rev.id(), rev.docId(), "版本尚未 READY，不激活");
        }
        List<Map<String, Object>> docs = jdbc.queryForList(
                "SELECT id, delete_state FROM studio_kb_document WHERE id=?", rev.docId());
        if (docs.isEmpty() || "DELETED".equals(String.valueOf(docs.get(0).get("delete_state")))) {
            return new Activation(false, rev.id(), rev.docId(), "文档已删除，不激活");
        }
        jdbc.update("UPDATE studio_kb_document_revision SET state='RETIRED', retired_at=NOW(3) "
                + "WHERE doc_id=? AND state='ACTIVE'", rev.docId());
        // 唯一用户可见提交点（同步 chunk_count 为激活版本实际块数，避免列表/概览展示 V1 旧分块计数）
        jdbc.update("UPDATE studio_kb_document SET active_revision_id=?, status='READY', chunk_count=?, error_msg=NULL "
                + "WHERE id=? AND (active_revision_id IS NULL OR active_revision_id<>?)",
                rev.id(), rev.chunkCount(), rev.docId(), rev.id());
        // 激活后不再需要 V1 写入路径的历史遗留块：同一事务内清掉，避免新旧两版内容重复出现在检索里
        jdbc.update("DELETE FROM studio_kb_chunk WHERE doc_id=? AND revision_id IS NULL", rev.docId());
        jdbc.update("UPDATE studio_kb_document_revision SET state='ACTIVE', activated_at=NOW(3) "
                + "WHERE id=? AND state='READY'", rev.id());
        return new Activation(true, rev.id(), rev.docId(), null);
    }

    /** 旧版本宽限清理：只对 RETIRED 且超过宽限期的版本删块与向量。 */
    public int purgeRetired(int maxRevisions) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM studio_kb_document_revision WHERE state='RETIRED' "
                        + "AND retired_at IS NOT NULL AND retired_at < DATE_SUB(NOW(3), INTERVAL ? SECOND) "
                        + "ORDER BY retired_at LIMIT ?", RETIRE_GRACE_MS / 1000, Math.max(1, maxRevisions));
        int n = 0;
        for (Map<String, Object> r : rows) {
            long id = num(r.get("id"));
            jdbc.update("DELETE FROM studio_kb_chunk WHERE revision_id=?", id);
            vector.deleteRevision(id);
            jdbc.update("DELETE FROM studio_kb_document_revision WHERE id=?", id);
            n++;
        }
        return n;
    }

    // ==================== 删除 / 撤回 / 恢复（方案 9.7） ====================

    /** 普通删除：立即对新检索不可见（不等向量物理删除），7 天内可恢复。 */
    public void softDelete(long docId) {
        jdbc.update("UPDATE studio_kb_document SET delete_state='DELETED', deleted_at=NOW(3), "
                + "purge_at=DATE_ADD(NOW(3), INTERVAL ? DAY) WHERE id=?", DELETE_RECOVER_DAYS, docId);
        vector.deleteDoc(docId);
    }

    /** 恢复：重新激活已校验版本；无激活版本时返回 false，由调用方触发重建。 */
    public boolean restore(long docId) {
        jdbc.update("UPDATE studio_kb_document SET delete_state='NORMAL', deleted_at=NULL, purge_at=NULL WHERE id=?", docId);
        Integer active = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_kb_document_revision r JOIN studio_kb_document d "
                        + "ON d.active_revision_id=r.id WHERE d.id=? AND r.state='ACTIVE'", Integer.class, docId);
        return active != null && active > 0;
    }

    /** 到期彻底删除：MySQL、向量派生存储、任务、台账与派生引用一并清理。 */
    @Transactional
    public int purgeDeleted(int maxDocs) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM studio_kb_document WHERE delete_state='DELETED' "
                        + "AND purge_at IS NOT NULL AND purge_at<=NOW(3) ORDER BY purge_at LIMIT ?", Math.max(1, maxDocs));
        int n = 0;
        for (Map<String, Object> r : rows) {
            long docId = num(r.get("id"));
            vector.deleteDoc(docId);
            jdbc.update("DELETE FROM studio_kb_retrieval_item WHERE doc_id=?", docId);
            jdbc.update("DELETE FROM studio_kb_vector WHERE doc_id=?", docId);
            jdbc.update("DELETE FROM studio_kb_chunk WHERE doc_id=?", docId);
            jdbc.update("DELETE FROM studio_kb_document_revision WHERE doc_id=?", docId);
            jdbc.update("DELETE FROM studio_kb_index_job WHERE doc_id=?", docId);
            jdbc.update("DELETE FROM studio_kb_outbox WHERE doc_id=?", docId);
            jdbc.update("UPDATE studio_kb_source SET doc_id=NULL WHERE doc_id=?", docId);
            jdbc.update("DELETE FROM studio_kb_document WHERE id=?", docId);
            n++;
        }
        return n;
    }

    public Revision require(long revisionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_kb_document_revision WHERE id=?", revisionId);
        if (rows.isEmpty()) throw new IllegalArgumentException("版本不存在");
        return toRevision(rows.get(0));
    }

    private static Revision toRevision(Map<String, Object> r) {
        return new Revision(num(r.get("id")), num(r.get("doc_id")),
                r.get("revision_no") instanceof Number x ? x.intValue() : Integer.parseInt(String.valueOf(r.get("revision_no"))),
                String.valueOf(r.get("content_hash")), String.valueOf(r.get("state")),
                String.valueOf(r.get("build_key")),
                r.get("chunk_count") instanceof Number x ? x.intValue() : 0,
                r.get("vector_count") instanceof Number x ? x.intValue() : 0);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
