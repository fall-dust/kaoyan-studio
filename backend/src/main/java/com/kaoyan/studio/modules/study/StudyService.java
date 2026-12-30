package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.AiService;
import com.kaoyan.studio.modules.bank.SubjectCodes;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.modules.paper.ViewService;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.File;
import java.io.FileOutputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 学习/复现基础服务：
 * - 错题复现（四态 UNSEEN/OK/WRONG/SKIP）只写复现状态与作答尝试，绝不触碰首刷封存快照。
 * - 逐题判分/手动改分（gradeFirst）统一委托 StudySessionService 写入未封存研习批次，首刷封存后永不被覆盖。
 */
@Service
public class StudyService {
    private final JdbcTemplate jdbc;
    private final QuestionMapper questionMapper;
    private final AiService aiService;
    private final ViewService viewService;
    private final ObjectMapper objectMapper;
    private final String reportDir;
    private final String reportEngDir;
    private final TransactionTemplate txTemplate;
    private final com.kaoyan.studio.security.OwnershipGuard guard;
    private final StudySessionService sessionService;
    private final com.kaoyan.studio.modules.bank.SubjectDictService subjectDictService;

    public StudyService(JdbcTemplate jdbc, QuestionMapper questionMapper, AiService aiService,
                        ViewService viewService, ObjectMapper objectMapper,
                        PlatformTransactionManager transactionManager,
                        @Value("${kaoyan.report-dir}") String reportDir,
                        @Value("${kaoyan.report-eng-dir}") String reportEngDir,
                        com.kaoyan.studio.security.OwnershipGuard guard,
                        @Lazy StudySessionService sessionService,
                        com.kaoyan.studio.modules.bank.SubjectDictService subjectDictService) {
        this.jdbc = jdbc;
        this.questionMapper = questionMapper;
        this.aiService = aiService;
        this.viewService = viewService;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.reportDir = reportDir;
        this.reportEngDir = reportEngDir;
        this.guard = guard;
        this.sessionService = sessionService;
        this.subjectDictService = subjectDictService;
    }

    /** 逐题判分/手动改分兼容入口：写入未封存研习批次并生成该题 PDF 报告。 */
    public Map<String, Object> gradeFirst(Map<String, Object> body) {
        Map<String, Object> copy = new LinkedHashMap<>(body);
        if (copy.get("score") == null && copy.get("manualScore") != null) copy.put("score", copy.get("manualScore"));
        return sessionService.gradeLegacySingle(copy);
    }

    public void logTime(long questionId, int seconds) {
        if (seconds <= 0) return;
        jdbc.update("INSERT INTO studio_study_time_log(uid, question_id, seconds, source) VALUES(?,?,?,?)",
                CurrentUser.uid(), questionId, Math.min(seconds, 3600), "timer");
    }

    // ---------------- 报告与历史导入 ----------------

    public String generateReport(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        if (body.get("sessionId") != null) {
            long sid = Long.parseLong(String.valueOf(body.get("sessionId")));
            return sessionService.exportPdf(sid);
        }
        if (body.get("viewId") != null) {
            long viewId = Long.parseLong(String.valueOf(body.get("viewId")));
            viewService.assertViewReadable(viewId);
            List<Map<String, Object>> ss = jdbc.queryForList(
                    "SELECT id FROM studio_study_session WHERE uid=? AND view_id=? ORDER BY (kind='FIRST' AND sealed=1) DESC, (status='GRADED') DESC, id DESC LIMIT 1", uid, viewId);
            if (ss.isEmpty()) throw new BizException("当前视图还没有作答批次，请先开启研习作答后再生成报告");
            return sessionService.exportPdf(((Number) ss.get(0).get("id")).longValue());
        }
        List<Long> qids = new ArrayList<>();
        if (body.get("questionIds") instanceof List<?> list) for (Object o : list) qids.add(Long.valueOf(String.valueOf(o)));
        if (qids.isEmpty()) throw new BizException("报告中没有可包含的题目");
        boolean english = body.get("english") != null ? Boolean.parseBoolean(String.valueOf(body.get("english")))
                : isEnglish(questionMapper.selectById(qids.get(0)));
        return generateLatestSummaryPdf(uid, qids, english);
    }

    public List<Map<String, Object>> reports() {
        String uid = CurrentUser.uid();
        boolean canAny = hasAuthority("report:any") || hasAuthority("system:admin");
        List<Map<String, Object>> rows = canAny
                ? jdbc.queryForList("SELECT id, uid, title, kind, rel_path, scope_label, meta_json, created_at FROM studio_report_file ORDER BY id DESC LIMIT 300")
                : jdbc.queryForList("SELECT id, title, kind, rel_path, scope_label, meta_json, created_at FROM studio_report_file WHERE uid=? ORDER BY id DESC LIMIT 300", uid);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("title", r.get("title"));
            m.put("kind", r.get("kind"));
            if (r.get("uid") != null) m.put("uid", String.valueOf(r.get("uid")));
            m.put("scopeLabel", r.get("scope_label"));
            m.put("createdAt", String.valueOf(r.get("created_at")));
            Object mj = r.get("meta_json");
            if (mj != null) {
                try {
                    Map<String, Object> mm = objectMapper.readValue(String.valueOf(mj), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                    m.put("meta", mm);
                    m.put("url", mm.get("url"));
                } catch (Exception ignored) {}
            }
            out.add(m);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> importReportRecords(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        if (!guard.canManageContent() && !guard.isAdmin()) throw new BizException(403, "历史判卷报告录入仅限内容管理员执行");
        Map<String, Object> mapped = new LinkedHashMap<>(body);
        if (mapped.get("records") == null && body.get("items") != null) mapped.put("records", body.get("items"));
        Map<String, Object> result = sessionService.importLegacyRecords(mapped);
        int filesAdded = 0;
        if (body.get("reportFiles") instanceof List<?> fl) {
            for (Object o : fl) {
                if (!(o instanceof Map<?, ?> m)) continue;
                String rel = m.get("relPath") != null ? String.valueOf(m.get("relPath")) : "";
                if (rel.isBlank()) continue;
                String title = m.get("title") != null ? String.valueOf(m.get("title")) : "历史判卷报告";
                String kind = m.get("kind") != null ? String.valueOf(m.get("kind")) : "grading";
                String scopeLabel = m.get("scopeLabel") != null ? String.valueOf(m.get("scopeLabel")) : title;
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("source", "history-report-archive");
                meta.put("viewId", body.get("viewId"));
                jdbc.update("INSERT INTO studio_report_file(uid, title, kind, rel_path, scope_label, meta_json) VALUES(?,?,?,?,?,?)",
                        uid, title, kind, rel, scopeLabel, writeJson(meta));
                filesAdded++;
            }
        }
        result.put("reportFilesAdded", filesAdded);
        return result;
    }

    public Map<String, Object> reportFile(long id) {
        String uid = CurrentUser.uid();
        boolean canAny = hasAuthority("report:any") || hasAuthority("system:admin");
        List<Map<String, Object>> rows = canAny
                ? jdbc.queryForList("SELECT * FROM studio_report_file WHERE id=?", id)
                : jdbc.queryForList("SELECT * FROM studio_report_file WHERE id=? AND uid=?", id, uid);
        if (rows.isEmpty()) throw new BizException(404, "报告不存在");
        return rows.get(0);
    }

    private boolean hasAuthority(String code) {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities() != null && auth.getAuthorities().stream().anyMatch(a -> code.equals(a.getAuthority()));
    }

    private String generateLatestSummaryPdf(String uid, List<Long> qids, boolean english) {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        String dirPath = english ? reportEngDir : reportDir;
        File dir = new File(dirPath);
        if (!dir.exists()) dir.mkdirs();
        String baseName = "批改报告_" + (english ? "考研英语" : "专项") + "_" + stamp;
        String fileName = baseName + ".pdf";
        File file = new File(dir, fileName);
        int seq = 1;
        while (file.exists()) { fileName = baseName + "-" + (seq++) + ".pdf"; file = new File(dir, fileName); }

        StringBuilder html = new StringBuilder();
        html.append("<html><head><meta charset='utf-8'/><style>")
                .append("body{font-family:ReportSong, serif; color:#22302e; font-size:12px; line-height:1.75;} ")
                .append("h1{font-family:ReportHei, sans-serif; color:#224D48; font-size:22px; border-bottom:2px solid #B54736; padding-bottom:8px; margin:0 0 6px;} ")
                .append(".sub{color:#777; font-size:11px; margin-bottom:18px;} ")
                .append(".card{border:1px solid #d8d3c5; border-radius:4px; padding:12px 14px; margin-bottom:14px; page-break-inside:avoid;} ")
                .append(".qtitle{font-family:ReportHei, sans-serif; font-weight:bold; color:#224D48; font-size:14px; margin-bottom:6px;} ")
                .append(".score{color:#B54736; font-weight:bold; float:right;} ")
                .append("pre{white-space:pre-wrap; font-family:ReportSong, serif; background:#f7f5ef; padding:8px; border-left:3px solid #224D48; margin:4px 0;} ")
                .append("</style></head><body>");
        BigDecimal totalGot = BigDecimal.ZERO, totalMax = BigDecimal.ZERO;
        int idx = 1;
        StringBuilder cards = new StringBuilder();
        for (long qid : qids) {
            List<Map<String, Object>> recs = jdbc.queryForList("SELECT * FROM studio_answer_record WHERE uid=? AND question_id=?", uid, qid);
            Question q = questionMapper.selectById(qid);
            if (q == null || recs.isEmpty()) continue;
            Map<String, Object> r = recs.get(0);
            totalGot = totalGot.add(r.get("got_score") != null ? new BigDecimal(String.valueOf(r.get("got_score"))) : BigDecimal.ZERO);
            totalMax = totalMax.add(r.get("max_score") != null ? new BigDecimal(String.valueOf(r.get("max_score"))) : BigDecimal.ZERO);
            cards.append("<div class='card'><div class='qtitle'>第 ").append(idx++).append(" 题（").append(escape(q.getQid())).append("）<span class='score'>")
                    .append(r.get("got_score")).append(" / ").append(r.get("max_score")).append(" 分</span></div>")
                    .append("<div>").append(MarkdownHtml.toHtmlSafe(nvl(q.getStemMd()))).append("</div><pre>").append(escape(nvl(str(r.get("user_answer"))))).append("</pre></div>");
        }
        html.append("<h1>考研书斋 · 批改报告</h1><div class='sub'>生成时间：").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .append(" ｜ 得分：").append(totalGot).append(" / ").append(totalMax).append("</div>").append(cards).append("</body></html>");
        try {
            File song = new File("C:/Windows/Fonts/STSONG.TTF");
            if (!song.exists()) song = new File("C:/Windows/Fonts/Deng.ttf");
            File hei = new File("C:/Windows/Fonts/simhei.ttf");
            if (!hei.exists()) hei = song;
            try (FileOutputStream fos = new FileOutputStream(file)) {
                PdfRendererBuilder builder = new PdfRendererBuilder();
                if (song.exists()) builder.useFont(song, "ReportSong");
                if (hei.exists()) builder.useFont(hei, "ReportHei");
                builder.withHtmlContent(html.toString(), null);
                builder.toStream(fos);
                builder.run();
            }
        } catch (Exception e) {
            throw new BizException("PDF 报告生成失败：" + e.getMessage());
        }
        String relWebPath = english ? "/reports/考研英语/" + fileName : "/reports/" + fileName;
        String dbRel = english ? "考研英语/" + fileName : fileName;
        jdbc.update("INSERT INTO studio_report_file(uid, title, kind, rel_path, scope_label, meta_json) VALUES(?,?,?,?,?,?)",
                uid, "批改报告", english ? "english" : "grading", dbRel, "专项题目",
                writeJson(Map.of("url", relWebPath, "total", totalGot, "max", totalMax, "count", qids.size())));
        return relWebPath;
    }

    // ---------------- 客观题铁律判分 ----------------

    public boolean gradeChoice(String userAns, String answerMd) {
        return gradeChoice(userAns, answerMd, null);
    }

    public boolean gradeChoice(String userAns, String answerMd, String analysisMd) {
        return ChoiceAnswer.matches(userAns, answerMd, analysisMd);
    }

    public double gradeFill(Object userBlanksObj, String userAnswer, String answerMd) {
        List<String> stdBlanks = splitBlanks(answerMd);
        List<String> userBlanks = new ArrayList<>();
        if (userBlanksObj instanceof List<?> list) {
            for (Object o : list) userBlanks.add(o == null ? "" : String.valueOf(o).trim());
        } else if (userAnswer != null && !userAnswer.isBlank()) {
            userBlanks = splitBlanks(userAnswer);
        }
        if (stdBlanks.isEmpty()) stdBlanks = List.of(answerMd == null ? "" : answerMd.trim());
        if (userBlanks.isEmpty()) return 0;
        int total = stdBlanks.size();
        int right = 0;
        for (int i = 0; i < total; i++) {
            String ua = i < userBlanks.size() ? userBlanks.get(i) : "";
            if (blankMatch(ua, stdBlanks.get(i))) right++;
        }
        if (total == 1) return right == 1 ? 1.0 : 0.0;
        return Math.round((double) right / total * 1000.0) / 1000.0;
    }

    private boolean blankMatch(String ua, String sa) {
        String a = ua.trim().toLowerCase().replaceAll("\\s+", "");
        String b = sa == null ? "" : sa.trim().toLowerCase().replaceAll("\\s+", "");
        return !a.isEmpty() && (a.equals(b) || stripLatex(a).equals(stripLatex(b)));
    }

    private String stripLatex(String s) {
        return s.replace("\\frac", "").replace("{", "").replace("}", "").replace("\\left", "").replace("\\right", "");
    }

    private List<String> splitBlanks(String text) {
        if (text == null || text.isBlank()) return List.of();
        String clean = text.replaceAll("(?is)<[^>]+>", "").replace("**", "").replace("答案", "").replace("：", " ").replace(":", " ").trim();
        String[] parts = clean.split("[;；\\n]|\\s{3,}");
        List<String> out = new ArrayList<>();
        for (String p : parts) if (!p.trim().isEmpty()) out.add(p.trim());
        return out.isEmpty() ? List.of(clean) : out;
    }

    private double round2(double v) { return Math.round(v * 100.0) / 100.0; }

    public boolean isEnglish(Question q) {
        if (q == null) return false;
        // 英语科目自动识别（内置 204 或归属用户我的科目名称含「英语」），无需在科目管理手选判分规则
        String ownerUid = q.getUid() != null ? q.getUid() : CurrentUser.uidOrNull();
        if (q.getSubjectCode() != null && !q.getSubjectCode().isBlank()) {
            return subjectDictService.isEnglishSubject(ownerUid, q.getSubjectCode());
        }
        return false;
    }

    private static String nvl(String s) { return s == null ? "" : s; }
    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static String escape(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }

    public String writeJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }
}

