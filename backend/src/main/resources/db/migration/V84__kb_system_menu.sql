-- ============================================================================
-- V84__kb_system_menu.sql
-- 补齐「公共知识治理」菜单：路由与页面（/kb/system · KbSystemView）早已存在，
-- 但 V78 只种了 4 个菜单，内容管理员从侧栏进不去治理页。
-- 幂等：先删后插同 view_key。
-- ============================================================================

DELETE m FROM `studio_menu_node` m
INNER JOIN `studio_subsystem` s ON s.id = m.subsystem_id
WHERE s.code = 'kb' AND m.view_key = 'kb-system';

INSERT INTO `studio_menu_node` (`subsystem_id`,`scope_type`,`uid`,`parent_id`,`title`,`short_label`,`icon`,`view_key`,`node_type`,`hidden`,`sort_order`)
SELECT s.id, 'SYSTEM', NULL, NULL, '公共知识', '公共', 'ShieldCheck', 'kb-system', 'PAGE', 0, 50
FROM `studio_subsystem` s WHERE s.code = 'kb';
