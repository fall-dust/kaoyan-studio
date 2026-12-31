-- ============================================================================
-- V81__kb_folder_path.sql
-- 知识库支持「多级文件夹上传」：记录上传时的相对目录，便于按目录浏览与过滤。
-- 兼容：老文档默认空串（根目录）。索引只加在 (uid, folder_path) 上，避免影响写入。
-- ============================================================================

ALTER TABLE `studio_kb_document`
  ADD COLUMN `folder_path` varchar(255) NOT NULL DEFAULT '' COMMENT '上传时的相对目录（多级用 / 分隔）' AFTER `source_type`;

ALTER TABLE `studio_kb_document`
  ADD KEY `idx_kb_doc_folder` (`uid`, `folder_path`);
