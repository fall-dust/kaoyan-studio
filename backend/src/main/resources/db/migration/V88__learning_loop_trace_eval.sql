-- ============================================================================
-- V88__learning_loop_trace_eval.sql
-- 切片 4：学习闭环与内容生产（方案 §10.2–§10.6、§14.2、§17.2）。
--   A. studio_ai_mastery_state：证据化知识点学习状态（程序计算掌握度与状态，
--      证据不足标 INSUFFICIENT 且 mastery_score 为 NULL；证据链 JSON 回链具体作答/
--      题目；version / prev_mastery_score / last_review_at 支持随新证据更新与周期复评）。
--   B. studio_ai_study_plan / studio_ai_study_plan_item：经用户确认生效的学习计划
--      与练习推荐；每条推荐保存「为什么推荐」与具体证据引用，plan_id 外键 ON DELETE
--      CASCADE，注销清理仍按服务层顺序先子后父。
--   C. studio_ai_grade_trace：判卷追踪记录（模型、提示词槽位/版本、题目快照 hash、
--      模型识别内容与原始 score、程序最终分 final_score、自检一致性、outcome）。
--      模型 score 只作 ai_raw_score 存档，绝不作为客观题最终分。
--   D. studio_ai_eval_run：离线评测批次与指标（实测值与 NOT_MEASURED 显式区分，
--      安全指标 0 目标写进 metrics_json）。
-- 幂等：由 Flyway 版本记录保证本脚本只执行一次；新表用 CREATE TABLE IF NOT EXISTS。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- A. 知识点学习状态（可更新、非永久标签）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_ai_mastery_state` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `kp_key` varchar(160) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '知识点键：subject_code:chapter_name（空章节归入综合）',
  `subject_code` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `chapter_name` varchar(120) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `attempts` int NOT NULL DEFAULT '0' COMMENT '已判分作答次数',
  `question_count` int NOT NULL DEFAULT '0' COMMENT '涉及去重题目数',
  `correct_cnt` int NOT NULL DEFAULT '0',
  `avg_score_ratio` decimal(6,4) DEFAULT NULL COMMENT '观测平均得分率（仅描述，不作掌握度）',
  `mastery_score` decimal(6,2) DEFAULT NULL COMMENT '程序掌握度 0-100；证据不足为 NULL',
  `prev_mastery_score` decimal(6,2) DEFAULT NULL COMMENT '上一次重算/复评的掌握度',
  `status` varchar(20) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'INSUFFICIENT' COMMENT 'INSUFFICIENT/WEAK/STEADY/MASTERED',
  `confidence` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'LOW' COMMENT 'LOW/MEDIUM/HIGH',
  `evidence_json` json DEFAULT NULL COMMENT '证据链：[{questionId,sessionId,itemId,got,max,isOk,judgedAt,qType,stemBrief}]',
  `ai_summary` text COLLATE utf8mb4_unicode_ci COMMENT 'AI 诊断解释（引用经程序核验，不覆盖程序掌握度）',
  `ai_summary_at` datetime(3) DEFAULT NULL,
  `version` bigint NOT NULL DEFAULT '1',
  `last_review_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_mastery_uid_kp` (`uid`,`kp_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='证据化知识点学习状态（程序计算、随新证据更新）';

-- ---------------------------------------------------------------------------
-- B1. 学习计划主表
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_ai_study_plan` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `run_id` bigint DEFAULT NULL COMMENT '来源 AI 运行 id（确认重放按 run_id 幂等复用）',
  `title` varchar(200) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `goal` varchar(500) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `state` varchar(20) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/SUPERSEDED/COMPLETED/CANCELLED',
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

-- ---------------------------------------------------------------------------
-- B2. 计划练习项（每条带推荐理由与证据）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_ai_study_plan_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `plan_id` bigint NOT NULL,
  `question_id` bigint NOT NULL,
  `kp_key` varchar(160) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `reason` varchar(500) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '' COMMENT '为什么推荐（引用真实观测指标）',
  `evidence_json` json DEFAULT NULL COMMENT '使用了哪些证据（questionIds/itemIds/指标）',
  `priority` int NOT NULL DEFAULT '0',
  `status` varchar(20) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/DONE/SKIPPED',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_plan_item_q` (`plan_id`,`question_id`),
  KEY `idx_plan_item_kp` (`kp_key`),
  CONSTRAINT `fk_plan_item_plan` FOREIGN KEY (`plan_id`) REFERENCES `studio_ai_study_plan` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='学习计划练习推荐项（含理由与证据链）';

-- ---------------------------------------------------------------------------
-- C. 判卷追踪记录
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_ai_grade_trace` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `trace_id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `question_id` bigint NOT NULL,
  `session_id` bigint DEFAULT NULL,
  `question_qrev` bigint NOT NULL DEFAULT '1',
  `question_snapshot_hash` char(64) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '题目版本/题干/官方答案/满分快照 SHA-256',
  `grading_kind` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'CHOICE_TEXT/CHOICE_IMAGE/FILL_TEXT/FILL_IMAGE/SUBJECTIVE/MANUAL',
  `model` varchar(120) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `provider` varchar(120) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `prompt_slot` varchar(80) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `prompt_version_id` bigint DEFAULT NULL,
  `temperature` decimal(4,2) NOT NULL DEFAULT '0.00',
  `knowledge_used` tinyint(1) NOT NULL DEFAULT '0',
  `max_score` decimal(6,2) DEFAULT NULL,
  `ai_recognized` varchar(500) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `ai_raw_score` decimal(6,2) DEFAULT NULL COMMENT '模型返回原始分（仅存档比对，不作客观题分数）',
  `final_score` decimal(6,2) DEFAULT NULL COMMENT '最终分（程序判分或核验后主观分）；未记分为 NULL',
  `score_source` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `consistency` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'SINGLE' COMMENT 'SINGLE/CONSISTENT/DIVERGENT/NOT_APPLICABLE',
  `check_scores_json` json DEFAULT NULL,
  `outcome` varchar(20) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'SCORED/ERROR',
  `error_msg` varchar(500) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_gtrace_uid_q` (`uid`,`question_id`,`id`),
  KEY `idx_gtrace_session` (`session_id`),
  KEY `idx_gtrace_trace` (`trace_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='判卷追踪：模型/提示词/题目快照/程序判分一致性';

-- ---------------------------------------------------------------------------
-- D. 离线评测批次
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_ai_eval_run` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `kind` varchar(48) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'OBJECTIVE_GRADING/CAPABILITY_SAFETY 等',
  `state` varchar(20) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'COMPLETED',
  `total_cases` int NOT NULL DEFAULT '0',
  `passed_cases` int NOT NULL DEFAULT '0',
  `metrics_json` json DEFAULT NULL COMMENT '指标结果（实测值或 NOT_MEASURED，安全指标须为 0）',
  `cases_json` json DEFAULT NULL COMMENT '用例输入摘要与实测输出',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_eval_uid_kind` (`uid`,`kind`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 离线评测运行记录';
