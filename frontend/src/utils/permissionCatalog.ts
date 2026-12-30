/** 与后端 PermissionCatalog 一致的权限展示元数据，供矩阵卡片与勾选项中文呈现。 */
export const SUPER_ADMIN_ONLY_PERMISSIONS = new Set(['system:admin', 'role:manage', 'user:manage'])

export const PERMISSION_SHORT_LABELS: Record<string, string> = {
  'system:admin': '平台系统管理',
  'user:manage': '普通账号管理',
  'role:manage': '角色权限配置',
  'content:write': '题库内容维护',
  'content:read': '题库内容读取',
  'library:own': '私有题库与视图',
  'study:self': '个人学习作答',
  'ai:use': 'AI 对话与精讲',
  'audit:read': '安全审计查看',
  'ops:system': '运行日志运维',
  'report:any': '查看全部报告',
}
