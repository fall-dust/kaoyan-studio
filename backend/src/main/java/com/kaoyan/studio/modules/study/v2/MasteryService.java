package com.kaoyan.studio.modules.study.v2;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.ai.v2.AuditRedactor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 证据化薄弱点诊断与可更新学习状态（方案 10.2，切片 4）。
 *
 * <p>硬边界：
 * 1. 掌握度与状态完全由程序按作答证据计算（session_item 判分事实），AI 只写解释 ai_summary，
 *    绝不覆盖 mastery_score / status；
 * 2. 证据不足（判分次数 &lt; 3 或去重题数 &lt; 2）一律输出 status=INSUFFICIENT、masteryScore=null
 *    （不强行给精确掌握度），但仍附全部真实证据供查看；
 * 3. 画像不是永久标签：每次重算按当前作答重新计算并 UPSERT，prev_mastery_score 记录上次值，
 *    支持周期复评 delta；
 * 4. AI 解释里引用的 citedQuestionIds 必须落在该知识点真实证据 questionId 白名单内，
 *    编造的引用被程序剔除并计入 droppedCitations。</p>
 */
@Service
public class MasteryService {

    public static final int MIN_ATTEMPTS = 3;
    public static final int MIN_QUESTIONS = 2;
    private static final int MAX_EVIDENCE_STORED = 20;

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;

    public MasteryService(JdbcTemplate jdbc, ObjectMapper om) {
        this.jdbc = jdbc;
        this.om = om;
    }

    /** 读取库中已保存的学习状态（不自动重算；按薄弱优先排序）。 */
    public List<Map<String, Object>> listStates(String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_ai_mastery_state WHERE uid=? ORDER BY chapter_name", uid);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(view(r));
        out.sort(STATE_ORDER);
        return out;
    }

    /**
     * 按本人已判分作答重算全部知识点学习状态并落库（可更新学习状态的事实入口）。
     * 返回排序后的完整列表（每项含 evidence 数组）。
     */
    @Transactional
    public List<Map<String, Object>> recomputeAndSave(String uid) {
        List<Map<String, Object>> raw = jdbc.queryForList(
                "SELECT i.id AS item_id, i.session_id, i.question_id, i.got_score, i.max_score, i.is_ok, i.judged_at, "
                        + "i.q_type, q.chapter_name, q.subject_code, q.stem_md "
                        + "FROM studio_study_session_item i "
                        + "JOIN studio_study_session s ON s.id=i.session_id "
                        + "JOIN studio_question q ON q.id=i.question_id "
                        + "WHERE s.uid=? AND i.got_score IS NOT NULL AND i.judged_at IS NOT NULL "
                        + "ORDER BY i.judged_at ASC, i.id ASC", uid);

        Map<String, List<Map<String, Object>>> groups = new TreeMap<>();
        for (Map<String, Object> r : raw) {
            groups.computeIfAbsent(kpKey(r.get("subject_code"), r.get("chapter_name")), k -> new ArrayList<>()).add(r);
        }

        List<String> seenKp = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : groups.entrySet()) {
            String kp = e.getKey();
            seenKp.add(kp);
            List<Map<String, Object>> all = e.getValue();
            Map<String, Object> first = all.get(0);
            String subject = str(first.get("subject_code"));
            String chapter = chapterOf(first.get("chapter_name"));

            int attempts = all.size();
            Set<Long> distinctQ = all.stream().map(r -> lnum(r.get("question_id"))).collect(Collectors.toSet());
            int qCount = distinctQ.size();
            int correct = (int) all.stream().filter(r -> inum(r.get("is_ok")) == 1).count();

            // 近 20 条证据：按时间先后线性加权（最新权重 2.0，最旧权重 1.0），公式确定可解释
            List<Map<String, Object>> recent = all.size() > MAX_EVIDENCE_STORED
                    ? all.subList(all.size() - MAX_EVIDENCE_STORED, all.size()) : all;
            double wSum = 0;
            double rSum = 0;
            for (int i = 0; i < recent.size(); i++) {
                Map<String, Object> it = recent.get(i);
                double max = dec(it.get("max_score"), 1.0);
                double got = dec(it.get("got_score"), 0.0);
                double ratio = max > 0 ? Math.max(0, Math.min(1, got / max)) : 0;
                double w = recent.size() == 1 ? 1.0 : 1.0 + 1.0 * i / (recent.size() - 1);
                wSum += w;
                rSum += ratio * w;
            }
            double avgRatio = wSum > 0 ? rSum / wSum : 0.0;

            boolean enough = attempts >= MIN_ATTEMPTS && qCount >= MIN_QUESTIONS;
            Double mastery = enough ? round2(avgRatio * 100) : null;
            String status = !enough ? "INSUFFICIENT"
                    : mastery < 60 ? "WEAK" : mastery < 85 ? "STEADY" : "MASTERED";
            String confidence = !enough ? "LOW" : (attempts >= 10 && qCount >= 5) ? "HIGH" : attempts >= 5 ? "MEDIUM" : "LOW";

            List<Map<String, Object>> evOut = new ArrayList<>();
            // evidence_json 按最新在前保存，方便用户查看最近作答
            for (int i = recent.size() - 1; i >= 0; i--) {
                Map<String, Object> it = recent.get(i);
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("questionId", lnum(it.get("question_id")));
                ev.put("sessionId", lnum(it.get("session_id")));
                ev.put("itemId", lnum(it.get("item_id")));
                ev.put("got", round2(dec(it.get("got_score"), 0)));
                ev.put("max", round2(dec(it.get("max_score"), 0)));
                ev.put("isOk", inum(it.get("is_ok")));
                ev.put("judgedAt", str(it.get("judged_at")));
                ev.put("qType", str(it.get("q_type")));
                ev.put("stemBrief", brief(it.get("stem_md"), 60));
                evOut.add(ev);
            }

            Map<String, Object> old = one("SELECT id, mastery_score, ai_summary FROM studio_ai_mastery_state WHERE uid=? AND kp_key=?", uid, kp);
            BigDecimal avgBd = BigDecimal.valueOf(avgRatio).setScale(4, RoundingMode.HALF_UP);
            BigDecimal mBd = mastery == null ? null : BigDecimal.valueOf(mastery);
            if (old == null) {
                jdbc.update("INSERT INTO studio_ai_mastery_state(uid, kp_key, subject_code, chapter_name, attempts, question_count, "
                                + "correct_cnt, avg_score_ratio, mastery_score, prev_mastery_score, status, confidence, evidence_json, "
                                + "version, last_review_at) VALUES(?,?,?,?,?,?,?,?,?,NULL,?,?,?,1,NOW(3))",
                        uid, kp, subject, chapter, attempts, qCount, correct, avgBd, mBd, status, confidence, json(evOut));
            } else {
                jdbc.update("UPDATE studio_ai_mastery_state SET subject_code=?, chapter_name=?, attempts=?, question_count=?, correct_cnt=?, "
                                + "avg_score_ratio=?, mastery_score=?, prev_mastery_score=?, status=?, confidence=?, evidence_json=?, "
                                + "version=version+1, last_review_at=NOW(3) WHERE id=?",
                        subject, chapter, attempts, qCount, correct, avgBd, mBd, old.get("mastery_score"),
                        status, confidence, json(evOut), lnum(old.get("id")));
            }
        }

        // 曾经判分过、后来作答被删除的知识点：保留行但标证据不足（不残留旧掌握结论）
        List<Map<String, Object>> existing = jdbc.queryForList("SELECT kp_key FROM studio_ai_mastery_state WHERE uid=?", uid);
        for (Map<String, Object> ex : existing) {
            String kp = str(ex.get("kp_key"));
            if (!groups.containsKey(kp)) {
                jdbc.update("UPDATE studio_ai_mastery_state SET attempts=0, question_count=0, correct_cnt=0, avg_score_ratio=NULL, "
                        + "mastery_score=NULL, prev_mastery_score=mastery_score, status='INSUFFICIENT', confidence='LOW', "
                        + "evidence_json=JSON_ARRAY(), version=version+1, last_review_at=NOW(3) WHERE uid=? AND kp_key=?", uid, kp);
            }
        }
        return listStates(uid);
    }

    /** 周期复评：重算后给出相对上次掌握度的 delta 与状态变化说明。 */
    public Map<String, Object> review(String uid) {
        List<Map<String, Object>> current = recomputeAndSave(uid);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> s : current) {
            Map<String, Object> m = new LinkedHashMap<>(s);
            Double cur = s.get("masteryScore") instanceof Number n ? n.doubleValue() : null;
            Double prev = s.get("prevMasteryScore") instanceof Number n ? n.doubleValue() : null;
            m.put("delta", cur != null && prev != null ? round2(cur - prev) : null);
            m.put("assessmentNote", cur == null
                    ? "证据仍不足（至少 " + MIN_ATTEMPTS + " 次判分且覆盖 " + MIN_QUESTIONS + " 道题才可给出掌握度），继续积累作答证据"
                    : prev == null ? "首次形成有效掌握度评估" : "较上次复评变化 " + signed(round2(cur - prev)) + " 分");
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reviewedAt", new java.sql.Timestamp(System.currentTimeMillis()).toString());
        out.put("items", items);
        out.put("weakCount", items.stream().filter(i -> "WEAK".equals(i.get("status"))).count());
        out.put("insufficientCount", items.stream().filter(i -> "INSUFFICIENT".equals(i.get("status"))).count());
        return out;
    }

    /**
     * 在程序学习状态之上生成 AI 诊断解释。AI 失败不影响程序状态返回；
     * AI 引用的题目 id 逐一比对真实证据白名单，幻觉引用剔除。
     */
    public Map<String, Object> diagnoseWithAi(String uid, Collection<String> kpFilter, AiModelGateway gateway) {
        List<Map<String, Object>> states = recomputeAndSave(uid);
        List<Map<String, Object>> selected = new ArrayList<>();
        for (Map<String, Object> s : states) {
            if (kpFilter != null && !kpFilter.isEmpty() && !kpFilter.contains(s.get("kpKey"))) continue;
            selected.add(s);
        }
        Map<String, Map<String, Object>> byKp = selected.stream()
                .collect(Collectors.toMap(s -> str(s.get("kpKey")), s -> s, (a, b) -> a, LinkedHashMap::new));

        Map<String, Map<String, Object>> aiByKp = new HashMap<>();
        int dropped = 0;
        String aiError = null;
        boolean aiOk = false;

        if (gateway != null && !selected.isEmpty()) {
            try {
                StringBuilder sys = new StringBuilder();
                sys.append("你是考研学习诊断助手。只能基于给定作答证据解释薄弱表现与下一步建议。")
                        .append("不得编造未给出的题目 ID，不得自行发明掌握度分数或修改给定 status。")
                        .append("只输出严格 JSON：{\"items\":[{\"kpKey\":\"...\",\"summary\":\"...\",\"citedQuestionIds\":[数字]}]}。");
                StringBuilder user = new StringBuilder("以下知识点程序状态与证据：\n");
                for (Map<String, Object> s : selected) {
                    user.append("- kpKey=").append(s.get("kpKey"))
                            .append(" status=").append(s.get("status"))
                            .append(" attempts=").append(s.get("attempts"))
                            .append(" avgRatio=").append(s.get("avgScoreRatio"))
                            .append(" mastery=").append(s.get("masteryScore"))
                            .append(" 证据题ID=").append(evQuestionIds(s))
                            .append('\n');
                }
                AiModelGateway.ModelCallResult res = gateway.call(new AiModelGateway.ModelCallRequest(
                        UUID.randomUUID().toString(), null, "mastery-diagnose", uid, "COPILOT", null,
                        List.of("JSON", "TEXT"), "PRIVATE", "mastery_diagnose", null, null,
                        2000, 60000, 0, null, null, "mastery-diag-" + uid + "-" + UUID.randomUUID(),
                        sys.toString(), user.toString(), List.of()));
                Map<String, Object> parsed = parseJson(res.content());
                Object arr = parsed == null ? null : parsed.get("items");
                if (arr instanceof List<?> list) {
                    aiOk = true;
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        String kp = String.valueOf(m.get("kpKey"));
                        Map<String, Object> state = byKp.get(kp);
                        if (state == null) continue;
                        Set<Long> allowedIds = new java.util.HashSet<>();
                        for (Map<String, Object> ev : castList(state.get("evidence"))) allowedIds.add(lnum(ev.get("questionId")));
                        List<Long> cited = new ArrayList<>();
                        Object cq = m.get("citedQuestionIds");
                        if (cq instanceof List<?> cl) {
                            for (Object x : cl) {
                                try {
                                    long id = Long.parseLong(String.valueOf(x).trim());
                                    if (allowedIds.contains(id)) { if (!cited.contains(id)) cited.add(id); }
                                    else dropped++;
                                } catch (Exception ex) {
                                    dropped++;
                                }
                            }
                        }
                        String summary = m.get("summary") == null ? "" : AuditRedactor.redactText(String.valueOf(m.get("summary"))).trim();
                        if (summary.isEmpty()) continue;
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("summary", summary.length() > 600 ? summary.substring(0, 600) : summary);
                        item.put("citedQuestionIds", cited);
                        aiByKp.put(kp, item);
                    }
                } else {
                    aiError = "AI 诊断返回缺少 items 数组，已仅返回程序学习状态";
                }
            } catch (Exception e) {
                aiError = AuditRedactor.redactText(e.getMessage() == null ? "AI 诊断调用失败" : e.getMessage());
            }
        }

        // 持久化核验后的 AI 解释（只写 ai_summary，不动 mastery_score / status）
        for (Map.Entry<String, Map<String, Object>> en : aiByKp.entrySet()) {
            Map<String, Object> v = en.getValue();
            jdbc.update("UPDATE studio_ai_mastery_state SET ai_summary=?, ai_summary_at=NOW(3) WHERE uid=? AND kp_key=?",
                    v.get("summary"), uid, en.getKey());
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : selected) {
            Map<String, Object> m = new LinkedHashMap<>(s);
            Map<String, Object> ai = aiByKp.get(str(s.get("kpKey")));
            m.put("aiSummary", ai == null ? s.get("aiSummary") : ai.get("summary"));
            m.put("citedQuestionIds", ai == null ? List.of() : ai.get("citedQuestionIds"));
            out.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("aiDiagnosed", aiOk);
        result.put("aiError", aiError);
        result.put("droppedCitations", dropped);
        result.put("items", out);
        result.put("uncertaintyNote", "掌握度与薄弱状态由程序按作答证据计算；标注「证据不足」的知识点不给出精确掌握度。");
        return result;
    }

    static String kpKey(Object subject, Object chapter) {
        String sub = subject == null ? "" : String.valueOf(subject).trim();
        return (sub.isEmpty() ? "general" : sub) + ":" + chapterOf(chapter);
    }

    static String chapterOf(Object chapter) {
        String c = chapter == null ? "" : String.valueOf(chapter).trim();
        return c.isEmpty() ? "综合" : c;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kpKey", str(r.get("kp_key")));
        m.put("subjectCode", str(r.get("subject_code")));
        m.put("chapterName", str(r.get("chapter_name")));
        m.put("attempts", inum(r.get("attempts")));
        m.put("questionCount", inum(r.get("question_count")));
        m.put("correctCnt", inum(r.get("correct_cnt")));
        m.put("avgScoreRatio", r.get("avg_score_ratio") == null ? null : round2(dec(r.get("avg_score_ratio"), 0)));
        m.put("masteryScore", r.get("mastery_score") == null ? null : dec(r.get("mastery_score"), 0));
        m.put("prevMasteryScore", r.get("prev_mastery_score") == null ? null : dec(r.get("prev_mastery_score"), 0));
        m.put("status", str(r.get("status")));
        m.put("statusLabel", switch (str(r.get("status"))) {
            case "WEAK" -> "薄弱";
            case "STEADY" -> "基本稳定";
            case "MASTERED" -> "较熟练";
            default -> "证据不足（不确定）";
        });
        m.put("confidence", str(r.get("confidence")));
        m.put("evidence", castList(parseList(r.get("evidence_json"))));
        m.put("aiSummary", r.get("ai_summary"));
        m.put("version", lnum(r.get("version")));
        m.put("lastReviewAt", str(r.get("last_review_at")));
        return m;
    }

    private List<Long> evQuestionIds(Map<String, Object> s) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> ev : castList(s.get("evidence"))) ids.add(lnum(ev.get("questionId")));
        return ids;
    }

    private static final Comparator<Map<String, Object>> STATE_ORDER = (a, b) -> {
        Map<String, Integer> rank = Map.of("WEAK", 0, "INSUFFICIENT", 1, "STEADY", 2, "MASTERED", 3);
        int c = Integer.compare(rank.getOrDefault(str(a.get("status")), 9), rank.getOrDefault(str(b.get("status")), 9));
        if (c != 0) return c;
        if ("WEAK".equals(a.get("status"))) {
            double av = a.get("masteryScore") instanceof Number n ? n.doubleValue() : 0;
            double bv = b.get("masteryScore") instanceof Number n ? n.doubleValue() : 0;
            return Double.compare(av, bv);
        }
        return str(a.get("chapterName")).compareTo(str(b.get("chapterName")));
    };

    private Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> l = jdbc.queryForList(sql, args);
        return l.isEmpty() ? null : l.get(0);
    }

    private Map<String, Object> parseJson(String text) {
        if (text == null) return null;
        String t = text.trim().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
        try { return om.readValue(t, new TypeReference<>() {}); } catch (Exception e) { return null; }
    }

    private Object parseList(Object raw) {
        if (raw == null) return List.of();
        try { return om.readValue(String.valueOf(raw), new TypeReference<List<Map<String, Object>>>() {}); }
        catch (Exception e) { return List.of(); }
    }

    private String json(Object v) {
        try { return om.writeValueAsString(v); } catch (Exception e) { return "[]"; }
    }

    private static String brief(Object stem, int n) {
        String s = stem == null ? "" : String.valueOf(stem)
                .replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", "[图]")
                .replaceAll("<[^>]+>", "").replaceAll("\\s+", " ").trim();
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private static double round2(double d) { return Math.round(d * 100.0) / 100.0; }
    private static String signed(double d) { return (d >= 0 ? "+" : "") + d; }
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) { return o instanceof List<?> ? (List<Map<String, Object>>) o : List.of(); }
    static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    static long lnum(Object o) { return o instanceof Number n ? n.longValue() : Long.parseLong(str(o)); }
    static int inum(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof Boolean b) return b ? 1 : 0;
        String s = str(o);
        if (s.isEmpty()) return 0;
        if ("true".equalsIgnoreCase(s)) return 1;
        if ("false".equalsIgnoreCase(s)) return 0;
        return Integer.parseInt(s);
    }
    static double dec(Object o, double def) { return o instanceof Number n ? n.doubleValue() : str(o).isEmpty() ? def : Double.parseDouble(str(o)); }
}
