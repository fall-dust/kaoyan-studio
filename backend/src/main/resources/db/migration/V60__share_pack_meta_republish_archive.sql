-- V60：共享包「基本信息可改 + 撤回后可原样重新上架 + 已撤回可归档隐藏 + 以旧包为底新建」
-- 1) 标题/简介/包级标签是展示元数据，不参与题目快照与引入映射，允许作者修改；题目内容本身保持不可变。
-- 2) 撤回后允许原样重新上架：题目快照、包 uid 与资产目录都不变，只恢复 PUBLIC 状态；published_at 保留首发时间，
--    republished_at 记录最近一次重新上架时间（市场「最新发布」排序按 COALESCE(republished_at, published_at)）。
-- 3) 已撤回包允许作者归档（「不再显示」）：仅从「我的发布」列表隐藏，不删除包行，不影响已引入用户的副本与资产授权。
ALTER TABLE studio_share_pack
  ADD COLUMN republished_at DATETIME(3) NULL COMMENT '最近一次原样重新上架时间（撤回后重新发布）' AFTER withdrawn_at,
  ADD COLUMN archived_at DATETIME(3) NULL COMMENT '作者归档（不再显示）时间，仅已撤回包可归档' AFTER republished_at;