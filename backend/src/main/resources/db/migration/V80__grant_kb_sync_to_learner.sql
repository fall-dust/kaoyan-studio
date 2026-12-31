-- ============================================================================
-- V80__grant_kb_sync_to_learner.sql
-- 知识索引重建权限补授：kb:sync 的作用范围是「本人可见的业务数据」（题目/笔记/统计），
-- 与 kb:read 的可见性口径完全一致，不会越权编入他人私有内容，因此对内置学习角色开放。
-- 幂等：INSERT IGNORE。
-- ============================================================================

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code IN ('LEARNER', 'ADMIN', 'OWNER') AND p.code = 'kb:sync';
