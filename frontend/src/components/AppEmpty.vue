<script setup lang="ts">
import { computed } from 'vue'
import { NEmpty } from 'naive-ui'
import { Inbox } from '@lucide/vue'

/**
 * 全站统一空状态组件：替代 Naive UI 默认「托盘带叉」图标。
 * 视觉由三层构成——柔光圆章 + 外圈虚线细节环 + 缓慢呼吸漂浮的线框图标；
 * 保留 NEmpty 原有 props、样式透传与 icon/extra/default 插槽覆盖能力。
 * 小尺寸（tiny/small）自动收起外环与动效，只留紧凑圆章，避免在窄栏里显得吵闹。
 */
defineOptions({ inheritAttrs: false })

const props = withDefaults(defineProps<{
  size?: 'tiny' | 'small' | 'medium' | 'large' | 'huge'
  description?: string
  /** 可选副提示：补充「为什么空」「下一步能做什么」，比正文更淡一级 */
  hint?: string
}>(), {
  size: 'medium',
})

const iconPx = computed(() => ({ tiny: 14, small: 17, medium: 21, large: 24, huge: 28 }[props.size] || 21))
const boxPx = computed(() => Math.round(iconPx.value * 3.05))
const iconSizePx = computed(() => Math.round(iconPx.value * 1.5))
const dense = computed(() => props.size === 'tiny' || props.size === 'small')
</script>

<template>
  <NEmpty v-bind="$attrs" :size="size" class="app-empty" :class="{ 'is-dense': dense }">
    <template v-if="$slots.icon" #icon><slot name="icon" /></template>
    <template v-else #icon>
      <span class="app-empty-badge" :class="{ 'is-dense': dense }" :style="{ width: boxPx + 'px', height: boxPx + 'px' }">
        <Inbox :size="iconSizePx" :stroke-width="1.5" />
      </span>
    </template>
    <template v-if="$slots.default" #default><slot name="default" /></template>
    <template v-else-if="description" #default>
      <span class="app-empty-desc">{{ description }}</span>
      <span v-if="hint" class="app-empty-hint">{{ hint }}</span>
    </template>
    <template v-if="$slots.extra" #extra><slot name="extra" /></template>
  </NEmpty>
</template>

<style scoped>
.app-empty :deep(.n-empty__icon) {
  /* NEmpty 默认把图标槽高度锁在 --n-icon-size，自绘圆章会溢出并压住文案，这里改为自适应 */
  width: auto;
  height: auto;
  display: flex;
  align-items: center;
  justify-content: center;
}
.app-empty :deep(.n-empty__description) {
  color: var(--ink-secondary);
  font-size: 13.5px;
  line-height: 1.65;
  max-width: 360px;
  margin-top: 10px;
  text-wrap: pretty;
}
.app-empty.is-dense :deep(.n-empty__description) { font-size: 12.5px; margin-top: 8px; }
.app-empty :deep(.n-empty__extra) { margin-top: 14px; }
.app-empty.is-dense :deep(.n-empty__extra) { margin-top: 10px; }

.app-empty-desc { display: block; }
.app-empty-hint {
  display: block;
  margin-top: 5px;
  font-size: 12px;
  color: var(--ink-muted);
  line-height: 1.6;
}

.app-empty-badge {
  position: relative;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  color: color-mix(in srgb, var(--brand) 88%, var(--ink-secondary));
  /* 只用一层极淡柔光承托图标，不做实体按钮感：越像纸面上的插画，越不像被禁用的按钮。
     颜色全部走主题令牌（--nav-accent / --brand-soft / --brand-border），亮暗两套主题自动适配 */
  color: var(--nav-accent);
  background:
    radial-gradient(circle at 50% 44%, var(--brand-soft) 0%, color-mix(in srgb, var(--brand-soft) 45%, transparent) 60%, transparent 78%);
  border: 1px solid color-mix(in srgb, var(--brand-border) 55%, transparent);
  box-shadow: none;
}
/* 外圈虚线细节环：只在中大尺寸出现，给空状态一点「版式感」而不喧宾夺主 */
.app-empty-badge:not(.is-dense)::before {
  content: '';
  position: absolute;
  inset: -9px;
  border-radius: 50%;
  border: 1px dashed var(--brand-border);
  opacity: .9;
  pointer-events: none;
  animation: appEmptySpin 90s linear infinite;
}
.app-empty-badge :deep(svg) { position: relative; z-index: 1; opacity: .95; }

/* 轻微呼吸+漂浮，弱动效；退出动画/减动效偏好下完全静止 */
.app-empty-badge:not(.is-dense) :deep(svg) {
  animation: appEmptyFloat 7s ease-in-out infinite;
}
@keyframes appEmptySpin {
  to { transform: rotate(360deg); }
}
@keyframes appEmptyFloat {
  0%, 100% { transform: translateY(0); }
  50% { transform: translateY(-2px); }
}
@media (prefers-reduced-motion: reduce) {
  .app-empty-badge::before, .app-empty-badge :deep(svg) { animation: none; }
}
</style>
