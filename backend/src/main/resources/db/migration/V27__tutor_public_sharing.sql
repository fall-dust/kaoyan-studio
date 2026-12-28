-- AI 精讲用户公开分享：个人版本可标记公开（不复制、不重跑），他人可读正文并可另存为私人副本
ALTER TABLE studio_tutor_doc ADD COLUMN is_public TINYINT(1) NOT NULL DEFAULT 0 AFTER is_active;
ALTER TABLE studio_tutor_doc ADD COLUMN public_at DATETIME(3) NULL AFTER is_public;
CREATE INDEX idx_tutor_doc_public ON studio_tutor_doc(question_id, is_public, public_at);
