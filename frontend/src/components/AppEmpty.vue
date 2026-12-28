<script setup lang="ts">
import { computed } from 'vue'
import { NEmpty } from 'naive-ui'
import { Inbox } from '@lucide/vue'

/**
 * 全站统一空状态组件：替代 Naive UI 默认「托盘带叉」图标，
 * 使用柔色圆章底 + 简洁线框托盘，保留 NEmpty 原有 props、样式透传与 icon/extra/default 插槽覆盖能力。
 */
defineOptions({ inheritAttrs: false })

const props = withDefaults(defineProps<{
  size?: 'tiny' | 'small' | 'medium' | 'large' | 'huge'
  description?: string
}>(), {
  size: 'medium',
})

const iconPx = computed(() => ({ tiny: 14, small: 17, medium: 21, large: 24, huge: 28 }[props.size] || 21))
const boxPx = computed(() => Math.round(iconPx.value * 2.65))
const iconSizePx = computed(() => Math.round(iconPx.value * 1.33))
</script>

<template>
  <NEmpty v-bind="$attrs" :size="size" :description="description" class="app-empty">
    <template v-if="$slots.icon" #icon><slot name="icon" /></template>
    <template v-else #icon>
      <span class="app-empty-badge" :style="{ width: boxPx + 'px', height: boxPx + 'px' }">
        <Inbox :size="iconSizePx" :stroke-width="1.45" />
      </span>
    </template>
    <template v-if="$slots.default" #default><slot name="default" /></template>
    <template v-if="$slots.extra" #extra><slot name="extra" /></template>
  </NEmpty>
</template>

<style scoped>
.app-empty :deep(.n-empty__description) { color: var(--ink-secondary); }
.app-empty-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  color: var(--brand);
  background: radial-gradient(circle at 32% 28%, var(--brand-soft), color-mix(in srgb, var(--brand) 4%, transparent));
  border: 1px solid var(--brand-border);
  box-shadow: 0 2px 8px rgba(0, 0, 0, .03), inset 0 1px 0 rgba(255, 255, 255, .05);
}
.app-empty-badge :deep(svg) { opacity: .86; }
</style>
