/**
 * 审计动作的统一中文名与配色。
 * 所有展示审计动作的界面（审计与运行日志、用户详情里的操作记录等）都必须复用这里的映射，
 * 不要在各个页面各写一套，避免同一个动作在不同页面显示成不同名字。
 *
 * 命名约定：新代码统一用 `模块.动作` 的点分小写（如 auth.login、question.create、share-pack.publish）。
 * 下面带「(历史)」的条目是早期版本写入库里的旧名字，已不再产生新数据，但历史记录仍在，
 * 因此保留映射以免界面直接暴露原始英文。
 */
export const AUDIT_ACTION_LABELS: Record<string, string> = {
  // 登录与会话
  'auth.login': '登录系统',
  'auth.register': '自助注册',
  'auth.password.change': '用户自助改密',
  'login.ok': '登录成功（历史）',
  'login.fail': '登录失败（历史）',
  'logout': '退出登录（历史）',
  'password.change': '修改密码（历史）',
  // 账号管理
  'user.create': '创建账号',
  'user.update': '修改账号信息/状态',
  'user.reset-password': '重置密码',
  'user.unlock': '解除账号锁定',
  'user.kick': '强制踢下线',
  'user.purge': '注销账号（彻底清除数据）',
  // 账号注销
  'account.cancel.request': '申请注销账号',
  'account.cancel.revoke': '撤销注销申请',
  // 角色
  'role.create': '创建角色',
  'role.update': '修改角色',
  'role.delete': '删除角色',
  // 系统设置
  'setting.account-cancel.update': '修改注销冷静期',
  // 个人资料
  'profile.update': '修改个人资料',
  'profile.avatar.update': '更新头像',
  'profile.avatar.clear': '移除头像',
  // 题库与题目
  'question.create': '新增题目',
  'question.update': '修改题目',
  'question.batch-subject': '批量修改题目科目',
  // 菜单与子系统
  'menu.save': '保存菜单',
  'menu.delete': '删除菜单',
  'subsystem.create': '创建子系统',
  'subsystem.update': '修改子系统',
  'subsystem.delete': '删除子系统',
  // 共享包
  'share-pack.publish': '发布共享包',
  'share-pack.withdraw': '撤回共享包',
  'share-pack.republish': '重新发布共享包',
  'share-pack.archive': '归档共享包',
  'share-pack.import': '导入共享包',
  'share-pack.update-meta': '修改共享包信息',
  // 个人科目/标签
  'my-subject.create': '新增个人科目',
  'my-subject.update': '修改个人科目',
  'my-subject.delete': '删除个人科目',
  'my-tag.create': '新增标签',
  'my-tag.update': '修改标签',
  'my-tag-category.create': '新增标签分类',
  'my-tag-category.update': '修改标签分类',
  // 字典（历史命名）
  'dict.subject.create': '新增科目字典（历史）',
  'dict.subject.update': '修改科目字典（历史）',
  'dict.subject.delete': '删除科目字典（历史）',
  'dict.qtype.create': '新增题型字典（历史）',
  'dict.qtype.update': '修改题型字典（历史）',
  'dict.qtype.delete': '删除题型字典（历史）',
  // 撤销与文件
  'undo.execute': '执行撤销删除',
  'undo.restore': '恢复删除内容',
  // AI
  'ai.key-reveal': '查看 AI 密钥',
}

/** 审计目标类型的统一中文名（targetType 存的是英文表意串）。 */
export const AUDIT_TARGET_LABELS: Record<string, string> = {
  user: '账号',
  role: '角色',
  menu: '菜单',
  subsystem: '子系统',
  setting: '系统设置',
  share_pack: '共享包',
  question: '题目',
  tag: '标签',
  tag_category: '标签分类',
  user_subject: '个人科目',
  ai_provider: 'AI 服务商',
}

/** 返回目标类型的中文名，未收录时原样返回。 */
export function auditTargetLabel(targetType: string | null | undefined): string {
  const t = String(targetType || '')
  return AUDIT_TARGET_LABELS[t] || t
}

/** 返回动作的中文名，未收录时原样返回英文动作名。 */
export function auditActionLabel(action: string | null | undefined): string {
  const a = String(action || '')
  return AUDIT_ACTION_LABELS[a] || a
}

export type AuditTagType = 'error' | 'warning' | 'success' | 'info'

/** 审计动作标签的语义配色：失败/删除/撤回/注销 红，登录/创建/发布 绿，修改/撤销/归档 橙，其余 蓝。 */
export function auditActionTagType(action: string | null | undefined): AuditTagType {
  const a = String(action || '').toLowerCase()
  if (/fail|delete|remove|withdraw|purge/.test(a)) return 'error'
  if (/login|create|publish|register/.test(a)) return 'success'
  if (/update|undo|reset|archive|change|kick|unlock|cancel/.test(a)) return 'warning'
  return 'info'
}
