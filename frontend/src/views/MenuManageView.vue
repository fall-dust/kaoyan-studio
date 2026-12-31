<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, ref } from 'vue'
import type { VNodeChild } from 'vue'
import { useRouter } from 'vue-router'
import {
  NTree, NButton, NModal, NForm, NFormItem, NInput, NSelect, NSpace, NTag, NSwitch,
  NAlert, NTooltip, NDropdown, useMessage,
} from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import AppEmpty from '@/components/AppEmpty.vue'
import type { TreeOption, TreeDropInfo } from 'naive-ui'
import { sysApi, viewApi } from '@/api'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import AppIcon from '@/components/AppIcon.vue'
import IconPicker from '@/components/IconPicker.vue'
import MountViewToMenuModal from '@/components/MountViewToMenuModal.vue'
import { SYSTEM_PAGE_OPTIONS } from '@/utils/viewScope'

const router = useRouter()
const message = useMessage()
const app = useAppStore()
const auth = useAuthStore()

const loading = ref(false)
const saving = ref(false)
const allMenus = ref<any[]>([])
const views = ref<any[]>([])
const activeSubId = ref<number | null>(null)
const expandedKeys = ref<(string | number)[]>([])
const uvKeyword = ref('')
const canAdminMenu = computed(() => auth.hasPerm('system:admin'))


const systemPageOptions = SYSTEM_PAGE_OPTIONS

const subsystemOptions = computed(() => app.subsystems.map(s => ({ label: s.name, value: Number(s.id) })))
function canWriteSpace(sid?: number | null): boolean {
  if (!sid) return false
  const s = (app.subsystems || []).find((x: any) => Number(x.id) === Number(sid))
  if (!s) return false
  // 与后端 canWriteSpace 同口径：公共空间仅管理员可写；私人空间只归 uid 本人（管理员也不例外）
  if (String(s.visibility) === 'PUBLIC') return auth.hasPerm('system:admin')
  const uid = auth.user?.uid
  return !!uid && !!s.uid && String(s.uid) === String(uid)
}
const canEditSpace = computed(() => canWriteSpace(activeSubId.value))
const canUseLibrary = computed(() => auth.hasPerm('library:own') || auth.hasPerm('content:write') || auth.hasPerm('system:admin'))
function scopeOfMenu(m: any): 'USER' | 'SYSTEM' {
  return m?.scopeType === 'USER' ? 'USER' : 'SYSTEM'
}
function layerRankOf(m: any): number { return scopeOfMenu(m) === 'USER' ? 1 : 0 }
function canEditMenu(m: any): boolean {
  if (!m) return false
  if (scopeOfMenu(m) === 'USER') return canUseLibrary.value && !!auth.user?.uid && String(m.uid || '') === String(auth.user.uid)
  return canWriteSpace(Number(m.subsystemId ?? activeSubId.value))
}
const writableSubsystemOptions = computed(() => app.subsystems.filter((s: any) => canWriteSpace(Number(s.id))).map(s => ({ label: s.name, value: Number(s.id) })))

const spaceMenus = computed(() =>
  allMenus.value
    .filter(m => Number(m.subsystemId) === Number(activeSubId.value))
    .sort((a, b) => layerRankOf(a) - layerRankOf(b) || Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id)),
)
const hiddenCount = computed(() => spaceMenus.value.filter(m => m.hidden).length)
const activeSpaceName = computed(() => app.subsystems.find((s: any) => Number(s.id) === Number(activeSubId.value))?.name || '未选择空间')

function parseCfg(m: any): any {
  const raw = m?.configJson ?? m?.config
  if (raw && typeof raw === 'object') return raw
  if (typeof raw === 'string') { try { return JSON.parse(raw || '{}') } catch { return {} } }
  return {}
}

function viewOfMenu(m: any): any | null {
  if (!m) return null
  const cfg = parseCfg(m)
  if (cfg.viewId) {
    const hit = views.value.find(x => Number(x.id) === Number(cfg.viewId))
    if (hit) return hit
  }
  if (!m.viewKey) return null
  return views.value.find(x => x.viewKey === m.viewKey || String(x.id) === String(m.viewKey)) || null
}
function viewNameOf(viewKey?: string | null): string {
  if (!viewKey) return ''
  const v = views.value.find(x => x.viewKey === viewKey || String(x.id) === String(viewKey))
  return v ? v.name : ''
}

/** 视图挂载在其它菜单的简要位置列表（排除传入的菜单 id 集合），用于展示跨空间/多处挂载状态。 */
function otherMountsOfView(v: any, excludeIds?: Set<number>): { id: number; text: string }[] {
  if (!v) return []
  const out: { id: number; text: string }[] = []
  for (const m of allMenus.value) {
    if (m.nodeType === 'GROUP' || excludeIds?.has(Number(m.id))) continue
    const mv = viewOfMenu(m)
    const cfg = parseCfg(m)
    const same = mv ? Number(mv.id) === Number(v.id)
      : (m.viewKey && (String(m.viewKey) === String(v.viewKey) || String(m.viewKey) === String(v.id)))
        || (cfg.viewId && Number(cfg.viewId) === Number(v.id))
        || (typeof cfg.url === 'string' && cfg.url.match(new RegExp(`^/view/${v.id}(\\?|$)`)))
    if (!same) continue
    const sname = (app.subsystems || []).find((s: any) => Number(s.id) === Number(m.subsystemId))?.name || `空间#${m.subsystemId}`
    out.push({ id: Number(m.id), text: `${sname} / ${m.title}` })
  }
  return out
}

const treeData = computed<TreeOption[]>(() => {
  const map = new Map<number, TreeOption & { raw: any; children?: TreeOption[] }>()
  for (const m of spaceMenus.value) {
    map.set(Number(m.id), { key: Number(m.id), label: m.title, raw: m, draggable: canEditMenu(m), children: [] } as any)
  }
  const roots: (TreeOption & { children?: TreeOption[] })[] = []
  for (const node of map.values()) {
    const pid = node.raw.parentId != null ? Number(node.raw.parentId) : null
    if (pid != null && pid !== Number(node.key) && map.has(pid)) {
      const p = map.get(pid)!
      p.children = p.children || []
      p.children.push(node)
    } else roots.push(node)
  }
  const clean = (ns: TreeOption[]): TreeOption[] => ns.map((n: any) => {
    if (!n.children || !n.children.length) { const { children, ...rest } = n; return rest }
    return { ...n, children: clean(n.children) }
  })
  return clean(roots)
})

// 多级父级下拉：支持任意深度嵌套，自动排除自身及全部后代防循环
const parentSelectOptions = computed(() => {
  const selfId = editForm.value?.id != null ? Number(editForm.value.id) : null
  const banned = new Set<number>()
  if (selfId != null) {
    banned.add(selfId)
    let grew = true
    while (grew) {
      grew = false
      for (const m of spaceMenus.value) {
        const pid = m.parentId != null ? Number(m.parentId) : null
        if (pid != null && banned.has(pid) && !banned.has(Number(m.id))) { banned.add(Number(m.id)); grew = true }
      }
    }
  }
  const editScope = scopeOfMenu(editForm.value || {})
  const opts: any[] = [{ label: editScope === 'USER' ? '（个人层根级：排在公共菜单之后）' : '（公共骨架根级：直接放在空间左侧下）', value: null }]
  // 直接从同层扁平分组计算缩进（避免跨层父链导致同层子分组不可达）
  const sameGroups = spaceMenus.value.filter(m => m.nodeType === 'GROUP' && scopeOfMenu(m) === editScope)
  const byId = new Map<number, any>(sameGroups.map(m => [Number(m.id), m]))
  const depthOf = (m: any) => {
    let d = 0; let p = m.parentId != null ? byId.get(Number(m.parentId)) : null
    while (p && d < 30) { d++; p = p.parentId != null ? byId.get(Number(p.parentId)) : null }
    return d
  }
  const ordered = [...sameGroups].sort((a, b) => depthOf(a) - depthOf(b) || Number(a.sortOrder || 0) - Number(b.sortOrder || 0))
  for (const g of ordered) {
    if (banned.has(Number(g.id))) continue
    const d = depthOf(g)
    opts.push({ label: `${d ? '│  '.repeat(d - 1) + '└─ ' : ''}${g.title}`, value: Number(g.id) })
  }
  return opts
})

// 行内小圆点说明来源：青绿=视图/链接，墨灰=分组，橙=内置页，暗橙=未设跳转（完整描述放 tooltip，不铺满标签）
function targetInfo(m: any): { color: string; tip: string } {
  if (m.nodeType === 'GROUP') return { color: '#7d8894', tip: '分组目录（可在下级继续嵌套分组或菜单项）' }
  const cfg = parseCfg(m)
  if (cfg.url && !viewOfMenu(m)) return { color: '#3fa796', tip: `自定义路由：${cfg.url}` }
  const mv = viewOfMenu(m)
  const vn = mv ? mv.name : viewNameOf(m.viewKey)
  if (vn) return { color: '#3fa796', tip: `绑定视图：${vn}（#${mv ? mv.id : ''}，菜单只是快捷方式）` }
  if (m.viewKey) return { color: '#d49a2a', tip: `内置页：${systemPageOptions.find(s => s.value === m.viewKey)?.label || m.viewKey}` }
  return { color: '#d97757', tip: '暂未设置跳转目标（点击编辑配置）' }
}

function countLeaves(n: TreeOption): number {
  const ch = (n as any).children as TreeOption[] | undefined
  if (!ch || !ch.length) return 0
  return ch.length
}

function renderLabel(info: { option: TreeOption }): VNodeChild {
  const n = info.option as any
  const m = n.raw
  const ti = targetInfo(m)
  return h('div', { class: 'mm-label-wrap' }, [
    canEditMenu(m) ? h('span', {
      class: 'mm-drag-handle',
      title: '按住手柄拖动排序/移入分组；点击行名展开或收起',
      onMousedown: (e: MouseEvent) => { e.stopPropagation(); rowDragEnabled.value = true },
      onClick: (e: MouseEvent) => e.stopPropagation(),
    }, [h(AppIcon, { name: 'GripVertical', size: 14 })]) : null,
    n.children?.length || m.nodeType !== 'GROUP'
      ? h(NTooltip, { placement: 'top', delay: 200 }, {
          trigger: () => h('span', { class: 'mm-dot', style: { background: ti.color } }),
          default: () => ti.tip,
        })
      : null,
    h('span', { class: ['mm-node-name', m.hidden ? 'is-hidden' : ''], title: m.title }, m.title),
    countLeaves(n) ? h('span', { class: 'mm-child-count' }, `${countLeaves(n)} 项`) : null,
    m.hidden ? h(NTag, { size: 'tiny', type: 'default', bordered: false }, { default: () => '隐藏' }) : null,
    scopeOfMenu(m) === 'USER' ? h(NTag, { size: 'tiny', type: 'success', bordered: false, round: true }, { default: () => '我的' }) : null,
  ])
}

function renderSuffix(info: { option: TreeOption }): VNodeChild {
  const m = (info.option as any).raw
  if (!canEditMenu(m)) return null
  const sibs = siblingsOf(m)
  const idx = sibs.findIndex(s => Number(s.id) === Number(m.id))
  const stop = (fn: () => void) => (e: Event) => { e.stopPropagation(); fn() }
  const iconBtn = (ic: string, tip: string, fn: () => void) =>
    h(NTooltip, { placement: 'top', delay: 150 }, {
      trigger: () => h(NButton, {
        size: 'tiny', quaternary: true, class: 'mm-op-btn', onClick: stop(fn),
      }, { icon: () => h(AppIcon, { name: ic, size: 14 }) }),
      default: () => tip,
    })

  const isGroup = m.nodeType === 'GROUP'
  const opts: any[] = [
    ...(isGroup ? [
      { label: '新建子菜单项', key: 'add-page', icon: () => h(AppIcon, { name: 'Plus', size: 14 }) },
      { label: '新建子分组目录（多级嵌套）', key: 'add-group', icon: () => h(AppIcon, { name: 'FolderPlus', size: 14 }) },
      { label: '挂载视图到此节点下…', key: 'mount-here', icon: () => h(AppIcon, { name: 'Layers', size: 14 }) },
    ] : []),
    { label: '编辑名称 / 父级 / 图标…', key: 'edit', icon: () => h(AppIcon, { name: 'Pencil', size: 14 }) },
    { type: 'divider', key: 'd1' },
    { label: '上移', key: 'up', disabled: idx <= 0, icon: () => h(AppIcon, { name: 'ArrowUp', size: 14 }) },
    { label: '下移', key: 'down', disabled: idx < 0 || idx >= sibs.length - 1, icon: () => h(AppIcon, { name: 'ArrowDown', size: 14 }) },
    ...(m.parentId != null ? [{ label: '移动到顶层', key: 'to-top', icon: () => h(AppIcon, { name: 'ArrowUp', size: 14 }) }] : []),
    { type: 'divider', key: 'd2' },
    { label: m.hidden ? '取消隐藏（在左侧显示）' : '暂时隐藏（不在左侧显示）', key: 'toggle-hide', icon: () => h(AppIcon, { name: m.hidden ? 'Eye' : 'EyeOff', size: 14 }) },
    { label: '删除菜单入口', key: 'delete', icon: () => h(AppIcon, { name: 'Trash2', size: 14 }) },
  ]

  return h('div', { class: 'mm-row-ops', onClick: (e: Event) => e.stopPropagation() }, [
    ...(isGroup ? [iconBtn('Plus', '在此分组下新建同层子菜单项', () => openModal(null, Number(m.id), 'PAGE'))] : []),
    h(NDropdown, {
      trigger: 'click', size: 'small', options: opts, placement: 'bottom-end',
      onSelect: (key: string) => onRowMenuSelect(key, m),
    }, {
      default: () => h(NButton, { size: 'tiny', quaternary: true, class: 'mm-op-btn' }, { icon: () => h(AppIcon, { name: 'MoreHorizontal', size: 15 }) }),
    }),
  ])
}

function onRowMenuSelect(key: string, m: any) {
  if (key === 'add-page') openModal(null, Number(m.id), 'PAGE')
  else if (key === 'add-group') openModal(null, Number(m.id), 'GROUP')
  else if (key === 'mount-here') openMountModal(null, Number(m.id))
  else if (key === 'edit') openModal(m)
  else if (key === 'up') moveSibling(m, -1)
  else if (key === 'down') moveSibling(m, 1)
  else if (key === 'to-top') moveToTop(m)
  else if (key === 'toggle-hide') toggleHidden(m)
  else if (key === 'delete') askRemoveMenu(m)
}

function isDescendant(targetId: number, ancestorId: number): boolean {
  const byId = new Map<number, any>(spaceMenus.value.map(m => [Number(m.id), m]))
  let cur = byId.get(targetId)
  let hops = 0
  while (cur && cur.parentId != null && hops < 500) {
    if (Number(cur.parentId) === ancestorId) return true
    cur = byId.get(Number(cur.parentId))
    hops++
  }
  return false
}

const draggingKey = ref<number | null>(null)
// 点击与拖拽解耦：平时节点 draggable=false，只有按住行首手柄按下鼠标时才开启拖拽，
// 避免点击分组名称收起时手指轻微位移（>3~4px）触发 HTML5 拖拽吞掉 click，甚至误移动菜单。
const rowDragEnabled = ref(false)
const resetRowDrag = () => { rowDragEnabled.value = false }
window.addEventListener('mouseup', resetRowDrag)
onUnmounted(() => window.removeEventListener('mouseup', resetRowDrag))
function onTreeDragStart(info: any) {
  const k = info?.node?.key ?? info?.options?.key
  draggingKey.value = k != null ? Number(k) : null
}
function canDropOn(dragRaw: any, pos: string, targetRaw: any): boolean {
  if (!canEditMenu(dragRaw) || !targetRaw) return false
  if (scopeOfMenu(dragRaw) !== scopeOfMenu(targetRaw)) return false
  if (pos === 'inside') {
    if (targetRaw.nodeType !== 'GROUP') return false
    if (scopeOfMenu(dragRaw) === 'USER') return String(targetRaw.uid || '') === String(auth.user?.uid || '')
    return true
  }
  const pid = targetRaw.parentId != null ? Number(targetRaw.parentId) : null
  if (pid == null) return true
  const parentRaw = spaceMenus.value.find(x => Number(x.id) === pid)
  if (!parentRaw || scopeOfMenu(parentRaw) !== scopeOfMenu(dragRaw)) return false
  if (scopeOfMenu(dragRaw) === 'USER') return String(parentRaw.uid || '') === String(auth.user?.uid || '')
  return true
}

const onAllowDrop = (info: { dropPosition: 'before' | 'after' | 'inside'; node: TreeOption; phase: 'drag' | 'drop' }) => {
  if (info.dropPosition === 'inside' && (info.node as any).raw?.nodeType !== 'GROUP') return false
  if (draggingKey.value == null || isNaN(draggingKey.value)) return true
  const dragRaw = allMenus.value.find(m => Number(m.id) === Number(draggingKey.value))
  if (!canDropOn(dragRaw, info.dropPosition, (info.node as any).raw)) return false
  const targetId = Number(info.node.key)
  if (targetId === draggingKey.value || isDescendant(targetId, draggingKey.value)) return false
  // inside 移入时展开目标分组所在的祖先链，避免多级移动后用户找不到节点
  if (info.phase === 'drop' && info.dropPosition === 'inside') {
    const t = info.node as any
    const pathKeys: number[] = []
    const collect = (nodes: TreeOption[], acc: number[]) => {
      for (const n of nodes as any[]) {
        if (Number(n.key) === Number(t.key)) pathKeys.push(...acc, Number(n.key))
        if (n.children?.length) collect(n.children, [...acc, Number(n.key)])
      }
    }
    collect(treeData.value, [])
    if (pathKeys.length) expandedKeys.value = Array.from(new Set([...expandedKeys.value, ...pathKeys]))
  }
  return true
}

async function loadAll() {
  loading.value = true
  try {
    await app.loadNav(true)
    const [flat, vs] = await Promise.all([
      sysApi.menusFlat().catch(() => []),
      viewApi.list().catch(() => []),
    ])
    allMenus.value = flat || []
    views.value = vs || []
    if (!activeSubId.value || !app.subsystems.some((s: any) => Number(s.id) === activeSubId.value)) {
      activeSubId.value = app.activeSubsystemId || app.subsystems[0]?.id || null
    }
    expandedKeys.value = spaceMenus.value.map(m => Number(m.id))
  } finally {
    loading.value = false
  }
}
onMounted(loadAll)

async function reloadMenus(silent = false) {
  const flat = await sysApi.menusFlat()
  allMenus.value = flat || []
  await app.loadNav(true)
  // 保存/拖拽刷新后只清理已不存在的节点 key，保留用户当前的收起状态，不再强制把所有分组重新展开
  const validIds = new Set(spaceMenus.value.map(m => Number(m.id)))
  expandedKeys.value = expandedKeys.value.filter(k => validIds.has(Number(k)))
  if (!silent) message.success('菜单已保存并实时同步到左侧导航')
}

// 同级兄弟（含隐藏项一起排序，保证 sortOrder 连续且拖拽不受隐藏项干扰）
function siblingsOf(m: any): any[] {
  const pid = m.parentId != null ? Number(m.parentId) : null
  return spaceMenus.value
    .filter(x => scopeOfMenu(x) === scopeOfMenu(m) && (x.parentId != null ? Number(x.parentId) : null) === pid)
    .sort((a, b) => Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id))
}

// 批量提交排序/父子变更：先本地乐观更新让左侧立即同步，失败自动回滚
async function commitReorder(items: { id: number; parentId: number | null; sortOrder: number }[]) {
  if (!items.length) return
  if (!items.every(i => canEditMenu(allMenus.value.find(m => Number(m.id) === Number(i.id))))) {
    message.warning('只能移动本人可管理的菜单节点')
    return
  }
  const prevSnapshot = allMenus.value.map(m => ({ ...m }))
  const byId = new Map(items.map(i => [Number(i.id), i]))
  allMenus.value = allMenus.value.map(m => {
    const it = byId.get(Number(m.id))
    return it ? { ...m, parentId: it.parentId, sortOrder: it.sortOrder } : m
  })
  try {
    await sysApi.reorderMenu({ items: items.map(i => ({ id: Number(i.id), parentId: i.parentId, sortOrder: Number(i.sortOrder) })) })
    await reloadMenus(true)
  } catch (e: any) {
    allMenus.value = prevSnapshot
    message.error(e?.message || '菜单移动保存失败，已回滚')
    await reloadMenus(true)
  }
}

async function onTreeDrop(info: TreeDropInfo) {
  const dragId = Number(info.dragNode.key)
  const targetId = Number(info.node.key)
  const pos = info.dropPosition
  const flat = spaceMenus.value.map(m => ({ ...m }))
  const dragItem = flat.find(m => Number(m.id) === dragId)
  const targetItem = flat.find(m => Number(m.id) === targetId)
  if (!dragItem || !targetItem || dragId === targetId) return
  if (!canDropOn(dragItem, pos, targetItem)) {
    message.warning('只能在同一归属层内调整：个人菜单只能在公共菜单之后与同层个人项排序，或移入本人个人分组；公共菜单也不能移入个人分组')
    return
  }

  const oldParentId = dragItem.parentId != null ? Number(dragItem.parentId) : null
  const newParentId = pos === 'inside'
    ? targetId
    : (targetItem.parentId != null ? Number(targetItem.parentId) : null)

  if (newParentId !== null && (newParentId === dragId || isDescendant(newParentId, dragId))) {
    message.warning('不能移动到自身或其子菜单下')
    return
  }

  const sibKey = (m: any) => (m.parentId != null ? Number(m.parentId) : null)
  const sameLayer = (m: any) => scopeOfMenu(m) === scopeOfMenu(dragItem)
  const oldSibs = flat.filter(m => sameLayer(m) && sibKey(m) === oldParentId && Number(m.id) !== dragId).sort((a, b) => Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id))
  const newSibs = oldParentId === newParentId
    ? oldSibs
    : flat.filter(m => sameLayer(m) && sibKey(m) === newParentId && Number(m.id) !== dragId).sort((a, b) => Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id))

  let insertAt = newSibs.length
  if (pos !== 'inside') {
    const ti = newSibs.findIndex(m => Number(m.id) === targetId)
    insertAt = ti < 0 ? newSibs.length : (pos === 'after' ? ti + 1 : ti)
  }
  dragItem.parentId = newParentId
  newSibs.splice(insertAt, 0, dragItem)
  newSibs.forEach((m, i) => { m.sortOrder = (i + 1) * 10 })
  oldSibs.forEach((m, i) => { m.sortOrder = (i + 1) * 10 })

  const changedMap = new Map<number, any>()
  for (const m of [...oldSibs, ...newSibs]) changedMap.set(Number(m.id), m)
  const payloadItems = Array.from(changedMap.values()).map(m => ({ id: Number(m.id), parentId: sibKey(m), sortOrder: Number(m.sortOrder) }))
  await commitReorder(payloadItems)
  message.success('菜单位置与顺序已保存，左侧导航已同步')
}

async function moveSibling(m: any, dir: number) {
  const sibs = siblingsOf(m)
  const idx = sibs.findIndex(x => Number(x.id) === Number(m.id))
  const ni = idx + dir
  if (idx < 0 || ni < 0 || ni >= sibs.length) return
  const arr = [...sibs]
  const tmp = arr[idx]; arr[idx] = arr[ni]; arr[ni] = tmp
  const items = arr.map((s, i) => ({ id: Number(s.id), parentId: s.parentId != null ? Number(s.parentId) : null, sortOrder: (i + 1) * 10 }))
  await commitReorder(items)
}

async function moveToTop(m: any) {
  if (m.parentId == null) return
  const topSibs = siblingsOf({ parentId: null, scopeType: scopeOfMenu(m) }).filter(x => Number(x.id) !== Number(m.id))
  const items = [
    { id: Number(m.id), parentId: null as number | null, sortOrder: 10 },
    ...topSibs.map((s, i) => ({ id: Number(s.id), parentId: null as number | null, sortOrder: (i + 2) * 10 })),
  ]
  await commitReorder(items)
  message.success(`已将「${m.title}」移到${scopeOfMenu(m) === 'USER' ? '个人菜单区' : '公共菜单'}首位，左侧已同步`)
}

async function toggleHidden(m: any) {
  try {
    await sysApi.updateMenu(Number(m.id), {
      id: Number(m.id),
      subsystemId: Number(m.subsystemId),
      scopeType: scopeOfMenu(m),
      parentId: m.parentId != null ? Number(m.parentId) : null,
      title: m.title,
      shortLabel: m.shortLabel || null,
      icon: m.icon || 'Circle',
      viewKey: m.viewKey || null,
      nodeType: m.nodeType || 'PAGE',
      hidden: !m.hidden,
      sortOrder: Number(m.sortOrder || 0),
      configJson: parseCfg(m),
    })
    await reloadMenus(true)
    message.success(m.hidden ? `已在左侧恢复显示「${m.title}」` : `已在左侧隐藏「${m.title}」（菜单管理页保留可恢复）`)
  } catch (e: any) {
    message.error(e?.message || '切换显隐失败')
  }
}

// 删除确认弹窗（组件库 NModal，不用浏览器原生 confirm）
const delModalShow = ref(false)
const pendingDelete = ref<any | null>(null)
const deleting = ref(false)
function askRemoveMenu(m: any) {
  pendingDelete.value = m
  delModalShow.value = true
}
const pendingDeleteImpact = computed(() => {
  const m = pendingDelete.value
  if (!m) return { descCount: 0, otherMounts: [] as { id: number; text: string }[] }
  const ids = new Set<number>([Number(m.id)])
  let grew = true
  while (grew) {
    grew = false
    for (const x of allMenus.value) {
      if (x.parentId != null && ids.has(Number(x.parentId)) && !ids.has(Number(x.id))) { ids.add(Number(x.id)); grew = true }
    }
  }
  const v = viewOfMenu(m)
  const otherMounts = v ? otherMountsOfView(v, ids) : []
  return { descCount: ids.size - 1, otherMounts }
})

async function confirmRemoveMenu() {
  if (!pendingDelete.value) return
  deleting.value = true
  try {
    await sysApi.deleteMenu(Number(pendingDelete.value.id))
    delModalShow.value = false
    message.success(`已删除菜单「${pendingDelete.value.title}」，左侧导航已同步`)
    await reloadMenus(true)
  } catch (e: any) {
    message.error(e?.message || '删除菜单失败')
  } finally {
    deleting.value = false
  }
}

// ================= 编辑弹窗 =================
const showModal = ref(false)
const editForm = ref<any>({})
const nodeTypeItems = [
  { value: 'PAGE', label: '可点击菜单项' },
  { value: 'GROUP', label: '分组目录' },
]
const targetKindItems = [
  { value: 'view', label: '挂载视图' },
  { value: 'system', label: '系统内置页面' },
  { value: 'url', label: '自定义路径' },
]
const editRawCfg = ref<any>({})
const mountModalShow = ref(false)
const mountPresetView = ref<any | null>(null)
const mountPresetParentId = ref<number | null>(null)

function resolveNewMenuScope(defaultParentId?: number | null, explicitScope?: string | null): 'USER' | 'SYSTEM' {
  if (defaultParentId != null) {
    const p = allMenus.value.find(x => Number(x.id) === Number(defaultParentId))
    if (p) return scopeOfMenu(p)
  }
  if (explicitScope === 'USER') return canUseLibrary.value ? 'USER' : 'SYSTEM'
  if (explicitScope === 'SYSTEM') return canWriteSpace(activeSubId.value) ? 'SYSTEM' : 'USER'
  return canWriteSpace(activeSubId.value) ? 'SYSTEM' : 'USER'
}
function normalizeEditParent() {
  const opts = parentSelectOptions.value.map(o => o.value)
  if (!opts.includes(editForm.value.parentId ?? null)) editForm.value.parentId = null
}
function openModal(m?: any | null, defaultParentId?: number | null, defaultKind?: string, defaultScopeType?: string | null) {
  if (!m) {
    const layer = resolveNewMenuScope(defaultParentId, defaultScopeType)
    editRawCfg.value = {}
    editForm.value = {
      id: undefined, subsystemId: activeSubId.value, scopeType: layer, parentId: defaultParentId ?? null,
      title: '', shortLabel: '', icon: defaultKind === 'GROUP' ? 'Folder' : 'FileText',
      nodeType: defaultKind || 'PAGE', hidden: false, targetKind: 'view', viewKey: '', customUrl: '',
    }
    normalizeEditParent()
    showModal.value = true
    return
  }
  const cfg = m ? parseCfg(m) : {}
  editRawCfg.value = { ...cfg }
  let targetKind = 'system'
  const linkedView = viewOfMenu(m)
  if (cfg.url && !linkedView) targetKind = 'url'
  else if (linkedView || (m?.viewKey && views.value.some(v => v.viewKey === m.viewKey || String(v.id) === String(m.viewKey)))) targetKind = 'view'
  else if (!m?.viewKey) targetKind = 'view'

  editForm.value = {
    id: m.id, subsystemId: Number(m.subsystemId), scopeType: scopeOfMenu(m), parentId: m.parentId != null ? Number(m.parentId) : null,
    title: m.title, shortLabel: m.shortLabel || '', icon: m.icon || 'Circle', nodeType: m.nodeType || 'PAGE', hidden: !!m.hidden,
    targetKind, viewKey: (linkedView?.viewKey || m.viewKey || ''), customUrl: cfg.url || '',
  }
  showModal.value = true
}

const editViewOptions = computed(() => views.value.map(v => ({
  label: `${v.name}（#${v.id}）`,
  value: v.viewKey,
})))

function onPickView(vk: string) {
  editForm.value.viewKey = vk
  const v = views.value.find(x => x.viewKey === vk)
  if (v && (!editForm.value.title || editForm.value.title === (editForm.value as any)._lastViewName)) {
    editForm.value.title = v.name
    if (!editForm.value._iconTouched && (!editForm.value.icon || editForm.value.icon === 'FileText')) editForm.value.icon = v.icon || 'LayoutGrid'
  }
  if (v) (editForm.value as any)._lastViewName = v.name
}

async function saveModal() {
  if (!editForm.value.title?.trim()) { message.warning('请填写菜单标题'); return }
  if (!editForm.value.subsystemId) { message.warning('请选择菜单所属空间'); return }
  let viewKey: string | null = null
  const cfg: any = { ...editRawCfg.value }
  delete cfg.url
  delete cfg.viewId
  if (editForm.value.nodeType === 'PAGE') {
    if (editForm.value.targetKind === 'view') {
      if (!editForm.value.viewKey) { message.warning('请选择一个要挂载的视图'); return }
      viewKey = editForm.value.viewKey
      const picked = views.value.find(x => x.viewKey === viewKey || String(x.id) === String(viewKey))
      if (picked) cfg.viewId = Number(picked.id)
    } else if (editForm.value.targetKind === 'system') {
      if (!editForm.value.viewKey) { message.warning('请选择系统内置页面'); return }
      viewKey = editForm.value.viewKey
    } else {
      const u = String(editForm.value.customUrl || '').trim()
      if (!u || !u.startsWith('/')) { message.warning('自定义路由需以 / 开头，如 /view/19 或 /drill?scope=302'); return }
      cfg.url = u
    }
  }
  const scopeType = editForm.value.scopeType === 'USER' ? 'USER' : 'SYSTEM'
  if (scopeType === 'USER' && !canUseLibrary.value) { message.warning('当前账号无个人菜单管理权限'); return }
  if (scopeType === 'SYSTEM' && !canWriteSpace(editForm.value.subsystemId)) { message.warning('无该空间公共骨架写权限，请改用个人菜单'); return }
  saving.value = true
  try {
    const body: any = {
      subsystemId: Number(editForm.value.subsystemId),
      scopeType,
      parentId: editForm.value.parentId != null ? Number(editForm.value.parentId) : null,
      title: editForm.value.title.trim(),
      shortLabel: editForm.value.shortLabel?.trim() || null,
      icon: editForm.value.icon || 'Circle',
      viewKey,
      nodeType: editForm.value.nodeType,
      hidden: !!editForm.value.hidden,
      configJson: cfg,
    }
    if (editForm.value.id) {
      body.id = Number(editForm.value.id)
      const cur = allMenus.value.find(m => Number(m.id) === Number(editForm.value.id))
      body.sortOrder = cur ? Number(cur.sortOrder || 0) : null
      await sysApi.updateMenu(Number(body.id), body)
    } else {
      await sysApi.createMenu(body)
    }
    showModal.value = false
    // 若父级被修改，确保新父级链展开，方便用户在树上立刻看到结果
    if (body.parentId != null) {
      expandedKeys.value = Array.from(new Set([...expandedKeys.value, body.parentId]))
    }
    await reloadMenus(true)
    message.success('菜单已保存，左侧导航已实时更新')
  } catch (e: any) {
    message.error(e?.message || '保存菜单失败')
  } finally {
    saving.value = false
  }
}

// 右侧「未挂到本空间菜单的视图」列表（保留原口径，新增本地关键词筛选）
const linkedViewKeys = computed(() => {
  const set = new Set<string>()
  for (const m of spaceMenus.value) {
    if (m.viewKey) {
      set.add(String(m.viewKey))
      const v = views.value.find(x => x.viewKey === m.viewKey)
      if (v) set.add(String(v.id))
    }
    const u = parseCfg(m).url
    if (typeof u === 'string') {
      const mm = u.match(/^\/view\/(\d+)/)
      if (mm) set.add(mm[1])
    }
  }
  return set
})
const unlinkedViews = computed(() => views.value.filter(v => !linkedViewKeys.value.has(String(v.viewKey)) && !linkedViewKeys.value.has(String(v.id))))
const filteredUnlinkedViews = computed(() => {
  const kw = uvKeyword.value.trim().toLowerCase()
  if (!kw) return unlinkedViews.value
  return unlinkedViews.value.filter(v => String(v.name || '').toLowerCase().includes(kw))
})

function openMountModal(v?: any | null, parentId?: number | null) {
  mountPresetView.value = v || null
  mountPresetParentId.value = parentId ?? null
  mountModalShow.value = true
}
</script>

<template>
  <div class="page-wrap menu-mgmt-page">
    <div class="mm-head">
      <div style="min-width:0">
        <div class="mm-title-line">
          <h1 class="page-title" style="margin:0">菜单管理</h1>
          <span class="mm-count-pill">{{ spaceMenus.length }} 个节点</span>
          <span v-if="hiddenCount" class="mm-hidden-pill">{{ hiddenCount }} 个隐藏</span>
        </div>
        <div class="mm-sub-line">
          <span class="live-dot"></span>
          左侧菜单面板即为实时预览：拖拽手柄排序、改名或挂载视图后左侧立即同步 · 分组支持多级嵌套，点分组行即可展开/收起
        </div>
      </div>
      <NSpace wrap :size="8" align="center">
        <div style="display:flex;align-items:center;gap:6px">
          <span class="mm-label">管理空间</span>
          <NSelect v-model:value="activeSubId" :options="subsystemOptions" style="width:210px" size="small" />
        </div>
        <NButton size="small" secondary type="primary" ghost @click="openMountModal(null)" v-if="canUseLibrary">
          <template #icon><AppIcon name="Layers" :size="14" /></template>{{ canEditSpace ? '挂载视图' : '挂载到我的菜单' }}
        </NButton>
        <NButton size="small" secondary v-if="canUseLibrary" @click="openModal(null, null, 'GROUP', 'USER')">
          <template #icon><AppIcon name="FolderPlus" :size="14" /></template>我的分组
        </NButton>
        <NButton size="small" secondary type="primary" v-if="canEditSpace" @click="openModal(null, null, 'GROUP')">
          <template #icon><AppIcon name="FolderPlus" :size="14" /></template>新建分组
        </NButton>
        <NButton size="small" type="primary" v-if="canEditSpace" @click="openModal(null, null, 'PAGE')">
          <template #icon><AppIcon name="Plus" :size="15" /></template>新建菜单项
        </NButton>
      </NSpace>
    </div>

    <NAlert v-if="!canEditSpace" type="info" :bordered="false" style="margin-bottom:14px">
      当前空间的公共菜单骨架仅空间所有者或管理员可改。你可以点击「挂载到我的菜单」把自己的研习卷挂进本空间（带「我的」标识、仅你可见，排在公共菜单之后），也可用「我的分组」整理并拖拽排序自己的个人菜单。
    </NAlert>

    <div class="mm-layout">
      <div class="paper-card mm-tree-card">
        <div class="mm-tree-head">
          <div style="display:flex;align-items:center;gap:10px">
            <strong>菜单结构</strong>
            <span class="mm-muted-sm">{{ activeSpaceName }} · {{ spaceMenus.length - hiddenCount }} 项在左侧显示</span>
          </div>
          <NSpace size="small" align="center">
            <span class="mm-legend"><i class="dot dot-v"></i>视图/路由</span>
            <span class="mm-legend"><i class="dot dot-b"></i>内置页</span>
            <NButton size="tiny" quaternary @click="expandedKeys = spaceMenus.map(m => Number(m.id))">全部展开</NButton>
            <NButton size="tiny" quaternary @click="expandedKeys = []">全部收起</NButton>
          </NSpace>
        </div>
        <div class="mm-tree-body">
          <!-- 无节点时不渲染 NTree，避免它自带的「无数据」插画与下方 AppEmpty 叠加成两个空标记 -->
          <NTree
            v-if="treeData.length"
            v-model:expanded-keys="expandedKeys"
            :data="treeData"
            :draggable="(canEditSpace || canUseLibrary) && rowDragEnabled"
            block-line
            block-node
            :expand-on-click="true"
            :render-label="renderLabel"
            :render-suffix="renderSuffix"
            :allow-drop="onAllowDrop"
            @dragstart="onTreeDragStart"
            @dragend="() => { draggingKey = null; rowDragEnabled = false }"
            @drop="onTreeDrop"
          />
          <AppEmpty v-else-if="!loading" description="该空间暂无菜单节点，点击右上角「新建分组」或「挂载视图」创建" style="padding:40px 0" />
        </div>
        <div class="mm-tree-foot">
          操作提示：点击分组名称或小箭头展开/收起；按住名称左侧手柄拖拽排序或移入同层分组（公共骨架在前，「我的」个人菜单在后，互不干扰）
        </div>
      </div>

      <div class="paper-card mm-side-card">
        <div class="mm-side-head">
          <strong>未挂到本空间的视图</strong>
          <span class="mm-uv-badge">{{ unlinkedViews.length }}</span>
        </div>
        <div class="mm-uv-search">
          <NInput v-model:value="uvKeyword" size="small" clearable placeholder="筛选视图名称…">
            <template #prefix><AppIcon name="Search" :size="13" /></template>
          </NInput>
          <div class="mm-muted-sm" style="margin-top:8px;line-height:1.55">未挂到本空间菜单的视图。菜单只是快捷方式：可直接「打开」，也可挂到本空间或其它空间；同一视图多处挂载共享同一张卷。</div>
        </div>
        <div class="mm-unlinked-list">
          <div v-for="v in filteredUnlinkedViews" :key="v.id" class="mm-uv-row">
            <div class="mm-uv-ico"><AppIcon :name="v.icon || 'Layers'" :size="15" /></div>
            <div style="flex:1; min-width:0">
              <div class="mm-uv-name" :title="v.name">{{ v.name }}</div>
              <div class="mm-muted-sm">#{{ v.id }}</div>
              <div v-if="otherMountsOfView(v).length" class="mm-muted-sm" style="margin-top:2px; color:var(--brand)">
                已挂{{ otherMountsOfView(v).length }}处：{{ otherMountsOfView(v).map(x => x.text).slice(0, 2).join('、') }}{{ otherMountsOfView(v).length > 2 ? '…' : '' }}
              </div>
            </div>
            <div style="display:flex; flex-direction:column; gap:4px; flex-shrink:0">
              <NButton size="tiny" quaternary type="primary" @click="router.push(`/view/${v.id}`)">打开</NButton>
              <NButton v-if="canUseLibrary" size="tiny" secondary @click="openMountModal(v)">挂载</NButton>
            </div>
          </div>
          <AppEmpty v-if="!filteredUnlinkedViews.length" size="small" :description="uvKeyword ? '没有匹配筛选条件的视图' : '当前可见视图均已挂到菜单'" style="padding:22px 0" />
        </div>
        <div class="mm-side-foot">
          <NButton size="small" secondary block @click="router.push('/views')">前往视图管理 →</NButton>
          <NButton v-if="canAdminMenu" size="tiny" quaternary block @click="router.push('/system')">子系统与权限治理 →</NButton>
        </div>
      </div>
    </div>

    <!-- 新建 / 编辑菜单节点（Naive UI 组件） -->
    <NModal v-model:show="showModal" preset="card" :title="(editForm.id ? '编辑菜单节点' : (editForm.nodeType === 'GROUP' ? '新建分组目录' : '新建菜单项')) + (editForm.scopeType === 'USER' ? '（我的个人菜单）' : '（公共骨架）')" style="width:min(580px, 94vw)" :bordered="false">
      <NForm label-placement="top">
        <div style="display:grid; grid-template-columns: 1.2fr 1fr; gap:12px">
          <NFormItem label="节点类型">
            <SegmentedSlider v-model="editForm.nodeType" :items="nodeTypeItems" :disabled="!!editForm.id" />
          </NFormItem>
          <NFormItem label="菜单所属空间" :feedback="editForm.id ? '已有菜单不跨空间迁移，避免子菜单归属错乱' : ''">
            <NSelect v-model:value="editForm.subsystemId" :options="editForm.scopeType === 'USER' ? subsystemOptions : writableSubsystemOptions" :disabled="!!editForm.id" @update:value="() => { editForm.parentId = null }" />
          </NFormItem>
        </div>
        <NFormItem label="上级分组（仅分组目录可作为父级；不选则放在空间根级，视图/页面下不可挂子菜单）">
          <NSelect v-model:value="editForm.parentId" :options="parentSelectOptions" filterable />
        </NFormItem>
        <div style="display:grid; grid-template-columns: 1.5fr 1fr; gap:12px">
          <NFormItem label="菜单标题（左侧完整展示，不再截断为 4 字）">
            <NInput v-model:value="editForm.title" placeholder="如 高频错题精选 / 数据结构专项" />
          </NFormItem>
          <NFormItem label="图标">
            <IconPicker v-model:value="editForm.icon" />
          </NFormItem>
        </div>

        <template v-if="editForm.nodeType === 'PAGE'">
          <NFormItem label="菜单项点击后打开什么？">
            <SegmentedSlider v-model="editForm.targetKind" :items="targetKindItems" />
          </NFormItem>
          <NFormItem v-if="editForm.targetKind === 'view'" label="选择要挂载的视图（菜单只是快捷方式：URL 使用视图数字 ID，可多处挂载并共享同一张卷）">
            <NSelect :value="editForm.viewKey || null" :options="editViewOptions" filterable placeholder="搜索视图名称…" @update:value="onPickView" />
          </NFormItem>
          <NFormItem v-else-if="editForm.targetKind === 'system'" label="选择系统页面">
            <NSelect v-model:value="editForm.viewKey" :options="systemPageOptions" filterable placeholder="选择内置功能页" />
          </NFormItem>
          <NFormItem v-else label="自定义路由地址">
            <NInput v-model:value="editForm.customUrl" placeholder="/view/19 或 /drill?scope=302" />
          </NFormItem>
        </template>

        <NFormItem label="暂时不在左侧显示（隐藏后保留在菜单管理页，可随时恢复）">
          <NSwitch v-model:value="editForm.hidden" />
        </NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showModal = false">取消</NButton>
          <NButton type="primary" :loading="saving" @click="saveModal">保存菜单</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 删除确认（NModal 确认，绝不使用原生 confirm） -->
    <NModal v-model:show="delModalShow" preset="card" title="删除菜单节点" style="width:min(440px, 92vw)" :bordered="false">
      <div v-if="pendingDelete" style="font-size:13.5px;line-height:1.7;color:var(--ink-primary)">
        确定从菜单中删除「<b>{{ pendingDelete.title }}</b>」吗？
      </div>
      <div v-if="pendingDelete" style="margin-top:12px;padding:10px 12px;border-radius:8px;background:var(--brand-soft);font-size:12.5px;color:var(--ink-secondary);line-height:1.6">
        <div v-if="pendingDeleteImpact.descCount">该节点下有 {{ pendingDeleteImpact.descCount }} 个子菜单会一并从菜单树移除。</div>
        此操作<b>只撤掉菜单入口，不会删除视图、题单、作答记录或题目本身</b>，被解绑的视图会出现在右侧列表，可随时重新挂载。
        <div v-if="pendingDeleteImpact.otherMounts.length" style="margin-top:6px; color:var(--ink-primary)">
          同一视图还有 {{ pendingDeleteImpact.otherMounts.length }} 个其它菜单入口，删除本入口后它们<b>不受影响</b>：
          <div style="margin-top:4px; color:var(--ink-secondary)">{{ pendingDeleteImpact.otherMounts.map(x => x.text).slice(0, 4).join('；') }}</div>
        </div>
      </div>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="delModalShow = false">取消</NButton>
          <NButton type="error" :loading="deleting" @click="confirmRemoveMenu">确认删除</NButton>
        </NSpace>
      </template>
    </NModal>

    <MountViewToMenuModal
      v-model:show="mountModalShow" :preset-view="mountPresetView"
      :preset-sub-id="activeSubId" :preset-parent-id="mountPresetParentId"
      @saved="() => reloadMenus(true)"
    />
  </div>
</template>

<style scoped>
.menu-mgmt-page { max-width: 1440px; }
.mm-head { display: flex; justify-content: space-between; align-items: flex-end; gap: 16px; flex-wrap: wrap; margin-bottom: 16px; }
.mm-title-line { display: flex; align-items: center; gap: 10px; }
.mm-count-pill { font-size: 12px; color: var(--ink-muted); background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 20px; padding: 2px 10px; }
.mm-hidden-pill { font-size: 12px; color: var(--ink-muted); background: var(--paper-bg-soft); border-radius: 20px; padding: 2px 10px; }
.mm-sub-line { display: flex; align-items: center; gap: 8px; font-size: 12.5px; margin-top: 8px; }
.live-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--nav-accent); box-shadow: 0 0 0 3px var(--brand-soft); flex-shrink: 0; }
.mm-label { font-size: 12.5px; color: var(--ink-secondary); }
.mm-muted-sm { font-size: 11.5px; color: var(--ink-muted); }

.mm-layout { display: grid; grid-template-columns: minmax(0, 1fr) 336px; gap: 16px; align-items: start; }
@media (max-width: 1080px) { .mm-layout { grid-template-columns: 1fr; } }
.mm-tree-card, .mm-side-card { padding: 14px 16px; overflow: hidden; }
.mm-tree-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 10px; padding-bottom: 10px; border-bottom: 1px solid var(--border-soft); }
.mm-tree-head strong { font-size: 14px; color: var(--ink-primary); }
.mm-legend { font-size: 11px; color: var(--ink-muted); display: inline-flex; align-items: center; gap: 4px; }
.dot { width: 6px; height: 6px; border-radius: 50%; display: inline-block; }
.dot-v { background: var(--nav-accent); }
.dot-b { background: #d49a2a; }
.mm-tree-body { max-height: calc(100vh - 265px); overflow-y: auto; padding: 2px 0; }
.mm-tree-foot { margin-top: 10px; padding-top: 10px; border-top: 1px dashed var(--border-soft); font-size: 11.5px; color: var(--ink-muted); }

.mm-tree-body :deep(.n-tree-node) { margin-bottom: 2px; border-radius: 8px; }
.mm-tree-body :deep(.n-tree-node-content) { min-height: 34px; border-radius: 8px; padding-right: 6px; }
.mm-tree-body :deep(.mm-label-wrap) { display: flex; align-items: center; gap: 8px; min-width: 0; }
.mm-dot { width: 6px; height: 6px; border-radius: 50%; flex-shrink: 0; display: inline-block; }
.mm-node-name { font-size: 13.5px; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mm-node-name.is-hidden { color: var(--ink-muted); }
.mm-child-count { font-size: 11px; color: var(--ink-muted); background: var(--paper-bg-soft); padding: 0 6px; border-radius: 8px; flex-shrink: 0; }

.mm-row-ops { display: flex; align-items: center; gap: 2px; opacity: 0; transition: opacity .12s; }
.mm-tree-body :deep(.n-tree-node:hover .mm-row-ops), .mm-row-ops:focus-within { opacity: 1; }
.mm-row-ops :deep(.mm-op-btn) { opacity: 1; }

.mm-side-head { display: flex; justify-content: space-between; align-items: center; }
.mm-side-head strong { font-size: 14px; color: var(--ink-primary); }
.mm-uv-badge { background: var(--brand-soft); color: var(--nav-accent); font-size: 11.5px; font-weight: 700; border-radius: 10px; padding: 1px 8px; }
.mm-uv-search { margin-top: 12px; }
.mm-unlinked-list { margin-top: 10px; max-height: 50vh; overflow-y: auto; display: flex; flex-direction: column; gap: 4px; }
.mm-uv-row { display: flex; align-items: center; gap: 10px; padding: 8px 8px; border-radius: 8px; transition: background .12s; }
.mm-uv-row:hover { background: var(--paper-card-hover); }
.mm-uv-ico { width: 28px; height: 28px; border-radius: 7px; background: var(--paper-bg-soft); color: var(--ink-muted); display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.mm-uv-name { font-weight: 550; font-size: 12.5px; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mm-side-foot { margin-top: 12px; padding-top: 10px; border-top: 1px solid var(--border-soft); display: flex; flex-direction: column; gap: 4px; }
</style>

<!-- h() 渲染函数生成的行内节点不携带本组件 scoped 属性，这里用 mm- 专属前缀的非 scoped 规则保证样式 100% 命中 -->
<style>
.menu-mgmt-page .mm-sub-line { color: var(--ink-secondary) !important; font-size: 12.5px; margin-top: 8px; }
.menu-mgmt-page .mm-uv-badge { background: var(--brand-soft); color: var(--nav-accent); font-size: 12px; font-weight: 700; border-radius: 10px; padding: 1px 9px; line-height: 18px; min-width: 22px; text-align: center; }
.menu-mgmt-page .mm-dot { width: 6px; height: 6px; min-width: 6px; border-radius: 50%; display: inline-block; vertical-align: middle; }
.menu-mgmt-page .dot-v { background: var(--nav-accent); }
.menu-mgmt-page .mm-label-wrap { display: flex; align-items: center; gap: 8px; min-width: 0; width: 100%; }
.menu-mgmt-page .mm-drag-handle { display: inline-flex; align-items: center; justify-content: center; width: 20px; height: 22px; margin-left: -4px; border-radius: 4px; color: var(--ink-muted); cursor: grab; flex-shrink: 0; opacity: .7; user-select: none; }
.menu-mgmt-page .mm-label-wrap:hover .mm-drag-handle, .menu-mgmt-page .mm-drag-handle:active { opacity: 1; }
.menu-mgmt-page .mm-drag-handle:hover { background: var(--paper-card-hover); color: var(--ink-primary); opacity: 1; }
.menu-mgmt-page .mm-drag-handle:active { cursor: grabbing; }
.menu-mgmt-page .mm-node-name { font-size: 13.5px; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.menu-mgmt-page .mm-node-name.is-hidden { color: var(--ink-muted); text-decoration: line-through; }
.menu-mgmt-page .mm-child-count { font-size: 11px; color: var(--ink-muted); background: var(--paper-bg-soft); padding: 1px 6px; border-radius: 8px; flex-shrink: 0; line-height: 16px; }
.menu-mgmt-page .mm-row-ops { display: flex; align-items: center; gap: 2px; opacity: 0; pointer-events: none; transition: opacity .12s ease; }
.menu-mgmt-page .n-tree-node:hover .mm-row-ops,
.menu-mgmt-page .mm-row-ops:hover,
.menu-mgmt-page .mm-row-ops:focus-within { opacity: 1; pointer-events: auto; }
.menu-mgmt-page .mm-row-ops .mm-op-btn { color: var(--ink-muted); }
.menu-mgmt-page .mm-row-ops .mm-op-btn:hover { color: var(--nav-accent); background: var(--brand-soft); }
.menu-mgmt-page .n-dropdown-menu .n-dropdown-option-body:hover { color: var(--nav-accent); }
</style>
