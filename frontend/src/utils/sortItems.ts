/** 全项目统一的分组/列表排序方式与比较器（自定义 sortOrder、拼音/首字母、创建时间、最近更新、数量等） */

export type SortMode =
  | 'manual'
  | 'name-asc'
  | 'name-desc'
  | 'created-desc'
  | 'created-asc'
  | 'updated-desc'
  | 'count-desc'
  | 'score-desc'

export interface SortOption { label: string; value: string }

export const SORT_MODE_LABELS: Record<SortMode, string> = {
  manual: '自定义顺序（可拖拽）',
  'name-asc': '名称拼音 / 首字母 A → Z',
  'name-desc': '名称拼音 / 首字母 Z → A',
  'created-desc': '创建时间（新 → 旧）',
  'created-asc': '创建时间（旧 → 新）',
  'updated-desc': '最近更新时间',
  'count-desc': '数量（多 → 少）',
  'score-desc': '分值（高 → 低）',
}

export function pickSortOptions(...modes: Array<[SortMode, string?]>): SortOption[] {
  return modes.map(([m, customLabel]) => ({ value: m, label: customLabel || SORT_MODE_LABELS[m] }))
}

export const GROUP_SORT_OPTIONS: SortOption[] = pickSortOptions(
  ['manual', '自定义顺序（可拖拽分组）'],
  ['name-asc'], ['name-desc'], ['created-desc'], ['created-asc'], ['updated-desc'], ['count-desc'],
)

export const ITEM_SORT_OPTIONS: SortOption[] = pickSortOptions(
  ['manual', '自定义顺序（可拖拽调序）'],
  ['name-asc'], ['name-desc'], ['created-desc'], ['created-asc'], ['updated-desc'], ['count-desc'],
)

/** 优先使用拼音 collation，numeric: true 保证「卷2」排在「卷10」前 */
const pinyinCollator: Intl.Collator = (() => {
  try {
    return new Intl.Collator(['zh-CN-u-co-pinyin', 'zh-Hans-CN-u-co-pinyin', 'zh', 'en'], { sensitivity: 'base', numeric: true })
  } catch {
    return new Intl.Collator('zh', { sensitivity: 'base', numeric: true })
  }
})()

export interface SortByModeOptions {
  countKey?: string
  scoreKey?: string
  countOf?: (item: any) => number
  scoreOf?: (item: any) => number
  nameOf?: (item: any) => string
}

function numId(v: any): number {
  const n = Number(v?.id)
  return Number.isFinite(n) ? n : 0
}

function toTime(raw: any): number | null {
  if (!raw) return null
  if (typeof raw === 'number') return raw
  const t = Date.parse(String(raw))
  return Number.isNaN(t) ? null : t
}

function timeOf(item: any, keys: string[]): number {
  for (const k of keys) {
    const t = toTime(item?.[k])
    if (t !== null) return t
  }
  // 没有显式时间字段时退回自增 id（顺序与创建先后一致），保证时间排序依然稳定可用
  return numId(item)
}

export function compareBySortMode(a: any, b: any, mode: string, opts: SortByModeOptions = {}): number {
  const nameA = opts.nameOf ? opts.nameOf(a) : String(a?.name ?? '')
  const nameB = opts.nameOf ? opts.nameOf(b) : String(b?.name ?? '')
  switch (mode) {
    case 'name-asc':
      return pinyinCollator.compare(nameA, nameB) || numId(a) - numId(b)
    case 'name-desc':
      return pinyinCollator.compare(nameB, nameA) || numId(a) - numId(b)
    case 'created-desc':
      return timeOf(b, ['createdAt', 'created_at']) - timeOf(a, ['createdAt', 'created_at']) || numId(b) - numId(a)
    case 'created-asc':
      return timeOf(a, ['createdAt', 'created_at']) - timeOf(b, ['createdAt', 'created_at']) || numId(a) - numId(b)
    case 'updated-desc':
      return timeOf(b, ['updatedAt', 'updated_at', 'createdAt']) - timeOf(a, ['updatedAt', 'updated_at', 'createdAt']) || numId(b) - numId(a)
    case 'count-desc': {
      const ca = opts.countOf ? opts.countOf(a) : Number(opts.countKey ? a?.[opts.countKey] : (a?.questionCount ?? a?.count ?? 0))
      const cb = opts.countOf ? opts.countOf(b) : Number(opts.countKey ? b?.[opts.countKey] : (b?.questionCount ?? b?.count ?? 0))
      return cb - ca || pinyinCollator.compare(nameA, nameB) || numId(a) - numId(b)
    }
    case 'score-desc': {
      const sa = opts.scoreOf ? opts.scoreOf(a) : Number(opts.scoreKey ? a?.[opts.scoreKey] : (a?.fullScore ?? a?.maxScore ?? 0))
      const sb = opts.scoreOf ? opts.scoreOf(b) : Number(opts.scoreKey ? b?.[opts.scoreKey] : (b?.fullScore ?? b?.maxScore ?? 0))
      return sb - sa || numId(a) - numId(b)
    }
    case 'manual':
    default:
      return Number(a?.sortOrder || 0) - Number(b?.sortOrder || 0) || numId(a) - numId(b)
  }
}

/** 不修改原数组的排序；mode 为 manual 或空时按 sortOrder 升序 */
export function sortByMode<T = any>(list: T[], mode: string | undefined | null, opts: SortByModeOptions = {}): T[] {
  const arr = (list || []).slice()
  return arr.sort((a, b) => compareBySortMode(a, b, mode || 'manual', opts))
}
