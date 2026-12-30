/**
 * 作答历史来源标签的唯一口径。
 *
 * 后端 AnswerHistoryService 按 studio_practice_attempt.scene 给出 sourceLabel：
 * 首刷（批次 FIRST）／研习（批次 STUDY）／重刷（整卷重刷 REDO）／复现（错题复现 DRILL）。
 * 任何展示作答历史的地方（题卡「历史」页签、复现「作答历史」抽屉、题目详情抽屉）
 * 都必须用这里的顺序、文案与配色，禁止各页自造一套。
 */
export type AttemptSourceKey = 'FIRST' | 'STUDY' | 'REDO' | 'DRILL'

export const ATTEMPT_SOURCES: { key: AttemptSourceKey; label: string; tagType: 'info' | 'success' | 'warning' | 'primary' }[] = [
  { key: 'FIRST', label: '首刷', tagType: 'info' },
  { key: 'STUDY', label: '研习', tagType: 'success' },
  { key: 'REDO', label: '重刷', tagType: 'warning' },
  { key: 'DRILL', label: '复现', tagType: 'primary' },
]

/** 历史条目的来源文案：缺省按复现处理（复现是旧数据的唯一来源）。 */
export function attemptSourceLabelOf(row: any): string {
  const label = String(row?.sourceLabel || '').trim()
  if (label) return label
  const scene = String(row?.scene || '').toUpperCase()
  if (scene === 'FIRST') return '首刷'
  if (scene === 'STUDY') return '研习'
  if (scene === 'REDO') return '重刷'
  return '复现'
}

/** 来源标签配色：首刷中性、研习绿、重刷黄、复现主色。 */
export function attemptSourceTagType(label?: string | null): 'info' | 'success' | 'warning' | 'primary' {
  const hit = ATTEMPT_SOURCES.find(s => s.label === String(label || '').trim())
  return hit ? hit.tagType : 'primary'
}
