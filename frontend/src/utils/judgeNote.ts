/**
 * 判卷讲评（Markdown）工具：
 * - 所有试卷统一把判卷依据整块内容组装为标准 Markdown（讲评正文 + 旧 AI 判卷 HTML 解析转成的 Markdown + 具体失分点）；
 * - 编辑弹窗初始内容、弹窗预览与判卷依据页展示全部复用同一份 Markdown，不再拆分四要素卡片或附加固定区域标题。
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