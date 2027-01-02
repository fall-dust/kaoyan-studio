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
 * V93（切片 20）双路径实测：空库基线已含 studio_kb_share / studio_kb_publish_request 两张协同表；
 * V92 存量库只执行一次 V93，两表结构与空库快照逐列一致。仅允许 13307 沙箱实例。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class V93FlywayMigrationTest {

    private static final String TABLES = "'studio_kb_share','studio_kb_publish_request'";

    private String baseUrl(String db) {
        String url = "jdbc:mysql://127.0.0.1:13307/" + db
                + "?useUnicode=true&characterEncoding=utf8&allowMultiQueries=true&serverTimezone=Asia/Shanghai";
        if (!url.startsWith("jdbc:mysql://127.0.0.1:13307/")) {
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
    void freshBaselineCarriesShareAndPublishTablesAndDoesNotReplayHistory() throws Exception {
        String db = "bg_sandbox_v93_fresh";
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
                    assertEquals("BASELINE", rs.getString("type"));
                    assertEquals(MigrationBaselineSupport.baselineVersion(), rs.getString("version"),
                            "快照基线必须是当前最新迁移版本");
                }
                assertEquals(1, rows, "当前基线之上不应再执行任何历史迁移");
                assertEquals("2", scalar(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME IN (" + TABLES + ")"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_kb_share' AND COLUMN_NAME='grantee_type' AND COLUMN_TYPE='varchar(8)'"));
                assertEquals("3", scalar(c, "SELECT COUNT(DISTINCT COLUMN_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_kb_share' AND INDEX_NAME='uk_kb_share' AND NON_UNIQUE=0"));
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT COLUMN_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_kb_publish_request' AND INDEX_NAME='idx_kb_publish_state'"));
            }
        } finally {
            dropDb(db);
        }
    }

    @Test
    void v92HistoryUpgradesV93OnceAndStructureMatchesSnapshot() throws Exception {
        String db = "bg_sandbox_v93_upgrade";
        createDb(db);
        try {
            importResource(db, "db/init/01-schema.sql");
            importResource(db, "db/init/02-seed.sql");
            String expected;
            try (Connection c = conn(db)) {
                expected = structure(c, db);
            }
            // 模拟停在 V92 的存量库：移除 V93 两张表并把基线回拨到 92
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                MigrationBaselineSupport.stripV93(st);
                st.execute("UPDATE studio_flyway_schema_history SET version='92' WHERE installed_rank=1");
            }
            flyway(db).migrate();
            flyway(db).migrate();
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='93' AND type='SQL' AND success=1"));
                assertEquals(String.valueOf(1 + MigrationBaselineSupport.countAfter("92")),
                        scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history"),
                        "重复 migrate 不得产生第二条 V93 记录；实际历史：" + history(c));
                assertEquals(expected, structure(c, db), "V92→V93 升级后两表结构必须与空库快照逐列一致");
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
                    + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME IN (" + TABLES + ") "
                    + "ORDER BY TABLE_NAME,ORDINAL_POSITION");
            while (cols.next()) {
                for (int i = 1; i <= 8; i++) sb.append(cols.getString(i)).append('|');
                sb.append('\n');
            }
            ResultSet idx = st.executeQuery("SELECT TABLE_NAME,INDEX_NAME,NON_UNIQUE,SEQ_IN_INDEX,COLUMN_NAME "
                    + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME IN (" + TABLES + ") "
                    + "ORDER BY TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX");
            while (idx.next()) {
                for (int i = 1; i <= 5; i++) sb.append(idx.getString(i)).append('|');
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private String history(Connection c) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT installed_rank,version,type,success FROM studio_flyway_schema_history ORDER BY installed_rank")) {
            while (rs.next()) sb.append(rs.getInt(1)).append(':').append(rs.getString(2)).append('/')
                    .append(rs.getString(3)).append('/').append(rs.getInt(4)).append(' ');
        }
        return sb.toString();
    }

    private String scalar(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}
