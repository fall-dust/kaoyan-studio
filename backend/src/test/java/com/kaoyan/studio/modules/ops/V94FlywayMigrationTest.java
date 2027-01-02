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
 * V94（切片 21）双路径实测：空库基线已含 studio_ai_rollout_version 与 9 条内置版本；
 * V93 存量库只执行一次 V94，表结构与种子行和空库快照一致。仅允许 13307 沙箱实例。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class V94FlywayMigrationTest {

    private static final String DB = "bg_sandbox_v94";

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

    private void recreateDb() throws Exception {
        try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            st.execute("CREATE DATABASE `" + DB + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
    }

    private void dropDb() throws Exception {
        try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", ""); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
    }

    @Test
    void freshBaselineCarriesRolloutVersionTableAndBuiltins() throws Exception {
        recreateDb();
        try {
            importResource(DB, "db/init/01-schema.sql");
            importResource(DB, "db/init/02-seed.sql");
            flyway(DB).migrate();
            flyway(DB).migrate();
            try (Connection c = conn(DB); Statement st = c.createStatement()) {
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
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + DB
                        + "' AND TABLE_NAME='studio_ai_rollout_version'"));
                assertEquals("2", scalar(c, "SELECT COUNT(DISTINCT COLUMN_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + DB
                        + "' AND TABLE_NAME='studio_ai_rollout_version' AND INDEX_NAME='uk_ai_rollout_dim_key' AND NON_UNIQUE=0"));
                assertEquals("9", scalar(c, "SELECT COUNT(*) FROM studio_ai_rollout_version"));
                assertEquals("4", scalar(c, "SELECT COUNT(DISTINCT dimension) FROM studio_ai_rollout_version"));
            }
        } finally {
            dropDb();
        }
    }

    @Test
    void v93HistoryUpgradesV94OnceAndStructureMatchesSnapshot() throws Exception {
        recreateDb();
        try {
            importResource(DB, "db/init/01-schema.sql");
            importResource(DB, "db/init/02-seed.sql");
            String expected;
            try (Connection c = conn(DB)) {
                expected = structure(c);
            }
            try (Connection c = conn(DB); Statement st = c.createStatement()) {
                MigrationBaselineSupport.stripV94(st);
                st.execute("UPDATE studio_flyway_schema_history SET version='93' WHERE installed_rank=1");
            }
            flyway(DB).migrate();
            flyway(DB).migrate();
            try (Connection c = conn(DB); Statement st = c.createStatement()) {
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='94' AND type='SQL' AND success=1"));
                assertEquals(String.valueOf(1 + MigrationBaselineSupport.countAfter("93")),
                        scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history"),
                        "重复 migrate 不得产生第二条 V94 记录");
                assertEquals(expected, structure(c), "V93→V94 升级后表结构必须与空库快照逐列一致");
                assertEquals("9", scalar(c, "SELECT COUNT(*) FROM studio_ai_rollout_version"));
            }
        } finally {
            dropDb();
        }
    }

    private String structure(Connection c) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Statement st = c.createStatement()) {
            ResultSet cols = st.executeQuery("SELECT ORDINAL_POSITION,COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,"
                    + "IFNULL(COLUMN_DEFAULT,'<NULL>'),EXTRA,COLUMN_COMMENT FROM information_schema.COLUMNS "
                    + "WHERE TABLE_SCHEMA='" + DB + "' AND TABLE_NAME='studio_ai_rollout_version' "
                    + "ORDER BY ORDINAL_POSITION");
            while (cols.next()) {
                for (int i = 1; i <= 7; i++) sb.append(cols.getString(i)).append('|');
                sb.append('\n');
            }
            ResultSet idx = st.executeQuery("SELECT INDEX_NAME,NON_UNIQUE,SEQ_IN_INDEX,COLUMN_NAME "
                    + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + DB + "' "
                    + "AND TABLE_NAME='studio_ai_rollout_version' ORDER BY INDEX_NAME,SEQ_IN_INDEX");
            while (idx.next()) {
                for (int i = 1; i <= 4; i++) sb.append(idx.getString(i)).append('|');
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
