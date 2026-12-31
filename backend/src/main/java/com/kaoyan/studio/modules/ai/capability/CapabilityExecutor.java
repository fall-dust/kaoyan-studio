package com.kaoyan.studio.modules.ai.capability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 能力执行器：一切 AI 写操作的唯一入口。
 * 执行顺序：能力存在性 → 权限码 → 参数契约 → 风险分级（L2/L3 需确认）→ 执行 → 审计。
 * 未注册的能力（例如提权类）在这里直接被拒绝并留痕，模型幻觉也无法越权。
 */
@Service
public class CapabilityExecutor {

    public record Outcome(boolean ok, boolean needConfirm, String key, String title, Object result,
                          String error, Map<String, Object> preview, Long logId, String undoBatchCode, int risk) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", ok);
            m.put("key", key);
            m.put("title", title);
            m.put("needConfirm", needConfirm);
            m.put("risk", risk);
            if (result != null) m.put("result", result);
            if (error != null) m.put("error", error);
            if (preview != null) m.put("preview", preview);
            if (logId != null) m.put("logId", logId);
            if (undoBatchCode != null) m.put("undoBatchCode", undoBatchCode);
            return m;
        }
    }

    private final CapabilityRegistry registry;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public CapabilityExecutor(CapabilityRegistry registry, JdbcTemplate jdbc) {
        this.registry = registry;
        this.jdbc = jdbc;
    }

    private Set<String> authorities() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return Set.of();
        return auth.getAuthorities().stream().map(a -> a.getAuthority()).collect(Collectors.toSet());
    }

    public Outcome execute(String key, Map<String, Object> rawArgs, Long sessionId, boolean confirmed) {
        Map<String, Object> args = rawArgs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(rawArgs);
        Capability cap = registry.find(key);
        String uid = CurrentUser.uid();
        if (cap == null) {
            Long logId = audit(uid, sessionId, String.valueOf(key), args, 3, "REJECT", null, false, "能力未注册（可能涉及提权或系统级操作）", 0L, null);
            return new Outcome(false, false, String.valueOf(key), "未注册能力", null,
                    "该操作不在 AI 可执行能力清单内（提权类与系统级操作一律不开放）", null, logId, null, 3);
        }
        Set<String> auth = authorities();
        boolean allowed = cap.perms().isEmpty()
                || auth.contains("system:admin")
                || cap.perms().stream().anyMatch(auth::contains);
        if (!allowed) {
            Long logId = audit(uid, sessionId, key, args, cap.risk(), "REJECT", null, false, "缺少权限码：" + cap.perms(), 0L, null);
            return new Outcome(false, false, key, cap.title(), null,
                    "当前账号缺少该操作所需权限（" + String.join(" / ", cap.perms()) + "）", null, logId, null, cap.risk());
        }
        String invalid = validate(cap, args);
        if (invalid != null) {
            Long logId = audit(uid, sessionId, key, args, cap.risk(), "REJECT", null, false, invalid, 0L, null);
            return new Outcome(false, false, key, cap.title(), null, invalid, null, logId, null, cap.risk());
        }
        if (cap.needConfirm() && !confirmed) {
            Map<String, Object> preview = new LinkedHashMap<>();
            if (cap.reviewer() != null) {
                try {
                    preview.putAll(cap.reviewer().review(args));
                } catch (Exception e) {
                    preview.put("summary", cap.title() + "（影响面统计失败：" + e.getMessage() + "）");
                }
            } else {
                preview.put("summary", cap.title());
            }
            preview.put("note", "该操作影响面较大，需用户确认后才会执行");
            Long logId = audit(uid, sessionId, key, args, cap.risk(), "PREVIEW", null, true, null, 0L, null);
            return new Outcome(true, true, key, cap.title(), null, null, preview, logId, null, cap.risk());
        }

        return executeValidated(key, args, sessionId);
    }

    /**
     * V2 ActionIntent 的唯一执行通道：调用方已完成「冻结意图 + 用户确认令牌 + 参数哈希重检」，
     * 这里再对能力存在性、权限与参数契约做一次服务端双保险，然后复用同一套执行与审计逻辑。
     * 不经过 confirmed 布尔量，避免模型绕过确认卡。
     */
    public Outcome executeValidated(String key, Map<String, Object> args, Long sessionId) {
        Map<String, Object> a = args == null ? new LinkedHashMap<>() : new LinkedHashMap<>(args);
        Capability cap = registry.find(key);
        String uid = CurrentUser.uid();
        if (cap == null) {
            Long logId = audit(uid, sessionId, String.valueOf(key), a, 3, "REJECT", null, false, "能力未注册", 0L, null);
            return new Outcome(false, false, String.valueOf(key), "未注册能力", null, "能力未注册", null, logId, null, 3);
        }
        Set<String> auth = authorities();
        boolean allowed = cap.perms().isEmpty() || auth.contains("system:admin") || cap.perms().stream().anyMatch(auth::contains);
        if (!allowed) {
            return new Outcome(false, false, key, cap.title(), null, "当前账号缺少该操作所需权限", null, null, null, cap.risk());
        }
        String invalid = validate(cap, a);
        if (invalid != null) {
            return new Outcome(false, false, key, cap.title(), null, invalid, null, null, null, cap.risk());
        }
        long start = System.currentTimeMillis();
        try {
            Object result = cap.executor().execute(a);
            long cost = System.currentTimeMillis() - start;
            String undoBatchCode = extractUndoBatch(result);
            Long undoBatchId = null;
            if (undoBatchCode != null) {
                undoBatchId = jdbc.query("SELECT id FROM studio_undo_batch WHERE batch_code=?", rs -> rs.next() ? rs.getLong(1) : null, undoBatchCode);
            }
            Long logId = audit(uid, sessionId, key, a, cap.risk(), "EXEC", result, true, null, cost, undoBatchId);
            return new Outcome(true, false, key, cap.title(), result, null, null, logId, undoBatchCode, cap.risk());
        } catch (BizException e) {
            long cost = System.currentTimeMillis() - start;
            Long logId = audit(uid, sessionId, key, a, cap.risk(), "EXEC", null, false,
                    com.kaoyan.studio.modules.ai.v2.AuditRedactor.redactText(e.getMessage()), cost, null);
            return new Outcome(false, false, key, cap.title(), null,
                    com.kaoyan.studio.modules.ai.v2.AuditRedactor.redactText(e.getMessage()), null, logId, null, cap.risk());
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - start;
            String msg = com.kaoyan.studio.modules.ai.v2.AuditRedactor.redactText(
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            Long logId = audit(uid, sessionId, key, a, cap.risk(), "EXEC", null, false, msg, cost, null);
            return new Outcome(false, false, key, cap.title(), null, "执行失败：" + msg, null, logId, null, cap.risk());
        }
    }

    private String extractUndoBatch(Object result) {
        if (result instanceof Map<?, ?> m) {
            Object v = m.get("batchCode");
            if (v == null) v = m.get("undoBatchCode");
            if (v != null) return String.valueOf(v);
        }
        return null;
    }

    private String validate(Capability cap, Map<String, Object> args) {
        for (Map.Entry<String, String> e : cap.params().entrySet()) {
            if (!e.getValue().endsWith("!")) continue;
            Object v = args.get(e.getKey());
            if (v == null || String.valueOf(v).isBlank() || (v instanceof Collection<?> c && c.isEmpty())) {
                return "缺少必填参数：" + e.getKey();
            }
        }
        return null;
    }

    private Long audit(String uid, Long sessionId, String key, Map<String, Object> args, int risk, String phase,
                       Object result, boolean ok, String err, long latency, Long undoBatchId) {
        try {
            jdbc.update("INSERT INTO studio_ai_tool_log(uid, session_id, capability_key, args_json, risk, phase, result_json, " +
                            "undo_batch_id, ok, err_msg, latency_ms, confirmed_by) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    uid, sessionId, key, json(com.kaoyan.studio.modules.ai.v2.AuditRedactor.redact(args)), risk, phase,
                    result == null ? null : json(result), undoBatchId,
                    ok ? 1 : 0, com.kaoyan.studio.modules.ai.v2.AuditRedactor.redactText(err), (int) latency,
                    "EXEC".equals(phase) ? uid : null);
            return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        } catch (Exception e) {
            return null;
        }
    }

    private String json(Object o) {
        try {
            String s = objectMapper.writeValueAsString(o);
            return s.length() > 8000 ? s.substring(0, 8000) : s;
        } catch (Exception e) {
            return null;
        }
    }

    /** 只算影响面，不执行（前端确认卡用）。 */
    public Map<String, Object> preview(String key, Map<String, Object> args) {
        Capability cap = registry.find(key);
        if (cap == null) throw new BizException(404, "该操作不在 AI 可执行能力清单内");
        Set<String> auth = authorities();
        boolean allowed = cap.perms().isEmpty() || auth.contains("system:admin") || cap.perms().stream().anyMatch(auth::contains);
        if (!allowed) throw new BizException(403, "当前账号缺少该操作所需权限（" + String.join(" / ", cap.perms()) + "）");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", cap.key());
        out.put("title", cap.title());
        out.put("risk", cap.risk());
        out.put("needConfirm", cap.needConfirm());
        Map<String, Object> impact = new LinkedHashMap<>();
        if (cap.reviewer() != null) {
            try {
                impact.putAll(cap.reviewer().review(args == null ? new LinkedHashMap<>() : args));
            } catch (Exception e) {
                impact.put("summary", cap.title());
            }
        } else {
            impact.put("summary", cap.title());
        }
        out.put("preview", impact);
        return out;
    }

    public List<Map<String, Object>> logs(int limit) {
        return jdbc.queryForList(
                "SELECT id, capability_key AS capabilityKey, risk, phase, ok, err_msg AS errMsg, latency_ms AS latencyMs, " +
                        "undo_batch_id AS undoBatchId, created_at AS createdAt FROM studio_ai_tool_log " +
                        "WHERE uid=? ORDER BY id DESC LIMIT ?", CurrentUser.uid(), Math.min(200, Math.max(1, limit)));
    }
}
