<script setup lang="ts">
import { computed } from 'vue'
import { NImageGroup, NImage } from 'naive-ui'
import { sanitizeHtmlFragment } from '@/utils/markdown'

const props = defineProps<{ figures?: any }>()

interface FigureItem { key: string; url?: string; html?: string; caption?: string }

const items = computed<FigureItem[]>(() => {
  const raw = props.figures
  const arr = Array.isArray(raw) ? raw : (raw && typeof raw === 'object' ? [raw] : (typeof raw === 'string' && raw.trim() ? [raw] : []))
  const out: FigureItem[] = []
  arr.forEach((f: any, i: number) => {
    if (!f) return
    if (typeof f === 'string') {
      const s = f.trim()
      if (!s) return
      if (s.startsWith('<')) out.push({ key: 's' + i, html: sanitizeHtmlFragment(s) })
      else out.push({ key: 's' + i, url: s })
      return
    }
    const url = String(f.url || f.src || f.image || f.img || '')
    const rawHtml = String(f.svg || f.html || f.h || '')
    if (!url && !rawHtml) return
    out.push({ key: 'f' + i, url: url || undefined, html: rawHtml ? sanitizeHtmlFragment(rawHtml) : undefined, caption: f.caption || f.title || f.desc || '' })
  })
  return out
})
</script>

<template>
  <div v-if="items.length" class="q-figures">
    <div v-for="it in items" :key="it.key" class="q-fig-item">
      <NImageGroup v-if="it.url">
        <NImage :src="it.url" :alt="it.caption || '题目附图'" class="q-fig-img" object-fit="contain" />
      </NImageGroup>
      <div v-if="it.html" class="q-fig-svg" v-html="it.html" />
      <div v-if="it.caption" class="q-fig-cap">{{ it.caption }}</div>
    </div>
  </div>
</template>

<style scoped>
.q-figures { margin: 8px 0; display: flex; flex-direction: column; gap: 10px; }
.q-fig-item { min-width: 0; text-align: center; }
.q-fig-img { display: block; max-width: 100%; margin: 0 auto; }
.q-fig-img :deep(img) {
  display: block;
  width: auto;
  height: auto;
  max-width: 100%;
  max-height: 420px;
  object-fit: contain;
  border: 1px solid var(--border-soft);
  border-radius: 8px;
  background: var(--img-paper);
}
.q-fig-svg :deep(svg) { max-width: 100%; height: auto; background: var(--img-paper); border-radius: 8px; padding: 8px; border: 1px solid var(--border-soft); margin: 4px auto; display: block; box-sizing: border-box; }
.q-fig-cap { font-size: 12px; color: var(--ink-muted); margin-top: 4px; }
</style>
