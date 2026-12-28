-- 空间删除保护与个人隐藏偏好（MySQL 8 幂等兼容写法）
SET @sp_col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'studio_subsystem' AND COLUMN_NAME = 'deletable'
);
SET @sp_ddl := IF(@sp_col_exists = 0, 'ALTER TABLE studio_subsystem ADD COLUMN deletable TINYINT(1) NOT NULL DEFAULT 1', 'SELECT 1');
PREPARE sp_stmt FROM @sp_ddl;
EXECUTE sp_stmt;
DEALLOCATE PREPARE sp_stmt;

-- 将系统预置空间标记为受保护（代码只读 deletable 标记，不按空间编码硬编码业务逻辑）
UPDATE studio_subsystem SET deletable = 0 WHERE code IN ('408', 'math', 'eng', 'kb', 'global');

CREATE TABLE IF NOT EXISTS studio_user_space_pref (
    uid VARCHAR(32) NOT NULL,
    subsystem_id BIGINT NOT NULL,
    hidden TINYINT(1) NOT NULL DEFAULT 1,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (uid, subsystem_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
