-- 科目与题型字典管理：支持 CRUD，删除前校验是否有题目绑定（在应用层事务内强校验）。
CREATE TABLE IF NOT EXISTS studio_subject_dict (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  code VARCHAR(32) NOT NULL COMMENT '科目代码（与 studio_question.subject_code、空间 env.scope 同口径）',
  name VARCHAR(60) NOT NULL COMMENT '科目显示名称',
  tag_type VARCHAR(16) NOT NULL DEFAULT 'info' COMMENT '科目标签语义色：info/success/warning/error',
  sort_order INT NOT NULL DEFAULT 0,
  builtin TINYINT(1) NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_subject_dict_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='科目字典';

CREATE TABLE IF NOT EXISTS studio_qtype_dict (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  code VARCHAR(32) NOT NULL COMMENT '题型代码（与 studio_question.q_type 同口径）',
  name VARCHAR(60) NOT NULL COMMENT '题型显示名称',
  sort_order INT NOT NULL DEFAULT 0,
  builtin TINYINT(1) NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_qtype_dict_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='题型字典';

INSERT INTO studio_subject_dict (code, name, tag_type, sort_order, builtin) VALUES
  ('408', '408', 'info', 10, 1),
  ('math', '数学', 'success', 20, 1),
  ('db', '数据库', 'warning', 30, 1),
  ('english', '英语', 'error', 40, 1)
ON DUPLICATE KEY UPDATE code = VALUES(code);

INSERT INTO studio_qtype_dict (code, name, sort_order, builtin) VALUES
  ('choice', '选择题', 10, 1),
  ('multi', '多选题', 20, 1),
  ('fill', '填空题', 30, 1),
  ('essay', '解答/综合题', 40, 1)
ON DUPLICATE KEY UPDATE code = VALUES(code);
