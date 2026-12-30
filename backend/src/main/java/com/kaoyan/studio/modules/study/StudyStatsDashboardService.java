package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.SubjectCodes;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 通用学习统计大盘服务（与考研领域解耦）：
 * - 只使用公共字段（subject_code、q_type、section、book_name、chapter_name、max_score 等）与动态「我的科目」字典；
 * - 不按科目代码硬编码分组标签，不假定满分 150，不从标题猜年份；
 * - 考研真题走势/预测卷由 ExamPastPaperStatsService 独立承担，二者视图互不重叠。
 */
@Service
public class StudyStatsDashboardService {
    private static final Map<String, String> BOOK_LABELS = Map.of(
            "ds", "数据结构", "co", "计算机组成原理", "os", "操作系统", "net", "计算机网络");

    /**
     * 失分归因互斥分类：只对「诊断/易错提醒正文」打分，剔除模板小标题与官方正确解析段。
     * 清洗后无实质错因描述的（纯分数/选项记录）归入 UNATTRIBUTED_LOSS，真正写了原因但未命中的归入 OTHER_LOSS。
     */
    private static final List<LossCategory> LOSS_CATEGORIES = List.of(
            new LossCategory("计算与推导失误", rules(new String[][]{
                    {"算错|计算错误|计算失误|漏乘|多乘|符号错误|化简错|求导错|积分错|系数错|代数错误|笔误|多算|少算|算漏|加错|减错|算成.{0,12}(应|为|=)|换算错", "3"},
                    {"正负号|移项错|粗心|代错数值|漏了\\s*\\+|漏加|方向反|写反|折半|除错|乘错", "2"}})),
            new LossCategory("完全不会/未作答", rules(new String[][]{
                    {"括号空白|整题空白|答案空白|未作答|没作答|未动笔|完全不会|一点不会|无从下手|交白卷|整题没写|没有落到|没写选项|写不出", "3"}})),
            new LossCategory("审题/条件遗漏", rules(new String[][]{
                    {"审题不清|审题失误|没看清|漏看|看错条件|误读题意|读错题|忽略条件|漏条件|条件看反|未注意题干|错把|误当|当成", "3"},
                    {"边界条件|限定条件|漏掉|遗漏|没注意|没考虑|未考虑|漏了", "2"}})),
            new LossCategory("概念/原理不清", rules(new String[][]{
                    {"概念不清|概念模糊|概念混淆|定义不清|定义混淆|原理不清|原理错误|定理不清|定理误用|性质混淆|概念没理解", "3"},
                    {"混淆|辨析不清|定义理解|记成|记混|记错|分不清|触发条件不同|部件判断错误|判断错误|混成|混作|归进|错归|张冠李戴|封装错|层次错", "2"}})),
            new LossCategory("思路断点/方法没想到", rules(new String[][]{
                    {"没想到|未想到|没有想到|想不到|切入点|突破口|没思路|思路不对|方向不对|按串行|卡壳|没转过弯", "2"},
                    {"只加不减|写了一半|写了一半|没闭环|顺序反|顺序颠倒|处理顺序|优先级.*错|公式.*用反", "2"}})),
            new LossCategory("步骤/书写不规范", rules(new String[][]{
                    {"步骤不完整|步骤缺失|步骤不全|跳步|过程不规范|书写不规范|格式不规范|格式错误|漏写单位|未注明|表述不规范|证明不规范", "3"},
                    {"归类不全|未明确|理由不全|作答纪律|没誊|未誊|漏誊|涂改后|漏写|没写全|划掉|写了又划|没敢下结论", "2"}})),
            new LossCategory("时间/熟练度不足", rules(new String[][]{
                    {"超时|时间不够|来不及|不熟练|耗时太长|耗时过多|做得太慢|速度太慢", "3"}}))
    );
    private static final String OTHER_LOSS = "其他讲评";
    private static final String UNATTRIBUTED_LOSS = "未记录错因";

    private record LossRule(Pattern pattern, int weight) {}
    private record LossCategory(String name, List<LossRule> rules) {}

    private static List<LossRule> rules(String[][] defs) {
        List<LossRule> out = new ArrayList<>();
        for (String[] d : defs) out.add(new LossRule(Pattern.compile(d[0]), Integer.parseInt(d[1])));
        return out;
    }

    private static class RateAgg {
        long total;
        long judged;
        long ok;
        BigDecimal got = BigDecimal.ZERO;
        BigDecimal full = BigDecimal.ZERO;

        void add(boolean graded, BigDecimal gotScore, BigDecimal fullScore, boolean isOk) {
            total++;
            if (graded) {
                judged++;
                got = got.add(gotScore);
                full = full.add(fullScore);
                if (isOk) ok++;
            }
        }

        Map<String, Object> toRow(String key, String label) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key);
            m.put("label", label);
            m.put("total", total);
            m.put("judged", judged);
            m.put("ok", ok);
            m.put("got", got);
            m.put("full", full);
            m.put("scoreRate", full.signum() > 0 ? got.multiply(BigDecimal.valueOf(100)).divide(full, 1, RoundingMode.HALF_UP) : null);
            m.put("okRate", judged > 0 ? BigDecimal.valueOf(ok * 100.0 / judged).setScale(1, RoundingMode.HALF_UP) : null);
            return m;
        }
    }

    private final JdbcTemplate jdbc;
    private final OwnershipGuard guard;
    private final SubjectDictService subjectDictService;
    private final ExamPastPaperStatsService examPastPaperStatsService;
    private final ObjectMapper objectMapper;
    private final StudyTimeStats studyTimeStats;

    public StudyStatsDashboardService(JdbcTemplate jdbc, OwnershipGuard guard, SubjectDictService subjectDictService,
                                      ExamPastPaperStatsService examPastPaperStatsService, ObjectMapper objectMapper,
                                      StudyTimeStats studyTimeStats) {
        this.jdbc = jdbc;
        this.guard = guard;
        this.subjectDictService = subjectDictService;
        this.examPastPaperStatsService = examPastPaperStatsService;
        this.objectMapper = objectMapper;
        this.studyTimeStats = studyTimeStats;
    }

    public Map<String, Object> dashboard(String scope) {
        String uid = CurrentUser.uid();
        OwnershipGuard.SqlCondition visC = guard.readableQuestionsCondition("q");
        String scopeCond = SubjectCodes.sqlCondition(scope, "q");
        String cond = scopeCond + " AND " + visC.sql();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", SubjectCodes.normalizeScopeFilter(scope) != null ? SubjectCodes.normalizeScopeFilter(scope) : "all");

        // KPI：保留 DashboardView 依赖的 6 键，同时给出明确口径的完成度与满分加权得分率
        Long totalQ = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question q WHERE 1=1 " + cond,
                Long.class, args(visC.args()));
        Map<String, Object> ansKpi = jdbc.queryForMap(
                "SELECT COUNT(*) AS gradedQ, SUM(COALESCE(r.is_ok,0)) AS okQ, COALESCE(SUM(r.got_score),0) AS gotSum, COALESCE(SUM(r.max_score),0) AS maxSum " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=? " + cond, args(visC.args(), uid));
        Long poolInCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_wrong_pool_item pi JOIN studio_question q ON q.id=pi.question_id WHERE pi.uid=? AND pi.status='IN' " + cond,
                Long.class, args(visC.args(), uid));
        Long starCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id WHERE m.uid=? AND m.starred=1 " + cond,
                Long.class, args(visC.args(), uid));
        Long noteCount = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT nq.question_id) FROM studio_note n JOIN studio_note_question nq ON nq.note_id=n.id JOIN studio_question q ON q.id=nq.question_id WHERE n.uid=? " + cond,
                Long.class, args(visC.args(), uid));
        // 学习时长按用户行为事实统计（StudyTimeStats）：题目被删或暂不可见都不会抹掉已花的时间
        StudyTimeStats.TimeKpi timeKpi = studyTimeStats.total(uid, scopeCond);

        long totalQVal = totalQ == null ? 0 : totalQ;
        long gradedQ = num(ansKpi.get("gradedQ"));
        BigDecimal okQ = dec(ansKpi.get("okQ")), gotSum = dec(ansKpi.get("gotSum")), maxSum = dec(ansKpi.get("maxSum"));
        long sec = timeKpi.seconds();

        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("totalQ", totalQVal);
        kpi.put("gradedQ", gradedQ);
        kpi.put("okRate", gradedQ > 0 ? okQ.multiply(BigDecimal.valueOf(100)).divide(BigDecimal.valueOf(gradedQ), 1, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        kpi.put("gradedScoreRate", maxSum.signum() > 0 ? gotSum.multiply(BigDecimal.valueOf(100)).divide(maxSum, 1, RoundingMode.HALF_UP) : null);
        kpi.put("completionRate", totalQVal > 0 ? BigDecimal.valueOf(gradedQ * 100.0 / totalQVal).setScale(1, RoundingMode.HALF_UP) : null);
        kpi.put("inPool", poolInCnt == null ? 0 : poolInCnt);
        kpi.put("starred", starCnt == null ? 0 : starCnt);
        kpi.put("myNotes", noteCount == null ? 0 : noteCount);
        kpi.put("studyHours", BigDecimal.valueOf(sec / 3600.0).setScale(1, RoundingMode.HALF_UP));
        kpi.put("studySeconds", sec);
        kpi.put("timedQ", timeKpi.timedQuestions());
        out.put("kpi", kpi);

        // 模块/题型/薄弱章节共用一次逐题投影查询（每题一行，不重复计数）
        List<Map<String, Object>> qRows = jdbc.queryForList(
                "SELECT q.id, q.section AS section, q.book_name AS bookName, q.chapter_name AS chapterName, q.q_type AS qType, q.max_score AS qMax, " +
                        "r.got_score AS got, r.max_score AS recMax, r.is_ok AS isOk " +
                        "FROM studio_question q LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? WHERE 1=1 " + cond,
                args(visC.args(), uid));

        Map<String, RateAgg> bySection = new LinkedHashMap<>();
        Map<String, RateAgg> byBook = new LinkedHashMap<>();
        Map<String, RateAgg> byChapter = new LinkedHashMap<>();
        Map<String, RateAgg> byType = new LinkedHashMap<>();
        for (Map<String, Object> r : qRows) {
            boolean graded = r.get("got") != null;
            BigDecimal got = dec(r.get("got")), full = r.get("recMax") != null ? dec(r.get("recMax")) : dec(r.get("qMax"));
            boolean isOk = num(r.get("isOk")) == 1;

            String secLabel = blankTo(r.get("section"), "未标注板块");
            String bookLabel = bookLabel(r.get("bookName"));
            String chapLabel = blankTo(r.get("chapterName"), "未标注章节");
            String qType = str(r.get("qType"));

            bySection.computeIfAbsent(secLabel, k -> new RateAgg()).add(graded, got, full, isOk);
            byBook.computeIfAbsent(bookLabel, k -> new RateAgg()).add(graded, got, full, isOk);
            byChapter.computeIfAbsent(chapLabel, k -> new RateAgg()).add(graded, got, full, isOk);
            byType.computeIfAbsent(qType, k -> new RateAgg()).add(graded, got, full, isOk);
        }

        Map<String, Object> moduleRates = new LinkedHashMap<>();
        moduleRates.put("section", sortedRates(bySection, 0));
        moduleRates.put("book", sortedRates(byBook, 0));
        moduleRates.put("chapter", sortedChapterRates(byChapter, 20));
        out.put("moduleRates", moduleRates);
        out.put("bookRates", moduleRates.get("book")); // 兼容字段名，内容统一为「资料」维度得分率列表

        List<Map<String, Object>> typeRates = new ArrayList<>();
        for (Map<String, Object> qt : SubjectDictService.fixedQtypes()) {
            String code = str(qt.get("code"));
            RateAgg a = byType.getOrDefault(code, new RateAgg());
            typeRates.add(a.toRow(code, str(qt.get("name"))));
        }
        out.put("typeRates", typeRates);

        // 错题闭环漏斗：严格逐级子集嵌套（N1 ≥ N2 ≥ N3 ≥ N4）
        String inPoolExists = "EXISTS (SELECT 1 FROM studio_wrong_pool_item pi WHERE pi.uid=r.uid AND pi.question_id=r.question_id AND pi.status='IN')";
        Map<String, Object> fRow = jdbc.queryForMap(
                "SELECT " +
                        "SUM(CASE WHEN r.is_ok=0 THEN 1 ELSE 0 END) AS n1, " +
                        "SUM(CASE WHEN r.is_ok=0 AND " + inPoolExists + " THEN 1 ELSE 0 END) AS n2, " +
                        "SUM(CASE WHEN r.is_ok=0 AND " + inPoolExists + " AND d.state IN ('OK','WRONG') AND d.last_attempt_id IS NOT NULL THEN 1 ELSE 0 END) AS n3, " +
                        "SUM(CASE WHEN r.is_ok=0 AND " + inPoolExists + " AND d.state='OK' AND d.last_attempt_id IS NOT NULL THEN 1 ELSE 0 END) AS n4, " +
                        "SUM(CASE WHEN r.is_ok<>0 AND " + inPoolExists + " THEN 1 ELSE 0 END) AS poolOk, " +
                        "SUM(CASE WHEN " + inPoolExists + " THEN 1 ELSE 0 END) AS poolAll " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id " +
                        "LEFT JOIN studio_drill_state d ON d.question_id=r.question_id AND d.uid=r.uid WHERE r.uid=? " + cond,
                args(visC.args(), uid));
        long n1 = num(fRow.get("n1")), n2 = num(fRow.get("n2")), n3 = num(fRow.get("n3")), n4 = num(fRow.get("n4"));
        Map<String, Object> funnel = new LinkedHashMap<>();
        funnel.put("steps", List.of(
                Map.of("key", "wrongNow", "label", "当前未判对", "value", n1),
                Map.of("key", "inPool", "label", "其中仍在错题池", "value", n2),
                Map.of("key", "reviewed", "label", "其中已复现判分", "value", n3),
                Map.of("key", "drillOk", "label", "其中复现已掌握", "value", n4)
        ));
        funnel.put("poolTotal", num(fRow.get("poolAll")));
        funnel.put("inPoolAlsoOk", num(fRow.get("poolOk")));
        // 保留旧键名方便排查（值与 steps 一一对应，旧键已修正为子集口径）
        funnel.put("firstWrong", n1);
        funnel.put("inPool", n2);
        funnel.put("reviewed", n3);
        funnel.put("drillOk", n4);
        funnel.put("closedLoop", n4);
        out.put("funnel", funnel);

        // 近 30 天作答判卷节奏：统一来自按次留档的作答历史流水 practice_attempt（含首刷、重刷/研习、错题复现）
        List<Map<String, Object>> rawDaily = jdbc.queryForList(
                "SELECT DATE_FORMAT(pa.created_at, '%Y-%m-%d') AS d, " +
                        "SUM(CASE WHEN pa.scene IN ('FIRST','FIRST_LEGACY') THEN 1 ELSE 0 END) AS firstCnt, " +
                        "SUM(CASE WHEN pa.scene IN ('REDO','STUDY') THEN 1 ELSE 0 END) AS studyCnt, " +
                        "SUM(CASE WHEN pa.scene = 'DRILL' THEN 1 ELSE 0 END) AS drillCnt, " +
                        "SUM(CASE WHEN pa.verdict = 'OK' THEN 1 ELSE 0 END) AS okCnt, COUNT(*) AS totalCnt " +
                        "FROM studio_practice_attempt pa JOIN studio_question q ON q.id=pa.question_id " +
                        "WHERE pa.uid=? AND pa.verdict <> 'SKIP' AND pa.created_at >= DATE_SUB(CURDATE(), INTERVAL 29 DAY) " + cond +
                        " GROUP BY DATE_FORMAT(pa.created_at, '%Y-%m-%d')", args(visC.args(), uid));
        Map<String, Map<String, Object>> dmap = new HashMap<>();
        for (Map<String, Object> r : rawDaily) dmap.put(str(r.get("d")), r);
        List<Map<String, Object>> rhythm = new ArrayList<>();
        for (int i = 29; i >= 0; i--) {
            String ds = LocalDate.now().minusDays(i).toString();
            Map<String, Object> row = dmap.get(ds);
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("date", ds.substring(5));
            o.put("first", row == null ? 0 : num(row.get("firstCnt")));
            o.put("study", row == null ? 0 : num(row.get("studyCnt")));
            o.put("drill", row == null ? 0 : num(row.get("drillCnt")));
            o.put("count", row == null ? 0 : num(row.get("totalCnt")));
            o.put("ok", row == null ? 0 : num(row.get("okCnt")));
            rhythm.add(o);
        }
        out.put("dailyRhythm", rhythm);

        // 失分归因：优先结构化 loss_json，再对 note_md 提取诊断片段（剔除小标题与官方正确解析）；纯判分记录单列「未记录错因」
        List<Map<String, Object>> lossRows = jdbc.queryForList(
                "SELECT r.loss_json AS lossJson, r.note_md AS noteMd FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id " +
                        "WHERE r.uid=? AND r.is_ok=0 " + cond, args(visC.args(), uid));
        Map<String, Integer> lossCounter = new LinkedHashMap<>();
        int sampleCount = 0;
        for (Map<String, Object> r : lossRows) {
            String rawText = (flattenLossJson(r.get("lossJson")) + "\n" + str(r.get("noteMd"))).trim();
            if (rawText.isEmpty()) continue;
            sampleCount++;
            String diag = extractLossDiagnosis(str(r.get("noteMd")), flattenLossJson(r.get("lossJson")));
            String cat = diag.isEmpty() ? UNATTRIBUTED_LOSS : classifyLoss(diag);
            lossCounter.merge(cat, 1, Integer::sum);
        }
        List<Map<String, Object>> lossReasons = new ArrayList<>();
        lossCounter.entrySet().stream().sorted((a, b) -> {
            if (UNATTRIBUTED_LOSS.equals(a.getKey())) return 1;
            if (UNATTRIBUTED_LOSS.equals(b.getKey())) return -1;
            return Integer.compare(b.getValue(), a.getValue());
        }).forEach(e -> lossReasons.add(Map.of("name", e.getKey(), "value", e.getValue())));
        out.put("lossReasons", lossReasons);
        out.put("lossSampleCount", sampleCount);
        out.put("lossUnattributedCount", lossCounter.getOrDefault(UNATTRIBUTED_LOSS, 0));

        // 薄弱章节：默认按得分失分率（1 - 得分/满分），优先展示样本量 ≥3 的章节
        List<Map<String, Object>> chapRows = jdbc.queryForList(
                "SELECT COALESCE(NULLIF(q.chapter_name,''), NULLIF(q.book_name,''), '未标注章节') AS chapter, " +
                        "COUNT(*) AS gradedCnt, SUM(CASE WHEN r.is_ok=0 THEN 1 ELSE 0 END) AS wrongCnt, " +
                        "COALESCE(SUM(r.got_score),0) AS got, COALESCE(SUM(r.max_score),0) AS full " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=? " + cond +
                        " GROUP BY chapter HAVING wrongCnt > 0", args(visC.args(), uid));
        List<Map<String, Object>> bigSample = new ArrayList<>(), smallSample = new ArrayList<>();
        for (Map<String, Object> c : chapRows) {
            BigDecimal full = dec(c.get("full")), got = dec(c.get("got"));
            long graded = num(c.get("gradedCnt")), wrong = num(c.get("wrongCnt"));
            BigDecimal lossRate = full.signum() > 0
                    ? full.subtract(got).multiply(BigDecimal.valueOf(100)).divide(full, 1, RoundingMode.HALF_UP)
                    : BigDecimal.valueOf(wrong * 100.0 / Math.max(1, graded)).setScale(1, RoundingMode.HALF_UP);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chapter", c.get("chapter"));
            item.put("wrongCnt", wrong);
            item.put("gradedCnt", graded);
            item.put("lossRate", lossRate);
            item.put("errorRate", BigDecimal.valueOf(wrong * 100.0 / Math.max(1, graded)).setScale(1, RoundingMode.HALF_UP));
            if (graded >= 3) bigSample.add(item); else smallSample.add(item);
        }
        Comparator<Map<String, Object>> byLossDesc = (a, b) -> {
            int c = dec(b.get("lossRate")).compareTo(dec(a.get("lossRate")));
            return c != 0 ? c : Long.compare(num(b.get("wrongCnt")), num(a.get("wrongCnt")));
        };
        bigSample.sort(byLossDesc);
        smallSample.sort(byLossDesc);
        List<Map<String, Object>> weakChapters = new ArrayList<>(bigSample.subList(0, Math.min(12, bigSample.size())));
        if (weakChapters.size() < 12) {
            weakChapters.addAll(smallSample.subList(0, Math.min(12 - weakChapters.size(), smallSample.size())));
        }
        out.put("weakChapters", weakChapters);

        // 停留时长 Top 10 与最近判卷动态
        List<Map<String, Object>> timeTop = jdbc.queryForList(
                "SELECT q.id, q.qid, q.subject_code AS subjectCode, LEFT(q.stem_md, 80) AS preview, SUM(t.seconds) AS seconds FROM studio_study_time_log t " +
                        "JOIN studio_question q ON q.id=t.question_id WHERE t.uid=? " + cond + " GROUP BY q.id, q.qid, q.subject_code, q.stem_md HAVING SUM(t.seconds) >= 30 ORDER BY seconds DESC LIMIT 10",
                args(visC.args(), uid));
        out.put("timeTop", timeTop);
        List<Map<String, Object>> recent = jdbc.queryForList(
                "SELECT r.question_id AS questionId, q.qid, q.subject_code AS subjectCode, q.book_name AS bookName, r.got_score AS score, r.max_score AS maxScore, r.is_ok AS isOk, r.judged_at AS judgedAt " +
                        "FROM studio_answer_record r JOIN studio_question q ON q.id=r.question_id WHERE r.uid=? " + cond + " ORDER BY r.judged_at DESC LIMIT 15",
                args(visC.args(), uid));
        out.put("recentJudge", recent);

        // 真题与预测/模拟领域分析（跟随全局科目范围 scope，只返回所选科目的真题轨道与预测/模拟卷）
        ExamPastPaperStatsService.ExamBundle examBundle = examPastPaperStatsService.bundle(uid, visC, scope);
        out.put("examStats", examBundle.examStats());

        // 通用练习视图得分率：排除真题/预测专区视图。
        // 优先取「判题覆盖率 ≥80%」的完整会话（优先首刷，再按时间），避免拿只判了 2/68 题的局部研习得分除以整卷满分；
        // 无完整会话时退回该视图当前判分投影的 Σ实得分 / Σ已判满分（分母只含已判题满分，绝不拿局部得分除整卷满分）。
        String sessWhere = " " + cond;
        List<Map<String, Object>> sessRows = jdbc.queryForList(
                "SELECT s.id, s.view_id, s.kind AS sessionKind, s.item_count AS hItemCount, s.graded_count AS hGradedCount, " +
                        "SUM(CASE WHEN si.got_score IS NOT NULL THEN 1 ELSE 0 END) AS gradedCount, COUNT(*) AS questionCount, " +
                        "COALESCE(SUM(si.got_score),0) AS earned, COALESCE(SUM(COALESCE(si.max_score, q.max_score)),0) AS fullScore, " +
                        "COALESCE(s.submitted_at, s.updated_at) AS gradedAt, v.name AS viewName " +
                        "FROM studio_study_session s JOIN studio_view_def v ON v.id=s.view_id " +
                        "JOIN studio_study_session_item si ON si.session_id=s.id JOIN studio_question q ON q.id=si.question_id " +
                        "WHERE s.uid=? AND s.status='GRADED' AND s.view_id IS NOT NULL" + sessWhere +
                        " GROUP BY s.id, s.view_id, s.kind, s.submitted_at, s.updated_at, v.name" +
                        " ORDER BY COALESCE(s.submitted_at, s.updated_at) DESC, s.id DESC", args(visC.args(), uid));
        Map<Long, Map<String, Object>> bestCompleteSession = new HashMap<>();
        for (Map<String, Object> r : sessRows) {
            long gc = num(r.get("gradedCount")), ic = num(r.get("questionCount"));
            long hgc = num(r.get("hGradedCount")), hic = num(r.get("hItemCount"));
            if (ic <= 0 || gc * 100L < ic * 80L || (hic > 0 && hgc * 100L < hic * 80L)) continue;
            Long vid = ((Number) r.get("view_id")).longValue();
            if (examBundle.dedicatedViewIds().contains(vid)) continue;
            Map<String, Object> prev = bestCompleteSession.get(vid);
            if (prev == null || (!"FIRST".equals(prev.get("sessionKind")) && "FIRST".equals(str(r.get("sessionKind"))))) {
                bestCompleteSession.put(vid, r);
            }
        }
        List<Map<String, Object>> viewScores = new ArrayList<>();
        for (Map.Entry<Long, Map<String, Object>> en : bestCompleteSession.entrySet()) {
            Map<String, Object> r = en.getValue();
            BigDecimal earned = dec(r.get("earned")), full = dec(r.get("fullScore"));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", r.get("id"));
            row.put("viewId", en.getKey());
            row.put("title", r.get("viewName"));
            row.put("sessionKind", r.get("sessionKind"));
            row.put("sessionKindLabel", ExamPastPaperStatsService.sessionKindLabel(str(r.get("sessionKind"))));
            row.put("scoreSource", "SESSION");
            row.put("gradedCount", num(r.get("gradedCount")));
            row.put("questionCount", num(r.get("questionCount")));
            row.put("fullScore", full);
            row.put("earned", earned);
            row.put("scoreRate", full.signum() > 0 ? earned.multiply(BigDecimal.valueOf(100)).divide(full, 1, RoundingMode.HALF_UP) : null);
            row.put("gradedAt", fmtTime(r.get("gradedAt")));
            viewScores.add(row);
        }
        Set<Long> completeViewIds = bestCompleteSession.keySet();
        List<Map<String, Object>> projRows = jdbc.queryForList(
                "SELECT v.id AS viewId, v.name AS viewName, COUNT(q.id) AS questionCount, COUNT(r.question_id) AS gradedCount, " +
                        "COALESCE(SUM(r.got_score),0) AS earned, COALESCE(SUM(r.max_score),0) AS fullScore " +
                        "FROM studio_view_item vi JOIN studio_view_def v ON v.id=vi.view_id JOIN studio_question q ON q.id=vi.question_id " +
                        "LEFT JOIN studio_answer_record r ON r.question_id=vi.question_id AND r.uid=? " +
                        "WHERE 1=1 " + cond + " GROUP BY v.id, v.name HAVING gradedCount > 0 ORDER BY v.id",
                args(visC.args(), uid));
        for (Map<String, Object> r : projRows) {
            Long vid = ((Number) r.get("viewId")).longValue();
            if (examBundle.dedicatedViewIds().contains(vid) || completeViewIds.contains(vid)) continue;
            BigDecimal earned = dec(r.get("earned")), full = dec(r.get("fullScore"));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", null);
            row.put("viewId", vid);
            row.put("title", r.get("viewName"));
            row.put("sessionKind", "PROJECTION");
            row.put("sessionKindLabel", "已判题累计");
            row.put("scoreSource", "PROJECTION");
            row.put("gradedCount", num(r.get("gradedCount")));
            row.put("questionCount", num(r.get("questionCount")));
            row.put("fullScore", full);
            row.put("earned", earned);
            row.put("scoreRate", full.signum() > 0 ? earned.multiply(BigDecimal.valueOf(100)).divide(full, 1, RoundingMode.HALF_UP) : null);
            row.put("gradedAt", "");
            viewScores.add(row);
        }
        viewScores.sort((a, b) -> {
            BigDecimal ra = (BigDecimal) a.get("scoreRate"), rb = (BigDecimal) b.get("scoreRate");
            if (ra == null && rb == null) return 0;
            if (ra == null) return 1;
            if (rb == null) return -1;
            return rb.compareTo(ra);
        });
        out.put("viewScores", viewScores);
        return out;
    }

    /** 章节粒度常混有细知识点（单章只错 1 题即 0%），按得分率升序截前 N 会全是单题 0% 空柱；改为按已判题量降序、同量按得分率升序，展示主要练习章节。 */
    private List<Map<String, Object>> sortedChapterRates(Map<String, RateAgg> map, int cap) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<String, RateAgg> e : map.entrySet()) list.add(e.getValue().toRow(e.getKey(), e.getKey()));
        list.sort((a, b) -> {
            int c = Long.compare(num(b.get("judged")), num(a.get("judged")));
            if (c != 0) return c;
            BigDecimal ra = (BigDecimal) a.get("scoreRate"), rb = (BigDecimal) b.get("scoreRate");
            if (ra == null && rb == null) return 0;
            if (ra == null) return 1;
            if (rb == null) return -1;
            return ra.compareTo(rb);
        });
        return cap > 0 && list.size() > cap ? new ArrayList<>(list.subList(0, cap)) : list;
    }

    private List<Map<String, Object>> sortedRates(Map<String, RateAgg> map, int cap) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<String, RateAgg> e : map.entrySet()) list.add(e.getValue().toRow(e.getKey(), e.getKey()));
        list.sort((a, b) -> {
            BigDecimal ra = (BigDecimal) a.get("scoreRate"), rb = (BigDecimal) b.get("scoreRate");
            if (ra == null && rb == null) return Long.compare(num(b.get("total")), num(a.get("total")));
            if (ra == null) return 1;
            if (rb == null) return -1;
            int c = ra.compareTo(rb);
            return c != 0 ? c : Long.compare(num(b.get("total")), num(a.get("total")));
        });
        return cap > 0 && list.size() > cap ? new ArrayList<>(list.subList(0, cap)) : list;
    }

    /**
     * 提取真正描述失因的正文片段：
     * - 结构化讲评（带「② 思路断点：…③ 正确路径…」）：只取「思路断点」正文，剔除小标题、官方正确解析与通用的「易错提醒」口诀；
     * - 非结构化讲评：剥离「手写 X ✗ 应 Y」「手动核定得分」「数字/数字」等纯分数/选项模板后，若剩余中文描述不足 4 字则视为未记录错因；
     * - 正文仅写「无」或只肯定已做对步骤（未出现任何否定/失误信号）时，同样视为未记录具体错因，不混入「其他讲评」稀释饼图。
     */
    private String extractLossDiagnosis(String noteMd, String lossFlat) {
        String s = (str(lossFlat) + "\n" + str(noteMd)).replace("**", " ");
        if (s.trim().isEmpty()) return "";
        var m2 = Pattern.compile("(?:②\\s*)?思路断点\\s*[:：]").matcher(s);
        String body;
        if (m2.find()) {
            String rest = s.substring(m2.end());
            var mEnd = Pattern.compile("(?:③|正确路径\\s*[:：])").matcher(rest);
            body = mEnd.find() ? rest.substring(0, mEnd.start()) : rest;
        } else {
            String t = s
                    .replaceAll("手写\\s*[A-Za-z]*\\s*[✗×✘]\\s*[，,]?\\s*(应\\s*[A-Za-z0-9·]+[^。；\\n]*?)?\\s*[，,]?\\s*[0-9.]+\\s*/\\s*[0-9.]+。?", " ")
                    .replaceAll("手写\\s*[A-Za-z]+\\s*[✗×✘][^。；]*?。", " ")
                    .replaceAll("手动核定得分\\s*[:：]?\\s*[0-9.]+\\s*/\\s*[0-9.]+。?", " ")
                    .replaceAll("(作答与判定|判定)\\s*[:：]?", " ")
                    .replaceAll("\\(\\d+\\)\\s*\\d+(\\.\\d+)?\\s*/\\s*\\d+(\\.\\d+)?\\s*[：:]?", " ")
                    .replaceAll("\\b\\d+(\\.\\d+)?\\s*/\\s*\\d+(\\.\\d+)?\\b", " ")
                    .replaceAll("[\\s✓✔✘✗×|]", "");
            if (t.matches("^选择题判错$")) return "";
            body = t;
        }
        String clean = body.replaceAll("[\\s。；;，,、：:（）()「」【】\\-—_]+", "").trim();
        if (clean.length() < 2 || clean.matches("^(无|暂无|没有|无错因|无断点)$")) return "";
        boolean posSignal = Pattern.compile("正确|用对|写对|做对了|都做了|边界清晰|判断准确|性质都对|清晰|准确|无误|对上|到位|背熟|掌握").matcher(body).find();
        boolean negSignal = Pattern.compile("错|漏|没|未|误|反|混|忘|多|少|卡|丢|划|空白|不会|算成|答成|应|缺|超|不|仅|只|却").matcher(body).find();
        if (posSignal && !negSignal) return "";
        if (!m2.find() && clean.length() < 4) return "";
        return body.trim();
    }

    private String classifyLoss(String text) {
        int bestScore = 0;
        String bestName = OTHER_LOSS;
        for (LossCategory c : LOSS_CATEGORIES) {
            int score = 0;
            for (LossRule r : c.rules()) {
                var m = r.pattern().matcher(text);
                while (m.find()) score += r.weight();
            }
            if (score > bestScore) { bestScore = score; bestName = c.name(); }
        }
        return bestName;
    }

    private String flattenLossJson(Object raw) {
        if (raw == null || str(raw).isBlank()) return "";
        try {
            Object o = raw instanceof List<?> ? raw : objectMapper.readValue(str(raw), Object.class);
            if (o instanceof List<?> list) {
                List<String> parts = new ArrayList<>();
                for (Object x : list) if (x != null && !str(x).isBlank()) parts.add(str(x).trim());
                return String.join("；", parts);
            }
            return str(o);
        } catch (Exception e) {
            return "";
        }
    }

    private static String bookLabel(Object raw) {
        String s = raw == null ? "" : str(raw).trim();
        if (s.isEmpty()) return "未标注资料";
        return BOOK_LABELS.getOrDefault(s, s);
    }

    private static String blankTo(Object o, String fallback) {
        String s = str(o).trim();
        return s.isEmpty() ? fallback : s;
    }

    private static Object[] args(List<Object> condArgs, Object... before) {
        List<Object> merged = new ArrayList<>(before.length + condArgs.size());
        for (Object o : before) merged.add(o);
        merged.addAll(condArgs);
        return merged.toArray();
    }

    private static long num(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o instanceof Boolean b) return b ? 1 : 0;
        try { return Long.parseLong(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    private static BigDecimal dec(Object o) {
        if (o == null) return BigDecimal.ZERO;
        try { return new BigDecimal(String.valueOf(o)); } catch (Exception e) { return BigDecimal.ZERO; }
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    private static String fmtTime(Object o) {
        String s = str(o);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s.length() > 16 ? s.substring(0, 16) : s;
    }
}
