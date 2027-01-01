-- ============================================================================
-- V87__ai_run_runtime.sql
-- 切片 3：全站学习 Copilot —— 持久化 AI 运行时（方案 §7）。
--   A. 运行主表 studio_ai_run：uid / 场景 kind / 状态机 / 计划与上下文 / 取消标记 /
--      进度与当前步骤 / 租约心跳（Worker 崩溃恢复）/ schema_version / 幂等键。
--      内部状态含 CANCELLED；任务中心投影只输出 RUNNING/SUCCESS/FAILED（PARTIAL 映射
--      FAILED + partial=1），CANCELLED 只留内部审计、不进用户最近完成列表。
--   B. 步骤表 studio_ai_run_step：每步保存能力键 / 参数哈希 / ActionIntent 关联 /
--      输出引用与错误；重试永不重跑 SUCCESS 步骤，写入类步骤凭 intent 幂等回放。
--   C. 事件表 studio_ai_run_event：轮询增量事件与断线恢复的事实源（自增 id 作 since 游标）。
-- 幂等：由 Flyway 版本记录保证本脚本只执行一次；新表用 CREATE TABLE IF NOT EXISTS。
-- 说明：三表均不含外键（对齐 V86 惯例），注销清理按依赖顺序在服务层删除；
--       Worker 不认识的 schemaVersion 不执行。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- A. 运行主表
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_ai_run` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `kind` varchar(48) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '注册场景键：copilot_note_draft 等（模型不能自造 kind）',
  `purpose` varchar(24) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'COPILOT' COMMENT '模型网关用途（AiModelGateway PURPOSES）',
  `title` varchar(200) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `state` varchar(24) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT/PLANNING/WAITING_CONFIRM/RUNNING/SUCCESS/FAILED/PARTIAL/CANCELLED',
  `plan_json` json DEFAULT NULL COMMENT 'PlanValidator 校验后的受控计划（步骤/能力/参数契约）',
  `context_json` json DEFAULT NULL COMMENT 'resourceRefs 与页面上下文（经允许清单与脱敏）',
  `progress` int NOT NULL DEFAULT '0',
  `current_step` varchar(60) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `error_msg` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `cancel_requested` tinyint(1) NOT NULL DEFAULT '0',
  `partial` tinyint(1) NOT NULL DEFAULT '0',
  `result_ref` varchar(128) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '结果定位（如 note:id），不复制正文',
  `trace_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `retrieval_id` char(32) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '知识检索台账（引用重新鉴权）',
  `worker_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `lease_until` datetime(3) DEFAULT NULL,
  `heartbeat_at` datetime(3) DEFAULT NULL,
  `attempts` int NOT NULL DEFAULT '0',
  `schema_version` int NOT NULL DEFAULT '1' COMMENT 'Worker 不认识的版本不执行',
  `idempotency_key` varchar(128) COLLATE utf8mb4_unicode_ci NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_air_uid_idem` (`uid`,`idempotency_key`),
  KEY `idx_air_uid_state` (`uid`,`state`,`created_at`),
  KEY `idx_air_lease` (`state`,`lease_until`),
  KEY `idx_air_trace` (`trace_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 持久化运行（全站 Copilot 的运行事实源）';

-- ---------------------------------------------------------------------------
-- B. 步骤表
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_ai_run_step` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `run_id` bigint NOT NULL,
  `ord` int NOT NULL DEFAULT '0',
  `step_key` varchar(48) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '注册场景内的步骤键（evidence/draft/save 等）',
  `capability_key` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '经 CapabilityRegistry 执行时的能力键（只读步骤可为空）',
  `args_hash` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '规范化参数 SHA-256（与 ActionIntent.args_hash 对齐）',
  `state` varchar(24) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/WAITING_CONFIRM/SUCCESS/FAILED/SKIPPED',
  `intent_id` bigint DEFAULT NULL COMMENT '写入类步骤冻结的 ActionIntent（确认令牌与幂等回放）',
  `input_ref` varchar(128) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '输入引用（上游步骤输出或资源 ref）',
  `output_json` json DEFAULT NULL COMMENT '输出摘要（草稿正文等大对象不落审计，只落引用与统计）',
  `attempts` int NOT NULL DEFAULT '0',
  `error_msg` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `started_at` datetime(3) DEFAULT NULL,
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_airs_run_ord` (`run_id`,`ord`),
  KEY `idx_airs_run_state` (`run_id`,`state`),
  KEY `idx_airs_intent` (`intent_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 运行步骤（受控 DAG 的逐步事实）';

-- ---------------------------------------------------------------------------
-- C. 事件表（轮询增量事件与断线恢复）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_ai_run_event` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `run_id` bigint NOT NULL,
  `type` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'STATE/STEP/ERROR/RESULT/LOG',
  `payload_json` json DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_aire_run` (`run_id`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 运行事件流（GET /events?since=事件id 断线恢复）';
