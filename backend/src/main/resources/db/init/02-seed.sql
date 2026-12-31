-- ============================================================================
-- 考研书斋（kaoyan-studio）系统基础种子数据  [02-seed.sql]
-- ----------------------------------------------------------------------------
-- 依赖：先导入 01-schema.sql（或已存在完整表结构）
-- 内容：内置角色（ADMIN / GATE / LEARNER / OWNER）、权限字典、角色-权限矩阵、系统参数默认值。
-- 说明：
--   1. 本脚本可重复执行（INSERT IGNORE），不会覆盖已有角色或权限配置。
--   2. 不包含任何用户账号或密码；owner 账号由后端首次启动读取环境变量
--      KAOYAN_OWNER_PASSWORD 自动创建并绑定 OWNER 角色，普通用户走自助注册。
--   3. 子系统/默认菜单、AI 提示词模板、每日一句真实语录库等全局数据，
--      由后端启动时的 ApplicationRunner 自动播种，无需写入本脚本。
-- ============================================================================

-- 1. 内置角色
INSERT IGNORE INTO studio_sys_role (id, code, name, descr, builtin, sort_order) VALUES
  (1, 'ADMIN',   '内容管理员', '维护题库与公共学习内容（不含全量学习报告与安全审计；如需可由所有者通过自定义角色单独授予）', 1, 0),
  (2, 'GATE',    '构建闸门',   '系统内部契约测试角色：受保护，不可分配、编辑或删除', 1, 0),
  (3, 'LEARNER', '考生',       '日常学习角色：作答研习、错题复现、笔记与计时，查看本人报告与个人每日一句，使用 AI 对话与精讲，并可管理本人私有题库与视图', 1, 0),
  (4, 'OWNER',   '所有者',     '隐式持有全部权限，不可编辑、不可删除、不可通过接口分配', 1, 0);

-- 2. 权限字典（与 PermissionCatalog.ALL_CODES 一致的 15 个有效权限码；
--    label 为界面短名，descr 为一句话说明，detail 为 Markdown 能力清单；
--    口径与 V66__permission_semantic_catalog.sql 保持一致，由契约测试锁定）
INSERT IGNORE INTO studio_sys_permission (code, grp, label, descr, detail) VALUES
  ('system:admin', '平台治理', '平台系统管理',
   '隐式拥有全部权限；管理公共子系统与菜单骨架、系统提示词、遗留数据修复与平台级设置；仅系统管理员可授予',
   '**可以做**\n- 隐式拥有系统内全部权限（含下列所有权限码），无需逐角色勾选\n- 管理公共子系统与菜单骨架、系统级提示词模板、遗留数据修复等平台治理功能\n- 授予或回收 `system:admin`、`role:manage`、`user:manage` 等高管权限（仅系统管理员可授予）\n\n**边界**\n- OWNER 为受保护内置角色，不可编辑、删除或通过接口分配；所有治理操作仍受防提权规则约束'),
  ('role:manage', '平台治理', '角色与权限管理',
   '新建/编辑/删除自定义角色、配置权限矩阵、查看用户与角色；受防提权约束，不能授予高管码或受保护角色',
   '**可以做**\n- 新建、编辑、删除自定义角色，配置每个角色的权限矩阵\n- 查看用户列表、角色成员与 `/api/rbac` 角色矩阵\n- 为用户分配非受保护角色（OWNER、GATE 不可经界面分配）\n\n**边界**\n- 不能授予或移除高管权限码 `system:admin`、`role:manage`、`user:manage`（仅系统管理员可操作）\n- 不能修改 OWNER/GATE 等受保护角色；非系统管理员不能变更高管账号'),
  ('user:manage', '平台治理', '账号管理',
   '创建账号、启停、重置密码（强制首登改密）、解锁、踢下线、修改昵称邮箱；OWNER 与高管账号受保护',
   '**可以做**\n- 创建普通账号、启用或停用账号\n- 重置密码（生成临时密码并强制首登改密）、解锁登录锁定、踢下线\n- 修改用户昵称、邮箱等资料\n\n**边界**\n- 不能停用、重置密码或踢下线 OWNER 与高管账号（受保护）\n- 角色分配与权限矩阵配置属于 `role:manage`，本权限不包含角色治理'),
  ('audit:read', '监督与运维', '审计日志查看',
   '查看安全与操作审计日志（登录、账号/角色变更、内容增删等留痕）；不含后端运行日志',
   '**可以做**\n- 查看平台安全审计与操作审计日志：登录、账号与角色变更、题目/内容删除等关键操作留痕\n- 在「系统治理 · 审计与运行日志」中按条件检索\n\n**边界**\n- 不含后端运行日志（`ops:system`）\n- 不含跨用户批改报告（`report:any`）'),
  ('report:any', '监督与运维', '全量报告查看',
   '跨用户查看、下载全部批改报告及报告附件；无此权限仅能访问本人报告（越权返回 404/403）',
   '**可以做**\n- 跨用户查看全部批改报告与学情报告\n- 下载任意用户的报告文件，包括 `/reports/` 下的报告静态附件\n\n**边界**\n- 无此权限时仅能查看、下载本人报告；访问他人报告下载返回 404，访问他人静态文件返回 403\n- 不含审计日志（`audit:read`）与运行日志（`ops:system`）'),
  ('ops:system', '监督与运维', '运行日志查看',
   '查看后端运行日志（out/err 尾部）用于排障；不含安全审计日志，不包含重启等运维操作',
   '**可以做**\n- 在「系统治理 · 审计与运行日志」查看后端标准输出/错误日志尾部，用于排障\n\n**边界**\n- 不含安全审计日志（`audit:read`）\n- 当前不提供重启服务等高危运维操作；系统级配置与提示词治理属于 `system:admin`'),
  ('content:write', '公共内容', '公共内容维护',
   '维护全站公共题库/题组/题目、公共试卷视图、每日一句公共句库与投稿收编、全站 AI 精讲、公共文件；不能改他人私有内容',
   '**可以做**\n- 维护全站公共（SYSTEM）题库、题组与公共题目：增删改、排序、题库成员\n- 维护公共试卷视图（研习卷）、视图组、题目项与菜单挂载\n- 发布/批量发布每日一句公共句库、收编用户投稿、处理公共核对反馈\n- 发布全站共享 AI 精讲（SYSTEM 版本）、撤回与重新上架\n- 查看与删除全站公共上传文件\n\n**边界**\n- 不能修改其他用户的私有题库、题目与试卷视图（私有内容仅本人可写）\n- 不管账号、角色与系统设置；不含审计日志与全量报告'),
  ('content:read', '公共内容', '公共内容浏览',
   '只读浏览公共或本人可见的题库、题目、试卷视图与内容统计；不含作答与写入（考生凭 study:self 同样可读）',
   '**可以做**\n- 只读浏览公共内容，以及本人有权访问的题库、题目、试卷视图\n- 查看内容统计概览（如全站题目总数）\n\n**边界**\n- 不含作答、判分与任何写入操作；写入需 `content:write` 或 `library:own`\n- 菜单、子系统、个人标签的基础浏览对所有登录用户开放，不在本权限管控范围'),
  ('study:self', '个人学习', '个人学习与作答',
   '本人作答判分、错题复现、笔记、计时、个人报告，以及个人每日一句句库与投稿；AI 生成另需 ai:use',
   '**可以做**\n- 完成本人的作答、判分、错题复现、笔记、计时与学习数据统计\n- 生成、查看与下载本人的批改/学情报告\n- 管理个人每日一句句库、投稿与个人 AI 生成配置（AI 生成另需 `ai:use`）\n\n**边界**\n- 仅覆盖本人学习数据；跨用户查看全部报告需 `report:any`\n- 不包含公共内容维护（`content:write`）与账号/角色管理'),
  ('library:own', '个人学习', '私有题库与视图',
   '管理本人的私有题库、题组、试卷视图（研习卷）与菜单挂载；仅限归属本人的资源',
   '**可以做**\n- 创建和管理本人的私有题库、题组、题目与试卷视图（研习卷）\n- 管理私有视图的题目项、排序与菜单挂载\n- 上传本人使用的文件资产\n\n**边界**\n- 只能操作归属本人的资源\n- 不能修改公共（SYSTEM）内容（需 `content:write`），也不能操作他人私有内容\n- 不含学习作答数据（`study:self`）'),
  ('ai:use', '智能能力', 'AI 对话与精讲',
   '使用 AI 对话/工作台、AI 精讲生成与全站共享、每日一句 AI 生成、个人提示词试跑；不含系统提示词治理',
   '**可以做**\n- 使用 AI 对话、AI 工作台与 AI 工坊\n- 生成 AI 精讲（个人版本）、使用每日一句 AI 生成\n- 试跑个人提示词、配置个人 AI 提供商与密钥\n\n**边界**\n- 全站共享 AI 精讲发布需 `content:write`\n- 系统级提示词模板治理需 `system:admin`\n- 不含任何账号、角色或审计管理权限'),
  ('kb:read', '智能能力', '知识库浏览与检索',
   '浏览公共与本人知识文档、检索知识片段、查看索引同步状态；不含任何写入',
   '**可以做**\n- 浏览公共（`SYSTEM`）与本人的知识库文档，查看分块与原文\n- 在「知识库 · 知识检索」按关键词与维度检索，结果自动按可见性过滤\n- 让 AI 在回答前自动检索知识库并标注 `[K1]` 形式的引用来源\n\n**边界**\n- 只能看到本人文档与公共文档；他人私有文档一律不命中，直连接口返回 403\n- 不含上传、编辑、删除文档（`kb:write`）与业务索引重建（`kb:sync`）'),
  ('kb:write', '智能能力', '知识文档维护',
   '上传、粘贴、编辑、删除本人的知识库文档并重建本篇分块索引；不能改他人文档',
   '**可以做**\n- 上传 PDF/Word/Markdown/HTML/TXT/CSV 文档，或直接粘贴 Markdown 新建文档\n- 编辑、重命名、删除本人文档，重建本篇分块索引\n- 通过 AI 助手代建或改写知识文档（与界面走同一套鉴权与归属校验）\n\n**边界**\n- 只能操作归属本人的文档；公共知识由内容管理员维护\n- 不含全量业务索引重建（`kb:sync`）'),
  ('kb:sync', '智能能力', '知识索引重建',
   '把系统业务数据（题目/笔记/视图/共享包/统计）编入知识索引，执行增量或全量重建',
   '**可以做**\n- 把本人可见的题目、笔记、研习视图、共享包与学习统计编入知识索引\n- 执行增量同步或全量重建，并查看任务进度与失败原因\n\n**边界**\n- 只索引当前账号有权查看的数据，不越权编入他人私有内容\n- 不含文档内容编辑（`kb:write`）'),
  ('ai:memory', '智能能力', 'AI 记忆管理',
   '查看、编辑、删除与暂停本人 AI 长期记忆；记忆严格按账号隔离',
   '**可以做**\n- 查看、编辑、删除本人的 AI 长期记忆（偏好、事实、薄弱点摘要）\n- 暂停或恢复记忆注入，让 AI 回答不携带历史记忆\n\n**边界**\n- 记忆严格按账号隔离，任何人（含管理员）不能读取他人记忆\n- 不含 AI 对话与精讲的使用权限（`ai:use`）')
ON DUPLICATE KEY UPDATE
  grp = VALUES(grp),
  label = VALUES(label),
  descr = VALUES(descr),
  detail = VALUES(detail);

-- 3. 角色-权限矩阵
INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code = 'ADMIN'
  AND p.code IN ('ai:memory', 'ai:use', 'content:read', 'content:write',
                 'kb:read', 'kb:sync', 'kb:write', 'library:own', 'study:self');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code = 'GATE'
  AND p.code IN ('ai:memory', 'ai:use', 'content:read', 'content:write',
                 'kb:read', 'ops:system', 'study:self');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code = 'LEARNER'
  AND p.code IN ('ai:memory', 'ai:use', 'content:read', 'kb:read', 'kb:sync', 'kb:write',
                 'library:own', 'study:self');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r CROSS JOIN studio_sys_permission p
WHERE r.code = 'OWNER';

-- 4. 系统参数默认值（与 V76 历史升级路径一致）
INSERT IGNORE INTO studio_sys_setting (setting_key, setting_value)
VALUES ('account.cancel.cooling-days', '3');
