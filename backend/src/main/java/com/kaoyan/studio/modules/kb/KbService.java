package com.kaoyan.studio.modules.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import com.kaoyan.studio.security.PermissionCatalog;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 知识文档服务：文档生命周期 + 可见性校验 + 配额 + 分块落库。
 * 铁律：所有读写都以当前登录人身份执行；私有文档只本人可见，公共（SYSTEM）文档全站可读，
 * 越权访问一律 403，不做「先查后判」以外的任何旁路。
 */
@Service
public class KbService {

    /** 单用户文档上限（文件夹批量上传时按目录收资料，放宽到 2000 篇） */
    private static final int MAX_DOCS_PER_USER = 2000;
    /** 单文件上限：与 spring.servlet.multipart.max-file-size 及 nginx client_max_body_size 对齐（500MB） */
    private static final long MAX_FILE_BYTES = 500L * 1024 * 1024;
    /** 单文档字符上限（MEDIUMTEXT 16MB 内留足余量）；超出不做静默截断，统一在正文开头标记「部分导入」及缺失范围（方案 9.7） */
    static final int MAX_CHARS = 1_500_000;
    /** 后台解析队列上限：超出后明确失败，避免无限堆积吃光内存 */
    private static final int PARSE_QUEUE_CAPACITY = 64;

    private final JdbcTemplate jdbc;
    private final KbParseService parseService;
    private final KbChunkService chunkService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String uploadDir;
    private final KbFolderService folderService;
    private final com.kaoyan.studio.modules.kb.v2.KbRevisionService revisionService;
    private final com.kaoyan.studio.modules.kb.v2.KbOutboxService outboxService;
    /** 大文件解析池：上传立即返回，解析在后台跑，避免 HTTP 超时；并发 2 控制内存峰值，队列有界 */
    private final ThreadPoolExecutor parsePool = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(PARSE_QUEUE_CAPACITY), r -> {
                Thread t = new Thread(r, "kb-parse");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.AbortPolicy());
    /** 可选注入：单篇重建后把文档送入 V2 向量索引流水线（测试中可缺省） */
    private EmbeddingService embeddingService;

    @Autowired(required = false)
    public void setEmbeddingService(EmbeddingService embeddingService) {
        this.embeddingService = embeddingService;
    }

    public KbService(JdbcTemplate jdbc, KbParseService parseService, KbChunkService chunkService,
                     @Value("${kaoyan.upload-dir}") String uploadDir,
                     KbFolderService folderService,
                     com.kaoyan.studio.modules.kb.v2.KbRevisionService revisionService,
                     com.kaoyan.studio.modules.kb.v2.KbOutboxService outboxService) {
        this.jdbc = jdbc;
        this.parseService = parseService;
        this.chunkService = chunkService;
        this.uploadDir = uploadDir;
        this.folderService = folderService;
        this.revisionService = revisionService;
        this.outboxService = outboxService;
    }

    // ==================== 通用 ====================

    private String uid() {
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        return uid;
    }

    private boolean hasPerm(String code) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> code.equals(a.getAuthority()));
    }

    static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    // ==================== 概览与列表 ====================

    public Map<String, Object> overview() {
        String uid = uid();
        Map<String, Object> out = new LinkedHashMap<>();
        // 外部资料（上传/粘贴）与业务自动索引分开统计，避免首页把「题目索引」当成用户文档
        out.put("myDocs", count("SELECT COUNT(*) FROM studio_kb_document WHERE uid=? AND source_type<>'BUSINESS' AND delete_state='NORMAL'", uid));
        out.put("publicDocs", count("SELECT COUNT(*) FROM studio_kb_document WHERE scope_type='SYSTEM' AND source_type<>'BUSINESS' AND delete_state='NORMAL'"));
        out.put("myChunks", count("SELECT COUNT(*) FROM studio_kb_chunk c JOIN studio_kb_document d ON d.id=c.doc_id WHERE d.uid=? AND d.source_type<>'BUSINESS' AND d.status='READY' AND d.delete_state='NORMAL'", uid));
        out.put("publicChunks", count("SELECT COUNT(*) FROM studio_kb_chunk c JOIN studio_kb_document d ON d.id=c.doc_id WHERE d.scope_type='SYSTEM' AND d.source_type<>'BUSINESS' AND d.status='READY' AND d.delete_state='NORMAL'"));
        out.put("failedDocs", count("SELECT COUNT(*) FROM studio_kb_document WHERE uid=? AND source_type<>'BUSINESS' AND status='FAILED' AND delete_state='NORMAL'", uid));
        out.put("bizChunks", count("SELECT COUNT(*) FROM studio_kb_chunk c JOIN studio_kb_document d ON d.id=c.doc_id WHERE d.uid=? AND d.source_type='BUSINESS' AND d.status='READY' AND d.delete_state='NORMAL'", uid));
        out.put("sharedDocs", count("SELECT COUNT(*) FROM studio_kb_document d WHERE d.delete_state='NORMAL' AND d.source_type<>'BUSINESS' AND d.uid<>? AND d.scope_type<>'SYSTEM' AND d.id IN (SELECT s.doc_id FROM studio_kb_share s WHERE (s.grantee_type='USER' AND s.grantee_id=?) OR (s.grantee_type='ROLE' AND s.grantee_id IN (SELECT r.code FROM studio_sys_role r JOIN studio_sys_user_role ur ON ur.role_id=r.id WHERE ur.user_id=?)))", uid, uid, uid));
        Map<String, Object> sources = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT ref_type AS refType, COUNT(*) AS cnt FROM studio_kb_source WHERE uid=? GROUP BY ref_type", uid)) {
            sources.put(String.valueOf(r.get("refType")), r.get("cnt"));
        }
        out.put("sources", sources);
        out.put("lastSyncAt", jdbc.query("SELECT MAX(finished_at) FROM studio_kb_sync_job WHERE uid=? AND state='DONE'",
                rs -> rs.next() ? rs.getTimestamp(1) : null, uid));
        out.put("maxDocs", MAX_DOCS_PER_USER);
        return out;
    }

    private int count(String sql, Object... args) {
        Integer v = jdbc.queryForObject(sql, Integer.class, args);
        return v == null ? 0 : v;
    }

    public Map<String, Object> listDocs(String scope, String keyword, Long subsystemId, String folder, Long folderId, int page, int size) {
        String uid = uid();
        // 业务数据自动索引文档（题目/笔记/学习画像）只作为 AI 知识来源，不进「文档库」列表
        StringBuilder where = new StringBuilder(" WHERE d.source_type<>'BUSINESS' AND d.delete_state='NORMAL' ");
        List<Object> args = new ArrayList<>();
        String sc = scope == null ? "all" : scope.trim().toLowerCase();
        Set<Long> sharedIds = KbShareService.sharedDocIds(jdbc, uid);
        String sharedIn = sharedIds.isEmpty() ? "" : " OR d.id IN (" + String.join(",", sharedIds.stream().map(String::valueOf).toList()) + ") ";
        switch (sc) {
            case "mine" -> { where.append(" AND d.uid=? "); args.add(uid); }
            case "system" -> where.append(" AND d.scope_type='SYSTEM' ");
            case "shared" -> {
                if (sharedIds.isEmpty()) {
                    where.append(" AND 1=0 ");
                } else {
                    where.append(" AND d.id IN (").append(String.join(",", sharedIds.stream().map(String::valueOf).toList())).append(") AND d.uid<>? ");
                    args.add(uid);
                }
            }
            default -> { where.append(" AND (d.uid=? OR d.scope_type='SYSTEM'").append(sharedIn).append(") "); args.add(uid); }
        }
        if (subsystemId != null) { where.append(" AND d.subsystem_id=? "); args.add(subsystemId); }
        if (folderId != null && folderId > 0) {
            // 点目录看的是「该目录及所有子目录」的文档
            List<Long> ids = folderService.subtreeIds(uid, folderId);
            where.append(" AND d.folder_id IN (").append(String.join(",", ids.stream().map(String::valueOf).toList())).append(") ");
        }
        if (folder != null && !folder.isBlank()) {
            where.append(" AND d.folder_path LIKE ? ");
            args.add(folder.trim() + "%");
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (d.title LIKE ? OR d.content_md LIKE ?) ");
            String kw = "%" + keyword.trim() + "%";
            args.add(kw);
            args.add(kw);
        }
        int total = count("SELECT COUNT(*) FROM studio_kb_document d" + where, args.toArray());
        int p = Math.max(1, page);
        int s = Math.min(100, Math.max(1, size));
        List<Object> pageArgs = new ArrayList<>();
        pageArgs.add(uid);          // SELECT 子句中的 mine 标记
        pageArgs.addAll(args);
        pageArgs.add(s);
        pageArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.id, d.title, d.scope_type AS scopeType, d.source_type AS sourceType, d.folder_path AS folderPath, d.folder_id AS folderId, d.status, " +
                        "d.chunk_count AS chunkCount, d.char_count AS charCount, d.size_bytes AS sizeBytes, d.mime, " +
                        "d.error_msg AS errorMsg, CASE WHEN d.uid=? THEN 1 ELSE 0 END AS mine, " +
                        "d.created_at AS createdAt, d.updated_at AS updatedAt " +
                        "FROM studio_kb_document d" + where + " ORDER BY d.updated_at DESC, d.id DESC LIMIT ? OFFSET ?",
                pageArgs.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("page", p);
        out.put("size", s);
        out.put("items", rows);
        return out;
    }

    public Map<String, Object> detail(long id) {
        Map<String, Object> row = requireReadable(id);
        row.put("mine", Objects.equals(String.valueOf(row.get("uid")), uid()));
        return row;
    }

    public List<Map<String, Object>> chunks(long docId) {
        requireReadable(docId);
        return jdbc.queryForList("SELECT id, ord, kind, heading, text, char_len AS charLen FROM studio_kb_chunk WHERE doc_id=? ORDER BY ord", docId);
    }

    private Map<String, Object> requireReadable(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_kb_document WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "文档不存在或已被删除");
        Map<String, Object> row = rows.get(0);
        if ("DELETED".equals(String.valueOf(row.get("delete_state")))) {
            throw new BizException(404, "文档已删除（7 天内可恢复）");
        }
        boolean isPublic = "SYSTEM".equals(String.valueOf(row.get("scope_type")));
        boolean isOwner = Objects.equals(row.get("uid") == null ? null : String.valueOf(row.get("uid")), uid());
        boolean shared = !isPublic && !isOwner && KbShareService.sharedDocIds(jdbc, uid()).contains(id);
        if (!isPublic && !isOwner && !shared) {
            throw new BizException(403, "无权访问他人的知识文档（所有者未向你共享）");
        }
        return row;
    }

    private Map<String, Object> requireWritable(long id) {
        Map<String, Object> row = requireReadable(id);
        String uid = uid();
        boolean isOwner = Objects.equals(String.valueOf(row.get("uid")), uid);
        boolean sharedWrite = !isOwner && KbShareService.writableSharedDocIds(jdbc, uid).contains(id);
        if (!isOwner && !sharedWrite && !hasPerm(PermissionCatalog.CONTENT_WRITE)) {
            throw new BizException(403, "只能修改本人的知识文档或获授「可写」共享的文档（公共知识需 content:write）");
        }
        return row;
    }

    // ==================== 文档写入 ====================

    @Transactional
    public Map<String, Object> createText(Map<String, Object> body) {
        String uid = uid();
        String title = body.get("title") == null ? "" : String.valueOf(body.get("title")).trim();
        String content = body.get("contentMd") == null ? "" : String.valueOf(body.get("contentMd"));
        if (title.isBlank()) throw new BizException(400, "请填写文档标题");
        if (content.isBlank()) throw new BizException(400, "请填写文档正文");
        if (content.length() > MAX_CHARS) throw new BizException(400, "单篇文档超过 " + MAX_CHARS + " 字符上限");
        assertQuota(uid);
        Long subsystemId = body.get("subsystemId") == null ? null : Long.valueOf(String.valueOf(body.get("subsystemId")));
        // 公共知识（全站可检索）只有内容管理员可以创建；普通用户无论如何传参都只能建本人私有文档
        String scope = "SYSTEM".equalsIgnoreCase(String.valueOf(body.get("scope"))) && hasPerm(PermissionCatalog.CONTENT_WRITE) ? "SYSTEM" : "USER";
        long id = insertDoc(uid, title, content, "PASTE", null, "text/markdown", content.length(), body.get("labels"), subsystemId, scope);
        reindexDoc(id, content);
        return detail(id);
    }

    @Transactional
    public Map<String, Object> update(long id, Map<String, Object> body) {
        Map<String, Object> row = requireWritable(id);
        String title = body.get("title") == null ? String.valueOf(row.get("title")) : String.valueOf(body.get("title")).trim();
        String content = body.get("contentMd") == null ? null : String.valueOf(body.get("contentMd"));
        if (title.isBlank()) throw new BizException(400, "文档标题不能为空");
        if (content != null) {
            if (content.length() > MAX_CHARS) throw new BizException(400, "单篇文档超过 " + MAX_CHARS + " 字符上限");
            jdbc.update("UPDATE studio_kb_document SET title=?, content_md=?, char_count=?, content_hash=?, status='PARSING' WHERE id=?",
                    title, content, content.length(), sha256(content), id);
            reindexDoc(id, content);
        } else {
            jdbc.update("UPDATE studio_kb_document SET title=? WHERE id=?", title, id);
        }
        return detail(id);
    }

    /**
     * 删除改成 7 天可恢复的软删（方案 9.7）：立即对新检索不可见，不等向量物理删除；
     * 同时在同一事务里落一条 outbox DELETE 事件，供 Worker 幂等复核派生存储清理。
     */
    @Transactional
    public void delete(long id) {
        requireWritable(id);
        revisionService.softDelete(id);
        outboxService.emit(uid(), id, "DELETE", null, null);
    }

    /**
     * 上传文档：立即落库返回（status=PARSING），解析与分块在后台线程完成。
     * 这样 30~48MB 的 PDF/DOCX 不会把 HTTP 请求拖到超时，文件夹批量上传也能逐个入队。
     * 注意：不加 @Transactional —— 入库必须立即提交，后台线程才能读到这条 PARSING 记录。
     */
    public Map<String, Object> upload(MultipartFile file, Long subsystemId, String scopeReq, String folderPath, Long folderId) {
        String uid = uid();
        if (file == null || file.isEmpty()) throw new BizException(400, "请选择要上传的文件");
        if (file.getSize() > MAX_FILE_BYTES) {
            throw new BizException(400, "单个文件不能超过 " + (MAX_FILE_BYTES / 1024 / 1024) + "MB（当前 " + (file.getSize() / 1024 / 1024) + "MB）");
        }
        assertQuota(uid);
        String orig = file.getOriginalFilename() == null ? "文档.md" : file.getOriginalFilename();
        String contentType = file.getContentType();
        String scope = "SYSTEM".equalsIgnoreCase(scopeReq) && hasPerm(PermissionCatalog.CONTENT_WRITE) ? "SYSTEM" : "USER";
        String folder = normalizeFolder(folderPath);
        // 上传文件夹时按相对路径自动补齐目录树（挂在当前选中目录下）
        Long targetFolder = folderId != null && folderId > 0 ? folderId : null;
        if (!folder.isEmpty()) {
            String abs = targetFolder == null ? folder : folderService.pathOf(targetFolder) + "/" + folder;
            targetFolder = folderService.ensurePath(abs);
        }
        // 500MB 大文件：直接流式写入磁盘，不在上传请求线程里把整份文件读进 byte[] 堆内存
        SavedFile saved = saveSysFile(uid, orig, file, contentType);
        String mime = contentType == null ? "" : contentType;
        jdbc.update("INSERT INTO studio_kb_document(uid, subsystem_id, scope_type, title, source_type, folder_path, folder_id, file_id, mime, size_bytes, status, char_count) " +
                        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                uid, subsystemId, scope, stripExt(orig), "UPLOAD", folder, targetFolder, saved.id(), mime, saved.size(), "PARSING", 0);
        Long newId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        long docId = newId == null ? 0 : newId;
        submitParse(docId, orig, contentType, saved.path());
        return detail(docId);
    }

    /** 提交后台解析任务：并发 2、队列有界；仅在解析线程按需读取原文件，解析完成后执行长度策略并重建分块与向量索引。 */
    private void submitParse(long docId, String orig, String contentType, java.nio.file.Path filePath) {
        try {
            parsePool.submit(() -> {
                try {
                    byte[] bytes;
                    try {
                        bytes = java.nio.file.Files.readAllBytes(filePath);
                    } catch (Exception e) {
                        throw new BizException(400, "读取原文件失败：" + e.getMessage());
                    }
                    KbParseService.Parsed parsed = parseService.parse(orig, contentType, bytes);
                    bytes = null;
                    String content = applyLengthPolicy(parsed.markdown());
                    String title = parsed.title() == null || parsed.title().isBlank() ? stripExt(orig) : parsed.title();
                    jdbc.update("UPDATE studio_kb_document SET title=?, content_md=?, char_count=?, content_hash=? WHERE id=?",
                            title, content, content.length(), sha256(content), docId);
                    reindexDoc(docId, content);
                } catch (Exception e) {
                    String msg = String.valueOf(e.getMessage());
                    jdbc.update("UPDATE studio_kb_document SET status='FAILED', error_msg=? WHERE id=?",
                            msg.length() > 480 ? msg.substring(0, 480) : msg, docId);
                }
            });
        } catch (RejectedExecutionException e) {
            String msg = "解析队列已满（最多排队 " + PARSE_QUEUE_CAPACITY + " 篇），请稍后点「重新解析」重试";
            jdbc.update("UPDATE studio_kb_document SET status='FAILED', error_msg=? WHERE id=?", msg, docId);
            throw new BizException(503, msg);
        }
    }

    /**
     * 超长内容策略（方案 9.7：不得静默截断后仍显示完整成功）：超出单文档上限时保留前缀，并在正文开头写明总长度与缺失范围。
     * 已有「部分导入」标记（如 OCR 超页数）时不再重复叠加前缀。
     */
    static String applyLengthPolicy(String content) {
        if (content == null) return "";
        if (content.length() <= MAX_CHARS) return content;
        String notice = "> 部分导入：原文共 " + content.length() + " 字符，超出单文档上限 " + MAX_CHARS
                + " 字符；仅导入第 1–" + MAX_CHARS + " 字符，缺失范围：第 " + (MAX_CHARS + 1) + "–" + content.length() + " 字符。\n\n";
        String head = content.substring(0, MAX_CHARS);
        return content.startsWith("> 部分导入") ? content.substring(0, 0) + notice + head : notice + head;
    }

    /** 目录路径规范化：去首尾斜杠、拒绝 ..、限制 255 字符，避免越权路径与脏数据 */
    private String normalizeFolder(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.replace('\\', '/').trim();
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        List<String> parts = new ArrayList<>();
        for (String seg : s.split("/")) {
            String t = seg.trim();
            if (t.isEmpty() || ".".equals(t) || "..".equals(t)) continue;
            parts.add(t);
        }
        String joined = String.join("/", parts);
        return joined.length() > 255 ? joined.substring(0, 255) : joined;
    }

    private String stripExt(String name) {
        if (name == null || name.isBlank()) return "未命名文档";
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return base.isBlank() ? name : base;
    }

    /**
     * 重新解析 / 重建：
     * ① 上传类文档（source_type=UPLOAD 且存有原文件）重新读取原文件走完整解析链路（失败文档也能借此恢复，扫描 PDF 会重新走 OCR）；
     * ② 粘贴/无原文件的文档退回用现有正文重新切块。
     * 不加 @Transactional：先提交 PARSING 状态，后台线程才能读到；也保证失败态不会回滚。
     */
    public Map<String, Object> reparse(long id) {
        Map<String, Object> row = requireWritable(id);
        if ("UPLOAD".equals(String.valueOf(row.get("source_type"))) && row.get("file_id") != null) {
            StoredFile sf = readStoredFile(((Number) row.get("file_id")).longValue());
            if (sf != null) {
                jdbc.update("UPDATE studio_kb_document SET status='PARSING', error_msg=NULL WHERE id=?", id);
                submitParse(id, sf.origName(), sf.mime(), sf.path());
                return detail(id);
            }
        }
        Object content = row.get("content_md");
        if (content == null || String.valueOf(content).isBlank()) {
            throw new BizException(400, "该文档既没有可读取的原始上传文件，也没有可重建的正文，请重新上传");
        }
        String applied = applyLengthPolicy(String.valueOf(content));
        jdbc.update("UPDATE studio_kb_document SET content_md=?, char_count=? WHERE id=?", applied, applied.length(), id);
        reindexDoc(id, applied);
        return detail(id);
    }

    private record StoredFile(String origName, String mime, java.nio.file.Path path, long size) {
    }

    /** 从上传目录读取原文件元信息（仅接受 uploadDir 内的相对路径，防目录穿越；不在此处把大文件读进堆）。 */
    private StoredFile readStoredFile(long fileId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT original_name, rel_path, mime FROM studio_sys_file WHERE id=?", fileId);
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        String rel = r.get("rel_path") == null ? "" : String.valueOf(r.get("rel_path"));
        if (rel.isBlank() || rel.contains("..") || rel.startsWith("/") || rel.startsWith("\\")) return null;
        try {
            File root = new File(uploadDir).getCanonicalFile();
            File f = new File(root, rel).getCanonicalFile();
            if (!f.getPath().startsWith(root.getPath() + File.separator) || !f.isFile()) return null;
            if (f.length() <= 0 || f.length() > MAX_FILE_BYTES) return null;
            String orig = r.get("original_name") == null ? f.getName() : String.valueOf(r.get("original_name"));
            String mime = r.get("mime") == null ? "" : String.valueOf(r.get("mime"));
            return new StoredFile(orig, mime, f.toPath(), f.length());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 启动恢复（切片 20）：
     * ① 上次进程退出时卡在 PARSING 的上传文档 → 若原文件还在则重新入队解析，否则明确置 FAILED；
     * ② 修复前因 OCR 未启用/无文字层而失败的上传文档 → 当 OCR 已配置时自动重试一次（有原文件才重试）。
     *
     * @return 本次重新入队的文档数
     */
    public int recoverStaleParsingOnStartup() {
        int resumed = 0;
        List<Map<String, Object>> stale;
        try {
            stale = jdbc.queryForList(
                    "SELECT d.id, d.file_id, COALESCE(f.original_name, d.title) AS orig, COALESCE(f.mime, d.mime) AS mime "
                            + "FROM studio_kb_document d LEFT JOIN studio_sys_file f ON f.id=d.file_id "
                            + "WHERE d.delete_state='NORMAL' AND d.status='PARSING' AND d.source_type='UPLOAD'");
        } catch (Exception e) {
            return 0;
        }
        for (Map<String, Object> r : stale) {
            long docId = ((Number) r.get("id")).longValue();
            StoredFile sf = r.get("file_id") == null ? null : readStoredFile(((Number) r.get("file_id")).longValue());
            if (sf == null) {
                jdbc.update("UPDATE studio_kb_document SET status='FAILED', error_msg=? WHERE id=? AND status='PARSING'",
                        "服务重启后未能恢复解析任务：原文件不存在或已丢失，请重新上传。", docId);
                continue;
            }
            String orig = r.get("orig") == null || String.valueOf(r.get("orig")).isBlank() ? sf.origName() : String.valueOf(r.get("orig"));
            String mime = r.get("mime") == null ? sf.mime() : String.valueOf(r.get("mime"));
            try {
                submitParse(docId, orig, mime, sf.path());
                resumed++;
            } catch (Exception e) {
                // 队列已满等：保持 PARSING 或已由 submitParse 标 FAILED，下一次启动/手动重试恢复
            }
        }
        if (parseService.ocrEnabled()) {
            List<Map<String, Object>> failedOcr;
            try {
                failedOcr = jdbc.queryForList(
                        "SELECT d.id, d.file_id FROM studio_kb_document d WHERE d.delete_state='NORMAL' AND d.status='FAILED' "
                                + "AND d.source_type='UPLOAD' AND d.file_id IS NOT NULL AND ("
                                + "d.error_msg LIKE '%几乎没有可提取的文字层%' OR d.error_msg LIKE '%未启用 OCR%'"
                                + " OR d.error_msg LIKE '%OCR 识别失败%')");
            } catch (Exception e) {
                failedOcr = List.of();
            }
            for (Map<String, Object> r : failedOcr) {
                long docId = ((Number) r.get("id")).longValue();
                StoredFile sf = readStoredFile(((Number) r.get("file_id")).longValue());
                if (sf == null) continue;
                int claimed = jdbc.update("UPDATE studio_kb_document SET status='PARSING', error_msg=NULL WHERE id=? AND status='FAILED'", docId);
                if (claimed != 1) continue;
                try {
                    submitParse(docId, sf.origName(), sf.mime(), sf.path());
                    resumed++;
                } catch (Exception ignored) {
                }
            }
        }
        return resumed;
    }

    private void assertQuota(String uid) {
        if (count("SELECT COUNT(*) FROM studio_kb_document WHERE uid=?", uid) >= MAX_DOCS_PER_USER) {
            throw new BizException(400, "知识文档数量已达上限（" + MAX_DOCS_PER_USER + " 篇），请先清理不再需要的文档");
        }
    }

    private record SavedFile(Long id, java.nio.file.Path path, long size) {
    }

    /** 流式保存上传文件到磁盘，避免 500MB 文件在上传请求线程占用同等堆内存。 */
    private SavedFile saveSysFile(String uid, String orig, MultipartFile file, String mime) {
        java.nio.file.Path target = null;
        try {
            String ext = orig.contains(".") ? orig.substring(orig.lastIndexOf('.')).toLowerCase() : ".bin";
            if (!ext.matches("\\.(md|markdown|txt|csv|json|html|htm|pdf|docx|sql|yml|yaml|log|png|jpg|jpeg|webp|bmp)$")) ext = ".bin";
            String day = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
            File dir = new File(uploadDir, "kb/" + day);
            if (!dir.exists() && !dir.mkdirs()) throw new java.io.IOException("无法创建上传目录：" + dir.getAbsolutePath());
            String newName = UUID.randomUUID().toString().replace("-", "") + ext;
            target = new File(dir, newName).toPath();
            try (java.io.InputStream in = file.getInputStream()) {
                java.nio.file.Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            long size = java.nio.file.Files.size(target);
            if (size <= 0) throw new BizException(400, "上传文件为空");
            if (size > MAX_FILE_BYTES) {
                throw new BizException(400, "单个文件不能超过 " + (MAX_FILE_BYTES / 1024 / 1024) + "MB（当前 " + (size / 1024 / 1024) + "MB）");
            }
            String relPath = "kb/" + day + "/" + newName;
            jdbc.update("INSERT INTO studio_sys_file(uid, original_name, rel_path, mime, size_bytes) VALUES(?,?,?,?,?)",
                    uid, orig, relPath, mime == null ? "" : mime, size);
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            if (id == null) throw new java.io.IOException("文件记录写入失败");
            return new SavedFile(id, target, size);
        } catch (BizException e) {
            cleanupPartial(target);
            throw e;
        } catch (Exception e) {
            cleanupPartial(target);
            throw new BizException(500, "保存上传文件失败：" + e.getMessage());
        }
    }

    private static void cleanupPartial(java.nio.file.Path target) {
        if (target == null) return;
        try { java.nio.file.Files.deleteIfExists(target); } catch (Exception ignored) { }
    }

    private long insertDoc(String uid, String title, String content, String sourceType, Long fileId,
                           String mime, long size, Object labels, Long subsystemId, String scopeType) {
        String safeTitle = title.length() > 180 ? title.substring(0, 180) : title;
        jdbc.update("INSERT INTO studio_kb_document(uid, subsystem_id, scope_type, title, source_type, file_id, mime, size_bytes, " +
                        "status, char_count, labels_json, content_md, content_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                uid, subsystemId, "SYSTEM".equals(scopeType) ? "SYSTEM" : "USER", safeTitle, sourceType, fileId,
                mime == null ? "" : mime, size, "PARSING", content.length(),
                labels == null ? null : toJson(labels), content, sha256(content));
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return null;
        }
    }

    /** 重建单篇分块：删除旧块后按新正文重新切块并置为 READY。 */
    @Transactional
    public void reindexDoc(long docId, String markdown) {
        try {
            jdbc.update("DELETE FROM studio_kb_chunk WHERE doc_id=?", docId);
            List<KbChunkService.Chunk> chunks = chunkService.split(markdown);
            for (KbChunkService.Chunk c : chunks) {
                jdbc.update("INSERT INTO studio_kb_chunk(doc_id, ord, kind, heading, text, char_len) VALUES(?,?,?,?,?,?)",
                        docId, c.ord(), c.kind(), c.heading(), c.text(), c.text().length());
            }
            String hash = sha256(markdown);
            jdbc.update("UPDATE studio_kb_document SET status='READY', chunk_count=?, error_msg=NULL, content_hash=? WHERE id=?",
                    chunks.size(), hash, docId);
            // 切片 20：上传/新建/编辑/重新解析后的正文同步进入 V2 版本化向量索引（此前只写 V1 分块，Qdrant 里永远没有这些文档）
            if (embeddingService != null && outboxService != null) {
                try {
                    String owner = jdbc.query("SELECT uid FROM studio_kb_document WHERE id=?",
                            rs -> rs.next() ? rs.getString(1) : null, docId);
                    if (owner != null && !owner.isBlank()) {
                        outboxService.emit(owner, docId, "UPSERT", hash, com.kaoyan.studio.modules.kb.v2.KbRevisionService.buildKey(docId, hash, embeddingService.model()));
                    }
                } catch (Exception ignored) {
                    // 索引入队失败不回滚正文落库；可由 /api/kb/v2/reindex 或再次保存补建
                }
            }
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            jdbc.update("UPDATE studio_kb_document SET status='FAILED', error_msg=? WHERE id=?",
                    msg.length() > 480 ? msg.substring(0, 480) : msg, docId);
            throw new BizException(500, "分块重建失败：" + msg);
        }
    }
}
