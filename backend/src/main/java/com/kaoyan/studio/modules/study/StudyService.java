package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.AiService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.modules.bank.mapper.QuestionUserMetaMapper;
import com.kaoyan.studio.modules.bank.entity.QuestionUserMeta;
import com.kaoyan.studio.modules.paper.PaperService;
import com.kaoyan.studio.modules.paper.ViewService;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.File;
import java.io.FileOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
public class StudyService {
    private final JdbcTemplate jdbc;
    private final QuestionMapper questionMapper;
    private final AiService aiService;
    private final ViewService viewService;
    private final PaperService paperService;
    private final ObjectMapper objectMapper;
    private final String reportDir;
    private final String reportEngDir;
    private final String uploadDir;
    private final TransactionTemplate txTemplate;
    private final com.kaoyan.studio.security.OwnershipGuard guard;

    public StudyService(JdbcTemplate jdbc, QuestionMapper questionMapper, AiService aiService,
                        ViewService viewService, PaperService paperService, ObjectMapper objectMapper,
                        PlatformTransactionManager transactionManager,
                        @Value("${kaoyan.report-dir}") String reportDir,
                        @Value("${kaoyan.report-eng-dir}") String reportEngDir,
                        @Value("${kaoyan.upload-dir}") String uploadDir,
                        com.kaoyan.studio.security.OwnershipGuard guard) {
        this.jdbc = jdbc;
        this.questionMapper = questionMapper;
        this.aiService = aiService;
        this.viewService = viewService;
        this.paperService = paperService;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.reportDir = reportDir;
        this.reportEngDir = reportEngDir;
        this.uploadDir = uploadDir;
        this.guard = guard;
    }

    /**
     * 首刷/正式判卷：选择只判字母；填空只按空判分；主观题 AI 或显式手动分。写首刷档案并自动入错题池。
     * 注意：不加 @Transactional 包住大模型调用——LLM 在事务外执行，DB 写入用短事务原子提交；
     * PDF 报告在事务提交后生成，即使 PDF 渲染异常也不会回滚已落库的判卷分数。
     */
    public Map<String, Object> gradeFirst(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        long questionId = Long.parseLong(String.valueOf(body.get("questionId")));
        Question q = questionMapper.selectById(questionId);
        if (q == null) throw new BizException(404, "题目不存在");
        guard.assertQuestionReadable(questionId);

        String userAnswer = body.get("userAnswer") != null ? String.valueOf(body.get("userAnswer")) : "";
        Double maxScore = q.getMaxScore() != null ? q.getMaxScore().doubleValue() : 2.0;
        Double score;
        String note = "";
        Map<String, Object> reviewDetail = new LinkedHashMap<>();
        boolean manualBranch = body.get("manualScore") != null;
        Long paperId = body.get("paperId") != null ? Long.valueOf(String.valueOf(body.get("paperId"))) : null;

        if (manualBranch) {
            score = clampScore(Double.parseDouble(String.valueOf(body.get("manualScore"))), maxScore);
        } else if ("choice".equals(q.getQType())) {
            score = gradeChoice(userAnswer, q.getAnswerMd()) ? maxScore : 0.0;
        } else if ("fill".equals(q.getQType())) {
            score = gradeFill(body.get("userBlanks"), userAnswer, q.getAnswerMd()) * maxScore;
            score = round2(clampScore(score, maxScore));
        } else {
            boolean english = isEnglish(q);
            Map<String, Object> ai = aiService.gradeSubjective(q, userAnswer, english);
            score = ((Number) ai.get("score")).doubleValue();
            note = String.valueOf(ai.getOrDefault("comment", ""));
            reviewDetail.putAll(ai);
        }
        score = clampScore(score, maxScore);
        final double fScore = score;
        final String fNote = note;
        final boolean okM = fScore >= maxScore - 0.0001;
        final Map<String, Object> fReviewDetail = reviewDetail;

        // 短事务原子写入首刷档案、卷面分与错题池
        Map<String, Object> persisted = txTemplate.execute(status -> {
            if (manualBranch) {
                Integer hasRec = jdbc.queryForObject("SELECT COUNT(*) FROM studio_answer_record WHERE uid=? AND question_id=?", Integer.class, uid, questionId);
                if (hasRec != null && hasRec > 0) {
                    // 已有首刷档案的手动核定：仅改分数/对错标志与判卷时间，完整保留原四段讲评 note_md、作答与讲评详情
                    jdbc.update("UPDATE studio_answer_record SET got_score=?, max_score=?, is_ok=?, judged_at=NOW(3) WHERE uid=? AND question_id=?",
                            fScore, maxScore, okM ? 1 : 0, uid, questionId);
                } else {
                    jdbc.update("INSERT INTO studio_answer_record(uid, question_id, paper_id, got_score, max_score, is_ok, user_answer, user_ans_html, note_md, judged_at) VALUES(?,?,?,?,?,?,?,'',?,NOW(3))",
                            uid, questionId, paperId,
                            fScore, maxScore, okM ? 1 : 0, "", "手动核定分数：" + fScore + "/" + maxScore);
                }
                if (paperId != null) {
                    refreshPaperScore(uid, paperId);
                } else {
                    Long pid = jdbc.queryForObject("SELECT paper_id FROM studio_answer_record WHERE uid=? AND question_id=?", Long.class, uid, questionId);
                    if (pid != null) refreshPaperScore(uid, pid);
                }
                if (!okM) upsertPool(uid, questionId, true, false);
                return new LinkedHashMap<>(Map.of("alreadyGraded", false));
            }

            Integer existing = jdbc.queryForObject("SELECT COUNT(*) FROM studio_answer_record WHERE uid=? AND question_id=?", Integer.class, uid, questionId);
            boolean overwrite = Boolean.parseBoolean(String.valueOf(body.getOrDefault("overwrite", false)));
            if (existing != null && existing > 0 && !overwrite) {
                List<Map<String, Object>> old = jdbc.queryForList("SELECT * FROM studio_answer_record WHERE uid=? AND question_id=?", uid, questionId);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("alreadyGraded", true);
                m.put("record", old.get(0));
                return m;
            }

            String userAnsHtml = com.kaoyan.studio.modules.study.MarkdownHtml.toHtml(userAnswer);
            jdbc.update("""
                    INSERT INTO studio_answer_record(uid, question_id, paper_id, got_score, max_score, is_ok, user_answer, user_ans_html, review_json, loss_json, solution_md, note_md, judged_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,NOW(3))
                    ON DUPLICATE KEY UPDATE paper_id=VALUES(paper_id), got_score=VALUES(got_score), max_score=VALUES(max_score), is_ok=VALUES(is_ok),
                      user_answer=VALUES(user_answer), user_ans_html=VALUES(user_ans_html), review_json=VALUES(review_json), solution_md=VALUES(solution_md), note_md=VALUES(note_md), judged_at=NOW(3)
                    """,
                    uid, questionId, paperId,
                    fScore, maxScore, okM ? 1 : 0, userAnswer, userAnsHtml,
                    writeJson(fReviewDetail), writeJson(fReviewDetail.get("lostPoints")), q.getAnalysisMd(), fNote);

            Long effPaperId = paperId != null ? paperId : jdbc.queryForObject("SELECT paper_id FROM studio_answer_record WHERE uid=? AND question_id=?", Long.class, uid, questionId);
            if (effPaperId != null) refreshPaperScore(uid, effPaperId);
            // 判卷错题自动入错题池（答对不移出既有错题池，遵循错题池含已掌握题）
            if (!okM) upsertPool(uid, questionId, true, false);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("alreadyGraded", false);
            return m;
        });

        Map<String, Object> result = new LinkedHashMap<>();
        boolean already = persisted != null && Boolean.TRUE.equals(persisted.get("alreadyGraded"));
        if (already) {
            result.putAll(persisted);
            result.put("pdfReport", "");
            return result;
        }
        // 事务已提交，生成并归档 PDF 报告（手动核定也生成）
        PdfOutcome po = safeGeneratePdf(uid, List.of(questionId), paperId, isEnglish(q));
        result.put("alreadyGraded", false);
        result.put("score", fScore);
        result.put("maxScore", maxScore);
        result.put("isOk", okM);
        result.put("note", manualBranch ? "手动核定改分（保留原讲评）" : fNote);
        if (!manualBranch) result.put("review", fReviewDetail);
        result.put("pdfReport", po.url());
        if (po.error() != null) result.put("pdfError", po.error());
        return result;
    }

    private void refreshPaperScore(String uid, long paperId) {
        BigDecimal sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(ar.got_score),0) FROM studio_answer_record ar WHERE ar.uid=? AND ar.paper_id=?",
                BigDecimal.class, uid, paperId);
        jdbc.update("INSERT INTO studio_paper_score(uid, paper_id, earned, graded_at) VALUES(?,?,?,NOW(3)) ON DUPLICATE KEY UPDATE earned=VALUES(earned), graded_at=NOW(3)",
                uid, paperId, sum == null ? BigDecimal.ZERO : sum);
    }

    /**
     * 复现判题：四态 UNSEEN / OK / WRONG / SKIP，结果只写复现状态与历史，绝不回写首刷档案。
     * 判分顺序铁律：skip > manualResult（手动判对错优先） > 传图AI判 > 选择题字母 > 填空按空判分 > 主观AI判。
     * LLM 调用在事务外执行，落库用短事务原子提交。
     */
    public Map<String, Object> submitDrill(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        long questionId = Long.parseLong(String.valueOf(body.get("questionId")));
        Long viewId = body.get("viewId") != null ? Long.valueOf(String.valueOf(body.get("viewId"))) : null;
        Question q = questionMapper.selectById(questionId);
        if (q == null) throw new BizException(404, "题目不存在");
        guard.assertQuestionReadable(questionId);

        String contentMd = body.get("contentMd") != null ? String.valueOf(body.get("contentMd")) : "";
        @SuppressWarnings("unchecked")
        List<String> images = body.get("images") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();

        String verdict;
        BigDecimal score = null;
        Map<String, Object> aiReview = new LinkedHashMap<>();
        if (body.get("skip") != null && Boolean.parseBoolean(String.valueOf(body.get("skip")))) {
            verdict = "SKIP";
            aiReview.put("comment", "本轮显式跳过（可回撤）");
        } else if (body.get("manualResult") != null && !String.valueOf(body.get("manualResult")).isBlank()) {
            String mr = String.valueOf(body.get("manualResult"));
            verdict = "SKIP".equalsIgnoreCase(mr) ? "SKIP" : ("OK".equalsIgnoreCase(mr) ? "OK" : "WRONG");
            score = "OK".equals(verdict) && q.getMaxScore() != null ? q.getMaxScore() : BigDecimal.ZERO;
            aiReview.put("manualOverride", true);
            aiReview.put("comment", "手动判定为" + ("OK".equals(verdict) ? "对" : "SKIP".equals(verdict) ? "跳过" : "错"));
        } else if (!images.isEmpty() || (body.get("forceAi") != null && Boolean.parseBoolean(String.valueOf(body.get("forceAi"))))) {
            Map<String, Object> ai = aiService.gradeDrillImages(q, images, contentMd);
            String v = String.valueOf(ai.get("verdict"));
            verdict = "OK".equalsIgnoreCase(v) ? "OK" : "WRONG";
            score = BigDecimal.valueOf(clampScore(new BigDecimal(String.valueOf(ai.get("score"))).doubleValue(), q.getMaxScore() != null ? q.getMaxScore().doubleValue() : 10.0));
            aiReview = ai;
            if (contentMd.isBlank() && ai.get("recognizedAnswer") != null) contentMd = String.valueOf(ai.get("recognizedAnswer"));
        } else if ("choice".equals(q.getQType())) {
            boolean ok = gradeChoice(contentMd, q.getAnswerMd());
            verdict = ok ? "OK" : "WRONG";
            score = ok ? q.getMaxScore() : BigDecimal.ZERO;
        } else if ("fill".equals(q.getQType())) {
            // 填空题只按空判分：单空对=满分/错=0，不走 60% 线
            double ratio = gradeFill(body.get("userBlanks"), contentMd, q.getAnswerMd());
            double maxS = q.getMaxScore() != null ? q.getMaxScore().doubleValue() : 2.0;
            double gotF = round2(clampScore(ratio * maxS, maxS));
            verdict = gotF >= maxS - 0.0001 ? "OK" : "WRONG";
            score = BigDecimal.valueOf(gotF);
            aiReview.put("comment", "OK".equals(verdict) ? "填空按空判分：全部正确" : "填空按空判分：存在错误空");
        } else if (!contentMd.isBlank()) {
            Map<String, Object> ai = aiService.gradeSubjective(q, contentMd, isEnglish(q));
            Object okObj = ai.get("isOk");
            boolean aiOk = okObj instanceof Boolean b ? b : (okObj != null && Boolean.parseBoolean(String.valueOf(okObj)));
            verdict = aiOk ? "OK" : "WRONG";
            score = BigDecimal.valueOf(clampScore(new BigDecimal(String.valueOf(ai.get("score"))).doubleValue(), q.getMaxScore() != null ? q.getMaxScore().doubleValue() : 10.0));
            aiReview = ai;
        } else {
            throw new BizException("请填写作答文本或上传作答图片后再提交判题");
        }

        final String fContent = contentMd;
        final String fVerdict = verdict;
        final BigDecimal fScore = score;
        final Map<String, Object> fAiReview = aiReview;
        Long attemptId = txTemplate.execute(status -> {
            jdbc.update("INSERT INTO studio_practice_attempt(uid, question_id, drill_view_id, scene, content_md, images_json, verdict, score, ai_review_json) VALUES(?,?,?,?,?,?,?,?,?)",
                    uid, questionId, viewId, "DRILL", fContent, writeJson(images), fVerdict, fScore, writeJson(fAiReview));
            Long aid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            String state = switch (fVerdict) {
                case "OK" -> "OK";
                case "SKIP" -> "SKIP";
                default -> "WRONG";
            };
            jdbc.update("INSERT INTO studio_drill_state(uid, question_id, state, last_attempt_id, updated_at) VALUES(?,?,?,?,NOW(3)) ON DUPLICATE KEY UPDATE state=VALUES(state), last_attempt_id=VALUES(last_attempt_id), updated_at=NOW(3)",
                    uid, questionId, state, aid);
            return aid;
        });

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("verdict", verdict);
        res.put("state", switch (verdict) { case "OK" -> "OK"; case "SKIP" -> "SKIP"; default -> "WRONG"; });
        res.put("score", score);
        res.put("review", aiReview);
        res.put("attemptId", attemptId);
        return res;
    }

    @Transactional
    public void resetDrillState(long questionId, String viewKey) {
        String uid = CurrentUser.uid();
        jdbc.update("UPDATE studio_drill_state SET state='UNSEEN', updated_at=NOW(3) WHERE uid=? AND question_id=?", uid, questionId);
    }

    public void resetViewDrill(long viewId, String scope) {
        String uid = CurrentUser.uid();
        List<Long> qids = viewService.resolveQuestionIds(viewId);
        if (qids.isEmpty()) return;
        if ("skipOnly".equals(scope)) {
            String in = "(" + String.join(",", Collections.nCopies(qids.size(), "?")) + ")";
            List<Object> args = new ArrayList<>();
            args.add(uid);
            args.addAll(qids);
            jdbc.update("UPDATE studio_drill_state SET state='UNSEEN' WHERE uid=? AND state='SKIP' AND question_id IN " + in, args.toArray());
        } else {
            for (Long qid : qids) resetDrillState(qid, null);
        }
        jdbc.update("UPDATE studio_drill_progress SET finished=0, current_qid=NULL WHERE uid=? AND view_id=?", uid, viewId);
    }

    public void saveProgress(long viewId, Map<String, Object> body) {
        String uid = CurrentUser.uid();
        jdbc.update("""
                INSERT INTO studio_drill_progress(uid, view_id, queue_json, current_qid, round_no, finished, updated_at)
                VALUES(?,?,?,?,?,?,NOW(3))
                ON DUPLICATE KEY UPDATE queue_json=VALUES(queue_json), current_qid=VALUES(current_qid), round_no=VALUES(round_no), finished=VALUES(finished), updated_at=NOW(3)
                """,
                uid, viewId, writeJson(body.get("queue")),
                body.get("currentQid") != null ? String.valueOf(body.get("currentQid")) : null,
                body.get("roundNo") != null ? Integer.parseInt(String.valueOf(body.get("roundNo"))) : 1,
                body.get("finished") != null && Boolean.parseBoolean(String.valueOf(body.get("finished"))) ? 1 : 0);
    }

    public List<Map<String, Object>> progressOf(long viewId) {
        String uid = CurrentUser.uid();
        return jdbc.queryForList("SELECT * FROM studio_drill_progress WHERE uid=? AND view_id=?", uid, viewId);
    }

    public void logTime(long questionId, int seconds) {
        if (seconds <= 0) return;
        jdbc.update("INSERT INTO studio_study_time_log(uid, question_id, seconds, source) VALUES(?,?,?,?)",
                CurrentUser.uid(), questionId, Math.min(seconds, 3600), "timer");
    }

    // ---------------- PDF 批改报告生成与归档 ----------------

    private record PdfOutcome(String url, String error) {}

    private PdfOutcome safeGeneratePdf(String uid, List<Long> qids, Long paperId, boolean english) {
        try {
            String url = txTemplate.execute(status -> generateGradingPdf(uid, qids, paperId, english));
            return new PdfOutcome(url != null ? url : "", null);
        } catch (Exception e) {
            return new PdfOutcome("", "判卷成绩已保存，但 PDF 报告生成失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    public String generateReport(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        List<Long> qids = new ArrayList<>();
        if (body.get("questionIds") instanceof List<?> list) {
            for (Object o : list) qids.add(Long.valueOf(String.valueOf(o)));
        } else if (body.get("viewId") != null) {
            qids = viewService.resolveQuestionIds(Long.valueOf(String.valueOf(body.get("viewId"))));
        }
        if (qids.isEmpty()) throw new BizException("报告中没有可包含的题目");
        Long paperId = body.get("paperId") != null ? Long.valueOf(String.valueOf(body.get("paperId"))) : null;
        boolean english = body.get("english") != null ? Boolean.parseBoolean(String.valueOf(body.get("english")))
                : isEnglish(questionMapper.selectById(qids.get(0)));
        return generateGradingPdf(uid, qids, paperId, english);
    }

    public List<Map<String, Object>> reports() {
        String uid = CurrentUser.uid();
        return jdbc.queryForList("SELECT id, title, kind, scope_label AS scopeLabel, meta_json AS metaJson, created_at AS createdAt FROM studio_report_file WHERE uid=? ORDER BY id DESC LIMIT 200", uid);
    }

    public Map<String, Object> reportFile(long id) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_report_file WHERE id=? AND uid=?", id, uid);
        if (rows.isEmpty()) throw new BizException(404, "报告不存在");
        return rows.get(0);
    }

    private String generateGradingPdf(String uid, List<Long> qids, Long paperId, boolean english) {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        String dirPath = english ? reportEngDir : reportDir;
        File dir = new File(dirPath);
        if (!dir.exists()) dir.mkdirs();
        String baseName = "批改报告_" + (english ? "考研英语" : (paperId != null ? "整卷" : "专项")) + "_" + stamp;
        String fileName = baseName + ".pdf";
        File file = new File(dir, fileName);
        int seq = 1;
        while (file.exists()) {
            fileName = baseName + "-" + (seq++) + ".pdf";
            file = new File(dir, fileName);
        }

        StringBuilder html = new StringBuilder();
        html.append("<html><head><meta charset='utf-8'/><style>")
                .append("body{font-family:ReportSong, serif; color:#22302e; font-size:12px; line-height:1.75;} ")
                .append("h1{font-family:ReportHei, sans-serif; color:#224D48; font-size:22px; border-bottom:2px solid #B54736; padding-bottom:8px; margin:0 0 6px;} ")
                .append(".sub{color:#777; font-size:11px; margin-bottom:18px;} ")
                .append(".card{border:1px solid #d8d3c5; border-radius:4px; padding:12px 14px; margin-bottom:14px; page-break-inside:avoid;} ")
                .append(".qtitle{font-family:ReportHei, sans-serif; font-weight:bold; color:#224D48; font-size:14px; margin-bottom:6px;} ")
                .append(".score{color:#B54736; font-weight:bold; float:right;} ")
                .append(".label{color:#666; font-size:11px; margin-top:6px; font-weight:bold;} ")
                .append("pre{white-space:pre-wrap; font-family:ReportSong, serif; background:#f7f5ef; padding:8px; border-left:3px solid #224D48; margin:4px 0;} ")
                .append("</style></head><body>");

        BigDecimal totalGot = BigDecimal.ZERO, totalMax = BigDecimal.ZERO;
        int okCount = 0;
        String scopeLabel = "专项题目";
        if (paperId != null) {
            List<String> titles = jdbc.queryForList("SELECT title FROM studio_paper WHERE id=?", String.class, paperId);
            if (!titles.isEmpty()) scopeLabel = titles.get(0);
        }
        for (long qid : qids) {
            List<Map<String, Object>> recs = jdbc.queryForList("SELECT * FROM studio_answer_record WHERE uid=? AND question_id=?", uid, qid);
            Question q = questionMapper.selectById(qid);
            if (q == null) continue;
            if (recs.isEmpty()) continue;
            Map<String, Object> r = recs.get(0);
            BigDecimal got = (BigDecimal) r.get("got_score");
            BigDecimal max = (BigDecimal) r.get("max_score");
            totalGot = totalGot.add(got);
            totalMax = totalMax.add(max);
            if (isOne(r.get("is_ok"))) okCount++;
        }
        html.append("<h1>考研书斋 · 批改报告</h1><div class='sub'>范围：").append(escape(scopeLabel))
                .append(" ｜ 生成时间：").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .append(" ｜ 得分：<b style='color:#B54736'>").append(totalGot).append(" / ").append(totalMax).append("</b> ｜ 满分题数：").append(okCount).append("/").append(qids.size())
                .append("</div>");

        int idx = 1;
        for (long qid : qids) {
            List<Map<String, Object>> recs = jdbc.queryForList("SELECT * FROM studio_answer_record WHERE uid=? AND question_id=?", uid, qid);
            Question q = questionMapper.selectById(qid);
            if (q == null || recs.isEmpty()) continue;
            Map<String, Object> r = recs.get(0);
            html.append("<div class='card'><div class='qtitle'>第 ").append(idx++).append(" 题（编号 ").append(escape(q.getQid())).append("）")
                    .append("<span class='score'>").append(r.get("got_score")).append(" / ").append(r.get("max_score")).append(" 分</span></div>");
            html.append("<div class='label'>题干</div><div>").append(com.kaoyan.studio.modules.study.MarkdownHtml.toHtmlSafe(nvl(q.getStemMd()))).append("</div>");
            html.append("<div class='label'>我的作答</div><pre>").append(escape(nvl(String.valueOf(r.get("user_answer"))))).append("</pre>");
            html.append("<div class='label'>参考答案</div><div>").append(com.kaoyan.studio.modules.study.MarkdownHtml.toHtmlSafe(nvl(q.getAnswerMd()))).append("</div>");
            if (r.get("note_md") != null && !String.valueOf(r.get("note_md")).isBlank()) {
                html.append("<div class='label'>判卷评语</div><pre>").append(escape(String.valueOf(r.get("note_md")))).append("</pre>");
            }
            html.append("</div>");
        }
        html.append("</body></html>");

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
        jdbc.update("INSERT INTO studio_report_file(uid, title, kind, rel_path, scope_label, paper_id, meta_json) VALUES(?,?,?,?,?,?,?)",
                uid, "批改报告 " + scopeLabel, english ? "english" : "grading", dbRel, scopeLabel, paperId,
                writeJson(Map.of("url", relWebPath, "total", totalGot, "max", totalMax, "count", qids.size())));
        return relWebPath;
    }

    private boolean isOne(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() == 1;
        String s = String.valueOf(v).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    private String nvl(String s) { return s == null ? "" : s; }
    private String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ---------------- 客观题铁律判分 ----------------

    public boolean gradeChoice(String userAns, String answerMd) {
        String u = extractLetters(userAns);
        String a = extractLetters(answerMd);
        return !u.isEmpty() && u.equals(a);
    }

    private String extractLetters(String text) {
        if (text == null) return "";
        String s = text.replaceAll("\\$", "").replaceAll("答案[:：]", "").trim().toUpperCase();
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) if (c >= 'A' && c <= 'J') sb.append(c);
        char[] arr = sb.toString().toCharArray();
        Arrays.sort(arr);
        return new String(arr);
    }

    private double gradeFill(Object userBlanksObj, String userAnswer, String answerMd) {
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
        // 单空即对=满分/错=0，多空按空数比例得满分小数后再按得分粒度处理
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

    private double clampScore(double score, double max) {
        if (Double.isNaN(score) || score < 0) return 0;
        return round2(Math.min(max, score));
    }

    private double round2(double v) { return Math.round(v * 100.0) / 100.0; }

    public boolean isEnglish(Question q) {
        if (q == null) return false;
        String s = String.join(" ", nvl(q.getSection()), nvl(q.getPart()), nvl(q.getSourceNote()), nvl(q.getQid()), nvl(q.getBookName()));
        return s.contains("英语") || s.toLowerCase().contains("eng") || s.contains("小作文") || s.contains("大作文") || s.contains("翻译");
    }

    private void upsertPool(String uid, long questionId, boolean inPool, boolean manualOut) {
        List<Map<String, Object>> exist = jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id=?", uid, questionId);
        if (exist.isEmpty()) {
            jdbc.update("INSERT INTO studio_question_user_meta(uid, question_id, in_pool, pool_manual_out, updated_at) VALUES(?,?,?,?,NOW(3))",
                    uid, questionId, inPool ? 1 : 0, manualOut ? 1 : 0);
        } else {
            jdbc.update("UPDATE studio_question_user_meta SET in_pool=?, pool_manual_out=?, updated_at=NOW(3) WHERE uid=? AND question_id=?",
                    inPool ? 1 : 0, manualOut ? 1 : 0, uid, questionId);
        }
    }

    public String writeJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }
}
