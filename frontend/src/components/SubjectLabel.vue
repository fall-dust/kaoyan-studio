<script setup lang="ts">
import { computed } from 'vue'
import { normalizeSubjectCode, subjectNameOf } from '@/utils/subjectScope'

/**
 * 全站统一的科目展示：主名称（常规字色）+ 科目代码（灰色小字、等宽字体）。
 * - 传 code：名称优先取当前账号科目字典，名称缺失或名称本身等于代码时回落规范名称；
 * - 只传 name（如共享包快照仅有科目名）：原样显示名称，能反查到代码时再补灰色代码；
 * - 名称与代码相同（且没有规范名可回落）时不重复渲染代码，避免「408 408」。
 * 放在 NTag / SegmentedSlider 等带底色或选中态的容器内时，代码自动改用 currentColor 半透明，保证对比度。
 */
const props = withDefaults(defineProps<{
  code?: string | null
  name?: string | null
  size?: 'tiny' | 'small' | 'medium'
}>(), {
  code: undefined,
  name: undefined,
  size: 'small',
})

const code = computed(() => normalizeSubjectCode(props.code))
const displayName = computed(() => {
  const explicit = String(props.name ?? '').trim()
  if (explicit && (!code.value || explicit.toLowerCase() !== code.value.toLowerCase())) return explicit
  return subjectNameOf(code.value)
})
const showCode = computed(() =>
  !!code.value && code.value !== 'all'
  && displayName.value.toLowerCase() !== code.value.toLowerCase(),
)
</script>

<template>
  <span class="subject-label" :class="`subject-label--${size}`">
    <span class="subject-label-name">{{ displayName }}</span>
    <span v-if="showCode" class="subject-label-code">{{ code }}</span>
  </span>
</template>

<style scoped>
.subject-label {
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
  min-width: 0;
  max-width: 100%;
  vertical-align: baseline;
}
.subject-label-name {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.subject-label-code {
  flex: 0 0 auto;
  font-size: 11px;
  line-height: 1.5;
  font-weight: 500;
  letter-spacing: 0.02em;
  font-family: ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, "Liberation Mono", monospace;
  color: var(--ink-muted, #98a2b3);
  opacity: 0.92;
  white-space: nowrap;
}
.subject-label--tiny .subject-label-code { font-size: 10px; }
.subject-label--medium .subject-label-code { font-size: 12px; }
</style>

<!-- 非 scoped：适配 NTag / 分段控件等带底色或选中态的容器，代码随容器文字色降透明度，避免灰字压在彩色底上对比不足 -->
<style>
.n-tag .subject-label-code,
.seg-item .subject-label-code {
  color: inherit;
  opacity: 0.72;
}
</style>
