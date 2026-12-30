<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NButton, NInput, NInputNumber, NSelect, NSpace, NSwitch, NTag, NModal, NForm, NFormItem, NSpin, NDropdown, useMessage,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import AppColorPicker from '@/components/AppColorPicker.vue'
import { viewApi, bankApi } from '@/api'
import { useAppStore } from '@/stores/app'
import DragSortList from '@/components/DragSortList.vue'
import SortModeSelect from '@/components/SortModeSelect.vue'
import { sortByMode, pickSortOptions } from '@/utils/sortItems'
import { useSortMode } from '@/composables/useSortMode'
import { groupBankOptions, bankOptionFilter } from '@/utils/bankOptions'
import MountViewToMenuModal from '@/components/MountViewToMenuModal.vue'
import CopyViewModal from '@/components/CopyViewModal.vue'
import ViewItemsDrawer from '@/components/ViewItemsDrawer.vue'
import AppIcon from '@/components/AppIcon.vue'
import IconPicker from '@/components/IconPicker.vue'
import { useDanger } from '@/composables/useDanger'
import { crossListDrag, clearCrossListDrag } from '@/utils/crossListDrag'

/**
 * 视图管理：所有视图都是同一种「研习卷」（直接渲染题目），视图均为本人私有。
 * 分组是用户自定义的展示层收纳（一级分组 → 研习卷，未分组兜底），不影响菜单挂载、题单与作答数据。
 */
const route = useRoute()
const router = useRouter()
const message = useMessage()
const { dangerConfirm } = useDanger()
const appStore = useAppStore()

function canManageView(v: any) {
  return !!v
}

const loading = ref(false)
const views = ref<any[]>([])
const groups = ref<any[]>([])
const banks = ref<any[]>([])
const bankGroups = ref<any[]>([])
const kw = ref('')
const groupFilter = ref<number | 'ungrouped' | null>(null)
const collapsedMap = ref<Record<number, boolean>>({})

const showModal = ref(false)
const saving = ref(false)
const form = ref<any>({
  id: undefined, name: '', groupId: null as number | null, icon: 'Layers',
  enabled: true, referenceFullScore: null as number | null, initBankIds: [] as number[],
  showStats: true, showFilters: true, density: 'comfortable', questionColumns: 1, defaultBasis: 'first',
})

// 分组编辑弹窗
const showGroupModal = ref(false)
const groupSaving = ref(false)
const groupForm = ref<{ id?: number; name: string; color: string }>({ name: '', color: '#224d48' })


function parseCfg(v: any): any {
  const raw = v?.config ?? v?.configJson
  if (raw && typeof raw === 'object') return raw
  if (typeof raw === 'string') { try { return JSON.parse(raw || '{}') } catch { return {} } }
  return {}
}

const mountMenuShow = ref(false)
const mountMenuPreset = ref<any | null>(null)
const copyModalShow = ref(false)
const copySourceView = ref<any | null>(null)
function openCopyModal(v: any) {
  copySourceView.value = v
  copyModalShow.value = true
}
const itemsDrawerShow = ref(false)
const itemsDrawerView = ref<any | null>(null)

onMounted(loadAll)
watch(() => route.query.edit, (val) => {
  if (!val || loading.value) return
  const v = views.value.find(x => String(x.id) === String(val))
  if (v && canManageView(v)) openEdit(v)
  const q = { ...route.query }
  delete (q as any).edit
  router.replace({ query: q })
})

async function loadAll() {
  loading.value = true
  try {
    const [vs, bs, gs] = await Promise.all([
      viewApi.list(),
      bankApi.list(),
      viewApi.groups().catch(() => []),
    ])
    views.value = vs || []
    banks.value = bs.banks || []
    bankGroups.value = bs.groups || []
    groups.value = gs || []
    const editParam = route.query.edit
    if (editParam) {
      const v = views.value.find(x => String(x.id) === String(editParam))
      if (v && canManageView(v)) openEdit(v)
      const q = { ...route.query }
      delete (q as any).edit
      router.replace({ query: q })
    }
  } finally { loading.value = false }
}

function sortByOrder(list: any[]) {
  return [...list].sort((a, b) => Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id))
}
function sortGroups(list: any[]) {
  return [...list].sort((a, b) => Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id))
}
function groupNameOf(v: any) {
  if (!v.groupId) return '未分组'
  const g = groups.value.find(x => Number(x.id) === Number(v.groupId))
  return g ? g.name : '未分组'
}

const isFiltered = computed(() => !!(kw.value.trim() || groupFilter.value !== null))

function matchView(v: any) {
  const k = kw.value.trim().toLowerCase()
  if (k && !String(v.name || '').toLowerCase().includes(k)) return false
  return true
}
function inGroup(v: any, gid: number | null) {
  if (gid == null) return v.groupId == null || !groups.value.some(g => Number(g.id) === Number(v.groupId))
  return Number(v.groupId) === gid
}

interface ViewSection {
  key: string
  groupId: number | null
  title: string
  color: string
  group: any | null
  views: any[]
  totalCount: number
}

// ================= 多方式排序（自定义 / 拼音首字母 / 时间 / 数量） =================
const groupSortMode = useSortMode('views.groups', 'manual')
const viewSortMode = useSortMode('views.items', 'manual')
const groupSortOptions = pickSortOptions(
  ['manual', '自定义顺序（可拖拽分组）'],
  ['name-asc'], ['name-desc'], ['created-desc'], ['created-asc'], ['updated-desc'],
  ['count-desc', '研习卷数（多 → 少）'],
)
const viewSortOptions = pickSortOptions(
  ['manual', '自定义顺序（可拖拽调序）'],
  ['name-asc'], ['name-desc'], ['created-desc'], ['created-asc'], ['updated-desc'],
  ['count-desc', '题量（多 → 少）'], ['score-desc', '题单满分（高 → 低）'],
)

const sortedGroups = computed(() => sortByMode(groups.value, groupSortMode.value, {
  countOf: g => views.value.filter(v => inGroup(v, Number(g.id))).length,
}))

const sortHintText = computed(() => {
  if (isFiltered.value) return `筛选出 ${views.value.filter(matchView).length} 个匹配研习卷（清空筛选后可拖拽调序/跨组移动）`
  if (groupSortMode.value !== 'manual' || viewSortMode.value !== 'manual') {
    return `共 ${views.value.length} 个研习卷 · ${groups.value.length} 个分组 · 当前为非自定义排序，切回「自定义顺序」即可拖拽调序`
  }
  return `共 ${views.value.length} 个研习卷 · ${groups.value.length} 个分组 · 拖分组手柄调分组顺序，按住卡片可跨组移动或组内调序`
})

const sections = computed<ViewSection[]>(() => {
  const out: ViewSection[] = []
  for (const g of sortedGroups.value) {
    if (groupFilter.value !== null && groupFilter.value !== Number(g.id)) continue
    const all = sortByMode(views.value.filter(v => inGroup(v, Number(g.id))), viewSortMode.value, { scoreKey: 'fullScore' })
    out.push({
      key: `g-${g.id}`, groupId: Number(g.id), title: g.name, color: g.color || '#224d48',
      group: g, views: all.filter(matchView), totalCount: all.length,
    })
  }
  if (groupFilter.value === null || groupFilter.value === 'ungrouped') {
    const allUng = sortByMode(views.value.filter(v => inGroup(v, null)), viewSortMode.value, { scoreKey: 'fullScore' })
    out.push({
      key: 'ungrouped', groupId: null, title: '未分组', color: '#7c8b88',
      group: null, views: allUng.filter(matchView), totalCount: allUng.length,
    })
  }
  // 搜索或指定分组筛选时不展示空区块；默认视图下保留自定义空分组便于继续往里添加
  if (kw.value.trim() || groupFilter.value !== null) return out.filter(s => s.views.length)
  return out.filter(s => s.views.length || s.group)
})

function isGroupCollapsed(sec: ViewSection) {
  if (!sec.group) return false
  const v = collapsedMap.value[sec.groupId!]
  return v !== undefined ? v : !!sec.group.collapsed
}
async function toggleSectionCollapsed(sec: ViewSection) {
  if (!sec.group) return
  const next = !isGroupCollapsed(sec)
  collapsedMap.value[sec.groupId!] = next
  try { await viewApi.updateGroup(Number(sec.group.id), { collapsed: next }) } catch { message.error('折叠状态保存失败') }
}

const filterGroupOptions = computed(() => [
  ...sortedGroups.value.map(g => ({ label: g.name, value: Number(g.id) })),
  { label: '未分组', value: 'ungrouped' as const },
])
const formGroupOptions = computed(() => sortedGroups.value.map(g => ({ label: g.name, value: Number(g.id) })))

function defaultRenderForm() {
  return { showStats: true, showFilters: true, density: 'comfortable', questionColumns: 1, defaultBasis: 'first' }
}

function openCreate(presetGroupId?: number | null) {
  const gid = presetGroupId !== undefined
    ? presetGroupId
    : (typeof groupFilter.value === 'number' ? groupFilter.value : null)
  form.value = {
    id: undefined, name: '', groupId: gid, icon: 'Layers',
    enabled: true, referenceFullScore: null, initBankIds: [], ...defaultRenderForm(),
  }
  showModal.value = true
}
function openEdit(v: any) {
  const cfgObj = parseCfg(v)
  const r = cfgObj.render || {}
  form.value = {
    id: v.id, name: v.name, groupId: v.groupId != null ? Number(v.groupId) : null,
    icon: v.icon || 'Layers', enabled: v.enabled !== false,
    referenceFullScore: cfgObj.referenceFullScore != null ? Number(cfgObj.referenceFullScore) : null,
    initBankIds: [],
    showStats: r.showStats !== false,
    showFilters: r.showFilters !== false,
    density: r.density === 'compact' ? 'compact' : 'comfortable',
    questionColumns: Number(r.questionColumns) === 2 ? 2 : 1,
    defaultBasis: r.defaultBasis === 'latest' ? 'latest' : 'first',
  }
  showModal.value = true
}

async function saveView() {
  if (!form.value.name.trim()) { message.warning('请填写视图名称'); return }
  saving.value = true
  try {
    let cfgObj: any = {}
    const existing = form.value.id ? views.value.find(x => x.id === form.value.id) : null
    if (existing) cfgObj = { ...parseCfg(existing) }
    if (cfgObj.purpose === 'page') delete cfgObj.purpose
    if (form.value.referenceFullScore != null && Number(form.value.referenceFullScore) > 0) cfgObj.referenceFullScore = Number(form.value.referenceFullScore)
    else delete cfgObj.referenceFullScore
    cfgObj.render = {
      ...(cfgObj.render || {}),
      showStats: !!form.value.showStats,
      showFilters: !!form.value.showFilters,
      density: form.value.density === 'compact' ? 'compact' : 'comfortable',
      questionColumns: Number(form.value.questionColumns) === 2 ? 2 : 1,
      defaultBasis: form.value.defaultBasis === 'latest' ? 'latest' : 'first',
    }
    const payload: any = {
      id: form.value.id, name: form.value.name.trim(), groupId: form.value.groupId ?? null,
      icon: form.value.icon || 'Layers',
      renderer: 'mounted', kind: 'VIEW',
      enabled: form.value.enabled, configJson: cfgObj,
    }
    let savedId: number
    if (form.value.id) { await viewApi.update(form.value.id, payload); savedId = Number(form.value.id) }
    else { const created: any = await viewApi.create(payload); savedId = Number(created.id) }

    if (!form.value.id && form.value.initBankIds.length) {
      const r: any = await viewApi.importBanks(savedId, form.value.initBankIds)
      message.success(`研习卷已保存，并从题库导入 ${r?.added ?? 0} 道题到视图题单`)
    } else message.success('研习卷已保存')
    showModal.value = false
    await loadAll()
  } catch (e: any) {
    message.error(e?.message || '保存视图失败')
  } finally { saving.value = false }
}

function deleteView(v: any) {
  dangerConfirm('VIEW_DELETE', { ids: [v.id] }, {
    title: `删除视图「${v.name}」？`,
    onDone: async () => {
      message.success('视图及其菜单入口已删除，可在右上角撤回')
      await appStore.loadNav(true).catch(() => {})
      await loadAll()
    },
  })
}

function openMountToMenu(v: any) {
  mountMenuPreset.value = v
  mountMenuShow.value = true
}
function openItemsDrawer(v: any) {
  itemsDrawerView.value = v
  itemsDrawerShow.value = true
}

// ================= 分组 CRUD 与结构排序 =================
function openGroupModal(g?: any) {
  groupForm.value = g ? { id: Number(g.id), name: g.name, color: g.color || '#224d48' } : { name: '', color: '#224d48' }
  showGroupModal.value = true
}
async function saveGroup() {
  if (!groupForm.value.name.trim()) { message.warning('请填写分组名称'); return }
  groupSaving.value = true
  try {
    if (groupForm.value.id) await viewApi.updateGroup(groupForm.value.id, { name: groupForm.value.name.trim(), color: groupForm.value.color })
    else await viewApi.createGroup({ name: groupForm.value.name.trim(), color: groupForm.value.color, collapsed: false })
    showGroupModal.value = false
    message.success('分组已保存')
    groups.value = await viewApi.groups()
  } catch (e: any) {
    message.error(e?.message || '保存分组失败')
  } finally { groupSaving.value = false }
}

function dissolveGroup(g: any) {
  dangerConfirm('VIEW_GROUP_DELETE', { groupIds: [g.id] }, {
    title: `解散分组「${g.name}」？`,
    onDone: async () => {
      message.success('分组已解散，组内研习卷已回到「未分组」，可在右上角撤回')
      await loadAll()
    },
  })
}

async function moveGroupOrder(g: any, delta: number) {
  groupSortMode.value = 'manual'
  const arr = sortGroups(groups.value)
  const from = arr.findIndex(x => Number(x.id) === Number(g.id))
  const to = from + delta
  if (from < 0 || to < 0 || to >= arr.length) return
  const next = arr.slice()
  const [m] = next.splice(from, 1)
  next.splice(to, 0, m)
  groups.value = next.map((x, i) => ({ ...x, sortOrder: (i + 1) * 10 }))
  try {
    await viewApi.reorderStructure({ groups: groups.value.map(x => ({ id: Number(x.id), sortOrder: Number(x.sortOrder) })) })
  } catch (e: any) {
    message.error(e?.message || '分组排序保存失败')
    await loadAll()
  }
}

// ================= 分组直接拖拽调序（分组头左侧手柄，仅自定义顺序下启用） =================
const groupDragId = ref<number | null>(null)
const groupOver = ref<{ id: number; after: boolean } | null>(null)

function resetViewGroupDrag() {
  groupDragId.value = null
  groupOver.value = null
}
function clearAllDragOverlays() {
  dragOverSecKey.value = null
  resetViewGroupDrag()
}
function onWindowDropOverlayCleanup() {
  // 延时到当前 drop 事件冒泡处理完之后，避免先清掉落点逻辑依赖的 groupOver
  window.setTimeout(clearAllDragOverlays, 0)
}
onMounted(() => {
  window.addEventListener('dragend', clearAllDragOverlays, true)
  window.addEventListener('drop', onWindowDropOverlayCleanup, true)
})
onBeforeUnmount(() => {
  window.removeEventListener('dragend', clearAllDragOverlays, true)
  window.removeEventListener('drop', onWindowDropOverlayCleanup, true)
})

function startViewGroupDrag(e: DragEvent, sec: ViewSection) {
  if (!sec.group || groupSortMode.value !== 'manual' || isFiltered.value) { e.preventDefault(); return }
  e.stopPropagation()
  groupDragId.value = Number(sec.group.id)
  groupOver.value = null
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = 'move'
    e.dataTransfer.setData('text/plain', `view-group:${sec.group.id}`)
  }
}

async function placeGroupById(draggedId: number, targetGid: number, after: boolean) {
  if (draggedId === targetGid) return
  const arr = sortGroups(groups.value)
  const from = arr.findIndex(g => Number(g.id) === draggedId)
  if (from < 0) return
  const next = arr.slice()
  const [moved] = next.splice(from, 1)
  const targetIdx = next.findIndex(g => Number(g.id) === targetGid)
  if (targetIdx < 0) return
  next.splice(targetIdx + (after ? 1 : 0), 0, moved)
  const payload = next.map((x, i) => ({ id: Number(x.id), sortOrder: (i + 1) * 10 }))
  groups.value = next.map((x, i) => ({ ...x, sortOrder: (i + 1) * 10 }))
  try {
    await viewApi.reorderStructure({ groups: payload })
    message.success('分组顺序已保存')
  } catch (e: any) {
    message.error(e?.message || '分组顺序保存失败')
    await loadAll()
  }
}

function groupMenuOptions(sec: ViewSection) {
  const idx = sortGroups(groups.value).findIndex(x => Number(x.id) === Number(sec.groupId))
  const last = sortGroups(groups.value).length - 1
  return [
    { label: '重命名 / 颜色', key: 'edit' },
    { label: '上移分组', key: 'up', disabled: idx <= 0 },
    { label: '下移分组', key: 'down', disabled: idx < 0 || idx >= last },
    { type: 'divider', key: 'd1' },
    { label: '解散分组', key: 'dissolve' },
  ]
}
function onGroupMenuSelect(sec: ViewSection, key: string) {
  if (!sec.group) return
  if (key === 'edit') openGroupModal(sec.group)
  else if (key === 'up') moveGroupOrder(sec.group, -1)
  else if (key === 'down') moveGroupOrder(sec.group, 1)
  else if (key === 'dissolve') dissolveGroup(sec.group)
}

async function onSectionViewsReorder(sec: ViewSection, next: any[]) {
  // 组内调序：重排该组可见项，同时更新本地 sortOrder 与后端 group_id + sort_order
  const visibleIds = new Set(next.map(v => Number(v.id)))
  const allInGroup = sortByOrder(views.value.filter(v => inGroup(v, sec.groupId)))
  let cursor = 0
  const merged = allInGroup.map(v => visibleIds.has(Number(v.id)) ? (next[cursor++] || v) : v)
  const payload = merged.map((v, i) => ({ id: Number(v.id), groupId: sec.groupId, sortOrder: (i + 1) * 10 }))
  const mapById = new Map(payload.map(p => [p.id, p]))
  views.value = views.value.map(v => {
    const p = mapById.get(Number(v.id))
    return p ? { ...v, groupId: p.groupId, sortOrder: p.sortOrder } : v
  })
  try {
    await viewApi.reorderStructure({ views: payload })
    message.success('组内顺序已保存')
  } catch (e: any) {
    message.error(e?.message || '排序保存失败')
    await loadAll()
  }
}

function moveGroupMenuOptions(v: any) {
  const cur = v.groupId != null && groups.value.some(g => Number(g.id) === Number(v.groupId)) ? Number(v.groupId) : null
  return [
    ...sortGroups(groups.value).map(g => ({
      label: `${Number(g.id) === cur ? '✓ ' : ''}${g.name}`,
      key: `g:${g.id}`,
    })),
    { label: `${cur === null ? '✓ ' : ''}未分组`, key: 'ungrouped' },
  ]
}

async function moveViewToGroup(v: any, key: string) {
  const gid = key === 'ungrouped' ? null : Number(key.slice(2))
  const curGid = v.groupId != null ? Number(v.groupId) : null
  if (curGid === gid) return
  const targetSibs = views.value.filter(x => Number(x.id) !== Number(v.id) && (gid == null ? inGroup(x, null) : inGroup(x, gid)))
  const maxS = targetSibs.reduce((m, x) => Math.max(m, Number(x.sortOrder || 0)), 0)
  const newOrder = maxS + 10
  views.value = views.value.map(x => Number(x.id) === Number(v.id) ? { ...x, groupId: gid, sortOrder: newOrder } : x)
  try {
    await viewApi.reorderStructure({ views: [{ id: Number(v.id), groupId: gid, sortOrder: newOrder }] })
    message.success(gid ? `已移入分组「${groupNameOf({ groupId: gid })}」` : '已移至未分组')
  } catch (e: any) {
    message.error(e?.message || '移动分组失败')
    await loadAll()
  }
}

// ================= 跨分组拖拽投放 =================
const dragOverSecKey = ref<string | null>(null)

/** 把拖入的研习卷插入目标分组的指定位置（insertBeforeId 为空则放到末尾），并持久化 group_id 与组内 sort_order */
async function placeDraggedInSection(sec: ViewSection, item: any, insertBeforeId: string | number | null) {
  const draggedId = Number(item?.id)
  if (!draggedId) return
  const targetGid: number | null = sec.groupId != null ? Number(sec.groupId) : null
  const draggedOrig = views.value.find(v => Number(v.id) === draggedId)
  const fromGid: number | null = draggedOrig?.groupId != null ? Number(draggedOrig.groupId) : null

  const targetList = sortByOrder(views.value.filter(v => inGroup(v, targetGid) && Number(v.id) !== draggedId))
  let insertAt = targetList.length
  if (insertBeforeId != null) {
    const idx = targetList.findIndex(x => Number(x.id) === Number(insertBeforeId))
    if (idx >= 0) insertAt = idx
  }
  targetList.splice(insertAt, 0, draggedOrig || item)

  const payload = targetList.map((v, i) => ({ id: Number(v.id), groupId: targetGid, sortOrder: (i + 1) * 10 }))
  const changedGroup = fromGid !== targetGid
  if (changedGroup) {
    const oldSibs = sortByOrder(views.value.filter(v => inGroup(v, fromGid) && Number(v.id) !== draggedId))
    oldSibs.forEach((v, i) => payload.push({ id: Number(v.id), groupId: fromGid, sortOrder: (i + 1) * 10 }))
  }

  const mapById = new Map(payload.map(p => [p.id, p]))
  views.value = views.value.map(v => {
    const p = mapById.get(Number(v.id))
    return p ? { ...v, groupId: p.groupId, sortOrder: p.sortOrder } : v
  })
  try {
    await viewApi.reorderStructure({ views: payload })
    message.success(changedGroup ? `已移入分组「${targetGid ? groupNameOf({ groupId: targetGid }) : '未分组'}」` : '顺序已保存')
  } catch (e: any) {
    message.error(e?.message || '跨组移动保存失败')
    await loadAll()
  }
}

function onCrossListDrop(sec: ViewSection, info: any) {
  dragOverSecKey.value = null
  placeDraggedInSection(sec, info.item, info.insertBeforeId)
}

function onSecWrapDragOver(e: DragEvent, sec: ViewSection) {
  if (groupDragId.value != null) {
    if (!sec.group || groupSortMode.value !== 'manual' || isFiltered.value) return
    e.preventDefault()
    e.stopPropagation()
    if (e.dataTransfer) e.dataTransfer.dropEffect = 'move'
    const wrapEl = e.currentTarget as HTMLElement
    const headEl = wrapEl.querySelector('.view-group-head') as HTMLElement | null
    const r = (headEl || wrapEl).getBoundingClientRect()
    groupOver.value = { id: Number(sec.group.id), after: e.clientY > r.top + r.height / 2 }
    dragOverSecKey.value = null
    return
  }
  if (isFiltered.value) return
  if (crossListDrag.scope !== 'view-groups' || !crossListDrag.item) return
  e.preventDefault()
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'move'
  crossListDrag.movedAt = Date.now()
  dragOverSecKey.value = sec.key
}

function onSecWrapDrop(e: DragEvent, sec: ViewSection) {
  if (groupDragId.value != null) {
    e.preventDefault()
    e.stopPropagation()
    const draggedId = groupDragId.value
    const over = groupOver.value
    const targetGid = sec.group ? Number(sec.group.id) : null
    resetViewGroupDrag()
    dragOverSecKey.value = null
    if (targetGid != null && draggedId !== targetGid) {
      placeGroupById(draggedId, targetGid, over && over.id === targetGid ? over.after : false)
    }
    return
  }
  dragOverSecKey.value = null
  if (e.defaultPrevented) return // 已由内部 DragSortList 卡片或缝隙处理
  if (isFiltered.value || crossListDrag.scope !== 'view-groups' || !crossListDrag.item) return
  e.preventDefault()
  const dragged = crossListDrag.item
  clearCrossListDrag()
  placeDraggedInSection(sec, dragged, null)
}

function onSecWrapDragLeave(e: DragEvent, sec: ViewSection) {
  const nextTarget = e.relatedTarget as Node | null
  const cur = e.currentTarget as HTMLElement | null
  if (cur && nextTarget && cur.contains(nextTarget)) return
  if (dragOverSecKey.value === sec.key) dragOverSecKey.value = null
}

const bankOptions = computed(() => groupBankOptions(banks.value, bankGroups.value))
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">视图管理</h1>
        <div class="page-subtitle">所有视图统一为研习卷（直接渲染题目）· 独立有序题单（跨库快照组合，与题库解耦）· 按自定义分组收纳，支持拖拽调序、跨组移动与挂到菜单</div>
      </div>
      <NSpace wrap>
        <NButton secondary @click="openGroupModal()">
          <template #icon><AppIcon name="Folder" :size="16" /></template>新建分组
        </NButton>
        <NButton secondary @click="router.push('/menus')">
          <template #icon><AppIcon name="Menu" :size="16" /></template>菜单管理
        </NButton>
        <NButton type="primary" @click="openCreate()">
          <template #icon><AppIcon name="Plus" :size="16" /></template>新建研习卷
        </NButton>
      </NSpace>
    </div>

    <div class="paper-card" style="padding: 12px 16px; margin-bottom: 16px; display:flex; gap:10px; align-items:center; flex-wrap:wrap">
      <NInput v-model:value="kw" placeholder="搜索视图名称…" clearable style="width:220px" />
      <NSelect v-model:value="groupFilter" :options="filterGroupOptions" clearable placeholder="按分组筛选" size="small" style="width:180px" />
      <SortModeSelect v-model="groupSortMode" label="分组" :options="groupSortOptions" :width="190" size="small" />
      <SortModeSelect v-model="viewSortMode" label="研习卷" :options="viewSortOptions" :width="190" size="small" />
      <span class="muted-sm" style="margin-left:auto">{{ sortHintText }}</span>
    </div>

    <NSpin :show="loading">
      <template v-if="sections.length">
        <section
          v-for="sec in sections"
          :key="sec.key"
          class="view-group-sec"
          :class="{
            'view-group-sec-dropover': dragOverSecKey === sec.key,
            'view-group-drop-before': groupOver?.id === Number(sec.group?.id) && !groupOver?.after,
            'view-group-drop-after': groupOver?.id === Number(sec.group?.id) && groupOver?.after,
          }"
          @dragover="onSecWrapDragOver($event, sec)"
          @drop="onSecWrapDrop($event, sec)"
          @dragleave="onSecWrapDragLeave($event, sec)"
        >
          <div class="view-group-head">
            <div style="display:flex; align-items:center; gap:8px; min-width:0">
              <template v-if="sec.group">
                <span
                  v-if="groupSortMode === 'manual' && !isFiltered"
                  class="view-group-grip" draggable="true" title="按住拖拽调整分组顺序（也可在「分组管理」里上移/下移）"
                  @dragstart="startViewGroupDrag($event, sec)" @dragend="resetViewGroupDrag"
                ><AppIcon name="GripVertical" :size="14" /></span>
                <NButton quaternary circle size="tiny" @click="toggleSectionCollapsed(sec)" :title="isGroupCollapsed(sec) ? '展开分组' : '折叠分组'">
                  <AppIcon :name="isGroupCollapsed(sec) ? 'ChevronRight' : 'ChevronDown'" :size="16" />
                </NButton>
              </template>
              <span class="view-group-dot" :style="{ background: sec.color }" />
              <span class="view-group-title">{{ sec.title }}</span>
              <NTag size="small" :bordered="false" round>{{ isFiltered ? `${sec.views.length} / ${sec.totalCount}` : sec.views.length }}</NTag>
            </div>
            <NSpace :size="4" wrap>
              <NButton size="tiny" quaternary type="primary" @click="openCreate(sec.groupId)">+ 新建到此组</NButton>
              <NDropdown v-if="sec.group" trigger="click" :options="groupMenuOptions(sec)" @select="(k: string) => onGroupMenuSelect(sec, k)">
                <NButton size="tiny" quaternary>分组管理</NButton>
              </NDropdown>
            </NSpace>
          </div>

          <template v-if="!isGroupCollapsed(sec)">
            <DragSortList
              v-if="sec.views.length"
              :items="sec.views"
              item-key="id"
              grid
              :min-item-width="330"
              :disabled="isFiltered || viewSortMode !== 'manual'"
              transfer-scope="view-groups"
              :list-id="sec.key"
              @change="(next: any[]) => onSectionViewsReorder(sec, next)"
              @cross-drop="(info: any) => onCrossListDrop(sec, info)"
            >
              <template #default="{ item: v }">
                <div class="paper-card view-card">
                  <div style="display:flex; justify-content:space-between; align-items:flex-start; gap:10px">
                    <div style="display:flex; gap:10px; align-items:center; min-width:0">
                      <div class="view-icon-box"><AppIcon :name="v.icon || 'Layers'" :size="20" /></div>
                      <div style="min-width:0">
                        <div class="view-title">{{ v.name }}</div>
                        <div class="muted-sm">#{{ v.id }} · 分组：{{ groupNameOf(v) }}</div>
                      </div>
                    </div>
                  </div>
                  <div style="display:flex; gap:6px; margin:10px 0; flex-wrap:wrap">
                    <NTag size="tiny" :bordered="false" type="info">研习卷</NTag>
                    <NTag size="tiny" :bordered="false" type="default">题量 {{ v.questionCount ?? 0 }}</NTag>
                    <NTag size="tiny" :bordered="false">题单满分 {{ v.fullScore ?? 0 }}</NTag>
                    <NTag size="tiny" :bordered="false" :type="v.menuCount ? 'success' : 'default'" :title="(v.menuSummary || []).join('\n') || '尚未挂到任何菜单入口'">
                      {{ v.menuCount ? `菜单入口 ${v.menuCount} 处` : '未挂菜单' }}
                    </NTag>
                  </div>
                  <div v-if="v.menuSummary?.length" class="muted-sm" style="margin:-4px 0 8px; line-height:1.5">{{ v.menuSummary.join('；') }}{{ v.menuCount > v.menuSummary.length ? ` 等 ${v.menuCount} 处` : '' }}</div>
                  <div style="display:flex; justify-content:flex-end; gap:6px; flex-wrap:wrap; align-items:center">
                    <NDropdown trigger="click" :options="moveGroupMenuOptions(v)" @select="(k: string) => moveViewToGroup(v, k)">
                      <NButton size="tiny" secondary>移至分组</NButton>
                    </NDropdown>
                    <NButton size="tiny" secondary type="primary" @click="openMountToMenu(v)">挂到菜单</NButton>
                    <NButton size="tiny" secondary @click="openCopyModal(v)">复制</NButton>
                    <NButton v-if="canManageView(v)" size="tiny" secondary @click="openItemsDrawer(v)">管理题单</NButton>
                    <NButton v-if="canManageView(v)" size="tiny" quaternary @click="openEdit(v)">编辑</NButton>
                    <NButton v-if="canManageView(v)" size="tiny" type="error" quaternary @click="deleteView(v)">删除</NButton>
                    <NButton size="tiny" type="primary" @click="router.push(`/view/${v.id}`)">打开</NButton>
                  </div>
                </div>
              </template>
            </DragSortList>
            <div v-else class="view-group-empty muted-sm">该分组暂无研习卷，可直接把其它分组的卡片拖到这里放入</div>
          </template>
        </section>
      </template>
      <AppEmpty v-if="!loading && !sections.length" :description="groups.length ? '没有符合筛选条件的视图，可清空筛选或新建研习卷' : '还没有研习卷或分组，可新建分组或点击右上角新建研习卷'" style="padding:40px 0" />
    </NSpin>

    <!-- 新建/编辑研习卷 -->
    <NModal v-model:show="showModal" preset="card" :title="form.id ? '编辑研习卷' : '新建研习卷'" style="width: min(680px, 94vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="视图名称（可自由命名，名称不影响研习卷机制）">
          <NInput v-model:value="form.name" placeholder="如 数据结构冲刺专题 / 考前综合练习" />
        </NFormItem>

        <div class="view-form-grid view-form-group-grid">
          <NFormItem label="分组（仅作收纳，不影响菜单挂载）">
            <div class="view-group-field-row">
              <NSelect v-model:value="form.groupId" :options="formGroupOptions" clearable placeholder="选择分组（默认未分组）" style="flex:1; min-width:0" />
              <NButton secondary style="flex-shrink:0" @click="openGroupModal()">新建分组</NButton>
            </div>
          </NFormItem>
          <NFormItem label="图标">
            <IconPicker v-model:value="form.icon" />
          </NFormItem>
        </div>

        <NFormItem label="参考满分（可选，仅作展示参考；实际题单满分按每题有效满分自动求和）">
          <NInputNumber v-model:value="form.referenceFullScore" :min="1" :max="10000" clearable placeholder="不填则只显示题单满分" style="width:100%" />
        </NFormItem>
        <NFormItem v-if="!form.id" label="初始导入题库（可选，从普通题库导入题目快照作为初始题单，导入后独立维护）">
          <NSelect
            v-model:value="form.initBankIds"
            :options="bankOptions"
            multiple
            filterable
            :filter="bankOptionFilter"
            :max-tag-count="'responsive'"
            clearable
            placeholder="输入题库名或分组名搜索（空格可多关键词），点击或回车选择；也可创建后再管理"
          />
        </NFormItem>
        <div v-if="!form.id" class="muted-sm" style="margin-top:-8px; margin-bottom:12px">视图标识由系统自动生成，无需手填；创建后可在「管理题单」里跨库增删与拖拽调序。</div>

        <div style="border:1px solid var(--border-soft); border-radius:10px; padding:12px 14px 2px; margin-bottom:6px; background:var(--paper-bg-soft)">
          <div style="font-weight:600; font-size:13px; margin-bottom:8px">研习卷展示自适应（存入视图 config.render，由同一研习卷自动适配）</div>
          <div class="view-form-grid">
            <NFormItem label="题卡列数（窄屏自动回落单列）">
              <NSelect v-model:value="form.questionColumns" :options="[{ label: '单列（原卷阅读流）', value: 1 }, { label: '双列并排（大屏宽屏自适应）', value: 2 }]" />
            </NFormItem>
            <NFormItem label="排版密度">
              <NSelect v-model:value="form.density" :options="[{ label: '宽松舒适', value: 'comfortable' }, { label: '紧凑高效', value: 'compact' }]" />
            </NFormItem>
            <NFormItem label="默认分数基准">
              <NSelect v-model:value="form.defaultBasis" :options="[{ label: '首刷批次', value: 'first' }, { label: '最近研习批次', value: 'latest' }]" />
            </NFormItem>
            <NFormItem label="显示顶部得分统计栏">
              <div class="view-switch-slot"><NSwitch v-model:value="form.showStats" /></div>
            </NFormItem>
            <NFormItem label="显示状态筛选与搜索栏">
              <div class="view-switch-slot"><NSwitch v-model:value="form.showFilters" /></div>
            </NFormItem>
          </div>
        </div>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showModal = false">取消</NButton>
          <NButton type="primary" :loading="saving" @click="saveView">保存</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 新建/编辑分组 -->
    <NModal v-model:show="showGroupModal" preset="card" :title="groupForm.id ? '编辑分组' : '新建分组'" style="width: min(420px, 90vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="分组名称">
          <NInput v-model:value="groupForm.name" placeholder="如 408 真题 / 数学强化 / 数据库习题" maxlength="60" show-count />
        </NFormItem>
        <NFormItem label="分组颜色">
          <AppColorPicker v-model:value="groupForm.color" />
        </NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showGroupModal = false">取消</NButton>
          <NButton type="primary" :loading="groupSaving" @click="saveGroup">保存</NButton>
        </NSpace>
      </template>
    </NModal>

    <ViewItemsDrawer v-model:show="itemsDrawerShow" :view="itemsDrawerView" @changed="loadAll" />
    <MountViewToMenuModal v-model:show="mountMenuShow" :preset-view="mountMenuPreset" @saved="appStore.loadNav(true).catch(() => {})" />
    <CopyViewModal v-model:show="copyModalShow" :source-view="copySourceView" @copied="loadAll" />
  </div>
</template>

<style scoped>
/* 弹窗双列网格统一对齐：标签尽量单行，底部对齐兜底；列内 minmax(0,..) 防止长占位撑破列宽 */
.view-form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px 14px; align-items: end; }
.view-form-group-grid { grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr); }
.view-form-grid :deep(.n-form-item) { min-width: 0; }
.view-form-grid :deep(.icon-picker-trigger) { width: 100%; }
.view-group-field-row { display: flex; gap: 8px; width: 100%; align-items: center; }
.view-switch-slot { height: 34px; display: flex; align-items: center; }
@media (max-width: 560px) {
  .view-form-grid, .view-form-group-grid { grid-template-columns: minmax(0, 1fr); }
}

.view-group-sec { margin-bottom: 20px; border-radius: 12px; transition: box-shadow .15s, background .15s; }
.view-group-sec-dropover { box-shadow: 0 0 0 2px var(--brand, #1f5c5a); background: color-mix(in srgb, var(--brand, #1f5c5a) 5%, transparent); }
.view-group-grip { display: inline-flex; align-items: center; color: var(--ink-muted, #7c8b88); cursor: grab; padding: 2px 1px; border-radius: 4px; }
.view-group-grip:hover { color: var(--brand, #1f5c5a); background: var(--brand-soft); }
.view-group-drop-before .view-group-head { box-shadow: 0 -3px 0 var(--brand, #1f5c5a); }
.view-group-drop-after .view-group-head { box-shadow: 0 3px 0 var(--brand, #1f5c5a); }
.view-group-head {
  display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap;
  padding: 8px 12px; margin-bottom: 10px; border-radius: 10px;
  background: var(--paper-bg-soft); border: 1px solid var(--border-soft);
}
.view-group-dot { width: 9px; height: 9px; border-radius: 50%; flex-shrink: 0; }
.view-group-title { font-weight: 600; font-size: 15px; color: var(--ink-primary); }
.view-group-empty { padding: 14px; text-align: center; border: 1px dashed var(--border-soft); border-radius: 10px; margin-bottom: 4px; }
.view-card { padding: 16px; padding-left: 22px; height: 100%; box-sizing: border-box; }
.view-icon-box { width: 40px; height: 40px; border-radius: 10px; background: var(--brand-soft); color: var(--brand); display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.view-title { font-weight: 600; font-size: 15px; color: var(--ink-primary); }
</style>
