-- 存量补录：把历史上「首刷 / 研习 / 整卷重刷」批次里已判分的作答补进统一作答历史。
--
-- 背景：过去只有错题复现（scene='DRILL'）会写 studio_practice_attempt，
-- 首刷/研习/重刷批次的判分只覆盖 studio_answer_record 那一行「最近一次判分摘要投影」，
-- 所以题卡「历史」页签看不到批次作答，而且投影被当作「首刷」显示。
-- 现在批次判分每次都追加一条留档（scene = FIRST / STUDY / REDO），本迁移把存量补齐一次。
--
-- 幂等：同一 (uid, question, 批次来源) 已有 3 分钟内同刻度的留档就跳过；重复执行不会翻倍。
INSERT INTO studio_practice_attempt(uid, question_id, drill_view_id, scene, content_md, images_json, verdict, score, ai_review_json, created_at)
SELECT s.uid,
       i.question_id,
       NULL,
       CASE s.kind WHEN 'FIRST' THEN 'FIRST' WHEN 'REDO' THEN 'REDO' ELSE 'STUDY' END,
       i.user_answer,
       NULL,
       CASE WHEN i.is_ok = 1 THEN 'OK' ELSE 'WRONG' END,
       i.got_score,
       i.review_json,
       COALESCE(i.judged_at, i.updated_at)
FROM studio_study_session_item i
         JOIN studio_study_session s ON s.id = i.session_id
WHERE i.got_score IS NOT NULL
  AND COALESCE(i.judged_at, i.updated_at) IS NOT NULL
  AND NOT EXISTS (SELECT 1
                  FROM (SELECT uid, question_id, scene, created_at FROM studio_practice_attempt) a
                  WHERE a.uid = s.uid
                    AND a.question_id = i.question_id
                    AND a.scene IN ('FIRST', 'STUDY', 'REDO')
                    AND ABS(TIMESTAMPDIFF(SECOND, a.created_at, COALESCE(i.judged_at, i.updated_at))) < 180);
