-- V57: 活跃业务关联数据库级完整性加固
-- 原则：活跃关系使用外键兜底；统一删除入口负责先快照、后显式删除以保证撤回。
-- 自包含批次快照的 question_id、学习时长/状态日志的 question_id 等历史追溯列不级联。

-- 1) 清理现存孤儿（只清理对应父记录已不存在的引用行）
DELETE ii
FROM studio_share_pack_import_item ii
LEFT JOIN studio_share_pack_import i ON i.id = ii.import_id
LEFT JOIN studio_share_pack_item pi ON pi.id = ii.pack_item_id
LEFT JOIN studio_question q ON q.id = ii.question_id
WHERE i.id IS NULL OR pi.id IS NULL OR q.id IS NULL;

DELETE ii
FROM studio_share_pack_item ii
LEFT JOIN studio_share_pack p ON p.id = ii.pack_id
WHERE p.id IS NULL;

DELETE i
FROM studio_share_pack_import i
LEFT JOIN studio_share_pack p ON p.id = i.pack_id
WHERE p.id IS NULL;

DELETE ar
FROM studio_answer_record ar
LEFT JOIN studio_question q ON q.id = ar.question_id
WHERE q.id IS NULL;

DELETE fi
FROM studio_fav_item fi
LEFT JOIN studio_question q ON q.id = fi.question_id
LEFT JOIN studio_fav_folder f ON f.id = fi.folder_id
WHERE q.id IS NULL OR f.id IS NULL;

DELETE nq
FROM studio_note_question nq
LEFT JOIN studio_question q ON q.id = nq.question_id
LEFT JOIN studio_note n ON n.id = nq.note_id
WHERE q.id IS NULL OR n.id IS NULL;

DELETE vi
FROM studio_view_item vi
LEFT JOIN studio_view_def v ON v.id = vi.view_id
WHERE v.id IS NULL;

DELETE vs
FROM studio_view_source vs
LEFT JOIN studio_view_def v ON v.id = vs.view_id
LEFT JOIN studio_bank b ON b.id = vs.bank_id
WHERE v.id IS NULL OR b.id IS NULL;

-- 批次本身自包含：孤儿 session_id 的明细清理，但保留 session_id 有效、question_id 已删的快照。
DELETE si
FROM studio_study_session_item si
LEFT JOIN studio_study_session s ON s.id = si.session_id
WHERE s.id IS NULL;

DELETE ts
FROM studio_tutor_step ts
LEFT JOIN studio_tutor_run r ON r.id = ts.run_id
WHERE r.id IS NULL;

DELETE d
FROM studio_tutor_doc d
LEFT JOIN studio_question q ON q.id = d.question_id
LEFT JOIN studio_tutor_run r ON r.id = d.run_id
WHERE q.id IS NULL OR (d.run_id IS NOT NULL AND r.id IS NULL);

DELETE r
FROM studio_tutor_run r
LEFT JOIN studio_question q ON q.id = r.question_id
WHERE q.id IS NULL;

-- 2) 追溯字段置空，保留历史记录本体
ALTER TABLE studio_share_pack_import MODIFY local_bank_id BIGINT NULL;

UPDATE studio_share_pack_import i
LEFT JOIN studio_bank b ON b.id = i.local_bank_id
SET i.local_bank_id = NULL
WHERE i.local_bank_id IS NOT NULL AND b.id IS NULL;

UPDATE studio_study_session s
LEFT JOIN studio_view_def v ON v.id = s.view_id
SET s.view_id = NULL
WHERE s.view_id IS NOT NULL AND v.id IS NULL;

-- 3) 题目方向活跃关联：统一入口已纳入快照清理，外键防绕过/并发写回
ALTER TABLE studio_answer_record
  ADD CONSTRAINT fk_ar_question FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;

ALTER TABLE studio_fav_item
  ADD CONSTRAINT fk_fi_question FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE,
  ADD CONSTRAINT fk_fi_folder FOREIGN KEY (folder_id) REFERENCES studio_fav_folder(id) ON DELETE CASCADE;

ALTER TABLE studio_note_question
  ADD CONSTRAINT fk_nq_question FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE,
  ADD CONSTRAINT fk_nq_note FOREIGN KEY (note_id) REFERENCES studio_note(id) ON DELETE CASCADE;

-- 4) 视图、来源与批次父子方向
ALTER TABLE studio_view_item
  ADD CONSTRAINT fk_vi_view FOREIGN KEY (view_id) REFERENCES studio_view_def(id) ON DELETE CASCADE;

ALTER TABLE studio_view_source
  ADD CONSTRAINT fk_vs_view FOREIGN KEY (view_id) REFERENCES studio_view_def(id) ON DELETE CASCADE,
  ADD CONSTRAINT fk_vs_bank FOREIGN KEY (bank_id) REFERENCES studio_bank(id) ON DELETE CASCADE;

ALTER TABLE studio_study_session_item
  ADD CONSTRAINT fk_ssi_session FOREIGN KEY (session_id) REFERENCES studio_study_session(id) ON DELETE CASCADE;

ALTER TABLE studio_study_session
  ADD CONSTRAINT fk_ss_view FOREIGN KEY (view_id) REFERENCES studio_view_def(id) ON DELETE SET NULL;

-- 5) AI 精讲：文档/运行绑定题目，步骤/文档绑定运行
ALTER TABLE studio_tutor_run
  ADD CONSTRAINT fk_trun_question FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;

ALTER TABLE studio_tutor_doc
  ADD CONSTRAINT fk_tdoc_question FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE,
  ADD CONSTRAINT fk_tdoc_run FOREIGN KEY (run_id) REFERENCES studio_tutor_run(id) ON DELETE CASCADE;

ALTER TABLE studio_tutor_step
  ADD CONSTRAINT fk_tstep_run FOREIGN KEY (run_id) REFERENCES studio_tutor_run(id) ON DELETE CASCADE;

-- 6) 分享包及引入映射
ALTER TABLE studio_share_pack_item
  ADD CONSTRAINT fk_spi_pack FOREIGN KEY (pack_id) REFERENCES studio_share_pack(id) ON DELETE CASCADE;

ALTER TABLE studio_share_pack_import
  ADD CONSTRAINT fk_spimp_pack FOREIGN KEY (pack_id) REFERENCES studio_share_pack(id) ON DELETE CASCADE,
  ADD CONSTRAINT fk_spimp_local_bank FOREIGN KEY (local_bank_id) REFERENCES studio_bank(id) ON DELETE SET NULL;

ALTER TABLE studio_share_pack_import_item
  ADD CONSTRAINT fk_spii_import FOREIGN KEY (import_id) REFERENCES studio_share_pack_import(id) ON DELETE CASCADE,
  ADD CONSTRAINT fk_spii_pack_item FOREIGN KEY (pack_item_id) REFERENCES studio_share_pack_item(id) ON DELETE CASCADE,
  ADD CONSTRAINT fk_spii_question FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;
