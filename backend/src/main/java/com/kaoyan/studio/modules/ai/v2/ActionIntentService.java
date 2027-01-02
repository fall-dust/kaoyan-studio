package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.capability.Capability;
import com.kaoyan.studio.modules.ai.capability.CapabilityExecutor;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import com.kaoyan.studio.security.PermissionCatalog;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.util.*;

/**
 * ActionIntent：把「模型提出的调用」冻结成服务端意图，再由用户确认换取短期令牌，最后幂等执行。
 *
 * <p>行动事务（方案 8.2）：计划 → 预演 → 冻结意图 → 用户确认 → 执行前重检 → 提交 → 后置校验 → 审计回执。
 * 模型永远不能设置 confirmed，也拿不到确认令牌；令牌只由本服务的 confirm / preview 签发。</p>
 *
 * <p>执行前重检五项：当前权限、令牌哈希、argsHash、过期时间、idempotencyKey。
 * 已执行的意图直接返回 ALREADY_EXECUTED 并回放原结果，绝不重跑业务写入。</p>
 */
@Service
public class ActionIntentService {

    public enum ExecStatus {
        EXECUTED, ALREADY_EXECUTED, NEED_CONFIRM, STALE, REJECTED, FAILED, PARTIAL
    }

    /** 意图有效期 5 分钟；确认令牌短命，不能跨意图复用。 */
    public static final long INTENT_TTL_MS = 5 * 60 * 1000L;

    private static final String SEL = "SELECT * FROM studio_ai_action_intent WHERE ";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final CapabilityRegistry registry;
    private final CapabilityExecutor executor;
    private final CapabilitySchemaValidator schemaValidator;
    private final ObjectMapper objectMapper;

    public ActionIntentService(JdbcTemplate jdbc, CapabilityRegistry registry, CapabilityExecutor executor,
                               CapabilitySchemaValidator schemaValidator, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.executor = executor;
        this.schemaValidator = schemaValidator;
        this.objectMapper = objectMapper;
    }

    public record Outcome(ExecStatus status, Long intentId, String argsHash, String idempotencyKey,
                          int risk, boolean needConfirm, Map<String, Object> preview,
                          Map<String, Object> result, String error, String confirmationToken, Long expiresAt,
                          String undoBatchCode) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", status.name());
            if (intentId != null) m.put("intentId", intentId);
            if (argsHash != null) m.put("argsHash", argsHash);
            if (idempotencyKey != null) m.put("idempotencyKey", idempotencyKey);
            m.put("risk", risk);
            m.put("needConfirm", needConfirm);
            if (preview != null) m.put("preview", preview);
            if (result != null) m.put("result", result);
            if (error != null) m.put("error", error);
            if (confirmationToken != null) m.put("confirmationToken", confirmationToken);
            if (expiresAt != null) m.put("expiresAt", expiresAt);
            if (undoBatchCode != null) m.put("undoBatchCode", undoBatchCode);
            return m;
        }
    }

    private static Outcome of(ExecStatus s, String error) {
        return new Outcome(s, null, null, null, 0, false, null, null, error, null, null, null);
    }

    // ==================== 1) 预演 + 冻结意图 ====================

    @Transactional
    public Outcome preview(String uid, Collection<String> auth, String key, Map<String, Object> args,
                           Long sessionId, String idempotencyKey) {
        Capability cap = registry.find(key);
        if (cap == null) return of(ExecStatus.REJECTED, "该操作不在 AI 可执行能力清单内（提权类与系统级操作一律不开放）");
        if (!allowed(cap, auth)) return of(ExecStatus.REJECTED, "当前账号缺少该操作所需权限（" + String.join(" / ", cap.perms()) + "）");
        String invalid = schemaValidator.validate(cap, args);
        if (invalid != null) return of(ExecStatus.REJECTED, invalid);

        Map<String, Object> a = args == null ? new LinkedHashMap<>() : new LinkedHashMap<>(args);
        String canonical = schemaValidator.canonicalJson(cap, a);
        String argsHash = AuditRedactor.sha256(canonical);
        String idem = idempotencyKey == null || idempotencyKey.isBlank()
                ? defaultIdempotencyKey(uid, cap, argsHash, sessionId)
                : idempotencyKey.trim();

        // 同一幂等键：已执行直接回放结果（响应丢失后重试也能确认真实状态），未执行复用同一意图
        Map<String, Object> existing = one(SEL + "uid=? AND idempotency_key=?", uid, idem);
        if (existing != null) {
            if ("EXECUTED".equals(str(existing.get("exec_status")))) {
                return new Outcome(ExecStatus.ALREADY_EXECUTED, longVal(existing.get("id")),
                        str(existing.get("args_hash")), idem, intVal(existing.get("risk")), false,
                        jsonMap(existing.get("preview_json")), jsonMap(existing.get("exec_result_json")),
                        null, null, timeVal(existing.get("expires_at")), str(existing.get("undo_batch_code")));
            }
            if (existing.get("exec_status") != null) {
                return new Outcome(ExecStatus.FAILED, longVal(existing.get("id")),
                        str(existing.get("args_hash")), idem, intVal(existing.get("risk")), false,
                        jsonMap(existing.get("preview_json")), jsonMap(existing.get("exec_result_json")),
                        "该幂等键对应的意图此前执行失败，请使用新幂等键重新预演", null,
                        timeVal(existing.get("expires_at")), null);
            }
            return intentView(existing, cap);
        }

        Map<String, Object> impact = new LinkedHashMap<>();
        if (cap.reviewer() != null) {
            try {
                impact.putAll(cap.reviewer().review(a));
            } catch (Exception e) {
                impact.put("summary", cap.title() + "（影响面统计失败：" + AuditRedactor.redactText(e.getMessage()) + "）");
            }
        } else {
            impact.put("summary", cap.title());
        }
        impact.put("note", cap.needConfirm() ? "该操作影响面较大，需用户确认后才会执行" : "该操作可自动执行");

        long now = System.currentTimeMillis();
        long expiresAt = now + INTENT_TTL_MS;
        String traceId = UUID.randomUUID().toString();
        // L0/L1：用户在界面发起即视为已确认，由服务端签发一次性令牌；L2/L3 必须显式用户确认
        boolean needConfirm = cap.needConfirm();
        String token = needConfirm ? null : newToken();

        try {
            jdbc.update("INSERT INTO studio_ai_action_intent(uid, session_id, capability_key, capability_version, "
                            + "args_hash, args_json, perms_snapshot_json, risk, preview_json, confirmation_token_hash, "
                            + "expires_at, status, idempotency_key, trace_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    uid, sessionId, cap.key(), cap.version(), argsHash, json(auditSnapshot(cap, a)), json(cap.perms()),
                    cap.risk(), json(impact), token == null ? null : AuditRedactor.sha256(token),
                    new Timestamp(expiresAt), token == null ? "PENDING" : "CONFIRMED", idem, traceId);
        } catch (DuplicateKeyException e) {
            Map<String, Object> raced = one(SEL + "uid=? AND idempotency_key=?", uid, idem);
            if (raced != null) return intentView(raced, cap);
            return of(ExecStatus.REJECTED, "意图创建冲突，请重试");
        }
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return new Outcome(ExecStatus.NEED_CONFIRM, id, argsHash, idem, cap.risk(), needConfirm,
                impact, null, null, token, expiresAt, null);
    }

    private Outcome intentView(Map<String, Object> row, Capability cap) {
        String tokenHash = str(row.get("confirmation_token_hash"));
        // 复用未执行意图时不重新签发令牌，避免旧令牌失效造成状态分叉
        return new Outcome(ExecStatus.NEED_CONFIRM, longVal(row.get("id")), str(row.get("args_hash")),
                str(row.get("idempotency_key")), intVal(row.get("risk")), cap.needConfirm(),
                jsonMap(row.get("preview_json")), null, null, null, timeVal(row.get("expires_at")), null);
    }

    // ==================== 2) 用户确认，换取短期确认令牌 ====================

    @Transactional
    public Outcome confirm(String uid, Collection<String> auth, long intentId, String argsHash) {
        Map<String, Object> row = one(SEL + "id=? AND uid=?", intentId, uid);
        if (row == null) return of(ExecStatus.REJECTED, "意图不存在或不属于当前账号");
        Capability cap = registry.find(str(row.get("capability_key")));
        if (cap == null || !allowed(cap, auth)) return of(ExecStatus.REJECTED, "能力已下线或权限已变更");
        if (!"PENDING".equals(str(row.get("status")))) return of(ExecStatus.REJECTED, "意图状态不允许再次确认");
        if (!AuditRedactor.constantTimeEquals(argsHash, str(row.get("args_hash")))) return of(ExecStatus.STALE, "参数已变化，请重新预演");
        if (expired(row)) { markStatus(intentId, "EXPIRED"); return of(ExecStatus.STALE, "意图已过期，请重新预演"); }

        String token = newToken();
        jdbc.update("UPDATE studio_ai_action_intent SET confirmation_token_hash=?, status='CONFIRMED', confirmed_at=? "
                        + "WHERE id=? AND uid=? AND status='PENDING'",
                AuditRedactor.sha256(token), new Timestamp(System.currentTimeMillis()), intentId, uid);
        return new Outcome(ExecStatus.NEED_CONFIRM, intentId, str(row.get("args_hash")),
                str(row.get("idempotency_key")), cap.risk(), false, jsonMap(row.get("preview_json")),
                null, null, token, timeVal(row.get("expires_at")), null);
    }

    // ==================== 3) 执行（重检 + 幂等） ====================

    @Transactional
    public Outcome execute(String uid, Collection<String> auth, Long intentId, String confirmationToken,
                           Map<String, Object> args, String idempotencyKey, Long sessionId) {
        Map<String, Object> row = intentId != null ? one(SEL + "id=? AND uid=?", intentId, uid)
                : (idempotencyKey == null ? null : one(SEL + "uid=? AND idempotency_key=?", uid, idempotencyKey));
        if (row == null) return of(ExecStatus.REJECTED, "意图不存在或不属于当前账号");
        long id = longVal(row.get("id"));
        String key = str(row.get("capability_key"));

        // 幂等：已成功执行直接回放结果，绝不重跑业务写入；
        // 若历史尝试已失败（exec_status=FAILED），如实返回 FAILED，绝不谎报 ALREADY_EXECUTED 成功。
        String execStatus = str(row.get("exec_status"));
        if ("EXECUTED".equals(execStatus)) {
            return new Outcome(ExecStatus.ALREADY_EXECUTED, id, str(row.get("args_hash")),
                    str(row.get("idempotency_key")), intVal(row.get("risk")), false,
                    jsonMap(row.get("preview_json")), jsonMap(row.get("exec_result_json")), null, null,
                    timeVal(row.get("expires_at")), str(row.get("undo_batch_code")));
        }
        // 后置校验未通过（PARTIAL）：写入已发生但真实状态与预期不符，如实回放并提示补偿结果
        if ("PARTIAL".equals(execStatus)) {
            return new Outcome(ExecStatus.PARTIAL, id, str(row.get("args_hash")),
                    str(row.get("idempotency_key")), intVal(row.get("risk")), false,
                    jsonMap(row.get("preview_json")), jsonMap(row.get("exec_result_json")),
                    "该意图已执行但后置校验未通过，请查看补偿结果后决定是否人工修正", null,
                    timeVal(row.get("expires_at")), str(row.get("undo_batch_code")));
        }
        if (execStatus != null) {
            Map<String, Object> prevResult = jsonMap(row.get("exec_result_json"));
            Object err = prevResult == null ? null : prevResult.get("error");
            return new Outcome(ExecStatus.FAILED, id, str(row.get("args_hash")),
                    str(row.get("idempotency_key")), intVal(row.get("risk")), false,
                    jsonMap(row.get("preview_json")), prevResult,
                    err == null ? "该意图此前的执行已失败，请重新预演" : String.valueOf(err), null,
                    timeVal(row.get("expires_at")), str(row.get("undo_batch_code")));
        }

        Capability cap = registry.find(key);
        if (cap == null) return rejected(id, "能力已下线");
        // 重检能力版本：参数 / 结果 / 副作用契约变更后，旧意图不得沿用
        String frozenVersion = str(row.get("capability_version"));
        if (frozenVersion != null && !frozenVersion.equals(cap.version())) {
            return stale(id, "能力定义已升级（v" + frozenVersion + " → v" + cap.version() + "），请重新预演");
        }
        // 重检当前权限（权限撤销后旧令牌不得执行）
        if (!allowed(cap, auth)) return rejected(id, "当前账号权限已变更，意图作废");
        List<String> snapshot = jsonList(row.get("perms_snapshot_json"));
        if (!snapshot.isEmpty() && !allowed(new java.util.ArrayList<>(snapshot), auth)) {
            return rejected(id, "权限快照与当前权限不一致，意图作废");
        }
        // 重检参数哈希（预览后改 ids / 数量 / 公开范围 → STALE）
        Map<String, Object> a = args == null ? new LinkedHashMap<>() : new LinkedHashMap<>(args);
        String invalid = schemaValidator.validate(cap, a);
        if (invalid != null) return stale(id, invalid);
        if (!AuditRedactor.constantTimeEquals(AuditRedactor.sha256(schemaValidator.canonicalJson(cap, a)),
                str(row.get("args_hash")))) return stale(id, "参数已被修改，原确认令牌失效，请重新预演");
        if (expired(row)) { markStatus(id, "EXPIRED"); return stale(id, "意图已过期，请重新预演"); }
        // 重检令牌（只存哈希，一次性）
        String tokenHash = str(row.get("confirmation_token_hash"));
        if (tokenHash == null || confirmationToken == null
                || !AuditRedactor.constantTimeEquals(AuditRedactor.sha256(confirmationToken), tokenHash)) {
            return rejected(id, "缺少有效的用户确认令牌（模型不能代替用户确认）");
        }

        long startedAt = System.currentTimeMillis();
        CapabilityExecutor.Outcome out = executor.executeValidated(key, a, sessionId);
        long elapsed = System.currentTimeMillis() - startedAt;
        ExecStatus status = out.ok() ? (Boolean.TRUE.equals(out.needConfirm()) ? ExecStatus.REJECTED : ExecStatus.EXECUTED)
                : ExecStatus.FAILED;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", out.ok());
        if (out.error() != null) result.put("error", AuditRedactor.redactText(out.error()));
        if (out.result() != null) result.put("data", out.result());
        // 超时预算：只测量与留痕，不中断业务线程（底层 Service 自带事务，硬中断会留下半个事务）
        result.put("durationMs", elapsed);
        if (elapsed > cap.timeoutMs()) {
            result.put("timeoutExceeded", true);
            result.put("timeoutMs", cap.timeoutMs());
        }

        // 后置校验 + 补偿：写入成功但真实状态不符 → PARTIAL，并按能力声明的补偿器尝试回退
        if (out.ok() && cap.postcondition() != null) {
            String violation;
            try {
                violation = cap.postcondition().check(asResultMap(out.result()));
            } catch (Exception e) {
                violation = "后置校验执行失败：" + AuditRedactor.redactText(e.getMessage());
            }
            if (violation != null) {
                status = ExecStatus.PARTIAL;
                result.put("ok", false);
                result.put("postcondition", violation);
                if (cap.compensator() != null) {
                    try {
                        result.put("compensation", cap.compensator().compensate(a, asResultMap(out.result())));
                    } catch (Exception e) {
                        result.put("compensation", Map.of("ok", false,
                                "error", AuditRedactor.redactText(e.getMessage())));
                    }
                } else {
                    result.put("compensation", Map.of("ok", false, "error", "该能力未声明补偿器，需人工修正"));
                }
            }
        }
        // 结果结构校验：声明了 resultSchema 的能力，返回结构不符合即退化为 PARTIAL（不谎报成功）
        if (out.ok() && status == ExecStatus.EXECUTED && cap.resultSchema() != null) {
            String schemaError = schemaValidator.validateSchema(cap.resultSchema(), key + ".result",
                    asResultMap(out.result()));
            if (schemaError != null) {
                status = ExecStatus.PARTIAL;
                result.put("ok", false);
                result.put("resultSchema", schemaError);
            }
        }

        // CAS：只有第一个执行者能写入结果，并发重试者回放
        int updated = jdbc.update("UPDATE studio_ai_action_intent SET status='EXECUTED', exec_status=?, "
                        + "exec_result_json=?, tool_log_id=?, undo_batch_code=?, executed_at=?, "
                        + "confirmation_token_hash=NULL WHERE id=? AND uid=? AND exec_status IS NULL",
                status.name(), json(result), out.logId(), out.undoBatchCode(),
                new Timestamp(System.currentTimeMillis()), id, uid);
        if (updated == 0) {
            Map<String, Object> raced = one(SEL + "id=? AND uid=?", id, uid);
            if (raced != null && raced.get("exec_status") != null) {
                return new Outcome(ExecStatus.ALREADY_EXECUTED, id, str(raced.get("args_hash")),
                        str(raced.get("idempotency_key")), intVal(raced.get("risk")), false,
                        jsonMap(raced.get("preview_json")), jsonMap(raced.get("exec_result_json")), null, null,
                        timeVal(raced.get("expires_at")), str(raced.get("undo_batch_code")));
            }
            return of(ExecStatus.FAILED, "执行结果未能落盘，请查询意图状态");
        }
        // 回执：PARTIAL 必须带回后置校验偏差，不能只说「成功」
        String receiptError = status == ExecStatus.EXECUTED ? null
                : (result.get("postcondition") != null ? String.valueOf(result.get("postcondition"))
                : result.get("resultSchema") != null ? String.valueOf(result.get("resultSchema"))
                : out.error() == null ? null : AuditRedactor.redactText(out.error()));
        return new Outcome(status, id, str(row.get("args_hash")), str(row.get("idempotency_key")),
                cap.risk(), false, jsonMap(row.get("preview_json")), result,
                receiptError, null, timeVal(row.get("expires_at")), out.undoBatchCode());
    }

    /** 结果统一转成 Map，供后置校验与结果 Schema 校验使用（非 Map 结果包一层 value）。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> asResultMap(Object raw) {
        if (raw == null) return new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) return new LinkedHashMap<>((Map<String, Object>) m);
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("value", raw);
        return one;
    }

    /** 幂等作用域：ARGS=同一参数即同一件事；SESSION=同一会话内同参数只做一次；NONE=每次独立。 */
    private String defaultIdempotencyKey(String uid, Capability cap, String argsHash, Long sessionId) {
        String scope = cap.idempotencyScope() == null ? "ARGS" : cap.idempotencyScope();
        return switch (scope) {
            case "NONE" -> "auto-" + UUID.randomUUID().toString().replace("-", "");
            case "SESSION" -> AuditRedactor.sha256(uid + "|" + cap.key() + "|session:" + sessionId + "|" + argsHash);
            default -> AuditRedactor.sha256(uid + "|" + cap.key() + "|" + argsHash);
        };
    }

    /** 审计策略：FULL 存脱敏后的完整参数；METADATA 只存字段名与哈希，不落参数值。 */
    private Object auditSnapshot(Capability cap, Map<String, Object> args) {
        if ("METADATA".equalsIgnoreCase(cap.auditPolicy())) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("fields", new ArrayList<>(args.keySet()));
            meta.put("hash", AuditRedactor.sha256(schemaValidator.canonicalJson(cap, args)));
            return meta;
        }
        return AuditRedactor.redact(args);
    }

    private Outcome stale(long id, String msg) {
        markStatus(id, "STALE");
        return of(ExecStatus.STALE, msg);
    }

    private Outcome rejected(long id, String msg) {
        markStatus(id, "REJECTED");
        return of(ExecStatus.REJECTED, msg);
    }

    private void markStatus(long id, String status) {
        try {
            jdbc.update("UPDATE studio_ai_action_intent SET status=? WHERE id=? AND exec_status IS NULL", status, id);
        } catch (Exception ignored) {
            // 状态标注失败不影响主流程判定
        }
    }

    // ==================== 4) 意图查询（响应丢失后确认真实状态） ====================

    public Map<String, Object> inspect(String uid, long intentId) {
        Map<String, Object> row = one(SEL + "id=? AND uid=?", intentId, uid);
        if (row == null) return Map.of("found", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("intentId", longVal(row.get("id")));
        out.put("capabilityKey", str(row.get("capability_key")));
        out.put("argsHash", str(row.get("args_hash")));
        out.put("idempotencyKey", str(row.get("idempotency_key")));
        out.put("status", str(row.get("status")));
        out.put("execStatus", str(row.get("exec_status")));
        out.put("risk", intVal(row.get("risk")));
        out.put("expiresAt", timeVal(row.get("expires_at")));
        out.put("undoBatchCode", str(row.get("undo_batch_code")));
        out.put("preview", jsonMap(row.get("preview_json")));
        out.put("result", jsonMap(row.get("exec_result_json")));
        return out;
    }

    // ==================== 工具 ====================

    private boolean allowed(Capability cap, Collection<String> auth) {
        Collection<String> a = auth == null ? List.of() : auth;
        return cap.perms().isEmpty() || a.contains(PermissionCatalog.SYSTEM_ADMIN)
                || cap.perms().stream().anyMatch(a::contains);
    }

    private boolean allowed(List<String> perms, Collection<String> auth) {
        Collection<String> a = auth == null ? List.of() : auth;
        return perms.isEmpty() || a.contains(PermissionCatalog.SYSTEM_ADMIN) || perms.stream().anyMatch(a::contains);
    }

    private boolean expired(Map<String, Object> row) {
        Long t = timeVal(row.get("expires_at"));
        return t != null && t < System.currentTimeMillis();
    }

    private String newToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        StringBuilder sb = new StringBuilder(64);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String json(Object o) {
        try {
            String s = objectMapper.writeValueAsString(o);
            return s.length() > 8000 ? s.substring(0, 8000) : s;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private Map<String, Object> jsonMap(Object raw) {
        if (raw == null) return null;
        try {
            return objectMapper.readValue(String.valueOf(raw), new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private List<String> jsonList(Object raw) {
        if (raw == null) return List.of();
        try {
            return objectMapper.readValue(String.valueOf(raw), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }
    private static int intVal(Object o) { return o instanceof Number n ? n.intValue() : 0; }
    private static long longVal(Object o) { return o instanceof Number n ? n.longValue() : 0L; }
    private static Long timeVal(Object o) {
        if (o instanceof Timestamp t) return t.getTime();
        if (o instanceof java.util.Date d) return d.getTime();
        if (o instanceof Number n) return n.longValue();
        return null;
    }
}
