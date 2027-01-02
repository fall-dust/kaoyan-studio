package com.kaoyan.studio.modules.kb.v2;

import com.kaoyan.studio.common.BizException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 引用重新鉴权（方案 9.3 第 4 条 / 9.7）：历史 AI 消息里的 [K1] 不能成为访问原文的旁路。
 *
 * <p>入口只接受 {@code (当前 uid, retrievalId, 编号)}，绝不接受客户端传来的 docId / chunkId；
 * 打开引用时重新校验台账归属与有效期、文档软删除与可见性、块是否仍属激活版本、内容哈希是否变化。</p>
 */
@Service
public class KbCitationService {

    public record Reference(int no, long chunkId, long docId, Long revisionId, String docTitle,
                            String heading, String text, String contentHash) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("no", "K" + no);
            m.put("chunkId", chunkId);
            m.put("docId", docId);
            m.put("docTitle", docTitle);
            m.put("heading", heading);
            m.put("text", text);
            m.put("contentHash", contentHash);
            return m;
        }
    }

    private final JdbcTemplate jdbc;

    public KbCitationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Reference open(String uid, String retrievalId, int no) {
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        if (retrievalId == null || retrievalId.isBlank() || no < 1) throw new BizException(400, "引用编号无效");

        List<Map<String, Object>> ledger = jdbc.queryForList(
                "SELECT uid, status, expires_at FROM studio_kb_retrieval WHERE retrieval_id=?", retrievalId);
        if (ledger.isEmpty()) throw new BizException(403, "引用不存在或已过期");
        Map<String, Object> l = ledger.get(0);
        if (!Objects.equals(String.valueOf(l.get("uid")), uid)) throw new BizException(403, "无权访问他人的检索引用");
        if (l.get("expires_at") != null) {
            Long remain = jdbc.queryForObject(
                    "SELECT TIMESTAMPDIFF(SECOND, NOW(3), ?)", Long.class, l.get("expires_at"));
            if (remain != null && remain <= 0) throw new BizException(403, "引用已过期，请重新检索");
        }

        List<Map<String, Object>> items = jdbc.queryForList(
                "SELECT chunk_id, doc_id, revision_id, content_hash FROM studio_kb_retrieval_item "
                        + "WHERE retrieval_id=? AND no=?", retrievalId, no);
        if (items.isEmpty()) throw new BizException(404, "该检索结果中没有此编号");
        Map<String, Object> it = items.get(0);
        long chunkId = num(it.get("chunk_id"));
        long docId = num(it.get("doc_id"));
        Long rev = it.get("revision_id") == null ? null : num(it.get("revision_id"));
        String hash = it.get("content_hash") == null ? null : String.valueOf(it.get("content_hash"));

        List<Map<String, Object>> docs = jdbc.queryForList(
                "SELECT id, uid, scope_type, status, delete_state, active_revision_id, title "
                        + "FROM studio_kb_document WHERE id=?", docId);
        if (docs.isEmpty()) throw new BizException(403, "引用来源已不存在");
        Map<String, Object> d = docs.get(0);
        if (!"NORMAL".equals(String.valueOf(d.get("delete_state")))
                || !"READY".equals(String.valueOf(d.get("status")))) {
            throw new BizException(403, "引用来源已下架或删除");
        }
        boolean isPublic = "SYSTEM".equals(String.valueOf(d.get("scope_type")));
        boolean isOwner = Objects.equals(d.get("uid") == null ? null : String.valueOf(d.get("uid")), uid);
        if (!isPublic && !isOwner && !com.kaoyan.studio.modules.kb.KbShareService.sharedDocIds(jdbc, uid).contains(docId)) {
            throw new BizException(403, "无权访问他人的知识文档（所有者未向你共享）");
        }
        // 历史检索台账不因共享撤销而继续放行：每次打开引用都按当前共享关系重新鉴权
        Object active = d.get("active_revision_id");
        Long activeRev = active == null ? null : num(active);
        if (rev != null && !Objects.equals(rev, activeRev)) {
            throw new BizException(403, "引用指向的版本已不再是激活版本，请重新检索");
        }

        List<Map<String, Object>> chunks = jdbc.queryForList(
                "SELECT c.id, c.heading, c.text, c.revision_id, c.text_hash FROM studio_kb_chunk c "
                        + "WHERE c.id=? AND c.doc_id=?", chunkId, docId);
        if (chunks.isEmpty()) throw new BizException(403, "引用分块已不存在");
        Map<String, Object> c = chunks.get(0);
        Object chunkRev = c.get("revision_id");
        if (chunkRev != null && !Objects.equals(num(chunkRev), activeRev)) {
            throw new BizException(403, "引用分块不属于当前激活版本");
        }
        String actualHash = c.get("text_hash") == null ? null : String.valueOf(c.get("text_hash"));
        if (hash != null && actualHash != null && !Objects.equals(hash, actualHash)) {
            throw new BizException(403, "引用内容已变更，请重新检索");
        }
        return new Reference(no, chunkId, docId, rev,
                d.get("title") == null ? "" : String.valueOf(d.get("title")),
                c.get("heading") == null ? "" : String.valueOf(c.get("heading")),
                c.get("text") == null ? "" : String.valueOf(c.get("text")),
                actualHash);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
