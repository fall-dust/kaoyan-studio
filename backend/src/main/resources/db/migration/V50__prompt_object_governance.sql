-- V50: 提示词治理对象化、标准化
-- 主表从「仅 slot_key+title 指针」升级为完整提示词对象（类型/分组/用途/消费者/拼装机制/内置默认快照/启停/排序）
-- 版本表从「仅 system 正文」升级为「system 正文 + user 模板 + 变量契约」一体的完整版本快照

ALTER TABLE studio_ai_prompt
  ADD COLUMN object_type VARCHAR(16) NOT NULL DEFAULT 'RUNTIME' COMMENT 'RUNTIME业务接入 / FRAGMENT共享片段 / CUSTOM自定义对象' AFTER slot_key,
  ADD COLUMN group_code VARCHAR(40) NOT NULL DEFAULT 'custom' AFTER object_type,
  ADD COLUMN group_label VARCHAR(60) NOT NULL DEFAULT '自定义' AFTER group_code,
  ADD COLUMN group_sort INT NOT NULL DEFAULT 100 AFTER group_label,
  ADD COLUMN summary VARCHAR(500) NOT NULL DEFAULT '' AFTER group_sort,
  ADD COLUMN consumers TEXT NULL AFTER summary,
  ADD COLUMN assembly_mode VARCHAR(16) NOT NULL DEFAULT 'template' COMMENT 'template原样或模板渲染 / concat代码拼接上下文' AFTER consumers,
  ADD COLUMN assembly_desc VARCHAR(1000) NOT NULL DEFAULT '' AFTER assembly_mode,
  ADD COLUMN user_spec VARCHAR(1000) NOT NULL DEFAULT '' AFTER assembly_desc,
  ADD COLUMN sort_order INT NOT NULL DEFAULT 100 AFTER user_spec,
  ADD COLUMN enabled TINYINT(1) NOT NULL DEFAULT 1 AFTER sort_order,
  ADD COLUMN is_builtin TINYINT(1) NOT NULL DEFAULT 0 AFTER enabled,
  ADD COLUMN builtin_content MEDIUMTEXT NULL AFTER is_builtin,
  ADD COLUMN builtin_user_template MEDIUMTEXT NULL AFTER builtin_content,
  ADD COLUMN builtin_variables_json TEXT NULL AFTER builtin_user_template,
  ADD COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) AFTER updated_at,
  ADD INDEX idx_ai_prompt_group (group_code, sort_order),
  ADD INDEX idx_ai_prompt_type (object_type, enabled);

ALTER TABLE studio_ai_prompt_version
  ADD COLUMN user_template MEDIUMTEXT NULL AFTER content,
  ADD COLUMN variables_json TEXT NULL AFTER user_template;
