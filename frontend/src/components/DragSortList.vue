<script setup lang="ts" generic="T extends Record<string, any>">
import { ref, onMounted, onBeforeUnmount } from 'vue'
import AppIcon from '@/components/AppIcon.vue'
import { crossListDrag, clearCrossListDrag } from '@/utils/crossListDrag'

const props = withDefaults(defineProps<{
  items: T[]
  itemKey?: string
  disabled?: boolean
  grid?: boolean
  minItemWidth?: number
  gripPosition?: 'left' | 'right'
  /** 传入同一标识时，允许不同 DragSortList 实例之间互相跨组拖入卡片 */
  transferScope?: string
  /** 当前列表在跨组拖拽中的标识（如分组 key） */
  listId?: string | number | null
}>(), {
  itemKey: 'id',
  disabled: false,
  grid: false,
  minItemWidth: 330,
  gripPosition: 'left',
  transferScope: '',
  listId: null,
})

const emit = defineEmits<{
  (e: 'update:items', val: T[]): void
  (e: 'change', val: T[], meta: { from: number; to: number }): void
  (e: 'cross-drop', val: { item: T; fromListId: string | number | null; toListId: string | number | null; insertBeforeId: string | number | null }): void
}>()

const dragFrom = ref<number | null>(null)
const overInfo = ref<{ index: number; after: boolean } | null>(null)
const wrapRef = ref<HTMLElement | null>(null)

function keyOf(item: T, idx: number): string | number {
  const k = props.itemKey ? item?.[props.itemKey] : undefined
  return k != null ? k : idx
}

function startDrag(e: DragEvent, idx: number, sourceEl?: HTMLElement | null) {
  if (props.disabled) { e.preventDefault(); return }
  // 点在按钮、链接、输入框等交互控件上时不触发卡片拖拽，保证点击/编辑正常
  const t = e.target as HTMLElement | null
  if (t && t.closest('button, a, input, textarea, select, .n-button, .n-input, [contenteditable="true"]')) {
    e.preventDefault()
    return
  }
  dragFrom.value = idx
  overInfo.value = null
  lastDragEventAt = Date.now()
  if (props.transferScope) {
    crossListDrag.scope = props.transferScope
    crossListDrag.fromListId = props.listId
    crossListDrag.item = props.items[idx]
    crossListDrag.movedAt = Date.now()
  }
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = 'move'
    e.dataTransfer.setData('text/plain', String(idx))
    // 用 1x1 透明像素作拖拽影像：避免出现大灰卡跟手残影，以及松手后系统把灰卡飞回旧位的回弹顿感动画
    try {
      const blank = new Image()
      blank.src = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7'
      e.dataTransfer.setDragImage(blank, 0, 0)
    } catch {}
  }
}

function computeAfter(e: DragEvent, el: HTMLElement): boolean {
  const r = el.getBoundingClientRect()
  if (props.grid) return (e.clientX - r.left) >= r.width * 0.5
  return e.clientY >= r.top + r.height / 2
}

function isExternalDrag() {
  return !!(props.transferScope && crossListDrag.scope === props.transferScope && crossListDrag.item && dragFrom.value === null)
}

function keyAt(idx: number): string | number | null {
  const kf = props.itemKey || 'id'
  return idx >= 0 && idx < props.items.length ? (props.items[idx]?.[kf] ?? null) : null
}

function emitExternalDrop(e: DragEvent, insertPos: number) {
  e.preventDefault()
  e.stopPropagation()
  const dragged = crossListDrag.item
  const fromListId = crossListDrag.fromListId
  const insertBeforeId = keyAt(insertPos)
  resetDrag()
  emit('cross-drop', { item: dragged, fromListId, toListId: props.listId, insertBeforeId })
  clearCrossListDrag()
}

function onItemDragOver(e: DragEvent, idx: number) {
  if ((dragFrom.value === null && !isExternalDrag()) || props.disabled) return
  e.preventDefault()
  e.stopPropagation()
  lastDragEventAt = Date.now()
  if (props.transferScope) crossListDrag.movedAt = lastDragEventAt
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'move'
  checkAutoScroll(e.clientY)
  overInfo.value = { index: idx, after: computeAfter(e, e.currentTarget as HTMLElement) }
}

/** 缝隙/空白处按阅读顺序计算应插入的位置索引（插入到第 pos 个位置之前） */
function calcGapInsertIndex(clientX: number, clientY: number): number {
  const root = wrapRef.value
  if (!root) return props.items.length
  const nodes = Array.from(root.querySelectorAll(':scope > .dsl-item')) as HTMLElement[]
  for (let i = 0; i < nodes.length; i++) {
    const r = nodes[i].getBoundingClientRect()
    if (props.grid) {
      // 鼠标在这一行上方，或在同一行内处于该卡左半侧
      if (clientY < r.top - 6) return i
      if (clientY <= r.bottom + 6 && clientX < r.left + r.width * 0.5) return i
    } else {
      if (clientY < r.top + r.height / 2) return i
    }
  }
  return props.items.length
}

function applyMoveToInsertPos(from: number, insertPosRaw: number) {
  let insertPos = insertPosRaw
  if (from < insertPos) insertPos -= 1
  const to = Math.max(0, Math.min(insertPos, props.items.length - 1))
  if (to !== from) {
    const next = props.items.slice()
    const [moved] = next.splice(from, 1)
    next.splice(to, 0, moved)
    emit('update:items', next)
    emit('change', next, { from, to })
  }
}

function finishDropOnItem(e: DragEvent, idx: number) {
  if (dragFrom.value === null) {
    if (isExternalDrag()) {
      const afterExt = overInfo.value && overInfo.value.index === idx ? overInfo.value.after : computeAfter(e, e.currentTarget as HTMLElement)
      emitExternalDrop(e, idx + (afterExt ? 1 : 0))
    }
    return
  }
  e.preventDefault()
  e.stopPropagation()
  const from = dragFrom.value
  const after = overInfo.value && overInfo.value.index === idx ? overInfo.value.after : computeAfter(e, e.currentTarget as HTMLElement)
  // 先清拖拽状态（立即去掉所有拖拽样式），再通知父组件重排持久化
  resetDrag()
  if (from !== null) {
    applyMoveToInsertPos(from, idx + (after ? 1 : 0))
  }
}

function onWrapDragOver(e: DragEvent) {
  if ((dragFrom.value === null && !isExternalDrag()) || props.disabled) return
  e.preventDefault()
  lastDragEventAt = Date.now()
  if (props.transferScope) crossListDrag.movedAt = lastDragEventAt
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'move'
  checkAutoScroll(e.clientY)
  // 不在任何卡片上（缝隙/边缘空白）时，实时算出最近的插入位置并高亮对应卡片左/右竖线
  const t = e.target as HTMLElement | null
  if (!t || !t.closest('.dsl-item')) {
    const pos = calcGapInsertIndex(e.clientX, e.clientY)
    if (pos >= props.items.length) overInfo.value = { index: props.items.length - 1, after: true }
    else overInfo.value = { index: pos, after: false }
  }
}

function onWrapDrop(e: DragEvent) {
  if (dragFrom.value === null) {
    if (isExternalDrag()) emitExternalDrop(e, calcGapInsertIndex(e.clientX, e.clientY))
    return
  }
  e.preventDefault()
  const from = dragFrom.value
  const insertPos = calcGapInsertIndex(e.clientX, e.clientY)
  resetDrag()
  applyMoveToInsertPos(from, insertPos)
}

/* 拖拽靠近窗口上下边缘自动滚动，跨屏长列表也能一把拖到底 */
let scrollRaf: number | null = null
let scrollDir = 0
function checkAutoScroll(clientY: number) {
  const edge = 88
  const h = window.innerHeight || document.documentElement.clientHeight
  if (clientY < edge) scrollDir = -Math.ceil(((edge - clientY) / edge) * 16)
  else if (clientY > h - edge) scrollDir = Math.ceil(((clientY - (h - edge)) / edge) * 16)
  else { stopAutoScroll(); return }
  if (scrollRaf === null) tickScroll()
}
function tickScroll() {
  if (!scrollDir) { scrollRaf = null; return }
  window.scrollBy(0, scrollDir)
  scrollRaf = window.requestAnimationFrame(tickScroll)
}
function stopAutoScroll() {
  scrollDir = 0
  if (scrollRaf !== null) { window.cancelAnimationFrame(scrollRaf); scrollRaf = null }
}

function resetDrag() {
  dragFrom.value = null
  overInfo.value = null
  stopAutoScroll()
}

/* 全局捕获 dragend（在 drop 之后触发）+ dragover 心跳兜底：任何结束方式（松手、Esc取消、拖出窗口、元素移动导致dragend丢失）都瞬间复位，绝不残留状态 */
let lastDragEventAt = 0
let watchdogTimer: number | null = null
onMounted(() => {
  window.addEventListener('dragend', resetDrag, true)
  watchdogTimer = window.setInterval(() => {
    if (dragFrom.value !== null && Date.now() - Math.max(lastDragEventAt, crossListDrag.movedAt) > 550) resetDrag()
  }, 200)
})
onBeforeUnmount(() => {
  stopAutoScroll()
  window.removeEventListener('dragend', resetDrag, true)
  if (watchdogTimer !== null) { window.clearInterval(watchdogTimer); watchdogTimer = null }
})
</script>

<template>
  <div
    ref="wrapRef"
    :class="grid ? 'dsl-wrap dsl-grid' : 'dsl-wrap'"
    :style="grid ? { gridTemplateColumns: `repeat(auto-fill, minmax(${minItemWidth}px, 1fr))` } : undefined"
    @dragover="onWrapDragOver"
    @drop="onWrapDrop"
  >
    <div
      v-for="(item, idx) in items"
      :key="keyOf(item, idx)"
      class="dsl-item"
      :class="{
        'dsl-grid-item': grid,
        'dsl-dragging': dragFrom === idx,
        'dsl-drop-before': overInfo && overInfo.index === idx && !overInfo.after && dragFrom !== idx,
        'dsl-drop-after': overInfo && overInfo.index === idx && overInfo.after && dragFrom !== idx,
      }"
      @dragover="onItemDragOver($event, idx)"
      @drop="finishDropOnItem($event, idx)"
    >
      <span
        v-if="gripPosition === 'left'"
        class="dsl-grip"
        :draggable="!disabled"
        title="按住拖拽调整顺序（也可直接抓卡片空白处拖）"
        @dragstart="startDrag($event, idx, ($event.currentTarget as HTMLElement)?.parentElement)"
        @dragend="resetDrag"
      >
        <AppIcon name="GripVertical" :size="15" />
      </span>
      <div
        class="dsl-content"
        :draggable="!disabled && grid"
        @dragstart="startDrag($event, idx, ($event.currentTarget as HTMLElement)?.parentElement)"
        @dragend="resetDrag"
      >
        <slot :item="item" :index="idx" :items="items" />
      </div>
      <span
        v-if="gripPosition === 'right'"
        class="dsl-grip"
        :draggable="!disabled"
        title="按住拖拽调整顺序（也可直接抓卡片空白处拖）"
        @dragstart="startDrag($event, idx, ($event.currentTarget as HTMLElement)?.parentElement)"
        @dragend="resetDrag"
      >
        <AppIcon name="GripVertical" :size="15" />
      </span>
    </div>
  </div>
</template>

<style scoped>
.dsl-wrap { display: flex; flex-direction: column; gap: 6px; min-height: 24px; }
.dsl-grid { display: grid; align-items: stretch; gap: 18px 20px; }
.dsl-item { position: relative; display: flex; align-items: stretch; gap: 6px; border-radius: 10px; transition: opacity .12s; }
.dsl-grid-item { background: transparent; }
.dsl-content { flex: 1; min-width: 0; cursor: grab; }
.dsl-content:active { cursor: grabbing; }
.dsl-grip {
  display: inline-flex; align-items: center; justify-content: center;
  width: 24px; flex-shrink: 0; color: var(--ink-secondary); opacity: .5;
  cursor: grab; border-radius: 8px; user-select: none;
  border: 1px solid transparent; background: transparent; transition: all .14s;
}
.dsl-grip:hover { opacity: 1; color: var(--brand); background: var(--paper-card, #fff); border-color: var(--brand-border, var(--border-soft)); }
.dsl-grip:active { cursor: grabbing; }
.dsl-item:hover > .dsl-grip { opacity: .9; background: var(--paper-card, #fff); border-color: var(--border-soft); }
/* 被拖源卡不变灰，只给一圈细虚线框标识当前占位，落点由竖线清晰指示 */
.dsl-item { transition: none; }
.dsl-dragging { opacity: 1; outline: 2px dashed var(--brand, #1f5c5a); outline-offset: 2px; }

/* 列表模式：顶部/底部横向插入线 */
.dsl-wrap:not(.dsl-grid) .dsl-drop-before::before,
.dsl-wrap:not(.dsl-grid) .dsl-drop-after::after {
  content: ''; position: absolute; left: 0; right: 0; height: 3px; border-radius: 3px;
  background: var(--brand, #1f5c5a); z-index: 5; pointer-events: none;
}
.dsl-wrap:not(.dsl-grid) .dsl-drop-before::before { top: -4px; }
.dsl-wrap:not(.dsl-grid) .dsl-drop-after::after { bottom: -4px; }

/* 网格模式：左/右竖向插入线，清楚指明插到哪两张卡之间 */
.dsl-grid .dsl-drop-before::before,
.dsl-grid .dsl-drop-after::after {
  content: ''; position: absolute; top: 4px; bottom: 4px; width: 3.5px; border-radius: 4px;
  background: var(--brand, #1f5c5a); z-index: 5; pointer-events: none;
  box-shadow: 0 0 0 2px color-mix(in srgb, var(--brand, #1f5c5a) 18%, transparent);
}
.dsl-grid .dsl-drop-before::before { left: -11px; }
.dsl-grid .dsl-drop-after::after { right: -11px; }
</style>
