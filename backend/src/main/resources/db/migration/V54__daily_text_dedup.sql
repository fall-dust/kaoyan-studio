-- 每日一句跨库重复识别与归并：
-- 1. norm_hash：去全部标点/空白/书名号、NFKC 全半角统一并转小写后的正文指纹（Java 启动时回填存量行）
-- 2. adopted_public_id：私有句关联的公共句 id（收进我的句库 / 收编归并 / 直发公共库后建立链接，不删除私有原句）

ALTER TABLE studio_daily_line
    ADD COLUMN norm_hash CHAR(64) NULL DEFAULT NULL AFTER text_hash,
    ADD COLUMN adopted_public_id BIGINT NULL DEFAULT NULL AFTER recommend_status,
    ADD KEY idx_daily_line_uid_norm (uid, norm_hash),
    ADD KEY idx_daily_line_norm (norm_hash),
    ADD KEY idx_daily_line_pub_ref (adopted_public_id);
