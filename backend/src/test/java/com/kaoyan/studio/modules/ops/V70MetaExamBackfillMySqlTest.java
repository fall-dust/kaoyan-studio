package com.kaoyan.studio.modules.ops;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StreamUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V70 meta_json.exam 真题来源回填规则验证（默认跳过，KAOYAN_RUN_DB_TESTS=true 时执行，须指向沙箱库）。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class V70MetaExamBackfillMySqlTest {
    @Autowired JdbcTemplate jdbc;
    private final List<Long> insertedIds = new ArrayList<>();
    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);

    @AfterEach
    void cleanup() {
        for (Long id : insertedIds) {
            jdbc.update("DELETE FROM studio_question WHERE id=?", id);
        }
    }

    @Test
    void backfillCrossChecksSourcesPreservesMetaAndIsIdempotent() throws Exception {
        long a = insertQuestion("2098-1", "2098 年 408 试卷", "408", "{\"keepMe\":\"YES\",\"origin\":\"x\"}");
        long b = insertQuestion("u_legacy_408", "2098 年 408 试卷", "408", null);
        long c = insertQuestion("2097-2", "2098 年 408 试卷", "408", null); // qid 与出处年份冲突 → 不写
        long d = insertQuestion("M-2099-填空1", "2099 年全国硕士研究生招生考试数学（二）第 1 题", "302", "{\"tags\":[\"极限\"]}");
        long e = insertQuestion("M-2099预1-选择1", "2099 考研数学（二）预测卷（一）", "302", null);
        long f = insertQuestion("M-2099-填空2", "2098 年全国硕士研究生招生考试数学（二）第 2 题", "302", null); // 年份冲突 → 不写
        long g = insertQuestion("db-ch-q01", "2098 年 408 试卷", "db", null); // 非目标科目 → 不写
        long h = insertQuestion("2098-99", "2098 年 408 试卷", "408", "{\"exam\":{\"year\":2011,\"kind\":\"MOCK\"}}"); // 已有 exam 不覆盖

        String sql = readMigration();
        runStatements(sql);
        runStatements(sql); // 重复执行验证幂等

        Map<String, Object> ma = metaOf(a);
        assertEquals("YES", ma.get("keepMe"), "其余 meta 键必须原样保留");
        assertEquals("x", ma.get("origin"));
        assertEquals(Map.of("year", 2098, "kind", "PAST"), ma.get("exam"));

        assertEquals(Map.of("year", 2098, "kind", "PAST"), metaOf(b).get("exam"), "非标准 qid 但有精确出处标记可写");
        assertNull(metaOf(c).get("exam"), "qid 与 source_note 年份冲突不得写入");
        assertEquals(Map.of("year", 2099, "kind", "PAST"), metaOf(d).get("exam"));
        assertEquals(List.of("极限"), metaOf(d).get("tags"));
        assertEquals(Map.of("year", 2099, "kind", "PREDICT"), metaOf(e).get("exam"), "预测卷必须标 PREDICT 而不是真题");
        assertNull(metaOf(f).get("exam"), "数学 qid 与 source_note 年份不一致不写");
        assertNull(metaOf(g).get("exam"), "非目标科目不写");
        assertEquals(Map.of("year", 2011, "kind", "MOCK"), metaOf(h).get("exam"), "不覆盖已有人工 exam 标记");
    }

    private void runStatements(String sql) {
        for (String part : sql.split(";\\s*\\r?\\n")) {
            StringBuilder clean = new StringBuilder();
            for (String line : part.split("\\r?\\n")) {
                if (!line.trim().startsWith("--")) clean.append(line).append('\n');
            }
            String stmt = clean.toString().trim();
            if (!stmt.isEmpty()) jdbc.execute(stmt);
        }
    }

    private long insertQuestion(String qid, String sourceNote, String subject, String metaJson) {
        String fullQid = switch (qid) {
            case "u_legacy_408" -> "u" + suffix + "-legacy";
            case "db-ch-q01" -> "db-ch-" + suffix;
            default -> qid;
        };
        jdbc.update("INSERT INTO studio_question(qid, subject_code, q_type, stem_md, max_score, source_note, meta_json, scope_type, created_by, qrev) " +
                        "VALUES(?,?, 'choice', 'V70回填测试题', 2.00, ?, CAST(? AS JSON), 'USER', ?, 1)",
                fullQid, subject, sourceNote, metaJson, "v70test");
        Long id = jdbc.queryForObject("SELECT id FROM studio_question WHERE qid=?", Long.class, fullQid);
        insertedIds.add(id);
        return id;
    }

    private Map<String, Object> metaOf(long id) throws Exception {
        String json = jdbc.queryForObject("SELECT CAST(meta_json AS CHAR) FROM studio_question WHERE id=?", String.class, id);
        if (json == null) return new LinkedHashMap<>();
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Map.class);
    }

    private String readMigration() throws Exception {
        try (var in = new ClassPathResource("db/migration/V70__backfill_meta_exam_provenance.sql").getInputStream()) {
            return StreamUtils.copyToString(in, StandardCharsets.UTF_8);
        }
    }
}
