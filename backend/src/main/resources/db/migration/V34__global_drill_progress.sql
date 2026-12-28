-- 取消轮次概念：复现进度全局一题一份（以 studio_drill_state 为唯一事实源）
-- 1) studio_drill_state 增加未提交草稿列（草稿与已提交存档物理隔离，提交后作答不可更改）
-- 2) studio_drill_state_log：非作答类状态变迁审计表（SKIP / UNSKIP / RESET_UNSEEN），支撑「跳过可回撤」且不删改任何已提交作答档案
-- 3) 存量作答档案 studio_practice_attempt（scene='DRILL'）原样保留；旧轮次表 studio_drill_round / _item 仅作历史批次只读归档，不再写入

ALTER TABLE studio_drill_state
    ADD COLUMN draft_answer MEDIUMTEXT NULL COMMENT '当前未提交的作答草稿（与已提交存档隔离）',
    ADD COLUMN draft_active TINYINT(1) NOT NULL DEFAULT 0 COMMENT '1=处于重新作答/首次作答草稿模式；0=锁定展示上次提交存档',
    ADD COLUMN record_count INT NOT NULL DEFAULT 0 COMMENT '该题累计作答档案条数（studio_practice_attempt 中 scene=DRILL 的条数）';

-- 从未提交过作答档案的题目默认直接处于可写草稿模式，无需先点「开始」
UPDATE studio_drill_state ds
SET ds.draft_active = 1
WHERE ds.last_attempt_id IS NULL AND ds.state = 'UNSEEN';

-- 兜底：四态非 UNSEEN 但 last_attempt_id 为空的题目，回填最近一次非跳过的作答档案
UPDATE studio_drill_state ds
JOIN (
    SELECT uid, question_id, MAX(id) AS mid
    FROM studio_practice_attempt
    WHERE scene = 'DRILL' AND verdict IN ('OK', 'WRONG')
    GROUP BY uid, question_id
) t ON t.uid = ds.uid AND t.question_id = ds.question_id
SET ds.last_attempt_id = t.mid
WHERE ds.state IN ('OK', 'WRONG') AND ds.last_attempt_id IS NULL;

-- 回填累计留档条数
UPDATE studio_drill_state ds
JOIN (
    SELECT uid, question_id, COUNT(*) AS cnt
    FROM studio_practice_attempt
    WHERE scene = 'DRILL'
    GROUP BY uid, question_id
) c ON c.uid = ds.uid AND c.question_id = ds.question_id
SET ds.record_count = c.cnt;

CREATE TABLE studio_drill_state_log (
    id BIGINT NOT NULL AUTO_INCREMENT,
    uid VARCHAR(32) NOT NULL,
    question_id BIGINT NOT NULL,
    action VARCHAR(24) NOT NULL COMMENT 'SKIP 跳过 / UNSKIP 撤回跳过 / RESET_UNSEEN 重置为未复现',
    before_state VARCHAR(12) NULL,
    before_attempt_id BIGINT NULL,
    after_attempt_id BIGINT NULL,
    detail VARCHAR(500) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_dsl_uid_q (uid, question_id, id),
    CONSTRAINT chk_dsl_action CHECK (action IN ('SKIP', 'UNSKIP', 'RESET_UNSEEN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='全局复现进度操作留痕（不改删作答档案）';
