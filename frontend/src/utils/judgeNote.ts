/**
 * 判卷讲评（Markdown）工具：
 * - 所有试卷统一把判卷依据整块内容组装为标准 Markdown（讲评正文 + 旧 AI 判卷 HTML 解析转成的 Markdown + 具体失分点）；
 * - 编辑弹窗初始内容、弹窗预览与判卷依据页展示全部复用同一份 Markdown，不再拆分四要素卡片或附加固定区域标题。
 *
 * 去重口径（2027-01 修订）：
 * - note_md 是新版讲评的权威正文，始终逐字保留；旧 review_json.answer 仅作为「增量」合并，
 *   不允许把同一套四要素（① 作答与判定 ② 思路断点 ③ 正确路径 ④ 易错提醒）再完整拼一遍；
 * - 合并采用「四要素槽位归并 + 子句级高覆盖去重 + 事实 token 保护」，只删除与正文高度重复的复述，
 *   含新数字 / 答案字母等事实的子句一律保留，确保零信息丢失；
 * - 无四要素骨架的「摘要 + 详细判分解析」型旧数据，保留 `### 详细判分解析` 标题作为区隔。
 */

const BLOCK_TAGS = new Set(['p', 'div', 'section', 'article', 'header', 'footer', 'ul', 'ol', 'li', 'table', 'blockquote', 'pre', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'hr'])

function inlineMd(node: Node): string {
  if (node.nodeType === 3) return (node.textContent || '').replace(/\s+/g, ' ')
  if (node.nodeType !== 1) return ''
  const el = node as HTMLElement
  const tag = el.tagName.toLowerCase()
  const inner = () => Array.from(el.childNodes).map(inlineMd).join('')
  switch (tag) {
    case 'br': return '\n'
    case 'strong':
    case 'b': {
      const s = inner().trim()
      return s ? `**${s}**` : ''
    }
    case 'em':
    case 'i': {
      const s = inner().trim()
      return s ? `*${s}*` : ''
    }
    case 'del':
    case 's': {
      const s = inner().trim()
      return s ? `~~${s}~~` : ''
    }
    case 'code': {
      if (el.closest('pre')) return el.textContent || ''
      const t = (el.textContent || '').trim()
      return t ? `\`${t.replace(/`/g, '\\`')}\`` : ''
    }
    case 'a': {
      const href = el.getAttribute('href') || ''
      const text = inner().trim() || href
      return href ? `[${text}](${href})` : text
    }
    case 'img': {
      const src = el.getAttribute('src') || ''
      const alt = el.getAttribute('alt') || ''
      return src ? `![${alt}](${src})` : ''
    }
    case 'sup': {
      const s = inner().trim()
      return s ? `<sup>${s}</sup>` : ''
    }
    case 'sub': {
      const s = inner().trim()
      return s ? `<sub>${s}</sub>` : ''
    }
    default: return inner()
  }
}

function listMd(list: HTMLElement, depth = 0): string {
  const ordered = list.tagName.toLowerCase() === 'ol'
  let index = Number(list.getAttribute('start') || 1)
  if (!Number.isFinite(index)) index = 1
  const lines: string[] = []
  const indent = '  '.repeat(depth)
  for (const li of Array.from(list.children)) {
    if (li.tagName.toLowerCase() !== 'li') continue
    const inlineParts: string[] = []
    const nested: string[] = []
    for (const child of Array.from(li.childNodes)) {
      if (child.nodeType === 1) {
        const childEl = child as HTMLElement
        const ct = childEl.tagName.toLowerCase()
        if (ct === 'ul' || ct === 'ol') { nested.push(listMd(childEl, depth + 1)); continue }
        if (BLOCK_TAGS.has(ct)) { inlineParts.push(blocksMd(childEl).join(' ')); continue }
      }
      inlineParts.push(inlineMd(child))
    }
    const text = inlineParts.join('').replace(/[ \t]+\n/g, '\n').trim().replace(/\n+/g, '\n')
    const prefix = ordered ? `${index++}. ` : '- '
    lines.push(`${indent}${prefix}${text.replace(/\n/g, `\n${indent}  `)}`)
    for (const n of nested) if (n) lines.push(n)
  }
  return lines.join('\n')
}

function escapeCell(s: string): string {
  return s.replace(/\|/g, '\\|').replace(/\n+/g, '<br>').trim()
}

function tableMd(table: HTMLElement): string {
  const trs = Array.from(table.querySelectorAll('tr')).filter(tr => tr.closest('table') === table)
  if (!trs.length) return ''
  const rows = trs.map(tr => Array.from(tr.children)
    .filter(c => /^(th|td)$/i.test(c.tagName))
    .map(c => escapeCell(inlineMd(c))))
  const colCount = Math.max(1, ...rows.map(r => r.length))
  const pad = (r: string[]) => [...r, ...Array(colCount - r.length).fill('')].slice(0, colCount)
  const header = pad(rows[0])
  const lines = [
    `| ${header.join(' | ')} |`,
    `| ${Array(colCount).fill('---').join(' | ')} |`,
    ...rows.slice(1).map(r => `| ${pad(r).join(' | ')} |`),
  ]
  return lines.join('\n')
}

function blocksMd(node: Node): string[] {
  if (node.nodeType === 3) {
    const t = (node.textContent || '').trim()
    return t ? [t] : []
  }
  if (node.nodeType !== 1) return []
  const el = node as HTMLElement
  const tag = el.tagName.toLowerCase()
  if (tag === 'br') return []
  if (/^h[1-6]$/.test(tag)) {
    const s = inlineMd(el).trim()
    return s ? [`${'#'.repeat(Number(tag[1]))} ${s}`] : []
  }
  if (tag === 'ul' || tag === 'ol') {
    const s = listMd(el)
    return s ? [s] : []
  }
  if (tag === 'table') {
    const s = tableMd(el)
    return s ? [s] : []
  }
  if (tag === 'blockquote') {
    const inner = blocksMd(el).join('\n\n')
    return inner ? [inner.split('\n').map(l => `> ${l}`).join('\n')] : []
  }
  if (tag === 'pre') {
    const code = (el.textContent || '').replace(/\n$/, '')
    return [`\`\`\`\n${code}\n\`\`\``]
  }
  if (tag === 'hr') return ['---']

  const hasBlockChild = Array.from(el.children).some(c => BLOCK_TAGS.has(c.tagName.toLowerCase()))
  if (tag === 'p' || !hasBlockChild) {
    // <br> 产生的换行必须保留（旧判分常用一个 <p> + <br> 分隔①②③④），不能压成空格，否则槽位归并失效
    const s = inlineMd(el).replace(/[ \t]+\n/g, '\n').replace(/\n{3,}/g, '\n\n').trim()
    return s ? [s] : []
  }
  return Array.from(el.childNodes).flatMap(blocksMd)
}

/** 把 AI 判卷返回的 HTML 片段（<p>/<strong>/<table>…）转换为 GFM Markdown；无 HTML 标签时按原 Markdown 返回。 */
export function htmlToMarkdown(input: string): string {
  const raw = String(input || '').trim()
  if (!raw) return ''
  if (!/<[a-z][\s\S]*>/i.test(raw)) return raw
  try {
    const doc = new DOMParser().parseFromString(`<div id="__judge_note_root">${raw}</div>`, 'text/html')
    const root = doc.getElementById('__judge_note_root')
    if (!root) return raw
    return blocksMd(root).join('\n\n').replace(/\n{3,}/g, '\n\n').trim()
  } catch {
    return raw
  }
}

// ============================================================================
// 讲评合并核心：note_md（权威正文） + 旧 review_json.answer（增量详情）
// 纯字符串处理，不依赖 DOM，便于 Node 回归测试。
// ============================================================================

const NORM_RE = /[^一-鿿0-9a-zA-Z./-]/g

/** 归一化：NFKC 全角转半角、统一负号、只保留中英文/数字与 . / -，用于相似度比较。 */
export function normJudgeText(s: unknown): string {
  return String(s ?? '').normalize('NFKC').replace(/[−–]/g, '-').replace(NORM_RE, '').toLowerCase()
}

function bigrams(s: string): Map<string, number> {
  const m = new Map<string, number>()
  for (let i = 0; i < s.length - 1; i++) {
    const g = s.slice(i, i + 2)
    m.set(g, (m.get(g) || 0) + 1)
  }
  return m
}

/** 以 c 为基准的 bigram 覆盖率（c 的二元组有多少在 b 中出现）。 */
function coverage(c: string, b: string): number {
  const A = bigrams(c)
  const B = bigrams(b)
  let hit = 0
  let total = 0
  for (const [g, n] of A) {
    total += n
    hit += Math.min(n, B.get(g) || 0)
  }
  return total ? hit / total : 0
}

function jaccard(a: string, b: string): number {
  const A = bigrams(a)
  const B = bigrams(b)
  let inter = 0
  let union = 0
  for (const [, n] of A) union += n
  for (const [, n] of B) union += n
  for (const [g, n] of A) inter += Math.min(n, B.get(g) || 0)
  union -= inter
  return union ? inter / union : 0
}

function splitSentences(md: string): string[] {
  return String(md || '')
    .split(/\n+/)
    .flatMap(line => (line.match(/[^。！？；!?;\n]+[。！？；!?;]?/g) || []).map(s => s.trim()).filter(Boolean))
}

// 只按中文标点切子句；不切 ASCII 逗号/冒号，避免把 e,c,b,a,d、192.168.1.1、代码与时间拆散。
function splitClauses(sent: string): string[] {
  return (sent.match(/[^，、：；;]+[，、：；;]?/g) || []).map(s => s.trim()).filter(Boolean)
}

function baseUnitsOf(md: string): string[] {
  const sents = splitSentences(md)
  return [...sents, ...sents.flatMap(splitClauses)].map(normJudgeText).filter(Boolean)
}

/** 事实 token：普通数字、点分整体（IP/版本号）、答案语境中的 A-D 字母。 */
function factTokens(raw: string): Set<string> {
  const t = String(raw || '').normalize('NFKC')
  const out = new Set<string>()
  for (const m of t.matchAll(/\d+(?:\.\d+)?/g)) out.add(m[0])
  for (const m of t.matchAll(/\d+(?:\.\d+)?(?:\.\d+)+/g)) out.add(m[0])
  for (const m of t.matchAll(/(?:故选|应选|答案(?:是|为)?|选)\s*([A-D](?:\s*[、,，和与]\s*[A-D])*)/g)) {
    for (const L of (m[1].match(/[A-D]/g) || [])) out.add(`ANS:${L}`)
  }
  for (const m of t.matchAll(/([A-D])\s*(?:项|选项)?\s*(?:正确|错误|对|错|✔|✓|✗|✘)/g)) {
    out.add(`ANS:${m[1]}`)
  }
  return out
}

/** 该文本是否含有 baseN（note 归一化文本）中不存在的新事实。 */
function hasNovelFact(raw: string, baseN: string): boolean {
  for (const tok of factTokens(raw)) {
    if (tok.startsWith('ANS:')) {
      const key = tok.slice(4).toLowerCase()
      if (!baseN.includes(key)) return true
    } else if (!baseN.includes(normJudgeText(tok))) {
      return true
    }
  }
  return false
}

function bestMatch(u: string, units: string[]): { bC: number; bJ: number } {
  let bC = 0
  let bJ = 0
  for (const bu of units) {
    const c = coverage(u, bu)
    const j = jaccard(u, bu)
    if (c > bC) {
      bC = c
      bJ = j
    }
  }
  return { bC, bJ }
}

/** 单元是否已被 note 高覆盖（可作为复述丢弃）。 */
function coveredUnit(u: string, baseN: string, units: string[]): boolean {
  const n = normJudgeText(u)
  if (n.length < 4) return true
  if (baseN.includes(n)) return true
  if (coverage(n, baseN) >= 0.85) return true
  const { bC, bJ } = bestMatch(n, units)
  return bC >= 0.8 || bJ >= 0.62
}

const PURE_LABEL_RE = /^(我的作答|我的答案|我的回答|我的作答（原卷转录）|我的作答\(原卷转录\)|作答转录|原卷转录|标准答案|参考答案|扣分理由|扣分定位(（按已有判卷记录）)?|判卷记录|判分理由|评分理由|逐小问得分|真实得分|本题得分|得分情况|得分核对结论|小题满分得分判定说明|小问得分核对结论|小问得分判定说明|小问得分依据|已有判卷记录校准|你的作答|判分说明|评分说明|扣分说明)[：:]?$/

function isLabelClause(c: string): boolean {
  const t = String(c || '').trim()
  return PURE_LABEL_RE.test(t) || (/^[^\n，,、；;]{0,16}[：:]$/.test(t) && normJudgeText(t).length <= 10)
}

/** 单元是否值得作为增量保留：极短片段按精确子串判断（coveredUnit 对短串一律放行），长单元走高覆盖 + 新事实保护。 */
function shouldKeepUnit(u: string, baseN: string, units: string[]): boolean {
  const n = normJudgeText(u)
  if (!n) return false
  if (n.length < 4) return !baseN.includes(n)
  return !coveredUnit(u, baseN, units) || hasNovelFact(u, baseN)
}

function filterProse(text: string, baseN: string, units: string[]): string {
  const kept: string[] = []
  for (const sent of splitSentences(text)) {
    const cls = splitClauses(sent)
    if (cls.length <= 1) {
      if (shouldKeepUnit(sent, baseN, units)) kept.push(sent)
      continue
    }
    const keepFlags = cls.map(c => shouldKeepUnit(c, baseN, units))
    const hasSubstantive = cls.some((c, i) => keepFlags[i] && !isLabelClause(c))
    const ks = cls.filter((c, i) => {
      if (!keepFlags[i]) return false
      if (isLabelClause(c)) return hasSubstantive // 孤立标签（内容全被去重）一并丢弃
      return true
    })
    if (ks.length) {
      const joined = ks.join('').replace(/[，,、；;\s]+$/, '').trim()
      if (joined) kept.push(joined)
    }
  }
  return kept.join('\n')
}

function filterBlocks(md: string, baseN: string, units: string[]): string {
  const blocks = String(md || '').split(/\n{2,}/).map(b => b.trim()).filter(Boolean)
  const out: string[] = []
  for (const b of blocks) {
    if (/```/.test(b)) {
      if (normJudgeText(b).length >= 8 && coverage(normJudgeText(b), baseN) >= 0.9 && !hasNovelFact(b, baseN)) continue
      out.push(b)
      continue
    }
    if (/^\|/.test(b)) {
      const rows = b.split('\n')
      const keptRows: string[] = []
      for (const line of rows) {
        if (/^\s*\|?[\s:|-]+\|?\s*$/.test(line)) { keptRows.push(line); continue }
        const f = filterProse(line, baseN, units).trim()
        if (f && normJudgeText(f).length >= 2) keptRows.push(f)
      }
      const dataRows = keptRows.filter(l => !/^\s*\|?[\s:|-]+\|?\s*$/.test(l))
      if (dataRows.length >= 1) out.push(keptRows.join('\n'))
      continue
    }
    const lines = b.split('\n')
    if (lines.length > 1 && lines.every(l => /^\s*([-*]|\d+[.、)])\s+/.test(l) || /^\s*$/.test(l))) {
      const rows = lines
        .map(l => filterProse(l, baseN, units).trim())
        .filter(l => normJudgeText(l).length >= 4 || hasNovelFact(l, baseN))
      if (rows.length) out.push(rows.join('\n'))
      continue
    }
    const f = filterProse(b, baseN, units).trim()
    if (f && (normJudgeText(f).length >= 4 || hasNovelFact(f, baseN)) && !PURE_LABEL_RE.test(f)) out.push(f)
  }
  return out.join('\n\n')
}

const FOUR_HEADS = ['作答与判定', '思路断点', '正确路径', '易错提醒']
const FOUR_HEAD_RE = /^(作答与判定|思路断点|正确路径|易错提醒)/
const isFourHead = (h: string) => FOUR_HEADS.some(k => String(h || '').includes(k))

interface Slot { mark: string; head: string; body: string }
interface ParsedSlots { pre: string; slots: Slot[] }

function parseSlots(md: string): ParsedSlots | null {
  const text = String(md || '')
  const all = [...text.matchAll(/([①-⑳])/g)]
  if (all.length < 2) return null
  // 层级判定：仅「行首圈号」或「圈号后紧跟四要素命名头」作为顶层槽位边界；
  // 槽位正文内部的子枚举（如 ④ 易错提醒：①…；②…；③…）留在正文内，不拆槽。
  const topIdx: number[] = []
  for (let i = 0; i < all.length; i++) {
    const idx = all[i].index as number
    const lineStart = text.lastIndexOf('\n', idx - 1) + 1
    const atLineStart = text.slice(lineStart, idx).trim() === ''
    const after = text.slice(idx + 1, idx + 26).split(/[\n：:]/)[0]
    const namedHead = FOUR_HEAD_RE.test(after.trim())
    if (atLineStart || namedHead) topIdx.push(i)
  }
  if (topIdx.length < 2) return null
  const pre = text.slice(0, all[topIdx[0]].index as number).trim()
  const slots: Slot[] = []
  for (let k = 0; k < topIdx.length; k++) {
    const mi = topIdx[k]
    const start = (all[mi].index as number) + 1
    const end = k + 1 < topIdx.length ? (all[topIdx[k + 1]].index as number) : text.length
    const seg = text.slice(start, end).trim()
    const hm = seg.match(/^([^：:\n]{2,24}[：:])?([\s\S]*)$/)
    slots.push({ mark: all[mi][1], head: hm?.[1] || '', body: (hm?.[2] || '').trim() })
  }
  return { pre, slots }
}

const CAPTION_RE = /^(小问)?(得分|扣分|判卷|评分|作答|答案|标准答案|参考答案|解析|判定|结论|明细|记录|理由|情况|说明|要点|分析|汇总|统计|选项|结论理由|小问|评分细则|得分明细)+$/

function isCaptionBlock(raw: string): boolean {
  const t = String(raw || '').trim()
  if (!t || /[。！？；;]/.test(t) || /\d/.test(t)) return false
  const n = normJudgeText(t)
  if (n.length < 2 || n.length > 18) return false
  if (PURE_LABEL_RE.test(t)) return true
  const cjk = t.replace(/[^一-鿿]/g, '')
  return CAPTION_RE.test(cjk)
}

/** 去掉因增量全被去重而悬空的结尾引导句（以冒号收尾）与纯标题/表题块。 */
function trimDangling(md: string): string {
  const blocks = String(md || '').split(/\n{2,}/).map(b => b.trim()).filter(Boolean)
  while (blocks.length) {
    const last = blocks[blocks.length - 1]
    if (/```/.test(last) || /^\|/.test(last) || /^\s*([-*]|\d+[.、)])\s+/m.test(last)) break
    const singleLine = !/\n/.test(last)
    const colonLead = singleLine && /[：:]\s*$/.test(last) && !/[。！？]/.test(last) && normJudgeText(last).length <= 40
    if (colonLead || isCaptionBlock(last)) blocks.pop()
    else break
  }
  return blocks.join('\n\n')
}

function mergeCircle(note: string, extra: string): string {
  const ns = parseSlots(note)
  const es = parseSlots(extra)
  if (!ns || !es) return note
  const baseN = normJudgeText(note)
  const units = baseUnitsOf(note)
  const out: string[] = []
  const extraPre = filterBlocks(es.pre || '', baseN, units)
  const preAll = [ns.pre, extraPre].filter(Boolean).join('\n\n')
  if (preAll.trim()) out.push(preAll) // ns.pre 为 note 原文，必须逐字保留
  const eByMark = new Map<string, Slot[]>()
  for (const e of es.slots) {
    const arr = eByMark.get(e.mark) || []
    arr.push(e)
    eByMark.set(e.mark, arr)
  }
  const used = new Set<string>()
  for (const s of ns.slots) {
    const group = eByMark.get(s.mark)
    let body = s.body
    if (group) {
      used.add(s.mark)
      const extraBody = group.map(g => g.body).filter(Boolean).join('\n')
      const fresh = filterProse(extraBody, baseN, units).trim()
      if (fresh && normJudgeText(fresh).length >= 4 && !PURE_LABEL_RE.test(fresh)) {
        body = [body, fresh].filter(Boolean).join('\n')
      }
    }
    if (body.trim() || s.head.trim()) out.push(`${s.mark} ${s.head}${body}`.trim())
  }
  for (const e of es.slots) {
    if (used.has(e.mark) || !e.body.trim()) continue
    const fresh = filterProse(e.body, baseN, units).trim()
    if (fresh) out.push(`${e.mark} ${e.head}${fresh}`.trim())
  }
  return out.join('\n\n')
}

export interface JudgeNoteMergeResult {
  text: string
  mode: 'no-extra' | 'note-empty' | 'circle-merge' | 'detail-title' | 'fresh-append' | 'all-covered'
  title: boolean
}

/** 把旧 answer 详情合并进权威 note；纯函数，不读 DOM。 */
export function mergeJudgeNote(noteInput: string, extraInput: string): JudgeNoteMergeResult {
  const note = String(noteInput || '').trim()
  const extra = String(extraInput || '').trim()
  let merged = note
  let mode: JudgeNoteMergeResult['mode'] = 'no-extra'
  let title = false

  if (extra) {
    if (!note) {
      merged = extra
      mode = 'note-empty'
    } else {
      const ns = parseSlots(note)
      const es = parseSlots(extra)
      const nFour = ns ? ns.slots.filter(s => isFourHead(s.head)).length : 0
      const shared = ns && es ? ns.slots.filter(s => es.slots.some(e => e.mark === s.mark)).length : 0
      const nN = normJudgeText(note)
      const eN = normJudgeText(extra)
      const units = baseUnitsOf(note)
      if (nFour >= 2 && shared >= 2) {
        merged = mergeCircle(note, extra)
        mode = 'circle-merge'
      } else {
        const fresh = filterBlocks(extra, nN, units)
        const freshN = normJudgeText(fresh)
        const ratio = eN.length ? freshN.length / eN.length : 0
        if (!freshN) {
          merged = note
          mode = 'all-covered'
        } else if (freshN.length >= 120 && ratio >= 0.55) {
          merged = `${note}\n\n### 详细判分解析\n\n${fresh}`
          mode = 'detail-title'
          title = true
        } else {
          merged = `${note}\n\n${fresh}`
          mode = 'fresh-append'
        }
      }
    }
  }

  merged = trimDangling(merged)
  return { text: merged.trim(), mode, title }
}

/**
 * 组装「判卷依据」整块 Markdown（编辑弹窗初始内容）：
 * 讲评正文（权威） + 旧 review_json.answer 的增量详情（智能去重/槽位归并） + 未并入正文的具体失分点。
 * 若讲评已被本人修订过（noteEditedByUser），note_md 本身即整块 Markdown，不再拼接旧 AI 字段。
 */
export function composeJudgeNoteMarkdown(rec: any): string {
  const note = String(rec?.noteMd || '').trim()
  const rev = rec?.review
  if (rev && typeof rev === 'object' && rev.noteEditedByUser === true) return note

  let extra = ''
  if (typeof rev === 'string') {
    if (rev.trim().length > 30) extra = htmlToMarkdown(rev)
  } else if (rev && typeof rev === 'object') {
    if (rev.answer && String(rev.answer).length > 30) extra = htmlToMarkdown(String(rev.answer))
  }

  let merged = mergeJudgeNote(note, extra).text

  const lost: string[] = Array.isArray(rev?.lostPoints)
    ? rev.lostPoints.map((x: any) => String(x || '').trim()).filter(Boolean)
    : []
  if (lost.length) {
    const mN = normJudgeText(merged)
    const mUnits = baseUnitsOf(merged)
    const missing = lost.filter((p: string) => {
      const pN = normJudgeText(p)
      if (mN.includes(pN)) return false
      // 极短失分点按子串判定；长失分点若已被高覆盖复述则不再追加，避免重复
      if (pN.length < 4) return true
      return !coveredUnit(p, mN, mUnits)
    })
    if (missing.length) {
      merged = `${merged}\n\n### 具体失分点\n\n${missing.map((p: string, i: number) => `${i + 1}. ${p}`).join('\n')}`
    }
  }
  return merged.trim()
}
