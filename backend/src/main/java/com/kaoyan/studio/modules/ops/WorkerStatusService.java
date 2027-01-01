package com.kaoyan.studio.modules.ops;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.NodeIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 后台 Worker 心跳与运行状态（方案 §4.1 不静默伪成功、§7.3 / §13.1 Worker 租约心跳、§14 可观测）。
 *
 * <p>持久化复用既有键值表 {@code studio_sys_setting} 的隔离命名空间
 * {@code runtime.worker.<type>.<instanceId>}：不新增业务表，不改动 V89 空库快照与迁移链；
 * 每个 Worker 实例占一行，值保存最近一轮跳动的紧凑 JSON（&lt;= 500 字符，超出时先裁掉指标再裁错误摘要）。
 * 读取时按数据库时钟计算心跳年龄，避免多节点应用时钟偏差误报离线；超过保留期的历史实例行自动清理。</p>
 *
 * <p>心跳写入失败只记日志，绝不影响 Worker 正常任务执行。</p>
 */
@Service
public class WorkerStatusService {
    private static final Logger log = LoggerFactory.getLogger(WorkerStatusService.class);

    public static final String TYPE_AI_RUN = "ai-run";
    public static final String TYPE_KB_INDEX = "kb-index";
    public static final String KEY_PREFIX = "runtime.worker.";
    public static final int VALUE_MAX_CHARS = 500;
    private static final int MAX_ERROR_CHARS = 120;
    private static final long PRUNE_INTERVAL_MS = 60L * 60L * 1000L;
    private static final DateTimeFormatter ISO_MS = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private static final String SQL_READ_ONE =
            "SELECT setting_value FROM studio_sys_setting WHERE setting_key=?";
    private static final String SQL_UPSERT =
            "INSERT INTO studio_sys_setting(setting_key, setting_value, updated_by) VALUES(?,?,?) "
                    + "ON DUPLICATE KEY UPDATE setting_value=VALUES(setting_value), updated_by=VALUES(updated_by)";
    private static final String SQL_LIST =
            "SELECT setting_key, setting_value, DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updatedAt, "
                    + "TIMESTAMPDIFF(MICROSECOND, updated_at, NOW(3)) DIV 1000 AS ageMs "
                    + "FROM studio_sys_setting WHERE setting_key LIKE 'runtime.worker.%' ORDER BY updated_at DESC";
    private static final Pattern SECRET_PAIR = Pattern.compile(
            "(?i)(password|passwd|pwd|token|secret|access[_-]?key|api[_-]?key)\\s*[=:]\\s*[^\\s,;]+");
    private static final Pattern SECRET_URL = Pattern.compile("(?i)(://[^:/\\s]+:)[^@/\\s]+@");

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final String nodeId;
    private final long staleAfterMs;
    private final int retentionDays;
    private volatile long lastPruneAt = 0L;

    public WorkerStatusService(JdbcTemplate jdbc, ObjectMapper om,
                               @Value("${kaoyan.node.id:}") String configuredNodeId,
                               @Value("${kaoyan.worker-status.stale-after-ms:60000}") long staleAfterMs,
                               @Value("${kaoyan.worker-status.retention-days:7}") int retentionDays) {
        this.jdbc = jdbc;
        this.om = om;
        this.nodeId = trimTo(NodeIdentity.resolve(configuredNodeId), 48);
        this.staleAfterMs = Math.max(5000L, staleAfterMs);
        this.retentionDays = Math.max(0, Math.min(90, retentionDays));
    }

    /**
     * 记录一轮 Worker 调度心跳。
     *
     * @param type        Worker 类型（{@link #TYPE_AI_RUN} / {@link #TYPE_KB_INDEX}）
     * @param instanceId  本实例唯一标识（每次启动随机生成）
     * @param enabled     调度开关是否开启
     * @param outcome     本轮结果：SUCCESS / PARTIAL / ERROR（关闭时统一记为 DISABLED）
     * @param durationMs  本轮耗时毫秒
     * @param metrics     本轮指标（只保留标量，可空）
     * @param error       异常摘要（脱敏、截断后落库，可空）
     */
    public void heartbeat(String type, String instanceId, boolean enabled, String outcome,
                          long durationMs, Map<String, Object> metrics, String error) {
        String safeType = token(type, 16, "unknown");
        String safeInstance = token(instanceId, 28, "worker");
        String key = KEY_PREFIX + safeType + "." + safeInstance;
        try {
            Map<String, Object> prev = parse(first(
                    jdbc.queryForList(SQL_READ_ONE, String.class, key)));
            String now = OffsetDateTime.now().truncatedTo(ChronoUnit.MILLIS).format(ISO_MS);
            String st = normalizeOutcome(enabled, outcome);
            boolean success = enabled && "SUCCESS".equals(st);
            String prevOk = prev.get("ok") == null ? null : String.valueOf(prev.get("ok"));
            String lastSuccessAt = success ? now : prevOk;
            int failures = !enabled ? 0 : success ? 0 : intOf(prev.get("f"), 0) + 1;

            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("t", safeType);
            rec.put("n", nodeId);
            rec.put("i", safeInstance);
            rec.put("en", enabled);
            rec.put("st", st);
            rec.put("at", now);
            if (lastSuccessAt != null && !lastSuccessAt.isBlank()) rec.put("ok", lastSuccessAt);
            rec.put("ms", Math.max(0L, durationMs));
            rec.put("f", failures);
            Map<String, Object> cleanMetrics = sanitizeMetrics(metrics);
            if (!cleanMetrics.isEmpty()) rec.put("m", cleanMetrics);
            String safeErr = sanitizeError(error);
            if (!safeErr.isEmpty()) rec.put("err", safeErr);

            String json = om.writeValueAsString(rec);
            if (json.length() > VALUE_MAX_CHARS) {
                // 错误摘要优先让位给核心状态字段；再有超出则整体丢弃错误摘要
                rec.remove("m");
                rec.put("err", trimTo(safeErr, 48));
                json = om.writeValueAsString(rec);
            }
            if (json.length() > VALUE_MAX_CHARS) {
                rec.remove("err");
                json = om.writeValueAsString(rec);
            }
            jdbc.update(SQL_UPSERT, key, json, "system:worker");
            pruneIfDue();
        } catch (Exception e) {
            // 观测失败不能影响 Worker 本身；只记录一次告警摘要，绝不包含参数原文
            log.warn("Worker 心跳写入失败 type={} instance={} err={}", safeType, safeInstance,
                    e.getClass().getSimpleName());
        }
    }

    /** 读取全部已知 Worker 实例（含已停用与心跳过期的历史实例）并给出在线/过期/停用结论。 */
    public Map<String, Object> snapshot() {
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(SQL_LIST);
        } catch (Exception e) {
            throw new BizException(503, "读取 Worker 状态失败，请检查数据库连接");
        }
        List<Map<String, Object>> workers = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> rec = parse(stringOf(row.get("setting_value")));
            if (rec.isEmpty() || rec.get("t") == null || rec.get("at") == null) continue;
            String type = String.valueOf(rec.get("t"));
            boolean enabled = !Boolean.FALSE.equals(rec.get("en")) && truthy(rec.get("en"));
            long ageMs = longOf(row.get("ageMs"), longOf(row.get("age_ms"), -1L));
            String status = !enabled ? "DISABLED" : (ageMs >= 0 && ageMs <= staleAfterMs ? "ONLINE" : "STALE");

            Map<String, Object> w = new LinkedHashMap<>();
            w.put("workerKey", stringOf(row.get("setting_key")));
            w.put("type", type);
            w.put("label", labelOf(type));
            w.put("nodeId", rec.get("n") == null ? "" : String.valueOf(rec.get("n")));
            w.put("instanceId", rec.get("i") == null ? "" : String.valueOf(rec.get("i")));
            w.put("enabled", enabled);
            w.put("status", status);
            w.put("lastOutcome", rec.get("st") == null ? "UNKNOWN" : String.valueOf(rec.get("st")));
            w.put("lastTickAt", rec.get("at") == null ? null : String.valueOf(rec.get("at")));
            w.put("lastSuccessAt", rec.get("ok") == null ? null : String.valueOf(rec.get("ok")));
            w.put("durationMs", longOf(rec.get("ms"), 0L));
            w.put("consecutiveFailures", intOf(rec.get("f"), 0));
            w.put("metrics", parseMetrics(rec.get("m")));
            w.put("lastError", rec.get("err") == null ? null : String.valueOf(rec.get("err")));
            w.put("heartbeatAgeMs", ageMs);
            w.put("updatedAt", stringOf(row.get("updatedAt")));
            w.put("_rank", rankOf(status));
            workers.add(w);
        }
        workers.sort(Comparator.comparingInt(m -> intOf(m.get("_rank"), 9)));
        int online = 0, stale = 0, disabled = 0;
        for (Map<String, Object> w : workers) {
            w.remove("_rank");
            switch (String.valueOf(w.get("status"))) {
                case "ONLINE" -> online++;
                case "STALE" -> stale++;
                default -> disabled++;
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", workers.size());
        summary.put("online", online);
        summary.put("stale", stale);
        summary.put("disabled", disabled);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("staleAfterMs", staleAfterMs);
        out.put("summary", summary);
        out.put("workers", workers);
        return out;
    }

    public static String labelOf(String type) {
        if (TYPE_AI_RUN.equals(type)) return "通用 AI 运行 Worker";
        if (TYPE_KB_INDEX.equals(type)) return "知识索引 Worker";
        return (type == null || type.isBlank() ? "未知" : type) + " Worker";
    }

    private void pruneIfDue() {
        if (retentionDays <= 0) return;
        long now = System.currentTimeMillis();
        if (lastPruneAt > 0 && now - lastPruneAt < PRUNE_INTERVAL_MS) return;
        jdbc.update("DELETE FROM studio_sys_setting WHERE setting_key LIKE 'runtime.worker.%' "
                + "AND updated_at < DATE_SUB(NOW(3), INTERVAL " + retentionDays + " DAY)");
        lastPruneAt = now;
    }

    private Map<String, Object> parse(String raw) {
        if (raw == null || raw.isBlank()) return new LinkedHashMap<>();
        try {
            Map<String, Object> parsed = om.readValue(raw, new TypeReference<Map<String, Object>>() {});
            return parsed == null ? new LinkedHashMap<>() : parsed;
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private Map<String, Object> parseMetrics(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        return out;
    }

    private Map<String, Object> sanitizeMetrics(Map<String, Object> metrics) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (metrics == null || metrics.isEmpty()) return out;
        int added = 0;
        for (Map.Entry<String, Object> e : metrics.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            Object v = e.getValue();
            Object safe;
            if (v instanceof Number n) {
                // 整数必须保持整数，避免三元表达式数值提升把计数写成 2.0
                if (v instanceof Byte || v instanceof Short || v instanceof Integer
                        || v instanceof Long || v instanceof java.math.BigInteger) {
                    safe = n.longValue();
                } else {
                    safe = n.doubleValue();
                }
            } else if (v instanceof Boolean b) {
                safe = b;
            } else {
                safe = trimTo(oneLine(String.valueOf(v)), 60);
            }
            out.put(token(e.getKey(), 32, "m"), safe);
            if (++added >= 20) break;
        }
        return out;
    }

    private static String normalizeOutcome(boolean enabled, String outcome) {
        if (!enabled) return "DISABLED";
        String o = outcome == null ? "" : outcome.trim().toUpperCase();
        return switch (o) {
            case "SUCCESS", "PARTIAL", "ERROR" -> o;
            default -> "ERROR";
        };
    }

    private static String sanitizeError(String error) {
        if (error == null || error.isBlank()) return "";
        String s = oneLine(error);
        s = SECRET_URL.matcher(s).replaceAll("$1***@");
        s = SECRET_PAIR.matcher(s).replaceAll("$1=***");
        return trimTo(s, MAX_ERROR_CHARS);
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("[\\r\\n\\t]+", " ").replaceAll("\\s{2,}", " ").trim();
    }

    private static String token(String raw, int max, String fallback) {
        String s = raw == null ? "" : raw.trim().replaceAll("[^A-Za-z0-9_.-]", "_");
        s = trimTo(s, max);
        return s.isEmpty() ? fallback : s;
    }

    private static String trimTo(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, Math.max(0, max));
    }

    private static int rankOf(String status) {
        return switch (status) {
            case "STALE" -> 0;   // 需要关注的异常实例置顶
            case "ONLINE" -> 1;
            default -> 2;
        };
    }

    private static String first(List<String> values) {
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static String stringOf(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static boolean truthy(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = v == null ? "" : String.valueOf(v).trim();
        return "true".equalsIgnoreCase(s) || "1".equals(s);
    }

    private static int intOf(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        try {
            return v == null ? def : Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static long longOf(Object v, long def) {
        if (v instanceof Number n) return n.longValue();
        try {
            return v == null ? def : Long.parseLong(String.valueOf(v).trim());
        } catch (Exception e) {
            return def;
        }
    }
}
