-- ============================================================================
-- V79__kb_permission_semantic_catalog.sql
-- 知识库与 AI 原生层权限（沿用 V66 语义口径：每码含 label / 一句话 descr / Markdown detail）：
--   kb:read    浏览与检索知识库（公共 + 本人文档，结果按可见性过滤）
--   kb:write   维护本人知识文档（上传/粘贴/编辑/删除 + 重建本篇索引）
--   kb:sync    把业务数据编入知识索引（增量/全量重建 + 任务进度）
--   ai:memory  管理本人 AI 长期记忆（查看/编辑/删除/暂停注入）
-- 分组统一归入「智能能力」，与 ai:use 同组；并补齐内置角色授权。
-- 幂等：DML 全部使用 ON DUPLICATE KEY UPDATE / INSERT IGNORE。
-- 注意：detail 文案内引用权限码一律使用反引号，避免与 SQL 字符串边界冲突。
-- ============================================================================

INSERT INTO studio_sys_permission (code, grp, label, descr, detail) VALUES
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

-- 内置角色授权：知识库读权限对全部内置角色开放；写/同步给内容管理员与所有者；记忆管理给全部角色。
INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code IN ('ADMIN', 'GATE', 'LEARNER', 'OWNER')
  AND p.code IN ('kb:read', 'ai:memory');

INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code IN ('ADMIN', 'OWNER')
  AND p.code IN ('kb:write', 'kb:sync');

-- 学习者默认也可维护本人知识文档（私有文档，严格按 uid 隔离）
INSERT IGNORE INTO studio_sys_role_permission (role_id, permission_code)
SELECT r.id, p.code FROM studio_sys_role r JOIN studio_sys_permission p
WHERE r.code = 'LEARNER' AND p.code = 'kb:write';
