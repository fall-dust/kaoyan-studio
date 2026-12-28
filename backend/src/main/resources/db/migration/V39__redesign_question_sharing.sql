-- 题目共享领域重构：公开不可变发布包 + 本地副本 + 显式升级 + 题库发布包。
-- 历史 V38 快照默认仍为 PRIVATE；只有新发布时显式选择 PUBLIC 并确认，才进入跨用户共享。

ALTER TABLE studio_question_release
  ADD COLUMN lineage_uid VARCHAR(64) NULL COMMENT '同一题目发布血缘的稳定标识，跨版本不变' AFTER release_uid,
  ADD COLUMN visibility VARCHAR(16) NOT NULL DEFAULT 'PRIVATE' COMMENT 'PRIVATE 仅作者/内容管理员；PUBLIC 登录用户可发现与引入' AFTER status,
  ADD COLUMN source_hash CHAR(64) NULL COMMENT '资产复制前的规范内容哈希，用于同源同可见性幂等' AFTER body_hash,
  ADD COLUMN labels_json JSON NULL COMMENT '发布者显式提供的公共标签语义描述，不含任何标签/个人分类外键' AFTER approved_optional_json;

UPDATE studio_question_release SET lineage_uid=release_uid WHERE lineage_uid IS NULL;
ALTER TABLE studio_question_release MODIFY COLUMN lineage_uid VARCHAR(64) NOT NULL;
CREATE INDEX idx_question_release_public ON studio_question_release(visibility, status, subject_code, id);
CREATE INDEX idx_question_release_lineage ON studio_question_release(lineage_uid, status, id);
CREATE INDEX idx_question_release_source_dedup ON studio_question_release(origin_question_id, source_hash, visibility, status);

CREATE TABLE studio_question_import (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL COMMENT '接收方本地用户',
  lineage_uid VARCHAR(64) NOT NULL COMMENT '发布血缘；每个接收方每条血缘只有一个本地副本',
  release_id BIGINT NOT NULL COMMENT '当前本地副本固定的发布版本',
  question_id BIGINT NOT NULL COMMENT '接收方拥有的 USER 本地题',
  imported_body_hash CHAR(64) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  upgraded_at DATETIME(3) NULL,
  PRIMARY KEY(id),
  UNIQUE KEY uk_question_import_uid_lineage(uid, lineage_uid),
  UNIQUE KEY uk_question_import_uid_question(uid, question_id),
  KEY idx_question_import_release(release_id),
  KEY idx_question_import_question(question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='共享发布包到接收方本地题副本的固定版本引用';

CREATE TABLE studio_bank_release (
  id BIGINT NOT NULL AUTO_INCREMENT,
  bank_release_uid VARCHAR(64) NOT NULL,
  origin_bank_id BIGINT NOT NULL,
  author_uid VARCHAR(32) NOT NULL,
  name VARCHAR(120) NOT NULL,
  descr TEXT NULL,
  package_hash CHAR(64) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'PUBLISHED',
  visibility VARCHAR(16) NOT NULL DEFAULT 'PUBLIC',
  published_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  withdrawn_at DATETIME(3) NULL,
  PRIMARY KEY(id),
  UNIQUE KEY uk_bank_release_uid(bank_release_uid),
  KEY idx_bank_release_public(visibility, status, id),
  KEY idx_bank_release_dedup(origin_bank_id, package_hash, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='有序共享题库发布包，成员只引用公开题目发布版本';

CREATE TABLE studio_bank_release_item (
  id BIGINT NOT NULL AUTO_INCREMENT,
  bank_release_id BIGINT NOT NULL,
  release_id BIGINT NOT NULL,
  sort_order INT NOT NULL,
  PRIMARY KEY(id),
  UNIQUE KEY uk_bank_release_item(bank_release_id, release_id),
  KEY idx_bank_release_item_release(release_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='共享题库发布包的有序不可变成员';

CREATE TABLE studio_bank_import (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL,
  bank_release_id BIGINT NOT NULL,
  local_bank_id BIGINT NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY(id),
  UNIQUE KEY uk_bank_import_uid_release(uid, bank_release_id),
  UNIQUE KEY uk_bank_import_uid_bank(uid, local_bank_id),
  KEY idx_bank_import_release(bank_release_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='共享题库包到接收方新私有题库的幂等引入记录';
