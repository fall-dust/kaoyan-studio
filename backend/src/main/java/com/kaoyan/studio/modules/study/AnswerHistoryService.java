package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 统一作答历史流水：所有真实作答都按次留档在 studio_practice_attempt
 * —— 首刷批次 scene='FIRST'、研习批次 scene='STUDY'、错题复现 scene='DRILL'、旧首刷来源档案 scene='FIRST_LEGACY'。
 * 供复现「作答历史」抽屉与题卡「历史」页签同时调用，保证口径与来源标签完全一致。
 * studio_answer_record 只是「跨视图最近一次判分摘要投影」（单行覆盖、不承担历史职责）：
 * 仅当该题还没有任何批次留档（历史遗留数据）时才拿它兜底显示一条「首刷」。
 */
@Service
public class AnswerHistoryService {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AnswerHistoryService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    private record Entry(LocalDateTime time, Map<String, Object> data) {}

    public List<Map<String, Object>> historyOf(String uid, Long questionId, int limit) {
        int cap = limit <= 0 ? 200 : Math.min(limit, 500);
        BigDecimal questionMax = questionMaxScore(questionId);
        List<Entry> entries = new ArrayList<>();

        LocalDateTime firstTime = null;
        BigDecimal firstScore = null;
        // 有批次留档（首刷/研习任一）时，历史完全由 attempt 流水提供，投影不再参与，避免同一次作答重复显示
        Integer sessionAttempts = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_practice_attempt WHERE uid=? AND question_id=? AND scene IN ('FIRST','STUDY','REDO')",
                Integer.class, uid, questionId);
        List<Map<String, Object>> firstRows = sessionAttempts != null && sessionAttempts > 0 ? List.of()
                : jdbc.queryForList(
                "SELECT got_score, max_score, is_ok, user_answer, review_json, loss_json, note_md, solution_md, judged_at, updated_at " +
                        "FROM studio_answer_record WHERE uid=? AND question_id=?", uid, questionId);
        for (Map<String, Object> r : firstRows) {
            Object uaObj = r.get("user_answer");
            String ua = uaObj != null ? String.valueOf(uaObj) : "";
            if (r.get("got_score") == null && r.get("judged_at") == null && ua.isBlank()) continue;
            BigDecimal maxS = r.get("max_score") != null ? new BigDecimal(String.valueOf(r.get("max_score"))) : questionMax;
            BigDecimal got = r.get("got_score") != null ? new BigDecimal(String.valueOf(r.get("got_score"))) : null;
            boolean ok = toBool(r.get("is_ok")) || (got != null && maxS != null && maxS.signum() > 0 && got.compareTo(maxS) >= 0);
            Map<String, Object> review = readMap(r.get("review_json"));
            String note = firstNonBlank(str(r.get("note_md")), str(review.get("noteMd")), str(review.get("comment")));
            List<String> loss = stringList(parseJson(r.get("loss_json")), 8);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", "first-" + questionId);
            m.put("verdict", ok ? "OK" : "WRONG");
            m.put("score", got);
            m.put("maxScore", maxS);
            m.put("contentMd", ua);
            m.put("content_md", ua);
            m.put("images", extractImages(null, ua));
            m.put("noteMd", note);
            m.put("comment", note);
            m.put("lostPoints", loss);
            m.put("manual", false);
            m.put("legacy", false);
            m.put("scene", "FIRST");
            m.put("sourceLabel", "首刷");
            LocalDateTime t = toLocalDateTime(r.get("judged_at") != null ? r.get("judged_at") : r.get("updated_at"));
            String ts = formatTime(t);
            m.put("createdAt", ts);
            m.put("created_at", ts);
            firstTime = t;
            firstScore = got;
            entries.add(new Entry(t, m));
        }

        List<Map<String, Object>> attemptRows = jdbc.queryForList(
                "SELECT id, scene, verdict, score, content_md, images_json, ai_review_json, created_at " +
                        "FROM studio_practice_attempt WHERE uid=? AND question_id=? " +
                        // 作答历史只收真正的作答：跳过不是作答（不算、不写历史）
                        "AND verdict <> 'SKIP' " +
                        "AND scene IN ('DRILL', 'STUDY', 'FIRST', 'REDO', 'FIRST_LEGACY') ORDER BY created_at DESC, id DESC LIMIT 500",
                uid, questionId);
        for (Map<String, Object> r : attemptRows) {
            String sceneCode = str(r.get("scene")).toUpperCase();
            boolean isStudy = "STUDY".equals(sceneCode);
            boolean isRedo = "REDO".equals(sceneCode);
            boolean isFirstSource = "FIRST_LEGACY".equals(sceneCode) || "FIRST".equals(sceneCode);
            Map<String, Object> review = readMap(r.get("ai_review_json"));
            LocalDateTime t = toLocalDateTime(r.get("created_at"));
            BigDecimal score = r.get("score") != null ? new BigDecimal(String.valueOf(r.get("score"))) : null;

            // 与首刷最新档案同一次作答（90 秒内同分）去重，避免首刷重复显示两条
            if (isFirstSource && firstTime != null && t != null && Math.abs(Duration.between(firstTime, t).toSeconds()) <= 90
                    && (score == null && firstScore == null || score != null && firstScore != null && score.compareTo(firstScore) == 0)) {
                continue;
            }

            String verdict = str(r.get("verdict")).toUpperCase();
            if (!List.of("OK", "WRONG", "SKIP").contains(verdict)) verdict = "WRONG";
            BigDecimal maxS = decOrNull(review.get("maxScore"), decOrNull(review.get("full"), questionMax));
            String cmd = str(r.get("content_md"));
            String note = noteFromReview(review);
            List<String> loss = extractLostPoints(review);
            List<String> imgs = extractImages(r.get("images_json"), cmd);
            boolean manual = toBool(review.get("manual")) || toBool(review.get("manualOverride")) || toBool(review.get("manual_import"));
            boolean legacy = review.get("legacySource") != null || toBool(review.get("legacyImport"));

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("verdict", verdict);
            m.put("score", verdict.equals("SKIP") ? null : score);
            m.put("maxScore", maxS);
            m.put("contentMd", cmd);
            m.put("content_md", cmd);
            m.put("images_json", r.get("images_json") != null ? String.valueOf(r.get("images_json")) : "[]");
            m.put("images", imgs);
            m.put("noteMd", note);
            m.put("comment", firstNonBlank(str(review.get("comment")), note));
            m.put("lostPoints", loss);
            m.put("manual", manual);
            m.put("legacy", legacy);
            m.put("scene", isStudy ? "STUDY" : isRedo ? "REDO" : isFirstSource ? "FIRST" : "DRILL");
            m.put("sourceLabel", isStudy ? "研习" : isRedo ? "重刷" : isFirstSource ? "首刷" : "复现");
            String ts = formatTime(t);
            m.put("createdAt", ts);
            m.put("created_at", ts);
            entries.add(new Entry(t, m));
        }

        entries.sort((a, b) -> {
            if (a.time() == null && b.time() == null) return 0;
            if (a.time() == null) return 1;
            if (b.time() == null) return -1;
            return b.time().compareTo(a.time());
        });
        List<Map<String, Object>> out = new ArrayList<>();
        int n = Math.min(cap, entries.size());
        for (int i = 0; i < n; i++) {
            Map<String, Object> m = entries.get(i).data();
            m.put("seqNo", entries.size() - i);
            m.put("totalCount", entries.size());
            out.add(m);
        }
        return out;
    }

    private BigDecimal questionMaxScore(Long questionId) {
        if (questionId == null) return BigDecimal.TEN;
        List<BigDecimal> list = jdbc.query("SELECT max_score FROM studio_question WHERE id=?", (rs, i) -> rs.getBigDecimal(1), questionId);
        return !list.isEmpty() && list.get(0) != null ? list.get(0) : BigDecimal.TEN;
    }

    private String noteFromReview(Map<String, Object> r) {
        String direct = firstNonBlank(str(r.get("noteMd")), str(r.get("note_md")), str(r.get("comment")));
        if (!direct.isBlank()) return direct;
        StringBuilder sb = new StringBuilder();
        String restate = str(r.get("restate"));
        if (!restate.isBlank()) sb.append("考点还原：").append(restate).append('\n');
        String verdictTxt = r.get("verdict") instanceof String s ? s : "";
        String err = str(r.get("error"));
        String correct = str(r.get("correct"));
        String next = str(r.get("next"));
        if (!err.isBlank()) sb.append("失分原因：").append(err).append('\n');
        if (!correct.isBlank()) sb.append("正确思路：").append(correct).append('\n');
        else if (!verdictTxt.isBlank()) sb.append(verdictTxt).append('\n');
        if (!next.isBlank()) sb.append("改进建议：").append(next);
        String out = sb.toString().trim();
        return out.length() > 3000 ? out.substring(0, 3000) : out;
    }

    @SuppressWarnings("unchecked")
    private List<String> extractLostPoints(Map<String, Object> review) {
        Object lp = review.get("lostPoints");
        List<String> direct = stringList(lp, 8);
        if (!direct.isEmpty()) return direct;
        Object pts = review.get("points");
        List<String> out = new ArrayList<>();
        if (pts instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m) || out.size() >= 6) continue;
                BigDecimal got = decOrNull(m.get("score"), decOrNull(m.get("got"), null));
                BigDecimal full = decOrNull(m.get("full"), decOrNull(m.get("max"), null));
                if (got != null && full != null && got.compareTo(full) < 0) {
                    String title = firstNonBlank(str(m.get("title")), str(m.get("name")), str(m.get("point")), str(m.get("desc")));
                    String reason = str(m.get("reason"));
                    out.add((title.isBlank() ? "得分点" : title) + " 得 " + got.stripTrailingZeros().toPlainString() + "/" + full.stripTrailingZeros().toPlainString() + " 分" + (reason.isBlank() ? "" : "（" + reason + "）"));
                }
            }
        }
        return out;
    }

    private List<String> extractImages(Object imagesJson, String text) {
        Set<String> urls = new LinkedHashSet<>();
        Object parsed = parseJson(imagesJson);
        if (parsed instanceof List<?> list) {
            for (Object o : list) if (o != null && !String.valueOf(o).isBlank()) urls.add(String.valueOf(o));
        }
        if (text != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("!\\[[^\\]]*\\]\\s*\\(([^)\\s]+)\\)").matcher(text);
            while (m.find()) urls.add(m.group(1));
        }
        return new ArrayList<>(urls);
    }

    private Object parseJson(Object raw) {
        if (raw == null) return null;
        if (raw instanceof List<?> || raw instanceof Map<?, ?>) return raw;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty() || "null".equals(s)) return null;
        try { return objectMapper.readValue(s, Object.class); } catch (Exception e) { return null; }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(Object raw) {
        Object o = parseJson(raw);
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    private List<String> stringList(Object raw, int max) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (out.size() >= max) break;
                if (o instanceof String s && !s.isBlank()) out.add(s);
                else if (o instanceof Map<?, ?> m) {
                    String t = firstNonBlank(str(m.get("point")), str(m.get("title")), str(m.get("reason")), str(m.get("text")), str(m.get("desc")));
                    if (!t.isBlank()) out.add(t);
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            out.add(s);
        }
        return out;
    }

    private boolean toBool(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        if (o instanceof String s) return "true".equalsIgnoreCase(s) || "1".equals(s);
        return false;
    }

    private BigDecimal decOrNull(Object o, BigDecimal fallback) {
        if (o == null) return fallback;
        try { return new BigDecimal(String.valueOf(o)); } catch (Exception e) { return fallback; }
    }

    private LocalDateTime toLocalDateTime(Object o) {
        if (o instanceof Timestamp ts) return ts.toLocalDateTime();
        if (o instanceof LocalDateTime ldt) return ldt;
        if (o instanceof java.util.Date d) return new Timestamp(d.getTime()).toLocalDateTime();
        if (o != null) {
            try { return LocalDateTime.parse(String.valueOf(o).replace(' ', 'T').substring(0, 19)); } catch (Exception ignored) {}
        }
        return null;
    }

    private String formatTime(LocalDateTime t) {
        return t != null ? t.format(FMT) : "";
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static String firstNonBlank(String... arr) {
        for (String s : arr) if (s != null && !s.isBlank()) return s;
        return "";
    }
}
