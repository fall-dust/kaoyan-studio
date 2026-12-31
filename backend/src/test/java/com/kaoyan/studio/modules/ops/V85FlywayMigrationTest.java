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
 * V85（切片 1）双路径实测：空库 BASELINE 85 不重跑历史迁移；V84 存量库只执行一次 V85 且结构一致。
 * 严禁指向生产 3306 / kaoyan 库，仅在 -Dkaoyan.bg.sandbox.port=13307 时启用。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class V85FlywayMigrationTest {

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

    private void importResource(String db, String path) throws Exception {
        String sql;
        try (var in = new ClassPathResource(path).getInputStream()) {
            sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
        }
        try (Connection c = conn(db); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private void createDb(String db) throws Exception {
        assertTrue(db.startsWith("bg_sandbox_"));
        try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + db + "`");
            st.execute("CREATE DATABASE `" + db + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
    }

    private void dropDb(String db) throws Exception {
        try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + db + "`");
        }
    }

    @Test
    void freshBaseline85DoesNotReplayHistoryAndHasIntentTables() throws Exception {
        String db = "bg_sandbox_v85_fresh";
        createDb(db);
        try {
            importResource(db, "db/init/01-schema.sql");
            importResource(db, "db/init/02-seed.sql");
            flyway(db).migrate();
            flyway(db).migrate();
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                ResultSet rs = st.executeQuery("SELECT version, type, success FROM studio_flyway_schema_history ORDER BY installed_rank");
                int rows = 0;
                while (rs.next()) {
                    rows++;
                    assertEquals(1, rs.getInt("success"));
                    assertEquals("85", rs.getString("version"));
                    assertEquals("BASELINE", rs.getString("type"));
                }
                assertEquals(1, rows, "BASELINE 85 之上不应再执行任何历史迁移");
                assertEquals("3", scalar(c, "SELECT setting_value FROM studio_sys_setting WHERE setting_key='account.cancel.cooling-days'"));
                assertEquals("2", scalar(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME IN ('studio_ai_action_intent','studio_ai_model_call_ledger')"));
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_action_intent' AND INDEX_NAME='uk_aiai_uid_idem' AND NON_UNIQUE=0"));
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_model_call_ledger' AND INDEX_NAME='uk_aimc_idem' AND NON_UNIQUE=0"));
            }
        } finally {
            dropDb(db);
        }
    }

    @Test
    void v84HistoryUpgradesV85OnceAndStructureMatchesFresh() throws Exception {
        String db = "bg_sandbox_v85_upgrade";
        createDb(db);
        try {
            importResource(db, "db/init/01-schema.sql");
            importResource(db, "db/init/02-seed.sql");
            String expected;
            try (Connection c = conn(db)) {
                expected = structure(c, db);
            }
            // 模拟停在 V84 的存量库：移除 V85 新增的两张表并把 BASELINE 回拨
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS studio_ai_action_intent");
                st.execute("DROP TABLE IF EXISTS studio_ai_model_call_ledger");
                st.execute("UPDATE studio_flyway_schema_history SET version='84' WHERE installed_rank=1");
            }
            flyway(db).migrate();
            flyway(db).migrate();
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='85' AND type='SQL' AND success=1"));
                assertEquals("2", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history"), "重复 migrate 不得产生第二条 V85 记录");
                assertEquals(expected, structure(c, db), "升级后两张新表结构必须与 V85 空库快照逐列逐索引一致");
            }
        } finally {
            dropDb(db);
        }
    }

    private String structure(Connection c, String db) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Statement st = c.createStatement()) {
            ResultSet cols = st.executeQuery("SELECT TABLE_NAME,ORDINAL_POSITION,COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,"
                    + "IFNULL(COLUMN_DEFAULT,'<NULL>'),EXTRA,COLUMN_COMMENT FROM information_schema.COLUMNS "
                    + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME IN ('studio_ai_action_intent','studio_ai_model_call_ledger') "
                    + "ORDER BY TABLE_NAME,ORDINAL_POSITION");
            while (cols.next()) {
                for (int i = 1; i <= 8; i++) sb.append(cols.getString(i)).append('|');
                sb.append('\n');
            }
            ResultSet idx = st.executeQuery("SELECT TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX,IFNULL(COLUMN_NAME,'-'),NON_UNIQUE "
                    + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                    + "' AND TABLE_NAME IN ('studio_ai_action_intent','studio_ai_model_call_ledger') "
                    + "ORDER BY TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX");
            while (idx.next()) {
                for (int i = 1; i <= 5; i++) sb.append(idx.getString(i)).append('|');
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private String scalar(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}
