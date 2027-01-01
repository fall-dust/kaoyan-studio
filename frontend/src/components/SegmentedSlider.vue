<script setup lang="ts" generic="T extends string | number | boolean | null">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch, type FunctionalComponent, type VNodeChild } from 'vue'

/** 分段控件项：value 用于 v-model，label 为显示文案（支持 VNode，如科目「名称 + 灰色代码」） */
type SegItem = {
  value: T
  label: string | VNodeChild
  title?: string
  disabled?: boolean
}

/** 字符串或 VNode 标签统一渲染：函数式组件，避免模板插值把 VNode 转成 [object Object] */
const SegLabel: FunctionalComponent<{ label: string | VNodeChild }> = (props) => props.label

const props = withDefaults(defineProps<{
  items: SegItem[]
  modelValue: T
  size?: 'small' | 'medium'
  /** 占满父容器（宽度 100%，各段均分） */
  block?: boolean
  /** 整组禁用 */
  disabled?: boolean
}>(), { size: 'small', block: false, disabled: false })

const emit = defineEmits<{ (e: 'update:modelValue', v: T): void }>()

const root = ref<HTMLElement | null>(null)
const thumb = reactive({ x: 0, w: 0, ready: false })
let ro: ResizeObserver | null = null

const activeValue = computed(() => String(props.modelValue))
const labelKey = computed(() => props.items.map(i => String(i.value)).join('|'))

/** 按当前选中项的真实位置与宽度放置滑块（支持各段文案长度不同的场景） */
function measure() {
  const el = root.value?.querySelector<HTMLElement>(`.seg-item[data-value="${CSS.escape(activeValue.value)}"]`)
  // 无选中项（如允许暂不选择的场景）时隐藏滑块，避免停留在上一次位置造成误导
  if (!el) { thumb.ready = false; return }
  thumb.x = el.offsetLeft
  thumb.w = el.offsetWidth
  thumb.ready = true
}

function onPick(it: SegItem) {
  if (props.disabled || it.disabled || it.value === props.modelValue) return
  emit('update:modelValue', it.value)
}

onMounted(() => {
  measure()
  // 文案/字号变化（如首刷封存后标签变短）时重新测量
  document.fonts?.ready.then(() => measure()).catch(() => {})
  ro = new ResizeObserver(() => measure())
  if (root.value) ro.observe(root.value)
  window.addEventListener('resize', measure)
})

onBeforeUnmount(() => {
  ro?.disconnect()
  window.removeEventListener('resize', measure)
})

watch([() => props.modelValue, labelKey, () => props.items], () => nextTick(measure))
</script>

<template>
  <div ref="root" class="seg" :class="[`seg--${size}`, { 'seg--block': block }]" role="tablist">
    <span
      class="seg-thumb"
      :class="{ 'is-ready': thumb.ready }"
      :style="{ width: `${thumb.w}px`, transform: `translateX(${thumb.x}px)` }"
      aria-hidden="true"
    />
    <button
      v-for="it in items"
      :key="String(it.value)"
      type="button"
      role="tab"
      :data-value="it.value"
      :title="it.title"
      :disabled="disabled || it.disabled"
      :aria-selected="it.value === modelValue"
      :class="['seg-item', { 'is-active': it.value === modelValue, 'is-disabled': disabled || it.disabled }]"
      @click="onPick(it)"
    >
      <SegLabel :label="it.label" />
    </button>
  </div>
</template>

<style scoped>
.seg {
  position: relative;
  display: inline-flex;
  align-items: stretch;
  padding: 3px;
  border-radius: 999px;
  background: var(--paper-bg-soft);
  /* 用内阴影描边代替 border，避免 border 让滑块的定位基准偏移 1px */
  box-shadow: inset 0 0 0 1px var(--border-soft), inset 0 1px 2px rgba(34, 50, 45, 0.05);
  isolation: isolate;
}
.seg--block { display: flex; width: 100%; }

.seg-thumb {
  position: absolute;
  top: 3px;
  bottom: 3px;
  left: 0;
  z-index: 0;
  border-radius: 999px;
  background: var(--paper-card);
  box-shadow: 0 1px 2px rgba(34, 50, 45, 0.12), 0 0 0 1px var(--border-soft);
  opacity: 0;
  transition: transform 0.32s cubic-bezier(0.22, 0.61, 0.36, 1), width 0.32s cubic-bezier(0.22, 0.61, 0.36, 1);
}
.seg-thumb.is-ready { opacity: 1; }
/* 首次测量前不播放动画，避免首屏从左侧滑入 */
.seg-thumb:not(.is-ready) { transition: none; }

.seg-item {
  position: relative;
  z-index: 1;
  appearance: none;
  border: 0;
  background: transparent;
  border-radius: 999px;
  padding: 5px 14px;
  font-family: inherit;
  font-size: 12.5px;
  font-weight: 500;
  line-height: 1.35;
  color: var(--ink-secondary);
  white-space: nowrap;
  cursor: pointer;
  transition: color 0.18s ease;
}
.seg--medium .seg-item { padding: 7px 18px; font-size: 13.5px; }
.seg--block .seg-item { flex: 1 1 0; min-width: 0; overflow: hidden; text-overflow: ellipsis; text-align: center; }

.seg-item:hover { color: var(--ink-primary); }
.seg-item.is-active { color: var(--ink-primary); font-weight: 600; }
.seg-item.is-disabled { color: var(--ink-muted); cursor: not-allowed; }
.seg-item:focus { outline: none; }
.seg-item:focus-visible { outline: 2px solid var(--brand-border); outline-offset: 1px; }
</style>
