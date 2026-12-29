-- 公共句核对意见处理闭环：
-- status: open 待处理 / resolved 已处理结案 / rejected 已驳回（管理员处理前保留，处理后不计入待处理反馈数与自动降级保护阈值）。
ALTER TABLE studio_daily_line_feedback
    ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'open' AFTER note,
    ADD COLUMN handled_at DATETIME(3) NULL AFTER status,
    ADD COLUMN handle_note VARCHAR(255) NOT NULL DEFAULT '' AFTER handled_at,
    ADD KEY idx_daily_feedback_line_status (line_id, status);
