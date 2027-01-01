<script setup lang="ts">
import { computed } from 'vue'
import { NTag } from 'naive-ui'
import SubjectLabel from '@/components/SubjectLabel.vue'
import { isHexColor, normalizeHexColor, solidTagChipColors } from '@/utils/colorPalette'
import { normalizeSubjectCode, SUBJECT_COLORS, SUBJECT_TAG_TYPES } from '@/utils/subjectScope'

/**
 * 全站统一科目标签渲染：兼容旧语义枚举（info/success/warning/error）与自定义 Hex 颜色。
 * 传 subjectCode 时从字典缓存读取科目颜色，并通过 SubjectLabel 显示「名称 + 灰色小字代码」；
 * 也可直接传 tagType 显示任意科目标签（此时用默认插槽传入文本）。
 */
const props = withDefaults(defineProps<{
  tagType?: string | null
  subjectCode?: string | null
  size?: 'tiny' | 'small' | 'medium'
  bordered?: boolean
}>(), {
  tagType: undefined,
  subjectCode: undefined,
  size: 'small',
  bordered: false,
})

const raw = computed(() => {
  const direct = String(props.tagType ?? '').trim()
  if (direct) return direct
  const code = normalizeSubjectCode(props.subjectCode)
  return SUBJECT_COLORS[code] || SUBJECT_TAG_TYPES[code] || 'info'
})
const isHex = computed(() => isHexColor(raw.value))
const chipColor = computed(() => solidTagChipColors(normalizeHexColor(raw.value)))
const semanticType = computed<'default' | 'info' | 'success' | 'warning' | 'error'>(() =>
  (['default', 'info', 'success', 'warning', 'error'].includes(raw.value) ? raw.value : 'info') as any,
)
const code = computed(() => normalizeSubjectCode(props.subjectCode))
</script>

<template>
  <NTag
    :size="size"
    :bordered="bordered"
    :type="isHex ? undefined : semanticType"
    :color="isHex ? chipColor : undefined"
  >
    <slot>
      <SubjectLabel v-if="code" :code="code" :size="size === 'medium' ? 'medium' : 'tiny'" />
    </slot>
  </NTag>
</template>
