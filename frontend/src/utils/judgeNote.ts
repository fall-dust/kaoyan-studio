/**
 * 判卷依据讲评（Markdown）工具：
 * - 解析讲评正文里的四要素卡片（①作答与判定 / ②断点 / ③正确路径 / ④提醒…）与卡片后的 Markdown 尾部（如「详细判分解析」）；
 * - 把旧 AI 判卷 JSON 中的 HTML 解析（段落、加粗、表格等）转为标准 Markdown，使整块判卷分析可在同一编辑器内修订；
 * - 组装编辑弹窗的初始 Markdown。
 */

export interface JudgeNoteSection {
  icon: string
  title: string
  body: string
  kind: string
}

export interface ParsedJudgeNote {
  sections: JudgeNoteSection[]
  tail: string
}

const SECTION_RE = /([①②③④⑤⑥])\s*([^：:\n<]{1,16})[：:]\s*/g

/** 拆分讲评：至少两个四要素标题才按卡片展示；卡片之后若出现 Markdown 标题（如 ### 详细判分解析）则作为独立尾部渲染。 */
export function parseJudgeNote(markdown: string): ParsedJudgeNote {
  const text = String(markdown || '').trim()
  if (!text) return { sections: [], tail: '' }
  const all = Array.from(text.matchAll(SECTION_RE))
  if (all.length < 2) return { sections: [], tail: '' }

  let main = text
  let tail = ''
  const firstIdx = all[0].index || 0
  const rest = text.slice(firstIdx)
  const headingOffset = rest.search(/\n#{1,6}\s+/)
  if (headingOffset >= 0) {
    const cut = firstIdx + headingOffset + 1
    main = text.slice(0, cut).trim()
    tail = text.slice(cut).trim()
  }

  const matches = Array.from(main.matchAll(SECTION_RE))
  if (matches.length < 2) return { sections: [], tail: '' }
  const sections: JudgeNoteSection[] = matches.map((m, i) => {
    const start = (m.index || 0) + m[0].length
    const end = i + 1 < matches.length ? matches[i + 1].index! : main.length
    const title = m[2].trim()
    let kind = 'plain'
    if (title.includes('断点') || title.includes('错因')) kind = 'loss'
    else if (title.includes('判定') || title.includes('作答')) kind = 'judge'
    else if (title.includes('提醒') || title.includes('易错')) kind = 'tip'
    else if (title.includes('路径') || title.includes('正解')) kind = 'path'
    return { icon: m[1], title, body: main.slice(start, end).trim(), kind }
  })
  return { sections, tail }
}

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
    const s = inlineMd(el).replace(/\n+/g, ' ').trim()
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

/**
 * 组装「判卷依据」整块 Markdown（编辑弹窗初始内容）：
 * 讲评正文 + 旧 review_json 里的详细判分解析（HTML→Markdown） + 未包含在正文中的具体失分点。
 * 若讲评已被本人修订过（noteEditedByUser），note_md 本身即整块 Markdown，不再拼接旧 AI 字段。
 */
export function composeJudgeNoteMarkdown(rec: any): string {
  const note = String(rec?.noteMd || '').trim()
  const rev = rec?.review
  if (rev && typeof rev === 'object' && rev.noteEditedByUser === true) return note

  const parts: string[] = []
  if (note) parts.push(note)

  let extra = ''
  if (typeof rev === 'string') {
    if (rev.trim().length > 30) extra = htmlToMarkdown(rev)
  } else if (rev && typeof rev === 'object') {
    if (rev.answer && String(rev.answer).length > 30) extra = htmlToMarkdown(String(rev.answer))
  }
  if (extra && !note.includes(extra.trim())) {
    parts.push(`### 详细判分解析\n\n${extra.trim()}`)
  }

  const lost = Array.isArray(rev?.lostPoints)
    ? rev.lostPoints.map((x: any) => String(x || '').trim()).filter(Boolean)
    : []
  const missing = lost.filter((p: string) => !note.includes(p))
  if (missing.length) {
    parts.push(`### 具体失分点\n\n${missing.map((p: string, i: number) => `${i + 1}. ${p}`).join('\n')}`)
  }
  return parts.join('\n\n')
}