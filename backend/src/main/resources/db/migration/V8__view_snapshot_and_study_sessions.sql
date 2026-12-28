-- ============================================================
-- V8: 视图/题目解耦 + 作答批次隔离（首刷封存快照） + 取消独立试卷实体
-- 迁移前已由运维流程完成 mysqldump 备份；本脚本在应用控制器对外服务前由 Flyway 原子执行。
-- ============================================================

-- 1. 视图自有有序快照题单
CREATE TABLE studio_view_item (
    id BIGINT NOT NULL AUTO_INCREMENT,
    view_id BIGINT NOT NULL,
    question_id BIGINT NOT NULL,
    sort_order INT NOT NULL DEFAULT 0,
    item_no VARCHAR(40) NULL COMMENT '视图内自定义题号显示（可空）',
    max_score DECIMAL(6,2) NULL COMMENT '视图内满分覆盖（NULL 取题目默认满分）',
    source_bank_id BIGINT NULL COMMENT '最近一次导入/同步来源题库（仅记录，不联动）',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_vi_view_q (view_id, question_id),
    KEY idx_vi_view_sort (view_id, sort_order),
    KEY idx_vi_q (question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 2. 视图「导入来源题库」记录（仅用于显式同步新增题候选，绝不自动实时联动）
CREATE TABLE studio_view_source (
    view_id BIGINT NOT NULL,
    bank_id BIGINT NOT NULL,
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (view_id, bank_id),
    KEY idx_vs_bank (bank_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 3. 作答批次（首刷批次 + 研习批次；sealed=1 永久只读）
CREATE TABLE studio_study_session (
    id BIGINT NOT NULL AUTO_INCREMENT,
    uid VARCHAR(32) NOT NULL,
    view_id BIGINT NULL,
    title VARCHAR(255) NOT NULL DEFAULT '',
    kind VARCHAR(24) NOT NULL DEFAULT 'STUDY' COMMENT 'FIRST 首刷批次 / STUDY 研习批次 / REDO 历史重刷批次',
    status VARCHAR(24) NOT NULL DEFAULT 'IN_PROGRESS' COMMENT 'IN_PROGRESS / GRADED',
    sealed TINYINT(1) NOT NULL DEFAULT 0 COMMENT '1=封存只读快照',
    round_no INT NOT NULL DEFAULT 1,
    total_score DECIMAL(7,2) NOT NULL DEFAULT 0.00,
    max_score DECIMAL(7,2) NOT NULL DEFAULT 0.00,
    graded_count INT NOT NULL DEFAULT 0,
    item_count INT NOT NULL DEFAULT 0,
    pdf_url VARCHAR(500) NULL,
    started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    submitted_at DATETIME(3) NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_ss_uid_view (uid, view_id),
    KEY idx_ss_uid_kind (uid, kind, sealed)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. 作答批次自包含条目快照（题干/选项/参考答案在判题与判定时写入，封存后不受题库后续改动影响）
CREATE TABLE studio_study_session_item (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id BIGINT NOT NULL,
    question_id BIGINT NOT NULL,
    seq_no INT NOT NULL,
    label VARCHAR(40) NULL,
    max_score DECIMAL(6,2) NULL,
    user_answer MEDIUMTEXT NULL,
    user_ans_html MEDIUMTEXT NULL,
    got_score DECIMAL(6,2) NULL,
    is_ok TINYINT(1) NOT NULL DEFAULT 0,
    note_md MEDIUMTEXT NULL,
    solution_md MEDIUMTEXT NULL,
    review_json JSON NULL,
    loss_json JSON NULL,
    qid_text VARCHAR(80) NULL,
    q_type VARCHAR(32) NULL,
    sub_no VARCHAR(40) NULL,
    stem_md MEDIUMTEXT NULL,
    opts_json JSON NULL,
    answer_md MEDIUMTEXT NULL,
    judged_at DATETIME(3) NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_ssi_session_q (session_id, question_id),
    KEY idx_ssi_session_seq (session_id, seq_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5. 迁移视图题单：原整库挂载成员展开 + 原直挂题去重追加
DROP TEMPORARY TABLE IF EXISTS tmp_view_items;
CREATE TEMPORARY TABLE tmp_view_items AS
SELECT view_id, question_id, src_bank_id, prio, o1, o2 FROM (
    SELECT vb.view_id AS view_id, bi.question_id AS question_id, vb.bank_id AS src_bank_id, 1 AS prio, vb.sort_order AS o1, bi.sort_order AS o2
    FROM studio_view_bank vb JOIN studio_bank_item bi ON bi.bank_id = vb.bank_id
    UNION ALL
    SELECT vq.view_id, vq.question_id, NULL, 2, vq.sort_order, 0
    FROM studio_view_question vq
) t_src;

INSERT INTO studio_view_item(view_id, question_id, sort_order, source_bank_id)
SELECT view_id, question_id, ROW_NUMBER() OVER (PARTITION BY view_id ORDER BY prio, o1, o2, question_id) * 10, src_bank_id
FROM (
    SELECT t.*, MIN(prio) OVER (PARTITION BY view_id, question_id) AS best_prio FROM tmp_view_items t
) t2
WHERE prio = best_prio;

DROP TEMPORARY TABLE tmp_view_items;

INSERT INTO studio_view_source(view_id, bank_id, sort_order)
SELECT view_id, bank_id, MIN(sort_order) FROM studio_view_bank GROUP BY view_id, bank_id;

-- 6. 历史首刷档案（studio_answer_record 按 (uid, paper_id) 映射到 1:1 视图）整体转入封存首刷批次
DROP TEMPORARY TABLE IF EXISTS tmp_view_paper_map;
CREATE TEMPORARY TABLE tmp_view_paper_map (
    view_id BIGINT NOT NULL,
    uid VARCHAR(32) NOT NULL,
    old_paper_id BIGINT NOT NULL,
    PRIMARY KEY (view_id, uid)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
INSERT INTO tmp_view_paper_map(view_id, uid, old_paper_id)
SELECT DISTINCT vd.id, ar.uid, ar.paper_id
FROM studio_answer_record ar
JOIN studio_view_def vd ON vd.paper_id = ar.paper_id
WHERE ar.paper_id IS NOT NULL;

INSERT INTO studio_study_session(uid, view_id, title, kind, status, sealed, round_no, total_score, max_score, graded_count, item_count, started_at, submitted_at)
SELECT m.uid, m.view_id, CONCAT(vd.name, ' · 首刷作答档案（已封存）'), 'FIRST', 'GRADED', 1, 1, 0, 0, 0, 0,
       COALESCE(MIN(ar.judged_at), MIN(ar.updated_at)), MAX(ar.judged_at)
FROM tmp_view_paper_map m
JOIN studio_view_def vd ON vd.id = m.view_id
LEFT JOIN studio_answer_record ar ON ar.uid = m.uid AND ar.paper_id = m.old_paper_id
GROUP BY m.uid, m.view_id, vd.name;

INSERT INTO studio_study_session_item
    (session_id, question_id, seq_no, label, max_score, user_answer, user_ans_html, got_score, is_ok, note_md, solution_md, review_json, loss_json, qid_text, q_type, sub_no, stem_md, opts_json, answer_md, judged_at)
SELECT s.id, vi.question_id,
       ROW_NUMBER() OVER (PARTITION BY s.id ORDER BY vi.sort_order, vi.question_id),
       COALESCE(NULLIF(vi.item_no, ''), q.sub_no, CAST(vi.question_id AS CHAR)),
       COALESCE(vi.max_score, q.max_score, ar.max_score),
       ar.user_answer, ar.user_ans_html, ar.got_score, COALESCE(ar.is_ok, 0), ar.note_md, ar.solution_md, ar.review_json, ar.loss_json,
       q.qid, q.q_type, q.sub_no, q.stem_md, q.opts_json, q.answer_md, ar.judged_at
FROM studio_study_session s
JOIN tmp_view_paper_map m ON m.view_id = s.view_id AND m.uid = s.uid
JOIN studio_view_item vi ON vi.view_id = s.view_id
JOIN studio_question q ON q.id = vi.question_id
LEFT JOIN studio_answer_record ar ON ar.uid = s.uid AND ar.paper_id = m.old_paper_id AND ar.question_id = vi.question_id
WHERE s.kind = 'FIRST' AND s.sealed = 1;

UPDATE studio_study_session s
JOIN (
    SELECT session_id,
           COALESCE(SUM(got_score), 0) AS got,
           COALESCE(SUM(max_score), 0) AS mx,
           COUNT(got_score) AS gc,
           COUNT(*) AS cnt,
           MAX(judged_at) AS last_judged
    FROM studio_study_session_item GROUP BY session_id
) a ON a.session_id = s.id
SET s.total_score = a.got, s.max_score = a.mx, s.graded_count = a.gc, s.item_count = a.cnt, s.submitted_at = COALESCE(s.submitted_at, a.last_judged, NOW(3));

DROP TEMPORARY TABLE tmp_view_paper_map;

-- 7. 历史重刷轮次/条目转入非封存研习批次（独立显式 ID 段避免冲突）
INSERT INTO studio_study_session(id, uid, view_id, title, kind, status, sealed, round_no, total_score, max_score, graded_count, item_count, pdf_url, started_at, submitted_at, updated_at)
SELECT 200000 + rr.id, rr.uid,
       COALESCE(rr.view_id, (SELECT vd.id FROM studio_view_def vd WHERE vd.paper_id = rr.paper_id ORDER BY vd.id LIMIT 1)),
       COALESCE(NULLIF(rr.title, ''), '历史重刷轮次'), 'REDO',
       CASE WHEN rr.status = 'GRADED' THEN 'GRADED' ELSE 'IN_PROGRESS' END,
       0, rr.round_no, COALESCE(rr.total_score, 0), COALESCE(rr.max_score, 0), rr.graded_count, rr.item_count, rr.pdf_url,
       rr.started_at, rr.submitted_at, rr.updated_at
FROM studio_redo_round rr;

INSERT INTO studio_study_session_item
    (session_id, question_id, seq_no, label, max_score, user_answer, got_score, is_ok, note_md, review_json, judged_at, qid_text, q_type, sub_no, stem_md, opts_json, answer_md)
SELECT 200000 + ri.round_id, ri.question_id,
       ROW_NUMBER() OVER (PARTITION BY ri.round_id ORDER BY ri.id),
       COALESCE(q.sub_no, CAST(ri.question_id AS CHAR)),
       ri.max_score, ri.user_answer, ri.got_score, ri.is_ok, ri.note_md, ri.review_json, ri.judged_at,
       q.qid, q.q_type, q.sub_no, q.stem_md, q.opts_json, q.answer_md
FROM studio_redo_item ri JOIN studio_question q ON q.id = ri.question_id
WHERE EXISTS (SELECT 1 FROM studio_study_session s WHERE s.id = 200000 + ri.round_id);

ALTER TABLE studio_study_session AUTO_INCREMENT = 1000000;

-- 8. 历史 PDF 报告 paper_id 迁入 meta_json.viewId（报告关联从试卷主键改为视图主键）
UPDATE studio_report_file rf
JOIN studio_view_def vd ON vd.paper_id = rf.paper_id
SET rf.meta_json = JSON_SET(COALESCE(rf.meta_json, JSON_OBJECT()), '$.viewId', vd.id)
WHERE rf.paper_id IS NOT NULL;

-- 9. 归一化视图与题库属性：非工作台视图一律 renderer='mounted', kind='VIEW'；普通题库去掉内置标记
UPDATE studio_view_def
SET renderer = 'mounted', kind = 'VIEW'
WHERE COALESCE(kind, '') <> 'WORKBENCH' AND COALESCE(renderer, '') <> 'workbench';

UPDATE studio_bank SET builtin = 0 WHERE kind = 'CUSTOM';

-- 10. 删除 paper_id 外键与列
ALTER TABLE studio_view_def DROP FOREIGN KEY fk_vd_paper, DROP COLUMN paper_id;
ALTER TABLE studio_bank DROP FOREIGN KEY fk_bank_paper, DROP COLUMN paper_id;
ALTER TABLE studio_answer_record DROP COLUMN paper_id;
ALTER TABLE studio_report_file DROP COLUMN paper_id;

-- 11. 归档旧结构表（保留为 z_archive_* 供对账，运行代码零引用；不占用外键）
RENAME TABLE
    studio_view_bank TO z_archive_studio_view_bank,
    studio_view_question TO z_archive_studio_view_question,
    studio_redo_round TO z_archive_studio_redo_round,
    studio_redo_item TO z_archive_studio_redo_item,
    studio_paper_score TO z_archive_studio_paper_score,
    studio_paper TO z_archive_studio_paper;
