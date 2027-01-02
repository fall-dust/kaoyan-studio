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
 * V91（切片 15）双路径实测：空库基线已含 trace 补全列；V90 存量库只执行一次 V91，
 * 模型调用台账的 token / 成本 / 重试 / 检索与引用字段结构与空库快照逐列逐索引一致。
 * 仅允许 13307 沙箱实例。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class V91FlywayMigrationTest {

    private static final String LEDGER = "'studio_ai_model_call_ledger'";
    private static final String NEW_COLUMNS = "('prompt_tokens','completion_tokens','total_tokens','cost_micros','cost_status',"
            + "'retry_count','retrieval_id','retrieval_degraded','retrieval_reason','citation_count','citation_refs','active_revision')";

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
    void freshBaselineCarriesTraceUsageColumnsAndDoesNotReplayHistory() throws Exception {
        String db = "bg_sandbox_v91_fresh";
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

                assertEquals("12", scalar(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_model_call_ledger' AND COLUMN_NAME IN " + NEW_COLUMNS));
                assertEquals("NO_USAGE", scalar(c, "SELECT COLUMN_DEFAULT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_model_call_ledger' AND COLUMN_NAME='cost_status'"));
                assertEquals("1", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_model_call_ledger' AND INDEX_NAME='idx_aimcl_run'"));
            }
        } finally {
            dropDb(db);
        }
    }

    @Test
    void v90HistoryUpgradesV91OnceAndKeepsExistingLedgerRows() throws Exception {
        String db = "bg_sandbox_v91_upgrade";
        createDb(db);
        try {
            importResource(db, "db/init/01-schema.sql");
            importResource(db, "db/init/02-seed.sql");
            String expected;
            try (Connection c = conn(db)) {
                expected = structure(c, db);
            }
            // 造一条 V90 形态的历史台账行，确认升级不丢历史、成本状态按默认值落地
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute("INSERT INTO studio_ai_model_call_ledger(trace_id, uid, purpose, model, outcome, latency_ms) "
                        + "VALUES('legacy-trace','u1','CHAT','legacy-model','OK',120)");
            }
            // 模拟停在 V90 的存量库：移除 V91 新增列与索引并把基线回拨到 90
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute("ALTER TABLE studio_ai_model_call_ledger DROP INDEX idx_aimcl_run, "
                        + "DROP COLUMN prompt_tokens, DROP COLUMN completion_tokens, DROP COLUMN total_tokens, "
                        + "DROP COLUMN cost_micros, DROP COLUMN cost_status, DROP COLUMN retry_count, "
                        + "DROP COLUMN retrieval_id, DROP COLUMN retrieval_degraded, DROP COLUMN retrieval_reason, "
                        + "DROP COLUMN citation_count, DROP COLUMN citation_refs, DROP COLUMN active_revision");
                MigrationBaselineSupport.stripV92(st);
                MigrationBaselineSupport.stripV93(st);
                st.execute("UPDATE studio_flyway_schema_history SET version='90' WHERE installed_rank=1");
            }
            flyway(db).migrate();
            flyway(db).migrate();
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='91' AND type='SQL' AND success=1"));
                assertEquals(String.valueOf(1 + MigrationBaselineSupport.countAfter("90")),
                        scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history"),
                        "重复 migrate 不得产生第二条 V91 记录；实际历史：" + history(c));
                assertEquals(expected, structure(c, db), "V90→V91 升级后结构必须与空库快照逐列逐索引一致");

                // 历史行保留，新列按默认值落地（成本状态 NO_USAGE，用量与检索字段为空，不伪造）
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_ai_model_call_ledger WHERE trace_id='legacy-trace'"));
                assertEquals("NO_USAGE", scalar(c, "SELECT cost_status FROM studio_ai_model_call_ledger WHERE trace_id='legacy-trace'"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_ai_model_call_ledger WHERE trace_id='legacy-trace' "
                        + "AND prompt_tokens IS NULL AND cost_micros IS NULL AND retrieval_id IS NULL AND retry_count=0"));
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
                    + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME IN (" + LEDGER + ") "
                    + "ORDER BY TABLE_NAME,ORDINAL_POSITION");
            while (cols.next()) {
                for (int i = 1; i <= 8; i++) sb.append(cols.getString(i)).append('|');
                sb.append('\n');
            }
            ResultSet idx = st.executeQuery("SELECT TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX,IFNULL(COLUMN_NAME,'-'),NON_UNIQUE "
                    + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                    + "' AND TABLE_NAME IN (" + LEDGER + ") ORDER BY TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX");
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
