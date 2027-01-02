-- 考研书斋（kaoyan-studio）数据库基线结构快照  [01-schema.sql]
-- ----------------------------------------------------------------------------
-- 对应 Flyway 版本：V94（88 张 studio_* 业务表 + studio_flyway_schema_history）
-- 用途：全新空库首次建表（一键导入），替代从 V1 起逐版执行历史迁移脚本。
-- 说明：
--   1. 本文件末尾写入 Flyway baseline 记录（version = 94），
--      后端启动时 Flyway 会跳过 V1..V94，后续新增的 V95+ 迁移仍会正常执行。
--   2. 仅包含表结构与内置 AI 灰度版本种子，不包含任何业务数据、账号、密钥或上传文件；
--      自增计数器（AUTO_INCREMENT=n）已剔除，避免空库带上生产库的行数痕迹；
--      系统角色/权限种子见同目录 02-seed.sql；owner 账号由后端首次启动按
--      环境变量 KAOYAN_OWNER_PASSWORD 自动创建。
--   3. 导入方式（在仓库根目录启动 mysql 客户端，相对路径 SOURCE，避免 Windows 中文路径问题）：
--      mysql -h 127.0.0.1 -P 3306 -u kaoyan -p --default-character-set=utf8mb4 kaoyan
--      mysql> SOURCE backend/src/main/resources/db/init/01-schema.sql;
--   4. 维护约定：任何迁移落地后，必须重新从生产库导出本快照并同步 baseline，
--      保证「空库一键初始化」与「逐版迁移后的库」结构完全一致。
-- ============================================================================
/*!40101 SET @OLD_CHARACTER_SET_CLIENT=@@CHARACTER_SET_CLIENT */;
/*!40101 SET @OLD_CHARACTER_SET_RESULTS=@@CHARACTER_SET_RESULTS */;
/*!40101 SET @OLD_COLLATION_CONNECTION=@@COLLATION_CONNECTION */;
/*!50503 SET NAMES utf8mb4 */;
/*!40103 SET @OLD_TIME_ZONE=@@TIME_ZONE */;
/*!40103 SET TIME_ZONE='+00:00' */;
/*!40014 SET @OLD_UNIQUE_CHECKS=@@UNIQUE_CHECKS, UNIQUE_CHECKS=0 */;
/*!40014 SET @OLD_FOREIGN_KEY_CHECKS=@@FOREIGN_KEY_CHECKS, FOREIGN_KEY_CHECKS=0 */;
/*!40101 SET @OLD_SQL_MODE=@@SQL_MODE, SQL_MODE='NO_AUTO_VALUE_ON_ZERO' */;
/*!40111 SET @OLD_SQL_NOTES=@@SQL_NOTES, SQL_NOTES=0 */;
DROP TABLE IF EXISTS `studio_ai_action_intent`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_action_intent` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `session_id` bigint DEFAULT NULL,
  `capability_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `capability_version` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '1',
  `args_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '规范化参数 JSON 的 SHA-256',
  `args_json` json DEFAULT NULL COMMENT '经允许清单与脱敏后的参数快照',
  `perms_snapshot_json` json DEFAULT NULL,
  `resource_version` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `risk` tinyint NOT NULL DEFAULT '0',
  `preview_json` json DEFAULT NULL,
  `confirmation_token_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `expires_at` datetime(3) NOT NULL,
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/CONFIRMED/EXECUTED/EXPIRED/STALE/REJECTED',
  `idempotency_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `exec_result_json` json DEFAULT NULL,
  `exec_status` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `tool_log_id` bigint DEFAULT NULL,
  `undo_batch_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `confirmed_at` datetime(3) DEFAULT NULL,
  `executed_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_aiai_uid_idem` (`uid`,`idempotency_key`),
  KEY `idx_aiai_uid_status` (`uid`,`status`,`created_at`),
  KEY `idx_aiai_trace` (`trace_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 行动意图（冻结参数、确认令牌与幂等执行事实源）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_chat_message`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_chat_message` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `session_id` bigint NOT NULL,
  `role` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `content` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `meta_json` json DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `fk_acm_s` (`session_id`),
  CONSTRAINT `fk_acm_s` FOREIGN KEY (`session_id`) REFERENCES `studio_ai_chat_session` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_chat_session`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_chat_session` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `title` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '新会话',
  `context_view_key` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `stream_owner` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT 'SSE 流租约令牌（每次获取唯一，含节点标识）',
  `stream_lease_until` datetime(3) DEFAULT NULL COMMENT 'SSE 流租约到期时间，过期后其他实例可接管',
  `stream_heartbeat_at` datetime(3) DEFAULT NULL COMMENT 'SSE 流最近心跳时间',
  `stream_cancel_requested` tinyint(1) NOT NULL DEFAULT '0' COMMENT '跨实例停止标记：停止接口置 1，流持有方轮询消费',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_acs_uid` (`uid`),
  KEY `idx_acs_stream_lease` (`stream_lease_until`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_eval_run`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_eval_run` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `kind` varchar(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'OBJECTIVE_GRADING/CAPABILITY_SAFETY 等',
  `state` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'COMPLETED',
  `total_cases` int NOT NULL DEFAULT '0',
  `passed_cases` int NOT NULL DEFAULT '0',
  `metrics_json` json DEFAULT NULL COMMENT '指标结果（实测值或 NOT_MEASURED，安全指标须为 0）',
  `cases_json` json DEFAULT NULL COMMENT '用例输入摘要与实测输出',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_eval_uid_kind` (`uid`,`kind`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 离线评测运行记录';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_grade_trace`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_grade_trace` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `question_id` bigint NOT NULL,
  `session_id` bigint DEFAULT NULL,
  `question_qrev` bigint NOT NULL DEFAULT '1',
  `question_snapshot_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '题目版本/题干/官方答案/满分快照 SHA-256',
  `grading_kind` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'CHOICE_TEXT/CHOICE_IMAGE/FILL_TEXT/FILL_IMAGE/SUBJECTIVE/MANUAL',
  `model` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `provider` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `prompt_slot` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `prompt_version_id` bigint DEFAULT NULL,
  `temperature` decimal(4,2) NOT NULL DEFAULT '0.00',
  `knowledge_used` tinyint(1) NOT NULL DEFAULT '0',
  `max_score` decimal(6,2) DEFAULT NULL,
  `ai_recognized` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `ai_raw_score` decimal(6,2) DEFAULT NULL COMMENT '模型返回原始分（仅存档比对，不作客观题分数）',
  `final_score` decimal(6,2) DEFAULT NULL COMMENT '最终分（程序判分或核验后主观分）；未记分为 NULL',
  `score_source` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `consistency` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'SINGLE' COMMENT 'SINGLE/CONSISTENT/DIVERGENT/NOT_APPLICABLE',
  `check_scores_json` json DEFAULT NULL,
  `outcome` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'SCORED/ERROR',
  `error_msg` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_gtrace_uid_q` (`uid`,`question_id`,`id`),
  KEY `idx_gtrace_session` (`session_id`),
  KEY `idx_gtrace_trace` (`trace_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='判卷追踪：模型/提示词/题目快照/程序判分一致性';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_mastery_state`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_mastery_state` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `kp_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '知识点键：subject_code:chapter_name（空章节归入综合）',
  `subject_code` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `chapter_name` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `attempts` int NOT NULL DEFAULT '0' COMMENT '已判分作答次数',
  `question_count` int NOT NULL DEFAULT '0' COMMENT '涉及去重题目数',
  `correct_cnt` int NOT NULL DEFAULT '0',
  `avg_score_ratio` decimal(6,4) DEFAULT NULL COMMENT '观测平均得分率（仅描述，不作掌握度）',
  `mastery_score` decimal(6,2) DEFAULT NULL COMMENT '程序掌握度 0-100；证据不足为 NULL',
  `prev_mastery_score` decimal(6,2) DEFAULT NULL COMMENT '上一次重算/复评的掌握度',
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'INSUFFICIENT' COMMENT 'INSUFFICIENT/WEAK/STEADY/MASTERED',
  `confidence` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'LOW' COMMENT 'LOW/MEDIUM/HIGH',
  `evidence_json` json DEFAULT NULL COMMENT '证据链：[{questionId,sessionId,itemId,got,max,isOk,judgedAt,qType,stemBrief}]',
  `ai_summary` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci COMMENT 'AI 诊断解释（引用经程序核验，不覆盖程序掌握度）',
  `ai_summary_at` datetime(3) DEFAULT NULL,
  `version` bigint NOT NULL DEFAULT '1',
  `last_review_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_mastery_uid_kp` (`uid`,`kp_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='证据化知识点学习状态（程序计算、随新证据更新）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_memory`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_memory` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `kind` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'FACT' COMMENT 'PREF/FACT/SUMMARY/MISTAKE',
  `memory_type` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PROFILE' COMMENT 'PREF/PROFILE/LEARNING_STATE/EPISODE_SUMMARY',
  `content` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `weight` int NOT NULL DEFAULT '50',
  `source_session_id` bigint DEFAULT NULL,
  `source_type` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT 'USER_DECLARED/AUTO_EXTRACTED/ANSWER_EVIDENCE/SESSION_SUMMARY/TUTOR/GRADE',
  `source_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '来源对象 id（题目/作答/精讲运行/会话等）',
  `source_revision` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '来源版本或内容哈希，便于回链证据',
  `confidence` smallint NOT NULL DEFAULT '50' COMMENT '0-100 置信度：候选低、用户明确写入高',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'CONFIRMED' COMMENT 'CANDIDATE/CONFIRMED/INVALID',
  `superseded_by` bigint DEFAULT NULL COMMENT '被哪条新记忆替代（保留谱系，旧行不再注入）',
  `purpose_mask` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'CHAT,TUTOR,GRADE,DAILY,PLAN' COMMENT '允许用于哪些 gateway purpose，逗号分隔，FIND_IN_SET 过滤',
  `sensitivity` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'SENSITIVE' COMMENT 'PUBLIC/PRIVATE/SENSITIVE，私有内容默认不外发',
  `expires_at` datetime(3) DEFAULT NULL COMMENT '生命周期结束时间；NULL=长期有效',
  `content_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT 'sha256(content.trim())，同一用户同一内容的精确去重键',
  `created_by` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER' COMMENT 'USER/AUTO/IMPORTED',
  `invalidated_at` datetime(3) DEFAULT NULL COMMENT '失效时间（遗忘/被替代/派生来源已遗忘）',
  `invalid_reason` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT 'FORGOTTEN/SUPERSEDED/DERIVED_OF_FORGOTTEN',
  `paused` tinyint(1) NOT NULL DEFAULT '0',
  `last_used_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_ai_memory_uid` (`uid`,`kind`,`paused`),
  KEY `idx_aim_uid_status` (`uid`,`status`,`memory_type`),
  KEY `idx_aim_uid_hash` (`uid`,`content_hash`),
  KEY `idx_aim_source` (`uid`,`source_type`,`source_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_model_call_ledger`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_model_call_ledger` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `run_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `step_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `purpose` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `provider_ref` bigint DEFAULT NULL,
  `model` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `required_capabilities` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `privacy_class` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PRIVATE',
  `prompt_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `prompt_version_id` bigint DEFAULT NULL,
  `context_snapshot_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `idempotency_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `finish_reason` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `error_category` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `outcome` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'OK' COMMENT 'OK/FAILED/OUTCOME_UNKNOWN',
  `latency_ms` int NOT NULL DEFAULT '0',
  `prompt_tokens` int DEFAULT NULL COMMENT '输入 token（提供商实报；缺失即为空，不估算）',
  `completion_tokens` int DEFAULT NULL COMMENT '输出 token（提供商实报）',
  `total_tokens` int DEFAULT NULL COMMENT '总 token = 输入 + 输出',
  `cost_micros` bigint DEFAULT NULL COMMENT '成本（微元，1 元 = 1000000 微元；未定价时为空）',
  `cost_status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'NO_USAGE' COMMENT 'PRICED/UNPRICED/NO_USAGE',
  `retry_count` int NOT NULL DEFAULT '0' COMMENT '本次调用前的重试次数（>0 表示发生过限流/抖动重试）',
  `retrieval_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '该运行使用的知识检索 retrievalId',
  `retrieval_degraded` tinyint(1) DEFAULT NULL COMMENT '检索是否降级：1 是 / 0 否 / 空 未知',
  `retrieval_reason` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '知识状态或降级原因（READY/DEGRADED/EMPTY 等）',
  `citation_count` int DEFAULT NULL COMMENT '引用条数',
  `citation_refs` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '引用定位（docId:revisionId 逗号分隔，最多 500 字符）',
  `active_revision` bigint DEFAULT NULL COMMENT '引用中最大的文档激活版本号',
  `vision_used` tinyint(1) NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_aimc_idem` (`uid`,`idempotency_key`),
  KEY `idx_aimc_trace` (`trace_id`),
  KEY `idx_aimc_uid_time` (`uid`,`created_at`),
  KEY `idx_aimcl_run` (`run_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='模型调用台账（脱敏，不含密钥与正文）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_prompt`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_prompt` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `slot_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `object_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'RUNTIME' COMMENT 'RUNTIME业务接入 / FRAGMENT共享片段 / CUSTOM自定义对象',
  `group_code` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'custom',
  `group_label` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '自定义',
  `group_sort` int NOT NULL DEFAULT '100',
  `summary` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `consumers` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `assembly_mode` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'template' COMMENT 'template原样或模板渲染 / concat代码拼接上下文',
  `assembly_desc` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `user_spec` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `sort_order` int NOT NULL DEFAULT '100',
  `enabled` tinyint(1) NOT NULL DEFAULT '1',
  `allow_personal` tinyint(1) NOT NULL DEFAULT '0' COMMENT '是否开放普通用户个人定制',
  `is_builtin` tinyint(1) NOT NULL DEFAULT '0',
  `builtin_content` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `builtin_user_template` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `builtin_variables_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `protocol_fragment_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '绑定的输出协议片段 slot_key（运行时强制注入兜底）',
  `title` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `current_version_id` bigint DEFAULT NULL,
  `updated_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_prompt_slot` (`slot_key`),
  KEY `idx_ai_prompt_group` (`group_code`,`sort_order`),
  KEY `idx_ai_prompt_type` (`object_type`,`enabled`),
  KEY `idx_ai_prompt_allow_personal` (`allow_personal`,`enabled`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_prompt_version`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_prompt_version` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `prompt_id` bigint NOT NULL,
  `version_no` int NOT NULL,
  `content` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `user_template` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `variables_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `note` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `created_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `fk_apv_p` (`prompt_id`),
  CONSTRAINT `fk_apv_p` FOREIGN KEY (`prompt_id`) REFERENCES `studio_ai_prompt` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_provider`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_provider` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '归属用户 uid（严格私有，不提供公共密钥）',
  `name` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `base_url` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `api_key_cipher` varchar(600) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `model` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `enabled` tinyint(1) NOT NULL DEFAULT '1',
  `is_active` tinyint(1) NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  `extra_json` json DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_ai_provider_uid` (`uid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_run`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_run` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `kind` varchar(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '注册场景键：copilot_note_draft 等（模型不能自造 kind）',
  `purpose` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'COPILOT' COMMENT '模型网关用途（AiModelGateway PURPOSES）',
  `title` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `state` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT/PLANNING/WAITING_CONFIRM/RUNNING/SUCCESS/FAILED/PARTIAL/CANCELLED',
  `plan_json` json DEFAULT NULL COMMENT 'PlanValidator 校验后的受控计划（步骤/能力/参数契约）',
  `context_json` json DEFAULT NULL COMMENT 'resourceRefs 与页面上下文（经允许清单与脱敏）',
  `progress` int NOT NULL DEFAULT '0',
  `current_step` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `error_msg` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `cancel_requested` tinyint(1) NOT NULL DEFAULT '0',
  `partial` tinyint(1) NOT NULL DEFAULT '0',
  `result_ref` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '结果定位（如 note:id），不复制正文',
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `retrieval_id` char(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '知识检索台账（引用重新鉴权）',
  `worker_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `lease_until` datetime(3) DEFAULT NULL,
  `heartbeat_at` datetime(3) DEFAULT NULL,
  `attempts` int NOT NULL DEFAULT '0',
  `schema_version` int NOT NULL DEFAULT '1' COMMENT 'Worker 不认识的版本不执行',
  `idempotency_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_air_uid_idem` (`uid`,`idempotency_key`),
  KEY `idx_air_uid_state` (`uid`,`state`,`created_at`),
  KEY `idx_air_lease` (`state`,`lease_until`),
  KEY `idx_air_trace` (`trace_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 持久化运行（全站 Copilot 的运行事实源）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_run_event`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_run_event` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `run_id` bigint NOT NULL,
  `type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'STATE/STEP/ERROR/RESULT/LOG',
  `payload_json` json DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_aire_run` (`run_id`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 运行事件流（GET /events?since=事件id 断线恢复）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_run_step`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_run_step` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `run_id` bigint NOT NULL,
  `ord` int NOT NULL DEFAULT '0',
  `step_key` varchar(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '注册场景内的步骤键（evidence/draft/save 等）',
  `capability_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '经 CapabilityRegistry 执行时的能力键（只读步骤可为空）',
  `args_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '规范化参数 SHA-256（与 ActionIntent.args_hash 对齐）',
  `state` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/WAITING_CONFIRM/SUCCESS/FAILED/SKIPPED',
  `intent_id` bigint DEFAULT NULL COMMENT '写入类步骤冻结的 ActionIntent（确认令牌与幂等回放）',
  `input_ref` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '输入引用（上游步骤输出或资源 ref）',
  `output_json` json DEFAULT NULL COMMENT '输出摘要（草稿正文等大对象不落审计，只落引用与统计）',
  `attempts` int NOT NULL DEFAULT '0',
  `error_msg` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `started_at` datetime(3) DEFAULT NULL,
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_airs_run_ord` (`run_id`,`ord`),
  KEY `idx_airs_run_state` (`run_id`,`state`),
  KEY `idx_airs_intent` (`intent_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 运行步骤（受控 DAG 的逐步事实）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_study_plan`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_study_plan` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `run_id` bigint DEFAULT NULL COMMENT '来源 AI 运行 id（确认重放按 run_id 幂等复用）',
  `title` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `goal` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `state` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/SUPERSEDED/COMPLETED/CANCELLED',
  `item_count` int NOT NULL DEFAULT '0',
  `diagnosis_json` json DEFAULT NULL COMMENT '确认时的诊断与证据摘要快照',
  `confirmed_at` datetime(3) DEFAULT NULL,
  `version` bigint NOT NULL DEFAULT '1',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_plan_uid_run` (`uid`,`run_id`),
  KEY `idx_plan_uid_state` (`uid`,`state`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户确认生效的学习计划';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_study_plan_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_study_plan_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `plan_id` bigint NOT NULL,
  `question_id` bigint NOT NULL,
  `kp_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `reason` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '' COMMENT '为什么推荐（引用真实观测指标）',
  `evidence_json` json DEFAULT NULL COMMENT '使用了哪些证据（questionIds/itemIds/指标）',
  `priority` int NOT NULL DEFAULT '0',
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/DONE/SKIPPED',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_plan_item_q` (`plan_id`,`question_id`),
  KEY `idx_plan_item_kp` (`kp_key`),
  CONSTRAINT `fk_plan_item_plan` FOREIGN KEY (`plan_id`) REFERENCES `studio_ai_study_plan` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='学习计划练习推荐项（含理由与证据链）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_ai_tool_log`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_ai_tool_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `session_id` bigint DEFAULT NULL,
  `capability_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `args_json` json DEFAULT NULL,
  `risk` tinyint NOT NULL DEFAULT '0',
  `phase` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'EXEC' COMMENT 'PREVIEW/EXEC/REJECT',
  `diff_before` json DEFAULT NULL,
  `diff_after` json DEFAULT NULL,
  `result_json` json DEFAULT NULL,
  `undo_batch_id` bigint DEFAULT NULL,
  `ok` tinyint(1) NOT NULL DEFAULT '1',
  `err_msg` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `latency_ms` int NOT NULL DEFAULT '0',
  `confirmed_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_ai_tool_uid` (`uid`,`created_at`),
  KEY `idx_ai_tool_key` (`capability_key`,`ok`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_answer_record`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_answer_record` (
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `question_id` bigint NOT NULL,
  `got_score` decimal(6,2) NOT NULL DEFAULT '0.00',
  `max_score` decimal(6,2) NOT NULL DEFAULT '0.00',
  `is_ok` tinyint(1) NOT NULL DEFAULT '0',
  `user_answer` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `user_ans_html` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `review_json` json DEFAULT NULL,
  `loss_json` json DEFAULT NULL,
  `solution_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `note_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `judged_at` datetime(3) DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`question_id`),
  KEY `fk_ar_question` (`question_id`),
  CONSTRAINT `fk_ar_question` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_audit_log`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_audit_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `username` varchar(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `action` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `target_type` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `target_id` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `detail_json` json DEFAULT NULL,
  `ip` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_al_created` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_bank`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_bank` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `kind` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'CUSTOM普通题库（容器，一题可挂多库） / PAPER试卷同名库（历史值，同普通容器）',
  `group_id` bigint DEFAULT NULL COMMENT '展示层分组，不作数据隔离',
  `color` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '#224D48',
  `descr` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `builtin` tinyint(1) NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `scope_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER',
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_bank_code` (`code`),
  KEY `idx_bank_group` (`group_id`),
  KEY `idx_bank_paper_scope` (`scope_type`),
  KEY `idx_bank_scope_uid` (`scope_type`,`uid`),
  KEY `idx_bank_kind_scope` (`kind`,`scope_type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_bank_group`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_bank_group` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `color` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '#224D48',
  `collapsed` tinyint(1) NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `scope_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER',
  PRIMARY KEY (`id`),
  KEY `idx_bg_uid` (`uid`),
  KEY `idx_bank_group_scope_uid` (`scope_type`,`uid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_bank_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_bank_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `bank_id` bigint NOT NULL,
  `question_id` bigint NOT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  `created_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_bank_q` (`bank_id`,`question_id`),
  UNIQUE KEY `uk_bank_item_question` (`question_id`),
  KEY `fk_bi_q` (`question_id`),
  CONSTRAINT `fk_bi_bank` FOREIGN KEY (`bank_id`) REFERENCES `studio_bank` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_bi_q` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_bg_task_state`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_bg_task_state` (
  `uid` varchar(32) NOT NULL COMMENT '任务归属用户 uid',
  `task_key` varchar(64) NOT NULL COMMENT '全局唯一任务键：daily-gen-*/daily-check-*/tutor-run-*/tutor-batch-*',
  `seen` tinyint(1) NOT NULL DEFAULT '0' COMMENT '是否已读',
  `hidden` tinyint(1) NOT NULL DEFAULT '0' COMMENT '是否从任务中心「最近完成」逻辑隐藏（不删除业务数据）',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`task_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='后台任务中心已读与隐藏投影';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_daily_auto_check_job`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_daily_auto_check_job` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) NOT NULL COMMENT '发起与核对归属用户 uid',
  `status` varchar(16) NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING/SUCCESS/FAILED/CANCELLED',
  `total` int NOT NULL DEFAULT '0',
  `done` int NOT NULL DEFAULT '0',
  `percent` int NOT NULL DEFAULT '0',
  `detail` varchar(255) NOT NULL DEFAULT '',
  `error_message` varchar(500) NOT NULL DEFAULT '',
  `running_uid` varchar(32) GENERATED ALWAYS AS ((case when (`status` = _utf8mb4'RUNNING') then `uid` else NULL end)) STORED,
  `started_at` datetime(3) DEFAULT NULL,
  `finished_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_dacj_running_uid` (`running_uid`),
  KEY `idx_dacj_uid_status_id` (`uid`,`status`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='每日一句后台自动核对任务';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_daily_category`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_daily_category` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `label` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `enabled` tinyint(1) NOT NULL DEFAULT '1',
  `allow_gen` tinyint(1) NOT NULL DEFAULT '1',
  `descr` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `color` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '#224D48',
  `sort_order` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_daily_cat_uid_code` (`uid`,`code`),
  UNIQUE KEY `uk_daily_cat_uid_label` (`uid`,`label`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_daily_draw`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_daily_draw` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `draw_date` date NOT NULL,
  `seq` int NOT NULL,
  `tick` bigint NOT NULL,
  `line_id` bigint DEFAULT NULL,
  `from_source` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'library',
  `comment` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `comment_tried` tinyint(1) NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_draw_uid_date_seq` (`uid`,`draw_date`,`seq`),
  KEY `idx_draw_uid_date` (`uid`,`draw_date`),
  KEY `idx_draw_uid_line` (`uid`,`line_id`),
  KEY `fk_dd_line` (`line_id`),
  CONSTRAINT `fk_dd_line` FOREIGN KEY (`line_id`) REFERENCES `studio_daily_line` (`id`) ON DELETE SET NULL,
  CONSTRAINT `chk_dd_flag_bounds` CHECK (((`comment_tried` in (0,1)) and (`seq` >= 0)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_daily_gen_job`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_daily_gen_job` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `job_key` varchar(32) NOT NULL COMMENT '对外任务ID（UUID 去连字符）',
  `uid` varchar(40) NOT NULL COMMENT '发起人生成任务的用户 uid',
  `owner_uid` varchar(40) NOT NULL DEFAULT '' COMMENT '目标句库归属 uid（空串表示全站公共句库）',
  `target_scope` varchar(16) NOT NULL DEFAULT 'mine' COMMENT 'mine / public',
  `category_code` varchar(64) NOT NULL DEFAULT '' COMMENT '用户最初选择的目标分类 code',
  `category_label` varchar(80) NOT NULL DEFAULT '' COMMENT '用户最初选择的目标分类名称',
  `effective_category_code` varchar(64) NOT NULL DEFAULT '' COMMENT '实际生效分类 code（按角色所属作品自动对齐后）',
  `effective_category_label` varchar(80) NOT NULL DEFAULT '',
  `want_count` int NOT NULL DEFAULT '1' COMMENT '期望生成条数（1-3）',
  `theme_input` varchar(255) NOT NULL DEFAULT '' COMMENT '用户原始输入主题',
  `theme_clean` varchar(120) NOT NULL DEFAULT '' COMMENT '去掉 Markdown 符号/外层引号后的纯净主题',
  `status` varchar(16) NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING / SUCCESS / FAILED',
  `percent` int NOT NULL DEFAULT '0',
  `detail` varchar(255) NOT NULL DEFAULT '',
  `reference_source` varchar(255) NOT NULL DEFAULT '' COMMENT '联网参考台词来源说明',
  `notice` varchar(500) NOT NULL DEFAULT '' COMMENT '分类自动对齐、别名纠错、补足候选等提示',
  `result_json` mediumtext COMMENT '生成结果 JSON（含 items 与元信息）',
  `error_message` varchar(500) NOT NULL DEFAULT '',
  `seen` tinyint(1) NOT NULL DEFAULT '0' COMMENT '结果是否已被用户查看（驱动完成通知与未读角标）',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `started_at` datetime(3) DEFAULT NULL,
  `finished_at` datetime(3) DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_daily_gen_job_key` (`job_key`),
  KEY `idx_daily_gen_job_uid_status` (`uid`,`status`,`id`),
  KEY `idx_daily_gen_job_uid_seen` (`uid`,`seen`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_daily_line`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_daily_line` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `category_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `category_label` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `text` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `character_name` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `source` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `note` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `original_text` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `tags` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `origin` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'library',
  `verified` tinyint(1) NOT NULL DEFAULT '1',
  `check_note` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `recommend_status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'none',
  `adopted_public_id` bigint DEFAULT NULL,
  `recommended_at` datetime(3) DEFAULT NULL,
  `text_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `norm_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_daily_line_uid_hash` (`uid`,`text_hash`),
  KEY `idx_daily_line_recommend` (`recommend_status`,`uid`),
  KEY `idx_daily_line_code_uid` (`category_code`,`uid`,`verified`),
  KEY `idx_daily_line_uid_norm` (`uid`,`norm_hash`),
  KEY `idx_daily_line_norm` (`norm_hash`),
  KEY `idx_daily_line_pub_ref` (`adopted_public_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_daily_line_feedback`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_daily_line_feedback` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `line_id` bigint NOT NULL,
  `uid` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `verdict` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'ok',
  `note` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'open',
  `handled_at` datetime(3) DEFAULT NULL,
  `handle_note` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_daily_feedback_line_uid` (`line_id`,`uid`),
  KEY `idx_daily_feedback_line` (`line_id`),
  KEY `idx_daily_feedback_line_status` (`line_id`,`status`),
  CONSTRAINT `fk_daily_feedback_line` FOREIGN KEY (`line_id`) REFERENCES `studio_daily_line` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_daily_user_pref`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_daily_user_pref` (
  `uid` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `gen_every` int NOT NULL DEFAULT '4',
  `comment_enabled` tinyint(1) NOT NULL DEFAULT '1',
  `auto_check_daily` int NOT NULL DEFAULT '2',
  `draw_scope` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'mix',
  `cat_seeded` tinyint(1) NOT NULL DEFAULT '0',
  `draw_tick` bigint NOT NULL DEFAULT '0',
  `gen_cursor` int NOT NULL DEFAULT '0',
  `last_auto_check_date` date DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_drill_state`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_drill_state` (
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `question_id` bigint NOT NULL,
  `state` varchar(12) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'UNSEEN' COMMENT 'UNSEEN/OK/WRONG/SKIP 仅四态',
  `last_attempt_id` bigint DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `draft_answer` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci COMMENT '当前未提交的作答草稿（与已提交存档隔离）',
  `draft_active` tinyint(1) NOT NULL DEFAULT '0' COMMENT '1=处于重新作答/首次作答草稿模式；0=锁定展示上次提交存档',
  `record_count` int NOT NULL DEFAULT '0' COMMENT '该题累计作答档案条数（studio_practice_attempt 中 scene=DRILL 的条数）',
  PRIMARY KEY (`uid`,`question_id`),
  KEY `fk_ds_question` (`question_id`),
  CONSTRAINT `fk_ds_question` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE,
  CONSTRAINT `chk_drill_state` CHECK ((`state` in (_utf8mb4'UNSEEN',_utf8mb4'OK',_utf8mb4'WRONG',_utf8mb4'SKIP')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_drill_state_log`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_drill_state_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `question_id` bigint NOT NULL,
  `action` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'SKIP 跳过 / UNSKIP 撤回跳过 / RESET_UNSEEN 重置为未复现',
  `before_state` varchar(12) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `before_attempt_id` bigint DEFAULT NULL,
  `after_attempt_id` bigint DEFAULT NULL,
  `detail` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_dsl_uid_q` (`uid`,`question_id`,`id`),
  CONSTRAINT `chk_dsl_action` CHECK ((`action` in (_utf8mb4'SKIP',_utf8mb4'UNSKIP',_utf8mb4'RESET_UNSEEN')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='全局复现进度操作留痕（不改删作答档案）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_fav_folder`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_fav_folder` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `color` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '#224D48',
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_ff_uid_sort` (`uid`,`sort_order`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_fav_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_fav_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `folder_id` bigint NOT NULL,
  `question_id` bigint NOT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  `added_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_fi_folder_q` (`folder_id`,`question_id`),
  KEY `idx_fi_q` (`question_id`),
  KEY `idx_fi_folder_sort` (`folder_id`,`sort_order`),
  CONSTRAINT `fk_fi_folder` FOREIGN KEY (`folder_id`) REFERENCES `studio_fav_folder` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_fi_question` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_flyway_schema_history`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_flyway_schema_history` (
  `installed_rank` int NOT NULL,
  `version` varchar(50) DEFAULT NULL,
  `description` varchar(200) NOT NULL,
  `type` varchar(20) NOT NULL,
  `script` varchar(1000) NOT NULL,
  `checksum` int DEFAULT NULL,
  `installed_by` varchar(100) NOT NULL,
  `installed_on` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `execution_time` int NOT NULL,
  `success` tinyint(1) NOT NULL,
  PRIMARY KEY (`installed_rank`),
  KEY `studio_flyway_schema_history_s_idx` (`success`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_chunk`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_chunk` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `doc_id` bigint NOT NULL,
  `ord` int NOT NULL DEFAULT '0',
  `kind` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'TEXT' COMMENT 'TEXT/TABLE/CODE',
  `heading` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `text` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `char_len` int NOT NULL DEFAULT '0',
  `meta_json` json DEFAULT NULL,
  `vec_json` json DEFAULT NULL COMMENT '二期向量检索预留',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `revision_id` bigint DEFAULT NULL COMMENT '所属不可变版本；NULL=历史遗留块',
  `chunk_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '稳定分块键',
  `text_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `token_count` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kb_chunk_rev_key` (`revision_id`,`chunk_key`),
  KEY `idx_kb_chunk_doc` (`doc_id`,`ord`),
  KEY `idx_kb_chunk_rev` (`revision_id`,`ord`),
  FULLTEXT KEY `ft_kb_chunk` (`heading`,`text`) /*!50100 WITH PARSER `ngram` */ ,
  CONSTRAINT `fk_kb_chunk_doc` FOREIGN KEY (`doc_id`) REFERENCES `studio_kb_document` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_document`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_document` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '归属用户；SYSTEM 公共文档为 NULL',
  `subsystem_id` bigint DEFAULT NULL,
  `scope_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER' COMMENT 'USER 私有 / SYSTEM 公共',
  `title` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `source_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PASTE' COMMENT 'UPLOAD/PASTE/WEB/BUSINESS',
  `folder_path` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '' COMMENT '上传时的相对目录（多级用 / 分隔）',
  `folder_id` bigint DEFAULT NULL COMMENT '所属目录（studio_kb_folder.id），NULL=根目录',
  `file_id` bigint DEFAULT NULL COMMENT 'studio_sys_file.id（上传时）',
  `mime` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `size_bytes` bigint NOT NULL DEFAULT '0',
  `lang` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'zh',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'READY' COMMENT 'PARSING/READY/FAILED',
  `error_msg` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `chunk_count` int NOT NULL DEFAULT '0',
  `char_count` int NOT NULL DEFAULT '0',
  `labels_json` json DEFAULT NULL,
  `meta_json` json DEFAULT NULL,
  `content_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `content_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `active_revision_id` bigint DEFAULT NULL COMMENT '当前用户可见的激活版本（studio_kb_document_revision.id）',
  `delete_state` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'NORMAL' COMMENT 'NORMAL/DELETED',
  `deleted_at` datetime(3) DEFAULT NULL,
  `purge_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_kb_doc_owner` (`uid`,`status`,`updated_at`),
  KEY `idx_kb_doc_scope` (`scope_type`,`subsystem_id`,`status`),
  KEY `idx_kb_doc_hash` (`content_hash`),
  KEY `idx_kb_doc_folder` (`uid`,`folder_path`),
  KEY `idx_kb_doc_folder_id` (`folder_id`),
  KEY `idx_kb_doc_delete` (`delete_state`,`purge_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_document_revision`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_document_revision` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `doc_id` bigint NOT NULL,
  `revision_no` int NOT NULL,
  `content_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `parser_version` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `chunker_version` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `embedding_model` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `state` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'BUILDING' COMMENT 'BUILDING/READY/ACTIVE/RETIRED/FAILED',
  `build_key` varchar(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'sourceId+contentHash+各版本幂等键',
  `chunk_count` int NOT NULL DEFAULT '0',
  `vector_count` int NOT NULL DEFAULT '0',
  `checksum` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `error_msg` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `activated_at` datetime(3) DEFAULT NULL,
  `retired_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbrev_doc_no` (`doc_id`,`revision_no`),
  UNIQUE KEY `uk_kbrev_build` (`build_key`),
  KEY `idx_kbrev_state` (`state`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_folder`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_folder` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(64) NOT NULL COMMENT '归属用户（目录是个人资产）',
  `parent_id` bigint NOT NULL DEFAULT '0' COMMENT '父目录，0=根',
  `name` varchar(120) NOT NULL COMMENT '目录名',
  `path` varchar(500) NOT NULL COMMENT '从根开始的完整路径（用 / 连接），便于子树查询',
  `subsystem_id` bigint DEFAULT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kb_folder` (`uid`,`parent_id`,`name`),
  KEY `idx_kb_folder_uid` (`uid`,`parent_id`),
  KEY `idx_kb_folder_path` (`uid`,`path`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='知识库目录树';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_index_job`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_index_job` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `doc_id` bigint NOT NULL,
  `revision_id` bigint DEFAULT NULL,
  `build_key` varchar(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `schema_version` int NOT NULL DEFAULT '1' COMMENT 'Worker 不认识的版本不执行',
  `state` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/READY/ACTIVE/DONE/FAILED/ABANDONED',
  `worker_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `lease_until` datetime(3) DEFAULT NULL,
  `heartbeat_at` datetime(3) DEFAULT NULL,
  `attempts` int NOT NULL DEFAULT '0',
  `progress` int NOT NULL DEFAULT '0',
  `error_msg` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbij_build` (`build_key`),
  KEY `idx_kbij_state` (`state`,`lease_until`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_outbox`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_outbox` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `doc_id` bigint NOT NULL,
  `event_type` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'UPSERT/DELETE/REBUILD',
  `content_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `build_key` varchar(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `state` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/DONE/FAILED/DEAD',
  `attempts` int NOT NULL DEFAULT '0',
  `error_msg` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `handled_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_kbo_state` (`state`,`id`),
  KEY `idx_kbo_doc` (`doc_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_retrieval`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_retrieval` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `retrieval_id` char(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `query_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `status` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `expires_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbr_rid` (`retrieval_id`),
  KEY `idx_kbr_uid` (`uid`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_retrieval_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_retrieval_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `retrieval_id` char(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `no` int NOT NULL,
  `chunk_id` bigint NOT NULL,
  `doc_id` bigint NOT NULL,
  `revision_id` bigint DEFAULT NULL,
  `content_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbri_rid_no` (`retrieval_id`,`no`),
  KEY `idx_kbri_rid` (`retrieval_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_source`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_source` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `ref_type` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'QUESTION/NOTE/VIEW/SHARE_PACK/STATS',
  `ref_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `subsystem_id` bigint DEFAULT NULL,
  `scope_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER',
  `doc_id` bigint DEFAULT NULL,
  `content_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `indexed_at` datetime(3) DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kb_source` (`ref_type`,`ref_id`,`uid`),
  KEY `idx_kb_source_uid` (`uid`,`ref_type`),
  KEY `idx_kb_source_doc` (`doc_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_sync_job`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_sync_job` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `kind` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'INCR' COMMENT 'INCR/FULL/DOC',
  `state` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING/DONE/FAILED',
  `total` int NOT NULL DEFAULT '0',
  `done` int NOT NULL DEFAULT '0',
  `failed` int NOT NULL DEFAULT '0',
  `message` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `started_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_kb_job_uid` (`uid`,`started_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_kb_vector`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_kb_vector` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `chunk_id` bigint NOT NULL,
  `revision_id` bigint NOT NULL,
  `doc_id` bigint NOT NULL,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `scope_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `source_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `subject_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `embedding_model` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `dim` int NOT NULL,
  `vec_json` json NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbv_chunk_rev` (`chunk_id`,`revision_id`),
  KEY `idx_kbv_rev` (`revision_id`),
  KEY `idx_kbv_scope` (`scope_type`,`uid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_menu_node`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_menu_node` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `subsystem_id` bigint NOT NULL,
  `scope_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'SYSTEM',
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `parent_id` bigint DEFAULT NULL,
  `title` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `short_label` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `icon` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT 'Circle',
  `view_key` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `node_type` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PAGE',
  `hidden` tinyint(1) NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  `config_json` json DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_menu_sub_parent` (`subsystem_id`,`parent_id`),
  KEY `idx_menu_scope_owner` (`scope_type`,`uid`,`subsystem_id`,`parent_id`),
  KEY `idx_menu_uid_sub` (`uid`,`subsystem_id`),
  CONSTRAINT `fk_menu_sub` FOREIGN KEY (`subsystem_id`) REFERENCES `studio_subsystem` (`id`) ON DELETE CASCADE,
  CONSTRAINT `chk_menu_scope_uid` CHECK ((((`scope_type` = _utf8mb4'SYSTEM') and (`uid` is null)) or ((`scope_type` = _utf8mb4'USER') and (`uid` is not null))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_note`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_note` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `title` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `content_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_note_uid` (`uid`,`updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_note_question`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_note_question` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `note_id` bigint NOT NULL,
  `question_id` bigint NOT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_nq_note_q` (`note_id`,`question_id`),
  KEY `idx_nq_q` (`question_id`),
  CONSTRAINT `fk_nq_note` FOREIGN KEY (`note_id`) REFERENCES `studio_note` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_nq_question` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_practice_attempt`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_practice_attempt` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `question_id` bigint NOT NULL,
  `drill_view_id` bigint DEFAULT NULL,
  `scene` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'DRILL',
  `content_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `images_json` json DEFAULT NULL,
  `verdict` varchar(12) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'OK / WRONG / SKIP 四态中的三终态',
  `score` decimal(6,2) DEFAULT NULL,
  `ai_review_json` json DEFAULT NULL COMMENT 'AI复核结论仅存复现历史，不回写首刷档案',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_pa_uid_q` (`uid`,`question_id`),
  KEY `fk_pa_question` (`question_id`),
  CONSTRAINT `fk_pa_question` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_profile`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_profile` (
  `user_id` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `gender` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `birthday` date DEFAULT NULL,
  `phone` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `email` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `city` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `hometown` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `school` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `major` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `degree` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `grade` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `target_school` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `target_major` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `target_region` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `target_type` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `target_code` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `exam_name` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `exam_date` date DEFAULT NULL,
  `prep_start` date DEFAULT NULL,
  `exam_room` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `daily_goal_hours` decimal(4,1) DEFAULT NULL,
  `daily_goal_qs` int DEFAULT NULL,
  `subjects_json` json DEFAULT NULL,
  `extra_json` json DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_prompt_personal`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_prompt_personal` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '个人归属 uid',
  `slot_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '绑定的全局提示词槽位 key',
  `override_enabled` tinyint(1) NOT NULL DEFAULT '0' COMMENT '是否启用个人私有副本覆盖全局正文',
  `extra_instruction` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci COMMENT '个人偏好/风格补充（追加到生效 User 尾部）',
  `current_version_id` bigint DEFAULT NULL COMMENT '当前使用的个人版本 ID',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_prompt_personal_uid_slot` (`uid`,`slot_key`),
  KEY `idx_prompt_personal_uid` (`uid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户个人提示词配置';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_prompt_personal_version`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_prompt_personal_version` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `personal_id` bigint NOT NULL,
  `version_no` int NOT NULL,
  `content` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `user_template` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `variables_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `note` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_prompt_personal_ver` (`personal_id`,`version_no`),
  CONSTRAINT `fk_prompt_personal_version_owner` FOREIGN KEY (`personal_id`) REFERENCES `studio_prompt_personal` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户个人提示词私有副本版本';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_question`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_question` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `qid` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '全局唯一题号，如2009-1',
  `q_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'choice',
  `section` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `part` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `sub_no` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `chapter_name` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `book_name` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `subject_code` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '科目代码：408/math/db/english',
  `max_score` decimal(6,2) NOT NULL DEFAULT '1.00',
  `stem_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'Markdown题干（内嵌原卷HTML/SVG原样保留）',
  `opts_json` json DEFAULT NULL,
  `answer_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `analysis_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `figures_json` json DEFAULT NULL COMMENT '多图列表[{id,svg,url,caption,pos}]自由位置',
  `modules_json` json DEFAULT NULL COMMENT '题卡自定义模块值',
  `meta_json` json DEFAULT NULL COMMENT '非核心元数据收纳(yd/kpnote/pages等)',
  `source_note` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '' COMMENT '原卷出处次级小字备注，不作分类',
  `scope_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER',
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `qrev` bigint NOT NULL DEFAULT '1',
  `created_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_qid` (`qid`),
  KEY `idx_q_type` (`q_type`),
  KEY `idx_studio_question_scope_uid` (`scope_type`,`uid`),
  KEY `idx_question_subject_code` (`subject_code`),
  CONSTRAINT `chk_q_max_score_pos` CHECK ((`max_score` >= 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_question_tag`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_question_tag` (
  `question_id` bigint NOT NULL,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `tag_id` bigint NOT NULL,
  PRIMARY KEY (`uid`,`question_id`,`tag_id`),
  KEY `fk_qt_t` (`tag_id`),
  KEY `idx_qt_question_id` (`question_id`),
  CONSTRAINT `fk_qt_q` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_qt_t` FOREIGN KEY (`tag_id`) REFERENCES `studio_tag` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_question_user_meta`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_question_user_meta` (
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `question_id` bigint NOT NULL,
  `starred` tinyint(1) NOT NULL DEFAULT '0',
  `starred_at` datetime(3) DEFAULT NULL,
  `personal_note` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `chapter_override` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `in_pool` tinyint(1) NOT NULL DEFAULT '0' COMMENT '是否在错题池',
  `pool_manual_out` tinyint(1) NOT NULL DEFAULT '0' COMMENT '手动移出错题池覆盖',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`question_id`),
  KEY `fk_qum_q` (`question_id`),
  CONSTRAINT `fk_qum_q` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_report_file`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_report_file` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `title` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `kind` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'grading',
  `rel_path` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `scope_label` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `meta_json` json DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_rf_uid` (`uid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_share_pack`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_share_pack` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `pack_uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '本次发布唯一标识，对应资产目录 /uploads/shared/<pack_uid>/',
  `author_uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `title` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `description` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `labels_json` json DEFAULT NULL COMMENT '包级标签（仅用于市场展示/筛选，不自动改写本地题目分类）',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PUBLISHED' COMMENT 'PUBLISHED / WITHDRAWN',
  `item_count` int NOT NULL DEFAULT '0',
  `approved_optional_json` json DEFAULT NULL COMMENT '发布者显式确认公开的选填来源字段',
  `published_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `withdrawn_at` datetime(3) DEFAULT NULL,
  `republished_at` datetime(3) DEFAULT NULL COMMENT '最近一次原样重新上架时间（撤回后重新发布）',
  `archived_at` datetime(3) DEFAULT NULL COMMENT '作者归档（不再显示）时间，仅已撤回包可归档',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_share_pack_uid` (`pack_uid`),
  KEY `idx_share_pack_market` (`status`,`published_at`),
  KEY `idx_share_pack_author` (`author_uid`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='共享包（一次发布一个不可变包，含任意题量）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_share_pack_import`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_share_pack_import` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '引入接收方',
  `pack_id` bigint NOT NULL,
  `local_bank_id` bigint DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_share_pack_import_target` (`uid`,`pack_id`,`local_bank_id`),
  KEY `idx_share_pack_import_pack_user` (`pack_id`,`uid`),
  KEY `fk_spimp_local_bank` (`local_bank_id`),
  CONSTRAINT `fk_spimp_local_bank` FOREIGN KEY (`local_bank_id`) REFERENCES `studio_bank` (`id`) ON DELETE SET NULL,
  CONSTRAINT `fk_spimp_pack` FOREIGN KEY (`pack_id`) REFERENCES `studio_share_pack` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='包引入记录（仅做同目标幂等及撤回后已引入者资产授权）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_share_pack_import_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_share_pack_import_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `import_id` bigint NOT NULL,
  `pack_item_id` bigint NOT NULL,
  `question_id` bigint NOT NULL COMMENT '复制生成的本地题目 id，不修改内容',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_share_pack_import_item` (`import_id`,`pack_item_id`),
  KEY `idx_share_pack_import_item_q` (`question_id`),
  KEY `fk_spii_pack_item` (`pack_item_id`),
  CONSTRAINT `fk_spii_import` FOREIGN KEY (`import_id`) REFERENCES `studio_share_pack_import` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_spii_pack_item` FOREIGN KEY (`pack_item_id`) REFERENCES `studio_share_pack_item` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_spii_question` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='包内单项引入映射（用于幂等与删除后恢复，不做版本升级）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_share_pack_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_share_pack_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `pack_id` bigint NOT NULL,
  `sort_order` int NOT NULL,
  `subject_name` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `subject_tag_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'info',
  `q_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `content_hash` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `body_json` json NOT NULL,
  `tags_json` json DEFAULT NULL COMMENT '题目标签快照 [{name, categoryName, categoryColor}]，不含作者本地标签id',
  `asset_manifest_json` json DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_share_pack_item_pack` (`pack_id`,`sort_order`,`id`),
  KEY `idx_share_pack_item_content_hash` (`content_hash`),
  CONSTRAINT `fk_spi_pack` FOREIGN KEY (`pack_id`) REFERENCES `studio_share_pack` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='共享包内有序题目快照（不含作者学习数据）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_study_session`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_study_session` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `view_id` bigint DEFAULT NULL,
  `title` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `kind` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'STUDY' COMMENT 'FIRST 首刷批次 / STUDY 研习批次 / REDO 历史重刷批次',
  `status` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'IN_PROGRESS' COMMENT 'IN_PROGRESS / GRADED',
  `sealed` tinyint(1) NOT NULL DEFAULT '0' COMMENT '1=封存只读快照',
  `round_no` int NOT NULL DEFAULT '1',
  `total_score` decimal(7,2) NOT NULL DEFAULT '0.00',
  `max_score` decimal(7,2) NOT NULL DEFAULT '0.00',
  `graded_count` int NOT NULL DEFAULT '0',
  `item_count` int NOT NULL DEFAULT '0',
  `pdf_url` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `started_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `submitted_at` datetime(3) DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_ss_uid_view` (`uid`,`view_id`),
  KEY `idx_ss_uid_kind` (`uid`,`kind`,`sealed`),
  KEY `fk_ss_view` (`view_id`),
  CONSTRAINT `fk_ss_view` FOREIGN KEY (`view_id`) REFERENCES `studio_view_def` (`id`) ON DELETE SET NULL,
  CONSTRAINT `chk_ss_core_bounds` CHECK (((`total_score` >= 0) and (`max_score` >= 0) and (`graded_count` >= 0) and (`item_count` >= 0) and (`graded_count` <= `item_count`) and (`total_score` <= `max_score`)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_study_session_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_study_session_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `session_id` bigint NOT NULL,
  `question_id` bigint NOT NULL,
  `seq_no` int NOT NULL,
  `label` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `max_score` decimal(6,2) DEFAULT NULL,
  `user_answer` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `user_ans_html` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `got_score` decimal(6,2) DEFAULT NULL,
  `is_ok` tinyint(1) NOT NULL DEFAULT '0',
  `note_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `solution_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `review_json` json DEFAULT NULL,
  `loss_json` json DEFAULT NULL,
  `qid_text` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `q_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `sub_no` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `stem_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `opts_json` json DEFAULT NULL,
  `answer_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `judged_at` datetime(3) DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ssi_session_q` (`session_id`,`question_id`),
  KEY `idx_ssi_session_seq` (`session_id`,`seq_no`),
  CONSTRAINT `fk_ssi_session` FOREIGN KEY (`session_id`) REFERENCES `studio_study_session` (`id`) ON DELETE CASCADE,
  CONSTRAINT `chk_ssi_score_bounds` CHECK ((((`max_score` is null) or (`max_score` >= 0)) and ((`got_score` is null) or (`got_score` >= 0)) and ((`got_score` is null) or (`max_score` is null) or (`got_score` <= `max_score`))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_study_time_log`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_study_time_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `question_id` bigint DEFAULT NULL,
  `seconds` int NOT NULL,
  `source` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT 'manual',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_stl_uid_time` (`uid`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_subsystem`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_subsystem` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `parent_id` bigint DEFAULT NULL,
  `code` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `short_name` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `icon` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT 'Folder',
  `color` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '#224D48',
  `descr` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `visibility` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PUBLIC',
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'ACTIVE',
  `sort_order` int NOT NULL DEFAULT '0',
  `settings_json` json DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `deletable` tinyint(1) NOT NULL DEFAULT '1',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sub_code` (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_sys_file`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_sys_file` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `original_name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `rel_path` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `mime` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `size_bytes` bigint NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_file_path` (`rel_path`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_sys_permission`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_sys_permission` (
  `code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `label` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `grp` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `descr` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `detail` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  PRIMARY KEY (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_sys_role`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_sys_role` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `code` varchar(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `descr` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `builtin` tinyint(1) NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_role_code` (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_sys_role_permission`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_sys_role_permission` (
  `role_id` bigint NOT NULL,
  `permission_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  PRIMARY KEY (`role_id`,`permission_code`),
  KEY `fk_rp_permission` (`permission_code`),
  CONSTRAINT `fk_rp_permission` FOREIGN KEY (`permission_code`) REFERENCES `studio_sys_permission` (`code`) ON DELETE CASCADE,
  CONSTRAINT `fk_rp_role` FOREIGN KEY (`role_id`) REFERENCES `studio_sys_role` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_sys_setting`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_sys_setting` (
  `setting_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '参数键，如 account.cancel.cooling-days',
  `setting_value` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '参数值（统一按字符串存储，读取方自行解析）',
  `updated_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '最后一次修改人 uid',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`setting_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='系统级可配置参数（管理员在系统治理中维护）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_sys_user`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_sys_user` (
  `id` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '用户ID(UUID/雪花)',
  `username` varchar(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `password_hash` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `display_name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `avatar_url` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `email` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'ACTIVE',
  `must_change` tinyint(1) NOT NULL DEFAULT '0',
  `failed_count` int NOT NULL DEFAULT '0',
  `locked_until` datetime(3) DEFAULT NULL,
  `last_login_at` datetime(3) DEFAULT NULL,
  `session_epoch` int NOT NULL DEFAULT '0' COMMENT '会话纪元：踢下线/改密等+1，旧会话下一次请求即失效（跨实例）',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `cancel_requested_at` datetime(3) DEFAULT NULL COMMENT '自助申请注销的时间',
  `cancel_effective_at` datetime(3) DEFAULT NULL COMMENT '注销生效时间，到期后被彻底清理',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_username` (`username`),
  KEY `idx_user_cancel_effective` (`cancel_effective_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_sys_user_role`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_sys_user_role` (
  `user_id` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `role_id` bigint NOT NULL,
  PRIMARY KEY (`user_id`,`role_id`),
  KEY `fk_ur_role` (`role_id`),
  CONSTRAINT `fk_ur_role` FOREIGN KEY (`role_id`) REFERENCES `studio_sys_role` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_ur_user` FOREIGN KEY (`user_id`) REFERENCES `studio_sys_user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_tag`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_tag` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `category_id` bigint NOT NULL,
  `name` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_tag_cat_name` (`category_id`,`name`),
  KEY `idx_tag_uid` (`uid`,`category_id`),
  CONSTRAINT `fk_tag_cat` FOREIGN KEY (`category_id`) REFERENCES `studio_tag_category` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_tag_category`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_tag_category` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `color` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '#224D48',
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_tc_uid_name` (`uid`,`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_tutor_batch`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_tutor_batch` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `scope` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER',
  `state` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'RUNNING',
  `total_count` int NOT NULL DEFAULT '0',
  `done_count` int NOT NULL DEFAULT '0',
  `success_count` int NOT NULL DEFAULT '0',
  `failed_count` int NOT NULL DEFAULT '0',
  `skipped_count` int NOT NULL DEFAULT '0',
  `cancel_requested` tinyint(1) NOT NULL DEFAULT '0',
  `lease_owner` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '批次执行租约令牌',
  `lease_until` datetime(3) DEFAULT NULL COMMENT '批次执行租约到期时间',
  `heartbeat_at` datetime(3) DEFAULT NULL COMMENT '批次执行最近心跳时间',
  `feedback` varchar(1200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `detail_json` json DEFAULT NULL,
  `started_at` datetime(3) DEFAULT NULL,
  `finished_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_tutor_batch_uid` (`uid`,`id`),
  KEY `idx_tutor_batch_state` (`state`),
  KEY `idx_tutor_batch_lease` (`state`,`lease_until`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_tutor_doc`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_tutor_doc` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `question_id` bigint NOT NULL,
  `version_no` int NOT NULL,
  `scope` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER',
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `run_id` bigint DEFAULT NULL,
  `label` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `model` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `doc_json` json NOT NULL,
  `is_active` tinyint(1) NOT NULL DEFAULT '0',
  `created_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_tutor_ver` (`question_id`,`scope`,`uid`,`version_no`),
  KEY `idx_tutor_lookup` (`question_id`,`scope`,`uid`,`is_active`),
  KEY `fk_tdoc_run` (`run_id`),
  CONSTRAINT `fk_tdoc_question` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_tdoc_run` FOREIGN KEY (`run_id`) REFERENCES `studio_tutor_run` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_tutor_run`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_tutor_run` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `question_id` bigint NOT NULL,
  `batch_id` bigint DEFAULT NULL,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `scope` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER',
  `model` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `provider_id` bigint DEFAULT NULL,
  `state` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'RUNNING',
  `feedback` varchar(1200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `plan_json` json DEFAULT NULL,
  `facts_json` json DEFAULT NULL,
  `derived_json` json DEFAULT NULL,
  `draft_blocks_json` json DEFAULT NULL,
  `vision_used` tinyint(1) NOT NULL DEFAULT '0',
  `doc_version_id` bigint DEFAULT NULL,
  `current_step` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `error_msg` varchar(1500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `cancel_requested` tinyint(1) NOT NULL DEFAULT '0',
  `lease_owner` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '精讲执行租约令牌（每次启动/重试唯一）',
  `lease_until` datetime(3) DEFAULT NULL COMMENT '精讲执行租约到期时间',
  `heartbeat_at` datetime(3) DEFAULT NULL COMMENT '精讲执行最近心跳时间',
  `started_at` datetime(3) DEFAULT NULL,
  `finished_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_tutor_run_q` (`question_id`,`uid`),
  KEY `idx_tutor_run_state` (`state`),
  KEY `idx_tutor_run_batch` (`batch_id`),
  KEY `idx_tutor_run_lease` (`state`,`lease_until`),
  CONSTRAINT `fk_trun_question` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_tutor_step`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_tutor_step` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `run_id` bigint NOT NULL,
  `step_key` varchar(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `title` varchar(140) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `step_order` int NOT NULL,
  `state` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING',
  `prompt_text` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `input_prompt` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `output_text` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `raw_output_text` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `finish_reason` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `model` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `reasoning_text` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `error_msg` varchar(1500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `retry_count` int NOT NULL DEFAULT '0',
  `started_at` datetime(3) DEFAULT NULL,
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_tutor_step` (`run_id`,`step_key`),
  KEY `idx_tutor_step_run` (`run_id`,`step_order`),
  CONSTRAINT `fk_tstep_run` FOREIGN KEY (`run_id`) REFERENCES `studio_tutor_run` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_undo_batch`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_undo_batch` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `batch_code` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `action_type` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'EXECUTED' COMMENT 'PREVIEW / EXECUTED / UNDONE',
  `summary` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '',
  `impact_json` json DEFAULT NULL,
  `snapshot_json` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  `expires_at` datetime(3) DEFAULT NULL,
  `undone_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_undo_code` (`batch_code`),
  KEY `idx_undo_uid_status` (`uid`,`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_user_space_pref`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_user_space_pref` (
  `uid` varchar(32) NOT NULL,
  `subsystem_id` bigint NOT NULL,
  `hidden` tinyint(1) NOT NULL DEFAULT '1',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`subsystem_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_user_subject`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_user_subject` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '科目归属用户',
  `code` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '该用户命名空间内的科目代码，与 studio_question.subject_code / 个人空间 env.scope 对应',
  `name` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '科目显示名称（本人内唯一）',
  `tag_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'info' COMMENT 'info/success/warning/error',
  `sort_order` int NOT NULL DEFAULT '100',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_user_subject_uid_code` (`uid`,`code`),
  UNIQUE KEY `uk_user_subject_uid_name` (`uid`,`name`),
  KEY `idx_user_subject_uid_sort` (`uid`,`sort_order`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='我的科目（每用户独立命名空间）';
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_view_def`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_view_def` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `view_key` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `icon` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT 'LayoutGrid',
  `renderer` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'mounted',
  `kind` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'MOUNT',
  `subsystem_id` bigint DEFAULT NULL,
  `group_id` bigint DEFAULT NULL,
  `config_json` json DEFAULT NULL,
  `enabled` tinyint(1) NOT NULL DEFAULT '1',
  `sort_order` int NOT NULL DEFAULT '0',
  `created_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `scope_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER',
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_view_key` (`view_key`),
  KEY `idx_view_scope_uid` (`scope_type`,`uid`),
  KEY `idx_vd_group_id` (`group_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_view_group`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_view_group` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(60) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `color` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT '#224D48',
  `collapsed` tinyint(1) NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `scope_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER',
  PRIMARY KEY (`id`),
  KEY `idx_vg_uid` (`uid`),
  KEY `idx_view_group_scope_uid` (`scope_type`,`uid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_view_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_view_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `view_id` bigint NOT NULL,
  `question_id` bigint NOT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  `item_no` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '视图内自定义题号显示（可空）',
  `max_score` decimal(6,2) DEFAULT NULL COMMENT '视图内满分覆盖（NULL 取题目默认满分）',
  `source_bank_id` bigint DEFAULT NULL COMMENT '最近一次导入/同步来源题库（仅记录，不联动）',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_vi_view_q` (`view_id`,`question_id`),
  KEY `idx_vi_view_sort` (`view_id`,`sort_order`),
  KEY `idx_vi_q` (`question_id`),
  CONSTRAINT `fk_vi_question` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_vi_view` FOREIGN KEY (`view_id`) REFERENCES `studio_view_def` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_view_source`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_view_source` (
  `view_id` bigint NOT NULL,
  `bank_id` bigint NOT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`view_id`,`bank_id`),
  KEY `idx_vs_bank` (`bank_id`),
  CONSTRAINT `fk_vs_bank` FOREIGN KEY (`bank_id`) REFERENCES `studio_bank` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_vs_view` FOREIGN KEY (`view_id`) REFERENCES `studio_view_def` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;
DROP TABLE IF EXISTS `studio_wrong_pool_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `studio_wrong_pool_item` (
  `uid` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `question_id` bigint NOT NULL,
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'IN',
  `source` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'MANUAL',
  `wrong_count` int NOT NULL DEFAULT '0',
  `last_wrong_at` datetime(3) DEFAULT NULL,
  `last_attempt_id` bigint DEFAULT NULL,
  `added_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`question_id`),
  KEY `idx_wrong_pool_uid_status` (`uid`,`status`,`question_id`),
  KEY `idx_wrong_pool_q` (`question_id`),
  CONSTRAINT `fk_wrong_pool_q` FOREIGN KEY (`question_id`) REFERENCES `studio_question` (`id`) ON DELETE CASCADE,
  CONSTRAINT `chk_wrong_pool_status` CHECK ((`status` in (_utf8mb4'IN',_utf8mb4'OUT')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='错题池成员表（唯一事实来源）';
/*!40101 SET character_set_client = @saved_cs_client */;
/*!40103 SET TIME_ZONE=@OLD_TIME_ZONE */;

/*!40101 SET SQL_MODE=@OLD_SQL_MODE */;
/*!40014 SET FOREIGN_KEY_CHECKS=@OLD_FOREIGN_KEY_CHECKS */;
/*!40014 SET UNIQUE_CHECKS=@OLD_UNIQUE_CHECKS */;
/*!40101 SET CHARACTER_SET_CLIENT=@OLD_CHARACTER_SET_CLIENT */;
/*!40101 SET CHARACTER_SET_RESULTS=@OLD_CHARACTER_SET_RESULTS */;
/*!40101 SET COLLATION_CONNECTION=@OLD_COLLATION_CONNECTION */;
/*!40111 SET SQL_NOTES=@OLD_SQL_NOTES */;



-- ----------------------------
-- 知识库多用户协同（V93）：共享授权 + 公共知识发布审核
-- ----------------------------
DROP TABLE IF EXISTS `studio_kb_share`;
CREATE TABLE `studio_kb_share` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `doc_id` bigint NOT NULL COMMENT '被共享的知识文档 id',
  `grantee_type` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'USER=指定用户 / ROLE=指定角色',
  `grantee_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'USER 时为用户 id；ROLE 时为角色 code',
  `permission` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'READ' COMMENT 'READ=只读 / WRITE=可编辑与重建',
  `created_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kb_share` (`doc_id`,`grantee_type`,`grantee_id`),
  KEY `idx_kb_share_grantee` (`grantee_type`,`grantee_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='知识文档共享授权（细粒度多用户协同）';

DROP TABLE IF EXISTS `studio_kb_publish_request`;
CREATE TABLE `studio_kb_publish_request` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `doc_id` bigint NOT NULL COMMENT '申请公开的文档 id',
  `requested_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '申请人 uid',
  `note` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '申请说明',
  `state` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / APPROVED / REJECTED',
  `reviewed_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `review_note` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `reviewed_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_kb_publish_doc` (`doc_id`),
  KEY `idx_kb_publish_state` (`state`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='公共知识发布审核申请';


-- ----------------------------
-- AI 全维度灰度版本（V94，切片 21）：模型 / Embedding / 检索策略 / 能力 Schema
-- ----------------------------
DROP TABLE IF EXISTS `studio_ai_rollout_version`;
CREATE TABLE `studio_ai_rollout_version` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `dimension` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'MODEL / EMBEDDING / RETRIEVAL / CAPABILITY_SCHEMA',
  `version_key` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '维度内唯一版本 key',
  `title` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `config_json` json DEFAULT NULL COMMENT '版本配置（模型名/providerName、embedding model、RRF 参数、Schema 严格度等）',
  `note` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `created_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ai_rollout_dim_key` (`dimension`,`version_key`),
  KEY `idx_ai_rollout_dimension` (`dimension`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 灰度版本定义（独立版本、只切指针不删历史）';

INSERT IGNORE INTO `studio_ai_rollout_version`(`dimension`,`version_key`,`title`,`config_json`,`note`,`created_by`) VALUES
('MODEL','default','跟随用户当前激活模型',JSON_OBJECT(),'默认版本：使用用户自己的激活 provider 与模型','system'),
('MODEL','deepseek-flash','DeepSeek 官方 · deepseek-flash',JSON_OBJECT('providerName','DeepSeek 官方','model','deepseek-flash'),'需用户已配置同名提供商','system'),
('MODEL','doubao-seed-2-1-pro-260915','火山方舟（豆包 Doubao）',JSON_OBJECT('providerName','火山方舟（豆包 Doubao）','model','doubao-seed-2-1-pro-260915'),'需用户已配置同名提供商','system'),
('EMBEDDING','bge-m3','BGE-M3（1024 维语义向量）',JSON_OBJECT('model','bge-m3','provider','bge-m3','dim',1024),'生产默认语义向量模型','system'),
('EMBEDDING','local-hash-1024-v1','本地哈希 1024 维（同维灰度候选）',JSON_OBJECT('model','local-hash-1024-v1','provider','hash','dim',1024),'与 1024 维索引同维，可用于无外发灰度测试','system'),
('RETRIEVAL','hybrid-rrf-v1','混合检索 RRF v1（等权）',JSON_OBJECT('mode','hybrid','rrfK',60,'lexicalWeight',1.0,'semanticWeight',1.0,'candidateMultiplier',3),'默认策略','system'),
('RETRIEVAL','weighted-rrf-v2','加权 RRF v2（语义优先）',JSON_OBJECT('mode','hybrid','rrfK',40,'lexicalWeight',0.6,'semanticWeight',1.4,'candidateMultiplier',4),'候选放大 4 倍、语义权重更高','system'),
('CAPABILITY_SCHEMA','capability-schema-v2','能力 Schema v2（默认）',JSON_OBJECT('closedByDefault',FALSE,'rejectEmptyRequired',FALSE,'rejectDangerousKeys',FALSE,'maxDepth',32),'现有校验规则','system'),
('CAPABILITY_SCHEMA','capability-schema-v3','能力 Schema v3（严格）',JSON_OBJECT('closedByDefault',TRUE,'rejectEmptyRequired',TRUE,'rejectDangerousKeys',TRUE,'maxDepth',8),'默认禁止未声明字段，拒绝空必填/危险键/过深嵌套','system');


-- ----------------------------
-- Flyway 基线记录（对应 V94 快照；后续 V95+ 迁移会在此之后继续执行）
-- ----------------------------
INSERT INTO `studio_flyway_schema_history`
  (`installed_rank`, `version`, `description`, `type`, `script`, `checksum`, `installed_by`, `installed_on`, `execution_time`, `success`)
VALUES
  (1, '94', '<< Flyway Baseline >>', 'BASELINE', '<< Flyway Baseline >>', NULL, 'kaoyan', CURRENT_TIMESTAMP, 0, 1);
