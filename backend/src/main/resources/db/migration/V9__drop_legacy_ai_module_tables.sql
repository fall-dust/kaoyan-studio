-- 移除旧项目的 AI 编排与题卡模块遗产（新版 AI 精讲 studio_tutor_*、判卷/聊天提示词槽位不受影响）
-- 执行前已使用 mysqldump 全量备份相关表与题目 JSON 字段。

-- 1. 清除题目上供旧模块渲染读取的 JSON 内容
UPDATE studio_question
SET meta_json = JSON_REMOVE(meta_json, '$.rich', '$.kpnote')
WHERE meta_json IS NOT NULL
  AND (JSON_CONTAINS_PATH(meta_json, 'one', '$.rich') = 1 OR JSON_CONTAINS_PATH(meta_json, 'one', '$.kpnote') = 1);

UPDATE studio_question
SET modules_json = JSON_ARRAY()
WHERE JSON_TYPE(modules_json) = 'ARRAY' AND JSON_LENGTH(modules_json) > 0;

-- 2. 删除旧模块生成与旧精讲/迁移遗留的提示词槽位（保留判卷、看图判题与 AI 聊天槽位）
DELETE pv FROM studio_ai_prompt_version pv
INNER JOIN studio_ai_prompt p ON p.id = pv.prompt_id
WHERE p.slot_key IN ('analysis', 'module_gen', 'daily_comment', 'daily_generate', 'layout_system', 'rewrite_system');

DELETE FROM studio_ai_prompt
WHERE slot_key IN ('analysis', 'module_gen', 'daily_comment', 'daily_generate', 'layout_system', 'rewrite_system');

-- 3. 清除引用已删除表的旧撤回快照，避免日后误点撤回时向已删除表回插
DELETE FROM studio_undo_batch
WHERE action_type = 'AI_VERSION_DELETE'
   OR snapshot_json LIKE '%studio_ai_answer_version%'
   OR snapshot_json LIKE '%studio_card_module%';

-- 4. 清理指向已下线题卡模块配置页的菜单入口
DELETE FROM studio_menu_node WHERE view_key = 'card-modules';

-- 5. 删除旧题卡模块配置与旧 AI 解析版本/分步任务表（含早期迁移遗留的无前缀同名旧表）
DROP TABLE IF EXISTS
    studio_ai_answer_version,
    studio_ai_task,
    studio_ai_task_step,
    studio_card_module,
    studio_card_module_field,
    card_module,
    card_module_field,
    ai_answer,
    ai_answer_version,
    ai_task,
    ai_prompt;
