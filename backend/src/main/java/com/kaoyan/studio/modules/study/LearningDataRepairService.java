package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
            String mk = mathCanonicalKey(qid);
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
                    // V28 隔离：已进入新复现轮次题项的题目，其四态由轮次作答维护，旧数据修复绝不覆盖
                    Set<Long> roundQids = new HashSet<>(jdbc.queryForList(
                            "SELECT DISTINCT ri.question_id FROM studio_drill_round_item ri JOIN studio_drill_round r ON r.id=ri.round_id WHERE r.uid=?",
                            Long.class, uid));
                    for (Map.Entry<Long, String> qe : en.getValue().entrySet()) {
                        long qId = qe.getKey();
                        if (roundQids.contains(qId)) continue;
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
        String mk = mathCanonicalKey(s);
        if (mk != null) {
            List<Long> ids = mathBuckets.get(mk);
            if (ids != null && ids.size() == 1) return ids.get(0);
        }
        return null;
    }

    private static String mathCanonicalKey(String s) {
        if (s == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(?:M|math)-(\\d{4})-(.+)$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(s.trim());
        if (!m.matches()) return null;
        java.util.regex.Matcher num = java.util.regex.Pattern.compile("(\\d+)\\s*$").matcher(m.group(2));
        if (!num.find()) return null;
        return "math-" + m.group(1) + "-" + Integer.parseInt(num.group(1));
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

    // ==================== 旧项目复现历史精确重迁（四态 + 复现/首刷分离 + 共用历史） ====================

    private record CleanHistRow(String legacyKey, String legacySource, long questionId, String scene,
                                String contentMd, String imagesJson, String verdict, BigDecimal score,
                                String reviewJson, LocalDateTime createdAt) {}

    /**
     * 重迁旧项目复现历史：
     * 1) 清除此前混入首刷的旧导入行（仅删 ai_review_json.legacySource 非空的导入行，绝不动新系统真实作答）；
     * 2) 408-pool-v2 中 src 以 drill 开头才是复现（其余为首刷来源 scene=FIRST_LEGACY）；数学按 flags 是否含 drill（含 reviewOf 回溯）区分；
     * 3) 补齐 408/数学复现图片、跳过标记（含 SKIP 历史行与 SKIP 日志，支持撤回跳过），并据此重算全局四态。
     * 幂等：按固定 legacyKey/来源重建，重复执行结果一致；手动 UNSEEN/UNSKIP 新操作若晚于最近复现记录则保留不覆盖。
     */
    public Map<String, Object> reconcileLegacyDrillHistory(boolean dryRun) {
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
            String mk = mathCanonicalKey(qid);
            if (mk != null) mathBuckets.computeIfAbsent(mk, k -> new ArrayList<>()).add(id);
        }

        Set<String> learnerUids = new HashSet<>(jdbc.queryForList("SELECT id FROM studio_sys_user WHERE username <> 'gate'", String.class));
        List<Map<String, Object>> seRows = jdbc.queryForList(
                "SELECT uid, state_key, ts, CAST(value_json AS CHAR) AS v FROM state_entry WHERE state_key IN " +
                        "('408-pool-v2','math-pool-v2','408-drill-session','math-drill-session','408-drill-skips','math-drill-skips')");

        Map<String, Map<String, CleanHistRow>> histByUid = new TreeMap<>();
        Map<String, Set<Long>> skipQidsByUid = new TreeMap<>();
        Map<String, LocalDateTime> skipTimeByUid = new TreeMap<>();
        int unmappedCount = 0;

        for (Map<String, Object> se : seRows) {
            String uid = String.valueOf(se.get("uid"));
            if (!learnerUids.contains(uid)) continue;
            String key = String.valueOf(se.get("state_key"));
            JsonNode root;
            try { root = decodeState(String.valueOf(se.get("v"))); } catch (Exception e) { continue; }
            if (root == null || root.isNull()) continue;
            Map<String, CleanHistRow> map = histByUid.computeIfAbsent(uid, k -> new TreeMap<>());
            Set<Long> skipSet = skipQidsByUid.computeIfAbsent(uid, k -> new TreeSet<>());

            if ("408-pool-v2".equals(key) && root.isObject()) {
                java.util.Iterator<String> fn = root.fieldNames();
                while (fn.hasNext()) {
                    String rawQid = fn.next();
                    Long qId = resolveQid(rawQid, byQid, mathBuckets);
                    if (qId == null) { unmappedCount++; continue; }
                    QInfo qi = byId.get(qId);
                    BigDecimal maxS = qi != null && qi.maxScore() != null && qi.maxScore().signum() > 0 ? qi.maxScore() : BigDecimal.TEN;
                    JsonNode hist = root.path(rawQid).path("hist");
                    if (!hist.isArray()) continue;
                    int idx = 0;
                    for (JsonNode h : hist) {
                        int curIdx = idx++;
                        String src = h.path("src").isTextual() ? h.path("src").asText() : "";
                        boolean isDrill = src.startsWith("drill");
                        String content = h.path("a").isTextual() ? h.path("a").asText("") : (h.path("text").isTextual() ? h.path("text").asText("") : "");
                        String atText = h.path("at").isTextual() ? h.path("at").asText("") : "";
                        String dText = h.path("d").isTextual() ? h.path("d").asText("") : "";
                        LocalDateTime at = parseTime(!atText.isBlank() ? atText : (!dText.isBlank() ? dText : "2026-11-23"));
                        boolean okBool = h.path("ok").asBoolean(false);
                        BigDecimal score = null;
                        if (h.path("score").isNumber()) score = bd(h.get("score"));
                        else if (h.path("ai").path("score").isNumber()) score = bd(h.path("ai").get("score"));
                        else if (h.path("review").path("score").isNumber()) score = bd(h.path("review").get("score"));
                        else score = okBool ? maxS : BigDecimal.ZERO;
                        BigDecimal effMax = score != null && score.compareTo(maxS) > 0 ? score : maxS;
                        String verdict = (score != null && score.compareTo(effMax) >= 0) || (score == null && okBool) ? "OK" : "WRONG";

                        Map<String, Object> review = new LinkedHashMap<>();
                        String note = firstTextOf(h.get("note_md"), h.path("ai").get("noteMd"), h.path("ai").get("comment"), h.path("review").get("noteMd"), h.get("comment"));
                        if (!note.isBlank()) review.put("noteMd", note);
                        if (h.path("ai").isObject()) review.put("ai", h.path("ai"));
                        review.put("maxScore", maxS);
                        review.put("src", src.isBlank() ? "首刷" : src);
                        review.put("legacyImport", true);
                        review.put("legacySource", "408-pool-v2");
                        String legacyId = "408p-" + qId + "-" + (!atText.isBlank() ? atText : dText + "-" + curIdx);
                        review.put("legacyId", legacyId);
                        String lk = "408p:" + qId + ":" + legacyId;
                        if (!map.containsKey(lk)) {
                            map.put(lk, new CleanHistRow(lk, "408-pool-v2", qId, isDrill ? "DRILL" : "FIRST_LEGACY",
                                    content, mergeImagesJson(h.path("imgs"), content), verdict,
                                    score != null ? score : BigDecimal.ZERO, safeJson(review), at));
                        }
                    }
                }
            } else if ("math-pool-v2".equals(key) && root.path("attempts").isArray()) {
                Map<String, JsonNode> byAttId = new HashMap<>();
                for (JsonNode a : root.path("attempts")) if (a.path("id").isTextual()) byAttId.put(a.get("id").asText(), a);
                for (JsonNode a : root.path("attempts")) {
                    String rawQid = a.path("qid").asText("");
                    Long qId = resolveQid(rawQid, byQid, mathBuckets);
                    if (qId == null) { unmappedCount++; continue; }
                    QInfo qi = byId.get(qId);
                    BigDecimal maxS = qi != null && qi.maxScore() != null && qi.maxScore().signum() > 0 ? qi.maxScore() : BigDecimal.TEN;
                    BigDecimal full = a.path("full").isNumber() && a.get("full").decimalValue().signum() > 0 ? bd(a.get("full")) : maxS;
                    BigDecimal score = a.path("score").isNumber() ? bd(a.get("score")) : BigDecimal.ZERO;
                    boolean isDrill = isMathDrillFlags(a, byAttId);
                    String content = a.path("input").path("text").isTextual() ? a.path("input").get("text").asText() : a.path("text").asText("");
                    LocalDateTime at = parseTime(a.path("at").asText(""));
                    String verdict = score.compareTo(full) >= 0 && full.signum() > 0 ? "OK" : "WRONG";

                    Map<String, Object> review = new LinkedHashMap<>();
                    review.put("maxScore", full);
                    String note = mathNoteText(a);
                    if (!note.isBlank()) review.put("noteMd", note);
                    if (a.path("points").isArray()) review.put("points", a.get("points"));
                    if (a.path("flags").isArray()) {
                        List<String> flags = new ArrayList<>();
                        for (JsonNode f : a.get("flags")) flags.add(f.asText());
                        review.put("flags", flags);
                    }
                    review.put("legacyImport", true);
                    review.put("legacySource", "math-pool-v2");
                    String attId = a.path("id").asText("").trim();
                    if (attId.isEmpty()) attId = "math-" + shortHash(a.toString());
                    review.put("legacyId", attId);
                    String lk = "mathp:" + attId;
                    if (!map.containsKey(lk)) {
                        map.put(lk, new CleanHistRow(lk, "math-pool-v2", qId, isDrill ? "DRILL" : "FIRST_LEGACY",
                                content, mergeImagesJson(a.path("input").path("imgs"), content), verdict, score, safeJson(review), at));
                    }
                }
            } else if ("408-drill-session".equals(key) || "math-drill-session".equals(key)) {
                JsonNode cur = root.path("current");
                String updatedRaw = root.path("updatedAt").asText(cur.path("updatedAt").asText(""));
                LocalDateTime sessTime = parseTime(!updatedRaw.isBlank() ? updatedRaw : "2026-12-20");
                JsonNode skips = cur.path("skips");
                if (skips.isArray()) for (JsonNode sk : skips) {
                    if (sk.isTextual()) {
                        Long qId = resolveQid(sk.asText(), byQid, mathBuckets);
                        if (qId != null) skipSet.add(qId);
                    }
                }
                JsonNode slots = cur.path("slots");
                if (slots.isObject()) {
                    java.util.Iterator<Map.Entry<String, JsonNode>> it = slots.fields();
                    while (it.hasNext()) {
                        Map.Entry<String, JsonNode> en = it.next();
                        JsonNode sl = en.getValue();
                        if (!sl.path("judged").asBoolean(false)) continue;
                        String text = sl.path("text").isTextual() ? sl.path("text").asText("") : "";
                        String picked = sl.path("picked").isTextual() ? sl.path("picked").asText("") : "";
                        String content = !text.isBlank() ? text : picked;
                        if (content.isBlank()) continue;
                        Long qId = resolveQid(en.getKey(), byQid, mathBuckets);
                        if (qId == null) continue;
                        QInfo qi = byId.get(qId);
                        BigDecimal maxS = qi != null && qi.maxScore() != null && qi.maxScore().signum() > 0 ? qi.maxScore() : BigDecimal.TEN;
                        boolean ok = sl.path("ok").asBoolean(false);
                        BigDecimal score = sl.path("ai").path("score").isNumber() ? bd(sl.path("ai").get("score")) : (ok ? maxS : BigDecimal.ZERO);
                        String verdict = score.compareTo(maxS) >= 0 && maxS.signum() > 0 ? "OK" : "WRONG";
                        final String cNorm = content.trim();
                        final long fq = qId;
                        boolean alreadyInPool = map.values().stream().anyMatch(r -> r.questionId() == fq && "DRILL".equals(r.scene())
                                && cNorm.equals(r.contentMd().trim()));
                        if (alreadyInPool) continue;
                        String lk = "sess:" + qId + ":" + shortHash(cNorm + "|" + sessTime.toLocalDate());
                        if (!map.containsKey(lk)) {
                            Map<String, Object> review = new LinkedHashMap<>();
                            review.put("maxScore", maxS);
                            if (sl.path("ai").isObject()) {
                                String n = firstTextOf(sl.path("ai").get("noteMd"), sl.path("ai").get("comment"));
                                if (!n.isBlank()) review.put("noteMd", n);
                                review.put("ai", sl.get("ai"));
                            }
                            review.put("legacyImport", true);
                            review.put("legacySource", key);
                            review.put("legacyId", lk);
                            map.put(lk, new CleanHistRow(lk, key, qId, "DRILL", content,
                                    mergeImagesJson(sl.path("imgs"), content), verdict, score, safeJson(review), sessTime));
                        }
                    }
                }
            } else if ("408-drill-skips".equals(key) || "math-drill-skips".equals(key)) {
                long tsMs = se.get("ts") != null ? ((Number) se.get("ts")).longValue() : 0L;
                LocalDateTime skipAt = tsMs > 1700000000000L
                        ? LocalDateTime.ofInstant(Instant.ofEpochMilli(tsMs), ZONE)
                        : LocalDateTime.of(2026, 12, 22, 12, 0);
                LocalDateTime prevSkipAt = skipTimeByUid.get(uid);
                if (prevSkipAt == null || skipAt.isAfter(prevSkipAt)) skipTimeByUid.put(uid, skipAt);
                if (root.isArray()) for (JsonNode sk : root) {
                    if (sk.isTextual()) {
                        Long qId = resolveQid(sk.asText(), byQid, mathBuckets);
                        if (qId != null) skipSet.add(qId);
                    }
                }
            }
        }

        Map<String, Integer> summary = new TreeMap<>();
        summary.put("plannedDrillRows", 0);
        summary.put("plannedFirstLegacyRows", 0);
        summary.put("plannedSkipRows", 0);
        int plannedTotal = 0;
        for (String uid : learnerUids) {
            Map<String, CleanHistRow> map = histByUid.getOrDefault(uid, Map.of());
            for (CleanHistRow r : map.values()) {
                if ("DRILL".equals(r.scene())) summary.merge("plannedDrillRows", 1, Integer::sum);
                else summary.merge("plannedFirstLegacyRows", 1, Integer::sum);
            }
            plannedTotal += map.size();
            int sk = skipQidsByUid.getOrDefault(uid, Set.of()).size();
            summary.put("plannedSkipRows", summary.get("plannedSkipRows") + sk);
        }

        final Map<String, Map<String, CleanHistRow>> finalHist = histByUid;
        final Map<String, Set<Long>> finalSkips = skipQidsByUid;
        final Map<String, LocalDateTime> finalSkipTime = skipTimeByUid;

        if (!dryRun) {
            for (String uid : learnerUids) {
                txTemplate.executeWithoutResult(status -> {
                    Map<String, CleanHistRow> rows = finalHist.getOrDefault(uid, Map.of());
                    Set<Long> skQids = finalSkips.getOrDefault(uid, Set.of());
                    LocalDateTime baseSkipTime = finalSkipTime.getOrDefault(uid, LocalDateTime.of(2026, 12, 22, 12, 0));

                    jdbc.update("UPDATE studio_drill_state SET last_attempt_id=NULL WHERE uid=?", uid);
                    jdbc.update("DELETE FROM studio_drill_state_log WHERE uid=? AND detail='旧项目跳过状态导入'", uid);
                    jdbc.update("DELETE FROM studio_practice_attempt WHERE uid=? AND JSON_EXTRACT(ai_review_json, '$.legacySource') IS NOT NULL", uid);
                    // 跳过不算作答、不写作答历史：清掉历史遗留的 SKIP 档案行（含旧导入的 legacy-skip）
                    jdbc.update("DELETE FROM studio_practice_attempt WHERE uid=? AND scene='DRILL' AND verdict='SKIP'", uid);

                    List<CleanHistRow> ordered = new ArrayList<>(rows.values());
                    ordered.sort(Comparator.comparing(CleanHistRow::createdAt));
                    for (CleanHistRow r : ordered) {
                        jdbc.update("INSERT INTO studio_practice_attempt(uid, question_id, drill_view_id, scene, content_md, images_json, verdict, score, ai_review_json, created_at) " +
                                        "VALUES(?, ?, NULL, ?, ?, CAST(? AS JSON), ?, ?, CAST(? AS JSON), ?)",
                                uid, r.questionId(), r.scene(), r.contentMd(), r.imagesJson(), r.verdict(),
                                r.score() != null ? r.score().setScale(2, java.math.RoundingMode.HALF_UP) : null,
                                r.reviewJson(), Timestamp.valueOf(r.createdAt()));
                    }

                    jdbc.update("INSERT IGNORE INTO studio_drill_state(uid, question_id, state, draft_active, updated_at) SELECT DISTINCT ?, question_id, 'UNSEEN', 1, NOW(3) FROM studio_practice_attempt WHERE uid=? AND scene='DRILL'", uid, uid);
                    List<Long> allQids = jdbc.queryForList("SELECT DISTINCT question_id FROM studio_practice_attempt WHERE uid=? AND scene='DRILL' UNION SELECT question_id FROM studio_drill_state WHERE uid=?",
                            Long.class, uid, uid);
                    for (Long qid : allQids) {
                        // 最新一次状态操作（跳过/撤回跳过/重置）若晚于最新一份非跳过作答，以状态操作为准；否则按旧项目复现历史 + 旧跳过标记重算
                        List<Map<String, Object>> logs = jdbc.queryForList(
                                "SELECT action, created_at FROM studio_drill_state_log WHERE uid=? AND question_id=? ORDER BY id DESC LIMIT 1", uid, qid);
                        Map<String, Object> latestLog = logs.isEmpty() ? null : logs.get(0);
                        LocalDateTime logAt = latestLog != null ? toLdt(latestLog.get("created_at")) : null;
                        Map<String, Object> latestAtt = jdbc.queryForList(
                                "SELECT id, verdict, created_at FROM studio_practice_attempt WHERE uid=? AND question_id=? AND scene='DRILL' AND verdict IN ('OK','WRONG') ORDER BY created_at DESC, id DESC LIMIT 1",
                                uid, qid).stream().findFirst().orElse(null);
                        LocalDateTime attAt = latestAtt != null ? toLdt(latestAtt.get("created_at")) : null;
                        if (latestLog != null && logAt != null && (attAt == null || logAt.isAfter(attAt))) {
                            String act = String.valueOf(latestLog.get("action"));
                            if ("SKIP".equals(act)) {
                                jdbc.update("UPDATE studio_drill_state SET state='SKIP', last_attempt_id=NULL, draft_active=0, draft_answer=COALESCE(draft_answer,''), updated_at=NOW(3) WHERE uid=? AND question_id=?", uid, qid);
                            } else {
                                // 较新的撤回跳过 / 选题重刷：尊重用户操作，落到未复现（可作答）
                                jdbc.update("UPDATE studio_drill_state SET state='UNSEEN', last_attempt_id=NULL, draft_active=1, draft_answer=COALESCE(draft_answer,''), updated_at=NOW(3) WHERE uid=? AND question_id=?", uid, qid);
                            }
                            continue;
                        }
                        if (latestAtt == null) {
                            if (skQids.contains(qid)) {
                                // 旧项目「跳过」只占从没复现过的题：四态记跳过，不写作答档案
                                jdbc.update("UPDATE studio_drill_state SET state='SKIP', last_attempt_id=NULL, draft_active=0, draft_answer=COALESCE(draft_answer,''), updated_at=NOW(3) WHERE uid=? AND question_id=?", uid, qid);
                            } else {
                                jdbc.update("UPDATE studio_drill_state SET state='UNSEEN', last_attempt_id=NULL, draft_active=1, draft_answer=COALESCE(draft_answer,''), updated_at=NOW(3) WHERE uid=? AND question_id=?", uid, qid);
                            }
                        } else {
                            String v = String.valueOf(latestAtt.get("verdict"));
                            String st = "OK".equals(v) ? "OK" : "WRONG";
                            jdbc.update("UPDATE studio_drill_state SET state=?, last_attempt_id=?, draft_active=0, draft_answer=NULL, updated_at=NOW(3) WHERE uid=? AND question_id=?",
                                    st, latestAtt.get("id"), uid, qid);
                        }
                    }
                    // 从未有任何复现提交的 UNSEEN 行：确保不残留 last_attempt_id
                    jdbc.update("UPDATE studio_drill_state ds SET ds.last_attempt_id=NULL, ds.draft_active=1 WHERE ds.uid=? AND ds.state='UNSEEN' AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT question_id FROM studio_practice_attempt WHERE uid=? AND scene='DRILL' AND verdict IN ('OK','WRONG')) t WHERE t.question_id=ds.question_id)", uid, uid);
                    jdbc.update("UPDATE studio_drill_state ds SET ds.record_count=(SELECT COUNT(*) FROM studio_practice_attempt pa WHERE pa.uid=ds.uid AND pa.question_id=ds.question_id AND pa.scene='DRILL' AND pa.verdict <> 'SKIP') WHERE ds.uid=?", uid);
                });
            }
        }

        Map<String, Object> out = new LinkedHashMap<>(summary);
        out.put("dryRun", dryRun);
        out.put("plannedQuestions", plannedTotal);
        out.put("unmappedQidsSkipped", unmappedCount);
        if (!dryRun) {
            List<Map<String, Object>> stateCounts = jdbc.queryForList("SELECT state, COUNT(*) AS cnt FROM studio_drill_state WHERE uid IN (SELECT id FROM studio_sys_user WHERE username <> 'gate') GROUP BY state");
            Map<String, Long> m = new LinkedHashMap<>();
            for (Map<String, Object> r : stateCounts) m.put(String.valueOf(r.get("state")), ((Number) r.get("cnt")).longValue());
            out.put("stateCountsInDb", m);
            List<Map<String, Object>> sceneCounts = jdbc.queryForList("SELECT scene, verdict, COUNT(*) AS cnt FROM studio_practice_attempt WHERE uid IN (SELECT id FROM studio_sys_user WHERE username <> 'gate') GROUP BY scene, verdict");
            List<String> sc = new ArrayList<>();
            for (Map<String, Object> r : sceneCounts) sc.add(r.get("scene") + "/" + r.get("verdict") + "=" + r.get("cnt"));
            out.put("attemptCountsInDb", sc);
        }
        return out;
    }

    /**
     * 跳过数据清理与修复（幂等，可重复执行）：
     * 1) 删除所有复现 SKIP 档案行（跳过不算作答、不写作答历史），并清掉状态日志里对已删档案的悬挂引用；
     * 2) 跳过态一律不挂作答档案（last_attempt_id=NULL）；
     * 3) 修正「最新状态操作是撤回跳过（UNSKIP），却因旧逻辑被恢复成对/错」的异常行：回到未复现（可作答）；
     * 4) 对/错态若 last_attempt_id 为空或与当前结论不匹配，指回该题最近一份对应结论的复现档案；
     * 5) 按非跳过档案数重算 record_count。
     */
    public Map<String, Object> cleanupSkipArtifacts(boolean dryRun) {
        List<Long> skipAttemptIds = jdbc.queryForList(
                "SELECT id FROM studio_practice_attempt WHERE scene='DRILL' AND verdict='SKIP'", Long.class);

        // 最新状态操作为 UNSKIP，但当前四态不是 UNSEEN（且该次撤回之后没有更新的判分提交）的异常行
        List<Map<String, Object>> unskipWrongRows = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT uid, question_id, state, last_attempt_id FROM studio_drill_state WHERE state <> 'UNSEEN'")) {
            String uid = String.valueOf(row.get("uid"));
            Long qid = ((Number) row.get("question_id")).longValue();
            List<Map<String, Object>> logs = jdbc.queryForList(
                    "SELECT action, created_at FROM studio_drill_state_log WHERE uid=? AND question_id=? ORDER BY id DESC LIMIT 1", uid, qid);
            if (logs.isEmpty() || !"UNSKIP".equals(String.valueOf(logs.get(0).get("action")))) continue;
            LocalDateTime logAt = toLdt(logs.get(0).get("created_at"));
            Integer newer = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_practice_attempt WHERE uid=? AND question_id=? AND scene='DRILL' AND verdict IN ('OK','WRONG') AND created_at > ?",
                    Integer.class, uid, qid, logAt != null ? Timestamp.valueOf(logAt) : new Timestamp(0));
            if (newer == null || newer == 0) unskipWrongRows.add(row);
        }

        // 对/错态但 last_attempt_id 缺失或指向非对应结论档案的行
        List<Map<String, Object>> brokenOkWrongRows = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT uid, question_id, state, last_attempt_id FROM studio_drill_state WHERE state IN ('OK','WRONG')")) {
            String uid = String.valueOf(row.get("uid"));
            Long qid = ((Number) row.get("question_id")).longValue();
            String st = String.valueOf(row.get("state"));
            Object lai = row.get("last_attempt_id");
            boolean mine = false;
            if (lai instanceof Number n) {
                Integer ok = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM studio_practice_attempt WHERE id=? AND uid=? AND question_id=? AND verdict=? AND scene='DRILL'",
                        Integer.class, n.longValue(), uid, qid, st);
                mine = ok != null && ok > 0;
            }
            if (mine) continue;
            Integer any = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_practice_attempt WHERE uid=? AND question_id=? AND scene='DRILL' AND verdict=?",
                    Integer.class, uid, qid, st);
            if (any != null && any > 0) brokenOkWrongRows.add(row);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dryRun", dryRun);
        out.put("skipAttemptRows", skipAttemptIds.size());
        out.put("unskipWrongRows", unskipWrongRows.size());
        out.put("brokenOkWrongRows", brokenOkWrongRows.size());
        if (dryRun) return out;

        txTemplate.executeWithoutResult(st -> {
            // 1) 删除 SKIP 档案
            jdbc.update("DELETE FROM studio_practice_attempt WHERE scene='DRILL' AND verdict='SKIP'");
            // 清悬挂引用
            jdbc.update("UPDATE studio_drill_state_log SET after_attempt_id=NULL WHERE after_attempt_id IS NOT NULL AND after_attempt_id NOT IN (SELECT id FROM studio_practice_attempt)");
            jdbc.update("UPDATE studio_drill_state_log SET before_attempt_id=NULL WHERE before_attempt_id IS NOT NULL AND before_attempt_id NOT IN (SELECT id FROM studio_practice_attempt)");
            // 2) 跳过态不挂作答档案
            jdbc.update("UPDATE studio_drill_state SET last_attempt_id=NULL, draft_active=0, draft_answer=COALESCE(draft_answer,'') WHERE state='SKIP'");
            // 3) 撤回跳过异常行回到未复现
            for (Map<String, Object> row : unskipWrongRows) {
                jdbc.update("UPDATE studio_drill_state SET state='UNSEEN', last_attempt_id=NULL, draft_active=1, draft_answer=COALESCE(draft_answer,''), updated_at=NOW(3) WHERE uid=? AND question_id=?",
                        row.get("uid"), row.get("question_id"));
            }
            // 4) 对/错态指回最近一份对应结论的档案
            for (Map<String, Object> row : brokenOkWrongRows) {
                List<Long> ids = jdbc.query("SELECT id FROM studio_practice_attempt WHERE uid=? AND question_id=? AND scene='DRILL' AND verdict=? ORDER BY created_at DESC, id DESC LIMIT 1",
                        (rs, i) -> rs.getLong(1), row.get("uid"), row.get("question_id"), row.get("state"));
                if (!ids.isEmpty()) {
                    jdbc.update("UPDATE studio_drill_state SET last_attempt_id=?, draft_active=0, updated_at=NOW(3) WHERE uid=? AND question_id=?",
                            ids.get(0), row.get("uid"), row.get("question_id"));
                }
            }
            // 5) 重算 record_count（仅统计非跳过档案）
            jdbc.update("UPDATE studio_drill_state ds SET ds.record_count=(SELECT COUNT(*) FROM studio_practice_attempt pa WHERE pa.uid=ds.uid AND pa.question_id=ds.question_id AND pa.scene='DRILL' AND pa.verdict <> 'SKIP')");
        });

        out.put("stateCountsInDb", jdbc.queryForMap("SELECT SUM(state='UNSEEN') unseen, SUM(state='OK') ok, SUM(state='WRONG') wrong, SUM(state='SKIP') skip FROM studio_drill_state"));
        out.put("skipAttemptsLeft", jdbc.queryForObject("SELECT COUNT(*) FROM studio_practice_attempt WHERE scene='DRILL' AND verdict='SKIP'", Integer.class));
        return out;
    }

    /** 兼容驱动对 DATETIME 的两种返回类型（LocalDateTime / Timestamp） */
    private static LocalDateTime toLdt(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime ldt) return ldt;
        if (v instanceof Timestamp ts) return ts.toLocalDateTime();
        return null;
    }

    private boolean isMathDrillFlags(JsonNode a, Map<String, JsonNode> byAttId) {
        JsonNode flags = a.path("flags");
        if (!flags.isArray()) return false;
        boolean isReview = false;
        for (JsonNode f : flags) {
            String s = f.asText("");
            if ("drill".equals(s) || s.startsWith("drill-")) return true;
            if ("review".equals(s)) isReview = true;
        }
        if (isReview) {
            String reviewOf = a.path("reviewOf").asText("");
            if (!reviewOf.isBlank()) {
                JsonNode orig = byAttId.get(reviewOf);
                if (orig != null) return isMathDrillFlags(orig, byAttId);
            }
        }
        return false;
    }

    private String mathNoteText(JsonNode a) {
        StringBuilder sb = new StringBuilder();
        String err = a.path("error").isTextual() ? a.path("error").asText("") : "";
        String correct = a.path("correct").isTextual() ? a.path("correct").asText("") : "";
        String next = a.path("next").isTextual() ? a.path("next").asText("") : "";
        if (!err.isBlank()) sb.append("失分原因：").append(err).append('\n');
        if (!correct.isBlank()) sb.append("正确思路：").append(correct).append('\n');
        if (!next.isBlank()) sb.append("改进建议：").append(next);
        String out = sb.toString().trim();
        return out.length() > 2500 ? out.substring(0, 2500) : out;
    }

    private String mergeImagesJson(JsonNode imgsNode, String text) {
        Set<String> urls = new LinkedHashSet<>();
        if (imgsNode != null && imgsNode.isArray()) {
            for (JsonNode x : imgsNode) if (x.isTextual() && !x.asText().isBlank()) urls.add(x.asText());
        }
        if (text != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("!\\[[^\\]]*\\]\\s*\\(([^)\\s]+)\\)").matcher(text);
            while (m.find()) urls.add(m.group(1));
        }
        return safeJson(new ArrayList<>(urls));
    }

    private String firstTextOf(JsonNode... nodes) {
        for (JsonNode n : nodes) if (n != null && n.isTextual() && !n.asText().isBlank()) return n.asText();
        return "";
    }

}
