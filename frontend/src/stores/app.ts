import { defineStore } from 'pinia'
import { backgroundTaskApi, bankApi, sysApi, undoApi } from '@/api'
import type { Bank, BankGroup, MenuNode, Subsystem } from '@/types'

let bgRefreshHandler: (() => void) | null = null

export const useAppStore = defineStore('app', {
  state: () => ({
    subsystems: [] as Subsystem[],
    menus: [] as MenuNode[],
    flatMenus: [] as MenuNode[],
    banks: [] as Bank[],
    groups: [] as BankGroup[],
    activeSubsystemId: null as number | null,
    undoList: [] as any[],
    undoTimer: null as any,
    bgTasks: [] as any[],
    bgTimer: null as any,
    bgPolling: false,
    loadedNav: false,
  }),
  actions: {
    async loadBanks() {
      const res = await bankApi.list()
      this.banks = res.banks || []
      this.groups = res.groups || []
      return res
    },
    async loadNav(force = false) {
      if (this.loadedNav && !force) return
      try {
        const [subs, menus, flat] = await Promise.all([
          sysApi.subsystems(),
          sysApi.menus().catch(() => []),
          sysApi.menusFlat().catch(() => []),
        ])
        this.subsystems = (subs as Subsystem[]).filter(s => s.enabled !== false)
        if (this.activeSubsystemId != null && !this.subsystems.some(s => s.id === this.activeSubsystemId)) {
          this.activeSubsystemId = null
        }
        // menus 可能是树或 flat；统一处理
        const mList: any[] = Array.isArray(menus) ? menus : []
        this.menus = mList
        this.flatMenus = Array.isArray(flat) && flat.length ? flat as MenuNode[] : this.flatten(mList)
        this.loadedNav = true
      } catch {}
    },
    flatten(nodes: MenuNode[]): MenuNode[] {
      const out: MenuNode[] = []
      const walk = (ns: MenuNode[]) => ns.forEach(n => { out.push(n); if (n.children?.length) walk(n.children) })
      walk(nodes || [])
      return out
    },
    async refreshUndo() {
      try { this.undoList = (await undoApi.active()) || [] } catch { /* 忽略 */ }
    },
    startUndoPolling() {
      this.stopUndoPolling()
      this.refreshUndo()
      this.undoTimer = setInterval(() => this.refreshUndo(), 20000)
    },
    stopUndoPolling() {
      if (this.undoTimer) { clearInterval(this.undoTimer); this.undoTimer = null }
    },
    async refreshBackgroundTasks() {
      try { this.bgTasks = (await backgroundTaskApi.active()) || [] } catch { /* 轮询失败不影响页面 */ }
    },
    startBackgroundTaskPolling() {
      this.stopBackgroundTaskPolling()
      this.bgPolling = true
      bgRefreshHandler = () => { this.refreshBackgroundTasks() }
      window.addEventListener('studio-bg-tasks-refresh', bgRefreshHandler)
      const tick = async () => {
        await this.refreshBackgroundTasks()
        if (!this.bgPolling) return
        // 有任务时 2 秒刷新进度；空闲时 12 秒轻量轮询，任务一开始就能在顶栏出现
        this.bgTimer = setTimeout(tick, this.bgTasks.length ? 2000 : 12000)
      }
      tick()
    },
    stopBackgroundTaskPolling() {
      this.bgPolling = false
      if (this.bgTimer) { clearTimeout(this.bgTimer); this.bgTimer = null }
      if (bgRefreshHandler) {
        window.removeEventListener('studio-bg-tasks-refresh', bgRefreshHandler)
        bgRefreshHandler = null
      }
    },
  },
})
