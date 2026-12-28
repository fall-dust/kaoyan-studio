-- 整卷重刷独立轮次存储：绝不覆盖首刷 studio_answer_record，也不触碰错题复现状态
CREATE TABLE IF NOT EXISTS studio_redo_round (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    uid VARCHAR(32) NOT NULL,
    paper_id BIGINT NOT NULL,
    view_id BIGINT NULL,
    round_no INT NOT NULL,
    title VARCHAR(180) NOT NULL DEFAULT '',
    status VARCHAR(24) NOT NULL DEFAULT 'IN_PROGRESS',
    total_score DECIMAL(7,2) NULL,
    max_score DECIMAL(7,2) NOT NULL DEFAULT 0,
    graded_count INT NOT NULL DEFAULT 0,
    item_count INT NOT NULL DEFAULT 0,
    pdf_url VARCHAR(500) NULL,
    started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    submitted_at DATETIME(3) NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_redo_round_no (uid, paper_id, round_no),
    KEY idx_redo_round_user_paper (uid, paper_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS studio_redo_item (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    round_id BIGINT NOT NULL,
    question_id BIGINT NOT NULL,
    user_answer MEDIUMTEXT NULL,
    got_score DECIMAL(6,2) NULL,
    max_score DECIMAL(6,2) NOT NULL DEFAULT 0,
    is_ok TINYINT(1) NOT NULL DEFAULT 0,
    note_md MEDIUMTEXT NULL,
    review_json JSON NULL,
    judged_at DATETIME(3) NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_redo_item (round_id, question_id),
    KEY idx_redo_item_round (round_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
