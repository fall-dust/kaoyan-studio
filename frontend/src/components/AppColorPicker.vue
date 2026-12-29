<script setup lang="ts">
import { computed } from 'vue'
import { NColorPicker } from 'naive-ui'
import { COLOR_SWATCHES } from '@/utils/colorPalette'

/**
 * 全站统一颜色选择器：基于 Naive UI NColorPicker 统一封装。
 * 规范：关闭透明度、统一 Hex 模式与输入、默认附带全站统一预设色板，并始终支持自由调色/输入 Hex。
 */
const props = withDefaults(defineProps<{
  value: string
  size?: 'small' | 'medium'
  block?: boolean
  width?: string
  disabled?: boolean
  swatches?: string[]
}>(), {
  size: 'medium',
  block: false,
  width: undefined,
  disabled: false,
  swatches: undefined,
})

const emit = defineEmits<{
  (e: 'update:value', value: string): void
}>()

const pickerWidth = computed(() => props.block ? '100%' : (props.width || (props.size === 'small' ? '148px' : '180px')))

function onUpdate(v: string) {
  emit('update:value', /^#[0-9a-fA-F]{6}$/.test(v) ? v.toLowerCase() : v)
}
</script>

<template>
  <NColorPicker
    :value="value"
    :size="size"
    :disabled="disabled"
    :show-alpha="false"
    :modes="['hex']"
    :swatches="swatches && swatches.length ? swatches : COLOR_SWATCHES"
    :style="{ width: pickerWidth }"
    @update:value="onUpdate"
  />
</template>
