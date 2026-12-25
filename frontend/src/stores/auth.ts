import { defineStore } from 'pinia'
import { authApi } from '@/api'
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
      } catch {
        this.user = null
      }
      this.loaded = true
      return this.user
    },
    async login(username: string, password: string) {
      await authApi.login(username, password)
      this.loaded = false
      return this.fetchMe()
    },
    async logout() {
      try { await authApi.logout() } catch {}
      this.user = null
    },
    hasPerm(code?: string) {
      if (!code) return true
      if (!this.user) return false
      return this.isAdmin || this.user.permissions?.includes(code)
    },
  },
})
