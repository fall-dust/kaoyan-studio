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

const railItems = [
  { to: '/', label: '首页', icon: 'Home' },
  { to: '/bank-admin', label: '题库', icon: 'Database' },
  { to: '/papers', label: '试卷', icon: 'BookOpen' },
  { to: '/views', label: '视图', icon: 'Layers' },
  { to: '/drill', label: '复现', icon: 'RotateCcw' },
  { to: '/ai/chat', label: 'AI 对话', icon: 'MessageSquare' },
  { to: '/ai/studio', label: 'AI 工坊', icon: 'Wand2' },
  { to: '/knowledge', label: '笔记', icon: 'NotebookPen' },
  { to: '/stats', label: '统计', icon: 'ChartColumn' },
]

onMounted(async () => {
  await app.loadNav()
  app.loadBanks().catch(() => {})
  app.startUndoPolling()
  try {
    const vs = await viewApi.list()
    viewKeySet.value = new Set(vs.map(v => v.viewKey))
  } catch {}
})
watch(() => auth.user, (u) => {
  if (!u) app.stopUndoPolling()
})

function resolveMenuRoute(viewKey?: string | null) {
  if (!viewKey) return null
  const fixed: Record<string, string> = {
    'bank-admin': '/bank-admin',
    drill: '/drill',
    pool: '/drill',
    'math-log': '/drill',
    knowledge: '/knowledge',
    kpmap: '/kpmap',
    my: '/my',
    stats: '/stats',
  }
  if (fixed[viewKey]) return fixed[viewKey]
  if (viewKeySet.value.has(viewKey)) return `/view/${encodeURIComponent(viewKey)}`
  return `/menu-view/${encodeURIComponent(viewKey)}`
}

function goMenuNode(opt: TreeOption) {
  if (opt.children?.length && !opt.viewKey) return
  const r = resolveMenuRoute(opt.viewKey as string)
  if (r) {
    router.push(r)
    menuOpen.value = false
  }
}

const subsystemOptions = computed(() => app.subsystems.map(s => ({ label: s.name, value: s.id })))

// 根据当前激活子系统构建菜单树；同时提供常用后台功能入口
const drawerTree = computed<TreeOption[]>(() => {
  const sid = app.activeSubsystemId
  let flat = app.flatMenus || []
  if (sid) flat = flat.filter(m => m.subsystemId === sid || !m.subsystemId)
  else if (app.subsystems.length) flat = flat.filter(m => m.subsystemId === app.subsystems[0].id || !m.subsystemId)

  const map = new Map<number, TreeOption>()
  const roots: TreeOption[] = []
  for (const m of flat) {
    if (m.hidden) continue
    map.set(m.id, {
      key: m.id,
      label: m.title,
      title: m.title,
      icon: m.icon,
      viewKey: m.viewKey,
      nodeType: m.nodeType,
      isLeaf: !(m.children?.length),
      raw: m,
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
  { label: '个人中心', key: 'my' },
  { label: '主题中心', key: 'theme' },
  { type: 'divider', key: 'd1' },
  { label: '退出登录', key: 'logout' },
])

function onUserSelect(key: string) {
  if (key === 'logout') doLogout()
  else router.push(key === 'theme' ? '/theme' : '/my')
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
            <div class="rail-btn" :class="{ active: route.path === item.to || (item.to !== '/' && route.path.startsWith(item.to + '/')) }" @click="router.push(item.to)">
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
            placeholder="选择子系统空间"
            clearable
            size="small"
            style="width: 210px"
          />
          <span class="top-title">{{ route.meta.title || '书斋' }}</span>
        </div>
        <div class="topbar-right">
          <NInput v-model:value="searchKw" size="small" placeholder="搜题干 / qid / 章节…" clearable style="width: 210px" @keyup.enter="doSearch">
            <template #prefix><AppIcon name="Search" :size="14" /></template>
          </NInput>
          <NButton size="small" secondary type="primary" @click="router.push('/bank-admin')">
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
            <span style="font-weight:600; color:var(--ink-primary)">导航与空间菜单</span>
            <NButton size="tiny" quaternary circle @click="menuOpen = false"><template #icon><AppIcon name="X" :size="14" /></template></NButton>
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
  display: flex; flex-direction: column; align-items: center; padding: 12px 0 10px; z-index: 1200; position: relative;
}
.rail-logo { margin-bottom: 14px; cursor: pointer; }
.seal {
  display: inline-flex; align-items: center; justify-content: center; width: 40px; height: 40px;
  background: #b54534; color: #f8f1e4; border: 1.5px solid rgba(248,241,228,.8); outline: 2px solid #b54534;
  font-family: var(--font-serif); font-weight: 900; font-size: 22px; border-radius: 8px;
}
.rail-items { display: flex; flex-direction: column; gap: 4px; flex: 1; overflow-y: auto; width: 100%; align-items: center; padding: 0 4px; }
.rail-items::-webkit-scrollbar { display: none; }
.rail-btn {
  width: 60px; padding: 8px 0 6px; border-radius: 10px; display: flex; flex-direction: column; align-items: center; gap: 3px;
  cursor: pointer; color: var(--rail-ink); transition: all .18s ease;
}
.rail-btn:hover { background: rgba(255,255,255,0.09); color: #fff; }
.rail-btn.active { background: rgba(255,255,255,0.16); color: #fff; font-weight: 600; }
.rail-label { font-size: 10.5px; letter-spacing: .5px; }
.rail-bottom { display: flex; flex-direction: column; gap: 4px; align-items: center; }

.main-col { flex: 1; min-width: 0; display: flex; flex-direction: column; position: relative; }
.topbar {
  height: 58px; flex: 0 0 58px; display: flex; align-items: center; justify-content: space-between; padding: 0 22px;
  background: var(--paper-card); border-bottom: 1px solid var(--border-soft); z-index: 900;
}
.topbar-left, .topbar-right { display: flex; align-items: center; gap: 10px; }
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
