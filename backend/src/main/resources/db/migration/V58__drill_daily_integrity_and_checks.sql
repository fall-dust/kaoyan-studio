-- V58: 复现状态/作答流水外键、每日一句抽取与核对意见撤回一致性、核心数值 CHECK
-- 原则：活跃可变状态随题/随句维护引用完整性；删除句子的抽取记录解除关联但保留抽取历史，撤回时恢复原关联。

-- 1) 清理题目方向孤儿（当前预期为 0，保留幂等保护）
DELETE ds
FROM studio_drill_state ds
LEFT JOIN studio_question q ON q.id = ds.question_id
WHERE q.id IS NULL;

DELETE pa
FROM studio_practice_attempt pa
LEFT JOIN studio_question q ON q.id = pa.question_id
WHERE q.id IS NULL;

-- 2) 每日一句抽取记录：保留抽取行与评语，原句子不存在时解除 line_id 关联
ALTER TABLE studio_daily_draw MODIFY line_id BIGINT NULL;

UPDATE studio_daily_draw d
LEFT JOIN studio_daily_line l ON l.id = d.line_id
SET d.line_id = NULL
WHERE d.line_id IS NOT NULL AND l.id IS NULL;

-- 3) 活跃关系外键（统一删除入口负责显式快照；直写 SQL 由外键兜底）
ALTER TABLE studio_drill_state
  ADD CONSTRAINT fk_ds_question FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;

ALTER TABLE studio_practice_attempt
  ADD CONSTRAINT fk_pa_question FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;

ALTER TABLE studio_daily_draw
  ADD CONSTRAINT fk_dd_line FOREIGN KEY (line_id) REFERENCES studio_daily_line(id) ON DELETE SET NULL;

-- 4) 已核验全库现存数据零违规的核心数值/标记 CHECK（不改动已有四态 CHECK）
ALTER TABLE studio_question
  ADD CONSTRAINT chk_q_max_score_pos CHECK (max_score >= 0);

ALTER TABLE studio_study_session
  ADD CONSTRAINT chk_ss_core_bounds CHECK (
    total_score >= 0 AND max_score >= 0
    AND graded_count >= 0 AND item_count >= 0
    AND graded_count <= item_count
    AND total_score <= max_score
  );

ALTER TABLE studio_study_session_item
  ADD CONSTRAINT chk_ssi_score_bounds CHECK (
    (max_score IS NULL OR max_score >= 0)
    AND (got_score IS NULL OR got_score >= 0)
    AND (got_score IS NULL OR max_score IS NULL OR got_score <= max_score)
  );

ALTER TABLE studio_daily_draw
  ADD CONSTRAINT chk_dd_flag_bounds CHECK (comment_tried IN (0, 1) AND seq >= 0);
