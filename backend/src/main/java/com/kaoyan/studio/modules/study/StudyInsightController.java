package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.bank.SubjectCodes;
import com.kaoyan.studio.modules.paper.ViewService;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Untainted;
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
    private final OwnershipGuard guard;

    public StudyInsightController(JdbcTemplate jdbc, QuestionService questionService,
                                  ViewService viewService, ObjectMapper objectMapper, OwnershipGuard guard) {
        this.jdbc = jdbc;
        this.questionService = questionService;
        this.viewService = viewService;
        this.objectMapper = objectMapper;
        this.guard = guard;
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

        List<Map<String, Object>> items = qids.isEmpty() ? new ArrayList<>() : questionService.listByIdsInOrder(qids, true);

        // 批量补齐完整首刷判卷记录（讲评 noteMd、解析 review、手写/文本作答）与停留时长
        Map<Long, Map<String, Object>> ansMap = new HashMap<>();
        Map<Long, Long> stayMap = new HashMap<>();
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
        }

        BigDecimal sumGot = BigDecimal.ZERO, sumMax = BigDecimal.ZERO;
        int right = 0, part = 0, wrong = 0, blank = 0, starred = 0, noted = 0, choice = 0, fill = 0, essay = 0;
        long totalStay = 0;
        for (Map<String, Object> q : items) {
            Long id = num(q.get("id"));
            q.put("staySeconds", stayMap.getOrDefault(id, 0L));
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
                if (Boolean.TRUE.equals(mm.get("hasNote"))) noted++;
            }
            totalStay += stayMap.getOrDefault(id, 0L);
        }

        BigDecimal earned = sumGot, fullScore = sumMax;
        List<Map<String, Object>> fsRows = jdbc.queryForList(
                "SELECT total_score, max_score FROM studio_study_session WHERE uid=? AND view_id=? AND kind='FIRST' AND status='GRADED' ORDER BY (sealed=1) DESC, id DESC LIMIT 1",
                uid, vid);
        if (!fsRows.isEmpty()) {
            if (fsRows.get(0).get("total_score") != null) earned = dec(fsRows.get(0).get("total_score"));
            if (fsRows.get(0).get("max_score") != null && dec(fsRows.get(0).get("max_score")).signum() > 0) fullScore = dec(fsRows.get(0).get("max_score"));
        }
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
        viewOut.put("subsystemId", v.get("subsystem_id"));
        viewOut.put("config", parseJson(v.get("config_json")));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("view", viewOut);
        res.put("summary", summary);
        res.put("items", items);
        return ApiResult.ok(res);
    }

    // ==================== 统计大盘 ====================

    @GetMapping("/api/stats/dashboard")
    public ApiResult<Map<String, Object>> statsDashboard(@RequestParam(defaultValue = "all") String scope) {
        String uid = CurrentUser.uid();
        OwnershipGuard.SqlCondition visC = guard.readableQuestionsCondition("q");
        String cond = scopeFilter(scope, "q") + " AND " + visC.sql();
        Map<String, Object> out = new LinkedHashMap<>();

        Map<String, Object> kpi = jdbc.queryForMap(
                "SELECT COUNT(*) AS totalQ, SUM(CASE WHEN q.subject_code='" + SubjectCodes.CS408 + "' THEN 1 ELSE 0 END) AS q408, " +
                        "SUM(CASE WHEN q.subject_code='" + SubjectCodes.MATH + "' THEN 1 ELSE 0 END) AS qMath, " +
                        "SUM(CASE WHEN q.subject_code IS NULL OR q.subject_code NOT IN ('" + SubjectCodes.CS408 + "','" + SubjectCodes.MATH + "') THEN 1 ELSE 0 END) AS qOther " +
                        "FROM studio_question q WHERE 1=1 " + cond, argsBefore(visC.args()));
        Map<String, Object> ansKpi = jdbc.queryForMap(
                "SELECT COUNT(*) AS gradedQ, SUM(r.is_ok) AS okQ, SUM(r.got_score) AS gotSum, SUM(r.max_score) AS maxSum " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=? " + cond, argsBefore(visC.args(), uid));
        Long poolInCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_wrong_pool_item pi JOIN studio_question q ON q.id=pi.question_id WHERE pi.uid=? AND pi.status='IN' " + cond, Long.class, argsBefore(visC.args(), uid));
        Map<String, Object> starKpi = jdbc.queryForMap(
                "SELECT COUNT(*) AS starred FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id WHERE m.uid=? AND m.starred=1 " + cond, argsBefore(visC.args(), uid));
        Map<String, Object> poolKpi = new LinkedHashMap<>();
        poolKpi.put("inPool", poolInCnt);
        poolKpi.put("starred", starKpi.get("starred"));
        Long noteCount = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT nq.question_id) FROM studio_note n JOIN studio_note_question nq ON nq.note_id=n.id JOIN studio_question q ON q.id=nq.question_id WHERE n.uid=? " + cond,
                Long.class, argsBefore(visC.args(), uid));
        Map<String, Object> timeKpi = jdbc.queryForMap("SELECT COALESCE(SUM(t.seconds),0) AS sec, COUNT(DISTINCT t.question_id) AS timedQ FROM studio_study_time_log t JOIN studio_question q ON q.id=t.question_id WHERE t.uid=? " + cond, argsBefore(visC.args(), uid));

        long sec = num(timeKpi.get("sec"));
        BigDecimal okQ = dec(ansKpi.get("okQ")), gradedQ = dec(ansKpi.get("gradedQ"));
        out.put("kpi", Map.ofEntries(
                Map.entry("totalQ", num(kpi.get("totalQ"))),
                Map.entry("q408", num(kpi.get("q408"))), Map.entry("qMath", num(kpi.get("qMath"))), Map.entry("qOther", Math.max(0, num(kpi.get("qOther")))),
                Map.entry("gradedQ", num(gradedQ)),
                Map.entry("okRate", gradedQ.signum() > 0 ? okQ.multiply(BigDecimal.valueOf(100)).divide(gradedQ, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO),
                Map.entry("inPool", num(poolKpi.get("inPool"))),
                Map.entry("starred", num(poolKpi.get("starred"))),
                Map.entry("myNotes", noteCount == null ? 0 : noteCount),
                Map.entry("studyHours", BigDecimal.valueOf(sec / 3600.0).setScale(1, RoundingMode.HALF_UP)),
                Map.entry("studySeconds", sec),
                Map.entry("timedQ", num(timeKpi.get("timedQ")))
        ));

        // 各视图首刷得分（由作答批次实时汇总，paperScores 兼容旧工作台配置字段名）
        List<Map<String, Object>> scoreList = new ArrayList<>();
        Set<Long> seenViewIds = new HashSet<>();
        String sessionSubjectCond = "";
        String normScope = SubjectCodes.normalizeScopeFilter(scope);
        if (normScope != null && SubjectCodes.isValidCode(normScope)) {
            sessionSubjectCond = " AND EXISTS (SELECT 1 FROM studio_study_session_item si JOIN studio_question sq ON sq.id=si.question_id WHERE si.session_id=s.id AND sq.subject_code='" + normScope + "')";
        }
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT s.id, s.view_id, s.title, s.total_score AS earned, s.max_score AS fullScore, " +
                        "CASE WHEN COALESCE(s.max_score,0)>0 THEN ROUND(s.total_score*100/s.max_score,1) ELSE 0 END AS rate " +
                        "FROM studio_study_session s WHERE s.uid=? AND s.kind='FIRST' AND s.status='GRADED' AND s.view_id IS NOT NULL " + sessionSubjectCond +
                        "ORDER BY (s.sealed=1) DESC, s.id DESC", uid)) {
            Long vid = ((Number) r.get("view_id")).longValue();
            if (!seenViewIds.add(vid)) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", r.get("id"));
            row.put("viewId", vid);
            row.put("title", r.get("title"));
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(19|20)\\d{2}").matcher(str(r.get("title")));
            row.put("year", m.find() ? Integer.valueOf(m.group()) : null);
            row.put("fullScore", r.get("fullScore"));
            row.put("earned", r.get("earned"));
            row.put("rate", r.get("rate"));
            scoreList.add(row);
        }
        out.put("viewScores", scoreList);
        out.put("paperScores", scoreList);

        // 四科/数学模块得分率
        List<Map<String, Object>> subjRates = jdbc.queryForList(
                "SELECT CASE WHEN q.subject_code='" + SubjectCodes.MATH + "' THEN '数学（二）' WHEN q.subject_code='" + SubjectCodes.DB + "' THEN '数据库' WHEN q.subject_code='" + SubjectCodes.ENGLISH + "' THEN '英语（二）' WHEN q.book_name IS NULL OR q.book_name='' THEN '未分类' ELSE q.book_name END AS book, COUNT(*) AS total, SUM(r.is_ok) AS ok, SUM(r.got_score) AS got, SUM(r.max_score) AS maxS " +
                        "FROM studio_question q LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? " +
                        "WHERE 1=1 " + cond + " GROUP BY book ORDER BY total DESC", uid);
        Map<String, String> bookNames = Map.of("ds", "数据结构", "co", "计算机组成原理", "os", "操作系统", "net", "计算机网络", "数学（二）", "考研数学（二）", "数据库", "数据库系统概论", "英语（二）", "考研英语（二）", "未分类", "未分类题目");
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
                        "SUM(CASE WHEN EXISTS (SELECT 1 FROM studio_wrong_pool_item pi WHERE pi.uid=r.uid AND pi.question_id=q.id AND pi.status='IN') THEN 1 ELSE 0 END) AS inPool, " +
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
        String uid = CurrentUser.uid();
        String bookCond;
        String bookParam = null;
        switch (book) {
            case "math-gs" -> {
                // 数二非线代即高数：漏标/空 section 兜底进高数，保证不漏题、零人工维护
                bookCond = "q.subject_code='" + SubjectCodes.MATH + "' AND (q.section IS NULL OR q.section='' OR q.section NOT IN ('线代','线性代数'))";
            }
            case "math-xd" -> bookCond = "q.subject_code='" + SubjectCodes.MATH + "' AND q.section IN ('线代','线性代数')";
            case "math" -> bookCond = "q.subject_code='" + SubjectCodes.MATH + "'";
            default -> {
                bookCond = "q.book_name=?";
                bookParam = book;
            }
        }
        // 与 OwnershipGuard 统一的题目可读口径：普通用户仅本人题+可见题库挂载题+本人在池错题，不裸认题目 SYSTEM 标签
        OwnershipGuard.SqlCondition visCond = guard.readableQuestionsCondition("q");
        String visWhere = visCond.sql();
        // 横轴按题目来源说明（source_note）分组，key 为内容哈希串，年份仅作显示文本的一部分。
        String sql = "SELECT q.id, q.qid, COALESCE(q.chapter_name,'') AS tagName, LEFT(COALESCE(q.stem_md,''), 600) AS stemMd, q.max_score AS maxScore, r.got_score AS score, r.is_ok AS isOk, " +
                "NULLIF(TRIM(COALESCE(q.source_note,'')), '') AS sourceNote " +
                "FROM studio_question q " +
                "LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? WHERE " + visWhere + " AND (" + bookCond + ") ORDER BY q.id";
        List<Object> sqlArgs = new ArrayList<>();
        sqlArgs.add(uid);
        sqlArgs.addAll(visCond.args());
        if (bookParam != null) sqlArgs.add(bookParam);
        List<Map<String, Object>> qs = jdbc.queryForList(sql, sqlArgs.toArray());

        // 列身份按来源说明分组：key 为稳定哈希串（非年份标识），年份仅作显示标签的一部分
        Map<String, Map<String, Object>> paperCols = new LinkedHashMap<>();
        for (Map<String, Object> q : qs) {
            String src = q.get("sourceNote") != null ? String.valueOf(q.get("sourceNote")).trim() : "";
            if (src.isEmpty()) continue;
            String key = "src-" + java.util.UUID.nameUUIDFromBytes(src.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().substring(0, 10);
            paperCols.computeIfAbsent(key, id -> {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("key", id);
                c.put("paperId", null);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(19|20)\\d{2}").matcher(src);
                c.put("year", m.find() ? Integer.valueOf(m.group()) : null);
                c.put("paperTitle", src);
                return c;
            });
        }
        List<Map<String, Object>> colList = new ArrayList<>(paperCols.values());
        colList.sort((a, b) -> {
            Integer ya = (Integer) a.get("year"), yb = (Integer) b.get("year");
            if (ya == null && yb == null) return str(a.get("paperTitle")).compareTo(str(b.get("paperTitle")));
            if (ya == null) return 1;
            if (yb == null) return -1;
            if (!ya.equals(yb)) return Integer.compare(ya, yb);
            return str(a.get("paperTitle")).compareTo(str(b.get("paperTitle")));
        });
        Map<String, Integer> labelCount = new HashMap<>();
        for (Map<String, Object> c : colList) {
            String base = c.get("year") != null ? String.valueOf(c.get("year")) : str(c.get("paperTitle"));
            labelCount.merge(base, 1, Integer::sum);
        }
        Set<String> seenLabel = new HashSet<>();
        int dupSeq = 1;
        for (Map<String, Object> c : colList) {
            String base = c.get("year") != null ? String.valueOf(c.get("year")) : str(c.get("paperTitle"));
            if (labelCount.get(base) > 1) {
                c.put("label", seenLabel.contains(base) ? base + "·" + (dupSeq) : base);
                dupSeq++;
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
            String src = q.get("sourceNote") != null ? String.valueOf(q.get("sourceNote")).trim() : "";
            String colKey;
            if (!src.isEmpty()) {
                colKey = "src-" + java.util.UUID.nameUUIDFromBytes(src.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().substring(0, 10);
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
            item.put("score", q.get("score"));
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
            un.put("paperTitle", "未标注来源"); un.put("label", "未标注");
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
        OwnershipGuard.SqlCondition visCond = guard.readableQuestionsCondition("q");
        String visSql = " AND " + visCond.sql();
        List<Map<String, Object>> favs = jdbc.queryForList(
                "SELECT q.id, q.qid, q.book_name AS bookName, q.chapter_name AS chapterName, LEFT(q.stem_md, 140) AS preview, r.got_score AS score, r.max_score AS maxScore, r.is_ok AS isOk " +
                        "FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? WHERE m.uid=? AND m.starred=1 " + cond + visSql + " ORDER BY COALESCE(m.starred_at, m.updated_at) DESC LIMIT 100", argsBefore(visCond.args(), uid, uid));
        // 笔记统一来自 studio_note ↔ studio_note_question（必关联题目）；按当前视图 scope 过滤关联题目
        List<Map<String, Object>> notes = jdbc.queryForList(
                "SELECT n.id, n.title, LEFT(n.content_md, 300) AS preview, n.updated_at AS updatedAt FROM studio_note n WHERE n.uid=? " +
                        "AND EXISTS (SELECT 1 FROM studio_note_question nq JOIN studio_question q ON q.id=nq.question_id WHERE nq.note_id=n.id " + cond + visSql + ") " +
                        "ORDER BY n.updated_at DESC LIMIT 100", argsBefore(visCond.args(), uid));
        for (Map<String, Object> n : notes) {
            n.put("linkedQuestions", jdbc.queryForList(
                    "SELECT q.id, q.qid, q.book_name AS bookName, q.chapter_name AS chapterName, LEFT(q.stem_md, 100) AS preview " +
                            "FROM studio_note_question nq JOIN studio_question q ON q.id=nq.question_id WHERE nq.note_id=? " + cond + visSql + " ORDER BY nq.sort_order, nq.id",
                    argsBefore(visCond.args(), n.get("id"))));
        }
        return ApiResult.ok(Map.of("favorites", favs, "notes", notes));
    }

    // ==================== 学习中心（本空间学习行动驾驶舱） ====================

    @GetMapping("/api/study/hub")
    public ApiResult<Map<String, Object>> studyHub(@RequestParam(defaultValue = "all") String scope,
                                                  @RequestParam(required = false) Long spaceId) {
        String uid = CurrentUser.uid();
        String cond = scopeFilter(scope, "q");
        OwnershipGuard.SqlCondition visC = guard.readableQuestionsCondition("q");
        String vis = " AND " + visC.sql();
        Map<String, Object> out = new LinkedHashMap<>();

        // 1. 核心指标
        Long totalQ = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question q WHERE 1=1 " + cond + vis, Long.class, argsBefore(visC.args()));
        Map<String, Object> ans = jdbc.queryForMap(
                "SELECT COUNT(*) AS judgedCnt, COUNT(DISTINCT r.question_id) AS gradedQ, COALESCE(SUM(r.is_ok),0) AS okQ " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=?" + cond + vis, argsBefore(visC.args(), uid));
        Map<String, Object> tm = jdbc.queryForMap(
                "SELECT COALESCE(SUM(t.seconds),0) AS sec, COUNT(DISTINCT t.question_id) AS timedQ " +
                        "FROM studio_study_time_log t JOIN studio_question q ON q.id=t.question_id WHERE t.uid=?" + cond + vis, argsBefore(visC.args(), uid));
        Long inPool = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_wrong_pool_item p JOIN studio_question q ON q.id=p.question_id WHERE p.uid=? AND p.status='IN'" + cond + vis, Long.class, argsBefore(visC.args(), uid));

        long tQ = totalQ == null ? 0 : totalQ;
        long gQ = num(ans.get("gradedQ")), judgedCnt = num(ans.get("judgedCnt")), okQ = num(ans.get("okQ"));
        long sec = num(tm.get("sec"));
        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("totalQ", tQ);
        kpi.put("gradedQ", gQ);
        kpi.put("coverageRate", tQ > 0 ? BigDecimal.valueOf(gQ * 100.0).divide(BigDecimal.valueOf(tQ), 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        kpi.put("judgedCnt", judgedCnt);
        kpi.put("okRate", judgedCnt > 0 ? BigDecimal.valueOf(okQ * 100.0).divide(BigDecimal.valueOf(judgedCnt), 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        kpi.put("studyHours", BigDecimal.valueOf(sec / 3600.0).setScale(1, RoundingMode.HALF_UP));
        kpi.put("timedQ", num(tm.get("timedQ")));
        kpi.put("inPool", inPool == null ? 0 : inPool);
        out.put("kpi", kpi);

        // 2. 今日进度 vs 个人档案每日目标
        Map<String, Object> todayAns = jdbc.queryForMap(
                "SELECT COUNT(*) AS cnt, COALESCE(SUM(r.is_ok),0) AS ok FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id " +
                        "WHERE r.uid=? AND DATE(r.judged_at)=CURDATE()" + cond + vis, argsBefore(visC.args(), uid));
        Long todaySec = jdbc.queryForObject(
                "SELECT COALESCE(SUM(t.seconds),0) FROM studio_study_time_log t JOIN studio_question q ON q.id=t.question_id " +
                        "WHERE t.uid=? AND DATE(t.created_at)=CURDATE()" + cond + vis, Long.class, argsBefore(visC.args(), uid));
        Map<String, Object> today = new LinkedHashMap<>();
        today.put("seconds", todaySec == null ? 0 : todaySec);
        today.put("hours", BigDecimal.valueOf((todaySec == null ? 0 : todaySec) / 3600.0).setScale(1, RoundingMode.HALF_UP));
        today.put("judgedCnt", num(todayAns.get("cnt")));
        today.put("okRate", num(todayAns.get("cnt")) > 0 ? BigDecimal.valueOf(num(todayAns.get("ok")) * 100.0).divide(BigDecimal.valueOf(num(todayAns.get("cnt"))), 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        List<Map<String, Object>> goals = jdbc.queryForList("SELECT daily_goal_hours, daily_goal_qs FROM studio_profile WHERE user_id=?", uid);
        if (!goals.isEmpty()) {
            Object gh = goals.get(0).get("daily_goal_hours");
            Object gq = goals.get(0).get("daily_goal_qs");
            today.put("goalHours", gh == null ? null : new BigDecimal(String.valueOf(gh)));
            today.put("goalQs", gq == null ? null : num(gq));
        } else {
            today.put("goalHours", null);
            today.put("goalQs", null);
        }
        out.put("today", today);

        // 3. 错题池内复现四态（未复现/对/错/跳过，严格四态，未知兜底归未复现）
        Map<String, Long> dmap = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT COALESCE(d.state, 'UNSEEN') AS st, COUNT(*) AS cnt " +
                        "FROM studio_wrong_pool_item p JOIN studio_question q ON q.id=p.question_id " +
                        "LEFT JOIN studio_drill_state d ON d.question_id=p.question_id AND d.uid=p.uid " +
                        "WHERE p.uid=? AND p.status='IN'" + cond + vis + " GROUP BY COALESCE(d.state, 'UNSEEN')", argsBefore(visC.args(), uid))) {
            dmap.put(str(r.get("st")), num(r.get("cnt")));
        }
        long dUnseen = dmap.getOrDefault("UNSEEN", 0L);
        long dOk = dmap.getOrDefault("OK", 0L);
        long dWrong = dmap.getOrDefault("WRONG", 0L);
        long dSkip = dmap.getOrDefault("SKIP", 0L);
        long knownSum = dUnseen + dOk + dWrong + dSkip;
        long totalPool = inPool == null ? 0 : inPool;
        if (totalPool > knownSum) dUnseen += (totalPool - knownSum);
        Map<String, Object> drill = new LinkedHashMap<>();
        drill.put("unseen", dUnseen);
        drill.put("ok", dOk);
        drill.put("wrong", dWrong);
        drill.put("skip", dSkip);
        drill.put("pending", dUnseen + dWrong + dSkip);
        out.put("drill", drill);

        // 4. 本空间研习卷/视图进度与首刷成绩（按空间 subsystem_id 精确归属，批量查询无 N+1）
        List<Map<String, Object>> views = new ArrayList<>();
        long viewTotal = 0;
        if (spaceId != null) {
            Long exists = jdbc.queryForObject("SELECT COUNT(*) FROM studio_subsystem WHERE id=?", Long.class, spaceId);
            if (exists == null || exists == 0) spaceId = null;
        }
        {
            {
                String viewWhere = " WHERE uid=? AND enabled=1 " + (spaceId != null ? "AND subsystem_id=? " : "");
                List<Object> vArgs = new ArrayList<>(); vArgs.add(uid); if (spaceId != null) vArgs.add(spaceId);
                List<Map<String, Object>> vdefs = jdbc.queryForList(
                        "SELECT id, name, view_key FROM studio_view_def" + viewWhere + "ORDER BY sort_order, id DESC",
                        vArgs.toArray());
                viewTotal = vdefs.size();
                if (!vdefs.isEmpty()) {
                    List<Long> vids = vdefs.stream().map(v -> ((Number) v.get("id")).longValue()).toList();
                    String vin = "(" + String.join(",", Collections.nCopies(vids.size(), "?")) + ")";
                    Map<Long, Long> totalMap = new HashMap<>();
                    Object[] idArgs = vids.toArray();
                    for (Map<String, Object> r : jdbc.queryForList(
                            "SELECT view_id, COUNT(*) AS cnt FROM studio_view_item WHERE view_id IN " + vin + " GROUP BY view_id", idArgs)) {
                        totalMap.put(num(r.get("view_id")), num(r.get("cnt")));
                    }
                    List<Object> gArgs = new ArrayList<>(); gArgs.add(uid); Collections.addAll(gArgs, idArgs);
                    Map<Long, Long> gradedMap = new HashMap<>();
                    for (Map<String, Object> r : jdbc.queryForList(
                            "SELECT vi.view_id, COUNT(DISTINCT r.question_id) AS cnt FROM studio_view_item vi " +
                                    "JOIN studio_answer_record r ON r.question_id=vi.question_id AND r.uid=? " +
                                    "WHERE vi.view_id IN " + vin + " GROUP BY vi.view_id", gArgs.toArray())) {
                        gradedMap.put(num(r.get("view_id")), num(r.get("cnt")));
                    }
                    List<Object> sArgs = new ArrayList<>(); sArgs.add(uid); Collections.addAll(sArgs, idArgs);
                    Map<Long, Map<String, Object>> firstScoreMap = new HashMap<>();
                    for (Map<String, Object> r : jdbc.queryForList(
                            "SELECT view_id, total_score, max_score FROM studio_study_session " +
                                    "WHERE uid=? AND kind='FIRST' AND status='GRADED' AND view_id IN " + vin +
                                    " ORDER BY (sealed=1) DESC, id DESC", sArgs.toArray())) {
                        firstScoreMap.putIfAbsent(num(r.get("view_id")), r);
                    }
                    for (Map<String, Object> v : vdefs) {
                        Long vid = ((Number) v.get("id")).longValue();
                        long tc = totalMap.getOrDefault(vid, 0L);
                        long gc = gradedMap.getOrDefault(vid, 0L);
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", vid);
                        row.put("name", v.get("name"));
                        row.put("viewKey", v.get("view_key"));
                        row.put("totalCount", tc);
                        row.put("gradedCount", gc);
                        row.put("progressRate", tc > 0 ? BigDecimal.valueOf(gc * 100.0).divide(BigDecimal.valueOf(tc), 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
                        Map<String, Object> fs = firstScoreMap.get(vid);
                        if (fs != null) {
                            BigDecimal earned = dec(fs.get("total_score")), full = dec(fs.get("max_score"));
                            row.put("hasScore", true);
                            row.put("earned", earned);
                            row.put("fullScore", full);
                            row.put("scoreRate", full.signum() > 0 ? earned.multiply(BigDecimal.valueOf(100)).divide(full, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
                        } else {
                            row.put("hasScore", false);
                        }
                        views.add(row);
                    }
                }
            }
        }
        Map<String, Object> viewBlock = new LinkedHashMap<>();
        viewBlock.put("totalViews", viewTotal);
        viewBlock.put("items", views.size() > 10 ? views.subList(0, 10) : views);
        out.put("views", viewBlock);

        // 5. 薄弱章节 Top 8（按错题次数聚合）
        List<Map<String, Object>> weak = jdbc.queryForList(
                "SELECT COALESCE(NULLIF(q.chapter_name,''), NULLIF(q.book_name,''), '未标注章节') AS chapter, " +
                        "COUNT(*) AS gradedCnt, SUM(CASE WHEN r.is_ok=0 THEN 1 ELSE 0 END) AS wrongCnt " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=?" + cond + vis +
                        " GROUP BY chapter HAVING wrongCnt > 0 ORDER BY wrongCnt DESC, gradedCnt DESC LIMIT 8", argsBefore(visC.args(), uid));
        for (Map<String, Object> w : weak) {
            long gc = num(w.get("gradedCnt")), wc = num(w.get("wrongCnt"));
            w.put("errorRate", gc > 0 ? BigDecimal.valueOf(wc * 100.0).divide(BigDecimal.valueOf(gc), 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        }
        out.put("weakChapters", weak);

        // 6. 近 14 天判题节奏
        List<Map<String, Object>> raw14 = jdbc.queryForList(
                "SELECT DATE(r.judged_at) AS d, COUNT(*) AS cnt, COALESCE(SUM(r.is_ok),0) AS ok " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id " +
                        "WHERE r.uid=? AND r.judged_at >= DATE_SUB(CURDATE(), INTERVAL 13 DAY)" + cond + vis + " GROUP BY DATE(r.judged_at)", argsBefore(visC.args(), uid));
        Map<String, Map<String, Object>> d14map = new HashMap<>();
        for (Map<String, Object> r : raw14) d14map.put(str(r.get("d")).substring(0, 10), r);
        List<Map<String, Object>> rhythm = new ArrayList<>();
        int maxCnt = 1;
        for (int i = 13; i >= 0; i--) {
            String ds = LocalDate.now().minusDays(i).toString();
            Map<String, Object> row = d14map.get(ds);
            long cnt = row == null ? 0 : num(row.get("cnt"));
            long ok = row == null ? 0 : num(row.get("ok"));
            if (cnt > maxCnt) maxCnt = (int) cnt;
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("date", ds.substring(5));
            o.put("count", cnt);
            o.put("ok", ok);
            rhythm.add(o);
        }
        for (Map<String, Object> o : rhythm) o.put("maxCount", maxCnt);
        out.put("rhythm", rhythm);

        // 7. 最近判题足迹
        List<Map<String, Object>> recent = jdbc.queryForList(
                "SELECT r.question_id AS questionId, q.qid, q.book_name AS bookName, r.got_score AS score, r.max_score AS maxScore, r.is_ok AS isOk, r.judged_at AS judgedAt " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=?" + cond + vis +
                        " ORDER BY r.judged_at DESC LIMIT 10", argsBefore(visC.args(), uid));
        out.put("recentJudge", recent);

        // 8. 全局个人资产计数（口径与全局收藏/笔记模块一致：不随空间或 scope 变化）
        String readable = " AND " + visC.sql();
        Long favAll = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id " +
                        "WHERE m.uid=? AND m.starred=1 " + readable, Long.class, argsBefore(visC.args(), uid));
        Long noteTotal = jdbc.queryForObject("SELECT COUNT(*) FROM studio_note WHERE uid=?", Long.class, uid);
        Map<String, Object> assets = new LinkedHashMap<>();
        assets.put("favCount", favAll == null ? 0 : favAll);
        assets.put("noteCount", noteTotal == null ? 0 : noteTotal);
        out.put("globalAssets", assets);

        return ApiResult.ok(out);
    }

    private @Untainted String scopeFilter(String scope, String alias) {
        return SubjectCodes.sqlCondition(scope, alias);
    }

    /** 把片段自身的 ? 参数排在 before 之后（before 对应片段在 SQL 文本中位置之前的 ?）。 */
    private static Object[] argsBefore(List<Object> condArgs, Object... before) {
        List<Object> merged = new ArrayList<>(before.length + condArgs.size());
        for (Object o : before) merged.add(o);
        merged.addAll(condArgs);
        return merged.toArray();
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
