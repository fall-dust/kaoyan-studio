package com.kaoyan.studio.modules.kb.v2;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 知识库 V2 接口（方案 11.1）：混合检索、异步同步任务、引用重新鉴权与生命周期。
 * V1 /api/kb/* 原样保留迁移窗口；新字段均为可选输出，旧前端只消费原字段。
 */
@RestController
@RequestMapping("/api/kb/v2")
@PreAuthorize("hasAuthority('kb:read')")
public class KbV2Controller {

    private final HybridRetriever retriever;
    private final KbCitationService citations;
    private final KbOutboxService outbox;
    private final KbIndexWorker worker;
    private final KbRevisionService revisions;
    private final EmbeddingService embedding;
    private final JdbcTemplate jdbc;
    private final KbBusinessSourceService business;
    private final com.kaoyan.studio.modules.kb.KbParseService parseService;
    private final VectorIndexGatewayRouter vectorGateway;

    public KbV2Controller(HybridRetriever retriever, KbCitationService citations, KbOutboxService outbox,
                          KbIndexWorker worker, KbRevisionService revisions, EmbeddingService embedding,
                          JdbcTemplate jdbc, KbBusinessSourceService business,
                          com.kaoyan.studio.modules.kb.KbParseService parseService,
                          VectorIndexGatewayRouter vectorGateway) {
        this.retriever = retriever;
        this.citations = citations;
        this.outbox = outbox;
        this.worker = worker;
        this.revisions = revisions;
        this.embedding = embedding;
        this.jdbc = jdbc;
        this.business = business;
        this.parseService = parseService;
        this.vectorGateway = vectorGateway;
    }

    /** 混合检索：返回 retrievalId、[K1]… 引用与明确的知识状态/降级说明。 */
    @PostMapping("/search")
    public ApiResult<?> search(@RequestBody Map<String, Object> body) {
        String q = body.get("q") == null ? "" : String.valueOf(body.get("q"));
        String scope = body.get("scope") == null ? "all" : String.valueOf(body.get("scope"));
        Long subsystemId = body.get("subsystemId") == null ? null : Long.valueOf(String.valueOf(body.get("subsystemId")));
        int limit = body.get("limit") == null ? 20 : Integer.parseInt(String.valueOf(body.get("limit")));
        boolean enabled = !Boolean.FALSE.equals(body.get("knowledgeEnabled"));
        HybridRetriever.Request req = new HybridRetriever.Request(CurrentUser.uidOrNull(), q, scope,
                subsystemId, limit, enabled, has("kb:read"));
        return ApiResult.ok(retriever.retrieve(req).toMap());
    }

    /** 异步知识同步：落 outbox 并返回 jobId；Worker 按租约认领，不认识 schemaVersion 不执行。 */
    @PostMapping("/sync-jobs")
    @PreAuthorize("hasAuthority('kb:sync')")
    public ApiResult<?> syncJobs(@RequestBody Map<String, Object> body) {
        if (body.get("docId") == null) throw new BizException(400, "请指定 docId");
        long docId = Long.parseLong(String.valueOf(body.get("docId")));
        String kind = "REBUILD".equalsIgnoreCase(String.valueOf(body.getOrDefault("kind", ""))) ? "REBUILD" : "UPSERT";
        requireDocOwner(docId);
        List<Map<String, Object>> docs = jdbc.queryForList(
                "SELECT content_hash FROM studio_kb_document WHERE id=?", docId);
        if (docs.isEmpty()) throw new BizException(404, "文档不存在或已彻底删除");
        String hash = docs.get(0).get("content_hash") == null ? "" : String.valueOf(docs.get(0).get("content_hash"));
        String key = KbRevisionService.buildKey(docId, hash, embedding.model());
        long eventId = outbox.emit(CurrentUser.uidOrNull(), docId, kind, hash, key);
        // 立即把 outbox 排空成持久化任务（真正的构建仍由 Worker 租约执行）
        KbIndexWorker.Report report = worker.tick();
        List<Map<String, Object>> jobs = jdbc.queryForList(
                "SELECT id, doc_id AS docId, build_key AS buildKey, state, attempts, progress, error_msg AS errorMsg "
                        + "FROM studio_kb_index_job WHERE build_key=?", key);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("eventId", eventId);
        out.put("buildKey", key);
        out.put("job", jobs.isEmpty() ? null : jobs.get(0));
        out.put("workerTick", report.toMap());
        return ApiResult.ok(out);
    }

    @GetMapping("/sync-jobs/{id}")
    public ApiResult<?> job(@PathVariable long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, doc_id AS docId, revision_id AS revisionId, build_key AS buildKey, schema_version AS schemaVersion, "
                        + "state, worker_id AS workerId, lease_until AS leaseUntil, heartbeat_at AS heartbeatAt, "
                        + "attempts, progress, error_msg AS errorMsg, created_at AS createdAt, finished_at AS finishedAt "
                        + "FROM studio_kb_index_job WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "任务不存在");
        return ApiResult.ok(rows.get(0));
    }

    /** 手动触发一轮 Worker（恢复演练 / 未开定时任务时的入口）。 */
    @PostMapping("/worker/tick")
    @PreAuthorize("hasAuthority('kb:sync')")
    public ApiResult<?> tick() {
        return ApiResult.ok(worker.tick().toMap());
    }

    /**
     * 批量重建索引（切换 Embedding 模型 / 迁移向量后端后调用）：
     * 为全部未删除文档按「当前 Embedding 模型」排 REBUILD 事件，由 Worker 逐个版本化重建并原子激活；
     * 旧版本在新版本 READY 并激活前持续可查。返回本轮排队数量与一次 Worker tick 结果。
     */
    @PostMapping("/reindex")
    @PreAuthorize("hasAuthority('kb:sync')")
    public ApiResult<?> reindex(@RequestBody(required = false) Map<String, Object> body) {
        int max = body == null || body.get("max") == null ? 200 : Math.min(2000, Math.max(1, Integer.parseInt(String.valueOf(body.get("max")))));
        boolean includeBusiness = body == null || body.get("includeBusiness") == null
                || !Boolean.FALSE.equals(body.get("includeBusiness"));
        int businessQueued = 0;
        if (includeBusiness) {
            // 切片 20：先把全部用户的题目/笔记/画像自动索引重新物化（历史上它们的 content_md 为空、从未进入 V2），
            // 再统一走下面的向量重建；单用户/单类型失败不影响其余重建。
            businessQueued = business.enqueueAllUsersBusinessSources().size();
        }
        List<Map<String, Object>> docs = jdbc.queryForList(
                "SELECT id, uid, content_hash, content_md FROM studio_kb_document WHERE delete_state='NORMAL' "
                        + "AND content_md IS NOT NULL AND content_md<>'' ORDER BY id LIMIT ?", max);
        int queued = 0;
        for (Map<String, Object> d : docs) {
            long docId = ((Number) d.get("id")).longValue();
            String uid = d.get("uid") == null ? null : String.valueOf(d.get("uid"));
            String hash = EmbeddingService.sha256(d.get("content_md") == null ? "" : String.valueOf(d.get("content_md")));
            String key = KbRevisionService.buildKey(docId, hash, embedding.model());
            jdbc.update("UPDATE studio_kb_document SET content_hash=? WHERE id=?", hash, docId);
            outbox.emit(uid, docId, "REBUILD", hash, key);
            queued++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("embeddingModel", embedding.model());
        out.put("queued", queued);
        out.put("businessQueued", businessQueued);
        out.put("workerTick", worker.tick().toMap());
        return ApiResult.ok(out);
    }

    /** 知识库运行状态（供系统治理页展示与排障）：向量网关、Embedding、OCR 是否就绪，以及索引覆盖情况。 */
    @GetMapping("/status")
    public ApiResult<?> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("embeddingModel", embedding.model());
        out.put("vectorGateway", vectorGateway.name());
        boolean vectorAvailable;
        try {
            vectorAvailable = vectorGateway.available();
        } catch (Exception e) {
            vectorAvailable = false;
        }
        out.put("vectorAvailable", vectorAvailable);
        out.put("ocrEnabled", parseService.ocrEnabled());
        try {
            out.put("docsActive", jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_kb_document WHERE delete_state='NORMAL' AND active_revision_id IS NOT NULL", Long.class));
            out.put("docsReady", jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_kb_document WHERE delete_state='NORMAL' AND status='READY'", Long.class));
            out.put("docsFailed", jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_kb_document WHERE delete_state='NORMAL' AND status='FAILED'", Long.class));
            out.put("docsParsing", jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_kb_document WHERE delete_state='NORMAL' AND status='PARSING'", Long.class));
            out.put("jobsPending", jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_kb_index_job WHERE state IN ('PENDING','RUNNING')", Long.class));
            out.put("jobsDegraded", jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_kb_index_job WHERE state='FAILED' OR (state='RUNNING' AND error_msg IS NOT NULL)", Long.class));
        } catch (Exception e) {
            out.put("countsError", e.getMessage());
        }
        return ApiResult.ok(out);
    }

    /** 引用点击重新鉴权：只认 retrievalId + 编号，不接受客户端 docId/chunkId。 */
    @GetMapping("/references/{retrievalId}/{no}")
    public ApiResult<?> reference(@PathVariable String retrievalId, @PathVariable int no) {
        return ApiResult.ok(citations.open(CurrentUser.uidOrNull(), retrievalId, no).toMap());
    }

    /** 恢复 7 天内软删的文档；无已校验激活版本时自动重建。 */
    @PostMapping("/docs/{id}/restore")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> restore(@PathVariable long id) {
        requireDocOwner(id);
        boolean ready = revisions.restore(id);
        if (!ready) {
            outbox.emit(CurrentUser.uidOrNull(), id, "REBUILD", null, null);
            worker.tick();
        }
        return ApiResult.ok(Map.of("restored", true, "activeVersionReady", ready));
    }

    /** 到期彻底删除（管理动作，需 kb:sync）。 */
    @PostMapping("/purge")
    @PreAuthorize("hasAuthority('kb:sync')")
    public ApiResult<?> purge(@RequestBody(required = false) Map<String, Object> body) {
        int max = body == null || body.get("max") == null ? 50 : Integer.parseInt(String.valueOf(body.get("max")));
        return ApiResult.ok(Map.of("purged", revisions.purgeDeleted(max),
                "retired", revisions.purgeRetired(max)));
    }

    private void requireDocOwner(long docId) {
        String uid = CurrentUser.uidOrNull();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT uid, scope_type FROM studio_kb_document WHERE id=?", docId);
        if (rows.isEmpty()) throw new BizException(404, "文档不存在或已彻底删除");
        Map<String, Object> r = rows.get(0);
        boolean owner = Objects.equals(r.get("uid") == null ? null : String.valueOf(r.get("uid")), uid);
        boolean sharedWrite = !owner && com.kaoyan.studio.modules.kb.KbShareService.writableSharedDocIds(jdbc, uid).contains(docId);
        if (!owner && !sharedWrite && !has("content:write")) throw new BizException(403, "只能操作本人的知识文档或获授可写共享的文档（公共知识需 content:write）");
    }

    private boolean has(String code) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> code.equals(a.getAuthority()));
    }
}
