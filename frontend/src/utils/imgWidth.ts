/**
 * 图片宽度统一规范（笔记 / 题干 / 解析共用）：
 * - 比例写法：![alt](url){width:50}      -> 宽度 50%（数值 ≤100 均按百分比，超过 100 按 100% 处理）
 * - 像素写法：![alt](url){width:300px}   -> 固定宽度 300px（超出容器仍受 max-width:100% 保护）
 * - 去掉后缀即恢复「原图自适应」。
 * 本文件同时服务于：
 * 1) markdown.ts（详情页 MarkdownView 渲染）
 * 2) md-editor-v3 的 markdownItConfig 插件（编辑器右侧预览）
 * 3) MdEditor.vue 的可视化「调整图片大小」弹窗（定位与替换源码）
 */

export type ImgWidthUnit = 'percent' | 'px'

export interface MarkdownImgItem {
  /** 在 findMarkdownImages 结果中的序号 */
  order: number
  alt: string
  url: string
  /** 整段图片语法起始下标（'!' 位置） */
  start: number
  /** 基础写法 ![alt](url) 结束下标（')' 的下一个字符位置），替换宽度只动 [baseEnd, end) */
  baseEnd: number
  /** 含可选 {width:...} 后缀的结束下标 */
  end: number
  /** 当前宽度数值；null 表示未设置后缀（原图） */
  widthValue: number | null
  widthUnit: ImgWidthUnit
}

export function normalizeImgWidthCss(value: number, unit: ImgWidthUnit): string {
  if (unit === 'px') {
    const px = Number.isFinite(value) ? Math.max(1, Math.round(value)) : 300
    return `${px}px`
  }
  const raw = Number.isFinite(value) ? Number(value) : 100
  const pct = raw <= 100 ? raw : 100
  return `${pct}%`
}

export function imgWidthInlineStyle(value: number, unit: ImgWidthUnit): string {
  return `width:${normalizeImgWidthCss(value, unit)};max-width:100%`
}

/** 生成 {width:...} 后缀；value 传 null 表示恢复默认（返回空字符串） */
export function formatImgWidthSuffix(value: number | null, unit: ImgWidthUnit = 'percent'): string {
  if (value === null || value === undefined) return ''
  if (unit === 'px') return `{width:${Math.max(1, Math.round(value))}px}`
  const v = Number(value)
  const clean = Number.isInteger(v) ? String(v) : String(Math.round(v * 100) / 100)
  return `{width:${clean}}`
}

/** 将 ![...](...) 的纯文本匹配（用于摘要剥离图片时连同宽度后缀一起去掉） */
export const MARKDOWN_IMG_WITH_WIDTH_RE = /!\[[^\]]*\]\([^)\s]+(?:\s+(?:"[^"]*"|'[^']*'))?\)(\{width:[^}\n]*\})?/g

const IMG_MATCH_RE = /!\[([^\]]*)\]\(([^)\s]+)(?:\s+(?:"[^"]*"|'[^']*'))?\)(\{width:\s*[^}\n]*\})?/g
const VALID_SUFFIX_RE = /^\{width:\s*(\d+(?:\.\d+)?)(px)?\}$/

/** 用等长空格遮蔽代码块与行内代码（保留换行与所有字符下标），避免误识别代码示例里的 ![x](y) */
function maskCodeRegions(src: string): string {
  const blank = (m: string) => m.replace(/[^\n]/g, ' ')
  return src
    .replace(/```[\s\S]*?```|~~~[\s\S]*?~~~/g, blank)
    .replace(/`[^`\n]+`/g, blank)
}

/** 找出正文中所有图片语法（不含代码块内的示例）及其精确源码区间 */
export function findMarkdownImages(src: string): MarkdownImgItem[] {
  const text = String(src || '')
  const masked = maskCodeRegions(text)
  const out: MarkdownImgItem[] = []
  IMG_MATCH_RE.lastIndex = 0
  let m: RegExpExecArray | null
  while ((m = IMG_MATCH_RE.exec(masked)) !== null) {
    const full = m[0]
    const suffix = m[3] || ''
    const start = m.index
    const suffixMatch = suffix ? VALID_SUFFIX_RE.exec(suffix) : null
    let baseEnd = start + full.length
    let widthValue: number | null = null
    let widthUnit: ImgWidthUnit = 'percent'

    if (suffix && suffixMatch) {
      baseEnd = start + full.length - suffix.length
      widthValue = Number(suffixMatch[1])
      widthUnit = suffixMatch[2] ? 'px' : 'percent'
      out.push({ order: out.length, alt: m[1], url: m[2], start, baseEnd, end: start + full.length, widthValue, widthUnit })
    } else {
      // 非合法宽度后缀（如 {width:abc}）不吞进替换区间
      const end = start + full.length - suffix.length
      out.push({ order: out.length, alt: m[1], url: m[2], start, baseEnd: end, end, widthValue: null, widthUnit: 'percent' })
      IMG_MATCH_RE.lastIndex = end
    }
  }
  return out
}

/** 仅替换目标图片的 {width:...} 后缀，其余正文一字不动 */
export function replaceImgWidthRange(
  src: string,
  item: Pick<MarkdownImgItem, 'baseEnd' | 'end'>,
  suffix: string,
): { text: string; caret: number } {
  const text = src.slice(0, item.baseEnd) + suffix + src.slice(item.end)
  return { text, caret: item.baseEnd + suffix.length }
}

/** 预览展示用：把 note-img:// 协议映射为真实静态路径（与 markdown.ts 规则一致） */
export function resolveImgPreviewUrl(url: string): string {
  return String(url || '').replace(/^note-img:\/\/([A-Za-z0-9]+)$/g, '/uploads/note-img/$1.jpg')
}

/** markdown-it 插件：让 md-editor-v3 的实时预览也识别 {width:50} / {width:300px} */
export function markdownItImgWidthPlugin(md: any) {
  md.core.ruler.after('inline', 'img_width_attr', (state: any) => {
    for (const blockToken of state.tokens || []) {
      if (blockToken.type !== 'inline' || !Array.isArray(blockToken.children)) continue
      const children = blockToken.children
      for (let i = 0; i < children.length; i++) {
        const t = children[i]
        if (!t || t.type !== 'image') continue
        const next = children[i + 1]
        if (!next || next.type !== 'text') continue
        const m = /^\{width:\s*(\d+(?:\.\d+)?)(px)?\}/.exec(String(next.content || ''))
        if (!m) continue
        const unit: ImgWidthUnit = m[2] ? 'px' : 'percent'
        t.attrSet('style', imgWidthInlineStyle(Number(m[1]), unit))
        const rest = next.content.slice(m[0].length)
        if (rest) next.content = rest
        else children.splice(i + 1, 1)
      }
    }
  })
}
