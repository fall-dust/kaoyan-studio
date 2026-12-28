-- 砍掉用户间公开互动：笔记公开/公开广场/点赞评论、AI 精讲个人公开分享与点赞评论。
-- 保留私人笔记、私人精讲，以及管理员上架的全站共享精讲（scope='SYSTEM', is_active=1）。
-- 数据已在迁移前备份至 runtime/backups/20261228-before-v45-*.sql。

DROP TABLE IF EXISTS studio_social_like;
DROP TABLE IF EXISTS studio_social_comment;

ALTER TABLE studio_note
    DROP INDEX idx_note_public,
    DROP COLUMN is_public,
    DROP COLUMN public_at;

ALTER TABLE studio_tutor_doc
    DROP INDEX idx_tutor_doc_public,
    DROP COLUMN is_public,
    DROP COLUMN public_at;
