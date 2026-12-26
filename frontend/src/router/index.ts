import { createRouter, createWebHistory, RouteRecordRaw } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { ensureCsrf } from '@/api/client'

const routes: RouteRecordRaw[] = [
  { path: '/login', name: 'login', component: () => import('@/views/LoginView.vue'), meta: { public: true, title: '登录' } },
  {
    path: '/',
    component: () => import('@/layout/AppShell.vue'),
    children: [
      { path: '', name: 'home', component: () => import('@/views/DashboardView.vue'), meta: { title: '书斋首页' } },
      { path: 'bank-admin', name: 'bank-admin', component: () => import('@/views/BankAdminView.vue'), meta: { title: '题库管理' } },
      { path: 'papers', name: 'papers', component: () => import('@/views/PapersView.vue'), meta: { title: '试卷库' } },
      { path: 'views', name: 'views', component: () => import('@/views/ViewsManageView.vue'), meta: { title: '视图与挂载' } },
      { path: 'view/:viewKey', name: 'view-study', component: () => import('@/views/ViewStudyView.vue'), meta: { title: '视图研习' } },
      { path: 'drill', name: 'drill', component: () => import('@/views/DrillPoolView.vue'), meta: { title: '错题复现' } },
      { path: 'pool', name: 'pool', component: () => import('@/views/PoolView.vue'), meta: { title: '错题池管理' } },
      { path: 'math-log', name: 'math-log', component: () => import('@/views/JudgeLogView.vue'), meta: { title: '判分记录' } },
      { path: 'judge-log', name: 'judge-log', component: () => import('@/views/JudgeLogView.vue'), meta: { title: '判分记录' } },
      { path: 'kpmap', name: 'kpmap', component: () => import('@/views/KpIndexView.vue'), meta: { title: '考点索引' } },
      { path: 'card-modules', name: 'card-modules', component: () => import('@/views/KpmapView.vue'), meta: { title: '题卡模块', permsAny: ['content:write'] } },
      { path: 'my', name: 'my', component: () => import('@/views/MyCenterView.vue'), meta: { title: '学习中心' } },
      { path: 'profile', name: 'profile', component: () => import('@/views/ProfileView.vue'), meta: { title: '个人资料' } },
      { path: 'knowledge', name: 'knowledge', component: () => import('@/views/KnowledgeView.vue'), meta: { title: '知识库' } },
      { path: 'ai/chat', name: 'ai-chat', component: () => import('@/views/AiChatView.vue'), meta: { title: 'AI 工作台' } },
      { path: 'ai/studio', name: 'ai-studio', component: () => import('@/views/AiStudioView.vue'), meta: { title: 'AI 工坊', permsAny: ['ai:admin', 'content:write'] } },
      { path: 'stats', name: 'stats', component: () => import('@/views/StatsView.vue'), meta: { title: '统计看板' } },
      { path: 'data', name: 'data', component: () => import('@/views/DataAdminView.vue'), meta: { title: '数据管理', permsAny: ['content:write'] } },
      { path: 'system', name: 'system', component: () => import('@/views/SystemAdminView.vue'), meta: { title: '系统治理', permsAny: ['user:manage', 'role:manage', 'system:admin'] } },
      { path: 'logs', name: 'logs', component: () => import('@/views/LogsView.vue'), meta: { title: '运行与审计日志', permsAny: ['audit:read', 'ops:system', 'system:admin'] } },
      { path: 'theme', name: 'theme', component: () => import('@/views/ThemeView.vue'), meta: { title: '主题中心' } },
      // 菜单里的自定义 viewKey 承接页：映射到对应功能，找不到时给明确引导页，绝不静默回首页
      { path: '/menu-view/:viewKey', name: 'menu-view', component: () => import('@/views/GenericViewLanding.vue'), meta: { title: '功能视图' } },
      { path: '/:pathMatch(.*)*', name: 'not-found', component: () => import('@/views/GenericViewLanding.vue'), meta: { title: '页面未找到' } },
    ],
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
})

function legacyHashToPath(hash: string): string | null {
  if (!hash || !hash.startsWith('#/')) return null
  let raw = hash.slice(1)
  let scope: string | null = null
  if (raw.startsWith('/408/')) { scope = '408'; raw = raw.slice(4) }
  else if (raw === '/408') { return '/papers' }
  else if (raw.startsWith('/math/')) { scope = 'math'; raw = raw.slice(5) }
  else if (raw === '/math') { return '/papers?scope=math' }
  const map: Record<string, string> = {
    '/bank-admin': '/bank-admin', '/my': '/my', '/stats': '/stats', '/drill': '/drill',
    '/pool': '/pool', '/kpmap': '/kpmap', '/knowledge': '/knowledge', '/math-log': '/judge-log',
  }
  if (map[raw]) return map[raw] + (scope && raw !== '/bank-admin' && raw !== '/knowledge' ? `?scope=${scope}` : '')
  return raw.startsWith('/') ? raw : '/' + raw
}

router.beforeEach(async (to) => {
  if (to.path === '/' && window.location.hash && window.location.hash.startsWith('#/')) {
    const mapped = legacyHashToPath(window.location.hash)
    if (mapped && mapped !== '/') return mapped
  }
  const auth = useAuthStore()
  document.title = `${String(to.meta.title || '考研书斋')} · 纸墨书斋`
  if (to.meta.public) {
    await ensureCsrf().catch(() => '')
    return true
  }
  if (!auth.loaded) {
    await ensureCsrf().catch(() => '')
    await auth.fetchMe()
  }
  if (!auth.user) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  return true
})

export default router
