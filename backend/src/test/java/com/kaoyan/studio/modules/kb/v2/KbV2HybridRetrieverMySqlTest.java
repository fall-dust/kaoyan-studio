package com.kaoyan.studio.modules.kb.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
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
 * 切片 2 完成标准实测（真实 MySQL 沙箱）：越权检索为 0、向量故障明确降级、重建中旧索引持续可用、
 * retrievalId 与 [K1] 一一对应且引用点击重新鉴权。
 * 仅在 -Dkaoyan.bg.sandbox.port=13307 时启用，绝不指向生产 3306。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class KbV2HybridRetrieverMySqlTest {

    private static final String DB = "bg_kb_v2_retriever";
    private static final String MARKER = "混合检索权限标记";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";

    private JdbcTemplate jdbc;
    private EmbeddingService embedding;
    private final ObjectMapper mapper = new ObjectMapper();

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
    }

    @AfterEach
    void tearDown() throws Exception {
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
    }

    private HybridRetriever retriever(VectorIndexGateway gateway) {
        return new HybridRetriever(jdbc, gateway, embedding);
    }

    private HybridRetriever.Request req(String uid, String q) {
        return new HybridRetriever.Request(uid, q, "all", null, 10, true, true);
    }

    private long doc(String uid, String scope, String title, String content) {
        jdbc.update("INSERT INTO studio_kb_document(uid, scope_type, title, source_type, status, "
                        + "content_md, content_hash, delete_state) VALUES(?,?,?,'PASTE','READY',?,?,'NORMAL')",
                uid, scope, title, content, EmbeddingService.sha256(content));
        return lastId();
    }

    private long revision(long docId, int no, String state) {
        jdbc.update("INSERT INTO studio_kb_document_revision(doc_id, revision_no, content_hash, parser_version, "
                        + "chunker_version, embedding_model, state, build_key, chunk_count, vector_count) "
                        + "VALUES(?,?,?,'parse-v1','chunk-v1',?,? ,? ,1,1)",
                docId, no, EmbeddingService.sha256("content" + no), embedding.model(), state, "bk-" + docId + "-" + no);
        return lastId();
    }

    private long chunk(long docId, Long revId, String heading, String text) {
        jdbc.update("INSERT INTO studio_kb_chunk(doc_id, ord, kind, heading, text, char_len, "
                        + "revision_id, chunk_key, text_hash, token_count) VALUES(?,0,'TEXT',?,?,?,?,?,?,?)",
                docId, heading, text, text.length(), revId,
                revId == null ? "legacy-" + docId : ("ck-" + revId + "-" + EmbeddingService.sha256(text)).substring(0, 60),
                EmbeddingService.sha256(text), text.length());
        return lastId();
    }

    private void vector(long chunkId, long revId, long docId, String uid, String scope, String text) throws Exception {
        jdbc.update("INSERT INTO studio_kb_vector(chunk_id, revision_id, doc_id, uid, scope_type, "
                        + "embedding_model, dim, vec_json) VALUES(?,?,?,?,?,?,?,?)",
                chunkId, revId, docId, uid, scope, embedding.model(), embedding.dim(),
                mapper.writeValueAsString(embedding.embed(text)));
    }

    private long lastId() {
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    private void activate(long docId, long revId) {
        jdbc.update("UPDATE studio_kb_document SET active_revision_id=? WHERE id=?", revId, docId);
        jdbc.update("UPDATE studio_kb_document_revision SET state='ACTIVE', activated_at=NOW(3) WHERE id=?", revId);
    }

    @Test
    void privateContentNeverLeaksAndRetrievalIdMatchesCitations() throws Exception {
        long aliceDoc = doc("alice", "USER", "私有笔记", MARKER + " alice 私有内容");
        long aliceRev = revision(aliceDoc, 1, "ACTIVE");
        long aliceChunk = chunk(aliceDoc, aliceRev, "私有标题", MARKER + " alice 私有分块正文");
        activate(aliceDoc, aliceRev);
        vector(aliceChunk, aliceRev, aliceDoc, "alice", "USER", MARKER + " alice 私有分块正文");

        long systemDoc = doc(null, "SYSTEM", "公共知识", MARKER + " 公共内容");
        long systemRev = revision(systemDoc, 1, "ACTIVE");
        long systemChunk = chunk(systemDoc, systemRev, "公共标题", MARKER + " 公共分块正文");
        activate(systemDoc, systemRev);
        vector(systemChunk, systemRev, systemDoc, null, "SYSTEM", MARKER + " 公共分块正文");

        HybridRetriever r = retriever(new LocalVectorIndexGateway(jdbc));
        HybridRetriever.Result bob = r.retrieve(req("bob", MARKER));
        assertEquals(KnowledgeStatus.READY, bob.status());
        assertNotNull(bob.retrievalId());
        assertTrue(bob.hits().stream().noneMatch(h -> h.chunkId() == aliceChunk), "他人私有块绝不可命中");
        assertTrue(bob.hits().stream().anyMatch(h -> h.chunkId() == systemChunk));

        // retrievalId 与 [K1]… 一一对应
        List<Map<String, Object>> items = jdbc.queryForList(
                "SELECT no, chunk_id FROM studio_kb_retrieval_item WHERE retrieval_id=? ORDER BY no", bob.retrievalId());
        assertEquals(bob.hits().size(), items.size());
        for (int i = 0; i < items.size(); i++) {
            assertEquals(i + 1, ((Number) items.get(i).get("no")).intValue());
            assertEquals(bob.hits().get(i).chunkId(), ((Number) items.get(i).get("chunk_id")).longValue());
        }

        // 引用点击重新鉴权：他人 retrievalId 一律 403
        KbCitationService citations = new KbCitationService(jdbc);
        assertEquals(systemChunk, citations.open("bob", bob.retrievalId(), 1).chunkId());
        BizException e = assertThrows(BizException.class, () -> citations.open("alice", bob.retrievalId(), 1));
        assertEquals(403, e.getCode());
        assertThrows(BizException.class, () -> citations.open("bob", bob.retrievalId(), 99));
        assertThrows(BizException.class, () -> citations.open("bob", "forged-retrieval-id", 1));
    }

    @Test
    void buildingRevisionAndDeletedDocStayInvisibleWhileActiveVersionRemainsUsable() throws Exception {
        long docId = doc("alice", "USER", "版本文档", MARKER + " 原文");
        long activeRev = revision(docId, 1, "ACTIVE");
        long activeChunk = chunk(docId, activeRev, "旧版本", MARKER + " 旧激活版本正文");
        activate(docId, activeRev);
        vector(activeChunk, activeRev, docId, "alice", "USER", MARKER + " 旧激活版本正文");

        // 重建中：BUILDING 版本块与向量已写入，但不得影响检索
        long buildingRev = revision(docId, 2, "BUILDING");
        long buildingChunk = chunk(docId, buildingRev, "新版本", MARKER + " 新版本更匹配的内容");
        vector(buildingChunk, buildingRev, docId, "alice", "USER", MARKER + " 新版本更匹配的内容");

        long deletedDoc = doc("alice", "USER", "已删除", MARKER + " 删除内容");
        long deletedRev = revision(deletedDoc, 1, "ACTIVE");
        long deletedChunk = chunk(deletedDoc, deletedRev, "删除", MARKER + " 删除分块正文");
        activate(deletedDoc, deletedRev);
        vector(deletedChunk, deletedRev, deletedDoc, "alice", "USER", MARKER + " 删除分块正文");
        jdbc.update("UPDATE studio_kb_document SET delete_state='DELETED', deleted_at=NOW(3) WHERE id=?", deletedDoc);

        HybridRetriever.Result res = retriever(new LocalVectorIndexGateway(jdbc)).retrieve(req("alice", MARKER));
        assertEquals(KnowledgeStatus.READY, res.status());
        assertTrue(res.hits().stream().anyMatch(h -> h.chunkId() == activeChunk), "重建中旧激活版本必须持续可用");
        assertTrue(res.hits().stream().noneMatch(h -> h.chunkId() == buildingChunk), "未激活版本块不可见");
        assertTrue(res.hits().stream().noneMatch(h -> h.chunkId() == deletedChunk), "软删文档立即对新检索不可见");
    }

    @Test
    void vectorFailureDegradesLexicalAndNeverClaimsFullHybrid() {
        long docId = doc("alice", "USER", "降级文档", MARKER + " 降级正文");
        long rev = revision(docId, 1, "ACTIVE");
        chunk(docId, rev, "标题", MARKER + " 关键词可命中正文");
        activate(docId, rev);

        HybridRetriever.Result res = retriever(
                new VectorIndexGatewayRouter(new LocalVectorIndexGateway(jdbc), false))
                .retrieve(req("alice", MARKER));
        assertEquals(KnowledgeStatus.DEGRADED_LEXICAL, res.status());
        assertNotNull(res.degradation());
        assertFalse(res.hits().isEmpty(), "向量故障时关键词检索仍须可用");
        assertNotNull(res.retrievalId());
    }

    @Test
    void statusIsExplicitForNoPermissionDisabledAndNoEvidence() {
        HybridRetriever r = retriever(new LocalVectorIndexGateway(jdbc));
        assertEquals(KnowledgeStatus.NO_PERMISSION,
                r.retrieve(new HybridRetriever.Request("alice", MARKER, "all", null, 10, true, false)).status());
        assertEquals(KnowledgeStatus.DISABLED,
                r.retrieve(new HybridRetriever.Request("alice", MARKER, "all", null, 10, false, true)).status());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_retrieval", Integer.class).intValue(),
                "无权限/关闭时不得落检索台账");
        assertEquals(KnowledgeStatus.NO_EVIDENCE, r.retrieve(req("alice", MARKER)).status());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_retrieval", Integer.class).intValue());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_retrieval_item", Integer.class).intValue());
    }

    @Test
    void citationIsRejectedWhenActiveRevisionChangesOrDocIsDeleted() throws Exception {
        long docId = doc("alice", "USER", "引用文档", MARKER + " 原文");
        long rev1 = revision(docId, 1, "ACTIVE");
        long c1 = chunk(docId, rev1, "标题", MARKER + " 引用正文内容");
        activate(docId, rev1);
        vector(c1, rev1, docId, "alice", "USER", MARKER + " 引用正文内容");
        String rid = retriever(new LocalVectorIndexGateway(jdbc)).retrieve(req("alice", MARKER)).retrievalId();
        KbCitationService citations = new KbCitationService(jdbc);
        assertEquals(c1, citations.open("alice", rid, 1).chunkId());

        long rev2 = revision(docId, 2, "ACTIVE");
        chunk(docId, rev2, "新标题", MARKER + " 新版本正文");
        jdbc.update("UPDATE studio_kb_document SET active_revision_id=? WHERE id=?", rev2, docId);
        BizException stale = assertThrows(BizException.class, () -> citations.open("alice", rid, 1));
        assertEquals(403, stale.getCode(), "旧引用不能成为访问旧版本的旁路");

        jdbc.update("UPDATE studio_kb_document SET delete_state='DELETED', deleted_at=NOW(3) WHERE id=?", docId);
        assertEquals(403, assertThrows(BizException.class, () -> citations.open("alice", rid, 1)).getCode());
    }
}
