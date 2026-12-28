-- 新版 AI 精讲批量任务（一键解析等场景）：串行队列池 + 断点状态落库 + 不重复生成已有生效精讲
CREATE TABLE IF NOT EXISTS studio_tutor_batch (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    uid VARCHAR(32) NOT NULL,
    scope VARCHAR(16) NOT NULL DEFAULT 'USER',
    state VARCHAR(24) NOT NULL DEFAULT 'RUNNING',
    total_count INT NOT NULL DEFAULT 0,
    done_count INT NOT NULL DEFAULT 0,
    success_count INT NOT NULL DEFAULT 0,
    failed_count INT NOT NULL DEFAULT 0,
    skipped_count INT NOT NULL DEFAULT 0,
    cancel_requested TINYINT(1) NOT NULL DEFAULT 0,
    feedback VARCHAR(1200) NULL,
    detail_json JSON NULL,
    started_at DATETIME(3) NULL,
    finished_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_tutor_batch_uid (uid, id),
    KEY idx_tutor_batch_state (state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

ALTER TABLE studio_tutor_run ADD COLUMN batch_id BIGINT NULL AFTER question_id;
CREATE INDEX idx_tutor_run_batch ON studio_tutor_run (batch_id);
