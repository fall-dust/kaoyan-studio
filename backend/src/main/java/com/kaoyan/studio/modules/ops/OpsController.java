package com.kaoyan.studio.modules.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

@RestController
public class OpsController implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final String uploadDir;

    public OpsController(JdbcTemplate jdbc, ObjectMapper objectMapper, @Value("${kaoyan.upload-dir}") String uploadDir) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.uploadDir = uploadDir;
    }

    // ==================== 初始化种子数据 ====================

    @Override
    public void run(ApplicationArguments args) {
        // 确保全局唯一错题库存在
        List<Map<String, Object>> wrongs = jdbc.queryForList("SELECT id FROM studio_bank WHERE kind='WRONG' LIMIT 1");
        if (wrongs.isEmpty()) {
            jdbc.update("INSERT INTO studio_bank(code, name, kind, color, descr, builtin, sort_order) VALUES('global-wrong','错题库','WRONG','#B54736','全局唯一错题库（不按科目隔离，可自定义分类收纳）',1,0)");
        }
        // 初始化题卡固定模块（固定模块任何清单必含，AI 可改标题/位置/写法但不能删除）
        List<Map<String, Object>> modules = jdbc.queryForList("SELECT code FROM studio_card_module");
        if (modules.isEmpty()) {
            Object[][] defs = {
                    {"answer", "官方答案锚点", "官方答案", 1},
                    {"grading", "判卷评分", "判卷结果与评分点", 1},
                    {"analysis", "核心解析", "解题过程与思路", 0}
            };
            int order = 0;
            for (Object[] d : defs) {
                jdbc.update("INSERT INTO studio_card_module(code, slot, title, descr, is_fixed, enabled_by_default, sort_order) VALUES(?,?,?,?,?,1,?)",
                        d[0], "slot_" + (order + 1), d[1], d[2], d[3], order);
                Long mid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("INSERT INTO studio_card_module_field(module_id, field_key, label, required, fallback, sort_order) VALUES(?,?,?,1,0,0)", mid, "main", "正文");
                jdbc.update("INSERT INTO studio_card_module_field(module_id, field_key, label, required, fallback, sort_order) VALUES(?,?,?,0,1,1)", mid, "fallback", "");
                order++;
            }
        }
        // 默认子系统与菜单（首次启动为空库时播种）
        if (jdbc.queryForObject("SELECT COUNT(*) FROM studio_subsystem", Integer.class) == 0) {
            String[][] subs = {{"408", "计算机408", "408", "Cpu", "#224D48"}, {"math", "数学", "数学", "Sigma", "#2D6A4F"}, {"eng", "英语", "英语", "BookOpen", "#B54736"}, {"global", "书斋总览", "总览", "LayoutDashboard", "#8C6D46"}};
            int si = 0;
            for (String[] s : subs) {
                jdbc.update("INSERT INTO studio_subsystem(code, name, short_name, icon, color, visibility, status, sort_order) VALUES(?,?,?,?,?,'PUBLIC','ACTIVE',?)",
                        s[0], s[1], s[2], s[3], s[4], si++);
            }
            Long sub408 = jdbc.queryForObject("SELECT id FROM studio_subsystem WHERE code='408'", Long.class);
            Long subMath = jdbc.queryForObject("SELECT id FROM studio_subsystem WHERE code='math'", Long.class);
            Long subEng = jdbc.queryForObject("SELECT id FROM studio_subsystem WHERE code='eng'", Long.class);
            Long subGlobal = jdbc.queryForObject("SELECT id FROM studio_subsystem WHERE code='global'", Long.class);
            Object[][] menus = {
                    {subGlobal, "工作台首页", "LayoutDashboard", "dashboard"}, {subGlobal, "题库管理", "Database", "bank-admin"},
                    {subGlobal, "AI 工作台", "Sparkles", "ai-chat"}, {subGlobal, "AI 工坊", "Wand2", "ai-workshop"},
                    {subGlobal, "知识库", "NotebookPen", "kb"}, {subGlobal, "统计看板", "ChartColumn", "stats"},
                    {sub408, "整卷研习", "FileText", "papers-408"}, {sub408, "错题复现", "RotateCcw", "drill-408"},
                    {sub408, "视图管理", "LayoutGrid", "views-408"},
                    {subMath, "整卷研习", "FileText", "papers-math"}, {subMath, "错题复现", "RotateCcw", "drill-math"},
                    {subEng, "英语题库与作文", "BookOpen", "papers-eng"}
            };
            int mi = 0;
            for (Object[] m : menus) {
                jdbc.update("INSERT INTO studio_menu_node(subsystem_id, title, icon, view_key, node_type, hidden, sort_order) VALUES(?,?,?,?, 'PAGE', 0, ?)",
                        m[0], m[1], m[2], m[3], mi++);
            }
        }
    }

    // ==================== 题卡模块 CRUD 与铁律校验 ====================

    @GetMapping("/api/card-modules")
    public ApiResult<List<Map<String, Object>>> cardModules() {
        List<Map<String, Object>> list = jdbc.queryForList("SELECT * FROM studio_card_module ORDER BY sort_order, id");
        for (Map<String, Object> m : list) {
            m.put("fields", jdbc.queryForList("SELECT * FROM studio_card_module_field WHERE module_id=? ORDER BY sort_order, id", m.get("id")));
        }
        return ApiResult.ok(list);
    }

    @PostMapping("/api/card-modules")
    public ApiResult<Map<String, Object>> saveCardModule(@RequestBody Map<String, Object> body) {
        String code = String.valueOf(body.getOrDefault("code", "mod-" + UUID.randomUUID().toString().substring(0, 6)));
        String title = String.valueOf(body.getOrDefault("title", "新模块"));
        List<Map<String, Object>> fields = body.get("fields") instanceof List<?> l ? (List<Map<String, Object>>) l : new ArrayList<>();
        boolean isFixed = body.get("isFixed") != null && Boolean.parseBoolean(String.valueOf(body.get("isFixed")));
        if (body.get("id") != null) {
            long id = Long.parseLong(String.valueOf(body.get("id")));
            Map<String, Object> old = jdbc.queryForList("SELECT * FROM studio_card_module WHERE id=?", id).stream().findFirst().orElseThrow(() -> new BizException(404, "模块不存在"));
            if (toBool(old.get("is_fixed"))) isFixed = true; // 固定模块铁律不可改非固定
        }
        // 字段铁律：字段分必填/可选，每个内置槽恰好一个可无名的兜底字段（fallback=1）
        int fallbackCount = 0;
        for (Map<String, Object> f : fields) {
            if (f.get("fallback") != null && (Boolean.TRUE.equals(f.get("fallback")) || "true".equals(String.valueOf(f.get("fallback"))) || "1".equals(String.valueOf(f.get("fallback"))))) {
                fallbackCount++;
            }
        }
        if (!fields.isEmpty() && fallbackCount != 1) {
            throw new BizException("字段铁律校验失败：每个模块槽必须恰好有 1 个「兜底字段」（当前设置了 " + fallbackCount + " 个）");
        }
        jdbc.update("INSERT INTO studio_card_module(code, slot, title, descr, is_fixed, enabled_by_default, sort_order) VALUES(?,?,?,?,?,1,999) ON DUPLICATE KEY UPDATE title=VALUES(title), descr=VALUES(descr), slot=VALUES(slot)",
                code, String.valueOf(body.getOrDefault("slot", "slot_default")), title, String.valueOf(body.getOrDefault("descr", "")), isFixed ? 1 : 0);
        List<Long> ids = jdbc.queryForList("SELECT id FROM studio_card_module WHERE code=?", Long.class, code);
        long mid = ids.get(0);
        jdbc.update("DELETE FROM studio_card_module_field WHERE module_id=?", mid);
        int order = 0;
        for (Map<String, Object> f : fields) {
            boolean fb = "true".equals(String.valueOf(f.get("fallback")));
            jdbc.update("INSERT INTO studio_card_module_field(module_id, field_key, label, required, fallback, rows_count, placeholder, sort_order) VALUES(?,?,?,?,?,?,?,?)",
                    mid, String.valueOf(f.getOrDefault("fieldKey", f.getOrDefault("field_key", "f" + order))),
                    fb ? "" : String.valueOf(f.getOrDefault("label", "")),
                    toBool(f.get("required")) ? 1 : 0, fb ? 1 : 0,
                    f.get("rowsCount") != null ? Integer.parseInt(String.valueOf(f.get("rowsCount"))) : 3,
                    String.valueOf(f.getOrDefault("placeholder", "")), order++);
        }
        // 模块联动铁律：返回需评估联动的其他模块清单
        List<String> otherModules = jdbc.queryForList("SELECT title FROM studio_card_module WHERE id <> ? ORDER BY sort_order LIMIT 8", String.class, mid);
        return ApiResult.ok(Map.of("id", mid, "linkedModules", otherModules, "linkHint", "修改本模块后请评估上述关联模块的口径是否需同步调整（固定模块不可删除）"));
    }

    @DeleteMapping("/api/card-modules/{id}")
    public ApiResult<Void> deleteCardModule(@PathVariable Long id) {
        Integer fixed = jdbc.queryForObject("SELECT is_fixed FROM studio_card_module WHERE id=?", Integer.class, id);
        if (fixed != null && fixed == 1) throw new BizException("固定模块不可删除（AI 与用户只可修改标题、位置与写法）");
        jdbc.update("DELETE FROM studio_card_module WHERE id=?", id);
        return ApiResult.ok();
    }

    // ==================== 自定义数据模块（元数据 + 字段 + 记录全 CRUD） ====================

    @GetMapping("/api/data-modules")
    public ApiResult<List<Map<String, Object>>> dataModules() {
        List<Map<String, Object>> list = jdbc.queryForList("SELECT * FROM studio_data_module WHERE deleted_at IS NULL ORDER BY id");
        for (Map<String, Object> m : list) {
            m.put("fields", jdbc.queryForList("SELECT * FROM studio_data_module_field WHERE module_id=? ORDER BY sort_order, id", m.get("id")));
            Integer rc = jdbc.queryForObject("SELECT COUNT(*) FROM studio_data_module_record WHERE module_id=?", Integer.class, m.get("id"));
            m.put("recordCount", rc == null ? 0 : rc);
        }
        return ApiResult.ok(list);
    }

    @PostMapping("/api/data-modules")
    public ApiResult<Map<String, Object>> saveDataModule(@RequestBody Map<String, Object> body) {
        String code = body.get("code") != null ? String.valueOf(body.get("code")) : "dm-" + UUID.randomUUID().toString().substring(0, 8);
        String title = String.valueOf(body.getOrDefault("title", "新数据模块"));
        if (body.get("id") != null) {
            jdbc.update("UPDATE studio_data_module SET title=?, descr=?, icon=?, id_prefix=? WHERE id=?",
                    title, String.valueOf(body.getOrDefault("descr", "")), String.valueOf(body.getOrDefault("icon", "Database")), String.valueOf(body.getOrDefault("idPrefix", "R")), body.get("id"));
        } else {
            jdbc.update("INSERT INTO studio_data_module(code, title, short_name, descr, icon, id_prefix) VALUES(?,?,?,?,?,?)",
                    code, title, title, String.valueOf(body.getOrDefault("descr", "")), String.valueOf(body.getOrDefault("icon", "Database")), String.valueOf(body.getOrDefault("idPrefix", "R")));
        }
        return ApiResult.ok(jdbc.queryForMap("SELECT * FROM studio_data_module WHERE code=?", code));
    }

    @DeleteMapping("/api/data-modules/{id}")
    public ApiResult<Void> deleteDataModule(@PathVariable Long id) {
        jdbc.update("UPDATE studio_data_module SET deleted_at=NOW() WHERE id=?", id);
        return ApiResult.ok();
    }

    @PostMapping("/api/data-modules/{id}/fields")
    public ApiResult<Void> saveDataField(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        String key = String.valueOf(body.getOrDefault("fieldKey", "field_" + System.currentTimeMillis()));
        jdbc.update("INSERT INTO studio_data_module_field(module_id, field_key, label, field_type, required, hint, sort_order) VALUES(?,?,?,?,?,?,99) ON DUPLICATE KEY UPDATE label=VALUES(label), field_type=VALUES(field_type), required=VALUES(required), hint=VALUES(hint)",
                id, key, String.valueOf(body.getOrDefault("label", key)), String.valueOf(body.getOrDefault("fieldType", "text")),
                toBool(body.get("required")) ? 1 : 0, String.valueOf(body.getOrDefault("hint", "")));
        return ApiResult.ok();
    }

    @DeleteMapping("/api/data-fields/{fieldId}")
    public ApiResult<Void> deleteDataField(@PathVariable Long fieldId) {
        jdbc.update("DELETE FROM studio_data_module_field WHERE id=?", fieldId);
        return ApiResult.ok();
    }

    @GetMapping("/api/data-modules/{id}/records")
    public ApiResult<List<Map<String, Object>>> dataRecords(@PathVariable Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_data_module_record WHERE module_id=? ORDER BY id DESC", id);
        for (Map<String, Object> r : rows) r.put("body", readMap(String.valueOf(r.get("body_json"))));
        return ApiResult.ok(rows);
    }

    @PostMapping("/api/data-modules/{id}/records")
    public ApiResult<Map<String, Object>> saveDataRecord(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        Map<String, Object> payload = body.get("body") instanceof Map<?, ?> m ? (Map<String, Object>) m : body;
        List<Map<String, Object>> fields = jdbc.queryForList("SELECT field_key, label, required FROM studio_data_module_field WHERE module_id=?", id);
        for (Map<String, Object> f : fields) {
            if (toBool(f.get("required")) && (payload.get(String.valueOf(f.get("field_key"))) == null || String.valueOf(payload.get(String.valueOf(f.get("field_key")))).isBlank())) {
                throw new BizException("字段「" + f.get("label") + "」为必填项");
            }
        }
        long moduleId = id;
        String recordKey;
        if (body.get("id") != null) {
            long rid = Long.parseLong(String.valueOf(body.get("id")));
            jdbc.update("UPDATE studio_data_module_record SET body_json=? WHERE id=? AND module_id=?", writeJson(payload), rid, id);
            recordKey = String.valueOf(jdbc.queryForObject("SELECT record_key FROM studio_data_module_record WHERE id=?", String.class, rid));
        } else {
            Integer seq = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0)+1 FROM studio_data_module_record WHERE module_id=?", Integer.class, id);
            String prefix = jdbc.queryForObject("SELECT id_prefix FROM studio_data_module WHERE id=?", String.class, id);
            recordKey = (prefix == null ? "R" : prefix) + "-" + (seq == null ? 1 : seq);
            jdbc.update("INSERT INTO studio_data_module_record(module_id, record_key, body_json, sort_order) VALUES(?,?,?,?)", moduleId, recordKey, writeJson(payload), seq == null ? 1 : seq);
        }
        return ApiResult.ok(Map.of("recordKey", recordKey));
    }

    @DeleteMapping("/api/data-records/{id}")
    public ApiResult<Void> deleteDataRecord(@PathVariable Long id) {
        jdbc.update("DELETE FROM studio_data_module_record WHERE id=?", id);
        return ApiResult.ok();
    }

    // ==================== 知识库 CRUD ====================

    @GetMapping("/api/kb")
    public ApiResult<List<Map<String, Object>>> kbList(@RequestParam(required = false) String keyword) {
        String like = keyword != null && !keyword.isBlank() ? "%" + keyword + "%" : null;
        if (like != null) {
            return ApiResult.ok(jdbc.queryForList("SELECT * FROM studio_kb_doc WHERE title LIKE ? OR content_md LIKE ? ORDER BY pinned DESC, updated_at DESC", like, like));
        }
        return ApiResult.ok(jdbc.queryForList("SELECT * FROM studio_kb_doc ORDER BY pinned DESC, updated_at DESC"));
    }

    @PostMapping("/api/kb")
    public ApiResult<Map<String, Object>> saveKb(@RequestBody Map<String, Object> body) {
        String title = String.valueOf(body.getOrDefault("title", "未命名笔记"));
        String content = String.valueOf(body.getOrDefault("contentMd", body.getOrDefault("content_md", "")));
        String category = String.valueOf(body.getOrDefault("category", "默认分类"));
        boolean pinned = toBool(body.get("pinned"));
        String spaceKey = String.valueOf(body.getOrDefault("space_key", body.getOrDefault("spaceKey", "default")));
        if (body.get("id") != null) {
            jdbc.update("UPDATE studio_kb_doc SET title=?, category=?, content_md=?, pinned=?, space_key=?, updated_at=NOW(3) WHERE id=?",
                    title, category, content, pinned ? 1 : 0, spaceKey, body.get("id"));
            return ApiResult.ok(jdbc.queryForMap("SELECT * FROM studio_kb_doc WHERE id=?", body.get("id")));
        } else {
            jdbc.update("INSERT INTO studio_kb_doc(space_key, uid, title, category, content_md, pinned) VALUES(?,?,?,?,?,?)",
                    spaceKey, CurrentUser.uid(), title, category, content, pinned ? 1 : 0);
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            return ApiResult.ok(jdbc.queryForMap("SELECT * FROM studio_kb_doc WHERE id=?", id));
        }
    }

    @DeleteMapping("/api/kb/{id}")
    public ApiResult<Void> deleteKb(@PathVariable Long id) {
        jdbc.update("DELETE FROM studio_kb_doc WHERE id=?", id);
        return ApiResult.ok();
    }

    // ==================== 每日一句（分类 / 句子 / 每日安排 全部 CRUD） ====================

    @GetMapping("/api/daily")
    public ApiResult<Map<String, Object>> dailyAll() {
        return ApiResult.ok(Map.of(
                "categories", jdbc.queryForList("SELECT * FROM studio_daily_category ORDER BY sort_order, id"),
                "lines", jdbc.queryForList("SELECT * FROM studio_daily_line ORDER BY id DESC LIMIT 500"),
                "days", jdbc.queryForList("SELECT * FROM studio_daily_quote_day ORDER BY day_date DESC LIMIT 90")
        ));
    }

    @GetMapping("/api/daily/today")
    public ApiResult<Object> todayLine() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT d.*, c.label AS category_label FROM studio_daily_quote_day d JOIN studio_daily_category c ON c.id=d.category_id WHERE d.day_date=?", LocalDate.now());
        if (!rows.isEmpty()) return ApiResult.ok(rows.get(0));
        List<Map<String, Object>> lines = jdbc.queryForList("SELECT * FROM studio_daily_line ORDER BY RAND() LIMIT 1");
        return ApiResult.ok(lines.isEmpty() ? null : lines.get(0));
    }

    @PostMapping("/api/daily/category")
    public ApiResult<Void> saveDailyCategory(@RequestBody Map<String, Object> body) {
        String code = String.valueOf(body.getOrDefault("code", "cat-" + System.currentTimeMillis()));
        String label = String.valueOf(body.getOrDefault("label", "名句"));
        if (body.get("id") != null) {
            jdbc.update("UPDATE studio_daily_category SET label=?, enabled=?, comment=? WHERE id=?", label, toBool(body.getOrDefault("enabled", true)) ? 1 : 0, String.valueOf(body.getOrDefault("comment", "")), body.get("id"));
        } else {
            jdbc.update("INSERT INTO studio_daily_category(code, label) VALUES(?,?)", code, label);
        }
        return ApiResult.ok();
    }

    @PostMapping("/api/daily/line")
    public ApiResult<Void> saveDailyLine(@RequestBody Map<String, Object> body) {
        long catId = Long.parseLong(String.valueOf(body.get("categoryId")));
        String text = String.valueOf(body.getOrDefault("text", ""));
        if (text.isBlank()) throw new BizException("句子正文不能为空");
        if (body.get("id") != null) {
            jdbc.update("UPDATE studio_daily_line SET category_id=?, text=?, character_name=?, source=?, note=? WHERE id=?",
                    catId, text, String.valueOf(body.getOrDefault("characterName", "")), String.valueOf(body.getOrDefault("source", "")), String.valueOf(body.getOrDefault("note", "")), body.get("id"));
        } else {
            jdbc.update("INSERT INTO studio_daily_line(category_id, text, character_name, source, note) VALUES(?,?,?,?,?)",
                    catId, text, String.valueOf(body.getOrDefault("characterName", "")), String.valueOf(body.getOrDefault("source", "")), String.valueOf(body.getOrDefault("note", "")));
        }
        return ApiResult.ok();
    }

    @DeleteMapping("/api/daily/line/{id}")
    public ApiResult<Void> deleteDailyLine(@PathVariable Long id) {
        jdbc.update("DELETE FROM studio_daily_line WHERE id=?", id);
        return ApiResult.ok();
    }

    @PostMapping("/api/daily/day")
    public ApiResult<Void> saveDailyDay(@RequestBody Map<String, Object> body) {
        String day = String.valueOf(body.getOrDefault("dayDate", LocalDate.now().format(DateTimeFormatter.ISO_DATE)));
        long catId = Long.parseLong(String.valueOf(body.get("categoryId")));
        jdbc.update("INSERT INTO studio_daily_quote_day(day_date, category_id, text, comment, verified) VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE text=VALUES(text), comment=VALUES(comment), verified=VALUES(verified)",
                java.sql.Date.valueOf(day), catId, String.valueOf(body.getOrDefault("text", "")), String.valueOf(body.getOrDefault("comment", "")), toBool(body.getOrDefault("verified", true)) ? 1 : 0);
        return ApiResult.ok();
    }

    // ==================== 图片/文件上传（题干插图、复现作答图） ====================

    @PostMapping("/api/files/upload")
    public ApiResult<Map<String, Object>> upload(@RequestParam("file") MultipartFile file, @RequestParam(required = false) String subDir) throws Exception {
        if (file.isEmpty()) throw new BizException("上传文件不能为空");
        String orig = file.getOriginalFilename() == null ? "image.png" : file.getOriginalFilename();
        String ext = orig.contains(".") ? orig.substring(orig.lastIndexOf('.')).toLowerCase() : ".png";
        if (!ext.matches("\\.(png|jpg|jpeg|gif|webp|svg|pdf|md|txt|zip)$")) ext = ".png";
        String day = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        String folder = (subDir != null && subDir.matches("^[a-zA-Z0-9_-]+$")) ? subDir + "/" + day : day;
        File targetDir = new File(uploadDir, folder);
        if (!targetDir.exists()) targetDir.mkdirs();
        String newName = UUID.randomUUID().toString().replace("-", "") + ext;
        File target = new File(targetDir, newName);
        file.transferTo(target);
        String relPath = folder + "/" + newName;
        jdbc.update("INSERT INTO studio_sys_file(uid, original_name, rel_path, mime, size_bytes) VALUES(?,?,?,?,?)",
                CurrentUser.uidOrNull(), orig, relPath, file.getContentType(), target.length());
        return ApiResult.ok(Map.of("url", "/uploads/" + relPath, "relPath", relPath, "name", orig, "size", target.length()));
    }

    @GetMapping("/api/files")
    public ApiResult<List<Map<String, Object>>> files() {
        return ApiResult.ok(jdbc.queryForList("SELECT id, original_name AS originalName, rel_path AS relPath, mime, size_bytes AS sizeBytes, created_at AS createdAt FROM studio_sys_file ORDER BY id DESC LIMIT 300"));
    }

    @DeleteMapping("/api/files/{id}")
    public ApiResult<Void> deleteFile(@PathVariable Long id) throws Exception {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT rel_path FROM studio_sys_file WHERE id=?", id);
        if (!rows.isEmpty()) {
            File f = new File(uploadDir, String.valueOf(rows.get(0).get("rel_path")));
            if (f.exists() && f.getCanonicalPath().startsWith(new File(uploadDir).getCanonicalPath())) f.delete();
        }
        jdbc.update("DELETE FROM studio_sys_file WHERE id=?", id);
        return ApiResult.ok();
    }

    // ==================== 运行时统计看板（数据全部来自真实业务表实时聚合） ====================

    @GetMapping("/api/stats/overview")
    public ApiResult<Map<String, Object>> overview() {
        String uid = CurrentUser.uid();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("questionTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_question", Integer.class));
        out.put("bankTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank", Integer.class));
        out.put("paperTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_paper", Integer.class));
        out.put("bankGroupTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_group", Integer.class));
        out.put("viewTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_def WHERE enabled=1", Integer.class));
        out.put("kbTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_doc", Integer.class));
        out.put("gradedTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_answer_record WHERE uid=?", Integer.class, uid));
        out.put("poolTotal", jdbc.queryForObject("SELECT COUNT(DISTINCT question_id) FROM (SELECT question_id FROM studio_question_user_meta WHERE uid=? AND in_pool=1 AND (pool_manual_out=0 OR pool_manual_out IS NULL) UNION SELECT question_id FROM studio_bank_item WHERE bank_id IN (SELECT id FROM studio_bank WHERE kind='WRONG')) t WHERE question_id NOT IN (SELECT question_id FROM studio_question_user_meta WHERE uid=? AND pool_manual_out=1)", Integer.class, uid, uid));
        out.put("studySeconds", jdbc.queryForObject("SELECT COALESCE(SUM(seconds),0) FROM studio_study_time_log WHERE uid=?", Integer.class, uid));
        out.put("todaySeconds", jdbc.queryForObject("SELECT COALESCE(SUM(seconds),0) FROM studio_study_time_log WHERE uid=? AND DATE(created_at)=CURDATE()", Integer.class, uid));
        out.put("avgScoreRatio", jdbc.queryForObject("SELECT ROUND(COALESCE(SUM(got_score)/NULLIF(SUM(max_score),0),0)*100, 1) FROM studio_answer_record WHERE uid=?", BigDecimal.class, uid));
        out.put("byType", jdbc.queryForList("SELECT q_type AS qType, COUNT(*) AS count FROM studio_question GROUP BY q_type"));
        out.put("drillDist", jdbc.queryForList("SELECT state, COUNT(*) AS count FROM studio_drill_state WHERE uid=? GROUP BY state", uid));
        out.put("recentReports", jdbc.queryForList("SELECT id, title, created_at FROM studio_report_file WHERE uid=? ORDER BY id DESC LIMIT 6", uid));
        return ApiResult.ok(out);
    }

    private boolean toBool(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        return "true".equalsIgnoreCase(String.valueOf(o)) || "1".equals(String.valueOf(o));
    }

    private String writeJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private Map<String, Object> readMap(String s) {
        try { return objectMapper.readValue(s, Map.class); } catch (Exception e) { return Map.of(); }
    }
}
