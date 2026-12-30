import { defineStore } from 'pinia'
import { backgroundTaskApi, bankApi, dailyApi, sysApi, undoApi } from '@/api'
import type { Bank, BankGroup, MenuNode, Subsystem } from '@/types'

let bgRefreshHandler: (() => void) | null = null
// 模块级跟踪运行中→完成/失败的状态跃迁（非响应式，避免多余触发组件渲染）
const knownRunning = new Map<string, any>()
const pendingFinishCheck = new Map<string, number>() // key -> 首次从运行列表消失的时间戳
const notifiedFinishKeys = new Set<string>()
let bgInitialLoaded = false

function taskTrackKey(t: any): string {
  // 全局唯一键只认 t.key（daily-gen- / daily-check- / tutor-run- / tutor-batch-），绝不直接拿数字 taskId 跨类型拼接
  return String(t?.key || t?.taskId || '')
}
function normalizeTaskId(t: any): string {
  const k = taskTrackKey(t)
  return k.startsWith('daily-gen-') ? k.slice('daily-gen-'.length) : k
}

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
    bgRecent: [] as any[],
    bgTimer: null as any,
    bgPolling: false,
    dailyPanelShow: false,
    dailyPanelTab: 'mine' as string,
    dailyPanelJobId: '' as string,
    dailyPanelTick: 0,
    dailySavedTick: 0,
    tutorTaskQuestionId: null as number | null,
    tutorTaskDrawerShow: false,
    tutorBatchId: null as number | null,
    batchTaskDrawerShow: false,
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
      const activeRes = await backgroundTaskApi.active().then(r => r || null).catch(() => null)
      const recentRes = await backgroundTaskApi.recent().then(r => Array.isArray(r) ? r : null).catch(() => null)
      if (activeRes) this.bgTasks = activeRes
      if (recentRes) this.bgRecent = recentRes

      const stillActive = new Set(this.bgTasks.map(t => taskTrackKey(t)))
      if (!bgInitialLoaded) {
        for (const t of this.bgTasks) knownRunning.set(taskTrackKey(t), t)
        // 首次加载的既有历史记录不做弹窗通知，只作为基线，避免刷新页面狂弹旧通知
        for (const r of this.bgRecent) notifiedFinishKeys.add(taskTrackKey(r))
        bgInitialLoaded = true
        return
      }
      // 新出现的运行任务加入跟踪；从运行列表消失的进入「待确认终态」队列，直到在 recent 中看到其成功/失败状态
      for (const t of this.bgTasks) {
        const k = taskTrackKey(t)
        knownRunning.set(k, t)
        // 同一任务重试后重新进入 RUNNING（尤其复用 runId 的精讲续跑），重置终态通知门禁使下次完成可再次提醒
        notifiedFinishKeys.delete(k)
      }
      const now = Date.now()
      for (const k of Array.from(knownRunning.keys())) {
        if (!stillActive.has(k)) {
          knownRunning.delete(k)
          if (!pendingFinishCheck.has(k)) pendingFinishCheck.set(k, now)
        }
      }
      const toNotify: any[] = []
      for (const [k, firstMissingAt] of Array.from(pendingFinishCheck.entries())) {
        const r = this.bgRecent.find(x => taskTrackKey(x) === k)
        if (r && (r.status === 'SUCCESS' || r.status === 'FAILED')) {
          if (!notifiedFinishKeys.has(k)) {
            notifiedFinishKeys.add(k)
            toNotify.push(r)
          }
          pendingFinishCheck.delete(k)
        } else if (now - firstMissingAt > 10000) {
          // 取消的任务完全回退、不进入 recent；10 秒内确认不到终态即视为已取消，静默丢弃绝不弹失败通知
          pendingFinishCheck.delete(k)
        }
      }
      for (const ev of toNotify) {
        try { window.dispatchEvent(new CustomEvent('studio:bg-task-finished', { detail: ev })) } catch { /* 忽略 */ }
      }
    },
    startBackgroundTaskPolling() {
      this.stopBackgroundTaskPolling()
      this.bgPolling = true
      bgRefreshHandler = () => { this.refreshBackgroundTasks() }
      window.addEventListener('studio-bg-tasks-refresh', bgRefreshHandler)
      const tick = async () => {
        await this.refreshBackgroundTasks()
        if (!this.bgPolling) return
        // 有运行中任务或刚结束的待确认终态时 2 秒刷新；空闲时 10 秒轻量轮询
        this.bgTimer = setTimeout(tick, (this.bgTasks.length || pendingFinishCheck.size) ? 2000 : 10000)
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
      // 清空模块级跟踪状态与旧用户缓存列表，避免 SPA 内切换账号后带入上一账号的基线与未完成任务
      knownRunning.clear()
      pendingFinishCheck.clear()
      notifiedFinishKeys.clear()
      bgInitialLoaded = false
      this.bgTasks = []
      this.bgRecent = []
    },
    /** SPA 内退出登录（AppShell 卸载）时清理跨用户不应保留的全局缓存与抽屉状态。 */
    resetSessionState() {
      this.stopBackgroundTaskPolling()
      this.stopUndoPolling()
      this.loadedNav = false
      this.undoList = []
      this.dailyPanelShow = false
      this.dailyPanelJobId = ''
      this.dailyPanelTab = 'mine'
      this.tutorTaskQuestionId = null
      this.tutorTaskDrawerShow = false
      this.tutorBatchId = null
      this.batchTaskDrawerShow = false
    },
    /** 每日一句数据变更专用信号（不借用题库全局 refreshTick，避免误触发题库管理/题卡抽屉刷新） */
    notifyDailySaved() {
      this.dailySavedTick += 1
    },
    /** 全局单例句库抽屉：任意页面/全局通知点击都可定位到指定 tab 与生成任务 jobId。 */
    openDailyLibrary(tab = 'mine', jobId = '') {
      this.dailyPanelTab = tab || 'mine'
      this.dailyPanelJobId = jobId || ''
      this.dailyPanelTick += 1
      this.dailyPanelShow = true
      if (jobId) {
        dailyApi.markGenJobSeen(jobId).then(() => {
          const row = this.bgRecent.find(r => (r.kind === 'daily_gen_preview') && (normalizeTaskId(r) === jobId || r.taskId === jobId))
          if (row) row.seen = true
        }).catch(() => {})
      }
    },
    /** 全局查看某题 AI 精讲（不跳研习卷、不干扰研习卷浏览位置记忆）。 */
    openTutorTask(questionId: number) {
      const qid = Number(questionId)
      if (!qid) return
      this.tutorTaskQuestionId = qid
      this.tutorTaskDrawerShow = true
    },
    /** 全局查看批量 AI 精讲批次详情抽屉。 */
    openTaskBatch(batchId: number) {
      const bid = Number(batchId)
      if (!bid) return
      this.tutorBatchId = bid
      this.batchTaskDrawerShow = true
    },
    /** 任务中心「查看结果」统一入口：按 kind 打开对应结果载体，并消除该条未读。 */
    openTaskResult(task: any) {
      const kind = String(task?.kind || '')
      if (!task) return
      this.markTaskSeen(task).catch(() => {})
      if (kind === 'daily_gen_preview') {
        const jobId = String(task.jobId || task.taskId || '').replace(/^daily-gen-/, '')
        this.openDailyLibrary('studio', jobId)
      } else if (kind === 'daily_auto_check') {
        this.openDailyLibrary('mine', '')
      } else if (kind === 'tutor_run') {
        this.openTutorTask(Number(task.questionId))
      } else if (kind === 'tutor_batch') {
        this.openTaskBatch(Number(task.batchId || task.taskId))
      }
    },
    async markTaskSeen(task: any) {
      if (!task || task.seen) return
      task.seen = true
      await backgroundTaskApi.markSeen({ kind: String(task.kind), taskId: String(task.taskId) }).catch(() => {})
    },
  },
})
