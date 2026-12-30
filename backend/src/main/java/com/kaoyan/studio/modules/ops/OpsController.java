package com.kaoyan.studio.modules.ops;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.undo.UndoService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

@RestController
public class OpsController implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final String uploadDir;
    private final UndoService undoService;
    private final Environment env;

    public OpsController(JdbcTemplate jdbc, @Value("${kaoyan.upload-dir}") String uploadDir,
                         UndoService undoService, Environment env) {
        this.jdbc = jdbc;
        this.uploadDir = uploadDir;
        this.undoService = undoService;
        this.env = env;
    }

    // ==================== 初始化种子数据 ====================

    @Override
    public void run(ApplicationArguments args) {
        // 错题池（studio_wrong_pool_item）随用户行为自然生成，不再预置 kind='WRONG' 的题库壳。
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
                    {sub408, "整卷研习", "FileText", "papers-408"}, {sub408, "错题", "RotateCcw", "drill-408"},
                    {sub408, "视图管理", "LayoutGrid", "views-408"},
                    {subMath, "整卷研习", "FileText", "papers-math"}, {subMath, "错题", "RotateCcw", "drill-math"},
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
    @PreAuthorize("hasAuthority('ops:system') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> runtimeLogs(@RequestParam(defaultValue = "app") String type,
                                                       @RequestParam(defaultValue = "300") int lines,
                                                       @RequestParam(required = false) String file) throws Exception {
        int limit = Math.max(1, Math.min(2000, lines));
        String channel = switch (type == null ? "app" : type.toLowerCase()) {
            case "err" -> "err";
            case "out" -> "out";
            default -> "app";
        };
        String port = env.getProperty("server.port", "8788");
        String userDir = System.getProperty("user.dir", ".");
        File logsDir = new File(userDir, "logs");
        File active;
        File logDir;
        if ("app".equals(channel)) {
            // 主通道：读取 Logback 实时写入的滚动日志文件（不再依赖启动脚本控制台管道）
            String logFileName = env.getProperty("logging.file.name", "logs/backend.log");
            active = new File(logFileName).isAbsolute() ? new File(logFileName) : new File(userDir, logFileName);
            logDir = active.getParentFile() != null ? active.getParentFile() : new File(userDir);
        } else {
            String suffix = "err".equals(channel) ? ".err.log" : ".out.log";
            active = new File(logsDir, "backend-" + port + suffix);
            if (!active.exists()) {
                // 兼容自定义端口：在同目录按后缀匹配最近修改的 backend-*.{err,out}.log
                File[] found = logsDir.listFiles((d, n) -> n.startsWith("backend-") && n.endsWith(suffix));
                if (found != null && found.length > 0) {
                    Arrays.sort(found, Comparator.comparingLong(File::lastModified).reversed());
                    active = found[0];
                }
            }
            logDir = logsDir;
        }
        String baseName = active.getName();
        // 活动文件 + 滚动归档（base 名后缀变体），按修改时间倒序，供前端切换并跟随最新
        List<Map<String, Object>> files = new ArrayList<>();
        if (logDir.isDirectory()) {
            File[] candidates = logDir.listFiles((d, n) -> n.equals(baseName) || n.startsWith(baseName + "."));
            if (candidates != null) {
                Arrays.sort(candidates, Comparator.comparingLong(File::lastModified).reversed());
                for (File c : candidates) {
                    if (!c.isFile()) continue;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", c.getName());
                    item.put("sizeBytes", c.length());
                    item.put("modifiedAt", fileTime(c));
                    item.put("active", c.getName().equals(baseName));
                    files.add(item);
                    if (files.size() >= 30) break;
                }
            }
        }
        File f = active;
        if (file != null && !file.isBlank()) {
            // 只接受同族文件名，禁止路径穿越
            String name = file.trim();
            if (!name.contains("/") && !name.contains("\\") && (name.equals(baseName) || name.startsWith(baseName + "."))) {
                File picked = new File(logDir, name);
                if (picked.isFile()) f = picked;
            }
        } else if (!active.isFile() && !files.isEmpty()) {
            // 活动文件缺失（刚滚动或外部改名）时退回最新的同族文件
            f = new File(logDir, String.valueOf(files.get(0).get("name")));
        }
        List<String> tail = new ArrayList<>();
        long sizeBytes = 0L;
        if (f.exists() && f.isFile()) {
            Path p = f.toPath();
            sizeBytes = Files.size(p);
            tail = tailLines(p, limit);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("channel", channel);
        out.put("file", f.getName());
        out.put("activeFile", baseName);
        out.put("exists", f.exists());
        out.put("sizeBytes", sizeBytes);
        out.put("modifiedAt", f.exists() ? fileTime(f) : null);
        out.put("files", files);
        out.put("lines", tail);
        out.put("count", tail.size());
        return ApiResult.ok(out);
    }

    /** 文件最后修改时间，格式与前端展示一致。 */
    static String fileTime(File file) {
        try {
            return java.time.LocalDateTime
                    .ofInstant(Files.getLastModifiedTime(file.toPath()).toInstant(), java.time.ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) {
            return null;
        }
    }

    /** 从文件尾部反向分块读取最后 N 行，避免整文件读入内存导致大日志 OOM。 */
    static List<String> tailLines(Path path, int limit) throws Exception {
        int chunkSize = 64 * 1024;
        int maxScanBytes = 16 * 1024 * 1024;
        List<byte[]> chunks = new ArrayList<>();
        int newlineCount = 0;
        long pos;
        try (SeekableByteChannel ch = Files.newByteChannel(path, StandardOpenOption.READ)) {
            pos = ch.size();
            long cursor = pos;
            while (cursor > 0 && newlineCount <= limit && (pos - cursor) < maxScanBytes) {
                int n = (int) Math.min(chunkSize, cursor);
                cursor -= n;
                ByteBuffer buf = ByteBuffer.allocate(n);
                ch.position(cursor);
                int read = ch.read(buf);
                if (read <= 0) break;
                byte[] bytes = new byte[read];
                System.arraycopy(buf.array(), 0, bytes, 0, read);
                chunks.add(bytes);
                for (byte b : bytes) if (b == '\n') newlineCount++;
            }
            long totalBytes = 0;
            for (byte[] b : chunks) totalBytes += b.length;
            if (totalBytes == 0) return new ArrayList<>();
            byte[] merged = new byte[(int) totalBytes];
            int offset = 0;
            for (int i = chunks.size() - 1; i >= 0; i--) {
                byte[] part = chunks.get(i);
                System.arraycopy(part, 0, merged, offset, part.length);
                offset += part.length;
            }
            String text = new String(merged, StandardCharsets.UTF_8);
            if (cursor > 0) {
                int firstNl = text.indexOf('\n');
                text = firstNl >= 0 ? text.substring(firstNl + 1) : "";
            }
            text = text.replace("\r\n", "\n");
            String[] arr = text.split("\n", -1);
            List<String> all = new ArrayList<>(Arrays.asList(arr));
            if (!all.isEmpty() && all.get(all.size() - 1).isEmpty()) all.remove(all.size() - 1);
            int from = Math.max(0, all.size() - limit);
            List<String> result = new ArrayList<>(all.size() - from);
            for (String s : all.subList(from, all.size())) {
                result.add(s.replaceAll("\u001B\\[[;\\d]*[ -/]*[@-~]", ""));
            }
            return result;
        }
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
