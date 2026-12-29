import { defineStore } from 'pinia'
import { authApi } from '@/api'
import { refreshDictCatalog, resetDictCatalogCache } from '@/utils/subjectScope'
import type { UserInfo } from '@/types'

export const useAuthStore = defineStore('auth', {
  state: () => ({
    user: null as UserInfo | null,
    loaded: false,
  }),
  getters: {
    isLoggedIn: (s) => !!s.user,
    isAdmin: (s) => !!s.user?.permissions?.includes('system:admin') || !!s.user?.roles?.includes('OWNER') || !!s.user?.roles?.includes('ADMIN'),
  },
  actions: {
    async fetchMe() {
      try {
        this.user = await authApi.me()
        await refreshDictCatalog(true)
      } catch {
        this.user = null
        resetDictCatalogCache()
      }
      this.loaded = true
      return this.user
    },
    async login(username: string, password: string) {
      await authApi.login(username, password)
      this.loaded = false
      resetDictCatalogCache()
      return this.fetchMe()
    },
    async register(payload: { username: string; displayName?: string; password: string; confirmPassword: string }) {
      const user = await authApi.register(payload)
      resetDictCatalogCache()
      this.user = user
      this.loaded = true
      try { await refreshDictCatalog(true) } catch {}
      return user
    },
    async logout() {
      try { await authApi.logout() } catch {}
      this.user = null
      resetDictCatalogCache()
    },
    hasPerm(code?: string) {
      if (!code) return true
      if (!this.user) return false
      return this.isAdmin || this.user.permissions?.includes(code)
    },
  },
})
