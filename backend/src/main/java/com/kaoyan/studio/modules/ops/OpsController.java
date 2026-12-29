package com.kaoyan.studio.modules.ops;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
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
    private final String uploadDir;
    private final UndoService undoService;

    public OpsController(JdbcTemplate jdbc, @Value("${kaoyan.upload-dir}") String uploadDir,
                         UndoService undoService) {
        this.jdbc = jdbc;
        this.uploadDir = uploadDir;
        this.undoService = undoService;
    }

    // ==================== 初始化种子数据 ====================

    @Override
    public void run(ApplicationArguments args) {
        // 确保全局唯一错题库存在
        List<Map<String, Object>> wrongs = jdbc.queryForList("SELECT id FROM studio_bank WHERE kind='WRONG' LIMIT 1");
        if (wrongs.isEmpty()) {
            jdbc.update("INSERT INTO studio_bank(code, name, kind, color, descr, builtin, sort_order) VALUES('global-wrong','错题库','WRONG','#B54736','全局唯一错题库（不按科目隔离，可自定义分类收纳）',1,0)");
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
                    {subGlobal, "AI 工作台", "Sparkles", "ai-chat"}, {subGlobal, "AI 工坊", "KeyRound", "ai-studio"},
                    {subGlobal, "统计看板", "ChartColumn", "stats"},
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

    // 每日一句已迁移至独立模块 com.kaoyan.studio.modules.daily（旧排期/单数分类接口/内存游标接口已移除）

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
        out.put("bankGroupTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_group WHERE scope_type='SYSTEM' OR (scope_type='USER' AND uid=?)", Integer.class, uid));
        out.put("viewTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_def WHERE enabled=1 AND (scope_type='SYSTEM' OR (scope_type='USER' AND uid=?))", Integer.class, uid));
        out.put("gradedTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_answer_record WHERE uid=?", Integer.class, uid));
        out.put("poolTotal", jdbc.queryForObject("SELECT COUNT(*) FROM studio_wrong_pool_item WHERE uid=? AND status='IN'", Integer.class, uid));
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
}
