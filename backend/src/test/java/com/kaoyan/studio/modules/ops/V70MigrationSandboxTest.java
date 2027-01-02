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
 * V70（题目 meta_json.exam 白名单来源标记回填）在 13307 独立沙箱实例上的实测。
 *
 * <p>当前 db/init/01-schema.sql 已是 V86 终态基线，不能再用「把 BASELINE 回拨到 V69 再跑迁移链」
 * 来模拟存量库（结构已是终态，V74 会重复添加 uk_bank_item_question 而报 Duplicate key）。
 * V70 是纯 UPDATE 幂等迁移、与表结构无关，因此改为在当前基线上直接执行该脚本两次，
 * 覆盖回填规则与幂等性，并确认 Flyway 不会在 BASELINE 86 之上追加任何历史迁移。</p>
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

    private String resource(String path) throws Exception {
        try (var in = new ClassPathResource(path).getInputStream()) {
            return StreamUtils.copyToString(in, StandardCharsets.UTF_8);
        }
    }

    @Test
    void v70ExamBackfillIsIdempotentOnCurrentBaseline() throws Exception {
        String db = "bg_sandbox_v70";
        assertTrue(db.startsWith("bg_sandbox_"));
        try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + db + "`");
            st.execute("CREATE DATABASE `" + db + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        try {
            String schema = resource("db/init/01-schema.sql");
            String v70 = resource("db/migration/V70__backfill_meta_exam_provenance.sql");
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute(schema);
                // 构造三类题目 + 一条非目标/冲突样本
                st.execute("SET FOREIGN_KEY_CHECKS=0");
                st.execute("INSERT INTO studio_question(qid, subject_code, q_type, max_score, stem_md, source_note, meta_json) VALUES " +
                        "('2013-1', '408', 'choice', 2, 's1', '2013 年 408 试卷', JSON_OBJECT('bookName', 'ds')), " +
                        "('M-2015-1', '302', 'fill', 5, 's2', '2015 年全国硕士研究生招生考试数学（二）', NULL), " +
                        "('M-2027预1-1', '302', 'choice', 5, 's3', '2027 考研数学（二）预测卷（一）', NULL), " +
                        "('X-2014-1', '408', 'choice', 2, 's4', '2014 年 408 试卷', JSON_OBJECT('exam', JSON_OBJECT('year', 1999, 'kind', 'MOCK'))), " +
                        "('KEEP-OTHER', 'db', 'choice', 2, 's5', '普通资料', JSON_OBJECT('note', 'keep'))");
                st.execute("SET FOREIGN_KEY_CHECKS=1");
                // V70 纯数据回填：重复执行结果一致
                st.execute(v70);
                st.execute(v70);
            }

            flyway(db).migrate();
            flyway(db).migrate(); // 第二次迁移不得产生新迁移记录

            try (Connection c = conn(db); Statement st = c.createStatement()) {
                ResultSet hist = st.executeQuery("SELECT COUNT(*), MAX(version) FROM studio_flyway_schema_history");
                assertTrue(hist.next());
                assertEquals(1, hist.getInt(1), "终态基线之上不应再追加任何历史迁移记录");
                assertEquals(MigrationBaselineSupport.baselineVersion(), hist.getString(2), "基线记录版本必须等于最新迁移版本");

                assertEquals("2013/PAST", examOf(st, "2013-1"), "408 真题回填 exam.year/kind，原有 bookName 保留");
                assertEquals("2015/PAST", examOf(st, "M-2015-1"), "数二真题按 qid 年份回填 PAST");
                assertEquals("2027/PREDICT", examOf(st, "M-2027预1-1"), "预测卷回填 PREDICT");
                assertEquals("1999/MOCK", examOf(st, "X-2014-1"), "已有合法 exam 不被迁移覆盖");
                assertEquals("null/null", examOf(st, "KEEP-OTHER"), "非目标科目不写入 exam");
                ResultSet keepBook = st.executeQuery("SELECT JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.bookName')) FROM studio_question WHERE qid='2013-1'");
                assertTrue(keepBook.next() && "ds".equals(keepBook.getString(1)), "保留原有 bookName 键");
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
