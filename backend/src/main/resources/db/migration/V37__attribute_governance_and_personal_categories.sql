-- 共享前属性治理基础：
-- 1) 平台 subject_code 仍由平台科目字典统一治理，普通用户通过提案参与，不直写全局字典；
-- 2) 个人分类属于 uid 命名空间，与 platform subject_code、公共标签 studio_tag 分表隔离；
-- 3) 本迁移只建立治理与本地映射能力，不开放任何跨用户题目共享接口。

CREATE TABLE studio_subject_proposal (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL COMMENT '提案人 uid',
  code VARCHAR(32) NOT NULL COMMENT '建议的平台科目代码',
  name VARCHAR(60) NOT NULL COMMENT '建议的科目显示名称',
  tag_type VARCHAR(16) NOT NULL DEFAULT 'info',
  reason VARCHAR(500) NOT NULL DEFAULT '' COMMENT '新增科目的理由与适用范围',
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/APPROVED/REJECTED',
  review_note VARCHAR(300) NOT NULL DEFAULT '',
  reviewed_by VARCHAR(32) DEFAULT NULL,
  reviewed_at DATETIME(3) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  pending_code VARCHAR(32) GENERATED ALWAYS AS (IF(status='PENDING', code, NULL)) STORED,
  PRIMARY KEY (id),
  UNIQUE KEY uk_subject_proposal_pending (pending_code),
  KEY idx_subject_proposal_uid (uid, id),
  KEY idx_subject_proposal_status (status, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='平台科目提案（用户提交，内容管理员审核）';

CREATE TABLE studio_personal_category (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL COMMENT '分类归属用户；个人命名空间，不进入平台科目字典',
  name VARCHAR(60) NOT NULL,
  color VARCHAR(16) NOT NULL DEFAULT '#224D48',
  sort_order INT NOT NULL DEFAULT 100,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_personal_category_uid_name (uid, name),
  KEY idx_personal_category_uid_sort (uid, sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户个人分类定义（仅本人可读写）';

CREATE TABLE studio_question_personal_category (
  uid VARCHAR(32) NOT NULL COMMENT '映射归属用户，防止把他人的分类关系带入当前用户',
  question_id BIGINT NOT NULL,
  category_id BIGINT NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (uid, question_id, category_id),
  KEY idx_qpc_uid_category (uid, category_id, question_id),
  KEY idx_qpc_category (category_id),
  CONSTRAINT fk_qpc_question FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE,
  CONSTRAINT fk_qpc_category FOREIGN KEY (category_id) REFERENCES studio_personal_category(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人分类与题目的用户级映射';
