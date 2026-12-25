<script setup lang="ts">
import { computed, ref } from 'vue'
import { renderMarkdown } from '@/utils/markdown'

const props = defineProps<{ text?: string | null; compact?: boolean }>()
const html = computed(() => renderMarkdown(props.text))
const previewSrc = ref('')
const showPreview = ref(false)

function onClick(e: MouseEvent) {
  const target = e.target as HTMLElement
  if (target?.tagName === 'IMG') {
    const src = (target as HTMLImageElement).src
    if (src) {
      previewSrc.value = src
      showPreview.value = true
    }
  }
}
</script>

<template>
  <div class="q-md" :class="{ 'compact-md': compact }" v-html="html" @click="onClick" />
  <n-modal v-model:show="showPreview" preset="card" title="图示预览（点击原图可放大查看细节）" style="width: min(1000px, 94vw)" :bordered="false">
    <div style="text-align:center; background:#fff; padding:12px; border-radius:8px; overflow:auto">
      <img :src="previewSrc" style="max-width:100%; max-height:76vh; object-fit:contain" />
    </div>
  </n-modal>
</template>

<style scoped>
.compact-md :deep(p) { margin: 0.2em 0; }
.compact-md { font-size: 13.5px; line-height: 1.65; }
</style>
