-- V64 后台任务中心统一闭环：
-- 1) studio_bg_task_state：任务中心维度的已读/隐藏投影（按 uid + 全局唯一 task_key 存取，不触碰源业务表与外键，
--    尤其避免 studio_tutor_doc.run_id ON DELETE CASCADE 导致删任务记录连带删讲义）。
-- 2) studio_daily_auto_check_job：每日一句后台自动核对任务持久化（替代内存 Map，带真实进度与数据库级每用户唯一 RUNNING 约束）。

CREATE TABLE IF NOT EXISTS `studio_bg_task_state` (
  `uid` VARCHAR(32) NOT NULL COMMENT '任务归属用户 uid',
  `task_key` VARCHAR(64) NOT NULL COMMENT '全局唯一任务键：daily-gen-*/daily-check-*/tutor-run-*/tutor-batch-*',
  `seen` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否已读',
  `hidden` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否从任务中心「最近完成」逻辑隐藏（不删除业务数据）',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`, `task_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='后台任务中心已读与隐藏投影';

CREATE TABLE IF NOT EXISTS `studio_daily_auto_check_job` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `uid` VARCHAR(32) NOT NULL COMMENT '发起与核对归属用户 uid',
  `status` VARCHAR(16) NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING/SUCCESS/FAILED/CANCELLED',
  `total` INT NOT NULL DEFAULT 0,
  `done` INT NOT NULL DEFAULT 0,
  `percent` INT NOT NULL DEFAULT 0,
  `detail` VARCHAR(255) NOT NULL DEFAULT '',
  `error_message` VARCHAR(500) NOT NULL DEFAULT '',
  `running_uid` VARCHAR(32) GENERATED ALWAYS AS (CASE WHEN `status`='RUNNING' THEN `uid` ELSE NULL END) STORED,
  `started_at` DATETIME(3) NULL,
  `finished_at` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_dacj_running_uid` (`running_uid`),
  KEY `idx_dacj_uid_status_id` (`uid`, `status`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='每日一句后台自动核对任务';

-- 存量历史任务迁移：已读状态原样保留（CANCELLED 不回填，已取消记录绝不进入任务中心）
INSERT IGNORE INTO `studio_bg_task_state` (`uid`, `task_key`, `seen`, `hidden`)
SELECT `uid`, CONCAT('daily-gen-', `job_key`), 1, 0 FROM `studio_daily_gen_job` WHERE `status` IN ('SUCCESS','FAILED') AND `seen`=1;

INSERT IGNORE INTO `studio_bg_task_state` (`uid`, `task_key`, `seen`, `hidden`)
SELECT `uid`, CONCAT('daily-gen-', `job_key`), 0, 0 FROM `studio_daily_gen_job` WHERE `status` IN ('SUCCESS','FAILED') AND `seen`=0;

INSERT IGNORE INTO `studio_bg_task_state` (`uid`, `task_key`, `seen`, `hidden`)
SELECT `uid`, CONCAT('tutor-run-', `id`), 1, 0 FROM `studio_tutor_run` WHERE `batch_id` IS NULL AND `state` IN ('SUCCESS','FAILED');

INSERT IGNORE INTO `studio_bg_task_state` (`uid`, `task_key`, `seen`, `hidden`)
SELECT `uid`, CONCAT('tutor-batch-', `id`), 1, 0 FROM `studio_tutor_batch` WHERE `state` IN ('SUCCESS','PARTIAL','FAILED');
