package com.kaoyan.studio.modules.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 业务索引服务：把题目 / 笔记 / 学习画像编入知识层（每个用户每种来源一张「自动索引文档」）。
 * - 增量：只重建 content_hash 变化的来源条目；
 * - 全量：先清空该用户自动索引文档的分块再重建；
 * - 进度与失败原因写 studio_kb_sync_job，前端「索引同步」页可直接查看。
 */
@Service
public class KbIndexService {

    private static final Map<String, String> DOC_TITLES = Map.of(
            "QUESTION", "题目索引（自动生成）",
            "NOTE", "笔记索引（自动生成）",
            "STATS", "学习画像（自动生成）");

    private final JdbcTemplate jdbc;
    private final KbSourceExtractor extractor;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public KbIndexService(JdbcTemplate jdbc, KbSourceExtractor extractor) {
        this.jdbc = jdbc;
        this.extractor = extractor;
    }

    private String uid() {
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        return uid;
    }

    public Map<String, Object> sync(String kind) {
        String uid = uid();
        String k = "FULL".equalsIgnoreCase(kind) ? "FULL" : "INCR";
        jdbc.update("INSERT INTO studio_kb_sync_job(uid, kind, state, total, done, failed, message) VALUES(?,?,'RUNNING',0,0,0,NULL)", uid, k);
        Long jobId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        int total = 0, done = 0, failed = 0;
        try {
            List<KbSourceExtractor.SourceItem> items = new ArrayList<>();
            items.addAll(extractor.collectQuestions());
            items.addAll(extractor.collectNotes(uid));
            items.add(extractor.collectStats(uid));
            total = items.size();
            jdbc.update("UPDATE studio_kb_sync_job SET total=? WHERE id=?", total, jobId);

            Map<String, List<KbSourceExtractor.SourceItem>> byType = new LinkedHashMap<>();
            for (KbSourceExtractor.SourceItem it : items) {
                byType.computeIfAbsent(it.refType(), x -> new ArrayList<>()).add(it);
            }
            for (String refType : List.of("QUESTION", "NOTE", "STATS")) {
                List<KbSourceExtractor.SourceItem> group = byType.getOrDefault(refType, List.of());
                long docId = ensureIndexDoc(uid, refType, k);
                if ("FULL".equals(k)) jdbc.update("DELETE FROM studio_kb_chunk WHERE doc_id=?", docId);
                Set<String> alive = new HashSet<>();
                int ord = nextOrd(docId);
                for (KbSourceExtractor.SourceItem it : group) {
                    alive.add(it.refId());
                    try {
                        ord = applyItem(uid, docId, ord, it, k);
                        done++;
                    } catch (Exception e) {
                        failed++;
                    }
                }
                removeOrphans(uid, docId, alive);
                Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_chunk WHERE doc_id=?", Integer.class, docId);
                jdbc.update("UPDATE studio_kb_document SET chunk_count=?, status='READY', char_count=(SELECT COALESCE(SUM(char_len),0) FROM studio_kb_chunk WHERE doc_id=?) WHERE id=?",
                        cnt == null ? 0 : cnt, docId, docId);
            }
            jdbc.update("UPDATE studio_kb_sync_job SET state='DONE', done=?, failed=?, finished_at=NOW(3), message=? WHERE id=?",
                    done, failed, "已编入 " + done + " 条来源" + (failed > 0 ? "，失败 " + failed + " 条" : ""), jobId);
        } catch (Exception e) {
            jdbc.update("UPDATE studio_kb_sync_job SET state='FAILED', done=?, failed=?, finished_at=NOW(3), message=? WHERE id=?",
                    done, failed, String.valueOf(e.getMessage()).length() > 480 ? String.valueOf(e.getMessage()).substring(0, 480) : String.valueOf(e.getMessage()), jobId);
            throw new BizException(500, "索引同步失败：" + e.getMessage());
        }
        return job(jobId);
    }

    private int nextOrd(long docId) {
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(ord),-1) FROM studio_kb_chunk WHERE doc_id=?", Integer.class, docId);
        return (max == null ? -1 : max) + 1;
    }

    private int applyItem(String uid, long docId, int ord, KbSourceExtractor.SourceItem it, String kind) throws Exception {
        String hash = KbService.sha256(it.heading() + "\n" + it.text());
        List<Map<String, Object>> exist = jdbc.queryForList(
                "SELECT id, content_hash AS hash, doc_id AS docId FROM studio_kb_source WHERE ref_type=? AND ref_id=? AND uid=?",
                it.refType(), it.refId(), uid);
        boolean sameDoc = !exist.isEmpty() && Objects.equals(num(exist.get(0).get("docId")), docId);
        if ("INCR".equals(kind) && sameDoc && Objects.equals(String.valueOf(exist.get(0).get("hash")), hash)) {
            Integer chunkCnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_kb_chunk WHERE doc_id=? AND JSON_UNQUOTE(JSON_EXTRACT(meta_json,'$.refId'))=?",
                    Integer.class, docId, it.refId());
            if (chunkCnt != null && chunkCnt > 0) return ord;
        }
        jdbc.update("DELETE FROM studio_kb_chunk WHERE doc_id=? AND JSON_UNQUOTE(JSON_EXTRACT(meta_json,'$.refId'))=?",
                docId, it.refId());
        jdbc.update("INSERT INTO studio_kb_chunk(doc_id, ord, kind, heading, text, char_len, meta_json) VALUES(?,?,?,?,?,?,?)",
                docId, ord, "TEXT", it.heading(), it.text(), it.text().length(), objectMapper.writeValueAsString(it.meta()));
        if (exist.isEmpty()) {
            jdbc.update("INSERT INTO studio_kb_source(ref_type, ref_id, uid, doc_id, content_hash, indexed_at) VALUES(?,?,?,?,?,NOW(3))",
                    it.refType(), it.refId(), uid, docId, hash);
        } else {
            jdbc.update("UPDATE studio_kb_source SET doc_id=?, content_hash=?, indexed_at=NOW(3) WHERE id=?",
                    docId, hash, exist.get(0).get("id"));
        }
        return ord + 1;
    }

    private void removeOrphans(String uid, long docId, Set<String> alive) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT DISTINCT JSON_UNQUOTE(JSON_EXTRACT(meta_json,'$.refId')) AS refId, " +
                        "JSON_UNQUOTE(JSON_EXTRACT(meta_json,'$.refType')) AS refType " +
                        "FROM studio_kb_chunk WHERE doc_id=? AND meta_json IS NOT NULL", docId);
        for (Map<String, Object> r : rows) {
            String refId = r.get("refId") == null ? null : String.valueOf(r.get("refId"));
            if (refId == null || alive.contains(refId)) continue;
            jdbc.update("DELETE FROM studio_kb_chunk WHERE doc_id=? AND JSON_UNQUOTE(JSON_EXTRACT(meta_json,'$.refId'))=?", docId, refId);
            jdbc.update("DELETE FROM studio_kb_source WHERE ref_type=? AND ref_id=? AND uid=?",
                    r.get("refType") == null ? "" : String.valueOf(r.get("refType")), refId, uid);
        }
    }

    private long ensureIndexDoc(String uid, String refType, String kind) {
        String typeKey = refType;
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM studio_kb_document WHERE uid=? AND scope_type='USER' AND source_type='BUSINESS' " +
                        "AND JSON_UNQUOTE(JSON_EXTRACT(meta_json,'$.indexType'))=? LIMIT 1", Long.class, uid, typeKey);
        if (!ids.isEmpty()) return ids.get(0);
        String meta;
        try {
            meta = objectMapper.writeValueAsString(Map.of("indexType", typeKey, "auto", true));
        } catch (Exception e) {
            meta = "{\"indexType\":\"" + typeKey + "\"}";
        }
        jdbc.update("INSERT INTO studio_kb_document(uid, scope_type, title, source_type, mime, status, meta_json) VALUES(?,?,?,?,?,?,?)",
                uid, "USER", DOC_TITLES.getOrDefault(refType, "自动索引"), "BUSINESS", "text/markdown", "READY", meta);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    public List<Map<String, Object>> jobs() {
        return jdbc.queryForList(
                "SELECT id, kind, state, total, done, failed, message, started_at AS startedAt, finished_at AS finishedAt " +
                        "FROM studio_kb_sync_job WHERE uid=? ORDER BY id DESC LIMIT 30", uid());
    }

    /** 来源矩阵：每类业务数据的已索引数 / 待更新数。 */
    public Map<String, Object> stats() {
        String uid = uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT ref_type AS refType, COUNT(*) AS indexed, MAX(indexed_at) AS lastAt FROM studio_kb_source WHERE uid=? GROUP BY ref_type", uid);
        Map<String, Object> out = new LinkedHashMap<>();
        for (String t : List.of("QUESTION", "NOTE", "STATS")) out.put(t, Map.of("indexed", 0, "lastAt", ""));
        for (Map<String, Object> r : rows) {
            out.put(String.valueOf(r.get("refType")), Map.of(
                    "indexed", r.get("indexed") == null ? 0 : r.get("indexed"),
                    "lastAt", r.get("lastAt") == null ? "" : String.valueOf(r.get("lastAt"))));
        }
        Integer myDocs = jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_document WHERE uid=? AND source_type<>'BUSINESS' AND delete_state='NORMAL'", Integer.class, uid);
        Integer chunks = jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_chunk c JOIN studio_kb_document d ON d.id=c.doc_id WHERE d.uid=?", Integer.class, uid);
        out.put("myDocs", myDocs == null ? 0 : myDocs);
        out.put("myChunks", chunks == null ? 0 : chunks);
        return out;
    }

    private Map<String, Object> job(Long jobId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, kind, state, total, done, failed, message, started_at AS startedAt, finished_at AS finishedAt " +
                        "FROM studio_kb_sync_job WHERE id=?", jobId);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    private static Long num(Object o) {
        if (o == null) return null;
        return o instanceof Number n ? n.longValue() : Long.valueOf(String.valueOf(o));
    }
}
