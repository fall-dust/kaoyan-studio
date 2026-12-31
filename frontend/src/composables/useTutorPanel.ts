import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import type { InjectionKey } from 'vue'
import { useMessage } from 'naive-ui'
import { tutorApi } from '@/api'

/**
 * AI 精讲面板的全部状态与流程（生成/轮询/重试/取消/版本切换/阅读位置记忆）。
 * TutorPanel 只做编排：顶部生成控制、阅读区、版本弹窗、生成链路、沉浸阅读弹窗
 * 四块 UI 拆成独立组件，通过 inject 共享这里的一份状态，避免多份副本各自轮询。
 */

export type DiagramMode = 'auto' | 'static' | 'anim' | 'steps'

export const DIAGRAM_MODES: { value: DiagramMode; label: string; hint: string }[] = [
  { value: 'auto', label: '智能自适应', hint: '由模型判断题型：结构关系画静态图，过程机理用动态演示，多步推理用分步图集' },
  { value: 'static', label: '静态示意图', hint: '只画一张静态结构/关系图，稳定清晰、生成最快' },
  { value: 'anim', label: '动态演示', hint: '用 SVG 动画表现指针移动、状态转移等连续过程（可暂停/重播）' },
  { value: 'steps', label: '分步图集', hint: '按 3~6 步拆解，逐步查看，帧间自动做位移动画过渡' },
]

export interface TutorPanelApi {
  questionId: number
  hasQuestionImage: boolean

  // 基础状态
  loading: boolean
  busy: boolean
  ov: any
  previewVer: any
  showVersions: boolean
  showGenModal: boolean
  genFeedback: string
  genError: string
  diagramMode: DiagramMode

  // 阅读控制
  fullTextMode: boolean
  activeBlockIdx: number
  showReaderModal: boolean
  rmCurrentIdx: number

  // 生成链路观测
  showStepsModal: boolean
  chainRunId: number | null
  expandedChainStepId: number | null
  chainStepDetail: any
  loadingChainDetail: boolean
  followRunningStep: boolean

  // 派生
  currentDocRow: any
  blocks: any[]
  docMeta: any
  latestRun: any
  isRunning: boolean
  viewRun: any
  userVersions: any[]
  chainRun: any
  isChainRunning: boolean
  chainProgress: number
  chainRunOptions: { label: string; value: number }[]
  expandedStepIsRunning: boolean
  currentBlockIdx: number
  currentBlock: any
  visibleEntries: { b: any; i: number }[]
  diagramModeHint: string

  // DOM 钩子（子组件把元素的 ref 交给面板，滚动同步/定位都在这里统一处理）
  setWrapEl: (el: any) => void
  setRmScrollRef: (el: any) => void
  setChainLiveBoxRef: (el: any) => void

  // 动作
  load: (silent?: boolean) => Promise<void>
  schedulePoll: () => void
  stepIcon: (st: string) => string
  stepTagType: (st: string) => 'success' | 'info' | 'error' | 'default'
  stepStateText: (st: string) => string
  fmtTime: (s: any) => string
  stepElapsed: (s: any) => string
  isVersionActive: (v: any) => boolean
  isViewingVersion: (v: any) => boolean
  onChipClick: (b: any, i: number) => void
  onTabChange: (v: string | number) => void
  scrollActiveTabIntoView: () => void
  onWrapScroll: (e: Event) => void
  onToggleFullText: () => void
  prevBlock: () => void
  nextBlock: () => void
  scrollReaderTo: (idx: number, ratio?: number, tries?: number) => void
  cancelReaderRestore: () => void
  openReaderModal: () => void
  jumpReaderBlock: (i: number) => void
  onReaderScroll: () => void
  openGenerate: () => void
  submitGenerate: () => Promise<void>
  onCancel: (runId: number) => Promise<void>
  onRetry: (runId: number, stepKey?: string) => Promise<void>
  onActivate: (versionId: number) => Promise<void>
  previewVersion: (v: any) => void
  runStateTagType: (state: string) => 'success' | 'info' | 'error' | 'default'
  openStepsModal: (runIdHint?: number) => void
  selectChainRun: (id: number) => void
  onChainShowChange: (v: boolean) => void
  onFollowSwitch: (on: boolean) => void
  toggleChainStep: (st: any) => void
  copyMarkdown: () => Promise<void>
}

export const TUTOR_PANEL_KEY: InjectionKey<TutorPanelApi> = Symbol('tutor-panel')

/** 子组件取用同一份面板状态 */
export function useTutorPanelCtx(): TutorPanelApi {
  const ctx = inject(TUTOR_PANEL_KEY, null)
  if (!ctx) throw new Error('useTutorPanelCtx 必须在 TutorPanel 内使用')
  return ctx
}

const READ_POS_PREFIX = 'tutor-read-pos-'
/** 弹窗恢复定位的校正窗口：布局稳定前允许反复对齐，用户主动滚动或窗口过期后立即停手 */
const READER_SETTLE_DELAYS = [0, 40, 100, 180, 300, 460, 640]

export function useTutorPanel(
  props: { questionId: number; hasQuestionImage?: boolean },
  emit: (e: 'settled' | 'busy-change') => void,
): TutorPanelApi {
  const message = useMessage()

  const loading = ref(true)
  const busy = ref(false)
  const ov = ref<any>(null)
  const previewVer = ref<any>(null)
  const showVersions = ref(false)
  const showGenModal = ref(false)
  const genFeedback = ref('')
  const genError = ref('')
  // 防膨胀阅读控制：默认单块阅读（一次只展示一个讲义块），可切全文连读或进右侧大抽屉沉浸阅读
  const fullTextMode = ref(false)
  const activeBlockIdx = ref(0)
  const showReaderModal = ref(false)
  const rmCurrentIdx = ref(0)
  const rmScrollRef = ref<HTMLElement | null>(null)
  // 阅读位置记忆：每篇精讲按版本 docId 存「块索引 + 块内比例」，与研习卷浏览位置同用 localStorage 口径
  let savePosTimer: any = null
  let lastReaderRatio = 0
  let suppressBlockPersist = false
  let readerRestoreUntil = 0
  const showStepsModal = ref(false)
  // 生成链路实时观测台：当前查看的运行 id、行内展开的步骤 id 与其详情、自动跟随当前 RUNNING 步开关
  const chainRunId = ref<number | null>(null)
  const expandedChainStepId = ref<number | null>(null)
  const chainStepDetail = ref<any>(null)
  const loadingChainDetail = ref(false)
  const followRunningStep = ref(true)
  let chainDetailSeq = 0
  const chainLiveBoxRef = ref<HTMLElement | null>(null)

  let pollTimer: any = null
  let lastRunningEmitted = false
  const runStateSeen = new Map<number, string>()

  const activeDisplayDoc = computed<any>(() => ov.value?.userActive || null)
  const currentDocRow = computed<any>(() => previewVer.value || activeDisplayDoc.value)
  const blocks = computed<any[]>(() => {
    const doc = currentDocRow.value?.doc
    const list = doc?.blocks || []
    return Array.isArray(list) ? list : []
  })
  const docMeta = computed<any>(() => currentDocRow.value?.doc?.meta || {})
  const latestRun = computed<any>(() => (ov.value?.recentRuns || [])[0] || null)
  const isRunning = computed(() => latestRun.value?.state === 'RUNNING')
  // 「生成链路」绑定当前正在阅读的讲义版本对应的运行，而不是简单取最近一次运行（避免看旧版/共享版时步骤串台）
  const viewRun = computed<any>(() => {
    const d = currentDocRow.value
    if (d?.run) return d.run
    if (d && (ov.value?.recentRuns || []).length) {
      const hit = ov.value.recentRuns.find((r: any) => Number(r.doc_version_id) === Number(d.id))
      if (hit) return hit
    }
    if (!d) return latestRun.value?.state === 'SUCCESS' ? latestRun.value : null
    return null
  })
  const userVersions = computed<any[]>(() => ov.value?.versions || [])
  const chainRun = computed<any>(() => {
    const runs = [...(ov.value?.recentRuns || [])]
    if (currentDocRow.value?.run) runs.push(currentDocRow.value.run)
    if (chainRunId.value != null) {
      const hit = runs.find((r: any) => Number(r.id) === Number(chainRunId.value))
      if (hit) return hit
    }
    if (isRunning.value) return latestRun.value
    return viewRun.value || latestRun.value || null
  })
  const isChainRunning = computed(() => chainRun.value?.state === 'RUNNING')
  const chainProgress = computed(() => {
    const steps = chainRun.value?.steps || []
    if (!steps.length) return 0
    const done = steps.filter((s: any) => s.state === 'SUCCESS').length
    return Math.round(done * 100 / steps.length)
  })
  const chainRunOptions = computed(() => {
    const out: { label: string; value: number }[] = []
    const seen = new Set<number>()
    const push = (r: any) => {
      if (!r || seen.has(Number(r.id))) return
      seen.add(Number(r.id))
      const cur = viewRun.value && Number(viewRun.value.id) === Number(r.id) ? ' · 当前讲义' : ''
      out.push({ label: `运行 #${r.id} · ${stepStateText(r.state)} · ${r.model || ''}${cur}`, value: Number(r.id) })
    }
    ;(ov.value?.recentRuns || []).forEach(push)
    push(currentDocRow.value?.run)
    return out
  })
  const expandedStepIsRunning = computed(() => chainStepDetail.value?.state === 'RUNNING')

  function stepIcon(st: string) {
    return { SUCCESS: '✓', RUNNING: '…', FAILED: '!', CANCELLED: '×', PENDING: '○' }[st] || '○'
  }
  function stepTagType(st: string) {
    return st === 'SUCCESS' ? 'success' : st === 'RUNNING' ? 'info' : st === 'FAILED' ? 'error' : 'default'
  }
  function stepStateText(st: string) {
    return { SUCCESS: '已完成', RUNNING: '生成中', FAILED: '失败', CANCELLED: '已取消', PENDING: '等待中' }[st] || st
  }
  function fmtTime(s: any) {
    return s ? String(s).replace('T', ' ').slice(0, 16) : ''
  }
  function stepElapsed(s: any) {
    if (!s?.started_at || !s?.finished_at) return ''
    const ms = new Date(s.finished_at).getTime() - new Date(s.started_at).getTime()
    if (!Number.isFinite(ms) || ms < 0) return ''
    return ms < 1000 ? ms + ' ms' : (ms / 1000).toFixed(1) + ' s'
  }
  function isVersionActive(v: any) {
    if (!ov.value) return false
    return ov.value.userActive?.id === v.id
  }

  async function load(silent = false) {
    if (!silent) loading.value = true
    try {
      const data = await tutorApi.overview(props.questionId)
      ov.value = data
      for (const r of (data.recentRuns || [])) {
        const prev = runStateSeen.get(Number(r.id))
        if (prev === 'RUNNING' && r.state === 'SUCCESS') { message.success(`AI 精讲已生成完成并自动生效（版本 #${r.doc_version_id}）`); emit('settled') }
        else if (prev === 'RUNNING' && r.state === 'FAILED') { message.warning('AI 精讲部分步骤未完成，可在下方点击「重试失败步」继续'); emit('settled') }
        else if (prev === 'RUNNING' && r.state !== 'RUNNING') emit('settled')
        runStateSeen.set(Number(r.id), r.state)
      }
      const runningNow = Boolean(isRunning.value)
      if (runningNow !== lastRunningEmitted) {
        lastRunningEmitted = runningNow
        emit('busy-change')
      }
      schedulePoll()
      syncChainExpansion()
    } catch (e: any) {
      if (!silent) message.error(e?.message || '加载 AI 精讲失败')
    } finally {
      if (!silent) loading.value = false
    }
  }

  function schedulePoll() {
    if (pollTimer) { clearTimeout(pollTimer); pollTimer = null }
    if (isRunning.value) {
      pollTimer = setTimeout(() => { load(true).catch(() => {}) }, showStepsModal.value ? 1200 : 2000)
    }
  }

  const currentBlockIdx = computed(() => Math.min(Math.max(activeBlockIdx.value, 0), Math.max(0, blocks.value.length - 1)))
  const currentBlock = computed<any>(() => blocks.value[currentBlockIdx.value] || null)
  const visibleEntries = computed(() => {
    if (fullTextMode.value) return blocks.value.map((b, i) => ({ b, i }))
    return currentBlock.value ? [{ b: currentBlock.value, i: currentBlockIdx.value }] : []
  })

  // 切版本 / 首次拿到生效版本时，恢复该篇精讲的「上次读到哪一块」；块数变少时回收越界索引
  watch(() => currentDocRow.value?.id, () => { restoreActiveBlockFromStore() })
  watch(() => blocks.value.length, (n) => { if (activeBlockIdx.value >= n) activeBlockIdx.value = 0 })
  // 单块/全文连读里翻块、弹窗里滚动，都写回同一份阅读位置；弹窗关闭时把位置同步回卡片并立即落盘
  watch(activeBlockIdx, (v) => { if (!suppressBlockPersist && !showReaderModal.value) persistReadPos(v, 0) })
  watch(showReaderModal, (v) => {
    if (v) return
    persistReadPos(rmCurrentIdx.value, lastReaderRatio, true)
    const idx = Math.min(rmCurrentIdx.value, Math.max(0, blocks.value.length - 1))
    if (idx !== activeBlockIdx.value) {
      suppressBlockPersist = true
      activeBlockIdx.value = idx
      nextTick(() => { suppressBlockPersist = false })
    }
  })

  function onChipClick(b: any, i: number) {
    activeBlockIdx.value = i
    if (!fullTextMode.value) return
    const key = b.key || String(i)
    const el = document.getElementById(`tutor-blk-${props.questionId}-${key}`)
    if (el) el.scrollIntoView({ behavior: 'smooth', block: 'start' })
  }
  function onTabChange(v: string | number) {
    const i = Number(v)
    if (!Number.isInteger(i) || !blocks.value[i]) return
    onChipClick(blocks.value[i], i)
    scrollActiveTabIntoView()
  }

  /** 目录条标题很多时，把当前小节标题滚到可视区中间，避免切过去却看不见 */
  const wrapEl = ref<HTMLElement | null>(null)
  function scrollActiveTabIntoView() {
    nextTick(() => {
      const wrap = wrapEl.value?.querySelector('.tp-sec-tabs .n-tabs-nav-scroll-wrapper') as HTMLElement | null
      const act = wrapEl.value?.querySelector('.tp-sec-tabs .n-tabs-tab--active') as HTMLElement | null
      if (!wrap || !act || !act.offsetWidth) return
      const left = act.offsetLeft - (wrap.clientWidth - act.offsetWidth) / 2
      wrap.scrollTo({ left: Math.max(0, left), behavior: 'smooth' })
    })
  }
  // 全文连读模式下滚动正文时同步高亮当前小节（捕获阶段监听内部滚动容器，无需耦合父组件类名）
  let scrollRaf = 0
  function onWrapScroll(e: Event) {
    if (!fullTextMode.value || !wrapEl.value) return
    const target = e.target as HTMLElement | null
    if (!target || typeof target.querySelectorAll !== 'function') return
    if (!target.querySelector('.tp-doc')) return
    if (scrollRaf) return
    scrollRaf = requestAnimationFrame(() => {
      scrollRaf = 0
      const baseTop = target.getBoundingClientRect().top
      let cur = 0
      wrapEl.value?.querySelectorAll('.tp-doc > .tp-block').forEach((el) => {
        if ((el as HTMLElement).getBoundingClientRect().top - baseTop <= 64) {
          cur = Number((el as HTMLElement).getAttribute('data-blk-idx')) || 0
        }
      })
      if (cur !== activeBlockIdx.value) activeBlockIdx.value = cur
    })
  }
  function onToggleFullText() {
    fullTextMode.value = !fullTextMode.value
  }
  function prevBlock() { activeBlockIdx.value = Math.max(0, currentBlockIdx.value - 1) }
  function nextBlock() { activeBlockIdx.value = Math.min(blocks.value.length - 1, currentBlockIdx.value + 1) }

  // ---------------- 阅读位置记忆（每篇精讲一份，按版本 docId 隔离） ----------------
  function readPosKey(): string | null {
    const id = currentDocRow.value?.id
    return id == null ? null : READ_POS_PREFIX + id
  }
  function loadReadPos(): { idx: number; ratio: number } | null {
    const key = readPosKey()
    if (!key) return null
    try {
      const raw = localStorage.getItem(key)
      if (!raw) return null
      const o = JSON.parse(raw)
      const idx = Number(o?.idx)
      if (!Number.isFinite(idx) || idx < 0) return null
      const ratio = Number(o?.ratio)
      return { idx: Math.round(idx), ratio: Number.isFinite(ratio) ? Math.max(-1, Math.min(1, ratio)) : 0 }
    } catch { return null }
  }
  function persistReadPos(idx: number, ratio: number, immediate = false) {
    const key = readPosKey()
    if (!key) return
    const write = () => {
      savePosTimer = null
      try {
        localStorage.setItem(key, JSON.stringify({
          idx: Math.max(0, Math.round(idx)),
          ratio: Math.max(-1, Math.min(1, Number(ratio) || 0)),
          at: Date.now(),
        }))
      } catch {}
    }
    if (savePosTimer) { clearTimeout(savePosTimer); savePosTimer = null }
    if (immediate) write()
    else savePosTimer = setTimeout(write, 800)
  }
  function flushReadPos() {
    if (savePosTimer) { clearTimeout(savePosTimer); savePosTimer = null }
    persistReadPos(showReaderModal.value ? rmCurrentIdx.value : activeBlockIdx.value,
      showReaderModal.value ? lastReaderRatio : 0, true)
  }
  /** 卡片侧恢复：把当前版本存档的块索引还原成当前阅读块（只动块索引，不做滚动，避免一进页面就跳）。 */
  function restoreActiveBlockFromStore() {
    const pos = loadReadPos()
    const n = blocks.value.length
    const next = pos && pos.idx < n ? pos.idx : 0
    if (next === activeBlockIdx.value) return
    suppressBlockPersist = true
    activeBlockIdx.value = next
    nextTick(() => { suppressBlockPersist = false })
  }
  /** 弹窗侧定位：块顶对齐容器顶留 14px，块内已读比例按实时块高还原，字号/窗口尺寸变化也不失准。 */
  function scrollReaderTo(idx: number, ratio = 0, tries = 0) {
    const wrap = rmScrollRef.value
    if (!wrap) return
    if (tries > 0 && Date.now() > readerRestoreUntil) return
    const target = wrap.querySelector(`[data-rm-idx="${idx}"]`) as HTMLElement | null
    if (!target) {
      if (tries < READER_SETTLE_DELAYS.length) setTimeout(() => scrollReaderTo(idx, ratio, tries + 1), READER_SETTLE_DELAYS[tries] || 0)
      return
    }
    const box = target.getBoundingClientRect()
    const inner = Math.max(0, -ratio) * box.height
    const delta = box.top - wrap.getBoundingClientRect().top - 14 + inner
    // 第一块且无块内偏移：直接顶到容器最上沿，不留 14px 悬空
    if (idx === 0 && inner <= 0) {
      if (wrap.scrollTop !== 0) wrap.scrollTop = 0
      rmCurrentIdx.value = 0
      lastReaderRatio = ratio
      return
    }
    if (Math.abs(delta) > 1) wrap.scrollTop = Math.max(0, wrap.scrollTop + delta)
    rmCurrentIdx.value = idx
    lastReaderRatio = ratio
    if (Math.abs(delta) > 1 && tries < READER_SETTLE_DELAYS.length) {
      const next = READER_SETTLE_DELAYS[tries] || 0
      if (tries === 0) requestAnimationFrame(() => scrollReaderTo(idx, ratio, 1))
      else setTimeout(() => scrollReaderTo(idx, ratio, tries + 1), next)
    }
  }
  function cancelReaderRestore() { readerRestoreUntil = 0 }
  function openReaderModal() {
    const pos = loadReadPos()
    const idx = pos && pos.idx < blocks.value.length ? pos.idx : 0
    rmCurrentIdx.value = idx
    lastReaderRatio = pos ? pos.ratio : 0
    readerRestoreUntil = Date.now() + 900
    showReaderModal.value = true
    // 等弹窗内容完成布局再按存档定位（首次打开时容器高度可能还是 0）
    nextTick(() => requestAnimationFrame(() => scrollReaderTo(idx, pos ? pos.ratio : 0)))
  }
  function jumpReaderBlock(i: number) {
    readerRestoreUntil = Date.now() + 300
    scrollReaderTo(i, 0)
    persistReadPos(i, 0)
  }
  function onReaderScroll() {
    const wrap = rmScrollRef.value
    if (!wrap) return
    const baseTop = wrap.getBoundingClientRect().top
    let cur = 0
    let ratio = 0
    wrap.querySelectorAll('[data-rm-idx]').forEach((el) => {
      const box = (el as HTMLElement).getBoundingClientRect()
      if (box.top - baseTop <= 96) {
        cur = Number((el as HTMLElement).getAttribute('data-rm-idx')) || 0
        ratio = box.height > 0 ? Math.max(-1, Math.min(1, (box.top - baseTop - 14) / box.height)) : 0
      }
    })
    if (cur !== rmCurrentIdx.value) rmCurrentIdx.value = cur
    lastReaderRatio = ratio
    persistReadPos(cur, ratio)
  }

  /** 配图策略偏好：auto=按题自适应，static=仅静态示意图，anim=动态原理演示，steps=分步演示图集 */
  const diagramMode = ref<DiagramMode>('auto')
  try {
    const saved = localStorage.getItem('ks-tutor-diagram-mode')
    if (saved && DIAGRAM_MODES.some(m => m.value === saved)) diagramMode.value = saved as DiagramMode
  } catch { /* 隐私模式下忽略 */ }
  watch(diagramMode, v => { try { localStorage.setItem('ks-tutor-diagram-mode', v) } catch { /* ignore */ } })
  const diagramModeHint = computed(() => DIAGRAM_MODES.find(m => m.value === diagramMode.value)?.hint || '')

  function openGenerate() {
    if (isRunning.value) { openStepsModal(); return }
    genFeedback.value = ''
    genError.value = ''
    showGenModal.value = true
  }

  function isViewingVersion(v: any) {
    return currentDocRow.value && Number(currentDocRow.value.id) === Number(v.id)
  }

  function errMsg(e: any, fallback: string) {
    return e?.response?.data?.message || e?.message || fallback
  }

  // 生成接口成功后立刻把新任务（含新的步骤列表）放到 recentRuns 首位，
  // 不等 overview 刷新完成，避免用户点完「开始生成」还看到上一次运行的旧步骤。
  function applyStartedRun(res: any, feedback: string) {
    if (!ov.value || !res?.runId) return
    const runId = Number(res.runId)
    const optimisticRun = {
      id: runId,
      question_id: props.questionId,
      scope: res.scope || 'USER',
      model: res.model || '',
      state: res.state || 'RUNNING',
      feedback,
      vision_used: 0,
      doc_version_id: null,
      current_step: '',
      error_msg: null,
      started_at: new Date().toISOString(),
      finished_at: null,
      created_at: new Date().toISOString(),
      __optimistic: true,
      steps: [
        { id: 'opt-facts-' + runId, step_key: 'facts', title: '读题与条件锚定（含读图）', step_order: 1, state: 'PENDING' },
        { id: 'opt-plan-' + runId, step_key: 'plan', title: '独立推导与按题定制块序列', step_order: 2, state: 'PENDING' },
        { id: 'opt-review-' + runId, step_key: 'review', title: '交叉核验与一致性终审', step_order: 500, state: 'PENDING' },
      ],
    }
    const rest = (ov.value.recentRuns || []).filter((r: any) => Number(r.id) !== runId)
    ov.value = { ...ov.value, recentRuns: [optimisticRun, ...rest].slice(0, 6) }
  }

  async function submitGenerate() {
    if (busy.value) return
    const feedback = genFeedback.value.trim()
    busy.value = true
    genError.value = ''
    previewVer.value = null
    try {
      const res = await tutorApi.generate(props.questionId, {
        feedback,
        diagramMode: diagramMode.value === 'auto' ? '' : diagramMode.value,
      })
      applyStartedRun(res, feedback)
      showGenModal.value = false
      message.success('已开始生成 AI 精讲，已在「生成链路」为你打开实时过程')
      openStepsModal(Number(res.runId))
      await load(true)
      schedulePoll()
    } catch (e: any) {
      // 失败时保留弹窗与已填反馈，把原因显示在弹窗内，避免用户以为已重新开始、实际仍是上一次的运行
      genError.value = e?.response?.data?.message || e?.message || '启动生成失败'
      message.error(genError.value)
    } finally { busy.value = false }
  }

  async function onCancel(runId: number) {
    try {
      await tutorApi.cancel(runId)
      const id = Number(runId)
      // 取消即完全回退：立即移除该次运行的界面痕迹、关闭实时链路弹窗并回到生成前生效版本；
      // 已取消任务不在「生成链路」下拉或面板提示中残留，也不能断点续跑，如需生成请重新发起。
      runStateSeen.delete(id)
      if (ov.value?.recentRuns) {
        ov.value = { ...ov.value, recentRuns: ov.value.recentRuns.filter((r: any) => Number(r.id) !== id) }
      }
      showStepsModal.value = false
      chainRunId.value = null
      expandedChainStepId.value = null
      chainStepDetail.value = null
      chainDetailSeq++
      previewVer.value = null
      if (pollTimer) { clearTimeout(pollTimer); pollTimer = null }
      await load(true)
      emit('busy-change')
      message.info('已取消生成，已完全回退到生成前的版本与状态')
    } catch (e: any) { message.error(errMsg(e, '取消失败')) }
  }

  async function onRetry(runId: number, stepKey?: string) {
    try {
      await tutorApi.retry(runId, stepKey)
      message.success('已重新排队执行')
      await load(true)
    } catch (e: any) { message.error(e?.message || '重试失败') }
  }

  async function onActivate(versionId: number) {
    busy.value = true
    try {
      await tutorApi.activate(versionId)
      previewVer.value = null
      showVersions.value = false
      await load(true)
      message.success('已切换生效版本，旧版本仍完整保留可随时回滚')
    } catch (e: any) { message.error(errMsg(e, '切换版本失败')) }
    finally { busy.value = false }
  }

  function previewVersion(v: any) {
    if (isViewingVersion(v)) { previewVer.value = null; showVersions.value = false; return }
    previewVer.value = v
    showVersions.value = false
  }

  function runStateTagType(state: string) {
    return state === 'RUNNING' ? 'info' : state === 'SUCCESS' ? 'success' : state === 'FAILED' ? 'error' : 'default'
  }

  function openStepsModal(runIdHint?: number) {
    const targetId = runIdHint ?? (isRunning.value ? latestRun.value?.id : (viewRun.value?.id || latestRun.value?.id))
    chainRunId.value = targetId != null ? Number(targetId) : null
    followRunningStep.value = true
    expandedChainStepId.value = null
    chainStepDetail.value = null
    showStepsModal.value = true
    syncChainExpansion()
    schedulePoll()
  }

  function selectChainRun(id: number) {
    chainRunId.value = Number(id)
    followRunningStep.value = true
    expandedChainStepId.value = null
    chainStepDetail.value = null
    chainDetailSeq++
    syncChainExpansion()
  }

  function onFollowSwitch(on: boolean) {
    if (on) syncChainExpansion()
  }

  /** 关闭链路弹窗：作废在途详情请求，并恢复轮询节奏 */
  function onChainShowChange(v: boolean) {
    if (!v) { chainDetailSeq++; schedulePoll() }
  }

  function toggleChainStep(st: any) {
    const id = Number(st?.id)
    if (!/^\d+$/.test(String(st?.id)) || !Number.isFinite(id)) return
    if (expandedChainStepId.value === id) {
      expandedChainStepId.value = null
      chainStepDetail.value = null
      if (st.state === 'RUNNING') followRunningStep.value = false
      chainDetailSeq++
      return
    }
    // 手动点选具体步骤时暂停自动跳转，尊重用户正在阅读的步骤；重新打开「自动跟随」开关即可恢复
    followRunningStep.value = false
    expandedChainStepId.value = id
    chainStepDetail.value = null
    loadChainDetail(id)
  }

  function syncChainExpansion() {
    if (!showStepsModal.value) return
    const run = chainRun.value
    if (!run || !Array.isArray(run.steps)) return
    if (followRunningStep.value) {
      const runningSt = run.steps.find((s: any) => s.state === 'RUNNING')
      if (runningSt && /^\d+$/.test(String(runningSt.id))) {
        const id = Number(runningSt.id)
        const changed = expandedChainStepId.value !== id
        expandedChainStepId.value = id
        loadChainDetail(id, !changed)
      } else if (expandedChainStepId.value != null) {
        // 刚完成最后一步：再拉一次终态原文覆盖流式快照
        loadChainDetail(expandedChainStepId.value, true)
      }
    } else if (expandedChainStepId.value != null) {
      const cur = run.steps.find((s: any) => Number(s.id) === Number(expandedChainStepId.value))
      if (cur) loadChainDetail(Number(expandedChainStepId.value), true)
    }
  }

  async function loadChainDetail(stepId: number, silent = false) {
    if (!/^\d+$/.test(String(stepId))) return
    const seq = ++chainDetailSeq
    if (!silent || !chainStepDetail.value || Number(chainStepDetail.value.id) !== Number(stepId)) {
      if (!chainStepDetail.value || Number(chainStepDetail.value.id) !== Number(stepId)) loadingChainDetail.value = true
    }
    try {
      // 记录滚动位置是否贴底，实时更新时贴底自动跟随滚动、用户上翻阅读时不打断
      let nearBottom = true
      if (silent && chainLiveBoxRef.value) {
        nearBottom = Array.from(chainLiveBoxRef.value.querySelectorAll('.tp-live-pre')).some((el: any) => el.scrollHeight - el.scrollTop - el.clientHeight < 80)
      }
      const d = await tutorApi.stepDetail(stepId)
      if (seq !== chainDetailSeq || !showStepsModal.value) return
      if (expandedChainStepId.value !== Number(d?.id)) return
      chainStepDetail.value = d
      if (nearBottom) {
        await nextTick()
        chainLiveBoxRef.value?.querySelectorAll('.tp-live-pre').forEach((el: any) => { el.scrollTop = el.scrollHeight })
      }
    } catch (e: any) {
      if (seq === chainDetailSeq && !silent) message.error(errMsg(e, '加载步骤详情失败'))
    } finally {
      if (seq === chainDetailSeq) loadingChainDetail.value = false
    }
  }

  async function copyMarkdown() {
    const parts = blocks.value.map((b: any) => {
      const cleanBody = String(b.body || '').replace(/\[\[TUTOR_DIAG_\d+\]\]/g, '> （本处附原理示意图，见页面显示）').trim()
      const diagCount = Array.isArray(b.diagrams) ? b.diagrams.length : 0
      return `## ${b.title}\n\n${cleanBody}${diagCount ? `\n\n> 本块含 ${diagCount} 张原理示意图（在页面中查看）` : ''}`
    })
    const md = `# AI 精讲\n\n` + parts.join('\n\n---\n\n')
    try {
      await navigator.clipboard.writeText(md)
      message.success('已复制讲义全文 Markdown')
    } catch { message.warning('浏览器限制了剪贴板权限，请手动选择文本复制') }
  }

  onMounted(() => load())
  onBeforeUnmount(() => {
    if (pollTimer) clearTimeout(pollTimer)
    if (scrollRaf) cancelAnimationFrame(scrollRaf)
    flushReadPos()
  })

  function setWrapEl(el: any) { wrapEl.value = el || null }
  function setRmScrollRef(el: any) { rmScrollRef.value = el || null }
  function setChainLiveBoxRef(el: any) { chainLiveBoxRef.value = el || null }

  const api: TutorPanelApi = {
    questionId: props.questionId,
    hasQuestionImage: Boolean(props.hasQuestionImage),
    loading, busy, ov, previewVer, showVersions, showGenModal, genFeedback, genError, diagramMode,
    fullTextMode, activeBlockIdx, showReaderModal, rmCurrentIdx,
    showStepsModal, chainRunId, expandedChainStepId, chainStepDetail, loadingChainDetail, followRunningStep,
    currentDocRow, blocks, docMeta, latestRun, isRunning, viewRun, userVersions, chainRun,
    isChainRunning, chainProgress, chainRunOptions, expandedStepIsRunning,
    currentBlockIdx, currentBlock, visibleEntries, diagramModeHint,
    setWrapEl, setRmScrollRef, setChainLiveBoxRef,
    load, schedulePoll, stepIcon, stepTagType, stepStateText, fmtTime, stepElapsed, isVersionActive,
    isViewingVersion, onChipClick, onTabChange, scrollActiveTabIntoView, onWrapScroll,
    onToggleFullText, prevBlock, nextBlock, scrollReaderTo, cancelReaderRestore, openReaderModal,
    jumpReaderBlock, onReaderScroll, openGenerate, submitGenerate, onCancel, onRetry, onActivate,
    previewVersion, runStateTagType, openStepsModal, selectChainRun, onChainShowChange, onFollowSwitch, toggleChainStep,
    copyMarkdown,
  } as unknown as TutorPanelApi

  // 用 reactive 包一层，模板里直接写 tp.showVersions / tp.blocks，写入也会同步回原 ref
  return reactive(api) as unknown as TutorPanelApi
}
