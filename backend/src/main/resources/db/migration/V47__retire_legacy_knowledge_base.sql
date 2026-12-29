-- 旧知识库模块彻底退役：知识库系统只是用户后续设想，并非当前需求；现有 kb 空间与文档属旧项目遗产导入
-- 执行前已全量备份至 E:\0\考研\智能体工作空间\backups\legacy-kb-cleanup-20261229-095705\

-- 1. 清理引用旧知识库表的撤回快照，避免表删除后误点撤回向已删除表回插
DELETE FROM studio_undo_batch
WHERE snapshot_json LIKE '%studio_kb_doc%'
   OR action_type = 'KB_DOC_DELETE';

-- 2. 清理 kb 空间（code='kb'）的用户隐藏偏好、挂载菜单与空间本体
DELETE p FROM studio_user_space_pref p
INNER JOIN studio_subsystem s ON s.id = p.subsystem_id
WHERE s.code = 'kb';

-- 若存在子空间挂在 kb 空间下，解除父子挂载而不误删子空间
UPDATE studio_subsystem c
INNER JOIN studio_subsystem p ON p.id = c.parent_id
SET c.parent_id = NULL
WHERE p.code = 'kb';

DELETE m FROM studio_menu_node m
LEFT JOIN studio_subsystem s ON s.id = m.subsystem_id
WHERE s.code = 'kb'
   OR m.view_key IN ('knowledge', 'fn:knowledge', 'kb', 'fn:kb');

DELETE FROM studio_subsystem WHERE code = 'kb';

-- 3. 删除旧知识库表、旧项目无前缀 kb_doc 表及早期清洗临时备份表（均已提前导出备份）
DROP TABLE IF EXISTS
    studio_kb_doc,
    kb_doc,
    studio_kb_doc_bak_20261225_fix,
    studio_kb_doc_bak_20261225_md;
