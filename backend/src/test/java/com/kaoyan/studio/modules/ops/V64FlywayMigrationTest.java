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
        importResource(db, "db/init/01-schema.sql");
    }

    private void importSeed(String db) throws Exception {
        importResource(db, "db/init/02-seed.sql");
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
        try (Connection c = DriverManager.getConnection(baseUrl("mysql"), "root", "");
             Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + db + "`");
            st.execute("CREATE DATABASE `" + db + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
    }

    @Test
    void freshInitBaseline86PlusFlywayAndV64BackfillIdempotent() throws Exception {
        String db = "bg_sandbox_v64";
        createDb(db);
        try {
            // 路径 1：全新空库导入 V86 基线 01-schema.sql（已含 V62/V63/V64 至 V86 的终态结构），
            // Flyway 必须只认这条 BASELINE 记录、不再重跑任何历史迁移
            importBaseline(db);
            importSeed(db);
            flyway(db).migrate();

            try (Connection c = conn(db); Statement st = c.createStatement()) {
                ResultSet rs = st.executeQuery(
                        "SELECT version, type, success FROM studio_flyway_schema_history ORDER BY installed_rank");
                int rows = 0;
                String baselineVersion = null;
                while (rs.next()) {
                    rows++;
                    assertEquals(1, rs.getInt("success"), "基线记录必须 success=1");
                    if ("BASELINE".equals(rs.getString("type"))) {
                        baselineVersion = rs.getString("version");
                    }
                }
                assertEquals(1, rows, "终态基线之上不应再追加任何迁移记录（否则说明基线版本号与最新迁移不一致）");
                assertEquals(MigrationBaselineSupport.baselineVersion(), baselineVersion, "基线记录版本必须等于最新迁移版本");
                assertEquals("3", queryScalar(c, "SELECT setting_value FROM studio_sys_setting "
                                + "WHERE setting_key='account.cancel.cooling-days'"),
                        "空库种子必须与 V76 历史升级库一样写入注销冷静期默认值");

                ResultSet ukBi = st.executeQuery("SELECT COUNT(*) FROM information_schema.STATISTICS "
                        + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME='studio_bank_item' "
                        + "AND INDEX_NAME='uk_bank_item_question' AND NON_UNIQUE=0");
                assertTrue(ukBi.next() && ukBi.getInt(1) == 1,
                        "基线内必须已有 uk_bank_item_question 唯一索引（一题一库数据库兜底）");
                ResultSet qScopeDefault = st.executeQuery("SELECT COLUMN_DEFAULT FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME='studio_question' AND COLUMN_NAME='scope_type'");
                assertTrue(qScopeDefault.next() && "USER".equals(qScopeDefault.getString(1)),
                        "基线内题目 scope_type 默认值应为 USER（题目彻底私有化）");

                // V64 的结构已随基线落库：后台任务状态表、生成列唯一索引、精讲 run 外键规则
                ResultSet gen = st.executeQuery("SELECT EXTRA FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME='studio_daily_auto_check_job' "
                        + "AND COLUMN_NAME='running_uid'");
                assertTrue(gen.next() && gen.getString(1).contains("GENERATED"),
                        "基线内必须已有 running_uid 生成列（同用户最多一条 RUNNING 的数据库层保障）");

                ResultSet uk = st.executeQuery("SELECT COUNT(*) FROM information_schema.STATISTICS "
                        + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME='studio_daily_auto_check_job' "
                        + "AND INDEX_NAME='uk_dacj_running_uid' AND NON_UNIQUE=0");
                assertTrue(uk.next() && uk.getInt(1) > 0, "基线内必须已有 uk_dacj_running_uid 唯一索引");

                ResultSet bg = st.executeQuery("SELECT COUNT(*) FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME='studio_bg_task_state'");
                assertTrue(bg.next() && bg.getInt(1) == 1, "基线内必须已有 studio_bg_task_state");

                ResultSet fk = st.executeQuery("SELECT DELETE_RULE FROM information_schema.REFERENTIAL_CONSTRAINTS "
                        + "WHERE CONSTRAINT_SCHEMA='" + db + "' AND CONSTRAINT_NAME='fk_tdoc_run'");
                assertTrue(fk.next() && "CASCADE".equals(fk.getString(1)),
                        "studio_tutor_doc.run_id 外键保持原样（因此任务中心绝不物理删 run）");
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

    @Test
    void v73RetiresWrongBankShellWithoutTouchingPoolOrQuestions() throws Exception {
        String db = "bg_sandbox_v73";
        createDb(db);
        try {
            importBaseline(db);
            flyway(db).migrate();
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute("SET FOREIGN_KEY_CHECKS=0");
                st.execute("INSERT INTO studio_question(id, qid, q_type, stem_md, answer_md, subject_code, max_score, scope_type, uid, created_by) VALUES "
                        + "(91001, 'V73Q1', 'choice', '题干', 'A', '408', 2, 'USER', 'u_v73', 'u_v73'),"
                        + "(91002, 'V73Q2', 'choice', '题干2', 'A', '408', 2, 'USER', 'u_v73', 'u_v73')");
                st.execute("INSERT INTO studio_bank(id, code, name, kind, scope_type, uid) VALUES "
                        + "(92001, 'w1', '错题库', 'WRONG', 'USER', 'u_v73'),"
                        + "(92002, 'n1', '普通库', 'CUSTOM', 'USER', 'u_v73')");
                // V74 起一题一库：同一道题不能同时挂在两个题库（数据库唯一索引兜底）
                st.execute("INSERT INTO studio_bank_item(bank_id, question_id) VALUES (92001,91001),(92002,91002)");
                st.execute("INSERT INTO studio_wrong_pool_item(uid, question_id, status, source) VALUES ('u_v73',91001,'IN','DRILL')");
                st.execute("INSERT INTO studio_view_source(view_id, bank_id) VALUES (93001, 92001)");
                st.execute("INSERT INTO studio_menu_node(subsystem_id, scope_type, title, short_label, view_key, node_type, sort_order) VALUES "
                        + "(1,'SYSTEM','复现','复现','drill','VIEW',30),(4,'SYSTEM','错题复现','错题复现','drill','VIEW',30)");
                st.execute("SET FOREIGN_KEY_CHECKS=1");
            }

            String sql;
            try (var in = new ClassPathResource("db/migration/V73__retire_wrong_bank_kind_and_unify_wrong_center.sql").getInputStream()) {
                sql = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
            }
            try (Connection c = conn(db); Statement st = c.createStatement()) {
                st.execute(sql);

                assertEquals("0", queryScalar(c, "SELECT COUNT(*) FROM studio_bank WHERE kind='WRONG'"));
                assertEquals("0", queryScalar(c, "SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=92001"));
                assertEquals("0", queryScalar(c, "SELECT COUNT(*) FROM studio_view_source WHERE bank_id=92001"));
                assertEquals("1", queryScalar(c, "SELECT COUNT(*) FROM studio_bank WHERE id=92002 AND kind='CUSTOM'"));
                assertEquals("1", queryScalar(c, "SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=92002 AND question_id=91002"));
                assertEquals("2", queryScalar(c, "SELECT COUNT(*) FROM studio_question WHERE id IN (91001,91002)"), "V73 绝不删题目本体");
                assertEquals("1", queryScalar(c, "SELECT COUNT(*) FROM studio_wrong_pool_item WHERE uid='u_v73' AND question_id=91001 AND status='IN'"),
                        "V73 绝不碰错题池状态");
                assertEquals("错题", queryScalar(c, "SELECT title FROM studio_menu_node WHERE subsystem_id=1 AND view_key='drill'"));
                assertEquals("错题", queryScalar(c, "SELECT short_label FROM studio_menu_node WHERE subsystem_id=4 AND view_key='drill'"));
                assertEquals("CUSTOM普通题库（容器，一题可挂多库） / PAPER试卷同名库（历史值，同普通容器）",
                        queryScalar(c, "SELECT COLUMN_COMMENT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + db + "' AND TABLE_NAME='studio_bank' AND COLUMN_NAME='kind'"));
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
