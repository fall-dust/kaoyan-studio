-- 清理「删题遗留的零关联笔记」（2026-12-30 用户确认按方案 A 修复）。
--
-- 背景：笔记契约要求一篇笔记至少关联一道题——NoteService.save 强制校验「笔记必须至少关联一道题目」，
--      V24 迁移注释亦写明「一篇笔记至少关联一道题，不提供不挂题的独立笔记」。V71 之前「彻底删除题目」
--      （UndoService.QUESTION_DELETE）只清理 studio_note_question 关联行，不处理因此失去全部关联的
--      studio_note 本体，会留下「笔记列表可见、正文还在，却因缺题无法保存」的空壳笔记；
--      fk_nq_question 的 ON DELETE CASCADE 也只级联关联行，绕过撤回中心直写 SQL 删题同样会留下它。
--
-- 代码同步：QUESTION_DELETE 的预演与执行共用 UndoService.orphanNoteIdsAfterDeletingQuestions()，
--          按「删完是否还有剩余关联」判定（而非「原本只挂一道题」），把笔记本体一起写入撤回快照，
--          撤回时按 SnapshotStore 的 question → note → note_question 顺序精确还原。
--
-- 执行前备份：运行数据/kaoyan-studio/backups/笔记零关联清理-20261230/notes-before-v71-20261230.sql
--          （生产实测 studio_note 54 行 / studio_note_question 54 行、零关联笔记 0 篇，本迁移在生产删除 0 行）。
DELETE n FROM studio_note n
WHERE NOT EXISTS (SELECT 1 FROM studio_note_question nq WHERE nq.note_id = n.id);
