-- 不可变公共题发布快照（共享第二阶段地基）：
-- 1) 发布时强制经过服务端字段白名单 publicBodyProjection 与协议代码/结构/资产校验，落库后 body_json 永不修改；
-- 2) 撤回只更新 status/withdrawn_at，不删除、不改写快照正文，保证已存在引用可审计；
-- 3) 本阶段跨用户共享仍关闭（sharing_enabled_snapshot=0）：快照仅作者本人或内容管理员可读，不进入任何跨用户可读判定或公开图片规则；
-- 4) origin_question_id 只是来源追溯标识，刻意不加 ON DELETE CASCADE 外键，避免源题删除连带抹掉不可变发布事实。

CREATE TABLE studio_question_release (
  id BIGINT NOT NULL AUTO_INCREMENT,
  release_uid VARCHAR(64) NOT NULL COMMENT '对外稳定的发布标识 UUID（无连字符）',
  origin_question_id BIGINT NOT NULL COMMENT '发布时的本地源题目 ID（仅追溯，不构成跨库引用契约）',
  source_qid VARCHAR(100) DEFAULT NULL COMMENT '源题业务 qid（可选审核放行后保留）',
  author_uid VARCHAR(32) NOT NULL COMMENT '执行发布快照的用户 uid',
  schema_version INT NOT NULL DEFAULT 1 COMMENT '发布白名单契约版本',
  status VARCHAR(16) NOT NULL DEFAULT 'PUBLISHED' COMMENT 'PUBLISHED/WITHDRAWN；内容本体不可变',
  subject_code VARCHAR(32) NOT NULL COMMENT '校验后的规范平台科目代码',
  q_type VARCHAR(32) NOT NULL COMMENT '校验后的平台题型代码',
  body_json JSON NOT NULL COMMENT 'publicBodyProjection 深拷贝后的公共本体 JSON',
  body_hash CHAR(64) NOT NULL COMMENT '按 key 排序规范序列化后的 SHA-256',
  asset_manifest_json JSON NOT NULL COMMENT '本体与 figures/modules 中引用的本服务 /uploads/ 资产 URL 清单',
  approved_optional_json JSON NOT NULL COMMENT '本次显式审核放行的 OPTIONAL_REVIEW 字段名数组',
  sharing_enabled_snapshot TINYINT(1) NOT NULL DEFAULT 0 COMMENT '创建时跨用户共享开关快照，恒为 0',
  published_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  withdrawn_at DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_question_release_uid (release_uid),
  KEY idx_question_release_origin_hash (origin_question_id, body_hash, status),
  KEY idx_question_release_author_status (author_uid, status, id),
  KEY idx_question_release_subject (subject_code, q_type, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='公共题不可变发布快照（仅发布者或内容管理员可读）';
