<script setup lang="ts">
import { computed } from 'vue'
import MarkdownView from './MarkdownView.vue'
import { sanitizeHtmlFragment } from '@/utils/markdown'

const props = defineProps<{ text?: string; html?: string; img?: string; compact?: boolean }>()
const cleanHtml = computed(() => sanitizeHtmlFragment(props.html || ''))
</script>

<template>
  <div class="opt-body" :class="{ compact }">
    <MarkdownView v-if="text" :text="text" :compact="compact" />
    <div v-if="cleanHtml" class="opt-html" v-html="cleanHtml" />
    <img v-if="img" :src="img" class="opt-img" alt="选项配图" />
  </div>
</template>

<style scoped>
.opt-body { min-width: 0; flex: 1; }
.opt-html :deep(svg) { max-width: 100%; height: auto; display: block; margin: 4px auto; background: var(--img-paper); border-radius: 6px; padding: 4px; box-sizing: border-box; }
.opt-html :deep(table) { border-collapse: collapse; width: 100%; margin: 4px 0; }
.opt-html :deep(td), .opt-html :deep(th) { border: 1px solid var(--border-soft); padding: 4px 8px; }
.opt-img { max-width: 100%; height: auto; display: block; margin: 4px 0; border-radius: 6px; border: 1px solid var(--border-soft); background: var(--img-paper); cursor: zoom-in; }
</style>
