<script setup lang="ts">
import { ref } from 'vue'
import { NButton, NSpace, useMessage } from 'naive-ui'
import { opsApi } from '@/api'
import AppIcon from './AppIcon.vue'

const props = defineProps<{ modelValue: string[] }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: string[]): void }>()
const message = useMessage()
const uploading = ref(false)
const fileInput = ref<HTMLInputElement | null>(null)

async function uploadFiles(files: File[]) {
  const imgs = files.filter(f => f.type.startsWith('image/') || f.name.toLowerCase().endsWith('.svg'))
  if (!imgs.length) return
  uploading.value = true
  try {
    const next = [...props.modelValue]
    for (const f of imgs) {
      const res = await opsApi.upload(f, 'answer')
      if (res?.url) next.push(res.url)
    }
    emit('update:modelValue', next)
    message.success(`已上传 ${imgs.length} 张作答图`)
  } catch {} finally {
    uploading.value = false
  }
}

function onSelect(e: Event) {
  const target = e.target as HTMLInputElement
  const files = Array.from(target.files || [])
  uploadFiles(files)
  target.value = ''
}

function onPaste(e: ClipboardEvent) {
  const files: File[] = []
  for (const item of Array.from(e.clipboardData?.items || [])) {
    if (item.kind === 'file') {
      const f = item.getAsFile()
      if (f && f.type.startsWith('image/')) files.push(f)
    }
  }
  if (files.length) {
    e.preventDefault()
    uploadFiles(files)
  }
}

function onDrop(e: DragEvent) {
  e.preventDefault()
  uploadFiles(Array.from(e.dataTransfer?.files || []))
}

defineExpose({ uploadFiles })

function removeAt(i: number) {
  const next = props.modelValue.filter((_, idx) => idx !== i)
  emit('update:modelValue', next)
}
</script>

<template>
  <div class="img-answer-box" tabindex="0" @paste="onPaste" @dragover.prevent @drop="onDrop">
    <div class="img-answer-toolbar">
      <span class="muted-sm">作答图片（支持点击上传 / Ctrl+V 粘贴截图 / 拖拽图片到此区域）</span>
      <NButton size="tiny" secondary :loading="uploading" @click="fileInput?.click()">
        <template #icon><AppIcon name="Upload" :size="12" /></template>选图片
      </NButton>
      <input ref="fileInput" type="file" accept="image/*,.svg" multiple style="display:none" @change="onSelect" />
    </div>
    <div v-if="modelValue.length" class="img-thumbs">
      <div v-for="(u, i) in modelValue" :key="u + i" class="thumb-wrap">
        <a :href="u" target="_blank"><img :src="u" /></a>
        <button type="button" class="thumb-del" title="移除图片" @click="removeAt(i)">×</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.img-answer-box { border: 1px dashed var(--brand-border); border-radius: 8px; padding: 8px 10px; background: var(--paper-bg-soft); }
.img-answer-toolbar { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
.img-thumbs { display: flex; flex-wrap: wrap; gap: 10px; margin-top: 10px; }
.thumb-wrap { position: relative; width: 120px; height: 90px; border-radius: 6px; overflow: hidden; background: var(--img-paper); border: 1px solid var(--border-soft); }
.thumb-wrap img { width: 100%; height: 100%; object-fit: contain; }
.thumb-del { position: absolute; top: 2px; right: 4px; width: 20px; height: 20px; border-radius: 50%; border: none; background: rgba(181,69,52,.88); color: #fff; cursor: pointer; font-size: 14px; line-height: 1; }
</style>
