package com.kaoyan.studio.modules.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.undo.UndoService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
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
    private final UndoService undoService;
    private final AiEngine aiEngine;

    public OpsController(JdbcTemplate jdbc, ObjectMapper objectMapper, @Value("${kaoyan.upload-dir}") String uploadDir,
                         UndoService undoService, AiEngine aiEngine) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.uploadDir = uploadDir;
        this.undoService = undoService;
        this.aiEngine = aiEngine;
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

    @PreAuthorize("hasAuthority('content:write')")
    @GetMapping("/api/card-modules")
    public ApiResult<List<Map<String, Object>>> cardModules() {
        List<Map<String, Object>> list = jdbc.queryForList("SELECT * FROM studio_card_module ORDER BY sort_order, id");
        for (Map<String, Object> m : list) {
            m.put("fields", jdbc.queryForList("SELECT * FROM studio_card_module_field WHERE module_id=? ORDER BY sort_order, id", m.get("id")));
        }
        return ApiResult.ok(list);
    }

    @PreAuthorize("hasAuthority('content:write')")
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

    @PreAuthorize("hasAuthority('content:write')")
    @DeleteMapping("/api/card-modules/{id}")
    public ApiResult<Map<String, Object>> deleteCardModule(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "card-module", "id", id)));
    }

    // ==================== 自定义数据模块（元数据 + 字段 + 记录全 CRUD） ====================

    @PreAuthorize("hasAuthority('content:write')")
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

    @PreAuthorize("hasAuthority('content:write')")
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

    @PreAuthorize("hasAuthority('content:write')")
    @DeleteMapping("/api/data-modules/{id}")
    public ApiResult<Map<String, Object>> deleteDataModule(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "data-module", "id", id)));
    }

    @GetMapping("/api/data-modules/deleted/list")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<List<Map<String, Object>>> deletedDataModules() {
        return ApiResult.ok(jdbc.queryForList("SELECT * FROM studio_data_module WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC"));
    }

    @PostMapping("/api/data-modules/{id}/restore")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> restoreDataModule(@PathVariable Long id) {
        jdbc.update("UPDATE studio_data_module SET deleted_at=NULL WHERE id=? AND deleted_at IS NOT NULL", id);
        return ApiResult.ok(jdbc.queryForMap("SELECT * FROM studio_data_module WHERE id=?", id));
    }

    @PreAuthorize("hasAuthority('content:write')")
    @PostMapping("/api/data-modules/{id}/fields")
    public ApiResult<Void> saveDataField(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        String key = String.valueOf(body.getOrDefault("fieldKey", "field_" + System.currentTimeMillis()));
        jdbc.update("INSERT INTO studio_data_module_field(module_id, field_key, label, field_type, required, hint, sort_order) VALUES(?,?,?,?,?,?,99) ON DUPLICATE KEY UPDATE label=VALUES(label), field_type=VALUES(field_type), required=VALUES(required), hint=VALUES(hint)",
                id, key, String.valueOf(body.getOrDefault("label", key)), String.valueOf(body.getOrDefault("fieldType", "text")),
                toBool(body.get("required")) ? 1 : 0, String.valueOf(body.getOrDefault("hint", "")));
        return ApiResult.ok();
    }

    @PreAuthorize("hasAuthority('content:write')")
    @DeleteMapping("/api/data-fields/{fieldId}")
    public ApiResult<Map<String, Object>> deleteDataField(@PathVariable Long fieldId) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "data-field", "id", fieldId)));
    }

    @PreAuthorize("hasAuthority('content:write')")
    @GetMapping("/api/data-modules/{id}/records")
    public ApiResult<List<Map<String, Object>>> dataRecords(@PathVariable Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_data_module_record WHERE module_id=? ORDER BY id DESC", id);
        for (Map<String, Object> r : rows) r.put("body", readMap(String.valueOf(r.get("body_json"))));
        return ApiResult.ok(rows);
    }

    @PreAuthorize("hasAuthority('content:write')")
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

    @PreAuthorize("hasAuthority('content:write')")
    @DeleteMapping("/api/data-records/{id}")
    public ApiResult<Map<String, Object>> deleteDataRecord(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "data-record", "id", id)));
    }

    // ==================== 知识库 CRUD ====================

    @PreAuthorize("hasAuthority('study:self') or hasAuthority('content:read')")
    @GetMapping("/api/kb")
    public ApiResult<List<Map<String, Object>>> kbList(@RequestParam(required = false) String keyword) {
        String uid = CurrentUser.uid();
        String like = keyword != null && !keyword.isBlank() ? "%" + keyword + "%" : null;
        if (like != null) {
            return ApiResult.ok(jdbc.queryForList("SELECT * FROM studio_kb_doc WHERE (uid=? OR uid IS NULL) AND (title LIKE ? OR content_md LIKE ?) ORDER BY pinned DESC, updated_at DESC", uid, like, like));
        }
        return ApiResult.ok(jdbc.queryForList("SELECT * FROM studio_kb_doc WHERE uid=? OR uid IS NULL ORDER BY pinned DESC, updated_at DESC", uid));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/kb")
    public ApiResult<Map<String, Object>> saveKb(@RequestBody Map<String, Object> body) {
        String title = String.valueOf(body.getOrDefault("title", "未命名笔记"));
        String content = String.valueOf(body.getOrDefault("contentMd", body.getOrDefault("content_md", "")));
        String category = String.valueOf(body.getOrDefault("category", "默认分类"));
        boolean pinned = toBool(body.get("pinned"));
        String spaceKey = String.valueOf(body.getOrDefault("space_key", body.getOrDefault("spaceKey", "default")));
        if (body.get("id") != null) {
            boolean canEditGlobal = SecurityContextHolder.getContext().getAuthentication() != null
                    && SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream()
                        .anyMatch(a -> "content:write".equals(a.getAuthority()));
            int updated = jdbc.update("UPDATE studio_kb_doc SET title=?, category=?, content_md=?, pinned=?, space_key=?, updated_at=NOW(3) WHERE id=? AND (uid=? OR (uid IS NULL AND ?))",
                    title, category, content, pinned ? 1 : 0, spaceKey, body.get("id"), CurrentUser.uid(), canEditGlobal ? 1 : 0);
            if (updated == 0) throw new BizException(403, "无权修改其他用户的知识库笔记");
            return ApiResult.ok(jdbc.queryForMap("SELECT * FROM studio_kb_doc WHERE id=?", body.get("id")));
        } else {
            jdbc.update("INSERT INTO studio_kb_doc(space_key, uid, title, category, content_md, pinned) VALUES(?,?,?,?,?,?)",
                    spaceKey, CurrentUser.uid(), title, category, content, pinned ? 1 : 0);
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            return ApiResult.ok(jdbc.queryForMap("SELECT * FROM studio_kb_doc WHERE id=?", id));
        }
    }

    @PreAuthorize("hasAuthority('study:self')")
    @DeleteMapping("/api/kb/{id}")
    public ApiResult<Map<String, Object>> deleteKb(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "kb", "id", id)));
    }

    // ==================== 每日一句（分类 / 句子 / 每日安排 全部 CRUD） ====================

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/daily")
    public ApiResult<Map<String, Object>> dailyAll() {
        return ApiResult.ok(Map.of(
                "categories", jdbc.queryForList("SELECT * FROM studio_daily_category ORDER BY sort_order, id"),
                "lines", jdbc.queryForList("SELECT * FROM studio_daily_line ORDER BY id DESC LIMIT 500"),
                "days", jdbc.queryForList("SELECT * FROM studio_daily_quote_day ORDER BY day_date DESC LIMIT 90")
        ));
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/daily/today")
    public ApiResult<Object> todayLine() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT d.*, c.label AS category_label FROM studio_daily_quote_day d JOIN studio_daily_category c ON c.id=d.category_id WHERE d.day_date=?", LocalDate.now());
        if (!rows.isEmpty()) return ApiResult.ok(rows.get(0));
        List<Map<String, Object>> lines = jdbc.queryForList("SELECT * FROM studio_daily_line ORDER BY RAND() LIMIT 1");
        return ApiResult.ok(lines.isEmpty() ? null : lines.get(0));
    }

    @PreAuthorize("hasAuthority('content:write')")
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

    @PreAuthorize("hasAuthority('content:write')")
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

    @PreAuthorize("hasAuthority('content:write')")
    @DeleteMapping("/api/daily/line/{id}")
    public ApiResult<Map<String, Object>> deleteDailyLine(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "daily-line", "id", id)));
    }

    @PreAuthorize("hasAuthority('content:write')")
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
    @PreAuthorize("hasAuthority('study:self')")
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

    @PreAuthorize("hasAuthority('content:write')")
    @GetMapping("/api/files")
    public ApiResult<List<Map<String, Object>>> files() {
        return ApiResult.ok(jdbc.queryForList("SELECT id, original_name AS originalName, rel_path AS relPath, mime, size_bytes AS sizeBytes, created_at AS createdAt FROM studio_sys_file ORDER BY id DESC LIMIT 300"));
    }

    @PreAuthorize("hasAuthority('content:write')")
    @DeleteMapping("/api/files/{id}")
    public ApiResult<Map<String, Object>> deleteFile(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "file", "id", id)));
    }

    // ==================== 每日一句 AI 解析 / 生成 / 校验（P2-4） ====================

    @PostMapping("/api/daily/parse")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> parseDailyText(@RequestBody Map<String, Object> body) {
        String raw = String.valueOf(body.getOrDefault("text", ""));
        long catId = body.get("categoryId") != null ? Long.parseLong(String.valueOf(body.get("categoryId"))) : defaultDailyCategoryId();
        if (raw.isBlank()) throw new BizException("请提供要解析的文本内容");
        List<Map<String, Object>> items = new ArrayList<>();
        try {
            String out = aiEngine.callText(
                "你是名句解析助手。从用户文本中抽取适合考研每日一句的佳句（名言、哲理句、激励句），输出纯 JSON 数组，每项字段：text(句子正文), characterName(人物/出处人物，可空), source(出处书名，可空), note(简短赏析，可空)。不要输出多余解释。",
                raw.length() > 6000 ? raw.substring(0, 6000) : raw, 3000);
            String json = extractJsonArray(out);
            if (json != null) {
                for (Object o : objectMapper.readValue(json, List.class)) {
                    if (o instanceof Map<?, ?> m) items.add(normalizeDailyItem(m, catId));
                }
            }
        } catch (Exception ignored) {}
        if (items.isEmpty()) {
            // AI 不可用或返回非 JSON 时的确定性规则兜底：按标点/换行拆分非空句段
            for (String part : raw.split("[\r\n]+|[。！？]\s*")) {
                String s = part.trim();
                if (s.length() >= 6 && s.length() <= 160) items.add(Map.of("categoryId", catId, "text", s, "characterName", "", "source", "", "note", ""));
            }
        }
        return ApiResult.ok(Map.of("items", items, "count", items.size()));
    }

    @PostMapping("/api/daily/gen")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> genDailyLines(@RequestBody Map<String, Object> body) {
        long catId = body.get("categoryId") != null ? Long.parseLong(String.valueOf(body.get("categoryId"))) : defaultDailyCategoryId();
        String label = jdbc.queryForObject("SELECT label FROM studio_daily_category WHERE id=?", String.class, catId);
        int count = body.get("count") != null ? Math.max(1, Math.min(20, Integer.parseInt(String.valueOf(body.get("count"))))) : 5;
        String theme = String.valueOf(body.getOrDefault("theme", label != null ? label : "考研励志"));
        String out = aiEngine.callText(
            "你是考研每日一句编辑。生成 " + count + " 条不同出处、真实可信、适合「" + theme + "」主题的佳句，严禁编造名人名言出处。输出纯 JSON 数组，每项字段：text(句子正文), characterName(作者/人物), source(出处，无确切出处则写“谚语”或留空，不要虚构书名), note(30字内赏析)。不要输出多余解释。",
            "请生成 " + count + " 条关于「" + theme + "」的佳句", 3000);
        List<Map<String, Object>> items = new ArrayList<>();
        String json = extractJsonArray(out);
        if (json != null) {
            try {
                for (Object o : objectMapper.readValue(json, List.class)) {
                    if (o instanceof Map<?, ?> m) items.add(normalizeDailyItem(m, catId));
                }
            } catch (Exception e) { throw new BizException("生成结果解析失败：" + e.getMessage()); }
        }
        if (items.isEmpty()) throw new BizException("AI 未返回可用的佳句，请重试");
        int saved = 0;
        if (Boolean.parseBoolean(String.valueOf(body.getOrDefault("save", false)))) {
            for (Map<String, Object> it : items) {
                jdbc.update("INSERT INTO studio_daily_line(category_id, text, character_name, source, note) VALUES(?,?,?,?,?)",
                        catId, it.get("text"), it.get("characterName"), it.get("source"), it.get("note"));
                saved++;
            }
        }
        return ApiResult.ok(Map.of("items", items, "count", items.size(), "saved", saved));
    }

    @PostMapping("/api/daily/verify")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> verifyDailyLine(@RequestBody Map<String, Object> body) {
        String text = String.valueOf(body.getOrDefault("text", ""));
        if (text.isBlank()) throw new BizException("请提供要核查的句子");
        String source = String.valueOf(body.getOrDefault("source", ""));
        String author = String.valueOf(body.getOrDefault("characterName", ""));
        String out = aiEngine.callText(
            "你是严谨的名言出处核查助手。核查给定句子、作者与出处是否匹配可信，不确定时明确说明不确定，严禁编造。输出纯 JSON 对象：{verdict: '可信'|'存疑'|'不建议采用', note: '30字内说明'}。",
            "句子：" + text + "\n作者：" + author + "\n出处：" + source, 800);
        String note = out, verdict = "存疑";
        try {
            int s = out.indexOf('{'), e = out.lastIndexOf('}');
            if (s >= 0 && e > s) {
                Map<?, ?> m = objectMapper.readValue(out.substring(s, e + 1), Map.class);
                verdict = String.valueOf( (m.get("verdict") != null ? m.get("verdict") : verdict) );
                note = String.valueOf( (m.get("note") != null ? m.get("note") : out) );
            }
        } catch (Exception ignored) {}
        return ApiResult.ok(Map.of("verdict", verdict, "note", note));
    }

    @GetMapping("/api/ops/logs")
    @PreAuthorize("hasAuthority('ops:system') or hasAuthority('audit:read') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> runtimeLogs(@RequestParam(defaultValue = "out") String type,
                                                       @RequestParam(defaultValue = "200") int lines) throws Exception {
        int limit = Math.max(1, Math.min(1000, lines));
        String name = "err".equalsIgnoreCase(type) ? "backend-8788.err.log" : "backend-8788.out.log";
        File dir = new File("E:/0/考研/智能体工作空间/kaoyan-studio/runtime/logs");
        File f = new File(dir, name);
        if (!f.exists()) {
            // 兜底：在运行目录下找任何 backend-*.err.log / out.log
            File[] found = dir.listFiles((d, n) -> n.endsWith(name));
            if (found != null && found.length > 0) f = found[0];
        }
        List<String> tail = new ArrayList<>();
        if (f.exists()) {
            List<String> all = Files.readAllLines(f.toPath());
            int from = Math.max(0, all.size() - limit);
            tail = all.subList(from, all.size());
        }
        return ApiResult.ok(Map.of("file", f.getName(), "exists", f.exists(), "lines", tail, "count", tail.size()));
    }

    private long defaultDailyCategoryId() {
        List<Long> ids = jdbc.queryForList("SELECT id FROM studio_daily_category ORDER BY sort_order, id LIMIT 1", Long.class);
        if (!ids.isEmpty()) return ids.get(0);
        jdbc.update("INSERT INTO studio_daily_category(code, label) VALUES('default','名句')");
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    private String extractJsonArray(String s) {
        if (s == null) return null;
        int a = s.indexOf('['), b = s.lastIndexOf(']');
        return a >= 0 && b > a ? s.substring(a, b + 1) : null;
    }

    private Map<String, Object> normalizeDailyItem(Map<?, ?> m, long catId) {
        String text = String.valueOf( (m.get("text") != null ? m.get("text") : "") ).trim();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("categoryId", catId);
        out.put("text", text);
        out.put("characterName", String.valueOf( (m.get("characterName") != null ? m.get("characterName") : "") ));
        out.put("source", String.valueOf( (m.get("source") != null ? m.get("source") : "") ));
        out.put("note", String.valueOf( (m.get("note") != null ? m.get("note") : "") ));
        return out;
    }

    // ==================== 运行时统计看板（数据全部来自真实业务表实时聚合） ====================

    @PreAuthorize("hasAnyAuthority('study:self','content:read')")
    @GetMapping("/api/stats/overview")
    public ApiResult<Map<String, Object>> overview() {
        String uid = CurrentUser.uid();
        Map<String, Object> out = new LinkedHashMap<>();
        var authObj = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        boolean canManageContent = authObj != null && authObj.getAuthorities().stream()
                .anyMatch(a -> "content:write".equals(a.getAuthority()) || "system:admin".equals(a.getAuthority()));
        String readableQSql = "(q.uid=? OR q.id IN (SELECT bi.question_id FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id WHERE b.scope_type='SYSTEM' OR (b.scope_type='USER' AND b.uid=?)))";
        out.put("questionTotal", canManageContent
                ? jdbc.queryForObject("SELECT COUNT(*) FROM studio_question", Integer.class)
                : jdbc.queryForObject("SELECT COUNT(*) FROM studio_question q WHERE " + readableQSql, Integer.class, uid, uid));
        out.put("bankTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank WHERE scope_type='SYSTEM' OR (scope_type='USER' AND uid=?)", Integer.class, uid));
        out.put("paperTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_paper WHERE scope_type='SYSTEM' OR (scope_type='USER' AND uid=?)", Integer.class, uid));
        out.put("bankGroupTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_group WHERE scope_type='SYSTEM' OR (scope_type='USER' AND uid=?)", Integer.class, uid));
        out.put("viewTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_def WHERE enabled=1 AND (scope_type='SYSTEM' OR (scope_type='USER' AND uid=?))", Integer.class, uid));
        out.put("kbTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_doc WHERE uid=? OR uid IS NULL", Integer.class, uid));
        out.put("gradedTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_answer_record WHERE uid=?", Integer.class, uid));
        out.put("poolTotal", jdbc.queryForObject("SELECT COUNT(DISTINCT question_id) FROM (SELECT question_id FROM studio_question_user_meta WHERE uid=? AND in_pool=1 AND (pool_manual_out=0 OR pool_manual_out IS NULL) UNION SELECT bi.question_id FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id WHERE b.kind='WRONG' AND b.scope_type='USER' AND b.uid=?) t WHERE question_id NOT IN (SELECT question_id FROM studio_question_user_meta WHERE uid=? AND pool_manual_out=1)", Integer.class, uid, uid, uid));
        out.put("studySeconds", jdbc.queryForObject("SELECT COALESCE(SUM(seconds),0) FROM studio_study_time_log WHERE uid=?", Integer.class, uid));
        out.put("todaySeconds", jdbc.queryForObject("SELECT COALESCE(SUM(seconds),0) FROM studio_study_time_log WHERE uid=? AND DATE(created_at)=CURDATE()", Integer.class, uid));
        out.put("avgScoreRatio", jdbc.queryForObject("SELECT ROUND(COALESCE(SUM(got_score)/NULLIF(SUM(max_score),0),0)*100, 1) FROM studio_answer_record WHERE uid=?", BigDecimal.class, uid));
        out.put("byType", canManageContent
                ? jdbc.queryForList("SELECT q_type AS qType, COUNT(*) AS count FROM studio_question GROUP BY q_type")
                : jdbc.queryForList("SELECT q_type AS qType, COUNT(*) AS count FROM studio_question q WHERE " + readableQSql + " GROUP BY q_type", uid, uid));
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
