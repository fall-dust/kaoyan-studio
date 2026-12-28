<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  NButton, NSpace, NTag, NAlert, NSpin, NModal, NInput, NProgress, NTabs, NTab,
  NRadioGroup, NRadioButton, NPopconfirm, NSelect, NSwitch,
  useMessage,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { tutorApi } from '@/api'
import MarkdownView from './MarkdownView.vue'
import AppIcon from './AppIcon.vue'
import TutorBlockBody from './TutorBlockBody.vue'

/**
 * 全新 AI 精讲阅读与生成面板：
 * - 讲义式连续阅读：按本题定制的 3~5 个内容块顺序排列，标题只出现一次，SVG 原理图独立成框；
 * - 过程全透明：facts → plan → 各定制块 → review 每步可查看产出与思考过程，失败可单步重试；
 * - 版本自动生效 + 可一键回滚，原卷官方答案与参考解析不受影响。
 */
const props = defineProps<{ questionId: number; hasQuestionImage?: boolean }>()
const emit = defineEmits<{ (e: 'settled'): void; (e: 'busy-change'): void }>()
const message = useMessage()

const loading = ref(true)
const busy = ref(false)
const ov = ref<any>(null)
const previewVer = ref<any>(null)
const showVersions = ref(false)
const showGenModal = ref(false)
const genFeedback = ref('')
const genError = ref('')
const viewSource = ref<'user' | 'system'>('user')
// 防膨胀阅读控制：默认单块阅读（一次只展示一个讲义块），可切全文连读或进右侧大抽屉沉浸阅读
const fullTextMode = ref(false)
const activeBlockIdx = ref(0)
const showReaderModal = ref(false)
const rmCurrentIdx = ref(0)
const rmScrollRef = ref<HTMLElement | null>(null)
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

const activeDisplayDoc = computed<any>(() => {
  if (ov.value?.userActive && viewSource.value === 'user') return ov.value.userActive
  if (ov.value?.systemActive && viewSource.value === 'system') return ov.value.systemActive
  return ov.value?.userActive || ov.value?.systemActive || null
})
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
const userVersions = computed<any[]>(() => (ov.value?.versions || []).filter((v: any) => v.scope === 'USER'))
const systemVersions = computed<any[]>(() => (ov.value?.versions || []).filter((v: any) => v.scope === 'SYSTEM'))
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
  return ov.value.userActive?.id === v.id || ov.value.systemActive?.id === v.id
}
function canActivateVer(v: any) {
  if (v.scope === 'USER') return true
  return Boolean(ov.value?.canShareGlobal)
}

async function load(silent = false) {
  if (!silent) loading.value = true
  try {
    const data = await tutorApi.overview(props.questionId)
    const savedSrc = localStorage.getItem(`tutor_view_src_${props.questionId}`)
    if (viewSource.value === 'user' && savedSrc !== 'user' && savedSrc === 'system' && data.systemActive) viewSource.value = 'system'
    else if (viewSource.value === 'user' && !data.userActive && data.systemActive) viewSource.value = 'system'
    else if (viewSource.value === 'system' && !data.systemActive && data.userActive) viewSource.value = 'user'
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

watch(previewVer, () => { activeBlockIdx.value = 0 })
watch(() => blocks.value.length, (n) => { if (activeBlockIdx.value >= n) activeBlockIdx.value = 0 })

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
}
// 全文连读模式下滚动正文时同步高亮当前小节（捕获阶段监听内部滚动容器，无需耦合父组件类名）
const wrapEl = ref<HTMLElement | null>(null)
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
function openReaderModal() {
  rmCurrentIdx.value = 0
  showReaderModal.value = true
}
function jumpReaderBlock(i: number) {
  rmCurrentIdx.value = i
  const wrap = rmScrollRef.value
  if (!wrap) return
  const target = wrap.querySelector(`[data-rm-idx="${i}"]`) as HTMLElement | null
  if (target) wrap.scrollTop += target.getBoundingClientRect().top - wrap.getBoundingClientRect().top - 14
}
function onReaderScroll() {
  const wrap = rmScrollRef.value
  if (!wrap) return
  const baseTop = wrap.getBoundingClientRect().top
  let cur = 0
  wrap.querySelectorAll('[data-rm-idx]').forEach((el) => {
    if ((el as HTMLElement).getBoundingClientRect().top - baseTop <= 96) {
      cur = Number((el as HTMLElement).getAttribute('data-rm-idx')) || 0
    }
  })
  rmCurrentIdx.value = cur
}

function openGenerate() {
  if (isRunning.value) { openStepsModal(); return }
  genFeedback.value = ''
  genError.value = ''
  showGenModal.value = true
}

function setViewSource(s: 'user' | 'system') {
  viewSource.value = s
  localStorage.setItem(`tutor_view_src_${props.questionId}`, s)
  previewVer.value = null
}

function isViewingVersion(v: any) {
  return currentDocRow.value && Number(currentDocRow.value.id) === Number(v.id)
}

function errMsg(e: any, fallback: string) {
  return e?.response?.data?.message || e?.message || fallback
}

async function onPublish(v: any) {
  busy.value = true
  try {
    const nv = await tutorApi.publish(v.id)
    viewSource.value = 'system'
    localStorage.setItem(`tutor_view_src_${props.questionId}`, 'system')
    previewVer.value = null
    showVersions.value = false
    await load(true)
    message.success(`已发布为全站共享 v${nv.version_no}（直接复用内容快照，未调用模型），原个人版保留`)
  } catch (e: any) { message.error(errMsg(e, '发布到全站失败')) }
  finally { busy.value = false }
}

async function onUnpublish(v: any) {
  busy.value = true
  try {
    await tutorApi.unpublish(v.id)
    if (viewSource.value === 'system') viewSource.value = 'user'
    previewVer.value = null
    await load(true)
    message.success('已撤回该全站共享版；学习者将不再看到它，你仍可在本列表中预览或重新上架')
  } catch (e: any) { message.error(errMsg(e, '撤回共享失败')) }
  finally { busy.value = false }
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
    const res = await tutorApi.generate(props.questionId, { feedback, share: false })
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

async function onActivate(versionId: number, targetSource?: 'user' | 'system') {
  busy.value = true
  try {
    await tutorApi.activate(versionId)
    if (targetSource) {
      viewSource.value = targetSource
      localStorage.setItem(`tutor_view_src_${props.questionId}`, targetSource)
    }
    previewVer.value = null
    showVersions.value = false
    await load(true)
    message.success(targetSource === 'system' ? '已设为全站生效共享版，所有学习者将看到这一版' : '已切换生效版本，旧版本仍完整保留可随时回滚')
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
onBeforeUnmount(() => { if (pollTimer) clearTimeout(pollTimer); if (scrollRaf) cancelAnimationFrame(scrollRaf) })
</script>

<template>
  <div ref="wrapEl" class="tp-wrap" @scroll.capture.passive="onWrapScroll">
    <NSpin :show="loading">
      <!-- 顶部工具行：一行收敛版本/来源/核对状态与操作，把首屏空间还给讲义正文 -->
      <div class="tp-bar">
        <div class="tp-meta">
          <template v-if="currentDocRow">
            <NRadioGroup v-if="ov?.userActive && ov?.systemActive && !previewVer" size="small" :value="viewSource" class="tp-src-switch" @update:value="(s: any) => setViewSource(s)">
              <NRadioButton value="user">个人 v{{ ov.userActive.version_no }}</NRadioButton>
              <NRadioButton value="system">全站 v{{ ov.systemActive.version_no }}</NRadioButton>
            </NRadioGroup>
            <span v-else class="tp-meta-src">{{ currentDocRow.scope === 'USER' ? '个人精讲' : '全站共享' }}</span>
            <span class="tp-meta-sep">·</span>
            <span :title="currentDocRow.created_at ? '生成于 ' + fmtTime(currentDocRow.created_at) : ''">v{{ currentDocRow.version_no }}</span>
            <template v-if="currentDocRow.model">
              <span class="tp-meta-sep">·</span>
              <span>{{ currentDocRow.model }}</span>
            </template>
            <span v-if="docMeta.officialMatch === true" class="tp-meta-ok" title="独立推导结论已与官方答案核对一致">✓ 已核对</span>
          </template>
          <span v-else class="tp-meta-empty">尚未生成新版 AI 精讲（原卷解析与官方答案保持原样）</span>
        </div>
        <div class="tp-ops">
          <NButton v-if="(ov?.versions || []).length || ov?.canShareGlobal" size="small" quaternary @click="showVersions = true">版本({{ (ov?.versions || []).length }})</NButton>
          <NButton v-if="blocks.length" size="small" quaternary @click="openReaderModal">弹窗阅读</NButton>
          <NButton v-if="blocks.length" size="small" quaternary @click="copyMarkdown">复制讲义</NButton>
          <NButton size="small" :type="isRunning ? 'info' : 'default'" :quaternary="!isRunning" :secondary="isRunning" :title="isRunning ? '本题正在生成精讲，点击查看实时生成链路与思考/产出' : '查看当前这份讲义对应的生成步骤与思考过程'" @click="openStepsModal()">
            {{ isRunning ? '生成链路 · 实时' : '生成链路' }}
          </NButton>
          <NButton size="small" type="primary" :loading="busy || isRunning" :title="isRunning ? 'AI 精讲正在生成中' : (ov?.effective ? '重编或按反馈优化精讲' : '生成 AI 精讲')" @click="openGenerate">
            {{ isRunning ? '生成中…' : (ov?.effective ? '重编 / 优化' : '生成 AI 精讲') }}
          </NButton>
        </div>
      </div>

      <!-- 版本预览提示条 -->
      <NAlert v-if="previewVer" type="warning" :bordered="false" class="tp-alert">
        <div class="tp-row-between">
          <span>正在预览{{ previewVer.scope === 'USER' ? '个人版本' : '全站共享版本' }} v{{ previewVer.version_no }}（{{ previewVer.label }}），尚未改变生效或共享状态。</span>
          <NSpace size="small">
            <NButton size="tiny" quaternary @click="previewVer = null">回到当前版本</NButton>
            <NButton v-if="previewVer.scope === 'USER' && !isVersionActive(previewVer)" size="tiny" type="primary" secondary :loading="busy" @click="onActivate(previewVer.id, 'user')">设为我的默认</NButton>
            <template v-if="previewVer.scope === 'SYSTEM'">
              <NButton v-if="previewVer.is_active" size="tiny" secondary @click="previewVer = null; setViewSource('system')">查看该全站版</NButton>
              <NButton v-if="ov?.canShareGlobal && previewVer.is_active" size="tiny" type="warning" secondary :loading="busy" @click="onUnpublish(previewVer)">撤回全站共享</NButton>
            </template>
            <NPopconfirm v-if="ov?.canShareGlobal && previewVer.scope === 'USER'" @positive-click="onPublish(previewVer)">
              <template #trigger>
                <NButton size="tiny" type="primary" secondary :loading="busy">发布到全站</NButton>
              </template>
              直接把这版内容发布为全站共享版？不会重新生成，你的个人版保留。
            </NPopconfirm>
          </NSpace>
        </div>
      </NAlert>

      <!-- 生成进度已收敛进「生成链路」：运行中正文区不再铺进度大卡，仅给一条轻量提示；失败给精简重试条；取消则完全回退不留痕 -->
      <NAlert v-if="isRunning && latestRun" type="info" :bordered="false" class="tp-alert">
        <div class="tp-run-slim">
          <span>任务 #{{ latestRun.id }} 正在生成（当前：{{ latestRun.current_step || '准备中' }}），完整思考过程与产出实时更新在「生成链路」中。</span>
          <NButton size="tiny" type="info" secondary @click="openStepsModal()">打开实时生成链路</NButton>
        </div>
      </NAlert>
      <NAlert v-else-if="latestRun && latestRun.state === 'FAILED'" type="error" :bordered="false" class="tp-alert">
        <div class="tp-run-slim">
          <span>上次生成任务 #{{ latestRun.id }} 未完成：{{ latestRun.error_msg || '部分步骤失败' }}</span>
          <NSpace size="small">
            <NButton size="tiny" secondary @click="openStepsModal(latestRun.id)">查看生成链路</NButton>
            <NButton size="tiny" type="primary" secondary :loading="busy" @click="onRetry(latestRun.id)">从断点继续重试</NButton>
          </NSpace>
        </div>
      </NAlert>
      <!-- 讲义正文 -->
      <template v-if="blocks.length">
        <NAlert v-if="docMeta.officialMatch === false || (docMeta.officialMatch !== true && docMeta.verifyNote)" :type="docMeta.officialMatch === false ? 'warning' : 'info'" :bordered="false" class="tp-alert">
          <b>答案独立核对说明：</b>{{ docMeta.verifyNote || `模型推导结论：${docMeta.derivedAnswer || '—'}，请结合官方答案核对。` }}
        </NAlert>
        <div class="tp-outline">
          <NTabs :value="currentBlockIdx" type="line" size="small" :animated="false" class="tp-sec-tabs" @update:value="onTabChange">
            <NTab v-for="(b, i) in blocks" :key="b.key || i" :name="i" :label="`${i + 1}. ${b.title}`" />
          </NTabs>
          <NButton size="small" text :type="fullTextMode ? 'primary' : 'default'" class="tp-full-btn" @click="onToggleFullText">
            {{ fullTextMode ? '单块阅读' : '全文连读' }}
          </NButton>
        </div>

        <article class="tp-doc">
          <section v-for="ent in visibleEntries" :key="ent.b.key || ent.i" :id="'tutor-blk-' + questionId + '-' + (ent.b.key || ent.i)" :data-blk-idx="ent.i" class="tp-block">
            <h3 class="tp-b-title"><span class="tp-b-idx">{{ ent.i + 1 }}</span>{{ ent.b.title }}</h3>
            <TutorBlockBody :block="ent.b" />
          </section>
        </article>

        <div v-if="!fullTextMode && blocks.length > 1" class="tp-block-nav">
          <NButton size="small" secondary :disabled="currentBlockIdx === 0" @click="prevBlock">← 上一块</NButton>
          <span class="muted-sm">第 {{ currentBlockIdx + 1 }} / {{ blocks.length }} 块 · 点上方目录直达</span>
          <NButton size="small" type="primary" secondary :disabled="currentBlockIdx >= blocks.length - 1" @click="nextBlock">下一块 →</NButton>
        </div>
            </template>

      <!-- 空态 -->
      <div v-else-if="!isRunning" class="tp-empty">
        <AppEmpty description="这道题还没有新版 AI 精讲">
          <template #default>
            <div class="tp-empty-desc">
              从零设计的全新精讲：先读题与读图锚定条件，再独立推导核对官方答案，按本题定制 3~5 个讲义块连续成篇，全程思考可见、可随时回滚。原卷解析与首刷档案绝不改动。
            </div>
          </template>
          <template #extra>
            <NButton type="primary" size="large" :loading="busy || isRunning" @click="openGenerate">{{ isRunning ? '生成中…' : '✨ 立即生成本题 AI 精讲' }}</NButton>
          </template>
        </AppEmpty>
      </div>
    </NSpin>

    <!-- 生成参数弹窗（Naive UI 组件） -->
    <NModal v-model:show="showGenModal" preset="card" title="生成 / 重编 AI 精讲" style="width: min(560px, 94vw)" :bordered="false">
      <div class="tp-gen-form">
        <div class="muted-sm" style="margin-bottom:8px">
          模型将按 DAG 多步生成：审题与读图 → 独立推导与块规划（逐块判断是否需要配图）→ 逐块撰写（必要配图块若漏画会自动触发「必要配图补齐」步骤）→ 交叉核验与纠错。图片按需灵活配置、不设字数上限、全程保留思考过程。
        </div>
        <NAlert v-if="genError" type="error" :bordered="false" style="margin-bottom:12px" closable @close="genError = ''">
          启动生成失败：{{ genError }}。本次还没有创建新任务；请检查后重新点击「开始生成」。
        </NAlert>
        <div class="tp-label">你的特别要求（可选，如“重点讲第二问的放缩”“补一张受力分析示意图”）：</div>
        <NInput v-model:value="genFeedback" type="textarea" :rows="4" placeholder="留空则由模型按本题特点自主设计讲义结构…" />
        <div class="muted-sm" style="margin-top:8px; font-size:12px">生成结果默认只写入你的个人精讲；如需共享给全站，生成后在「版本」列表点「发布到全站」即可，无需重新生成。</div>
        <div class="tp-modal-ops">
          <NButton @click="showGenModal = false">取消</NButton>
          <NButton type="primary" :loading="busy" @click="submitGenerate">开始生成</NButton>
        </div>
      </div>
    </NModal>

    <!-- 版本与共享管理弹窗：生成归个人、共享按版本发布/撤回，无需重跑模型 -->
    <NModal v-model:show="showVersions" preset="card" title="版本与共享管理" style="width: min(760px, 95vw)" :bordered="false">
      <div class="tp-ver-wrap">
        <div class="tp-ver-sec-title">我的个人精讲（仅自己可见）</div>
        <div v-if="userVersions.length" class="tp-ver-list">
          <div v-for="v in userVersions" :key="v.id" class="tp-ver-item">
            <div class="tp-ver-main">
              <div>
                <b>个人 v{{ v.version_no }}</b>
                <NTag v-if="ov?.userActive?.id === v.id" size="tiny" type="success" :bordered="false" style="margin-left:6px">我的默认</NTag>
              </div>
              <div class="muted-sm" style="margin-top:4px">{{ v.label }} · {{ fmtTime(v.created_at) }}</div>
            </div>
            <NSpace size="small" align="center">
              <NButton size="tiny" secondary @click="previewVersion(v)">{{ isViewingVersion(v) ? '回到默认' : '预览' }}</NButton>
              <NButton v-if="ov?.userActive?.id !== v.id" size="tiny" secondary :loading="busy" @click="onActivate(v.id, 'user')">设为我的默认</NButton>
              <NPopconfirm v-if="ov?.canShareGlobal" @positive-click="onPublish(v)">
                <template #trigger>
                  <NButton size="tiny" type="primary" secondary :loading="busy">发布到全站</NButton>
                </template>
                把这版直接发布为新的全站共享版？不会重新生成、不消耗模型调用，原个人版保留。
              </NPopconfirm>
            </NSpace>
          </div>
        </div>
        <div v-else class="muted-sm" style="padding:6px 0 10px">还没有个人精讲版本，可点击「生成 AI 精讲」创建。</div>

        <div class="tp-ver-sec-title" style="margin-top:14px">全站共享精讲（所有能读到本题的学习者可见）</div>
        <div v-if="systemVersions.length" class="tp-ver-list">
          <div v-for="v in systemVersions" :key="v.id" class="tp-ver-item">
            <div class="tp-ver-main">
              <div>
                <b>全站 v{{ v.version_no }}</b>
                <NTag v-if="v.is_active" size="tiny" type="success" :bordered="false" style="margin-left:6px">当前全站生效</NTag>
                <NTag v-else size="tiny" :bordered="false" style="margin-left:6px">未上架 / 已撤回</NTag>
              </div>
              <div class="muted-sm" style="margin-top:4px">{{ v.label }} · {{ fmtTime(v.created_at) }}</div>
            </div>
            <NSpace size="small" align="center">
              <NButton size="tiny" secondary @click="previewVersion(v)">预览</NButton>
              <NButton v-if="!v.is_active" size="tiny" type="primary" secondary :loading="busy" @click="onActivate(v.id, 'system')">设为全站生效</NButton>
              <NPopconfirm v-if="v.is_active && ov?.canShareGlobal" @positive-click="onUnpublish(v)">
                <template #trigger>
                  <NButton size="tiny" type="warning" secondary :loading="busy">撤回共享</NButton>
                </template>
                撤回后其他学习者将不再看到这版全站共享精讲（记录保留，可重新上架）。确定撤回？
              </NPopconfirm>
            </NSpace>
          </div>
        </div>
        <div v-else class="muted-sm" style="padding:6px 0 10px">当前本题还没有全站共享精讲；可在上方选择任一我的个人版本点击「发布到全站」。</div>
      </div>
    </NModal>

    <!-- 生成链路（实时过程观测）：生成中默认展示正在生成的运行，思考过程与模型输出原文实时流式更新 -->
    <NModal v-model:show="showStepsModal" preset="card" :title="chainRun ? `生成链路（运行 #${chainRun.id} · ${chainRun.model || ''}）` : '生成链路'" style="width: min(1020px, 96vw)" :bordered="false" @update:show="(v: boolean) => { if (!v) { chainDetailSeq++; schedulePoll() } }">
      <div v-if="chainRun" class="tp-chain">
        <div class="tp-chain-bar">
          <div class="tp-chain-status">
            <NTag size="small" :type="runStateTagType(chainRun.state)" :bordered="false">{{ stepStateText(chainRun.state) }}</NTag>
            <span v-if="chainRun.doc_version_id" class="muted-sm">已关联讲义版本 #{{ chainRun.doc_version_id }}</span>
            <span v-else-if="isChainRunning" class="muted-sm">正在生成本题新讲义，完成后自动生效并关联版本</span>
          </div>
          <NSpace size="small" align="center">
            <span class="muted-sm" style="font-size:12px">查看运行</span>
            <NSelect :value="chainRun.id" size="small" style="width: 250px" :options="chainRunOptions" @update:value="selectChainRun" />
          </NSpace>
        </div>
        <div v-if="isChainRunning || chainProgress > 0" class="tp-chain-prog">
          <NProgress type="line" :percentage="chainProgress" status="info" style="flex:1" />
          <NPopconfirm v-if="isChainRunning" @positive-click="onCancel(chainRun.id)">
            <template #trigger>
              <NButton size="tiny" tertiary type="warning">取消任务</NButton>
            </template>
            确定取消本次生成？将立即终止任务并完全回退到生成前的版本与状态，本次生成内容不会生效。
          </NPopconfirm>
        </div>
        <div class="tp-chain-subbar">
          <span class="muted-sm">
            <template v-if="viewRun && Number(chainRun.id) === Number(viewRun.id) && currentDocRow">
              当前查看运行对应当前阅读讲义：{{ currentDocRow.scope === 'SYSTEM' ? '全站共享' : '个人精讲' }} v{{ currentDocRow.version_no }}
            </template>
            <template v-else-if="isRunning && Number(chainRun.id) !== Number(viewRun?.id)">
              正在展示本题最新运行 #{{ chainRun.id }}（与当前讲义运行 #{{ viewRun?.id || '—' }} 区分）
            </template>
            <span v-if="isChainRunning"> · 模型思考与输出每 1 秒左右自动刷新</span>
          </span>
          <div class="tp-chain-follow">
            <span class="muted-sm">自动跟随当前步</span>
            <NSwitch v-model:value="followRunningStep" size="small" @update:value="onFollowSwitch" />
          </div>
        </div>
        <NAlert v-if="chainRun.error_msg" type="error" :bordered="false" style="margin-bottom:10px">
          {{ chainRun.error_msg }}
          <NButton v-if="!isChainRunning" size="tiny" type="primary" secondary style="margin-left:10px" @click="onRetry(chainRun.id)">从断点继续重试</NButton>
        </NAlert>
        <div v-if="props.hasQuestionImage && chainRun.vision_used === 0 && !isChainRunning" class="tp-err-msg warn">
          注意：当前激活模型未直接读取图片附件（已降级纯文本读题）。若精讲中涉及图上数值，请人工复核原图，或在「AI 工坊」切换支持视觉的模型后重编。
        </div>

        <div ref="chainLiveBoxRef" class="tp-chain-list">
          <div v-for="st in chainRun.steps" :key="st.id" class="tp-chain-item" :class="'st-' + st.state">
            <div class="tp-chain-row" @click="toggleChainStep(st)">
              <span class="tp-st-ic">{{ stepIcon(st.state) }}</span>
              <div class="tp-chain-titles">
                <div class="tp-st-title">{{ st.title }}</div>
                <div class="tp-chain-sub muted-sm">
                  <template v-if="Number(chainStepDetail?.id) === Number(st.id)">
                    思考 {{ (chainStepDetail.reasoning_text || '').length }} 字 · 产出原文 {{ (chainStepDetail.raw_output_text || '').length }} 字
                  </template>
                  <template v-else-if="st.reason_len || st.out_len">思考 {{ st.reason_len || 0 }} 字 · 产出 {{ st.out_len || 0 }} 字</template>
                  <template v-else-if="st.state === 'PENDING'">排队等待上一步完成</template>
                  <span v-if="stepElapsed(st)"> · 耗时 {{ stepElapsed(st) }}</span>
                </div>
              </div>
              <NTag size="tiny" :bordered="false" :type="stepTagType(st.state)">{{ stepStateText(st.state) }}</NTag>
              <NButton size="tiny" quaternary>{{ expandedChainStepId === Number(st.id) ? '收起' : '展开' }}</NButton>
            </div>

            <div v-if="expandedChainStepId === Number(st.id)" class="tp-chain-detail" @click.stop>
              <div v-if="loadingChainDetail && (!chainStepDetail || Number(chainStepDetail.id) !== Number(st.id))" class="tp-chain-loading">
                <NSpin size="small" /> <span class="muted-sm">加载步骤详情…</span>
              </div>
              <template v-else-if="chainStepDetail && Number(chainStepDetail.id) === Number(st.id)">
                <div class="tp-fact-bar">
                  <span><b>step_key</b>{{ chainStepDetail.step_key }}</span>
                  <span><b>状态</b>{{ stepStateText(chainStepDetail.state) }}</span>
                  <span v-if="chainStepDetail.model"><b>模型</b>{{ chainStepDetail.model }}</span>
                  <span v-if="chainStepDetail.finish_reason"><b>finish_reason</b>{{ chainStepDetail.finish_reason }}</span>
                  <span v-if="stepElapsed(chainStepDetail)"><b>耗时</b>{{ stepElapsed(chainStepDetail) }}</span>
                  <span v-if="chainStepDetail.retry_count"><b>重试</b>{{ chainStepDetail.retry_count }} 次</span>
                </div>
                <NAlert v-if="chainStepDetail.error_msg" type="error" :bordered="false" style="margin-bottom:8px">
                  错误原文：{{ chainStepDetail.error_msg }}
                  <NButton v-if="chainStepDetail.state === 'FAILED' && !isRunning" size="tiny" type="primary" secondary style="margin-left:8px" @click="onRetry(chainRun.id, chainStepDetail.step_key)">重试本步</NButton>
                </NAlert>
                <NAlert v-if="chainStepDetail.shared_redacted" type="info" :bordered="false" style="margin-bottom:8px">
                  这是共享精讲的过程记录。为保护原作者的首刷得分、个人作答与私人修改反馈，思考原文与 Prompt 不公开；下方仅展示模型产出原文。
                </NAlert>
                <div class="tp-live-grid" :class="{ 'one-col': chainStepDetail.shared_redacted }">
                  <div v-if="!chainStepDetail.shared_redacted" class="tp-live-card">
                    <div class="tp-live-head">
                      <span>模型思考过程（reasoning_content 原文）</span>
                      <span v-if="expandedStepIsRunning" class="tp-live-badge">● 实时更新中</span>
                    </div>
                    <pre v-if="chainStepDetail.reasoning_text" class="tp-live-pre">{{ chainStepDetail.reasoning_text }}</pre>
                    <div v-else class="tp-fact-none" style="margin:10px">{{ expandedStepIsRunning ? '模型思考刚开始，思考内容生成后会实时显示在这里…' : '本次调用模型未返回 reasoning_content，无思考原文可展示（不补写、不改写）。' }}</div>
                  </div>
                  <div class="tp-live-card">
                    <div class="tp-live-head">
                      <span>模型输出原文（content 原文，未清洗）</span>
                      <span v-if="expandedStepIsRunning" class="tp-live-badge">● 实时更新中</span>
                    </div>
                    <pre v-if="chainStepDetail.raw_output_text" class="tp-live-pre tp-live-out">{{ chainStepDetail.raw_output_text }}</pre>
                    <div v-else class="tp-fact-none" style="margin:10px">{{ expandedStepIsRunning ? '尚未开始输出正文（模型仍在思考阶段）…' : '（暂无产出原文）' }}</div>
                  </div>
                </div>
                <details v-if="!chainStepDetail.shared_redacted && chainStepDetail.input_prompt" class="tp-live-extra">
                  <summary>展开查看完整输入 Prompt（System + User 原文）</summary>
                  <pre class="tp-reason-box" style="max-height:240px; margin-top:6px">{{ chainStepDetail.input_prompt }}</pre>
                </details>
                <details v-if="chainStepDetail.state === 'SUCCESS'" class="tp-live-extra">
                  <summary>展开查看程序处理后的落库文本（SVG 抽为占位符、JSON 解析结果）</summary>
                  <MarkdownView :text="chainStepDetail.output_text || '（暂无落库文本）'" compact class="tp-step-out" style="margin-top:6px" />
                </details>
              </template>
            </div>
          </div>
        </div>
      </div>
      <AppEmpty v-else description="暂无可查看的生成运行记录" style="padding:30px 0" />
    </NModal>

    <!-- 居中讲义弹窗：内置左侧固定目录 + 右侧全文连读，彻底脱离题卡高度 -->
    <NModal v-model:show="showReaderModal" preset="card" class="tp-reader-modal" :bordered="false">
      <template #header>
        <div class="tp-rm-head">
          <b>AI 精讲讲义</b>
          <NTag size="tiny" :type="previewVer ? 'warning' : 'primary'" :bordered="false">
            {{ previewVer ? '预览 ' : '' }}{{ currentDocRow?.scope === 'SYSTEM' ? '全站共享' : '个人精讲' }} v{{ currentDocRow?.version_no || '' }}
          </NTag>
          <span class="tp-rm-sub">{{ currentDocRow?.model || '' }}<template v-if="docMeta.officialMatch === true"> · ✓ 与官方答案核对一致</template></span>
        </div>
      </template>
      <div class="tp-rm-body">
        <aside class="tp-rm-toc">
          <div class="tp-rm-toc-title">讲义目录</div>
          <button v-for="(b, i) in blocks" :key="b.key || i" type="button" class="tp-rm-toc-item" :class="{ on: rmCurrentIdx === i }" @click="jumpReaderBlock(i)">
            <span class="tp-rm-toc-num">{{ i + 1 }}</span>
            <span class="tp-rm-toc-text">{{ b.title }}</span>
          </button>
          <div class="tp-rm-toc-foot">
            <NButton size="tiny" secondary block @click="copyMarkdown">复制讲义</NButton>
            <NButton size="tiny" type="primary" secondary block :loading="busy || isRunning" @click="openGenerate">{{ isRunning ? '生成中…' : '✨ 重编 / 优化' }}</NButton>
          </div>
        </aside>
        <div ref="rmScrollRef" class="tp-rm-scroll" @scroll.passive="onReaderScroll">
          <NAlert v-if="previewVer" type="warning" :bordered="false" style="margin-bottom:12px">
            正在预览历史版本 v{{ previewVer.version_no }}（当前尚未改变生效版本）
            <NButton v-if="canActivateVer(previewVer) && (previewVer.scope !== 'SYSTEM' || ov?.canShareGlobal)" size="tiny" type="primary" secondary style="margin-left:10px" @click="onActivate(previewVer.id, previewVer.scope === 'SYSTEM' ? 'system' : 'user')">{{ previewVer.scope === 'SYSTEM' ? '设为全站生效' : '设为我的默认' }}</NButton>
          </NAlert>
          <article class="tp-doc">
            <section v-for="(b, i) in blocks" :key="'rm' + (b.key || i)" :data-rm-idx="i" class="tp-block">
              <h3 class="tp-b-title"><span class="tp-b-idx">{{ i + 1 }}</span>{{ b.title }}</h3>
              <TutorBlockBody :block="b" />
            </section>
          </article>
        </div>
      </div>
    </NModal>
  </div>
</template>

<style scoped>
.tp-wrap { display: flex; flex-direction: column; gap: 10px; }
.tp-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 6px 8px; padding: 0 2px; min-height: 32px; }
.tp-meta { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; font-size: 12px; color: var(--ink-muted); line-height: 1.5; min-width: 0; }
.tp-meta-src { font-weight: 600; color: var(--ink-secondary); }
.tp-meta-sep { opacity: .55; }
.tp-meta-ok { margin-left: 4px; color: var(--st-right-text, var(--brand)); font-size: 12px; }
.tp-meta-empty { font-size: 12.5px; color: var(--ink-muted); }
.tp-ops { display: flex; align-items: center; flex-wrap: wrap; gap: 0; margin-left: auto; }
.tp-ops :deep(.n-button) { padding-left: 7px; padding-right: 7px; }
.tp-ops .n-button--primary-type { margin-left: 8px; }
.tp-alert { border-radius: 8px; margin-bottom: 2px; }
.tp-row-between { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; width: 100%; }
.tp-run-card { border: 1px solid var(--border-soft); border-radius: 10px; padding: 10px 14px; background: var(--paper-bg-soft); }
.tp-run-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.tp-run-h-l { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; min-width: 0; }
.tp-run-title { font-size: 12.5px; font-weight: 600; word-break: keep-all; }
.tp-run-body { margin-top: 10px; }
.tp-err-msg { color: var(--c-red, #c62828); font-size: 12px; margin-bottom: 8px; }
.tp-err-msg.warn { color: #b26a00; }
.tp-steps { display: flex; flex-direction: column; gap: 4px; }
.tp-step { display: flex; align-items: center; gap: 8px; padding: 5px 8px; border-radius: 6px; font-size: 12.5px; background: var(--paper-bg); }
.tp-st-ic { width: 18px; text-align: center; font-weight: 700; flex-shrink: 0; }
.st-SUCCESS .tp-st-ic { color: #2e7d32; }
.st-FAILED .tp-st-ic { color: #c62828; }
.st-RUNNING .tp-st-ic { color: #1976d2; }
.tp-st-title { flex: 1; font-weight: 600; min-width: 0; }
.tp-st-ops { display: flex; align-items: center; gap: 4px; flex-shrink: 0; }
.tp-st-err { font-size: 11.5px; color: #c62828; padding: 2px 8px 4px 34px; }
.tp-outline { position: sticky; top: -10px; z-index: 4; display: flex; align-items: stretch; gap: 10px; background: var(--paper-card); margin: 0 -4px; padding: 2px 4px 0; border-bottom: 1px solid var(--border-soft); }
.tp-full-btn { flex-shrink: 0; align-self: center; height: 28px !important; white-space: nowrap; font-size: 12.5px !important; }
.tp-block-nav { display: flex; justify-content: space-between; align-items: center; gap: 10px; padding: 8px 2px 2px; flex-wrap: wrap; }
.tp-doc { display: flex; flex-direction: column; gap: 4px; margin-top: 2px; }
.tp-block { scroll-margin-top: 54px; padding: 14px 2px 18px; border-top: 1px solid var(--border-soft); background: transparent; }
.tp-doc > .tp-block:first-child { border-top: none; padding-top: 10px; }
.tp-b-title { display: flex; align-items: center; gap: 9px; font-family: var(--font-serif, 'Noto Serif SC', serif); font-size: 16px; font-weight: 700; color: var(--ink-primary); margin: 0 0 8px; padding-bottom: 0; border-bottom: none; line-height: 1.4; }
.tp-b-idx { display: inline-flex; align-items: center; justify-content: center; width: 21px; height: 21px; border-radius: 6px; background: color-mix(in srgb, var(--brand) 13%, transparent); color: var(--brand); font-size: 12px; font-weight: 700; font-family: Georgia, serif; flex-shrink: 0; }
.tp-empty { padding: 26px 10px 20px; }
.tp-empty-desc { max-width: 560px; margin: 0 auto 8px; font-size: 13px; color: var(--ink-muted); line-height: 1.75; }
.tp-label { font-weight: 600; font-size: 13px; margin-bottom: 6px; }
.tp-modal-ops { display: flex; justify-content: flex-end; gap: 10px; margin-top: 16px; }
.tp-ver-list { display: flex; flex-direction: column; gap: 8px; max-height: 64vh; overflow-y: auto; }
.tp-ver-sec-title { font-size: 13px; font-weight: 700; color: var(--ink-primary); margin-bottom: 8px; }
.tp-src-switch :deep(.n-radio-button) { font-size: 12px !important; }
.tp-pm-body { display: grid; grid-template-columns: 290px minmax(0, 1fr); height: 72vh; min-height: 380px; border: 1px solid var(--border-soft); border-radius: 10px; overflow: hidden; }
.tp-pm-list { background: var(--paper-bg-soft); border-right: 1px solid var(--border-soft); padding: 10px; overflow-y: auto; display: flex; flex-direction: column; gap: 8px; }
.tp-pm-list-tip { font-size: 12px; color: var(--ink-muted); padding: 2px 4px 4px; display: flex; align-items: center; justify-content: space-between; gap: 6px; }
.tp-pm-stats { display: flex; align-items: center; gap: 10px; margin-top: 6px; font-size: 11.5px; }
.tp-pm-stat { display: inline-flex; align-items: center; gap: 3px; }
.tp-pm-stat.liked { color: var(--brand); font-weight: 700; }
.tp-share-social { margin-top: 14px; padding: 14px 16px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-bg-soft); }
.tp-pm-items { display: flex; flex-direction: column; gap: 6px; }
.tp-pm-item { text-align: left; border: 1px solid transparent; background: transparent; border-radius: 8px; padding: 9px 10px; cursor: pointer; font-family: inherit; color: var(--ink-primary); }
.tp-pm-item:hover { background: var(--paper-card); }
.tp-pm-item.on { background: var(--paper-card); border-color: var(--brand); }
.tp-pm-item-top { display: flex; align-items: center; justify-content: space-between; gap: 6px; font-size: 13px; }
.tp-pm-summary { margin-top: 5px; font-size: 12px; line-height: 1.6; color: var(--ink-secondary); display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
.tp-pm-doc { overflow-y: auto; padding: 14px 22px 30px; background: var(--paper-card); }
.tp-pm-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px; padding-bottom: 10px; border-bottom: 1px solid var(--border-soft); margin-bottom: 8px; position: sticky; top: -14px; background: var(--paper-card); z-index: 2; padding-top: 2px; }
.tp-pm-author { font-size: 14px; }
.tp-pm-article .tp-block { padding-bottom: 14px; }
@media (max-width: 760px) {
  .tp-pm-body { grid-template-columns: 180px minmax(0, 1fr); }
  .tp-pm-doc { padding: 12px 14px 24px; }
}
.tp-ver-item { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px 10px; padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 8px; }
.tp-ver-main { min-width: 0; }
.tp-chain { display: flex; flex-direction: column; gap: 10px; }
.tp-chain-bar { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; }
.tp-chain-status { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12.5px; }
.tp-chain-prog { display: flex; align-items: center; gap: 12px; }
.tp-chain-subbar { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; font-size: 12px; }
.tp-chain-follow { display: flex; align-items: center; gap: 8px; font-size: 12px; }
.tp-chain-list { display: flex; flex-direction: column; gap: 6px; max-height: 64vh; overflow-y: auto; padding-right: 2px; }
.tp-chain-item { border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-bg); overflow: hidden; }
.tp-chain-item.st-RUNNING { border-color: color-mix(in srgb, var(--brand) 45%, transparent); }
.tp-chain-row { display: flex; align-items: center; gap: 10px; padding: 8px 11px; cursor: pointer; }
.tp-chain-row:hover { background: var(--paper-bg-soft); }
.tp-chain-titles { flex: 1; min-width: 0; }
.tp-chain-sub { font-size: 11.5px; margin-top: 2px; }
.tp-chain-detail { border-top: 1px dashed var(--border-soft); padding: 10px 12px 12px; background: var(--paper-card); }
.tp-chain-loading { display: flex; align-items: center; gap: 8px; padding: 18px 4px; }
.tp-live-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 10px; }
.tp-live-grid.one-col { grid-template-columns: minmax(0, 1fr); }
.tp-live-card { border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-bg-soft); display: flex; flex-direction: column; min-width: 0; overflow: hidden; }
.tp-live-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 7px 10px; border-bottom: 1px solid var(--border-soft); font-size: 12px; font-weight: 600; color: var(--ink-primary); }
.tp-live-badge { font-size: 11px; color: #1976d2; font-weight: 600; white-space: nowrap; }
.tp-live-pre { margin: 0; padding: 10px 12px; height: 240px; overflow: auto; white-space: pre-wrap; word-break: break-word; font-size: 12px; line-height: 1.68; color: var(--ink-primary); font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, 'Microsoft YaHei', monospace; }
.tp-live-out { background: color-mix(in srgb, var(--paper-card) 65%, transparent); }
.tp-live-extra { margin-top: 8px; font-size: 12px; color: var(--ink-secondary); }
.tp-live-extra summary { cursor: pointer; user-select: none; }
.tp-run-slim { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; font-size: 12.5px; }
@media (max-width: 860px) {
  .tp-live-grid { grid-template-columns: minmax(0, 1fr); }
  .tp-live-pre { height: 200px; }
}
.tp-step-out { max-height: 38vh; overflow-y: auto; border: 1px solid var(--border-soft); border-radius: 8px; padding: 10px 14px; }
.tp-reason-box { white-space: pre-wrap; word-break: break-word; background: var(--paper-bg-soft); border-radius: 8px; padding: 10px 12px; max-height: 28vh; overflow-y: auto; font-size: 12px; color: var(--ink-muted); }
.tp-fact-bar { display: flex; flex-wrap: wrap; gap: 4px 16px; font-size: 12px; color: var(--ink-muted); padding: 6px 10px; background: var(--paper-bg-soft); border-radius: 8px; margin-bottom: 10px; }
.tp-fact-bar b { color: var(--ink-primary); font-weight: 600; margin-right: 5px; }
.tp-fact-raw { color: var(--ink-primary); font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; line-height: 1.65; }
.tp-fact-out { max-height: 44vh; }
.tp-fact-err { color: #c62828; }
.tp-fact-none { font-size: 12px; color: var(--ink-muted); padding: 8px 10px; border: 1px dashed var(--border-soft); border-radius: 8px; }
</style>

<style>
.tp-wrap .tp-sec-tabs { flex: 1; min-width: 0; }
.tp-wrap .tp-sec-tabs .n-tabs-nav { background: transparent; }
.tp-wrap .tp-sec-tabs .n-tabs-nav-scroll-content { border-bottom: none !important; }
.tp-wrap .tp-sec-tabs .n-tabs-tab { font-size: 12.5px !important; white-space: nowrap; }
.tp-wrap .tp-sec-tabs .n-tabs-tab-pad { width: 14px !important; }
.tp-reader-modal { width: min(1100px, 94vw) !important; height: min(86vh, 920px) !important; max-height: 86vh !important; display: flex; flex-direction: column; overflow: hidden !important; }
.tp-reader-modal .n-card-header { flex-shrink: 0; padding: 14px 22px !important; }
.tp-reader-modal .n-card-content, .tp-reader-modal .n-card__content { flex: 1; min-height: 0; padding: 0 !important; overflow: hidden; }
.tp-reader-modal .tp-rm-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.tp-reader-modal .tp-rm-sub { font-size: 12px; color: var(--ink-muted); font-weight: 400; }
.tp-reader-modal .tp-rm-body { display: grid; grid-template-columns: 236px minmax(0, 1fr); height: 100%; min-height: 0; }
.tp-reader-modal .tp-rm-toc { background: var(--paper-bg-soft); border-right: 1px solid var(--border-soft); padding: 16px 12px; overflow-y: auto; display: flex; flex-direction: column; gap: 6px; }
.tp-reader-modal .tp-rm-toc-title { font-size: 12px; font-weight: 700; color: var(--ink-muted); padding: 0 6px 6px; letter-spacing: 1px; }
.tp-reader-modal .tp-rm-toc-item { display: flex; align-items: flex-start; gap: 8px; text-align: left; padding: 9px 10px; border-radius: 8px; border: 1px solid transparent; background: transparent; color: var(--ink-secondary); cursor: pointer; font-size: 13px; line-height: 1.5; font-family: inherit; }
.tp-reader-modal .tp-rm-toc-item:hover { background: var(--paper-card); color: var(--brand); }
.tp-reader-modal .tp-rm-toc-item.on { background: var(--paper-card); border-color: var(--brand); color: var(--brand); font-weight: 600; }
.tp-reader-modal .tp-rm-toc-num { display: inline-flex; align-items: center; justify-content: center; min-width: 20px; height: 20px; border-radius: 50%; background: rgba(46, 120, 102, .12); font-size: 11px; flex-shrink: 0; margin-top: 1px; }
.tp-reader-modal .tp-rm-toc-text { min-width: 0; word-break: break-word; }
.tp-reader-modal .tp-rm-toc-foot { margin-top: auto; padding-top: 16px; display: flex; flex-direction: column; gap: 8px; }
.tp-reader-modal .tp-rm-scroll { height: 100%; overflow-y: auto; padding: 20px 28px 44px; min-width: 0; }
@media (max-width: 720px) {
  .tp-reader-modal .tp-rm-body { grid-template-columns: 156px minmax(0, 1fr); }
  .tp-reader-modal .tp-rm-scroll { padding: 14px 14px 32px; }
}
</style>
