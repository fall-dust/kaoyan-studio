-- 每日一句公共句核对反馈：普通用户可参与核对（提交确认无误/疑点说明），但不直接改写公共句 verified 裁决状态。
CREATE TABLE IF NOT EXISTS studio_daily_line_feedback (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    line_id BIGINT NOT NULL,
    uid VARCHAR(40) NOT NULL,
    verdict VARCHAR(16) NOT NULL DEFAULT 'ok',
    note VARCHAR(500) NOT NULL DEFAULT '',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_daily_feedback_line_uid (line_id, uid),
    KEY idx_daily_feedback_line (line_id),
    CONSTRAINT fk_daily_feedback_line FOREIGN KEY (line_id) REFERENCES studio_daily_line(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
