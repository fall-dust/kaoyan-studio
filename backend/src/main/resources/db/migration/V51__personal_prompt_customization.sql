-- V51: 个人提示词定制（全局默认 + 个人覆盖/偏好追加）与系统协议片段绑定

ALTER TABLE studio_ai_prompt
  ADD COLUMN allow_personal TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否开放普通用户个人定制' AFTER enabled,
  ADD COLUMN protocol_fragment_key VARCHAR(64) NULL COMMENT '绑定的输出协议片段 slot_key（运行时强制注入兜底）' AFTER builtin_variables_json,
  ADD INDEX idx_ai_prompt_allow_personal (allow_personal, enabled);

CREATE TABLE studio_prompt_personal (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL COMMENT '个人归属 uid',
  slot_key VARCHAR(64) NOT NULL COMMENT '绑定的全局提示词槽位 key',
  override_enabled TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否启用个人私有副本覆盖全局正文',
  extra_instruction TEXT NULL COMMENT '个人偏好/风格补充（追加到生效 User 尾部）',
  current_version_id BIGINT NULL COMMENT '当前使用的个人版本 ID',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_prompt_personal_uid_slot (uid, slot_key),
  KEY idx_prompt_personal_uid (uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户个人提示词配置';

CREATE TABLE studio_prompt_personal_version (
  id BIGINT NOT NULL AUTO_INCREMENT,
  personal_id BIGINT NOT NULL,
  version_no INT NOT NULL,
  content MEDIUMTEXT NOT NULL,
  user_template MEDIUMTEXT NULL,
  variables_json TEXT NULL,
  note VARCHAR(300) NOT NULL DEFAULT '',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_prompt_personal_ver (personal_id, version_no),
  CONSTRAINT fk_prompt_personal_version_owner FOREIGN KEY (personal_id)
    REFERENCES studio_prompt_personal (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户个人提示词私有副本版本';

-- 默认开放个人定制的 14 个 RUNTIME 槽位（provider_ping 不开放）
UPDATE studio_ai_prompt SET allow_personal=1 WHERE object_type='RUNTIME' AND slot_key <> 'provider_ping';

-- 默认绑定不可违背的输出协议片段
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_grade_subjective' WHERE slot_key='grade_subjective';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_grade_english' WHERE slot_key='grade_english';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_drill' WHERE slot_key='drill_vision';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_tutor_facts' WHERE slot_key='tutor_facts';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_tutor_plan' WHERE slot_key='tutor_plan';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_tutor_write' WHERE slot_key='tutor_write';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_tutor_review' WHERE slot_key='tutor_review';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_tutor_fix' WHERE slot_key='tutor_fix';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_tutor_fixdia' WHERE slot_key='tutor_fixdia';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_daily_generate' WHERE slot_key='daily_generate';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_daily_check' WHERE slot_key='daily_check';
UPDATE studio_ai_prompt SET protocol_fragment_key='frag_proto_daily_parse' WHERE slot_key='daily_parse';
