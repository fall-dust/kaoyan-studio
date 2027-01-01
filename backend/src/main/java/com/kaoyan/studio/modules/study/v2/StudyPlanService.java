package com.kaoyan.studio.modules.study.v2;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.kaoyan.studio.modules.study.v2.MasteryService.str;

/**
 * 学习计划与练习推荐（方案 10.2，切片 4）。
 *
 * <p>约束：自动生成的计划与练习只预演，经 ActionIntent 用户确认后才落库生效（state=ACTIVE）；
 * 每条推荐都写明「为什么推荐」与「使用了哪些证据」；只推荐本人可读题目（USER 私有题归属本人）；
 * 题库缺对应章节题时如实记入 gaps，不硬凑无关题。</p>
 */
@Service
public class StudyPlanService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final MasteryService masteryService;

    public StudyPlanService(JdbcTemplate jdbc, ObjectMapper om, MasteryService masteryService) {
        this.jdbc = jdbc;
        this.om = om;
        this.masteryService = masteryService;
    }

    /** 基于已保存（必要时先重算）的知识点状态生成练习推荐预演，不产生写副作用。 */
    public Map<String, Object> recommend(String uid, int maxItems) {
        int limit = Math.max(1, Math.min(50, maxItems <= 0 ? 12 : maxItems));
        List<Map<String, Object>> states = jdbc.queryForList(
                "SELECT * FROM studio_ai_mastery_state WHERE uid=?", uid).stream()
                .map(this::stateBrief).toList();
        if (states.isEmpty()) states = masteryService.listStates(uid);

        List<Map<String, Object>> weak = states.stream().filter(s -> "WEAK".equals(s.get("status"))).toList();
        List<Map<String, Object>> steady = states.stream().filter(s -> "STEADY".equals(s.get("status"))).toList();
        List<Map<String, Object>> insufficient = states.stream().filter(s -> "INSUFFICIENT".equals(s.get("status"))).toList();
        // 零作答新用户：没有任何知识点状态行时，从本人私有题章节挑最多 2 个做证据探测（绝不输出精确掌握度）
        if (states.isEmpty()) {
            List<String> chapters = jdbc.queryForList("SELECT DISTINCT chapter_name FROM studio_question "
                    + "WHERE scope_type='USER' AND uid=? AND chapter_name IS NOT NULL AND TRIM(chapter_name)<>'' "
                    + "ORDER BY chapter_name LIMIT 2", String.class, uid);
            for (String ch : chapters) {
                String subject = jdbc.queryForObject("SELECT COALESCE(subject_code,'general') FROM studio_question "
                        + "WHERE scope_type='USER' AND uid=? AND chapter_name=? ORDER BY id LIMIT 1",
                        String.class, uid, ch);
                Map<String, Object> synthetic = new LinkedHashMap<>();
                synthetic.put("kpKey", (subject == null || subject.isBlank() ? "general" : subject) + ":" + ch);
                synthetic.put("subjectCode", subject);
                synthetic.put("chapterName", ch);
                synthetic.put("status", "INSUFFICIENT");
                synthetic.put("statusLabel", "证据不足（不确定）");
                synthetic.put("attempts", 0);
                synthetic.put("questionCount", 0);
                synthetic.put("avgScoreRatio", null);
                synthetic.put("masteryScore", null);
                synthetic.put("evidenceQuestionIds", List.of());
                synthetic.put("evidenceItemIds", List.of());
                insufficient = new ArrayList<>(insufficient);
                insufficient.add(synthetic);
            }
        }

        // 优先补薄弱，其次巩固不稳定项；若全部无证据/全熟练，选最多 2 个观测点做「证据探测」并显式声明
        List<Map<String, Object>> targets = new ArrayList<>();
        Set<String> targetKps = new HashSet<>();
        for (Map<String, Object> s : concat(weak, steady)) {
            if (targetKps.add(str(s.get("kpKey")))) targets.add(s);
        }
        boolean insufficientOnly = targets.isEmpty() && !insufficient.isEmpty();
        if (targets.isEmpty() && !insufficient.isEmpty()) {
            for (int i = 0; i < Math.min(2, insufficient.size()); i++) {
                Map<String, Object> s = insufficient.get(i);
                if (targetKps.add(str(s.get("kpKey")))) targets.add(s);
            }
        }
        // 若还有名额，补充证据不足的高频知识点用于探测（每点最多 1 题）
        List<Map<String, Object>> probeOnly = new ArrayList<>();
        if (!insufficientOnly) {
            for (Map<String, Object> s : insufficient) {
                if (targets.size() >= limit / 2) break;
                if (targetKps.add(str(s.get("kpKey")))) probeOnly.add(s);
            }
        }

        List<Map<String, Object>> items = new ArrayList<>();
        List<String> gaps = new ArrayList<>();
        Set<Long> chosenQ = new HashSet<>();
        int perKp = targets.isEmpty() ? 1 : Math.max(1, Math.min(5, limit / Math.max(1, targets.size())));

        for (Map<String, Object> s : concat(targets, probeOnly)) {
            boolean isProbe = probeOnly.contains(s);
            String chapter = str(s.get("chapterName"));
            List<Map<String, Object>> candidates = jdbc.queryForList(
                    "SELECT q.id, q.qid, q.q_type, q.max_score, q.stem_md, "
                            + "COALESCE(ar.is_ok, -1) AS last_ok, COALESCE(wp.status, '') AS pool_status, "
                            + "COALESCE(wp.wrong_count, 0) AS wrong_count "
                            + "FROM studio_question q "
                            + "LEFT JOIN studio_answer_record ar ON ar.uid=? AND ar.question_id=q.id "
                            + "LEFT JOIN studio_wrong_pool_item wp ON wp.uid=? AND wp.question_id=q.id "
                            + "WHERE q.scope_type='USER' AND q.uid=? AND q.chapter_name=? "
                            + "ORDER BY CASE WHEN wp.status='IN' THEN 0 WHEN ar.is_ok=0 THEN 1 WHEN ar.question_id IS NULL THEN 2 ELSE 3 END, "
                            + "COALESCE(wp.wrong_count,0) DESC, q.id ASC LIMIT 30",
                    uid, uid, uid, chapter);
            int cap = isProbe ? 1 : perKp;
            int added = 0;
            for (Map<String, Object> c : candidates) {
                long qid = lnum(c.get("id"));
                if (chosenQ.contains(qid)) continue;
                chosenQ.add(qid);
                added++;
                String pool = str(c.get("pool_status"));
                int lastOk = inum(c.get("last_ok"));
                String qState = "IN".equals(pool) ? "当前在错题池中" : lastOk == 0 ? "最近一次作答判错" : lastOk == 1 ? "曾答对（巩固练习）" : "本人尚未作答";

                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("kpKey", s.get("kpKey"));
                ev.put("attempts", s.get("attempts"));
                ev.put("questionCount", s.get("questionCount"));
                ev.put("avgScoreRatio", s.get("avgScoreRatio"));
                ev.put("masteryScore", s.get("masteryScore"));
                ev.put("evidenceQuestionIds", s.get("evidenceQuestionIds"));
                ev.put("evidenceItemIds", s.get("evidenceItemIds"));
                ev.put("questionState", qState);

                String reason;
                if ("INSUFFICIENT".equals(s.get("status"))) {
                    reason = "知识点「" + chapter + "」现有判分证据仅 " + s.get("attempts") + " 次 / "
                            + s.get("questionCount") + " 道题（不足下结论阈值 3 次 / 2 题），推荐此题用于"
                            + (isProbe || insufficientOnly ? "补充诊断证据（不确定其是否薄弱）" : "核实掌握情况") + "；本题：" + qState;
                } else {
                    reason = "知识点「" + chapter + "」近 " + s.get("attempts") + " 次判分覆盖 "
                            + s.get("questionCount") + " 题，程序掌握度 " + s.get("masteryScore") + "（"
                            + s.get("statusLabel") + "，观测得分率 " + pct(s.get("avgScoreRatio")) + "），"
                            + ("WEAK".equals(s.get("status")) ? "优先补强；本题：" : "巩固练习；本题：") + qState;
                }
                if (reason.length() > 490) reason = reason.substring(0, 490);

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("questionId", qid);
                item.put("kpKey", s.get("kpKey"));
                item.put("chapterName", chapter);
                item.put("reason", reason);
                item.put("evidence", ev);
                item.put("priority", items.size() + 1);
                items.add(item);
                if (added >= cap || items.size() >= limit) break;
            }
            if (added == 0) gaps.add("知识点「" + chapter + "」在你的私有题库中没有匹配章节名的题目，已跳过而未拿无关题顶替");
        }

        String title = insufficientOnly
                ? "证据补充练习计划（证据不足）"
                : targets.stream().anyMatch(s -> "WEAK".equals(s.get("status"))) ? "薄弱点针对性补强计划" : "巩固与诊断练习计划";
        String goal = insufficientOnly
                ? "现有判分证据不足以判定薄弱点，先用少量练习收集作答证据（不预设精确掌握度）"
                : "针对程序诊断的薄弱/待巩固知识点完成推荐练习，并在练习后通过周期复评检验变化";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", title);
        out.put("goal", goal);
        out.put("insufficientOnly", insufficientOnly);
        out.put("items", items);
        out.put("gaps", gaps);
        out.put("diagnosisSummary", buildDiagnosisSummary(weak, insufficient));
        return out;
    }

    /** 用户确认后落库生效（由 study.plan.activate L2 能力调用；ActionIntent 保证令牌与参数哈希）。 */
    @Transactional
    public Map<String, Object> activate(String uid, Long runId, String title, String goal,
                                        List<Map<String, Object>> items, String diagnosisSummary) {
        if (runId != null) {
            List<Long> existed = jdbc.queryForList(
                    "SELECT id FROM studio_ai_study_plan WHERE uid=? AND run_id=?", Long.class, uid, runId);
            if (!existed.isEmpty()) {
                Long pid = existed.get(0);
                Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_study_plan_item WHERE plan_id=?", Integer.class, pid);
                return mapOf("planId", pid, "reused", true, "itemCount", cnt == null ? 0 : cnt);
            }
        }
        if (items == null || items.isEmpty()) throw new BizException(400, "学习计划没有可生效的练习题目");
        if (items.size() > 50) throw new BizException(400, "单个学习计划最多 50 道题");

        Set<Long> seen = new HashSet<>();
        List<Long> qids = new ArrayList<>();
        for (Map<String, Object> it : items) {
            long qid = lnum(it.get("questionId"));
            if (!seen.add(qid)) continue;
            Integer own = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_question WHERE id=? AND scope_type='USER' AND uid=?", Integer.class, qid, uid);
            if (own == null || own == 0) throw new BizException(403, "计划中包含不属于本人的题目 id=" + qid + "，已拒绝生效");
            qids.add(qid);
        }

        jdbc.update("INSERT INTO studio_ai_study_plan(uid, run_id, title, goal, state, item_count, diagnosis_json, confirmed_at) "
                        + "VALUES(?,?,?,?,'ACTIVE',?,?,NOW(3))",
                uid, runId, cut(title, 200), cut(goal, 500), qids.size(), json(Map.of("summary", cut(diagnosisSummary, 1000))));
        Long planId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> it = items.get(i);
            long qid = lnum(it.get("questionId"));
            if (!seen.remove(qid)) continue; // 去重后只插一次（seen 前面 add 过）
            jdbc.update("INSERT INTO studio_ai_study_plan_item(plan_id, question_id, kp_key, reason, evidence_json, priority) "
                            + "VALUES(?,?,?,?,?,?)",
                    planId, qid, cut(str(it.get("kpKey")), 160), cut(str(it.get("reason")), 490),
                    json(it.get("evidence") == null ? Map.of() : it.get("evidence")), i + 1);
        }
        return mapOf("planId", planId, "reused", false, "itemCount", qids.size());
    }

    public Map<String, Object> detail(String uid, long planId) {
        Map<String, Object> p = one("SELECT * FROM studio_ai_study_plan WHERE id=?", planId);
        if (p == null || !uid.equals(str(p.get("uid")))) throw new BizException(404, "学习计划不存在");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", lnum(p.get("id")));
        out.put("runId", p.get("run_id") == null ? null : lnum(p.get("run_id")));
        out.put("title", str(p.get("title")));
        out.put("goal", str(p.get("goal")));
        out.put("state", str(p.get("state")));
        out.put("itemCount", inum(p.get("item_count")));
        out.put("confirmedAt", str(p.get("confirmed_at")));
        out.put("createdAt", str(p.get("created_at")));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT i.*, q.qid AS qid_text, q.stem_md, q.q_type FROM studio_ai_study_plan_item i "
                        + "JOIN studio_question q ON q.id=i.question_id WHERE i.plan_id=? ORDER BY i.priority, i.id", planId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", lnum(r.get("id")));
            m.put("questionId", lnum(r.get("question_id")));
            m.put("qid", str(r.get("qid_text")));
            m.put("qType", str(r.get("q_type")));
            m.put("stemBrief", str(r.get("stem_md")).replaceAll("\\s+", " ")
                    .substring(0, Math.min(80, str(r.get("stem_md")).replaceAll("\\s+", " ").length())));
            m.put("kpKey", str(r.get("kp_key")));
            m.put("reason", str(r.get("reason")));
            m.put("evidence", parseMap(r.get("evidence_json")));
            m.put("status", str(r.get("status")));
            m.put("priority", inum(r.get("priority")));
            items.add(m);
        }
        out.put("items", items);
        return out;
    }

    public List<Map<String, Object>> list(String uid) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : jdbc.queryForList(
                "SELECT id, run_id, title, goal, state, item_count, confirmed_at, created_at FROM studio_ai_study_plan "
                        + "WHERE uid=? ORDER BY id DESC LIMIT 20", uid)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", lnum(p.get("id")));
            m.put("runId", p.get("run_id") == null ? null : lnum(p.get("run_id")));
            m.put("title", str(p.get("title")));
            m.put("goal", str(p.get("goal")));
            m.put("state", str(p.get("state")));
            m.put("itemCount", inum(p.get("item_count")));
            m.put("confirmedAt", str(p.get("confirmed_at")));
            out.add(m);
        }
        return out;
    }

    public void markItem(String uid, long planId, long itemId, String status) {
        String st = status == null ? "" : status.toUpperCase();
        if (!List.of("PENDING", "DONE", "SKIPPED").contains(st)) throw new BizException(400, "不支持的状态：" + status);
        Map<String, Object> p = one("SELECT uid FROM studio_ai_study_plan WHERE id=?", planId);
        if (p == null || !uid.equals(str(p.get("uid")))) throw new BizException(404, "学习计划不存在");
        int n = jdbc.update("UPDATE studio_ai_study_plan_item SET status=? WHERE id=? AND plan_id=?", st, itemId, planId);
        if (n == 0) throw new BizException(404, "计划练习项不存在");
    }

    private Map<String, Object> stateBrief(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kpKey", str(r.get("kp_key")));
        m.put("chapterName", str(r.get("chapter_name")));
        m.put("attempts", inum(r.get("attempts")));
        m.put("questionCount", inum(r.get("question_count")));
        m.put("avgScoreRatio", r.get("avg_score_ratio") == null ? null : r.get("avg_score_ratio"));
        m.put("masteryScore", r.get("mastery_score") == null ? null : ((Number) r.get("mastery_score")).doubleValue());
        m.put("status", str(r.get("status")));
        m.put("statusLabel", switch (str(r.get("status"))) {
            case "WEAK" -> "薄弱";
            case "STEADY" -> "基本稳定";
            case "MASTERED" -> "较熟练";
            default -> "证据不足（不确定）";
        });
        List<Map<String, Object>> ev = parseList(r.get("evidence_json"));
        m.put("evidenceQuestionIds", ev.stream().map(e -> e.get("questionId")).distinct().limit(10).toList());
        m.put("evidenceItemIds", ev.stream().map(e -> e.get("itemId")).limit(10).toList());
        return m;
    }

    private static String buildDiagnosisSummary(List<Map<String, Object>> weak, List<Map<String, Object>> insufficient) {
        StringBuilder sb = new StringBuilder();
        if (weak.isEmpty()) sb.append("当前无满足证据门槛的薄弱知识点。");
        else {
            sb.append("证据支持的薄弱知识点：");
            for (int i = 0; i < Math.min(5, weak.size()); i++) {
                if (i > 0) sb.append("；");
                Map<String, Object> w = weak.get(i);
                sb.append(w.get("chapterName")).append("（掌握度 ").append(w.get("masteryScore"))
                        .append("，判分 ").append(w.get("attempts")).append(" 次）");
            }
        }
        sb.append(" 另有 ").append(insufficient.size()).append(" 个知识点证据不足，不作精确掌握度断言。");
        return sb.toString();
    }

    private static String pct(Object ratio) {
        if (!(ratio instanceof Number n)) return "未知";
        return Math.round(n.doubleValue() * 100) + "%";
    }

    private static List<Map<String, Object>> concat(List<Map<String, Object>> a, List<Map<String, Object>> b) {
        List<Map<String, Object>> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    private Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> l = jdbc.queryForList(sql, args);
        return l.isEmpty() ? null : l.get(0);
    }

    private Map<String, Object> parseMap(Object raw) {
        if (raw == null) return Map.of();
        try { return om.readValue(String.valueOf(raw), new TypeReference<>() {}); } catch (Exception e) { return Map.of(); }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseList(Object raw) {
        if (raw == null) return List.of();
        try { return om.readValue(String.valueOf(raw), new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private String json(Object o) {
        try { return om.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private static String cut(String s, int n) { return s == null ? "" : s.length() <= n ? s : s.substring(0, n); }
    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }
    private static long lnum(Object o) { return o instanceof Number n ? n.longValue() : Long.parseLong(str(o)); }
    private static int inum(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof Boolean b) return b ? 1 : 0;
        String s = str(o);
        if (s.isEmpty()) return 0;
        if ("true".equalsIgnoreCase(s)) return 1;
        if ("false".equalsIgnoreCase(s)) return 0;
        return Integer.parseInt(s);
    }
}
