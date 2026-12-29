package com.kaoyan.studio.modules.undo;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 通用行级快照与恢复器：用纯 SQL Map 快照精确记录删除行、修改前旧行、新插入行，
 * 回撤时按主键精确恢复/删除，保证复合危险操作（跨库移动、错题移出等）100% 还原。
 */
@Component
public class SnapshotStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final Map<String, Set<String>> liveColumnsCache = new java.util.concurrent.ConcurrentHashMap<>();

    private static final Pattern SAFE_NAME = Pattern.compile("^[a-zA-Z0-9_]+$");

    /** 支持快照的表 -> 主键列列表（顺序固定：父表在前、子表在后） */
    public static final Map<String, List<String>> PK_MAP = new LinkedHashMap<>();
    static {
        PK_MAP.put("studio_bank_group", List.of("id"));
        PK_MAP.put("studio_view_group", List.of("id"));
        PK_MAP.put("studio_bank", List.of("id"));
        PK_MAP.put("studio_share_pack_import", List.of("id"));
        PK_MAP.put("studio_question", List.of("id"));
        // AI 精讲：题目 -> 运行 -> 文档/步骤（撤回插回顺序必须满足外键）
        PK_MAP.put("studio_tutor_run", List.of("id"));
        PK_MAP.put("studio_tutor_doc", List.of("id"));
        PK_MAP.put("studio_tutor_step", List.of("id"));
        PK_MAP.put("studio_bank_item", List.of("id"));
        PK_MAP.put("studio_view_def", List.of("id"));
        PK_MAP.put("studio_view_source", List.of("view_id", "bank_id"));
        PK_MAP.put("studio_view_item", List.of("view_id", "question_id"));
        PK_MAP.put("z_archive_studio_view_bank", List.of("view_id", "bank_id"));
        PK_MAP.put("z_archive_studio_view_question", List.of("view_id", "question_id"));
        PK_MAP.put("studio_study_session", List.of("id"));
        PK_MAP.put("studio_study_session_item", List.of("id"));
        PK_MAP.put("studio_drill_progress", List.of("uid", "view_id"));
        PK_MAP.put("studio_tag_category", List.of("id"));
        PK_MAP.put("studio_tag", List.of("id"));
        PK_MAP.put("studio_question_tag", List.of("uid", "question_id", "tag_id"));
        PK_MAP.put("studio_question_user_meta", List.of("uid", "question_id"));
        PK_MAP.put("studio_wrong_pool_item", List.of("uid", "question_id"));
        PK_MAP.put("studio_answer_record", List.of("uid", "question_id"));
        PK_MAP.put("studio_practice_attempt", List.of("id"));
        PK_MAP.put("studio_drill_state", List.of("uid", "question_id"));
        PK_MAP.put("studio_drill_round", List.of("id"));
        PK_MAP.put("studio_drill_round_item", List.of("id"));
        PK_MAP.put("studio_menu_node", List.of("id"));
        PK_MAP.put("studio_daily_category", List.of("id"));
        PK_MAP.put("studio_daily_line", List.of("id"));
        PK_MAP.put("studio_daily_line_feedback", List.of("id"));
        PK_MAP.put("studio_daily_draw", List.of("id"));
        PK_MAP.put("studio_sys_file", List.of("id"));
        PK_MAP.put("studio_fav_folder", List.of("id"));
        PK_MAP.put("studio_fav_item", List.of("id"));
        PK_MAP.put("studio_note", List.of("id"));
        PK_MAP.put("studio_note_question", List.of("id"));
        PK_MAP.put("studio_share_pack_import_item", List.of("id"));
    }

    public record Changes(Map<String, List<Map<String, Object>>> deleted,
                          Map<String, List<Map<String, Object>>> updatedBefore,
                          Map<String, List<Map<String, Object>>> inserted) {}

    public SnapshotStore(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public List<Map<String, Object>> queryRows(String table, String where, Object... args) {
        checkTable(table);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM " + table + " WHERE " + where, args);
        for (Map<String, Object> row : rows) {
            for (Map.Entry<String, Object> e : row.entrySet()) {
                e.setValue(normalizeDate(e.getValue()));
            }
        }
        return rows;
    }

    private static final java.time.format.DateTimeFormatter DT_FMT = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private Object normalizeDate(Object v) {
        if (v instanceof java.sql.Timestamp ts) return ts.toLocalDateTime().format(DT_FMT);
        if (v instanceof java.time.LocalDateTime ldt) return ldt.format(DT_FMT);
        if (v instanceof java.time.LocalDate ld) return ld.toString();
        if (v instanceof java.util.Date d) return new java.sql.Timestamp(d.getTime()).toLocalDateTime().format(DT_FMT);
        return v;
    }

    @SuppressWarnings("unchecked")
    private Object normalizeArg(Object v) {
        if (v instanceof List<?> list && list.size() >= 3 && list.get(0) instanceof Number n && n.intValue() > 1900 && n.intValue() < 3000) {
            try {
                int y = ((Number) list.get(0)).intValue();
                int m = list.size() > 1 ? ((Number) list.get(1)).intValue() : 1;
                int d = list.size() > 2 ? ((Number) list.get(2)).intValue() : 1;
                int hh = list.size() > 3 ? ((Number) list.get(3)).intValue() : 0;
                int mm = list.size() > 4 ? ((Number) list.get(4)).intValue() : 0;
                int ss = list.size() > 5 ? ((Number) list.get(5)).intValue() : 0;
                return java.time.LocalDateTime.of(y, m, d, hh, mm, ss).format(DT_FMT);
            } catch (Exception ignored) {}
        }
        return normalizeDate(v);
    }

    public Map<String, List<Map<String, Object>>> groupByTable(List<Map<String, Object>> rows, String table) {
        Map<String, List<Map<String, Object>>> m = new LinkedHashMap<>();
        if (!rows.isEmpty()) m.put(table, new ArrayList<>(rows));
        return m;
    }

    public void merge(Map<String, List<Map<String, Object>>> target, List<Map<String, Object>> rows, String table) {
        if (rows == null || rows.isEmpty()) return;
        List<Map<String, Object>> cleaned = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            for (Map.Entry<String, Object> e : copy.entrySet()) e.setValue(normalizeDate(e.getValue()));
            cleaned.add(copy);
        }
        target.computeIfAbsent(table, k -> new ArrayList<>()).addAll(cleaned);
    }

    public void writeSnapshot(Long batchId, Changes c) {
        try {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("deleted", c.deleted());
            root.put("updatedBefore", c.updatedBefore());
            root.put("inserted", c.inserted());
            jdbc.update("UPDATE studio_undo_batch SET snapshot_json = ? WHERE id = ?", objectMapper.writeValueAsString(root), batchId);
        } catch (Exception e) {
            throw new IllegalStateException("快照序列化失败", e);
        }
    }

    public String writePreviewPayload(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload == null ? Map.of() : payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("参数序列化失败", e);
        }
    }

    public Map<String, Object> readJsonMap(String json) {
        try {
            if (json == null || json.isBlank()) return new LinkedHashMap<>();
            return objectMapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalArgumentException("快照解析失败：" + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    public void restore(String snapshotJson) {
        Map<String, Object> root = readJsonMap(snapshotJson);
        Map<String, List<Map<String, Object>>> inserted = (Map<String, List<Map<String, Object>>>) root.get("inserted");
        Map<String, List<Map<String, Object>>> deleted = (Map<String, List<Map<String, Object>>>) root.get("deleted");
        Map<String, List<Map<String, Object>>> updatedBefore = (Map<String, List<Map<String, Object>>>) root.get("updatedBefore");

        // 1. 逆序删除本次新插入的行（子表先删）
        List<String> tablesDesc = new ArrayList<>(PK_MAP.keySet());
        Collections.reverse(tablesDesc);
        if (inserted != null) {
            for (String table : tablesDesc) {
                List<Map<String, Object>> rows = inserted.get(table);
                if (rows == null) continue;
                for (Map<String, Object> row : rows) deleteByPk(table, row);
            }
        }
        // 2. 正序插回被删掉的行（父表先插）
        if (deleted != null) {
            for (String table : PK_MAP.keySet()) {
                List<Map<String, Object>> rows = deleted.get(table);
                if (rows == null) continue;
                for (Map<String, Object> row : rows) insertRow(table, row);
            }
        }
        // 3. 恢复被修改行的修改前旧值
        if (updatedBefore != null) {
            for (String table : PK_MAP.keySet()) {
                List<Map<String, Object>> rows = updatedBefore.get(table);
                if (rows == null) continue;
                for (Map<String, Object> row : rows) restoreUpdate(table, row);
            }
        }
    }

    private void checkTable(String table) {
        if (!PK_MAP.containsKey(table) || !SAFE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("非白名单快照表：" + table);
        }
    }

    private void deleteByPk(String table, Map<String, Object> row) {
        checkTable(table);
        List<String> pk = PK_MAP.get(table);
        String where = pk.stream().map(c -> "`" + c + "` = ?").reduce((a, b) -> a + " AND " + b).orElse("");
        Object[] args = pk.stream().map(row::get).toArray();
        jdbc.update("DELETE FROM " + table + " WHERE " + where, args);
    }

    private void insertRow(String table, Map<String, Object> row) {
        checkTable(table);
        row = filterLiveColumns(table, row);
        if (row.isEmpty()) return;
        StringBuilder cols = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (Map.Entry<String, Object> e : row.entrySet()) {
            String col = e.getKey();
            if (!SAFE_NAME.matcher(col).matches()) throw new IllegalArgumentException("非法列名：" + col);
            if (!cols.isEmpty()) { cols.append(", "); marks.append(", "); }
            cols.append('`').append(col).append('`');
            marks.append('?');
            args.add(normalizeArg(e.getValue()));
        }
        jdbc.update("INSERT IGNORE INTO " + table + " (" + cols + ") VALUES (" + marks + ")", args.toArray());
    }

    private void restoreUpdate(String table, Map<String, Object> row) {
        checkTable(table);
        List<String> pk = PK_MAP.get(table);
        Map<String, Object> filtered = filterLiveColumns(table, row);
        List<String> sets = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (Map.Entry<String, Object> e : filtered.entrySet()) {
            if (pk.contains(e.getKey())) continue;
            if (!SAFE_NAME.matcher(e.getKey()).matches()) continue;
            sets.add("`" + e.getKey() + "` = ?");
            args.add(normalizeArg(e.getValue()));
        }
        for (String c : pk) args.add(filtered.get(c) != null ? filtered.get(c) : row.get(c));
        if (sets.isEmpty()) return;
        String where = pk.stream().map(c -> "`" + c + "` = ?").reduce((a, b) -> a + " AND " + b).orElse("");
        jdbc.update("UPDATE " + table + " SET " + String.join(", ", sets) + " WHERE " + where, args.toArray());
    }

    /** 跨迁移恢复旧快照时跳过已被后续版本删除的列（如 V45 移除的笔记 is_public/public_at），避免撤回 SQL 报未知列 */
    private Map<String, Object> filterLiveColumns(String table, Map<String, Object> row) {
        Set<String> cols = liveColumnsCache.computeIfAbsent(table, t ->
                new HashSet<>(jdbc.queryForList("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?", String.class, t)));
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (cols.contains(e.getKey())) out.put(e.getKey(), e.getValue());
        }
        return out;
    }
}
