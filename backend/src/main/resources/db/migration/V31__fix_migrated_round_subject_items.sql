-- 修复 V28 历史归档轮回填时 JOIN 未按科目过滤导致的跨科目明细混入（不改已执行的 V28，保证 Flyway checksum 不变）
-- 仅处理迁移归档轮（round_no=0 且 source_key LIKE 'MIGRATED:%'），不触碰用户后续创建的任何正常轮次

DELETE ri
FROM studio_drill_round_item ri
JOIN studio_drill_round r ON r.id = ri.round_id AND r.round_no = 0 AND r.source_key LIKE 'MIGRATED:%'
JOIN studio_question q ON q.id = ri.question_id
WHERE q.subject_code IS NULL OR r.subject_code IS NULL OR q.subject_code <> r.subject_code;

UPDATE studio_drill_round r
LEFT JOIN (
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
SET r.total_count = COALESCE(s.total_cnt, 0),
    r.ok_count = COALESCE(s.ok_cnt, 0),
    r.wrong_count = COALESCE(s.wrong_cnt, 0),
    r.skip_count = COALESCE(s.skip_cnt, 0),
    r.unseen_count = COALESCE(s.unseen_cnt, 0),
    r.graded_count = COALESCE(s.graded_cnt, 0),
    r.earned_score = COALESCE(s.earned, 0),
    r.full_score = COALESCE(s.full_s, 0)
WHERE r.round_no = 0 AND r.source_key LIKE 'MIGRATED:%';
