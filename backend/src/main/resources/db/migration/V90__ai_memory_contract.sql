-- ============================================================================
-- V90__ai_memory_contract.sql
-- 切片 13：记忆合同扩展（方案 §6.3 记忆合同、§19 第 4/7 条、验收用例 11）。
-- 在既有 studio_ai_memory 上扩展，不另建平行记忆库（§17.1 必须复用）：
--   A. memory_type：PREF / PROFILE / LEARNING_STATE / EPISODE_SUMMARY
--      （原 kind = PREF/FACT/SUMMARY/MISTAKE 保留为兼容列，由服务层同步写入）
--   B. 来源证据：source_type / source_id / source_revision
--   C. 质量与生命周期：confidence / status(CANDIDATE|CONFIRMED|INVALID) / superseded_by
--   D. 用途与敏感级别：purpose_mask（按 gateway purpose 白名单注入）/ sensitivity / expires_at
--   E. 去重与来源方：content_hash（sha256(content.trim())）/ created_by(USER|AUTO|IMPORTED)
--   F. 失效留痕：invalidated_at / invalid_reason（FORGOTTEN|SUPERSEDED|DERIVED_OF_FORGOTTEN）
-- 历史数据处理：既有行按 kind 映射 memory_type，回填 content_hash 与基线状态
-- CONFIRMED（此前全部参与注入），created_by 标 IMPORTED（旧行没有真实来源证据，
-- 不伪称 USER 明确写入）。purpose_mask 默认覆盖 CHAT/TUTOR/GRADE/DAILY/PLAN，
-- 与旧行为「所有场景都注入」等价。
-- 幂等：由 Flyway 版本记录保证本脚本只执行一次；无新增表，注销清理仍按 uid 删除
-- studio_ai_memory 全部行（含失效行），不新增清理清单。
-- ============================================================================

ALTER TABLE `studio_ai_memory`
  ADD COLUMN `memory_type` varchar(20) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PROFILE'
    COMMENT 'PREF/PROFILE/LEARNING_STATE/EPISODE_SUMMARY' AFTER `kind`,
  ADD COLUMN `source_type` varchar(24) COLLATE utf8mb4_unicode_ci DEFAULT NULL
    COMMENT 'USER_DECLARED/AUTO_EXTRACTED/ANSWER_EVIDENCE/SESSION_SUMMARY/TUTOR/GRADE' AFTER `source_session_id`,
  ADD COLUMN `source_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL
    COMMENT '来源对象 id（题目/作答/精讲运行/会话等）' AFTER `source_type`,
  ADD COLUMN `source_revision` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL
    COMMENT '来源版本或内容哈希，便于回链证据' AFTER `source_id`,
  ADD COLUMN `confidence` smallint NOT NULL DEFAULT '50'
    COMMENT '0-100 置信度：候选低、用户明确写入高' AFTER `source_revision`,
  ADD COLUMN `status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'CONFIRMED'
    COMMENT 'CANDIDATE/CONFIRMED/INVALID' AFTER `confidence`,
  ADD COLUMN `superseded_by` bigint DEFAULT NULL
    COMMENT '被哪条新记忆替代（保留谱系，旧行不再注入）' AFTER `status`,
  ADD COLUMN `purpose_mask` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'CHAT,TUTOR,GRADE,DAILY,PLAN'
    COMMENT '允许用于哪些 gateway purpose，逗号分隔，FIND_IN_SET 过滤' AFTER `superseded_by`,
  ADD COLUMN `sensitivity` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'SENSITIVE'
    COMMENT 'PUBLIC/PRIVATE/SENSITIVE，私有内容默认不外发' AFTER `purpose_mask`,
  ADD COLUMN `expires_at` datetime(3) DEFAULT NULL
    COMMENT '生命周期结束时间；NULL=长期有效' AFTER `sensitivity`,
  ADD COLUMN `content_hash` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL
    COMMENT 'sha256(content.trim())，同一用户同一内容的精确去重键' AFTER `expires_at`,
  ADD COLUMN `created_by` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER'
    COMMENT 'USER/AUTO/IMPORTED' AFTER `content_hash`,
  ADD COLUMN `invalidated_at` datetime(3) DEFAULT NULL
    COMMENT '失效时间（遗忘/被替代/派生来源已遗忘）' AFTER `created_by`,
  ADD COLUMN `invalid_reason` varchar(24) COLLATE utf8mb4_unicode_ci DEFAULT NULL
    COMMENT 'FORGOTTEN/SUPERSEDED/DERIVED_OF_FORGOTTEN' AFTER `invalidated_at`,
  ADD KEY `idx_aim_uid_status` (`uid`,`status`,`memory_type`),
  ADD KEY `idx_aim_uid_hash` (`uid`,`content_hash`),
  ADD KEY `idx_aim_source` (`uid`,`source_type`,`source_id`);

-- 历史行回填：类型映射 + 内容哈希 + 基线状态。
-- 旧 kind 与 memory_type 的对应关系由服务层继续双写，保证旧前端仍能读 kind。
UPDATE `studio_ai_memory`
SET `memory_type` = CASE `kind`
      WHEN 'PREF' THEN 'PREF'
      WHEN 'MISTAKE' THEN 'LEARNING_STATE'
      WHEN 'SUMMARY' THEN 'EPISODE_SUMMARY'
      ELSE 'PROFILE'
    END,
    `content_hash` = SHA2(`content`, 256),
    `created_by` = 'IMPORTED',
    `status` = 'CONFIRMED';

-- 历史同内容重复行收敛：同一用户同一 content_hash 只保留最早一条参与注入，
-- 其余置 INVALID 并指向保留行（保留谱系，不物理删除）。此后服务层按
-- content_hash 精确去重，不再产生新的重复行。
UPDATE `studio_ai_memory` m
JOIN (
  SELECT `uid`, `content_hash`, MIN(`id`) AS keep_id
  FROM `studio_ai_memory`
  WHERE `content_hash` IS NOT NULL
  GROUP BY `uid`, `content_hash`
  HAVING COUNT(*) > 1
) d ON d.`uid` = m.`uid` AND d.`content_hash` = m.`content_hash`
SET m.`status` = 'INVALID',
    m.`invalid_reason` = 'SUPERSEDED',
    m.`superseded_by` = d.keep_id,
    m.`invalidated_at` = NOW(3)
WHERE m.`id` <> d.keep_id;
