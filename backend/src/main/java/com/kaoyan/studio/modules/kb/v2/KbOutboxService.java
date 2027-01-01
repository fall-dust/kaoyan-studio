package com.kaoyan.studio.modules.kb.v2;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * outbox（方案 9.4 第 1 条）：业务更新与索引事件在同一 MySQL 事务提交。
 * 标注 @Transactional(REQUIRED)，由外部业务方法开启事务时自动加入，不另起连接。
 */
@Service
public class KbOutboxService {

    public record Event(long id, String uid, long docId, String eventType, String contentHash, String buildKey,
                        int attempts) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("docId", docId);
            m.put("eventType", eventType);
            m.put("buildKey", buildKey);
            m.put("attempts", attempts);
            return m;
        }
    }

    private final JdbcTemplate jdbc;

    public KbOutboxService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public long emit(String uid, long docId, String eventType, String contentHash, String buildKey) {
        jdbc.update("INSERT INTO studio_kb_outbox(uid, doc_id, event_type, content_hash, build_key, state) "
                + "VALUES(?,?,?,?,?,'PENDING')", uid, docId, eventType, contentHash, buildKey);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    public List<Event> pending(int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_kb_outbox WHERE state='PENDING' ORDER BY id LIMIT ?", Math.max(1, limit));
        return rows.stream().map(this::toEvent).toList();
    }

    public void markDone(long id) {
        jdbc.update("UPDATE studio_kb_outbox SET state='DONE', handled_at=NOW(3) WHERE id=?", id);
    }

    public void markFailed(long id, String msg, boolean dead) {
        String safe = msg == null ? "" : (msg.length() > 480 ? msg.substring(0, 480) : msg);
        jdbc.update("UPDATE studio_kb_outbox SET state=?, attempts=attempts+1, error_msg=?, handled_at=NOW(3) WHERE id=?",
                dead ? "DEAD" : "FAILED", safe, id);
    }

    private Event toEvent(Map<String, Object> r) {
        return new Event(num(r.get("id")), r.get("uid") == null ? null : String.valueOf(r.get("uid")),
                num(r.get("doc_id")), String.valueOf(r.get("event_type")),
                r.get("content_hash") == null ? null : String.valueOf(r.get("content_hash")),
                r.get("build_key") == null ? null : String.valueOf(r.get("build_key")),
                r.get("attempts") instanceof Number n ? n.intValue() : 0);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
