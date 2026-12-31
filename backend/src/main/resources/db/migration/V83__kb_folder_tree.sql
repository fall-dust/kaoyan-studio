-- ============================================================================
-- V83__kb_folder_tree.sql
-- 知识库真正的「多级文件夹」：文件夹是实体（父子关系），文档挂 folder_id。
-- 与 V81 的 folder_path（上传时保留的字符串路径）并存：
--   folder_path 仅作来源记录，folder_id 才是目录树归属，避免路径改名后失真。
-- ============================================================================

CREATE TABLE IF NOT EXISTS `studio_kb_folder` (
  `id`           bigint       NOT NULL AUTO_INCREMENT,
  `uid`          varchar(64)  NOT NULL COMMENT '归属用户（目录是个人资产）',
  `parent_id`    bigint       NOT NULL DEFAULT 0 COMMENT '父目录，0=根',
  `name`         varchar(120) NOT NULL COMMENT '目录名',
  `path`         varchar(500) NOT NULL COMMENT '从根开始的完整路径（用 / 连接），便于子树查询',
  `subsystem_id` bigint       DEFAULT NULL,
  `sort_order`   int          NOT NULL DEFAULT 0,
  `created_at`   datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at`   datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kb_folder` (`uid`, `parent_id`, `name`),
  KEY `idx_kb_folder_uid` (`uid`, `parent_id`),
  KEY `idx_kb_folder_path` (`uid`, `path`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='知识库目录树';

ALTER TABLE `studio_kb_document`
  ADD COLUMN `folder_id` bigint DEFAULT NULL COMMENT '所属目录（studio_kb_folder.id），NULL=根目录' AFTER `folder_path`,
  ADD KEY `idx_kb_doc_folder_id` (`folder_id`);
