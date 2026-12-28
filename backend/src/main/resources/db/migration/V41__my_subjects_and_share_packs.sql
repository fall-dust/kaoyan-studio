-- V41：我的科目（uid 个人命名空间）+ 统一共享包（一次发布即一个任意题量的包，引入即本地复制）
-- 旧发布/引入/提案表在 V41 前已备份至 runtime/tmp/backup-before-v41.sql，且迁移前核查均为 0 行。

CREATE TABLE studio_user_subject (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL COMMENT '科目归属用户',
  code VARCHAR(32) NOT NULL COMMENT '该用户命名空间内的科目代码，与 studio_question.subject_code / 个人空间 env.scope 对应',
  name VARCHAR(60) NOT NULL COMMENT '科目显示名称（本人内唯一）',
  tag_type VARCHAR(16) NOT NULL DEFAULT 'info' COMMENT 'info/success/warning/error',
  grading_profile VARCHAR(16) NOT NULL DEFAULT 'general' COMMENT '判分规则预设：general/english，与科目名称解耦',
  sort_order INT NOT NULL DEFAULT 100,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_user_subject_uid_code (uid, code),
  UNIQUE KEY uk_user_subject_uid_name (uid, name),
  KEY idx_user_subject_uid_sort (uid, sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='我的科目（每用户独立命名空间）';

-- 现有全部用户复制原平台科目作为初始模板（只是普通本地行，无内置不可删特权）
INSERT INTO studio_user_subject(uid, code, name, tag_type, grading_profile, sort_order)
SELECT u.uid, d.code, d.name, d.tag_type,
       CASE WHEN d.code = '204' THEN 'english' ELSE 'general' END,
       d.sort_order
FROM (
  SELECT id AS uid FROM studio_sys_user
  UNION
  SELECT uid FROM studio_question WHERE uid IS NOT NULL AND uid <> ''
  UNION
  SELECT uid FROM studio_subsystem WHERE uid IS NOT NULL AND uid <> ''
) u
JOIN studio_subject_dict d ON d.code IN ('408', '302', 'db', '204');

-- 历史题目中若存在未登记科目代码，物化为归属用户自己的科目
INSERT IGNORE INTO studio_user_subject(uid, code, name, tag_type, grading_profile, sort_order)
SELECT q.uid, q.subject_code, LEFT(q.subject_code, 60), 'info',
       CASE WHEN q.subject_code = '204' THEN 'english' ELSE 'general' END, 90
FROM studio_question q
WHERE q.uid IS NOT NULL AND q.uid <> '' AND q.subject_code IS NOT NULL AND q.subject_code <> ''
  AND CHAR_LENGTH(q.subject_code) <= 32;

CREATE TABLE studio_share_pack (
  id BIGINT NOT NULL AUTO_INCREMENT,
  pack_uid VARCHAR(32) NOT NULL COMMENT '本次发布唯一标识，对应资产目录 /uploads/shared/<pack_uid>/',
  author_uid VARCHAR(32) NOT NULL,
  title VARCHAR(120) NOT NULL,
  description TEXT NULL,
  labels_json JSON NULL COMMENT '包级标签（仅用于市场展示/筛选，不自动改写本地题目分类）',
  status VARCHAR(16) NOT NULL DEFAULT 'PUBLISHED' COMMENT 'PUBLISHED / WITHDRAWN',
  item_count INT NOT NULL DEFAULT 0,
  approved_optional_json JSON NULL COMMENT '发布者显式确认公开的选填来源字段',
  published_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  withdrawn_at DATETIME(3) NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_share_pack_uid (pack_uid),
  KEY idx_share_pack_market (status, published_at),
  KEY idx_share_pack_author (author_uid, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='共享包（一次发布一个不可变包，含任意题量）';

CREATE TABLE studio_share_pack_item (
  id BIGINT NOT NULL AUTO_INCREMENT,
  pack_id BIGINT NOT NULL,
  sort_order INT NOT NULL,
  subject_name VARCHAR(60) NOT NULL DEFAULT '',
  subject_tag_type VARCHAR(16) NOT NULL DEFAULT 'info',
  subject_profile VARCHAR(16) NOT NULL DEFAULT 'general',
  q_type VARCHAR(16) NOT NULL,
  body_json JSON NOT NULL,
  asset_manifest_json JSON NULL,
  PRIMARY KEY (id),
  KEY idx_share_pack_item_pack (pack_id, sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='共享包内有序题目快照（不含作者学习数据）';

CREATE TABLE studio_share_pack_import (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL COMMENT '引入接收方',
  pack_id BIGINT NOT NULL,
  local_bank_id BIGINT NOT NULL COMMENT '本地接收题库',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_share_pack_import_target (uid, pack_id, local_bank_id),
  KEY idx_share_pack_import_pack_user (pack_id, uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='包引入记录（仅做同目标幂等及撤回后已引入者资产授权）';

CREATE TABLE studio_share_pack_import_item (
  id BIGINT NOT NULL AUTO_INCREMENT,
  import_id BIGINT NOT NULL,
  pack_item_id BIGINT NOT NULL,
  question_id BIGINT NOT NULL COMMENT '复制生成的本地题目 id，不修改内容',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_share_pack_import_item (import_id, pack_item_id),
  KEY idx_share_pack_import_item_q (question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='包内单项引入映射（用于幂等与删除后恢复，不做版本升级）';

DROP TABLE IF EXISTS studio_bank_import;
DROP TABLE IF EXISTS studio_question_import;
DROP TABLE IF EXISTS studio_bank_release_item;
DROP TABLE IF EXISTS studio_bank_release;
DROP TABLE IF EXISTS studio_question_release;
DROP TABLE IF EXISTS studio_subject_proposal;
DROP TABLE IF EXISTS studio_subject_dict;
DROP TABLE IF EXISTS studio_qtype_dict;
