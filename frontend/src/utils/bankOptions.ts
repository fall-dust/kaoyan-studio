import type { Bank, BankGroup } from '@/types'

export interface GroupedBankSelectOption {
  type: 'group'
  label: string
  key: string
  children: Array<{ label: string; value: number; [key: string]: any }>
  [key: string]: any
}

/**
 * 按「题库展示分组」（用户自定义分组 studio_bank_group）归类题库下拉选项。
 * 与题库管理左侧分组顺序一致（sortOrder 升序、id 次序），空分组不显示；
 * 未分组或分组不在当前可见列表中的题库统一归入末尾「未分类」，不写死错题库/试卷库等业务分类。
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
  const toLeaf = (b: any) => ({ label: labelOf(b), value: Number(b.id) })
  const out: GroupedBankSelectOption[] = []
  for (const g of sortedGroups) {
    const children = banks.filter(b => b.groupId != null && Number(b.groupId) === Number(g.id)).map(toLeaf)
    if (children.length) out.push({ type: 'group', label: String(g.name), key: `bank-grp-${g.id}`, children })
  }
  const ungrouped = banks.filter(b => !b.groupId || !sortedGroups.some(g => Number(g.id) === Number(b.groupId)))
  if (ungrouped.length) out.push({ type: 'group', label: '未分类', key: 'bank-grp-ungrouped', children: ungrouped.map(toLeaf) })
  return out
}
