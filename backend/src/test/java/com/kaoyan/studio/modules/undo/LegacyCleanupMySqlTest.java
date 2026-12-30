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
 * 遗留表清理验证（V59 / V61 / V69，KAOYAN_RUN_DB_TESTS=true 时运行）。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class LegacyCleanupMySqlTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SnapshotStore snapshots;

    @Test
    void verifiedLegacyBackupsAndRoundAttemptColumnAreRemoved() {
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

        // V69 后五张无消费者的僵尸表全部删净，非 studio_ 前缀表应清空
        for (String dead : List.of("studio_drill_round", "studio_drill_round_item", "studio_drill_progress",
                "z_archive_studio_view_bank", "z_archive_studio_view_question")) {
            Integer still = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?",
                    Integer.class, dead);
            assertEquals(0, still, "V69 应已删除僵尸表：" + dead);
        }
        List<String> nonStudio = jdbc.queryForList(
                "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() "
                        + "AND TABLE_NAME NOT LIKE 'studio\\_%' ORDER BY TABLE_NAME", String.class);
        assertTrue(nonStudio.isEmpty(), "V69 后库内不应再有任何非 studio_ 前缀表：" + nonStudio);

        Integer v61 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='61' AND success=1", Integer.class);
        assertEquals(1, v61);

        Integer v59 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='59' AND success=1", Integer.class);
        assertEquals(1, v59);

        Integer v69 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='69' AND success=1", Integer.class);
        assertEquals(1, v69);

        // 历史撤回快照里仍留着已删表的 key：恢复时必须安全跳过而不是整批失败
        assertDoesNotThrow(() -> snapshots.restore("{\"deleted\":{\"z_archive_studio_view_bank\":[{\"view_id\":1,\"bank_id\":2}],"
                        + "\"studio_drill_round_item\":[{\"id\":1}]},\"updatedBefore\":{},\"inserted\":{}}"),
                "引用已删表的历史撤回快照不应阻断恢复");

        for (String live : List.of("studio_question", "studio_answer_record", "studio_practice_attempt", "studio_study_time_log", "studio_drill_state")) {
            Integer exists = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?", Integer.class, live);
            assertEquals(1, exists, "现行表不得误删：" + live);
        }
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