-- 每日一句 AI 候选生成任务持久化与可恢复历史（V62）：
-- 任务状态、参考台词来源、分类自动对齐说明、结果快照、错误原因与已读标记全部落库；
-- 不再依赖 JVM 内存 Map（重启即丢）或「失败后立即删除任务」（回到生成页空白）。

CREATE TABLE `studio_daily_gen_job` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `job_key` VARCHAR(32) NOT NULL COMMENT '对外任务ID（UUID 去连字符）',
  `uid` VARCHAR(40) NOT NULL COMMENT '发起人生成任务的用户 uid',
  `owner_uid` VARCHAR(40) NOT NULL DEFAULT '' COMMENT '目标句库归属 uid（空串表示全站公共句库）',
  `target_scope` VARCHAR(16) NOT NULL DEFAULT 'mine' COMMENT 'mine / public',
  `category_code` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '用户最初选择的目标分类 code',
  `category_label` VARCHAR(80) NOT NULL DEFAULT '' COMMENT '用户最初选择的目标分类名称',
  `effective_category_code` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '实际生效分类 code（按角色所属作品自动对齐后）',
  `effective_category_label` VARCHAR(80) NOT NULL DEFAULT '',
  `want_count` INT NOT NULL DEFAULT 1 COMMENT '期望生成条数（1-3）',
  `theme_input` VARCHAR(255) NOT NULL DEFAULT '' COMMENT '用户原始输入主题',
  `theme_clean` VARCHAR(120) NOT NULL DEFAULT '' COMMENT '去掉 Markdown 符号/外层引号后的纯净主题',
  `status` VARCHAR(16) NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING / SUCCESS / FAILED',
  `percent` INT NOT NULL DEFAULT 0,
  `detail` VARCHAR(255) NOT NULL DEFAULT '',
  `reference_source` VARCHAR(255) NOT NULL DEFAULT '' COMMENT '联网参考台词来源说明',
  `notice` VARCHAR(500) NOT NULL DEFAULT '' COMMENT '分类自动对齐、别名纠错、补足候选等提示',
  `result_json` MEDIUMTEXT COMMENT '生成结果 JSON（含 items 与元信息）',
  `error_message` VARCHAR(500) NOT NULL DEFAULT '',
  `seen` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '结果是否已被用户查看（驱动完成通知与未读角标）',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `started_at` DATETIME(3) NULL,
  `finished_at` DATETIME(3) NULL,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_daily_gen_job_key` (`job_key`),
  KEY `idx_daily_gen_job_uid_status` (`uid`, `status`, `id`),
  KEY `idx_daily_gen_job_uid_seen` (`uid`, `seen`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
