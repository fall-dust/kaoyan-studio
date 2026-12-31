-- 清理废弃数据结构：
-- 1) studio_share_pack_import 中没有任何引入项的空行（历史失败/回滚残留；local_bank_id 为 NULL 时唯一键失效会不断堆积）
-- 2) 代码零引用且存量全为 NULL 的废弃列（删除后用 information_schema 判空，重复执行安全）

DELETE im FROM studio_share_pack_import im
WHERE NOT EXISTS (SELECT 1 FROM studio_share_pack_import_item it WHERE it.import_id = im.id);

SET @drop_draft := (
  SELECT IF(COUNT(*) > 0,
    'ALTER TABLE studio_ai_chat_session DROP COLUMN draft_json',
    'DO 0')
  FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'studio_ai_chat_session' AND column_name = 'draft_json'
);
PREPARE stmt_draft FROM @drop_draft;
EXECUTE stmt_draft;
DEALLOCATE PREPARE stmt_draft;

SET @drop_fix := (
  SELECT IF(COUNT(*) > 0,
    'ALTER TABLE studio_answer_record DROP COLUMN fix_json',
    'DO 0')
  FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'studio_answer_record' AND column_name = 'fix_json'
);
PREPARE stmt_fix FROM @drop_fix;
EXECUTE stmt_fix;
DEALLOCATE PREPARE stmt_fix;
