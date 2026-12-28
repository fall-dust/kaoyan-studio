-- 题目级正式科目字段 subject_code：与空间 env.scope 同一命名空间（408 / math / db / english）。
-- 空间 code（如英语空间 code='eng'）不是科目代码；英语科目代码统一为 english。

ALTER TABLE studio_question
    ADD COLUMN subject_code VARCHAR(32) NULL COMMENT '科目代码：408/math/db/english' AFTER book_name,
    ADD INDEX idx_question_subject_code (subject_code);

-- 408：ds/co/os/net 教材及历史 legacySubject 标记
UPDATE studio_question
SET subject_code = '408'
WHERE book_name IN ('ds', 'co', 'os', 'net', '数据结构', '计算机组成原理', '组成原理', '操作系统', '计算机网络', '计网')
   OR JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.legacySubject')) = '408'
   OR JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.subject')) = '408';

-- 数学（含后导入、无 legacySubject 的预测卷）
UPDATE studio_question
SET subject_code = 'math'
WHERE subject_code IS NULL
  AND (book_name = '数学' OR book_name LIKE '数学%' OR qid LIKE 'M-%'
       OR JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.legacySubject')) = 'math'
       OR JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.subject')) = 'math');

-- 数据库（合并「数据库系统概论」与带版本后缀的教材名）
UPDATE studio_question
SET subject_code = 'db'
WHERE subject_code IS NULL
  AND (book_name LIKE '数据库%' OR book_name = 'db'
       OR JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.subject')) IN ('db', 'database'));

-- 英语科目代码固定为 english（不使用 eng）
UPDATE studio_question
SET subject_code = 'english'
WHERE subject_code IS NULL
  AND (book_name LIKE '%英语%'
       OR JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.subject')) = 'english'
       OR JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.subject')) = 'eng');
