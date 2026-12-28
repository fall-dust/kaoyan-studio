-- 共享只有两种用户状态：公开可发现、已撤回。创建即公开，不再叠加私有发布包与可见性开关。
-- 升级前若存在历史 PRIVATE 包，先撤回而不是在删除 visibility 后意外公开。
UPDATE studio_question_release
SET status='WITHDRAWN', withdrawn_at=COALESCE(withdrawn_at, NOW())
WHERE visibility='PRIVATE';

DROP INDEX idx_question_release_public ON studio_question_release;
DROP INDEX idx_question_release_source_dedup ON studio_question_release;
ALTER TABLE studio_question_release
  DROP COLUMN visibility,
  DROP COLUMN sharing_enabled_snapshot;
CREATE INDEX idx_question_release_public ON studio_question_release(status, subject_code, published_at);
CREATE INDEX idx_question_release_source_dedup ON studio_question_release(origin_question_id, source_hash, status);

DROP INDEX idx_bank_release_public ON studio_bank_release;
ALTER TABLE studio_bank_release DROP COLUMN visibility;
CREATE INDEX idx_bank_release_public ON studio_bank_release(status, published_at);
