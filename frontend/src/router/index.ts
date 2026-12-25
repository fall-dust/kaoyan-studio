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
      { path: 'pool', redirect: '/drill' },
      { path: 'math-log', redirect: '/drill' },
      { path: 'kpmap', name: 'kpmap', component: () => import('@/views/KpmapView.vue'), meta: { title: '题卡模块' } },
      { path: 'my', name: 'my', component: () => import('@/views/ProfileView.vue'), meta: { title: '个人中心' } },
      { path: 'knowledge', name: 'knowledge', component: () => import('@/views/KnowledgeView.vue'), meta: { title: '知识库' } },
      { path: 'ai/chat', name: 'ai-chat', component: () => import('@/views/AiChatView.vue'), meta: { title: 'AI 工作台' } },
      { path: 'ai/studio', name: 'ai-studio', component: () => import('@/views/AiStudioView.vue'), meta: { title: 'AI 工坊' } },
      { path: 'stats', name: 'stats', component: () => import('@/views/StatsView.vue'), meta: { title: '统计看板' } },
      { path: 'data', name: 'data', component: () => import('@/views/DataAdminView.vue'), meta: { title: '数据管理' } },
      { path: 'system', name: 'system', component: () => import('@/views/SystemAdminView.vue'), meta: { title: '系统治理' } },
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

router.beforeEach(async (to) => {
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
