-- ============================================================================
-- V91__ai_trace_usage_retrieval.sql
-- 切片 15：全链路 trace 补全（方案 §14.1 第 1-2、5-6 条）。
-- 目标：一次运行可以按 traceId / runId 还原「用了什么上下文、花了多少钱、重试了几次、
-- 依据是否降级、引用了哪些文档版本」。
-- 落点：只扩展既有模型调用台账 studio_ai_model_call_ledger（§17.1 必须复用，不另建平行表）。
--   A. 用量：prompt_tokens / completion_tokens / total_tokens（提供商实报，缺失即为空，不猜）
--   B. 成本：cost_micros（微元，1 元 = 1000000 微元）+ cost_status
--      （PRICED 已按定价换算 / UNPRICED 有定价表但缺该模型价格 / NO_USAGE 提供商未给用量）
--   C. 重试：retry_count（本次调用前已发生的重试次数，非 0 即说明发生过限流或抖动重试）
--   D. 检索与引用：retrieval_id / retrieval_degraded / retrieval_reason / citation_count /
--      citation_refs / active_revision（由运行侧回填，指向 studio_kb_retrieval(_item)）
-- 历史数据处理：全部新列可空或带默认值，历史行原样保留，cost_status 落 NO_USAGE、
-- retry_count 落 0，不伪造成本与用量。
-- 幂等：由 Flyway 版本记录保证本脚本只执行一次（MySQL 8.0 不支持 ADD COLUMN IF NOT EXISTS，
-- 与 V86-V90 保持一致，用普通 ALTER）。
-- ============================================================================

ALTER TABLE `studio_ai_model_call_ledger`
  ADD COLUMN `prompt_tokens` int DEFAULT NULL
    COMMENT '输入 token（提供商实报；缺失即为空，不估算）' AFTER `latency_ms`,
  ADD COLUMN `completion_tokens` int DEFAULT NULL
    COMMENT '输出 token（提供商实报）' AFTER `prompt_tokens`,
  ADD COLUMN `total_tokens` int DEFAULT NULL
    COMMENT '总 token = 输入 + 输出' AFTER `completion_tokens`,
  ADD COLUMN `cost_micros` bigint DEFAULT NULL
    COMMENT '成本（微元，1 元 = 1000000 微元；未定价时为空）' AFTER `total_tokens`,
  ADD COLUMN `cost_status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'NO_USAGE'
    COMMENT 'PRICED/UNPRICED/NO_USAGE' AFTER `cost_micros`,
  ADD COLUMN `retry_count` int NOT NULL DEFAULT '0'
    COMMENT '本次调用前的重试次数（>0 表示发生过限流/抖动重试）' AFTER `cost_status`,
  ADD COLUMN `retrieval_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL
    COMMENT '该运行使用的知识检索 retrievalId' AFTER `retry_count`,
  ADD COLUMN `retrieval_degraded` tinyint(1) DEFAULT NULL
    COMMENT '检索是否降级：1 是 / 0 否 / 空 未知' AFTER `retrieval_id`,
  ADD COLUMN `retrieval_reason` varchar(120) COLLATE utf8mb4_unicode_ci DEFAULT NULL
    COMMENT '知识状态或降级原因（READY/DEGRADED/EMPTY 等）' AFTER `retrieval_degraded`,
  ADD COLUMN `citation_count` int DEFAULT NULL
    COMMENT '引用条数' AFTER `retrieval_reason`,
  ADD COLUMN `citation_refs` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL
    COMMENT '引用定位（docId:revisionId 逗号分隔，最多 500 字符）' AFTER `citation_count`,
  ADD COLUMN `active_revision` bigint DEFAULT NULL
    COMMENT '引用中最大的文档激活版本号' AFTER `citation_refs`,
  ADD KEY `idx_aimcl_run` (`run_id`);
