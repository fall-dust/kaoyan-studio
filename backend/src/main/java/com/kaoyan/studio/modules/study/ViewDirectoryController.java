package com.kaoyan.studio.modules.study;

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
import java.util.*;

/**
 * 视图目录与批次快照目录（从 0 重设计）：
 * - 未指定 sessionId：展示当前视图有序题单，answerRecord 按 basis（first 首刷批次 / latest 最近研习批次）映射，绝不跨视图取全局覆盖值。
 * - 指定 sessionId：展示该作答批次自包含快照（原题号顺序、原题干、原作答、原分数），历史回看不受后续题单编辑影响。
 */
@RestController
public class ViewDirectoryController {
    private final JdbcTemplate jdbc;
    private final ViewService viewService;
    private final QuestionService questionService;
    private final StudySessionService sessionService;
    private final ObjectMapper objectMapper;

    public ViewDirectoryController(JdbcTemplate jdbc, ViewService viewService, QuestionService questionService,
                                   StudySessionService sessionService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.viewService = viewService;
        this.questionService = questionService;
        this.sessionService = sessionService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/api/study/directory")
    public ApiResult<Map<String, Object>> directory(@RequestParam(required = false) String viewKey,
                                                    @RequestParam(required = false) Long viewId,
                                                    @RequestParam(required = false) Long sessionId,
                                                    @RequestParam(required = false) String basis) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> vrows = ViewService.resolveViewRows(jdbc, viewKey, viewId);
        if (viewKey == null && viewId == null && sessionId == null) throw new BizException("请指定 viewId 或 viewKey");
        if (viewId == null && viewKey == null && sessionId != null) {
            List<Map<String, Object>> sr = jdbc.queryForList("SELECT view_id FROM studio_study_session WHERE id=? AND uid=?", sessionId, uid);
            if (!sr.isEmpty() && sr.get(0).get("view_id") != null) {
                viewId = ((Number) sr.get(0).get("view_id")).longValue();
                vrows = ViewService.resolveViewRows(jdbc, null, viewId);
            }
        }
        if (vrows.isEmpty()) throw new BizException(404, "视图不存在");
        Map<String, Object> v = vrows.get(0);
        long vid = ((Number) v.get("id")).longValue();
        viewService.assertViewReadable(vid);

        // 会话摘要（首刷 / 最近研习 / 作答中）：复用批次服务统一口径，保证标题与动态轮次序号一致
        List<Map<String, Object>> sessions = new ArrayList<>((List<Map<String, Object>>) sessionService.listByView(vid).get("items"));
        sessions.sort((a, b) -> {
            int sa = num01(a.get("sealed")), sb = num01(b.get("sealed"));
            if (sa != sb) return Integer.compare(sb, sa);
            return Long.compare(((Number) b.get("id")).longValue(), ((Number) a.get("id")).longValue());
        });
        Map<String, Object> firstSession = null, activeSession = null, latestStudy = null;
        for (Map<String, Object> s : sessions) {
            boolean isFirst = "FIRST".equals(s.get("kind"));
            if (isFirst && firstSession == null) firstSession = s; // 查询已按 sealed DESC, id DESC 排，首个即最优首刷
            if (activeSession == null && "IN_PROGRESS".equals(s.get("status")) && num01(s.get("sealed")) != 1) activeSession = s;
            if (latestStudy == null && !isFirst) latestStudy = s; // 最近研习批次含作答中未判卷的批次，按查询的 id DESC 取最近一个
        }

        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> viewOut = viewSummaryOut(v);
        out.put("view", viewOut);

        Map<String, Object> sessionsOut = new LinkedHashMap<>();
        sessionsOut.put("first", firstSession != null ? sessionBrief(firstSession) : null);
        sessionsOut.put("active", activeSession != null ? sessionBrief(activeSession) : null);
        sessionsOut.put("latestStudy", latestStudy != null ? sessionBrief(latestStudy) : null);
        out.put("sessionsSummary", sessionsOut);

        if (sessionId != null) {
            Map<String, Object> detail = sessionService.detail(sessionId);
            Long dvId = detail.get("viewId") != null ? ((Number) detail.get("viewId")).longValue() : null;
            if (dvId == null || !dvId.equals(vid)) throw new BizException(400, "该作答批次不属于此视图");
            return ApiResult.ok(buildFromSessionSnapshot(v, detail));
        }

        String mode = basis != null && !basis.isBlank() ? basis : (firstSession != null ? "first" : (latestStudy != null ? "latest" : "first"));
        if ("latest".equals(mode) && latestStudy == null) mode = "first";
        Long basisSessionId = null;
        if ("first".equals(mode)) {
            if (firstSession != null) basisSessionId = ((Number) firstSession.get("id")).longValue();
        } else {
            if (latestStudy != null) basisSessionId = ((Number) latestStudy.get("id")).longValue();
            else if (firstSession != null) basisSessionId = ((Number) firstSession.get("id")).longValue();
        }

        Map<Long, Map<String, Object>> itemMetaMap = new LinkedHashMap<>();
        List<Map<String, Object>> rawItems = jdbc.queryForList(
                "SELECT question_id, item_no, max_score FROM studio_view_item WHERE view_id=? ORDER BY sort_order, question_id", vid);
        for (Map<String, Object> r : rawItems) itemMetaMap.put(((Number) r.get("question_id")).longValue(), r);
        List<Long> qids = new ArrayList<>(itemMetaMap.keySet());
        List<Map<String, Object>> enriched = qids.isEmpty() ? new ArrayList<>() : questionService.listByIdsInOrder(qids, true);
        Map<Long, Map<String, Object>> enrichMap = new HashMap<>();
        for (Map<String, Object> q : enriched) enrichMap.put(((Number) q.get("id")).longValue(), q);

        Map<Long, Map<String, Object>> batchItems = new HashMap<>();
        if (basisSessionId != null) {
            for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM studio_study_session_item WHERE session_id=?", basisSessionId)) {
                batchItems.put(((Number) r.get("question_id")).longValue(), r);
            }
        }

        Map<Long, Long> stayMap = new HashMap<>();
        if (!qids.isEmpty()) {
            String in = "(" + String.join(",", Collections.nCopies(qids.size(), "?")) + ")";
            List<Object> stayArgs = new ArrayList<>();
            stayArgs.add(uid);
            stayArgs.addAll(qids);
            for (Map<String, Object> t : jdbc.queryForList("SELECT question_id, SUM(seconds) AS sec FROM studio_study_time_log WHERE uid=? AND question_id IN " + in + " GROUP BY question_id", stayArgs.toArray())) {
                stayMap.put(((Number) t.get("question_id")).longValue(), ((Number) t.get("sec")).longValue());
            }
        }

        List<Map<String, Object>> entries = new ArrayList<>();
        Map<Long, Map<String, Object>> curMetaRows = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT question_id, starred, in_pool FROM studio_question_user_meta WHERE uid=? AND question_id IN (" +
                (qids.isEmpty() ? "NULL" : String.join(",", Collections.nCopies(qids.size(), "?"))) + ")",
                withUid(uid, qids))) {
            curMetaRows.put(((Number) r.get("question_id")).longValue(), r);
        }

        BigDecimal sumMax = BigDecimal.ZERO, sumGot = BigDecimal.ZERO;
        int right = 0, part = 0, wrong = 0, blank = 0, starred = 0, noted = 0, choice = 0, fill = 0, essay = 0;
        long totalStay = 0;
        int seq = 1;
        for (Long qid : qids) {
            Map<String, Object> q = enrichMap.get(qid);
            if (q == null) continue; // 题目无权限或已删除则跳过
            Map<String, Object> viRow = itemMetaMap.get(qid);
            BigDecimal mx = viRow != null && viRow.get("max_score") != null ? dec(viRow.get("max_score")) : dec(q.get("maxScore"));
            String customLabel = viRow != null && viRow.get("item_no") != null ? String.valueOf(viRow.get("item_no")).trim() : "";
            int s = seq++;
            Map<String, Object> e = new LinkedHashMap<>(q);
            e.put("inode", qid);
            e.put("seq", s);
            e.put("sheetLabel", !customLabel.isEmpty() ? customLabel : String.valueOf(s));
            e.put("itemLabel", !customLabel.isEmpty() ? customLabel : String.valueOf(s));
            e.put("baseMaxScore", q.get("maxScore"));
            e.put("maxScore", mx);
            e.put("stemPreview", String.valueOf(q.get("stemMd") == null ? "" : q.get("stemMd")).substring(0, Math.min(180, String.valueOf(q.get("stemMd") == null ? "" : q.get("stemMd")).length())));
            e.put("staySeconds", stayMap.getOrDefault(qid, 0L));
            e.put("inCurrentItems", true);

            Map<String, Object> bi = batchItems.get(qid);
            Map<String, Object> ar = bi != null ? answerRecordFromItem(bi, mx) : emptyAnswerRecord(mx);
            e.put("answerRecord", ar);
            boolean g1 = Boolean.TRUE.equals(ar.get("graded"));
            BigDecimal sc1 = dec(ar.get("score"));
            String st = !g1 ? "blank" : (Boolean.TRUE.equals(ar.get("isOk")) || (mx.signum() > 0 && sc1.compareTo(mx) >= 0) ? "right" : (sc1.signum() > 0 ? "part" : "wrong"));
            e.put("state", st);
            e.put("searchText", (String.valueOf(q.get("qid")) + " " + String.valueOf(q.get("stemMd")) + " " + String.valueOf(q.get("chapterName")) + " " + String.valueOf(q.get("bookName"))).toLowerCase());
            entries.add(e);

            String qt = String.valueOf(q.get("qType"));
            if ("choice".equals(qt) || "multi".equals(qt)) choice++; else if ("fill".equals(qt)) fill++; else essay++;
            sumMax = sumMax.add(mx);
            BigDecimal g = recordGot(ar);
            if (Boolean.TRUE.equals(ar.get("graded"))) {
                sumGot = sumGot.add(g);
                if (Boolean.TRUE.equals(ar.get("isOk")) || (mx.signum() > 0 && g.compareTo(mx) >= 0)) right++;
                else if (g.signum() > 0) part++;
                else wrong++;
            } else blank++;
            Map<?, ?> mm = (Map<?, ?>) e.get("myMeta");
            if (mm != null) {
                if (Boolean.TRUE.equals(mm.get("starred"))) starred++;
                if (Boolean.TRUE.equals(mm.get("hasNote"))) noted++;
            }
            totalStay += stayMap.getOrDefault(qid, 0L);
        }

        Map<String, Object> summary = buildSummary(entries.size(), choice, fill, essay, sumMax, sumGot, right, part, wrong, blank, starred, noted, totalStay);
        Object cfgObj = viewOut.get("config");
        Object refFull = cfgObj instanceof Map<?, ?> cm ? cm.get("referenceFullScore") : null;
        if (refFull != null) summary.put("referenceFullScore", refFull);
        summary.put("basis", basisSessionId != null ? mode : "blank");
        summary.put("basisSessionId", basisSessionId);
        out.put("summary", summary);
        out.put("entries", entries);
        return ApiResult.ok(out);
    }

    private Map<String, Object> buildFromSessionSnapshot(Map<String, Object> v, Map<String, Object> detail) {
        long vid = ((Number) v.get("id")).longValue();
        List<Map<String, Object>> items = (List<Map<String, Object>>) detail.get("items");
        List<Long> qids = new ArrayList<>();
        for (Map<String, Object> it : items) qids.add(((Number) it.get("questionId")).longValue());
        Map<Long, Map<String, Object>> enrichMap = new HashMap<>();
        for (Map<String, Object> q : questionService.listByIdsInOrder(qids, true)) enrichMap.put(((Number) q.get("id")).longValue(), q);
        Map<Long, Long> stayMap = new HashMap<>();
        String curUid = CurrentUser.uid();
        for (Map<String, Object> t : jdbc.queryForList("SELECT question_id, SUM(seconds) AS sec FROM studio_study_time_log WHERE uid=? AND question_id IN (" +
                (qids.isEmpty() ? "NULL" : String.join(",", Collections.nCopies(qids.size(), "?"))) + ") GROUP BY question_id", mergeFirst(curUid, qids))) {
            stayMap.put(((Number) t.get("question_id")).longValue(), ((Number) t.get("sec")).longValue());
        }

        List<Map<String, Object>> entries = new ArrayList<>();
        BigDecimal sumMax = BigDecimal.ZERO, sumGot = BigDecimal.ZERO;
        int right = 0, part = 0, wrong = 0, blank = 0, starred = 0, noted = 0, choice = 0, fill = 0, essay = 0;
        long totalStay = 0;
        int s = 0;
        for (Map<String, Object> it : items) {
            long qid = ((Number) it.get("questionId")).longValue();
            BigDecimal mx = dec(it.get("maxScore"));
            Map<String, Object> q = enrichMap.get(qid);
            Map<String, Object> e = q != null ? new LinkedHashMap<>(q) : new LinkedHashMap<>();
            e.put("id", qid);
            e.put("inode", qid);
            e.put("qid", it.get("qid"));
            e.put("qType", it.get("qType"));
            e.put("subNo", it.get("subNo"));
            e.put("stemMd", it.get("stemMd"));
            e.put("opts", it.get("opts"));
            e.put("answerMd", it.get("answerMd"));
            e.put("stemPreview", String.valueOf(it.get("stemMd") == null ? "" : it.get("stemMd")).substring(0, Math.min(180, String.valueOf(it.get("stemMd") == null ? "" : it.get("stemMd")).length())));
            e.put("seq", it.get("seqNo") != null ? it.get("seqNo") : ++s);
            e.put("sheetLabel", it.get("label") != null ? it.get("label") : String.valueOf(s));
            e.put("itemLabel", it.get("label") != null ? it.get("label") : String.valueOf(s));
            e.put("maxScore", mx);
            e.put("staySeconds", stayMap.getOrDefault(qid, 0L));
            e.put("inCurrentItems", q != null);
            Map<String, Object> ar = new LinkedHashMap<>();
            boolean graded = it.get("gotScore") != null || (it.get("noteMd") != null && !String.valueOf(it.get("noteMd")).isBlank());
            ar.put("graded", graded);
            ar.put("score", it.get("gotScore") != null ? it.get("gotScore") : BigDecimal.ZERO);
            ar.put("gotScore", it.get("gotScore"));
            ar.put("maxScore", mx);
            ar.put("isOk", Boolean.TRUE.equals(it.get("isOk")));
            ar.put("userAnswer", it.get("userAnswer"));
            ar.put("noteMd", it.get("noteMd"));
            ar.put("review", it.get("review"));
            ar.put("gradedAt", it.get("judgedAt"));
            e.put("answerRecord", ar);
            e.put("sessionBatch", true);
            entries.add(e);
            s = entries.size();

            String qt = String.valueOf(it.get("qType"));
            if ("choice".equals(qt) || "multi".equals(qt)) choice++; else if ("fill".equals(qt)) fill++; else essay++;
            sumMax = sumMax.add(mx);
            BigDecimal g = dec(it.get("gotScore"));
            if (graded) {
                sumGot = sumGot.add(g);
                if (Boolean.TRUE.equals(it.get("isOk")) || (mx.signum() > 0 && g.compareTo(mx) >= 0)) right++;
                else if (g.signum() > 0) part++;
                else wrong++;
            } else blank++;
            totalStay += stayMap.getOrDefault(qid, 0L);
        }
        Map<String, Object> summary = buildSummary(entries.size(), choice, fill, essay, sumMax, sumGot, right, part, wrong, blank, starred, noted, totalStay);
        summary.put("basis", "session");
        summary.put("basisSessionId", detail.get("id"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("view", viewSummaryOut(v));
        out.put("summary", summary);
        out.put("entries", entries);
        Map<String, Object> snapSession = new LinkedHashMap<>();
        snapSession.put("id", detail.get("id"));
        snapSession.put("title", detail.get("title"));
        snapSession.put("kind", detail.get("kind"));
        snapSession.put("sealed", detail.get("sealed"));
        snapSession.put("status", detail.get("status"));
        snapSession.put("roundNo", detail.get("roundNo"));
        snapSession.put("totalScore", detail.get("totalScore"));
        snapSession.put("maxScore", detail.get("maxScore"));
        out.put("snapshotSession", snapSession);
        return out;
    }

    private Map<String, Object> buildSummary(int count, int choice, int fill, int essay, BigDecimal sumMax, BigDecimal earned,
                                             int right, int part, int wrong, int blank, int starred, int noted, long totalStay) {
        BigDecimal fullScore = sumMax;
        BigDecimal rate = fullScore.signum() > 0 ? earned.multiply(BigDecimal.valueOf(100)).divide(fullScore, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("count", count);
        summary.put("choiceCount", choice); summary.put("fillCount", fill); summary.put("essayCount", essay);
        summary.put("earned", earned); summary.put("earnedSum", earned); summary.put("fullScore", fullScore); summary.put("recordedFull", sumMax); summary.put("rate", rate);
        summary.put("rightCount", right); summary.put("partCount", part); summary.put("wrongCount", wrong); summary.put("blankCount", blank);
        summary.put("starredCount", starred); summary.put("noteCount", noted); summary.put("totalStaySeconds", totalStay);
        return summary;
    }

    private Map<String, Object> sessionBrief(Map<String, Object> s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.get("id"));
        m.put("title", s.get("title"));
        m.put("kind", s.get("kind"));
        m.put("status", s.get("status"));
        m.put("sealed", num01(s.get("sealed")) == 1);
        m.put("totalScore", s.get("totalScore"));
        m.put("maxScore", s.get("maxScore"));
        m.put("gradedCount", s.get("gradedCount"));
        m.put("itemCount", s.get("itemCount"));
        m.put("roundNo", s.get("roundNo"));
        return m;
    }

    private Map<String, Object> answerRecordFromItem(Map<String, Object> bi, BigDecimal viewMax) {
        Map<String, Object> ar = new LinkedHashMap<>();
        boolean graded = bi.get("got_score") != null || (bi.get("note_md") != null && !String.valueOf(bi.get("note_md")).isBlank());
        BigDecimal mx = bi.get("max_score") != null ? dec(bi.get("max_score")) : viewMax;
        ar.put("graded", graded);
        ar.put("score", bi.get("got_score") != null ? bi.get("got_score") : BigDecimal.ZERO);
        ar.put("gotScore", bi.get("got_score"));
        ar.put("maxScore", mx);
        ar.put("isOk", num01(bi.get("is_ok")) == 1);
        ar.put("userAnswer", bi.get("user_answer"));
        ar.put("noteMd", bi.get("note_md"));
        ar.put("solutionMd", bi.get("solution_md"));
        ar.put("review", parseJson(bi.get("review_json")));
        ar.put("gradedAt", bi.get("judged_at"));
        return ar;
    }

    private Map<String, Object> emptyAnswerRecord(BigDecimal mx) {
        Map<String, Object> ar = new LinkedHashMap<>();
        ar.put("graded", false);
        ar.put("maxScore", mx);
        return ar;
    }

    private BigDecimal recordGot(Map<String, Object> ar) {
        Object s = ar.get("score");
        return s != null ? dec(s) : BigDecimal.ZERO;
    }

    private Object[] mergeFirst(Object head, List<Long> qids) {
        List<Object> l = new ArrayList<>();
        l.add(head);
        l.addAll(qids);
        return l.toArray();
    }

    private Object[] withUid(String uid, List<Long> qids) {
        List<Object> l = new ArrayList<>();
        l.add(uid);
        l.addAll(qids);
        return l.toArray();
    }

    /** 统一两种目录模式的 view 摘要结构（camelCase 字段与 config 对象一致，避免快照模式丢 scopeType/config） */
    private Map<String, Object> viewSummaryOut(Map<String, Object> v) {
        Map<String, Object> viewOut = new LinkedHashMap<>();
        viewOut.put("id", v.get("id"));
        viewOut.put("viewKey", v.get("view_key"));
        viewOut.put("name", v.get("name"));
        viewOut.put("icon", v.get("icon"));
        viewOut.put("kind", v.get("kind"));
        viewOut.put("renderer", v.get("renderer"));
        viewOut.put("subsystemId", v.get("subsystem_id"));
        viewOut.put("scopeType", v.get("scope_type"));
        Object cfg = parseJson(v.get("config_json"));
        viewOut.put("config", cfg != null ? cfg : new LinkedHashMap<String, Object>());
        return viewOut;
    }

    private Object parseJson(Object o) {
        if (o == null) return null;
        if (o instanceof String s) {
            if (s.isBlank()) return null;
            try { return objectMapper.readValue(s, Object.class); } catch (Exception e) { return s; }
        }
        return o;
    }

    private static BigDecimal dec(Object o) { return o == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(o)); }
    private static int num01(Object o) {
        if (o == null) return 0;
        if (o instanceof Boolean b) return b ? 1 : 0;
        String s = String.valueOf(o).trim();
        if ("true".equalsIgnoreCase(s)) return 1;
        if ("false".equalsIgnoreCase(s)) return 0;
        return new BigDecimal(s).intValue();
    }

    @GetMapping("/api/study/inode/{id}")
    public ApiResult<Map<String, Object>> inode(@PathVariable Long id) {
        return ApiResult.ok(questionService.detail(id));
    }
}
