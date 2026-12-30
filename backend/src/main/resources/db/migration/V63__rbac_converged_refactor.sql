-- V63：权限系统收敛重构
-- 1) system:admin 纳入权限字典（消除字典外幽灵权限，仅超管可授予）
-- 2) 清理死权限码 ai:admin / report:self 及其角色绑定、孤儿权限码
-- 3) 统一权限分组与中文语义描述，同步 OWNER 角色字典绑定
-- 4) GATE 构建闸门角色转为内置受保护角色
-- 5) role_permission.permission_code 补权限字典外键（先清脏数据再加外键）

INSERT INTO studio_sys_permission (code, grp, descr) VALUES
  ('system:admin', '管理', '平台系统管理：公共骨架、空间设置、提示词治理与角色治理（仅超管可授予）')
ON DUPLICATE KEY UPDATE grp = VALUES(grp), descr = VALUES(descr);

UPDATE studio_sys_permission SET grp = '智能', descr = '使用个人 AI 提供商、AI 对话、AI 精讲生成与个人提示词试跑' WHERE code = 'ai:use';
UPDATE studio_sys_permission SET grp = '管理', descr = '查看平台安全与操作审计日志' WHERE code = 'audit:read';
UPDATE studio_sys_permission SET grp = '内容面', descr = '读取题库、视图、菜单、模块、标签与子系统内容' WHERE code = 'content:read';
UPDATE studio_sys_permission SET grp = '内容面', descr = '维护题库内容与公共学习内容' WHERE code = 'content:write';
UPDATE studio_sys_permission SET grp = '学习面', descr = '创建和管理本人的私有题库、分组、试卷与视图容器' WHERE code = 'library:own';
UPDATE studio_sys_permission SET grp = '管理', descr = '查看后端运行日志与执行系统运维操作' WHERE code = 'ops:system';
UPDATE studio_sys_permission SET grp = '报告', descr = '查看与下载全部用户的批改报告（不含该权限时仅本人）' WHERE code = 'report:any';
UPDATE studio_sys_permission SET grp = '管理', descr = '配置自定义角色与权限矩阵、分配非受保护角色（受防提权规则约束）' WHERE code = 'role:manage';
UPDATE studio_sys_permission SET grp = '学习面', descr = '读写本人的学习作答、判分、计时与学习报告' WHERE code = 'study:self';
UPDATE studio_sys_permission SET grp = '管理', descr = '管理普通账号的创建、启停、重置密码与解锁（不可变更高管权限）' WHERE code = 'user:manage';

-- 先清掉所有不在字典中的孤儿绑定及待废弃权限绑定，保证加外键零失败
DELETE rp FROM studio_sys_role_permission rp
LEFT JOIN studio_sys_permission p ON p.code = rp.permission_code
WHERE p.code IS NULL OR rp.permission_code IN ('ai:admin', 'report:self');

DELETE FROM studio_sys_permission WHERE code IN ('ai:admin', 'report:self');

UPDATE studio_sys_role SET builtin = 1, descr = '系统内部契约测试角色：受保护，不可分配、编辑或删除' WHERE code = 'GATE';
UPDATE studio_sys_role SET descr = '隐式持有全部权限，不可编辑、不可删除、不可通过接口分配' WHERE code = 'OWNER';

-- OWNER 在数据库中也同步持有完整字典（后端仍对 OWNER 角色隐式全量兜底，保证改矩阵只读语义）
INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code
FROM studio_sys_role r
CROSS JOIN studio_sys_permission p
WHERE r.code = 'OWNER';

SET @fk_rp_perm_exists := (
  SELECT COUNT(*)
  FROM information_schema.TABLE_CONSTRAINTS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'studio_sys_role_permission'
    AND CONSTRAINT_NAME = 'fk_rp_permission'
    AND CONSTRAINT_TYPE = 'FOREIGN KEY'
);
SET @v63_fk_sql := IF(@fk_rp_perm_exists = 0,
  'ALTER TABLE studio_sys_role_permission ADD CONSTRAINT fk_rp_permission FOREIGN KEY (permission_code) REFERENCES studio_sys_permission(code) ON DELETE CASCADE',
  'SELECT 1');
PREPARE v63_stmt FROM @v63_fk_sql;
EXECUTE v63_stmt;
DEALLOCATE PREPARE v63_stmt;
