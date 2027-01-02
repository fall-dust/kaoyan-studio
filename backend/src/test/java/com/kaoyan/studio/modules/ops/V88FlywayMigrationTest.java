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
 * V88（切片 4）双路径实测：空库 BASELINE 88 不重跑历史迁移；V87 存量库只执行一次 V88 且结构一致。
 * 严禁指向生产 3306 / kaoyan 库，仅在 -Dkaoyan.bg.sandbox.port=13307 时启用。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class V88FlywayMigrationTest {

    private static final String TABLES = "'studio_ai_mastery_state','studio_ai_study_plan','studio_ai_study_plan_item',"
            + "'studio_ai_grade_trace','studio_ai_eval_run'";
    private static final String COMPARE_TABLES = TABLES
            + ",'studio_ai_chat_session','studio_tutor_run','studio_tutor_batch'";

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
    void freshBaseline88DoesNotReplayHistoryAndHasV88Tables() throws Exception {
        String db = "bg_sandbox_v88_fresh";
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
                    assertEquals(MigrationBaselineSupport.baselineVersion(), rs.getString("version"), "快照基线必须是当前最新迁移版本");
                    assertEquals("BASELINE", rs.getString("type"));
                }
                assertEquals(1, rows, "BASELINE 90 之上不应再执行任何历史迁移");
                assertEquals("5", scalar(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME IN (" + TABLES + ")"));
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_mastery_state' AND INDEX_NAME='uk_mastery_uid_kp' AND NON_UNIQUE=0"));
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_study_plan' AND INDEX_NAME='uk_plan_uid_run' AND NON_UNIQUE=0"));
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_study_plan_item' AND INDEX_NAME='uk_plan_item_q' AND NON_UNIQUE=0"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_mastery_state' AND COLUMN_NAME='mastery_score' AND IS_NULLABLE='YES'"),
                        "证据不足时掌握度必须为 NULL，不得给默认精确值");
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_grade_trace' AND COLUMN_NAME='question_snapshot_hash'"));
            }
        } finally {
            dropDb(db);
        }
    }

    @Test
    void v87HistoryUpgradesV88OnceAndStructureMatchesFresh() throws Exception {
        String db = "bg_sandbox_v88_upgrade";
        createDb(db);
        try {
            importResource(db, "db/init/01-schema.sql");
            importResource(db, "db/init/02-seed.sql");
            String expected;
            try (Connection c = conn(db)) {
                expected = structure(c, db);
            }
            // 模拟停在 V87 的存量库：移除 V88 五张新表并把 BASELINE 回拨到 87
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS studio_ai_study_plan_item, studio_ai_study_plan, studio_ai_mastery_state, "
                        + "studio_ai_grade_trace, studio_ai_eval_run");
st.execute("ALTER TABLE studio_ai_chat_session DROP INDEX idx_acs_stream_lease, DROP COLUMN stream_owner, DROP COLUMN stream_lease_until, DROP COLUMN stream_heartbeat_at, DROP COLUMN stream_cancel_requested");
                st.execute("ALTER TABLE studio_tutor_run DROP INDEX idx_tutor_run_lease, DROP COLUMN lease_owner, DROP COLUMN lease_until, DROP COLUMN heartbeat_at");
                st.execute("ALTER TABLE studio_tutor_batch DROP INDEX idx_tutor_batch_lease, DROP COLUMN lease_owner, DROP COLUMN lease_until, DROP COLUMN heartbeat_at");
                st.execute("ALTER TABLE studio_ai_memory DROP INDEX idx_aim_uid_status, DROP INDEX idx_aim_uid_hash, DROP INDEX idx_aim_source, "
                        + "DROP COLUMN memory_type, DROP COLUMN source_type, DROP COLUMN source_id, DROP COLUMN source_revision, "
                        + "DROP COLUMN confidence, DROP COLUMN status, DROP COLUMN superseded_by, DROP COLUMN purpose_mask, "
                        + "DROP COLUMN sensitivity, DROP COLUMN expires_at, DROP COLUMN content_hash, DROP COLUMN created_by, "
                        + "DROP COLUMN invalidated_at, DROP COLUMN invalid_reason");
                                MigrationBaselineSupport.stripV91(st);
        MigrationBaselineSupport.stripV92(st);
                MigrationBaselineSupport.stripV93(st);
                                st.execute("UPDATE studio_flyway_schema_history SET version='87' WHERE installed_rank=1");
            }
            flyway(db).migrate();
            flyway(db).migrate();
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='88' AND type='SQL' AND success=1"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='89' AND type='SQL' AND success=1"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='90' AND type='SQL' AND success=1"));
                assertEquals(String.valueOf(1 + MigrationBaselineSupport.countAfter("87")), scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history"), "重复 migrate 不得产生重复迁移记录（87基线+88+89+90）");
                assertEquals(expected, structure(c, db), "升级后 V88 结构必须与 V88 空库快照逐列逐索引一致");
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
                    + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME IN (" + COMPARE_TABLES + ") "
                    + "ORDER BY TABLE_NAME,ORDINAL_POSITION");
            while (cols.next()) {
                for (int i = 1; i <= 8; i++) sb.append(cols.getString(i)).append('|');
                sb.append('\n');
            }
            ResultSet idx = st.executeQuery("SELECT TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX,IFNULL(COLUMN_NAME,'-'),NON_UNIQUE "
                    + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                    + "' AND TABLE_NAME IN (" + COMPARE_TABLES + ") ORDER BY TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX");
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
