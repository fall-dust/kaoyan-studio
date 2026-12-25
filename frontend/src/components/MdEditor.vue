<script setup lang="ts">
import { computed, ref } from 'vue'
import { MdEditor, MdPreview, config } from 'md-editor-v3'
import type { UploadImgCallBack } from 'md-editor-v3'
import katex from 'katex'
import 'md-editor-v3/lib/style.css'
import 'katex/dist/katex.min.css'
import { useThemeStore } from '@/stores/theme'
import { opsApi } from '@/api'
import { NButton, NSpace, NTooltip, useMessage } from 'naive-ui'
import AppIcon from './AppIcon.vue'

config({
  editorConfig: {
    katexInstance: katex,
  },
})

const props = withDefaults(defineProps<{
  modelValue: string
  height?: string
  placeholder?: string
  previewOnly?: boolean
  simple?: boolean
}>(), {
  height: '320px',
  placeholder: '使用 Markdown 记录题目内容，可直接粘贴或拖入图片…',
  previewOnly: false,
  simple: false,
})

const emit = defineEmits<{ (e: 'update:modelValue', v: string): void }>()
const themeStore = useThemeStore()
const message = useMessage()
const editorRef = ref<any>(null)
const uploading = ref(false)

const mdTheme = computed(() => (themeStore.dark ? 'dark' : 'light'))

async function uploadFiles(files: File[]): Promise<string[]> {
  const urls: string[] = []
  for (const f of files) {
    if (!f.type.startsWith('image/') && !f.name.endsWith('.svg')) continue
    const res = await opsApi.upload(f, 'editor')
    if (res?.url) urls.push(res.url)
  }
  return urls
}

async function onUploadImg(files: File[], callback: UploadImgCallBack) {
  uploading.value = true
  try {
    const urls = await uploadFiles(files)
    callback(urls.map(url => ({ url, alt: '插图' })))
    message.success(`已插入 ${urls.length} 张图片`)
  } catch (e: any) {
    message.error('图片上传失败：' + (e.message || ''))
  } finally {
    uploading.value = false
  }
}

function insertMarkdown(text: string) {
  const ed = editorRef.value
  if (ed?.insert) ed.insert((_selected: string) => ({ targetValue: text, select: false }))
  else emit('update:modelValue', (props.modelValue || '') + '\n' + text)
}

async function handleDrop(e: DragEvent) {
  const files = Array.from(e.dataTransfer?.files || []).filter(f => f.type.startsWith('image/') || f.name.endsWith('.svg'))
  if (!files.length) return
  e.preventDefault()
  e.stopPropagation()
  uploading.value = true
  try {
    const urls = await uploadFiles(files)
    insertMarkdown(urls.map(u => `![插图](${u})`).join('\n\n'))
    message.success('拖拽图片已插入 Markdown')
  } finally {
    uploading.value = false
  }
}

async function handlePaste(e: ClipboardEvent) {
  const items = Array.from(e.clipboardData?.items || [])
  const files: File[] = []
  for (const it of items) {
    if (it.kind === 'file') {
      const f = it.getAsFile()
      if (f && f.type.startsWith('image/')) files.push(f)
    }
  }
  if (!files.length) return
  e.preventDefault()
  e.stopPropagation()
  uploading.value = true
  try {
    const urls = await uploadFiles(files)
    insertMarkdown(urls.map(u => `![粘贴图片](${u})`).join('\n\n'))
    message.success('粘贴的图片已上传并插入光标处')
  } finally {
    uploading.value = false
  }
}

const toolbarsExclude = computed(() => props.simple
  ? ['github', 'catalog', 'mermaid', 'katex' /* 保留公式？simple 模式也保留 */].filter(x => x === 'mermaid' || x === 'github' || x === 'catalog')
  : ['github', 'catalog', 'html'])

function insertFormula() {
  insertMarkdown('$\nE = mc^2\n$'.replace('$\nE = mc^2\n$', '$$E = mc^2$$'))
}
</script>

<template>
  <div class="md-wrap" @dragover.prevent @drop="handleDrop" @paste="handlePaste">
    <MdPreview
      v-if="previewOnly"
      :model-value="modelValue"
      :theme="mdTheme"
      preview-theme="default"
      :code-foldable="false"
      :sanitize="(h: string) => h"
    />
    <MdEditor
      v-else
      ref="editorRef"
      :model-value="modelValue"
      @update:model-value="(v: string) => emit('update:modelValue', v)"
      :theme="mdTheme"
      :style="{ height: props.height }"
      :placeholder="placeholder"
      :toolbars-exclude="toolbarsExclude"
      :on-upload-img="onUploadImg"
      :preview="false"
      :code-foldable="false"
      :footers="['markdownTotal', '=', 'scrollSwitch']"
    />
  </div>
</template>

<style scoped>
.md-wrap { position: relative; width: 100%; }
.md-wrap :deep(.md-editor-dark) { --md-bk-color: #1c2129; --md-color: #eceae3; }
.md-wrap :deep(.default-theme) { --md-color: var(--ink-primary); --md-bk-color: var(--paper-card); }
</style>
