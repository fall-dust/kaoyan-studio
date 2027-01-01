package com.kaoyan.studio.modules.kb.v2;

import com.kaoyan.studio.modules.kb.KbChunkService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 切片 2 完成标准实测（真实 MySQL 沙箱）：重建中旧索引持续可用、Worker 崩溃可恢复、
 * 重复 Worker 不产生第二个有效版本、向量故障不激活且旧版本持续可用、删除/恢复/彻底清理闭环。
 * 仅在 -Dkaoyan.bg.sandbox.port=13307 时启用。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class KbV2RevisionWorkerMySqlTest {

    private static final String DB = "bg_kb_v2_worker";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";
    private static final String CONTENT = "# 版本构建验收\n\n混合检索与激活指针的端到端验证正文，包含足够长的中文段落以便分块。";

    private JdbcTemplate jdbc;
    private EmbeddingService embedding;
    private KbOutboxService outbox;
    private KbRevisionService revisions;
    private KbChunkService chunkService;

    private String url(String db) {
        return BASE + db + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
    }

    @BeforeEach
    void setUp() throws Exception {
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            st.execute("CREATE DATABASE `" + DB + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        String sql;
        try (var in = new ClassPathResource("db/init/01-schema.sql").getInputStream()) {
            sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
        }
        try (Connection c = DriverManager.getConnection(url(DB), "root", ""); Statement st = c.createStatement()) {
            st.execute(sql);
        }
        jdbc = new JdbcTemplate(new SingleConnectionDataSource(url(DB), "root", "", true));
        embedding = new EmbeddingService();
        outbox = new KbOutboxService(jdbc);
        chunkService = new KbChunkService();
    }

    @AfterEach
    void tearDown() throws Exception {
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
    }

    private VectorIndexGateway gateway(boolean enabled) {
        return new VectorIndexGatewayRouter(new LocalVectorIndexGateway(jdbc), enabled);
    }

    private KbIndexWorker worker(boolean vectorEnabled) {
        return new KbIndexWorker(jdbc, outbox, revisions, gateway(vectorEnabled), embedding, chunkService);
    }

    private void freshServices(boolean vectorEnabled) {
        revisions = new KbRevisionService(jdbc, gateway(vectorEnabled));
    }

    private long doc(String content) {
        jdbc.update("INSERT INTO studio_kb_document(uid, scope_type, title, source_type, status, "
                        + "content_md, content_hash, delete_state) VALUES('alice','USER','验收文档','PASTE','READY',?,?,'NORMAL')",
                content, EmbeddingService.sha256(content));
        return lastId();
    }

    private long legacyChunk(long docId, String text) {
        jdbc.update("INSERT INTO studio_kb_chunk(doc_id, ord, kind, heading, text, char_len) "
                + "VALUES(?,0,'TEXT','旧索引',?,?)", docId, text, text.length());
        return lastId();
    }

    private long emit(long docId, String content) {
        String hash = EmbeddingService.sha256(content);
        return outbox.emit("alice", docId, "UPSERT", hash,
                KbRevisionService.buildKey(docId, hash, embedding.model()));
    }

    private long lastId() {
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private HybridRetriever.Result search(String q) {
        return new HybridRetriever(jdbc, gateway(true), embedding)
                .retrieve(new HybridRetriever.Request("alice", q, "all", null, 10, true, true));
    }

    @Test
    void workerBuildsOneActiveVersionAndSwitchesTheOnlyVisibleCommitPoint() {
        freshServices(true);
        long docId = doc(CONTENT);
        long legacy = legacyChunk(docId, "旧索引正文：混合检索与激活指针");
        emit(docId, CONTENT);

        KbIndexWorker.Report report = worker(true).tick();
        assertEquals(1, report.drained());
        assertEquals(1, report.claimed());
        assertEquals(1, report.activated());

        long active = count("SELECT COUNT(*) FROM studio_kb_document_revision WHERE state='ACTIVE'");
        assertEquals(1, active, "只允许一个有效激活版本");
        Long pointer = jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docId);
        assertNotNull(pointer);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_kb_document_revision WHERE id=? AND state='ACTIVE'", pointer));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_kb_chunk WHERE id=?", legacy), "激活后历史遗留块必须清掉");
        assertTrue(count("SELECT COUNT(*) FROM studio_kb_chunk WHERE revision_id=?", pointer) > 0);
        assertEquals(count("SELECT COUNT(*) FROM studio_kb_chunk WHERE revision_id=?", pointer),
                count("SELECT COUNT(*) FROM studio_kb_vector WHERE revision_id=?", pointer), "分块数与向量数必须一致");
        assertEquals("DONE", jdbc.queryForObject("SELECT state FROM studio_kb_index_job LIMIT 1", String.class));

        // 重复 Worker（新实例、新 workerId）不产生第二个有效版本
        worker(true).tick();
        worker(true).tick();
        assertEquals(1, count("SELECT COUNT(*) FROM studio_kb_document_revision WHERE state='ACTIVE'"));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_kb_index_job"));
    }

    @Test
    void crashedWorkerLeaseIsTakenOverWithoutSecondActivation() {
        freshServices(true);
        long docId = doc(CONTENT);
        emit(docId, CONTENT);
        worker(true).tick();
        Long revId = jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docId);
        int beforeChunks = count("SELECT COUNT(*) FROM studio_kb_chunk WHERE revision_id=?", revId);

        // 模拟「激活后、ACK 前崩溃」：任务回到过期租约的 RUNNING，由另一个 Worker 接管
        jdbc.update("UPDATE studio_kb_index_job SET state='RUNNING', worker_id='dead-worker', "
                + "lease_until=DATE_SUB(NOW(3), INTERVAL 1 SECOND), finished_at=NULL");
        KbIndexWorker.Report recovered = worker(true).tick();
        assertEquals(1, recovered.claimed(), "过期租约必须被接管");

        assertEquals(1, count("SELECT COUNT(*) FROM studio_kb_document_revision WHERE state='ACTIVE'"));
        assertEquals(revId, jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docId));
        assertEquals(beforeChunks, count("SELECT COUNT(*) FROM studio_kb_chunk WHERE revision_id=?", revId),
                "崩溃恢复不得重复写分块或生成第二个版本");
        assertEquals("DONE", jdbc.queryForObject("SELECT state FROM studio_kb_index_job LIMIT 1", String.class));
    }

    @Test
    void buildingCrashKeepsOldActiveVersionUsable() {
        freshServices(true);
        long docId = doc(CONTENT);
        emit(docId, CONTENT);
        worker(true).tick();
        Long rev1 = jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docId);
        assertTrue(search("激活指针").hits().stream().anyMatch(h -> h.revisionId() != null && h.revisionId() == rev1));

        // 文档内容变化 → 新 buildKey 的重建任务；Worker 在构建中崩溃（状态 RUNNING、租约过期）
        String content2 = CONTENT + "\n\n新增版本内容，用于验证重建中旧索引持续可用。";
        jdbc.update("UPDATE studio_kb_document SET content_md=?, content_hash=? WHERE id=?",
                content2, EmbeddingService.sha256(content2), docId);
        emit(docId, content2);
        jdbc.update("INSERT IGNORE INTO studio_kb_index_job(doc_id, build_key, schema_version, state) VALUES(?,?,1,'RUNNING')",
                docId, KbRevisionService.buildKey(docId, EmbeddingService.sha256(content2), embedding.model()));
        jdbc.update("UPDATE studio_kb_index_job SET state='RUNNING', lease_until=DATE_SUB(NOW(3), INTERVAL 1 SECOND) "
                + "WHERE doc_id=? AND state='RUNNING'", docId);

        // 崩溃期间：检索仍返回完整旧激活版本
        HybridRetriever.Result during = search("激活指针");
        assertTrue(during.hits().stream().allMatch(h -> h.revisionId() == null || h.revisionId() == rev1),
                "重建中不得出现未激活版本的内容");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_kb_document_revision WHERE state='ACTIVE'"));

        // 恢复后新版本成为唯一激活版本
        worker(true).tick();
        assertEquals(1, count("SELECT COUNT(*) FROM studio_kb_document_revision WHERE state='ACTIVE'"));
        assertNotEquals(rev1, jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docId));
    }

    @Test
    void vectorFailureNeverActivatesAndKeepsOldVersion() {
        freshServices(true);
        long docId = doc(CONTENT);
        emit(docId, CONTENT);
        worker(true).tick();
        Long rev1 = jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docId);

        String content2 = CONTENT + "\n\n向量故障演练内容。";
        jdbc.update("UPDATE studio_kb_document SET content_md=?, content_hash=? WHERE id=?",
                content2, EmbeddingService.sha256(content2), docId);
        emit(docId, content2);
        KbIndexWorker.Report degraded = worker(false).tick();
        assertEquals(1, degraded.degraded());
        assertEquals(0, degraded.activated());
        assertEquals(rev1, jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_kb_document_revision WHERE state='ACTIVE'"));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_kb_document_revision WHERE state='BUILDING'"));
        assertTrue(search("激活指针").hits().stream().anyMatch(h -> h.revisionId() == rev1),
                "向量故障时旧版本持续可用");
    }

    @Test
    void softDeleteRestoreAndPurgeCloseTheLifecycle() {
        freshServices(true);
        long docId = doc(CONTENT);
        emit(docId, CONTENT);
        worker(true).tick();
        assertFalse(search("激活指针").hits().isEmpty());

        revisions.softDelete(docId);
        assertTrue(search("激活指针").hits().isEmpty(), "删除立即使新检索不可见");
        assertEquals("DELETED", jdbc.queryForObject("SELECT delete_state FROM studio_kb_document WHERE id=?", String.class, docId));

        assertTrue(revisions.restore(docId), "已校验激活版本可直接恢复");
        assertFalse(search("激活指针").hits().isEmpty());

        revisions.softDelete(docId);
        jdbc.update("UPDATE studio_kb_document SET purge_at=DATE_SUB(NOW(3), INTERVAL 1 SECOND) WHERE id=?", docId);
        assertEquals(1, revisions.purgeDeleted(10));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_kb_document WHERE id=?", docId));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_kb_chunk WHERE doc_id=?", docId));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_kb_vector WHERE doc_id=?", docId));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_kb_document_revision WHERE doc_id=?", docId));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_kb_index_job WHERE doc_id=?", docId));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_kb_retrieval_item WHERE doc_id=?", docId));
    }
}
