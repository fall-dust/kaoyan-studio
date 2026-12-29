-- V59: 清理确认无消费者的废弃结构、手工备份表与失效作答指针
-- 安全边界：保留旧“考研真题系统”共享的默认 flyway_schema_history / paper / question / pool_* 等结构，
-- 保留仍被当前删除快照引用的 z_archive_studio_view_*，不触碰现行复现使用的 studio_drill_state.last_attempt_id。

-- 1) 两张手工迁移备份表：源码零引用，且已另有完整 SQL 备份副本
DROP TABLE IF EXISTS studio_question_user_meta_bak_20261225_fix;
DROP TABLE IF EXISTS studio_question_user_meta_bak_20261225_md;

-- 2) 旧轮次明细 attempt_id：当前代码仅读取 question_id（SELECT * 快照不依赖该列），无索引无外键
SET @v59_drop_round_attempt_sql = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'studio_drill_round_item'
              AND COLUMN_NAME = 'attempt_id'
        ),
        'ALTER TABLE studio_drill_round_item DROP COLUMN attempt_id',
        'SELECT 1'
    )
);
PREPARE v59_stmt FROM @v59_drop_round_attempt_sql;
EXECUTE v59_stmt;
DEALLOCATE PREPARE v59_stmt;

-- 3) 错题池 last_attempt_id 为写入记录字段（仍保留列），仅清空指向同用户不存在作答档案的陈旧值
UPDATE studio_wrong_pool_item p
LEFT JOIN studio_practice_attempt a
  ON a.id = p.last_attempt_id AND a.uid = p.uid
SET p.last_attempt_id = NULL
WHERE p.last_attempt_id IS NOT NULL AND a.id IS NULL;
