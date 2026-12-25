-- =====================================================================
-- 考研书斋 kaoyan-studio · 全新 ER 结构 V1（46 张业务表，studio_ 前缀隔离）
-- 无 Vfs / documents / state_entry KV 表，无来源试卷归属列，题库不分子系统科目
-- =====================================================================
SET NAMES utf8mb4;

-- ---------- 1. 账号 / RBAC ----------
CREATE TABLE studio_sys_user (
  id VARCHAR(32) NOT NULL COMMENT '用户ID(UUID/雪花)',
  username VARCHAR(48) NOT NULL,
  password_hash VARCHAR(100) NOT NULL,
  display_name VARCHAR(64) NOT NULL DEFAULT '',
  email VARCHAR(160) DEFAULT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  must_change TINYINT(1) NOT NULL DEFAULT 0,
  failed_count INT NOT NULL DEFAULT 0,
  locked_until DATETIME(3) DEFAULT NULL,
  last_login_at DATETIME(3) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_sys_role (
  id BIGINT NOT NULL AUTO_INCREMENT,
  code VARCHAR(48) NOT NULL,
  name VARCHAR(64) NOT NULL,
  descr VARCHAR(200) DEFAULT '',
  builtin TINYINT(1) NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_role_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_sys_permission (
  code VARCHAR(64) NOT NULL,
  grp VARCHAR(32) NOT NULL DEFAULT '',
  descr VARCHAR(200) DEFAULT '',
  PRIMARY KEY (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_sys_user_role (
  user_id VARCHAR(32) NOT NULL,
  role_id BIGINT NOT NULL,
  PRIMARY KEY (user_id, role_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_sys_role_permission (
  role_id BIGINT NOT NULL,
  permission_code VARCHAR(64) NOT NULL,
  PRIMARY KEY (role_id, permission_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- 2. 子系统（通用隔离容器）与菜单树 ----------
CREATE TABLE studio_subsystem (
  id BIGINT NOT NULL AUTO_INCREMENT,
  parent_id BIGINT DEFAULT NULL,
  code VARCHAR(40) NOT NULL,
  name VARCHAR(80) NOT NULL,
  short_name VARCHAR(40) DEFAULT '',
  icon VARCHAR(60) DEFAULT 'Folder',
  color VARCHAR(16) DEFAULT '#224D48',
  descr VARCHAR(300) DEFAULT '',
  visibility VARCHAR(16) NOT NULL DEFAULT 'PUBLIC',
  uid VARCHAR(32) DEFAULT NULL,
  status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
  sort_order INT NOT NULL DEFAULT 0,
  settings_json JSON DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_sub_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_menu_node (
  id BIGINT NOT NULL AUTO_INCREMENT,
  subsystem_id BIGINT NOT NULL,
  parent_id BIGINT DEFAULT NULL,
  title VARCHAR(120) NOT NULL,
  short_label VARCHAR(60) DEFAULT '',
  icon VARCHAR(60) DEFAULT 'Circle',
  view_key VARCHAR(80) DEFAULT NULL,
  node_type VARCHAR(20) NOT NULL DEFAULT 'PAGE',
  hidden TINYINT(1) NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  config_json JSON DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_menu_sub_parent (subsystem_id, parent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- 3. 题库 / 题目 / 标签（解耦，不按科目隔离） ----------
CREATE TABLE studio_bank_group (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL,
  name VARCHAR(60) NOT NULL,
  color VARCHAR(16) DEFAULT '#224D48',
  collapsed TINYINT(1) NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_bg_uid (uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_bank (
  id BIGINT NOT NULL AUTO_INCREMENT,
  code VARCHAR(64) NOT NULL,
  name VARCHAR(120) NOT NULL,
  kind VARCHAR(16) NOT NULL COMMENT 'WRONG唯一全局错题库 / PAPER试卷同名库 / CUSTOM自建库',
  group_id BIGINT DEFAULT NULL COMMENT '展示层分组，不作数据隔离',
  paper_id BIGINT DEFAULT NULL,
  color VARCHAR(16) DEFAULT '#224D48',
  descr VARCHAR(300) DEFAULT '',
  builtin TINYINT(1) NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_bank_code (code),
  KEY idx_bank_group (group_id),
  UNIQUE KEY uk_bank_paper (paper_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_bank_item (
  id BIGINT NOT NULL AUTO_INCREMENT,
  bank_id BIGINT NOT NULL,
  question_id BIGINT NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  created_by VARCHAR(32) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_bank_q (bank_id, question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_question (
  id BIGINT NOT NULL AUTO_INCREMENT,
  qid VARCHAR(80) NOT NULL COMMENT '全局唯一题号，如2009-1',
  q_type VARCHAR(16) NOT NULL DEFAULT 'choice',
  section VARCHAR(60) DEFAULT '',
  part VARCHAR(40) DEFAULT '',
  sub_no VARCHAR(40) DEFAULT '',
  chapter_name VARCHAR(120) DEFAULT '',
  book_name VARCHAR(120) DEFAULT '',
  max_score DECIMAL(6,2) NOT NULL DEFAULT 1.00,
  stem_md MEDIUMTEXT NOT NULL COMMENT 'Markdown题干（内嵌原卷HTML/SVG原样保留）',
  opts_json JSON DEFAULT NULL,
  answer_md MEDIUMTEXT,
  analysis_md MEDIUMTEXT,
  figures_json JSON DEFAULT NULL COMMENT '多图列表[{id,svg,url,caption,pos}]自由位置',
  modules_json JSON DEFAULT NULL COMMENT '题卡自定义模块值',
  meta_json JSON DEFAULT NULL COMMENT '非核心元数据收纳(yd/kpnote/pages等)',
  source_note VARCHAR(200) DEFAULT '' COMMENT '原卷出处次级小字备注，不作分类',
  qrev BIGINT NOT NULL DEFAULT 1,
  created_by VARCHAR(32) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_qid (qid),
  KEY idx_q_type (q_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_tag_category (
  id BIGINT NOT NULL AUTO_INCREMENT,
  name VARCHAR(60) NOT NULL,
  color VARCHAR(16) NOT NULL DEFAULT '#224D48',
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_tc_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_tag (
  id BIGINT NOT NULL AUTO_INCREMENT,
  category_id BIGINT NOT NULL,
  name VARCHAR(60) NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_tag_cat_name (category_id, name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_question_tag (
  question_id BIGINT NOT NULL,
  tag_id BIGINT NOT NULL,
  PRIMARY KEY (question_id, tag_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_question_user_meta (
  uid VARCHAR(32) NOT NULL,
  question_id BIGINT NOT NULL,
  starred TINYINT(1) NOT NULL DEFAULT 0,
  personal_note TEXT,
  chapter_override VARCHAR(120) DEFAULT '',
  in_pool TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否在错题池',
  pool_manual_out TINYINT(1) NOT NULL DEFAULT 0 COMMENT '手动移出错题池覆盖',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (uid, question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- 4. 试卷 / 视图与挂载 / 判卷与复现 ----------
CREATE TABLE studio_paper (
  id BIGINT NOT NULL AUTO_INCREMENT,
  code VARCHAR(64) NOT NULL,
  title VARCHAR(200) NOT NULL,
  year INT DEFAULT NULL,
  category VARCHAR(32) DEFAULT '',
  headline VARCHAR(200) DEFAULT '',
  full_score DECIMAL(7,2) NOT NULL DEFAULT 150.00,
  q_count INT NOT NULL DEFAULT 0,
  score_rule_json JSON DEFAULT NULL,
  extra_json JSON DEFAULT NULL,
  view_key VARCHAR(80) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_paper_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_view_def (
  id BIGINT NOT NULL AUTO_INCREMENT,
  view_key VARCHAR(80) NOT NULL,
  name VARCHAR(120) NOT NULL,
  icon VARCHAR(60) DEFAULT 'LayoutGrid',
  renderer VARCHAR(40) NOT NULL DEFAULT 'mounted',
  kind VARCHAR(24) NOT NULL DEFAULT 'MOUNT',
  subsystem_id BIGINT DEFAULT NULL,
  paper_id BIGINT DEFAULT NULL,
  config_json JSON DEFAULT NULL,
  enabled TINYINT(1) NOT NULL DEFAULT 1,
  sort_order INT NOT NULL DEFAULT 0,
  created_by VARCHAR(32) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_view_key (view_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_view_bank (
  view_id BIGINT NOT NULL,
  bank_id BIGINT NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  PRIMARY KEY (view_id, bank_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_view_question (
  view_id BIGINT NOT NULL,
  question_id BIGINT NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  PRIMARY KEY (view_id, question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_answer_record (
  uid VARCHAR(32) NOT NULL,
  question_id BIGINT NOT NULL,
  paper_id BIGINT DEFAULT NULL,
  got_score DECIMAL(6,2) NOT NULL DEFAULT 0,
  max_score DECIMAL(6,2) NOT NULL DEFAULT 0,
  is_ok TINYINT(1) NOT NULL DEFAULT 0,
  user_answer MEDIUMTEXT,
  user_ans_html MEDIUMTEXT,
  review_json JSON DEFAULT NULL,
  loss_json JSON DEFAULT NULL,
  fix_json JSON DEFAULT NULL,
  solution_md MEDIUMTEXT,
  note_md MEDIUMTEXT,
  judged_at DATETIME(3) DEFAULT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (uid, question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_practice_attempt (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL,
  question_id BIGINT NOT NULL,
  drill_view_id BIGINT DEFAULT NULL,
  scene VARCHAR(20) NOT NULL DEFAULT 'DRILL',
  content_md MEDIUMTEXT,
  images_json JSON DEFAULT NULL,
  verdict VARCHAR(12) NOT NULL COMMENT 'OK / WRONG / SKIP 四态中的三终态',
  score DECIMAL(6,2) DEFAULT NULL,
  ai_review_json JSON DEFAULT NULL COMMENT 'AI复核结论仅存复现历史，不回写首刷档案',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_pa_uid_q (uid, question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_drill_state (
  uid VARCHAR(32) NOT NULL,
  question_id BIGINT NOT NULL,
  state VARCHAR(12) NOT NULL DEFAULT 'UNSEEN' COMMENT 'UNSEEN/OK/WRONG/SKIP 仅四态',
  last_attempt_id BIGINT DEFAULT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (uid, question_id),
  CONSTRAINT chk_drill_state CHECK (state IN ('UNSEEN','OK','WRONG','SKIP'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_drill_progress (
  uid VARCHAR(32) NOT NULL,
  view_id BIGINT NOT NULL,
  queue_json JSON DEFAULT NULL,
  current_qid VARCHAR(80) DEFAULT NULL,
  round_no INT NOT NULL DEFAULT 1,
  finished TINYINT(1) NOT NULL DEFAULT 0,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (uid, view_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_study_time_log (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL,
  question_id BIGINT DEFAULT NULL,
  seconds INT NOT NULL,
  source VARCHAR(30) DEFAULT 'manual',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_stl_uid_time (uid, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_paper_score (
  uid VARCHAR(32) NOT NULL,
  paper_id BIGINT NOT NULL,
  earned DECIMAL(7,2) NOT NULL DEFAULT 0,
  graded_at DATETIME(3) DEFAULT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (uid, paper_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- 5. AI 工坊 ----------
CREATE TABLE studio_ai_provider (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) DEFAULT NULL COMMENT 'NULL为全局共享，非空为用户私有',
  name VARCHAR(80) NOT NULL,
  base_url VARCHAR(300) NOT NULL,
  api_key_cipher VARCHAR(600) DEFAULT '',
  model VARCHAR(80) NOT NULL,
  enabled TINYINT(1) NOT NULL DEFAULT 1,
  is_active TINYINT(1) NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  extra_json JSON DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_ai_prompt (
  id BIGINT NOT NULL AUTO_INCREMENT,
  slot_key VARCHAR(64) NOT NULL,
  title VARCHAR(120) DEFAULT '',
  current_version_id BIGINT DEFAULT NULL,
  updated_by VARCHAR(32) DEFAULT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_prompt_slot (slot_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_ai_prompt_version (
  id BIGINT NOT NULL AUTO_INCREMENT,
  prompt_id BIGINT NOT NULL,
  version_no INT NOT NULL,
  content MEDIUMTEXT NOT NULL,
  note VARCHAR(200) DEFAULT '',
  created_by VARCHAR(32) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_ai_answer_version (
  id BIGINT NOT NULL AUTO_INCREMENT,
  question_id BIGINT NOT NULL,
  version_code VARCHAR(80) NOT NULL,
  label VARCHAR(120) DEFAULT '',
  model VARCHAR(80) DEFAULT '',
  scope_json JSON DEFAULT NULL,
  blocks_json JSON DEFAULT NULL COMMENT 'AI模块块序列(支持Markdown块+图片块混排)',
  is_active TINYINT(1) NOT NULL DEFAULT 0,
  created_by VARCHAR(64) DEFAULT '',
  created_at DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_q_ver (question_id, version_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_ai_task (
  id BIGINT NOT NULL AUTO_INCREMENT,
  task_code VARCHAR(64) NOT NULL,
  question_id BIGINT DEFAULT NULL,
  kind VARCHAR(40) NOT NULL DEFAULT 'CARD',
  state VARCHAR(20) NOT NULL DEFAULT 'PENDING',
  model VARCHAR(80) DEFAULT '',
  uid VARCHAR(32) DEFAULT NULL,
  total_steps INT NOT NULL DEFAULT 0,
  finished_steps INT NOT NULL DEFAULT 0,
  detail_json JSON DEFAULT NULL,
  created_by VARCHAR(32) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  started_at DATETIME(3) DEFAULT NULL,
  finished_at DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_task_code (task_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_ai_task_step (
  id BIGINT NOT NULL AUTO_INCREMENT,
  task_id BIGINT NOT NULL,
  step_key VARCHAR(40) NOT NULL,
  title VARCHAR(100) DEFAULT '',
  step_order INT NOT NULL DEFAULT 0,
  state VARCHAR(20) NOT NULL DEFAULT 'PENDING',
  prompt_text MEDIUMTEXT,
  output_text MEDIUMTEXT,
  thinking_text MEDIUMTEXT,
  retry_count INT NOT NULL DEFAULT 0,
  started_at DATETIME(3) DEFAULT NULL,
  finished_at DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_task_step (task_id, step_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_ai_chat_session (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL,
  title VARCHAR(200) NOT NULL DEFAULT '新会话',
  context_view_key VARCHAR(80) DEFAULT NULL,
  draft_json JSON DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_acs_uid (uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_ai_chat_message (
  id BIGINT NOT NULL AUTO_INCREMENT,
  session_id BIGINT NOT NULL,
  role VARCHAR(16) NOT NULL,
  content MEDIUMTEXT NOT NULL,
  meta_json JSON DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- 6. 题卡模块 / 自定义数据模块 / 知识库 ----------
CREATE TABLE studio_card_module (
  id BIGINT NOT NULL AUTO_INCREMENT,
  code VARCHAR(64) NOT NULL,
  slot VARCHAR(40) NOT NULL DEFAULT '',
  title VARCHAR(80) NOT NULL,
  descr TEXT,
  tone VARCHAR(30) DEFAULT '',
  color VARCHAR(16) DEFAULT '',
  is_fixed TINYINT(1) NOT NULL DEFAULT 0,
  enabled_by_default BIT NOT NULL DEFAULT 1,
  is_multiple TINYINT(1) NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  preset_md MEDIUMTEXT,
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_card_module_field (
  id BIGINT NOT NULL AUTO_INCREMENT,
  module_id BIGINT NOT NULL,
  field_key VARCHAR(40) NOT NULL,
  label VARCHAR(60) DEFAULT '',
  rows_count INT NOT NULL DEFAULT 2,
  placeholder VARCHAR(200) DEFAULT '',
  hint VARCHAR(200) DEFAULT '',
  wide TINYINT(1) NOT NULL DEFAULT 0,
  mono TINYINT(1) NOT NULL DEFAULT 0,
  required TINYINT(1) NOT NULL DEFAULT 0,
  fallback TINYINT(1) NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_mod_field (module_id, field_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_data_module (
  id BIGINT NOT NULL AUTO_INCREMENT,
  code VARCHAR(64) NOT NULL,
  title VARCHAR(80) NOT NULL,
  short_name VARCHAR(60) DEFAULT '',
  descr TEXT,
  icon VARCHAR(60) DEFAULT 'Database',
  id_prefix VARCHAR(20) DEFAULT 'R',
  title_field VARCHAR(60) DEFAULT '',
  config_json JSON DEFAULT NULL,
  record_seq BIGINT NOT NULL DEFAULT 0,
  deleted_at DATETIME DEFAULT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_dm_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_data_module_field (
  id BIGINT NOT NULL AUTO_INCREMENT,
  module_id BIGINT NOT NULL,
  field_key VARCHAR(60) NOT NULL,
  label VARCHAR(80) DEFAULT '',
  field_type VARCHAR(24) DEFAULT 'text',
  required TINYINT(1) NOT NULL DEFAULT 0,
  max_len INT DEFAULT NULL,
  min_val INT DEFAULT NULL,
  is_unique TINYINT(1) NOT NULL DEFAULT 0,
  default_json JSON DEFAULT NULL,
  group_label VARCHAR(60) DEFAULT '',
  hint VARCHAR(200) DEFAULT '',
  options_json JSON DEFAULT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_dmf_mod_key (module_id, field_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_data_module_record (
  id BIGINT NOT NULL AUTO_INCREMENT,
  module_id BIGINT NOT NULL,
  record_key VARCHAR(80) NOT NULL,
  body_json JSON NOT NULL,
  sort_order BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_dmr_mod_key (module_id, record_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_kb_doc (
  id BIGINT NOT NULL AUTO_INCREMENT,
  space_key VARCHAR(60) NOT NULL DEFAULT 'default',
  uid VARCHAR(32) NOT NULL,
  title VARCHAR(200) NOT NULL,
  category VARCHAR(60) DEFAULT '',
  content_md MEDIUMTEXT NOT NULL,
  pinned TINYINT(1) NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_kb_space (space_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- 7. 个人资料 / 每日一句 / 文件 / 审计 / 回撤 ----------
CREATE TABLE studio_profile (
  user_id VARCHAR(32) NOT NULL,
  name VARCHAR(80) DEFAULT '',
  gender VARCHAR(16) DEFAULT '',
  birthday DATE DEFAULT NULL,
  phone VARCHAR(40) DEFAULT '',
  email VARCHAR(120) DEFAULT '',
  city VARCHAR(60) DEFAULT '',
  hometown VARCHAR(60) DEFAULT '',
  school VARCHAR(120) DEFAULT '',
  major VARCHAR(120) DEFAULT '',
  degree VARCHAR(40) DEFAULT '',
  grade VARCHAR(40) DEFAULT '',
  target_school VARCHAR(120) DEFAULT '',
  target_major VARCHAR(120) DEFAULT '',
  target_region VARCHAR(60) DEFAULT '',
  target_type VARCHAR(40) DEFAULT '',
  target_code VARCHAR(40) DEFAULT '',
  exam_name VARCHAR(120) DEFAULT '',
  exam_date DATE DEFAULT NULL,
  prep_start DATE DEFAULT NULL,
  exam_room VARCHAR(120) DEFAULT '',
  daily_goal_hours DECIMAL(4,1) DEFAULT NULL,
  daily_goal_qs INT DEFAULT NULL,
  subjects_json JSON DEFAULT NULL,
  extra_json JSON DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_daily_category (
  id BIGINT NOT NULL AUTO_INCREMENT,
  code VARCHAR(64) NOT NULL,
  label VARCHAR(80) NOT NULL,
  work VARCHAR(120) DEFAULT '',
  kind VARCHAR(30) DEFAULT '',
  enabled TINYINT(1) NOT NULL DEFAULT 1,
  sort_order INT NOT NULL DEFAULT 0,
  comment_enabled TINYINT(1) NOT NULL DEFAULT 0,
  comment TEXT,
  descr TEXT,
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_daily_line (
  id BIGINT NOT NULL AUTO_INCREMENT,
  category_id BIGINT NOT NULL,
  text TEXT NOT NULL,
  character_name VARCHAR(80) DEFAULT '',
  source VARCHAR(120) DEFAULT '',
  note TEXT,
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_daily_quote_day (
  id BIGINT NOT NULL AUTO_INCREMENT,
  day_date DATE NOT NULL,
  category_id BIGINT NOT NULL,
  line_id BIGINT DEFAULT NULL,
  text TEXT,
  comment TEXT,
  verified TINYINT(1) NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_day_cat (day_date, category_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_sys_file (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) DEFAULT NULL,
  original_name VARCHAR(255) DEFAULT '',
  rel_path VARCHAR(300) NOT NULL,
  mime VARCHAR(80) DEFAULT '',
  size_bytes BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_file_path (rel_path)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_audit_log (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) DEFAULT NULL,
  username VARCHAR(48) DEFAULT '',
  action VARCHAR(60) NOT NULL,
  target_type VARCHAR(40) DEFAULT '',
  target_id VARCHAR(80) DEFAULT '',
  detail_json JSON DEFAULT NULL,
  ip VARCHAR(64) DEFAULT '',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_al_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE studio_undo_batch (
  id BIGINT NOT NULL AUTO_INCREMENT,
  batch_code VARCHAR(40) NOT NULL,
  uid VARCHAR(32) DEFAULT NULL,
  action_type VARCHAR(40) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'EXECUTED' COMMENT 'PREVIEW / EXECUTED / UNDONE',
  summary VARCHAR(300) DEFAULT '',
  impact_json JSON DEFAULT NULL,
  snapshot_json LONGTEXT,
  expires_at DATETIME(3) DEFAULT NULL,
  undone_at DATETIME(3) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_undo_code (batch_code),
  KEY idx_undo_uid_status (uid, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;


CREATE TABLE studio_report_file (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uid VARCHAR(32) NOT NULL,
  title VARCHAR(200) NOT NULL,
  kind VARCHAR(40) NOT NULL DEFAULT 'grading',
  rel_path VARCHAR(300) NOT NULL,
  scope_label VARCHAR(120) DEFAULT '',
  paper_id BIGINT DEFAULT NULL,
  meta_json JSON DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_rf_uid (uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- 集中添加外键约束（无顺序依赖） ----------
ALTER TABLE studio_sys_user_role ADD CONSTRAINT fk_ur_user FOREIGN KEY (user_id) REFERENCES studio_sys_user(id) ON DELETE CASCADE;
ALTER TABLE studio_sys_user_role ADD CONSTRAINT fk_ur_role FOREIGN KEY (role_id) REFERENCES studio_sys_role(id) ON DELETE CASCADE;
ALTER TABLE studio_sys_role_permission ADD CONSTRAINT fk_rp_role FOREIGN KEY (role_id) REFERENCES studio_sys_role(id) ON DELETE CASCADE;
ALTER TABLE studio_menu_node ADD CONSTRAINT fk_menu_sub FOREIGN KEY (subsystem_id) REFERENCES studio_subsystem(id) ON DELETE CASCADE;
ALTER TABLE studio_bank ADD CONSTRAINT fk_bank_paper FOREIGN KEY (paper_id) REFERENCES studio_paper(id) ON DELETE SET NULL;
ALTER TABLE studio_bank_item ADD CONSTRAINT fk_bi_bank FOREIGN KEY (bank_id) REFERENCES studio_bank(id) ON DELETE CASCADE;
ALTER TABLE studio_bank_item ADD CONSTRAINT fk_bi_q FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;
ALTER TABLE studio_tag ADD CONSTRAINT fk_tag_cat FOREIGN KEY (category_id) REFERENCES studio_tag_category(id) ON DELETE CASCADE;
ALTER TABLE studio_question_tag ADD CONSTRAINT fk_qt_q FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;
ALTER TABLE studio_question_tag ADD CONSTRAINT fk_qt_t FOREIGN KEY (tag_id) REFERENCES studio_tag(id) ON DELETE CASCADE;
ALTER TABLE studio_question_user_meta ADD CONSTRAINT fk_qum_q FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;
ALTER TABLE studio_view_def ADD CONSTRAINT fk_vd_paper FOREIGN KEY (paper_id) REFERENCES studio_paper(id) ON DELETE SET NULL;
ALTER TABLE studio_view_bank ADD CONSTRAINT fk_vb_view FOREIGN KEY (view_id) REFERENCES studio_view_def(id) ON DELETE CASCADE;
ALTER TABLE studio_view_bank ADD CONSTRAINT fk_vb_bank FOREIGN KEY (bank_id) REFERENCES studio_bank(id) ON DELETE CASCADE;
ALTER TABLE studio_view_question ADD CONSTRAINT fk_vq_view FOREIGN KEY (view_id) REFERENCES studio_view_def(id) ON DELETE CASCADE;
ALTER TABLE studio_view_question ADD CONSTRAINT fk_vq_q FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;
ALTER TABLE studio_ai_prompt_version ADD CONSTRAINT fk_apv_p FOREIGN KEY (prompt_id) REFERENCES studio_ai_prompt(id) ON DELETE CASCADE;
ALTER TABLE studio_ai_answer_version ADD CONSTRAINT fk_aav_q FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;
ALTER TABLE studio_ai_task_step ADD CONSTRAINT fk_ats_t FOREIGN KEY (task_id) REFERENCES studio_ai_task(id) ON DELETE CASCADE;
ALTER TABLE studio_ai_chat_message ADD CONSTRAINT fk_acm_s FOREIGN KEY (session_id) REFERENCES studio_ai_chat_session(id) ON DELETE CASCADE;
ALTER TABLE studio_card_module_field ADD CONSTRAINT fk_cmf_m FOREIGN KEY (module_id) REFERENCES studio_card_module(id) ON DELETE CASCADE;
ALTER TABLE studio_data_module_field ADD CONSTRAINT fk_dmf_m FOREIGN KEY (module_id) REFERENCES studio_data_module(id) ON DELETE CASCADE;
ALTER TABLE studio_data_module_record ADD CONSTRAINT fk_dmr_m FOREIGN KEY (module_id) REFERENCES studio_data_module(id) ON DELETE CASCADE;
ALTER TABLE studio_daily_line ADD CONSTRAINT fk_dl_cat FOREIGN KEY (category_id) REFERENCES studio_daily_category(id) ON DELETE CASCADE;
