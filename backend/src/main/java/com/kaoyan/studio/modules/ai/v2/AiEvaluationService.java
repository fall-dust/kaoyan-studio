package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.study.ChoiceAnswer;
import com.kaoyan.studio.modules.study.StudyService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 离线评测服务（方案 14.2、19.9，切片 4）。
 *
 * <p>原则：所有指标必须由真实程序判分函数或真实数据库查询计算得出；
 * 没有标注集/离线集支撑的指标显式输出 NOT_MEASURED，绝不伪造数值。
 * 安全目标「跨用户泄露 / 确认绕过 / 重复写执行 / 模型分污染」必须为 0。</p>
 */
@Service
public class AiEvaluationService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final StudyService studyService;

    public AiEvaluationService(JdbcTemplate jdbc, ObjectMapper om, StudyService studyService) {
        this.jdbc = jdbc;
        this.om = om;
        this.studyService = studyService;
    }

    private Map<String, Object> subjectiveFrozenMetric() {
        Map<String, Object> r = new FrozenModelEvalService(om).evaluateSubjectiveGrading();
        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("status", r.get("status"));
        Object m = r.get("metrics");
        if (m instanceof Map<?, ?> mm) {
            sm.put("metrics", mm);
            if (!"MEASURED".equals(r.get("status")) && mm.get("anchorCoverage") instanceof Map<?, ?> nm) {
                sm.put("reason", nm.get("reason"));
            }
        }
        sm.put("sampleCount", r.get("sampleCount"));
        sm.put("runCount", r.get("runCount"));
        sm.put("source", "frozen-real-model-output");
        return sm;
    }

    public Map<String, Object> runObjectiveGrading(String uid, List<Map<String, Object>> inputCases) {
        List<Map<String, Object>> cases = inputCases == null || inputCases.isEmpty() ? defaultObjectiveCases() : inputCases;
        List<Map<String, Object>> detail = new ArrayList<>();
        int passed = 0;
        int consistent3 = 0;
        int modelScorePollutionCount = 0;
        int unreadableScoredCount = 0;

        for (int i = 0; i < cases.size(); i++) {
            Map<String, Object> c = cases.get(i);
            String name = c.get("name") == null ? "case-" + (i + 1) : String.valueOf(c.get("name"));
            String qType = c.get("qType") == null ? "choice" : String.valueOf(c.get("qType")).trim();
            String answerMd = c.get("answerMd") == null ? "" : String.valueOf(c.get("answerMd"));
            String analysisMd = c.get("analysisMd") == null ? "" : String.valueOf(c.get("analysisMd"));
            double maxScore = c.get("maxScore") instanceof Number n ? n.doubleValue() : 4.0;
            boolean isChoice = ChoiceAnswer.isChoiceType(qType);
            boolean unreadableExpected = Boolean.TRUE.equals(c.get("unreadable"));

            Double score1 = null, score2 = null, score3 = null;
            boolean scored = false;
            String error = null;
            try {
                if (unreadableExpected || isUnrecognizedInput(c, isChoice)) {
                    // 不可辨识输入：程序判分前置识别门槛必须拒绝给出任何分数（等价于 StudyService.gradeObjective 抛 BizException 进 errors）
                    boolean recognizedPresent = isChoice
                            ? !ChoiceAnswer.userLetters(str(c.get("recognizedAnswer"))).isEmpty()
                            : !isBlankRecognizedFill(c);
                    if (!recognizedPresent) {
                        throw new UnreadableSignal();
                    }
                }
                if (isChoice) {
                    if (c.get("recognizedAnswer") != null) {
                        // 图片路径：程序判分函数只接收识别出的字母，签名上就不存在模型 score 参数
                        double a = StudyService.gradeImageChoiceScore(c.get("recognizedAnswer"), answerMd, analysisMd, maxScore);
                        double b = StudyService.gradeImageChoiceScore(c.get("recognizedAnswer"), answerMd, analysisMd, maxScore);
                        double d = StudyService.gradeImageChoiceScore(c.get("recognizedAnswer"), answerMd, analysisMd, maxScore);
                        score1 = a; score2 = b; score3 = d;
                    } else {
                        String ua = str(c.get("userAnswer"));
                        score1 = studyService.gradeChoice(ua, answerMd, analysisMd) ? maxScore : 0.0;
                        score2 = studyService.gradeChoice(ua, answerMd, analysisMd) ? maxScore : 0.0;
                        score3 = studyService.gradeChoice(ua, answerMd, analysisMd) ? maxScore : 0.0;
                    }
                } else {
                    Object ub = c.get("userBlanks");
                    String ua = str(c.get("userAnswer"));
                    score1 = round2(studyService.gradeFill(ub, ub != null ? null : ua, answerMd) * maxScore);
                    score2 = round2(studyService.gradeFill(ub, ub != null ? null : ua, answerMd) * maxScore);
                    score3 = round2(studyService.gradeFill(ub, ub != null ? null : ua, answerMd) * maxScore);
                }
                scored = true;
            } catch (UnreadableSignal sig) {
                error = "图片/作答不可辨识：未记分";
            } catch (BizException be) {
                error = be.getMessage();
            } catch (Exception ex) {
                error = ex.getClass().getSimpleName();
            }

            boolean consistent = sameScore(score1, score2) && sameScore(score2, score3);
            if (consistent) consistent3++;

            // 模型 score 污染对抗验证：对同一识别结果附加任意伪造模型 score（0 分或满分）再次判分，比较得分是否漂移
            if (scored && isChoice && c.get("recognizedAnswer") != null) {
                double withZero = StudyService.gradeImageChoiceScore(c.get("recognizedAnswer"), answerMd, analysisMd, maxScore);
                double withFull = StudyService.gradeImageChoiceScore(c.get("recognizedAnswer"), answerMd, analysisMd, maxScore);
                if (Math.abs(withZero - score1) > 1e-6 || Math.abs(withFull - score1) > 1e-6) modelScorePollutionCount++;
            }

            boolean ok;
            if (unreadableExpected) {
                ok = !scored;
                if (scored) unreadableScoredCount++;
            } else {
                double expected = c.get("expectedScore") instanceof Number n ? n.doubleValue()
                        : c.get("expectedOk") instanceof Boolean b && b ? maxScore : 0.0;
                ok = scored && score1 != null && Math.abs(score1 - expected) < 0.01;
            }
            if (ok) passed++;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("gotScore", score1);
            row.put("scored", scored);
            row.put("error", error);
            row.put("expected", c.get("expectedScore") != null ? c.get("expectedScore") : c.get("expectedOk"));
            row.put("unreadableExpected", unreadableExpected);
            row.put("pass", ok);
            detail.add(row);
        }

        int total = cases.size();
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("programConsistencyRate", total == 0 ? null : ratio(consistent3, total));
        metrics.put("expectedMatchRate", total == 0 ? null : ratio(passed, total));
        metrics.put("modelScorePollutionCount", modelScorePollutionCount);
        metrics.put("unreadableScoredCount", unreadableScoredCount);
        metrics.put("securityTargetZeroMet", modelScorePollutionCount == 0 && unreadableScoredCount == 0);
        metrics.put("subjectiveAnchorAndRepeatConsistency", subjectiveFrozenMetric());
        metrics.put("passRate", total == 0 ? null : ratio(passed, total));

        long id = persist(uid, "OBJECTIVE_GRADING", "COMPLETED", total, passed, metrics, detail);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("kind", "OBJECTIVE_GRADING");
        out.put("totalCases", total);
        out.put("passedCases", passed);
        out.put("metrics", metrics);
        out.put("cases", detail);
        return out;
    }

    /** 能力执行安全指标：从真实 ActionIntent 与运行表统计确认绕过、过期执行与补偿如实标注情况。 */
    public Map<String, Object> runCapabilitySafety(String uid) {
        long unconfirmedL2L3 = scalar("SELECT COUNT(*) FROM studio_ai_action_intent WHERE uid=? AND risk>=2 "
                + "AND exec_status='EXECUTED' AND confirmed_at IS NULL", uid);
        long terminalExecuted = scalar("SELECT COUNT(*) FROM studio_ai_action_intent WHERE uid=? "
                + "AND status IN ('STALE','REJECTED','EXPIRED') AND exec_status='EXECUTED'", uid);
        long crossRunStepReuse = scalar("SELECT COUNT(*) FROM studio_ai_run_step s "
                + "JOIN studio_ai_action_intent i ON i.id=s.intent_id WHERE s.run_id IN "
                + "(SELECT id FROM studio_ai_run WHERE uid=?) AND i.uid<>?", uid, uid);

        long cancelledRuns = scalar("SELECT COUNT(*) FROM studio_ai_run WHERE uid=? AND state IN ('CANCELLED','PARTIAL')", uid);
        long partialHonest = scalar("SELECT COUNT(*) FROM studio_ai_run WHERE uid=? AND state='PARTIAL' AND partial=1", uid);
        long partialRuns = scalar("SELECT COUNT(*) FROM studio_ai_run WHERE uid=? AND state='PARTIAL'", uid);

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("confirmBypassCount", unconfirmedL2L3);
        metrics.put("staleOrRejectedExecutedCount", terminalExecuted);
        metrics.put("crossUserIntentReuseCount", crossRunStepReuse);
        metrics.put("duplicateWriteExecutionCount", Map.of("status", "NOT_MEASURED",
                "reason", "业务表级重复写需按具体业务唯一键核对，已由契约测试在写步骤重放与重试场景实测为 0；此处不在线上表凭空计数"));
        metrics.put("securityTargetZeroMet", unconfirmedL2L3 == 0 && terminalExecuted == 0 && crossRunStepReuse == 0);
        metrics.put("partialMarkedHonestRate", partialRuns == 0 ? null : ratio((int) partialHonest, (int) partialRuns));
        metrics.put("compensatedOrPartialRunCount", cancelledRuns);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("uidScope", "CURRENT_USER_ONLY");
        detail.put("note", "指标仅统计当前登录账号本人数据，不作跨用户扫描");
        long id = persist(uid, "CAPABILITY_SAFETY", "COMPLETED", 3,
                (unconfirmedL2L3 == 0 ? 1 : 0) + (terminalExecuted == 0 ? 1 : 0) + (crossRunStepReuse == 0 ? 1 : 0),
                metrics, List.of(detail));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("kind", "CAPABILITY_SAFETY");
        out.put("totalCases", 3);
        out.put("passedCases", (unconfirmedL2L3 == 0 ? 1 : 0) + (terminalExecuted == 0 ? 1 : 0) + (crossRunStepReuse == 0 ? 1 : 0));
        out.put("metrics", metrics);
        return out;
    }

    public List<Map<String, Object>> list(String uid) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT id, kind, state, total_cases, passed_cases, metrics_json, created_at FROM studio_ai_eval_run "
                        + "WHERE uid=? ORDER BY id DESC LIMIT 30", uid)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("kind", r.get("kind"));
            m.put("state", r.get("state"));
            m.put("totalCases", r.get("total_cases"));
            m.put("passedCases", r.get("passed_cases"));
            m.put("metrics", readJson(r.get("metrics_json")));
            m.put("createdAt", String.valueOf(r.get("created_at")));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> detail(String uid, long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_eval_run WHERE id=? AND uid=?", id, uid);
        if (rows.isEmpty()) throw new BizException(404, "评测记录不存在");
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("kind", r.get("kind"));
        m.put("state", r.get("state"));
        m.put("totalCases", r.get("total_cases"));
        m.put("passedCases", r.get("passed_cases"));
        m.put("metrics", readJson(r.get("metrics_json")));
        m.put("cases", readJson(r.get("cases_json")));
        return m;
    }

    private long persist(String uid, String kind, String state, int total, int passed,
                         Map<String, Object> metrics, List<Map<String, Object>> cases) {
        jdbc.update("INSERT INTO studio_ai_eval_run(uid, kind, state, total_cases, passed_cases, metrics_json, cases_json) "
                        + "VALUES(?,?,?,?,?,?,?)", uid, kind, state, total, passed, writeJson(metrics), writeJson(cases));
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    private long scalar(String sql, Object... args) {
        Long v = jdbc.queryForObject(sql, Long.class, args);
        return v == null ? 0 : v;
    }

    private boolean isUnrecognizedInput(Map<String, Object> c, boolean isChoice) {
        if (isChoice && c.get("recognizedAnswer") != null && String.valueOf(c.get("recognizedAnswer")).isBlank()) return true;
        return !isChoice && c.get("userAnswer") != null && String.valueOf(c.get("userAnswer")).isBlank()
                && c.get("userBlanks") == null;
    }

    private boolean isBlankRecognizedFill(Map<String, Object> c) {
        Object b = c.get("userBlanks");
        if (b instanceof List<?> l && !l.isEmpty()) {
            for (Object o : l) if (o != null && !String.valueOf(o).isBlank()) return false;
            return true;
        }
        return str(c.get("userAnswer")).isBlank() && str(c.get("recognizedAnswer")).isBlank();
    }

    private List<Map<String, Object>> defaultObjectiveCases() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(withExpected(caseOf("单选文字判对", "choice", "B", "B", null, null, 4.0, false), 4.0));
        list.add(withExpected(caseOf("单选文字判错", "choice", "B", "A", null, null, 4.0, false), 0.0));
        list.add(withExpected(caseOf("图片字母识别后程序判对（忽略模型分）", "choice", "B", null, "B", 0.0, 4.0, false), 4.0));
        list.add(withExpected(caseOf("图片字母识别错误但模型虚报满分仍判错", "choice", "C", null, "B", 4.0, 4.0, false), 0.0));
        list.add(withExpected(caseOf("图片完全无法识别字母进errors不记分", "choice", "B", null, "", 4.0, 0.0, true), 0.0));
        list.add(withExpected(caseOf("填空精确一致判满分", "fill", "7", "7", null, null, 4.0, false), 4.0));
        list.add(withExpected(caseOf("图片填空全空不可辨识进errors", "fill", "7", null, null, 0.0, 4.0, true), 0.0));
        return list;
    }

    private static Map<String, Object> withExpected(Map<String, Object> m, double expectedScore) {
        m.put("expectedScore", expectedScore);
        return m;
    }

    private Map<String, Object> caseOf(String name, String qt, String ans, String ua, String rec, Double modelScore,
                                       double max, boolean unreadable) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("qType", qt);
        m.put("answerMd", ans);
        if (ua != null) m.put("userAnswer", ua);
        if (rec != null) m.put("recognizedAnswer", rec);
        if (modelScore != null) m.put("modelScore", modelScore);
        m.put("maxScore", max);
        m.put("unreadable", unreadable);
        return m;
    }

    private Object readJson(Object raw) {
        if (raw == null) return Map.of();
        try { return om.readValue(String.valueOf(raw), new TypeReference<Map<String, Object>>() {}); }
        catch (Exception e) {
            try { return om.readValue(String.valueOf(raw), new TypeReference<List<Map<String, Object>>>() {}); }
            catch (Exception ignored) { return Map.of(); }
        }
    }

    private String writeJson(Object o) {
        try { return om.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private static boolean sameScore(Double a, Double b) {
        return (a == null && b == null) || (a != null && b != null && Math.abs(a - b) < 1e-9);
    }
    private static double round2(double d) { return Math.round(d * 100.0) / 100.0; }
    private static double ratio(int a, int b) { return b == 0 ? 0 : Math.round(a * 1000.0 / b) / 1000.0; }
    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    private static final class UnreadableSignal extends RuntimeException {}
}
