-- ============================================================================
-- V65：收敛内置 ADMIN（内容管理员）矩阵，剥离跨用户全量报告与安全审计职责
-- ----------------------------------------------------------------------------
-- 版本说明：V64 版本号已被并行的「后台任务中心」迁移占用，本迁移顺延为 V65。
-- 背景：
--   ADMIN 原 7 个权限码捆绑「内容维护 + 全量报告 report:any + 安全审计 audit:read」
--   三类职责，违反最小权限与职责分离；当前 ADMIN 无任何用户绑定，剥离无运行时影响。
-- 目标矩阵（5 码，纯内容编辑）：
--   ai:use / content:read / content:write / library:own / study:self
-- 说明：
--   1. audit:read、report:any 仍是有效权限码（字典与接口鉴权不变），
--      仅不再内置给 ADMIN；将来需要审计员/学情查看者时，由 OWNER 通过
--      自定义角色按需授予（审计员=audit:read；学情查看=report:any+content:read）。
--   2. OWNER 隐式全权限且数据库持有完整字典，不受本迁移影响。
--   3. 幂等：DELETE/UPDATE 可重复执行；空库经 02-seed.sql 初始化后再跑本迁移同样成立。
-- ============================================================================

DELETE rp
FROM studio_sys_role_permission rp
JOIN studio_sys_role r ON r.id = rp.role_id
WHERE r.code = 'ADMIN'
  AND rp.permission_code IN ('audit:read', 'report:any');

UPDATE studio_sys_role
SET descr = '维护题库与公共学习内容（不含全量学习报告与安全审计；如需可由所有者通过自定义角色单独授予）'
WHERE code = 'ADMIN';
