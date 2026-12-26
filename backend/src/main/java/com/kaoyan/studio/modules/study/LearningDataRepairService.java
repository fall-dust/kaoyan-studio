package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kaoyan.studio.modules.ai.AiVersionRepairService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/**
 * 幂等补迁旧库二刷历史（state_entry 的 408-pool-v2.hist / math-pool-v2.attempts）、
 * 复现四态（studio_drill_state）与按日学习时长分布（question_time.hist 分段替换迁移聚合行，不重复累加）。
 */
@Service
public class LearningDataRepairService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final TransactionTemplate txTemplate;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private record QInfo(long id, String qid, BigDecimal maxScore) {}
    private record AttemptCand(String legacyId, long questionId, String contentMd, String imagesJson,
                               String verdict, BigDecimal score, String reviewJson, LocalDateTime createdAt) {}

    public LearningDataRepairService(JdbcTemplate jdbc, ObjectMapper om, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.om = om;
        this.txTemplate = new TransactionTemplate(txManager);
    }

    public Map<String, Object> repair(boolean dryRun) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("dryRun", dryRun);

        Map<String, QInfo> byQid = new HashMap<>();
        Map<String, List<Long>> mathBuckets = new HashMap<>();
        Map<Long, QInfo> byId = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, qid, max_score FROM studio_question")) {
            long id = ((Number) r.get("id")).longValue();
            String qid = String.valueOf(r.get("qid"));
            BigDecimal maxS = r.get("max_score") != null ? new BigDecimal(r.get("max_score").toString()) : BigDecimal.ZERO;
            QInfo qi = new QInfo(id, qid, maxS);
            byQid.put(qid, qi);
            byId.put(id, qi);
            String mk = AiVersionRepairService.mathCanonicalKey(qid);
            if (mk != null) mathBuckets.computeIfAbsent(mk, k -> new ArrayList<>()).add(id);
        }

        // 1. 读取 state_entry（按 uid 各自归属，绝不串用户）
        List<Map<String, Object>> seRows = jdbc.queryForList(
                "SELECT uid, state_key, CAST(value_json AS CHAR) AS v FROM state_entry WHERE state_key IN " +
                        "('408-pool-v2','math-pool-v2','408-drill-session','math-drill-session','408-drill-skips','math-drill-skips')");

        Set<String> existingLegacyKeys = new HashSet<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT uid, JSON_UNQUOTE(JSON_EXTRACT(ai_review_json,'$.legacyId')) AS lid FROM studio_practice_attempt WHERE ai_review_json IS NOT NULL")) {
            if (r.get("lid") != null) existingLegacyKeys.add(r.get("uid") + "|" + r.get("lid"));
        }

        // 已写入的 (uid, legacyId) 在 dryRun 中跟踪
        Set<String> seenKeys = new HashSet<>(existingLegacyKeys);
        Map<String, List<AttemptCand>> candsByUid = new TreeMap<>();
        Map<String, Map<Long, String>> desiredStateByUid = new HashMap<>();
        Map<String, Map<Long, String>> skipRawByUid = new HashMap<>();
        Map<String, LocalDateTime> latestTimeByUidQ = new HashMap<>();
        Map<String, BigDecimal> maxScoreByQidRow = new HashMap<>();
        Set<String> validLearnerUids = new HashSet<>(jdbc.queryForList("SELECT id FROM studio_sys_user WHERE username <> 'gate'", String.class));
        int skippedNonLearnerPoolRows = 0;

        int unmappedQids = 0;
        Set<String> unmappedSamples = new TreeSet<>();

        for (Map<String, Object> se : seRows) {
            String uid = String.valueOf(se.get("uid"));
            if (!validLearnerUids.contains(uid)) { skippedNonLearnerPoolRows++; continue; }
            String key = String.valueOf(se.get("state_key"));
            JsonNode root;
            try { root = decodeState(String.valueOf(se.get("v"))); } catch (Exception e) { continue; }
            if (root == null || root.isNull()) continue;

            if ("math-pool-v2".equals(key) && root.path("attempts").isArray()) {
                for (JsonNode it : root.path("attempts")) {
                    Long qId = resolveQid(it.path("qid").asText(""), byQid, mathBuckets);
                    if (qId == null) { unmappedQids++; unmappedSamples.add("mathPool:" + it.path("qid").asText("")); continue; }
                    String legacyId = it.path("id").asText("").trim();
                    if (legacyId.isEmpty()) legacyId = "mathatt-" + shortHash(it.toString());
                    JsonNode input = it.path("input");
                    String text = input.path("text").asText(it.path("text").asText(""));
                    String imgs = imgsJson(input.has("imgs") ? input.get("imgs") : it.get("imgs"));
                    boolean ok = it.path("perfect").asBoolean(false) || it.path("pass").asBoolean(false) ||
                            (it.has("score") && it.has("full") && it.get("full").asDouble() > 0 && it.get("score").asDouble() >= it.get("full").asDouble() - 0.0001) ||
                            (it.has("ok") && it.get("ok").asBoolean());
                    String verdict = ok ? "OK" : "WRONG";
                    BigDecimal score = it.hasNonNull("score") ? bd(it.get("score")) : (ok ? maxScoreOf(qId, byId) : BigDecimal.ZERO);
                    LocalDateTime at = parseTime(it.path("at").asText(it.path("d").asText("")));
                    ObjectNode review = it.deepCopy();
                    review.put("ok", ok);
                    review.put("verdictText", it.path("verdict").asText(""));
                    review.put("legacySource", "math-pool-v2");
                    review.put("legacyId", legacyId);
                    String reviewStr = safeJson(review);
                    if (seenKeys.add(uid + "|" + legacyId)) {
                        candsByUid.computeIfAbsent(uid, k -> new ArrayList<>()).add(
                                new AttemptCand(legacyId, qId, text, imgs, verdict, score, reviewStr, at));
                    }
                    mergeLatestState(desiredStateByUid, latestTimeByUidQ, uid, qId, verdict, at);
                }
            } else if ("408-pool-v2".equals(key) && root.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> en = fields.next();
                    String qidStr = en.getKey();
                    JsonNode hist = en.getValue().path("hist");
                    if (!hist.isArray()) continue;
                    int idx = 0;
                    for (JsonNode h : hist) {
                        idx++;
                        Long qId = resolveQid(qidStr, byQid, mathBuckets);
                        if (qId == null) { unmappedQids++; unmappedSamples.add("pool408:" + qidStr); continue; }
                        String legacyId = "hist-" + shortHash(qidStr + "|" + idx + "|" + h.toString());
                        String text = h.hasNonNull("a") ? (h.get("a").isTextual() ? h.get("a").asText() : h.get("a").toString()) : "";
                        boolean ok = h.path("ok").asBoolean(false);
                        BigDecimal score = h.path("ai").hasNonNull("score") ? bd(h.get("ai").get("score")) : (ok ? maxScoreOf(qId, byId) : BigDecimal.ZERO);
                        LocalDateTime at = parseTime(h.path("at").asText(h.path("d").asText("")));
                        ObjectNode review = h.deepCopy();
                        review.put("ok", ok);
                        if (h.get("ai") != null && h.get("ai").isObject()) {
                            ObjectNode ai = (ObjectNode) h.get("ai");
                            review.put("verdictText", ai.path("verdict").asText(""));
                            if (ai.has("score")) review.put("score", ai.get("score").asText());
                            if (ai.has("full")) review.put("full", ai.get("full").asText());
                            review.set("ai", ai);
                        }
                        review.put("legacySource", "408-pool-v2");
                        review.put("legacyId", legacyId);
                        String reviewStr = safeJson(review);
                        if (seenKeys.add(uid + "|" + legacyId)) {
                            candsByUid.computeIfAbsent(uid, k -> new ArrayList<>()).add(
                                    new AttemptCand(legacyId, qId, text, "[]", ok ? "OK" : "WRONG", score, reviewStr, at));
                        }
                        mergeLatestState(desiredStateByUid, latestTimeByUidQ, uid, qId, ok ? "OK" : "WRONG", at);
                    }
                }
            } else if (key.endsWith("-drill-skips") && root.isArray()) {
                for (JsonNode sk : root) {
                    if (sk.isTextual()) collectSkip(uid, sk.asText(), skipRawByUid, byQid, mathBuckets);
                    else if (sk.has("qid")) collectSkip(uid, sk.get("qid").asText(""), skipRawByUid, byQid, mathBuckets);
                }
            } else if (key.endsWith("-drill-session") && root.isObject()) {
                JsonNode current = root.path("current");
                if (current.has("skips") && current.get("skips").isArray()) {
                    for (JsonNode sk : current.get("skips")) {
                        if (sk.isTextual()) collectSkip(uid, sk.asText(), skipRawByUid, byQid, mathBuckets);
                    }
                }
                JsonNode slots = current.path("slots");
                if (slots.isObject()) {
                    Iterator<Map.Entry<String, JsonNode>> it = slots.fields();
                    while (it.hasNext()) {
                        Map.Entry<String, JsonNode> en = it.next();
                        String qPart = en.getKey();
                        int colon = qPart.indexOf(':');
                        if (colon >= 0) qPart = qPart.substring(colon + 1);
                        Long qId = resolveQid(qPart, byQid, mathBuckets);
                        if (qId == null) continue;
                        JsonNode s = en.getValue();
                        boolean judged = s.path("judged").asBoolean(false);
                        if (judged) {
                            boolean ok = s.hasNonNull("ok") ? s.get("ok").asBoolean(false) : s.path("ai").path("ok").asBoolean(false);
                            desiredStateByUid.computeIfAbsent(uid, k -> new HashMap<>()).put(qId, ok ? "OK" : "WRONG");
                        }
                    }
                }
            }
        }
        // 应用跳过集合（跳过列表优先于纯历史推导，但已被 slots judged 覆盖的保持判题结果：上面 slots 后写已覆盖同值则再按 skip 只填未 judged 的）
        for (Map.Entry<String, Map<Long, String>> en : skipRawByUid.entrySet()) {
            String uid = en.getKey();
            Map<Long, String> stMap = desiredStateByUid.computeIfAbsent(uid, k -> new HashMap<>());
            for (Map.Entry<Long, String> sk : en.getValue().entrySet()) {
                // 若该题最新记录不是由 session slots 显式判定，则标记 SKIP；若已被 slots 判过则保留
                stMap.putIfAbsent(sk.getKey(), "SKIP");
            }
        }

        // 2. 学习时长按日分段（完全以 question_time 为权威源，含整卷桶 question_id=NULL，秒数严格守恒）
        List<Map<String, Object>> qtRows = jdbc.queryForList("SELECT uid, bucket_key, total_seconds, last_at, CAST(hist AS CHAR) AS hist FROM question_time");
        List<Object[]> allTimeSegs = new ArrayList<>();
        List<Map<String, Object>> existingLegacyRows = jdbc.queryForList("SELECT uid, question_id, seconds FROM studio_study_time_log WHERE source='legacy'");
        int timeQuestionsPlanned = 0, paperBucketsNullQid = 0, unresolvedQBucketsNullQid = 0, unresolvedSampleLimit = 0;
        Set<String> unresolvedSamples = new TreeSet<>();
        long plannedSegSeconds = 0;
        for (Map<String, Object> qt : qtRows) {
            String uid = String.valueOf(qt.get("uid"));
            String bucket = String.valueOf(qt.get("bucket_key"));
            boolean isPaper = bucket.startsWith("paper-");
            Long qId = isPaper ? null : resolveQid(bucket, byQid, mathBuckets);
            if (isPaper) paperBucketsNullQid++;
            else if (qId == null) { unresolvedQBucketsNullQid++; if (unresolvedSamples.size() < 20) unresolvedSamples.add(bucket); }
            long totalSec = qt.get("total_seconds") != null ? ((Number) qt.get("total_seconds")).longValue() : 0L;
            if (totalSec <= 0) continue;
            JsonNode hist = null;
            try { hist = qt.get("hist") != null ? om.readTree(String.valueOf(qt.get("hist"))) : null; } catch (Exception ignored) {}
            List<Object[]> segs = new ArrayList<>();
            long sumSeg = 0;
            if (hist != null && hist.isArray()) {
                for (JsonNode s : hist) {
                    int sec = s.path("sec").asInt(0);
                    if (sec <= 0) continue;
                    LocalDateTime at = parseTime(s.path("d").asText(""));
                    String src = "qtime:" + s.path("src").asText("exam").replaceAll("[^A-Za-z0-9_-]", "");
                    if (src.length() > 30) src = src.substring(0, 30);
                    segs.add(new Object[]{uid, qId, sec, src, Timestamp.valueOf(at)});
                    sumSeg += sec;
                }
            }
            if (segs.isEmpty() || sumSeg == 0) {
                LocalDateTime at = qt.get("last_at") != null ? parseTime(qt.get("last_at").toString().replace(' ', 'T')) : LocalDateTime.of(2026, 12, 20, 12, 0);
                segs.clear();
                segs.add(new Object[]{uid, qId, (int) totalSec, "qtime:legacy", Timestamp.valueOf(at)});
                sumSeg = totalSec;
            }
            if (sumSeg != totalSec) {
                long diff = totalSec - sumSeg;
                int maxIdx = 0;
                long maxVal = 0;
                for (int i = 0; i < segs.size(); i++) { long v = ((Number) segs.get(i)[2]).longValue(); if (v > maxVal) { maxVal = v; maxIdx = i; } }
                if (maxVal + diff > 0) segs.get(maxIdx)[2] = (int) (maxVal + diff);
                else { segs.clear(); segs.add(new Object[]{uid, qId, (int) totalSec, "qtime:legacy", Timestamp.valueOf(LocalDateTime.of(2026,12,20,12,0))}); }
            }
            long checkSum = segs.stream().mapToLong(r -> ((Number) r[2]).longValue()).sum();
            if (checkSum != totalSec) throw new IllegalStateException("分段秒数不守恒 bucket=" + bucket + " expect=" + totalSec + " actual=" + checkSum);
            timeQuestionsPlanned++;
            for (Object[] row : segs) { allTimeSegs.add(row); plannedSegSeconds += ((Number) row[2]).longValue(); }
        }

        // 3. 写入（非 dryRun）
        final Map<String, Integer> drillStateCounts = new TreeMap<>();
        int[] insertedAttempts = {0};
        Map<String, Integer> attemptsByUid = new TreeMap<>();
        if (!dryRun) {
            txTemplate.execute(status -> {
                int ins = 0;
                for (Map.Entry<String, List<AttemptCand>> en : candsByUid.entrySet()) {
                    String uid = en.getKey();
                    for (AttemptCand c : en.getValue()) {
                        jdbc.update("INSERT INTO studio_practice_attempt(uid, question_id, drill_view_id, scene, content_md, images_json, verdict, score, ai_review_json, created_at) " +
                                        "VALUES(?,?,NULL,'DRILL',?,CAST(? AS JSON),?,?,CAST(? AS JSON),?)",
                                uid, c.questionId(), c.contentMd(), c.imagesJson(), c.verdict(), c.score(), c.reviewJson(), Timestamp.valueOf(c.createdAt()));
                        ins++;
                        attemptsByUid.merge(uid, 1, Integer::sum);
                    }
                }
                insertedAttempts[0] = ins;

                // drill_state 四态：不覆盖已有非本次 legacy 产生的最新作答
                Map<String, String> legacyAttemptIds = new HashMap<>();
                for (Map<String, Object> r : jdbc.queryForList(
                        "SELECT a.id AS aid, a.uid, a.question_id AS qid FROM studio_practice_attempt a WHERE a.ai_review_json IS NOT NULL AND JSON_EXTRACT(a.ai_review_json,'$.legacyId') IS NOT NULL")) {
                    legacyAttemptIds.put(r.get("uid") + "|" + r.get("qid") + "|" + r.get("aid"), "1");
                }
                Set<Long> legacyAttemptIdSet = new HashSet<>();
                for (String k : legacyAttemptIds.keySet()) legacyAttemptIdSet.add(Long.parseLong(k.substring(k.lastIndexOf('|') + 1)));

                for (Map.Entry<String, Map<Long, String>> en : desiredStateByUid.entrySet()) {
                    String uid = en.getKey();
                    for (Map.Entry<Long, String> qe : en.getValue().entrySet()) {
                        long qId = qe.getKey();
                        String st = qe.getValue();
                        List<Map<String, Object>> cur = jdbc.queryForList("SELECT state, last_attempt_id FROM studio_drill_state WHERE uid=? AND question_id=?", uid, qId);
                        if (!cur.isEmpty() && cur.get(0).get("last_attempt_id") != null &&
                                !legacyAttemptIdSet.contains(((Number) cur.get(0).get("last_attempt_id")).longValue())) {
                            continue; // 用户迁移后真实作答的复现状态优先，不覆盖
                        }
                        List<Map<String, Object>> lastA = jdbc.queryForList("SELECT id FROM studio_practice_attempt WHERE uid=? AND question_id=? ORDER BY created_at DESC, id DESC LIMIT 1", uid, qId);
                        Object lastAid = lastA.isEmpty() ? null : lastA.get(0).get("id");
                        jdbc.update("INSERT INTO studio_drill_state(uid, question_id, state, last_attempt_id, updated_at) VALUES(?,?,?,?,NOW(3)) " +
                                "ON DUPLICATE KEY UPDATE state=VALUES(state), last_attempt_id=VALUES(last_attempt_id), updated_at=NOW(3)", uid, qId, st, lastAid);
                        drillStateCounts.merge(uid + ":" + st, 1, Integer::sum);
                    }
                }

                jdbc.update("DELETE FROM studio_study_time_log WHERE source='legacy' OR source LIKE 'qtime:%'");
                for (Object[] row : allTimeSegs) {
                    jdbc.update("INSERT INTO studio_study_time_log(uid, question_id, seconds, source, created_at) VALUES(?,?,?,?,?)", row);
                }
                return null;
            });
        }

        Map<String, List<String>> previewSamples = new TreeMap<>();
        for (Map.Entry<String, List<AttemptCand>> en : candsByUid.entrySet()) {
            List<String> list = new ArrayList<>();
            for (AttemptCand c : en.getValue().stream().limit(5).toList()) {
                list.add(c.questionId() + ":" + c.verdict() + "@" + c.createdAt());
            }
            previewSamples.put(en.getKey(), list);
        }

        report.put("plannedOrInsertedAttempts", candsByUid.values().stream().mapToInt(List::size).sum());
        report.put("attemptsByUid", dryRun ? dryRunCountByUid(candsByUid) : attemptsByUid);
        report.put("attemptPreviewSamples", previewSamples);
        report.put("skippedNonLearnerPoolRows", skippedNonLearnerPoolRows);
        report.put("unmappedPoolQidsSkipped", unmappedQids);
        report.put("unmappedPoolSamples", unmappedSamples.stream().limit(15).toList());
        report.put("drillStateByUidAndState", drillStateCounts.isEmpty() ? dryRunStateSummary(desiredStateByUid) : drillStateCounts);
        report.put("timeBucketsPlanned", timeQuestionsPlanned);
        report.put("timePaperBucketsAsNullQid", paperBucketsNullQid);
        report.put("timeUnresolvedQBucketsAsNullQid", unresolvedQBucketsNullQid);
        report.put("timeUnresolvedSamples", unresolvedSamples);
        report.put("timeLegacyRowsReplaced", existingLegacyRows.size());
        report.put("timeSegmentsTotal", allTimeSegs.size());
        report.put("timeLegacySecondsBefore", qtRows.stream().mapToLong(r -> r.get("total_seconds") != null ? ((Number) r.get("total_seconds")).longValue() : 0L).sum());
        report.put("timeSegmentSecondsAfter", plannedSegSeconds);
        report.put("timeTimerRowsPreserved", jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_time_log WHERE source='timer'", Integer.class));
        report.put("timeTimerSecondsPreserved", jdbc.queryForObject("SELECT COALESCE(SUM(seconds),0) FROM studio_study_time_log WHERE source='timer'", Long.class));
        report.put("unmappedTimeBucketsSkipped", 0);
        return report;
    }

    private Map<String, Integer> dryRunCountByUid(Map<String, List<AttemptCand>> cands) {
        Map<String, Integer> m = new TreeMap<>();
        for (Map.Entry<String, List<AttemptCand>> e : cands.entrySet()) m.put(e.getKey(), e.getValue().size());
        return m;
    }

    private Map<String, Integer> dryRunStateSummary(Map<String, Map<Long, String>> states) {
        Map<String, Integer> m = new TreeMap<>();
        for (Map.Entry<String, Map<Long, String>> e : states.entrySet()) {
            for (String s : e.getValue().values()) m.merge(e.getKey() + ":" + s, 1, Integer::sum);
        }
        return m;
    }

    private void collectSkip(String uid, String rawQid, Map<String, Map<Long, String>> out,
                             Map<String, QInfo> byQid, Map<String, List<Long>> mathBuckets) {
        Long qId = resolveQid(rawQid, byQid, mathBuckets);
        if (qId != null) out.computeIfAbsent(uid, k -> new HashMap<>()).put(qId, "SKIP");
    }

    private void mergeLatestState(Map<String, Map<Long, String>> states, Map<String, LocalDateTime> latestMap,
                                  String uid, long qId, String verdict, LocalDateTime at) {
        String k = uid + "|" + qId;
        LocalDateTime prev = latestMap.get(k);
        if (prev == null || !at.isBefore(prev)) {
            latestMap.put(k, at);
            states.computeIfAbsent(uid, kk -> new HashMap<>()).put(qId, verdict);
        }
    }


    private Long resolveQid(String raw, Map<String, QInfo> byQid, Map<String, List<Long>> mathBuckets) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.startsWith("408:") || s.startsWith("math:")) s = s.substring(s.indexOf(':') + 1);
        QInfo qi = byQid.get(s);
        if (qi != null) return qi.id();
        java.util.regex.Matcher ym = java.util.regex.Pattern.compile("^(\\d{4})-(选择|填空|解答)(\\d+)$").matcher(s);
        if (ym.matches()) {
            QInfo mq = byQid.get("M-" + ym.group(1) + "-" + ym.group(2) + Integer.parseInt(ym.group(3)));
            if (mq != null) return mq.id();
        }
        java.util.regex.Matcher hm = java.util.regex.Pattern.compile("(?:^|[^0-9])(\\d{4})-(\\d+)(?:[^0-9]|$)").matcher(s);
        if (hm.find()) {
            String cmk = "math-" + hm.group(1) + "-" + Integer.parseInt(hm.group(2));
            List<Long> ids = mathBuckets.get(cmk);
            if (ids != null && ids.size() == 1) return ids.get(0);
        }
        String mk = AiVersionRepairService.mathCanonicalKey(s);
        if (mk != null) {
            List<Long> ids = mathBuckets.get(mk);
            if (ids != null && ids.size() == 1) return ids.get(0);
        }
        return null;
    }

    private BigDecimal maxScoreOf(long qId, Map<Long, QInfo> byId) {
        QInfo qi = byId.get(qId);
        return qi != null ? qi.maxScore() : BigDecimal.ZERO;
    }

    private BigDecimal bd(JsonNode n) {
        if (n == null || n.isNull()) return BigDecimal.ZERO;
        try { return new BigDecimal(n.asText()); } catch (Exception e) { return BigDecimal.ZERO; }
    }

    private String imgsJson(JsonNode imgs) {
        if (imgs == null || !imgs.isArray()) return "[]";
        List<String> list = new ArrayList<>();
        for (JsonNode x : imgs) if (x.isTextual() && !x.asText().isBlank()) list.add(x.asText());
        return safeJson(list);
    }

    private LocalDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) return LocalDateTime.of(2026, 12, 1, 12, 0);
        String s = raw.trim();
        try {
            return LocalDateTime.ofInstant(Instant.parse(s), ZONE);
        } catch (Exception ignored) {}
        try {
            return OffsetDateTime.parse(s).atZoneSameInstant(ZONE).toLocalDateTime();
        } catch (Exception ignored) {}
        try {
            if (s.length() >= 19) return LocalDateTime.parse(s.substring(0, 19));
            if (s.length() >= 10) return LocalDate.parse(s.substring(0, 10)).atTime(12, 0);
        } catch (Exception ignored) {}
        return LocalDateTime.of(2026, 12, 1, 12, 0);
    }

    private JsonNode decodeState(String raw) throws Exception {
        Object o = om.readValue(raw, Object.class);
        int guard = 0;
        while (o instanceof String s && guard++ < 4) {
            String t = s.trim();
            if (!t.startsWith("{") && !t.startsWith("[") && !t.startsWith("\"")) break;
            o = om.readValue(t, Object.class);
        }
        return om.valueToTree(o);
    }

    private String safeJson(Object o) {
        try { return om.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private String shortHash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] b = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 10; i++) sb.append(String.format("%02x", b[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}

