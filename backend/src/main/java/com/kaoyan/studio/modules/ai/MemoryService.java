package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 个人 AI 长期记忆：偏好（PREF）/ 事实（FACT）/ 摘要（SUMMARY）/ 薄弱点（MISTAKE）。
 * 严格按 uid 隔离；注入时按权重与最近使用排序取前 N 条，命中后更新 last_used_at。
 */
@Service
public class MemoryService {

    private static final List<String> KINDS = List.of("PREF", "FACT", "SUMMARY", "MISTAKE");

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
        return jdbc.queryForList(
                "SELECT id, kind, content, weight, paused, source_session_id AS sourceSessionId, " +
                        "last_used_at AS lastUsedAt, created_at AS createdAt " +
                        "FROM studio_ai_memory WHERE uid=? ORDER BY weight DESC, id DESC LIMIT 200", uid());
    }

    public Map<String, Object> remember(Map<String, Object> body) {
        String content = body.get("content") == null ? "" : String.valueOf(body.get("content")).trim();
        if (content.isEmpty()) throw new BizException(400, "记忆内容不能为空");
        if (content.length() > 400) content = content.substring(0, 400);
        String kind = body.get("kind") == null ? "FACT" : String.valueOf(body.get("kind")).toUpperCase();
        if (!KINDS.contains(kind)) kind = "FACT";
        int weight = body.get("weight") == null ? 60 : Integer.parseInt(String.valueOf(body.get("weight")));
        Long sessionId = body.get("sessionId") == null ? null : Long.valueOf(String.valueOf(body.get("sessionId")));
        jdbc.update("INSERT INTO studio_ai_memory(uid, kind, content, weight, source_session_id) VALUES(?,?,?,?,?)",
                uid(), kind, content, Math.max(0, Math.min(100, weight)), sessionId);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return Map.of("id", id == null ? 0 : id, "kind", kind, "content", content);
    }

    public void update(long id, Map<String, Object> body) {
        Map<String, Object> row = requireOwn(id);
        String content = body.get("content") == null ? String.valueOf(row.get("content")) : String.valueOf(body.get("content")).trim();
        if (content.isEmpty()) throw new BizException(400, "记忆内容不能为空");
        int weight = body.get("weight") == null ? ((Number) row.get("weight")).intValue() : Integer.parseInt(String.valueOf(body.get("weight")));
        jdbc.update("UPDATE studio_ai_memory SET content=?, weight=? WHERE id=?", content, Math.max(0, Math.min(100, weight)), id);
    }

    public void forget(long id) {
        requireOwn(id);
        jdbc.update("DELETE FROM studio_ai_memory WHERE id=?", id);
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

    /** 注入用：取 6 条，单条截断 120 字，命中后刷新 last_used_at。 */
    public List<Map<String, Object>> recentForPrompt(int limit) {
        String uid = uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, kind, content FROM studio_ai_memory WHERE uid=? AND paused=0 " +
                        "ORDER BY weight DESC, COALESCE(last_used_at, created_at) DESC LIMIT ?", uid, Math.max(1, limit));
        List<Map<String, Object>> out = new ArrayList<>();
        List<Long> touched = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String content = String.valueOf(r.get("content"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("kind", r.get("kind"));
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
            String kind = switch (String.valueOf(r.get("kind"))) {
                case "PREF" -> "偏好";
                case "MISTAKE" -> "薄弱点";
                case "SUMMARY" -> "历史结论";
                default -> "事实";
            };
            sb.append("- [").append(kind).append("] ").append(r.get("content")).append('\n');
        }
        return sb.toString();
    }
}
