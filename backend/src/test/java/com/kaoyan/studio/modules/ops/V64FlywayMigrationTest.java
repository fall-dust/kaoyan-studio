package com.kaoyan.studio.modules.ops;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V64 迁移在真实 MySQL 独立沙箱实例上的实测（严禁指向生产 3306 / kaoyan 库）：
 * 默认不启用，仅在显式传入 -Dkaoyan.bg.sandbox.port=13307 且 URL 为 jdbc:mysql://127.0.0.1:13307/... 时运行。
 */
@EnabledIfSystemProperty(named = "kaoyan.bg.sandbox.port", matches = "13307")
class V64FlywayMigrationTest {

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
        return Flyway.configure()
                .dataSource(baseUrl(db), "root", "")
                .table("studio_flyway_schema_history")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .locations("classpath:db/migration")
                .load();
    }

    private void importBaseline(String db) throws Exception {
        String sql;
        try (var in = new ClassPathResource("db/init/01-schema.sql").getInputStream()) {
            sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
        }
        try (Connection c = conn(db); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private void createDb(String db) throws Exception {
        assertTrue(db.startsWith("bg_sandbox_"));
        try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", "");
             Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + db + "`");
            st.execute("CREATE DATABASE `" + db + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
    }

    @Test
    void freshInitBaseline61PlusFlywayAndBackfillIdempotent() throws Exception {
        String db = "bg_sandbox_v64";
        createDb(db);
        try {
            // 路径 1：全新空库导入 V61 基线 01-schema.sql，随后由 Flyway 执行 V62/V63/V64
            importBaseline(db);
            flyway(db).migrate();

            try (Connection c = conn(db); Statement st = c.createStatement()) {
                ResultSet rs = st.executeQuery("SELECT version, success FROM studio_flyway_schema_history WHERE version IN ('62','63','64')");
                int found = 0;
                while (rs.next()) { assertEquals(1, rs.getInt("success")); found++; }
                assertEquals(3, found, "V62/V63/V64 必须在基线 61 上按序成功迁移");

                // 空表迁移后结构存在且外键规则未变
                ResultSet fk = st.executeQuery("SELECT DELETE_RULE FROM information_schema.REFERENTIAL_CONSTRAINTS "
                        + "WHERE CONSTRAINT_SCHEMA='bg_sandbox_v64' AND CONSTRAINT_NAME='fk_tdoc_run'");
                assertTrue(fk.next() && "CASCADE".equals(fk.getString(1)), "studio_tutor_doc.run_id 外键保持原样（因此任务中心绝不物理删 run）");
            }

            // 路径 2：在已升级库中构造存量终态/CANCELLED 数据，重复执行 V64 验证幂等与回填过滤规则
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute("SET FOREIGN_KEY_CHECKS=0");
                st.execute("INSERT INTO studio_daily_gen_job(job_key, uid, category_code, status, seen, percent, started_at, finished_at) VALUES "
                        + "('jk_seen0', 'u1', 'genshin', 'SUCCESS', 0, 100, NOW(3), NOW(3)),"
                        + "('jk_seen1', 'u1', 'genshin', 'FAILED', 1, 0, NOW(3), NOW(3)),"
                        + "('jk_cancelled', 'u1', 'genshin', 'CANCELLED', 0, 0, NOW(3), NOW(3))");
                st.execute("INSERT INTO studio_tutor_run(id, uid, question_id, state, batch_id, started_at, finished_at) VALUES "
                        + "(9001, 'u1', 101, 'SUCCESS', NULL, NOW(3), NOW(3)),"
                        + "(9002, 'u1', 102, 'CANCELLED', NULL, NOW(3), NOW(3))");
                st.execute("SET FOREIGN_KEY_CHECKS=1");
            }
            String v64Sql;
            try (var in = new ClassPathResource("db/migration/V64__background_task_center.sql").getInputStream()) {
                v64Sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
            }
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute(v64Sql); // 重复执行验证幂等
                st.execute(v64Sql);

                assertEquals("0", queryScalar(c, "SELECT seen FROM studio_bg_task_state WHERE task_key='daily-gen-jk_seen0'"));
                assertEquals("1", queryScalar(c, "SELECT seen FROM studio_bg_task_state WHERE task_key='daily-gen-jk_seen1'"));
                assertNull(queryScalar(c, "SELECT seen FROM studio_bg_task_state WHERE task_key='daily-gen-jk_cancelled'"));
                assertEquals("1", queryScalar(c, "SELECT seen FROM studio_bg_task_state WHERE task_key='tutor-run-9001'"));
                assertNull(queryScalar(c, "SELECT seen FROM studio_bg_task_state WHERE task_key='tutor-run-9002'"));

                // running_uid 生成列 + 唯一索引：同一用户最多一条 RUNNING；取消后可再建 RUNNING
                st.execute("INSERT INTO studio_daily_auto_check_job(uid, status, total) VALUES ('u_auto', 'RUNNING', 3)");
                boolean dupBlocked = false;
                try {
                    st.execute("INSERT INTO studio_daily_auto_check_job(uid, status, total) VALUES ('u_auto', 'RUNNING', 2)");
                } catch (java.sql.SQLIntegrityConstraintViolationException expected) {
                    dupBlocked = true;
                }
                assertTrue(dupBlocked, "数据库层必须拦截同用户第二条 RUNNING 自动核对任务");
                st.execute("UPDATE studio_daily_auto_check_job SET status='CANCELLED' WHERE uid='u_auto'");
                st.execute("INSERT INTO studio_daily_auto_check_job(uid, status, total) VALUES ('u_auto', 'RUNNING', 2)");
            }
        } finally {
            try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", "");
                 Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS `" + db + "`");
            }
        }
    }

    private static String queryScalar(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}
