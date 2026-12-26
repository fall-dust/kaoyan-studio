-- Phase 1 多用户归属收口：容器表增加 scope_type(SYSTEM 公共 / USER 私有) 与 uid 归属人
-- 注意：仅改题库/分组/试卷/视图的容器归属元数据，不改动题目本体、成员关系、作答、首刷与复现数据。

ALTER TABLE studio_bank
    ADD COLUMN scope_type VARCHAR(16) NOT NULL DEFAULT 'USER',
    ADD COLUMN uid VARCHAR(32) NULL AFTER scope_type,
    DROP INDEX uk_bank_paper,
    ADD INDEX idx_bank_paper_scope (paper_id, scope_type),
    ADD INDEX idx_bank_scope_uid (scope_type, uid),
    ADD INDEX idx_bank_kind_scope (kind, scope_type);

UPDATE studio_bank SET scope_type='SYSTEM', uid='system' WHERE builtin=1 AND kind='PAPER';
UPDATE studio_bank SET scope_type='USER', uid=(SELECT id FROM studio_sys_user WHERE username='owner' LIMIT 1)
WHERE NOT (builtin=1 AND kind='PAPER');

ALTER TABLE studio_bank_group
    ADD COLUMN scope_type VARCHAR(16) NOT NULL DEFAULT 'USER',
    ADD INDEX idx_bank_group_scope_uid (scope_type, uid);

UPDATE studio_bank_group SET scope_type='SYSTEM', uid='system' WHERE name IN ('408 试卷', '数学试卷');
UPDATE studio_bank_group SET scope_type='USER' WHERE uid IS NOT NULL AND uid <> 'system' AND name NOT IN ('408 试卷', '数学试卷');

ALTER TABLE studio_paper
    ADD COLUMN scope_type VARCHAR(16) NOT NULL DEFAULT 'USER',
    ADD COLUMN uid VARCHAR(32) NULL AFTER scope_type,
    ADD INDEX idx_paper_scope_uid (scope_type, uid);

UPDATE studio_paper SET scope_type='SYSTEM', uid='system'
WHERE id IN (SELECT paper_id FROM studio_bank WHERE builtin=1 AND kind='PAPER' AND paper_id IS NOT NULL);
UPDATE studio_paper SET scope_type='USER', uid=(SELECT id FROM studio_sys_user WHERE username='owner' LIMIT 1)
WHERE id NOT IN (SELECT paper_id FROM studio_bank WHERE builtin=1 AND kind='PAPER' AND paper_id IS NOT NULL);

ALTER TABLE studio_view_def
    ADD COLUMN scope_type VARCHAR(16) NOT NULL DEFAULT 'USER',
    ADD COLUMN uid VARCHAR(32) NULL AFTER scope_type,
    ADD INDEX idx_view_scope_uid (scope_type, uid);

UPDATE studio_view_def SET scope_type='SYSTEM', uid='system'
WHERE kind='PAPER' AND paper_id IN (SELECT paper_id FROM studio_bank WHERE builtin=1 AND kind='PAPER' AND paper_id IS NOT NULL);
UPDATE studio_view_def SET scope_type='USER', uid=(SELECT id FROM studio_sys_user WHERE username='owner' LIMIT 1)
WHERE NOT (kind='PAPER' AND paper_id IN (SELECT paper_id FROM studio_bank WHERE builtin=1 AND kind='PAPER' AND paper_id IS NOT NULL));

INSERT IGNORE INTO studio_sys_permission (code, grp, descr)
VALUES ('library:own', '学习面', '创建和管理本人的私有题库、分组、试卷与视图容器');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r CROSS JOIN studio_sys_permission p
WHERE r.code IN ('LEARNER', 'OWNER', 'ADMIN') AND p.code IN ('library:own', 'study:self', 'content:read');
