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
 * V90（切片 13）双路径实测：空库 BASELINE 90 不重跑历史迁移；V89 存量库只执行一次 V90，
 * 记忆合同 14 列 + 3 索引结构与空库快照逐列逐索引一致，且历史行回填映射、同内容收敛正确。
 * 仅允许 13307 沙箱实例。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class V90FlywayMigrationTest {

    private static final String MEMORY_TABLE = "'studio_ai_memory'";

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
    void freshBaseline90DoesNotReplayHistoryAndHasMemoryContractColumns() throws Exception {
        String db = "bg_sandbox_v90_fresh";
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

                assertEquals("14", scalar(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_memory' AND COLUMN_NAME IN "
                        + "('memory_type','source_type','source_id','source_revision','confidence','status','superseded_by',"
                        + "'purpose_mask','sensitivity','expires_at','content_hash','created_by','invalidated_at','invalid_reason')"));
                assertEquals("3", scalar(c, "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_memory' AND INDEX_NAME IN ('idx_aim_uid_status','idx_aim_uid_hash','idx_aim_source')"));
                assertEquals("CONFIRMED", scalar(c, "SELECT COLUMN_DEFAULT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_memory' AND COLUMN_NAME='status'"));
                assertEquals("USER", scalar(c, "SELECT COLUMN_DEFAULT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db
                        + "' AND TABLE_NAME='studio_ai_memory' AND COLUMN_NAME='created_by'"));
            }
        } finally {
            dropDb(db);
        }
    }

    @Test
    void v89HistoryUpgradesV90OnceAndBackfillsLegacyRows() throws Exception {
        String db = "bg_sandbox_v90_upgrade";
        createDb(db);
        try {
            importResource(db, "db/init/01-schema.sql");
            importResource(db, "db/init/02-seed.sql");
            String expected;
            try (Connection c = conn(db)) {
                expected = structure(c, db);
            }
            // 造 V89 形态的历史记忆行：四类 kind + 同 uid 同内容重复 + 跨 uid 同内容
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute("INSERT INTO studio_ai_memory(uid, kind, content, weight) VALUES "
                        + "('u1','PREF','喜欢先看例题再看讲解',60),"
                        + "('u1','FACT','目标院校是济宁学院',50),"
                        + "('u1','MISTAKE','二叉树的递归边界容易写错',70),"
                        + "('u1','SUMMARY','上一轮复习完成树的遍历',40),"
                        + "('u1','PREF','喜欢先看例题再看讲解',30),"
                        + "('u2','PREF','喜欢先看例题再看讲解',30)");
            }
            // 模拟停在 V89 的存量库：移除 V90 新增列与索引并把 BASELINE 回拨到 89
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute("ALTER TABLE studio_ai_memory DROP INDEX idx_aim_uid_status, DROP INDEX idx_aim_uid_hash, DROP INDEX idx_aim_source, "
                        + "DROP COLUMN memory_type, DROP COLUMN source_type, DROP COLUMN source_id, DROP COLUMN source_revision, "
                        + "DROP COLUMN confidence, DROP COLUMN status, DROP COLUMN superseded_by, DROP COLUMN purpose_mask, "
                        + "DROP COLUMN sensitivity, DROP COLUMN expires_at, DROP COLUMN content_hash, DROP COLUMN created_by, "
                        + "DROP COLUMN invalidated_at, DROP COLUMN invalid_reason");
                MigrationBaselineSupport.stripV91(st);
        MigrationBaselineSupport.stripV92(st);
                MigrationBaselineSupport.stripV93(st);
                st.execute("UPDATE studio_flyway_schema_history SET version='89' WHERE installed_rank=1");
            }
            flyway(db).migrate();
            flyway(db).migrate();
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='90' AND type='SQL' AND success=1"));
                assertEquals(String.valueOf(1 + MigrationBaselineSupport.countAfter("89")), scalar(c, "SELECT COUNT(*) FROM studio_flyway_schema_history"), "重复 migrate 不得产生第二条 V90 记录");
                assertEquals(expected, structure(c, db), "V89→V90 升级后结构必须与 V90 空库快照逐列逐索引一致");

                // 回填：kind → memory_type 映射、基线状态、来源方、内容哈希覆盖率与用途白名单
                assertEquals("PREF", scalar(c, "SELECT memory_type FROM studio_ai_memory WHERE uid='u1' AND kind='PREF' LIMIT 1"));
                assertEquals("PROFILE", scalar(c, "SELECT memory_type FROM studio_ai_memory WHERE content='目标院校是济宁学院'"));
                assertEquals("LEARNING_STATE", scalar(c, "SELECT memory_type FROM studio_ai_memory WHERE content='二叉树的递归边界容易写错'"));
                assertEquals("EPISODE_SUMMARY", scalar(c, "SELECT memory_type FROM studio_ai_memory WHERE content='上一轮复习完成树的遍历'"));
                assertEquals("0", scalar(c, "SELECT COUNT(*) FROM studio_ai_memory WHERE memory_type IS NULL OR memory_type=''"));
                assertEquals("0", scalar(c, "SELECT COUNT(*) FROM studio_ai_memory WHERE content_hash IS NULL OR CHAR_LENGTH(content_hash)<>64"));
                assertEquals("0", scalar(c, "SELECT COUNT(*) FROM studio_ai_memory WHERE created_by<>'IMPORTED'"));
                assertEquals("0", scalar(c, "SELECT COUNT(*) FROM studio_ai_memory WHERE purpose_mask<>'CHAT,TUTOR,GRADE,DAILY,PLAN'"));

                // 同 uid 同内容收敛：保留最小 id 生效，重复行失效并指向保留行
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_ai_memory WHERE uid='u1' "
                        + "AND content='喜欢先看例题再看讲解' AND status='CONFIRMED' AND superseded_by IS NULL"));
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_ai_memory WHERE uid='u1' "
                        + "AND content='喜欢先看例题再看讲解' AND status='INVALID' AND invalid_reason='SUPERSEDED' "
                        + "AND superseded_by=(SELECT keep_id FROM (SELECT MIN(id) AS keep_id FROM studio_ai_memory "
                        + "WHERE uid='u1' AND content='喜欢先看例题再看讲解') k) AND invalidated_at IS NOT NULL"));
                // 跨 uid 相同内容不属于重复，必须各自保留为生效行
                assertEquals("1", scalar(c, "SELECT COUNT(*) FROM studio_ai_memory WHERE uid='u2' "
                        + "AND content='喜欢先看例题再看讲解' AND status='CONFIRMED'"));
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
                    + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME IN (" + MEMORY_TABLE + ") "
                    + "ORDER BY TABLE_NAME,ORDINAL_POSITION");
            while (cols.next()) {
                for (int i = 1; i <= 8; i++) sb.append(cols.getString(i)).append('|');
                sb.append('\n');
            }
            ResultSet idx = st.executeQuery("SELECT TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX,IFNULL(COLUMN_NAME,'-'),NON_UNIQUE "
                    + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + db
                    + "' AND TABLE_NAME IN (" + MEMORY_TABLE + ") ORDER BY TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX");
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
