import { createApp } from 'vue'
import { createPinia } from 'pinia'
import naive from 'naive-ui'
import App from './App.vue'
import router from './router'
import './style.css'
import 'katex/dist/katex.min.css'
import { useThemeStore } from '@/stores/theme'
import { useAuthStore } from '@/stores/auth'
import { setUnauthorizedHandler } from './api/client'
import { applyGlobalInputDefaults } from './utils/naiveDefaults'

applyGlobalInputDefaults()
const app = createApp(App)
const pinia = createPinia()
app.use(pinia)
app.use(naive)
app.use(router)

setUnauthorizedHandler(() => {
  try { useAuthStore().user = null } catch {}
  if (router.currentRoute.value.path !== '/login' && router.currentRoute.value.path !== '/register') {
    router.push({ path: '/login', query: { redirect: router.currentRoute.value.fullPath } })
  }
})

const themeStore = useThemeStore()
themeStore.apply()

app.mount('#app')
