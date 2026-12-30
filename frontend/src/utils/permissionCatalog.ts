// 权限展示目录（前端兜底层）
// 权威文案（短名 label / 一句话 descr / Markdown 能力清单 detail / 分组 grp）由后端
// studio_sys_permission 字典下发：GET /api/rbac（管理者矩阵）与 GET /api/permissions/catalog（登录可读）。
// 本文件仅在接口字段缺失（如旧版本后端、网络失败）时提供中文短名兜底，并维护与后端
// PermissionCatalog.ALL_CODES / SUPER_ADMIN_ONLY_CODES 对齐的常量与分组顺序。

export interface PermissionCatalogItem {
  code: string
  grp?: string
  label?: string
  descr?: string
  detail?: string
}

/** 权限码 → 中文短名兜底（与 V66 种子 label 保持一致） */
export const PERMISSION_SHORT_LABELS: Record<string, string> = {
  'system:admin': '平台系统管理',
  'role:manage': '角色与权限管理',
  'user:manage': '账号管理',
  'audit:read': '审计日志查看',
  'report:any': '全量报告查看',
  'ops:system': '运行日志查看',
  'content:write': '公共内容维护',
  'content:read': '公共内容浏览',
  'study:self': '个人学习与作答',
  'library:own': '私有题库与视图',
  'ai:use': 'AI 对话与精讲',
}

/** 权限分组展示顺序（与 V66 grp 口径一致；未知分组排最后） */
export const PERMISSION_GROUP_ORDER = [
  '平台治理',
  '监督与运维',
  '公共内容',
  '个人学习',
  '智能能力',
]

/** 仅 system:admin 可授予/修改的高管权限码（与后端 PermissionCatalog.SUPER_ADMIN_ONLY_CODES 对齐） */
export const SUPER_ADMIN_ONLY_PERMISSIONS = new Set(['system:admin', 'role:manage', 'user:manage'])

/** 统一取权限中文名：优先接口下发 label，其次前端兜底短名，最后回退权限码本身 */
export function permissionLabel(perm?: PermissionCatalogItem | string | null): string {
  if (typeof perm === 'string') return PERMISSION_SHORT_LABELS[perm] || perm
  const code = perm?.code || ''
  return perm?.label || PERMISSION_SHORT_LABELS[code] || code
}

/** 按固定分组顺序对权限项分组，供矩阵弹窗与权限说明抽屉复用 */
export function groupPermissions<T extends { grp?: string }>(list: T[]): { group: string; list: T[] }[] {
  const groups = new Map<string, T[]>()
  for (const p of list) {
    const g = String(p.grp || '其他')
    if (!groups.has(g)) groups.set(g, [])
    groups.get(g)!.push(p)
  }
  const rank = (g: string) => {
    const i = PERMISSION_GROUP_ORDER.indexOf(g)
    return i < 0 ? 99 : i
  }
  return [...groups.entries()]
    .sort((a, b) => rank(a[0]) - rank(b[0]) || a[0].localeCompare(b[0], 'zh-Hans-CN'))
    .map(([group, items]) => ({ group, list: items }))
}
