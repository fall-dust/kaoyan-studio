-- V85（切片 1）：冻结意图 + 模型调用台账。
-- 1) studio_ai_action_intent：ActionIntent 的持久化事实源，承载 uid / 能力版本 / argsHash /
--    权限快照 / 预览 / 过期 / 确认令牌哈希 / idempotencyKey / 执行结果。
--    统一结果枚举由 exec_status 记录：EXECUTED / ALREADY_EXECUTED / NEED_CONFIRM /
--    STALE / REJECTED / FAILED / PARTIAL。
--    uk_aiai_uid_idem 是「重复执行只写一次」的数据库兜底；确认令牌只存哈希，不存明文。
-- 2) studio_ai_model_call_ledger：AiModelGateway 的调用台账（trace/用途/隐私级别/结果类别），
--    不含 prompt 正文、API Key、异常正文等 SECRET 内容。
-- 两张表都按 uid 隔离，纳入账号注销清理合同。

CREATE TABLE IF NOT EXISTS `studio_ai_action_intent` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `session_id` bigint DEFAULT NULL,
  `capability_key` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `capability_version` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '1',
  `args_hash` char(64) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '规范化参数 JSON 的 SHA-256',
  `args_json` json DEFAULT NULL COMMENT '经允许清单与脱敏后的参数快照',
  `perms_snapshot_json` json DEFAULT NULL,
  `resource_version` varchar(128) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `risk` tinyint NOT NULL DEFAULT '0',
  `preview_json` json DEFAULT NULL,
  `confirmation_token_hash` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `expires_at` datetime(3) NOT NULL,
  `status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/CONFIRMED/EXECUTED/EXPIRED/STALE/REJECTED',
  `idempotency_key` varchar(128) COLLATE utf8mb4_unicode_ci NOT NULL,
  `exec_result_json` json DEFAULT NULL,
  `exec_status` varchar(24) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `tool_log_id` bigint DEFAULT NULL,
  `undo_batch_code` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `trace_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `confirmed_at` datetime(3) DEFAULT NULL,
  `executed_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_aiai_uid_idem` (`uid`,`idempotency_key`),
  KEY `idx_aiai_uid_status` (`uid`,`status`,`created_at`),
  KEY `idx_aiai_trace` (`trace_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 行动意图（冻结参数、确认令牌与幂等执行事实源）';

CREATE TABLE IF NOT EXISTS `studio_ai_model_call_ledger` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `trace_id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `run_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `step_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `purpose` varchar(24) COLLATE utf8mb4_unicode_ci NOT NULL,
  `provider_ref` bigint DEFAULT NULL,
  `model` varchar(128) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `required_capabilities` varchar(128) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `privacy_class` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PRIVATE',
  `prompt_key` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `prompt_version_id` bigint DEFAULT NULL,
  `context_snapshot_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `idempotency_key` varchar(128) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `finish_reason` varchar(32) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `error_category` varchar(32) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `outcome` varchar(24) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'OK' COMMENT 'OK/FAILED/OUTCOME_UNKNOWN',
  `latency_ms` int NOT NULL DEFAULT '0',
  `vision_used` tinyint(1) NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_aimc_idem` (`uid`,`idempotency_key`),
  KEY `idx_aimc_trace` (`trace_id`),
  KEY `idx_aimc_uid_time` (`uid`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='模型调用台账（脱敏，不含密钥与正文）';
