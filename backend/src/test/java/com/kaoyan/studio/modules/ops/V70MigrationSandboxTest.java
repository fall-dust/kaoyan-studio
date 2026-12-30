package com.kaoyan.studio.modules.ops;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V70（题目 meta_json.exam 白名单来源标记回填）在 13307 独立沙箱实例上的迁移链实测。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class V70MigrationSandboxTest {

    private String baseUrl(String db) {
        String url = "jdbc:mysql://127.0.0.1:13307/" + db
                + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
        if (url.contains("3306") || !url.startsWith("jdbc:mysql://127.0.0.1:13307/")) {
            throw new IllegalStateException("拒绝在非 13307 沙箱实例上执行迁移测试：" + url);
        }
        return url;
    }

    private Connection conn(String db) throws Exception {
        return DriverManager.getConnection(baseUrl(db), "root", "");
    }

    private Flyway flyway(String db) {
        return Flyway.configure().dataSource(baseUrl(db), "root", "")
                .table("studio_flyway_schema_history")
                .baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/migration").load();
    }

    @Test
    void existingV69DatabaseMigratesV70OnceAndIsIdempotent() throws Exception {
        String db = "bg_sandbox_v70";
        assertTrue(db.startsWith("bg_sandbox_"));
        try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + db + "`");
            st.execute("CREATE DATABASE `" + db + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        try {
            String sql;
            try (var in = new ClassPathResource("db/init/01-schema.sql").getInputStream()) {
                sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
            }
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute(sql);
                // 把基线回拨到 V69，模拟生产存量库停在 V69（结构与 V70 相同，V70 纯数据回填）
                st.execute("UPDATE studio_flyway_schema_history SET version='69' WHERE installed_rank=1");
                // 构造三类题目 + 一条非目标/冲突样本
                st.execute("SET FOREIGN_KEY_CHECKS=0");
                st.execute("INSERT INTO studio_question(qid, subject_code, q_type, max_score, stem_md, source_note, meta_json) VALUES " +
                        "('2013-1', '408', 'choice', 2, 's1', '2013 年 408 试卷', JSON_OBJECT('bookName', 'ds')), " +
                        "('M-2015-1', '302', 'fill', 5, 's2', '2015 年全国硕士研究生招生考试数学（二）', NULL), " +
                        "('M-2027预1-1', '302', 'choice', 5, 's3', '2027 考研数学（二）预测卷（一）', NULL), " +
                        "('X-2014-1', '408', 'choice', 2, 's4', '2014 年 408 试卷', JSON_OBJECT('exam', JSON_OBJECT('year', 1999, 'kind', 'MOCK'))), " +
                        "('KEEP-OTHER', 'db', 'choice', 2, 's5', '普通资料', JSON_OBJECT('note', 'keep'))");
                st.execute("SET FOREIGN_KEY_CHECKS=1");
            }

            flyway(db).migrate();
            flyway(db).migrate(); // 第二次迁移不得产生新迁移记录

            try (Connection c = conn(db); Statement st = c.createStatement()) {
                ResultSet v70 = st.executeQuery("SELECT COUNT(*), SUM(success) FROM studio_flyway_schema_history WHERE version='70' AND type='SQL'");
                assertTrue(v70.next());
                assertEquals(1, v70.getInt(1), "存量库升级到 V70 只执行一次迁移脚本");
                assertEquals(1, v70.getInt(2));

                assertEquals("2013/PAST", examOf(st, "2013-1"), "408 真题回填 exam.year/kind，原有 bookName 保留");
                assertEquals("2015/PAST", examOf(st, "M-2015-1"), "数二真题按 qid 年份回填 PAST");
                assertEquals("2027/PREDICT", examOf(st, "M-2027预1-1"), "预测卷回填 PREDICT");
                assertEquals("1999/MOCK", examOf(st, "X-2014-1"), "已有合法 exam 不被迁移覆盖");
                assertEquals("null/null", examOf(st, "KEEP-OTHER"), "非目标科目不写入 exam");
                ResultSet keepNote = st.executeQuery("SELECT JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.note')) FROM studio_question WHERE qid='KEEP-OTHER'");
                assertTrue(keepNote.next() && "keep".equals(keepNote.getString(1)), "保留其它 meta 键");
            }
        } finally {
            try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", ""); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS `" + db + "`");
            }
        }
    }

    private String examOf(Statement st, String qid) throws Exception {
        ResultSet rs = st.executeQuery("SELECT IFNULL(JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.exam.year')), 'null'), " +
                "IFNULL(JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.exam.kind')), 'null') FROM studio_question WHERE qid='" + qid + "'");
        assertTrue(rs.next());
        return rs.getString(1) + "/" + rs.getString(2);
    }
}
