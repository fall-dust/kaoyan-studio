package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.paper.ViewService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 做题详情（首刷档案）、统计大盘、判分记录、考点索引与学习中心的只读聚合接口。
 * 所有数据实时来自后端数据库，不做前端冻结快照。
 */
@RestController
public class StudyInsightController {
    private final JdbcTemplate jdbc;
    private final QuestionService questionService;
    private final ViewService viewService;
    private final ObjectMapper objectMapper;

    public StudyInsightController(JdbcTemplate jdbc, QuestionService questionService,
                                  ViewService viewService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.questionService = questionService;
        this.viewService = viewService;
        this.objectMapper = objectMapper;
    }

    // ==================== 试卷/视图「我的做题详情」聚合 ====================

    @GetMapping("/api/study/archive")
    public ApiResult<Map<String, Object>> archive(@RequestParam(required = false) String viewKey,
                                                 @RequestParam(required = false) Long viewId) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> vrows = com.kaoyan.studio.modules.paper.ViewService.resolveViewRows(jdbc, viewKey, viewId);
        if (viewKey == null && viewId == null) throw new BizException("请指定 viewKey 或 viewId");
        if (vrows.isEmpty()) throw new BizException(404, "视图不存在");
        Map<String, Object> v = vrows.get(0);
        Long vid = ((Number) v.get("id")).longValue();
        viewService.assertViewReadable(vid);

        List<Long> qids = viewService.resolveQuestionIds(vid);
        if (qids.isEmpty() && v.get("paper_id") != null) {
            qids = jdbc.queryForList(
                    "SELECT bi.question_id FROM studio_view_question vq JOIN studio_bank_item bi ON bi.bank_id = ? " +
                            "WHERE vq.view_id=? ORDER BY bi.id", Long.class, ((Number) v.get("paper_id")).longValue(), vid);
        }

        List<Map<String, Object>> items = qids.isEmpty() ? new ArrayList<>() : questionService.listByIdsInOrder(qids, true);

        // 批量补齐完整首刷判卷记录（讲评 noteMd、解析 review、手写/文本作答）、停留时长、AI 生效解析 blocks
        Map<Long, Map<String, Object>> ansMap = new HashMap<>();
        Map<Long, Long> stayMap = new HashMap<>();
        Map<Long, List<Map<String, Object>>> aiMap = new HashMap<>();
        if (!qids.isEmpty()) {
            String in = "(" + String.join(",", Collections.nCopies(qids.size(), "?")) + ")";
            Object[] idArgs = qids.toArray();
            List<Object> uargs = new ArrayList<>(); uargs.add(uid); Collections.addAll(uargs, idArgs);
            for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM studio_answer_record WHERE uid=? AND question_id IN " + in, uargs.toArray())) {
                Map<String, Object> cam = new LinkedHashMap<>();
                cam.put("graded", true);
                BigDecimal got = dec(r.get("got_score"));
                BigDecimal max = dec(r.get("max_score"));
                cam.put("score", got);
                cam.put("gotScore", got);
                cam.put("maxScore", max);
                cam.put("isOk", num(r.get("is_ok")) == 1);
                cam.put("userAnswer", str(r.get("user_answer")));
                cam.put("userAnsHtml", str(r.get("user_ans_html")));
                cam.put("noteMd", str(r.get("note_md")));
                cam.put("solutionMd", str(r.get("solution_md")));
                Object rev = parseJson(r.get("review_json"));
                cam.put("review", rev);
                cam.put("loss", parseJson(r.get("loss_json")));
                cam.put("gradedAt", str(r.get("judged_at")));
                ansMap.put(num(r.get("question_id")), cam);
            }
            for (Map<String, Object> t : jdbc.queryForList("SELECT question_id, SUM(seconds) AS sec FROM studio_study_time_log WHERE question_id IN " + in + " GROUP BY question_id", idArgs)) {
                stayMap.put(num(t.get("question_id")), num(t.get("sec")));
            }
            for (Map<String, Object> a : jdbc.queryForList("SELECT question_id, blocks_json FROM studio_ai_answer_version WHERE is_active=1 AND question_id IN " + in + " ORDER BY id DESC", idArgs)) {
                Long qid = num(a.get("question_id"));
                if (!aiMap.containsKey(qid)) {
                    Object blocks = parseJson(a.get("blocks_json"));
                    if (blocks instanceof List<?> bl) {
                        List<Map<String, Object>> clean = new ArrayList<>();
                        for (Object o : bl) if (o instanceof Map<?, ?> mm) {
                            Map<String, Object> c = new LinkedHashMap<>();
                            for (Map.Entry<?, ?> en : mm.entrySet()) c.put(String.valueOf(en.getKey()), en.getValue());
                            clean.add(c);
                        }
                        aiMap.put(qid, clean);
                    }
                }
            }
        }

        BigDecimal sumGot = BigDecimal.ZERO, sumMax = BigDecimal.ZERO;
        int right = 0, part = 0, wrong = 0, blank = 0, starred = 0, noted = 0, choice = 0, fill = 0, essay = 0;
        long totalStay = 0;
        for (Map<String, Object> q : items) {
            Long id = num(q.get("id"));
            q.put("staySeconds", stayMap.getOrDefault(id, 0L));
            q.put("aiBlocks", aiMap.getOrDefault(id, List.of()));
            Map<String, Object> rec = ansMap.get(id);
            if (rec != null) q.put("answerRecord", rec);
            else {
                Map<String, Object> empty = new LinkedHashMap<>(); empty.put("graded", false); q.put("answerRecord", empty);
            }
            String qt = str(q.get("qType"));
            if ("choice".equals(qt)) choice++; else if ("fill".equals(qt)) fill++; else essay++;
            BigDecimal m = dec(q.get("maxScore"));
            sumMax = sumMax.add(m);
            boolean graded = rec != null && (rec.get("score") != null || !str(rec.get("noteMd")).isEmpty());
            BigDecimal got = graded ? dec(rec.get("gotScore")) : BigDecimal.ZERO;
            if (graded) sumGot = sumGot.add(got);
            if (!graded) blank++;
            else if (rec.get("isOk").equals(true) || (m.signum() > 0 && got.compareTo(m) >= 0)) right++;
            else if (got.signum() > 0 && got.compareTo(m) < 0) part++;
            else wrong++;
            Map<?, ?> mm = (Map<?, ?>) q.get("myMeta");
            if (mm != null) {
                if (Boolean.TRUE.equals(mm.get("starred"))) starred++;
                if (!str(mm.get("personalNote")).isBlank()) noted++;
            }
            totalStay += stayMap.getOrDefault(id, 0L);
        }

        Map<String, Object> paperInfo = null;
        BigDecimal earned = sumGot, fullScore = dec(v.get("paper_id")) != null ? null : null;
        Long paperId = v.get("paper_id") != null ? ((Number) v.get("paper_id")).longValue() : null;
        if (paperId != null) {
            List<Map<String, Object>> ps = jdbc.queryForList("SELECT p.*, s.earned AS paper_earned FROM studio_paper p LEFT JOIN studio_paper_score s ON s.paper_id=p.id AND s.uid=? WHERE p.id=?", uid, paperId);
            if (!ps.isEmpty()) {
                Map<String, Object> p = ps.get(0);
                Map<String, Object> pi = new LinkedHashMap<>();
                pi.put("id", p.get("id")); pi.put("title", p.get("title")); pi.put("year", p.get("year"));
                pi.put("fullScore", p.get("full_score"));
                Object ex = parseJson(p.get("extra_json"));
                pi.put("extra", ex);
                paperInfo = pi;
                fullScore = dec(p.get("full_score"));
                if (p.get("paper_earned") != null) earned = dec(p.get("paper_earned"));
            }
        }
        if (fullScore == null || fullScore.signum() == 0) fullScore = sumMax;
        BigDecimal rate = fullScore.signum() > 0 ? earned.multiply(BigDecimal.valueOf(100)).divide(fullScore, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO;

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("count", items.size());
        summary.put("choiceCount", choice); summary.put("fillCount", fill); summary.put("essayCount", essay);
        summary.put("earned", earned); summary.put("earnedSum", sumGot); summary.put("fullScore", fullScore); summary.put("rate", rate);
        summary.put("rightCount", right); summary.put("partCount", part); summary.put("wrongCount", wrong); summary.put("blankCount", blank);
        summary.put("starredCount", starred); summary.put("noteCount", noted); summary.put("totalStaySeconds", totalStay);
        summary.put("wrongTotal", wrong + part);

        Map<String, Object> viewOut = new LinkedHashMap<>();
        viewOut.put("id", vid);
        viewOut.put("viewKey", v.get("view_key"));
        viewOut.put("name", v.get("name"));
        viewOut.put("kind", v.get("kind"));
        viewOut.put("renderer", v.get("renderer"));
        viewOut.put("paperId", paperId);
        viewOut.put("subsystemId", v.get("subsystem_id"));
        viewOut.put("config", parseJson(v.get("config_json")));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("view", viewOut);
        res.put("paper", paperInfo);
        res.put("summary", summary);
        res.put("items", items);
        return ApiResult.ok(res);
    }

    // ==================== 统计大盘 ====================

    @GetMapping("/api/stats/dashboard")
    public ApiResult<Map<String, Object>> statsDashboard(@RequestParam(defaultValue = "all") String scope) {
        String uid = CurrentUser.uid();
        String cond = scopeFilter(scope, "q");
        Map<String, Object> out = new LinkedHashMap<>();

        Map<String, Object> kpi = jdbc.queryForMap(
                "SELECT COUNT(*) AS totalQ, SUM(CASE WHEN q.book_name IN ('ds','co','os','net') THEN 1 ELSE 0 END) AS q408, " +
                        "SUM(CASE WHEN q.book_name='数学' THEN 1 ELSE 0 END) AS qMath FROM studio_question q WHERE 1=1 " + cond);
        Map<String, Object> ansKpi = jdbc.queryForMap(
                "SELECT COUNT(*) AS gradedQ, SUM(r.is_ok) AS okQ, SUM(r.got_score) AS gotSum, SUM(r.max_score) AS maxSum " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=? " + cond, uid);
        Map<String, Object> poolKpi = jdbc.queryForMap(
                "SELECT SUM(CASE WHEN m.in_pool=1 THEN 1 ELSE 0 END) AS inPool, SUM(m.starred) AS starred " +
                        "FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id WHERE m.uid=? " + cond, uid);
        Long noteCount = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id WHERE m.uid=? AND m.personal_note IS NOT NULL AND m.personal_note<>'' " + cond, Long.class, uid);
        Long kbCount = jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_doc WHERE uid=? OR uid IS NULL", Long.class, uid);
        Map<String, Object> timeKpi = jdbc.queryForMap("SELECT COALESCE(SUM(seconds),0) AS sec, COUNT(DISTINCT question_id) AS timedQ FROM studio_study_time_log WHERE uid=?", uid);

        long sec = num(timeKpi.get("sec"));
        BigDecimal okQ = dec(ansKpi.get("okQ")), gradedQ = dec(ansKpi.get("gradedQ"));
        out.put("kpi", Map.ofEntries(
                Map.entry("totalQ", num(kpi.get("totalQ"))),
                Map.entry("q408", num(kpi.get("q408"))), Map.entry("qMath", num(kpi.get("qMath"))),
                Map.entry("gradedQ", num(gradedQ)),
                Map.entry("okRate", gradedQ.signum() > 0 ? okQ.multiply(BigDecimal.valueOf(100)).divide(gradedQ, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO),
                Map.entry("inPool", num(poolKpi.get("inPool"))),
                Map.entry("starred", num(poolKpi.get("starred"))),
                Map.entry("myNotes", noteCount == null ? 0 : noteCount),
                Map.entry("kbNotes", kbCount == null ? 0 : kbCount),
                Map.entry("studyHours", BigDecimal.valueOf(sec / 3600.0).setScale(1, RoundingMode.HALF_UP)),
                Map.entry("studySeconds", sec),
                Map.entry("timedQ", num(timeKpi.get("timedQ")))
        ));

        // 各卷得分（关联卷面自增 id 与年份，绝不拿年份当 id）
        String pqCond = "math".equals(scope) ? " AND (p.title LIKE '%数学%' OR p.extra_json LIKE '%math%')" : ("408".equals(scope) ? " AND p.title LIKE '%408%'" : "");
        List<Map<String, Object>> paperScores = jdbc.queryForList(
                "SELECT p.id, p.title, p.year, p.full_score AS fullScore, s.earned AS earned FROM studio_paper p " +
                        "JOIN studio_paper_score s ON s.paper_id=p.id AND s.uid=? WHERE p.full_score>0 " + pqCond + " ORDER BY p.year, p.id", uid);
        for (Map<String, Object> ps : paperScores) {
            BigDecimal f = dec(ps.get("fullScore")), e = dec(ps.get("earned"));
            ps.put("rate", f.signum() > 0 ? e.multiply(BigDecimal.valueOf(100)).divide(f, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        }
        out.put("paperScores", paperScores);

        // 四科/数学模块得分率
        List<Map<String, Object>> subjRates = jdbc.queryForList(
                "SELECT q.book_name AS book, COUNT(*) AS total, SUM(r.is_ok) AS ok, SUM(r.got_score) AS got, SUM(r.max_score) AS maxS " +
                        "FROM studio_question q LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? " +
                        "WHERE 1=1 " + cond + " GROUP BY q.book_name ORDER BY total DESC", uid);
        Map<String, String> bookNames = Map.of("ds", "数据结构", "co", "计算机组成原理", "os", "操作系统", "net", "计算机网络", "数学", "考研数学（二）");
        for (Map<String, Object> sr : subjRates) {
            sr.put("label", bookNames.getOrDefault(str(sr.get("book")), str(sr.get("book"))));
            BigDecimal g = dec(sr.get("got")), m = dec(sr.get("maxS"));
            sr.put("scoreRate", m.signum() > 0 ? g.multiply(BigDecimal.valueOf(100)).divide(m, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
            BigDecimal ok = dec(sr.get("ok")), t = dec(sr.get("total"));
            sr.put("okRate", t.signum() > 0 ? ok.multiply(BigDecimal.valueOf(100)).divide(t, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        }
        out.put("bookRates", subjRates);

        // 题型得分结构
        List<Map<String, Object>> typeRows = jdbc.queryForList(
                "SELECT q.q_type AS qType, COUNT(*) AS total, SUM(r.got_score) AS got, SUM(r.max_score) AS maxS, SUM(r.is_ok) AS ok " +
                        "FROM studio_question q LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? WHERE 1=1 " + cond + " GROUP BY q.q_type", uid);
        for (Map<String, Object> tr : typeRows) {
            BigDecimal g = dec(tr.get("got")), m = dec(tr.get("maxS"));
            tr.put("scoreRate", m.signum() > 0 ? g.multiply(BigDecimal.valueOf(100)).divide(m, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        }
        out.put("typeRates", typeRows);

        // 错题闭环漏斗
        Map<String, Object> funnel = jdbc.queryForMap(
                "SELECT SUM(CASE WHEN r.is_ok=0 THEN 1 ELSE 0 END) AS firstWrong, " +
                        "SUM(CASE WHEN m.in_pool=1 THEN 1 ELSE 0 END) AS inPool, " +
                        "SUM(CASE WHEN d.state IN ('OK','WRONG') THEN 1 ELSE 0 END) AS reviewed, " +
                        "SUM(CASE WHEN d.state='OK' THEN 1 ELSE 0 END) AS drillOk, " +
                        "SUM(CASE WHEN r.is_ok=0 AND d.state='OK' THEN 1 ELSE 0 END) AS closedLoop " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id " +
                        "LEFT JOIN studio_question_user_meta m ON m.question_id=q.id AND m.uid=r.uid " +
                        "LEFT JOIN studio_drill_state d ON d.question_id=q.id AND d.uid=r.uid WHERE r.uid=? " + cond, uid);
        out.put("funnel", funnel);

        // 近 30 天判卷节奏（含 0 日期补全）
        List<Map<String, Object>> rawDaily = jdbc.queryForList(
                "SELECT DATE(r.judged_at) AS d, COUNT(*) AS cnt, SUM(r.is_ok) AS ok FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id " +
                        "WHERE r.uid=? AND r.judged_at >= DATE_SUB(CURDATE(), INTERVAL 29 DAY) " + cond + " GROUP BY DATE(r.judged_at)", uid);
        Map<String, Map<String, Object>> dmap = new HashMap<>();
        for (Map<String, Object> r : rawDaily) dmap.put(str(r.get("d")).substring(0, 10), r);
        List<Map<String, Object>> rhythm = new ArrayList<>();
        for (int i = 29; i >= 0; i--) {
            String ds = LocalDate.now().minusDays(i).toString();
            Map<String, Object> row = dmap.get(ds);
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("date", ds.substring(5));
            o.put("count", row == null ? 0 : num(row.get("cnt")));
            o.put("ok", row == null ? 0 : num(row.get("ok")));
            rhythm.add(o);
        }
        out.put("dailyRhythm", rhythm);

        // 失分归因：扫描未判对题的 note_md「② 思路断点 / ④ 易错提醒」文本关键词归类
        List<String> badNotes = jdbc.queryForList(
                "SELECT r.note_md FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id " +
                        "WHERE r.uid=? AND r.is_ok=0 AND r.note_md IS NOT NULL " + cond, String.class, uid);
        String[][] cats = {
                {"概念/原理不清", "概念|原理|定义|定理|性质|不理解|混淆|辨析"},
                {"计算/推导失误", "计算|系数|漏乘|符号|化简|积分|求导|代数|推导|粗心"},
                {"审题/条件遗漏", "审题|漏看|忽略|条件|边界|限定|未注意|题干"},
                {"完全不会/空白", "空白|未作答|完全不会|无从下手|放弃|未动笔|整题未"},
                {"步骤/书写不规范", "格式|步骤|书写|规范|过程|跳步|单位|符号说明"},
                {"时间/熟练度不足", "超时|时间不够|太慢|不熟练|耗时"}
        };
        List<Map<String, Object>> lossReasons = new ArrayList<>();
        for (String[] c : cats) {
            int cnt = 0;
            Pattern p = Pattern.compile(c[1]);
            for (String n : badNotes) if (p.matcher(n).find()) cnt++;
            lossReasons.add(Map.of("name", c[0], "value", cnt));
        }
        lossReasons.sort((a, b) -> Integer.compare((Integer) b.get("value"), (Integer) a.get("value")));
        out.put("lossReasons", lossReasons);

        // 薄弱章节 Top 12
        List<Map<String, Object>> weakChapters = jdbc.queryForList(
                "SELECT COALESCE(NULLIF(q.chapter_name,''), NULLIF(q.book_name,''), '未标注章节') AS chapter, COUNT(*) AS wrongCnt " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=? AND r.is_ok=0 " + cond +
                        " GROUP BY chapter ORDER BY wrongCnt DESC LIMIT 12", uid);
        out.put("weakChapters", weakChapters);

        // 停留时长 Top 10
        List<Map<String, Object>> timeTop = jdbc.queryForList(
                "SELECT q.id, q.qid, LEFT(q.stem_md, 80) AS preview, SUM(t.seconds) AS seconds FROM studio_study_time_log t " +
                        "JOIN studio_question q ON q.id=t.question_id WHERE t.uid=? AND 1=1 " + cond + " GROUP BY q.id ORDER BY seconds DESC LIMIT 10", uid);
        out.put("timeTop", timeTop);

        // 最近判卷动态
        List<Map<String, Object>> recent = jdbc.queryForList(
                "SELECT r.question_id AS questionId, q.qid, q.book_name AS bookName, r.got_score AS score, r.max_score AS maxScore, r.is_ok AS isOk, r.judged_at AS judgedAt " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=? " + cond + " ORDER BY r.judged_at DESC LIMIT 15", uid);
        out.put("recentJudge", recent);

        return ApiResult.ok(out);
    }

    // ==================== 判分记录页 ====================

    @GetMapping("/api/study/judge-log")
    public ApiResult<Map<String, Object>> judgeLog(@RequestParam(defaultValue = "all") String scope,
                                                  @RequestParam(defaultValue = "all") String filter,
                                                  @RequestParam(required = false) String keyword,
                                                  @RequestParam(required = false) String qType,
                                                  @RequestParam(defaultValue = "1") int page,
                                                  @RequestParam(defaultValue = "30") int size) {
        String uid = CurrentUser.uid();
        StringBuilder where = new StringBuilder(" WHERE r.uid=? ").append(scopeFilter(scope, "q"));
        List<Object> args = new ArrayList<>(); args.add(uid);
        if ("wrong".equals(filter)) where.append(" AND r.is_ok=0 ");
        if ("part".equals(filter)) where.append(" AND r.got_score>0 AND r.is_ok=0 ");
        if ("right".equals(filter)) where.append(" AND r.is_ok=1 ");
        if (qType != null && List.of("choice", "fill", "essay").contains(qType)) {
            where.append(" AND q.q_type=? ");
            args.add(qType);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (q.qid LIKE ? OR q.stem_md LIKE ? OR q.chapter_name LIKE ?) ");
            String kw = "%" + keyword.trim() + "%";
            args.add(kw); args.add(kw); args.add(kw);
        }
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id" + where, Integer.class, args.toArray());
        int offset = Math.max(0, (page - 1)) * size;
        List<Object> qargs = new ArrayList<>(args); qargs.add(size); qargs.add(offset);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT q.id AS questionId, q.qid, q.q_type AS qType, q.book_name AS bookName, q.chapter_name AS chapterName, q.max_score AS qMax, " +
                        "LEFT(q.stem_md, 160) AS preview, r.got_score AS score, r.max_score AS maxScore, r.is_ok AS isOk, r.user_answer AS userAnswer, " +
                        "LEFT(r.note_md, 260) AS noteMd, r.judged_at AS judgedAt FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id" + where +
                        " ORDER BY r.judged_at DESC, q.id DESC LIMIT ? OFFSET ?", qargs.toArray());
        return ApiResult.ok(Map.of("total", total == null ? 0 : total, "rows", rows, "page", page, "size", size));
    }

    // ==================== 考点双向索引 ====================

    @GetMapping("/api/study/kp-index")
    public ApiResult<Map<String, Object>> kpIndex(@RequestParam(defaultValue = "ds") String book) {
        String where;
        String[] params;
        String uid = CurrentUser.uid();
        switch (book) {
            case "math-gs" -> {
                // 数二非线代即高数：漏标/空 section 兜底进高数，保证不漏题、零人工维护
                where = "q.book_name='数学' AND (q.section IS NULL OR q.section='' OR q.section NOT IN ('线代','线性代数'))";
                params = new String[]{uid};
            }
            case "math-xd" -> {
                where = "q.book_name='数学' AND q.section IN ('线代','线性代数')";
                params = new String[]{uid};
            }
            case "math" -> {
                where = "q.book_name='数学'";
                params = new String[]{uid};
            }
            default -> {
                where = "q.book_name=?";
                params = new String[]{uid, book};
            }
        }
        // 通过数值外键 studio_bank_item -> studio_bank.paper_id -> studio_paper.id 关联试卷；
        // 绝不从 qid 字符串正则提取年份或把年份字符串当主键/外键，年份仅作为试卷普通展示属性。
        String sql = "SELECT q.id, q.qid, COALESCE(q.chapter_name,'') AS tagName, LEFT(COALESCE(q.stem_md,''), 600) AS stemMd, q.max_score AS maxScore, r.got_score AS score, r.is_ok AS isOk, " +
                "p.id AS paperId, p.year AS paperYear, p.title AS paperTitle " +
                "FROM studio_question q " +
                "LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? " +
                "LEFT JOIN (SELECT i.question_id, MIN(b.paper_id) AS paper_id FROM studio_bank_item i JOIN studio_bank b ON b.id=i.bank_id AND b.paper_id IS NOT NULL GROUP BY i.question_id) qb ON qb.question_id=q.id " +
                "LEFT JOIN studio_paper p ON p.id=qb.paper_id WHERE " + where + " ORDER BY q.id";
        List<Map<String, Object>> qs = params.length == 1 ? jdbc.queryForList(sql, params) : jdbc.queryForList(sql, params[0], params[1]);

        // 列身份只用真实试卷主键 paperId（key = paper-<id>）；年份只是普通显示属性，同年多卷标签自动附加 paperId 区分
        Map<Long, Map<String, Object>> paperCols = new HashMap<>();
        for (Map<String, Object> q : qs) {
            if (q.get("paperId") == null) continue;
            Long pid = ((Number) q.get("paperId")).longValue();
            paperCols.computeIfAbsent(pid, id -> {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("key", "paper-" + id);
                c.put("paperId", id);
                c.put("year", q.get("paperYear"));
                c.put("paperTitle", str(q.get("paperTitle")));
                return c;
            });
        }
        List<Map<String, Object>> colList = new ArrayList<>(paperCols.values());
        colList.sort((a, b) -> {
            Integer ya = (Integer) a.get("year"), yb = (Integer) b.get("year");
            if (ya == null && yb == null) return Long.compare((Long) a.get("paperId"), (Long) b.get("paperId"));
            if (ya == null) return 1;
            if (yb == null) return -1;
            if (!ya.equals(yb)) return Integer.compare(ya, yb);
            return Long.compare((Long) a.get("paperId"), (Long) b.get("paperId"));
        });
        Map<String, Integer> labelCount = new HashMap<>();
        for (Map<String, Object> c : colList) {
            String base = c.get("year") != null ? String.valueOf(c.get("year")) : str(c.get("paperTitle"));
            labelCount.merge(base, 1, Integer::sum);
        }
        Set<String> seenLabel = new HashSet<>();
        for (Map<String, Object> c : colList) {
            String base = c.get("year") != null ? String.valueOf(c.get("year")) : str(c.get("paperTitle"));
            if (labelCount.get(base) > 1) {
                c.put("label", seenLabel.contains(base) ? base + "·" + c.get("paperId") : base);
                seenLabel.add(base);
            } else {
                c.put("label", base);
            }
        }
        Set<String> validColKeys = new HashSet<>();
        for (Map<String, Object> c : colList) validColKeys.add(str(c.get("key")));

        // 两级聚合：大纲主章（KpChapterClassifier 关键词规则实时归类，零人工维护）→ 细考点标签（chapter_name 原文）
        class Bucket {
            String name;
            int total = 0;
            final Map<String, List<Map<String, Object>>> cells = new LinkedHashMap<>();
            Bucket(String n) { this.name = n; }
        }
        Map<String, Bucket> groupMap = new LinkedHashMap<>();
        Map<String, Map<String, Bucket>> childMap = new HashMap<>();
        boolean hasUnassigned = false;
        for (Map<String, Object> q : qs) {
            String tagName = str(q.get("tagName")).trim();
            if (tagName.isEmpty()) tagName = "未标细考点";
            String stemMd = str(q.get("stemMd"));
            String groupName = KpChapterClassifier.classify(book, tagName, stemMd);
            String colKey;
            if (q.get("paperId") != null) {
                colKey = "paper-" + ((Number) q.get("paperId")).longValue();
            } else {
                colKey = "unassigned";
                hasUnassigned = true;
            }
            if (!validColKeys.contains(colKey) && !"unassigned".equals(colKey)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", q.get("id"));
            item.put("qid", q.get("qid"));
            item.put("chapterName", tagName);
            item.put("isOk", q.get("isOk") == null ? -1 : num(q.get("isOk")));
            item.put("score", q.get("score") == null ? BigDecimal.ZERO : q.get("score"));
            item.put("maxScore", q.get("maxScore") == null ? BigDecimal.ZERO : q.get("maxScore"));

            Bucket gb = groupMap.computeIfAbsent(groupName, Bucket::new);
            gb.name = groupName;
            gb.cells.computeIfAbsent(colKey, k -> new ArrayList<>()).add(item);
            gb.total++;
            Map<String, Bucket> cmap = childMap.computeIfAbsent(groupName, k -> new LinkedHashMap<>());
            Bucket cb = cmap.computeIfAbsent(tagName, Bucket::new);
            cb.name = tagName;
            cb.cells.computeIfAbsent(colKey, k -> new ArrayList<>()).add(item);
            cb.total++;
        }
        List<Bucket> gSorted = new ArrayList<>(groupMap.values());
        gSorted.sort((a, b) -> {
            int cmp = Integer.compare(KpChapterClassifier.orderOf(book, a.name), KpChapterClassifier.orderOf(book, b.name));
            return cmp != 0 ? cmp : Integer.compare(b.total, a.total);
        });
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Bucket gb : gSorted) {
            Map<String, Object> gm = new LinkedHashMap<>();
            gm.put("key", "g-" + gb.name);
            gm.put("name", gb.name);
            gm.put("order", KpChapterClassifier.orderOf(book, gb.name));
            gm.put("total", gb.total);
            gm.put("cells", gb.cells);
            List<Bucket> children = new ArrayList<>(childMap.getOrDefault(gb.name, Map.of()).values());
            children.sort((a, b) -> a.total != b.total ? Integer.compare(b.total, a.total) : a.name.compareTo(b.name));
            List<Map<String, Object>> chList = new ArrayList<>();
            for (Bucket cb : children) {
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("key", "c-" + gb.name + "-" + cb.name);
                cm.put("name", cb.name);
                cm.put("total", cb.total);
                cm.put("cells", cb.cells);
                chList.add(cm);
            }
            gm.put("children", chList);
            groups.add(gm);
        }
        List<Map<String, Object>> cols = new ArrayList<>(colList);
        if (hasUnassigned) {
            Map<String, Object> un = new LinkedHashMap<>();
            un.put("key", "unassigned"); un.put("paperId", null); un.put("year", null);
            un.put("paperTitle", "未关联试卷"); un.put("label", "未关联");
            cols.add(un);
        }
        List<String> legacyYears = cols.stream().map(c -> str(c.get("label"))).collect(Collectors.toList());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("book", book); out.put("cols", cols); out.put("years", legacyYears); out.put("groups", groups);
        return ApiResult.ok(out);
    }

    // ==================== 学习中心（收藏 / 笔记 / 试卷进度） ====================

    @GetMapping("/api/study/center")
    public ApiResult<Map<String, Object>> studyCenter(@RequestParam(defaultValue = "all") String scope) {
        String uid = CurrentUser.uid();
        String cond = scopeFilter(scope, "q");
        List<Map<String, Object>> favs = jdbc.queryForList(
                "SELECT q.id, q.qid, q.book_name AS bookName, q.chapter_name AS chapterName, LEFT(q.stem_md, 140) AS preview, r.got_score AS score, r.max_score AS maxScore, r.is_ok AS isOk " +
                        "FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? WHERE m.uid=? AND m.starred=1 " + cond + " ORDER BY m.updated_at DESC LIMIT 100", uid, uid);
        List<Map<String, Object>> notes = jdbc.queryForList(
                "SELECT q.id, q.qid, q.book_name AS bookName, q.chapter_name AS chapterName, m.personal_note AS personalNote, m.updated_at AS updatedAt, LEFT(q.stem_md, 100) AS preview " +
                        "FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id WHERE m.uid=? AND m.personal_note IS NOT NULL AND m.personal_note<>'' " + cond + " ORDER BY m.updated_at DESC LIMIT 100", uid);
        return ApiResult.ok(Map.of("favorites", favs, "notes", notes));
    }

    private String scopeFilter(String scope, String alias) {
        if ("408".equals(scope)) return " AND " + alias + ".book_name IN ('ds','co','os','net')";
        if ("math".equals(scope)) return " AND " + alias + ".book_name='数学'";
        return "";
    }

    private Object parseJson(Object v) {
        if (v == null) return null;
        try { return objectMapper.readValue(String.valueOf(v), new TypeReference<Object>() {}); }
        catch (Exception e) { return null; }
    }

    private static long num(Object o) {
        if (o == null) return 0;
        if (o instanceof Number n) return n.longValue();
        if (o instanceof Boolean b) return b ? 1 : 0;
        try { return Long.parseLong(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    private static BigDecimal dec(Object o) {
        if (o == null) return BigDecimal.ZERO;
        try { return new BigDecimal(String.valueOf(o)); } catch (Exception e) { return BigDecimal.ZERO; }
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
}
