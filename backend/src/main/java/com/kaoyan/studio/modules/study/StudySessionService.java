package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.AiService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.modules.paper.ViewService;
import com.kaoyan.studio.security.OwnershipGuard;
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
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 作答批次服务（从 0 设计）：
 * - 每次作答/研习开启一个独立批次 studio_study_session，条目在 studio_study_session_item 自包含快照（题干、选项、参考答案、满分、题号）。
 * - 首刷快照封存（sealed=1）后，其分数、作答与评语不可被判卷/改分覆盖；唯一例外是本人可修订「判卷诊断与讲评」正文（note_md），
 *   以便把系统内置 AI 讲评改为外部批改报告内容；修订只改讲评文字，不改分数、作答与封存状态。
 * - studio_answer_record 仅降级为「跨视图最近一次判分摘要投影」（供统计/考点索引/AI 参考读取），不再承担首刷档案职责，不再含 paper_id。
 */
@Service
public class StudySessionService {
    private final JdbcTemplate jdbc;
    private final QuestionMapper questionMapper;
    private final AiService aiService;
    private final ViewService viewService;
    private final OwnershipGuard guard;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;
    private final StudyService studyService;
    private final String reportDir;
    private final com.kaoyan.studio.modules.bank.PoolService poolService;

    /** 判卷追踪（切片 4）：setter 注入保持构造器兼容；未注入或非 Spring 测试时静默跳过，不影响判分。 */
    private com.kaoyan.studio.modules.ai.v2.GradingTraceService gradingTraceService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setGradingTraceService(com.kaoyan.studio.modules.ai.v2.GradingTraceService gradingTraceService) {
        this.gradingTraceService = gradingTraceService;
    }

    /** 业务来源进 outbox（切片 16）：新作答改变学习画像后，在判分事务内排一条 STATS 索引事件。 */
    private com.kaoyan.studio.modules.kb.v2.KbBusinessSourceService kbBusinessSources;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setKbBusinessSources(com.kaoyan.studio.modules.kb.v2.KbBusinessSourceService kbBusinessSources) {
        this.kbBusinessSources = kbBusinessSources;
    }

    public StudySessionService(JdbcTemplate jdbc, QuestionMapper questionMapper, AiService aiService,
                               ViewService viewService, OwnershipGuard guard, ObjectMapper objectMapper,
                               PlatformTransactionManager transactionManager,
                               @Lazy StudyService studyService,
                               @Value("${kaoyan.report-dir}") String reportDir,
                               com.kaoyan.studio.modules.bank.PoolService poolService) {
        this.jdbc = jdbc;
        this.questionMapper = questionMapper;
        this.aiService = aiService;
        this.viewService = viewService;
        this.guard = guard;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.studyService = studyService;
        this.reportDir = reportDir;
        this.poolService = poolService;
    }

    // ==================== 查询 ====================

    public Map<String, Object> listByView(Long viewId) {
        viewService.assertViewReadable(viewId);
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_study_session WHERE uid=? AND view_id=? ORDER BY id DESC", uid, viewId);
        Map<Long, Integer> rankById = computeKindRanks(rows);
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, Object> first = null, active = null, latestGraded = null;
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = toSessionSummary(r, rankById.getOrDefault(((Number) r.get("id")).longValue(), 1));
            out.add(m);
            boolean isFirst = "FIRST".equals(m.get("kind"));
            if (first == null && isFirst && Boolean.TRUE.equals(m.get("sealed"))) first = m;
            if (first == null && isFirst) first = m; // 未封存首刷兜底（优先封存）
            if (active == null && "IN_PROGRESS".equals(m.get("status")) && !Boolean.TRUE.equals(m.get("sealed"))) active = m;
            if (latestGraded == null && !isFirst && "GRADED".equals(m.get("status"))) latestGraded = m;
        }
        // 修正 first 优先级：若存在封存首刷，取最新封存；否则取最新未封存首刷
        for (Map<String, Object> m : out) {
            if ("FIRST".equals(m.get("kind")) && Boolean.TRUE.equals(m.get("sealed"))) { first = m; break; }
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("items", out);
        res.put("firstSession", first);
        res.put("activeSession", active);
        res.put("latestStudySession", latestGraded != null ? latestGraded : active);
        return res;
    }

    /**
     * 同类批次连续序号：按创建先后（id 升序）在各自 kind（首刷/研习）内部从 1 连续编号。
     * 首刷不占研习轮次；删除任意前轮后，后续现存批次自动紧凑递补，不留断号。
     */
    static Map<Long, Integer> computeKindRanks(List<Map<String, Object>> rows) {
        List<Map<String, Object>> asc = new ArrayList<>(rows);
        asc.sort(Comparator.comparing(r -> ((Number) r.get("id")).longValue()));
        Map<String, Integer> counters = new HashMap<>();
        Map<Long, Integer> rankById = new HashMap<>();
        for (Map<String, Object> r : asc) {
            String kind = str(r.get("kind"));
            int next = counters.merge(kind, 1, Integer::sum);
            rankById.put(((Number) r.get("id")).longValue(), next);
        }
        return rankById;
    }

    /** 计算单个批次当前在同类现存批次中的连续序号（供详情与 PDF 导出使用）。 */
    private int currentKindRank(Map<String, Object> s) {
        Integer rank = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_study_session WHERE uid=? AND kind=? AND COALESCE(view_id,-1)=COALESCE(?,-1) AND id<=?",
                Integer.class, s.get("uid"), s.get("kind"), s.get("view_id"), s.get("id"));
        return rank == null || rank < 1 ? 1 : rank;
    }

    private static final java.util.regex.Pattern DEFAULT_ROUND_TITLE_PATTERN =
            java.util.regex.Pattern.compile("^(.* · )?(首刷作答|研习作答)(?:（第\\s*\\d+\\s*轮）)?$");

    /** 默认批次标题按当前连续序号动态渲染；用户自定义标题原样保留。 */
    static String formatDefaultRoundTitle(String rawTitle, int roundNo) {
        if (rawTitle == null) return "";
        java.util.regex.Matcher m = DEFAULT_ROUND_TITLE_PATTERN.matcher(rawTitle.trim());
        if (!m.matches()) return rawTitle;
        String prefix = m.group(1) != null ? m.group(1) : "";
        return prefix + m.group(2) + "（第 " + roundNo + " 轮）";
    }

    private Map<String, Object> toSessionSummary(Map<String, Object> r, int roundNo) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("viewId", r.get("view_id"));
        m.put("title", formatDefaultRoundTitle(str(r.get("title")), roundNo));
        m.put("kind", r.get("kind"));
        m.put("status", r.get("status"));
        m.put("sealed", num(r.get("sealed")) == 1);
        m.put("roundNo", roundNo);
        m.put("totalScore", r.get("total_score"));
        m.put("maxScore", r.get("max_score"));
        m.put("gradedCount", r.get("graded_count"));
        m.put("itemCount", r.get("item_count"));
        m.put("answeredCount", jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=? AND user_answer IS NOT NULL AND TRIM(user_answer)<>''", Integer.class, r.get("id")));
        m.put("pdfUrl", r.get("pdf_url"));
        m.put("startedAt", str(r.get("started_at")));
        m.put("submittedAt", str(r.get("submitted_at")));
        m.put("updatedAt", str(r.get("updated_at")));
        return m;
    }

    public Map<String, Object> detail(long sessionId) {
        Map<String, Object> s = loadOwned(sessionId);
        healEmptySnapshot(sessionId, s);
        List<Map<String, Object>> items = jdbc.queryForList("SELECT * FROM studio_study_session_item WHERE session_id=? ORDER BY seq_no, id", sessionId);
        Map<String, Object> out = new LinkedHashMap<>(toSessionSummary(s, currentKindRank(s)));
        List<Map<String, Object>> itemOut = new ArrayList<>();
        BigDecimal sumGot = BigDecimal.ZERO;
        int answered = 0;
        for (Map<String, Object> it : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("questionId", it.get("question_id"));
            m.put("seqNo", it.get("seq_no"));
            m.put("label", it.get("label"));
            m.put("maxScore", it.get("max_score"));
            m.put("userAnswer", it.get("user_answer"));
            m.put("userAnsHtml", it.get("user_ans_html"));
            m.put("gotScore", it.get("got_score"));
            m.put("isOk", num(it.get("is_ok")) == 1);
            m.put("noteMd", it.get("note_md"));
            m.put("solutionMd", it.get("solution_md"));
            m.put("review", parseJson(it.get("review_json")));
            m.put("qid", it.get("qid_text"));
            m.put("qType", it.get("q_type"));
            m.put("subNo", it.get("sub_no"));
            m.put("stemMd", it.get("stem_md"));
            m.put("opts", parseJson(it.get("opts_json")));
            m.put("answerMd", it.get("answer_md"));
            m.put("judgedAt", str(it.get("judged_at")));
            itemOut.add(m);
            if (it.get("got_score") != null) sumGot = sumGot.add(dec(it.get("got_score")));
            if (it.get("user_answer") != null && !String.valueOf(it.get("user_answer")).isBlank()) answered++;
        }
        out.put("items", itemOut);
        out.put("sumGot", sumGot);
        out.put("answeredCount", answered);
        out.put("questionCount", items.size());
        return out;
    }

    // ==================== 开启批次 ====================

    public Map<String, Object> start(Map<String, Object> body) {
        Long viewId = body.get("viewId") != null ? Long.valueOf(String.valueOf(body.get("viewId"))) : null;
        String kind = "FIRST".equalsIgnoreCase(String.valueOf(body.get("kind"))) ? "FIRST" : "STUDY";
        boolean fresh = body.get("fresh") != null && Boolean.parseBoolean(String.valueOf(body.get("fresh")));
        String title = body.get("title") != null ? String.valueOf(body.get("title")).trim() : "";
        String uid = CurrentUser.uid();
        if (viewId == null) throw new BizException("请指定作答所属视图 viewId");
        viewService.assertViewReadable(viewId);
        ViewInfo vi = viewInfo(viewId);

        List<Map<String, Object>> existingFirst = jdbc.queryForList(
                "SELECT id, sealed, status FROM studio_study_session WHERE uid=? AND view_id=? AND kind='FIRST' ORDER BY id DESC", uid, viewId);
        if (kind.equals("FIRST")) {
            for (Map<String, Object> f : existingFirst) {
                if (num(f.get("sealed")) == 1) throw new BizException(400, "首刷快照已封存，请开启「研习批次」进行后续练习（首刷保持只读）");
            }
            if (!fresh && !existingFirst.isEmpty()) {
                Long id = ((Number) existingFirst.get(0).get("id")).longValue();
                Map<String, Object> d = detail(id);
                d.put("resumed", true);
                return d;
            }
        } else if (!fresh) {
            // 续答当前未封存研习批次（含已判卷但未封存的批次），续答不视为开启下一轮
            List<Map<String, Object>> doing = jdbc.queryForList(
                    "SELECT id FROM studio_study_session WHERE uid=? AND view_id=? AND kind='STUDY' AND sealed=0 ORDER BY id DESC LIMIT 1", uid, viewId);
            if (!doing.isEmpty()) {
                Map<String, Object> d = detail(((Number) doing.get(0).get("id")).longValue());
                d.put("resumed", true);
                return d;
            }
        }

        long sid = createSessionFromView(uid, viewId, kind, title, vi);
        Map<String, Object> d = detail(sid);
        d.put("resumed", false);
        return d;
    }

    /** 严格逐轮顺序门禁：首刷须已封存且当前无未封存研习批次，才允许开启下一轮研习。 */
    static String studyStartBlockReason(boolean hasSealedFirst, int unsealedFirstCount, int openStudyCount) {
        if (unsealedFirstCount > 0) return "首刷尚未封存：请先完成并封存首刷后，再开启研习批次";
        if (!hasSealedFirst) return "请先完成并封存首刷后，再开启研习第 1 轮";
        if (openStudyCount > 0) return "当前研习轮次尚未封存：请先封存本轮研习后，再开启下一轮研习";
        return null;
    }

    private void assertCanStartNextStudyRound(String uid, Long viewId) {
        Integer unsealedFirst = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_study_session WHERE uid=? AND view_id=? AND kind='FIRST' AND sealed=0", Integer.class, uid, viewId);
        Integer sealedFirst = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_study_session WHERE uid=? AND view_id=? AND kind='FIRST' AND sealed=1", Integer.class, uid, viewId);
        Integer openStudy = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_study_session WHERE uid=? AND view_id=? AND kind='STUDY' AND sealed=0", Integer.class, uid, viewId);
        String reason = studyStartBlockReason(sealedFirst != null && sealedFirst > 0,
                unsealedFirst == null ? 0 : unsealedFirst, openStudy == null ? 0 : openStudy);
        if (reason != null) throw new BizException(400, reason);
    }

    @Transactional
    public long createSessionFromView(String uid, Long viewId, String kind, String title, ViewInfo vi) {
        if ("STUDY".equals(kind)) assertCanStartNextStudyRound(uid, viewId);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT vi.question_id, vi.item_no, COALESCE(vi.max_score, q.max_score) AS eff_max, " +
                        "q.qid, q.q_type, q.sub_no, q.stem_md, q.opts_json, q.answer_md " +
                        "FROM studio_view_item vi JOIN studio_question q ON q.id=vi.question_id WHERE vi.view_id=? ORDER BY vi.sort_order, vi.question_id", viewId);
        if (rows.isEmpty()) throw new BizException("当前视图题单为空，请先导入题库或添加题目后再开始作答");
        Integer sameKindCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_session WHERE uid=? AND view_id=? AND kind=?", Integer.class, uid, viewId, kind);
        int roundNo = (sameKindCnt == null ? 0 : sameKindCnt) + 1;
        // 默认标题只存基础名称，轮次数字在查询时按现存同类批次动态生成，避免删批次后标题残留旧轮次
        String defaultTitle = kind.equals("FIRST") ? "首刷作答" : "研习作答";
        String useTitle = title.isEmpty() ? (vi.name + " · " + defaultTitle) : title;
        jdbc.update("INSERT INTO studio_study_session(uid, view_id, title, kind, status, sealed, round_no, total_score, max_score, graded_count, item_count) VALUES(?,?,?,?,'IN_PROGRESS',0,?,0,0,0,?)",
                uid, viewId, useTitle, kind, roundNo, rows.size());
        Long sid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        insertSnapshotRows(sid, rows);
        refreshSessionAggregates(sid);
        return sid;
    }

    public record ViewInfo(Long id, String name) {}

    private ViewInfo viewInfo(Long viewId) {
        List<String> names = jdbc.queryForList("SELECT name FROM studio_view_def WHERE id=?", String.class, viewId);
        return new ViewInfo(viewId, names.isEmpty() ? "题集视图" : names.get(0));
    }

    private void insertSnapshotRows(Long sessionId, List<Map<String, Object>> rows) {
        jdbc.batchUpdate("INSERT INTO studio_study_session_item(session_id, question_id, seq_no, label, max_score, user_answer, qid_text, q_type, sub_no, stem_md, opts_json, answer_md) " +
                        "VALUES(?,?,?,?,?, '', ?,?,?,?,?,?)",
                new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
                    @Override public void setValues(java.sql.PreparedStatement ps, int i) throws java.sql.SQLException {
                        Map<String, Object> r = rows.get(i);
                        ps.setLong(1, sessionId);
                        ps.setLong(2, ((Number) r.get("question_id")).longValue());
                        ps.setInt(3, i + 1);
                        String custom = r.get("item_no") != null ? String.valueOf(r.get("item_no")).trim() : "";
                        ps.setString(4, !custom.isEmpty() ? custom : (r.get("sub_no") != null ? String.valueOf(r.get("sub_no")) : String.valueOf(i + 1)));
                        ps.setBigDecimal(5, dec(r.get("eff_max")));
                        ps.setString(6, str(r.get("qid")));
                        ps.setString(7, str(r.get("q_type")));
                        ps.setString(8, str(r.get("sub_no")));
                        ps.setString(9, str(r.get("stem_md")));
                        ps.setString(10, r.get("opts_json") != null ? String.valueOf(r.get("opts_json")) : null);
                        ps.setString(11, str(r.get("answer_md")));
                    }
                    @Override public int getBatchSize() { return rows.size(); }
                });
    }

    // ==================== 作答草稿与判卷 ====================

    public Map<String, Object> saveAnswers(long sessionId, List<Map<String, Object>> answers) {
        Map<String, Object> s = loadOwned(sessionId);
        assertWritable(s);
        healEmptySnapshot(sessionId, s);
        if (answers != null && !answers.isEmpty()) {
            // 快照缺失该题时 UPDATE 会匹配 0 行并静默成功，作答看似保存、刷新即丢，必须显式报错让前端提示重试
            Set<Long> inSnapshot = new HashSet<>(jdbc.queryForList(
                    "SELECT question_id FROM studio_study_session_item WHERE session_id=?", Long.class, sessionId));
            for (Map<String, Object> a : answers) {
                long qid = Long.parseLong(String.valueOf(a.get("questionId")));
                if (!inSnapshot.contains(qid)) {
                    throw new BizException(409, "本题不在当前作答批次的题目快照中（批次条目缺失），作答未保存：请刷新页面后重新作答");
                }
            }
            jdbc.batchUpdate("UPDATE studio_study_session_item SET user_answer=? WHERE session_id=? AND question_id=?",
                    new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
                        @Override public void setValues(java.sql.PreparedStatement ps, int i) throws java.sql.SQLException {
                            Map<String, Object> a = answers.get(i);
                            ps.setString(1, a.get("userAnswer") != null ? String.valueOf(a.get("userAnswer")) : "");
                            ps.setLong(2, sessionId);
                            ps.setLong(3, Long.parseLong(String.valueOf(a.get("questionId"))));
                        }
                        @Override public int getBatchSize() { return answers.size(); }
                    });
        }
        if (!"IN_PROGRESS".equals(s.get("status"))) {
            jdbc.update("UPDATE studio_study_session SET status='IN_PROGRESS', updated_at=NOW(3) WHERE id=?", sessionId);
        }
        return detail(sessionId);
    }

    /** 判卷：LLM 在事务外计算，结果仅写入本批次条目，绝不触碰任何其它批次。 */
    public Map<String, Object> grade(long sessionId, Map<String, Object> body) {
        Map<String, Object> s = loadOwned(sessionId);
        assertWritable(s);
        healEmptySnapshot(sessionId, s);
        boolean useAi = body.get("useAi") != null && Boolean.parseBoolean(String.valueOf(body.get("useAi")));
        boolean finish = body.get("finish") != null && Boolean.parseBoolean(String.valueOf(body.get("finish")));
        boolean seal = body.get("seal") != null && Boolean.parseBoolean(String.valueOf(body.get("seal")));
        BigDecimal manualScore = body.get("score") != null && !String.valueOf(body.get("score")).isBlank()
                ? new BigDecimal(String.valueOf(body.get("score"))) : null;
        boolean overwriteManual = body.get("overwriteManual") != null && Boolean.parseBoolean(String.valueOf(body.get("overwriteManual")));
        int consistencyChecks = body.get("consistencyChecks") instanceof Number cn ? Math.max(1, Math.min(3, cn.intValue())) : 1;

        // 防御历史直写/并发窗口留下的已删题条目：未封存批次只清理快照明细，绝不写回不存在题目的判分投影或错题池。
        jdbc.update("DELETE si FROM studio_study_session_item si LEFT JOIN studio_question q ON q.id=si.question_id " +
                "WHERE si.session_id=? AND q.id IS NULL", sessionId);
        refreshSessionAggregates(sessionId);

        List<Long> qidsFilter = UndoListHelperSafe.longs(body.get("questionIds"));
        List<Object> args = new ArrayList<>();
        args.add(sessionId);
        String cond = "";
        if (!qidsFilter.isEmpty()) {
            cond = " AND question_id IN (" + String.join(",", Collections.nCopies(qidsFilter.size(), "?")) + ")";
            args.addAll(qidsFilter);
        }
        List<Map<String, Object>> targets = jdbc.queryForList("SELECT * FROM studio_study_session_item WHERE session_id=?" + cond + " ORDER BY seq_no, id", args.toArray());

        List<Map<String, Object>> computed = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();
        List<Map<String, Object>> skippedManual = new ArrayList<>();
        for (Map<String, Object> it : targets) {
            long qid = ((Number) it.get("question_id")).longValue();
            if (manualScore == null && !overwriteManual && isManualScoredItem(it)) {
                Map<String, Object> sk = new LinkedHashMap<>();
                sk.put("questionId", qid);
                sk.put("seqNo", it.get("seq_no"));
                sk.put("gotScore", it.get("got_score"));
                sk.put("message", "本题已手动核定得分，已跳过自动判分（如需覆盖请确认后重判）");
                skippedManual.add(sk);
                continue;
            }
            double maxScore = it.get("max_score") != null ? dec(it.get("max_score")).doubleValue() : 10.0;
            String ua = it.get("user_answer") != null ? String.valueOf(it.get("user_answer")) : "";
            if (body.get("userAnswer") != null && qidsFilter.size() == 1) ua = String.valueOf(body.get("userAnswer"));
            String qt = str(it.get("q_type"));
            String answerMd = str(it.get("answer_md"));
            double got;
            String note = "";
            Map<String, Object> reviewMap = new LinkedHashMap<>();
            String traceId = java.util.UUID.randomUUID().toString();
            long traceStart = System.currentTimeMillis();
            String gradingKind = "SUBJECTIVE";
            String consistency = "SINGLE";
            String scoreSource = "";
            List<Double> checkScores = null;
            try {
                if (manualScore != null) {
                    got = Math.min(maxScore, Math.max(0, manualScore.doubleValue()));
                    note = "手动核定得分：" + trimNum(got) + "/" + trimNum(maxScore);
                    reviewMap.put("manual", true);
                    reviewMap.put("noteMd", note);
                    reviewMap.put("comment", note);
                    reviewMap.put("score", got);
                    reviewMap.put("maxScore", maxScore);
                    gradingKind = "MANUAL";
                    consistency = "NOT_APPLICABLE";
                    scoreSource = "manual";
                } else if (ChoiceAnswer.isChoiceType(qt) || StudyService.isFillType(qt)) {
                    // 客观题统一分流：纯文字程序判；纯图片 AI 只识别字母/blanks 程序判分；有图有文字优先按文字判
                    List<String> ansImages = StudyService.extractImageUrls(ua);
                    Question qObj = questionMapper.selectById(qid);
                    if (qObj == null) {
                        qObj = new Question();
                        qObj.setId(qid);
                        qObj.setQType(qt);
                        qObj.setAnswerMd(answerMd);
                        qObj.setMaxScore(BigDecimal.valueOf(maxScore));
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> obj = studyService.gradeObjective(qObj, ua, null, ansImages, answerMd, qObj.getAnalysisMd(), maxScore);
                    got = ((Number) obj.get("got")).doubleValue();
                    note = String.valueOf(obj.get("note"));
                    @SuppressWarnings("unchecked")
                    Map<String, Object> objReview = (Map<String, Object>) obj.get("review");
                    reviewMap.putAll(objReview);
                    boolean pureImg = !ansImages.isEmpty() && StudyService.stripImageMarkdown(ua).isEmpty();
                    gradingKind = (ChoiceAnswer.isChoiceType(qt) ? "CHOICE" : "FILL") + (pureImg ? "_IMAGE" : "_TEXT");
                    consistency = "NOT_APPLICABLE";
                    scoreSource = pureImg ? "PROGRAM_FROM_AI_RECOGNITION" : "PROGRAM";
                    if (pureImg && gradingTraceService != null) {
                        Object pv = reviewMap.get("promptVersionId");
                        gradingTraceService.recordLedger(traceId, CurrentUser.uid(), "obj-image", strObj(reviewMap.get("model")),
                                strObj(reviewMap.get("promptSlot")), pv, true, Boolean.TRUE.equals(reviewMap.get("knowledgeUsed")),
                                "OK", null, System.currentTimeMillis() - traceStart);
                    }
                } else if (useAi) {
                    Question q = questionMapper.selectById(qid);
                    if (q == null) throw new BizException("题目本体已不存在，请使用手动改分");
                    List<String> ansImages = extractAnswerImages(ua);
                    String textOnly = ansImages.isEmpty() ? ua : stripAnswerImages(ua);
                    gradingKind = "SUBJECTIVE";
                    scoreSource = "AI_ANCHORED";
                    Map<String, Object> ai = consistencyChecks > 1 && gradingTraceService != null
                            ? gradingTraceService.gradeSubjectiveChecked(aiService, q, textOnly, studyService.isEnglish(q), ansImages, consistencyChecks, maxScore)
                            : aiService.gradeSubjective(q, textOnly, studyService.isEnglish(q), ansImages);
                    consistency = strObj(ai.get("consistency")).isEmpty() ? "SINGLE" : strObj(ai.get("consistency"));
                    if (ai.get("checkScores") instanceof List<?> cl) {
                        checkScores = new ArrayList<>();
                        for (Object o : cl) if (o instanceof Number n) checkScores.add(n.doubleValue());
                    }
                    if (gradingTraceService != null) {
                        gradingTraceService.recordLedger(traceId, CurrentUser.uid(), "subjective",
                                strObj(ai.get("model")), strObj(ai.get("promptSlot")), ai.get("promptVersionId"),
                                !ansImages.isEmpty(), Boolean.TRUE.equals(ai.get("knowledgeUsed")),
                                "OK", null, System.currentTimeMillis() - traceStart);
                    }
                    if (!ansImages.isEmpty()) reviewMap.put("answerImages", ansImages);
                    // 重判留痕：记录本次判分前的分数，供前端判断分数漂移与恢复上次分，也便于事后审计
                    if (it.get("got_score") != null) reviewMap.put("prevScore", dec(it.get("got_score")).doubleValue());
                    got = ai.get("score") != null ? new BigDecimal(String.valueOf(ai.get("score"))).doubleValue() : 0.0;
                    got = Math.min(maxScore, Math.max(0, got));
                    note = composeSubjectiveNote(ai);
                    reviewMap.putAll(ai);
                    reviewMap.put("maxScore", maxScore); // 追踪满分以本批次条目满分快照为准
                } else {
                    // 未开启 AI 的主观题跳过自动判分（不计失败，允许稍后单独判或手动改分）
                    continue;
                }
            } catch (Exception ex) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("questionId", qid);
                err.put("seqNo", it.get("seq_no"));
                err.put("traceId", traceId);
                err.put("message", ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                errors.add(err);
                if (gradingTraceService != null) {
                    long qrev = 1;
                    Question qSnap = questionMapper.selectById(qid);
                    if (qSnap != null && qSnap.getQrev() != null) qrev = qSnap.getQrev();
                    String hash = qSnap != null
                            ? com.kaoyan.studio.modules.ai.v2.GradingTraceService.snapshotHash(qSnap)
                            : com.kaoyan.studio.modules.ai.v2.GradingTraceService.snapshotHashFromItem(it, qid);
                    gradingTraceService.record(traceId, CurrentUser.uid(), qid, sessionId, qrev, hash, gradingKind,
                            reviewMap, null, scoreSource, consistency, checkScores, "ERROR", ex.getMessage());
                }
                continue;
            }
            reviewMap.put("traceId", traceId);
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("questionId", qid);
            c.put("got", Math.round(got * 100.0) / 100.0);
            c.put("max", maxScore);
            c.put("ok", got >= maxScore - 0.0001 ? 1 : 0);
            c.put("note", note);
            if (gradingTraceService != null) {
                long qrev = 1;
                Question qSnap = questionMapper.selectById(qid);
                if (qSnap != null && qSnap.getQrev() != null) qrev = qSnap.getQrev();
                String hash = qSnap != null
                        ? com.kaoyan.studio.modules.ai.v2.GradingTraceService.snapshotHash(qSnap)
                        : com.kaoyan.studio.modules.ai.v2.GradingTraceService.snapshotHashFromItem(it, qid);
                gradingTraceService.record(traceId, CurrentUser.uid(), qid, sessionId, qrev, hash, gradingKind,
                        reviewMap, Math.round(got * 100.0) / 100.0, scoreSource, consistency, checkScores, "SCORED", null);
            }
            c.put("review", reviewMap.isEmpty() ? null : writeJson(reviewMap));
            c.put("ua", ua);
            // 只有「新作答」才追加作答留档：同一份作答重算/重判/一键判卷重复调用不制造重复历史
            c.put("newAnswer", isNewAnswer(it, body, qidsFilter));
            computed.add(c);
        }

        boolean isFirst = "FIRST".equals(s.get("kind"));
        // 作答留档来源按批次类型落 scene：首刷 FIRST / 整卷重刷 REDO / 研习 STUDY
        String attemptScene = isFirst ? "FIRST" : ("REDO".equals(str(s.get("kind"))) ? "REDO" : "STUDY");
        boolean doSeal = isFirst && (seal || finish && Boolean.TRUE.equals(body.get("autoSeal")));
        List<Map<String, Object>> poolResults = new ArrayList<>();
        boolean[] statsChanged = {false};
        txTemplate.executeWithoutResult(tx -> {
            String uid = CurrentUser.uid();
            for (Map<String, Object> c : computed) {
                long qid = ((Number) c.get("questionId")).longValue();
                jdbc.update("UPDATE studio_study_session_item SET user_answer=COALESCE(?, user_answer), got_score=?, max_score=?, is_ok=?, note_md=?, review_json=CAST(? AS JSON), judged_at=NOW(3), updated_at=NOW(3) WHERE session_id=? AND question_id=?",
                        c.get("ua"), c.get("got"), c.get("max"), c.get("ok"), c.get("note"), c.get("review"), sessionId, qid);
                // 每次真实作答按次留档到统一作答历史（首刷 FIRST / 整卷重刷 REDO / 研习 STUDY），
                // 供题卡「历史」页签与复现「作答历史」抽屉逐条追溯；作答原文一经留档不可改。
                if (Boolean.TRUE.equals(c.get("newAnswer"))) {
                    statsChanged[0] = true;
                    jdbc.update("INSERT INTO studio_practice_attempt(uid, question_id, drill_view_id, scene, content_md, images_json, verdict, score, ai_review_json) " +
                                    "VALUES(?,?,NULL,?,?,NULL,?,?,CAST(? AS JSON))",
                            uid, qid, attemptScene, c.get("ua"),
                            ((Number) c.get("ok")).intValue() == 1 ? "OK" : "WRONG", c.get("got"), c.get("review"));
                }
                // 更新跨视图最近判分摘要投影（非首刷档案）
                jdbc.update("INSERT INTO studio_answer_record(uid, question_id, got_score, max_score, is_ok, user_answer, note_md, review_json, judged_at) VALUES(?,?,?,?,?,?,?,CAST(? AS JSON), NOW(3)) " +
                                "ON DUPLICATE KEY UPDATE got_score=VALUES(got_score), max_score=VALUES(max_score), is_ok=VALUES(is_ok), user_answer=VALUES(user_answer), note_md=VALUES(note_md), review_json=VALUES(review_json), judged_at=NOW(3)",
                        uid, qid, c.get("got"), c.get("max"), c.get("ok"), c.get("ua"), c.get("note"), c.get("review"));
                // 统一走 PoolService：判错自动入池但尊重手动移出（规则①），判对不自动出池（规则②）
                Map<String, Object> pinfo = poolService.onJudged(uid, qid, ((Number) c.get("ok")).intValue() == 1,
                        isFirst ? "FIRST_WRONG" : "STUDY_WRONG", null);
                if (Boolean.TRUE.equals(pinfo.get("suppressedByManualOut")) || Boolean.TRUE.equals(pinfo.get("inPool"))) {
                    Map<String, Object> pr = new LinkedHashMap<>(pinfo);
                    pr.put("questionId", qid);
                    poolResults.add(pr);
                }
            }
            refreshSessionAggregates(sessionId);
            boolean complete = finish || Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT CASE WHEN COUNT(*) > 0 AND COUNT(got_score) >= COUNT(*) THEN 1 ELSE 0 END FROM studio_study_session_item WHERE session_id=?", Boolean.class, sessionId));
            jdbc.update("UPDATE studio_study_session SET status=?, submitted_at=IF(?='GRADED', COALESCE(submitted_at, NOW(3)), submitted_at), updated_at=NOW(3) WHERE id=?",
                    complete ? "GRADED" : "IN_PROGRESS", complete ? "GRADED" : "IN_PROGRESS", sessionId);
            if (doSeal) {
                jdbc.update("UPDATE studio_study_session SET sealed=1, status='GRADED', submitted_at=COALESCE(submitted_at, NOW(3)) WHERE id=? AND kind='FIRST' AND sealed=0", sessionId);
            }
            // 同一事务内把学习画像变更排进 outbox（只有新作答才改变画像，重算/重判不产生事件）
            if (statsChanged[0] && kbBusinessSources != null) {
                kbBusinessSources.enqueueCurrentUser(uid, com.kaoyan.studio.modules.kb.v2.KbBusinessSourceService.TYPE_STATS);
            }
        });
        Map<String, Object> d = detail(sessionId);
        d.put("errors", errors);
        d.put("poolResults", poolResults);
        d.put("gradedCountNow", computed.size());
        d.put("skippedManual", skippedManual);
        return d;
    }

    /**
     * 本次判分是否对应一份「新作答」：用于决定要不要往统一作答历史追加一条留档。
     * 判据（任一成立即算新作答）：
     * ① 该题此前从未判过（judged_at 为空）；或
     * ② 作答在被判分之后又被改写（saveAnswers 只动 user_answer，会把 updated_at 推过 judged_at）；或
     * ③ 单题判分时随请求带了与库中不同的作答原文（点选项即作答的场景未必先落库）。
     * 同一份作答重算分值、手动改分、一键判卷重复调用都不会命中，避免历史里出现重复条目。
     */
    private boolean isNewAnswer(Map<String, Object> item, Map<String, Object> body, List<Long> qidsFilter) {
        Long judgedMs = epochMillis(item.get("judged_at"));
        Long updatedMs = epochMillis(item.get("updated_at"));
        boolean fresh = judgedMs == null || (updatedMs != null && updatedMs > judgedMs);
        if (!fresh && body.get("userAnswer") != null && qidsFilter.size() == 1) {
            String stored = item.get("user_answer") == null ? "" : String.valueOf(item.get("user_answer"));
            fresh = !String.valueOf(body.get("userAnswer")).equals(stored);
        }
        return fresh;
    }

    private static Long epochMillis(Object o) {
        if (o instanceof java.sql.Timestamp ts) return ts.getTime();
        if (o instanceof java.util.Date dt) return dt.getTime();
        if (o instanceof java.time.LocalDateTime ldt) return java.sql.Timestamp.valueOf(ldt).getTime();
        if (o != null) {
            try {
                return java.sql.Timestamp.valueOf(String.valueOf(o).replace('T', ' ').substring(0, 19)).getTime();
            } catch (Exception ignored) { }
        }
        return null;
    }

    /**
     * 修订某批次某题的判卷诊断与讲评（note_md）。
     * 外部分析报告（如导入的批改报告）与内置 AI 讲评都允许本人改写；即使批次已封存也允许修订讲评，
     * 但绝不改动得分、对错、作答原文与封存状态。同步镜像到跨视图最近判分摘要投影（studio_answer_record）。
     */
    @Transactional
    public Map<String, Object> updateItemNote(long sessionId, long questionId, String noteMd) {
        loadOwned(sessionId);
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, review_json FROM studio_study_session_item WHERE session_id=? AND question_id=?", sessionId, questionId);
        if (rows.isEmpty()) throw new BizException(404, "该批次中没有这道题的作答记录");
        String clean = noteMd == null ? "" : noteMd.trim();
        String itemReviewJson = mirrorReviewNote(rows.get(0).get("review_json"), clean);
        if (itemReviewJson != null) {
            jdbc.update("UPDATE studio_study_session_item SET note_md=?, review_json=CAST(? AS JSON), updated_at=NOW(3) WHERE session_id=? AND question_id=?",
                    clean, itemReviewJson, sessionId, questionId);
        } else {
            jdbc.update("UPDATE studio_study_session_item SET note_md=?, updated_at=NOW(3) WHERE session_id=? AND question_id=?",
                    clean, sessionId, questionId);
        }
        List<Map<String, Object>> recRows = jdbc.queryForList(
                "SELECT review_json FROM studio_answer_record WHERE uid=? AND question_id=?", uid, questionId);
        if (!recRows.isEmpty()) {
            String recReviewJson = mirrorReviewNote(recRows.get(0).get("review_json"), clean);
            if (recReviewJson != null) {
                jdbc.update("UPDATE studio_answer_record SET note_md=?, review_json=CAST(? AS JSON) WHERE uid=? AND question_id=?",
                        clean, recReviewJson, uid, questionId);
            } else {
                jdbc.update("UPDATE studio_answer_record SET note_md=? WHERE uid=? AND question_id=?", clean, uid, questionId);
            }
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("sessionId", sessionId);
        res.put("questionId", questionId);
        res.put("noteMd", clean);
        return res;
    }

    /** 若原判卷 JSON 存在，则把其中的 noteMd/comment 同步为修订后的讲评，其余判分字段原样保留。 */
    @SuppressWarnings("unchecked")
    private String mirrorReviewNote(Object reviewRaw, String noteMd) {
        Object parsed = parseJson(reviewRaw);
        if (!(parsed instanceof Map<?, ?> m)) return null;
        Map<String, Object> updated = new LinkedHashMap<>((Map<String, Object>) m);
        updated.put("noteMd", noteMd);
        updated.put("comment", noteMd);
        // 标记讲评已被本人修订：判卷依据页以修订稿为准，不再把旧 AI 的细分失分点/详细解析重复叠在下方
        updated.put("noteEditedByUser", true);
        return writeJson(updated);
    }

    public Map<String, Object> manualScoreInSession(long sessionId, long questionId, BigDecimal score, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("questionIds", List.of(questionId));
        body.put("score", score);
        Map<String, Object> res = grade(sessionId, body);
        if (note != null && !note.isBlank() && score != null) {
            Map<String, Object> s = loadOwned(sessionId);
            if (num(s.get("sealed")) != 1) {
                jdbc.update("UPDATE studio_study_session_item SET note_md=? WHERE session_id=? AND question_id=? AND note_md LIKE '手动核定%'", note, sessionId, questionId);
            }
        }
        return res;
    }

    public Map<String, Object> seal(long sessionId) {
        Map<String, Object> s = loadOwned(sessionId);
        String kind = String.valueOf(s.get("kind"));
        if (!"FIRST".equals(kind) && !"STUDY".equals(kind)) throw new BizException("该类型批次不支持封存");
        Object sealedFlag = s.get("sealed");
        boolean alreadySealed = Boolean.TRUE.equals(sealedFlag) || (sealedFlag instanceof Number n && n.intValue() == 1) || "1".equals(String.valueOf(sealedFlag));
        if (alreadySealed) return detail(sessionId);
        if ("FIRST".equals(kind)) {
            Integer gradedCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=? AND got_score IS NOT NULL", Integer.class, sessionId);
            if (gradedCnt == null || gradedCnt == 0) throw new BizException(400, "首刷批次还没有判分题目，不能封存（请先判卷）");
        }
        jdbc.update("UPDATE studio_study_session SET sealed=1, status='GRADED', submitted_at=COALESCE(submitted_at, NOW(3)) WHERE id=? AND sealed=0", sessionId);
        return detail(sessionId);
    }

    public Map<String, Object> reopen(long sessionId) {
        Map<String, Object> s = loadOwned(sessionId);
        if (num(s.get("sealed")) == 1) throw new BizException(403, "已封存批次不可撤回或重开；请新建研习批次开启下一轮");
        jdbc.update("UPDATE studio_study_session SET status='IN_PROGRESS', updated_at=NOW(3) WHERE id=?", sessionId);
        return detail(sessionId);
    }

    @Transactional
    public void deleteSession(long sessionId) {
        deleteSession(sessionId, false);
    }

    @Transactional
    public void deleteSession(long sessionId, boolean forceSealed) {
        Map<String, Object> s = loadOwned(sessionId);
        if (num(s.get("sealed")) == 1 && !forceSealed) throw new BizException(403, "已封存批次不可删除");
        purgeSessionData(CurrentUser.uid(), sessionId);
    }

    /** 删除批次及其明细，并清理该批次自动导出的报告记录与 PDF 文件（不影响用户手工归档报告）。 */
    private void purgeSessionData(String uid, long sessionId) {
        jdbc.update("DELETE FROM studio_study_session_item WHERE session_id=?", sessionId);
        jdbc.update("DELETE FROM studio_study_session WHERE id=? AND uid=?", sessionId, uid);
        List<Map<String, Object>> reps = jdbc.queryForList(
                "SELECT id, rel_path, meta_json FROM studio_report_file WHERE uid=? AND title IN ('首刷批改报告','研习批改报告','单题研习批改报告')", uid);
        java.util.regex.Pattern pat = java.util.regex.Pattern.compile("\"sessionId\"\\s*:\\s*" + sessionId + "(?!\\d)");
        for (Map<String, Object> rp : reps) {
            String metaStr = String.valueOf(rp.get("meta_json"));
            if (!pat.matcher(metaStr).find()) continue;
            jdbc.update("DELETE FROM studio_report_file WHERE id=? AND uid=?", ((Number) rp.get("id")).longValue(), uid);
            String rel = rp.get("rel_path") != null ? String.valueOf(rp.get("rel_path")) : "";
            try {
                File baseDir = new File(reportDir).getCanonicalFile();
                File f = new File(baseDir, rel).getCanonicalFile();
                if (f.toPath().startsWith(baseDir.toPath()) && f.isFile()) f.delete();
            } catch (Exception ignored) {
                // 文件清理失败不阻塞数据库批次清理
            }
        }
    }

    // ==================== 兼容旧逐题判分入口（一律落入非封存研习批次，绝不改首刷快照） ====================

    public Map<String, Object> gradeLegacySingle(Map<String, Object> body) {
        long questionId = Long.parseLong(String.valueOf(body.get("questionId")));
        guard.assertQuestionReadable(questionId);
        String uid = CurrentUser.uid();
        Long sessionId = body.get("sessionId") != null ? Long.valueOf(String.valueOf(body.get("sessionId"))) : null;
        Long viewId = body.get("viewId") != null ? Long.valueOf(String.valueOf(body.get("viewId"))) : null;

        if (sessionId == null) {
            if (viewId != null) {
                Long sealedFirstCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_session WHERE uid=? AND view_id=? AND kind='FIRST' AND sealed=1", Long.class, uid, viewId);
                if (sealedFirstCnt == null || sealedFirstCnt == 0) {
                    // 试卷尚未完成一刷（首刷未封存）：单题判分默认计入首刷（一刷）批次，判错自动入错题库
                    List<Map<String, Object>> firstOpen = jdbc.queryForList(
                            "SELECT id FROM studio_study_session WHERE uid=? AND view_id=? AND kind='FIRST' AND sealed=0 ORDER BY id DESC LIMIT 1", uid, viewId);
                    if (!firstOpen.isEmpty()) sessionId = ((Number) firstOpen.get(0).get("id")).longValue();
                    else sessionId = createSessionFromView(uid, viewId, "FIRST", "首刷批次（一刷）", viewInfo(viewId));
                } else {
                    List<Map<String, Object>> doing = jdbc.queryForList(
                            "SELECT id FROM studio_study_session WHERE uid=? AND view_id=? AND kind='STUDY' AND sealed=0 ORDER BY id DESC LIMIT 1", uid, viewId);
                    if (!doing.isEmpty()) sessionId = ((Number) doing.get(0).get("id")).longValue();
                    else sessionId = createSessionFromView(uid, viewId, "STUDY", "", viewInfo(viewId));
                }
            } else {
                List<Map<String, Object>> doing = jdbc.queryForList(
                        "SELECT id FROM studio_study_session WHERE uid=? AND view_id IS NULL AND sealed=0 AND status='IN_PROGRESS' ORDER BY id DESC LIMIT 1", uid);
                if (!doing.isEmpty()) sessionId = ((Number) doing.get(0).get("id")).longValue();
                else {
                    jdbc.update("INSERT INTO studio_study_session(uid, view_id, title, kind, status, sealed, round_no, total_score, max_score, graded_count, item_count) VALUES(?,NULL,'逐题研习记录','STUDY','IN_PROGRESS',0,1,0,0,0,0)", uid);
                    sessionId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                }
            }
        }
        Map<String, Object> s = loadOwned(sessionId);
        if (num(s.get("sealed")) == 1) throw new BizException(403, "目标批次已封存，请指定未封存研习批次");
        ensureSingleItem(sessionId, questionId);
        if (body.get("userAnswer") != null) {
            jdbc.update("UPDATE studio_study_session_item SET user_answer=? WHERE session_id=? AND question_id=?", String.valueOf(body.get("userAnswer")), sessionId, questionId);
        }
        Map<String, Object> gbody = new LinkedHashMap<>();
        gbody.put("questionIds", List.of(questionId));
        if (body.get("score") != null) gbody.put("score", body.get("score"));
        else if (body.get("manualScore") != null) gbody.put("score", body.get("manualScore"));
        else {
            boolean useAi = body.get("useAi") == null || Boolean.parseBoolean(String.valueOf(body.get("useAi")));
            gbody.put("useAi", useAi);
        }
        Map<String, Object> detail = grade(sessionId, gbody);
        Map<String, Object> itemOut = null;
        for (Map<String, Object> it : (List<Map<String, Object>>) detail.get("items")) {
            if (Long.parseLong(String.valueOf(it.get("questionId"))) == questionId) { itemOut = it; break; }
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("score", itemOut != null ? itemOut.get("gotScore") : 0);
        res.put("maxScore", itemOut != null ? itemOut.get("maxScore") : 0);
        res.put("isOk", itemOut != null && Boolean.TRUE.equals(itemOut.get("isOk")));
        res.put("noteMd", itemOut != null ? itemOut.get("noteMd") : "");
        res.put("sessionId", sessionId);
        res.put("sessionDetail", detail);
        // 生成该题的精简批改 PDF 报告（不阻塞分数落库）
        try {
            String pdf = exportSingleItemPdf(sessionId, questionId);
            res.put("pdfReport", pdf);
        } catch (Exception ex) {
            res.put("pdfError", ex.getMessage());
        }
        return res;
    }

    @Transactional
    public void ensureSingleItem(long sessionId, long questionId) {
        Question q = questionMapper.selectById(questionId);
        if (q == null) throw new BizException(404, "题目不存在");
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=? AND question_id=?", Integer.class, sessionId, questionId);
        if (exists != null && exists > 0) return;
        Integer maxSeq = jdbc.queryForObject("SELECT COALESCE(MAX(seq_no),0) FROM studio_study_session_item WHERE session_id=?", Integer.class, sessionId);
        jdbc.update("INSERT INTO studio_study_session_item(session_id, question_id, seq_no, label, max_score, user_answer, qid_text, q_type, sub_no, stem_md, opts_json, answer_md) " +
                        "VALUES(?,?,?,?,?,'',?,?,?,?,?,?)", sessionId, questionId, (maxSeq == null ? 0 : maxSeq) + 1,
                q.getSubNo() != null ? String.valueOf(q.getSubNo()) : String.valueOf((maxSeq == null ? 0 : maxSeq) + 1),
                q.getMaxScore(), q.getQid(), q.getQType(), q.getSubNo(), q.getStemMd(), q.getOpts() != null ? writeJson(q.getOpts()) : null, q.getAnswerMd());
        refreshSessionAggregates(sessionId);
    }

    /** 从历史报告/旧记录批量导入首刷快照（封存只读）。 */
    @Transactional
    public Map<String, Object> importLegacyRecords(Map<String, Object> body) {
        if (body.get("viewId") == null) throw new BizException("导入首刷记录需要指定 viewId（视图 ID）");
        long viewId = Long.parseLong(String.valueOf(body.get("viewId")));
        guard.assertViewWritable(viewId);
        String uid = CurrentUser.uid();
        ViewInfo vi = viewInfo(viewId);
        List<Map<String, Object>> viewItems = jdbc.queryForList(
                "SELECT vi.question_id, vi.item_no, COALESCE(vi.max_score, q.max_score) AS eff_max, q.qid, q.q_type, q.sub_no, q.stem_md, q.opts_json, q.answer_md " +
                        "FROM studio_view_item vi JOIN studio_question q ON q.id=vi.question_id WHERE vi.view_id=? ORDER BY vi.sort_order, vi.question_id", viewId);
        Map<Long, Map<String, Object>> viewMap = new LinkedHashMap<>();
        for (Map<String, Object> r : viewItems) viewMap.put(((Number) r.get("question_id")).longValue(), r);
        List<Map<String, Object>> recs = body.get("records") instanceof List<?> rl ? (List<Map<String, Object>>) rl : List.of();
        List<Map<String, Object>> chosen = new ArrayList<>();
        Map<Long, Map<String, Object>> recByQid = new HashMap<>();
        for (Map<String, Object> r : recs) if (r.get("questionId") != null) recByQid.put(Long.valueOf(String.valueOf(r.get("questionId"))), r);
        for (Map.Entry<Long, Map<String, Object>> e : viewMap.entrySet()) {
            if (recByQid.containsKey(e.getKey())) chosen.add(e.getValue());
        }
        if (chosen.isEmpty()) throw new BizException("没有可导入的首刷记录，或记录中的题目不在当前视图题单内");
        String importTitle = vi.name + " · 导入首刷档案（封存）";
        // 幂等替换：同视图重复导入时清理旧的同名导入首刷快照（含其自动导出报告），用户手写首刷标题不同不受影响
        List<Long> oldImportIds = jdbc.queryForList(
                "SELECT id FROM studio_study_session WHERE uid=? AND view_id=? AND kind='FIRST' AND title=?",
                Long.class, uid, viewId, importTitle);
        for (Long oldId : oldImportIds) purgeSessionData(uid, oldId.longValue());
        Long sid;
        jdbc.update("INSERT INTO studio_study_session(uid, view_id, title, kind, status, sealed, round_no, total_score, max_score, graded_count, item_count) VALUES(?,?,?,'FIRST','GRADED',1,1,0,0,0,?)",
                uid, viewId, importTitle, chosen.size());
        sid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        insertSnapshotRows(sid, chosen);
        BigDecimal totalGot = BigDecimal.ZERO, totalMax = BigDecimal.ZERO;
        int graded = 0;
        for (Map<String, Object> c : chosen) {
            Long qid = ((Number) c.get("question_id")).longValue();
            Map<String, Object> r = recByQid.get(qid);
            BigDecimal got = r.get("gotScore") != null ? new BigDecimal(String.valueOf(r.get("gotScore"))) : (r.get("got_score") != null ? new BigDecimal(String.valueOf(r.get("got_score"))) : null);
            BigDecimal mx = r.get("maxScore") != null ? new BigDecimal(String.valueOf(r.get("maxScore"))) : dec(c.get("eff_max"));
            boolean ok = got != null && mx != null && got.compareTo(mx) >= 0;
            if (r.get("isOk") != null) ok = Boolean.parseBoolean(String.valueOf(r.get("isOk"))) || (got != null && mx != null && got.compareTo(mx) >= 0);
            jdbc.update("UPDATE studio_study_session_item SET user_answer=?, got_score=?, max_score=?, is_ok=?, note_md=?, judged_at=COALESCE(judged_at, NOW(3)) WHERE session_id=? AND question_id=?",
                    str(r.get("userAnswer")), got, mx, ok ? 1 : 0, str(r.get("noteMd")), sid, qid);
            if (got != null) { totalGot = totalGot.add(got); graded++; }
            if (mx != null) totalMax = totalMax.add(mx);
        }
        jdbc.update("UPDATE studio_study_session SET total_score=?, max_score=?, graded_count=? WHERE id=?", totalGot, totalMax, graded, sid);
        return detail(sid);
    }

    // ==================== PDF 报告（完全按批次快照生成） ====================

    public String exportPdf(long sessionId) {
        Map<String, Object> s = loadOwned(sessionId);
        List<Map<String, Object>> items = jdbc.queryForList("SELECT * FROM studio_study_session_item WHERE session_id=? ORDER BY seq_no, id", sessionId);
        ViewInfo vi = s.get("view_id") != null ? viewInfo(((Number) s.get("view_id")).longValue()) : new ViewInfo(null, "逐题研习");
        String kindLabel = "FIRST".equals(s.get("kind")) ? (num(s.get("sealed")) == 1 ? "首刷档案（已封存）" : "首刷批次") : "研习批次";
        int roundNo = currentKindRank(s);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        File dir = new File(reportDir);
        if (!dir.exists()) dir.mkdirs();
        String baseName = (kindLabel.startsWith("首刷") ? "首刷报告_" : "研习报告_") + vi.name.replaceAll("[\\\\/:*?\"<>|]", "") + "_第" + roundNo + "轮_" + stamp;
        File file = new File(dir, baseName + ".pdf");

        BigDecimal totalGot = BigDecimal.ZERO, totalMax = BigDecimal.ZERO;
        for (Map<String, Object> it : items) {
            if (it.get("got_score") != null) totalGot = totalGot.add(dec(it.get("got_score")));
            totalMax = totalMax.add(dec(it.get("max_score")));
        }

        String html = buildReportHtml(items, vi.name, kindLabel + " · 第 " + roundNo + " 轮", totalGot, totalMax, (num(s.get("sealed")) == 1 ? "本报告为已封存首刷快照，作答与分数定格于封存时。" : "本报告为独立批次作答记录，不影响其它批次。"));
        writePdf(html, file);

        String relWeb = "/reports/" + baseName + ".pdf";
        String scopeLabel = vi.name + " · " + kindLabel;
        jdbc.update("INSERT INTO studio_report_file(uid, title, kind, rel_path, scope_label, meta_json) VALUES(?,?,?,?,?,?)",
                CurrentUser.uid(), kindLabel.startsWith("首刷") ? "首刷批改报告" : "研习批改报告", "grading", baseName + ".pdf", scopeLabel,
                writeJson(Map.of("url", relWeb, "total", totalGot, "max", totalMax, "sessionId", sessionId, "viewId", s.get("view_id") != null ? s.get("view_id") : 0, "roundNo", roundNo)));
        jdbc.update("UPDATE studio_study_session SET pdf_url=? WHERE id=?", relWeb, sessionId);
        return relWeb;
    }

    private String exportSingleItemPdf(long sessionId, long questionId) {
        List<Map<String, Object>> items = jdbc.queryForList("SELECT * FROM studio_study_session_item WHERE session_id=? AND question_id=?", sessionId, questionId);
        if (items.isEmpty()) return null;
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        File dir = new File(reportDir);
        if (!dir.exists()) dir.mkdirs();
        String fileName = "研习单题批改_" + stamp + ".pdf";
        Map<String, Object> s = loadOwned(sessionId);
        BigDecimal mx = dec(items.get(0).get("max_score"));
        BigDecimal got = items.get(0).get("got_score") != null ? dec(items.get(0).get("got_score")) : BigDecimal.ZERO;
        writePdf(buildReportHtml(items, str(s.get("title")), "单题判卷快照", got, mx, "单题核定只影响对应批次与最近判分摘要，已封存首刷快照不受影响。"), new File(dir, fileName));
        String relWeb = "/reports/" + fileName;
        jdbc.update("INSERT INTO studio_report_file(uid, title, kind, rel_path, scope_label, meta_json) VALUES(?,?,?,?,?,?)",
                CurrentUser.uid(), "单题研习批改报告", "grading", fileName, str(s.get("title")),
                writeJson(Map.of("url", relWeb, "total", got, "max", mx, "sessionId", sessionId)));
        return relWeb;
    }

    private String buildReportHtml(List<Map<String, Object>> items, String scope, String sub, BigDecimal totalGot, BigDecimal totalMax, String footNote) {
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
        html.append("<h1>考研书斋 · 研习批改报告</h1><div class='sub'>范围：").append(esc(scope)).append(" ｜ ").append(esc(sub))
                .append(" ｜ 生成时间：").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .append(" ｜ 得分：<b style='color:#B54736'>").append(totalGot).append(" / ").append(totalMax).append("</b></div>");
        html.append("<div class='sub'>").append(esc(footNote)).append("</div>");
        int idx = 1;
        for (Map<String, Object> it : items) {
            String label = it.get("label") != null ? String.valueOf(it.get("label")) : String.valueOf(idx);
            html.append("<div class='card'><div class='qtitle'>题号 ").append(esc(label)).append("（序 ").append(idx++).append("）<span class='score'>")
                    .append(it.get("got_score") != null ? it.get("got_score") : "未判").append(" / ").append(it.get("max_score")).append(" 分</span></div>");
            html.append("<div class='label'>题干</div><div>").append(MarkdownHtml.toHtmlSafe(nvl((String) it.get("stem_md")))).append("</div>");
            html.append("<div class='label'>我的作答</div><pre>").append(esc(nvl((String) it.get("user_answer")))).append("</pre>");
            html.append("<div class='label'>参考答案</div><div>").append(MarkdownHtml.toHtmlSafe(nvl((String) it.get("answer_md")))).append("</div>");
            if (it.get("note_md") != null && !String.valueOf(it.get("note_md")).isBlank()) {
                html.append("<div class='label'>判卷讲评</div><pre>").append(esc(String.valueOf(it.get("note_md")))).append("</pre>");
            }
            html.append("</div>");
        }
        html.append("</body></html>");
        return html.toString();
    }

    private void writePdf(String html, File file) {
        try {
            File song = new File("C:/Windows/Fonts/STSONG.TTF");
            if (!song.exists()) song = new File("C:/Windows/Fonts/Deng.ttf");
            File hei = new File("C:/Windows/Fonts/simhei.ttf");
            if (!hei.exists()) hei = song;
            try (FileOutputStream fos = new FileOutputStream(file)) {
                PdfRendererBuilder builder = new PdfRendererBuilder();
                if (song.exists()) builder.useFont(song, "ReportSong");
                if (hei.exists()) builder.useFont(hei, "ReportHei");
                builder.withHtmlContent(html, null);
                builder.toStream(fos);
                builder.run();
            }
        } catch (Exception e) {
            throw new BizException("PDF 报告生成失败：" + e.getMessage());
        }
    }

    // ==================== 内部工具 ====================

    private Map<String, Object> loadOwned(long sessionId) {
        List<Map<String, Object>> rs = jdbc.queryForList("SELECT * FROM studio_study_session WHERE id=? AND uid=?", sessionId, CurrentUser.uid());
        if (rs.isEmpty()) throw new BizException(404, "作答批次不存在或不属于当前账号：" + sessionId);
        return rs.get(0);
    }

    private void assertWritable(Map<String, Object> s) {
        if (num(s.get("sealed")) == 1) throw new BizException(403, "该批次已封存，永久只读，不能修改或覆盖；请开启新的研习批次");
    }

    /**
     * 批次快照自愈：历史异常版本曾产出「批次存在但一条条目都没有」的空批次，
     * 这种批次上作答 UPDATE 匹配 0 行、判卷也取不到条目（表现为作答刷新即丢、点判本题报「未出分」）。
     * 只在未封存且条目数为 0、且源视图仍有题目时，按视图题单重建一次快照；正常批次不会触发。
     */
    private void healEmptySnapshot(long sessionId, Map<String, Object> s) {
        if (num(s.get("sealed")) == 1 || s.get("view_id") == null) return;
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=?", Integer.class, sessionId);
        if (cnt != null && cnt > 0) return;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT vi.question_id, vi.item_no, COALESCE(vi.max_score, q.max_score) AS eff_max, " +
                        "q.qid, q.q_type, q.sub_no, q.stem_md, q.opts_json, q.answer_md " +
                        "FROM studio_view_item vi JOIN studio_question q ON q.id=vi.question_id WHERE vi.view_id=? ORDER BY vi.sort_order, vi.question_id",
                ((Number) s.get("view_id")).longValue());
        if (rows.isEmpty()) return;
        insertSnapshotRows(sessionId, rows);
        refreshSessionAggregates(sessionId);
    }

    private void refreshSessionAggregates(long sessionId) {
        Map<String, Object> agg = jdbc.queryForMap(
                "SELECT COALESCE(SUM(got_score),0) AS got, COALESCE(SUM(max_score),0) AS mx, COUNT(got_score) AS gc, COUNT(*) AS cnt FROM studio_study_session_item WHERE session_id=?", sessionId);
        jdbc.update("UPDATE studio_study_session SET total_score=?, max_score=?, graded_count=?, item_count=? WHERE id=?",
                agg.get("got"), agg.get("mx"), agg.get("gc"), agg.get("cnt"), sessionId);
    }

    private String trimNum(double d) {
        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    private String nvl(String s) { return s == null ? "" : s; }
    private String esc(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }
    private static BigDecimal dec(Object o) { return o == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(o)); }
    private static int num(Object o) {
        if (o == null) return 0;
        if (o instanceof Boolean b) return b ? 1 : 0;
        String s = String.valueOf(o).trim();
        if ("true".equalsIgnoreCase(s)) return 1;
        if ("false".equalsIgnoreCase(s)) return 0;
        return new BigDecimal(s).intValue();
    }
    /** 把 AI 返回的 comment 与具体失分点 lostPoints 合成到 note_md，保证任何展示端都能直接看到具体错在哪。 */
    static String composeSubjectiveNote(Map<String, Object> ai) {
        StringBuilder sb = new StringBuilder();
        String comment = str(ai.get("comment")).trim();
        if (!comment.isEmpty()) sb.append(comment);
        List<String> lost = new ArrayList<>();
        if (ai.get("lostPoints") instanceof List<?> list) {
            for (Object o : list) {
                if (o != null && !String.valueOf(o).isBlank()) lost.add(String.valueOf(o).trim());
            }
        }
        if (!lost.isEmpty()) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append("**具体失分与错误分析**：\n");
            for (int i = 0; i < lost.size(); i++) sb.append(i + 1).append(". ").append(lost.get(i)).append("\n");
        }
        return sb.length() > 0 ? sb.toString().trim() : str(ai.get("rawText")).trim();
    }

    /** 从作答 Markdown 中提取图片 URL（统一委托 StudyService 同源规则），按出现顺序去重。 */
    static List<String> extractAnswerImages(String ua) {
        return StudyService.extractImageUrls(ua);
    }

    /** 去掉作答中的 Markdown 图片标签（统一委托 StudyService 同源规则），避免模型把图片链接语法当作文字作答。 */
    static String stripAnswerImages(String ua) {
        return StudyService.stripImageMarkdown(ua);
    }

    /** 已手动核定判定：兼容历史 note_md「手动核定」前缀，同时识别结构化 review_json.manual=true（自定义备注也不会漏判）。 */
    private boolean isManualScoredItem(Map<String, Object> it) {
        String note = str(it.get("note_md"));
        if (note.startsWith("手动核定")) return true;
        Object parsed = parseJson(it.get("review_json"));
        if (parsed instanceof Map<?, ?> m) {
            Object flag = m.get("manual");
            return Boolean.TRUE.equals(flag) || "true".equalsIgnoreCase(String.valueOf(flag)) || Integer.valueOf(1).equals(flag);
        }
        return false;
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static String strObj(Object o) { return str(o); }

    private Object parseJson(Object v) {
        if (v == null) return null;
        if (v instanceof String s) {
            if (s.isBlank()) return null;
            try { return objectMapper.readValue(s, new TypeReference<Object>() {}); } catch (Exception e) { return s; }
        }
        return v;
    }

    private String writeJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private static class UndoListHelperSafe {
        static List<Long> longs(Object obj) {
            List<Long> out = new ArrayList<>();
            if (obj instanceof Collection<?> c) for (Object o : c) if (o != null) out.add(Long.valueOf(String.valueOf(o)));
            return out;
        }
    }
}
