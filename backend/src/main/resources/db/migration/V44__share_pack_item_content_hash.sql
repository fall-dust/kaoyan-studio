-- V44: 共享包题目项增加内容指纹（题型 + 规范化题干 + 规范化选项），用于跨题库/跨包引入防重复
ALTER TABLE studio_share_pack_item
    ADD COLUMN content_hash VARCHAR(64) NULL AFTER q_type,
    ADD INDEX idx_share_pack_item_content_hash (content_hash);
