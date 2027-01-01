package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 判卷追踪与主观题一致性核验（方案 10.3、14.1，切片 4）。
 *
 * <p>职责边界：
 * - 只记录判分过程事实与执行可选的多次一致性自检，不重写选择/填空程序判分算法；
 * - 客观题 ai_raw_score 仅存档模型返回值用于对比审计，final_score 永远来自程序判分结果；
 * - 主观题每次模型采样都经过 AiService.gradeSubjective 的 [0,max] 截断与评分点合计约束；
 *   多次自检取中位数（抗单次离群）并再次做 [0,max] 截断（禁止倒扣与超满分），离散超限标 DIVERGENT 提示人工复核；
 * - 追踪表写入异常绝不反噬判卷主流程（调用方 safeRecord 吞异常）。</p>
 */
@Service
public class GradingTraceService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;

    public GradingTraceService(JdbcTemplate jdbc, ObjectMapper om) {
        this.jdbc = jdbc;
        this.om = om;
    }

    public static String snapshotHash(long questionId, long qrev, String qType, Object maxScore,
                                      String stemMd, String answerMd, String analysisMd) {
        String canonical = questionId + "|" + qrev + "|" + (qType == null ? "" : qType) + "|"
                + (maxScore == null ? "" : maxScore.toString()) + "|"
                + (stemMd == null ? "" : stemMd) + "|" + (answerMd == null ? "" : answerMd) + "|"
                + (analysisMd == null ? "" : analysisMd);
        return EmbeddingService.sha256(canonical);
    }

    public static String snapshotHash(Question q) {
        if (q == null) return snapshotHash(0, 0, "", "", "", "", "");
        return snapshotHash(q.getId() == null ? 0 : q.getId(), q.getQrev() == null ? 1 : q.getQrev(),
                q.getQType(), q.getMaxScore(), q.getStemMd(), q.getAnswerMd(), q.getAnalysisMd());
    }

    /** 从批次条目快照列计算 hash（与判卷当时看到的题目内容对齐）。 */
    public static String snapshotHashFromItem(Map<String, Object> it, long qid) {
        return snapshotHash(qid, 0, str(it.get("q_type")), it.get("max_score"),
                str(it.get("stem_md")), str(it.get("answer_md")), null);
    }

    public void record(String traceId, String uid, long questionId, Long sessionId, long qrev,
                       String snapshotHash, String gradingKind, Map<String, Object> review,
                       Double finalScore, String scoreSource, String consistency,
                       List<Double> checkScores, String outcome, String errorMsg) {
        try {
            Map<String, Object> r = review == null ? Map.of() : review;
            Double aiRaw = r.get("score") instanceof Number n ? n.doubleValue() : null;
            // 客观题：模型原始分只取 gradeDrillImages 存档的 modelRawScore，绝不用程序分冒充
            if (gradingKind != null && !gradingKind.startsWith("SUBJECTIVE")) aiRaw = null;
            if (r.get("modelRawScore") instanceof Number mn) aiRaw = mn.doubleValue();
            if (r.get("rawModelScore") instanceof Number rn) aiRaw = rn.doubleValue();
            String recognized = r.get("recognizedAnswer") != null ? String.valueOf(r.get("recognizedAnswer"))
                    : r.get("recognizedFill") instanceof List<?> fl ? String.join(" / ", fl.stream().map(String::valueOf).toList()) : "";
            Object pv = r.get("promptVersionId");
            jdbc.update("INSERT INTO studio_ai_grade_trace(trace_id, uid, question_id, session_id, question_qrev, "
                            + "question_snapshot_hash, grading_kind, model, provider, prompt_slot, prompt_version_id, temperature, "
                            + "knowledge_used, max_score, ai_recognized, ai_raw_score, final_score, score_source, consistency, "
                            + "check_scores_json, outcome, error_msg) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    traceId, uid, questionId, sessionId, qrev, snapshotHash, gradingKind,
                    str(r.get("model")), str(r.get("provider")), str(r.get("promptSlot")),
                    pv instanceof Number pn ? pn.longValue() : null,
                    r.get("temperature") instanceof Number tn ? tn.doubleValue() : 0.0,
                    Boolean.TRUE.equals(r.get("knowledgeUsed")) ? 1 : 0,
                    r.get("maxScore") instanceof Number mn ? mn.doubleValue() : null,
                    cut(recognized, 500), aiRaw, finalScore, str(scoreSource),
                    consistency == null ? "SINGLE" : consistency,
                    checkScores == null ? null : json(checkScores), outcome, cut(errorMsg, 500));
        } catch (Exception ignored) {
            // 追踪失败不阻塞判分
        }
    }

    /** 判卷中 AI 调用同步写入统一模型台账（purpose=GRADE），与客观题程序分隔离。 */
    public void recordLedger(String traceId, String uid, String stepId, String model, String promptKey,
                             Object promptVersionId, boolean visionUsed, boolean knowledgeUsed,
                             String outcome, String errorCategory, long latencyMs) {
        try {
            jdbc.update("INSERT INTO studio_ai_model_call_ledger(trace_id, run_id, step_id, uid, purpose, model, "
                            + "required_capabilities, privacy_class, prompt_key, prompt_version_id, "
                            + "finish_reason, error_category, outcome, latency_ms, vision_used) "
                            + "VALUES(?,NULL,?,?,'GRADE',?,?,?,?,?,?,?,?,?,?)",
                    traceId, stepId, uid, model, knowledgeUsed ? "TEXT,VISION,KB" : visionUsed ? "TEXT,VISION" : "TEXT,JSON",
                    "PRIVATE", promptKey, promptVersionId instanceof Number n ? n.longValue() : null,
                    "OK".equals(outcome) ? "stop" : null, errorCategory, outcome, (int) Math.max(0, latencyMs),
                    visionUsed ? 1 : 0);
        } catch (Exception ignored) { }
    }

    /**
     * 主观题多次一致性自检：复用 AiService.gradeSubjective（同一单题判分方法，绝不平行重写判分）。
     * checks&lt;=1 时仅做单次判分并附 consistency=SINGLE；2~3 次时取中位数并做 [0,max] 校验。
     */
    public Map<String, Object> gradeSubjectiveChecked(AiService aiService, Question q, String text,
                                                      boolean english, List<String> images, int checks) {
        double defaultMax = q != null && q.getMaxScore() != null ? q.getMaxScore().doubleValue() : 10.0;
        return gradeSubjectiveChecked(aiService, q, text, english, images, checks, defaultMax);
    }

    /**
     * @param effectiveMaxScore 当前作答批次条目的满分（视图/批次可覆盖题目默认满分），截断与容差均以它为准
     */
    public Map<String, Object> gradeSubjectiveChecked(AiService aiService, Question q, String text,
                                                      boolean english, List<String> images, int checks,
                                                      double effectiveMaxScore) {
        int n = Math.max(1, Math.min(3, checks));
        double max = effectiveMaxScore > 0 ? effectiveMaxScore
                : (q != null && q.getMaxScore() != null ? q.getMaxScore().doubleValue() : 10.0);
        if (n == 1) {
            Map<String, Object> r = new LinkedHashMap<>(aiService.gradeSubjective(q, text, english, images));
            double score = Math.max(0.0, Math.min(max, r.get("score") instanceof Number sn ? sn.doubleValue() : 0.0));
            r.put("score", score);
            r.put("maxScore", max);
            r.put("consistency", "SINGLE");
            r.put("checkScores", List.of(score));
            return r;
        }
        List<Double> scores = new ArrayList<>();
        Map<String, Object> last = null;
        for (int i = 0; i < n; i++) {
            Map<String, Object> r = aiService.gradeSubjective(q, text, english, images);
            last = r;
            double s = r.get("score") instanceof Number sn ? sn.doubleValue() : 0.0;
            scores.add(s);
        }
        List<Double> sorted = new ArrayList<>(scores);
        Collections.sort(sorted);
        double median = sorted.get(sorted.size() / 2);
        // 禁止倒扣与总分上限二次硬校验（即便中位数计算异常也锁死在 [0,max]）
        double finalScore = Math.max(0.0, Math.min(max, Math.round(median * 100.0) / 100.0));
        double spread = sorted.get(sorted.size() - 1) - sorted.get(0);
        double tol = Math.max(0.5, max * 0.1);
        boolean consistent = spread <= tol + 1e-6;

        Map<String, Object> out = new LinkedHashMap<>(last == null ? Map.of() : last);
        out.put("maxScore", max);
        out.put("rawModelScore", last.get("score"));
        out.put("score", finalScore);
        out.put("isOk", finalScore >= max - 0.0001);
        out.put("consistency", consistent ? "CONSISTENT" : "DIVERGENT");
        out.put("checkScores", scores);
        out.put("consistencySpread", Math.round(spread * 100.0) / 100.0);
        out.put("needsManualReview", !consistent);
        if (!consistent) {
            String prevComment = out.get("comment") == null ? "" : String.valueOf(out.get("comment"));
            out.put("comment", (prevComment + "\n\n【一致性自检提示】同一作答 " + n + " 次判分结果存在差异（"
                    + scores + "），已取中位数 " + finalScore + "/" + max + "，建议人工核定确认。").trim());
        }
        return out;
    }

    private String json(Object o) {
        try { return om.writeValueAsString(o); } catch (Exception e) { return "[]"; }
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static String cut(String s, int n) { return s == null ? "" : s.length() <= n ? s : s.substring(0, n); }
}
