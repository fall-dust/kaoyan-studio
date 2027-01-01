-- ============================================================================
-- V86__kb_revision_outbox_and_hybrid.sql
-- 切片 2：知识库持久化与混合检索。
--   A. 文档激活指针 + 软删除（active_revision_id 是唯一用户可见提交点）
--   B. 不可变文档版本 studio_kb_document_revision
--   C. 分块版本归属（revision_id / chunk_key / text_hash / token_count）
--   D. 本地向量派生存储 studio_kb_vector（Qdrant 可替换，MySQL 永远是事实源）
--   E. 与业务写入同事务的索引事件 studio_kb_outbox
--   F. 持久化任务 / 租约 / 心跳 / 进度 studio_kb_index_job
--   G. 检索台账 studio_kb_retrieval + 条目（retrievalId 与 [K1] 一一对应，引用重新鉴权）
-- 幂等：由 Flyway 版本记录保证本脚本只执行一次（不使用 mysql CLI 专有的 DELIMITER/存储过程，
-- 否则 Spring Boot 内置 Flyway 解析器无法执行）；新表用 CREATE TABLE IF NOT EXISTS。
-- 说明：新表均不含外键，注销清理按依赖顺序在服务层删除，避免级联把统计吃掉。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- A. 文档激活指针与软删除
-- ---------------------------------------------------------------------------
ALTER TABLE `studio_kb_document`
  ADD COLUMN `active_revision_id` bigint DEFAULT NULL COMMENT '当前用户可见的激活版本（studio_kb_document_revision.id）',
  ADD COLUMN `delete_state` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'NORMAL' COMMENT 'NORMAL/DELETED',
  ADD COLUMN `deleted_at` datetime(3) DEFAULT NULL,
  ADD COLUMN `purge_at` datetime(3) DEFAULT NULL,
  ADD KEY `idx_kb_doc_delete` (`delete_state`,`purge_at`);

-- ---------------------------------------------------------------------------
-- C. 分块版本归属（先于版本表，避免顺序依赖）
-- ---------------------------------------------------------------------------
ALTER TABLE `studio_kb_chunk`
  ADD COLUMN `revision_id` bigint DEFAULT NULL COMMENT '所属不可变版本；NULL=历史遗留块',
  ADD COLUMN `chunk_key` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '稳定分块键',
  ADD COLUMN `text_hash` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  ADD COLUMN `token_count` int NOT NULL DEFAULT '0',
  ADD KEY `idx_kb_chunk_rev` (`revision_id`,`ord`),
  ADD UNIQUE KEY `uk_kb_chunk_rev_key` (`revision_id`,`chunk_key`);

-- ---------------------------------------------------------------------------
-- B. 不可变文档版本
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_kb_document_revision` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `doc_id` bigint NOT NULL,
  `revision_no` int NOT NULL,
  `content_hash` char(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `parser_version` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `chunker_version` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `embedding_model` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `state` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'BUILDING' COMMENT 'BUILDING/READY/ACTIVE/RETIRED/FAILED',
  `build_key` varchar(191) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'sourceId+contentHash+各版本幂等键',
  `chunk_count` int NOT NULL DEFAULT '0',
  `vector_count` int NOT NULL DEFAULT '0',
  `checksum` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `error_msg` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `activated_at` datetime(3) DEFAULT NULL,
  `retired_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbrev_doc_no` (`doc_id`,`revision_no`),
  UNIQUE KEY `uk_kbrev_build` (`build_key`),
  KEY `idx_kbrev_state` (`state`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------------------------------------------------------------------------
-- D. 本地向量派生存储（敏感、可重建；Qdrant point 的可替换单机实现）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_kb_vector` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `chunk_id` bigint NOT NULL,
  `revision_id` bigint NOT NULL,
  `doc_id` bigint NOT NULL,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `scope_type` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL,
  `source_type` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `subject_code` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `embedding_model` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `dim` int NOT NULL,
  `vec_json` json NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbv_chunk_rev` (`chunk_id`,`revision_id`),
  KEY `idx_kbv_rev` (`revision_id`),
  KEY `idx_kbv_scope` (`scope_type`,`uid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------------------------------------------------------------------------
-- E. outbox：与业务写入同事务产生的索引事件
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_kb_outbox` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `doc_id` bigint NOT NULL,
  `event_type` varchar(24) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'UPSERT/DELETE/REBUILD',
  `content_hash` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `build_key` varchar(191) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `state` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/DONE/FAILED/DEAD',
  `attempts` int NOT NULL DEFAULT '0',
  `error_msg` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `handled_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_kbo_state` (`state`,`id`),
  KEY `idx_kbo_doc` (`doc_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------------------------------------------------------------------------
-- F. 持久化索引任务：租约、心跳、进度、重试与错误
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_kb_index_job` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `doc_id` bigint NOT NULL,
  `revision_id` bigint DEFAULT NULL,
  `build_key` varchar(191) COLLATE utf8mb4_unicode_ci NOT NULL,
  `schema_version` int NOT NULL DEFAULT '1' COMMENT 'Worker 不认识的版本不执行',
  `state` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/READY/ACTIVE/DONE/FAILED/ABANDONED',
  `worker_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `lease_until` datetime(3) DEFAULT NULL,
  `heartbeat_at` datetime(3) DEFAULT NULL,
  `attempts` int NOT NULL DEFAULT '0',
  `progress` int NOT NULL DEFAULT '0',
  `error_msg` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbij_build` (`build_key`),
  KEY `idx_kbij_state` (`state`,`lease_until`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------------------------------------------------------------------------
-- G. 检索台账与条目：引用只认 retrievalId + 编号，不信任客户端传的 docId/chunkId
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `studio_kb_retrieval` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `retrieval_id` char(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `uid` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `query_hash` char(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `status` varchar(24) COLLATE utf8mb4_unicode_ci NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `expires_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbr_rid` (`retrieval_id`),
  KEY `idx_kbr_uid` (`uid`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `studio_kb_retrieval_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `retrieval_id` char(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `no` int NOT NULL,
  `chunk_id` bigint NOT NULL,
  `doc_id` bigint NOT NULL,
  `revision_id` bigint DEFAULT NULL,
  `content_hash` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kbri_rid_no` (`retrieval_id`,`no`),
  KEY `idx_kbri_rid` (`retrieval_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
