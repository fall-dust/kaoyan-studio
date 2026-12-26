import { defineStore } from 'pinia'
import { bankApi, sysApi, undoApi } from '@/api'
import type { Bank, BankGroup, MenuNode, Subsystem } from '@/types'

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
  },
})
