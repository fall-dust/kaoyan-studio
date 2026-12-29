import { reactive } from 'vue'

export interface NormalizedOption {
  label: string
  text: string
  html: string
  img: string
  raw: any
  index: number
}

export function optionLetter(index: number): string {
  if (index < 0) return String(index + 1)
  if (index < 26) return String.fromCharCode(65 + index)
  return String.fromCharCode(65 + Math.floor(index / 26) - 1) + String.fromCharCode(65 + (index % 26))
}

export function isChoiceType(qType?: string | null): boolean {
  return qType === 'choice' || qType === 'multi'
}

/** 题型字典（响应式）：启动与题型管理变更后由 subjectScope.refreshDictCatalog 原地刷新，全站共用一份标签。 */
export const QTYPE_LABELS = reactive<Record<string, string>>({
  choice: '选择题',
  multi: '多选题',
  fill: '填空题',
  essay: '解答/综合题',
})

export const QTYPE_OPTIONS = reactive<{ label: string; value: string }[]>([
  { label: '选择题', value: 'choice' },
  { label: '多选题', value: 'multi' },
  { label: '填空题', value: 'fill' },
  { label: '解答/综合题', value: 'essay' },
])

export function qTypeLabel(qType?: string | null): string {
  const k = String(qType || '').trim()
  if (k && QTYPE_LABELS[k]) return QTYPE_LABELS[k]
  if (k) return k
  return '解答综合'
}

export function normalizeOption(raw: any, idx: number): NormalizedOption {
  const fallbackLabel = optionLetter(idx)
  if (raw === null || raw === undefined) return { label: fallbackLabel, text: '', html: '', img: '', raw, index: idx }
  if (typeof raw === 'string') {
    // 若纯字符串自带明确的 "A." / "A、" 前缀且字母与位置字母不同，仅作正文保留，标签仍按位置生成
    return { label: fallbackLabel, text: raw, html: '', img: '', raw, index: idx }
  }
  if (typeof raw === 'object') {
    const candLabel = String(raw.label ?? raw.key ?? raw.letter ?? '').trim().toUpperCase()
    const label = /^[A-Z]$/.test(candLabel) ? candLabel : fallbackLabel
    let text = raw.text ?? raw.t ?? raw.content ?? ''
    let html = raw.h ?? raw.html ?? raw.svg ?? ''
    if (typeof html !== 'string') html = html ? String(html) : ''
    if (text === null || text === undefined) text = ''
    if (typeof text === 'object') text = JSON.stringify(text)
    text = String(text)
    html = String(html)
    const img = String(raw.img ?? raw.image ?? (raw.src && String(raw.src).match(/^\/|^https?:|^data:image/) ? raw.src : '') ?? '')
    // 无文字无 html 但有其他说明字段时避免裸 JSON 噪音；确实全部为空才退回空串
    if (!text && !html && !img && raw.desc) text = String(raw.desc)
    return { label, text, html, img, raw, index: idx }
  }
  return { label: fallbackLabel, text: String(raw), html: '', img: '', raw, index: idx }
}

export function normalizeOptions(opts?: any[]): NormalizedOption[] {
  if (!Array.isArray(opts)) return []
  return opts.map((o, i) => normalizeOption(o, i))
}

export function userLettersFromAnswer(userAnswer?: string | null): string {
  if (!userAnswer) return ''
  let s = String(userAnswer)
    .replace(/!\[[^\]]*\]\([^)\s]+\)(\{width:[^}]*\})?/g, ' ')
    .replace(/\[([^\]]*)\]\([^)\s]+\)/g, '$1')
    .replace(/\$/g, '').replace(/<[^>]+>/g, ' ').trim()
    .replace(/^(?:答案|正确选项)\s*[:：]?\s*/, '')
    .replace(/^选\s*/, '').trim()
  const compact = s.replace(/[\s、,，/．.。*＊]+/g, '')
  const norm = (raw: string) => Array.from(new Set((raw.toUpperCase().match(/[A-J]/g) || []))).sort().join('')
  if (/^[a-z]{1,6}$/i.test(compact)) return norm(compact)
  const m = s.match(/(?<![A-Za-z])([A-Ja-j]{1,5})(?![A-Za-z])/)
  return m ? norm(m[1]) : ''
}

/** 与后端 ChoiceAnswer.standardLetters 同口径的前端兜底（优先使用后端返回的 correctLetters） */
export function standardLettersFallback(answerMd?: string | null, analysisMd?: string | null, correctLetters?: string | null): string {
  if (correctLetters) return correctLetters
  const clean = (s?: string | null) => String(s || '').replace(/\$/g, '').replace(/<[^>]+>/g, ' ')
  const norm = (raw: string) => Array.from(new Set((raw.toUpperCase().match(/[A-J]/g) || []))).sort().join('')
  const cleanAm = clean(answerMd).trim()
  const pure = cleanAm.match(/^[*＊\s]*([A-J]{1,5})[*＊.\s。、]*$/)
  if (pure) return norm(pure[1])
  const fromLabel = (src: string, labels: string) => {
    const re = new RegExp('(?:' + labels + ')\\s*[是为]?\\s*[\\s*＊:：]*([A-J](?:[、,，]\\s*[A-J]|[A-J]){0,5})(?![A-Za-z])')
    const m = clean(src).match(re)
    return m ? norm(m[1]) : ''
  }
  for (const src of [answerMd, analysisMd]) {
    for (const labels of ['标准答案|参考答案|正确答案|正确选项', '答案']) {
      const r = fromLabel(String(src || ''), labels)
      if (r) return r
    }
  }
  for (const src of [answerMd, analysisMd]) {
    const s = clean(src)
    for (const re of [/(?:故选|答案选|【结论】)\s*[\s*＊]*([A-J]{1,5})(?![A-Za-z])/g, /选\s*[\s*＊]*([A-J]{1,5})(?![A-Za-z])/g]) {
      let last = ''
      let m: RegExpExecArray | null
      while ((m = re.exec(s)) !== null) last = norm(m[1])
      if (last) return last
    }
    const g = s.match(/故\s*([A-J])(?=\s*[。．.,，、])/)
    if (g) return norm(g[1])
  }
  return ''
}
