-- 科目代码对齐考研统考科目代码，同时修正显示名称：
--   数学（二）：math -> 302    （考研数学二统考科目代码 302）
--   英语（二）：english -> 204 （考研英语二统考科目代码 204）
--   408 计算机学科专业基础、db 数据库保持不变
-- 说明：空间表 studio_subsystem 的 code（'math'/'eng' 等）是空间标识，不是科目代码，不动；
--       题目 meta_json 里的 legacyPaperId / legacySubject 属历史归档标记，不动。

-- 1) 科目字典：代码 + 显示名称
UPDATE studio_subject_dict SET code = '302', name = '数学（二）' WHERE code = 'math';
UPDATE studio_subject_dict SET code = '204', name = '英语（二）' WHERE code = 'english';
UPDATE studio_subject_dict SET name = '数学（二）' WHERE code = '302';
UPDATE studio_subject_dict SET name = '英语（二）' WHERE code = '204';

-- 2) 题目、复现记录上的科目代码
UPDATE studio_question SET subject_code = '302' WHERE subject_code = 'math';
UPDATE studio_question SET subject_code = '204' WHERE subject_code = 'english';
UPDATE studio_drill_round SET subject_code = '302' WHERE subject_code = 'math';
UPDATE studio_drill_round SET subject_code = '204' WHERE subject_code = 'english';

-- 3) 个人档案里已勾选的备考科目（JSON 数组，仅替换整项旧代码）
UPDATE studio_profile
SET subjects_json = CAST(REPLACE(REPLACE(CAST(subjects_json AS CHAR), '"math"', '"302"'), '"english"', '"204"') AS JSON)
WHERE CAST(subjects_json AS CHAR) LIKE '%"math"%' OR CAST(subjects_json AS CHAR) LIKE '%"english"%';

-- 4) 空间环境变量 env.scope（科目范围）
UPDATE studio_subsystem
SET settings_json = JSON_SET(settings_json, '$.env.scope', '302')
WHERE JSON_UNQUOTE(JSON_EXTRACT(settings_json, '$.env.scope')) = 'math';

UPDATE studio_subsystem
SET settings_json = JSON_SET(settings_json, '$.env.scope', '204')
WHERE JSON_UNQUOTE(JSON_EXTRACT(settings_json, '$.env.scope')) = 'english';