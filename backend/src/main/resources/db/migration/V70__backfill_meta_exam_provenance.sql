-- V70：向题目扩展字段 meta_json 回填受治理的真题来源标记 $.exam = {year, kind}。
-- 用途：历年真题得分走势与预测/模拟卷分层统计只读 meta.exam 白名单，绝不从会话/试卷标题正则猜年份。
-- kind 枚举：PAST=历年真题，PREDICT=预测卷，MOCK=模拟卷（当前精确规则只回填 PAST 与 PREDICT，MOCK 供手工标记）。
-- 安全约束：
--   1. 双来源交叉一致（qid 与 source_note 年份必须吻合）才写入；无法精确匹配的题目一律不写，宁缺勿错。
--   2. 仅 JSON_SET 写入 '$.exam' 一个子键；$.exam 已有值时跳过（不覆盖人工标记），其余 meta_json 键原样保留。
--   3. 纯 UPDATE 幂等迁移，可重复执行，结果一致；不改表结构。

-- 1) 408 历年真题：source_note 严格为「YYYY 年 408 试卷」；若 qid 为标准「YYYY-N」则年份必须与 source_note 一致。
UPDATE studio_question
SET meta_json = JSON_SET(COALESCE(meta_json, JSON_OBJECT()), '$.exam',
        JSON_OBJECT('year', CAST(LEFT(source_note, 4) AS UNSIGNED), 'kind', 'PAST'))
WHERE subject_code = '408'
  AND source_note REGEXP '^20[0-9]{2} 年 408 试卷$'
  AND (qid NOT REGEXP '^[0-9]{4}-[0-9]+$' OR LEFT(qid, 4) = LEFT(source_note, 4))
  AND (meta_json IS NULL OR JSON_TYPE(meta_json) = 'OBJECT')
  AND JSON_EXTRACT(COALESCE(meta_json, JSON_OBJECT()), '$.exam') IS NULL;

-- 2) 数学（二）历年真题：qid 形如「M-YYYY-...」，且 source_note 以同一年份「YYYY 年全国硕士研究生招生考试数学（二）」开头。
UPDATE studio_question
SET meta_json = JSON_SET(COALESCE(meta_json, JSON_OBJECT()), '$.exam',
        JSON_OBJECT('year', CAST(SUBSTRING(qid, 3, 4) AS UNSIGNED), 'kind', 'PAST'))
WHERE subject_code = '302'
  AND qid REGEXP '^M-(19|20)[0-9]{2}-'
  AND source_note REGEXP CONCAT('^', SUBSTRING(qid, 3, 4), ' 年全国硕士研究生招生考试数学（二）')
  AND (meta_json IS NULL OR JSON_TYPE(meta_json) = 'OBJECT')
  AND JSON_EXTRACT(COALESCE(meta_json, JSON_OBJECT()), '$.exam') IS NULL;

-- 3) 数学（二）预测卷：qid 形如「M-YYYY预N-...」且 source_note 以「YYYY 考研数学（二）预测卷」开头 → kind=PREDICT，与真题隔离。
UPDATE studio_question
SET meta_json = JSON_SET(COALESCE(meta_json, JSON_OBJECT()), '$.exam',
        JSON_OBJECT('year', CAST(SUBSTRING(qid, 3, 4) AS UNSIGNED), 'kind', 'PREDICT'))
WHERE subject_code = '302'
  AND qid REGEXP '^M-20[0-9]{2}预[0-9]+-'
  AND source_note LIKE CONCAT(SUBSTRING(qid, 3, 4), ' 考研数学（二）预测卷%')
  AND (meta_json IS NULL OR JSON_TYPE(meta_json) = 'OBJECT')
  AND JSON_EXTRACT(COALESCE(meta_json, JSON_OBJECT()), '$.exam') IS NULL;
