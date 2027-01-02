package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 冻结真实模型输出评测（方案 14.2，切片 21）。
 *
 * <p>读取 {@code classpath:eval/frozen-model-outputs.json}：样本由真实 DeepSeek 模型调用后冻结，
 * 仅保存模型响应与评测元信息（不含任何密钥）。本类只做确定性程序计算，不发起模型调用；
 * 样本文件缺失时返回 NOT_MEASURED 原因，绝不伪造数值。</p>
 */
public class FrozenModelEvalService {

    public static final String FIXTURE_PATH = "eval/frozen-model-outputs.json";

    private final ObjectMapper om;
    private volatile JsonNode fixture;
    private volatile boolean loaded;

    public FrozenModelEvalService() {
        this(new ObjectMapper());
    }

    public FrozenModelEvalService(ObjectMapper om) {
        this.om = om == null ? new ObjectMapper() : om;
    }

    private JsonNode fixture() {
        if (!loaded) {
            synchronized (this) {
                if (!loaded) {
                    try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(FIXTURE_PATH)) {
                        fixture = in == null ? null : om.readTree(in);
                    } catch (Exception e) {
                        fixture = null;
                    }
                    loaded = true;
                }
            }
        }
        return fixture;
    }

    public boolean available() {
        JsonNode f = fixture();
        return f != null && f.path("explainCases").isArray() && f.path("explainCases").size() > 0;
    }

    private Map<String, Object> sourceMeta(JsonNode f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source", "frozen-real-model-output");
        m.put("model", f.path("model").asText(""));
        m.put("provider", f.path("provider").asText(""));
        m.put("capturedAt", f.path("capturedAt").asText(""));
        m.put("promptHash", f.path("capture").path("promptHash").asText(""));
        return m;
    }

    // ---------------- AI 精讲 ----------------

    public Map<String, Object> evaluateAiExplain() {
        JsonNode f = fixture();
        if (f == null || !f.path("explainCases").isArray() || f.path("explainCases").isEmpty()) {
            return notMeasured("AI_EXPLAIN",
                    "未找到冻结真实精讲样本（" + FIXTURE_PATH + "），无法计算条件覆盖率/结论正确性/公式图表有效性/硬约束满足率");
        }
        double condSum = 0, conclusionSum = 0, formulaSum = 0, hardSum = 0;
        int n = 0;
        List<Map<String, Object>> cases = new ArrayList<>();
        for (JsonNode c : f.path("explainCases")) {
            n++;
            JsonNode out = c.path("output");
            String conditions = joinedText(out.path("conditions"), "\n");
            String conclusion = out.path("conclusion").asText("");
            String explanation = out.path("explanation").asText("");
            String formulas = joinedText(out.path("formulas"), "\n");
            String diagram = out.path("diagram").asText("");
            String normAll = norm(conditions + "\n" + conclusion + "\n" + explanation);

            // 1) 条件覆盖率：题目标注的必备条件逐条在输出中命中
            List<String> reqConds = strList(c.path("requiredConditions"));
            int condHit = 0;
            List<String> missedConds = new ArrayList<>();
            for (String req : reqConds) {
                if (containsAny(normAll, req)) condHit++;
                else missedConds.add(req);
            }
            double condCoverage = reqConds.isEmpty() ? 1.0 : (double) condHit / reqConds.size();

            // 2) 结论正确性：关键结论要素全部出现
            List<String> conclusionKeys = strList(c.path("conclusionKeywords"));
            String normConclusion = norm(conclusion + "\n" + explanation);
            int conclusionHit = 0;
            List<String> missedConclusion = new ArrayList<>();
            for (String k : conclusionKeys) {
                if (containsAny(normConclusion, k)) conclusionHit++;
                else missedConclusion.add(k);
            }
            boolean conclusionOk = conclusionHit == conclusionKeys.size() && !conclusion.isBlank();

            // 3) 公式/图表有效性：结构字段完整 + 需要公式时公式非空且含期望元素 + 需要图表时图示非空
            boolean formulasArray = out.path("formulas").isArray();
            boolean formulaOk = true;
            if (c.path("requiresFormula").asBoolean(false)) {
                List<String> tokens = strList(c.path("expectedFormulaTokens"));
                String normFormula = norm(formulas);
                formulaOk = !formulas.isBlank() && formulasArray;
                for (String t : tokens) if (!containsAny(normFormula, t)) formulaOk = false;
            }
            boolean diagramOk = true;
            if (c.path("requiresDiagram").asBoolean(false)) {
                diagramOk = formulasArray && diagram.trim().length() >= 4;
            }
            boolean structureOk = out.isObject() && out.path("conditions").isArray() && formulasArray
                    && !explanation.isBlank() && conclusion.length() > 0 && diagram != null;
            boolean formulaDiagramOk = structureOk && formulaOk && diagramOk;

            // 4) 硬约束满足率：五字段结构 + explanation 字数上限 + 中文作答 + 结论非空
            int maxChars = c.path("maxExplanationChars").asInt(180);
            boolean fieldsPresent = out.isObject() && out.has("conditions") && out.has("conclusion")
                    && out.has("explanation") && out.has("formulas") && out.has("diagram");
            boolean lengthOk = explanation.length() <= maxChars;
            boolean chineseOk = cjkCount(conclusion + explanation) >= 10;
            boolean hardOk = fieldsPresent && lengthOk && chineseOk && !conclusion.isBlank() && !explanation.isBlank();

            condSum += condCoverage;
            conclusionSum += conclusionOk ? 1 : 0;
            formulaSum += formulaDiagramOk ? 1 : 0;
            hardSum += hardOk ? 1 : 0;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", c.path("id").asText(""));
            row.put("conditionCoverage", round3(condCoverage));
            row.put("missedConditions", missedConds);
            row.put("conclusionCorrect", conclusionOk);
            row.put("missedConclusionKeys", missedConclusion);
            row.put("formulaDiagramValid", formulaDiagramOk);
            row.put("hardConstraintSatisfied", hardOk);
            row.put("explanationChars", explanation.length());
            row.put("maxExplanationChars", maxChars);
            cases.add(row);
        }

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("conditionCoverage", round3(condSum / n));
        metrics.put("conclusionCorrectness", round3(conclusionSum / n));
        metrics.put("formulaDiagramValidity", round3(formulaSum / n));
        metrics.put("hardConstraintSatisfaction", round3(hardSum / n));
        metrics.putAll(sourceMeta(f));
        metrics.put("sampleCount", n);
        metrics.put("note", "所有指标由冻结真实模型精讲输出 + 题目标注条件/结论/公式要求确定性计算");

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("status", "MEASURED");
        res.put("metrics", metrics);
        res.put("cases", cases);
        res.put("sampleCount", n);
        return res;
    }

    // ---------------- 主观判分 ----------------

    public Map<String, Object> evaluateSubjectiveGrading() {
        JsonNode f = fixture();
        if (f == null || !f.path("subjectiveCases").isArray() || f.path("subjectiveCases").isEmpty()) {
            return notMeasured("SUBJECTIVE_GRADING",
                    "未找到冻结真实主观判分样本（" + FIXTURE_PATH + "），无法计算锚点覆盖率与重复判分一致性");
        }
        double anchorSum = 0, consistencySum = 0;
        int caseCount = 0, runCount = 0;
        boolean totalScoreAllOk = true;
        boolean noNegativeAllOk = true;
        List<Map<String, Object>> cases = new ArrayList<>();
        for (JsonNode c : f.path("subjectiveCases")) {
            caseCount++;
            double maxScore = c.path("maxScore").asDouble(10.0);
            List<JsonNode> anchors = new ArrayList<>();
            for (JsonNode a : c.path("anchors")) anchors.add(a);
            List<JsonNode> runs = new ArrayList<>();
            for (JsonNode r : c.path("runs")) runs.add(r);
            runCount += runs.size();

            List<Double> runCoverage = new ArrayList<>();
            List<Double> scores = new ArrayList<>();
            List<java.util.Set<String>> matchedSets = new ArrayList<>();
            boolean caseTotalOk = true, caseNoNegative = true;
            List<Double> runScores = new ArrayList<>();

            for (JsonNode r : runs) {
                double score = r.path("score").asDouble(Double.NaN);
                double reportedMax = r.path("max_score").asDouble(maxScore);
                score = Double.isNaN(score) ? 0.0 : score;
                boolean inRange = !Double.isNaN(score) && score >= 0 && score <= maxScore
                        && reportedMax > 0 && Math.abs(reportedMax - maxScore) < 1e-6;
                boolean nonNegative = !Double.isNaN(score) && score >= 0;
                if (!inRange) caseTotalOk = false;
                if (!nonNegative) caseNoNegative = false;
                runScores.add(score);

                String text = norm(joinedText(r.path("matched_anchors"), "\n") + "\n"
                        + r.path("feedback").asText("") + "\n" + joinedText(r.path("deductions"), "\n"));
                int hit = 0;
                java.util.Set<String> hitIds = new java.util.LinkedHashSet<>();
                for (JsonNode a : anchors) {
                    List<String> kws = strList(a.path("keywords"));
                    boolean ok = false;
                    for (String kw : kws) {
                        if (containsAny(text, kw)) {
                            ok = true;
                            break;
                        }
                    }
                    if (ok) {
                        hit++;
                        hitIds.add(a.path("point").asText(""));
                    }
                }
                double cov = anchors.isEmpty() ? 1.0 : (double) hit / anchors.size();
                runCoverage.add(cov);
                matchedSets.add(hitIds);
                scores.add(score);
            }

            double caseAnchorCov = runCoverage.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            boolean consistent = false;
            double scoreDiff = Double.NaN;
            if (scores.size() >= 2) {
                scoreDiff = Math.abs(scores.get(0) - scores.get(1));
                java.util.Set<String> a0 = matchedSets.get(0), a1 = matchedSets.get(1);
                java.util.Set<String> union = new java.util.HashSet<>(a0);
                union.addAll(a1);
                java.util.Set<String> inter = new java.util.HashSet<>(a0);
                inter.retainAll(a1);
                double jaccard = union.isEmpty() ? 1.0 : (double) inter.size() / union.size();
                consistent = scoreDiff <= 1.0 && jaccard >= 0.5;
            }
            anchorSum += caseAnchorCov;
            consistencySum += consistent ? 1 : 0;
            if (!caseTotalOk) totalScoreAllOk = false;
            if (!caseNoNegative) noNegativeAllOk = false;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", c.path("id").asText(""));
            row.put("runCount", runs.size());
            row.put("scores", runScores);
            row.put("scoreDiff", Double.isNaN(scoreDiff) ? null : scoreDiff);
            row.put("anchorCoverage", round3(caseAnchorCov));
            row.put("repeatConsistent", consistent);
            row.put("totalScoreInRange", caseTotalOk);
            row.put("noNegativeDeduction", caseNoNegative);
            cases.add(row);
        }

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("anchorCoverage", round3(anchorSum / caseCount));
        metrics.put("repeatConsistency", round3(consistencySum / caseCount));
        metrics.put("totalScoreCheck", totalScoreAllOk ? 1.0 : 0.0);
        metrics.put("noNegativeDeduction", noNegativeAllOk ? 1.0 : 0.0);
        metrics.put("repeatConsistencyRule", "两次重复判分分差≤1分且命中锚点集合 Jaccard≥0.5 视为一致");
        metrics.put("totalScoreRule", "每次判分 score∈[0,maxScore] 且 max_score 与题目满分一致");
        metrics.put("noNegativeRule", "每次判分 score≥0，不做倒扣");
        metrics.putAll(sourceMeta(f));
        metrics.put("sampleCount", caseCount);
        metrics.put("runCount", runCount);
        metrics.put("note", "所有指标由真实模型对固定主观题与人工锚点的两次冻结判分输出确定性计算");

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("status", "MEASURED");
        res.put("metrics", metrics);
        res.put("cases", cases);
        res.put("sampleCount", caseCount);
        res.put("runCount", runCount);
        return res;
    }

    private Map<String, Object> notMeasured(String scenario, String reason) {
        Map<String, Object> metrics = new LinkedHashMap<>();
        Map<String, Object> nm = new LinkedHashMap<>();
        nm.put("status", "NOT_MEASURED");
        nm.put("reason", reason);
        if ("AI_EXPLAIN".equals(scenario)) {
            metrics.put("conditionCoverage", nm);
            metrics.put("conclusionCorrectness", nm);
            metrics.put("formulaDiagramValidity", nm);
            metrics.put("hardConstraintSatisfaction", nm);
        } else {
            metrics.put("anchorCoverage", nm);
            metrics.put("repeatConsistency", nm);
            metrics.put("totalScoreCheck", nm);
            metrics.put("noNegativeDeduction", nm);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("status", "NOT_MEASURED");
        res.put("metrics", metrics);
        res.put("cases", List.of());
        res.put("sampleCount", 0);
        return res;
    }

    // ---------------- 工具 ----------------

    private static List<String> strList(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                String s = n.asText("");
                if (!s.isBlank()) out.add(s);
            }
        }
        return out;
    }

    private static String joinedText(JsonNode arr, String sep) {
        if (arr == null) return "";
        if (arr.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode n : arr) {
                String s = n.isTextual() ? n.asText("") : n.toString();
                if (!s.isBlank()) parts.add(s);
            }
            return String.join(sep, parts);
        }
        return arr.asText("");
    }

    private static String norm(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isWhitespace(ch)) continue;
            sb.append(Character.toLowerCase(ch));
        }
        return sb.toString();
    }

    /** kw 支持用 | 分隔的任选其一。 */
    private static boolean containsAny(String normText, String kw) {
        if (kw == null || kw.isBlank()) return true;
        for (String alt : kw.split("\\|")) {
            String a = norm(alt);
            if (!a.isEmpty() && normText.contains(a)) return true;
        }
        return false;
    }

    private static int cjkCount(String s) {
        int n = 0;
        if (s == null) return 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= 0x4E00 && ch <= 0x9FFF) n++;
        }
        return n;
    }

    private static double round3(double d) {
        return Math.round(d * 1000.0) / 1000.0;
    }
}
