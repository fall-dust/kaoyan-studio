package com.kaoyan.studio.modules.kb.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.kb.KbSourceExtractor;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 切片 16：真实依赖（BGE-M3 HTTP Embedding + Qdrant）适配层的契约测试。
 * 用 JDK 内置 HttpServer 做协议桩，验证请求形状、批量分片、维度校验、集合自建与失败语义；
 * 业务来源 outbox 用 Mockito 验证幂等与异常吞掉。
 */
class KbV2RealDepsUnitTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private interface Handler {
        void handle(HttpExchange ex, String body) throws IOException;
    }

    private String start(Function<String, Handler> router) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Handler h = router.apply(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            try {
                if (h == null) {
                    ex.sendResponseHeaders(404, -1);
                } else {
                    h.handle(ex, body);
                }
            } catch (Exception e) {
                ex.sendResponseHeaders(500, -1);
            } finally {
                ex.close();
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void json(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
    }

    // ---------------- BGE-M3 HTTP provider ----------------

    @Test
    void bgeM3ProviderBatchesBy32AndReturnsVectorsInOrder() throws Exception {
        List<Integer> batchSizes = Collections.synchronizedList(new ArrayList<>());
        String url = start(key -> {
            if (!"POST /embed".equals(key)) return null;
            return (ex, body) -> {
                JsonNode texts = mapper.readTree(body).path("texts");
                batchSizes.add(texts.size());
                StringBuilder sb = new StringBuilder("{\"vectors\":[");
                for (int i = 0; i < texts.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append('[').append(i).append(",0.5,0.25,0.125]");
                }
                sb.append("],\"dim\":4}");
                json(ex, 200, sb.toString());
            };
        });
        // 直接经 Spring 构造入口：provider=bge-m3 启用 HTTP，维度取配置值 4（仅测试用）
        EmbeddingService svc = new EmbeddingService("bge-m3", url, "bge-m3", 4, 2000);
        assertEquals("bge-m3", svc.model());
        assertEquals(4, svc.dim());

        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 70; i++) texts.add("文本" + i);
        List<float[]> vecs = svc.embedAll(texts);
        assertEquals(70, vecs.size());
        assertEquals(List.of(32, 32, 6), batchSizes, "必须按 32 条一片批量请求，且保持顺序");
        assertArrayEquals(new float[]{0f, 0.5f, 0.25f, 0.125f}, vecs.get(0), 1e-6f);
        assertArrayEquals(new float[]{5f, 0.5f, 0.25f, 0.125f}, vecs.get(37), 1e-6f, "第二片第 6 条应还原为片内序号");
    }

    @Test
    void bgeM3ProviderFailsLoudlyOnHttpErrorAndWrongDimension() throws Exception {
        String url = start(key -> {
            if (!"POST /embed".equals(key)) return null;
            return (ex, body) -> {
                String mode = ex.getRequestHeaders().getFirst("X-Mode");
                if ("bad-dim".equals(mode)) {
                    json(ex, 200, "{\"vectors\":[[0.1,0.2]],\"dim\":2}");
                } else if ("count".equals(mode)) {
                    json(ex, 200, "{\"vectors\":[],\"dim\":4}");
                } else {
                    ex.sendResponseHeaders(503, -1);
                }
            };
        });
        EmbeddingService svc = new EmbeddingService("bge-m3", url, "bge-m3", 4, 2000);
        assertThrows(EmbeddingService.EmbeddingUnavailableException.class, () -> svc.embed("x"), "非 200 必须抛不可用");

        String badDimUrl = start(key -> {
            if (!"POST /embed".equals(key)) return null;
            return (ex, body) -> json(ex, 200, "{\"vectors\":[[0.1,0.2]],\"dim\":2}");
        });
        EmbeddingService badDim = new EmbeddingService("bge-m3", badDimUrl, "bge-m3", 4, 2000);
        assertThrows(EmbeddingService.EmbeddingUnavailableException.class, () -> badDim.embed("x"), "维度不符必须抛不可用");

        // 服务完全不可达（端口未监听）也必须是明确的不可用异常，而不是 NPE/其他异常
        EmbeddingService down = new EmbeddingService("bge-m3", "http://127.0.0.1:1", "bge-m3", 4, 500);
        assertThrows(EmbeddingService.EmbeddingUnavailableException.class, () -> down.embed("x"));
    }

    @Test
    void hashProviderIsDefaultAndBgeAliasesEnableHttp() {
        EmbeddingService hash = new EmbeddingService("hash", "http://127.0.0.1:1", "bge-m3", 1024, 500);
        assertEquals("local-hash-v1", hash.model());
        assertEquals(96, hash.dim());
        EmbeddingService bge = new EmbeddingService("BGE_M3", "http://127.0.0.1:1", "bge-m3", 1024, 500);
        assertEquals("bge-m3", bge.model());
        assertEquals(1024, bge.dim());
    }

    // ---------------- Qdrant gateway ----------------

    @Test
    void qdrantAutoCreatesCollectionWhenMissingThenSearchesAndUpserts() throws Exception {
        AtomicInteger getCollection = new AtomicInteger();
        List<String> puts = Collections.synchronizedList(new ArrayList<>());
        String url = start(key -> switch (key) {
            case "GET /collections/kaoyan_kb" -> (ex, body) -> {
                getCollection.incrementAndGet();
                json(ex, 404, "{\"status\":{\"error\":\"Not found\"}}");
            };
            case "PUT /collections/kaoyan_kb" -> (ex, body) -> {
                puts.add(body);
                json(ex, 200, "{\"result\":true,\"status\":\"ok\"}");
            };
            case "PUT /collections/kaoyan_kb/points" -> (ex, body) -> {
                puts.add(body);
                json(ex, 200, "{\"result\":{\"status\":\"completed\"},\"status\":\"ok\"}");
            };
            case "POST /collections/kaoyan_kb/points/search" -> (ex, body) -> {
                puts.add(body);
                json(ex, 200, "{\"result\":[{\"id\":\"x\",\"score\":0.91,\"payload\":{\"chunkId\":12,\"revisionId\":7,\"docId\":3,\"uid\":\"alice\",\"scopeType\":\"USER\"}}],\"status\":\"ok\"}");
            };
            default -> null;
        });
        EmbeddingService emb = new EmbeddingService(new EmbeddingService.LocalHashEmbeddingProvider());
        QdrantVectorIndexGateway gw = new QdrantVectorIndexGateway(url, "kaoyan_kb", "", emb);
        VectorIndexGateway.VectorQuery q = new VectorIndexGateway.VectorQuery("alice", new float[96], null, java.util.Set.of(7L), true);
        List<VectorIndexGateway.VectorHit> hits = gw.search(q, 5);
        assertEquals(1, hits.size());
        assertEquals(12L, hits.get(0).chunkId());
        assertEquals(7L, hits.get(0).revisionId());
        assertEquals(0.91, hits.get(0).score(), 1e-9);

        // 首次查询时 404 → 自建集合一次（维度=当前 Embedding 维度，距离 Cosine），后续复用缓存不重复建
        assertTrue(puts.get(0).contains("\"size\":96") && puts.get(0).contains("Cosine"), "自建集合必须带当前维度与 Cosine：" + puts.get(0));
        gw.search(q, 5);
        assertEquals(1, getCollection.get(), "集合就绪后必须缓存，不重复 GET/PUT");
        String searchBody = puts.get(2);
        assertTrue(searchBody.contains("alice") && searchBody.contains("revisionId") && searchBody.contains("7"), "检索必须带权限与激活版本过滤");

        // 维度不符：在发 HTTP 前就被拒绝，不写错维度向量
        int before = puts.size();
        assertThrows(VectorIndexGateway.VectorUnavailableException.class, () -> gw.upsert(List.of(
                new VectorIndexGateway.VectorPoint(1L, 2L, 3L, "alice", "USER", "NOTE", null, "local-hash-v1", new float[10]))));
        assertEquals(before, puts.size(), "维度不符不得发出任何写请求");
        // 正确维度的 upsert 成功，payload 带齐过滤字段
        gw.upsert(List.of(new VectorIndexGateway.VectorPoint(1L, 2L, 3L, "alice", "USER", "NOTE", null, "local-hash-v1", new float[96])));
        String up = puts.get(puts.size() - 1);
        assertTrue(up.contains("chunkId") && up.contains("revisionId") && up.contains("scopeType") && up.contains("sourceType"));
    }

    @Test
    void qdrantRejectsExistingCollectionWithDifferentDim() throws Exception {
        String url = start(key -> {
            if (!"GET /collections/kaoyan_kb".equals(key)) return null;
            return (ex, body) -> json(ex, 200, "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":96,\"distance\":\"Cosine\"}}}}}");
        });
        EmbeddingService emb = new EmbeddingService("bge-m3", "http://127.0.0.1:1", "bge-m3", 1024, 500);
        QdrantVectorIndexGateway gw = new QdrantVectorIndexGateway(url, "kaoyan_kb", "", emb);
        VectorIndexGateway.VectorQuery q = new VectorIndexGateway.VectorQuery("alice", new float[1024], null, java.util.Set.of(1L), true);
        VectorIndexGateway.VectorUnavailableException e = assertThrows(VectorIndexGateway.VectorUnavailableException.class, () -> gw.search(q, 5));
        assertTrue(e.getMessage().contains("维度"), "必须明确说明维度不一致而不是静默失败：" + e.getMessage());
    }

    // ---------------- 业务来源 outbox ----------------

    @Test
    void businessSourceInsertsDocAndEmitsOutboxOnceThenSkipsWhenUnchanged() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        KbSourceExtractor extractor = mock(KbSourceExtractor.class);
        KbOutboxService outbox = mock(KbOutboxService.class);
        EmbeddingService emb = new EmbeddingService();
        KbBusinessSourceService svc = new KbBusinessSourceService(jdbc, extractor, outbox, emb);

        when(extractor.collectNotes("alice")).thenReturn(List.of(
                new KbSourceExtractor.SourceItem("NOTE", "1", "线性代数错题", null, "矩阵相似对角化条件笔记正文", null),
                new KbSourceExtractor.SourceItem("NOTE", "2", "空笔记", null, "  ", null)));
        // 1) 尚无自动索引文档：INSERT 文档并 emit UPSERT
        when(jdbc.queryForList(anyString(), eq(Long.class), eq("alice"), eq("NOTE"))).thenReturn(List.of());
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbc.queryForObject(eq("SELECT LAST_INSERT_ID()"), eq(Long.class))).thenReturn(55L);
        when(outbox.emit(eq("alice"), eq(55L), eq("UPSERT"), anyString(), anyString())).thenReturn(9L);
        assertEquals(9L, svc.enqueueCurrentUser("alice", "note"));
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(contains("INSERT INTO studio_kb_document"), args.capture());
        assertEquals("alice", args.getValue()[0]);
        assertEquals("USER", args.getValue()[1]);
        assertEquals("BUSINESS", args.getValue()[3]);
        assertTrue(String.valueOf(args.getValue()[7]).contains("## 线性代数错题"), "渲染必须按标题分段：" + args.getValue()[7]);
        assertFalse(String.valueOf(args.getValue()[7]).contains("## null"), "空条目不得产生标题");
        verify(outbox).emit(eq("alice"), eq(55L), eq("UPSERT"), anyString(), anyString());
        // buildKey 必须含 embeddingModel（换模型后同一内容可重建新版本）
        String expectedKey = KbRevisionService.buildKey(55L, EmbeddingService.sha256("## 线性代数错题\n\n矩阵相似对角化条件笔记正文"), "local-hash-v1");
        verify(outbox).emit("alice", 55L, "UPSERT", EmbeddingService.sha256("## 线性代数错题\n\n矩阵相似对角化条件笔记正文"), expectedKey);

        // 2) 已有文档且哈希未变、已有激活版本 → 幂等不产生事件
        JdbcTemplate jdbc2 = mock(JdbcTemplate.class);
        KbOutboxService outbox2 = mock(KbOutboxService.class);
        KbBusinessSourceService svc2 = new KbBusinessSourceService(jdbc2, extractor, outbox2, emb);
        String md = "## 线性代数错题\n\n矩阵相似对角化条件笔记正文";
        when(jdbc2.queryForList(anyString(), eq(Long.class), eq("alice"), eq("NOTE"))).thenReturn(List.of(55L));
        when(jdbc2.queryForList(anyString(), eq(55L))).thenReturn(List.of(
                Map.of("content_hash", EmbeddingService.sha256(md), "active_revision_id", 3L, "delete_state", "NORMAL")));
        assertEquals(0L, svc2.enqueueCurrentUser("alice", "NOTE"));
        verify(outbox2, never()).emit(any(), anyLong(), anyString(), anyString(), anyString());

        // 3) 文档已删除 → 跳过（恢复入口走文档 restore 自身语义）
        JdbcTemplate jdbc3 = mock(JdbcTemplate.class);
        KbOutboxService outbox3 = mock(KbOutboxService.class);
        KbBusinessSourceService svc3 = new KbBusinessSourceService(jdbc3, extractor, outbox3, emb);
        when(jdbc3.queryForList(anyString(), eq(Long.class), eq("alice"), eq("NOTE"))).thenReturn(List.of(55L));
        when(jdbc3.queryForList(anyString(), eq(55L))).thenReturn(List.of(
                Map.of("content_hash", "other", "active_revision_id", 3L, "delete_state", "DELETED")));
        assertEquals(0L, svc3.enqueueCurrentUser("alice", "NOTE"));
        verify(outbox3, never()).emit(any(), anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void businessSourceSwallowsErrorsSoBusinessWriteIsNeverBlocked() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        KbSourceExtractor extractor = mock(KbSourceExtractor.class);
        KbOutboxService outbox = mock(KbOutboxService.class);
        when(extractor.collectQuestions()).thenThrow(new RuntimeException("boom"));
        KbBusinessSourceService svc = new KbBusinessSourceService(jdbc, extractor, outbox, new EmbeddingService());
        assertEquals(0L, svc.enqueueCurrentUser("alice", KbBusinessSourceService.TYPE_QUESTION), "异常必须吞掉并返回 0");
        assertEquals(0L, svc.enqueueCurrentUser("", KbBusinessSourceService.TYPE_QUESTION));
    }
}
