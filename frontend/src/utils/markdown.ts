import MarkdownIt from 'markdown-it'
import katex from 'katex'
import DOMPurify from 'dompurify'

const md: MarkdownIt = new MarkdownIt({
  html: true,
  linkify: true,
  breaks: true,
})

// 行内公式 $...$
md.inline.ruler.after('escape', 'math_inline', (state: any, silent: boolean) => {
  const start = state.pos
  const max = state.posMax
  if (state.src.charCodeAt(start) !== 0x24) return false // $
  if (start + 1 < max && state.src.charCodeAt(start + 1) === 0x24) return false
  let end = start + 1
  while ((end = state.src.indexOf('$', end)) !== -1) {
    if (state.src.charCodeAt(end - 1) === 0x5c) { end += 1; continue }
    const content = state.src.slice(start + 1, end)
    if (!content.trim() || content.includes('\n')) { end += 1; continue }
    if (!silent) {
      const token = state.push('math_inline', 'math', 0)
      token.content = content
    }
    state.pos = end + 1
    return true
  }
  return false
})

// 块级公式 $$...$$
md.block.ruler.after('blockquote', 'math_block', (state: any, start: number, end: number, silent: boolean) => {
  const pos = state.bMarks[start] + state.tShift[start]
  const max = state.eMarks[start]
  if (state.src.slice(pos, max).trim() !== '$$') return false
  let next = start + 1
  let found = false
  while (next < end) {
    const line = state.src.slice(state.bMarks[next] + state.tShift[next], state.eMarks[next]).trim()
    if (line === '$$') { found = true; break }
    next++
  }
  if (!found) return false
  if (!silent) {
    const content = state.getLines(start + 1, next, state.tShift[start], true).trim()
    const token = state.push('math_block', 'math', 0)
    token.content = content
    token.map = [start, next + 1]
  }
  state.line = next + 1
  return true
}, { alt: ['paragraph', 'reference'] })

md.renderer.rules.math_inline = (tokens: any, idx: number) => {
  try { return katex.renderToString(tokens[idx].content, { throwOnError: false, displayMode: false }) }
  catch { return tokens[idx].content }
}
md.renderer.rules.math_block = (tokens: any, idx: number) => {
  try { return `<div class="katex-display-wrap">${katex.renderToString(tokens[idx].content, { throwOnError: false, displayMode: true })}</div>` }
  catch { return tokens[idx].content }
}

// 代码块高亮简化（转义即可）
export function renderMarkdown(text?: string | null): string {
  if (!text) return ''
  const html = md.render(String(text))
  return DOMPurify.sanitize(html, {
    ADD_TAGS: ['span', 'svg', 'path', 'g', 'rect', 'line', 'circle', 'polyline', 'polygon', 'text'],
    ADD_ATTR: ['class', 'style', 'viewBox', 'width', 'height', 'fill', 'stroke', 'stroke-width', 'd', 'x', 'y', 'x1', 'x2', 'y1', 'y2', 'cx', 'cy', 'r', 'points', 'transform', 'font-size', 'font-family', 'text-anchor', 'target', 'rel', 'xmlns'],
  })
}
