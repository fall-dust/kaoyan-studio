/**
 * 视图「公共 / 我的（独有）」展示层分类工具。
 * 仅用于列表、下拉与导航分组的展示收纳；不改变视图归属、题库挂载、权限或任何底层数据。
 */

export function viewCfg(v: any): any {
  const c = v?.config ?? v?.configJson
  if (c && typeof c === 'object') return c
  if (typeof c === 'string') {
    try { return JSON.parse(c) || {} } catch { return {} }
  }
  return {}
}

/** 公共试卷视图：系统预置的整卷真题研习视图（origin=paper 且 purpose=paper）。 */
export function isPublicPaperView(v: any): boolean {
  const c = viewCfg(v)
  if (c.origin === 'ai' || c.purpose === 'page') return false
  return v?.kind === 'PAPER' && (c.origin === 'paper' || c.purpose === 'paper')
}

/** 我的 / 独有视图：自建、AI 生成、挂载定制或临时研习视图（非系统预置整卷真题）。 */
export function isCustomView(v: any): boolean {
  return !isPublicPaperView(v)
}

export function extractYear(name?: string | null): number | null {
  const m = String(name || '').match(/(?:19|20)\d{2}/)
  return m ? Number(m[0]) : null
}

/**
 * 自然排序：
 * - 公共试卷视图传 groupBySub=true 时先按子系统聚拢再按年份升序，避免 408 与数学年份交错；
 * - 其余按名称中的年份升序（无年份者按 sortOrder 排后），最后回退 id。
 */
export function naturalSortViews(list: any[], groupBySub = false): any[] {
  return [...list].sort((a, b) => {
    if (groupBySub) {
      const sa = a.subsystemId ?? 9999
      const sb = b.subsystemId ?? 9999
      if (sa !== sb) return sa - sb
    }
    const ya = extractYear(a.name)
    const yb = extractYear(b.name)
    if (ya !== null && yb !== null && ya !== yb) return ya - yb
    if (ya !== null && yb === null) return -1
    if (ya === null && yb !== null) return 1
    const so = Number(a.sortOrder || 0) - Number(b.sortOrder || 0)
    if (so !== 0) return so
    return Number(a.id || 0) - Number(b.id || 0)
  })
}

/** 构造 NSelect 分组选项：我的视图在前，公共试卷视图在后。 */
export function buildViewGroupOptions(
  list: any[],
  labelFn: (v: any) => string,
  valueFn: (v: any) => string | number = (v) => v.id,
): any[] {
  const mine = naturalSortViews(list.filter(isCustomView), false)
  const pub = naturalSortViews(list.filter(isPublicPaperView), true)
  const opts: any[] = []
  if (mine.length) {
    opts.push({
      type: 'group',
      key: '__grp_my_views',
      label: '我的视图（自建 · 定制）',
      children: mine.map(v => ({ label: labelFn(v), value: valueFn(v) })),
    })
  }
  if (pub.length) {
    opts.push({
      type: 'group',
      key: '__grp_pub_views',
      label: '公共试卷视图（整卷真题）',
      children: pub.map(v => ({ label: labelFn(v), value: valueFn(v) })),
    })
  }
  return opts
}
