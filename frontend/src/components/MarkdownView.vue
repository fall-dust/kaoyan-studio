<script setup lang="ts">
import { computed, ref } from 'vue'
import { NModal, NButton } from 'naive-ui'
import { renderMarkdown } from '@/utils/markdown'

const props = withDefaults(defineProps<{ text?: string | null; compact?: boolean }>(), { compact: false })
const html = computed(() => renderMarkdown(props.text))

const previewSrc = ref('')
const showPreview = ref(false)
const naturalView = ref(false)

function onClick(e: MouseEvent) {
  const target = e.target as HTMLElement
  if (!target) return
  if (target.tagName === 'IMG') {
    // 关键：阻止事件冒泡到外层笔记卡片/题卡，避免「图片预览 + 题目抽屉」同时弹出交叠
    e.stopPropagation()
    e.preventDefault()
    const src = (target as HTMLImageElement).currentSrc || (target as HTMLImageElement).src
    if (src) {
      previewSrc.value = src
      naturalView.value = false
      showPreview.value = true
    }
    return
  }
  const a = target.closest('a')
  if (a && a.getAttribute('href')?.startsWith('http')) {
    a.setAttribute('target', '_blank')
    a.setAttribute('rel', 'noopener noreferrer')
  }
}
</script>

<template>
  <div class="q-md" :class="{ 'compact-md': compact }" v-html="html" @click="onClick" />
  <teleport to="body">
    <n-modal v-model:show="showPreview" preset="card" title="图片预览" :z-index="99999" style="width: min(1060px, 94vw)" :bordered="false" class="qimg-preview-modal">
      <div class="qimg-preview-bar">
        <span class="muted-sm">滚轮缩放或切换原始尺寸查看细节</span>
        <n-button size="small" secondary @click="naturalView = !naturalView">{{ naturalView ? '适应窗口' : '原始尺寸' }}</n-button>
      </div>
      <div class="qimg-preview-body" :class="{ natural: naturalView }">
        <img :src="previewSrc" alt="预览图" />
      </div>
    </n-modal>
  </teleport>
</template>

<style>
.q-md { line-height: 1.78; color: var(--ink-primary); font-size: 14.5px; word-break: break-word; }
.q-md > :first-child { margin-top: 0; }
.q-md > :last-child { margin-bottom: 0; }
.q-md p { margin: 0.55em 0; }
.q-md h1, .q-md h2, .q-md h3, .q-md h4 { font-family: var(--font-serif); color: var(--ink-primary); margin: 0.95em 0 0.45em; line-height: 1.35; }
.q-md h1 { font-size: 1.3em; } .q-md h2 { font-size: 1.16em; } .q-md h3 { font-size: 1.06em; }
.q-md ul, .q-md ol { padding-left: 1.5em; margin: 0.45em 0; }
.q-md li { margin: 0.2em 0; }
.q-md blockquote { margin: 0.6em 0; padding: 6px 14px; border-left: 3px solid var(--brand); background: var(--paper-bg-soft); border-radius: 0 6px 6px 0; color: var(--ink-secondary); }
.q-md pre.md-code, .q-md pre { background: rgba(42, 61, 71, 0.06); color: var(--ink-primary); padding: 10px 14px; border-radius: 8px; overflow-x: auto; font-size: 12.8px; line-height: 1.6; border: 1px solid var(--border-soft); }
.q-md pre code { background: transparent; padding: 0; font-family: Consolas, 'Courier New', monospace; }
.q-md code { background: var(--paper-bg-soft); padding: 1px 5px; border-radius: 4px; font-family: Consolas, 'Courier New', monospace; font-size: 0.9em; }
.q-md img { max-width: 100%; height: auto; background: var(--img-paper); border-radius: 8px; padding: 6px; border: 1px solid var(--border-soft); cursor: zoom-in; vertical-align: middle; }
.q-md svg:not(.katex svg) { max-width: 100%; height: auto; background: var(--img-paper); border-radius: 8px; padding: 8px; border: 1px solid var(--border-soft); display: block; margin: 8px auto; box-sizing: border-box; }
.q-md table { border-collapse: collapse; width: 100%; margin: 0.6em 0; font-size: 13.5px; display: block; overflow-x: auto; }
.q-md th, .q-md td { border: 1px solid var(--border-soft); padding: 6px 10px; text-align: left; }
.q-md th { background: var(--paper-bg-soft); font-weight: 600; }
.q-md hr { border: none; border-top: 1px dashed var(--border-soft); margin: 12px 0; }
.q-md .katex-display-wrap { margin: 8px 0; padding: 6px 4px; overflow-x: auto; overflow-y: hidden; text-align: center; }
.q-md .katex { font-size: 1.06em; color: inherit; }
.q-md .katex-display { margin: 0.2em 0; }
.q-md details { border: 1px dashed var(--border-soft); border-radius: 6px; padding: 6px 10px; margin: 6px 0; }
.q-md summary { cursor: pointer; font-weight: 600; color: var(--brand); }
.compact-md { font-size: 13.2px; line-height: 1.62; }
.compact-md p { margin: 0.18em 0; }
.qimg-preview-bar { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; }
.qimg-preview-body { text-align: center; background: var(--img-paper); padding: 12px; border-radius: 8px; overflow: auto; max-height: 76vh; }
.qimg-preview-body img { max-width: 100%; max-height: 72vh; object-fit: contain; }
.qimg-preview-body.natural img { max-width: none; max-height: none; }
</style>
