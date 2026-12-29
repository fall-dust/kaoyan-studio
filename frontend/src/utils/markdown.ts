import MarkdownIt from 'markdown-it'
import katex from 'katex'
import DOMPurify from 'dompurify'
import { imgWidthInlineStyle } from './imgWidth'

const md: MarkdownIt = new MarkdownIt({
  html: true,
  linkify: true,
  breaks: true,
})

function escapeHtml(s: string) {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')
}

// 清洗 HTML 实体残留与全量双重转义的 LaTeX（保护矩阵换行 \\ 不被误折叠）
function decodeEntities(s: string): string {
  let out = s
  for (let i = 0; i < 4; i++) {
    const prev = out
    out = out
      .replace(/&lt;/gi, '<')
      .replace(/&gt;/gi, '>')
      .replace(/&quot;/gi, '"')
      .replace(/&#39;|&apos;/gi, "'")
      .replace(/&nbsp;/gi, ' ')
      .replace(/&amp;/gi, '&')
    if (out === prev) break
  }
  return out
}

function cleanTex(tex: string) {
  let s = decodeEntities(String(tex || ''))
  // 仅在「成片的 \\命令 且没有任何单反斜杠命令」时判定为 JSON 二次编码，避免折叠矩阵换行 \\
  const doubleCmd = (s.match(/\\\\[a-zA-Z]{2,}/g) || []).length
  const singleCmd = (s.match(/(?<!\\)\\[a-zA-Z]{2,}/g) || []).length
  if (doubleCmd >= 2 && singleCmd === 0) {
    s = s.replace(/\\\\/g, '\\').replace(/\\\^/g, '^')
  }
  return s.trim()
}

function renderTex(tex: string, display: boolean) {
  const cleaned = cleanTex(tex)
  try {
    return katex.renderToString(cleaned, {
      throwOnError: false,
      displayMode: display,
      output: 'html',
      strict: false,
    })
  } catch {
    return `<code>${escapeHtml(tex)}</code>`
  }
}

/**
 * 公式占位符预渲染法：
 * 1. 先抽离代码块与行内代码，避免代码中的 $ 被误判为公式；
 * 2. 抽取 $$...$$（支持单行与多行）与 $...$（支持 HTML <p>/<h2>/<span> 内部嵌套公式），
 *    用纯字母数字唯一占位符替换，避免 markdown-it 吞掉下划线/脱字符或跳过 HTML 块内解析；
 * 3. markdown-it 渲染完成后把占位符替换回 KaTeX HTML，最后统一 DOMPurify 消毒。
 */
const SANITIZE_OPTS = {
  ADD_TAGS: ['span', 'svg', 'path', 'g', 'rect', 'line', 'circle', 'polyline', 'polygon', 'text', 'ellipse', 'defs', 'marker', 'foreignObject', 'tspan', 'details', 'summary'],
  ADD_ATTR: ['class', 'style', 'viewBox', 'width', 'height', 'fill', 'stroke', 'stroke-width', 'stroke-dasharray', 'd', 'x', 'y', 'x1', 'x2', 'y1', 'y2', 'cx', 'cy', 'r', 'rx', 'ry', 'points', 'transform', 'font-size', 'font-family', 'font-weight', 'font-style', 'text-anchor', 'target', 'rel', 'xmlns', 'aria-hidden', 'preserveAspectRatio', 'marker-end', 'marker-start', 'open', 'colspan', 'rowspan'],
}

export function sanitizeHtmlFragment(html: string): string {
  if (!html) return ''
  return DOMPurify.sanitize(String(html), SANITIZE_OPTS)
}

export function renderMarkdown(text?: string | null): string {
  if (!text) return ''
  let src = String(text)

  // 兼容 note-img:// 与图片宽度属性 ![](url){width:70} / {width:300px}（与编辑器预览共用 imgWidth 规则）
  src = src.replace(/note-img:\/\/([A-Za-z0-9]+)/g, '/uploads/note-img/$1.jpg')
  src = src.replace(/!\[([^\]]*)\]\(([^)\s]+)\)\{width:\s*(\d+(?:\.\d+)?)(px)?\}/g, (_, alt, url, w, px) => {
    const style = imgWidthInlineStyle(Number(w), px ? 'px' : 'percent')
    return `<img src="${url}" alt="${escapeHtml(String(alt || ''))}" style="${style}" />`
  })

  const codeSlots: string[] = []
  const mathSlots: string[] = []

  // 1) fenced code blocks
  src = src.replace(/```([\w-]*)\n([\s\S]*?)```/g, (_, lang, code) => {
    const idx = codeSlots.length
    codeSlots.push(`<pre class="md-code"><code>${escapeHtml(String(code).replace(/\n$/, ''))}</code></pre>`)
    return `\n\nCODEBLOCKZXQV${idx}QWERTZ\n\n`
  })

  // 2) inline code
  src = src.replace(/`([^`\n]+)`/g, (_, code) => {
    const idx = codeSlots.length
    codeSlots.push(`<code>${escapeHtml(code)}</code>`)
    return `CODEBLOCKZXQV${idx}QWERTZ`
  })

  // 3) block math $$...$$
  src = src.replace(/\$\$([\s\S]+?)\$\$/g, (_, tex) => {
    const idx = mathSlots.length
    mathSlots.push(`<div class="katex-display-wrap">${renderTex(tex, true)}</div>`)
    return `MATHSLOTZXQV${idx}QWERTZ`
  })
  // \[ ... \] 数学块：仅当含 LaTeX 命令或数学关系/上下标运算（=、^、_）才判为行间公式；
  // 汇编操作数 R\[rd\]、R\[rs1\]、IR\[31:20\]、R\[01H\] 等 Markdown 转义方括号一律保留字面方括号。
  // 采用「最内层无嵌套 \[ \] 优先 + 占位符」循环处理，支持 M\[R\[rs1\] + imm\] 嵌套且不会二次转义 HTML 实体。
  const bracketSlots: string[] = []
  for (let iter = 0; iter < 8; iter++) {
    let changed = false
    src = src.replace(/\\\[([^[\]]{0,240}?)\\\]/g, (_, tex) => {
      changed = true
      const rawInner = String(tex || '')
      const t = rawInner.trim()
      const hasLatexCmd = /\\[a-zA-Z]{2,}/.test(rawInner)
      const hasMathRelOrScript = /[=^_]/.test(t)
      const resolvedInner = rawInner.replace(/BRKLSLOTZXQV(\d+)QWERTZ/g, (_, bi) => bracketSlots[Number(bi)] || '')
      const resolvedT = resolvedInner.trim()
      if (hasLatexCmd || (hasMathRelOrScript && !/^\s*[^=\s]{1,8}\s*=\s*FFFF/i.test(t))) {
        const idx = mathSlots.length
        mathSlots.push(`<div class="katex-display-wrap">${renderTex(resolvedInner, true)}</div>`)
        return `MATHSLOTZXQV${idx}QWERTZ`
      }
      const bIdx = bracketSlots.length
      bracketSlots.push(`[${resolvedT}]`)
      return `BRKLSLOTZXQV${bIdx}QWERTZ`
    })
    if (!changed) break
  }

  // 4) inline math $...$（开闭内侧不允许空白，不允许跨行与嵌套 $）
  src = src.replace(/\$(?!\s)([^$\n]{1,1500}?)(?<!\s)\$/g, (_, tex) => {
    if (!tex || !tex.trim()) return _ // 空白不匹配
    const idx = mathSlots.length
    mathSlots.push(`<span class="katex-inline-wrap">${renderTex(tex, false)}</span>`)
    return `MATHSLOTZXQV${idx}QWERTZ`
  })
  // \( ... \)
  src = src.replace(/\\\((.+?)\\\)/g, (_, tex) => {
    const idx = mathSlots.length
    mathSlots.push(`<span class="katex-inline-wrap">${renderTex(tex, false)}</span>`)
    return `MATHSLOTZXQV${idx}QWERTZ`
  })

  let html = md.render(src)

  html = html.replace(/BRKLSLOTZXQV(\d+)QWERTZ/g, (_, i) => { const raw = bracketSlots[Number(i)] || '[]'; return `&#91;${escapeHtml(raw.slice(1, -1))}&#93;` })
  html = html.replace(/MATHSLOTZXQV(\d+)QWERTZ/g, (_, i) => mathSlots[Number(i)] || '')
  html = html.replace(/CODEBLOCKZXQV(\d+)QWERTZ/g, (_, i) => codeSlots[Number(i)] || '')

  return sanitizeHtmlFragment(html)
}
