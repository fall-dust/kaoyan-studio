<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NAvatar, NButton, NResult, NCollapse, NCollapseItem, NDropdown, NTooltip, NInput, NTag,
  NTree, NScrollbar, NModal, NDrawer, NDrawerContent, NAlert, NSwitch, useMessage,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import type { TreeOption } from 'naive-ui'
import { useAuthStore } from '@/stores/auth'
import { useThemeStore } from '@/stores/theme'
import { useAppStore } from '@/stores/app'
import { sysApi, viewApi } from '@/api'
import { isCustomView, naturalSortViews } from '@/utils/viewScope'
import { SUBJECT_CS408, SUBJECT_MATH, normalizeSubjectCode, refreshDictCatalog } from '@/utils/subjectScope'
import { parseEnvFromSettings } from '@/utils/spaceEnv'
import AppIcon from '@/components/AppIcon.vue'
import UndoBar from '@/components/UndoBar.vue'
import BackgroundTaskBar from '@/components/BackgroundTaskBar.vue'
import SpaceFormModal from '@/components/SpaceFormModal.vue'
import MountViewToMenuModal from '@/components/MountViewToMenuModal.vue'
import GlobalAssistant from '@/components/GlobalAssistant.vue'
import SideMenuBranch from './SideMenuBranch.vue'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const theme = useThemeStore()
const app = useAppStore()
const message = useMessage()

/* ================= 前进 / 后退历史（保留原有 Alt+←/→ 快捷键与路由状态同步） ================= */
const histTick = ref(0)
const canGoBack = computed(() => { histTick.value; const st = (window.history.state || {}) as any; return Boolean(st.back) })
const canGoForward = computed(() => { histTick.value; const st = (window.history.state || {}) as any; return Boolean(st.forward) })
const removeAfterEach = router.afterEach(() => { histTick.value++ })
function goBack() { if (canGoBack.value) router.back() }
function goForward() { if (canGoForward.value) router.forward() }
function onHistKeydown(e: KeyboardEvent) {
  if (e.altKey) {
    if (e.key === 'ArrowLeft') { e.preventDefault(); goBack() }
    else if (e.key === 'ArrowRight') { e.preventDefault(); goForward() }
    return
  }
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    openCmdModal()
  }
}
function onHistPop() { histTick.value++ }
window.addEventListener('keydown', onHistKeydown)
window.addEventListener('popstate', onHistPop)
onBeforeUnmount(() => {
  removeAfterEach()
  window.removeEventListener('keydown', onHistKeydown)
  window.removeEventListener('popstate', onHistPop)
  app.resetSessionState()
})

/* ================= 布局与多级菜单状态 ================= */
const PANEL_OPEN_KEY = 'studio_side_panel_open'
const panelOpen = ref<boolean>(localStorage.getItem(PANEL_OPEN_KEY) !== '0')
watch(panelOpen, v => localStorage.setItem(PANEL_OPEN_KEY, v ? '1' : '0'))
function togglePanel() { panelOpen.value = !panelOpen.value }

const expandedKeys = ref<(string | number)[]>([])
const searchKw = ref('')
const viewKeySet = ref<Set<string>>(new Set())
const allViews = ref<any[]>([])
const allFuncDrawerOpen = ref(false)
const cmdOpen = ref(false)
const cmdKw = ref('')
const cmdIndex = ref(0)

const FAV_KEY = 'studio_fav_subs'
const favSubIds = ref<number[]>(readFavSubs())
function readFavSubs(): number[] {
  try { const raw = localStorage.getItem(FAV_KEY); if (raw) return JSON.parse(raw) } catch {}
  return []
}
const onFavSubsChanged = (e: Event) => { favSubIds.value = (e as CustomEvent).detail || readFavSubs() }
window.addEventListener('studio-fav-subs-changed', onFavSubsChanged)
onBeforeUnmount(() => window.removeEventListener('studio-fav-subs-changed', onFavSubsChanged))

function subCode(sid?: number | null): string | null {
  if (!sid) return null
  const s = app.subsystems.find((x: any) => x.id === sid)
  return s ? String((s as any).code || '') : null
}
/** 空间环境变量 env.scope（科目代码，历史旧值 math/english 归一到 302/204） */
function spaceEnvScope(s: any): string {
  if (!s) return ''
  return normalizeSubjectCode(parseEnvFromSettings(s.settingsJson ?? s.settings_json).scope)
}
function subScope(sid?: number | null): string | null {
  const s = app.subsystems.find((x: any) => x.id === sid)
  if (!s) return null
  const envScope = spaceEnvScope(s)
  // 优先使用空间显式配置的 env.scope（408 / 302 / db / s_xxx 等自定义科目码统一生效）
  if (envScope) return envScope
  // 未显式配置 env.scope 的旧空间：仅 408 / 数学 两个空间按其空间 code 识别（空间 code=math 只是空间标识）
  const c = String((s as any).code || '')
  if (c === '408') return SUBJECT_CS408
  if (c === 'math') return SUBJECT_MATH
  return null
}

/* ================= 空间切换（每个空间记住「上次所在页」） ================= */
/** 空间上下文变量：由进入空间时按该空间 env 重新注入，不随「上次位置」一起存取 */
const SPACE_CTX_KEYS = ['scope', 'space', 'cat']
/** 跨空间通用页：不属于任何空间的「上次位置」，进出空间时不记忆也不恢复 */
const SPACE_NEUTRAL_PATHS = ['/', '/favorites', '/notes', '/theme', '/system', '/bank-admin',
  '/shared', '/subject-type-admin', '/report-center', '/logs', '/menus']
const SPACE_LAST_PREFIX = 'studio_space_last_'

function isSpaceNeutralPath(p: string) {
  return SPACE_NEUTRAL_PATHS.includes(p) || p.startsWith('/ai/')
}

/** 记录当前空间所在页（离开空间前先记一次，空间内正常跳转也会记） */
function recordSpaceLastPath() {
  const sid = Number(app.activeSubsystemId || 0)
  if (!sid) return
  const path = route.path
  if (!path || isSpaceNeutralPath(path)) return
  const query: Record<string, string> = {}
  for (const [k, v] of Object.entries(route.query)) {
    if (SPACE_CTX_KEYS.includes(k)) continue
    const sv = Array.isArray(v) ? v[0] : v
    if (sv != null && String(sv) !== '') query[k] = String(sv)
  }
  try {
    localStorage.setItem(SPACE_LAST_PREFIX + sid, JSON.stringify({ path, query, at: Date.now() }))
  } catch { /* 隐私模式忽略 */ }
}

/** 取回该空间的「上次所在页」；研习卷等带 id 的页面若已失效则视为没有记录 */
function restoreSpaceLastPath(sid: number): { path: string; query: Record<string, string> } | null {
  try {
    const raw = localStorage.getItem(SPACE_LAST_PREFIX + sid)
    if (!raw) return null
    const o = JSON.parse(raw)
    const path = String(o?.path || '')
    if (!path.startsWith('/') || isSpaceNeutralPath(path)) return null
    if (path.startsWith('/view/')) {
      const key = path.slice('/view/'.length).split('/')[0]
      if (!key) return null
      // 与研习卷路由同口径：地址里的段既可能是视图 id 也可能是 viewKey；
      // 视图清单未加载成功时不做删除判定，避免整片记录失效
      if (allViews.value.length && !allViews.value.some(v => String(v.id) === key || String(v.viewKey) === key)) return null
    }
    const query: Record<string, string> = {}
    if (o?.query && typeof o.query === 'object' && !Array.isArray(o.query)) {
      for (const [k, v] of Object.entries(o.query)) {
        if (SPACE_CTX_KEYS.includes(k)) continue
        if (typeof v === 'string' && v !== '') query[k] = v
      }
    }
    return { path, query }
  } catch { return null }
}

function onSpaceChange(sid: number | null) {
  // 先按「当前（旧）空间」记下离开前的所在页，否则切换后空间 id 已变、旧位置就丢了
  recordSpaceLastPath()
  app.activeSubsystemId = sid ?? null
  const code = subCode(sid)
  const scope = subScope(sid)
  const name = app.subsystems.find((x: any) => x.id === sid)?.name || code || ''
  message.destroyAll()
  // 切空间后自动展开菜单面板，让用户立即看到该空间菜单树
  panelOpen.value = true

  if (!sid || !code) {
    // 全部空间（总览）：保持当前同类页，只摘掉空间上下文变量；研习卷按空间隔离，回首页
    const next: Record<string, any> = { ...route.query }
    SPACE_CTX_KEYS.forEach(k => { delete next[k] })
    let targetPath = route.path
    if (targetPath.startsWith('/view/')) targetPath = '/'
    message.info('已进入全部空间（总览）')
    router.replace({ path: targetPath, query: next }).catch(() => {})
    return
  }

  // 进入具体空间：优先回到该空间上次所在页，其次空间菜单首个可用入口，最后按有无科目范围兜底
  const last = restoreSpaceLastPath(Number(sid))
  let targetPath = last?.path || ''
  const next: Record<string, any> = { ...(last?.query || {}) }
  if (!targetPath) {
    const firstUrl = firstLeafUrlFromTree(spaceDrawerTree.value)
    if (firstUrl) {
      const u = new URL(firstUrl, window.location.origin)
      targetPath = u.pathname
      u.searchParams.forEach((v, k) => { next[k] = v })
    } else {
      targetPath = scope ? '/my' : '/views'
    }
  }
  // 空间上下文变量始终以当前空间为准，避免沿用上次其他空间留下的 scope/space
  SPACE_CTX_KEYS.forEach(k => { delete next[k] })
  if (scope) next.scope = scope
  else next.space = code

  router.replace({ path: targetPath, query: next }).catch(() => {})
  message.success(`已进入「${name}」空间`)
}

// 空间内任意跳转都更新该空间的「上次所在页」；post 刷新，等按路由反推空间的修正先完成再记录
watch(() => route.fullPath, () => recordSpaceLastPath(), { flush: 'post' })

/** 左上角书斋首页：回到全站首页并进入「全部空间总览」，不隶属任何空间 */
function goOverviewHome() {
  recordSpaceLastPath()
  message.destroyAll()
  app.activeSubsystemId = null
  panelOpen.value = true
  router.push({ path: '/', query: {} }).catch(() => {})
}

function syncSubFromUrlScope() {
  const s = normalizeSubjectCode(String(route.query.scope ?? ''))
  if (s !== SUBJECT_CS408 && s !== SUBJECT_MATH) return
  if (subScope(app.activeSubsystemId) === s) return
  // 空间变量保护：当前空间自身配置了该 scope 变量时，URL 中的 scope 来自本空间环境参数，保持留在当前空间
  const cur = app.subsystems.find((x: any) => x.id === app.activeSubsystemId)
  if (cur && spaceEnvScope(cur) === s) return
  if (route.query.space && cur && String((cur as any).code) === String(route.query.space)) return
  const hit = app.subsystems.find((x: any) => subScope(x.id) === s)
  if (hit) app.activeSubsystemId = hit.id
}
watch(() => route.query.scope, () => syncSubFromUrlScope())

/**
 * 按当前路由反推所属空间：直接打开 /kb、/ai/chat 这类深层地址（刷新、分享链接）时，
 * 顶栏与左侧菜单必须切到该路由所属的空间，否则会沿用上次的空间导致「菜单显示的是别的空间」。
 */
function menuPathOf(m: any): string {
  const to = menuNodeToUrl(m)
  return to ? to.split('?')[0] : ''
}
function routeHitsPath(p: string) {
  return !!p && (route.path === p || route.path.startsWith(p + '/'))
}

function syncSubFromRoute() {
  // 书斋首页是全站页面，不属于任何空间的菜单树：停在首页时保持「全部空间总览」，不参与空间反推
  if (route.path === '/') return
  const flat = (app.flatMenus || []) as any[]
  const cur = Number(app.activeSubsystemId || 0)
  // 同一路径常被多个空间挂载（学习中心、错题、统计…）：当前空间也有这个菜单时保持不动。
  // 否则切到别的空间后落到这类共用页面会被「反推」抢回上一个空间，空间位置记忆也会记到错误的空间名下。
  if (cur && flat.some(m => !m.hidden && Number(m.subsystemId) === cur && routeHitsPath(menuPathOf(m)))) return
  const wantScope = String(route.query.scope || '')
  const wantSpace = String(route.query.space || '')
  let best: any = null
  let bestScore = -1
  for (const m of flat) {
    if (m.hidden) continue
    const to = menuNodeToUrl(m)
    if (!to) continue
    const p = to.split('?')[0]
    if (!routeHitsPath(p)) continue
    // 路径越精确越优先；URL 上的 scope / space 与该菜单一致时直接胜出（同一路径跨空间的唯一可靠线索）
    const sp = new URLSearchParams(to.split('?')[1] || '')
    const bonus = (sp.get('scope') && sp.get('scope') === wantScope ? 1000 : 0)
      + (sp.get('space') && sp.get('space') === wantSpace ? 1000 : 0)
    const score = p.length + bonus
    if (score > bestScore) {
      bestScore = score
      best = m
    }
  }
  if (best?.subsystemId && cur !== Number(best.subsystemId)) {
    app.activeSubsystemId = best.subsystemId
  }
}
watch(() => route.path, () => syncSubFromRoute())

onMounted(async () => {
  refreshDictCatalog(true)
  const savedSid = Number(localStorage.getItem('studio_active_sub') || '0')
  await app.loadNav()
  if (savedSid && app.subsystems.some(s => s.id === savedSid)) app.activeSubsystemId = savedSid
  syncSubFromUrlScope()
  syncSubFromRoute()
  app.loadBanks().catch(() => {})
  app.startUndoPolling()
  app.startBackgroundTaskPolling()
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

/* ================= 菜单 URL 解析与高亮（保留原有 scope/space/cat 精确比对） ================= */
function resolveMenuRoute(viewKey?: string | null, subsystemId?: number | null) {
  if (!viewKey) return null
  // 功能视图路由只负责路径映射；scope 等参数统一由 menuNodeToUrl 按「菜单显式参数 > 空间 env」注入，不再按空间 code 硬编码拼参
  const scopePaths: Record<string, string> = {
    drill: '/drill', pool: '/pool', 'math-log': '/judge-log', 'judge-log': '/judge-log',
    kpmap: '/kpmap', my: '/my', stats: '/stats',
  }
  if (scopePaths[viewKey]) {
    return scopePaths[viewKey]
  }
  if (/^\d+$/.test(viewKey)) return `/view/${viewKey}`
  const fixed: Record<string, string> = {
    'bank-admin': '/bank-admin',
    shared: '/shared',
    'subject-type-admin': '/subject-type-admin',
    favorites: '/favorites',
    notes: '/notes',
    menus: '/menus',
    logs: '/logs',
    reports: '/report-center',
    system: '/system',
    papers: '/views',
    views: '/views',
    theme: '/theme',
    profile: '/profile',
    'ai-studio': '/ai/studio',
    'ai-workshop': '/ai/studio',
    'ai-prompts': '/ai/prompts',
    'ai-chat': '/ai/chat',
    'kb-home': '/kb',
    'kb-docs': '/kb/docs',
    'kb-search': '/kb/search',
    'kb-sync': '/kb/sync',
    'kb-system': '/kb/system',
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
function parseSpaceEnv(subsystemId?: number | null): Record<string, any> {
  if (!subsystemId) return {}
  const s: any = (app.subsystems || []).find((x: any) => Number(x.id) === Number(subsystemId))
  return s ? parseEnvFromSettings(s.settingsJson ?? s.settings_json) : {}
}
function interpolateEnv(str: string, env: Record<string, any>): string {
  return str.replace(/\{\{\s*([A-Za-z_][A-Za-z0-9_.-]*)\s*\}\}/g, (_m, k) => (env[k] != null ? String(env[k]) : ''))
}
function menuNodeToUrl(m: any): string {
  if (!m) return ''
  const cfg = parseMenuConfig(m)
  const env = parseSpaceEnv(m.subsystemId)
  let base = ''
  if (typeof cfg.url === 'string' && cfg.url.trim()) base = interpolateEnv(cfg.url.trim(), env)
  else if (cfg.viewId && Number(cfg.viewId) > 0 && m.nodeType !== 'GROUP') base = `/view/${Number(cfg.viewId)}`
  else if (m.viewKey) {
    if (/^\d+$/.test(String(m.viewKey))) base = `/view/${m.viewKey}`
    else base = resolveMenuRoute(m.viewKey, m.subsystemId) || ''
  }
  if (!base) return ''
  // 空间变量作为兜底默认值注入；菜单 URL 自带参数优先，cfg.query 最高优先级
  const u = new URL(base, window.location.origin)
  // 显式绑定研习卷的菜单（cfg.viewId、数字 viewKey 或 /view/... 路径）不被空间 env.viewId 劫持；scope 等其它空间变量仍兜底注入
  const bindsFixedView = (m.nodeType !== 'GROUP') && (
    (cfg.viewId != null && Number(cfg.viewId) > 0)
    || /^\/menu-view\/[^/]/.test(u.pathname)
    || /^\/view\/[^/]/.test(u.pathname)
    || /^\d+$/.test(String(m.viewKey || ''))
  )
  for (const [k, v] of Object.entries(env)) {
    if (k === 'viewId' && bindsFixedView) continue
    if (k && v !== '' && v != null && !u.searchParams.has(k)) u.searchParams.set(k, String(v))
  }
  if (cfg.query && typeof cfg.query === 'object') {
    for (const [k, rv] of Object.entries(cfg.query)) {
      const v = typeof rv === 'string' ? interpolateEnv(rv, env) : rv
      if (v == null) u.searchParams.delete(k)
      else u.searchParams.set(k, String(v))
    }
  }
  return u.pathname + u.search
}
function firstLeafUrlFromTree(nodes: TreeOption[]): string | null {
  for (const n of nodes as any[]) {
    if (n.raw && menuNodeToUrl(n.raw)) return menuNodeToUrl(n.raw)
    if (n.children?.length) {
      const r = firstLeafUrlFromTree(n.children)
      if (r) return r
    }
  }
  return null
}
/** 全部菜单可跳转路径（不含查询串）：用于「最长前缀优先」判定 */
const menuPathList = computed<string[]>(() => {
  const set = new Set<string>()
  for (const m of (app.flatMenus || []) as any[]) {
    if (m.hidden) continue
    const to = menuNodeToUrl(m)
    if (!to) continue
    const p = to.split('?')[0]
    if (p) set.add(p)
  }
  return Array.from(set)
})
function isRailActive(to: string) {
  if (!to) return false
  const [p, qs] = to.split('?')
  if (p === '/') return route.path === '/'
  const pathMatch = route.path === p || route.path.startsWith(p + '/')
  if (!pathMatch) return false
  // 最长前缀优先：/kb 与 /kb/docs 这类嵌套菜单只允许最精确的一项高亮
  if (route.path !== p
    && menuPathList.value.some((x) => x.length > p.length && (route.path === x || route.path.startsWith(x + '/')))) {
    return false
  }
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

function compareMenuSibling(a: any, b: any): number {
  const ra = a.raw || a
  const rb = b.raw || b
  // 公共骨架（SYSTEM）在前，本人个人挂载（USER）成块在后；各层内部再按 sortOrder、id 排
  const la = ra.scopeType === 'USER' ? 1 : 0
  const lb = rb.scopeType === 'USER' ? 1 : 0
  if (la !== lb) return la - lb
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
    if (m.parentId && map.has(m.parentId) && Number(m.parentId) !== Number(m.id)) {
      const parent = map.get(m.parentId) as any
      if (!parent.children) parent.children = []
      parent.children.push(node)
    } else {
      roots.push(node)
    }
  }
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
    const flat = (app.flatMenus || []).filter(m => Number(m.subsystemId) === Number(sid))
    return buildSpaceMenuNodes(flat)
  }
  const visibleSubs = (favSubIds.value.length ? app.subsystems.filter(s => favSubIds.value.includes(s.id)) : app.subsystems)
  const roots: TreeOption[] = []
  for (const s of visibleSubs) {
    const flat = (app.flatMenus || []).filter(m => Number(m.subsystemId) === Number(s.id))
    const children = buildSpaceMenuNodes(flat)
    if (!children.length) continue
    roots.push({
      key: `space-${s.id}`, label: s.name, title: s.name, viewKey: null,
      subsystemId: s.id, children, isLeaf: false, isGroupSpace: true,
    } as any)
  }
  return roots
})

// 分组总览入口不按名称特判，统一读分组 configJson.overviewTo
function groupOverviewTo(node: any): string {
  const raw = node?.raw || node
  if (!raw) return ''
  const cfg = parseMenuConfig(raw)
  if (typeof cfg.overviewTo === 'string' && cfg.overviewTo.trim()) return cfg.overviewTo.trim()
  return ''
}

/* ================= 多级展开、激活与祖先链自动展开 ================= */
const defaultExpandedKeys = computed<(string | number)[]>(() => {
  // 只控制「默认展开或折叠」，绝不拆平：小分组默认展开，大分组默认收起并显示子项计数
  const keys: (string | number)[] = []
  const walk = (nodes: any[], depth: number) => {
    for (const n of nodes) {
      const isGroup = n.isGroupSpace || n.nodeType === 'GROUP'
      if (isGroup && n.children?.length) {
        if (n.isGroupSpace || (depth === 0 && n.children.length <= 8) || (depth > 0 && n.children.length <= 5)) {
          keys.push(n.key)
          walk(n.children, depth + 1)
        }
      }
    }
  }
  walk(spaceDrawerTree.value, 0)
  return keys
})
let userTouchedExpand = false
watch(defaultExpandedKeys, (v) => {
  if (!userTouchedExpand) expandedKeys.value = [...v]
}, { immediate: true })

// 用户显式手动收起过的分组：路由联动自动展开祖先时不得把它们强行重新撑开
const manuallyCollapsedKeys = new Set<string | number>()

function toggleGroupKey(key: string | number) {
  userTouchedExpand = true
  if (expandedKeys.value.includes(key)) {
    manuallyCollapsedKeys.add(key)
    expandedKeys.value = expandedKeys.value.filter(k => k !== key)
  } else {
    manuallyCollapsedKeys.delete(key)
    expandedKeys.value = [...expandedKeys.value, key]
  }
}
watch(() => app.activeSubsystemId, () => {
  userTouchedExpand = false
  manuallyCollapsedKeys.clear()
  expandedKeys.value = [...defaultExpandedKeys.value]
})

const activeNavKeys = computed<(string | number)[]>(() => {
  const out: (string | number)[] = []
  const flat = app.flatMenus || []
  for (const m of flat as any[]) {
    if (m.hidden) continue
    const to = menuNodeToUrl(m)
    if (to && isRailActive(to)) out.push(m.id)
  }
  return out
})
watch([() => route.fullPath, spaceDrawerTree], () => {
  // 当前路由命中的菜单项，其所有多级祖先自动展开，保证多级嵌套下当前位置可见
  const activeSet = new Set(activeNavKeys.value.map(String))
  const addParents: (string | number)[] = []
  const walk = (nodes: any[], ancestors: (string | number)[]) => {
    for (const n of nodes) {
      if (activeSet.has(String(n.key))) addParents.push(...ancestors)
      if (n.children?.length) walk(n.children, [...ancestors, n.key])
    }
  }
  walk(spaceDrawerTree.value, [])
  const allowedParents = addParents.filter(k => !manuallyCollapsedKeys.has(k))
  if (allowedParents.length) {
    expandedKeys.value = Array.from(new Set([...expandedKeys.value, ...allowedParents]))
  }
}, { immediate: true })

function onNavOpen(n: any) {
  if (n.isGroupSpace) {
    onSpaceChange(Number(n.subsystemId))
    return
  }
  const raw = n.raw || n
  const to = menuNodeToUrl(raw)
  if (!to) {
    if (n.children?.length) { toggleGroupKey(n.key); return }
    message.info(`「${n.label}」暂未配置跳转页面，可在菜单管理中设置目标`)
    return
  }
  if (!app.activeSubsystemId && raw.subsystemId) app.activeSubsystemId = raw.subsystemId
  router.push(to)
}
function onNavOverview(to: string) { if (to) router.push(to) }

/* ================= 空间轨与顶栏去重 ================= */
const activeSubObj = computed(() => app.subsystems.find(s => s.id === app.activeSubsystemId) || null)
const railSubsystems = computed<any[]>(() => {
  const arr = [...(app.subsystems || [])].filter(s => !s.hiddenByMe) as any[]
  return arr.sort((a, b) => {
    const aOff = (a.status === 'DISABLED' || a.enabled === false) ? 1 : 0
    const bOff = (b.status === 'DISABLED' || b.enabled === false) ? 1 : 0
    if (aOff !== bOff) return aOff - bOff
    const aFav = favSubIds.value.includes(Number(a.id)) ? 0 : 1
    const bFav = favSubIds.value.includes(Number(b.id)) ? 0 : 1
    if (aFav !== bFav) return aFav - bFav
    return Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id)
  })
})
function canWriteSpaceObj(s: any): boolean {
  if (!s) return false
  // 与后端 canWriteSpace 同口径：公共空间仅管理员可写；私人空间只归 uid 本人（管理员也不例外）
  if (String(s.visibility) === 'PUBLIC') return auth.hasPerm('system:admin')
  const uid = auth.user?.uid
  return !!uid && !!s.uid && String(s.uid) === String(uid)
}
const canWriteActiveSpace = computed(() => canWriteSpaceObj(activeSubObj.value))
const canUseLibrary = computed(() => auth.hasPerm('library:own') || auth.hasPerm('content:write') || auth.hasPerm('system:admin'))

/* ================= 空间自建与空间变量（入口：空间轨 + / 菜单面板空间设置） ================= */
const spaceModalShow = ref(false)
const editingSpace = ref<any | null>(null)
const spaceVisModalShow = ref(false)
const spaceVisBusyId = ref<number | null>(null)
const spaceCtxShow = ref(false)
const spaceCtxX = ref(0)
const spaceCtxY = ref(0)
const spaceCtxSpace = ref<any | null>(null)
const spaceCtxOptions = computed(() => {
  const s = spaceCtxSpace.value
  if (!s) return []
  return [
    ...(canUseLibrary.value ? [{ label: '挂载视图到我的菜单…', key: 'mount-personal' }] : []),
    { label: '隐藏空间（仅对自己）', key: 'hide' },
    { label: canWriteSpaceObj(s) ? '空间设置' : '查看空间设置（只读）', key: 'settings' },
  ]
})
function openSpaceContextMenu(s: any, e: MouseEvent) {
  e.preventDefault()
  spaceCtxSpace.value = s
  spaceCtxX.value = e.clientX
  spaceCtxY.value = e.clientY
  spaceCtxShow.value = false
  setTimeout(() => { spaceCtxShow.value = true }, 0)
}
async function setSpaceHiddenLocal(s: any, hide: boolean) {
  if (!s?.id || spaceVisBusyId.value != null) return
  spaceVisBusyId.value = Number(s.id)
  try {
    await sysApi.setSpaceHidden(Number(s.id), hide)
    await app.loadNav(true)
    if (hide && Number(app.activeSubsystemId) === Number(s.id)) {
      app.activeSubsystemId = null
      router.push('/').catch(() => {})
    }
    message.success(hide ? `已隐藏空间「${s.name}」：仅收起你的空间轨印章，未删除空间` : `已恢复显示空间「${s.name}」`)
  } catch (e: any) {
    message.error(e?.message || '设置空间隐藏失败')
  } finally {
    spaceVisBusyId.value = null
  }
}
function onSpaceContextSelect(key: string) {
  const s = spaceCtxSpace.value
  spaceCtxShow.value = false
  if (!s) return
  if (key === 'hide') setSpaceHiddenLocal(s, true)
  else if (key === 'mount-personal') { mountSubId.value = Number(s.id); mountMenuShow.value = true }
  else if (key === 'settings') { editingSpace.value = s; spaceModalShow.value = true }
}
const mountMenuShow = ref(false)
const mountSubId = ref<number | null>(null)
function openCreateSpace() { editingSpace.value = null; spaceModalShow.value = true }
function openEditActiveSpace() { if (!activeSubObj.value) return; editingSpace.value = activeSubObj.value; spaceModalShow.value = true }
function openMountForActiveSpace() { mountSubId.value = app.activeSubsystemId; mountMenuShow.value = true }
async function onMountSaved() { await app.loadNav(true) }
async function onSpaceSaved(payload: any) {
  await app.loadNav(true)
  if (payload?.deleted) {
    const wasActive = Number(app.activeSubsystemId) === Number(payload.id)
    if (wasActive || !app.subsystems.some(s => Number(s.id) === Number(app.activeSubsystemId))) {
      app.activeSubsystemId = null
      router.replace({ path: '/' }).catch(() => {})
    }
    return
  }
  const sid = Number(payload?.id || 0)
  if (editingSpace.value == null && sid > 0) {
    app.activeSubsystemId = sid
    const target = app.subsystems.find(s => Number(s.id) === sid)
    onSpaceChange(sid)
    // 新建空间默认菜单为空：若该空间还没有菜单，自动弹出挂载视图引导，建完即可挂视图
    const hasMenu = (app.flatMenus || []).some((m: any) => Number(m.subsystemId) === Number(sid))
    if (!hasMenu || !target) {
      mountSubId.value = sid
      mountMenuShow.value = true
    }
  }
}

function spaceLabelOf(s: any): string {
  const short = String(s?.shortName || '').trim()
  return short || String(s?.name || '').trim() || '空间'
}
function isSpaceDisabled(s: any): boolean {
  return s.status === 'DISABLED' || s.enabled === false
}

// 全局公共快捷入口（沿用原权限口径，统一收进顶栏「管理」下拉）
const globalQuickItems = [
  { label: '题库管理', to: '/bank-admin', viewKey: 'bank-admin', icon: 'Library', permsAny: null as string[] | null },
  { label: '共享题库', to: '/shared', viewKey: 'shared', icon: 'Link2', permsAny: null as string[] | null },
  { label: '视图管理', to: '/views', viewKey: 'views', icon: 'Layers', permsAny: null as string[] | null },
  { label: '菜单管理', to: '/menus', viewKey: 'menus', icon: 'Menu', permsAny: null as string[] | null },
  { label: '错题', to: '/drill', viewKey: 'drill', icon: 'RotateCcw', permsAny: null as string[] | null },
  { label: '权限与子系统治理', to: '/system', viewKey: 'system', icon: 'Shield', permsAny: ['user:manage', 'role:manage', 'audit:read', 'ops:system', 'system:admin'] as string[] | null },
]
const visibleGlobalQuickItems = computed(() =>
  globalQuickItems.filter(q => !q.permsAny || q.permsAny.some(p => auth.hasPerm(p))),
)
function renderNavIcon(name: string) {
  return () => h(AppIcon, { name, size: 15 })
}
const adminMenuOptions = computed(() => {
  const opts: any[] = visibleGlobalQuickItems.value.map(q => ({ label: q.label, key: `go:${q.to}`, icon: renderNavIcon(q.icon) }))
  opts.push({ type: 'divider', key: 'd-all' })
  opts.push({ label: '全部功能与未挂载视图', key: 'open-all-func', icon: renderNavIcon('Layers') })
  return opts
})
function onAdminMenuSelect(key: string) {
  if (key === 'open-all-func') { allFuncDrawerOpen.value = true; return }
  if (key.startsWith('go:')) router.push(key.slice(3))
}

const settingsMenuOptions = computed(() => {
  const canUseAi = auth.hasPerm('ai:use')
  const aiItems: any[] = []
  if (canUseAi) {
    aiItems.push({ label: 'AI 工坊', key: 'go:/ai/studio', icon: renderNavIcon('KeyRound') })
  }
  aiItems.push({ label: '我的 AI 提示词', key: 'go:/my/prompts', icon: renderNavIcon('Wand2') })
  if (canUseAi) {
    aiItems.push({ label: 'AI 工作台', key: 'go:/ai/chat', icon: renderNavIcon('Sparkles') })
  }
  const opts: any[] = [
    { label: '收藏', key: 'go:/favorites', icon: renderNavIcon('Star') },
    { label: '笔记', key: 'go:/notes', icon: renderNavIcon('NotebookPen') },
    { type: 'divider', key: 'd0' },
    { label: '主题中心', key: 'go:/theme', icon: renderNavIcon('Palette') },
    ...aiItems,
    { type: 'divider', key: 'd1' },
    { label: '空间显示与隐藏…', key: 'space-vis', icon: renderNavIcon('Layers') },
    { label: '浏览全部功能与未挂载视图', key: 'all-func', icon: renderNavIcon('Layers') },
  ]
  return opts
})
function onSettingsMenuSelect(key: string) {
  if (key === 'space-vis') { spaceVisModalShow.value = true; return }
  if (key === 'all-func') { allFuncDrawerOpen.value = true; return }
  if (key.startsWith('go:')) router.push(key.slice(3))
}

const publicMenuLinks = computed<any[]>(() => {
  const quickKeys = new Set(globalQuickItems.map(q => q.viewKey))
  return (app.flatMenus || [])
    .filter(m => !m.hidden && m.nodeType !== 'GROUP' && !m.subsystemId && (!m.viewKey || !quickKeys.has(m.viewKey)))
    .sort(compareMenuSibling)
})
function isViewReferencedByMenu(v: any): boolean {
  for (const m of app.flatMenus || []) {
    if (m.viewKey && (String(m.viewKey) === String(v.viewKey) || String(m.viewKey) === String(v.id))) return true
    const u = parseMenuConfig(m).url
    if (typeof u === 'string' && u.match(new RegExp(`/view/${v.id}(\\?|/|$)`))) return true
  }
  return false
}
const myCustomViewsInPop = computed<any[]>(() => {
  const sid = app.activeSubsystemId
  const list = allViews.value.filter(v =>
    isCustomView(v) && (!sid || (v.subsystemId != null && Number(v.subsystemId) === Number(sid))) && !isViewReferencedByMenu(v),
  )
  return naturalSortViews(list, false)
})
const publicCustomViewsInPop = computed<any[]>(() => {
  const subIds = new Set(app.subsystems.map(s => Number(s.id)))
  return naturalSortViews(allViews.value.filter(v => !isCustomView(v) && (v.subsystemId == null || !subIds.has(Number(v.subsystemId)))), false)
})
function goViewItem(v: any) {
  allFuncDrawerOpen.value = false
  router.push(`/view/${v.id}`)
}
function goPublicMenu(m: any) {
  const r = menuNodeToUrl(m)
  if (r) { allFuncDrawerOpen.value = false; router.push(r) }
}
function onDrawerTreeSelect(_: any, nodes: TreeOption[]) {
  if (nodes[0]) { onNavOpen(nodes[0]); allFuncDrawerOpen.value = false }
}

const routePermAllowed = computed(() => {
  const perms = route.meta.permsAny as string[] | undefined
  if (!perms || !perms.length) return true
  return perms.some(p => auth.hasPerm(p))
})

const crumbCurrent = computed(() => {
  const hit = (app.flatMenus || []).find((m: any) => m.id && activeNavKeys.value.includes(m.id))
  return hit?.title || String(route.meta.title || '书斋')
})

/* ================= 快速跳转命令面板（Ctrl+K，支持多级路径展示与回车跳转） ================= */
interface CmdEntry { id: number; title: string; pathLabel: string; fullLabel: string; spaceName: string; to: string; icon: string; subId?: number | null }
const allLeafCmdEntries = computed<CmdEntry[]>(() => {
  // 基于 flatMenus 树化后递归遍历，任意多级嵌套（分组下套分组）全部收进索引
  const out: CmdEntry[] = []
  const spaceNameById = new Map<number, string>()
  for (const s of (app.subsystems || []) as any[]) spaceNameById.set(Number(s.id), String(s.name || '').trim())
  const byPid = new Map<string, any[]>()
  for (const m of (app.flatMenus || []) as any[]) {
    if (m.hidden) continue
    const pk = m.parentId ? String(m.parentId) : 'root'
    if (!byPid.has(pk)) byPid.set(pk, [])
    byPid.get(pk)!.push(m)
  }
  const seen = new Set<number>()
  const visit = (pid: string | null, prefix: string) => {
    const arr = (pid == null ? (byPid.get('root') || []) : (byPid.get(String(pid)) || [])).slice().sort(compareMenuSibling)
    for (const m of arr) {
      if (seen.has(Number(m.id))) continue
      seen.add(Number(m.id))
      const nextPrefix = prefix ? `${prefix} / ${m.title}` : m.title
      const to = menuNodeToUrl(m)
      if (to && m.nodeType !== 'GROUP') {
        // 完整路由 = 空间名 + 全层级菜单路径：同名菜单散落在不同空间时（如两个「学习中心」）也能一眼区分，且搜索空间名可命中
        const spaceName = m.subsystemId ? (spaceNameById.get(Number(m.subsystemId)) || '') : ''
        out.push({
          id: Number(m.id), title: m.title, pathLabel: nextPrefix,
          fullLabel: spaceName ? `${spaceName} › ${nextPrefix}` : nextPrefix,
          spaceName, to, icon: m.icon || 'FileText', subId: m.subsystemId,
        })
      }
      visit(m.id, nextPrefix)
    }
  }
  visit(null, '')
  return out
})
const cmdResults = computed(() => {
  const kw = cmdKw.value.trim().toLowerCase()
  const list = allLeafCmdEntries.value
  const filtered = !kw ? list : list.filter(x => x.fullLabel.toLowerCase().includes(kw))
  return filtered.slice(0, 20)
})
function openCmdModal() {
  cmdKw.value = ''
  cmdIndex.value = 0
  cmdOpen.value = true
}
watch(cmdKw, () => { cmdIndex.value = 0 })
function goCmdItem(item: CmdEntry | undefined) {
  if (!item) return
  cmdOpen.value = false
  if (item.subId && Number(app.activeSubsystemId || 0) !== Number(item.subId)) app.activeSubsystemId = item.subId
  router.push(item.to)
}
function onCmdKeydown(e: KeyboardEvent) {
  if (e.key === 'ArrowDown') { e.preventDefault(); cmdIndex.value = Math.min(cmdResults.value.length - 1, cmdIndex.value + 1) }
  else if (e.key === 'ArrowUp') { e.preventDefault(); cmdIndex.value = Math.max(0, cmdIndex.value - 1) }
  else if (e.key === 'Enter') { e.preventDefault(); goCmdItem(cmdResults.value[cmdIndex.value]) }
}

/* ================= 用户下拉与题库搜索 ================= */
async function doLogout() {
  await auth.logout()
  message.success('已退出登录')
  router.push('/login')
}
const userOptions = computed(() => [
  { label: '学习中心', key: 'my' },
  { label: '个人中心', key: 'profile' },
  { label: '主题中心', key: 'theme' },
  { type: 'divider', key: 'd1' },
  { label: '退出登录', key: 'logout' },
])
function onUserSelect(key: string) {
  if (key === 'logout') doLogout()
  else if (key === 'theme') router.push('/theme')
  else if (key === 'profile') router.push('/profile')
  else {
    // 学习中心显式携带当前空间 env.scope，避免 URL 残留或切到未配置 scope 的空间时范围漂移
    const env = parseSpaceEnv(app.activeSubsystemId)
    router.push({ path: '/my', query: env.scope ? { scope: String(env.scope) } : {} })
  }
}
function doSearch() {
  if (!searchKw.value.trim()) return
  router.push({ path: '/bank-admin', query: { kw: searchKw.value.trim() } })
  searchKw.value = ''
}
</script>

<template>
  <div class="shell shell-new">
    <!-- 左 1：72px 空间轨（空间图标在上、名称在下，只放 Logo 与空间，不拆平菜单项） -->
    <aside class="space-rail" data-testid="space-rail">
      <NTooltip placement="right">
        <template #trigger>
          <div class="sr-logo" :class="{ active: !app.activeSubsystemId && route.path === '/' }" data-testid="logo-home" @click="goOverviewHome">
            <span class="seal">研</span>
          </div>
        </template>
        书斋首页（全部空间总览）
      </NTooltip>
      <div class="sr-div"></div>

      <div class="sr-list">
        <NTooltip v-for="s in railSubsystems" :key="s.id" placement="right" :delay="120">
          <template #trigger>
            <div
              class="sr-item sr-space"
              :class="{ active: app.activeSubsystemId === s.id, disabled: isSpaceDisabled(s) }"
              :data-space-id="s.id"
              :title="s.name"
              @click="onSpaceChange(s.id)"
              @contextmenu="openSpaceContextMenu(s, $event)"
            >
              <AppIcon :name="s.icon || 'Folder'" :size="20" class="sr-icon" />
              <span class="sr-name">{{ spaceLabelOf(s) }}</span>
            </div>
          </template>
          {{ s.name }}{{ isSpaceDisabled(s) ? '（当前未启用）' : '' }} · 点击切换，右键可隐藏
        </NTooltip>
      </div>

      <div class="sr-bottom">
        <NTooltip placement="right" :delay="120">
          <template #trigger>
            <div class="sr-item sr-add-space" data-testid="space-create-btn" aria-label="新建空间" @click="openCreateSpace">
              <AppIcon name="Plus" :size="19" />
            </div>
          </template>
          新建空间（支持私人空间与空间变量）
        </NTooltip>
        <NDropdown trigger="click" placement="right-end" :options="settingsMenuOptions" @select="onSettingsMenuSelect">
          <div class="sr-item sr-gear" title="通用设置与更多入口">
            <AppIcon name="Settings" :size="18" />
          </div>
        </NDropdown>
      </div>
    </aside>

    <!-- 左 2：232px 多级菜单面板（1:1 按菜单树 sortOrder 与层级原样呈现，可收起） -->
    <aside class="menu-panel" :class="{ closed: !panelOpen }" data-testid="menu-panel">
      <div class="mp-head">
        <span class="mp-dot" :style="{ background: app.activeSubsystemId ? 'var(--nav-accent)' : 'var(--ink-muted)' }"></span>
        <div class="mp-title" :title="activeSubObj ? activeSubObj.name : '全部空间（总览）'">
          {{ activeSubObj ? activeSubObj.name : '全部空间（总览）' }}
        </div>
        <NTooltip v-if="activeSubObj" placement="bottom">
          <template #trigger>
            <NButton quaternary size="tiny" circle class="mp-head-btn" aria-label="空间设置" data-testid="space-settings-btn" @click="openEditActiveSpace">
              <template #icon><AppIcon name="Settings" :size="14" /></template>
            </NButton>
          </template>
          {{ canWriteActiveSpace ? '空间设置（名称 / 可见范围 / 空间变量）' : '查看空间设置（只读：名称 / 可见范围 / 空间变量）' }}
        </NTooltip>
        <NTooltip v-if="activeSubObj && canUseLibrary" placement="bottom">
          <template #trigger>
            <NButton quaternary size="tiny" circle class="mp-head-btn" aria-label="挂载视图到我的菜单" data-testid="header-mount-view-btn" @click="openMountForActiveSpace">
              <template #icon><AppIcon name="Layers" :size="14" /></template>
            </NButton>
          </template>
          {{ canWriteActiveSpace ? '挂载视图到当前空间（可选公共骨架或个人菜单）' : '挂载视图到我的菜单（挂在当前空间左侧，仅你可见）' }}
        </NTooltip>
        <NTooltip placement="bottom">
          <template #trigger>
            <NButton quaternary size="tiny" circle class="mp-head-btn" aria-label="收起菜单面板" @click="togglePanel">
              <template #icon><AppIcon name="ChevronLeft" :size="15" /></template>
            </NButton>
          </template>
          收起菜单面板（专注阅读 / 答题）
        </NTooltip>
      </div>

      <div class="mp-body">
        <NScrollbar style="max-height: 100%">
          <div v-if="spaceDrawerTree.length" class="mp-tree-wrap" :key="`${app.activeSubsystemId || 'all'}-${app.flatMenus.length}`">
            <SideMenuBranch
              :nodes="spaceDrawerTree"
              :expanded-keys="expandedKeys"
              :active-keys="activeNavKeys"
              :menu-node-to-url="menuNodeToUrl"
              :group-overview-to="groupOverviewTo"
              @toggle="toggleGroupKey"
              @open="onNavOpen"
              @overview="onNavOverview"
            />
          </div>
          <div v-else class="mp-empty">
            <AppIcon name="Inbox" :size="28" style="color:var(--ink-muted);margin-bottom:10px" />
            <div style="font-size:13px;color:var(--ink-secondary);margin-bottom:6px">当前空间暂未配置菜单</div>
            <div style="font-size:11.5px;color:var(--ink-muted);line-height:1.6;margin-bottom:14px">可在菜单管理中整理个人菜单，或把自己的研习卷挂载到当前空间（仅你可见）</div>
            <template v-if="canUseLibrary">
              <NSpace :size="6" justify="center">
                <NButton size="tiny" type="primary" secondary data-testid="empty-mount-view-btn" @click="openMountForActiveSpace">挂载视图</NButton>
                <NButton size="tiny" secondary @click="router.push('/menus')">去菜单管理</NButton>
              </NSpace>
            </template>
            <NButton v-else size="tiny" secondary @click="router.push('/views')">前往视图库</NButton>
          </div>
        </NScrollbar>
      </div>

      <!-- 底部轻栏：AI / 视图库 / 主题中心（合并到 1 行 3 个轻入口，不占空间轨） -->
      <div class="mp-foot">
        <button v-if="auth.hasPerm('ai:use')" type="button" class="mp-foot-ai" title="AI 工作台（跨空间通用）" @click="router.push('/ai/chat')">
          <AppIcon name="Sparkles" :size="14" /><span>AI 工作台</span>
        </button>
        <NTooltip placement="top">
          <template #trigger>
            <NButton quaternary size="tiny" circle aria-label="视图库" @click="router.push('/views')">
              <template #icon><AppIcon name="Layers" :size="15" /></template>
            </NButton>
          </template>
          视图库（浏览全部视图）
        </NTooltip>
        <NTooltip placement="top">
          <template #trigger>
            <NButton quaternary size="tiny" circle aria-label="主题中心" @click="router.push('/theme')">
              <template #icon><AppIcon name="Palette" :size="15" /></template>
            </NButton>
          </template>
          主题中心（切换书斋主题，配色与明暗统一跟随）
        </NTooltip>
      </div>
    </aside>

    <!-- 右侧主列 -->
    <div class="main-col">
      <header class="topbar">
        <div class="topbar-left">
          <NTooltip placement="bottom">
            <template #trigger>
              <NButton
                quaternary circle class="top-panel-btn" :class="{ 'is-collapsed': !panelOpen }"
                :aria-label="panelOpen ? '收起左侧菜单面板' : '展开左侧菜单面板'"
                data-testid="top-toggle-panel"
                @click="togglePanel"
              >
                <template #icon><AppIcon name="PanelLeft" :size="18" /></template>
              </NButton>
            </template>
            {{ panelOpen ? '收起菜单面板' : '展开菜单面板' }}
          </NTooltip>

          <div class="nav-hist-btns">
            <NButton quaternary size="tiny" circle class="nav-hist-btn" aria-label="后退" :disabled="!canGoBack" title="后退（Alt + ←）" @click="goBack">
              <template #icon><AppIcon name="ChevronLeft" :size="16" /></template>
            </NButton>
            <NButton quaternary size="tiny" circle class="nav-hist-btn" aria-label="前进" :disabled="!canGoForward" title="前进（Alt + →）" @click="goForward">
              <template #icon><AppIcon name="ChevronRight" :size="16" /></template>
            </NButton>
          </div>

          <div class="breadcrumb">
            <span class="bc-sec">{{ activeSubObj ? activeSubObj.name : '全部空间' }}</span>
            <span class="bc-sep">/</span>
            <span class="bc-cur">{{ crumbCurrent }}</span>
          </div>
        </div>

        <div class="topbar-right">
          <NInput
            v-model:value="searchKw" size="small" placeholder="搜题干 / qid / 章节…" clearable
            class="top-search-input" style="width: 186px; flex-shrink: 0" @keyup.enter="doSearch"
          >
            <template #prefix><AppIcon name="Search" :size="13" /></template>
          </NInput>
          <NTooltip placement="bottom">
            <template #trigger>
              <NButton quaternary circle size="small" class="cmd-btn" aria-label="快速跳转菜单 Ctrl+K" @click="openCmdModal">
                <template #icon><AppIcon name="Compass" :size="16" /></template>
              </NButton>
            </template>
            快速跳转菜单（Ctrl + K）
          </NTooltip>
          <BackgroundTaskBar />
          <UndoBar />
          <NDropdown trigger="click" :options="adminMenuOptions" @select="onAdminMenuSelect">
            <NButton size="small" quaternary class="admin-menu-trigger" data-testid="top-admin-menu">
              <AppIcon name="Menu" :size="14" style="margin-right:4px" />
              <span>管理</span>
              <AppIcon name="ChevronDown" :size="12" style="margin-left:3px" />
            </NButton>
          </NDropdown>
          <NDropdown trigger="click" :options="userOptions" @select="onUserSelect">
            <div class="user-box">
              <NAvatar v-if="auth.user?.avatarUrl" round :size="28" :src="auth.user.avatarUrl" :key="'img-' + auth.user.avatarUrl" />
              <NAvatar v-else round :size="28" color="var(--brand)">{{ (auth.user?.displayName || auth.user?.username || '研')[0] }}</NAvatar>
              <span class="user-name">{{ auth.user?.displayName || auth.user?.username }}</span>
              <AppIcon name="ChevronDown" :size="13" />
            </div>
          </NDropdown>
        </div>
      </header>

      <main class="content-area">
        <template v-if="!routePermAllowed">
          <div class="paper-card" style="margin:32px auto; max-width:680px; padding:28px">
            <NResult status="403" title="暂无访问权限" description="当前账号无权访问此管理页面，但你仍可正常使用题库浏览、视图研习、错题池与 AI 工作台。">
              <template #footer>
                <NButton type="primary" @click="router.push('/')">返回学习首页</NButton>
              </template>
            </NResult>
          </div>
        </template>
        <router-view v-else v-slot="{ Component }">
          <Transition name="page" mode="out-in">
            <component :is="Component" :key="route.path" />
          </Transition>
        </router-view>
      </main>
    </div>

    <!-- 右侧抽屉：完整收纳原汉堡菜单里的「未挂载定制视图 / 公共全局入口 / 公共菜单 / 公共视图」，保证旧功能零丢失 -->
    <NDrawer v-model:show="allFuncDrawerOpen" :width="360" placement="right">
      <NDrawerContent title="全部功能与视图入口" closable>
        <NScrollbar style="max-height: calc(100vh - 140px)">
          <div class="pop-sec">
            <div class="pop-sec-title">本空间完整菜单</div>
            <NTree
              v-if="spaceDrawerTree.length"
              :data="spaceDrawerTree"
              :expanded-keys="expandedKeys"
              block-node
              expand-on-click
              @update:expanded-keys="k => { expandedKeys = k }"
              @update:selected-keys="onDrawerTreeSelect"
            />
            <div v-else class="muted-line">当前空间暂无菜单项</div>
          </div>

          <div v-if="myCustomViewsInPop.length" class="pop-sec">
            <div class="pop-sec-title">未挂入菜单的{{ activeSubObj ? '本空间' : '' }}定制视图（快捷直达）</div>
            <div v-for="v in myCustomViewsInPop" :key="v.id" class="custom-view-row" @click="goViewItem(v)">
              <AppIcon name="LayoutGrid" :size="14" />
              <span class="cv-name">{{ v.name }}</span>
              <NTag size="tiny" :bordered="false" :type="v.kind === 'MOUNT' ? 'warning' : 'info'">
                {{ v.kind === 'MOUNT' ? '挂载' : '自建' }}
              </NTag>
            </div>
          </div>

          <NCollapse class="pub-collapse" :default-expanded-names="['pub-global']">
            <NCollapseItem title="公共全局入口（跨空间通用）" name="pub-global">
              <div class="menu-pop-quick">
                <div v-for="q in visibleGlobalQuickItems" :key="q.label" class="quick-item" @click="allFuncDrawerOpen = false; router.push(q.to)">{{ q.label }}</div>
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
      </NDrawerContent>
    </NDrawer>

    <!-- Ctrl+K 快速跳转多级菜单 -->
    <NModal v-model:show="cmdOpen" preset="card" :mask-closable="true" class="cmd-modal-naive" style="width: min(560px, 94vw)" :bordered="false" title="快速跳转菜单">
      <NInput
        v-model:value="cmdKw" size="large" placeholder="输入菜单名或父级路径关键词，如：2019、复现、数学…"
        autofocus clearable @keydown="onCmdKeydown"
      >
        <template #prefix><AppIcon name="Search" :size="15" /></template>
      </NInput>
      <div class="cmd-result-list">
        <div
          v-for="(r, i) in cmdResults" :key="r.id"
          class="cmd-item" :class="{ active: i === cmdIndex }"
          @mouseenter="cmdIndex = i" @click="goCmdItem(r)"
        >
          <AppIcon :name="r.icon" :size="15" style="color:var(--ink-muted);flex-shrink:0" />
          <span v-if="r.spaceName" class="cmd-space" :title="`所属空间：${r.spaceName}`">{{ r.spaceName }}</span>
          <AppIcon v-if="r.spaceName" name="ChevronRight" :size="11" class="cmd-sep" />
          <span class="cmd-path" :title="r.fullLabel">{{ r.pathLabel }}</span>
          <AppIcon name="ChevronRight" :size="12" style="color:var(--ink-muted);flex-shrink:0" />
        </div>
        <AppEmpty v-if="!cmdResults.length" size="small" description="未找到匹配的菜单" style="padding:22px 0" />
      </div>
      <div style="font-size:11px;color:var(--ink-muted);margin-top:8px">↑ / ↓ 选择 · Enter 直达（自动展开左侧所在多级分组） · Esc 关闭</div>
    </NModal>

    <NDropdown
      placement="bottom-start"
      trigger="manual"
      size="small"
      :x="spaceCtxX"
      :y="spaceCtxY"
      :options="spaceCtxOptions"
      :show="spaceCtxShow"
      :on-clickoutside="() => { spaceCtxShow = false }"
      @select="onSpaceContextSelect"
    />
    <SpaceFormModal v-model:show="spaceModalShow" :space="editingSpace" @saved="onSpaceSaved" />
    <NModal v-model:show="spaceVisModalShow" preset="card" title="空间显示与隐藏" style="width:min(520px,94vw)" :bordered="false">
      <NAlert type="info" :bordered="false" style="margin-bottom:12px">
        隐藏只会收起你自己左侧的空间入口，不会删除空间或菜单，也不影响其他用户；随时可以在这里恢复显示。如需对所有人隐藏公共空间，请联系管理员在「系统管理」中停用。
      </NAlert>
      <div v-if="!app.subsystems.length" class="muted-sm">当前没有可用空间</div>
      <div style="display:flex; flex-direction:column; gap:6px">
        <div v-for="s in app.subsystems" :key="s.id" style="display:flex; justify-content:space-between; align-items:center; padding:8px 10px; border:1px solid var(--border-soft); border-radius:8px">
          <div>
            <span style="font-weight:600">{{ s.name }}</span>
            <span class="muted-sm" style="margin-left:8px; font-size:12px">{{ s.hiddenByMe ? '已隐藏' : '显示中' }}</span>
          </div>
          <NSwitch size="small" :value="!s.hiddenByMe" :loading="spaceVisBusyId === s.id" :disabled="spaceVisBusyId != null" @update:value="(v: boolean) => setSpaceHiddenLocal(s, !v)" />
        </div>
      </div>
    </NModal>
    <MountViewToMenuModal v-model:show="mountMenuShow" :preset-sub-id="mountSubId" @saved="onMountSaved" />
    <GlobalAssistant />
  </div>
</template>

<style scoped>
.shell { display: flex; height: 100vh; overflow: hidden; background: var(--paper-bg); }

/* 空间轨：72px，只放 Logo、空间图标+名称与底部工具，不拆平菜单 */
.space-rail {
  width: 72px; flex: 0 0 72px; height: 100vh; background: var(--rail-bg); color: var(--rail-ink);
  display: flex; flex-direction: column; align-items: center; padding: 12px 0 10px; z-index: 1200;
  border-right: 1px solid var(--border-soft);
}
.sr-logo { margin-bottom: 12px; cursor: pointer; border-radius: 11px; }
.sr-logo.active .seal { box-shadow: 0 0 0 2px var(--rail-active); }
.seal {
  display: inline-flex; align-items: center; justify-content: center; width: 36px; height: 36px;
  background: var(--accent); color: var(--accent-ink); border: 1.5px solid rgba(248,241,228,.5);
  font-family: var(--font-serif); font-weight: 900; font-size: 20px; border-radius: 10px;
}
.sr-div { width: 28px; height: 1px; background: rgba(255,255,255,0.14); margin: 0 0 12px; flex-shrink: 0; }
.sr-list { display: flex; flex-direction: column; gap: 8px; width: 100%; align-items: center; overflow-y: auto; flex: 1; padding: 2px 0; }
.sr-list::-webkit-scrollbar { display: none; }
.sr-item {
  position: relative; width: 40px; height: 40px; border-radius: 11px; display: flex; align-items: center; justify-content: center;
  color: rgba(255,255,255,0.86); font-weight: 700; font-size: 15px; cursor: pointer; transition: all .15s; flex-shrink: 0;
}
.sr-item.sr-space {
  width: 64px; height: auto; min-height: 52px; padding: 6px 1px 5px;
  flex-direction: column; gap: 3px; border-radius: 11px;
}
.sr-space .sr-icon { flex-shrink: 0; }
.sr-space .sr-name {
  max-width: 62px; font-size: 10px; font-weight: 500; line-height: 13px; letter-spacing: 0;
  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; color: rgba(255,255,255,0.88);
}
/* 空间轨在任何主题预设下都是深色底（--rail-bg），统一使用深轨对比色，不按日间浅色误配 */
.sr-item:hover { background: rgba(255,255,255,0.14); color: #fff; }
.sr-item.active { background: var(--rail-active-bg); color: var(--rail-active-ink); }
.sr-item.active:hover { background: color-mix(in srgb, var(--rail-active-bg) 88%, #fff); color: var(--rail-active-ink); }
.sr-item.active .sr-name { color: var(--rail-active-ink); font-weight: 600; }
.sr-item.disabled { opacity: 0.42; }
.sr-item.disabled:hover { opacity: 0.75; }
.sr-bottom { padding-top: 10px; border-top: 1px solid rgba(255,255,255,0.12); width: 100%; display: flex; flex-direction: column; align-items: center; gap: 6px; flex-shrink: 0; }
.sr-add-space { color: var(--rail-active) !important; }
.sr-add-space:hover { background: color-mix(in srgb, var(--rail-active-bg) 22%, transparent) !important; color: #fff !important; }
.sr-bottom :deep(.n-button) { color: rgba(255,255,255,0.78); }
.sr-bottom :deep(.n-button:hover) { color: #fff; background: rgba(255,255,255,0.12); }

/* 菜单面板：232px，可收起为 0 */
.menu-panel {
  width: 232px; flex: 0 0 232px; height: 100vh; background: var(--paper-card);
  border-right: 1px solid var(--border-soft); display: flex; flex-direction: column; overflow: hidden;
  transition: width .2s ease, flex-basis .2s ease, opacity .15s ease; z-index: 1100;
}
.menu-panel.closed { width: 0; flex-basis: 0; border-right: none; opacity: 0; pointer-events: none; }
.mp-head {
  height: 52px; flex: 0 0 52px; display: flex; align-items: center; gap: 8px; padding: 0 10px 0 15px;
  border-bottom: 1px solid var(--border-soft); min-width: 232px;
}
.mp-dot { width: 7px; height: 7px; border-radius: 50%; flex-shrink: 0; }
.mp-title { font-size: 13.5px; font-weight: 600; color: var(--ink-primary); flex: 1; min-width: 0; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.mp-body { flex: 1; min-height: 0; overflow: hidden; padding: 8px 0 12px; min-width: 232px; }
.mp-tree-wrap { padding-right: 2px; }
.mp-empty { text-align: center; padding: 52px 20px; }
.mp-foot {
  height: 46px; flex: 0 0 46px; border-top: 1px solid var(--border-soft); display: flex; align-items: center;
  padding: 0 10px 0 12px; gap: 4px; min-width: 232px;
}
.mp-foot-ai {
  flex: 1; display: inline-flex; align-items: center; gap: 7px; height: 30px; padding: 0 8px; border-radius: 7px;
  border: none; background: transparent; color: var(--ink-secondary); font-size: 12.5px; cursor: pointer;
}
.mp-foot-ai:hover { background: var(--paper-card-hover); color: var(--ink-primary); }

/* 顶栏：52px 降噪 */
.main-col { flex: 1; min-width: 0; display: flex; flex-direction: column; position: relative; }
.topbar {
  height: 52px; flex: 0 0 52px; display: flex; align-items: center; justify-content: space-between; padding: 0 18px;
  background: var(--paper-card); border-bottom: 1px solid var(--border-soft); z-index: 900; gap: 10px;
}
.topbar-left, .topbar-right { display: flex; align-items: center; gap: 8px; min-width: 0; }
.topbar-right { flex-shrink: 0; }
.top-panel-btn.is-collapsed { color: var(--nav-accent); background: var(--brand-soft); }
.nav-hist-btns { display: inline-flex; align-items: center; gap: 0; }
.breadcrumb { display: flex; align-items: center; gap: 7px; font-size: 13px; margin-left: 4px; overflow: hidden; white-space: nowrap; }
.bc-sec { color: var(--ink-muted); overflow: hidden; text-overflow: ellipsis; max-width: 260px; }
.bc-sep { color: var(--ink-muted); opacity: .6; font-size: 12px; }
.bc-cur { color: var(--ink-primary); font-weight: 600; overflow: hidden; text-overflow: ellipsis; max-width: 280px; }
.admin-menu-trigger { display: inline-flex; align-items: center; }
.user-box { display: flex; align-items: center; gap: 7px; cursor: pointer; padding: 3px 6px; border-radius: 8px; color: var(--ink-primary); }
.user-box:hover { background: var(--paper-bg-soft); }
.user-name { font-size: 12.5px; max-width: 120px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.content-area { flex: 1; overflow-y: auto; }

/* 抽屉与命令面板内沿用组件 */
.pop-sec { margin-bottom: 14px; padding-bottom: 10px; border-bottom: 1px dashed var(--border-soft); }
.pop-sec-title { font-size: 11.5px; font-weight: 600; color: var(--ink-muted); letter-spacing: .4px; padding: 2px 4px 8px; }
.muted-line { font-size: 12px; color: var(--ink-muted); padding: 6px 4px 10px; }
.custom-view-row {
  display: flex; align-items: center; gap: 8px; padding: 7px 8px; border-radius: 8px; cursor: pointer;
  font-size: 12.5px; color: var(--ink-primary); background: var(--paper-bg-soft); margin-bottom: 4px;
}
.custom-view-row:hover { background: var(--brand-soft); color: var(--nav-accent); }
.custom-view-row .cv-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pub-sub-label { font-size: 11px; color: var(--ink-muted); margin: 10px 0 6px; font-weight: 600; }
.pub-custom-view {
  display: flex; align-items: center; gap: 7px; padding: 6px 8px; border-radius: 7px; cursor: pointer;
  font-size: 12px; color: var(--ink-primary); background: var(--paper-bg-soft); margin-bottom: 4px;
}
.pub-custom-view:hover { background: var(--brand-soft); }
.pub-collapse { margin-top: 6px; border-top: 1px solid var(--border-soft); }
.menu-pop-quick { display: flex; flex-wrap: wrap; gap: 6px; padding-bottom: 8px; }
.quick-item, .pub-menu-link {
  display: inline-flex; align-items: center; gap: 4px; font-size: 12px; padding: 5px 9px;
  border-radius: 7px; background: var(--paper-bg-soft); color: var(--ink-secondary); cursor: pointer;
}
.quick-item:hover, .pub-menu-link:hover { background: var(--brand-soft); color: var(--ink-primary); }
.pub-menu-links { display: flex; flex-wrap: wrap; gap: 6px; }

.cmd-result-list { margin-top: 10px; max-height: 380px; overflow-y: auto; display: flex; flex-direction: column; gap: 2px; }
.cmd-item { display: flex; align-items: center; gap: 9px; padding: 9px 10px; border-radius: 8px; cursor: pointer; font-size: 13px; }
.cmd-item:hover, .cmd-item.active { background: var(--brand-soft); color: var(--ink-primary); }
.cmd-path { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
/* 空间前缀 chip：同名菜单分布在多个空间时靠它区分；路径过长由 cmd-path 省略，悬停 title 看完整路由 */
.cmd-space { flex-shrink: 0; max-width: 46%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 11.5px; line-height: 1.5; padding: 1px 6px; border-radius: 6px; background: var(--paper-bg); border: 1px solid var(--border-soft); color: var(--ink-secondary); }
.cmd-sep { flex-shrink: 0; color: var(--ink-muted); opacity: .6; }

@media (max-width: 960px) {
  .top-search-input { width: 130px !important; }
  .user-name { display: none; }
}
</style>
