import type { Bank, BankGroup } from '@/types'

export interface GroupedBankSelectOption {
  type: 'group'
  label: string
  key: string
  /** 分组名的补充搜索词（子项 searchText 已包含分组名，这里保留便于外部调试/扩展） */
  searchText: string
  children: Array<{ label: string; value: number; searchText: string; [key: string]: any }>
  [key: string]: any
}

/**
 * 按「题库展示分组」（用户自定义分组 studio_bank_group）归类题库下拉选项。
 * 与题库管理左侧分组顺序一致（sortOrder 升序、id 次序），空分组不显示；
 * 未分组或分组不在当前可见列表中的题库统一归入末尾「未分类」，不写死错题库/试卷库等业务分类。
 *
 * 每个子项带 `searchText`（题库显示名 + 题库原名 + 所属分组名 + 公共/我的题库标记），
 * 配合 `bankOptionFilter` 使用后，输入分组名（如「数据库」「概率论」）也能筛出组内题库，
 * 且支持空格分隔多关键词（如「408 2024」）。
 */
export function groupBankOptions(
  banks: Array<Partial<Bank> & { id: number | string; name: string }>,
  groups: Array<Partial<BankGroup> & { id: number | string; name: string }>,
  opts?: { labelOf?: (b: any) => string },
): GroupedBankSelectOption[] {
  const labelOf = opts?.labelOf || ((b: any) => String(b.name))
  const sortedGroups = [...(groups || [])].sort(
    (a, b) => Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id),
  )
  const scopeText = (b: any) => (b.scopeType === 'SYSTEM' ? '公共题库' : '我的题库')
  const toLeaf = (b: any, groupName: string) => {
    const label = labelOf(b)
    const searchText = [label, b.name, groupName, scopeText(b)].filter(Boolean).join(' ')
    return { label, value: Number(b.id), searchText }
  }
  const out: GroupedBankSelectOption[] = []
  for (const g of sortedGroups) {
    const groupName = String(g.name)
    const children = banks
      .filter(b => b.groupId != null && Number(b.groupId) === Number(g.id))
      .map(b => toLeaf(b, groupName))
    if (children.length) out.push({ type: 'group', label: groupName, key: `bank-grp-${g.id}`, searchText: groupName, children })
  }
  const ungrouped = banks.filter(b => !b.groupId || !sortedGroups.some(g => Number(g.id) === Number(b.groupId)))
  if (ungrouped.length) {
    const children = ungrouped.map(b => toLeaf(b, '未分类'))
    out.push({ type: 'group', label: '未分类', key: 'bank-grp-ungrouped', searchText: '未分类', children })
  }
  return out
}

/**
 * 题库下拉统一过滤函数（Naive UI NSelect `:filter`）：大小写不敏感，空格分隔的多关键词全部命中才保留。
 * 匹配范围是 `groupBankOptions` 写入的 searchText（含分组名），也兼容未分组的朴素 `{ label, value }` 选项。
 */
export function bankOptionFilter(pattern: string, option: any): boolean {
  const tokens = String(pattern || '').trim().toLowerCase().split(/\s+/).filter(Boolean)
  if (!tokens.length) return true
  const text = String(option?.searchText || option?.label || '').toLowerCase()
  return tokens.every(t => text.includes(t))
}
