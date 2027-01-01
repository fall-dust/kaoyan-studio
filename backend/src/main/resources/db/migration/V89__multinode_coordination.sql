-- ============================================================================
-- V89__multinode_coordination.sql
-- 切片 5：多节点与生产验收（方案 §13.2、§15 切片 5、§18 多节点任务串跑）。
-- 不新增业务表，仅为三张既有的用户归属表补齐数据库租约与跨实例取消列：
--   A. studio_ai_chat_session：跨实例 SSE 流租约与停止标记。
--      stream_owner 为每次流获取时生成的唯一令牌（nodeId 前缀 + 随机后缀），
--      释放/心跳均带 owner 条件，旧流不能误清新流的租约；停止接口写入
--      stream_cancel_requested=1，流持有方节流轮询消费（可跨节点停止）。
--   B. studio_tutor_run / studio_tutor_batch：执行租约与心跳。
--      同一时刻仅租约持有者推进 DAG / 批次；启动恢复只处理 lease_until 为 NULL
--      （含历史行一次性接管）或已过期的 RUNNING 记录，实例 B 启动不误杀实例 A
--      正在执行的任务；retry 通过 CAS 抢占租约防跨实例重复执行。
--   C. 同一题同一用户全局最多一个 RUNNING 精讲任务：
--      由服务层在短事务内锁定题目父行（SELECT ... FOR UPDATE）后检查并插入/CAS，
--      跨实例串行化且只持锁毫秒级。不使用「引用 question_id 的 STORED 生成列 + 唯一键」，
--      因为 MySQL 8 禁止 ON DELETE CASCADE 外键作用于被生成列表达式引用的列（实测报 1215），
--      而原有 fk_trun_question 的 ON DELETE CASCADE 语义必须保留。
-- 历史数据处理：既有 RUNNING 行的租约列回填为 NULL，下次恢复/重试按无租约遗留任务
-- 统一接管一次（单机旧进程重启场景等价于原 recoverStaleRuns 行为）。
-- 幂等：由 Flyway 版本记录保证本脚本只执行一次；无新增表，注销按既有表删除覆盖。
-- ============================================================================

-- A. 会话级跨实例流租约与取消
ALTER TABLE `studio_ai_chat_session`
  ADD COLUMN `stream_owner` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT 'SSE 流租约令牌（每次获取唯一，含节点标识）' AFTER `context_view_key`,
  ADD COLUMN `stream_lease_until` datetime(3) DEFAULT NULL COMMENT 'SSE 流租约到期时间，过期后其他实例可接管' AFTER `stream_owner`,
  ADD COLUMN `stream_heartbeat_at` datetime(3) DEFAULT NULL COMMENT 'SSE 流最近心跳时间' AFTER `stream_lease_until`,
  ADD COLUMN `stream_cancel_requested` tinyint(1) NOT NULL DEFAULT '0' COMMENT '跨实例停止标记：停止接口置 1，流持有方轮询消费' AFTER `stream_heartbeat_at`,
  ADD KEY `idx_acs_stream_lease` (`stream_lease_until`);

-- B1. 精讲运行执行租约
ALTER TABLE `studio_tutor_run`
  ADD COLUMN `lease_owner` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '精讲执行租约令牌（每次启动/重试唯一）' AFTER `cancel_requested`,
  ADD COLUMN `lease_until` datetime(3) DEFAULT NULL COMMENT '精讲执行租约到期时间' AFTER `lease_owner`,
  ADD COLUMN `heartbeat_at` datetime(3) DEFAULT NULL COMMENT '精讲执行最近心跳时间' AFTER `lease_until`,
  ADD KEY `idx_tutor_run_lease` (`state`,`lease_until`);

-- B2. 精讲批次执行租约
ALTER TABLE `studio_tutor_batch`
  ADD COLUMN `lease_owner` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '批次执行租约令牌' AFTER `cancel_requested`,
  ADD COLUMN `lease_until` datetime(3) DEFAULT NULL COMMENT '批次执行租约到期时间' AFTER `lease_owner`,
  ADD COLUMN `heartbeat_at` datetime(3) DEFAULT NULL COMMENT '批次执行最近心跳时间' AFTER `lease_until`,
  ADD KEY `idx_tutor_batch_lease` (`state`,`lease_until`);
