package com.kaoyan.studio.modules.ai.v2;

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
 * trace 补全的库内合同（方案 14.1，真实 MySQL 13307 沙箱 + 空库基线 91）。
 *
 * <p>覆盖：台账 token / 成本字段能被 trace 读回并汇总；运行使用的 retrievalId、降级状态、
 * 激活版本与引用清单以 {@code studio_kb_retrieval_item} 权威落库回填到该 run 的台账行，
 * 且只回填一次（重复补不同 retrievalId 不覆盖既有事实）。仅在 13307 沙箱开启时运行。</p>
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class AiTraceUsageMySqlTest {

    private static final String DB = "bg_ai_trace_usage";
    private static final String BASE = "jdbc:mysql://127.0.0.1:13307/";

    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;
    private AiTraceService trace;

    private String url(String db) {
        return BASE + db + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
    }

    @BeforeEach
    void setUp() throws Exception {
        try (Connection c = DriverManager.getConnection(url("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            st.execute("CREATE DATABASE `" + DB + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        for (String res : List.of("db/init/01-schema.sql", "db/init/02-seed.sql")) {
            String sql;
            try (var in = new ClassPathResource(res).getInputStream()) {
                sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
            }
            try (Connection c = DriverManager.getConnection(url(DB), "root", ""); Statement st = c.createStatement()) {
                st.execute(sql);
            }
        }
        ds = new SingleConnectionDataSource(url(DB), "root", "", true);
        jdbc = new JdbcTemplate(ds);
        trace = new AiTraceService(jdbc);
    }

    @AfterEach
    void tearDown() {
        if (ds != null) ds.destroy();
    }

    private void ledger(String traceId, long runId, Integer prompt, Integer completion, String status, Long micros) {
        jdbc.update("INSERT INTO studio_ai_model_call_ledger(trace_id, run_id, uid, purpose, model, outcome, latency_ms, "
                        + "prompt_tokens, completion_tokens, total_tokens, cost_micros, cost_status, retry_count) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                traceId, String.valueOf(runId), "u1", "CHAT", "mock-model", "OK", 120,
                prompt, completion,
                prompt == null || completion == null ? null : prompt + completion, micros, status, 0);
    }

    private void retrieval(String retrievalId, String uid, long docA, long docB, boolean withItems) {
        jdbc.update("INSERT INTO studio_kb_retrieval(retrieval_id, uid, query_hash, status) VALUES(?,?,?, 'READY')",
                retrievalId, uid, "h-" + retrievalId);
        if (!withItems) return;
        // 第 3 条与第 1 条同文档同版本：引用清单按 doc:rev 去重，但 citation_count 仍按检索条数计
        jdbc.update("INSERT INTO studio_kb_retrieval_item(retrieval_id, no, chunk_id, doc_id, revision_id, content_hash) VALUES(?,?,?,?,?,?)",
                retrievalId, 1, 101L, docA, 11L, "ha");
        jdbc.update("INSERT INTO studio_kb_retrieval_item(retrieval_id, no, chunk_id, doc_id, revision_id, content_hash) VALUES(?,?,?,?,?,?)",
                retrievalId, 2, 102L, docB, 13L, "hb");
        jdbc.update("INSERT INTO studio_kb_retrieval_item(retrieval_id, no, chunk_id, doc_id, revision_id, content_hash) VALUES(?,?,?,?,?,?)",
                retrievalId, 3, 103L, docA, 11L, "ha");
    }

    @Test
    void ledgerUsageAndCostAreReadableFromTrace() {
        ledger("t-1", 9001, 1000, 500, "PRICED", 6000L);
        ledger("t-1", 9001, null, null, "NO_USAGE", null);

        Map<String, Object> out = trace.byTraceId("u1", "t-1");
        assertEquals(2, out.get("modelCallCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls = (List<Map<String, Object>>) out.get("modelCalls");
        assertEquals(1000, calls.get(0).get("prompt_tokens"));
        assertEquals(6000L, ((Number) calls.get(0).get("cost_micros")).longValue());
        assertEquals("NO_USAGE", calls.get(1).get("cost_status"));

        @SuppressWarnings("unchecked")
        Map<String, Object> usage = (Map<String, Object>) out.get("usage");
        assertEquals(1000L, usage.get("promptTokens"));
        assertEquals(500L, usage.get("completionTokens"));
        assertEquals(1500L, usage.get("totalTokens"));
        assertEquals(6000L, usage.get("costMicros"));
        assertEquals(1, usage.get("pricedCalls"));
        assertEquals(1, usage.get("noUsageCalls"));
    }

    @Test
    void runRetrievalFactsBackfilledOnceFromRetrievalItems() {
        ledger("t-2", 9002, 120, 30, "PRICED", 1080L);
        retrieval("rt-1", "u1", 7L, 9L, true);

        trace.enrichRetrieval(9002L, "rt-1", true, "DEGRADED");

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT retrieval_id, retrieval_degraded, retrieval_reason, citation_count, citation_refs, active_revision "
                        + "FROM studio_ai_model_call_ledger WHERE run_id='9002'");
        assertEquals("rt-1", row.get("retrieval_id"));
        assertTrue(Boolean.TRUE.equals(row.get("retrieval_degraded")), "降级状态应落 1");
        assertEquals("DEGRADED", row.get("retrieval_reason"));
        assertEquals(3, ((Number) row.get("citation_count")).intValue(), "引用条数按检索条目计，不去重");
        assertEquals("7:11,9:13", row.get("citation_refs"), "引用定位按 doc:rev 去重并保持检索顺序");
        assertEquals(13L, ((Number) row.get("active_revision")).longValue(), "激活版本取引用中最大的 revision");

        // 再次补另一个 retrievalId：已回填过的行不覆盖（只补 retrieval_id IS NULL 的行）
        trace.enrichRetrieval(9002L, "rt-2", false, "READY");
        assertEquals("rt-1", jdbc.queryForObject(
                "SELECT retrieval_id FROM studio_ai_model_call_ledger WHERE run_id='9002'", String.class));
    }

    @Test
    void emptyRetrievalRecordsZeroCitationsAndBlankIdIsIgnored() {
        ledger("t-3", 9003, 10, 5, "PRICED", 90L);
        retrieval("rt-empty", "u1", 0L, 0L, false);

        trace.enrichRetrieval(9003L, "rt-empty", null, "EMPTY");
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT retrieval_id, retrieval_degraded, citation_count, citation_refs, active_revision "
                        + "FROM studio_ai_model_call_ledger WHERE run_id='9003'");
        assertEquals("rt-empty", row.get("retrieval_id"));
        assertNull(row.get("retrieval_degraded"), "降级状态未知时留空，不默认成 0");
        assertEquals(0, ((Number) row.get("citation_count")).intValue());
        assertNull(row.get("citation_refs"));
        assertNull(row.get("active_revision"));

        // 空 retrievalId 直接忽略，不写入半成品事实
        ledger("t-3b", 9004, 10, 5, "PRICED", 90L);
        trace.enrichRetrieval(9004L, "  ", true, "DEGRADED");
        assertNull(jdbc.queryForObject(
                "SELECT retrieval_id FROM studio_ai_model_call_ledger WHERE run_id='9004'", String.class));
    }
}
