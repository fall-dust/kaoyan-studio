<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NAvatar, NButton, NResult, NCollapse, NCollapseItem, NDropdown, NTooltip, NInput, NTag, NTree, NEmpty, NScrollbar, NSelect, useMessage } from 'naive-ui'
import type { TreeOption } from 'naive-ui'
import { useAuthStore } from '@/stores/auth'
import { useThemeStore } from '@/stores/theme'
import { useAppStore } from '@/stores/app'
import { viewApi } from '@/api'
import { isCustomView, naturalSortViews } from '@/utils/viewScope'
import AppIcon from '@/components/AppIcon.vue'
import UndoBar from '@/components/UndoBar.vue'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const theme = useThemeStore()
const app = useAppStore()
const message = useMessage()

type PopMode = 'full' | 'group' | 'spaces' | ''
const popMode = ref<PopMode>('')
const popGroupKey = ref<string | number | null>(null)
const menuOpen = computed<boolean>({
  get: () => popMode.value === 'full',
  set: v => { popMode.value = v ? 'full' : '' },
})
function closePop() { popMode.value = ''; popGroupKey.value = null }
const expandedKeys = ref<(string | number)[]>([])
const searchKw = ref('')
const viewKeySet = ref<Set<string>>(new Set())
const allViews = ref<any[]>([])

const FAV_KEY = 'studio_fav_subs'
const favSubIds = ref<number[]>(readFavSubs())
function readFavSubs(): number[] {
  try { const raw = localStorage.getItem(FAV_KEY); if (raw) return JSON.parse(raw) } catch {}
  return []
}
window.addEventListener('studio-fav-subs-changed', ((e: CustomEvent) => { favSubIds.value = e.detail || readFavSubs() }) as EventListener)

// 总览态下的跨空间概览入口；进入具体空间后图标轨完全由该空间菜单树驱动
const overviewRailItems = [
  { to: '/', label: '首页', icon: 'Home', key: 'home' },
  { to: '/bank-admin', label: '题库', icon: 'Database', key: 'bank' },
  { to: '/papers', label: '试卷', icon: 'BookOpen', key: 'papers' },
  { to: '/views', label: '视图', icon: 'Layers', key: 'views' },
  { to: '/knowledge', label: '笔记', icon: 'NotebookPen', key: 'kb' },
]

function subCode(sid?: number | null): string | null {
  if (!sid) return null
  const s = app.subsystems.find((x: any) => x.id === sid)
  return s ? String((s as any).code || '') : null
}
function subScope(sid?: number | null): string | null {
  const c = subCode(sid)
  if (c === '408') return '408'
  if (c === 'math') return 'math'
  return null
}

// 切换空间：同步空间状态 + URL 参数 + 进入该空间主场页面，清理叠层 toast 只保留当前一条
function onSpaceChange(sid: number | null) {
  app.activeSubsystemId = sid ?? null
  const code = subCode(sid)
  const scope = subScope(sid)
  const next: Record<string, any> = { ...route.query }
  delete next.scope
  delete next.space
  delete next.cat
  let targetPath = route.path
  const name = app.subsystems.find((x: any) => x.id === sid)?.name || code || ''
  message.destroyAll()

  if (!sid || !code) {
    message.info('已进入全部空间（总览）')
    if (targetPath.startsWith('/view/')) targetPath = '/'
  } else if (scope) {
    next.scope = scope
    // 408 / 数学之间切换时保留当前同类功能页（如错题池↔错题池），只切 scope；
    // 从知识库 / 主题等非训练页或单卷页切入时，落到本空间首个专属菜单页（空间主场）
    const nonSpacePaths = ['/knowledge', '/theme', '/system', '/bank-admin', '/data', '/logs', '/card-modules']
    if (nonSpacePaths.includes(targetPath) || targetPath.startsWith('/view/')) {
      const firstUrl = firstLeafUrlFromTree(spaceDrawerTree.value)
      if (firstUrl) {
        const u = new URL(firstUrl, window.location.origin)
        targetPath = u.pathname
        u.searchParams.forEach((v, k) => { next[k] = v })
      } else {
        targetPath = '/my'
      }
    }
    next.scope = scope
    message.success(`已进入「${name}」空间`)
  } else if (code === 'kb') {
    targetPath = '/knowledge'
    next.space = 'kb'
    message.success('已进入「知识库」空间')
  } else {
    // 英语 / 公共等空间：进入本空间首个专属菜单页（无则去通用视图库），并展开空间菜单
    const firstUrl = firstLeafUrlFromTree(spaceDrawerTree.value)
    if (firstUrl) {
      const u = new URL(firstUrl, window.location.origin)
      targetPath = u.pathname
      u.searchParams.forEach((v, k) => { next[k] = v })
    } else {
      targetPath = '/views'
    }
    next.space = code
    closePop()
    message.success(`已进入「${name}」空间`)
  }
  router.replace({ path: targetPath, query: next }).catch(() => {})
}

// 反向同步：当通过带 scope 的链接/浏览器前进后退进入页面时，顶栏空间选择器自动保持一致
function syncSubFromUrlScope() {
  const s = route.query.scope
  if (s !== '408' && s !== 'math') return
  if (subScope(app.activeSubsystemId) === s) return
  const hit = app.subsystems.find((x: any) => (x as any).code === s)
  if (hit) app.activeSubsystemId = hit.id
}
watch(() => route.query.scope, () => syncSubFromUrlScope())

onMounted(async () => {
  const savedSid = Number(localStorage.getItem('studio_active_sub') || '0')
  await app.loadNav()
  if (savedSid && app.subsystems.some(s => s.id === savedSid)) app.activeSubsystemId = savedSid
  syncSubFromUrlScope()
  app.loadBanks().catch(() => {})
  app.startUndoPolling()
  try {
    const vs = await viewApi.list()
    allViews.value = vs || []
    viewKeySet.value = new Set((vs || []).map(v => v.viewKey))
  } catch {}
})
watch(() => app.activeSubsystemId, (sid) => {
  if (sid) localStorage.setItem('studio_active_sub', String(sid))
  else localStorage.removeItem('studio_active_sub')
})
watch(() => auth.user, (u) => {
  if (!u) app.stopUndoPolling()
})

function resolveMenuRoute(viewKey?: string | null, subsystemId?: number | null) {
  if (!viewKey) return null
  const sc = subScope(subsystemId)
  const scopePaths: Record<string, string> = {
    drill: '/drill', pool: '/pool', 'math-log': '/judge-log', 'judge-log': '/judge-log',
    kpmap: '/kpmap', my: '/my', stats: '/stats',
  }
  if (scopePaths[viewKey]) {
    return scopePaths[viewKey] + (sc ? `?scope=${sc}` : '')
  }
  const fixed: Record<string, string> = {
    'bank-admin': '/bank-admin',
    knowledge: subsystemId === 3 ? '/knowledge?space=kb' : '/knowledge',
    'card-modules': '/card-modules',
    logs: '/logs',
    data: '/data',
    system: '/system',
    papers: '/papers',
    views: '/views',
    theme: '/theme',
    profile: '/profile',
    'ai-studio': '/ai/studio',
    'ai-chat': '/ai/chat',
  }
  if (fixed[viewKey]) return fixed[viewKey]
  if (viewKeySet.value.has(viewKey)) {
    const v = allViews.value.find(x => x.viewKey === viewKey)
    if (v) return `/view/${v.id}`
    return `/view/${encodeURIComponent(viewKey)}`
  }
  return `/menu-view/${encodeURIComponent(viewKey)}`
}

function parseMenuConfig(m: any): Record<string, any> {
  const rawCfg = m?.config ?? m?.configJson
  if (!rawCfg) return {}
  if (typeof rawCfg === 'object') return rawCfg as Record<string, any>
  try { return JSON.parse(String(rawCfg)) } catch { return {} }
}
function mergeUrlQuery(baseUrl: string, extra?: Record<string, any>): string {
  if (!extra || !Object.keys(extra).length) return baseUrl
  const u = new URL(baseUrl, window.location.origin)
  for (const [k, v] of Object.entries(extra)) {
    if (v == null) u.searchParams.delete(k)
    else u.searchParams.set(k, String(v))
  }
  return u.pathname + u.search
}
function menuNodeToUrl(m: any): string {
  const base = resolveMenuRoute(m.viewKey, m.subsystemId) || '/views'
  return mergeUrlQuery(base, parseMenuConfig(m).query)
}
function firstLeafUrlFromTree(nodes: TreeOption[]): string | null {
  for (const n of nodes as any[]) {
    if (n.raw?.viewKey) return menuNodeToUrl(n.raw)
    if (n.children?.length) {
      const r = firstLeafUrlFromTree(n.children)
      if (r) return r
    }
  }
  return null
}

function goMenuNode(opt: TreeOption) {
  const raw = (opt as any).raw || opt
  if ((opt as any).isGroupSpace) return
  if ((opt.children?.length || raw.nodeType === 'GROUP') && !raw.viewKey) return
  if (!raw.viewKey) return
  const r = menuNodeToUrl(raw)
  if (r) {
    closePop()
    router.push(r)
  }
}

const activeSubObj = computed(() => app.subsystems.find(s => s.id === app.activeSubsystemId) || null)
const subsystemOptions = computed(() => {
  const list = favSubIds.value.length ? app.subsystems.filter(s => favSubIds.value.includes(s.id)) : app.subsystems
  return list.map(s => ({ label: s.name, value: s.id }))
})

// 图标轨高亮：同时比对路径与 scope / space / cat 参数，避免同页不同分类同时高亮
function isRailActive(to: string) {
  if (!to) return false
  const [p, qs] = to.split('?')
  if (p === '/') return route.path === '/'
  const pathMatch = route.path === p || route.path.startsWith(p + '/')
  if (!pathMatch) return false
  if (p === '/ai/chat' && route.path.startsWith('/ai/')) return true
  const sp = new URLSearchParams(qs || '')
  const wantScope = sp.get('scope')
  if (wantScope) return String(route.query.scope || '') === wantScope
  const wantSpace = sp.get('space')
  if (wantSpace) {
    if (String(route.query.space || '') !== wantSpace) return false
    const wantCat = sp.get('cat')
    return wantCat ? String(route.query.cat || '') === wantCat : !route.query.cat
  }
  const wantCat = sp.get('cat')
  if (wantCat) return String(route.query.cat || '') === wantCat
  return true
}

// 菜单浮层三区分离：我的定制视图 / 空间专属菜单树 / 公共全局入口（折叠收纳）
function isCustomViewMenu(m: any): boolean {
  if (!m.viewKey || !viewKeySet.value.has(m.viewKey)) return false
  const v = allViews.value.find(x => x.viewKey === m.viewKey)
  return v ? isCustomView(v) : false
}
function compareMenuSibling(a: any, b: any): number {
  const ra = a.raw || a
  const rb = b.raw || b
  const ya = String(a.title || '').match(/(?:19|20)\d{2}/)
  const yb = String(b.title || '').match(/(?:19|20)\d{2}/)
  if (ya && yb && ra.nodeType !== 'GROUP' && rb.nodeType !== 'GROUP' && Number(ya[0]) !== Number(yb[0])) {
    return Number(ya[0]) - Number(yb[0])
  }
  const so = Number(ra.sortOrder || 0) - Number(rb.sortOrder || 0)
  if (so !== 0) return so
  return Number(ra.id || 0) - Number(rb.id || 0)
}
function buildSpaceMenuNodes(flat: any[]): TreeOption[] {
  const map = new Map<number, TreeOption>()
  const roots: TreeOption[] = []
  for (const m of flat) {
    if (m.hidden) continue
    map.set(m.id, {
      key: m.id, label: m.title, title: m.title, icon: m.icon,
      viewKey: m.viewKey, nodeType: m.nodeType, subsystemId: m.subsystemId,
      isLeaf: true, raw: m,
    } as any)
  }
  for (const m of flat) {
    if (m.hidden) continue
    const node = map.get(m.id) as any
    if (!node) continue
    if (m.parentId && map.has(m.parentId)) {
      const parent = map.get(m.parentId) as any
      if (!parent.children) parent.children = []
      parent.children.push(node)
    } else {
      roots.push(node)
    }
  }
  // 挂载完 children 后再判定 isLeaf，并按年份自然序 + sortOrder 排序
  for (const node of Array.from(map.values()) as any[]) {
    node.children?.sort(compareMenuSibling)
    node.isLeaf = !(node.children && node.children.length)
  }
  roots.sort(compareMenuSibling)
  return roots
}

const spaceDrawerTree = computed<TreeOption[]>(() => {
  const sid = app.activeSubsystemId
  if (sid) {
    const flat = (app.flatMenus || []).filter(m => m.subsystemId === sid && !isCustomViewMenu(m))
    return buildSpaceMenuNodes(flat)
  }
  const visibleSubs = (favSubIds.value.length ? app.subsystems.filter(s => favSubIds.value.includes(s.id)) : app.subsystems)
    .filter(s => subCode(s.id) !== 'global')
  const roots: TreeOption[] = []
  for (const s of visibleSubs) {
    const flat = (app.flatMenus || []).filter(m => m.subsystemId === s.id && !isCustomViewMenu(m))
    const children = buildSpaceMenuNodes(flat)
    if (!children.length) continue
    roots.push({
      key: `space-${s.id}`, label: s.name, title: s.name, viewKey: null,
      subsystemId: s.id, children, isLeaf: false, isGroupSpace: true,
    } as any)
  }
  return roots
})

// 当前空间真正的「独有 / 本空间定制视图」：严格 subsystemId 等于当前空间，不再混入无归属的公共视图
const myCustomViewsInPop = computed<any[]>(() => {
  const sid = app.activeSubsystemId
  const list = allViews.value.filter(v =>
    isCustomView(v) && (!sid || (v.subsystemId != null && Number(v.subsystemId) === Number(sid)))
  )
  return naturalSortViews(list, false)
})
// 跨空间通用视图（subsystemId 为空）：归入底部公共折叠区，不冒充空间独有视图
const publicCustomViewsInPop = computed<any[]>(() => {
  const subIds = new Set(app.subsystems.map(s => Number(s.id)))
  return naturalSortViews(allViews.value.filter(v => isCustomView(v) && (v.subsystemId == null || !subIds.has(Number(v.subsystemId)))), false)
})

interface RailEntry {
  key: string
  label: string
  icon: string
  to?: string
  overviewTo?: string
  groupKey?: string | number
  isGroup?: boolean
  tip: string
}
/** 年份卷这类大分组背后本来就有试卷库总览页，不能退化成只有子菜单列表 */
function isPaperOverviewGroup(root: any): boolean {
  const t = `${root?.raw?.title || root?.title || ''} ${root?.raw?.shortLabel || ''}`
  if (/复现|错题/.test(t)) return false
  if (/真题卷|试卷库|试卷目录|整卷/.test(t)) return true
  const kids = root?.children || []
  return kids.length >= 6 && kids.filter((c: any) => /(?:19|20)\d{2}/.test(String(c.label || ''))).length >= 6
}
function paperOverviewTo(): string {
  const sc = subScope(app.activeSubsystemId)
  if (sc) return `/papers?scope=${sc}`
  if (subCode(app.activeSubsystemId) === 'eng') return '/papers?space=eng'
  return '/papers'
}
function railShortLabel(title: string, shortLabel?: string | null): string {
  const s = String(shortLabel || '').trim()
  if (s.length >= 2 && s.length <= 4) return s
  const t = String(title || '').trim().replace(/^\d{4}\s*年?\s*/, '').replace(/\s+/g, '')
  return (t || s || '菜单').slice(0, 4)
}
function shortGroupRailLabel(title: string, shortLabel?: string | null): string {
  if (shortLabel) return String(shortLabel).slice(0, 4)
  const t = String(title || '').replace(/^\s*(408|数学（二）|数学二|数学)\s*/, '').replace(/\s+/g, '')
  return (t || '菜单').slice(0, 4)
}
// 空间专属图标轨：完全由当前空间菜单树投影——小分组的子项直达、大分组（如年份真题卷）折叠成 1 个集合入口
const spaceRailItems = computed<RailEntry[]>(() => {
  if (!app.activeSubsystemId) {
    return overviewRailItems.map(x => ({ key: x.key, label: x.label, icon: x.icon, to: x.to, tip: x.label }))
  }
  const out: RailEntry[] = []
  const seen = new Set<string>()
  const pushLeaf = (m: any) => {
    const k = `leaf-${m.id}`
    if (seen.has(k)) return
    seen.add(k)
    out.push({ key: k, label: railShortLabel(m.title, m.shortLabel), icon: m.icon || 'FileText', to: menuNodeToUrl(m), tip: m.title })
  }
  for (const root of spaceDrawerTree.value as any[]) {
    if (root.isGroupSpace) continue
    const raw = root.raw || root
    if (!root.children?.length) {
      if (raw.viewKey) pushLeaf(raw)
      continue
    }
    if (root.children.length <= 6) {
      for (const child of root.children) {
        const cm = child.raw || child
        if (cm.viewKey) pushLeaf(cm)
      }
    } else {
      const overviewTo = isPaperOverviewGroup(root) ? paperOverviewTo() : undefined
      out.push({
        key: `grp-${root.key}`, groupKey: root.key, isGroup: true, overviewTo,
        label: shortGroupRailLabel(raw.title, raw.shortLabel), icon: raw.icon && raw.icon !== 'Menu' ? raw.icon : 'BookOpen',
        tip: overviewTo ? `${raw.title}（点击进入试卷总览与新建/管理；右上角小箭头展开年份快捷列表）` : `${raw.title}（点击展开该分组，再点收起）`,
      })
    }
  }
  if (!out.length) {
    const emptyItems = [{ key: 'sp-empty-views', label: '视图库', icon: 'Layers', to: '/views', tip: '当前空间暂未配置专属菜单，前往视图与挂载选用页面' }]
    if (auth.hasPerm('user:manage') || auth.hasPerm('system:admin')) {
      emptyItems.push({ key: 'sp-empty-menus', label: '配菜单', icon: 'Settings', to: '/system', tip: '前往子系统与权限治理配置本空间菜单' })
    }
    return emptyItems
  }
  return out.slice(0, 10)
})
const spaceBadgeText = computed(() => {
  const s = activeSubObj.value
  if (!s) return '览'
  const c = String(s.code || '')
  if (c === 'kb') return '知'
  if (c === 'math') return '数'
  if (c === 'eng') return '英'
  if (c === 'global') return '公'
  if (/^\d+$/.test(c)) return c.slice(0, 3)
  const clean = String(s.name || c).replace(/[\s\d（(].*$/, '')
  return (clean || s.name || '空')[0] || '空'
})
function toggleGroupPop(groupKey?: string | number | null) {
  if (groupKey == null) return
  if (popMode.value === 'group' && popGroupKey.value === groupKey) {
    closePop()
    return
  }
  popGroupKey.value = groupKey
  popMode.value = 'group'
}
function groupRailActive(item: RailEntry): boolean {
  return (popMode.value === 'group' && popGroupKey.value === item.groupKey)
    || Boolean(item.overviewTo && isRailActive(item.overviewTo))
}
function onSpaceRailClick(item: RailEntry) {
  if (item.isGroup) {
    if (item.overviewTo) {
      // 试卷类大分组主按钮直达总览卡片页；年份快捷列表由小箭头单独展开
      closePop()
      router.push(item.overviewTo)
      return
    }
    // 其它无总览页的大分组：只打开本分组子项浮层，重复点击收起
    toggleGroupPop(item.groupKey)
    return
  }
  closePop()
  if (item.to) router.push(item.to)
}
function goGroupOverview(target: string) {
  closePop()
  router.push(target)
}
function toggleSpacePop() {
  if (popMode.value === 'spaces') { closePop(); return }
  closePop()
  popMode.value = 'spaces'
}
function badgeOfSpace(s: any): string {
  if (!s) return '览'
  const c = String(s.code || '')
  if (c === 'kb') return '知'
  if (c === 'math') return '数'
  if (c === 'eng') return '英'
  if (c === 'global') return '公'
  if (/^\d{3}$/.test(c)) return c
  const clean = String(s.name || c).replace(/[\s\d（(].*$/, '')
  return (clean || s.name || '空')[0] || '空'
}
const popGroupNode = computed<any>(() => {
  if (popMode.value !== 'group' || popGroupKey.value == null) return null
  const findNode = (nodes: any[]): any => {
    for (const n of nodes) {
      if (n.key === popGroupKey.value) return n
      if (n.children?.length) { const r = findNode(n.children); if (r) return r }
    }
    return null
  }
  return findNode(spaceDrawerTree.value as any[])
})
const popGroupOverviewTo = computed(() => {
  const n = popGroupNode.value
  return n && isPaperOverviewGroup(n) ? paperOverviewTo() : ''
})
function openFullMenuFromGroup() {
  const k = popGroupKey.value
  if (k != null && !expandedKeys.value.includes(k)) expandedKeys.value = [...expandedKeys.value, k]
  popGroupKey.value = null
  popMode.value = 'full'
}
function selectSpaceFromPanel(sid: number | null) {
  closePop()
  onSpaceChange(sid)
}

// 全局公共快捷入口（收进底部折叠区，不再平铺顶在空间菜单头上）
const globalQuickItems = [
  { label: '题库工作台', to: '/bank-admin', viewKey: 'bank-admin' },
  { label: '试卷库', to: '/papers', viewKey: 'papers' },
  { label: '视图与挂载', to: '/views', viewKey: 'views' },
  { label: '数据管理', to: '/data', viewKey: 'data', permsAny: ['content:write'] },
  { label: '错题复现总览', to: '/drill', viewKey: 'drill' },
  { label: '菜单与权限', to: '/system', viewKey: 'system', permsAny: ['user:manage', 'role:manage', 'system:admin'] },
].map(x => ({ permsAny: null as string[] | null, ...x }))
const visibleGlobalQuickItems = computed(() =>
  globalQuickItems.filter(q => !q.permsAny || q.permsAny.some(p => auth.hasPerm(p))),
)
const routePermAllowed = computed(() => {
  const perms = route.meta.permsAny as string[] | undefined
  if (!perms || !perms.length) return true
  return perms.some(p => auth.hasPerm(p))
})

// 公共工作区（code=global）与无子系统归属的其余菜单链接，归入公共折叠区
const publicMenuLinks = computed<any[]>(() => {
  const quickKeys = new Set(globalQuickItems.map(q => q.viewKey))
  return (app.flatMenus || [])
    .filter(m => !m.hidden && m.nodeType !== 'GROUP' && (subCode(m.subsystemId) === 'global' || !m.subsystemId) && (!m.viewKey || !quickKeys.has(m.viewKey)))
    .sort(compareMenuSibling)
})

const treeRenderKey = computed(() => `${app.activeSubsystemId || 'all'}-${app.flatMenus.length}`)
const defaultExpandedKeys = computed<(string | number)[]>(() => {
  // 完整菜单默认只展开小分组；年份真题卷等大分组默认收起，避免一打开铺满整屏
  const keys: (string | number)[] = []
  const walk = (nodes: TreeOption[], depth: number) => {
    for (const n of nodes as any[]) {
      if (n.children?.length && n.children.length <= 6) {
        if (depth === 0 || n.isLeaf === false) { keys.push(n.key); walk(n.children, depth + 1) }
      }
    }
  }
  walk(spaceDrawerTree.value, 0)
  return keys
})
watch(defaultExpandedKeys, (v) => { expandedKeys.value = [...v] }, { immediate: true })

function goViewItem(v: any) {
  router.push(`/view/${v.id}`)
  menuOpen.value = false
}
function goPublicMenu(m: any) {
  if (!m.viewKey) return
  const r = menuNodeToUrl(m)
  if (r) { router.push(r); menuOpen.value = false }
}

function renderTreeLabel(info: { option: TreeOption }) {
  const opt: any = info.option
  return opt.label as string
}

async function doLogout() {
  await auth.logout()
  message.success('已退出登录')
  router.push('/login')
}

const userOptions = computed(() => [
  { label: '学习中心', key: 'my' },
  { label: '个人资料', key: 'profile' },
  { label: '主题中心', key: 'theme' },
  { type: 'divider', key: 'd1' },
  { label: '退出登录', key: 'logout' },
])

function onUserSelect(key: string) {
  if (key === 'logout') doLogout()
  else if (key === 'theme') router.push('/theme')
  else if (key === 'profile') router.push('/profile')
  else router.push('/my')
}

function doSearch() {
  if (!searchKw.value.trim()) return
  router.push({ path: '/bank-admin', query: { kw: searchKw.value.trim() } })
  searchKw.value = ''
}

// 点击浮层以外任意区域（含顶栏、图标轨空白、正文）、按 Esc、路由跳转时自动关闭
function onDocPointerDown(e: PointerEvent) {
  if (!popMode.value) return
  const el = e.target as Element | null
  if (!el || !(el instanceof Element)) return
  if (el.closest('.menu-pop, .rail-space-box, .topbar-menu-trigger, .space-rail-items')) return
  // 放行 Naive UI 挂载到 body 的浮层内部点击（例如浮层内空间下拉选项），避免误关导致选不中
  if (el.closest('.v-binder-follower-container, .n-modal-container, .n-drawer-container, .n-message-container, .n-notification-container')) return
  closePop()
}
function onDocKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape' && popMode.value) closePop()
}
onMounted(() => {
  document.addEventListener('pointerdown', onDocPointerDown, true)
  document.addEventListener('keydown', onDocKeydown)
})
onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', onDocPointerDown, true)
  document.removeEventListener('keydown', onDocKeydown)
})
watch(() => route.fullPath, () => { if (popMode.value) closePop() })
</script>

<template>
  <div class="shell">
    <!-- 72px 图标轨：一空间一轨（空间印章 + 本空间专属导航 + 跨空间公共底座） -->
    <aside class="icon-rail">
      <div class="rail-logo" title="考研书斋总览" @click="router.push('/')">
        <span class="seal">研</span>
      </div>

      <NTooltip placement="right">
        <template #trigger>
          <div class="rail-space-box" :class="{ open: popMode === 'spaces' }" @click="toggleSpacePop">
            <div class="rail-space-badge">{{ spaceBadgeText }}</div>
            <div class="rail-space-cap">空间</div>
          </div>
        </template>
        当前空间：{{ activeSubObj ? activeSubObj.name : '全部空间总览' }}（点击切换空间）
      </NTooltip>

      <div class="rail-space-divider"></div>

      <div class="rail-items space-rail-items">
        <div v-for="item in spaceRailItems" :key="item.key" class="rail-entry-wrap">
          <NTooltip placement="right" :delay="180">
            <template #trigger>
              <div
                class="rail-btn"
                :class="{ active: item.isGroup ? groupRailActive(item) : isRailActive(item.to || '') }"
                @click="onSpaceRailClick(item)"
              >
                <AppIcon :name="item.icon || 'FileText'" :size="19" />
                <span class="rail-label">{{ item.label }}</span>
              </div>
            </template>
            {{ item.tip }}
          </NTooltip>
          <NTooltip v-if="item.isGroup && item.overviewTo" placement="right" :delay="120">
            <template #trigger>
              <NButton
                text size="tiny" class="rail-group-exp"
                :class="{ open: popMode === 'group' && popGroupKey === item.groupKey }"
                :aria-label="`${item.label}快捷列表`"
                data-testid="rail-group-expand"
                @click.stop="toggleGroupPop(item.groupKey)"
              >
                <AppIcon name="ChevronDown" :size="11" />
              </NButton>
            </template>
            展开年份快捷列表
          </NTooltip>
        </div>
      </div>

      <div class="rail-bottom">
        <div class="rail-pub-cap">通用</div>
        <div class="rail-pub-line"></div>
        <NTooltip placement="right">
          <template #trigger>
            <div class="rail-btn" :class="{ active: route.path.startsWith('/ai/') }" @click="router.push('/ai/chat')">
              <AppIcon name="Sparkles" :size="19" />
              <span class="rail-label">AI</span>
            </div>
          </template>
          AI 工作台（跨空间通用）
        </NTooltip>
        <NTooltip placement="right">
          <template #trigger>
            <div class="rail-btn" :class="{ active: route.path === '/theme' }" @click="router.push('/theme')">
              <AppIcon name="Palette" :size="19" />
              <span class="rail-label">主题</span>
            </div>
          </template>
          主题中心（跨空间通用）
        </NTooltip>
        <NTooltip v-if="auth.hasPerm('user:manage') || auth.hasPerm('role:manage') || auth.hasPerm('system:admin')" placement="right">
          <template #trigger>
            <div class="rail-btn" :class="{ active: route.path === '/system' }" @click="router.push('/system')">
              <AppIcon name="Settings" :size="19" />
              <span class="rail-label">治理</span>
            </div>
          </template>
          子系统与权限治理（跨空间通用）
        </NTooltip>
        <NTooltip placement="right">
          <template #trigger>
            <div class="rail-btn" @click="theme.toggleDark()">
              <AppIcon :name="theme.dark ? 'Sun' : 'Moon'" :size="19" />
              <span class="rail-label">{{ theme.dark ? '日间' : '夜间' }}</span>
            </div>
          </template>
          切换明暗自适应
        </NTooltip>
      </div>
    </aside>

    <!-- 主区域 -->
    <div class="main-col">
      <header class="topbar">
        <div class="topbar-left">
          <n-button quaternary circle class="topbar-menu-trigger" @click="menuOpen = !menuOpen" title="展开完整导航菜单">
            <template #icon><AppIcon name="Menu" :size="19" /></template>
          </n-button>
          <n-select
            v-model:value="app.activeSubsystemId"
            :options="subsystemOptions"
            placeholder="全部空间（总览）"
            clearable
            size="small"
            style="width: 210px"
            @update:value="onSpaceChange"
          />
          <span class="top-title">{{ route.meta.title || '书斋' }}</span>
        </div>
        <div class="topbar-right">
          <NInput v-model:value="searchKw" size="small" placeholder="搜题干 / qid / 章节…" clearable class="top-search-input" style="width: 180px; flex-shrink: 0" @keyup.enter="doSearch">
            <template #prefix><AppIcon name="Search" :size="14" /></template>
          </NInput>
          <NButton size="small" secondary type="primary" style="flex-shrink: 0; white-space: nowrap" @click="router.push('/bank-admin')">
            <template #icon><AppIcon name="Library" :size="14" /></template>
            题库管理
          </NButton>
          <NDropdown trigger="click" :options="userOptions" @select="onUserSelect">
            <div class="user-box">
              <NAvatar round :size="30" color="var(--brand)">{{ (auth.user?.displayName || auth.user?.username || '研')[0] }}</NAvatar>
              <span class="user-name">{{ auth.user?.displayName || auth.user?.username }}</span>
              <AppIcon name="ChevronDown" :size="14" />
            </div>
          </NDropdown>
        </div>
      </header>

      <!-- 非遮挡式菜单浮层（left: 86px，绝不遮住 72px 图标轨） -->
      <Transition name="fade">
        <div v-if="popMode" class="menu-pop" :class="{ 'menu-pop-narrow': popMode !== 'full' }">
          <!-- 1. 空间印章：纯空间切换面板 -->
          <template v-if="popMode === 'spaces'">
            <div class="menu-pop-head">
              <span style="font-weight:600; color:var(--ink-primary)">切换空间</span>
              <NButton size="tiny" quaternary circle @click="closePop"><template #icon><AppIcon name="X" :size="14" /></template></NButton>
            </div>
            <NScrollbar style="flex: 1; min-height: 0">
              <div class="space-pop-list">
                <div class="space-pop-item" :class="{ active: !app.activeSubsystemId }" @click="selectSpaceFromPanel(null)">
                  <span class="pop-space-badge">览</span>
                  <div class="space-pop-text"><b>全部空间（总览）</b><span>跨空间综合首页</span></div>
                  <AppIcon v-if="!app.activeSubsystemId" name="Check" :size="15" class="space-check" />
                </div>
                <div
                  v-for="s in app.subsystems"
                  :key="s.id"
                  class="space-pop-item"
                  :class="{ active: app.activeSubsystemId === s.id }"
                  @click="selectSpaceFromPanel(s.id)"
                >
                  <span class="pop-space-badge">{{ badgeOfSpace(s) }}</span>
                  <div class="space-pop-text"><b>{{ s.name }}</b><span>进入「{{ s.name }}」空间专属视图</span></div>
                  <AppIcon v-if="app.activeSubsystemId === s.id" name="Check" :size="15" class="space-check" />
                </div>
              </div>
            </NScrollbar>
          </template>

          <!-- 2. 图标轨大分组：只显示本分组子项 -->
          <template v-else-if="popMode === 'group'">
            <div class="menu-pop-head">
              <div style="display:flex; align-items:center; gap:8px; min-width:0">
                <AppIcon :name="popGroupNode?.icon || 'BookOpen'" :size="17" style="color:var(--brand)" />
                <span style="font-weight:600; color:var(--ink-primary)">{{ popGroupNode?.title || '分组菜单' }}</span>
              </div>
              <NButton size="tiny" quaternary circle @click="closePop"><template #icon><AppIcon name="X" :size="14" /></template></NButton>
            </div>
            <div v-if="popGroupOverviewTo" style="padding: 0 2px 8px">
              <NButton type="primary" secondary block size="small" data-testid="group-paper-overview" @click="goGroupOverview(popGroupOverviewTo)">
                <template #icon><AppIcon name="BookOpen" :size="14" /></template>
                试卷库总览（卡片浏览 · 新建 · 管理）
              </NButton>
            </div>
            <NScrollbar style="flex: 1; min-height: 0">
              <div class="group-leaf-list">
                <div v-for="child in (popGroupNode?.children || [])" :key="child.key" class="group-leaf-row" :class="{ active: child.raw && isRailActive(menuNodeToUrl(child.raw)) }" @click="goMenuNode(child)">
                  <AppIcon :name="child.raw?.icon || 'FileText'" :size="14" />
                  <span style="flex:1; min-width:0; overflow:hidden; text-overflow:ellipsis; white-space:nowrap">{{ child.label }}</span>
                </div>
              </div>
            </NScrollbar>
            <div style="padding-top:8px; border-top:1px solid var(--border-soft)">
              <NButton text size="tiny" type="primary" @click="openFullMenuFromGroup">查看本空间完整菜单 →</NButton>
            </div>
          </template>

          <!-- 3. 顶栏汉堡：完整菜单 -->
          <template v-else>
          <div class="menu-pop-head">
            <div style="display:flex; align-items:center; gap:8px; min-width:0; flex:1">
              <span class="pop-space-badge">{{ spaceBadgeText }}</span>
              <span style="font-weight:600; color:var(--ink-primary); white-space:nowrap; overflow:hidden; text-overflow:ellipsis">{{ activeSubObj ? activeSubObj.name : '全部空间（总览）' }}</span>
            </div>
            <div style="display:flex; align-items:center; gap:4px; flex-shrink:0">
              <NButton v-if="activeSubObj" size="tiny" quaternary @click="onSpaceChange(null)">回总览</NButton>
              <NButton size="tiny" quaternary circle @click="menuOpen = false"><template #icon><AppIcon name="X" :size="14" /></template></NButton>
            </div>
          </div>
          <div class="menu-pop-switcher">
            <span class="pop-switch-label">切换空间</span>
            <n-select
              :value="app.activeSubsystemId"
              :options="subsystemOptions"
              placeholder="全部空间（总览）"
              clearable
              size="tiny"
              :consistent-menu-width="false"
              style="flex:1; min-width:0"
              @update:value="onSpaceChange"
            />
          </div>
          <NScrollbar style="flex: 1; min-height: 0">
            <!-- 本空间定制视图：仅当前空间 subsystemId 的视图；跨空间公共视图归入底部公共折叠区 -->
            <div v-if="myCustomViewsInPop.length" class="pop-sec">
              <div class="pop-sec-title">{{ activeSubObj ? '本空间定制视图（独有）' : '我的定制视图' }}</div>
              <div v-for="v in myCustomViewsInPop" :key="v.id" class="custom-view-row" @click="goViewItem(v)">
                <AppIcon name="LayoutGrid" :size="14" />
                <span class="cv-name">{{ v.name }}</span>
                <NTag size="tiny" :bordered="false" :type="v.kind === 'MOUNT' ? 'warning' : 'info'">
                  {{ v.kind === 'MOUNT' ? '挂载' : '自建' }}
                </NTag>
              </div>
            </div>

            <div class="pop-sec-title" style="margin-top:4px">{{ activeSubObj ? `${activeSubObj.name} · 专属菜单` : '各空间菜单（按空间分组）' }}</div>
            <NTree
              v-if="spaceDrawerTree.length"
              :key="treeRenderKey"
              :data="spaceDrawerTree"
              v-model:expanded-keys="expandedKeys"
              block-node
              expand-on-click
              :render-label="renderTreeLabel"
              @update:selected-keys="(_, nodes) => nodes[0] && goMenuNode(nodes[0])"
            />
            <template v-else>
              <NEmpty description="当前空间暂未配置专属菜单" size="small" style="padding: 18px 0 10px" />
              <div style="display:flex; justify-content:center; gap:8px; padding-bottom:12px">
                <NButton size="tiny" secondary @click="router.push('/views'); menuOpen = false">从视图库选用页面</NButton>
                <NButton v-if="auth.hasPerm('user:manage') || auth.hasPerm('system:admin')" size="tiny" quaternary @click="router.push('/system'); menuOpen = false">去治理配置菜单</NButton>
              </div>
            </template>

            <!-- 公共全局入口：跨空间通用功能、公共菜单与无空间归属视图统一收纳于此 -->
            <NCollapse class="pub-collapse" :default-expanded-names="[]">
              <NCollapseItem title="公共全局入口（跨空间通用）" name="pub-global">
                <div class="menu-pop-quick" style="padding-bottom:6px; border-bottom:none; margin-bottom:0">
                  <div v-for="q in visibleGlobalQuickItems" :key="q.label" class="quick-item" @click="router.push(q.to); menuOpen = false">{{ q.label }}</div>
                </div>
                <div v-if="publicMenuLinks.length" class="pub-menu-links">
                  <div v-for="m in publicMenuLinks" :key="m.id" class="pub-menu-link" @click="goPublicMenu(m)">
                    <AppIcon :name="m.icon || 'Menu'" :size="13" />
                    <span>{{ m.title }}</span>
                  </div>
                </div>
                <template v-if="publicCustomViewsInPop.length">
                  <div class="pub-sub-label">跨空间公共视图</div>
                  <div v-for="v in publicCustomViewsInPop" :key="'pub-cv-' + v.id" class="pub-custom-view" @click="goViewItem(v)">
                    <AppIcon name="Layers" :size="13" />
                    <span style="flex:1; min-width:0; overflow:hidden; text-overflow:ellipsis; white-space:nowrap">{{ v.name }}</span>
                    <NTag size="tiny" :bordered="false">公共</NTag>
                  </div>
                </template>
              </NCollapseItem>
            </NCollapse>
          </NScrollbar>
          </template>
        </div>
      </Transition>

      <main class="content-area">
        <template v-if="!routePermAllowed">
          <div class="paper-card" style="margin:32px auto; max-width:680px; padding:28px">
            <NResult status="403" title="暂无访问权限" description="当前账号无权访问此管理页面，但你仍可正常使用题库浏览、试卷研习、错题池与 AI 工作台。">
              <template #footer>
                <NButton type="primary" @click="router.push('/')">返回学习首页</NButton>
              </template>
            </NResult>
          </div>
        </template>
        <router-view v-else />
      </main>
    </div>
    <UndoBar />
  </div>
</template>

<style scoped>
.shell { display: flex; height: 100vh; overflow: hidden; background: var(--paper-bg); }
.icon-rail {
  width: 72px; flex: 0 0 72px; height: 100vh; background: var(--rail-bg); color: var(--rail-ink);
  display: flex; flex-direction: column; align-items: center; padding: 8px 0 8px; z-index: 1200; position: relative;
}
.rail-logo { margin-bottom: 8px; cursor: pointer; }
.seal {
  display: inline-flex; align-items: center; justify-content: center; width: 40px; height: 40px;
  background: #b54534; color: #f8f1e4; border: 1.5px solid rgba(248,241,228,.8); outline: 2px solid #b54534;
  font-family: var(--font-serif); font-weight: 900; font-size: 22px; border-radius: 8px;
}
.rail-items { display: flex; flex-direction: column; gap: 2px; flex: 1; overflow-y: auto; width: 100%; align-items: center; padding: 0 4px; }
.rail-items::-webkit-scrollbar { display: none; }
.rail-btn {
  width: 60px; padding: 8px 0 6px; border-radius: 10px; display: flex; flex-direction: column; align-items: center; gap: 3px;
  cursor: pointer; color: var(--rail-ink); transition: all .18s ease;
}
.rail-btn:hover { background: rgba(255,255,255,0.09); color: #fff; }
.rail-btn.active { background: rgba(255,255,255,0.16); color: #fff; font-weight: 600; }
.rail-label { font-size: 10.5px; letter-spacing: .3px; max-width: 60px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rail-entry-wrap { position: relative; display: flex; flex-direction: column; align-items: center; }
.rail-group-exp { position: absolute; top: 1px; right: 1px; width: 20px; height: 20px; min-width: 20px; border-radius: 50%; color: rgba(255,255,255,.78) !important; background: rgba(20,26,30,.42) !important; z-index: 2; }
.rail-group-exp:hover, .rail-group-exp.open { color: #fff !important; background: var(--brand) !important; }
.rail-bottom { display: flex; flex-direction: column; gap: 2px; align-items: center; flex-shrink: 0; }
.rail-space-box { display: flex; flex-direction: column; align-items: center; gap: 2px; cursor: pointer; padding: 3px 0; border-radius: 10px; transition: all .18s ease; }
.rail-space-box:hover { background: rgba(255,255,255,0.08); }
.rail-space-box.open .rail-space-badge { background: #b54534; color: #f8f1e4; border-color: rgba(248,241,228,.8); }
.rail-space-badge {
  width: 34px; height: 34px; border-radius: 9px; display: flex; align-items: center; justify-content: center;
  background: rgba(255,255,255,0.14); color: #fff; font-family: var(--font-serif); font-weight: 700; font-size: 15px; letter-spacing: 0;
  border: 1px solid rgba(255,255,255,0.28); transition: all .18s ease;
}
.rail-space-cap { font-size: 10px; color: rgba(255,255,255,0.65); letter-spacing: 1px; }
.rail-space-divider { width: 32px; height: 1px; background: rgba(255,255,255,0.18); margin: 4px 0 8px; flex-shrink: 0; }
.rail-pub-cap { font-size: 9.5px; color: rgba(255,255,255,0.5); letter-spacing: 2px; margin-top: 6px; text-align: center; }
.rail-pub-line { width: 28px; height: 1px; background: rgba(255,255,255,0.16); margin: 2px 0 5px; }

.main-col { flex: 1; min-width: 0; display: flex; flex-direction: column; position: relative; }
.topbar {
  height: 58px; flex: 0 0 58px; display: flex; align-items: center; justify-content: space-between; padding: 0 22px;
  background: var(--paper-card); border-bottom: 1px solid var(--border-soft); z-index: 900;
}
.topbar-left, .topbar-right { flex-shrink: 0;  display: flex; align-items: center; gap: 10px; }
.top-title { font-family: var(--font-serif); font-size: 16px; font-weight: 700; color: var(--ink-primary); margin-left: 4px; }
.user-box { display: flex; align-items: center; gap: 8px; cursor: pointer; padding: 4px 6px; border-radius: 8px; color: var(--ink-primary); }
.user-box:hover { background: var(--paper-bg-soft); }
.user-name { font-size: 13px; }

.menu-pop {
  position: fixed; left: 86px; top: 68px; bottom: 16px; width: 332px; z-index: 1100;
  background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 14px;
  box-shadow: 0 14px 40px rgba(15, 35, 30, 0.18); padding: 12px; display: flex; flex-direction: column;
}
.menu-pop.menu-pop-narrow { top: 68px; }
.space-pop-list { display: flex; flex-direction: column; gap: 4px; }
.space-pop-item { display: flex; align-items: center; gap: 10px; padding: 10px; border-radius: 10px; cursor: pointer; transition: background .15s ease; border: 1px solid transparent; }
.space-pop-item:hover { background: var(--paper-bg-soft); }
.space-pop-item.active { background: var(--paper-bg-soft); border-color: var(--brand); }
.space-pop-text { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 2px; }
.space-pop-text b { font-size: 13px; color: var(--ink-primary); font-weight: 600; }
.space-pop-text span { font-size: 11.5px; color: var(--ink-muted); }
.space-check { color: var(--brand); flex-shrink: 0; }
.group-leaf-list { display: flex; flex-direction: column; gap: 2px; }
.group-leaf-row { display: flex; align-items: center; gap: 9px; padding: 8px 10px; border-radius: 8px; cursor: pointer; font-size: 13px; color: var(--ink-primary); transition: background .15s ease; }
.group-leaf-row:hover { background: var(--paper-bg-soft); }
.group-leaf-row.active { background: var(--paper-bg-soft); color: var(--brand); font-weight: 600; }
.menu-pop-head { display: flex; align-items: center; justify-content: space-between; padding: 0 4px 10px; font-size: 14px; }
.pop-space-badge {
  width: 26px; height: 26px; border-radius: 7px; flex-shrink: 0; display: inline-flex; align-items: center; justify-content: center;
  background: var(--brand); color: #fff; font-family: var(--font-serif); font-weight: 700; font-size: 12px;
}
.menu-pop-switcher {
  display: flex; align-items: center; gap: 8px; padding: 0 4px 10px; margin-bottom: 8px;
  border-bottom: 1px solid var(--border-soft);
}
.pop-switch-label { font-size: 11.5px; color: var(--ink-muted); flex-shrink: 0; }
.pub-sub-label { font-size: 11px; color: var(--ink-muted); margin: 10px 0 6px; font-weight: 600; }
.pub-custom-view {
  display: flex; align-items: center; gap: 7px; padding: 6px 8px; border-radius: 7px; cursor: pointer;
  font-size: 12px; color: var(--ink-primary); background: var(--paper-bg-soft); margin-bottom: 4px;
}
.pub-custom-view:hover { background: var(--brand-soft); color: var(--brand); }
.pop-sec { margin-bottom: 10px; padding-bottom: 8px; border-bottom: 1px dashed var(--border-soft); }
.pop-sec-title { font-size: 11.5px; font-weight: 600; color: var(--ink-muted); letter-spacing: .5px; padding: 2px 6px 6px; }
.custom-view-row {
  display: flex; align-items: center; gap: 8px; padding: 7px 8px; border-radius: 8px; cursor: pointer;
  font-size: 12.5px; color: var(--ink-primary); background: var(--paper-bg-soft); margin-bottom: 4px;
}
.custom-view-row:hover { background: var(--brand-soft); color: var(--brand); }
.custom-view-row .cv-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pub-collapse { margin-top: 12px; border-top: 1px solid var(--border-soft); }
.pub-menu-links { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 8px; }
.pub-menu-link {
  display: inline-flex; align-items: center; gap: 4px; font-size: 12px; padding: 5px 9px;
  border-radius: 7px; background: var(--paper-bg-soft); color: var(--ink-secondary); cursor: pointer;
}
.pub-menu-link:hover { background: var(--brand-soft); color: var(--brand); }
.menu-pop-quick { display: grid; grid-template-columns: repeat(2, 1fr); gap: 6px; padding-bottom: 10px; border-bottom: 1px solid var(--border-soft); margin-bottom: 8px; }
.quick-item { font-size: 12px; padding: 6px 8px; border-radius: 7px; background: var(--paper-bg-soft); color: var(--ink-secondary); cursor: pointer; text-align: center; }
.quick-item:hover { background: var(--brand-soft); color: var(--brand); }
.content-area { flex: 1; overflow-y: auto; min-height: 0; }

@media (max-width: 860px) {
  .user-name, .top-title { display: none; }
}
</style>




