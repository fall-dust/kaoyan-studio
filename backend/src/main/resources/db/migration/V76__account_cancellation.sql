-- 账号注销（自助申请 + 冷静期 / 管理员立即注销）
-- 1) studio_sys_setting：系统级可配置参数（键值 + 最后修改人），首个参数是注销冷静期天数
-- 2) studio_sys_user 新增两列：申请注销时间、注销生效时间（到点后由后台清理任务彻底清除数据）

CREATE TABLE IF NOT EXISTS `studio_sys_setting` (
  `setting_key`   varchar(64)  NOT NULL COMMENT '参数键，如 account.cancel.cooling-days',
  `setting_value` varchar(500) NOT NULL COMMENT '参数值（统一按字符串存储，读取方自行解析）',
  `updated_by`    varchar(32)  DEFAULT NULL COMMENT '最后一次修改人 uid',
  `updated_at`    datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`setting_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='系统级可配置参数（管理员在系统治理中维护）';

INSERT IGNORE INTO `studio_sys_setting` (`setting_key`, `setting_value`) VALUES ('account.cancel.cooling-days', '3');

SET @add_req := (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE studio_sys_user ADD COLUMN cancel_requested_at datetime(3) DEFAULT NULL COMMENT ''自助申请注销的时间''',
    'DO 0')
  FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'studio_sys_user' AND column_name = 'cancel_requested_at'
);
PREPARE stmt_req FROM @add_req;
EXECUTE stmt_req;
DEALLOCATE PREPARE stmt_req;

SET @add_eff := (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE studio_sys_user ADD COLUMN cancel_effective_at datetime(3) DEFAULT NULL COMMENT ''注销生效时间，到期后被彻底清理''',
    'DO 0')
  FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'studio_sys_user' AND column_name = 'cancel_effective_at'
);
PREPARE stmt_eff FROM @add_eff;
EXECUTE stmt_eff;
DEALLOCATE PREPARE stmt_eff;

SET @add_idx := (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE studio_sys_user ADD KEY idx_user_cancel_effective (cancel_effective_at)',
    'DO 0')
  FROM information_schema.statistics
  WHERE table_schema = DATABASE() AND table_name = 'studio_sys_user' AND index_name = 'idx_user_cancel_effective'
);
PREPARE stmt_idx FROM @add_idx;
EXECUTE stmt_idx;
DEALLOCATE PREPARE stmt_idx;
