package com.kaoyan.studio.modules.undo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V59 废弃结构与陈旧指针清理验证（KAOYAN_RUN_DB_TESTS=true 时运行）。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class LegacyCleanupMySqlTest {
    @Autowired private JdbcTemplate jdbc;

    @Test
    void verifiedLegacyBackupsAndRoundAttemptColumnAreRemovedWithoutTouchingSharedLegacy() {
        Integer bakCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() "
                        + "AND TABLE_NAME IN ('studio_question_user_meta_bak_20261225_fix','studio_question_user_meta_bak_20261225_md')",
                Integer.class);
        assertEquals(0, bakCount, "两张私有手工备份表应已删除");

        Integer legacyCol = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() "
                        + "AND TABLE_NAME='studio_drill_round_item' AND COLUMN_NAME='attempt_id'",
                Integer.class);
        assertEquals(0, legacyCol, "无人读取的 drill_round_item.attempt_id 废弃列应已删除");

        // 旧后端共享的默认迁移历史表与当前撤回快照引用的 z_archive 表必须保留
        Integer keptCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() "
                        + "AND TABLE_NAME IN ('flyway_schema_history','z_archive_studio_view_bank','z_archive_studio_view_question')",
                Integer.class);
        assertEquals(3, keptCount, "共享迁移历史与撤回归档表不得被误删");

        // SELECT * 快照兼容：现有列可直接读取且返回行不含已删除列
        List<Map<String, Object>> sample = jdbc.queryForList("SELECT * FROM studio_drill_round_item LIMIT 3");
        assertFalse(sample.isEmpty(), "旧轮次明细快照数据仍保留");
        assertTrue(sample.get(0).containsKey("question_id") && sample.get(0).containsKey("state"));
        assertFalse(sample.get(0).containsKey("attempt_id"));

        Integer v59 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='59' AND success=1", Integer.class);
        assertEquals(1, v59);
    }

    @Test
    void staleWrongPoolAttemptPointersAreClearedWhileActiveDrillStateIsPreserved() {
        Integer orphanPool = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_wrong_pool_item p "
                        + "LEFT JOIN studio_practice_attempt a ON a.id=p.last_attempt_id AND a.uid=p.uid "
                        + "WHERE p.last_attempt_id IS NOT NULL AND a.id IS NULL", Integer.class);
        assertEquals(0, orphanPool, "错题池 last_attempt_id 不得指向同用户不存在的作答档案");

        Integer dsNonNull = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_drill_state WHERE last_attempt_id IS NOT NULL", Integer.class);
        assertTrue(dsNonNull > 0, "现行复现字段 studio_drill_state.last_attempt_id 必须保留且继续有值");

        Integer orphanDs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_drill_state ds "
                        + "LEFT JOIN studio_practice_attempt a ON a.id=ds.last_attempt_id "
                        + "WHERE ds.last_attempt_id IS NOT NULL AND a.id IS NULL", Integer.class);
        assertEquals(0, orphanDs);
    }
}
