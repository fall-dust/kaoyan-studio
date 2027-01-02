package com.kaoyan.studio.modules.kb.v2;

import com.kaoyan.studio.modules.kb.KbChunkService;
import com.kaoyan.studio.modules.ops.WorkerStatusService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 知识索引 Worker（方案 9.4）：租约认领、心跳、幂等构建、激活与崩溃恢复。
 *
 * <p>失败窗口对应：
 * 构建前/中崩溃 → 租约到期由其他 Worker 接管，续建或废弃未激活版本，旧激活版本始终可用；
 * 激活前崩溃 → 校验 READY 版本后重试激活；
 * 激活后 ACK 前崩溃 → 查询 activeRevision 与任务状态，只补 ACK，不重复激活；
 * 重复 Worker → uk_kbij_build / uk_kbrev_build + 租约 CAS 保证不产生第二个有效版本；
 * Qdrant 部分写入 → 不 READY、不激活，修复后从检查点重试。</p>
 *
 * <p>新旧 Worker 通过 schemaVersion 认领任务，不认识的版本不执行。</p>
 */
@Service
public class KbIndexWorker {
    private static final Logger log = LoggerFactory.getLogger(KbIndexWorker.class);

    public static final int SCHEMA_VERSION = 1;
    public static final long LEASE_SECONDS = 30;
    public static final int MAX_ATTEMPTS = 8;

    public record Report(int drained, int claimed, int activated, int degraded, int failed) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("drained", drained);
            m.put("claimed", claimed);
            m.put("activated", activated);
            m.put("degraded", degraded);
            m.put("failed", failed);
            return m;
        }
    }

    private record Job(long id, long docId, Long revisionId, String buildKey, String state, int attempts) {
    }

    private final JdbcTemplate jdbc;
    private final KbOutboxService outbox;
    private final KbRevisionService revisions;
    private final VectorIndexGateway vector;
    private final EmbeddingService embedding;
    private final KbChunkService chunkService;
    private final String workerId = "kbw-" + UUID.randomUUID().toString().substring(0, 8);

    @Value("${kaoyan.kb.worker.enabled:true}")
    private boolean scheduledEnabled;

    private WorkerStatusService workerStatus;

    public KbIndexWorker(JdbcTemplate jdbc, KbOutboxService outbox, KbRevisionService revisions,
                         VectorIndexGateway vector, EmbeddingService embedding, KbChunkService chunkService) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.revisions = revisions;
        this.vector = vector;
        this.embedding = embedding;
        this.chunkService = chunkService;
    }

    @Autowired(required = false)
    public void setWorkerStatusService(WorkerStatusService workerStatus) {
        this.workerStatus = workerStatus;
    }

    /** 当前实例的 Worker 令牌（租约 owner 与状态心跳共用，重启即变化）。 */
    public String workerId() {
        return workerId;
    }

    /** 定时触发默认开启（kaoyan.kb.worker.enabled=false 可关闭），tick() 也可直接调用做恢复演练。 */
    @Scheduled(initialDelayString = "${kaoyan.kb.worker.initial-delay-ms:30000}", fixedDelayString = "${kaoyan.kb.worker.interval-ms:15000}")
    public void scheduledTick() {
        long startedAt = System.nanoTime();
        if (!scheduledEnabled) {
            reportHeartbeat("DISABLED", startedAt, Map.of(), null);
            return;
        }
        try {
            Report report = tick();
            String outcome = report.failed() == 0 && report.degraded() == 0 ? "SUCCESS" : "PARTIAL";
            reportHeartbeat(outcome, startedAt, report.toMap(), null);
        } catch (Exception e) {
            log.warn("知识索引 Worker 执行失败: {}", e.toString());
            String err = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            reportHeartbeat("ERROR", startedAt, Map.of(), err);
        }
    }

    private void reportHeartbeat(String outcome, long startedAt, Map<String, Object> metrics, String error) {
        if (workerStatus == null) return;
        try {
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
            workerStatus.heartbeat(WorkerStatusService.TYPE_KB_INDEX, workerId, scheduledEnabled,
                    outcome, elapsedMs, metrics, error);
        } catch (Exception ignored) {
            // 观测失败绝不能影响知识索引 Worker 调度
        }
    }

    /** 一次工作循环：outbox 排空 → 租约认领 → 构建/激活 → ACK。每步独立提交，贴近真实崩溃恢复语义。 */
    public Report tick() {
        int drained = drainOutbox();
        int claimed = 0, activated = 0, degraded = 0, failed = 0;
        for (int i = 0; i < 5; i++) {
            Job job = claim();
            if (job == null) break;
            claimed++;
            try {
                Step step = process(job);
                switch (step) {
                    case ACTIVATED -> activated++;
                    case DEGRADED -> degraded++;
                    case FAILED -> failed++;
                }
            } catch (Exception e) {
                failed++;
                abandon(job.id(), e.getMessage());
            }
        }
        return new Report(drained, claimed, activated, degraded, failed);
    }

    private enum Step { ACTIVATED, DEGRADED, FAILED }

    /** outbox 事件转成持久化任务；DELETE 事件立即让新检索不可见。 */
    private int drainOutbox() {
        int n = 0;
        for (KbOutboxService.Event e : outbox.pending(20)) {
            try {
                if ("DELETE".equals(e.eventType())) {
                    revisions.softDelete(e.docId());
                } else {
                    String key = e.buildKey();
                    if (key == null || key.isBlank()) {
                        List<Map<String, Object>> docs = jdbc.queryForList(
                                "SELECT content_hash FROM studio_kb_document WHERE id=?", e.docId());
                        String hash = docs.isEmpty() || docs.get(0).get("content_hash") == null
                                ? "" : String.valueOf(docs.get(0).get("content_hash"));
                        key = KbRevisionService.buildKey(e.docId(), hash, embedding.model());
                    }
                    jdbc.update("INSERT IGNORE INTO studio_kb_index_job(doc_id, build_key, schema_version, state) "
                            + "VALUES(?,?,?,'PENDING')", e.docId(), key, SCHEMA_VERSION);
                }
                outbox.markDone(e.id());
                n++;
            } catch (Exception ex) {
                outbox.markFailed(e.id(), ex.getMessage(), false);
            }
        }
        return n;
    }

    /** 租约 CAS：只认领本 schemaVersion 且租约已过期（或尚未认领）的任务。 */
    private Job claim() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, doc_id, revision_id, build_key, state, attempts FROM studio_kb_index_job "
                        + "WHERE schema_version=? AND state IN ('PENDING','RUNNING','READY','ACTIVE') "
                        + "AND (lease_until IS NULL OR lease_until < NOW(3)) ORDER BY id LIMIT 1", SCHEMA_VERSION);
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        long id = num(r.get("id"));
        // READY/ACTIVE 是崩溃恢复的关键状态，认领时保留，交给 process 走「重试激活 / 只补 ACK」分支
        int updated = jdbc.update("UPDATE studio_kb_index_job SET "
                        + "state=IF(state IN ('READY','ACTIVE'), state, 'RUNNING'), worker_id=?, "
                        + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), heartbeat_at=NOW(3), attempts=attempts+1 "
                        + "WHERE id=? AND schema_version=? AND state IN ('PENDING','RUNNING','READY','ACTIVE') "
                        + "AND (lease_until IS NULL OR lease_until < NOW(3))",
                workerId, LEASE_SECONDS, id, SCHEMA_VERSION);
        if (updated != 1) return null;
        List<Map<String, Object>> own = jdbc.queryForList("SELECT * FROM studio_kb_index_job WHERE id=?", id);
        return toJob(own.get(0));
    }

    private Step process(Job job) {
        // 激活后、ACK 前崩溃：查 activeRevision 与任务状态，只补 ACK，不重复激活
        if ("ACTIVE".equals(job.state())) {
            return acknowledge(job) ? Step.ACTIVATED : Step.DEGRADED;
        }
        // 激活前崩溃：READY 版本直接重试激活
        if ("READY".equals(job.state()) && job.revisionId() != null) {
            KbRevisionService.Activation a = revisions.activate(job.revisionId());
            if (a.activated() || "已激活，无需重复提交".equals(a.reason())) {
                return acknowledge(job) ? Step.ACTIVATED : Step.DEGRADED;
            }
            return Step.DEGRADED;
        }

        List<Map<String, Object>> docs = jdbc.queryForList(
                "SELECT id, uid, scope_type, source_type, content_md, content_hash, delete_state "
                        + "FROM studio_kb_document WHERE id=?", job.docId());
        if (docs.isEmpty()) return Step.FAILED;
        Map<String, Object> doc = docs.get(0);
        if ("DELETED".equals(String.valueOf(doc.get("delete_state")))) {
            return finish(job.id(), "DONE", "文档已删除，跳过构建") ? Step.ACTIVATED : Step.DEGRADED;
        }
        String content = doc.get("content_md") == null ? "" : String.valueOf(doc.get("content_md"));
        String hash = EmbeddingService.sha256(content);
        KbRevisionService.Revision rev = revisions.begin(job.docId(), hash, embedding.model());
        // 崩溃恢复：查询 activeRevision 与版本状态，已激活只补 ACK，READY 直接重试激活，均不产生第二个有效版本
        Long active = jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?",
                Long.class, job.docId());
        if ("ACTIVE".equals(rev.state()) && active != null && active == rev.id()) {
            return acknowledge(job) ? Step.ACTIVATED : Step.DEGRADED;
        }
        if ("READY".equals(rev.state())) {
            KbRevisionService.Activation a = revisions.activate(rev.id());
            if (a.activated()) {
                return acknowledge(job) ? Step.ACTIVATED : Step.DEGRADED;
            }
        }
        if (jdbc.update("UPDATE studio_kb_index_job SET revision_id=?, state='RUNNING', progress=10 WHERE id=? AND worker_id=?",
                rev.id(), job.id(), workerId) != 1) return Step.DEGRADED;
        if (!heartbeat(job.id(), 10)) return Step.DEGRADED;

        // 幂等重建：先删该未激活版本的旧块，再写新块（旧激活版本的块完全不动）
        jdbc.update("DELETE FROM studio_kb_chunk WHERE revision_id=?", rev.id());
        List<KbChunkService.Chunk> chunks = chunkService.split(content);
        List<VectorIndexGateway.VectorPoint> points = new ArrayList<>();
        String uid = doc.get("uid") == null ? null : String.valueOf(doc.get("uid"));
        String scope = String.valueOf(doc.get("scope_type"));
        String sourceType = doc.get("source_type") == null ? "" : String.valueOf(doc.get("source_type"));
        int ord = 0;
        List<Long> chunkIds = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (KbChunkService.Chunk c : chunks) {
            String chunkKey = chunkKey(rev.id(), ord, c.heading(), c.text());
            String textHash = EmbeddingService.sha256(c.heading() + "\n" + c.text());
            jdbc.update("INSERT INTO studio_kb_chunk(doc_id, ord, kind, heading, text, char_len, "
                            + "revision_id, chunk_key, text_hash, token_count) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    job.docId(), ord, c.kind(), c.heading(), c.text(), c.text().length(),
                    rev.id(), chunkKey, textHash, c.text().length());
            // 不用 LAST_INSERT_ID()：它依赖连接亲和性，无事务的 Worker 在连接池下可能拿到别的连接。
            // chunk_key 在同一版本内唯一，回查即可稳定拿到自增 id。
            Long chunkId = jdbc.queryForObject(
                    "SELECT id FROM studio_kb_chunk WHERE revision_id=? AND chunk_key=?", Long.class, rev.id(), chunkKey);
            if (chunkId != null) {
                chunkIds.add(chunkId);
                texts.add(c.heading() + "\n" + c.text());
            }
            ord++;
        }
        // Embedding 故障只暂停新索引：不 READY、不激活，旧版本持续可用；不计入放弃次数，恢复后自动续建
        List<float[]> vectors;
        try {
            boolean[] leaseLost = {false};
            int total = texts.size();
            vectors = embedding.embedAll(texts, done -> {
                // 大批量向量化耗时较长：每个分片回调时续租并推进进度，避免租约过期被其他节点重复认领
                int pct = total <= 0 ? 50 : 10 + (int) Math.min(45, Math.round(45.0 * done / total));
                if (!heartbeat(job.id(), pct)) leaseLost[0] = true;
            });
            if (leaseLost[0]) return Step.DEGRADED;
        } catch (Exception e) {
            pauseForDependency(job, 60, "Embedding 服务不可用，暂停新索引（旧版本继续可用）："
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return Step.DEGRADED;
        }
        for (int i = 0; i < chunkIds.size() && i < vectors.size(); i++) {
            points.add(new VectorIndexGateway.VectorPoint(chunkIds.get(i), rev.id(), job.docId(), uid, scope,
                    sourceType, "", embedding.model(), vectors.get(i)));
        }
        if (!heartbeat(job.id(), 60)) return Step.DEGRADED;

        // 向量部分写入/向量服务故障 → 不 READY、不激活，旧版本持续可用；延迟重试且不计放弃次数
        try {
            vector.upsert(points);
        } catch (Exception e) {
            pauseForDependency(job, 30, "向量写入未完成，等待重试："
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return Step.DEGRADED;
        }
        if (!revisions.markReady(rev.id(), chunks.size(), points.size())) {
            pauseForDependency(job, 30, "分块或向量校验未通过");
            return Step.DEGRADED;
        }
        if (jdbc.update("UPDATE studio_kb_index_job SET state='READY', progress=90 WHERE id=? AND worker_id=?", job.id(), workerId) != 1)
            return Step.DEGRADED;
        KbRevisionService.Activation a = revisions.activate(rev.id());
        if (!a.activated() && !"已激活，无需重复提交".equals(a.reason())) {
            return Step.DEGRADED;
        }
        return acknowledge(job) ? Step.ACTIVATED : Step.DEGRADED;
    }

    private boolean acknowledge(Job job) {
        int n = jdbc.update("UPDATE studio_kb_index_job SET state='ACTIVE', progress=100 WHERE id=? AND worker_id=?",
                job.id(), workerId);
        if (n != 1) return false;
        return jdbc.update("UPDATE studio_kb_index_job SET state='DONE', finished_at=NOW(3), error_msg=NULL, "
                + "worker_id=NULL, lease_until=NULL WHERE id=? AND worker_id=? AND state='ACTIVE'", job.id(), workerId) == 1;
    }

    private boolean finish(long jobId, String state, String msg) {
        return jdbc.update("UPDATE studio_kb_index_job SET state=?, progress=100, finished_at=NOW(3), "
                + "error_msg=?, worker_id=NULL, lease_until=NULL WHERE id=? AND worker_id=?", state, msg, jobId, workerId) == 1;
    }

    private void abandon(long jobId, String msg) {
        String safe = msg == null ? "Worker 异常" : (msg.length() > 480 ? msg.substring(0, 480) : msg);
        jdbc.update("UPDATE studio_kb_index_job SET state=IF(attempts>=?, 'ABANDONED', 'RUNNING'), "
                + "error_msg=?, worker_id=NULL, lease_until=NULL WHERE id=? AND worker_id=?", MAX_ATTEMPTS, safe, jobId, workerId);
    }

    /**
     * 外部依赖（Embedding 服务 / 向量库）暂不可用：释放租约并延后重试，回退本次尝试计数，
     * 使任务在依赖恢复后自动续建，而不会因连续失败被标成 ABANDONED（旧版本始终可用）。
     */
    private void pauseForDependency(Job job, int delaySeconds, String msg) {
        String safe = msg == null ? "依赖暂不可用" : (msg.length() > 480 ? msg.substring(0, 480) : msg);
        jdbc.update("UPDATE studio_kb_index_job SET state='RUNNING', error_msg=?, worker_id=NULL, "
                        + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), attempts=GREATEST(attempts-1, 0) "
                        + "WHERE id=? AND worker_id=?",
                safe, delaySeconds, job.id(), workerId);
    }

    private boolean heartbeat(long jobId, int progress) {
        return jdbc.update("UPDATE studio_kb_index_job SET heartbeat_at=NOW(3), "
                + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), progress=? WHERE id=? AND worker_id=? AND lease_until > NOW(3)",
                LEASE_SECONDS, progress, jobId, workerId) == 1;
    }

    private static String chunkKey(long revisionId, int ord, String heading, String text) {
        return EmbeddingService.sha256(revisionId + "|" + ord + "|" + heading + "|" + text);
    }

    private static Job toJob(Map<String, Object> r) {
        return new Job(num(r.get("id")), num(r.get("doc_id")),
                r.get("revision_id") == null ? null : num(r.get("revision_id")),
                String.valueOf(r.get("build_key")), String.valueOf(r.get("state")),
                r.get("attempts") instanceof Number n ? n.intValue() : 0);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
