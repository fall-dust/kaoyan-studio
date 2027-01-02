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
 * V87（切片 3）双路径实测：空库 BASELINE 87 不重跑历史迁移；V86 存量库只执行一次 V87 且结构一致。
 * 严禁指向生产 3306 / kaoyan 库，仅在 -Dkaoyan.bg.sandbox.port=13307 时启用。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class V87FlywayMigrationTest {

    private static final String TABLES = "'studio_ai_action_intent','studio_ai_model_call_ledger',"
            + "'studio_kb_document_revision','studio_kb_vector','studio_kb_outbox','studio_kb_index_job',"
            + "'studio_kb_retrieval','studio_kb_retrieval_item',"
            + "'studio_ai_run','studio_ai_run_step','studio_ai_run_event'";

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
    void freshBaseline87DoesNotReplayHistoryAndHasV87Tables() throws Exception {
        String db = "bg_sandbox_v87_fresh";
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
                assertEquals(1, rows, "当前基线之上不应再执行任何历史迁移");
                assertEquals("3", scalar(c, "SELECT setting_value FROM studio_sys_setting WHERE setting_key='account.cancel.cooling-days'"));
                // V85 两张表 + V86 六张表 + V87 三张表齐全
                assertEquals("2", scalar(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME IN ('studio_ai_action_intent','studio_ai_model_call_ledger')"));
                assertEquals("6", scalar(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME IN ('studio_kb_document_revision','studio_kb_vector','studio_kb_outbox',"
                        + "'studio_kb_index_job','studio_kb_retrieval','studio_kb_retrieval_item')"));
                assertEquals("3", scalar(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME IN ('studio_ai_run','studio_ai_run_step','studio_ai_run_event')"));
                // V87 关键唯一索引
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_run' AND INDEX_NAME='uk_air_uid_idem' AND NON_UNIQUE=0"));
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_run_step' AND INDEX_NAME='uk_airs_run_ord' AND NON_UNIQUE=0"));
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_run_event' AND INDEX_NAME='idx_aire_run'"));
                assertEquals("0", scalar(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_run_event' AND COLUMN_NAME='seq'"), "事件游标已简化为全局自增 id，不应再保留 per-run seq 列");
                // V87 关键列
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_run' AND COLUMN_NAME='idempotency_key'"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_run' AND COLUMN_NAME='schema_version'"));
            }
        } finally {
            dropDb(db);
        }
    }

    @Test
    void v86HistoryUpgradesV87OnceAndStructureMatchesFresh() throws Exception {
        String db = "bg_sandbox_v87_upgrade";
        createDb(db);
        try {
            importResource(db, "db/init/01-schema.sql");
            importResource(db, "db/init/02-seed.sql");
            String expected;
            try (Connection c = conn(db)) {
                expected = structure(c, db);
            }
            // 模拟停在 V86 的存量库：移除 V87 与后续 V88 新表并把 BASELINE 回拨；migrate 依次执行 V87、V88
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS studio_ai_study_plan_item, studio_ai_study_plan, studio_ai_mastery_state, studio_ai_grade_trace, studio_ai_eval_run");
                st.execute("DROP TABLE IF EXISTS studio_ai_run_event, studio_ai_run_step, studio_ai_run");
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
                                st.execute("UPDATE studio_flyway_schema_history SET version='86' WHERE installed_rank=1");
            }
            flyway(db).migrate();
            flyway(db).migrate();
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='87' AND type='SQL' AND success=1"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='88' AND type='SQL' AND success=1"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='89' AND type='SQL' AND success=1"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='90' AND type='SQL' AND success=1"));
                assertEquals(String.valueOf(1 + MigrationBaselineSupport.countAfter("86")), scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history"), "重复 migrate 不得产生重复迁移记录（86基线+87+88+89+90）");
                assertEquals(expected, structure(c, db), "升级后 V87 结构必须与 V87 空库快照逐列逐索引一致");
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
            ResultSet idx = st.executeQuery("SELECT TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX,IFNULL(COLUMN_NAME,'-'),NON_UNIQUE "
                    + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                    + "' AND TABLE_NAME IN (" + TABLES + ") ORDER BY TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX");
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
