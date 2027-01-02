package com.kaoyan.studio.modules.kb;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import com.kaoyan.studio.modules.kb.v2.KbOutboxService;
import com.kaoyan.studio.modules.kb.v2.KbRevisionService;
import com.kaoyan.studio.security.PermissionCatalog;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识库多用户协同（V93）：细粒度共享授权（指定用户 / 指定角色，只读或可写）+ 公共知识发布审核。
 *
 * <p>权限不变量：只有文档所有者能管理共享与申请公开；共享只影响读写入口与检索可见性，
 * 不会修改文档所有权；公共发布必须经 content:write / system:admin 审核通过才把 scope_type 改为 SYSTEM。</p>
 */
@Service
public class KbShareService {

    private final JdbcTemplate jdbc;
    private final KbOutboxService outbox;
    private final EmbeddingService embedding;

    public KbShareService(JdbcTemplate jdbc, KbOutboxService outbox, EmbeddingService embedding) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.embedding = embedding;
    }

    // ==================== 可见性助手（所有检索/列表共用同一套口径） ====================

    /**
     * 当前用户被共享到的文档 id 集合（直接授权给用户，或授权给该用户所属角色）。
     * 查询失败时返回空集（不阻断检索，而非放宽权限）。
     */
    public static Set<Long> sharedDocIds(JdbcTemplate jdbc, String uid) {
        Set<Long> out = new LinkedHashSet<>();
        if (uid == null || uid.isBlank()) return out;
        try {
            List<Long> ids = jdbc.queryForList(
                    "SELECT DISTINCT s.doc_id FROM studio_kb_share s WHERE "
                            + "(s.grantee_type='USER' AND s.grantee_id=?) OR "
                            + "(s.grantee_type='ROLE' AND s.grantee_id IN ("
                            + "SELECT r.code FROM studio_sys_role r JOIN studio_sys_user_role ur ON ur.role_id=r.id WHERE ur.user_id=?))",
                    Long.class, uid, uid);
            if (ids != null) out.addAll(ids);
        } catch (Exception ignored) {
            // 共享表不可用（如迁移未完成）时视为无共享
        }
        return out;
    }

    /** 共享写权限文档 id 集合（WRITE 共享；供 KbService 写入口判断）。 */
    public static Set<Long> writableSharedDocIds(JdbcTemplate jdbc, String uid) {
        Set<Long> out = new LinkedHashSet<>();
        if (uid == null || uid.isBlank()) return out;
        try {
            List<Long> ids = jdbc.queryForList(
                    "SELECT DISTINCT s.doc_id FROM studio_kb_share s WHERE s.permission='WRITE' AND ("
                            + "(s.grantee_type='USER' AND s.grantee_id=?) OR "
                            + "(s.grantee_type='ROLE' AND s.grantee_id IN ("
                            + "SELECT r.code FROM studio_sys_role r JOIN studio_sys_user_role ur ON ur.role_id=r.id WHERE ur.user_id=?)))",
                    Long.class, uid, uid);
            if (ids != null) out.addAll(ids);
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String uid() {
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        return uid;
    }

    private static boolean hasPerm(String code) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> code.equals(a.getAuthority()));
    }

    // ==================== 共享授权 ====================

    private Map<String, Object> requireOwnedDoc(long docId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_kb_document WHERE id=?", docId);
        if (rows.isEmpty() || "DELETED".equals(String.valueOf(rows.get(0).get("delete_state")))) {
            throw new BizException(404, "文档不存在或已删除");
        }
        Map<String, Object> doc = rows.get(0);
        if (!uid().equals(doc.get("uid") == null ? null : String.valueOf(doc.get("uid")))) {
            throw new BizException(403, "只有文档所有者可以管理共享与申请公开");
        }
        return doc;
    }

    public List<Map<String, Object>> listShares(long docId) {
        requireOwnedDoc(docId);
        return jdbc.queryForList(
                "SELECT s.id, s.grantee_type AS granteeType, s.grantee_id AS granteeId, s.permission, "
                        + "s.created_at AS createdAt, "
                        + "CASE WHEN s.grantee_type='USER' THEN COALESCE(u.display_name, u.username, s.grantee_id) "
                        + "     ELSE COALESCE(r.name, s.grantee_id) END AS granteeName "
                        + "FROM studio_kb_share s "
                        + "LEFT JOIN studio_sys_user u ON s.grantee_type='USER' AND u.id=s.grantee_id "
                        + "LEFT JOIN studio_sys_role r ON s.grantee_type='ROLE' AND r.code=s.grantee_id "
                        + "WHERE s.doc_id=? ORDER BY s.id", docId);
    }

    @Transactional
    public List<Map<String, Object>> addShare(long docId, Map<String, Object> body) {
        requireOwnedDoc(docId);
        String operator = uid();
        String type = body == null || body.get("granteeType") == null ? "USER"
                : String.valueOf(body.get("granteeType")).trim().toUpperCase();
        if (!"USER".equals(type) && !"ROLE".equals(type)) throw new BizException(400, "授权对象类型只支持 USER 或 ROLE");
        String permission = body == null || body.get("permission") == null ? "READ"
                : String.valueOf(body.get("permission")).trim().toUpperCase();
        if (!"READ".equals(permission) && !"WRITE".equals(permission)) throw new BizException(400, "共享权限只支持 READ 或 WRITE");
        String raw = body == null || body.get("granteeId") == null ? "" : String.valueOf(body.get("granteeId")).trim();
        if (raw.isBlank() && body != null && body.get("username") != null) raw = String.valueOf(body.get("username")).trim();
        if (raw.isBlank()) throw new BizException(400, "请选择要共享的用户或角色");

        String granteeId;
        if ("USER".equals(type)) {
            List<String> ids = jdbc.queryForList(
                    "SELECT id FROM studio_sys_user WHERE id=? OR username=? LIMIT 1", String.class, raw, raw);
            if (ids.isEmpty()) throw new BizException(400, "用户不存在：" + raw);
            granteeId = ids.get(0);
            if (operator.equals(granteeId)) throw new BizException(400, "不需要把自己的文档共享给自己");
        } else {
            List<String> codes = jdbc.queryForList("SELECT code FROM studio_sys_role WHERE code=? LIMIT 1", String.class, raw);
            if (codes.isEmpty()) throw new BizException(400, "角色不存在：" + raw);
            granteeId = codes.get(0);
        }
        jdbc.update("INSERT INTO studio_kb_share(doc_id, grantee_type, grantee_id, permission, created_by) "
                        + "VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE permission=VALUES(permission), "
                        + "created_by=VALUES(created_by), created_at=CURRENT_TIMESTAMP(3)",
                docId, type, granteeId, permission, operator);
        return listShares(docId);
    }

    @Transactional
    public List<Map<String, Object>> removeShare(long docId, long shareId) {
        requireOwnedDoc(docId);
        int n = jdbc.update("DELETE FROM studio_kb_share WHERE id=? AND doc_id=?", shareId, docId);
        if (n == 0) throw new BizException(404, "共享记录不存在");
        return listShares(docId);
    }

    /** 共享弹窗的可选用户与角色（只暴露展示所需的非敏感字段）。 */
    public Map<String, Object> options() {
        uid();
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> roles;
        List<Map<String, Object>> users;
        try {
            roles = jdbc.queryForList("SELECT code, name FROM studio_sys_role ORDER BY sort_order, id");
        } catch (Exception e) {
            roles = List.of();
        }
        try {
            users = jdbc.queryForList(
                    "SELECT id AS uid, username, display_name AS displayName FROM studio_sys_user WHERE status='ACTIVE' ORDER BY username LIMIT 500");
        } catch (Exception e) {
            users = List.of();
        }
        out.put("roles", roles);
        out.put("users", users);
        return out;
    }

    // ==================== 公共知识发布审核 ====================

    public Map<String, Object> requestPublish(long docId, Map<String, Object> body) {
        Map<String, Object> doc = requireOwnedDoc(docId);
        if ("SYSTEM".equals(String.valueOf(doc.get("scope_type")))) throw new BizException(400, "该文档已经是公共知识");
        List<Map<String, Object>> pending = jdbc.queryForList(
                "SELECT id FROM studio_kb_publish_request WHERE doc_id=? AND state='PENDING' LIMIT 1", docId);
        if (!pending.isEmpty()) throw new BizException(400, "该文档已有待审核的公开申请");
        String note = body == null || body.get("note") == null ? "" : String.valueOf(body.get("note")).trim();
        if (note.length() > 500) note = note.substring(0, 500);
        jdbc.update("INSERT INTO studio_kb_publish_request(doc_id, requested_by, note) VALUES(?,?,?)",
                docId, uid(), note);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("docId", docId);
        out.put("state", "PENDING");
        return out;
    }

    public List<Map<String, Object>> listPublishRequests(String state) {
        requireReviewer();
        String st = state == null || state.isBlank() ? "PENDING" : state.trim().toUpperCase();
        if (List.of("PENDING", "APPROVED", "REJECTED", "ALL").indexOf(st) < 0) throw new BizException(400, "不支持的审核状态");
        String where = "ALL".equals(st) ? "" : " WHERE p.state=? ";
        List<Object> args = new ArrayList<>();
        if (!"ALL".equals(st)) args.add(st);
        return jdbc.queryForList(
                "SELECT p.id, p.doc_id AS docId, d.title AS docTitle, p.requested_by AS requestedBy, "
                        + "COALESCE(u.display_name, u.username, p.requested_by) AS requesterName, "
                        + "p.note, p.state, p.reviewed_by AS reviewedBy, "
                        + "COALESCE(rv.display_name, rv.username, p.reviewed_by) AS reviewerName, "
                        + "p.review_note AS reviewNote, p.created_at AS createdAt, p.reviewed_at AS reviewedAt "
                        + "FROM studio_kb_publish_request p "
                        + "LEFT JOIN studio_kb_document d ON d.id=p.doc_id "
                        + "LEFT JOIN studio_sys_user u ON u.id=p.requested_by "
                        + "LEFT JOIN studio_sys_user rv ON rv.id=p.reviewed_by "
                        + where + "ORDER BY p.id DESC LIMIT 100", args.toArray());
    }

    private static void requireReviewer() {
        if (!hasPerm(PermissionCatalog.CONTENT_WRITE) && !hasPerm(PermissionCatalog.SYSTEM_ADMIN)) {
            throw new BizException(403, "审核公共知识发布需要内容管理员权限（content:write）");
        }
    }

    @Transactional
    public Map<String, Object> reviewPublish(long requestId, boolean approve, String note) {
        requireReviewer();
        String reviewer = uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_kb_publish_request WHERE id=?", requestId);
        if (rows.isEmpty()) throw new BizException(404, "审核申请不存在");
        Map<String, Object> req = rows.get(0);
        if (!"PENDING".equals(String.valueOf(req.get("state")))) throw new BizException(400, "该申请已处理，不能重复审核");
        long docId = ((Number) req.get("doc_id")).longValue();
        String safeNote = note == null ? null : (note.length() > 500 ? note.substring(0, 500) : note);
        if (!approve) {
            jdbc.update("UPDATE studio_kb_publish_request SET state='REJECTED', reviewed_by=?, reviewed_at=NOW(3), review_note=? WHERE id=? AND state='PENDING'",
                    reviewer, safeNote, requestId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", requestId);
            out.put("docId", docId);
            out.put("state", "REJECTED");
            return out;
        }
        List<Map<String, Object>> docs = jdbc.queryForList(
                "SELECT id, uid, content_md, delete_state FROM studio_kb_document WHERE id=?", docId);
        if (docs.isEmpty() || "DELETED".equals(String.valueOf(docs.get(0).get("delete_state")))) {
            throw new BizException(409, "文档已删除，不能通过公开申请");
        }
        Map<String, Object> doc = docs.get(0);
        jdbc.update("UPDATE studio_kb_document SET scope_type='SYSTEM' WHERE id=?", docId);
        jdbc.update("UPDATE studio_kb_publish_request SET state='APPROVED', reviewed_by=?, reviewed_at=NOW(3), review_note=? WHERE id=? AND state='PENDING'",
                reviewer, safeNote, requestId);
        // 范围由私有变公共：旧版本与向量里的 scopeType 仍是 USER，必须重建一版带 SYSTEM 载荷的激活版本
        String content = doc.get("content_md") == null ? "" : String.valueOf(doc.get("content_md"));
        if (!content.isBlank()) {
            String hash = EmbeddingService.sha256(content);
            jdbc.update("DELETE FROM studio_kb_chunk WHERE doc_id=?", docId);
            jdbc.update("DELETE FROM studio_kb_vector WHERE doc_id=?", docId);
            jdbc.update("DELETE FROM studio_kb_document_revision WHERE doc_id=?", docId);
            jdbc.update("DELETE FROM studio_kb_index_job WHERE doc_id=?", docId);
            jdbc.update("UPDATE studio_kb_document SET active_revision_id=NULL, status='READY', content_hash=? WHERE id=?", hash, docId);
            String owner = doc.get("uid") == null ? reviewer : String.valueOf(doc.get("uid"));
            outbox.emit(owner, docId, "UPSERT", hash, KbRevisionService.buildKey(docId, hash, embedding.model()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", requestId);
        out.put("docId", docId);
        out.put("state", "APPROVED");
        return out;
    }
}
