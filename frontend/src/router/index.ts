import { createRouter, createWebHistory, RouteRecordRaw } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { ensureCsrf } from '@/api/client'

const routes: RouteRecordRaw[] = [
  { path: '/login', name: 'login', component: () => import('@/views/LoginView.vue'), meta: { public: true, title: '登录', mode: 'login' } },
  { path: '/register', name: 'register', component: () => import('@/views/LoginView.vue'), meta: { public: true, title: '注册账号', mode: 'register' } },
  {
    path: '/',
    component: () => import('@/layout/AppShell.vue'),
    children: [
      { path: '', name: 'home', component: () => import('@/views/DashboardView.vue'), meta: { title: '书斋首页' } },
      { path: 'bank-admin', name: 'bank-admin', component: () => import('@/views/BankAdminView.vue'), meta: { title: '题库管理' } },
      { path: 'shared', name: 'shared', component: () => import('@/views/SharedCenterView.vue'), meta: { title: '共享题库' } },
      { path: 'subject-type-admin', name: 'subject-type-admin', component: () => import('@/views/SubjectTypeAdminView.vue'), meta: { title: '我的科目' } },
      { path: 'papers', redirect: (to) => ({ path: '/views', query: to.query }) },
      { path: 'views', name: 'views', component: () => import('@/views/ViewsManageView.vue'), meta: { title: '视图管理' } },
      { path: 'menus', name: 'menus', component: () => import('@/views/MenuManageView.vue'), meta: { title: '菜单管理' } },
      { path: 'view/:viewKey', name: 'view-study', component: () => import('@/views/ViewStudyView.vue'), meta: { title: '视图研习' } },
      { path: 'drill', name: 'drill', component: () => import('@/views/WrongCenterView.vue'), meta: { title: '错题' } },
      { path: 'pool', redirect: (to) => ({ path: '/drill', query: { ...to.query, tab: 'manage' } }) },
      { path: 'math-log', name: 'math-log', component: () => import('@/views/JudgeLogView.vue'), meta: { title: '判分记录' } },
      { path: 'judge-log', name: 'judge-log', component: () => import('@/views/JudgeLogView.vue'), meta: { title: '判分记录' } },
      { path: 'kpmap', name: 'kpmap', component: () => import('@/views/KpIndexView.vue'), meta: { title: '考点索引' } },
      { path: 'my', name: 'my', component: () => import('@/views/MyCenterView.vue'), meta: { title: '学习中心' } },
      { path: 'my/prompts', name: 'my-prompts', component: () => import('@/views/MyPromptsView.vue'), meta: { title: '我的 AI 提示词' } },
      { path: 'favorites', name: 'favorites', component: () => import('@/views/FavoritesView.vue'), meta: { title: '收藏' } },
      { path: 'notes', name: 'notes', component: () => import('@/views/NotesView.vue'), meta: { title: '笔记' } },
      { path: 'profile', name: 'profile', component: () => import('@/views/ProfileView.vue'), meta: { title: '个人中心' } },
      { path: 'ai/chat', name: 'ai-chat', component: () => import('@/views/AiChatView.vue'), meta: { title: 'AI 工作台', permsAny: ['ai:use'] } },
      { path: 'ai/studio', name: 'ai-studio', component: () => import('@/views/AiStudioView.vue'), meta: { title: 'AI 工坊', permsAny: ['ai:use'] } },
      { path: 'ai/prompts', name: 'ai-prompts', component: () => import('@/views/AiPromptView.vue'), meta: { title: '提示词治理', permsAny: ['system:admin'] } },
      // 知识库各页是彼此独立的功能页（各有路由与注册项），导航由左侧菜单承担
      { path: 'kb', name: 'kb-home', component: () => import('@/views/kb/KbHomeView.vue'), meta: { title: '知识总览', permsAny: ['kb:read'] } },
      { path: 'kb/docs', name: 'kb-docs', component: () => import('@/views/kb/KbDocsView.vue'), meta: { title: '知识文档', permsAny: ['kb:read'] } },
      { path: 'kb/docs/:id', name: 'kb-doc', component: () => import('@/views/kb/KbDocsView.vue'), meta: { title: '知识文档', permsAny: ['kb:read'] } },
      { path: 'kb/search', name: 'kb-search', component: () => import('@/views/kb/KbSearchView.vue'), meta: { title: '知识检索', permsAny: ['kb:read'] } },
      { path: 'kb/sync', name: 'kb-sync', component: () => import('@/views/kb/KbSyncView.vue'), meta: { title: '索引同步', permsAny: ['kb:read'] } },
      { path: 'kb/system', name: 'kb-system', component: () => import('@/views/kb/KbSystemView.vue'), meta: { title: '公共知识治理', permsAny: ['content:write', 'kb:read'] } },
      { path: 'stats', name: 'stats', component: () => import('@/views/StatsView.vue'), meta: { title: '统计看板' } },
      { path: 'report-center', name: 'reports', component: () => import('@/views/ReportsView.vue'), meta: { title: '批改报告' } },
      { path: 'system', name: 'system', component: () => import('@/views/SystemAdminView.vue'), meta: { title: '系统治理', permsAny: ['user:manage', 'role:manage', 'audit:read', 'ops:system', 'system:admin'] } },
      // 运行与审计日志已并入系统治理页，旧链接统一重定向到该页的「审计与运行日志」分区
      { path: 'logs', name: 'logs', redirect: { path: '/system', query: { tab: 'logs' } }, meta: { title: '运行与审计日志', permsAny: ['audit:read', 'ops:system', 'system:admin'] } },
      { path: '403', name: 'forbidden', component: () => import('@/views/ForbiddenView.vue'), meta: { title: '无权访问' } },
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
  // 旧书签 / 旧菜单链接兼容：/math/… 映射到数学（二）科目代码 302
  if (raw.startsWith('/408/')) { scope = '408'; raw = raw.slice(4) }
  else if (raw === '/408') { return '/views' }
  else if (raw.startsWith('/math/')) { scope = '302'; raw = raw.slice(5) }
  else if (raw === '/math') { return '/views?scope=302' }
  const map: Record<string, string> = {
    '/bank-admin': '/bank-admin', '/my': '/my', '/stats': '/stats', '/drill': '/drill',
    '/pool': '/pool', '/kpmap': '/kpmap', '/math-log': '/judge-log',
  }
  if (map[raw]) return map[raw] + (scope && raw !== '/bank-admin' ? `?scope=${scope}` : '')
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
  // 被标记 mustChange 的账号仅允许停留在个人中心改密，改密后重新登录
  if (auth.user.mustChange && to.path !== '/profile') {
    return { path: '/profile', query: { mustChange: '1' } }
  }
  const permsAny = to.meta.permsAny as string[] | undefined
  if (Array.isArray(permsAny) && permsAny.length > 0 && !permsAny.some(p => auth.hasPerm(p))) {
    if (to.path === '/403') return true
    return { path: '/403', query: { from: to.fullPath } }
  }
  return true
})

export default router
