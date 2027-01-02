package com.kaoyan.studio.modules.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import com.kaoyan.studio.modules.kb.v2.HybridRetriever;
import com.kaoyan.studio.modules.kb.v2.KbCitationService;
import com.kaoyan.studio.modules.kb.v2.KbOutboxService;
import com.kaoyan.studio.modules.kb.v2.KbRevisionService;
import com.kaoyan.studio.modules.kb.v2.LocalVectorIndexGateway;
import com.kaoyan.studio.modules.kb.v2.QdrantVectorIndexGateway;
import com.kaoyan.studio.modules.kb.v2.VectorIndexGateway;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 切片 20 完成标准实测（真实 MySQL 沙箱）：多用户共享可见性贯穿列表、混合检索、向量网关与引用鉴权；
 * 公开申请审核后重建为 SYSTEM；超长文档不再静默截断而标记「部分导入」与缺失范围。
 * 仅在 -Dkaoyan.bg.sandbox.port=13307 时启用，绝不指向生产 3306。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class KbShareVisibilityMySqlTest {

    private static final String DB = "bg_kb_share_visibility";
    private static final String MARKER = "共享可见性标记XYZ";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";

    private JdbcTemplate jdbc;
    private EmbeddingService embedding;
    private final ObjectMapper mapper = new ObjectMapper();

    private String url(String db) {
        return BASE + db + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
    }

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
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
        for (String u : List.of("alice", "bob", "carol", "dave")) {
            jdbc.update("INSERT INTO studio_sys_user(id, username, password_hash, display_name) VALUES(?,?,?,?)",
                    u, u, "x", Character.toUpperCase(u.charAt(0)) + u.substring(1));
        }
        jdbc.update("INSERT INTO studio_sys_role(code, name) VALUES('kbguest','知识访客')");
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
    }

    private void as(String uid, String... perms) {
        StudioPrincipal p = new StudioPrincipal(uid, uid, uid, "", true, List.of(perms));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private long lastId() {
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    private long doc(String uid, String title, String content) {
        jdbc.update("INSERT INTO studio_kb_document(uid, scope_type, title, source_type, status, "
                        + "content_md, content_hash, delete_state) VALUES(?,?,?,'PASTE','READY',?,?,'NORMAL')",
                uid, "USER", title, content, EmbeddingService.sha256(content));
        return lastId();
    }

    private long revision(long docId, int no) {
        jdbc.update("INSERT INTO studio_kb_document_revision(doc_id, revision_no, content_hash, parser_version, "
                        + "chunker_version, embedding_model, state, build_key, chunk_count, vector_count) "
                        + "VALUES(?,?,?,'parse-v1','chunk-v1',?,'ACTIVE',?,1,1)",
                docId, no, EmbeddingService.sha256("content" + no), embedding.model(), "bk-" + docId + "-" + no);
        return lastId();
    }

    private long chunk(long docId, long revId, String heading, String text) {
        jdbc.update("INSERT INTO studio_kb_chunk(doc_id, ord, kind, heading, text, char_len, "
                        + "revision_id, chunk_key, text_hash, token_count) VALUES(?,0,'TEXT',?,?,?,?,?,?,?)",
                docId, heading, text, text.length(), revId,
                ("ck-" + revId + "-" + EmbeddingService.sha256(text)).substring(0, 60),
                EmbeddingService.sha256(text), text.length());
        return lastId();
    }

    private void vector(long chunkId, long revId, long docId, String uid, String scope, String text) throws Exception {
        jdbc.update("INSERT INTO studio_kb_vector(chunk_id, revision_id, doc_id, uid, scope_type, "
                        + "embedding_model, dim, vec_json) VALUES(?,?,?,?,?,?,?,?)",
                chunkId, revId, docId, uid, scope, embedding.model(), embedding.dim(),
                mapper.writeValueAsString(embedding.embed(text)));
    }

    private HybridRetriever.Request req(String uid, String q) {
        return new HybridRetriever.Request(uid, q, "all", null, 10, true, true);
    }

    private KbService kbService() {
        KbService kb = new KbService(jdbc, new KbParseService(), new KbChunkService(),
                "E:/0/考研/智能体工作空间/运行数据/kaoyan-studio/tmp/kb-share-test-upload",
                new KbFolderService(jdbc),
                new KbRevisionService(jdbc, new LocalVectorIndexGateway(jdbc)),
                new KbOutboxService(jdbc));
        kb.setEmbeddingService(embedding);
        return kb;
    }

    @Test
    void shareGrantsFlowThroughListRetrievalVectorGatewayAndCitation() throws Exception {
        long docId = doc("alice", "Alice 的笔记", MARKER + " 私有正文");
        long revId = revision(docId, 1);
        long chunkId = chunk(docId, revId, "标题", MARKER + " 私有分块正文");
        jdbc.update("UPDATE studio_kb_document SET active_revision_id=? WHERE id=?", revId, docId);
        vector(chunkId, revId, docId, "alice", "USER", MARKER + " 私有分块正文");

        KbShareService shares = new KbShareService(jdbc, new KbOutboxService(jdbc), embedding);
        KbService kb = kbService();
        HybridRetriever retriever = new HybridRetriever(jdbc, new LocalVectorIndexGateway(jdbc), embedding);
        KbCitationService citations = new KbCitationService(jdbc);

        // 共享前：bob 列表看不到、检索命不中
        as("bob", "kb:read", "kb:write");
        assertEquals(0, ((Number) kb.listDocs("shared", null, null, null, null, 1, 20).get("total")).intValue());
        HybridRetriever.Result beforeBob = retriever.retrieve(req("bob", MARKER));
        assertTrue(beforeBob.hits().stream().noneMatch(h -> h.chunkId() == chunkId), "未共享前 bob 绝不可命中 alice 私有块");
        assertThrows(BizException.class, () -> kb.detail(docId), "未共享前详情不可读");

        // alice 按用户共享 bob（READ），按角色共享 kbguest（READ 给 carol）
        as("alice", "kb:read", "kb:write");
        List<Map<String, Object>> items = shares.addShare(docId, Map.of("granteeType", "USER", "granteeId", "bob", "permission", "READ"));
        assertEquals(1, items.size());
        assertEquals("Bob", items.get(0).get("granteeName"));
        BizException self = assertThrows(BizException.class,
                () -> shares.addShare(docId, Map.of("granteeType", "USER", "granteeId", "alice", "permission", "READ")));
        assertEquals(400, self.getCode(), "不能共享给自己");
        // 同一对象重复授权是 UPSERT：不产生重复行，权限被更新
        items = shares.addShare(docId, Map.of("granteeType", "USER", "granteeId", "bob", "permission", "WRITE"));
        assertEquals(1, items.size());
        assertEquals("WRITE", items.get(0).get("permission"));
        long roleId = jdbc.queryForObject("SELECT id FROM studio_sys_role WHERE code='kbguest'", Long.class);
        jdbc.update("INSERT INTO studio_sys_user_role(user_id, role_id) VALUES('carol', ?)", roleId);
        shares.addShare(docId, Map.of("granteeType", "ROLE", "granteeId", "kbguest", "permission", "READ"));
        assertEquals(2, shares.listShares(docId).size());

        // 只有文档所有者能查看/管理共享
        as("bob", "kb:read", "kb:write");
        BizException notOwner = assertThrows(BizException.class, () -> shares.listShares(docId));
        assertEquals(403, notOwner.getCode());

        // 共享可见性计算：USER 直接授权 + ROLE 命中；无关用户为空
        assertTrue(KbShareService.sharedDocIds(jdbc, "bob").contains(docId));
        assertTrue(KbShareService.writableSharedDocIds(jdbc, "bob").contains(docId));
        assertTrue(KbShareService.sharedDocIds(jdbc, "carol").contains(docId));
        assertFalse(KbShareService.writableSharedDocIds(jdbc, "carol").contains(docId));
        assertTrue(KbShareService.sharedDocIds(jdbc, "dave").isEmpty());

        // bob 列表「共享给我」/「全部」可见、「我的」不可见；详情可读；总览 sharedDocs=1
        Map<String, Object> sharedList = kb.listDocs("shared", null, null, null, null, 1, 20);
        assertEquals(1, ((Number) sharedList.get("total")).intValue());
        @SuppressWarnings("unchecked")
        Map<String, Object> row = ((List<Map<String, Object>>) sharedList.get("items")).get(0);
        assertEquals(docId, ((Number) row.get("id")).longValue());
        assertEquals(0, ((Number) row.get("mine")).intValue(), "共享给我的文档对 bob 而言不是本人所有");
        List<Map<String, Object>> all = (List<Map<String, Object>>) kb.listDocs("all", null, null, null, null, 1, 20).get("items");
        assertTrue(all.stream().anyMatch(r -> ((Number) r.get("id")).longValue() == docId));
        assertEquals(0, ((Number) kb.listDocs("mine", null, null, null, null, 1, 20).get("total")).intValue());
        assertEquals(docId, ((Number) kb.detail(docId).get("id")).longValue());
        assertEquals(Boolean.FALSE, kb.detail(docId).get("mine"));
        assertEquals(1, ((Number) kb.overview().get("sharedDocs")).intValue());

        // 检索与引用：bob 命中且能打开引用；carol 通过角色共享命中；dave 全部不可见
        HybridRetriever.Result bob = retriever.retrieve(req("bob", MARKER));
        assertTrue(bob.hits().stream().anyMatch(h -> h.chunkId() == chunkId), "共享后 bob 应命中 alice 文档");
        assertEquals(chunkId, citations.open("bob", bob.retrievalId(), 1).chunkId());
        HybridRetriever.Result carol = retriever.retrieve(req("carol", MARKER));
        assertTrue(carol.hits().stream().anyMatch(h -> h.chunkId() == chunkId), "角色共享应让 carol 命中");
        assertEquals(chunkId, citations.open("carol", carol.retrievalId(), 1).chunkId());
        HybridRetriever.Result dave = retriever.retrieve(req("dave", MARKER));
        assertTrue(dave.hits().stream().noneMatch(h -> h.chunkId() == chunkId), "无关用户 dave 不可命中");
        as("dave", "kb:read");
        assertThrows(BizException.class, () -> kb.detail(docId), "dave 读详情应 403");

        // 向量网关：Local 支持共享 docId 分支；Qdrant filter 在 sharedDocIds 非空时追加 docId any 分支
        float[] qv = embedding.embed(MARKER + " 私有分块正文");
        VectorIndexGateway.VectorQuery noShare = new VectorIndexGateway.VectorQuery("bob", qv, null, Set.of(revId), true);
        VectorIndexGateway.VectorQuery withShare = new VectorIndexGateway.VectorQuery("bob", qv, null, Set.of(revId), true, Set.of(docId));
        LocalVectorIndexGateway local = new LocalVectorIndexGateway(jdbc);
        assertTrue(local.search(noShare, 5).isEmpty(), "无共享时向量检索不可见他人文档");
        assertTrue(local.search(withShare, 5).stream().anyMatch(v -> v.chunkId() == chunkId), "带共享 docId 时向量检索可见");
        String qdrantWithout = String.valueOf(QdrantVectorIndexGateway.permissionFilter(noShare));
        String qdrantWith = String.valueOf(QdrantVectorIndexGateway.permissionFilter(withShare));
        assertFalse(qdrantWithout.contains("docId"));
        assertTrue(qdrantWith.contains("docId") && qdrantWith.contains(String.valueOf(docId)), "Qdrant 权限 filter 必须带共享 docId 分支");

        // 撤销 bob 共享后：列表与检索立刻失效，旧 retrievalId 再打开引用被重新鉴权拒绝
        as("alice", "kb:read", "kb:write");
        long bobShareId = ((Number) items.stream().filter(m -> "USER".equals(m.get("granteeType"))).findFirst().orElseThrow().get("id")).longValue();
        // 上面 items 是写权限后的返回（2 条前？重新查询一次按类型定位，避免误取角色共享）
        bobShareId = shares.listShares(docId).stream().filter(m -> "USER".equals(m.get("granteeType")))
                .map(m -> ((Number) m.get("id")).longValue()).findFirst().orElseThrow();
        shares.removeShare(docId, bobShareId);
        as("bob", "kb:read", "kb:write");
        assertEquals(0, ((Number) kb.listDocs("shared", null, null, null, null, 1, 20).get("total")).intValue());
        HybridRetriever.Result bobAfter = retriever.retrieve(req("bob", MARKER));
        assertTrue(bobAfter.hits().stream().noneMatch(h -> h.chunkId() == chunkId), "撤销共享后不可再检索到");
        BizException revoked = assertThrows(BizException.class, () -> citations.open("bob", bob.retrievalId(), 1));
        assertEquals(403, revoked.getCode(), "撤销共享后旧引用必须重新鉴权拒绝");
        // 撤销角色共享后 carol 也失效
        as("alice", "kb:read", "kb:write");
        long roleShareId = shares.listShares(docId).stream().filter(m -> "ROLE".equals(m.get("granteeType")))
                .map(m -> ((Number) m.get("id")).longValue()).findFirst().orElseThrow();
        shares.removeShare(docId, roleShareId);
        assertTrue(retriever.retrieve(req("carol", MARKER)).hits().stream().noneMatch(h -> h.chunkId() == chunkId));
    }

    @Test
    void publishRequestRequiresReviewAndRebuildsAsSystem() throws Exception {
        long docId = doc("alice", "待公开文档", "# 标题\n\n公共发布审核内容");
        long revId = revision(docId, 1);
        long chunkId = chunk(docId, revId, "标题", "公共发布审核内容");
        jdbc.update("UPDATE studio_kb_document SET active_revision_id=? WHERE id=?", revId, docId);
        jdbc.update("INSERT INTO studio_kb_chunk(doc_id, ord, kind, heading, text, char_len, revision_id) VALUES(?,1,'TEXT','h','x',1,?)", docId, revId);

        KbShareService shares = new KbShareService(jdbc, new KbOutboxService(jdbc), embedding);

        // 普通用户无权查看审核队列；owner 可提交申请但不能重复提交
        as("alice", "kb:read", "kb:write");
        Map<String, Object> req = shares.requestPublish(docId, Map.of("note", "课程整理，申请公开"));
        assertEquals("PENDING", req.get("state"));
        assertEquals(400, assertThrows(BizException.class, () -> shares.requestPublish(docId, Map.of())).getCode());
        as("bob", "kb:read", "kb:write");
        BizException forbidden = assertThrows(BizException.class, () -> shares.listPublishRequests("PENDING"));
        assertEquals(403, forbidden.getCode());
        assertEquals(403, assertThrows(BizException.class, () -> shares.reviewPublish(1, true, "ok")).getCode());

        // 内容管理员审核通过：scope→SYSTEM，旧版本/分块/向量清理，outbox 入队重建带 SYSTEM 载荷的新版本
        as("admin", "content:write");
        List<Map<String, Object>> pending = shares.listPublishRequests("PENDING");
        assertEquals(1, pending.size());
        long requestId = ((Number) pending.get(0).get("id")).longValue();
        assertEquals("待公开文档", pending.get(0).get("docTitle"));
        Map<String, Object> result = shares.reviewPublish(requestId, true, "内容合适");
        assertEquals("APPROVED", result.get("state"));
        assertEquals("SYSTEM", jdbc.queryForObject("SELECT scope_type FROM studio_kb_document WHERE id=?", String.class, docId));
        assertNull(jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docId));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_chunk WHERE doc_id=?", Integer.class, docId));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_document_revision WHERE doc_id=?", Integer.class, docId));
        Map<String, Object> outbox = jdbc.queryForMap(
                "SELECT uid, event_type, content_hash, build_key, state FROM studio_kb_outbox WHERE doc_id=? ORDER BY id DESC LIMIT 1", docId);
        assertEquals("alice", outbox.get("uid"), "重建事件归属文档所有者，避免用审核人身份污染索引");
        assertEquals("UPSERT", outbox.get("event_type"));
        assertEquals("PENDING", outbox.get("state"));
        assertEquals(KbRevisionService.buildKey(docId, String.valueOf(outbox.get("content_hash")), embedding.model()), outbox.get("build_key"));

        // 已处理过的申请不能重复审核；驳回不影响文档
        assertEquals(400, assertThrows(BizException.class, () -> shares.reviewPublish(requestId, false, "again")).getCode());
    }

    @Test
    void oversizedPastedDocumentIsMarkedPartialInsteadOfSilentTruncation() {
        int total = 1_500_000 + 500;
        String big = "a".repeat(total);
        long docId = doc("alice", "超大粘贴文档", big);
        as("alice", "kb:read", "kb:write");
        KbService kb = kbService();
        Map<String, Object> detail = kb.reparse(docId);
        String content = String.valueOf(detail.get("content_md") != null ? detail.get("content_md") : detail.get("contentMd"));
        assertTrue(content.startsWith("> 部分导入"), "超长文档必须在文首标记部分导入，而不是静默截断");
        assertTrue(content.contains("原文共 " + total + " 字符"), "必须写明原文字符总数");
        assertTrue(content.contains("缺失范围：第 1500001–" + total + " 字符"), "必须写明缺失范围");
        assertTrue(content.startsWith("> 部分导入：原文共"), "notice 格式稳定");
        assertEquals("READY", detail.get("status"));
        assertTrue(((Number) detail.get("chunk_count")).intValue() > 0 || ((Number) detail.get("chunkCount")).intValue() > 0);
    }
}
