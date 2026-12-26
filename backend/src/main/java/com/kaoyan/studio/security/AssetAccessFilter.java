package com.kaoyan.studio.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 报告与上传文件访问保护：
 * - /reports/**：必须登录且报告归属本人（或具备 report:any 权限）。
 * - /uploads/**：被公共题目、AI 生效解析或知识库正文公开引用的图片保持可达（兼容题图闸门匿名 200 检查）；
 *   未在公开内容中引用、但登记在 studio_sys_file 的用户上传文件（如作答图片），仅本人或内容管理员可下载。
 */
@Component
public class AssetAccessFilter extends OncePerRequestFilter {
    private final JdbcTemplate jdbc;
    private final String uploadDir;
    private final String reportDir;

    public AssetAccessFilter(JdbcTemplate jdbc,
                             @Value("${kaoyan.upload-dir}") String uploadDir,
                             @Value("${kaoyan.report-dir:报告}") String reportDir) {
        this.jdbc = jdbc;
        this.uploadDir = uploadDir;
        this.reportDir = reportDir;
    }

    private volatile Set<String> publicUploadSet = Set.of();
    private volatile long publicUploadBuiltAt = 0L;

    private static final Pattern UPLOAD_URL_RE = Pattern.compile(
            "/uploads/[A-Za-z0-9_\\-./%\\u4e00-\\u9fa5]+\\.(?:png|jpe?g|gif|webp|svg|bmp)", Pattern.CASE_INSENSITIVE);

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        String method = req.getMethod();
        String uri = req.getRequestURI() != null ? req.getRequestURI() : "";
        if (!("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))) {
            chain.doFilter(req, resp);
            return;
        }
        if (uri.startsWith("/reports/")) {
            handleReport(req, resp, chain, uri.substring("/reports/".length()));
            return;
        }
        if (uri.startsWith("/uploads/")) {
            handleUpload(req, resp, chain, uri.substring("/uploads/".length()));
            return;
        }
        chain.doFilter(req, resp);
    }

    private String decodeSafe(String raw) {
        try {
            return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return raw;
        }
    }

    private void handleReport(HttpServletRequest req, HttpServletResponse resp, FilterChain chain, String rawRel)
            throws IOException, ServletException {
        String rel = decodeSafe(rawRel);
        if (rel.contains("..") || rel.startsWith("/") || rel.contains("\\")) {
            resp.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        String uid = CurrentUserSafe.uid();
        if (hasAuth("report:any") || hasAuth("system:admin")) {
            chain.doFilter(req, resp);
            return;
        }
        String fname = rel.contains("/") ? rel.substring(rel.lastIndexOf('/') + 1) : rel;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT uid FROM studio_report_file WHERE rel_path=? OR rel_path LIKE CONCAT('%/', ?) LIMIT 5", rel, fname);
        if (uid != null && !rows.isEmpty()) {
            for (Map<String, Object> r : rows) {
                if (uid.equals(String.valueOf(r.get("uid")))) {
                    chain.doFilter(req, resp);
                    return;
                }
            }
        }
        resp.sendError(HttpServletResponse.SC_FORBIDDEN);
    }

    private void handleUpload(HttpServletRequest req, HttpServletResponse resp, FilterChain chain, String rawRel)
            throws IOException, ServletException {
        String rel = decodeSafe(rawRel);
        if (rel.contains("..") || rel.startsWith("/") || rel.contains("\\")) {
            resp.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        // 1) 公开内容引用的图片：匿名或任意登录用户均可读取（与 fig-gate 扫描口径一致）
        if (isPublicUpload(rel)) {
            chain.doFilter(req, resp);
            return;
        }
        String uid = CurrentUserSafe.uid();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT uid FROM studio_sys_file WHERE rel_path=? LIMIT 10", rel);
        if (!rows.isEmpty()) {
            for (Map<String, Object> r : rows) {
                Object owner = r.get("uid");
                if (owner == null || (uid != null && uid.equals(String.valueOf(owner)))) {
                    chain.doFilter(req, resp);
                    return;
                }
            }
            if (hasAuth("content:write") || hasAuth("system:admin")) {
                chain.doFilter(req, resp);
                return;
            }
            resp.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        // 未登记台账且未在公开内容中引用的文件：仅内容管理员可查看（失败关闭）
        if (hasAuth("content:write") || hasAuth("system:admin")) {
            chain.doFilter(req, resp);
            return;
        }
        resp.sendError(HttpServletResponse.SC_FORBIDDEN);
    }

    private boolean isPublicUpload(String rel) {
        String urlKey = "/uploads/" + rel;
        Set<String> set = publicUploadSet;
        if (System.currentTimeMillis() - publicUploadBuiltAt > 120_000L) {
            set = rebuildPublicUploadSet();
        }
        if (set.contains(urlKey) || set.contains(rawEncode(urlKey))) return true;
        // 缓存未命中的新上传图片做一次精确库内复核（不缓存否定结果，保证刚嵌入题干的图片立即可见）
        try {
            Integer cnt = jdbc.queryForObject(
                    "SELECT (SELECT COUNT(*) FROM studio_question WHERE stem_md LIKE ? OR analysis_md LIKE ? OR answer_md LIKE ? OR modules_json LIKE ?) + " +
                            "(SELECT COUNT(*) FROM studio_kb_doc WHERE content_md LIKE ?) + " +
                            "(SELECT COUNT(*) FROM studio_ai_answer_version WHERE is_active=1 AND blocks_json LIKE ?)",
                    Integer.class, likeArg(urlKey), likeArg(urlKey), likeArg(urlKey), likeArg(urlKey),
                    likeArg(urlKey), likeArg(urlKey));
            return cnt != null && cnt > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private String rawEncode(String s) {
        return s.replace(" ", "%20");
    }

    private String likeArg(String urlKey) {
        return "%" + urlKey + "%";
    }

    private Set<String> rebuildPublicUploadSet() {
        synchronized (this) {
            if (System.currentTimeMillis() - publicUploadBuiltAt <= 120_000L) return publicUploadSet;
            Set<String> found = new HashSet<>();
            List<String> sqls = List.of(
                    "SELECT CONCAT_WS('\n', COALESCE(stem_md,''), COALESCE(analysis_md,''), COALESCE(answer_md,''), COALESCE(modules_json,'')) FROM studio_question",
                    "SELECT COALESCE(content_md,'') FROM studio_kb_doc",
                    "SELECT COALESCE(blocks_json,'') FROM studio_ai_answer_version WHERE is_active=1"
            );
            for (String sql : sqls) {
                try {
                    for (String text : jdbc.queryForList(sql, String.class)) {
                        if (text == null) continue;
                        Matcher m = UPLOAD_URL_RE.matcher(text);
                        while (m.find()) {
                            String u = m.group();
                            found.add(u);
                            found.add(decodeSafe(u));
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            publicUploadSet = Set.copyOf(found);
            publicUploadBuiltAt = System.currentTimeMillis();
            return publicUploadSet;
        }
    }

    private boolean hasAuth(String code) {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> code.equals(a.getAuthority()));
    }

    /** 避免循环依赖的内部工具：通过 SecurityContextHolder 读取 StudioPrincipal uid */
    private static class CurrentUserSafe {
        static String uid() {
            try {
                return com.kaoyan.studio.common.CurrentUser.uidOrNull();
            } catch (Exception e) {
                return null;
            }
        }
    }
}
