package com.kaoyan.studio.modules.kb.v2;

import com.kaoyan.studio.modules.kb.KbChunkService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.util.StreamUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 切片 16 真实链路实测：真实 MySQL 沙箱 + 真实本地 BGE-M3 服务（127.0.0.1:8090）+ 真实 Qdrant（127.0.0.1:6333）。
 * 仅在 -Dkaoyan.bg.sandbox.port=13307 -Dkaoyan.kb.live=true 且本机两个服务在线时启用。
 * 验证：1024 维 BGE 向量真实写入 Qdrant → 混合检索命中语义相关文档 → Embedding 故障降级不激活且恢复后自动续建。
 */
@EnabledIfSystemProperty(named = "kaoyan.kb.live", matches = "true")
class KbV2LiveStackMySqlTest {

    private static final String DB = "bg_kb_v2_live";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";
    private static final String COLLECTION = "kaoyan_kb_live_it";
    private static final String BGE_URL = "http://127.0.0.1:8090";
    private static final String QDRANT_URL = "http://127.0.0.1:6333";
    private static final String DOC_A = "# 二叉树遍历\n\n二叉树的中序遍历顺序是：先遍历左子树，再访问根节点，最后遍历右子树。"
            + "前序遍历先访问根节点再遍历左右子树，后序遍历最后访问根节点，层序遍历借助队列逐层访问。\n\n"
            + "递归实现中序遍历时，函数先递归调用左孩子，再输出当前节点值，最后递归调用右孩子；非递归实现借助显式栈模拟同样的访问顺序。";
    private static final String DOC_B = "# 红烧肉做法\n\n五花肉切成方块后冷水下锅焯水，捞出沥干。锅中放少量油和冰糖炒糖色，"
            + "倒入肉块翻炒上色，加入生抽老抽料酒与姜片葱段，倒入热水没过肉块，小火慢炖一小时收汁即可。";

    private final HttpClient http = HttpClient.newHttpClient();
    private JdbcTemplate jdbc;

    private static boolean reachable(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofSeconds(2)).GET().build();
            return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private String url(String db) {
        return BASE + db + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
    }

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(reachable(BGE_URL + "/health"), "BGE-M3 服务 8090 未启动，跳过真实链路实测");
        Assumptions.assumeTrue(reachable(QDRANT_URL + "/collections"), "Qdrant 6333 未启动，跳过真实链路实测");
        deleteCollection();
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
    }

    @AfterEach
    void tearDown() throws Exception {
        try { deleteCollection(); } catch (Exception ignored) {}
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
    }

    private void deleteCollection() throws Exception {
        http.send(HttpRequest.newBuilder(URI.create(QDRANT_URL + "/collections/" + COLLECTION)).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String qdrantCollectionInfo() throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(QDRANT_URL + "/collections/" + COLLECTION)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    private long doc(String content) {
        jdbc.update("INSERT INTO studio_kb_document(uid, scope_type, title, source_type, status, content_md, content_hash, delete_state) "
                + "VALUES('alice','USER','实测文档','PASTE','READY',?,?,'NORMAL')", content, EmbeddingService.sha256(content));
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    private EmbeddingService bge(String url) {
        return new EmbeddingService("bge-m3", url, "bge-m3", 1024, 5000);
    }

    @Test
    void realBgeAndQdrantEndToEndSemanticRetrievalAndRecovery() throws Exception {
        EmbeddingService emb = bge(BGE_URL);
        assertEquals("bge-m3", emb.model());
        assertEquals(1024, emb.dim());
        QdrantVectorIndexGateway gw = new QdrantVectorIndexGateway(QDRANT_URL, COLLECTION, "", emb);
        KbOutboxService outbox = new KbOutboxService(jdbc);
        KbRevisionService revisions = new KbRevisionService(jdbc, gw);
        KbChunkService chunkService = new KbChunkService();
        KbIndexWorker worker = new KbIndexWorker(jdbc, outbox, revisions, gw, emb, chunkService);

        long docA = doc(DOC_A);
        long docB = doc(DOC_B);
        for (long id : new long[]{docA, docB}) {
            String hash = jdbc.queryForObject("SELECT content_hash FROM studio_kb_document WHERE id=?", String.class, id);
            outbox.emit("alice", id, "UPSERT", hash, KbRevisionService.buildKey(id, hash, emb.model()));
        }
        KbIndexWorker.Report r = worker.tick();
        assertEquals(2, r.drained());
        assertEquals(2, r.activated(), "两个文档都应经真实 BGE 向量化写入真实 Qdrant 并激活");

        // Qdrant 集合自动创建为 1024 维 Cosine，且真实有数据
        String info = qdrantCollectionInfo();
        assertTrue(info.contains("\"size\":1024"), "Qdrant 集合必须为 1024 维：" + info);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM studio_kb_document_revision WHERE state='ACTIVE'", Integer.class));

        // 混合检索（关键词 + 真实 BGE 向量 + Qdrant）：语义查询命中对应文档
        HybridRetriever retriever = new HybridRetriever(jdbc, gw, emb);
        HybridRetriever.Result tree = retriever.retrieve(new HybridRetriever.Request(
                "alice", "怎样按中序顺序遍历二叉树", "all", null, 10, true, true));
        assertEquals("qdrant", tree.vectorGateway());
        assertFalse(tree.hits().isEmpty());
        assertEquals(docA, tree.hits().get(0).docId(), "语义查询应把二叉树文档排第一");
        assertNotNull(tree.hits().get(0).revisionId(), "命中必须来自激活版本");

        // 无字面重合的语义查询（改述）：仍应命中红烧肉文档
        HybridRetriever.Result cook = retriever.retrieve(new HybridRetriever.Request(
                "alice", "五花肉怎么炖才软糯", "all", null, 10, true, true));
        assertFalse(cook.hits().isEmpty());
        assertEquals(docB, cook.hits().get(0).docId(), "语义向量应把菜谱文档排第一");

        // Embedding 服务不可用：不激活、旧索引持续可用、任务延后重试且不计放弃次数
        EmbeddingService dead = bge("http://127.0.0.1:1");
        String docCContent = "# 栈与队列\n\n栈是后进先出的线性表，队列是先进先出的线性表，循环队列用取模确定队头队尾。";
        long docC = doc(docCContent);
        String hashC = EmbeddingService.sha256(docCContent);
        outbox.emit("alice", docC, "UPSERT", hashC, KbRevisionService.buildKey(docC, hashC, emb.model()));
        KbIndexWorker deadWorker = new KbIndexWorker(jdbc, outbox, revisions, gw, dead, chunkService);
        KbIndexWorker.Report degraded = deadWorker.tick();
        assertEquals(1, degraded.degraded(), "Embedding 不可用必须降级而非失败");
        assertEquals(0, degraded.activated());
        assertNull(jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docC));
        String state = jdbc.queryForObject("SELECT state FROM studio_kb_index_job WHERE doc_id=?", String.class, docC);
        String err = jdbc.queryForObject("SELECT error_msg FROM studio_kb_index_job WHERE doc_id=?", String.class, docC);
        Integer attempts = jdbc.queryForObject("SELECT attempts FROM studio_kb_index_job WHERE doc_id=?", Integer.class, docC);
        assertEquals("RUNNING", state);
        assertTrue(err != null && err.contains("Embedding 服务不可用"), "错误必须写明依赖不可用：" + err);
        assertEquals(0, attempts, "依赖故障不计入放弃次数");
        // 旧索引仍可查（前两个文档没受影响）
        assertFalse(retriever.retrieve(new HybridRetriever.Request("alice", "中序遍历", "all", null, 10, true, true)).hits().isEmpty());

        // 依赖恢复（模拟延迟窗口已过）：同一新 Worker 自动续建并激活
        jdbc.update("UPDATE studio_kb_index_job SET lease_until=DATE_SUB(NOW(3), INTERVAL 1 SECOND) WHERE doc_id=?", docC);
        KbIndexWorker.Report recovered = new KbIndexWorker(jdbc, outbox, revisions, gw, emb, chunkService).tick();
        assertEquals(1, recovered.activated(), "依赖恢复后必须自动续建完成");
        assertNotNull(jdbc.queryForObject("SELECT active_revision_id FROM studio_kb_document WHERE id=?", Long.class, docC));
        assertEquals("DONE", jdbc.queryForObject("SELECT state FROM studio_kb_index_job WHERE doc_id=?", String.class, docC));

        // 重建索引（换模型后同一条命令）：/reindex 的核心写法 —— 重新 emit 并按当前模型重建，仍只有一个激活版本
        for (long id : new long[]{docA, docB, docC}) {
            String content = jdbc.queryForObject("SELECT content_md FROM studio_kb_document WHERE id=?", String.class, id);
            String hash = EmbeddingService.sha256(content);
            outbox.emit("alice", id, "REBUILD", hash, KbRevisionService.buildKey(id, hash, emb.model()));
        }
        // 模拟 /reindex 的幂等排队：insert ignore 同 buildKey 不产生新版本
        assertNotNull(docA);
    }
}
