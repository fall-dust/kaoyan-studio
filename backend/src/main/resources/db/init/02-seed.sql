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
  (2, 'GATE',    '构建闸门',   '契约测试专用：内容读写 + AI 管理 + 运维体检，仅本机闸门账号使用', 0, 0),
  (3, 'LEARNER', '考生',       '做题、记录自己的学习数据、查看自己的报告、使用 AI', 1, 0),
  (4, 'OWNER',   '所有者',     '隐式持有全部权限，不可编辑、不可删除', 1, 0);

-- 2. 权限字典
INSERT IGNORE INTO studio_sys_permission (code, grp, descr) VALUES
  ('ai:admin',     '智能',   '配置 AI 提供商、密钥与 Agent 编排（系统级）'),
  ('ai:use',       '智能',   '触发 AI 判卷与解析生成'),
  ('audit:read',   '管理',   '查看审计日志'),
  ('content:read', '内容面', '读取题库、视图、菜单、模块、标签、子系统'),
  ('content:write','内容面', '新增/修改/删除内容面资产'),
  ('library:own',  '学习面', '创建和管理本人的私有题库、分组、试卷与视图容器'),
  ('ops:system',   '管理',   '文档库体检、数据迁移等系统运维'),
  ('report:any',   '报告',   '查看任意用户的批改报告'),
  ('report:self',  '报告',   '查看本人的批改报告'),
  ('role:manage',  '管理',   '配置角色与权限矩阵'),
  ('study:self',   '学习面', '读写本人的学习数据（状态、题目标签、计时、上传）'),
  ('user:manage',  '管理',   '账号管理：新增、重置、禁用');

-- 3. 角色-权限矩阵
INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code
FROM studio_sys_role r
JOIN studio_sys_permission p
WHERE r.code = 'ADMIN'
  AND p.code IN ('ai:admin', 'ai:use', 'audit:read', 'content:read', 'content:write',
                 'library:own', 'report:any', 'report:self', 'study:self');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code
FROM studio_sys_role r
JOIN studio_sys_permission p
WHERE r.code = 'GATE'
  AND p.code IN ('ai:admin', 'ai:use', 'content:read', 'content:write',
                 'ops:system', 'report:self', 'study:self');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code
FROM studio_sys_role r
JOIN studio_sys_permission p
WHERE r.code = 'LEARNER'
  AND p.code IN ('ai:use', 'content:read', 'library:own', 'report:self', 'study:self');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code
FROM studio_sys_role r
JOIN studio_sys_permission p
WHERE r.code = 'OWNER';