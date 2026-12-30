-- 收敛「删题遗留的悬挂引用」：学习时长流水只断开题目关联，复现流转日志删除孤儿（2026-12-30）。
--
-- 背景：题目引用里有 13 张表带题目外键（CASCADE），但有两张流水表没有：
--   * studio_study_time_log(uid, question_id NULL, seconds, source)：某题停留多少秒；
--   * studio_drill_state_log(uid, question_id, action, before/after_attempt_id, detail)：复现四态流转日志。
--     这两张表此前都不在 UndoService.QUESTION_DELETE 的清理清单里，删题后会留下指向已删题目的行。
--     生产实测（2026-12-30）：studio_study_time_log 共 10,538 行，其中 1,392 行 question_id 指向已删题目。
--
-- 代码同步：
--   * QUESTION_DELETE 现在把 studio_study_time_log 的 question_id 置 NULL（旧值进撤回快照，撤回可还原）；
--     时长是用户自己的学习行为，删题不该抹掉「我在这题上花的时间」——置 NULL 既解除悬挂又保住总时长。
--   * studio_drill_state_log 随题删除并快照（它引用的 studio_practice_attempt 与 studio_drill_state 本次同样被删，留着只会悬空）。
--   * 统计口径统一到 StudyTimeStats：不再 JOIN 题目算总时长，已删题的时长照常计入；按科目筛选时才 LEFT JOIN 归类。
--
-- 执行前备份：运行数据/kaoyan-studio/backups/题目引用清理-20261230/study-time-log-before-v72.sql
UPDATE studio_study_time_log SET question_id = NULL
 WHERE question_id IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM studio_question q WHERE q.id = studio_study_time_log.question_id);

DELETE l FROM studio_drill_state_log l
 WHERE NOT EXISTS (SELECT 1 FROM studio_question q WHERE q.id = l.question_id);
