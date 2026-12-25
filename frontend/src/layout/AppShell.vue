<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NAvatar, NDropdown, NTooltip, NInput, NTag, NTree, NEmpty, NScrollbar, NSelect, useMessage } from 'naive-ui'
import type { TreeOption } from 'naive-ui'
import { useAuthStore } from '@/stores/auth'
import { useThemeStore } from '@/stores/theme'
import { useAppStore } from '@/stores/app'
import { viewApi } from '@/api'
import AppIcon from '@/components/AppIcon.vue'
import UndoBar from '@/components/UndoBar.vue'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const theme = useThemeStore()
const app = useAppStore()
const message = useMessage()

const menuOpen = ref(false)
const searchKw = ref('')
const viewKeySet = ref<Set<string>>(new Set())

const FAV_KEY = 'studio_fav_subs'
const favSubIds = ref<number[]>(readFavSubs())
function readFavSubs(): number[] {
  try { const raw = localStorage.getItem(FAV_KEY); if (raw) return JSON.parse(raw) } catch {}
  return []
}
window.addEventListener('studio-fav-subs-changed', ((e: CustomEvent) => { favSubIds.value = e.detail || readFavSubs() }) as EventListener)

const baseRailItems = [
  { to: '/', label: '首页', icon: 'Home', key: 'home' },
  { to: '/bank-admin', label: '题库', icon: 'Database', key: 'bank' },
  { to: '/papers', label: '试卷', icon: 'BookOpen', key: 'papers' },
  { to: '/my', label: '学习', icon: 'GraduationCap', key: 'my' },
  { to: '/views', label: '视图', icon: 'Layers', key: 'views' },
  { to: '/pool', label: '错题池', icon: 'BookMarked', key: 'pool' },
  { to: '/drill', label: '复现', icon: 'RotateCcw', key: 'drill' },
  { to: '/kpmap', label: '考点', icon: 'Target', key: 'kpmap' },
  { to: '/stats', label: '统计', icon: 'ChartColumn', key: 'stats' },
  { to: '/ai/chat', label: 'AI', icon: 'Sparkles', key: 'ai' },
  { to: '/knowledge', label: '笔记', icon: 'NotebookPen', key: 'kb' },
  { to: '/judge-log', label: '判卷', icon: 'ListChecks', key: 'judge' },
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

// 顶栏切换空间：同步内存状态 + 写入 URL（scope/space），使所有读 URL 的视图立即按新空间重载数据
function onSpaceChange(sid: number | null) {
  app.activeSubsystemId = sid ?? null
  const code = subCode(sid)
  const scope = subScope(sid)
  const next: Record<string, any> = { ...route.query }
  delete next.scope
  delete next.space
  let targetPath = route.path

  if (!sid || !code) {
    // 回到全部空间总览：清掉空间过滤，页面重载全量数据
    message.info('已切换到全部空间（总览）')
  } else if (scope) {
    // 408 / 数学空间：写入 scope 供科目维度视图消费
    next.scope = scope
    if (targetPath === '/knowledge') next.space = code
    // 单卷做题页与当前科目不一致时跳到该科试卷列表，避免错看另一科的卷子
    if (targetPath.startsWith('/view/')) targetPath = '/papers'
    message.success(`已进入「${(app.subsystems.find((x: any) => x.id === sid) as any)?.name || code}」空间`)
  } else if (code === 'kb') {
    targetPath = '/knowledge'
    next.space = 'kb'
    message.success('已进入「知识库」空间')
  } else {
    next.space = code
    if (targetPath.startsWith('/view/')) targetPath = '/papers'
    message.success(`已切换到「${(app.subsystems.find((x: any) => x.id === sid) as any)?.name || code}」空间，可在左上角菜单选择该空间功能`)
  }
  router.replace({ path: targetPath, query: next }).catch(() => {})
  // 非科目 scope 的空间（如 eng / global）自动展开菜单树展示该空间专属功能入口
  if (code && !scope && code !== 'kb') menuOpen.value = true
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
    viewKeySet.value = new Set(vs.map(v => v.viewKey))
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
  }
  if (fixed[viewKey]) return fixed[viewKey]
  if (viewKeySet.value.has(viewKey)) return `/view/${encodeURIComponent(viewKey)}`
  return `/menu-view/${encodeURIComponent(viewKey)}`
}

function goMenuNode(opt: TreeOption) {
  const rawSubId = (opt as any).subsystemId ?? (opt as any).raw?.subsystemId ?? null
  if ((opt as any).isGroupSpace) {
    // 点击空间分组头则切换空间
    return
  }
  if (opt.children?.length && !opt.viewKey) return
  const r = resolveMenuRoute(opt.viewKey as string, rawSubId)
  if (r) {
    router.push(r)
    menuOpen.value = false
  }
}

const activeSubObj = computed(() => app.subsystems.find(s => s.id === app.activeSubsystemId) || null)
const subsystemOptions = computed(() => {
  const list = favSubIds.value.length ? app.subsystems.filter(s => favSubIds.value.includes(s.id)) : app.subsystems
  return list.map(s => ({ label: s.name, value: s.id }))
})

// 图标轨：固定精致的全局功能入口（不铺平铺年份菜单、不出现空心圆兜底图标），仅随当前空间带上 scope 参数
const railItems = computed(() => {
  const sid = app.activeSubsystemId
  const scope = subScope(sid)
  const code = subCode(sid)
  return baseRailItems.map(item => {
    if (scope && ['papers', 'my', 'pool', 'drill', 'kpmap', 'stats', 'judge'].includes(item.key)) {
      return { ...item, to: `${item.to}?scope=${scope}` }
    }
    if (item.key === 'kb' && code && code !== 'global') return { ...item, to: `${item.to}?space=${code}` }
    return { ...item }
  })
})
function isRailActive(to: string) {
  const [p, qs] = to.split('?')
  if (p === '/') return route.path === '/'
  const pathMatch = route.path === p || route.path.startsWith(p + '/')
  if (!pathMatch) return false
  if (p === '/ai/chat' && route.path.startsWith('/ai/')) return true
  if (!qs) return true
  const sp = new URLSearchParams(qs)
  const wantScope = sp.get('scope')
  if (wantScope) return (route.query.scope || '') === wantScope
  const wantSpace = sp.get('space')
  if (wantSpace) return (route.query.space || '') === wantSpace
  return true
}

// 菜单抽屉：选中空间只显示该空间菜单；总览态按空间分组展示所有常用空间菜单（互不混淆）
const drawerTree = computed<TreeOption[]>(() => {
  const sid = app.activeSubsystemId
  const buildNodes = (flat: any[], rootsOnly: boolean): any[] => {
    const map = new Map<number, TreeOption>()
    const roots: TreeOption[] = []
    for (const m of flat) {
      if (m.hidden) continue
      map.set(m.id, {
        key: m.id, label: m.title, title: m.title, icon: m.icon,
        viewKey: m.viewKey, nodeType: m.nodeType, subsystemId: m.subsystemId,
        isLeaf: !(m.children?.length), raw: m,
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
    return roots
  }

  if (sid) {
    const flat = (app.flatMenus || []).filter(m => m.subsystemId === sid || !m.subsystemId)
    return buildNodes(flat, true)
  }
  const visibleSubs = favSubIds.value.length ? app.subsystems.filter(s => favSubIds.value.includes(s.id)) : app.subsystems
  const roots: TreeOption[] = []
  for (const s of visibleSubs) {
    const flat = (app.flatMenus || []).filter(m => m.subsystemId === s.id)
    if (!flat.length) continue
    const children = buildNodes(flat, true)
    roots.push({
      key: `space-${s.id}`, label: s.name, title: s.name, viewKey: null,
      subsystemId: s.id, children, isLeaf: false, isGroupSpace: true,
    } as any)
  }
  return roots
})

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

function handleMainClick() {
  if (menuOpen.value) menuOpen.value = false
}
</script>

<template>
  <div class="shell">
    <!-- 72px 图标轨 -->
    <aside class="icon-rail">
      <div class="rail-logo" title="考研书斋" @click="router.push('/')">
        <span class="seal">研</span>
      </div>
      <div class="rail-items">
        <NTooltip v-for="item in railItems" :key="item.to" placement="right" :delay="200">
          <template #trigger>
            <div class="rail-btn" :class="{ active: isRailActive(item.to) }" @click="router.push(item.to)">
              <AppIcon :name="item.icon" :size="20" />
              <span class="rail-label">{{ item.label }}</span>
            </div>
          </template>
          {{ item.label }}
        </NTooltip>
      </div>
      <div class="rail-bottom">
        <NTooltip placement="right">
          <template #trigger>
            <div class="rail-btn" :class="{ active: route.path === '/theme' }" @click="router.push('/theme')">
              <AppIcon name="Palette" :size="20" />
              <span class="rail-label">主题</span>
            </div>
          </template>
          主题中心
        </NTooltip>
        <NTooltip placement="right">
          <template #trigger>
            <div class="rail-btn" :class="{ active: route.path === '/system' }" @click="router.push('/system')">
              <AppIcon name="Settings" :size="20" />
              <span class="rail-label">治理</span>
            </div>
          </template>
          子系统与权限治理
        </NTooltip>
        <NTooltip placement="right">
          <template #trigger>
            <div class="rail-btn" @click="theme.toggleDark()">
              <AppIcon :name="theme.dark ? 'Sun' : 'Moon'" :size="20" />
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
          <n-button quaternary circle @click="menuOpen = !menuOpen" title="展开导航菜单">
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
        <div v-if="menuOpen" class="menu-pop">
          <div class="menu-pop-head">
            <span style="font-weight:600; color:var(--ink-primary)">{{ activeSubObj ? activeSubObj.name + ' · 空间菜单' : '全部空间导航（按空间分组）' }}</span>
            <div style="display:flex; align-items:center; gap:4px">
              <NButton v-if="activeSubObj" size="tiny" quaternary @click="onSpaceChange(null)">回总览</NButton>
              <NButton size="tiny" quaternary circle @click="menuOpen = false"><template #icon><AppIcon name="X" :size="14" /></template></NButton>
            </div>
          </div>
          <div class="menu-pop-quick">
            <div class="quick-item" @click="router.push('/bank-admin'); menuOpen = false">题库工作台</div>
            <div class="quick-item" @click="router.push('/papers'); menuOpen = false">试卷库</div>
            <div class="quick-item" @click="router.push('/views'); menuOpen = false">视图与挂载</div>
            <div class="quick-item" @click="router.push('/data'); menuOpen = false">数据管理</div>
            <div class="quick-item" @click="router.push('/drill'); menuOpen = false">错题复现</div>
            <div class="quick-item" @click="router.push('/system'); menuOpen = false">菜单与权限</div>
          </div>
          <NScrollbar style="height: calc(100% - 112px)">
            <NTree
              v-if="drawerTree.length"
              :data="drawerTree"
              block-node
              :render-label="renderTreeLabel"
              @update:selected-keys="(_, nodes) => nodes[0] && goMenuNode(nodes[0])"
            />
            <NEmpty v-else description="当前空间暂无菜单节点" size="small" style="padding: 24px 0" />
          </NScrollbar>
        </div>
      </Transition>

      <main class="content-area" @click="handleMainClick">
        <router-view />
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
.rail-label { font-size: 10.5px; letter-spacing: .5px; }
.rail-bottom { display: flex; flex-direction: column; gap: 2px; align-items: center; }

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
  position: fixed; left: 86px; top: 68px; bottom: 16px; width: 320px; z-index: 1100;
  background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 14px;
  box-shadow: 0 14px 40px rgba(15, 35, 30, 0.18); padding: 12px; display: flex; flex-direction: column;
}
.menu-pop-head { display: flex; align-items: center; justify-content: space-between; padding: 0 4px 8px; font-size: 14px; }
.menu-pop-quick { display: grid; grid-template-columns: repeat(2, 1fr); gap: 6px; padding-bottom: 10px; border-bottom: 1px solid var(--border-soft); margin-bottom: 8px; }
.quick-item { font-size: 12px; padding: 6px 8px; border-radius: 7px; background: var(--paper-bg-soft); color: var(--ink-secondary); cursor: pointer; text-align: center; }
.quick-item:hover { background: var(--brand-soft); color: var(--brand); }
.content-area { flex: 1; overflow-y: auto; min-height: 0; }

@media (max-width: 860px) {
  .user-name, .top-title { display: none; }
}
</style>




