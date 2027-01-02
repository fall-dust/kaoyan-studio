package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.v2.AuditRedactor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 个人 AI 长期记忆（方案 §6.3 记忆合同）。
 *
 * <p>四类记忆：PREF（偏好）、PROFILE（个人情况）、LEARNING_STATE（学习状态）、
 * EPISODE_SUMMARY（阶段结论）。原 {@code kind} 列保留为兼容列并同步写入，
 * 新逻辑只认 {@code memory_type}。</p>
 *
 * <p>注入规则（严格按 uid 隔离）：只有 {@code status=CONFIRMED}、未暂停、未过期、
 * 且 {@code purpose_mask} 包含当前用途的记忆才进入提示词；候选（CANDIDATE）必须由
 * 本人确认后才生效。遗忘不再物理删除，而是置 INVALID 并留痕，使摘要/派生上下文
 * 同一合同失效，同时保留谱系供审计。</p>
 */
@Service
public class MemoryService {

    public static final List<String> TYPES = List.of("PREF", "PROFILE", "LEARNING_STATE", "EPISODE_SUMMARY");
    public static final List<String> PURPOSES = List.of("CHAT", "TUTOR", "GRADE", "DAILY", "PLAN");
    public static final String DEFAULT_PURPOSE_MASK = String.join(",", PURPOSES);
    private static final List<String> SENSITIVITY = List.of("PUBLIC", "PRIVATE", "SENSITIVE");
    private static final List<String> CREATORS = List.of("USER", "AUTO", "IMPORTED");

    private final JdbcTemplate jdbc;

    public MemoryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private String uid() {
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        return uid;
    }

    public List<Map<String, Object>> list() {
        return list(false);
    }

    /** 管理页列表：默认不展示失效行；includeInvalid=true 时连失效谱系一起返回。 */
    public List<Map<String, Object>> list(boolean includeInvalid) {
        String where = includeInvalid ? "" : " AND status<>'INVALID'";
        return jdbc.queryForList(
                "SELECT id, kind, memory_type AS memoryType, content, weight, confidence, status, "
                        + "source_type AS sourceType, source_id AS sourceId, source_revision AS sourceRevision, "
                        + "superseded_by AS supersededBy, purpose_mask AS purposeMask, sensitivity, "
                        + "expires_at AS expiresAt, created_by AS createdBy, "
                        + "invalidated_at AS invalidatedAt, invalid_reason AS invalidReason, "
                        + "paused, source_session_id AS sourceSessionId, "
                        + "last_used_at AS lastUsedAt, created_at AS createdAt "
                        + "FROM studio_ai_memory WHERE uid=?" + where
                        + " ORDER BY FIELD(status,'CANDIDATE','CONFIRMED','INVALID'), confidence DESC, id DESC LIMIT 300",
                uid());
    }

    /**
     * 写入一条记忆。
     *
     * <p>用户明确要求记住 → created_by=USER（默认）且直接 CONFIRMED；
     * 受控自动提取 → createdBy=AUTO 且默认 CANDIDATE，必须 {@link #confirm(long)} 后才注入。
     * 同一用户同一内容（精确去重键 content_hash）只保留一行；若命中的是候选行而本次是
     * 用户明确写入，则把该行升级为 CONFIRMED。</p>
     */
    public Map<String, Object> remember(Map<String, Object> body) {
        String content = body.get("content") == null ? "" : String.valueOf(body.get("content")).trim();
        if (content.isEmpty()) throw new BizException(400, "记忆内容不能为空");
        if (content.length() > 400) content = content.substring(0, 400);

        Object rawType = firstNonNull(body.get("memoryType"), body.get("type"), body.get("kind"));
        String memoryType = normalizeType(rawType);
        String createdBy = normalizeEnum(body.get("createdBy"), CREATORS, "USER");
        String requestedStatus = normalizeEnum(body.get("status"), List.of("CANDIDATE", "CONFIRMED"), null);
        String status = requestedStatus != null ? requestedStatus
                : ("AUTO".equals(createdBy) ? "CANDIDATE" : "CONFIRMED");
        int confidence = intOr(body.get("confidence"), "AUTO".equals(createdBy) ? 40 : 80);
        if (confidence < 0 || confidence > 100) throw new BizException(400, "置信度必须在 0-100 之间");
        int weight = intOr(body.get("weight"), 60);
        Long sessionId = longOrNull(body.get("sessionId"));
        String purposeMask = normalizePurposeMask(body.get("purposeMask"));
        String sensitivity = normalizeEnum(body.get("sensitivity"), SENSITIVITY, "SENSITIVE");
        Timestamp expiresAt = timestampOrNull(body.get("expiresAt"));
        String sourceType = textOrNull(body.get("sourceType"));
        String sourceId = textOrNull(body.get("sourceId"));
        String sourceRevision = textOrNull(body.get("sourceRevision"));
        String hash = contentHash(content);
        String uid = uid();

        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id, status FROM studio_ai_memory WHERE uid=? AND content_hash=? AND status<>'INVALID' LIMIT 1",
                uid, hash);
        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            String existingStatus = String.valueOf(existing.get(0).get("status"));
            if ("CANDIDATE".equals(existingStatus) && "CONFIRMED".equals(status)) {
                jdbc.update("UPDATE studio_ai_memory SET status='CONFIRMED', created_by=?, confidence=GREATEST(confidence, ?) "
                        + "WHERE id=? AND uid=?", createdBy, confidence, id, uid);
            }
            String effective = "CONFIRMED".equals(status) ? "CONFIRMED" : existingStatus;
            return result(id, memoryType, content, effective, createdBy, confidence, true, List.of());
        }

        final String fUid = uid;
        final String fContent = content;
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO studio_ai_memory(uid, kind, memory_type, content, weight, source_session_id, "
                            + "source_type, source_id, source_revision, confidence, status, purpose_mask, sensitivity, "
                            + "expires_at, content_hash, created_by) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, fUid);
            ps.setString(2, legacyKind(memoryType));
            ps.setString(3, memoryType);
            ps.setString(4, fContent);
            ps.setInt(5, Math.max(0, Math.min(100, weight)));
            if (sessionId == null) ps.setNull(6, java.sql.Types.BIGINT); else ps.setLong(6, sessionId);
            ps.setString(7, sourceType);
            ps.setString(8, sourceId);
            ps.setString(9, sourceRevision);
            ps.setInt(10, confidence);
            ps.setString(11, status);
            ps.setString(12, purposeMask);
            ps.setString(13, sensitivity);
            ps.setTimestamp(14, expiresAt);
            ps.setString(15, hash);
            ps.setString(16, createdBy);
            return ps;
        }, keys);
        Number key = keys.getKey();
        long id = key == null ? 0L : key.longValue();

        List<Long> superseded = supersede(id, body.get("supersedes"));
        return result(id, memoryType, content, status, createdBy, confidence, false, superseded);
    }

    /** 新事实替代旧事实：旧行保留但置 INVALID，并记录 superseded_by 谱系。 */
    private List<Long> supersede(long newId, Object raw) {
        List<Long> ids = idList(raw);
        if (ids.isEmpty()) return List.of();
        String uid = uid();
        List<Long> done = new ArrayList<>();
        for (Long oldId : ids) {
            if (oldId == null || oldId == newId) continue;
            Map<String, Object> row = requireOwn(oldId);
            if ("INVALID".equals(String.valueOf(row.get("status")))) continue;
            jdbc.update("UPDATE studio_ai_memory SET status='INVALID', invalid_reason='SUPERSEDED', "
                    + "superseded_by=?, invalidated_at=NOW(3) WHERE id=? AND uid=?", newId, oldId, uid);
            done.add(oldId);
        }
        return done;
    }

    public void update(long id, Map<String, Object> body) {
        Map<String, Object> row = requireOwn(id);
        String uid = uid();
        String content = body.get("content") == null
                ? String.valueOf(row.get("content")) : String.valueOf(body.get("content")).trim();
        if (content.isEmpty()) throw new BizException(400, "记忆内容不能为空");
        if (content.length() > 400) content = content.substring(0, 400);
        int weight = body.get("weight") == null
                ? ((Number) row.get("weight")).intValue() : intOr(body.get("weight"), 60);
        int confidence = body.get("confidence") == null
                ? ((Number) row.get("confidence")).intValue() : intOr(body.get("confidence"), 60);
        if (confidence < 0 || confidence > 100) throw new BizException(400, "置信度必须在 0-100 之间");
        String memoryType = body.get("memoryType") == null && body.get("type") == null
                ? String.valueOf(row.get("memory_type"))
                : normalizeType(firstNonNull(body.get("memoryType"), body.get("type")));
        String purposeMask = body.get("purposeMask") == null
                ? String.valueOf(row.get("purpose_mask")) : normalizePurposeMask(body.get("purposeMask"));
        Timestamp expiresAt = body.containsKey("expiresAt")
                ? timestampOrNull(body.get("expiresAt")) : (Timestamp) row.get("expires_at");
        String hash = contentHash(content);
        List<Map<String, Object>> dup = jdbc.queryForList(
                "SELECT id FROM studio_ai_memory WHERE uid=? AND content_hash=? AND status<>'INVALID' AND id<>? LIMIT 1",
                uid, hash, id);
        if (!dup.isEmpty()) throw new BizException(409, "已存在内容相同的记忆，无需重复添加");
        jdbc.update("UPDATE studio_ai_memory SET content=?, weight=?, confidence=?, memory_type=?, kind=?, "
                        + "purpose_mask=?, expires_at=?, content_hash=? WHERE id=? AND uid=?",
                content, Math.max(0, Math.min(100, weight)), confidence, memoryType, legacyKind(memoryType),
                purposeMask, expiresAt, hash, id, uid);
    }

    /** 用户确认候选记忆；只有 CANDIDATE 可以确认，已失效的返回 409。 */
    public Map<String, Object> confirm(long id) {
        Map<String, Object> row = requireOwn(id);
        String status = String.valueOf(row.get("status"));
        if ("INVALID".equals(status)) throw new BizException(409, "该记忆已失效，不能确认");
        if ("CANDIDATE".equals(status)) {
            jdbc.update("UPDATE studio_ai_memory SET status='CONFIRMED', "
                    + "confidence=GREATEST(confidence, 80), created_by='USER' WHERE id=? AND uid=?", id, uid());
        }
        return Map.of("id", id, "status", "CONFIRMED");
    }

    /**
     * 遗忘（方案 §6.3 第 4 条）：置 INVALID 留痕，连同以它为来源的派生记忆一起失效，
     * 不再进入任何提示词。物理删除只发生在账号注销时（AccountCancelService）。
     */
    public void forget(long id) {
        Map<String, Object> row = requireOwn(id);
        String uid = uid();
        if (!"INVALID".equals(String.valueOf(row.get("status")))) {
            jdbc.update("UPDATE studio_ai_memory SET status='INVALID', invalid_reason='FORGOTTEN', "
                    + "invalidated_at=NOW(3) WHERE id=? AND uid=?", id, uid);
        }
        jdbc.update("UPDATE studio_ai_memory SET status='INVALID', invalid_reason='DERIVED_OF_FORGOTTEN', "
                + "invalidated_at=NOW(3) WHERE uid=? AND source_type='MEMORY_DERIVED' AND source_id=? AND status<>'INVALID'",
                uid, String.valueOf(id));
    }

    public void pause(long id, boolean paused) {
        requireOwn(id);
        jdbc.update("UPDATE studio_ai_memory SET paused=? WHERE id=?", paused, id);
    }

    private Map<String, Object> requireOwn(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_memory WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "记忆不存在或已被删除");
        if (!String.valueOf(rows.get(0).get("uid")).equals(uid())) throw new BizException(403, "只能管理本人的记忆");
        return rows.get(0);
    }

    public List<Map<String, Object>> recentForPrompt(int limit) {
        return recentForPrompt(limit, "CHAT");
    }

    /**
     * 注入用：只取当前用途下有效、已确认、未暂停、未过期的记忆，按置信度与最近使用排序，
     * 命中后刷新 last_used_at。候选与失效行永远不会进入模型上下文。
     */
    public List<Map<String, Object>> recentForPrompt(int limit, String purpose) {
        String uid = uid();
        String p = purpose == null || purpose.isBlank() ? "CHAT" : purpose.trim().toUpperCase(Locale.ROOT);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, memory_type, content FROM studio_ai_memory "
                        + "WHERE uid=? AND paused=0 AND status='CONFIRMED' "
                        + "AND (expires_at IS NULL OR expires_at > NOW(3)) "
                        + "AND FIND_IN_SET(?, purpose_mask) > 0 "
                        + "ORDER BY confidence DESC, weight DESC, COALESCE(last_used_at, created_at) DESC LIMIT ?",
                uid, p, Math.max(1, limit));
        List<Map<String, Object>> out = new ArrayList<>();
        List<Long> touched = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String content = String.valueOf(r.get("content"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("memoryType", r.get("memory_type"));
            m.put("content", content.length() > 120 ? content.substring(0, 120) + "…" : content);
            out.add(m);
            if (r.get("id") instanceof Number n) touched.add(n.longValue());
        }
        if (!touched.isEmpty()) {
            String in = String.join(",", java.util.Collections.nCopies(touched.size(), "?"));
            List<Object> args = new ArrayList<>(touched);
            args.add(uid);
            jdbc.update("UPDATE studio_ai_memory SET last_used_at=NOW(3) WHERE id IN (" + in + ") AND uid=?", args.toArray());
        }
        return out;
    }

    public String buildPromptBlock(int limit) {
        List<Map<String, Object>> rows;
        try {
            rows = recentForPrompt(limit);
        } catch (Exception e) {
            return "";
        }
        if (rows.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("【关于当前用户的长期记忆（仅本人可见，用于个性化，不要原样复述）】\n");
        for (Map<String, Object> r : rows) {
            sb.append("- [").append(typeLabel(String.valueOf(r.get("memoryType")))).append("] ")
                    .append(r.get("content")).append('\n');
        }
        return sb.toString();
    }

    private static String typeLabel(String type) {
        return switch (type) {
            case "PREF" -> "偏好";
            case "LEARNING_STATE" -> "学习状态";
            case "EPISODE_SUMMARY" -> "历史结论";
            case "PROFILE" -> "个人情况";
            default -> "记忆";
        };
    }

    /** 兼容旧前端与历史数据：memory_type 仍同步写 kind。 */
    private static String legacyKind(String memoryType) {
        return switch (memoryType) {
            case "PREF" -> "PREF";
            case "LEARNING_STATE" -> "MISTAKE";
            case "EPISODE_SUMMARY" -> "SUMMARY";
            default -> "FACT";
        };
    }

    private static String normalizeType(Object raw) {
        String v = raw == null ? "" : String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if (v.isEmpty()) return "PROFILE";
        if (TYPES.contains(v)) return v;
        // 兼容旧 kind 取值
        return switch (v) {
            case "FACT" -> "PROFILE";
            case "MISTAKE" -> "LEARNING_STATE";
            case "SUMMARY" -> "EPISODE_SUMMARY";
            default -> throw new BizException(400, "记忆类型必须是 PREF / PROFILE / LEARNING_STATE / EPISODE_SUMMARY");
        };
    }

    private static String normalizePurposeMask(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).trim();
        if (s.isEmpty()) return DEFAULT_PURPOSE_MASK;
        List<String> kept = new ArrayList<>();
        for (String part : s.split(",")) {
            String v = part.trim().toUpperCase(Locale.ROOT);
            if (PURPOSES.contains(v) && !kept.contains(v)) kept.add(v);
        }
        if (kept.isEmpty()) throw new BizException(400, "用途白名单必须包含 CHAT/TUTOR/GRADE/DAILY/PLAN 中的至少一项");
        return String.join(",", kept);
    }

    private static String normalizeEnum(Object raw, List<String> allowed, String fallback) {
        String v = raw == null ? "" : String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if (v.isEmpty()) return fallback;
        if (!allowed.contains(v)) throw new BizException(400, "取值必须是 " + String.join("/", allowed));
        return v;
    }

    private static String contentHash(String content) {
        return AuditRedactor.sha256(content.trim());
    }

    private static int intOr(Object raw, int fallback) {
        if (raw == null || String.valueOf(raw).isBlank()) return fallback;
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            throw new BizException(400, "数值参数格式不正确：" + raw);
        }
    }

    private static Long longOrNull(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) return null;
        try {
            return Long.valueOf(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            throw new BizException(400, "id 必须是数字");
        }
    }

    private static String textOrNull(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : (s.length() > 64 ? s.substring(0, 64) : s);
    }

    private static Object firstNonNull(Object... values) {
        for (Object v : values) if (v != null) return v;
        return null;
    }

    private static List<Long> idList(Object raw) {
        List<Long> ids = new ArrayList<>();
        if (raw == null) return ids;
        if (raw instanceof Iterable<?> it) {
            for (Object o : it) {
                Long id = longOrNull(o);
                if (id != null) ids.add(id);
            }
            return ids;
        }
        Long single = longOrNull(raw);
        if (single != null) ids.add(single);
        return ids;
    }

    private static Timestamp timestampOrNull(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return null;
        if (raw instanceof Number n) return new Timestamp(n.longValue());
        try {
            return Timestamp.valueOf(s.replace('T', ' '));
        } catch (IllegalArgumentException e) {
            try {
                return Timestamp.valueOf(LocalDateTime.parse(s.replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME));
            } catch (Exception ignored) {
                throw new BizException(400, "过期时间格式必须是 yyyy-MM-dd HH:mm:ss");
            }
        }
    }

    private static Map<String, Object> result(long id, String memoryType, String content, String status,
                                              String createdBy, int confidence, boolean deduped, List<Long> superseded) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("memoryType", memoryType);
        m.put("content", content);
        m.put("status", status);
        m.put("createdBy", createdBy);
        m.put("confidence", confidence);
        m.put("deduped", deduped);
        m.put("superseded", superseded);
        return m;
    }
}
