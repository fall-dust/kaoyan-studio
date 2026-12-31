<script lang="ts">
import { config as mdEditorGlobalConfig } from 'md-editor-v3'
import { markdownItImgWidthPlugin } from '@/utils/imgWidth'

let imgWidthPluginRegistered = false
function ensureImgWidthPreviewPlugin() {
  if (imgWidthPluginRegistered) return
  imgWidthPluginRegistered = true
  mdEditorGlobalConfig({
    markdownItConfig(md: any) {
      md.use(markdownItImgWidthPlugin)
    },
  })
}
</script>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { MdEditor, MdPreview, NormalToolbar, allToolbar } from 'md-editor-v3'
import type { ToolbarNames, UploadImgCallBack } from 'md-editor-v3'
import katex from 'katex'
import 'md-editor-v3/lib/style.css'
import 'katex/dist/katex.min.css'
import { NModal, NButton, NSelect, NSlider, NInputNumber, NEmpty, useMessage } from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import { useThemeStore } from '@/stores/theme'
import { opsApi } from '@/api'
import AppIcon from './AppIcon.vue'
import {
  findMarkdownImages,
  formatImgWidthSuffix,
  normalizeImgWidthCss,
  replaceImgWidthRange,
  resolveImgPreviewUrl,
  type ImgWidthUnit,
  type MarkdownImgItem,
} from '@/utils/imgWidth'

// md-editor-v3 通过全局 window.katex 查找公式引擎
;(window as any).katex = katex
ensureImgWidthPreviewPlugin()

const props = withDefaults(defineProps<{
  modelValue: string
  height?: string
  placeholder?: string
  previewOnly?: boolean
  simple?: boolean
  defaultPreview?: boolean
  /** 隐藏编辑器内置的预览/仅预览切换（由外层提供与应用同源的自定义预览时使用） */
  hidePreviewToggle?: boolean
}>(), {
  height: '320px',
  placeholder: '使用 Markdown 记录题目内容，可直接粘贴或拖入图片…',
  previewOnly: false,
  simple: false,
  defaultPreview: false,
  hidePreviewToggle: false,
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
    callback(urls)
    message.success(`已插入 ${urls.length} 张图片，可在工具栏「尺寸」里调整大小`)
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

const toolbarsExclude = computed<ToolbarNames[]>(() => {
  const list: ToolbarNames[] = props.simple
    ? (['github', 'catalog'] as ToolbarNames[])
    : (['github', 'catalog', 'html'] as ToolbarNames[])
  if (props.hidePreviewToggle) list.push('preview', 'previewOnly')
  return list
})

// 在默认工具栏的「图片」按钮后插入分隔符与自定义「图片尺寸」按钮（0 对应 #defToolbars 第 1 个子节点）
const toolbarLayout = computed<ToolbarNames[]>(() => {
  const list = [...allToolbar] as ToolbarNames[]
  const idx = list.indexOf('image')
  if (idx >= 0) list.splice(idx + 1, 0, '-', 0)
  else list.push(0)
  return list
})

// ==================== 可视化调整图片大小 ====================
const imgModalShow = ref(false)
const imgItems = ref<MarkdownImgItem[]>([])
const activeImgIndex = ref(0)
const modeType = ref<ImgWidthUnit>('percent')
const modeTypeItems = [
  { value: 'percent' as ImgWidthUnit, label: '按比例（%）' },
  { value: 'px' as ImgWidthUnit, label: '固定像素（px）' },
]
const percentVal = ref<number>(50)
const pxVal = ref<number>(300)
const isNatural = ref<boolean>(false)

const currentImg = computed<MarkdownImgItem | null>(() => imgItems.value[activeImgIndex.value] || null)
const previewImgSrc = computed(() => resolveImgPreviewUrl(currentImg.value?.url || ''))
const previewImgWidth = computed(() => {
  if (isNatural.value) return 'auto'
  if (modeType.value === 'px') return normalizeImgWidthCss(pxVal.value, 'px')
  return normalizeImgWidthCss(percentVal.value, 'percent')
})

const percentPresets = [
  { label: '25%', value: 25 as number | null },
  { label: '33%', value: 33 as number | null },
  { label: '50%', value: 50 as number | null },
  { label: '75%', value: 75 as number | null },
  { label: '100%', value: 100 as number | null },
  { label: '原图', value: null },
]
const pxPresets = [
  { label: '200px', value: 200 },
  { label: '300px', value: 300 },
  { label: '400px', value: 400 },
  { label: '500px', value: 500 },
]

function imgWidthLabel(it: MarkdownImgItem): string {
  if (it.widthValue == null) return '原图'
  return it.widthUnit === 'px' ? `${it.widthValue}px` : `${it.widthValue}%`
}

const imgSelectOptions = computed(() => imgItems.value.map((it, i) => ({
  label: `第 ${i + 1} 张 · ${(it.alt || '图片').slice(0, 12)}（${imgWidthLabel(it)}）`,
  value: i,
})))

function syncDraftFromItem(it: MarkdownImgItem | undefined) {
  if (!it) return
  isNatural.value = it.widthValue == null
  if (it.widthValue != null) {
    if (it.widthUnit === 'px') {
      modeType.value = 'px'
      pxVal.value = it.widthValue
    } else {
      modeType.value = 'percent'
      percentVal.value = it.widthValue
    }
  }
}

function onSelectImgIndex(i: number) {
  activeImgIndex.value = i
  syncDraftFromItem(imgItems.value[i])
}

function getEditorDoc(): string {
  const view = editorRef.value?.getEditorView?.()
  if (view?.state?.doc) return view.state.doc.toString()
  return props.modelValue || ''
}

function openImgSizeModal() {
  const doc = getEditorDoc()
  const items = findMarkdownImages(doc)
  if (!items.length) {
    message.info('正文里还没有图片：先粘贴截图或点工具栏图片按钮上传，再点这里调整大小')
    return
  }
  imgItems.value = items
  const view = editorRef.value?.getEditorView?.()
  const sel = view?.state?.selection?.main
  let targetIdx = 0
  if (sel) {
    const a = Math.min(sel.anchor, sel.head)
    const b = Math.max(sel.anchor, sel.head)
    const found = items.findIndex(it =>
      (sel.head >= it.start - 1 && sel.head <= it.end + 1) || (a < it.end && b > it.start))
    if (found >= 0) targetIdx = found
  }
  activeImgIndex.value = targetIdx
  syncDraftFromItem(items[targetIdx])
  imgModalShow.value = true
}

function applyPercentPreset(val: number | null) {
  modeType.value = 'percent'
  if (val === null) {
    isNatural.value = true
  } else {
    isNatural.value = false
    percentVal.value = val
  }
}

function applyPxPreset(val: number) {
  modeType.value = 'px'
  isNatural.value = false
  pxVal.value = val
}

function isPercentPresetActive(val: number | null): boolean {
  if (val === null) return isNatural.value
  return !isNatural.value && modeType.value === 'percent' && percentVal.value === val
}

function isPxPresetActive(val: number): boolean {
  return !isNatural.value && modeType.value === 'px' && pxVal.value === val
}

function confirmImgSize() {
  const doc = getEditorDoc()
  const fresh = findMarkdownImages(doc)
  const target = fresh[activeImgIndex.value]
  if (!target) {
    imgModalShow.value = false
    return
  }
  let suffix = ''
  if (!isNatural.value) {
    suffix = modeType.value === 'px'
      ? formatImgWidthSuffix(pxVal.value, 'px')
      : formatImgWidthSuffix(percentVal.value, 'percent')
  }
  const { text, caret } = replaceImgWidthRange(doc, target, suffix)
  const view = editorRef.value?.getEditorView?.()
  if (view) {
    view.dispatch({
      changes: { from: target.baseEnd, to: target.end, insert: suffix },
      selection: { anchor: caret },
    })
    view.focus()
  } else {
    emit('update:modelValue', text)
  }
  imgModalShow.value = false
  message.success(isNatural.value ? '已恢复为原图自适应宽度' : `图片宽度已设为 ${previewImgWidth.value}`)
}

function insertFormula() {
  insertMarkdown('$$\nE = mc^2\n$$')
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
      :toolbars="toolbarLayout"
      :toolbars-exclude="toolbarsExclude"
      :on-upload-img="onUploadImg"
      :preview="props.defaultPreview"
      :code-foldable="false"
      :footers="['markdownTotal', '=', 'scrollSwitch']"
    >
      <template #defToolbars>
        <NormalToolbar title="调整图片大小（点选比例或像素）" @on-click="openImgSizeModal">
          <span class="img-size-tb-trigger"><AppIcon name="Maximize2" :size="15" /></span>
        </NormalToolbar>
      </template>
    </MdEditor>

    <NModal v-model:show="imgModalShow" preset="card" title="调整图片大小" style="width: min(540px, 92vw)" :bordered="false">
      <template v-if="currentImg">
        <div v-if="imgItems.length > 1" class="imgs-field">
          <div class="imgs-label">选择要调整的图片（共 {{ imgItems.length }} 张）</div>
          <NSelect :value="activeImgIndex" :options="imgSelectOptions" @update:value="onSelectImgIndex" />
        </div>

        <div class="imgs-preview-box">
          <img :src="previewImgSrc" alt="尺寸预览" :style="{ width: previewImgWidth, maxWidth: '100%' }" />
          <div class="imgs-preview-tip">
            当前效果：{{ isNatural ? '原图自适应（跟随原图大小，不超出版面）' : `宽度 ${previewImgWidth}` }}
          </div>
        </div>

        <div class="imgs-field">
          <SegmentedSlider v-model="modeType" :items="modeTypeItems" @update:model-value="isNatural = false" />
        </div>

        <div v-if="modeType === 'percent'" class="imgs-field">
          <div class="imgs-preset-row">
            <NButton
              v-for="p in percentPresets"
              :key="p.label"
              size="small"
              secondary
              :type="isPercentPresetActive(p.value) ? 'primary' : 'default'"
              @click="applyPercentPreset(p.value)"
            >{{ p.label }}</NButton>
          </div>
          <div class="imgs-slider-row">
            <NSlider
              :value="isNatural ? 100 : percentVal"
              :min="5"
              :max="100"
              :step="1"
              style="flex: 1"
              @update:value="(v: number) => { percentVal = v; isNatural = false }"
            />
            <NInputNumber
              :value="isNatural ? 100 : percentVal"
              :min="5"
              :max="100"
              size="small"
              style="width: 96px"
              @update:value="(v: number | null) => { if (v != null) { percentVal = v; isNatural = false } }"
            >
              <template #suffix>%</template>
            </NInputNumber>
          </div>
        </div>

        <div v-else class="imgs-field">
          <div class="imgs-preset-row">
            <NButton
              v-for="p in pxPresets"
              :key="p.value"
              size="small"
              secondary
              :type="isPxPresetActive(p.value) ? 'primary' : 'default'"
              @click="applyPxPreset(p.value)"
            >{{ p.label }}</NButton>
            <NButton size="small" secondary :type="isNatural ? 'primary' : 'default'" @click="isNatural = true">原图</NButton>
          </div>
          <div class="imgs-slider-row">
            <NSlider
              :value="pxVal"
              :min="40"
              :max="1600"
              :step="10"
              style="flex: 1"
              @update:value="(v: number) => { pxVal = v; isNatural = false }"
            />
            <NInputNumber
              :value="pxVal"
              :min="40"
              :max="2400"
              :step="20"
              size="small"
              style="width: 112px"
              @update:value="(v: number | null) => { if (v != null) { pxVal = v; isNatural = false } }"
            >
              <template #suffix>px</template>
            </NInputNumber>
          </div>
        </div>
      </template>
      <NEmpty v-else description="未找到图片" style="padding: 20px 0" />

      <template #footer>
        <div style="display:flex; justify-content:flex-end; gap:8px">
          <NButton size="small" @click="imgModalShow = false">取消</NButton>
          <NButton size="small" type="primary" :disabled="!currentImg" @click="confirmImgSize">确定</NButton>
        </div>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.md-wrap { position: relative; width: 100%; }
/* 编辑器处于分屏预览、窄弹窗等窄容器时，工具栏自动换行，保证所有按钮都可见 */
.md-wrap :deep(.md-editor-toolbar-wrapper) { overflow-x: visible; }
.md-wrap :deep(.md-editor-toolbar) { flex-wrap: wrap; row-gap: 2px; }
.md-wrap :deep(.md-editor-toolbar-left),
.md-wrap :deep(.md-editor-toolbar-right) { flex-wrap: wrap; row-gap: 2px; }
.md-wrap :deep(.md-editor-dark) { --md-bk-color: var(--paper-card); --md-color: var(--ink-primary); }
.md-wrap :deep(.default-theme) { --md-color: var(--ink-primary); --md-bk-color: var(--paper-card); }
.img-size-tb-trigger { display: inline-flex; align-items: center; justify-content: center; }
.imgs-field { margin-bottom: 12px; }
.imgs-label { font-size: 12px; color: var(--ink-secondary); margin-bottom: 6px; }
.imgs-preview-box { background: var(--img-paper); border: 1px solid var(--border-soft); border-radius: 8px; padding: 12px; text-align: center; margin-bottom: 14px; }
.imgs-preview-box img { display: inline-block; height: auto; object-fit: contain; border-radius: 4px; transition: width .15s ease; }
.imgs-preview-tip { margin-top: 8px; font-size: 12px; color: #666; }
.imgs-preset-row { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 12px; }
.imgs-slider-row { display: flex; align-items: center; gap: 14px; }
</style>
