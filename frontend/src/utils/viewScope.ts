/**
 * 视图「公共 / 我的」展示层分类工具。
 * 仅按视图的归属（scopeType）做下拉分组收纳，不根据标题、年份、kind 或 origin 特殊化任何视图。
 */

export function viewCfg(v: any): any {
  const c = v?.config ?? v?.configJson
  if (c && typeof c === 'object') return c
  if (typeof c === 'string') {
    try { return JSON.parse(c) || {} } catch { return {} }
  }
  return {}
}

export function isPublicView(v: any): boolean {
  return v?.scopeType !== 'USER'
}

export function isCustomView(v: any): boolean {
  return v?.scopeType === 'USER'
}

/** 按视图 sortOrder（再按 id）稳定排序，与视图管理页及菜单排序口径一致。 */
export function naturalSortViews(list: any[], _groupBySub = false): any[] {
  return [...list].sort((a, b) => {
    const so = Number(a.sortOrder || 0) - Number(b.sortOrder || 0)
    if (so !== 0) return so
    return Number(a.id || 0) - Number(b.id || 0)
  })
}

/** 构造 NSelect 分组选项：我的私有视图在前，公共视图在后（纯归属维度，无试卷特殊分组）。 */
export function buildViewGroupOptions(
  list: any[],
  labelFn: (v: any) => string,
  valueFn: (v: any) => string | number = (v) => v.id,
): any[] {
  const mine = naturalSortViews(list.filter(isCustomView), false)
  const pub = naturalSortViews(list.filter(isPublicView), false)
  const opts: any[] = []
  if (mine.length) {
    opts.push({
      type: 'group',
      key: '__grp_my_views',
      label: '我的私有视图',
      children: mine.map(v => ({ label: labelFn(v), value: valueFn(v) })),
    })
  }
  if (pub.length) {
    opts.push({
      type: 'group',
      key: '__grp_pub_views',
      label: '公共共享视图',
      children: pub.map(v => ({ label: labelFn(v), value: valueFn(v) })),
    })
  }
  return opts
}

/** 系统内置功能页选项（菜单管理页与挂载视图弹窗共用同一来源，不另造清单） */
export const SYSTEM_PAGE_OPTIONS: { label: string; value: string }[] = [

  { label: '错题复现', value: 'drill' },
  { label: '判分记录', value: 'judge-log' },
  { label: '考点索引', value: 'kpmap' },
  { label: '学习中心', value: 'my' },
  { label: '统计看板', value: 'stats' },
  { label: '题库管理', value: 'bank-admin' },
  { label: '共享题库', value: 'shared' },
  { label: '我的科目', value: 'subject-type-admin' },
  { label: '视图管理', value: 'views' },
  { label: '菜单管理', value: 'menus' },
  { label: '试卷库', value: 'papers' },
  { label: '批改报告', value: 'reports' },
  { label: 'AI 工作台', value: 'ai-chat' },
  { label: 'AI 工坊', value: 'ai-studio' },
  { label: '提示词治理', value: 'ai-prompts' },
  // 知识库各页都是独立功能页，逐个登记；菜单只负责挂载，不共享同一个 view_key
  { label: '知识总览', value: 'kb-home' },
  { label: '文档库', value: 'kb-docs' },
  { label: '知识检索', value: 'kb-search' },
  { label: '索引同步', value: 'kb-sync' },
  { label: '公共知识治理', value: 'kb-system' },
  { label: '运行日志', value: 'logs' },
]
