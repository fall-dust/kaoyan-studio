package com.kaoyan.studio.modules.ops;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 旧资产补迁工具（只读旧表与旧目录文件，只写新库 studio_* 表与新运行时目录，幂等可重复执行）：
 * 1. 找回 state_entry 中 328 条题内个人笔记与 note-img:// 图片，归并到当前登录账号名下。
 * 2. 找回收藏夹 408-favorites。
 * 3. 导入磁盘考研档案笔记 Markdown、核心 USER.md、择校资料与复盘日志到知识库（含图片复制）。
 * 4. 将历史已归档 PDF 批改报告复制到新报告目录并登记到 studio_report_file。
 */
@RestController
public class LegacyRescueController {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final String uploadDir;
    private final String reportDir;

    public LegacyRescueController(JdbcTemplate jdbc, ObjectMapper objectMapper,
                                  @Value("${kaoyan.upload-dir}") String uploadDir,
                                  @Value("${kaoyan.report-dir}") String reportDir) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.uploadDir = uploadDir;
        this.reportDir = reportDir;
    }

    @PostMapping("/api/ops/rescue-legacy")
    @PreAuthorize("hasAuthority('ops:system') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> rescue(@RequestBody(required = false) Map<String, Object> body) throws Exception {
        if (body == null || !Boolean.parseBoolean(String.valueOf(body.get("confirm")))) {
            throw new com.kaoyan.studio.common.BizException(400, "旧资产补迁属敏感写操作，需显式传 {confirm: true} 确认执行");
        }
        boolean starFavorites = Boolean.parseBoolean(String.valueOf(body.getOrDefault("starFavorites", false)));
        Map<String, Object> result = new LinkedHashMap<>();
        String uid = CurrentUser.uid();

        // 1. 落盘笔记中的 base64 图片（note-img://id）
        File noteImgDir = new File(uploadDir, "note-img");
        noteImgDir.mkdirs();
        Map<String, String> noteImgUrl = new HashMap<>();
        List<Map<String, Object>> imgRows = jdbc.queryForList("SELECT state_key, CAST(value_json AS CHAR) AS val FROM state_entry WHERE state_key LIKE '%note-img-%'");
        for (Map<String, Object> r : imgRows) {
            String key = String.valueOf(r.get("state_key"));
            int idx = key.lastIndexOf("note-img-");
            if (idx < 0) continue;
            String imgId = key.substring(idx + 9);
            String raw = decodeJsonString(String.valueOf(r.get("val")));
            Matcher m = Pattern.compile("data:image/(\\w+);base64,(.+)").matcher(raw);
            if (m.matches()) {
                String ext = m.group(1).equalsIgnoreCase("jpeg") ? "jpg" : m.group(1).toLowerCase();
                File out = new File(noteImgDir, imgId + "." + ext);
                if (!out.exists()) {
                    Files.write(out.toPath(), Base64.getDecoder().decode(m.group(2).replaceAll("\\s", "")));
                }
                noteImgUrl.put(imgId, "/uploads/note-img/" + out.getName());
            }
        }
        result.put("noteImagesExtracted", noteImgUrl.size());

        // 2. 找回题内个人笔记（排除 fmt-/meta- 辅助键；支持题型前缀、M-/math- 别名与 2099 兜底归档）
        Map<String, Long> qidToId = new HashMap<>();
        List<Map<String, Object>> allQs = jdbc.queryForList("SELECT id, qid, book_name FROM studio_question");
        for (Map<String, Object> q : allQs) {
            qidToId.put(String.valueOf(q.get("qid")), ((Number) q.get("id")).longValue());
        }
        Map<String, String> qidNotes = new LinkedHashMap<>();
        List<Map<String, Object>> unmatchedNotes = new ArrayList<>();
        List<Map<String, Object>> noteRows = jdbc.queryForList("SELECT state_key, CAST(value_json AS CHAR) AS val FROM state_entry WHERE state_key LIKE '%-mynote-%' AND state_key NOT LIKE '%-mynote-fmt-%' AND state_key NOT LIKE '%-mynote-meta-%' ORDER BY updated_at ASC");
        for (Map<String, Object> r : noteRows) {
            String key = String.valueOf(r.get("state_key"));
            int i = key.indexOf("-mynote-");
            if (i < 0) continue;
            String legacyQid = key.substring(i + 8);
            List<String> candidates = new ArrayList<>();
            candidates.add(legacyQid);
            // 2010-填空11 / 2014-选择21 / 2013-解答19 -> 2010-11 / 2014-21 / 2013-19
            java.util.regex.Matcher cm = Pattern.compile("^(\\d{4})-(选择|填空|解答)(\\d+)$").matcher(legacyQid);
            if (cm.matches()) candidates.add(cm.group(1) + "-" + cm.group(3));
            // math-2010-19 -> M-2010-解答19 / M-2010-选择19 / M-2010-填空19
            if (legacyQid.startsWith("math-")) {
                String tail = legacyQid.substring(5);
                candidates.add("M-" + tail);
                for (String typ : List.of("解答", "选择", "填空")) {
                    int p = tail.lastIndexOf('-');
                    if (p > 0) candidates.add("M-" + tail.substring(0, p + 1) + typ + tail.substring(p + 1));
                }
            }
            Long qId = null;
            for (String cand : candidates) {
                if (qidToId.containsKey(cand)) { qId = qidToId.get(cand); break; }
            }
            // 数学 math-2010-19 最后兜底按 M-年份-% 尾号匹配
            if (qId == null && legacyQid.startsWith("math-")) {
                String num = legacyQid.substring(legacyQid.lastIndexOf('-') + 1);
                String yr = legacyQid.substring(5, legacyQid.lastIndexOf('-'));
                for (Map<String, Object> q : allQs) {
                    String sq = String.valueOf(q.get("qid"));
                    if (sq.startsWith("M-" + yr + "-") && sq.endsWith("-" + num)) { qId = ((Number) q.get("id")).longValue(); break; }
                }
            }
            String text = decodeJsonString(String.valueOf(r.get("val")));
            for (Map.Entry<String, String> en : noteImgUrl.entrySet()) {
                text = text.replace("note-img://" + en.getKey(), en.getValue());
            }
            if (text.trim().isEmpty()) continue;
            if (qId == null) {
                unmatchedNotes.add(Map.of("key", key, "qid", legacyQid, "text", text));
                continue;
            }
            // 归并到命中的目标 qid
            String targetQid = String.valueOf(jdbc.queryForObject("SELECT qid FROM studio_question WHERE id=?", String.class, qId));
            String prev = qidNotes.get(targetQid);
            if (prev == null) qidNotes.put(targetQid, text);
            else if (!prev.contains(text.trim()) && !text.contains(prev)) qidNotes.put(targetQid, prev + "\n\n---\n\n" + text);
        }
        // 原题已不在现题库的笔记（如 2099 等非标准题号）：归档为知识库补遗笔记，确保一字不丢
        if (!unmatchedNotes.isEmpty()) {
            StringBuilder sb = new StringBuilder("# 原题库未匹配题号的历史个人笔记归档\n\n以下笔记在原 `state_entry` 中存在，但对应题号当前不在题目库中（如 2099 自编号），已完整保留原文：\n\n");
            for (Map<String, Object> un : unmatchedNotes) {
                sb.append("## 原题号 ").append(un.get("qid")).append("（键 ").append(un.get("key")).append("）\n\n").append(un.get("text")).append("\n\n---\n\n");
            }
            jdbc.update("DELETE FROM studio_kb_doc WHERE uid=? AND title='未匹配题号历史笔记归档（自动补迁）'", uid);
            jdbc.update("INSERT INTO studio_kb_doc(space_key, uid, title, category, content_md, pinned) VALUES('default',?,?,?,?,1)",
                    uid, "未匹配题号历史笔记归档（自动补迁）", "笔记索引与目录", sb.toString());
        }
        int noteInserted = 0;
        for (Map.Entry<String, String> en : qidNotes.entrySet()) {
            Long qId = qidToId.get(en.getKey());
            List<Map<String, Object>> exist = jdbc.queryForList("SELECT question_id, personal_note FROM studio_question_user_meta WHERE uid=? AND question_id=?", uid, qId);
            if (exist.isEmpty()) {
                int inPool = jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN is_ok=0 THEN 1 ELSE 0 END),0) FROM studio_answer_record WHERE uid=? AND question_id=?", Integer.class, uid, qId) > 0 ? 1 : 0;
                jdbc.update("INSERT INTO studio_question_user_meta(uid, question_id, starred, personal_note, in_pool, pool_manual_out) VALUES(?,?,0,?,?,0)",
                        uid, qId, en.getValue(), inPool);
                noteInserted++;
            } else {
                String cur = (String) exist.get(0).get("personal_note");
                if (cur == null || cur.isBlank()) {
                    jdbc.update("UPDATE studio_question_user_meta SET personal_note=?, updated_at=NOW(3) WHERE uid=? AND question_id=?", en.getValue(), uid, qId);
                    noteInserted++;
                } else if (!cur.contains(en.getValue().trim())) {
                    // 非破坏追加：绝不因长度覆盖已有笔记而丢失用户新写内容
                    String merged = cur + "\n\n---\n\n" + en.getValue();
                    jdbc.update("UPDATE studio_question_user_meta SET personal_note=?, updated_at=NOW(3) WHERE uid=? AND question_id=?", merged, uid, qId);
                    noteInserted++;
                }
            }
        }
        result.put("personalNotesMatched", qidNotes.size());
        result.put("personalNotesUnmatchedArchived", unmatchedNotes.size());
        result.put("personalNotesWritten", noteInserted);

        // 3. 找回收藏夹加星
        int starredCnt = 0;
        for (String favKey : List.of("408-favorites", "math-favorites")) {
            List<String> favs = jdbc.queryForList("SELECT CAST(value_json AS CHAR) FROM state_entry WHERE state_key=?", String.class, favKey);
            for (String f : favs) {
                try {
                    List<String> ids = objectMapper.readValue(decodeJsonString(f), new TypeReference<List<String>>() {});
                    for (String qid : ids) {
                        Long qId = qidToId.get(qid);
                        if (qId == null) continue;
                        if (starFavorites) {
                            jdbc.update("INSERT INTO studio_question_user_meta(uid, question_id, starred, in_pool, pool_manual_out) VALUES(?,?,1,0,0) " +
                                            "ON DUPLICATE KEY UPDATE starred=1", uid, qId);
                        } else {
                            // 默认只补插缺失记录，不强制改已存在记录的新星标状态
                            jdbc.update("INSERT IGNORE INTO studio_question_user_meta(uid, question_id, starred, in_pool, pool_manual_out) VALUES(?,?,1,0,0)", uid, qId);
                        }
                        starredCnt++;
                    }
                } catch (Exception ignored) {}
            }
        }
        result.put("favoritesStarred", starredCnt);

        // 4. 磁盘 Markdown 笔记与档案导入知识库
        File assetsOut = new File(uploadDir, "note-assets");
        assetsOut.mkdirs();
        String ws = "E:/0/考研/智能体工作空间";
        List<File> mdFiles = new ArrayList<>();
        collectMd(new File(ws + "/考研档案/笔记"), mdFiles);
        collectMd(new File(ws + "/考研档案/择校数据"), mdFiles);
        collectMd(new File(ws + "/记忆库/日志"), mdFiles);
        File userMd = new File(ws + "/考研档案/核心档案/USER.md");
        if (userMd.exists()) mdFiles.add(userMd);

        int kbSaved = 0, assetsCopied = 0;
        Set<String> copiedNames = new HashSet<>();
        for (File f : mdFiles) {
            if (!f.isFile()) continue;
            String md = Files.readString(f.toPath(), StandardCharsets.UTF_8);
            // 复制 md 所在目录向上可定位到的相对图片资源到 note-assets
            Matcher im = Pattern.compile("(!\\[[^\\]]*\\]\\(|<img[^>]+src=[\"'])([^\"')\\s]+)([\"'][^>]*>|\\))").matcher(md);
            StringBuffer sb = new StringBuffer();
            while (im.find()) {
                String ref = im.group(2);
                if (ref.startsWith("http") || ref.startsWith("/uploads/") || ref.startsWith("data:")) continue;
                File src = resolveRelativeFile(f.getParentFile(), ref);
                if (src != null && src.exists() && src.isFile()) {
                    String ext = "";
                    int dot = src.getName().lastIndexOf('.');
                    if (dot > 0) ext = src.getName().substring(dot);
                    String base = src.getName().replace(ext, "").replaceAll("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5]", "_");
                    String outName = base + "_" + Integer.toHexString(src.getAbsolutePath().hashCode() & 0xffff) + ext;
                    File target = new File(assetsOut, outName);
                    if (!target.exists()) { Files.copy(src.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING); assetsCopied++; }
                    String absUrl = "/uploads/note-assets/" + outName;
                    String fullMatch = im.group(1) + absUrl + im.group(3);
                    im.appendReplacement(sb, Matcher.quoteReplacement(fullMatch));
                }
            }
            im.appendTail(sb);
            md = sb.toString();

            String cat, spaceKey, title = f.getName().replace(".md", "");
            String pathStr = f.getAbsolutePath().replace('\\', '/');
            if (pathStr.contains("/考研408/")) { cat = "408 专题笔记"; spaceKey = "408"; }
            else if (pathStr.contains("/考研数学/")) { cat = "数学专题笔记"; spaceKey = "math"; }
            else if (pathStr.contains("/考研英语/")) { cat = "英语作文与评分"; spaceKey = "eng"; }
            else if (pathStr.contains("/择校数据/")) { cat = "择校资料"; spaceKey = "kb"; }
            else if (pathStr.contains("/记忆库/日志/")) { cat = "批改与复盘日志"; spaceKey = "kb"; }
            else if (f.getName().equals("USER.md")) { cat = "核心档案"; spaceKey = "kb"; title = "USER.md · 我的考研学习档案"; }
            else { cat = "笔记索引与目录"; spaceKey = "kb"; }
            boolean pinned = f.getName().equals("USER.md") || title.contains("408易错点速记") || title.contains("考研英语主观题评分标准");

            List<Long> exist = jdbc.queryForList("SELECT id FROM studio_kb_doc WHERE title=? AND (uid=? OR uid IS NULL)", Long.class, title, uid);
            if (exist.isEmpty()) {
                jdbc.update("INSERT INTO studio_kb_doc(space_key, uid, title, category, content_md, pinned) VALUES(?,?,?,?,?,?)",
                        spaceKey, uid, title, cat, md, pinned ? 1 : 0);
            } else {
                jdbc.update("UPDATE studio_kb_doc SET category=?, space_key=?, content_md=?, pinned=? WHERE id=? AND (uid=? OR uid IS NULL)",
                        cat, spaceKey, md, pinned ? 1 : 0, exist.get(0), uid);
            }
            kbSaved++;
        }
        result.put("kbDocsSaved", kbSaved);
        result.put("noteAssetsCopied", assetsCopied);

        // 5. 历史 PDF 批改报告复制与登记
        File pdfRoot = new File(ws + "/考研档案/报告");
        File newRepRoot = new File(reportDir);
        newRepRoot.mkdirs();
        List<File> pdfs = new ArrayList<>();
        if (pdfRoot.exists()) collectExt(pdfRoot, ".pdf", pdfs);
        int repCopied = 0;
        for (File pdf : pdfs) {
            String rel = pdfRoot.toURI().relativize(pdf.toURI()).getPath();
            File target = new File(newRepRoot, rel);
            if (!target.exists()) {
                target.getParentFile().mkdirs();
                Files.copy(pdf.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                repCopied++;
            }
            String title = pdf.getName().replace(".pdf", "");
            List<Long> exist = jdbc.queryForList("SELECT id FROM studio_report_file WHERE uid=? AND title=?", Long.class, uid, title);
            String scopeLabel = rel.startsWith("考研408") ? "408 判卷报告" : (rel.startsWith("考研数学") ? "数学判卷报告" : (rel.startsWith("考研英语") ? "英语判卷报告" : "历史报告"));
            String meta = objectMapper.writeValueAsString(Map.of("url", "/reports/" + rel, "size", target.length(), "legacy", true));
            if (exist.isEmpty()) {
                jdbc.update("INSERT INTO studio_report_file(uid, title, kind, rel_path, scope_label, meta_json) VALUES(?,?,'grading',?,?,CAST(? AS JSON))",
                        uid, title, rel, scopeLabel, meta);
            } else {
                jdbc.update("UPDATE studio_report_file SET rel_path=?, scope_label=?, meta_json=CAST(? AS JSON) WHERE id=?", rel, scopeLabel, meta, exist.get(0));
            }
        }
        result.put("pdfReportsIndexed", pdfs.size());
        result.put("pdfReportsCopied", repCopied);

        return ApiResult.ok(result);
    }

    private String decodeJsonString(String raw) {
        if (raw == null) return "";
        try {
            Object v = objectMapper.readValue(raw, Object.class);
            if (v instanceof String s) return s;
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(v);
        } catch (Exception e) {
            return raw;
        }
    }

    private File resolveRelativeFile(File dir, String ref) {
        String clean = ref.replace("\\", "/").split("[?#]")[0];
        File cur = dir;
        for (int i = 0; i < 6 && cur != null; i++) {
            File c = new File(cur, clean);
            if (c.exists()) return c;
            cur = cur.getParentFile();
        }
        return null;
    }

    private void collectMd(File dir, List<File> out) {
        if (!dir.exists() || !dir.isDirectory()) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) {
                if ("assets".equals(f.getName()) || "legacy".equals(f.getName()) || "档案".equals(f.getName())) continue;
                collectMd(f, out);
            } else if (f.getName().toLowerCase().endsWith(".md")) out.add(f);
        }
    }

    private void collectExt(File dir, String ext, List<File> out) {
        if (!dir.exists() || !dir.isDirectory()) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collectExt(f, ext, out);
            else if (f.getName().toLowerCase().endsWith(ext)) out.add(f);
        }
    }
}
