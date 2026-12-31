-- ============================================================================
-- V78__kb_space_and_index.sql
-- 知识库空间（全新设计，不复用 V47 已退役的 studio_kb_doc）：
--   1. studio_kb_document  知识文档（外部上传/粘贴/网页抓取，含原文与解析状态）
--   2. studio_kb_chunk     文档分块（ngram 全文索引，vec_json 为二期向量检索预留）
--   3. studio_kb_source    业务知识来源映射（题目/笔记/视图/共享包/统计 -> 分块文档）
--   4. studio_kb_sync_job  业务索引同步任务（增量/全量/单篇）
--   5. studio_ai_memory    个人 AI 长期记忆（偏好/事实/摘要/薄弱点）
--   6. studio_ai_tool_log  AI 能力调用审计（含风险级别、diff、撤销批次）
--   7. 新建「知识库」空间与 4 个系统菜单；权限码与角色授权见 V79。
-- 幂等：CREATE TABLE IF NOT EXISTS + 先删后插的菜单种子，可重复执行。
-- ============================================================================

-- 1. 知识文档
CREATE TABLE IF NOT EXISTS `studio_kb_document` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) DEFAULT NULL COMMENT '归属用户；SYSTEM 公共文档为 NULL',
  `subsystem_id` bigint DEFAULT NULL,
  `scope_type` varchar(16) NOT NULL DEFAULT 'USER' COMMENT 'USER 私有 / SYSTEM 公共',
  `title` varchar(200) NOT NULL,
  `source_type` varchar(16) NOT NULL DEFAULT 'PASTE' COMMENT 'UPLOAD/PASTE/WEB/BUSINESS',
  `file_id` bigint DEFAULT NULL COMMENT 'studio_sys_file.id（上传时）',
  `mime` varchar(120) NOT NULL DEFAULT '',
  `size_bytes` bigint NOT NULL DEFAULT '0',
  `lang` varchar(16) NOT NULL DEFAULT 'zh',
  `status` varchar(16) NOT NULL DEFAULT 'READY' COMMENT 'PARSING/READY/FAILED',
  `error_msg` varchar(500) DEFAULT NULL,
  `chunk_count` int NOT NULL DEFAULT '0',
  `char_count` int NOT NULL DEFAULT '0',
  `labels_json` json DEFAULT NULL,
  `meta_json` json DEFAULT NULL,
  `content_md` mediumtext,
  `content_hash` char(64) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_kb_doc_owner` (`uid`,`status`,`updated_at`),
  KEY `idx_kb_doc_scope` (`scope_type`,`subsystem_id`,`status`),
  KEY `idx_kb_doc_hash` (`content_hash`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 2. 文档分块（ngram 全文索引；heading 参与检索以保留标题语义）
CREATE TABLE IF NOT EXISTS `studio_kb_chunk` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `doc_id` bigint NOT NULL,
  `ord` int NOT NULL DEFAULT '0',
  `kind` varchar(16) NOT NULL DEFAULT 'TEXT' COMMENT 'TEXT/TABLE/CODE',
  `heading` varchar(300) NOT NULL DEFAULT '',
  `text` mediumtext NOT NULL,
  `char_len` int NOT NULL DEFAULT '0',
  `meta_json` json DEFAULT NULL,
  `vec_json` json DEFAULT NULL COMMENT '二期向量检索预留',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_kb_chunk_doc` (`doc_id`,`ord`),
  FULLTEXT KEY `ft_kb_chunk` (`heading`,`text`) WITH PARSER ngram,
  CONSTRAINT `fk_kb_chunk_doc` FOREIGN KEY (`doc_id`) REFERENCES `studio_kb_document` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 3. 业务知识来源映射（增量同步只比 content_hash）
CREATE TABLE IF NOT EXISTS `studio_kb_source` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `ref_type` varchar(24) NOT NULL COMMENT 'QUESTION/NOTE/VIEW/SHARE_PACK/STATS',
  `ref_id` varchar(64) NOT NULL,
  `uid` varchar(32) DEFAULT NULL,
  `subsystem_id` bigint DEFAULT NULL,
  `scope_type` varchar(16) NOT NULL DEFAULT 'USER',
  `doc_id` bigint DEFAULT NULL,
  `content_hash` char(64) DEFAULT NULL,
  `indexed_at` datetime(3) DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kb_source` (`ref_type`,`ref_id`,`uid`),
  KEY `idx_kb_source_uid` (`uid`,`ref_type`),
  KEY `idx_kb_source_doc` (`doc_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. 索引同步任务
CREATE TABLE IF NOT EXISTS `studio_kb_sync_job` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) DEFAULT NULL,
  `kind` varchar(16) NOT NULL DEFAULT 'INCR' COMMENT 'INCR/FULL/DOC',
  `state` varchar(16) NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING/DONE/FAILED',
  `total` int NOT NULL DEFAULT '0',
  `done` int NOT NULL DEFAULT '0',
  `failed` int NOT NULL DEFAULT '0',
  `message` varchar(500) DEFAULT NULL,
  `started_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_kb_job_uid` (`uid`,`started_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5. 个人 AI 长期记忆
CREATE TABLE IF NOT EXISTS `studio_ai_memory` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) NOT NULL,
  `kind` varchar(16) NOT NULL DEFAULT 'FACT' COMMENT 'PREF/FACT/SUMMARY/MISTAKE',
  `content` varchar(500) NOT NULL,
  `weight` int NOT NULL DEFAULT '50',
  `source_session_id` bigint DEFAULT NULL,
  `paused` tinyint(1) NOT NULL DEFAULT '0',
  `last_used_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_ai_memory_uid` (`uid`,`kind`,`paused`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 6. AI 能力调用审计
CREATE TABLE IF NOT EXISTS `studio_ai_tool_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uid` varchar(32) NOT NULL,
  `session_id` bigint DEFAULT NULL,
  `capability_key` varchar(64) NOT NULL,
  `args_json` json DEFAULT NULL,
  `risk` tinyint NOT NULL DEFAULT '0',
  `phase` varchar(16) NOT NULL DEFAULT 'EXEC' COMMENT 'PREVIEW/EXEC/REJECT',
  `diff_before` json DEFAULT NULL,
  `diff_after` json DEFAULT NULL,
  `result_json` json DEFAULT NULL,
  `undo_batch_id` bigint DEFAULT NULL,
  `ok` tinyint(1) NOT NULL DEFAULT '1',
  `err_msg` varchar(500) DEFAULT NULL,
  `latency_ms` int NOT NULL DEFAULT '0',
  `confirmed_by` varchar(32) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_ai_tool_uid` (`uid`,`created_at`),
  KEY `idx_ai_tool_key` (`capability_key`,`ok`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 7. 「知识库」空间（不可删除，与其它业务空间同级挂载）
INSERT INTO `studio_subsystem` (`parent_id`,`code`,`name`,`short_name`,`icon`,`color`,`descr`,`visibility`,`uid`,`status`,`sort_order`,`settings_json`,`deletable`)
SELECT NULL, 'kb', '知识库', '知识库', 'Library', '#2F6D62', '外部文档与系统业务数据的统一知识层，供检索与 AI 引用', 'PUBLIC', NULL, 'ACTIVE', 30,
       JSON_OBJECT('env', JSON_OBJECT('scope', 'all')), 0
WHERE NOT EXISTS (SELECT 1 FROM (SELECT `code` FROM `studio_subsystem` WHERE `code` = 'kb') t);

-- 8. 知识库菜单（先删后插，保证可重跑且顺序稳定）
DELETE m FROM `studio_menu_node` m
INNER JOIN `studio_subsystem` s ON s.id = m.subsystem_id
WHERE s.code = 'kb' AND m.view_key IN ('kb-home', 'kb-docs', 'kb-search', 'kb-sync');

INSERT INTO `studio_menu_node` (`subsystem_id`,`scope_type`,`uid`,`parent_id`,`title`,`short_label`,`icon`,`view_key`,`node_type`,`hidden`,`sort_order`)
SELECT s.id, 'SYSTEM', NULL, NULL, '知识总览', '总览', 'LayoutDashboard', 'kb-home', 'PAGE', 0, 10 FROM `studio_subsystem` s WHERE s.code = 'kb';
INSERT INTO `studio_menu_node` (`subsystem_id`,`scope_type`,`uid`,`parent_id`,`title`,`short_label`,`icon`,`view_key`,`node_type`,`hidden`,`sort_order`)
SELECT s.id, 'SYSTEM', NULL, NULL, '文档库', '文档', 'FileText', 'kb-docs', 'PAGE', 0, 20 FROM `studio_subsystem` s WHERE s.code = 'kb';
INSERT INTO `studio_menu_node` (`subsystem_id`,`scope_type`,`uid`,`parent_id`,`title`,`short_label`,`icon`,`view_key`,`node_type`,`hidden`,`sort_order`)
SELECT s.id, 'SYSTEM', NULL, NULL, '知识检索', '检索', 'Search', 'kb-search', 'PAGE', 0, 30 FROM `studio_subsystem` s WHERE s.code = 'kb';
INSERT INTO `studio_menu_node` (`subsystem_id`,`scope_type`,`uid`,`parent_id`,`title`,`short_label`,`icon`,`view_key`,`node_type`,`hidden`,`sort_order`)
SELECT s.id, 'SYSTEM', NULL, NULL, '索引同步', '同步', 'RefreshCw', 'kb-sync', 'PAGE', 0, 40 FROM `studio_subsystem` s WHERE s.code = 'kb';
