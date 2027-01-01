import { reactive } from 'vue'
import { apiGet } from '@/api/client'
import { QTYPE_LABELS, QTYPE_OPTIONS } from './questionOptions'

/** 科目代码唯一口径：题目 subjectCode 与空间环境变量 scope 共用；字典由后端「我的科目」运行时按当前用户供给。 */
export type SubjectTagType = 'info' | 'success' | 'warning' | 'error'

/** 内置科目代码（对齐考研统考科目代码：408 计算机学科专业基础、302 数学二、204 英语二；数据库 db） */
export const SUBJECT_CS408 = '408'
export const SUBJECT_MATH = '302'
export const SUBJECT_DB = 'db'
export const SUBJECT_ENGLISH = '204'

/**
 * 内置代码的规范名称：当用户字典里的名称为空、或直接把代码当成名称（如 408 科目的名称也存成 "408"）时兜底，
 * 保证「名称 + 灰色小字代码」两段都能区分显示，不会出现只有一个裸代码的情况。
 */
export const SUBJECT_CANONICAL_NAMES: Record<string, string> = {
  [SUBJECT_CS408]: '计算机学科专业基础',
  [SUBJECT_MATH]: '数学（二）',
  [SUBJECT_DB]: '数据库系统概论',
  [SUBJECT_ENGLISH]: '英语（二）',
}

/** 规范名称之外的常见写法别名（如共享包快照里的「计算机学科专业基础综合」），仅用于名称反查代码 */
const SUBJECT_NAME_ALIASES: Record<string, string> = {
  计算机学科专业基础综合: SUBJECT_CS408,
}

/** 历史旧科目代码（math / english / eng）→ 标准代码；只用于兼容旧链接与旧数据，读写一律归一到标准代码 */
const SUBJECT_CODE_ALIASES: Record<string, string> = {
  eng: SUBJECT_ENGLISH,
  english: SUBJECT_ENGLISH,
  math: SUBJECT_MATH,
  database: SUBJECT_DB,
}

export function normalizeSubjectCode(raw?: string | null): string {
  const s = String(raw ?? '').trim().toLowerCase()
  if (!s) return ''
  return SUBJECT_CODE_ALIASES[s] || s
}

/** 名称归一化比较：去空白、转小写、统一全角括号，用于「名称即代码 / 规范名别名」判定 */
function normSubjectName(raw?: string | null): string {
  return String(raw ?? '').trim().toLowerCase().replace(/\s+/g, '').replace(/（/g, '(').replace(/）/g, ')')
}

/**
 * 取科目展示名称（不含代码）。
 * 字典名称为空、或名称本身就等于代码（如 408 的名称也存成 "408"）时，回落到内置规范名称；
 * 自定义代码没有规范名时保留原代码，避免空白。
 */
export function subjectNameOf(code?: string | null): string {
  const c = normalizeSubjectCode(code)
  if (!c || c === 'all') return c === 'all' ? '全部科目' : ''
  const raw = String(SUBJECT_NAME_MAP[c] ?? '').trim()
  if (raw && normSubjectName(raw) !== normSubjectName(c)) return raw
  return SUBJECT_CANONICAL_NAMES[c] ?? (raw || c)
}

/**
 * 全站科目纯文本展示格式：名称（代码），如「软件项目管理（s_775143c888e9）」。
 * 仅用于 toast、空态文案、按钮等无法嵌入样式的纯文本上下文；
 * 下拉选项、标签、卡片等视觉元素请使用 SubjectLabel 组件（代码为灰色小字）。
 * 名称缺失或名称与代码相同时，先回落规范名称，保证代码始终有独立位置。
 */
export function subjectDisplayLabel(name?: string | null, code?: string | null): string {
  const c = String(code ?? '').trim()
  if (!c) return String(name ?? '').trim()
  const rawN = String(name ?? '').trim()
  const n = rawN && normSubjectName(rawN) !== normSubjectName(c)
    ? rawN
    : (SUBJECT_CANONICAL_NAMES[normalizeSubjectCode(c)] ?? rawN)
  if (!n) return c
  if (normSubjectName(n) === normSubjectName(c)) return c
  return `${n}（${c}）`
}

export const SUBJECT_CODE_OPTIONS = reactive<{ label: string; value: string }[]>([
  { label: subjectDisplayLabel(SUBJECT_CANONICAL_NAMES[SUBJECT_CS408], SUBJECT_CS408), value: SUBJECT_CS408 },
  { label: subjectDisplayLabel(SUBJECT_CANONICAL_NAMES[SUBJECT_MATH], SUBJECT_MATH), value: SUBJECT_MATH },
  { label: subjectDisplayLabel(SUBJECT_CANONICAL_NAMES[SUBJECT_DB], SUBJECT_DB), value: SUBJECT_DB },
  { label: subjectDisplayLabel(SUBJECT_CANONICAL_NAMES[SUBJECT_ENGLISH], SUBJECT_ENGLISH), value: SUBJECT_ENGLISH },
])

export const SUBJECT_SCOPE_VALUES = reactive<string[]>([SUBJECT_CS408, SUBJECT_MATH, SUBJECT_DB, SUBJECT_ENGLISH])

/**
 * 系统内置科目：与后端 SubjectCodes 对齐。
 * 用户把「我的科目」删空时用它兜底，保证空间预设的 scope 不会悬空成「选不了科目」的空页。
 */
const BUILTIN_SUBJECT_LIST: { name: string; code: string }[] = [
  { name: SUBJECT_CANONICAL_NAMES[SUBJECT_CS408], code: SUBJECT_CS408 },
  { name: SUBJECT_CANONICAL_NAMES[SUBJECT_MATH], code: SUBJECT_MATH },
  { name: SUBJECT_CANONICAL_NAMES[SUBJECT_DB], code: SUBJECT_DB },
  { name: SUBJECT_CANONICAL_NAMES[SUBJECT_ENGLISH], code: SUBJECT_ENGLISH },
]

/** 当前账号字典：科目代码 → 科目名称（按科目名反查代码用，如共享包快照只保存了科目名称）。 */
const SUBJECT_NAME_MAP = reactive<Record<string, string>>(
  Object.fromEntries(BUILTIN_SUBJECT_LIST.map(b => [b.code, b.name])),
)

/** 当前账号「我的科目」里真实存在的代码（不含内置兜底项），用于区分「空间预设科目」与「用户自建科目」。 */
export const USER_SUBJECT_CODES = reactive<string[]>([])

/** 该科目是否已在「我的科目」中定义；否则它只是内置兜底项。 */
export function isUserSubject(code?: string | null): boolean {
  return USER_SUBJECT_CODES.includes(normalizeSubjectCode(code))
}

/** 科目筛选标签类型：全站同一科目固定同色。 */
export const SUBJECT_TAG_TYPES = reactive<Record<string, SubjectTagType>>({
  [SUBJECT_CS408]: 'info',
  [SUBJECT_MATH]: 'success',
  [SUBJECT_DB]: 'warning',
  [SUBJECT_ENGLISH]: 'error',
})

/** 科目原始标签色值（语义枚举或自定义 #rrggbb），由后端「我的科目」运行时供给，供统一 SubjectTag 组件渲染。 */
export const SUBJECT_COLORS = reactive<Record<string, string>>({
  [SUBJECT_CS408]: 'info',
  [SUBJECT_MATH]: 'success',
  [SUBJECT_DB]: 'warning',
  [SUBJECT_ENGLISH]: 'error',
})

const SUBJECT_LABEL_FALLBACK: Record<string, string> = {
  [SUBJECT_CS408]: subjectDisplayLabel(SUBJECT_CANONICAL_NAMES[SUBJECT_CS408], SUBJECT_CS408),
  [SUBJECT_MATH]: subjectDisplayLabel(SUBJECT_CANONICAL_NAMES[SUBJECT_MATH], SUBJECT_MATH),
  [SUBJECT_DB]: subjectDisplayLabel(SUBJECT_CANONICAL_NAMES[SUBJECT_DB], SUBJECT_DB),
  [SUBJECT_ENGLISH]: subjectDisplayLabel(SUBJECT_CANONICAL_NAMES[SUBJECT_ENGLISH], SUBJECT_ENGLISH),
}

/**
 * 优先读取后端题目对象上的显式 subjectCode；仅对未走新接口的临时对象回退旧教材/题号推断。
 * 任何情况下都不再使用「非数学即 408」二分法。
 */
export function questionSubjectCode(q: any): string {
  if (!q) return ''
  const direct = normalizeSubjectCode(q.subjectCode)
  if (direct) return direct

  const metaSub = normalizeSubjectCode(q.meta?.subject)
  if (metaSub) return metaSub
  const bn = String(q.bookName || '').trim()
  if (['ds', 'co', 'os', 'net', '数据结构', '计算机组成原理', '组成原理', '操作系统', '计算机网络', '计网'].includes(bn) || normalizeSubjectCode(q.meta?.legacySubject) === SUBJECT_CS408) return SUBJECT_CS408
  if (bn === '数学' || bn.startsWith('数学') || String(q.qid || '').startsWith('M-') || normalizeSubjectCode(q.meta?.legacySubject) === SUBJECT_MATH) return SUBJECT_MATH
  if (bn.startsWith('数据库') || bn === 'db') return SUBJECT_DB
  if (bn.includes('英语')) return SUBJECT_ENGLISH
  return ''
}

export function subjectLabel(scope?: string | null): string {
  const s = normalizeSubjectCode(scope)
  if (!s || s === 'all') return '全部科目'
  const hit = SUBJECT_CODE_OPTIONS.find(o => o.value === s)
  return hit ? hit.label : (SUBJECT_LABEL_FALLBACK[s] || s)
}

/** 按科目名称反查当前账号字典里的科目代码；名称本身就是代码（如 408 / db）、规范名或常见别名时均可命中。 */
export function subjectCodeByName(name?: string | null): string {
  const raw = String(name ?? '').trim()
  if (!raw) return ''
  const lower = raw.toLowerCase()
  const norm = normSubjectName(raw)
  const byCode = SUBJECT_CODE_OPTIONS.find(o => o.value.toLowerCase() === lower)
  if (byCode) return byCode.value
  for (const [code, nm] of Object.entries(SUBJECT_NAME_MAP)) {
    if (normSubjectName(nm) === norm) return code
  }
  for (const [code, canonical] of Object.entries(SUBJECT_CANONICAL_NAMES)) {
    if (normSubjectName(canonical) === norm) return code
  }
  for (const [alias, code] of Object.entries(SUBJECT_NAME_ALIASES)) {
    if (normSubjectName(alias) === norm) return code
  }
  return ''
}

/** 只有科目名称时（如共享包快照只存名称）：能对应到本账号字典就补上代码，对应不到则原样显示名称。 */
export function subjectLabelByName(name?: string | null): string {
  const raw = String(name ?? '').trim()
  if (!raw) return ''
  const code = subjectCodeByName(raw)
  return code ? subjectDisplayLabel(raw, code) : raw
}

let catalogInflight: Promise<void> | null = null
let catalogSeq = 0

/** 登出或切换账号时立即清空「我的科目」缓存，避免下一个账号读到上一个用户的科目。 */
export function resetDictCatalogCache() {
  catalogSeq++
  catalogInflight = null
  SUBJECT_CODE_OPTIONS.splice(0, SUBJECT_CODE_OPTIONS.length)
  SUBJECT_SCOPE_VALUES.splice(0, SUBJECT_SCOPE_VALUES.length)
  USER_SUBJECT_CODES.splice(0, USER_SUBJECT_CODES.length)
  for (const k of Object.keys(SUBJECT_NAME_MAP)) delete SUBJECT_NAME_MAP[k]
  for (const k of Object.keys(SUBJECT_TAG_TYPES)) delete SUBJECT_TAG_TYPES[k]
  for (const k of Object.keys(SUBJECT_COLORS)) delete SUBJECT_COLORS[k]
}

/** 从后端字典刷新科目与题型下拉/标签映射（原地修改 reactive 数组与对象，已引用它们的组件自动更新）。 */
export function refreshDictCatalog(force = false): Promise<void> {
  if (catalogInflight && !force) return catalogInflight
  const seq = ++catalogSeq
  catalogInflight = (async () => {
    try {
      const cat = await apiGet<{ subjects: any[]; qtypes: any[] }>('/api/dict/catalog', undefined, { silent: true })
      if (seq !== catalogSeq) return
      const subs = Array.isArray(cat?.subjects) ? cat.subjects : []
      if (Array.isArray(cat?.subjects)) {
        const userOpts = subs.map(s => ({ label: subjectDisplayLabel(s.name, s.code), value: String(s.code) }))
        USER_SUBJECT_CODES.splice(0, USER_SUBJECT_CODES.length, ...userOpts.map(o => o.value))
        // 内置科目兜底：用户科目为空（或删空）时，空间预设 scope 仍要能落到可选项上，而不是整页空白
        const builtinOpts = BUILTIN_SUBJECT_LIST.map(b => ({ label: subjectDisplayLabel(b.name, b.code), value: b.code }))
        const merged = [...userOpts, ...builtinOpts.filter(b => !userOpts.some(o => o.value === b.value))]
        SUBJECT_CODE_OPTIONS.splice(0, SUBJECT_CODE_OPTIONS.length, ...merged)
        SUBJECT_SCOPE_VALUES.splice(0, SUBJECT_SCOPE_VALUES.length, ...merged.map(o => o.value))
        for (const k of Object.keys(SUBJECT_NAME_MAP)) delete SUBJECT_NAME_MAP[k]
        for (const b of BUILTIN_SUBJECT_LIST) SUBJECT_NAME_MAP[b.code] = b.name
        for (const s of subs) SUBJECT_NAME_MAP[String(s.code)] = String(s.name || s.code)
        const builtinCodes = BUILTIN_SUBJECT_LIST.map(b => b.code)
        for (const k of Object.keys(SUBJECT_TAG_TYPES)) {
          if (!subs.some(s => String(s.code) === k) && !builtinCodes.includes(k)) delete SUBJECT_TAG_TYPES[k]
        }
        for (const k of Object.keys(SUBJECT_COLORS)) {
          if (!subs.some(s => String(s.code) === k) && !builtinCodes.includes(k)) delete SUBJECT_COLORS[k]
        }
        for (const s of subs) {
          const rawT = String(s.tagType || 'info').trim() || 'info'
          SUBJECT_COLORS[String(s.code)] = rawT
          const t = rawT as SubjectTagType
          SUBJECT_TAG_TYPES[String(s.code)] = ['info', 'success', 'warning', 'error'].includes(t) ? t : 'info'
        }
      }
      const qts = Array.isArray(cat?.qtypes) ? cat.qtypes : []
      if (Array.isArray(cat?.qtypes)) {
        for (const k of Object.keys(QTYPE_LABELS)) {
          if (!qts.some(q => String(q.code) === k)) delete QTYPE_LABELS[k]
        }
        for (const q of qts) QTYPE_LABELS[String(q.code)] = String(q.name || q.code)
        QTYPE_OPTIONS.splice(0, QTYPE_OPTIONS.length, ...qts.map(q => ({ label: String(q.name || q.code), value: String(q.code) })))
      }
    } catch {
      // 目录暂不可用时保留当前内置/已缓存选项，不阻塞页面
    } finally {
      if (seq === catalogSeq) catalogInflight = null
    }
  })()
  return catalogInflight
}