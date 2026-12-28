-- 错题复现体系重构（V28）：
-- 1) studio_wrong_pool_item：错题池成员唯一事实表（IN 在池 / OUT 手动移出，手动移出后答错不自动拉回）
-- 2) studio_drill_round / studio_drill_round_item：按科目隔离的复现轮次与轮次内四态（不跨科混刷、历史不回灌本轮）
-- 3) 迁移存量池成员与历史复现作答记录；旧 studio_drill_progress 标记废弃保留不删。

CREATE TABLE studio_wrong_pool_item (
    uid VARCHAR(32) NOT NULL,
    question_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'IN',
    source VARCHAR(32) NOT NULL DEFAULT 'MANUAL',
    wrong_count INT NOT NULL DEFAULT 0,
    last_wrong_at DATETIME(3) NULL,
    last_attempt_id BIGINT NULL,
    added_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (uid, question_id),
    KEY idx_wrong_pool_uid_status (uid, status, question_id),
    KEY idx_wrong_pool_q (question_id),
    CONSTRAINT chk_wrong_pool_status CHECK (status IN ('IN', 'OUT')),
    CONSTRAINT fk_wrong_pool_q FOREIGN KEY (question_id) REFERENCES studio_question (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='错题池成员表（唯一事实来源）';

CREATE TABLE studio_drill_round (
    id BIGINT NOT NULL AUTO_INCREMENT,
    uid VARCHAR(32) NOT NULL,
    round_no INT NOT NULL COMMENT '按 (uid, subject_code) 递增的轮次号；0 为迁移归档轮',
    subject_code VARCHAR(32) NOT NULL COMMENT '科目代码：408 / math / db / english（不跨科）',
    source_type VARCHAR(16) NOT NULL DEFAULT 'POOL' COMMENT 'POOL / VIEW / BANK',
    source_key VARCHAR(64) NOT NULL DEFAULT 'POOL' COMMENT '同一来源的复现键，如 POOL、VIEW:12、BANK:3',
    source_label VARCHAR(255) NOT NULL DEFAULT '',
    view_id BIGINT NULL,
    bank_id BIGINT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / FINISHED / SUPERSEDED',
    total_count INT NOT NULL DEFAULT 0,
    ok_count INT NOT NULL DEFAULT 0,
    wrong_count INT NOT NULL DEFAULT 0,
    skip_count INT NOT NULL DEFAULT 0,
    unseen_count INT NOT NULL DEFAULT 0,
    graded_count INT NOT NULL DEFAULT 0,
    earned_score DECIMAL(10,2) NOT NULL DEFAULT 0.00,
    full_score DECIMAL(10,2) NOT NULL DEFAULT 0.00,
    pdf_url VARCHAR(500) NULL,
    note VARCHAR(255) NULL,
    started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    finished_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_drill_round_sub_no (uid, subject_code, round_no),
    KEY idx_drill_round_source (uid, source_key, status),
    KEY idx_drill_round_view (view_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='错题复现轮次';

CREATE TABLE studio_drill_round_item (
    id BIGINT NOT NULL AUTO_INCREMENT,
    round_id BIGINT NOT NULL,
    question_id BIGINT NOT NULL,
    seq_no INT NOT NULL DEFAULT 1,
    label VARCHAR(40) NOT NULL DEFAULT '',
    max_score DECIMAL(6,2) NOT NULL DEFAULT 10.00,
    state VARCHAR(12) NOT NULL DEFAULT 'UNSEEN',
    got_score DECIMAL(6,2) NULL,
    user_answer MEDIUMTEXT NULL,
    images_json JSON NULL,
    review_json JSON NULL,
    note_md MEDIUMTEXT NULL,
    attempt_id BIGINT NULL,
    judged_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_drill_round_q (round_id, question_id),
    KEY idx_drill_round_item_q (question_id, state),
    CONSTRAINT chk_drill_item_state CHECK (state IN ('UNSEEN', 'OK', 'WRONG', 'SKIP')),
    CONSTRAINT fk_dri_round FOREIGN KEY (round_id) REFERENCES studio_drill_round (id) ON DELETE CASCADE,
    CONSTRAINT fk_dri_q FOREIGN KEY (question_id) REFERENCES studio_question (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='错题复现轮次明细与本轮四态';

-- A. 池成员迁移：meta.in_pool / meta.pool_manual_out + 错题库手工成员（手动移出优先）
INSERT INTO studio_wrong_pool_item(uid, question_id, status, source, added_at, updated_at)
SELECT m.uid, m.question_id,
       IF(m.pool_manual_out = 1, 'OUT', 'IN'),
       'MIGRATED',
       COALESCE(m.updated_at, NOW(3)), COALESCE(m.updated_at, NOW(3))
FROM studio_question_user_meta m
WHERE m.in_pool = 1 OR m.pool_manual_out = 1
ON DUPLICATE KEY UPDATE status = IF(VALUES(status) = 'OUT', 'OUT', status);

INSERT INTO studio_wrong_pool_item(uid, question_id, status, source)
SELECT b.uid, bi.question_id, 'IN', 'MIGRATED_BANK'
FROM studio_bank b
JOIN studio_bank_item bi ON bi.bank_id = b.id
WHERE b.kind = 'WRONG'
  AND NOT EXISTS (
      SELECT 1 FROM studio_question_user_meta m
      WHERE m.uid = b.uid AND m.question_id = bi.question_id AND m.pool_manual_out = 1
  )
ON DUPLICATE KEY UPDATE status = IF(status = 'OUT', 'OUT', status);

-- 历史复现最近结果为错但不在池的题目补入池（仍尊重手动移出 OUT）
INSERT INTO studio_wrong_pool_item(uid, question_id, status, source, last_attempt_id, last_wrong_at)
SELECT t.uid, t.question_id, 'IN', 'DRILL_WRONG', t.id, t.created_at
FROM studio_practice_attempt t
JOIN (
    SELECT uid, question_id, MAX(id) AS max_id
    FROM studio_practice_attempt
    WHERE scene = 'DRILL'
    GROUP BY uid, question_id
) last_pa ON last_pa.max_id = t.id
WHERE t.verdict = 'WRONG'
  AND NOT EXISTS (SELECT 1 FROM studio_wrong_pool_item p WHERE p.uid = t.uid AND p.question_id = t.question_id)
ON DUPLICATE KEY UPDATE wrong_count = wrong_count;

-- meta 镜像与池成员表严格一致（在池 in_pool=1, manual_out=0；手动移出 in_pool=0, manual_out=1）
INSERT IGNORE INTO studio_question_user_meta(uid, question_id, in_pool, pool_manual_out)
SELECT p.uid, p.question_id, IF(p.status = 'IN', 1, 0), IF(p.status = 'OUT', 1, 0)
FROM studio_wrong_pool_item p;

UPDATE studio_question_user_meta m
JOIN studio_wrong_pool_item p ON p.uid = m.uid AND p.question_id = m.question_id
SET m.in_pool = IF(p.status = 'IN', 1, 0), m.pool_manual_out = IF(p.status = 'OUT', 1, 0);

-- B. 历史复现作答迁移为每个 (uid, subject_code) 的归档轮（round_no=0, status=FINISHED，不回灌新轮次）
INSERT INTO studio_drill_round(
    uid, round_no, subject_code, source_type, source_key, source_label,
    status, started_at, finished_at, note
)
SELECT pa.uid, 0, q.subject_code, 'POOL', CONCAT('MIGRATED:', q.subject_code), '历史复现归档（迁移前记录）',
       'FINISHED', MIN(pa.created_at), MAX(pa.created_at), '迁移前历史作答归档，只作回看，不计入新轮进度'
FROM studio_practice_attempt pa
JOIN studio_question q ON q.id = pa.question_id AND q.subject_code IS NOT NULL
WHERE pa.scene = 'DRILL'
GROUP BY pa.uid, q.subject_code;

INSERT INTO studio_drill_round_item(
    round_id, question_id, seq_no, label, max_score, state, got_score,
    user_answer, images_json, review_json, note_md, attempt_id, judged_at, created_at, updated_at
)
SELECT r.id, t.question_id,
       ROW_NUMBER() OVER (PARTITION BY r.id ORDER BY t.id),
       t.label,
       t.max_score,
       t.verdict,
       t.score,
       t.content_md,
       t.images_json,
       t.ai_review_json,
       t.note_extract,
       t.id,
       t.created_at,
       t.created_at,
       t.created_at
FROM (
    SELECT pa.id, pa.uid, pa.question_id, pa.content_md, pa.images_json, pa.ai_review_json,
           pa.verdict, pa.score, pa.created_at,
           COALESCE(q.max_score, 10) AS max_score,
           COALESCE(NULLIF(q.qid, ''), CONCAT('Q-', q.id)) AS label,
           COALESCE(
               NULLIF(JSON_UNQUOTE(JSON_EXTRACT(pa.ai_review_json, '$.noteMd')), 'null'),
               NULLIF(JSON_UNQUOTE(JSON_EXTRACT(pa.ai_review_json, '$.comment')), 'null')
           ) AS note_extract,
           ROW_NUMBER() OVER (PARTITION BY pa.uid, pa.question_id ORDER BY pa.id DESC) AS rn
    FROM studio_practice_attempt pa
    JOIN studio_question q ON q.id = pa.question_id
    WHERE pa.scene = 'DRILL' AND pa.verdict IN ('OK', 'WRONG', 'SKIP')
) t
JOIN studio_drill_round r ON r.uid = t.uid AND r.round_no = 0
WHERE t.rn = 1;

UPDATE studio_drill_round r
JOIN (
    SELECT round_id,
           COUNT(*) AS total_cnt,
           SUM(state = 'OK') AS ok_cnt,
           SUM(state = 'WRONG') AS wrong_cnt,
           SUM(state = 'SKIP') AS skip_cnt,
           SUM(state = 'UNSEEN') AS unseen_cnt,
           SUM(state IN ('OK', 'WRONG')) AS graded_cnt,
           COALESCE(SUM(CASE WHEN state IN ('OK', 'WRONG') THEN got_score ELSE 0 END), 0) AS earned,
           COALESCE(SUM(max_score), 0) AS full_s
    FROM studio_drill_round_item
    GROUP BY round_id
) s ON s.round_id = r.id
SET r.total_count = s.total_cnt, r.ok_count = s.ok_cnt, r.wrong_count = s.wrong_cnt,
    r.skip_count = s.skip_cnt, r.unseen_count = s.unseen_cnt, r.graded_count = s.graded_cnt,
    r.earned_score = s.earned, r.full_score = s.full_s;

ALTER TABLE studio_drill_progress COMMENT = '已废弃：旧版按 view_id 的复现进度，V28 起由 studio_drill_round / item 取代';
