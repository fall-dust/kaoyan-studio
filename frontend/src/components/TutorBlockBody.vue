<script setup lang="ts">
import { computed } from 'vue'
import MarkdownView from './MarkdownView.vue'
import TutorDiagram from './TutorDiagram.vue'
import TutorDiagramSpec from './TutorDiagramSpec.vue'

/**
 * AI 精讲单块正文 + 配图交错渲染组件（题卡预览与居中讲义弹窗共用同一组件）：
 * - 优先按正文中的 [[TUTOR_DIAG_n]] 占位符把配图嵌在它对应的段落位置；
 * - 配图两种形态：结构化 diagram spec（确定性渲染）优先，SVG 兜底；
 * - 兼容没有占位符的历史版本（或模型漏写占位符的情况）：未引用的配图统一附在本块末尾，绝不丢图。
 */
const props = defineProps<{ block: any }>()

// 修复「**“A”**：」等粗体首尾为标点时 CommonMark 拒绝闭合、裸显 ** 的问题：
// 只处理内部不含 * 的单对粗体段，首尾为标点时改写为等价 <strong> 标签（不参与 flanking 边界判断），
// 严格一对一配对，不影响其余普通粗体；仅在精讲正文渲染层兼容，不改动后端原文。
function normalizeStrong(md: string): string {
  return md.replace(/\*\*([^\n*]{1,120}?)\*\*/g, (full, inner: string) => {
    const punct = /[\u2018-\u201d\u3000-\u303f\uff00-\uffef]/
    if (punct.test(inner.charAt(0)) || punct.test(inner.charAt(inner.length - 1))) {
      return `<strong>${inner}</strong>`
    }
    return full
  })
}

interface Segment { type: 'md' | 'diag'; text?: string; svg?: string; spec?: any; diagKey?: string }

function hasDiag(d: any): boolean {
  return !!(d && (specOf(d) || d.svg))
}

/** 结构化图 spec 取值：标准形态是 {kind:'spec',spec:{...}}，同时兼容早期直接存 spec 对象的版本 */
function specOf(d: any): any {
  if (!d || typeof d !== 'object') return undefined
  if (d.spec && typeof d.spec === 'object') return d.spec
  if (d.type === 'sequence' || d.type === 'flow') return d
  return undefined
}

const segments = computed<Segment[]>(() => {
  const body = String(props.block?.body || '')
  const diags: any[] = Array.isArray(props.block?.diagrams) ? props.block.diagrams : []
  const out: Segment[] = []
  const used = new Set<number>()
  const re = /\[\[TUTOR_DIAG_(\d+)\]\]/g
  let last = 0
  let m: RegExpExecArray | null
  while ((m = re.exec(body)) !== null) {
    const before = body.slice(last, m.index)
    if (before.trim()) out.push({ type: 'md', text: before })
    const idx = Number(m[1])
    if (Number.isInteger(idx) && idx >= 0 && idx < diags.length && hasDiag(diags[idx]) && !used.has(idx)) {
      used.add(idx)
      out.push({ type: 'diag', svg: diags[idx].svg ? String(diags[idx].svg) : undefined, spec: specOf(diags[idx]), diagKey: `${props.block?.key || 'b'}-${idx}` })
    }
    last = re.lastIndex
  }
  const rest = body.slice(last)
  if (rest.trim()) out.push({ type: 'md', text: rest })
  diags.forEach((dg, idx) => {
    if (!used.has(idx) && hasDiag(dg)) {
      out.push({ type: 'diag', svg: dg.svg ? String(dg.svg) : undefined, spec: specOf(dg), diagKey: `${props.block?.key || 'b'}-${idx}` })
    }
  })
  if (!out.length) out.push({ type: 'md', text: body })
  return out
})
</script>

<template>
  <template v-for="(seg, i) in segments" :key="i">
    <div v-if="seg.type === 'md'" class="tp-b-body"><MarkdownView :text="normalizeStrong(seg.text || '')" /></div>
    <TutorDiagramSpec v-else-if="seg.spec" :key="seg.diagKey" :spec="seg.spec" />
    <TutorDiagram v-else :key="seg.diagKey" :svg="seg.svg || ''" />
  </template>
</template>

<style scoped>
.tp-b-body :deep(h1), .tp-b-body :deep(h2) { font-size: 15.5px; margin: 0.85em 0 0.4em; }
.tp-b-body :deep(strong) { font-weight: 600; }
.tp-b-body :deep(table) { margin: 0.7em 0; }
.tp-b-body :deep(th:first-child), .tp-b-body :deep(td:first-child) { min-width: 92px; }
</style>
