-- ============================================================================
-- 考研书斋（kaoyan-studio）系统基础种子数据  [02-seed.sql]
-- ----------------------------------------------------------------------------
-- 依赖：先导入 01-schema.sql（或已存在完整表结构）
-- 内容：内置角色（ADMIN / GATE / LEARNER / OWNER）、权限字典、角色-权限矩阵。
-- 说明：
--   1. 本脚本可重复执行（INSERT IGNORE），不会覆盖已有角色或权限配置。
--   2. 不包含任何用户账号或密码；owner 账号由后端首次启动读取环境变量
--      KAOYAN_OWNER_PASSWORD 自动创建并绑定 OWNER 角色，普通用户走自助注册。
--   3. 子系统/默认菜单、AI 提示词模板、每日一句真实语录库等全局数据，
--      由后端启动时的 ApplicationRunner 自动播种，无需写入本脚本。
-- ============================================================================

-- 1. 内置角色
INSERT IGNORE INTO studio_sys_role (id, code, name, descr, builtin, sort_order) VALUES
  (1, 'ADMIN',   '内容管理员', '维护题库内容，查看全部报告与审计日志', 1, 0),
  (2, 'GATE',    '构建闸门',   '系统内部契约测试角色：受保护，不可分配、编辑或删除', 1, 0),
  (3, 'LEARNER', '考生',       '做题、记录自己的学习数据、查看自己的报告、使用 AI', 1, 0),
  (4, 'OWNER',   '所有者',     '隐式持有全部权限，不可编辑、不可删除、不可通过接口分配', 1, 0);

-- 2. 权限字典（与 PermissionCatalog.ALL_CODES 一致的 11 个有效权限码）
INSERT INTO studio_sys_permission (code, grp, descr) VALUES
  ('ai:use',       '智能',   '使用个人 AI 提供商、AI 对话、AI 精讲生成与个人提示词试跑'),
  ('audit:read',   '管理',   '查看平台安全与操作审计日志'),
  ('content:read', '内容面', '读取题库、视图、菜单、模块、标签与子系统内容'),
  ('content:write','内容面', '维护题库内容与公共学习内容'),
  ('library:own',  '学习面', '创建和管理本人的私有题库、分组、试卷与视图容器'),
  ('ops:system',   '管理',   '查看后端运行日志与执行系统运维操作'),
  ('report:any',   '报告',   '查看与下载全部用户的批改报告（不含该权限时仅本人）'),
  ('role:manage',  '管理',   '配置自定义角色与权限矩阵、分配非受保护角色（受防提权规则约束）'),
  ('study:self',   '学习面', '读写本人的学习作答、判分、计时与学习报告'),
  ('system:admin', '管理',   '平台系统管理：公共骨架、空间设置、提示词治理与角色治理（仅超管可授予）'),
  ('user:manage',  '管理',   '管理普通账号的创建、启停、重置密码与解锁（不可变更高管权限）')
ON DUPLICATE KEY UPDATE grp = VALUES(grp), descr = VALUES(descr);

-- 3. 角色-权限矩阵
INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code = 'ADMIN'
  AND p.code IN ('ai:use', 'audit:read', 'content:read', 'content:write',
                 'library:own', 'report:any', 'study:self');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code = 'GATE'
  AND p.code IN ('ai:use', 'content:read', 'content:write',
                 'ops:system', 'study:self');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code = 'LEARNER'
  AND p.code IN ('ai:use', 'content:read', 'library:own', 'study:self');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r CROSS JOIN studio_sys_permission p
WHERE r.code = 'OWNER';
