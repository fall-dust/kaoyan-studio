<script setup lang="ts">
import { computed } from 'vue'
import { NSelect } from 'naive-ui'
import AppIcon from '@/components/AppIcon.vue'
import { GROUP_SORT_OPTIONS, SORT_MODE_LABELS, type SortOption } from '@/utils/sortItems'

const props = withDefaults(defineProps<{
  modelValue: string
  options?: SortOption[]
  /** 下拉框前的小标签，如「分组排序」「研习卷排序」 */
  label?: string
  width?: number | string
  size?: 'tiny' | 'small' | 'medium'
}>(), {
  options: () => GROUP_SORT_OPTIONS,
  label: '',
  width: 196,
  size: 'small',
})

const emit = defineEmits<{ (e: 'update:modelValue', val: string): void }>()

const activeLabel = computed(() => props.options.find(o => o.value === props.modelValue)?.label || SORT_MODE_LABELS.manual || props.modelValue)
const selectOptions = computed(() => props.options as any[])
const cssWidth = computed(() => {
  if (props.width === 'flex') return undefined
  return typeof props.width === 'number' ? `${props.width}px` : props.width
})
</script>

<template>
  <div class="sort-mode-select" :title="`当前排序：${activeLabel}`">
    <AppIcon name="ArrowUpDown" :size="14" class="sort-mode-ic" />
    <span v-if="label" class="sort-mode-label">{{ label }}</span>
    <NSelect
      :value="modelValue"
      :options="selectOptions"
      :size="size"
      :style="{ width: cssWidth }"
      :consistent-menu-width="false"
      @update:value="(v: string) => emit('update:modelValue', v)"
    />
  </div>
</template>

<style scoped>
.sort-mode-select { display: inline-flex; align-items: center; gap: 6px; min-width: 0; }
.sort-mode-ic { color: var(--ink-muted, #7c8b88); flex-shrink: 0; }
.sort-mode-label { font-size: 12.5px; color: var(--ink-muted, #7c8b88); white-space: nowrap; flex-shrink: 0; }
</style>
