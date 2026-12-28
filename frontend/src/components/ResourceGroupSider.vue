<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { NButton, NCheckbox, NDropdown, NInput, NSpin, useMessage } from 'naive-ui'
import AppIcon from '@/components/AppIcon.vue'
import SortModeSelect from '@/components/SortModeSelect.vue'
import { sortByMode, pickSortOptions } from '@/utils/sortItems'
import { useSortMode } from '@/composables/useSortMode'
import { useAuthStore } from '@/stores/auth'

/**
 * 全局统一的「自定义分类（studio_bank_group）→ 资源容器」两级左侧栏。
 * 题库管理等模块共用同一套交互、拖拽、排序与未分类兜底。
 */
const props = withDefaults(defineProps<{
  groups: any[]
  items: any[]
  selectedId?: number | string | null
  allLabel?: string
  allActive?: boolean
  allCount?: number | null
  itemLabel?: string
  itemCountText?: (it: any) => string
  hideEmptyGroups?: boolean
  loading?: boolean
  storageKey?: string
  canEditGroupFn?: (g: any) => boolean
  canEditItemFn?: (it: any) => boolean
  lockItemFn?: (it: any) => boolean
  groupDeleteLabel?: string
  itemEditLabel?: string
  itemDeleteLabel?: string
}>(), {
  selectedId: null,
  allLabel: '',
  allActive: false,
  allCount: null,
  itemLabel: '资源',
  itemCountText: undefined,
  hideEmptyGroups: false,
  loading: false,
  storageKey: 'common',
  canEditGroupFn: undefined,
  canEditItemFn: undefined,
  lockItemFn: undefined,
  groupDeleteLabel: '解散此分类（资源移入未分类，可回撤）',
  itemEditLabel: '重命名 / 移到其它分类',
  itemDeleteLabel: '删除（危险·可回撤）',
})

const emit = defineEmits<{
  (e: 'select', item: any): void
  (e: 'selectAll'): void
  (e: 'newGroup'): void
  (e: 'editGroup', group: any): void
  (e: 'deleteGroup', group: any): void
  (e: 'editItem', item: any): void
  (e: 'deleteItem', item: any): void
  (e: 'commitStructure', groupsPayload: any[], itemsPayload: any[]): void
}>()

const message = useMessage()
const auth = useAuthStore()
const canWriteSystem = computed(() => auth.hasPerm('content:write'))

const kw = ref('')
const showEmptyGroups = ref(false)
const collapsedMap = ref<Partial<Record<number | 'ungrouped', boolean>>>({})
const groupSort = useSortMode(`${props.storageKey}.groups`, 'manual')
const itemSort = useSortMode(`${props.storageKey}.items`, 'manual')

const groupSortOptions = pickSortOptions(
  ['manual', '自定义顺序（可拖拽）'],
  ['name-asc', '拼音 A → Z'], ['name-desc', '拼音 Z → A'],
  ['created-desc', '创建时间（新 → 旧）'], ['created-asc', '创建时间（旧 → 新）'],
  ['updated-desc', '最近更新'], ['count-desc', `${props.itemLabel}数（多 → 少）`],
)
const itemSortOptions = pickSortOptions(
  ['manual', '自定义顺序（可拖拽）'],
  ['name-asc', '拼音 A → Z'], ['name-desc', '拼音 Z → A'],
  ['created-desc', '创建时间（新 → 旧）'], ['created-asc', '创建时间（旧 → 新）'],
  ['updated-desc', '最近更新'], ['count-desc', '数量（多 → 少）'],
)

function canEditGroup(g: any) { return props.canEditGroupFn ? props.canEditGroupFn(g) : (!!g && (g.scopeType === 'USER' || canWriteSystem.value)) }
function canEditItem(it: any) { return props.canEditItemFn ? props.canEditItemFn(it) : true }
function isLockedItem(it: any) { return props.lockItemFn ? props.lockItemFn(it) : false }
function countOfItem(it: any) {
  if (props.itemCountText) {
    const m = /(-?\d+)/.exec(props.itemCountText(it))
    return m ? Number(m[1]) : 0
  }
  return Number(it.itemCount ?? it.noteCount ?? it.questionCount ?? 0)
}
function countLabel(it: any) {
  return props.itemCountText ? props.itemCountText(it) : `${it.itemCount ?? it.noteCount ?? it.questionCount ?? 0}`
}

function inGroup(gid: number | null) {
  return props.items.filter(it => {
    const ig = it.groupId != null ? Number(it.groupId) : null
    return gid == null ? (!ig || !props.groups.some(g => Number(g.id) === ig)) : ig === gid
  })
}

const sortedGroups = computed(() => sortByMode(props.groups, groupSort.value, {
  countOf: g => inGroup(Number(g.id)).length,
}))

const sections = computed(() => {
  const kwLower = kw.value.trim().toLowerCase()
  const list = sortedGroups.value.map(g => {
    const listIn = inGroup(Number(g.id))
    const filtered = listIn.filter(b => !kwLower || b.name.toLowerCase().includes(kwLower))
    const sorted = sortByMode(filtered, itemSort.value, { countOf: countOfItem })
    return { key: Number(g.id), group: g, title: g.name, color: g.color || '#224d48', banks: sorted, allCount: listIn.length }
  })
  const unList = inGroup(null)
  list.push({
    key: -1 as any, group: null, title: '未分类', color: '#8a9691',
    banks: sortByMode(unList.filter(b => !kwLower || b.name.toLowerCase().includes(kwLower)), itemSort.value, { countOf: countOfItem }),
    allCount: unList.length,
  })
  return list.filter(s => {
    if (kwLower && s.banks.length === 0) return false
    if (props.hideEmptyGroups && !showEmptyGroups.value && s.group && s.banks.length === 0) return false
    return true
  })
})

function isCollapsed(sec: any): boolean {
  return sec.group ? (collapsedMap.value[sec.key] ?? !!sec.group.collapsed) : !!collapsedMap.value.ungrouped
}
function persistCollapsed(sec: any, next: boolean) {
  if (sec.group) {
    import('@/api').then(({ bankApi }) => {
      bankApi.updateGroup(sec.group.id, { name: sec.group.name, color: sec.group.color, collapsed: next }).catch(() => {})
    })
  }
}
function toggleCollapsed(sec: any) {
  if (!sec.group) { collapsedMap.value.ungrouped = !collapsedMap.value.ungrouped; return }
  const cur = collapsedMap.value[sec.key] ?? !!sec.group.collapsed
  collapsedMap.value[sec.key] = !cur
  persistCollapsed(sec, !cur)
}
function expandSection(sec: any) {
  if (!sec.group) { collapsedMap.value.ungrouped = false; return }
  if (isCollapsed(sec)) {
    collapsedMap.value[sec.key] = false
    persistCollapsed(sec, false)
  }
}

// ================= 拖拽：分类调序 + 资源换分类/调序（Pointer 事件实现） =================
const sideDrag = ref<{ type: 'group' | 'item'; id: number } | null>(null)
const sideOver = ref<{ type: 'group' | 'item' | 'section'; id: number | string; after: boolean } | null>(null)

interface PressState {
  type: 'group' | 'item'
  id: number
  pointerId: number
  startX: number
  startY: number
  active: boolean
  el: HTMLElement
}
let pressState: PressState | null = null
const DRAG_THRESHOLD = 5

let dwellTimer: ReturnType<typeof setTimeout> | null = null
let dwellKey: number | string | null = null
function clearDwellTimer() {
  if (dwellTimer != null) { clearTimeout(dwellTimer); dwellTimer = null }
  dwellKey = null
}

function resetSideDrag() {
  sideDrag.value = null
  sideOver.value = null
  clearDwellTimer()
  stopEdgeScroll()
}

function cancelPress() {
  if (pressState) {
    try { pressState.el.releasePointerCapture?.(pressState.pointerId) } catch { /* ignore */ }
    pressState = null
  }
  document.body.classList.remove('rg-dragging')
}

let suppressClickOnce = false
function swallowNextClick(e: MouseEvent) {
  if (!suppressClickOnce) return
  suppressClickOnce = false
  e.stopPropagation()
  e.preventDefault()
}

function onWindowKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape' && (pressState?.active || sideDrag.value)) {
    cancelPress()
    resetSideDrag()
    // 取消后松手浏览器仍会补发一次 click，吞掉它，避免误触发展开/选中
    suppressClickOnce = true
    setTimeout(() => { suppressClickOnce = false }, 300)
  }
}

function canDragGroup(sec: any) {
  return !!sec.group && canEditGroup(sec.group)
}
function canDragItem(it: any) {
  return canEditItem(it)
}

function beginPress(e: PointerEvent, type: 'group' | 'item', id: number, allowed: boolean) {
  if (e.button !== 0 || !allowed) return
  const t = e.target as HTMLElement | null
  if (t?.closest?.('button, .bank-op, input, textarea, select, a')) return
  const el = e.currentTarget as HTMLElement | null
  if (!el) return
  cancelPress()
  pressState = { type, id, pointerId: e.pointerId, startX: e.clientX, startY: e.clientY, active: false, el }
  try { el.setPointerCapture(e.pointerId) } catch { /* ignore */ }
}
function onGroupPointerDown(e: PointerEvent, sec: any) {
  beginPress(e, 'group', Number(sec.group?.id), canDragGroup(sec))
}
function onItemPointerDown(e: PointerEvent, sec: any, b: any) {
  beginPress(e, 'item', Number(b.id), canDragItem(b))
}

/** 指针悬停在折叠分组头上一段时间自动展开，方便拖到组内具体位置 */
function scheduleDwellExpand(sec: any) {
  if (!sec.group || !isCollapsed(sec)) { clearDwellTimer(); return }
  if (dwellKey === sec.key) return
  clearDwellTimer()
  dwellKey = sec.key
  dwellTimer = setTimeout(() => {
    expandSection(sec)
    clearDwellTimer()
  }, 650)
}

function secByKey(key: string | undefined | null) {
  if (!key) return null
  return sections.value.find(s => String(s.key) === String(key)) || null
}

/** 根据指针坐标解析当前悬停的投放目标并更新落点高亮 */
function updateDropTargetFromPoint(x: number, y: number) {
  const p = pressState
  const el = document.elementFromPoint(x, y) as HTMLElement | null
  if (!p || !el) { sideOver.value = null; return }

  const head = el.closest('.group-head') as HTMLElement | null
  if (head) {
    const block = head.closest('.group-block') as HTMLElement | null
    const sec = secByKey(block?.dataset.secKey)
    if (sec) {
      if (p.type === 'group') {
        if (sec.group && Number(sec.group.id) !== p.id) {
          clearDwellTimer()
          const r = head.getBoundingClientRect()
          sideOver.value = { type: 'group', id: Number(sec.group.id), after: y >= r.top + r.height / 2 }
        } else sideOver.value = null
      } else {
        sideOver.value = { type: 'section', id: sec.key, after: true }
        scheduleDwellExpand(sec)
      }
      return
    }
  }

  const bi = el.closest('.bank-item[data-bid]') as HTMLElement | null
  if (bi) {
    const block = bi.closest('.group-block') as HTMLElement | null
    const sec = secByKey(block?.dataset.secKey)
    const bid = Number(bi.dataset.bid)
    if (p.type === 'item') {
      clearDwellTimer()
      if (bid !== p.id) {
        const r = bi.getBoundingClientRect()
        sideOver.value = { type: 'item', id: bid, after: y >= r.top + r.height / 2 }
      } else sideOver.value = null
    } else if (sec?.group && Number(sec.group.id) !== p.id) {
      clearDwellTimer()
      sideOver.value = { type: 'group', id: Number(sec.group.id), after: true }
    }
    return
  }

  const block = el.closest('.group-block') as HTMLElement | null
  if (block) {
    const sec = secByKey(block.dataset.secKey)
    if (sec) {
      if (p.type === 'group') {
        if (sec.group && Number(sec.group.id) !== p.id) {
          clearDwellTimer()
          sideOver.value = { type: 'group', id: Number(sec.group.id), after: true }
        } else sideOver.value = null
      } else {
        sideOver.value = { type: 'section', id: sec.key, after: true }
        scheduleDwellExpand(sec)
      }
      return
    }
  }
  sideOver.value = null
}

/** 指针停在侧栏上/下边缘时自动持续滚动（浏览器原生不会滚动内部 overflow 容器） */
const sideScrollEl = ref<HTMLElement | null>(null)
let edgeScrollTimer: ReturnType<typeof setInterval> | null = null
let lastPointerX = 0
let lastPointerY = 0
function stopEdgeScroll() {
  if (edgeScrollTimer != null) { clearInterval(edgeScrollTimer); edgeScrollTimer = null }
}
function onScrollAutoScroll(clientY: number) {
  if (!sideDrag.value || !sideScrollEl.value) { stopEdgeScroll(); return }
  const r = sideScrollEl.value.getBoundingClientRect()
  const edge = 48
  const dir = clientY < r.top + edge ? -1 : clientY > r.bottom - edge ? 1 : 0
  if (dir === 0) { stopEdgeScroll(); return }
  if (edgeScrollTimer == null) {
    edgeScrollTimer = setInterval(() => {
      if (!sideDrag.value || !sideScrollEl.value) { stopEdgeScroll(); return }
      const el = sideScrollEl.value
      const rr = el.getBoundingClientRect()
      if (lastPointerY >= rr.top + edge && lastPointerY <= rr.bottom - edge) { stopEdgeScroll(); return }
      const curDir = lastPointerY < rr.top + edge ? -1 : 1
      const before = el.scrollTop
      el.scrollTop = curDir < 0 ? Math.max(0, before - 10) : Math.min(el.scrollHeight - el.clientHeight, before + 10)
      if (el.scrollTop !== before) updateDropTargetFromPoint(lastPointerX, lastPointerY)
      if (el.scrollTop <= 0 || el.scrollTop >= el.scrollHeight - el.clientHeight) stopEdgeScroll()
    }, 30)
  }
}

function onDragPointerMove(e: PointerEvent) {
  const p = pressState
  if (!p || e.pointerId !== p.pointerId) return
  if (!p.active) {
    if (Math.hypot(e.clientX - p.startX, e.clientY - p.startY) < DRAG_THRESHOLD) return
    p.active = true
    sideDrag.value = { type: p.type, id: p.id }
    if (p.type === 'group' && groupSort.value !== 'manual') groupSort.value = 'manual'
    document.body.classList.add('rg-dragging')
    try { window.getSelection()?.removeAllRanges() } catch { /* ignore */ }
  }
  lastPointerX = e.clientX
  lastPointerY = e.clientY
  updateDropTargetFromPoint(e.clientX, e.clientY)
  onScrollAutoScroll(e.clientY)
}

function onDragPointerUp(e: PointerEvent) {
  const p = pressState
  if (!p || e.pointerId !== p.pointerId) return
  const wasActive = p.active
  const ptype = p.type
  cancelPress()
  if (!wasActive) { resetSideDrag(); return }
  suppressClickOnce = true
  setTimeout(() => { suppressClickOnce = false }, 0)
  const info = sideOver.value
  if (ptype === 'group') {
    if (info && info.type === 'group') {
      const sec = sections.value.find(s => s.group && Number(s.group.id) === Number(info.id))
      if (sec) { dropGroupHeader(sec); return }
    }
  } else if (info) {
    if (info.type === 'item') {
      const sec = sections.value.find(s => s.banks.some(b => Number(b.id) === Number(info.id)))
      const tgt = sec?.banks.find(b => Number(b.id) === Number(info.id))
      if (sec && tgt) { dropItem(sec, tgt); return }
    }
    if (info.type === 'section') {
      const sec = secByKey(String(info.id))
      if (sec) { dropItemIntoSection(sec, null, false); return }
    }
  }
  resetSideDrag()
}

onMounted(() => {
  window.addEventListener('keydown', onWindowKeydown, true)
  window.addEventListener('click', swallowNextClick, true)
  window.addEventListener('pointermove', onDragPointerMove)
  window.addEventListener('pointerup', onDragPointerUp)
  window.addEventListener('pointercancel', onDragPointerUp)
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown, true)
  window.removeEventListener('click', swallowNextClick, true)
  window.removeEventListener('pointermove', onDragPointerMove)
  window.removeEventListener('pointerup', onDragPointerUp)
  window.removeEventListener('pointercancel', onDragPointerUp)
  cancelPress()
  clearDwellTimer()
  stopEdgeScroll()
})
async function dropGroupHeader(sec: any) {
  const d = sideDrag.value
  const info = sideOver.value
  if (!d || d.type !== 'group' || !sec.group) { resetSideDrag(); return }
  const targetId = Number(sec.group.id)
  const after = !!(info && info.type === 'group' && Number(info.id) === targetId && info.after)
  if (d.id === targetId) { resetSideDrag(); return }

  const realGroups = props.groups.slice().sort((a, b) => Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id))
  const from = realGroups.findIndex(g => Number(g.id) === d.id)
  if (from < 0) { resetSideDrag(); return }
  const arr = realGroups.slice()
  const [moved] = arr.splice(from, 1)
  const targetIdx = arr.findIndex(g => Number(g.id) === targetId)
  if (targetIdx < 0) { resetSideDrag(); return }
  arr.splice(targetIdx + (after ? 1 : 0), 0, moved)

  const beforeIds = realGroups.map(g => Number(g.id)).join(',')
  const afterIds = arr.map(g => Number(g.id)).join(',')
  if (beforeIds === afterIds) { resetSideDrag(); return }

  const gp = arr.map((g, i) => ({ id: Number(g.id), sortOrder: (i + 1) * 10 }))
  resetSideDrag()
  emit('commitStructure', gp, [])
}

async function dropItem(sec: any, targetItem: any) {
  const d = sideDrag.value
  if (!d || d.type !== 'item' || d.id === Number(targetItem.id)) { resetSideDrag(); return }
  const info = sideOver.value
  const after = !!(info && info.type === 'item' && Number(info.id) === Number(targetItem.id) && info.after)
  await dropItemIntoSection(sec, Number(targetItem.id), after)
}

async function dropItemIntoSection(sec: any, refItemId: number | null, afterRef: boolean) {
  const d = sideDrag.value
  if (!d || d.type !== 'item') { resetSideDrag(); return }
  const dragged = props.items.find(b => Number(b.id) === d.id)
  if (!dragged || !canEditItem(dragged)) { resetSideDrag(); return }
  const targetGid: number | null = sec.group ? Number(sec.group.id) : null
  const secGroupObj = sec.group || null
  if (secGroupObj && !canEditGroup(secGroupObj)) { message.warning('目标分类为公共只读分类'); resetSideDrag(); return }

  const oldGid = dragged.groupId != null ? Number(dragged.groupId) : null
  const sameGroup = oldGid === targetGid
  const targetList = inGroup(targetGid).filter(b => Number(b.id) !== d.id)
  let insertAt = targetList.length
  if (refItemId != null) {
    const idx = targetList.findIndex(b => Number(b.id) === refItemId)
    if (idx >= 0) insertAt = afterRef ? idx + 1 : idx
  }
  targetList.splice(insertAt, 0, dragged)
  const payloadItems: any[] = targetList.map((b, i) => ({ id: Number(b.id), groupId: targetGid, sortOrder: (i + 1) * 10 }))

  if (!sameGroup) {
    const oldSibs = props.items.filter(b => Number(b.id) !== d.id && (oldGid == null ? (!b.groupId || !props.groups.some(g => g.id === b.groupId)) : Number(b.groupId) === oldGid))
    oldSibs.forEach((b, i) => payloadItems.push({ id: Number(b.id), groupId: oldGid, sortOrder: (i + 1) * 10 }))
  }

  // 非自定义顺序下按相对行落点排序后，自动切回自定义顺序，避免刚拖好的位置被拼音/时间排序弹回
  let switchedSort = false
  if (refItemId != null && itemSort.value !== 'manual') {
    itemSort.value = 'manual'
    switchedSort = true
  }
  resetSideDrag()
  emit('commitStructure', [], payloadItems)
  if (switchedSort) {
    message.info('已切换为「自定义顺序」以保留拖拽位置')
  } else if (!sameGroup) {
    message.success(`${props.itemLabel}已移入「${sec.title}」`)
  }
}
</script>

<template>
  <aside class="rg-sider paper-card">
    <div class="side-toolbar">
      <NInput v-model:value="kw" size="small" placeholder="搜索分类名称…" clearable>
        <template #prefix><AppIcon name="Search" :size="13" /></template>
      </NInput>
      <div class="side-sort-rows">
        <SortModeSelect v-model="groupSort" label="分类" :options="groupSortOptions" width="flex" size="tiny" class="side-sort-flex" />
        <SortModeSelect v-model="itemSort" :label="itemLabel" :options="itemSortOptions" width="flex" size="tiny" class="side-sort-flex" />
      </div>
      <div v-if="hideEmptyGroups" class="side-show-empty">
        <NCheckbox :checked="showEmptyGroups" size="small" @update:checked="v => (showEmptyGroups = v)">显示空分类</NCheckbox>
        <slot name="toolbar-extra" />
      </div>
    </div>

    <div v-if="allLabel" class="side-all-wrap">
      <div class="bank-item all-entry" :class="{ active: allActive }" @click="emit('selectAll')">
        <AppIcon name="Bookmark" :size="14" style="color:var(--brand)" />
        <div class="bank-item-main">
          <div class="bank-item-name">{{ allLabel }}</div>
        </div>
        <span v-if="allCount !== null && allCount !== undefined" class="bank-q-cnt">{{ allCount }}</span>
      </div>
      <slot name="belowAll" />
    </div>

    <NSpin :show="loading" class="side-spin">
      <div ref="sideScrollEl" class="side-scroll">
        <div
          v-for="sec in sections" :key="sec.key" class="group-block"
          :data-sec-key="String(sec.key)"
          :class="{
            'group-drop-before': sideOver && sideOver.type === 'group' && Number(sideOver.id) === Number(sec.group?.id) && !sideOver.after,
            'group-drop-after': sideOver && sideOver.type === 'group' && Number(sideOver.id) === Number(sec.group?.id) && sideOver.after,
            'section-drop-over': sideOver && sideOver.type === 'section' && sideOver.id === sec.key,
            'is-dragging-source': sideDrag && sideDrag.type === 'group' && sec.group && sideDrag.id === Number(sec.group.id),
          }"
        >
          <div
            class="group-head" :class="{ 'is-plain': !sec.group, 'can-drag': canDragGroup(sec) }"
            :title="canDragGroup(sec) ? '点击展开/收起；按住拖拽可调整分类顺序' : undefined"
            @click="toggleCollapsed(sec)"
            @pointerdown="onGroupPointerDown($event, sec)"
          >
            <span
              v-if="canDragGroup(sec)"
              class="side-grip" title="按住拖拽调整分类顺序"
            ><AppIcon name="GripVertical" :size="13" /></span>
            <AppIcon :name="isCollapsed(sec) ? 'ChevronRight' : 'ChevronDown'" :size="14" />
            <span class="group-dot" :style="{ background: sec.color }" />
            <span class="group-title">{{ sec.title }}</span>
            <span class="group-cnt">{{ sec.allCount }}</span>
            <NDropdown
              v-if="sec.group && canEditGroup(sec.group)" trigger="click"
              :options="[
                { label: '重命名 / 换颜色', key: 'edit' },
                { label: groupDeleteLabel, key: 'del' },
              ]"
              @select="(k: string) => k === 'edit' ? emit('editGroup', sec.group) : emit('deleteGroup', sec.group)"
            >
              <button class="icon-mini group-more" title="分类操作" @click.stop><AppIcon name="MoreHorizontal" :size="13" /></button>
            </NDropdown>
          </div>

          <template v-if="!isCollapsed(sec)">
            <div
              v-for="b in sec.banks" :key="b.id"
              class="bank-item"
              :data-bid="b.id"
              :class="{
                active: selectedId === b.id,
                'can-drag': canDragItem(b),
                'bank-drop-before': sideOver && sideOver.type === 'item' && Number(sideOver.id) === Number(b.id) && !sideOver.after,
                'bank-drop-after': sideOver && sideOver.type === 'item' && Number(sideOver.id) === Number(b.id) && sideOver.after,
                'is-dragging-source': sideDrag && sideDrag.type === 'item' && sideDrag.id === Number(b.id),
              }"
              :title="canDragItem(b) ? (itemSort === 'manual' ? '点击打开；按住拖拽可调整顺序或拖到其它分类' : '点击打开；拖到目标分类头换分类，拖到其它题库上自动切换为自定义顺序') : undefined"
              @click="emit('select', b)"
              @pointerdown="onItemPointerDown($event, sec, b)"
            >
              <span
                v-if="canDragItem(b)" class="side-grip"
              ><AppIcon name="GripVertical" :size="12" /></span>
              <div class="bank-item-main">
                <div class="bank-item-name">
                  <AppIcon v-if="lockItemFn && lockItemFn(b)" name="Lock" :size="12" class="bank-lock-ic" />
                  {{ b.name }}
                  <slot name="item-title-extra" :item="b" />
                </div>
              </div>
              <span class="bank-q-cnt">{{ countLabel(b) }}</span>
              <NDropdown
                v-if="canEditItem(b)" trigger="click"
                :options="[
                  { label: itemEditLabel, key: 'edit' },
                  ...(lockItemFn && lockItemFn(b) ? [] : [{ label: itemDeleteLabel, key: 'del' }]),
                ]"
                @select="(k: string) => { if (k === 'edit') emit('editItem', b); else if (k === 'del') emit('deleteItem', b) }"
              >
                <NButton size="tiny" quaternary circle class="bank-op" title="操作" @click.stop>
                  <template #icon><AppIcon name="MoreHorizontal" :size="13" /></template>
                </NButton>
              </NDropdown>
            </div>
            <div v-if="!sec.banks.length" class="muted-sm" style="padding:4px 32px">暂无{{ itemLabel }}</div>
          </template>
        </div>
        <div v-if="!sections.length" class="muted-sm" style="padding:18px 16px; text-align:center">没有匹配的分类或{{ itemLabel }}</div>
      </div>
    </NSpin>
  </aside>
</template>

<style scoped>
.rg-sider { position: sticky; top: 4px; height: calc(100vh - 124px); display: flex; flex-direction: column; overflow: hidden; }
.side-spin { flex: 1; min-height: 0; display: flex; flex-direction: column; }
.side-spin :deep(.n-spin-content) { flex: 1; min-height: 0; display: flex; flex-direction: column; overflow: hidden; }
.side-scroll { flex: 1; min-height: 0; overflow-y: auto; padding: 8px; }
.side-toolbar { padding: 12px 12px 8px; border-bottom: 1px solid var(--border-soft); }
.side-sort-rows { margin-top: 8px; display: flex; flex-direction: column; gap: 5px; }
.side-sort-flex { width: 100%; display: flex; }
.side-sort-flex :deep(.n-select) { flex: 1; width: auto !important; }
.side-show-empty { margin-top: 6px; display: flex; align-items: center; justify-content: space-between; }
.side-all-wrap { padding: 8px 8px 2px; border-bottom: 1px dashed var(--border-soft); }
.all-entry { margin-bottom: 6px !important; }
.group-more { opacity: 0; transition: opacity .15s; margin-left: 2px; }
.group-head:hover .group-more { opacity: 1; }
.group-head.is-plain .group-title { color: var(--ink-muted); font-weight: 500; }
.bank-q-cnt { font-size: 11.5px; color: var(--ink-muted); white-space: nowrap; flex-shrink: 0; }
.group-block { margin-bottom: 8px; }
.group-head { display: flex; align-items: center; gap: 6px; padding: 7px 6px; font-size: 12.5px; font-weight: 600; color: var(--ink-primary); cursor: pointer; border-radius: 6px; }
.group-head { touch-action: pan-y; }
.group-head.can-drag { cursor: grab; }
.group-head.can-drag:active { cursor: grabbing; }
.group-head:hover { background: var(--paper-bg-soft); }
.group-dot { width: 8px; height: 8px; border-radius: 50%; flex-shrink: 0; }
.group-title { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.group-cnt { font-size: 11px; color: var(--ink-muted); background: var(--paper-bg-soft); padding: 0 6px; border-radius: 8px; }
.icon-mini { border: none; background: transparent; cursor: pointer; color: var(--ink-muted); padding: 2px; border-radius: 4px; display: inline-flex; }
.icon-mini:hover { color: var(--brand); background: var(--brand-soft); }
.bank-item { display: flex; align-items: center; gap: 8px; padding: 8px 8px; margin: 2px 0; border-radius: 8px; cursor: pointer; border: 1px solid transparent; }
.bank-item { touch-action: pan-y; }
.bank-item.can-drag { cursor: grab; }
.bank-item.can-drag:active { cursor: grabbing; }
.bank-item:hover { background: var(--paper-bg-soft); }
.bank-item.active { background: var(--brand-soft); border-color: var(--brand-border); }
.side-grip { display:inline-flex; align-items:center; color:var(--ink-muted); opacity:.6; flex-shrink:0; padding:2px 1px; border-radius:4px; pointer-events:none; }
.group-head:hover .side-grip, .bank-item:hover .side-grip { opacity:1; color:var(--brand); }
.bank-item.bank-drop-before { box-shadow: 0 -2px 0 var(--brand); }
.bank-item.bank-drop-after { box-shadow: 0 2px 0 var(--brand); }
.group-block.group-drop-before > .group-head { box-shadow: 0 -2px 0 var(--brand); }
.group-block.group-drop-after > .group-head { box-shadow: 0 2px 0 var(--brand); }
.group-block.section-drop-over > .group-head { outline: 1.5px dashed var(--brand); background: var(--brand-soft); outline-offset: -1px; }
.is-dragging-source { opacity: .45; }
.bank-item-main { flex: 1; min-width: 0; }
.bank-item-name { font-size: 13px; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-weight: 500; display: flex; align-items: center; gap: 4px; }
.bank-lock-ic { flex-shrink: 0; color: var(--ink-muted); }
.bank-op { opacity: 0; flex-shrink: 0; }
.bank-item:hover .bank-op, .bank-item.active .bank-op { opacity: 1; }
.muted-sm { font-size: 12px; color: var(--ink-muted); }
:global(body.rg-dragging) { user-select: none !important; -webkit-user-select: none !important; }
:global(body.rg-dragging *) { cursor: grabbing !important; }
</style>
