package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.bank.SubjectCodes;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.governance.AttributeGovernanceService;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 考研真题领域统计（独立于通用学习统计，不往公共表/公共字段加年份列）：
 * 只读治理白名单扩展字段 meta_json.exam = {year, kind}（kind ∈ PAST/MOCK/PREDICT），
 * 绝不从会话标题或试卷名正则抠年份、也不按标题猜科目。
 */
@Service
public class ExamPastPaperStatsService {
    /** 整卷判为「真题整卷」的纯度阈值：PAST 题占比 ≥80%，且主导年份题数占整卷 ≥60%。 */
    private static final double PAST_ITEM_MIN_RATIO = 0.8;
    private static final double DOMINANT_YEAR_MIN_RATIO = 0.6;
    /** 非真题整卷判为「预测/模拟卷」的占比阈值：PREDICT/MOCK 题占比过半。 */
    private static final double PM_ITEM_MIN_RATIO = 0.5;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final SubjectDictService subjectDictService;

    public ExamPastPaperStatsService(JdbcTemplate jdbc, ObjectMapper objectMapper, SubjectDictService subjectDictService) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.subjectDictService = subjectDictService;
    }

    public record ExamBundle(Map<String, Object> examStats, Set<Long> dedicatedViewIds) {}

    private record CleanExam(int year, String kind) {}

    private static class SourceAgg {
        long questions;
        long graded;
        /** 由真题整卷首刷封存快照计分的题数（与 paperYears 同口径）。 */
        long snapshot;
        BigDecimal got = BigDecimal.ZERO;
        BigDecimal full = BigDecimal.ZERO;
    }

    public ExamBundle bundle(String uid, OwnershipGuard.SqlCondition visC) {
        return bundle(uid, visC, "all");
    }

    /**
     * @param scope 科目范围（all/空表示全部科目；具体科目码时 tracks 与 mockPapers 只返回该科目，
     *              dedicatedViewIds 仍保持全局真题/预测专区视图集合，确保一般练习视图排除口径不受筛选影响）。
     *              过滤放在整卷纯度与首刷聚合完成之后，绝不按科目裁剪会话明细行而破坏分子分母。
     */
    public ExamBundle bundle(String uid, OwnershipGuard.SqlCondition visC, String scope) {
        // 1. 题目来源年份掌握度：优先取真题整卷首刷封存快照（与 paperYears 同源，见 paperSnapByQid），
        //    未进入任何真题整卷首刷会话的来源题才回退当前判分投影；每题一行不重复计数。
        String visSql = visC != null && visC.sql() != null && !visC.sql().isBlank() ? " AND " + visC.sql() : "";
        Object[] visArgs = visC != null ? visC.args().toArray() : new Object[0];
        List<Object> qArgs = new ArrayList<>();
        qArgs.add(uid);
        qArgs.addAll(Arrays.asList(visArgs));

        List<Map<String, Object>> pastRows = jdbc.queryForList(
                "SELECT q.id, q.subject_code AS subjectCode, q.max_score AS qMax, " +
                        "JSON_EXTRACT(q.meta_json, '$.exam') AS examJson, " +
                        "r.question_id AS recQid, r.got_score AS got, r.max_score AS recMax " +
                        "FROM studio_question q LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? " +
                        "WHERE q.meta_json IS NOT NULL AND JSON_EXTRACT(q.meta_json, '$.exam') IS NOT NULL" + visSql,
                qArgs.toArray());

        // 来源年份聚合在整卷会话分类完成后执行：需要先用入选的首刷整卷会话构建封存快照映射。
        Map<String, Map<Integer, SourceAgg>> sourceBySubject = new LinkedHashMap<>();

        // 2. 已判整卷会话：按卷内题目的 exam 标签纯度分类（真题整卷 / 预测模拟卷 / 其余一般视图）
        List<Map<String, Object>> flat = jdbc.queryForList(
                "SELECT s.id AS sessionId, s.view_id AS viewId, s.kind AS sessionKind, s.sealed AS sealed, " +
                        "s.total_score AS earned, s.max_score AS fullScore, " +
                        "COALESCE(s.submitted_at, s.updated_at) AS gradedAt, v.name AS viewName, " +
                        "si.question_id AS qid, si.got_score AS itemGot, si.max_score AS itemMax, " +
                        "q.subject_code AS subjectCode, " +
                        "JSON_EXTRACT(q.meta_json, '$.exam') AS examJson " +
                        "FROM studio_study_session s JOIN studio_view_def v ON v.id=s.view_id " +
                        "LEFT JOIN studio_study_session_item si ON si.session_id=s.id " +
                        "LEFT JOIN studio_question q ON q.id=si.question_id " +
                        "WHERE s.uid=? AND s.status='GRADED' AND s.view_id IS NOT NULL " +
                        "ORDER BY COALESCE(s.submitted_at, s.updated_at) DESC, s.id DESC", uid);

        Map<Long, List<Map<String, Object>>> bySession = new LinkedHashMap<>();
        for (Map<String, Object> r : flat) {
            bySession.computeIfAbsent(num(r.get("sessionId")), k -> new ArrayList<>()).add(r);
        }

        Set<Long> dedicatedViewIds = new HashSet<>();
        Map<Long, Map<String, Object>> bestFirstPastByView = new HashMap<>();
        List<Map<String, Object>> pmSessions = new ArrayList<>();

        for (List<Map<String, Object>> rows : bySession.values()) {
            Map<String, Object> head = rows.get(0);
            long sessionId = num(head.get("sessionId"));
            long viewId = num(head.get("viewId"));
            long itemCnt = rows.stream().filter(r -> r.get("qid") != null).count();

            List<CleanExam> pastTags = new ArrayList<>();
            Map<String, Long> allSubjectCounts = new HashMap<>();
            Map<String, Long> pastSubjectCounts = new HashMap<>();
            List<CleanExam> pmTags = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (r.get("qid") == null) continue;
                String sc = str(r.get("subjectCode"));
                if (!sc.isEmpty()) allSubjectCounts.merge(sc, 1L, Long::sum);
                CleanExam ce = readCleanExam(r.get("examJson"));
                if (ce == null) continue;
                if ("PAST".equals(ce.kind())) {
                    pastTags.add(ce);
                    if (!sc.isEmpty()) pastSubjectCounts.merge(sc, 1L, Long::sum);
                } else {
                    pmTags.add(ce);
                }
            }

            int domYear = 0, domYearCnt = 0;
            Map<Integer, Integer> yearCounts = new HashMap<>();
            for (CleanExam ce : pastTags) {
                int c = yearCounts.merge(ce.year(), 1, Integer::sum);
                if (c > domYearCnt || (c == domYearCnt && ce.year() < domYear)) { domYearCnt = c; domYear = ce.year(); }
            }

            if (itemCnt > 0 && pastTags.size() >= itemCnt * PAST_ITEM_MIN_RATIO
                    && domYearCnt >= itemCnt * DOMINANT_YEAR_MIN_RATIO) {
                dedicatedViewIds.add(viewId);
                if ("FIRST".equals(str(head.get("sessionKind")))) {
                    String trackSub = modeOf(pastSubjectCounts);
                    Map<String, Object> existing = bestFirstPastByView.get(viewId);
                    if (existing == null || preferSession(head, existing)) {
                        BigDecimal earned = dec(head.get("earned")), full = dec(head.get("fullScore"));
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("sessionId", sessionId);
                        p.put("viewId", viewId);
                        p.put("title", str(head.get("viewName")));
                        p.put("year", domYear);
                        p.put("earned", earned);
                        p.put("maxScore", full);
                        p.put("scoreRate", rate(earned, full));
                        p.put("gradedAt", fmtTime(head.get("gradedAt")));
                        p.put("subjectCode", trackSub);
                        p.put("_sealed", num(head.get("sealed")));
                        bestFirstPastByView.put(viewId, p);
                    }
                }
            } else if (itemCnt > 0 && pmTags.size() >= itemCnt * PM_ITEM_MIN_RATIO) {
                dedicatedViewIds.add(viewId);
                String pmKind = countKind(pmTags, "PREDICT") >= countKind(pmTags, "MOCK") ? "PREDICT" : "MOCK";
                int pmYear = modeYear(pmTags);
                BigDecimal earned = dec(head.get("earned")), full = dec(head.get("fullScore"));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("sessionId", sessionId);
                m.put("viewId", viewId);
                m.put("title", str(head.get("viewName")));
                m.put("examKind", pmKind);
                m.put("examKindLabel", "PREDICT".equals(pmKind) ? "预测卷" : "模拟卷");
                m.put("examYear", pmYear > 0 ? pmYear : null);
                m.put("sessionKind", str(head.get("sessionKind")));
                m.put("sessionKindLabel", sessionKindLabel(str(head.get("sessionKind"))));
                m.put("subjectCode", modeOf(allSubjectCounts));
                m.put("earned", earned);
                m.put("maxScore", full);
                m.put("scoreRate", rate(earned, full));
                m.put("gradedAt", fmtTime(head.get("gradedAt")));
                m.put("_sortAt", str(head.get("gradedAt")));
                pmSessions.add(m);
            }
        }

        // 2.1 真题整卷首刷封存快照：与 paperYears 共用 bestFirstPastByView 的入选结果
        //     （同 view 优先已封存、再比 sessionId；跨视图重复题目按同一优先级去重）。
        Map<Long, BigDecimal[]> paperSnapByQid = new HashMap<>();
        List<Map<String, Object>> paperWinners = new ArrayList<>(bestFirstPastByView.values());
        paperWinners.sort((a, b) -> {
            int c = Long.compare(num(b.get("_sealed")), num(a.get("_sealed")));
            return c != 0 ? c : Long.compare(num(b.get("sessionId")), num(a.get("sessionId")));
        });
        for (Map<String, Object> p : paperWinners) {
            long sid = num(p.get("sessionId"));
            for (Map<String, Object> r : bySession.getOrDefault(sid, List.of())) {
                Object qidObj = r.get("qid");
                Object itemGot = r.get("itemGot");
                if (qidObj == null || itemGot == null) continue;
                paperSnapByQid.putIfAbsent(num(qidObj),
                        new BigDecimal[]{ dec(itemGot), r.get("itemMax") == null ? null : dec(r.get("itemMax")) });
            }
        }

        // 2.2 题目来源年份掌握度：首刷整卷快照优先，零散来源题回退当前判分投影；每题一行不重复计数。
        for (Map<String, Object> r : pastRows) {
            CleanExam ce = readCleanExam(r.get("examJson"));
            if (ce == null || !"PAST".equals(ce.kind())) continue;
            String sc = str(r.get("subjectCode"));
            if (sc.isEmpty()) continue;
            SourceAgg agg = sourceBySubject.computeIfAbsent(sc, k -> new LinkedHashMap<>())
                    .computeIfAbsent(ce.year(), k -> new SourceAgg());
            agg.questions++;
            BigDecimal[] snap = paperSnapByQid.get(num(r.get("id")));
            if (snap != null && snap[0] != null) {
                // 封存后在其它局部会话（错题/研习/小卷）重判只会覆盖全局 answer_record 投影，
                // 不得让「来源年份掌握度」与「真题整卷首刷」分叉。
                agg.graded++;
                agg.snapshot++;
                agg.got = agg.got.add(snap[0]);
                agg.full = agg.full.add(snap[1] != null ? snap[1] : dec(r.get("qMax")));
            } else if (r.get("recQid") != null && r.get("got") != null) {
                // 未进入任何真题整卷首刷会话的来源题：回退当前判分投影，保留零散来源题覆盖。
                agg.graded++;
                agg.got = agg.got.add(dec(r.get("got")));
                agg.full = agg.full.add(r.get("recMax") != null ? dec(r.get("recMax")) : dec(r.get("qMax")));
            }
        }

        // 组装 tracks（科目按「我的科目」排序，再补上字典外科目）
        Map<String, String> subjectNames = new LinkedHashMap<>();
        Map<String, Integer> subjectOrder = new HashMap<>();
        int orderIdx = 0;
        for (Map<String, Object> s : subjectDictService.subjectsOf(uid)) {
            String code = str(s.get("code"));
            subjectNames.put(code, str(s.get("name")));
            subjectOrder.put(code, orderIdx++);
        }

        Map<String, List<Map<String, Object>>> paperBySubject = new HashMap<>();
        for (Map<String, Object> p : bestFirstPastByView.values()) {
            paperBySubject.computeIfAbsent(str(p.get("subjectCode")), k -> new ArrayList<>()).add(p);
        }
        Set<String> trackCodes = new TreeSet<>();
        trackCodes.addAll(sourceBySubject.keySet());
        trackCodes.addAll(paperBySubject.keySet());
        List<String> sortedTrackCodes = new ArrayList<>(trackCodes);
        sortedTrackCodes.sort((a, b) -> {
            int ia = subjectOrder.getOrDefault(a, 100000), ib = subjectOrder.getOrDefault(b, 100000);
            return ia != ib ? Integer.compare(ia, ib) : a.compareTo(b);
        });

        List<Map<String, Object>> tracks = new ArrayList<>();
        for (String sc : sortedTrackCodes) {
            List<Map<String, Object>> sourceYears = new ArrayList<>();
            Map<Integer, SourceAgg> byYear = sourceBySubject.getOrDefault(sc, Map.of());
            for (Integer y : byYear.keySet().stream().sorted().toList()) {
                SourceAgg a = byYear.get(y);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("year", y);
                row.put("questionCount", a.questions);
                row.put("gradedCount", a.graded);
                row.put("snapshotCount", a.snapshot);
                row.put("projectionCount", a.graded - a.snapshot);
                row.put("got", a.got);
                row.put("full", a.full);
                row.put("scoreRate", rate(a.got, a.full));
                sourceYears.add(row);
            }
            List<Map<String, Object>> paperYears = new ArrayList<>(paperBySubject.getOrDefault(sc, List.of()));
            for (Map<String, Object> p : paperYears) { p.remove("subjectCode"); p.remove("_sealed"); }
            paperYears.sort((a, b) -> {
                int c = Integer.compare(((Number) a.get("year")).intValue(), ((Number) b.get("year")).intValue());
                return c != 0 ? c : Long.compare(num(a.get("sessionId")), num(b.get("sessionId")));
            });
            if (sourceYears.isEmpty() && paperYears.isEmpty()) continue;
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("subjectCode", sc);
            t.put("subjectName", subjectNames.getOrDefault(sc, sc));
            t.put("sourceYears", sourceYears);
            t.put("paperYears", paperYears);
            tracks.add(t);
        }

        // 预测/模拟卷：按作答时间升序排列（最多保留最近 60 条）
        pmSessions.sort(Comparator.comparing(m -> str(m.get("_sortAt"))));
        for (Map<String, Object> m : pmSessions) m.remove("_sortAt");
        if (pmSessions.size() > 60) pmSessions = new ArrayList<>(pmSessions.subList(pmSessions.size() - 60, pmSessions.size()));

        String normScope = SubjectCodes.normalizeScopeFilter(scope);
        List<Map<String, Object>> visibleTracks = tracks;
        List<Map<String, Object>> visibleMocks = pmSessions;
        if (normScope != null && SubjectCodes.isValidCode(normScope)) {
            visibleTracks = new ArrayList<>();
            for (Map<String, Object> t : tracks) {
                if (normScope.equals(str(t.get("subjectCode")))) visibleTracks.add(t);
            }
            visibleMocks = new ArrayList<>();
            for (Map<String, Object> m : pmSessions) {
                if (normScope.equals(str(m.get("subjectCode")))) visibleMocks.add(m);
            }
        }

        Map<String, Object> examStats = new LinkedHashMap<>();
        examStats.put("tracks", visibleTracks);
        examStats.put("mockPapers", visibleMocks);
        return new ExamBundle(examStats, dedicatedViewIds);
    }

    private boolean preferSession(Map<String, Object> a, Map<String, Object> b) {
        boolean aSeal = num(a.get("sealed")) == 1, bSeal = num(b.get("_sealed")) == 1;
        if (aSeal != bSeal) return aSeal;
        return num(a.get("sessionId")) > num(b.get("sessionId"));
    }

    private static String modeOf(Map<String, Long> counts) {
        String best = ""; long bc = -1;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            if (e.getValue() > bc || (e.getValue() == bc && e.getKey().compareTo(best) < 0)) { best = e.getKey(); bc = e.getValue(); }
        }
        return best;
    }

    private static long countKind(List<CleanExam> tags, String kind) {
        return tags.stream().filter(t -> kind.equals(t.kind())).count();
    }

    private static int modeYear(List<CleanExam> tags) {
        Map<Integer, Integer> c = new HashMap<>();
        int bestY = 0, bestC = 0;
        for (CleanExam t : tags) {
            int v = c.merge(t.year(), 1, Integer::sum);
            if (v > bestC) { bestC = v; bestY = t.year(); }
        }
        return bestY;
    }

    private CleanExam readCleanExam(Object rawJson) {
        if (rawJson == null) return null;
        try {
            String s = rawJson instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : String.valueOf(rawJson);
            Map<String, Object> m = objectMapper.readValue(s, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            Map<String, Object> clean = AttributeGovernanceService.sanitizeExamProvenance(Map.of("exam", m));
            if (clean == null) return null;
            return new CleanExam(((Number) clean.get("year")).intValue(), String.valueOf(clean.get("kind")));
        } catch (Exception e) {
            return null;
        }
    }

    static String sessionKindLabel(String kind) {
        return switch (kind == null ? "" : kind) {
            case "FIRST" -> "首刷";
            case "REDO" -> "重刷";
            case "STUDY" -> "研习";
            default -> kind == null ? "" : kind;
        };
    }

    private static BigDecimal rate(BigDecimal got, BigDecimal full) {
        return full != null && full.signum() > 0
                ? got.multiply(BigDecimal.valueOf(100)).divide(full, 1, RoundingMode.HALF_UP) : null;
    }

    private static long num(Object o) {
        if (o instanceof Number n) return n.longValue();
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
