-- AI 精讲从零原生设计：以 body 为核心的块序列文档 + 版本化生效/回滚 + 固定 DAG 运行记录
CREATE TABLE IF NOT EXISTS studio_tutor_doc (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    question_id BIGINT NOT NULL,
    version_no INT NOT NULL,
    scope VARCHAR(16) NOT NULL DEFAULT 'USER',
    uid VARCHAR(32) NOT NULL DEFAULT '',
    run_id BIGINT NULL,
    label VARCHAR(200) NOT NULL DEFAULT '',
    model VARCHAR(80) NOT NULL DEFAULT '',
    doc_json JSON NOT NULL,
    is_active TINYINT(1) NOT NULL DEFAULT 0,
    created_by VARCHAR(32) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_tutor_ver (question_id, scope, uid, version_no),
    KEY idx_tutor_lookup (question_id, scope, uid, is_active)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS studio_tutor_run (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    question_id BIGINT NOT NULL,
    uid VARCHAR(32) NOT NULL,
    scope VARCHAR(16) NOT NULL DEFAULT 'USER',
    model VARCHAR(80) NOT NULL DEFAULT '',
    provider_id BIGINT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'RUNNING',
    feedback VARCHAR(1200) NULL,
    plan_json JSON NULL,
    facts_json JSON NULL,
    derived_json JSON NULL,
    draft_blocks_json JSON NULL,
    vision_used TINYINT(1) NOT NULL DEFAULT 0,
    doc_version_id BIGINT NULL,
    current_step VARCHAR(60) NULL,
    error_msg VARCHAR(1500) NULL,
    cancel_requested TINYINT(1) NOT NULL DEFAULT 0,
    started_at DATETIME(3) NULL,
    finished_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_tutor_run_q (question_id, uid),
    KEY idx_tutor_run_state (state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS studio_tutor_step (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    run_id BIGINT NOT NULL,
    step_key VARCHAR(48) NOT NULL,
    title VARCHAR(140) NOT NULL,
    step_order INT NOT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    prompt_text MEDIUMTEXT NULL,
    output_text MEDIUMTEXT NULL,
    reasoning_text MEDIUMTEXT NULL,
    error_msg VARCHAR(1500) NULL,
    retry_count INT NOT NULL DEFAULT 0,
    started_at DATETIME(3) NULL,
    finished_at DATETIME(3) NULL,
    UNIQUE KEY uk_tutor_step (run_id, step_key),
    KEY idx_tutor_step_run (run_id, step_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
