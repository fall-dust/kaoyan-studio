<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NAlert, NButton, NButtonGroup, NDrawer, NDrawerContent, NDropdown, NInput, NPopover, NPagination, NProgress, NSelect, NSpin, NTag, useDialog, useMessage,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import { bankApi, sessionApi, studyApi, tutorApi } from '@/api'
import ArchiveQuestionCard from '@/components/ArchiveQuestionCard.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import DrillRoundPanel from '@/components/DrillRoundPanel.vue'
import ViewItemsDrawer from '@/components/ViewItemsDrawer.vue'
import MountViewToMenuModal from '@/components/MountViewToMenuModal.vue'
import CopyViewModal from '@/components/CopyViewModal.vue'
import AppIcon from '@/components/AppIcon.vue'
import { useAuthStore } from '@/stores/auth'
import { useAppStore } from '@/stores/app'
import { isChoiceType } from '@/utils/questionOptions'
import { SUBJECT_SCOPE_VALUES, normalizeSubjectCode, subjectLabel } from '@/utils/subjectScope'
import { useSpaceParam } from '@/utils/spaceEnv'

/**
 * 统一研习卷视图（唯一形态，直接渲染题目）：
 * - 视图只承载题单（studio_view_item）与 config.render；作答/判分全部落在当前选中的作答批次（studio_study_session_item）。
 * - 新建试卷未作答：打开即可点选选项/输入答案，首次作答自动创建（或复用）未封存首刷 FIRST 批次并自动保存。
 * - 当前选哪个批次，题卡、答题卡、统计与筛选都显示哪个批次；已封存批次只读，研习批次独立重刷。
 */
type PaperTab = 'paper' | 'drill' | 'batches'
const props = defineProps<{ viewSummary?: any }>()
const route = useRoute()
const router = useRouter()
const message = useMessage()
const dialog = useDialog()
const auth = useAuthStore()
const appStore = useAppStore()

function tabFromQuery(m: unknown): PaperTab {
  const s = String(m || '')
  if (s === 'drill') return 'drill'
  if (s === 'sessions' || s === 'reports' || s === 'batches' || s === 'batch') return 'batches'
  return 'paper'
}
const modeParam = useSpaceParam('mode', '')
const mainTab = ref<PaperTab>(tabFromQuery(modeParam.value))
// 主视图页签：分段滑块（文案随首刷封存状态与批次数量变化）
const mainTabItems = computed(() => [
  { value: 'paper', label: '作答研习' },
  {
    value: 'drill',
    label: hasSealedFirst.value ? '错题复现' : '错题复现（首刷未封存锁定）',
    title: hasSealedFirst.value ? '错题复现' : '首刷封存后开放错题复现',
  },
  { value: 'batches', label: `批次与报告（${sessionList.value.length}）` },
])
// 顶部窄屏弹层里用短文案，避免长标签被截断
const popMainTabItems = computed(() => mainTabItems.value.map(i => (i.value === 'drill' ? { ...i, label: '错题复现' } : i)))
const visitedDrill = ref(mainTab.value === 'drill')
watch(modeParam, v => {
  if (!v) return
  const next = tabFromQuery(v)
  if (next === 'drill' && !hasSealedFirst.value) {
    message.warning('首刷未封存：请先完成并封存本卷首刷后，再使用本卷错题复现')
    return
  }
  if (mainTab.value !== next) mainTab.value = next
})
watch(mainTab, m => {
  if (m === 'drill') visitedDrill.value = true
  if (m === 'paper') loadWrongPool()
  if (m === 'batches') { refreshSessionList(); loadReports() }
})

const loading = ref(true)
const loadError = ref('')
const data = ref<any>(null)
const entries = ref<any[]>([])
const summary = ref<any>({})
const sessionsSummary = ref<any>({})

const filterKey = ref<'all' | 'unanswered' | 'wrongAll' | 'right' | 'starred'>('all')
const kw = ref('')
const expandedMap = reactive<Record<number, boolean>>({})
const activeAnchorId = ref<number | null>(null)
const timerFocusQid = ref<number | null>(null)
const activeTimerQid = computed<number | null>(() => {
  const avail = (id: number | null | undefined) => id != null && pagedCards.value.some(x => Number(x.id) === Number(id)) && !!expandedMap[Number(id)]
  // 用户显式点过某题后只认该题：它被折叠或不在当前页则暂停计时，不偷跑其它题
  if (timerFocusQid.value != null) return avail(timerFocusQid.value) ? Number(timerFocusQid.value) : null
  if (avail(activeAnchorId.value)) return Number(activeAnchorId.value)
  const firstOpen = pagedCards.value.find(x => expandedMap[Number(x.id)])
  return firstOpen ? Number(firstOpen.id) : null
})
const showSheetMobile = ref(false)
type SheetMode = 'pinned' | 'collapsed'
const SHEET_MODE_KEY = 'qs-sheet-mode'
const sheetMode = ref<SheetMode>(typeof localStorage !== 'undefined' && localStorage.getItem(SHEET_MODE_KEY) === 'collapsed' ? 'collapsed' : 'pinned')
const sheetHover = ref(false)
let sheetLeaveTimer: ReturnType<typeof setTimeout> | null = null
const sheetProgressText = computed(() => {
  let done = 0
  for (const q of entries.value) if (entryState(q) !== 'blank') done++
  return entries.value.length ? done + '/' + entries.value.length : '0'
})
function setSheetMode(m: SheetMode) {
  sheetMode.value = m
  try { localStorage.setItem(SHEET_MODE_KEY, m) } catch {}
  if (m === 'pinned') sheetHover.value = false
}
function onSheetEnter() {
  if (sheetLeaveTimer) { clearTimeout(sheetLeaveTimer); sheetLeaveTimer = null }
  sheetHover.value = true
}
function onSheetLeave() {
  if (sheetMode.value !== 'collapsed') return
  if (sheetLeaveTimer) clearTimeout(sheetLeaveTimer)
  sheetLeaveTimer = setTimeout(() => { sheetHover.value = false; sheetLeaveTimer = null }, 220)
}
onBeforeUnmount(() => { if (sheetLeaveTimer) clearTimeout(sheetLeaveTimer) })

const inodeCache = reactive<Record<number, any>>({})
const inodeStale = reactive<Record<number, boolean>>({})
// 过期版本号：请求在途期间再次判分时，旧结果不能把 stale 清掉，否则「历史」页签会停在旧流水上
const inodeStaleSeq = reactive<Record<number, number>>({})
const inodeLoading = reactive<Record<number, boolean>>({})
const inodePromises = new Map<number, Promise<any>>()
const detailId = ref<number | null>(null)
const showDetail = ref(false)

const showItemsDrawer = ref(false)
const mountMenuShow = ref(false)
const copyModalShow = ref(false)
const sessionList = ref<any[]>([])
const sessionListLoading = ref(false)

const reports = ref<any[]>([])
const reportsLoading = ref(false)
const reportGenerating = ref(false)

const batchGen = ref<{ running: boolean; done: number; total: number; batchId: number | null; cancelRequested: boolean; successCount: number; failedCount: number }>({
  running: false, done: 0, total: 0, batchId: null, cancelRequested: false, successCount: 0, failedCount: 0,
})
let batchPollTimer: any = null
const tabParam = useSpaceParam('tab', '')
const deepLinkTab = computed(() => tabParam.value)

const viewObj = computed(() => data.value?.view || props.viewSummary || null)
const viewId = computed(() => Number(viewObj.value?.id || props.viewSummary?.id || 0))
const viewTitle = computed(() => viewObj.value?.name || '研习卷')
const canManageView = computed(() => !!viewObj.value && (viewObj.value.scopeType === 'USER' || auth.hasPerm('content:write')))
const canWriteContent = computed(() => auth.hasPerm('content:write'))

function parseViewCfg(v: any): any {
  if (!v) return {}
  if (v.config && typeof v.config === 'object') return v.config
  const raw = typeof v.config === 'string' ? v.config : (v.configJson || v.config_json)
  if (typeof raw === 'string') { try { return JSON.parse(raw || '{}') } catch { return {} } }
  return raw && typeof raw === 'object' ? raw : {}
}
const viewRenderCfg = computed(() => {
  const r = parseViewCfg(viewObj.value)?.render || {}
  return {
    showStats: r.showStats !== false,
    showFilters: r.showFilters !== false,
    density: r.density === 'compact' ? 'compact' : 'comfortable',
    questionColumns: Number(r.questionColumns) === 2 ? 2 : 1,
    defaultBasis: r.defaultBasis === 'latest' ? 'latest' : 'first',
  }
})

// ---------------- 当前作答批次与作答草稿 ----------------
const activeSessionId = ref<number | null>(null)
const activeSession = ref<any | null>(null)
const sessionSwitching = ref(false)
const answerDrafts = reactive<Record<number, string>>({})
const modifiedIds = reactive(new Set<number>())
const gradingIds = reactive(new Set<number>())
const gradingAll = ref(false)
const batchActionLoading = ref(false)
const aiGradeState = ref<{ done: number; total: number } | null>(null)
let aiGradeCancelled = false

const isSealedCurrent = computed(() => !!activeSession.value?.sealed)
/** 未封存批次可写；尚未有任何批次的新卷默认可写（首次作答自动建首刷批次） */
const canWriteBatch = computed(() => !isSealedCurrent.value && mainTab.value === 'paper')
const hasSealedFirst = computed(() => sessionList.value.some(s => s.kind === 'FIRST' && s.sealed) || !!sessionsSummary.value?.first?.sealed)
watch([loading, hasSealedFirst], ([ld, sealed]) => {
  if (!ld && !sealed && mainTab.value === 'drill') {
    mainTab.value = 'paper'
    message.warning('本卷首刷尚未封存，错题复现页签已锁定，已切回作答研习页')
  }
})
const activeSessionIsUnsealedFirst = computed(() => !!activeSession.value && activeSession.value.kind === 'FIRST' && !activeSession.value.sealed)
/** 首刷盲答态：当前为未封存首刷批次，或尚未开启批次的新卷首刷（作答后自动建首刷） */
const isBlindFirstBrush = computed(() => activeSessionIsUnsealedFirst.value || (!hasSealedFirst.value && !activeSession.value))

const sessionItemByQid = computed(() => {
  const m = new Map<number, any>()
  for (const it of (activeSession.value?.items || [])) m.set(Number(it.questionId), it)
  return m
})
function draftOf(qid: number): string {
  return answerDrafts[qid] !== undefined && answerDrafts[qid] !== null ? String(answerDrafts[qid]) : ''
}
function cardEntryFor(e: any) {
  if (!activeSession.value) return isBlindFirstBrush.value ? { ...e, answerRecord: null } : e
  const si = sessionItemByQid.value.get(Number(e.id))
  if (si) return { ...e, maxScore: si.maxScore ?? e.maxScore, qType: e.qType || si.qType }
  return { ...e, answerRecord: null }
}
function entryDraft(e: any): string {
  if (activeSession.value || isBlindFirstBrush.value) return draftOf(Number(e.id))
  return String(e?.answerRecord?.userAnswer || '')
}
function isObjType(t: any) { return isChoiceType(String(t || '')) || String(t || '').toLowerCase() === 'fill' }

const totalQ = computed(() => entries.value.length || Number(activeSession.value?.questionCount || 0))
const batchMaxScore = computed(() => {
  if (activeSession.value?.maxScore != null) return Number(activeSession.value.maxScore)
  return Math.round(entries.value.reduce((s, e) => s + Number(e.maxScore || 0), 0) * 10) / 10
})
const answeredCount = computed(() => {
  if (activeSession.value) return (activeSession.value.items || []).filter((it: any) => draftOf(Number(it.questionId)).trim() !== '').length
  return entries.value.filter(e => entryDraft(e).trim() !== '').length
})
const gradedCount = computed(() => {
  if (activeSession.value) return (activeSession.value.items || []).filter((it: any) => it.gotScore != null).length
  return 0
})
const earnedScore = computed(() => {
  if (!activeSession.value) return 0
  const sum = (activeSession.value.items || []).reduce((s: number, it: any) => s + (it.gotScore != null ? Number(it.gotScore) : 0), 0)
  return Math.round(sum * 100) / 100
})
const statCounts = computed(() => {
  let right = 0, part = 0, wrong = 0
  if (activeSession.value) {
    for (const it of (activeSession.value.items || [])) {
      if (it.gotScore == null) continue
      const got = Number(it.gotScore); const max = Number(it.maxScore || 0)
      if (it.isOk || (max > 0 && got >= max)) right++
      else if (got > 0) part++
      else wrong++
    }
  }
  return { right, part, wrong }
})
const ungradedAnsweredCount = computed(() => {
  if (isSealedCurrent.value || !activeSession.value) return 0
  return (activeSession.value.items || []).filter((it: any) => it.gotScore == null && draftOf(Number(it.questionId)).trim() !== '').length
})
const answeredEssayCount = computed(() => {
  if (!activeSession.value || isSealedCurrent.value) return 0
  return (activeSession.value.items || []).filter((it: any) => !isObjType(it.qType) && draftOf(Number(it.questionId)).trim()).length
})

const headStatusText = computed(() => {
  const s = activeSession.value
  if (!s) return '未作答 · 一刷未开启'
  if (s.kind === 'FIRST') return s.sealed ? '首刷已封存' : '首刷作答中（一刷）'
  return s.sealed ? '研习批次已封存（只读）' : `研习批次作答中`
})
const headStatusType = computed<'default' | 'warning' | 'success' | 'info'>(() => {
  const s = activeSession.value
  if (!s) return 'default'
  if (s.sealed) return 'info'
  return s.kind === 'FIRST' ? 'warning' : 'success'
})
const sessionOptions = computed(() => sessionList.value.map((s: any) => ({
  label: String(s.title || ''),
  value: Number(s.id),
})))
/** 下拉选项鼠标停留显示完整名称（输入框自身 Naive UI 已带原生 title） */
const sessionOptionNodeProps = (opt: any) => ({ title: String(opt?.label ?? '') })

const moreMenuOptions = computed(() => {
  const arr: any[] = []
  if (!hasSealedFirst.value && !activeSessionIsUnsealedFirst.value) arr.push({ label: '进入首刷批次（一刷）', key: 'resume-first' })
  arr.push({ label: '新建研习批次（独立重刷）', key: 'new-study' })
  if (canWriteBatch.value) {
    arr.push({ label: `AI 判解答题${answeredEssayCount.value ? `（已答 ${answeredEssayCount.value}）` : ''}`, key: 'grade-ai', disabled: answeredEssayCount.value === 0 })
  }
  if (activeSessionId.value && !isSealedCurrent.value) arr.push({ label: activeSessionIsUnsealedFirst.value ? '封存首刷批次（固化一刷）' : '封存当前研习批次', key: 'seal-current' })
  if (activeSessionId.value) arr.push({ label: '导出当前批次 PDF', key: 'export-pdf' })
  arr.push({ type: 'divider', key: 'd1' })
  if (canManageView.value) arr.push({ label: '管理视图题单', key: 'manage-items' })
  arr.push({ label: '挂到左侧菜单', key: 'mount-menu' })
  arr.push({ label: '复制为新视图（独立重开）', key: 'copy-view' })
  if (canManageView.value) arr.push({ label: '编辑视图设置', key: 'edit-view' })
  return arr
})
const gradeMenuOptions = computed(() => [
  { label: `仅为已作答未判卷的题判卷${ungradedAnsweredCount.value ? `（${ungradedAnsweredCount.value}）` : ''}`, key: 'grade-ungraded' },
  { label: `为全部已作答的题判卷${answeredCount.value ? `（${answeredCount.value}）` : ''}`, key: 'grade-all' },
])
function onGradeMenuSelect(key: string) {
  if (key === 'grade-ungraded') void runBatchGrading('ungraded')
  else if (key === 'grade-all') void runBatchGrading('all')
}

// ---------------- 用户全局错题库（错题是题目个人元数据上的全局属性，跨试卷共享，不属于某一张研习卷） ----------------
const wrongBank = ref<any | null>(null)
const poolIds = ref<Set<number> | null>(null)
const poolTotalCount = ref(0)
const poolLoading = ref(false)

/** 全局错题库复现模式的科目过滤：只认 URL 显式 scope 或当前空间显式环境变量 env.scope（URL > env）；绝不根据空间 code 静默改变范围。 */
const scopeParam = useSpaceParam('scope', 'all')
const scope = computed<string>(() => {
  const s = normalizeSubjectCode(scopeParam.value)
  return SUBJECT_SCOPE_VALUES.includes(s) ? s : 'all'
})
const scopeLabel = computed(() => subjectLabel(scope.value))
const drillViewSubject = computed(() => scope.value === 'all' ? '' : scope.value)

async function loadWrongPool() {
  poolLoading.value = true
  try {
    const bs: any = await bankApi.list()
    const allWrong = (bs?.banks || []).filter((b: any) => b.kind === 'WRONG')
    const userWrongs = allWrong.filter((b: any) => b.scopeType === 'USER')
    // 与错题池页 PoolView 默认选中的全局错题库完全一致（不随当前空间或菜单 scope 改变）
    wrongBank.value = userWrongs[0] || allWrong[0] || null
    if (wrongBank.value) {
      const qs = await bankApi.questions(wrongBank.value.id) || []
      poolIds.value = new Set(qs.map((q: any) => Number(q.id)))
      poolTotalCount.value = qs.length
    } else {
      poolIds.value = new Set()
      poolTotalCount.value = 0
    }
  } catch {
    poolIds.value = null
  } finally { poolLoading.value = false }
}

/** 某题是否属于用户全局错题池（动态 in_pool 或手动加入错题库，且未被手动移出） */
function isInWrongPool(e: any): boolean {
  const qid = Number(e.id)
  if (poolIds.value) return poolIds.value.has(qid)
  const mm = e?.myMeta || {}
  return !!mm.inPool && !mm.poolManualOut
}
function goGlobalPool() {
  const q: Record<string, any> = {}
  if (scope.value !== 'all') q.scope = scope.value
  router.push({ path: '/pool', query: q })
}

// ---------------- 筛选与答题卡（作答进度跟随当前批次；「错题」跟随用户全局错题池） ----------------
type EntryState = 'right' | 'part' | 'wrong' | 'answered' | 'blank'
function entryState(e: any): EntryState {
  const qid = Number(e.id)
  const si = activeSession.value ? sessionItemByQid.value.get(qid) : null
  if (activeSession.value) {
    if (si && si.gotScore != null && !modifiedIds.has(qid)) {
      const got = Number(si.gotScore); const max = Number(si.maxScore ?? e.maxScore ?? 0)
      if (si.isOk || (max > 0 && got >= max)) return 'right'
      return got > 0 ? 'part' : 'wrong'
    }
    return entryDraft(e).trim() ? 'answered' : 'blank'
  }
  return entryDraft(e).trim() ? 'answered' : 'blank'
}
const filterTabs = computed(() => {
  let unanswered = 0, wrongPool = 0, right = 0, starred = 0
  for (const q of entries.value) {
    const st = entryState(q)
    if (st === 'blank' || st === 'answered') unanswered++
    if (isInWrongPool(q)) wrongPool++
    if (st === 'right') right++
    if (q.myMeta?.starred) starred++
  }
  const all: Array<{ key: 'all' | 'unanswered' | 'wrongAll' | 'right' | 'starred'; label: string; count: number }> = [
    { key: 'all', label: '全部', count: entries.value.length },
    { key: 'unanswered', label: '未判', count: unanswered },
  ]
  // 首刷盲答不展示全局错题池命中与答对数，避免泄露既往对错线索
  if (!isBlindFirstBrush.value) {
    all.push({ key: 'wrongAll', label: '错题（池内）', count: wrongPool }, { key: 'right', label: '答对', count: right })
  }
  all.push({ key: 'starred', label: '加星', count: starred })
  return all
})
watch(isBlindFirstBrush, v => {
  if (v && (filterKey.value === 'wrongAll' || filterKey.value === 'right')) filterKey.value = 'all'
})
const filteredItems = computed(() => {
  const k = String(kw.value || '').trim().toLowerCase()
  return entries.value.filter(q => {
    const st = entryState(q)
    if (filterKey.value === 'unanswered' && st !== 'blank' && st !== 'answered') return false
    if (filterKey.value === 'wrongAll' && !isInWrongPool(q)) return false
    if (filterKey.value === 'right' && st !== 'right') return false
    if (filterKey.value === 'starred' && !q.myMeta?.starred) return false
    if (k) {
      const hay = (q.searchText || `${q.qid || ''} ${q.stemMd || ''} ${q.stemPreview || ''} ${q.chapterName || ''} ${q.sheetLabel || ''}`).toLowerCase()
      if (!hay.includes(k)) return false
    }
    return true
  })
})
function sheetLabel(e: any, idx: number) { return String(e.sheetLabel || e.seq || idx + 1) }
function sheetCls(q: any) {
  const qid = Number(q.id)
  const cls = ['s-' + entryState(q)]
  if (gradingIds.has(qid)) cls.push('is-grading')
  if (activeAiGenIds.value.has(qid)) cls.push('is-ai-gen')
  else if (batchAiQueueIds.value.includes(qid)) cls.push('is-ai-queued')
  return cls.join(' ')
}
function sheetTip(q: any, idx: number) {
  const qid = Number(q.id)
  const tags: string[] = []
  if (gradingIds.has(qid)) tags.push(isObjType(q.qType) ? '判卷中（客观判分）' : 'AI 判卷中')
  if (activeAiGenIds.value.has(qid)) tags.push('AI 解析生成中')
  else if (batchAiQueueIds.value.includes(qid)) tags.push('已排队待生成 AI 解析')
  const base = `第 ${sheetLabel(q, idx)} 题`
  return tags.length ? `${base} · ${tags.join(' · ')}` : base
}
function qLabel(qid: number) {
  const idx = entries.value.findIndex(e => Number(e.id) === Number(qid))
  return idx >= 0 ? sheetLabel(entries.value[idx], idx) : String(qid)
}

function markInodeStale(id: number) {
  inodeStale[id] = true
  inodeStaleSeq[id] = (inodeStaleSeq[id] || 0) + 1
}
function ensureInode(id: number, force = false): Promise<any> {
  // stale：判分/作答已让该题的作答历史、复现四态、讲评可能变化，
  // 有缓存也要再拉一次（旧值先留着渲染，新值到达后替换，卡片不会闪空）
  if (!force && !inodeStale[id] && inodeCache[id]) return Promise.resolve(inodeCache[id])
  if (inodePromises.has(id)) return inodePromises.get(id)!
  inodeLoading[id] = true
  const seqAtStart = inodeStaleSeq[id] || 0
  const p = studyApi.inode(id).then((d: any) => {
    inodeCache[id] = d
    if ((inodeStaleSeq[id] || 0) === seqAtStart) inodeStale[id] = false
    return d
  }).catch((e: any) => {
    message.error(e?.message || `加载题目 #${id} 详情失败`)
    throw e
  }).finally(() => { inodeLoading[id] = false; inodePromises.delete(id) })
  inodePromises.set(id, p)
  return p
}
async function preloadQueue(ids: number[], concurrency = 4) {
  const queue = [...ids]
  const workers = Array.from({ length: Math.min(concurrency, queue.length) }, async () => {
    while (queue.length) {
      const next = queue.shift()
      if (next) await ensureInode(next).catch(() => {})
    }
  })
  await Promise.all(workers)
}

const cardPage = ref(1)
const cardPageSize = 20
const pagedCards = computed(() => filteredItems.value.slice((cardPage.value - 1) * cardPageSize, cardPage.value * cardPageSize))
watch([filterKey, kw], () => { cardPage.value = 1; nextTick(() => scheduleSpyRefresh(120)) })
watch(cardPage, () => nextTick(() => scheduleSpyRefresh(120)))
watch(() => filteredItems.value.length, () => {
  const maxP = Math.max(1, Math.ceil(filteredItems.value.length / cardPageSize))
  if (cardPage.value > maxP) cardPage.value = maxP
})
// ---------------- 浏览位置记忆：记录本卷当前题、页码、筛选、展开状态与精确滚动位置，下次进入原样恢复 ----------------
interface ViewBrowseSnapshot {
  qid: number
  cardPage: number
  filterKey: string
  scrollTop: number
  expandedIds: number[] | null
  savedAt: number
}
/** 初次定位完成前，滚动监听/尺寸监听不得把本卷存档覆盖成加载时的临时位置（如第 1 题）。 */
let initialPositionSettled = false
let initialSnapshot: ViewBrowseSnapshot | null = null
let lastSnapWriteAt = 0
let restoreCancelCleanup: (() => void) | null = null

function lastQuestionStorageKey(): string { return `qs_last_question_${viewId.value}` }
function viewBrowseStorageKey(vid = viewId.value): string { return `qs_view_pos_${vid}` }
function readScrollContainer(): HTMLElement | null {
  if (qsCardsRef.value) {
    const box = findScrollContainer(qsCardsRef.value)
    if (box) return box
  }
  const fallback = document.querySelector('.content-area')
  return fallback instanceof HTMLElement ? fallback : null
}
function currentExpandedIds(): number[] {
  return pagedCards.value.filter(q => expandedMap[Number(q.id)]).map(q => Number(q.id))
}
function readBrowseSnapshot(vid = viewId.value): ViewBrowseSnapshot | null {
  if (!vid) return null
  try {
    const raw = localStorage.getItem(viewBrowseStorageKey(vid))
    if (raw) {
      const o = JSON.parse(raw)
      if (o && Number(o.qid) > 0) {
        return {
          qid: Number(o.qid),
          cardPage: Number(o.cardPage || 1),
          filterKey: String(o.filterKey || 'all'),
          scrollTop: Number(o.scrollTop ?? -1),
          expandedIds: Array.isArray(o.expandedIds) ? o.expandedIds.map(Number) : null,
          savedAt: Number(o.savedAt || 0),
        }
      }
    }
    const legacy = Number(localStorage.getItem(`qs_last_question_${vid}`) || 0)
    if (legacy > 0) return { qid: legacy, cardPage: 1, filterKey: 'all', scrollTop: -1, expandedIds: null, savedAt: 0 }
  } catch {}
  return null
}
function saveBrowseSnapshot(force = false) {
  if (!viewId.value || mainTab.value !== 'paper') return
  if (!initialPositionSettled && !force) return
  const qid = Number(activeAnchorId.value || 0)
  if (!qid) return
  const now = Date.now()
  if (!force && now - lastSnapWriteAt < 400) return
  lastSnapWriteAt = now
  const box = readScrollContainer()
  const snap: ViewBrowseSnapshot = {
    qid,
    cardPage: cardPage.value,
    filterKey: filterKey.value,
    scrollTop: box ? Math.round(box.scrollTop) : -1,
    expandedIds: currentExpandedIds(),
    savedAt: now,
  }
  try {
    localStorage.setItem(viewBrowseStorageKey(), JSON.stringify(snap))
    localStorage.setItem(lastQuestionStorageKey(), String(qid))
  } catch {}
}
function rememberCurrentQuestion(id: number | null | undefined) {
  const qid = Number(id || 0)
  if (!qid || !viewId.value) return
  if (!initialPositionSettled) return
  try { localStorage.setItem(lastQuestionStorageKey(), String(qid)) } catch {}
  saveBrowseSnapshot()
}
function cancelPendingRestore() {
  if (restoreCancelCleanup) { restoreCancelCleanup(); restoreCancelCleanup = null }
}
/** 进入视图后按上次快照原样恢复筛选、页码、展开卡片与滚动位置；用户手动滚动时立即取消补定位。 */
function runInitialBrowseRestore() {
  cancelPendingRestore()
  const snap = initialSnapshot
  initialSnapshot = null
  if (!snap || mainTab.value !== 'paper' || !entries.value.length) {
    initialPositionSettled = true
    if (mainTab.value === 'paper' && !snap) {
      // 首次访问该视图：不继承上一个页面的滚动偏移，从第 1 题顶部开始
      nextTick(() => { const box = readScrollContainer(); if (box) box.scrollTop = 0 })
    }
    nextTick(() => scheduleSpyRefresh(140))
    return
  }
  const validFilters = ['all', 'unanswered', 'wrongAll', 'right', 'starred']
  const nextFilter = validFilters.includes(snap.filterKey) && !(isBlindFirstBrush.value && (snap.filterKey === 'wrongAll' || snap.filterKey === 'right'))
    ? snap.filterKey : 'all'
  if (filterKey.value !== nextFilter) filterKey.value = nextFilter as any

  nextTick(async () => {
    await nextTick()
    let idx = filteredItems.value.findIndex(x => Number(x.id) === Number(snap.qid))
    if (idx < 0 && nextFilter !== 'all') {
      // 目标题不在上次的筛选内：退回「全部」恢复，避免落回第 1 题
      filterKey.value = 'all'
      await nextTick()
      idx = filteredItems.value.findIndex(x => Number(x.id) === Number(snap.qid))
    }
    if (idx < 0) {
      initialPositionSettled = true
      scheduleSpyRefresh(150)
      return
    }
    const maxPage = Math.max(1, Math.ceil(filteredItems.value.length / cardPageSize))
    const savedPage = Math.min(maxPage, Math.max(1, Number(snap.cardPage || 1)))
    const startIdx = (savedPage - 1) * cardPageSize
    // 存档页含目标题则用存档页，否则用目标题所在页（翻页跳转后快照未落盘的兜底）
    cardPage.value = (idx >= startIdx && idx < startIdx + cardPageSize) ? savedPage : Math.floor(idx / cardPageSize) + 1
    if (Array.isArray(snap.expandedIds)) {
      const expSet = new Set(snap.expandedIds.map(Number))
      for (const q of pagedCards.value) expandedMap[Number(q.id)] = expSet.has(Number(q.id))
    }
    const qid = Number(snap.qid)
    activeAnchorId.value = qid
    const exact = snap.scrollTop >= 0 && snap.expandedIds !== null
    anchorSpyLockUntil = Date.now() + (exact ? 1200 : 900)
    initialPositionSettled = true

    let cancelled = false
    const onManualScroll = () => { cancelled = true }
    window.addEventListener('wheel', onManualScroll, { passive: true, capture: true })
    window.addEventListener('touchstart', onManualScroll, { passive: true, capture: true })
    const cleanup = () => {
      window.removeEventListener('wheel', onManualScroll, { capture: true } as any)
      window.removeEventListener('touchstart', onManualScroll, { capture: true } as any)
    }
    restoreCancelCleanup = cleanup
    setTimeout(() => { cleanup(); if (restoreCancelCleanup === cleanup) restoreCancelCleanup = null }, 1300)

    const applyOnce = () => {
      if (cancelled) return
      if (!exact) { positionCardNow(qid); return }
      const box = readScrollContainer()
      if (box && box.scrollHeight > box.clientHeight + 2) {
        box.scrollTop = Math.min(box.scrollHeight - box.clientHeight, Math.max(0, snap.scrollTop))
        // 存档的 scrollTop 是上次布局下的像素值：限高、字体、窗口尺寸一变就会失准。
        // 恢复后用同一判定线复核目标题是否真的贴在判定线处，偏离则按题号重新定位，读位置不再受布局参数影响。
        const el = document.getElementById('qcard-' + qid)
        if (el) {
          const line = box.getBoundingClientRect().top + anchorOffsetForBox(box)
          const off = el.getBoundingClientRect().top - line
          if (off < -8 || off > 24) positionCardNow(qid)
        }
      } else positionCardNow(qid)
    }
    if (!exact) ensureInode(qid).catch(() => {})
    nextTick(() => { applyOnce(); requestAnimationFrame(applyOnce) })
    for (const d of [120, 350, 700]) setTimeout(applyOnce, d)
    setTimeout(() => { if (!cancelled) saveBrowseSnapshot(true) }, 1100)
  })
}
function onPageHide() { saveBrowseSnapshot(true) }

function toggleCard(q: any) {
  const opening = !expandedMap[q.id]
  expandedMap[q.id] = opening
  // 点开/收起哪张卡，哪张就是当前题：同步答题卡高亮与浏览位置记忆，避免高亮停在上一题
  if (opening) { ensureInode(q.id); activateCard(q.id) }
  else {
    if (timerFocusQid.value === Number(q.id)) timerFocusQid.value = null
    activateQuestion(q.id)
  }
}
function setExpandAll(expand: boolean) {
  const targets = expand ? pagedCards.value : entries.value
  targets.forEach(q => { expandedMap[q.id] = expand })
  if (expand) preloadQueue(pagedCards.value.map(q => q.id), 4)
  scheduleSpyRefresh(120)
}
/** 题卡吸顶定位与滚动监听共用的判定线默认值（顶部吸顶区尚未测量时的兜底）。 */
const QS_SCROLL_ANCHOR_OFFSET = 84
/** 顶部标题/页签/统计与筛选栏吸顶区：测高后供题卡锚点、答题卡吸顶与滚动监听共用，避免被吸顶区遮挡或判定线错位。 */
const qsStickyRef = ref<HTMLElement | null>(null)
const qsStickyH = ref(0)
const qsCardAnchor = computed(() => (qsStickyH.value > 0 ? qsStickyH.value + 12 : QS_SCROLL_ANCHOR_OFFSET))
let qsStickyRO: ResizeObserver | null = null
function measureQsSticky() {
  const next = qsStickyRef.value ? Math.round(qsStickyRef.value.getBoundingClientRect().height) : 0
  if (next === qsStickyH.value) return
  qsStickyH.value = next
  // 吸顶区高度变化（批量解析提示出现/消失、筛选行换行）会移动判定线与答题卡吸附位置，需复核当前题
  scheduleSpyRefresh(60)
}
watch(qsStickyRef, (el) => {
  if (qsStickyRO) { qsStickyRO.disconnect(); qsStickyRO = null }
  if (el) {
    if (typeof ResizeObserver !== 'undefined') {
      qsStickyRO = new ResizeObserver(() => measureQsSticky())
      qsStickyRO.observe(el)
    }
    nextTick(measureQsSticky)
  } else {
    qsStickyH.value = 0
  }
})
/** 吸顶工具条与卡片之间留出的呼吸间距（px）。 */
const QS_ANCHOR_GAP = 12
/**
 * 判定线/定位锚点的唯一来源：按吸顶工具条的「真实几何位置」现算，不再依赖缓存的测高值。
 * 贴顶时取元素自身高度，未贴顶时取元素底边在容器内的位置，二者取小后加间距——
 * 这样工具条换行、字体缩放、限高调整、统计文字变长都自动跟随，不会像固定 px 缓存那样漂移。
 */
function anchorOffsetForBox(box: HTMLElement | null): number {
  const boxTop = box ? box.getBoundingClientRect().top : 0
  const el = qsStickyRef.value
  if (!el) return QS_SCROLL_ANCHOR_OFFSET
  const r = el.getBoundingClientRect()
  const covered = Math.max(0, Math.min(r.height, r.bottom - boxTop))
  return Math.round(covered + QS_ANCHOR_GAP)
}
/** 点击答题卡跳题/用户显式操作后的滚动锁定截止时间戳：跳转、展开与异步重排不得把当前题高亮改回旧题号。 */
let anchorSpyLockUntil = 0
/** 用户是否在本次跳题后亲手滚动过：一旦亲手滚动，就不再自动校正位置，避免和用户抢滚动条。 */
let userScrolledManually = false
function onUserScrollIntent() { userScrolledManually = true }
let spyRefreshTimer: any = null
/** 统一维护「当前题目」：答题卡高亮与浏览位置记忆共用一个出口，避免交互改了计时/记忆却漏掉高亮。 */
function setCurrentQuestion(id: number | string | null | undefined) {
  const qid = Number(id || 0)
  if (!qid) return
  if (activeAnchorId.value !== qid) activeAnchorId.value = qid
  rememberCurrentQuestion(qid)
}
/** 用户显式点开/操作某题：立刻同步为当前题，并短暂锁定滚动监听，防止旧题的滚动事件把高亮抢回去。 */
function activateQuestion(id: number | string | null | undefined) {
  const qid = Number(id || 0)
  if (!qid) return
  setCurrentQuestion(qid)
  anchorSpyLockUntil = Math.max(anchorSpyLockUntil, Date.now() + 450)
}
/** 题卡内点击/聚焦（作答、展开、切页签等）：该题即当前题，同时接管停留计时焦点。 */
function activateCard(id: number | string | null | undefined) {
  const qid = Number(id || 0)
  if (!qid) return
  timerFocusQid.value = qid
  activateQuestion(qid)
}
function findScrollContainer(el: HTMLElement): HTMLElement | null {
  let box: HTMLElement | null = el.parentElement
  while (box) {
    const oy = getComputedStyle(box).overflowY
    if ((oy === 'auto' || oy === 'scroll') && box.scrollHeight > box.clientHeight) return box
    box = box.parentElement
  }
  return null
}
function positionCardNow(id: number): boolean {
  const el = document.getElementById('qcard-' + id)
  if (!el) return false
  const box = findScrollContainer(el)
  if (box) {
    const boxRect = box.getBoundingClientRect()
    const delta = el.getBoundingClientRect().top - boxRect.top - anchorOffsetForBox(box)
    box.scrollTop = Math.max(0, box.scrollTop + delta)
  } else el.scrollIntoView({ behavior: 'auto', block: 'start' })
  return true
}
function scrollCardDomIntoView(id: number) {
  nextTick(() => { positionCardNow(id); requestAnimationFrame(() => positionCardNow(id)) })
}
function scrollToQ(q: any) {
  const idx = filteredItems.value.findIndex(x => x.id === q.id)
  if (idx < 0) return
  cardPage.value = Math.floor(idx / cardPageSize) + 1
  expandedMap[q.id] = true
  anchorSpyLockUntil = Date.now() + 900
  userScrolledManually = false
  timerFocusQid.value = Number(q.id)
  setCurrentQuestion(q.id)
  showSheetMobile.value = false
  // 悬浮答题卡：点击题号跳转后保持展开，仅鼠标离开答题卡（或点击收起按钮）时才消失
  ensureInode(q.id)
  scrollCardDomIntoView(q.id)
  setTimeout(() => { if (activeAnchorId.value === Number(q.id)) positionCardNow(q.id) }, 120)
  setTimeout(() => {
    if (activeAnchorId.value === Number(q.id)) {
      positionCardNow(q.id)
      saveBrowseSnapshot(true)
    }
  }, 420)
}
function onCardPageChange(p: number) {
  cardPage.value = p
  const first = pagedCards.value[0]
  if (!first) return
  anchorSpyLockUntil = Date.now() + 700
  userScrolledManually = false
  setCurrentQuestion(first.id)
  scrollCardDomIntoView(first.id)
  setTimeout(() => {
    if (activeAnchorId.value === Number(first.id)) {
      positionCardNow(first.id)
      saveBrowseSnapshot(true)
    }
  }, 160)
}
let scrollRaf = 0
/**
 * 按「可见占比」判定当前正在看的题：
 * - 已越过吸顶判定线的上一题给 1.5 倍偏好，只有下一题可见区域明显更大（上一题只剩小尾巴）才切换；
 * - 滚到底时最后几题无法顶到判定线，仍以本页最后一题为准（不可滚动的短页面不启用）；
 * - 全部不可见时退回「最后一个越过判定线的题」。
 */
function computeVisibleCurrent(): number | null {
  const cards = pagedCards.value
  if (!cards.length) return null
  const firstEl = document.getElementById('qcard-' + cards[0].id)
  const box = firstEl ? findScrollContainer(firstEl) : null
  const boxRect = box ? box.getBoundingClientRect() : null
  const vpBottom = boxRect ? boxRect.bottom : window.innerHeight
  // 与 positionCardNow 同一判定线：实时读取吸顶工具条的真实底边，避免跳题后因视口阈值不一致把高亮算到上一题
  const line = (boxRect ? boxRect.top : 0) + anchorOffsetForBox(box) + 2
  const canScroll = box ? box.scrollHeight > box.clientHeight + 2 : document.documentElement.scrollHeight > window.innerHeight + 2
  const atBottom = canScroll && (box
    ? box.scrollTop + box.clientHeight >= box.scrollHeight - 2
    : window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 2)
  if (atBottom) return Number(cards[cards.length - 1].id)
  let best: number | null = null
  let bestScore = 0
  let crossed: number | null = null
  for (const q of cards) {
    const el = document.getElementById('qcard-' + q.id)
    if (!el) continue
    const r = el.getBoundingClientRect()
    const isCrossing = r.top <= line
    if (isCrossing) crossed = Number(q.id)
    const visible = Math.max(0, Math.min(r.bottom, vpBottom) - Math.max(r.top, line))
    if (visible <= 0) continue
    const score = isCrossing ? visible * 1.5 : visible
    if (score > bestScore) { best = Number(q.id); bestScore = score }
  }
  return best != null ? best : crossed
}
function runAnchorSpy() {
  if (!initialPositionSettled || mainTab.value !== 'paper') return
  if (Date.now() < anchorSpyLockUntil) return
  const cur = computeVisibleCurrent()
  if (cur != null) setCurrentQuestion(cur)
}
function onScrollSpy() {
  if (scrollRaf || mainTab.value !== 'paper') return
  scrollRaf = requestAnimationFrame(() => {
    scrollRaf = 0
    runAnchorSpy()
  })
}
/** 布局变化（展开/收起、详情异步加载、筛选/翻页、吸顶区高度变化）后重新判定当前题，避免高亮停留在旧题。 */
function scheduleSpyRefresh(delay = 80) {
  if (spyRefreshTimer) clearTimeout(spyRefreshTimer)
  spyRefreshTimer = setTimeout(() => { spyRefreshTimer = null; runAnchorSpy() }, delay)
}
/** 题卡容器尺寸变化监听：卡片展开/收起、详情与图片异步加载都会重排，需复核当前题。 */
const qsCardsRef = ref<HTMLElement | null>(null)
let qsCardsRO: ResizeObserver | null = null
let cardsRealignTimer: any = null
/**
 * 跳题锁定期内若卡片区因展开、详情或图片加载而重排，上方题卡高度变化会把已定位好的目标题挤走。
 * 此时按当前题重新贴一次判定线（去抖，且只在锁定期内、用户未手动滚动时执行），避免「点过去又被顶偏」。
 */
function realignActiveCardIfLocked() {
  if (!initialPositionSettled || mainTab.value !== 'paper') return
  if (Date.now() >= anchorSpyLockUntil || userScrolledManually) return
  const qid = Number(activeAnchorId.value || 0)
  if (!qid) return
  if (cardsRealignTimer) clearTimeout(cardsRealignTimer)
  cardsRealignTimer = setTimeout(() => {
    cardsRealignTimer = null
    if (userScrolledManually || Date.now() >= anchorSpyLockUntil) return
    positionCardNow(qid)
  }, 130)
}
watch(qsCardsRef, (el) => {
  if (qsCardsRO) { qsCardsRO.disconnect(); qsCardsRO = null }
  if (el && typeof ResizeObserver !== 'undefined') {
    qsCardsRO = new ResizeObserver(() => { scheduleSpyRefresh(); realignActiveCardIfLocked() })
    qsCardsRO.observe(el)
  }
})
function patchEntry(id: number, patch: Record<string, any>) {
  const e = entries.value.find(x => x.id === id)
  if (e) Object.assign(e, patch)
}
function onTickTime(id: number, seconds: number) {
  studyApi.logTime(id, seconds).catch(() => {})
  patchEntry(id, { staySeconds: Number((entries.value.find(e => e.id === id)?.staySeconds) || 0) + seconds })
}
function onReloadInode(id: number) { ensureInode(id, true); refreshDirectorySoft() }
function onNoteSaved(payload: { questionId: number; noteMd: string }) {
  const si = sessionItemByQid.value.get(Number(payload.questionId))
  if (si) {
    si.noteMd = payload.noteMd
    if (si.review && typeof si.review === 'object') si.review = { ...si.review, noteEditedByUser: true }
  }
  refreshDirectorySoft().catch(() => {})
}

// ---------------- 目录（只负责题单结构、题干摘要、我的元数据）与批次列表加载 ----------------
async function loadDirectory() {
  const vid = viewId.value
  if (!vid) return
  const d = await studyApi.directory({ viewId: vid, basis: viewRenderCfg.value.defaultBasis })
  data.value = { ...data.value, view: d.view, viewConfig: d.view?.config }
  summary.value = d.summary || {}
  sessionsSummary.value = d.sessionsSummary || sessionsSummary.value || {}
  const prevStay = new Map<number, number>(entries.value.map(e => [e.id, Number(e.staySeconds || 0)]))
  entries.value = (d.entries || []).map((e: any) => {
    if (prevStay.has(e.id) && Number(e.staySeconds || 0) < prevStay.get(e.id)!) e.staySeconds = prevStay.get(e.id)
    return e
  })
  const expandN = entries.value.length <= 60 ? 10 : 6
  entries.value.forEach((e: any, i: number) => { expandedMap[e.id] = i < expandN })
  preloadQueue(pagedCards.value.slice(0, expandN).map(e => e.id), 4)
}
async function refreshDirectorySoft() {
  try {
    if (!viewId.value) return
    const d = await studyApi.directory({ viewId: viewId.value, basis: viewRenderCfg.value.defaultBasis })
    summary.value = d.summary || {}
    if (d.sessionsSummary) sessionsSummary.value = d.sessionsSummary
    const prevStay = new Map<number, number>(entries.value.map(e => [e.id, Number(e.staySeconds || 0)]))
    entries.value = (d.entries || []).map((e: any) => {
      if (prevStay.has(e.id) && Number(e.staySeconds || 0) < prevStay.get(e.id)!) e.staySeconds = prevStay.get(e.id)
      return e
    })
  } catch {}
}

async function refreshSessionList() {
  const vid = viewId.value
  if (!vid) return
  sessionListLoading.value = true
  try {
    const r = await sessionApi.listByView(Number(vid))
    sessionList.value = r?.items || []
    sessionsSummary.value = { first: r?.firstSession, active: r?.activeSession, latestStudy: r?.latestStudySession }
  } catch { sessionList.value = [] } finally { sessionListLoading.value = false }
}

function applySessionDetail(d: any, fullResetDrafts: boolean) {
  activeSession.value = d
  activeSessionId.value = d ? Number(d.id) : null
  if (fullResetDrafts) {
    for (const k of Object.keys(answerDrafts)) delete answerDrafts[Number(k)]
    modifiedIds.clear()
    if (d?.items) for (const it of d.items) answerDrafts[Number(it.questionId)] = it.userAnswer || ''
  } else if (d?.items) {
    for (const it of d.items) {
      const qid = Number(it.questionId)
      if (!(qid in answerDrafts)) answerDrafts[qid] = it.userAnswer || ''
    }
  }
}
function lastSessionStorageKey(): string { return `qs_last_session_${viewId.value}` }
function rememberSession(id: number | null) {
  try {
    const k = lastSessionStorageKey()
    if (id != null) localStorage.setItem(k, String(id))
    else localStorage.removeItem(k)
  } catch {}
}
async function selectSession(id: number | null) {
  await flushAnswers()
  if (id == null) {
    activeSession.value = null
    activeSessionId.value = null
    applySessionDetail(null, true)
    activeSession.value = null
    activeSessionId.value = null
    rememberSession(null)
    return
  }
  sessionSwitching.value = true
  try {
    const d = await sessionApi.detail(Number(id))
    applySessionDetail(d, true)
    rememberSession(Number(d.id))
  } catch (e: any) { message.error(e?.message || '加载作答批次失败') } finally { sessionSwitching.value = false }
}
function onSelectBatch(v: number | null) { if (v != null) selectSession(Number(v)) }

// 吸顶轻量工具条上的「批次与操作」悬浮面板：复用卷头同一批 handler，浮层展示不占文档流高度
const headOpsPopShow = ref(false)
function onPopSelectBatch(v: number | null) { headOpsPopShow.value = false; onSelectBatch(v) }
function onPopMainTab(v: string | number) { onMainTabChange(v); if (mainTab.value === v) headOpsPopShow.value = false }
function scrollToFullHead() {
  headOpsPopShow.value = false
  const box = qsStickyRef.value ? findScrollContainer(qsStickyRef.value) : null
  if (box) box.scrollTo({ top: 0, behavior: 'smooth' })
  else window.scrollTo({ top: 0, behavior: 'smooth' })
}

async function ensureWritableSession(): Promise<number> {
  if (activeSessionId.value && activeSession.value && !activeSession.value.sealed) return Number(activeSessionId.value)
  if (ensureSessionInflight) return ensureSessionInflight
  ensureSessionInflight = (async () => {
    if (!viewId.value) throw new Error('视图尚未加载完成')
    if (!entries.value.length) throw new Error('当前视图题单为空，请先在「更多 → 管理视图题单」中加入题目')
    const kind: 'FIRST' | 'STUDY' = hasSealedFirst.value ? 'STUDY' : 'FIRST'
    // fresh=false：优先复用当前进行中的首刷/研习批次，只有没有进行中批次时才新建，避免每次作答反复产生空批次
    const d = await sessionApi.start({ viewId: viewId.value, kind, fresh: false })
    // 保留建批次期间用户已经点选的其他题草稿
    applySessionDetail(d, false)
    rememberSession(Number(d.id))
    await refreshSessionList()
    if (d.resumed) message.success('已续答进行中的' + (kind === 'FIRST' ? '首刷' : '研习批次') + '，作答自动保存')
    else if (kind === 'FIRST') message.success('已自动开启首刷（一刷），作答自动保存')
    else message.success('已开启新研习批次，作答自动保存')
    return Number(d.id)
  })()
  try { return await ensureSessionInflight } finally { ensureSessionInflight = null }
}
let ensureSessionInflight: Promise<number> | null = null

// ---------------- 答案自动保存（防抖 + 按题合并，顺序保证最后一次为准） ----------------
const pendingAns = new Map<number, { sessionId: number; questionId: number; userAnswer: string }>()
let saveTimer: any = null
let saveChain: Promise<void> = Promise.resolve()

function scheduleSave(qid: number, sid: number) {
  pendingAns.set(qid, { sessionId: sid, questionId: qid, userAnswer: draftOf(qid) })
  if (saveTimer) clearTimeout(saveTimer)
  saveTimer = setTimeout(() => { saveTimer = null; void flushAnswers() }, 350)
}
async function flushAnswers(): Promise<void> {
  if (saveTimer) { clearTimeout(saveTimer); saveTimer = null }
  const run = async () => {
    if (!pendingAns.size) return
    const batch = Array.from(pendingAns.values())
    pendingAns.clear()
    try {
      await Promise.all(batch.map(b => sessionApi.saveAnswers(b.sessionId, [{ questionId: b.questionId, userAnswer: b.userAnswer }])))
      if (activeSession.value && Number(activeSession.value.id) === batch[0].sessionId) {
        for (const b of batch) {
          const si = sessionItemByQid.value.get(b.questionId)
          if (si && b.sessionId === Number(activeSession.value.id)) si.userAnswer = b.userAnswer
        }
      }
    } catch (e: any) {
      for (const b of batch) {
        if (!pendingAns.has(b.questionId)) pendingAns.set(b.questionId, b)
      }
      message.error(e?.message || '答案自动保存失败，已保留草稿并稍后重试')
      setTimeout(() => { void flushAnswers() }, 2500)
    }
  }
  const next = saveChain.then(run, run)
  saveChain = next.catch(() => {})
  await next
}

async function onAnswerChange(qid: number, value: string) {
  answerDrafts[Number(qid)] = value
  const si = sessionItemByQid.value.get(Number(qid))
  if (si && si.gotScore != null) modifiedIds.add(Number(qid))
  const sid = await ensureWritableSession()
  scheduleSave(Number(qid), sid)
}

// ---------------- 判卷（唯一单题判分入口 gradeSingle；客观/填空走规则，解答题走 AI；判错后端自动入错题库） ----------------
async function afterGradeSideEffects() {
  appStore.loadBanks().catch(() => {})
  refreshSessionList().catch(() => {})
  refreshDirectorySoft().catch(() => {})
  loadWrongPool().catch(() => {})
  loadReports().catch(() => {})
}

/**
 * 本题判分（题卡「判本题」按钮与顶部一键判卷共用的唯一判分方法，禁止另起并行判分逻辑）。
 * 先落库本题草稿再调 /grade；就地合并明细且不重置 answerDrafts，避免判分期间继续作答的文字被覆盖。
 * 后端对单题判分异常通过返回体 errors 返回（HTTP 仍为 200），这里统一识别并视为失败。
 * silent=true（批量逐题调用）时不逐题弹消息、不重复拉取全量侧栏数据，由调用方统一汇总与收尾。
 */
function isManualScoredSessionItem(it: any): boolean {
  const note = String(it?.noteMd ?? it?.note_md ?? '')
  return note.startsWith('手动核定') || it?.review?.manual === true
}

function confirmOverwriteManual(it: any): Promise<boolean> {
  return new Promise((resolve) => {
    let settled = false
    const done = (v: boolean) => { if (!settled) { settled = true; resolve(v) } }
    dialog.warning({
      title: '本题已手动核定分数',
      content: `本题已手动核定为 ${it?.gotScore ?? '-'} / ${it?.maxScore ?? '-'} 分。自动判分会覆盖该手动分数，确定覆盖重判吗？`,
      positiveText: '覆盖重判',
      negativeText: '保留手动分',
      onPositiveClick: () => { done(true) },
      onNegativeClick: () => { done(false) },
      onClose: () => { done(false) }
    })
  })
}

function confirmKeepPrevScore(d: { prev: number; next: number; max: number }): Promise<boolean> {
  return new Promise((resolve) => {
    let settled = false
    const done = (v: boolean) => { if (!settled) { settled = true; resolve(v) } }
    dialog.warning({
      title: '重判分数发生变化',
      content: `上次判分 ${d.prev} 分，本次判分 ${d.next} 分（满分 ${d.max} 分），差异超过 1 分或满分的 10%。采用本次判分，还是保留上次分数？保留上次会将本题记为手动核定分数。`,
      positiveText: `采用本次 ${d.next} 分`,
      negativeText: `保留上次 ${d.prev} 分`,
      onPositiveClick: () => { done(false) },
      onNegativeClick: () => { done(true) },
      onClose: () => { done(false) }
    })
  })
}

async function gradeSingle(qid: number, useAi: boolean, opts?: { silent?: boolean; overwriteManual?: boolean }): Promise<{ ok: boolean; skipped?: boolean; manualSkipped?: boolean; error?: string; drift?: { prev: number; next: number; max: number } }> {
  const silent = !!opts?.silent
  if (gradingIds.has(qid) || isSealedCurrent.value) return { ok: false, skipped: true }
  // 重判前快照：主观题重判可能与上次分数不同，需在结果出来后按阈值提示保留/采用
  const before = sessionItemByQid.value.get(qid)
  const prevScore = before && before.gotScore != null ? Number(before.gotScore) : null
  const prevType = String(before?.qType ?? '')
  gradingIds.add(qid)
  try {
    let overwriteManual = !!opts?.overwriteManual
    let d: any = null
    for (let attempt = 0; attempt < 2; attempt++) {
      const sid = await ensureWritableSession()
      pendingAns.set(qid, { sessionId: sid, questionId: qid, userAnswer: draftOf(qid) })
      await flushAnswers()
      d = await sessionApi.grade(sid, { questionIds: [qid], useAi, overwriteManual })
      // 判分即产生一条作答留档：标记该题详情缓存过期，卡片「历史」页签下次打开会拉最新流水
      markInodeStale(qid)
      if (d && Array.isArray(d.items) && activeSession.value && Number(d.id) === Number(activeSession.value.id)) {
        const items = activeSession.value.items || (activeSession.value.items = [])
        const known = sessionItemByQid.value
        for (const src of d.items) {
          const iqid = Number(src.questionId)
          const it: any = known.get(iqid)
          // 批次条目由后端补齐（如空快照自愈）时，本地还没有这条明细，直接补进当前批次，避免判分结果无处落地
          if (!it) { items.push({ ...src }); continue }
          for (const k of Object.keys(src)) {
            if (k === 'userAnswer' && (modifiedIds.has(iqid) || pendingAns.has(iqid))) continue
            it[k] = src[k]
          }
        }
        for (const k of ['totalScore', 'maxScore', 'gradedCount', 'status', 'submittedAt', 'updatedAt']) {
          if (k in d) activeSession.value[k] = d[k]
        }
        modifiedIds.delete(qid)
      } else if (d && Array.isArray(d.items)) {
        applySessionDetail(d, true)
      }
      const wasManualSkipped = Array.isArray(d?.skippedManual)
        && d.skippedManual.some((x: any) => Number(x?.questionId) === Number(qid))
      if (!wasManualSkipped) break
      if (silent || overwriteManual) return { ok: false, manualSkipped: true }
      const okOverwrite = await confirmOverwriteManual(sessionItemByQid.value.get(qid))
      if (!okOverwrite) {
        message.info('已保留手动核定分数')
        return { ok: false, manualSkipped: true }
      }
      overwriteManual = true
    }
    const derr = Array.isArray(d?.errors) ? d.errors.find((e: any) => Number(e?.questionId) === Number(qid)) : null
    if (derr) throw new Error(derr.message || '判分失败')
    const it = sessionItemByQid.value.get(qid)
    if (!it) throw new Error('本题不在当前作答批次的条目中，请刷新页面后重新作答')
    if (it.gotScore == null) throw new Error('未出分，请确认本题已作答')
    const nextScore = Number(it.gotScore)
    const maxScore = Number(it.maxScore ?? 0)
    const driftThreshold = Math.max(1, maxScore * 0.1)
    const drift = prevScore != null && !isObjType(prevType || it.qType) && Math.abs(nextScore - prevScore) > driftThreshold + 1e-9
      ? { prev: prevScore, next: nextScore, max: maxScore }
      : undefined
    if (!silent) {
      await afterGradeSideEffects()
      if (drift && await confirmKeepPrevScore(drift)) {
        const sid = activeSession.value?.id
        if (sid) {
          const res: any = await studyApi.manualScore({ sessionId: sid, questionId: qid, manualScore: drift.prev, useAi: false })
          if (res?.sessionDetail) applySessionDetail(res.sessionDetail, true)
        }
        message.info(`已保留上次判分 ${drift.prev} 分，本题记为手动核定分数`)
        return { ok: true, drift }
      }
      message.success(`本题判分 ${it.gotScore}/${it.maxScore ?? ''} 分${Number(it.gotScore) < Number(it.maxScore ?? 0) ? '（错题已自动入错题库）' : ''}`)
    }
    return { ok: true, drift }
  } catch (e: any) {
    const msg = e?.message || '判本题失败'
    if (!silent) message.error(msg)
    return { ok: false, error: msg }
  } finally {
    gradingIds.delete(qid)
  }
}

// 一键判卷编排：只负责筛选待判题号、进度与停止；逐题复用上面的 gradeSingle，不新建批量判分函数。
async function runBatchGrading(scope: 'ungraded' | 'all' | 'essays') {
  if (gradingAll.value || aiGradeState.value || isSealedCurrent.value) return
  gradingAll.value = true
  aiGradeCancelled = false
  try {
    await ensureWritableSession()
    await flushAnswers()
    const answered = (activeSession.value?.items || []).filter((it: any) => String(draftOf(Number(it.questionId))).trim() !== '')
    const rawTargets = scope === 'essays'
      ? answered.filter((it: any) => !isObjType(it.qType))
      : (scope === 'ungraded' ? answered.filter((it: any) => it.gotScore == null) : answered)
    const targets = rawTargets.filter((it: any) => !isManualScoredSessionItem(it))
    const preSkipped = rawTargets.length - targets.length
    if (!targets.length) {
      if (preSkipped > 0) {
        message.info(`已跳过 ${preSkipped} 道手动核定题；如需覆盖某题手动分，请单题点「判本题」并确认`)
      } else {
        message.info(scope === 'essays'
          ? '暂无已作答的解答题可供 AI 判分——请先输入文字或上传作答图片'
          : (answered.length
            ? '已作答的题目都已判过分了——如需重新判分，可点「判卷」右侧下拉选择「为全部已作答的题判卷」'
            : '当前批次还没有已作答的题目——选择/填空作答，或解答题输入文字、上传图片后即可判卷'))
      }
      return
    }
    aiGradeState.value = { done: 0, total: targets.length }
    let okCount = 0
    let manualSkipped = 0
    const failed: string[] = []
    const drifts: string[] = []
    for (const item of targets) {
      if (aiGradeCancelled) break
      const qid = Number(item.questionId)
      const r = await gradeSingle(qid, !isObjType(item.qType), { silent: true })
      if (r.manualSkipped) manualSkipped++
      else if (r.ok) {
        okCount++
        if (r.drift) drifts.push(`第 ${qLabel(qid)} 题 ${r.drift.prev}→${r.drift.next} 分`)
      } else if (!r.skipped) failed.push(`第 ${qLabel(qid)} 题：${r.error || '判分失败'}`)
      if (aiGradeState.value) aiGradeState.value.done++
    }
    await afterGradeSideEffects()
    const title = scope === 'essays' ? 'AI 解答题判分' : `判卷（${scope === 'ungraded' ? '已作答未判题' : '全部已作答'}）`
    const totalSkipped = manualSkipped + preSkipped
    const skipTail = totalSkipped ? `；跳过 ${totalSkipped} 道手动核定题` : ''
    const failTail = failed.length ? `；失败 ${failed.length} 题：${failed.slice(0, 3).join('；')}${failed.length > 3 ? ' 等' : ''}` : ''
    const driftTail = drifts.length ? `；${drifts.length} 道主观题重判分差较大（${drifts.slice(0, 3).join('，')}${drifts.length > 3 ? ' 等' : ''}），如需保留原分请在该题卡片手动核定` : ''
    const summary = `${title}完成 ${okCount}/${rawTargets.length} 题${aiGradeCancelled ? '（已手动停止后续）' : ''}${skipTail}${failTail || (!totalSkipped && !aiGradeCancelled ? '，错题已自动入错题库' : '')}${driftTail}`
    if (failed.length || manualSkipped > 0 || drifts.length > 0) message.warning(summary)
    else message.success(summary)
  } catch (e: any) {
    message.error(e?.message || '判卷失败')
  } finally {
    gradingAll.value = false
    aiGradeState.value = null
  }
}

// ---------------- 批次操作：首刷一刷、研习重刷、封存、删除、导出 PDF ----------------
async function startOrContinueFirst() {
  if (batchActionLoading.value) return
  batchActionLoading.value = true
  try {
    await flushAnswers()
    const d = await sessionApi.start({ viewId: viewId.value, kind: 'FIRST', fresh: false })
    applySessionDetail(d, true)
    await refreshSessionList()
    mainTab.value = 'paper'
  } catch (e: any) { message.error(e?.message || '开启首刷失败') } finally { batchActionLoading.value = false }
}

async function startStudyBatch(fresh = true) {
  if (batchActionLoading.value || !viewId.value) return
  if (!entries.value.length) { message.info('当前视图还没有题目'); return }
  // 前端预检（后端同样强制校验）：当前轮次未封存时禁止开启下一轮
  const openStudy = sessionList.value.find(s => s.kind === 'STUDY' && !s.sealed)
  if (!(fresh === false && openStudy)) {
    const unsealedFirst = sessionList.value.find(s => s.kind === 'FIRST' && !s.sealed)
    if (unsealedFirst || !hasSealedFirst.value) {
      message.warning(unsealedFirst ? '首刷尚未封存：请先完成并封存首刷后，再开启研习批次' : '请先完成并封存首刷后，再开启研习第 1 轮')
      return
    }
    if (openStudy) {
      message.warning(`当前研习批次「${openStudy.title}」尚未封存，请先封存本轮研习后再开启下一轮`)
      return
    }
  }
  batchActionLoading.value = true
  try {
    await flushAnswers()
    const d = await sessionApi.start({ viewId: viewId.value, kind: 'STUDY', fresh })
    applySessionDetail(d, true)
    await refreshSessionList()
    mainTab.value = 'paper'
    message.success('已开启新的研习批次（独立作答，不影响首刷）')
  } catch (e: any) { message.error(e?.message || '新建研习批次失败') } finally { batchActionLoading.value = false }
}

function sealSessionById(sid: number) {
  const meta = sessionList.value.find(x => Number(x.id) === Number(sid)) || activeSession.value
  const isFirst = meta?.kind === 'FIRST'
  const graded = Number(meta?.gradedCount ?? (Number(sid) === Number(activeSessionId.value) ? gradedCount.value : 0))
  if (isFirst && !(graded > 0)) { message.warning('首刷批次还没有判分题目，请先判卷后再封存'); return }
  const total = Number(meta?.itemCount ?? totalQ.value)
  const ungraded = Math.max(0, total - graded)
  const warnPart = ungraded > 0 ? ` 注意：还有 ${ungraded} 题未判卷，未判题将不计分。` : ''
  dialog.warning({
    title: isFirst ? `封存首刷批次「${meta?.title || ''}」？` : `封存研习批次「${meta?.title || ''}」？`,
    content: isFirst
      ? `封存后首刷永久只读，作为唯一首刷成绩档案。${warnPart}`
      : `封存后本轮研习作答与分数永久只读定格，封存后才能开启下一轮研习。${warnPart}`,
    positiveText: isFirst ? '确认封存首刷' : '确认封存本轮', negativeText: '取消',
    onPositiveClick: async () => {
      await flushAnswers()
      await sessionApi.seal(Number(sid))
      message.success(isFirst ? '首刷批次已封存，后续重刷请新建研习批次' : '本轮研习已封存，现在可以开启下一轮研习')
      await refreshSessionList()
      if (Number(activeSessionId.value) === Number(sid)) {
        const d = await sessionApi.detail(Number(sid))
        applySessionDetail(d, true)
      }
      await refreshDirectorySoft()
      await loadReports()
    },
  })
}

function removeSession(s: any) {
  dialog.warning({
    title: `删除研习批次「${s.title}」？`,
    content: '只删除该批次的作答与判分记录，不删除视图题单、题库或已封存首刷。',
    positiveText: '删除批次', negativeText: '取消',
    onPositiveClick: async () => {
      const sid = Number(s.id)
      await sessionApi.remove(sid)
      message.success('批次已删除')
      if (Number(activeSessionId.value) === sid) {
        applySessionDetail(null, true)
        rememberSession(null)
      }
      await refreshSessionList()
      // 删除前轮后其余批次轮次会紧凑递补，同步当前打开批次的标题与轮次显示（不触碰本地未保存草稿）
      if (activeSession.value && activeSessionId.value != null) {
        const meta = sessionList.value.find(x => Number(x.id) === Number(activeSessionId.value))
        if (meta) activeSession.value = { ...activeSession.value, title: meta.title, roundNo: meta.roundNo }
      }
      await refreshDirectorySoft()
    },
  })
}

async function exportSessionPdf(id?: number | null) {
  const sid = Number(id || activeSessionId.value || 0)
  if (!sid) return
  try {
    await flushAnswers()
    const r = await sessionApi.exportPdf(sid)
    if (r?.url) { window.open(r.url, '_blank'); loadReports() }
  } catch (e: any) { message.error(e?.message || '导出批次 PDF 失败') }
}

async function generateSummaryPdf() {
  if (!viewObj.value?.id) return
  reportGenerating.value = true
  try {
    const r = await studyApi.generateReport({ viewId: viewObj.value.id })
    message.success('题集 PDF 批改报告已生成并归档')
    if (r?.url) window.open(r.url, '_blank')
    await loadReports()
  } catch (e: any) { message.error(e?.message || '生成报告失败') } finally { reportGenerating.value = false }
}
async function loadReports() {
  reportsLoading.value = true
  try { reports.value = await studyApi.reports() } catch { reports.value = [] } finally { reportsLoading.value = false }
}
const shownReports = computed(() => reports.value.filter((r: any) => viewId.value && Number(r.viewId || r.meta?.viewId) === Number(viewId.value)))
function reportHref(r: any) { return r.url || r.meta?.url || `/api/reports/${r.id}/download` }

function openSessionInPaper(id: number) {
  mainTab.value = 'paper'
  selectSession(Number(id))
}
function onMainTabChange(v: string | number) {
  const next = v as PaperTab
  if (next === 'drill' && !hasSealedFirst.value) {
    message.warning('首刷未封存：请先完成并封存本卷首刷后，再开启本卷错题复现')
    return
  }
  mainTab.value = next
}

function onMoreSelect(key: string) {
  if (key === 'resume-first') startOrContinueFirst()
  else if (key === 'new-study') startStudyBatch(true)
  else if (key === 'grade-ai') void runBatchGrading('essays')
  else if ((key === 'seal-current' || key === 'seal-first') && activeSessionId.value) sealSessionById(Number(activeSessionId.value))
  else if (key === 'export-pdf') exportSessionPdf()
  else if (key === 'manage-items') showItemsDrawer.value = true
  else if (key === 'mount-menu') mountMenuShow.value = true
  else if (key === 'copy-view') copyModalShow.value = true
  else if (key === 'edit-view') router.push({ path: '/views', query: { edit: String(viewId.value) } })
}

function openDetail(id: number) { detailId.value = id; showDetail.value = true }

async function onCardDirectoryDirty() {
  if (activeSessionId.value) {
    try {
      const d = await sessionApi.detail(Number(activeSessionId.value))
      applySessionDetail(d, true)
    } catch {}
  }
  refreshSessionList().catch(() => {})
  refreshDirectorySoft().catch(() => {})
  loadWrongPool().catch(() => {})
}

// ---------------- AI 批量解析与单题生成状态监控（驱动答题卡 AI 光效） ----------------
const batchAiGenIds = ref<number[]>([])
const batchAiQueueIds = ref<number[]>([])
const singleAiGenIds = ref<number[]>([])
const activeAiGenIds = computed(() => {
  const s = new Set<number>(batchAiGenIds.value)
  for (const id of singleAiGenIds.value) s.add(id)
  return s
})
const currentGradingLabels = computed(() => Array.from(gradingIds).map(id => qLabel(id)))
let aiRunMonitorTimer: any = null
let tutorBusyDebounce: any = null

function applyBatchProgress(b: any) {
  batchGen.value = {
    running: b.state === 'RUNNING',
    done: Number(b.doneCount || 0), total: Number(b.totalCount || 0),
    batchId: Number(b.batchId || b.id || 0) || null,
    cancelRequested: Boolean(b.cancelRequested),
    successCount: Number(b.successCount || 0), failedCount: Number(b.failedCount || 0),
  }
  const items = Array.isArray(b.items) ? b.items : []
  batchAiGenIds.value = b.state === 'RUNNING'
    ? items.filter((it: any) => String(it.status) === 'RUNNING').map((it: any) => Number(it.questionId)).filter(Boolean)
    : []
  batchAiQueueIds.value = b.state === 'RUNNING'
    ? items.filter((it: any) => String(it.status) === 'QUEUED').map((it: any) => Number(it.questionId)).filter(Boolean)
    : []
}
function startBatchPolling(batchId: number) {
  if (batchPollTimer) { clearTimeout(batchPollTimer); batchPollTimer = null }
  const tick = async () => {
    try {
      const b: any = await tutorApi.batchDetail(batchId)
      applyBatchProgress(b)
      await refreshDirectorySoft()
      if (b.state === 'RUNNING') batchPollTimer = setTimeout(tick, 2500)
      else {
        batchPollTimer = null
        batchGen.value.running = false
        message.info(`批量解析结束：新成稿 ${Number(b.successCount || 0)} 题`)
        checkSingleAiRuns().catch(() => {})
      }
    } catch { batchPollTimer = setTimeout(tick, 5000) }
  }
  tick()
}
// 跟踪「生成 AI 精讲」产生的运行中任务（批量与单题统一取并集去重），仅在存在运行中任务时轻量续查，空闲即停
async function checkSingleAiRuns() {
  if (aiRunMonitorTimer) { clearTimeout(aiRunMonitorTimer); aiRunMonitorTimer = null }
  try {
    const runs: any[] = await tutorApi.runs(30)
    singleAiGenIds.value = (runs || [])
      .filter((r: any) => String(r.state) === 'RUNNING')
      .map((r: any) => Number(r.question_id ?? r.questionId))
      .filter(Boolean)
  } catch {}
  if (singleAiGenIds.value.length) {
    aiRunMonitorTimer = setTimeout(() => { checkSingleAiRuns().catch(() => {}) }, 3500)
  }
}
function onTutorBusyChange() {
  if (tutorBusyDebounce) clearTimeout(tutorBusyDebounce)
  tutorBusyDebounce = setTimeout(() => { checkSingleAiRuns().catch(() => {}) }, 300)
}
// 刷新或重新进入研习卷时，自动恢复仍在运行的 AI 批量解析轮询与答题卡光效
async function recoverRunningBatch() {
  try {
    const list: any[] = await tutorApi.batches(6)
    const qset = new Set(entries.value.map(e => Number(e.id)))
    const cur = (list || []).find((b: any) => String(b.state) === 'RUNNING' && Array.isArray(b.items) && b.items.some((it: any) => qset.has(Number(it.questionId))))
    if (cur) {
      applyBatchProgress(cur)
      const bid = Number(cur.batchId || cur.id)
      if (bid) startBatchPolling(bid)
    }
  } catch {}
}
async function generateAllAi() {
  const need = filteredItems.value.filter(q => !q.hasAi)
  if (!need.length) { message.info('当前范围内题目都已有生效的新版 AI 精讲'); return }
  try {
    const b = await tutorApi.startBatch({ questionIds: need.map(q => Number(q.id)) })
    applyBatchProgress(b)
    if (b.state === 'RUNNING') { startBatchPolling(Number(b.batchId)); message.success(`已启动批量解析（${b.totalCount} 题）`) }
  } catch (e: any) { message.error(e?.message || '启动批量解析失败') }
}
async function stopBatch() {
  if (!batchGen.value.batchId) return
  try { await tutorApi.cancelBatch(batchGen.value.batchId); batchGen.value.cancelRequested = true } catch {}
}

// ---------------- 初始化 ----------------
function pickInitialSessionId(): number | null {
  const items = sessionList.value
  if (!items.length) return null
  // 1. 历史记忆：上次在本卷最后查看/选择的批次（仅当仍属于本人该卷批次列表时才采用，天然防跨账号串用）
  try {
    const saved = Number(localStorage.getItem(lastSessionStorageKey()) || 0)
    if (saved && items.some(s => Number(s.id) === saved)) return saved
  } catch {}
  // 2. 默认展示首刷结果页：优先已封存/已判卷首刷，首刷未封存则继续首刷
  const firsts = items.filter(s => s.kind === 'FIRST')
  if (firsts.length) {
    const first = firsts.find(s => s.sealed) || firsts.find(s => s.status === 'GRADED' || Number(s.gradedCount || 0) > 0) || firsts[0]
    return Number(first.id)
  }
  // 3. 无首刷时优先展示最近有判分结果的研习批次，而非空的作答中批次
  const gradedStudy = items.find(s => s.kind === 'STUDY' && (s.status === 'GRADED' || Number(s.gradedCount || 0) > 0))
  if (gradedStudy) return Number(gradedStudy.id)
  if (viewRenderCfg.value.defaultBasis === 'latest') {
    const stu = items.find(s => s.kind === 'STUDY' && !s.sealed) || items.find(s => s.kind === 'STUDY')
    if (stu) return Number(stu.id)
  }
  const active = sessionsSummary.value?.active
  if (active?.id) return Number(active.id)
  const latestStudy = sessionsSummary.value?.latestStudy || items.find(s => s.kind === 'STUDY')
  if (latestStudy?.id) return Number(latestStudy.id)
  return Number(items[0].id)
}

async function initAll() {
  loading.value = true
  loadError.value = ''
  try {
    await Promise.all([loadDirectory(), refreshSessionList(), loadWrongPool()])
    activeSession.value = null
    activeSessionId.value = null
    const initId = pickInitialSessionId()
    if (initId != null) await selectSession(initId)
  } catch (e: any) {
    loadError.value = e?.message || '加载研习卷失败'
    message.error(loadError.value)
  } finally { loading.value = false }
}

watch(() => props.viewSummary?.id, () => {
  initialPositionSettled = false
  initialSnapshot = readBrowseSnapshot()
  initAll().then(() => {
    const qNum = Number(route.query.q || 0)
    if (qNum) { initialPositionSettled = true; scrollToQById(qNum) }
    else runInitialBrowseRestore()
  })
})
function scrollToQById(qid: number) {
  const target = entries.value.find(e => Number(e.id) === Number(qid))
  if (target) { mainTab.value = 'paper'; setTimeout(() => scrollToQ(target), 200) }
}
onMounted(async () => {
  initialPositionSettled = false
  initialSnapshot = readBrowseSnapshot()
  await initAll()
  const qNum = Number(route.query.q || 0)
  if (qNum) { initialPositionSettled = true; scrollToQById(qNum) }
  else runInitialBrowseRestore()
  window.addEventListener('scroll', onScrollSpy, { passive: true, capture: true })
  window.addEventListener('wheel', onUserScrollIntent, { passive: true, capture: true })
  window.addEventListener('touchstart', onUserScrollIntent, { passive: true, capture: true })
  window.addEventListener('keydown', onUserScrollIntent, { passive: true, capture: true })
  window.addEventListener('pagehide', onPageHide)
  recoverRunningBatch().catch(() => {})
  checkSingleAiRuns().catch(() => {})
})
onBeforeUnmount(() => {
  saveBrowseSnapshot(true)
  cancelPendingRestore()
  window.removeEventListener('scroll', onScrollSpy, { capture: true })
  window.removeEventListener('wheel', onUserScrollIntent, { capture: true } as any)
  window.removeEventListener('touchstart', onUserScrollIntent, { capture: true } as any)
  window.removeEventListener('keydown', onUserScrollIntent, { capture: true } as any)
  window.removeEventListener('pagehide', onPageHide)
  if (cardsRealignTimer) { clearTimeout(cardsRealignTimer); cardsRealignTimer = null }
  if (qsStickyRO) { qsStickyRO.disconnect(); qsStickyRO = null }
  if (qsCardsRO) { qsCardsRO.disconnect(); qsCardsRO = null }
  if (spyRefreshTimer) { clearTimeout(spyRefreshTimer); spyRefreshTimer = null }
  if (scrollRaf) cancelAnimationFrame(scrollRaf)
  if (batchPollTimer) { clearTimeout(batchPollTimer); batchPollTimer = null }
  if (aiRunMonitorTimer) { clearTimeout(aiRunMonitorTimer); aiRunMonitorTimer = null }
  if (tutorBusyDebounce) { clearTimeout(tutorBusyDebounce); tutorBusyDebounce = null }
  if (saveTimer) { clearTimeout(saveTimer); saveTimer = null }
  aiGradeCancelled = true
  // 离开页面前尽力保存尚未落库的草稿
  for (const b of pendingAns.values()) sessionApi.saveAnswers(b.sessionId, [{ questionId: b.questionId, userAnswer: b.userAnswer }]).catch(() => {})
})
</script>

<template>
  <div class="qs-root" :class="{ 'qs-compact': viewRenderCfg.density === 'compact' }" :style="{ '--qs-sticky-h': qsStickyH + 'px', '--qs-card-anchor': qsCardAnchor + 'px' }">
    <NSpin :show="loading || sessionSwitching">
      <div v-if="loadError && !viewObj" class="paper-card" style="padding:32px">
        <AppEmpty :description="loadError">
          <template #extra><NButton type="primary" @click="initAll">重新加载</NButton></template>
        </AppEmpty>
      </div>
      <template v-else-if="viewObj">
        <div class="paper-card qs-head">
          <div class="qs-head-top">
            <div style="min-width:0">
              <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap">
                <h3 class="qs-title">{{ viewTitle }}</h3>
                <NTag size="small" type="info" :bordered="false">研习卷</NTag>
                <NTag size="small" :type="headStatusType" :bordered="false">{{ headStatusText }}</NTag>
              </div>
              <div class="muted-sm" style="margin-top:5px">
                共 {{ totalQ }} 题 · 满分 {{ batchMaxScore }} 分 · 点击选项或输入答案即作答并自动保存，判错自动入错题库
              </div>
            </div>
            <div class="qs-head-ops">
              <NSelect
                v-if="sessionList.length"
                size="small" style="width:238px"
                :value="activeSessionId"
                :options="sessionOptions"
                :node-props="sessionOptionNodeProps"
                placeholder="选择作答批次"
                @update:value="onSelectBatch"
              />
              <NButtonGroup v-if="canWriteBatch">
                <NButton size="small" type="primary" :loading="gradingAll" :disabled="gradingAll" title="为当前批次已作答但尚未判分的所有题判卷（复用单题判分方法）" @click="runBatchGrading('ungraded')">
                  {{ gradingAll ? '判卷中…' : `判卷${ungradedAnsweredCount ? `（待判 ${ungradedAnsweredCount}）` : ''}` }}
                </NButton>
                <NDropdown trigger="click" placement="bottom-end" :options="gradeMenuOptions" @select="onGradeMenuSelect">
                  <NButton size="small" type="primary" title="选择判卷范围" aria-label="选择判卷范围">
                    <template #icon><AppIcon name="ChevronDown" :size="14" /></template>
                  </NButton>
                </NDropdown>
              </NButtonGroup>
              <NButton v-if="activeSessionId && !isSealedCurrent" size="small" type="warning" secondary @click="sealSessionById(Number(activeSessionId))">{{ activeSessionIsUnsealedFirst ? '封存首刷' : '封存本轮研习' }}</NButton>
              <NButton v-if="!canWriteBatch" size="small" type="primary" :loading="batchActionLoading" title="开启下一轮研习（需先封存当前轮次）" @click="startStudyBatch(true)">开启研习重刷</NButton>
              <NDropdown trigger="click" placement="bottom-end" :options="moreMenuOptions" @select="onMoreSelect">
                <NButton size="small" quaternary>
                  <template #icon><AppIcon name="MoreHorizontal" :size="15" /></template>更多
                </NButton>
              </NDropdown>
            </div>
          </div>

          <div class="qs-nav-bar">
            <SegmentedSlider :model-value="mainTab" :items="mainTabItems" @update:model-value="onMainTabChange" />
            <div v-if="viewRenderCfg.showStats" class="qs-inline-stats">
              <span>已答 <b>{{ answeredCount }}</b>/{{ totalQ }}</span>
              <span>已判 <b>{{ gradedCount }}</b>/{{ totalQ }}</span>
              <span>得分 <b class="qs-score-num">{{ earnedScore }}</b>/{{ batchMaxScore }}</span>
              <span v-if="statCounts.right || statCounts.part || statCounts.wrong" class="qs-inline-split">
                <span class="qs-c-ok">对 {{ statCounts.right }}</span> · <span class="qs-c-warn">部 {{ statCounts.part }}</span> · <span class="qs-c-bad">错 {{ statCounts.wrong }}</span>
              </span>
            </div>
            <div v-if="aiGradeState" style="display:flex; align-items:center; gap:8px; flex:1; min-width:200px">
              <NProgress type="line" size="small" style="max-width:150px" :percentage="Math.round((aiGradeState.done / Math.max(1, aiGradeState.total)) * 100)" :show-indicator="false" />
              <span class="muted-sm" style="white-space:nowrap">判卷 {{ aiGradeState.done }}/{{ aiGradeState.total }}<template v-if="currentGradingLabels.length"> · 正在判第 {{ currentGradingLabels.join('、') }} 题</template></span>
              <NButton v-if="aiGradeState.total > 1" size="tiny" quaternary title="停止后续待判题目（正在判的本题会判完）" @click="aiGradeCancelled = true">停</NButton>
            </div>
          </div>
        </div>

        <NAlert v-if="batchGen.running || (batchGen.done > 0 && batchGen.done < batchGen.total)" type="info" :bordered="false" style="margin-bottom:12px">
          <div style="display:flex; align-items:center; gap:12px">
            <span>AI 批量解析中：{{ batchGen.done }}/{{ batchGen.total }}<template v-if="batchAiGenIds.length"> · 正在生成第 {{ batchAiGenIds.map(id => qLabel(id)).join('、') }} 题</template></span>
            <NProgress type="line" style="flex:1" :percentage="batchGen.total ? Math.round(batchGen.done / batchGen.total * 100) : 0" :show-indicator="false" />
            <NButton size="tiny" quaternary @click="stopBatch">停止</NButton>
          </div>
        </NAlert>

        <div ref="qsStickyRef" class="qs-sticky">
          <div class="paper-card qs-filter">
            <div v-if="mainTab === 'paper' && viewRenderCfg.showFilters" class="qs-pills">
              <button
                v-for="t in filterTabs" :key="t.key" type="button" class="qs-pill"
                :class="{ on: filterKey === t.key }"
                :title="t.key === 'wrongAll' ? '来自用户全局错题库（跨试卷共享）：筛选当前视图题单中属于全局错题库的题' : undefined"
                @click="filterKey = t.key as any"
              >
                {{ t.label }} {{ t.count }}
              </button>
              <NButton v-if="!isBlindFirstBrush" size="tiny" quaternary type="primary" @click="goGlobalPool">全部错题池（{{ poolTotalCount }}）→</NButton>
            </div>
            <div v-else-if="mainTab !== 'paper'" class="muted-sm" style="font-weight:600; padding:0 4px">
              {{ mainTab === 'drill' ? '错题复现' : '批次与报告' }}
            </div>
            <div style="display:flex; align-items:center; gap:6px; flex-wrap:wrap">
              <template v-if="mainTab === 'paper'">
                <NInput v-model:value="kw" size="small" clearable placeholder="搜索题号 / 题干" style="width:180px" />
                <NButton size="tiny" quaternary @click="setExpandAll(true)">全展开</NButton>
                <NButton size="tiny" quaternary @click="setExpandAll(false)">全收起</NButton>
                <NButton v-if="canWriteContent && !isBlindFirstBrush" size="tiny" quaternary :loading="batchGen.running" :disabled="batchGen.running" title="一键为本视图未生成 AI 解析的题目生成精讲；正在生成的题号会在答题卡发出紫色光效" @click="generateAllAi">{{ batchGen.running ? 'AI 解析中…' : 'AI 解析' }}</NButton>
                <NButton size="tiny" quaternary class="mobile-sheet-btn" @click="showSheetMobile = true">答题卡</NButton>
              </template>
              <span v-if="viewRenderCfg.showStats" class="qs-sticky-stats" :title="`已答 ${answeredCount}/${totalQ} · 已判 ${gradedCount}/${totalQ} · 得分 ${earnedScore}/${batchMaxScore}`">
                已判 <b>{{ gradedCount }}</b>/{{ totalQ }} · 得分 <b class="qs-score-num">{{ earnedScore }}</b>/{{ batchMaxScore }}
              </span>
              <span v-if="aiGradeState" class="qs-sticky-stats" style="display:inline-flex; align-items:center; gap:6px">
                <NProgress type="line" size="small" style="width:64px" :percentage="Math.round((aiGradeState.done / Math.max(1, aiGradeState.total)) * 100)" :show-indicator="false" />
                判卷 {{ aiGradeState.done }}/{{ aiGradeState.total }}
              </span>
              <NPopover :show="headOpsPopShow" trigger="click" placement="bottom-end" style="width:auto; max-width:calc(100vw - 24px)" @update:show="headOpsPopShow = $event">
                <template #trigger>
                  <NButton size="small" type="primary" secondary title="展开批次切换、页签切换与判卷/封存操作（完整卷头已向上滚动让位，此处随时可用）">
                    批次与操作 <AppIcon name="ChevronDown" :size="13" style="margin-left:4px" />
                  </NButton>
                </template>
                <div class="qs-head-pop">
                  <div class="qs-head-pop-head">
                    <span class="qs-head-pop-title" :title="viewTitle">{{ viewTitle }}</span>
                    <NTag size="small" :type="headStatusType" :bordered="false" style="flex-shrink:0">{{ headStatusText }}</NTag>
                  </div>
                  <div v-if="viewRenderCfg.showStats" class="qs-inline-stats">
                    <span>已答 <b>{{ answeredCount }}</b>/{{ totalQ }}</span>
                    <span>已判 <b>{{ gradedCount }}</b>/{{ totalQ }}</span>
                    <span>得分 <b class="qs-score-num">{{ earnedScore }}</b>/{{ batchMaxScore }}</span>
                    <span v-if="statCounts.right || statCounts.part || statCounts.wrong" class="qs-inline-split">
                      <span class="qs-c-ok">对 {{ statCounts.right }}</span> · <span class="qs-c-warn">部 {{ statCounts.part }}</span> · <span class="qs-c-bad">错 {{ statCounts.wrong }}</span>
                    </span>
                  </div>
                  <NSelect
                    v-if="sessionList.length"
                    size="small" style="width:100%"
                    :value="activeSessionId"
                    :options="sessionOptions"
                    :node-props="sessionOptionNodeProps"
                    placeholder="选择作答批次"
                    @update:value="onPopSelectBatch"
                  />
                  <SegmentedSlider block :model-value="mainTab" :items="popMainTabItems" @update:model-value="onPopMainTab" />
                  <div class="qs-head-pop-btns">
                    <NButtonGroup v-if="canWriteBatch">
                      <NButton size="small" type="primary" :loading="gradingAll" :disabled="gradingAll" @click="headOpsPopShow = false; runBatchGrading('ungraded')">
                        {{ gradingAll ? '判卷中…' : `判卷${ungradedAnsweredCount ? `（待判 ${ungradedAnsweredCount}）` : ''}` }}
                      </NButton>
                      <NDropdown trigger="click" placement="bottom-end" :options="gradeMenuOptions" @select="onGradeMenuSelect">
                        <NButton size="small" type="primary" title="选择判卷范围" aria-label="选择判卷范围">
                          <template #icon><AppIcon name="ChevronDown" :size="14" /></template>
                        </NButton>
                      </NDropdown>
                    </NButtonGroup>
                    <NButton v-if="activeSessionId && !isSealedCurrent" size="small" type="warning" secondary @click="headOpsPopShow = false; sealSessionById(Number(activeSessionId))">{{ activeSessionIsUnsealedFirst ? '封存首刷' : '封存本轮研习' }}</NButton>
                    <NButton v-if="!canWriteBatch" size="small" type="primary" :loading="batchActionLoading" title="开启下一轮研习（需先封存当前轮次）" @click="headOpsPopShow = false; startStudyBatch(true)">开启研习重刷</NButton>
                    <NDropdown trigger="click" placement="bottom-end" :options="moreMenuOptions" @select="onMoreSelect">
                      <NButton size="small" quaternary>更多</NButton>
                    </NDropdown>
                    <NButton size="small" quaternary type="primary" title="平滑滚动回页面顶部的完整试卷面板" @click="scrollToFullHead">回到完整卷头</NButton>
                  </div>
                </div>
              </NPopover>
            </div>
          </div>
        </div>

        <div v-if="mainTab === 'paper'">
          <div class="qs-grid" :class="{ 'qs-sheet-collapsed': sheetMode === 'collapsed' }">
            <aside
              class="qs-sheet-slot"
              :class="{ 'is-collapsed': sheetMode === 'collapsed', 'is-hover-open': sheetMode === 'collapsed' && sheetHover }"
              @mouseenter="onSheetEnter"
              @mouseleave="onSheetLeave"
            >
              <!-- 固定展开：常驻吸附在左侧，鼠标移开不收起 -->
              <div v-if="sheetMode === 'pinned'" class="paper-card qs-sheet">
                <div class="qs-sheet-head">
                  <div class="qs-sheet-title">
                    <b>答题卡</b>
                    <span class="muted-sm">当前批次</span>
                  </div>
                  <div class="qs-sheet-ops">
                    <NButton size="tiny" quaternary circle type="primary" title="已固定展开（点击取消固定，改为悬停展开）" @click="setSheetMode('collapsed')">
                      <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 17v5"/><path d="M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z"/></svg>
                    </NButton>
                    <NButton size="tiny" quaternary circle title="折叠答题卡（收成左侧把手，鼠标经过自动展开）" @click="setSheetMode('collapsed')">
                      <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m11 17-5-5 5-5"/><path d="m18 17-5-5 5-5"/></svg>
                    </NButton>
                  </div>
                </div>
                      <div class="qs-vs-grid">
                  <button
                    v-for="(q, idx) in entries" :key="q.id" type="button"
                    class="qs-vs-cell" :class="[sheetCls(q), { cur: activeAnchorId === q.id }]"
                    :title="sheetTip(q, idx)"
                    @click="scrollToQ(q)"
                  >{{ sheetLabel(q, idx) }}</button>
                </div>
                <div class="qs-legend muted-sm">
                  <span><i class="lg s-right"></i>对</span>
                  <span><i class="lg s-wrong"></i>错</span>
                  <span><i class="lg s-answered"></i>已答</span>
                  <span><i class="lg s-blank"></i>未答</span>
                  <span v-if="gradingIds.size" class="lg-live"><i class="lg lg-grading"></i>判卷中</span>
                  <span v-if="activeAiGenIds.size" class="lg-live"><i class="lg lg-ai-gen"></i>AI解析中</span>
                  <span v-if="batchAiQueueIds.length" class="lg-live"><i class="lg lg-ai-que"></i>待解析</span>
                </div>
              </div>

              <!-- 折叠态：窄把手常驻在左缘，鼠标经过自动悬浮展开完整答题卡 -->
              <template v-else>
                <div
                  class="paper-card qs-sheet-handle"
                  :class="{ active: sheetHover }"
                  title="答题卡（鼠标经过展开；点击固定展开）"
                  @click="setSheetMode('pinned')"
                >
                  <span class="qs-handle-icon"><svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m9 17 5-5-5-5"/><path d="m16 17 5-5-5-5"/></svg></span>
                  <span class="qs-handle-text">答题卡</span>
                  <span class="qs-handle-progress">{{ sheetProgressText }}</span>
                  <span class="qs-handle-pin"><svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 17v5"/><path d="M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z"/></svg></span>
                </div>

                <div v-show="sheetHover" class="paper-card qs-sheet qs-sheet-pop" @click.stop @mouseenter="onSheetEnter" @mouseleave="onSheetLeave">
                  <div class="qs-sheet-head">
                    <div class="qs-sheet-title">
                      <b>答题卡</b>
                      <span class="muted-sm">{{ sheetProgressText }}</span>
                    </div>
                    <div class="qs-sheet-ops">
                      <NButton size="tiny" quaternary circle type="primary" title="固定展开答题卡（固定后鼠标移开不收起）" @click="setSheetMode('pinned')">
                        <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 17v5"/><path d="M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z"/></svg>
                      </NButton>
                      <NButton size="tiny" quaternary circle title="立即收起为左侧把手" @click="sheetHover = false">
                        <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m11 17-5-5 5-5"/><path d="m18 17-5-5 5-5"/></svg>
                      </NButton>
                    </div>
                  </div>
                        <div class="qs-vs-grid">
                    <button
                      v-for="(q, idx) in entries" :key="q.id" type="button"
                      class="qs-vs-cell" :class="[sheetCls(q), { cur: activeAnchorId === q.id }]"
                      :title="sheetTip(q, idx)"
                      @click="scrollToQ(q)"
                    >{{ sheetLabel(q, idx) }}</button>
                  </div>
                  <div class="qs-legend muted-sm">
                    <span><i class="lg s-right"></i>对</span>
                    <span><i class="lg s-wrong"></i>错</span>
                    <span><i class="lg s-answered"></i>已答</span>
                    <span><i class="lg s-blank"></i>未答</span>
                    <span v-if="gradingIds.size" class="lg-live"><i class="lg lg-grading"></i>判卷中</span>
                    <span v-if="activeAiGenIds.size" class="lg-live"><i class="lg lg-ai-gen"></i>AI解析中</span>
                    <span v-if="batchAiQueueIds.length" class="lg-live"><i class="lg lg-ai-que"></i>待解析</span>
                  </div>
                </div>
              </template>
            </aside>

            <div style="min-width:0">
              <AppEmpty v-if="!entries.length" class="paper-card" style="padding:36px" description="当前视图题单暂无题目">
                <template #extra>
                  <NButton v-if="canManageView" size="small" type="primary" @click="showItemsDrawer = true">管理视图题单</NButton>
                </template>
              </AppEmpty>
              <div v-else-if="!pagedCards.length" class="paper-card" style="padding:28px">
                <AppEmpty size="small" description="当前筛选条件下没有题目" />
              </div>
              <div v-else ref="qsCardsRef" class="qs-cards" :class="['cols-' + viewRenderCfg.questionColumns]">
                <ArchiveQuestionCard
                  v-for="(q, i) in pagedCards" :key="`${viewId}-${q.id}-${activeSessionId || 'none'}`"
                  :item="cardEntryFor(q)"
                  :detail="inodeCache[q.id] || null"
                  :loading-detail="!!inodeLoading[q.id]"
                  :seq="q.seq || q.seqNo || ((cardPage - 1) * cardPageSize + i + 1)"
                  :expanded="!!expandedMap[q.id]"
                  :timer-active="activeTimerQid === Number(q.id)"
                  :view-id="viewId"
                  :initial-tab="deepLinkTab"
                  :readonly-snapshot="isSealedCurrent"
                  :hide-answer="isBlindFirstBrush"
                  :session-item="sessionItemByQid.get(Number(q.id)) || null"
                  :session-id="activeSessionId"
                  :can-write-batch="canWriteBatch"
                  :answer-draft="draftOf(Number(q.id))"
                  :answer-dirty="modifiedIds.has(Number(q.id))"
                  :grading-item="gradingIds.has(Number(q.id))"
                  :ai-generating="activeAiGenIds.has(Number(q.id))"
                  @toggle="toggleCard(q)"
                  @need-inode="ensureInode(q.id)"
                  @reload-inode="onReloadInode(q.id)"
                  @note-saved="onNoteSaved"
                  @patch-entry="(p) => patchEntry(q.id, p)"
                  @tick-time="(s) => onTickTime(q.id, s)"
                  @activate-timer="activateCard(q.id)"
                  @open-detail="openDetail"
                  @directory-dirty="onCardDirectoryDirty"
                  @answer-change="(v) => onAnswerChange(Number(q.id), v)"
                  @grade-item="(useAi) => gradeSingle(Number(q.id), useAi)"
                  @tutor-busy-change="onTutorBusyChange"
                />
              </div>
              <div v-if="filteredItems.length > cardPageSize" style="display:flex; justify-content:center; margin:12px 0 24px">
                <NPagination :page="cardPage" :page-size="cardPageSize" :item-count="filteredItems.length" @update:page="onCardPageChange" />
              </div>
            </div>
          </div>
        </div>

        <div v-if="visitedDrill" v-show="mainTab === 'drill'" class="qs-practice">
          <DrillRoundPanel
            v-if="mainTab === 'drill' && hasSealedFirst"
            :key="'view-drill-' + viewId + '-' + drillViewSubject"
            source-type="VIEW"
            :source-id="Number(viewId)"
            :subject="drillViewSubject"
            :show-source-bar="false"
          />
          <div v-else class="paper-card" style="padding:24px">
            <AppEmpty size="small" description="首刷未封存：请先完成并封存本卷首刷，再开启本卷错题复现">
              <template #extra><NButton size="small" type="primary" @click="mainTab = 'paper'">返回作答研习</NButton></template>
            </AppEmpty>
          </div>
        </div>

        <div v-if="mainTab === 'batches'" class="batches-wrap">
          <div class="paper-card" style="padding:18px">
            <div style="display:flex; justify-content:space-between; align-items:center; flex-wrap:wrap; gap:8px; margin-bottom:12px">
              <div>
                <b>作答批次（{{ sessionList.length }}）</b>
                <div class="muted-sm">首刷与研习批次封存后永久只读；当前轮次封存后才能开启下一轮研习。</div>
              </div>
              <div style="display:flex; gap:8px; flex-wrap:wrap">
                <NButton v-if="!hasSealedFirst" size="small" secondary type="warning" :loading="batchActionLoading" @click="startOrContinueFirst">进入首刷（一刷）</NButton>
                <NButton size="small" secondary type="primary" :loading="batchActionLoading" @click="startStudyBatch(true)">新建研习批次</NButton>
              </div>
            </div>
            <AppEmpty v-if="!sessionList.length" description="还没有作答批次——回到「作答研习」直接点选答案即自动开启首刷。" />
            <div v-else style="display:flex; flex-direction:column; gap:10px">
              <div v-for="s in sessionList" :key="s.id" class="sess-row" :class="{ current: Number(s.id) === Number(activeSessionId) }">
                <div style="min-width:0; flex:1">
                  <div style="display:flex; align-items:center; gap:6px; flex-wrap:wrap">
                    <b>{{ s.title }}</b>
                    <NTag v-if="Number(s.id) === Number(activeSessionId)" size="tiny" type="primary" :bordered="false">当前批次</NTag>
                    <NTag size="tiny" :bordered="false" :type="s.kind === 'FIRST' ? 'warning' : 'info'">{{ s.kind === 'FIRST' ? '首刷' : '研习' }}</NTag>
                    <NTag v-if="s.sealed" size="tiny" :bordered="false">🔒 已封存只读</NTag>
                    <NTag v-else size="tiny" :bordered="false" type="success">{{ s.status === 'GRADED' ? '已判卷' : '作答中' }}</NTag>
                  </div>
                  <div class="muted-sm" style="margin-top:4px">
                    得分 {{ s.totalScore ?? 0 }}/{{ s.maxScore ?? 0 }} · 已答 {{ s.answeredCount ?? 0 }}/{{ s.itemCount ?? 0 }} · 已判 {{ s.gradedCount ?? 0 }}/{{ s.itemCount ?? 0 }} · 更新于 {{ String(s.updatedAt || '').slice(0, 16).replace('T', ' ') }}
                  </div>
                </div>
                <div style="display:flex; gap:6px; flex-wrap:wrap">
                  <NButton size="tiny" type="primary" secondary @click="openSessionInPaper(Number(s.id))">{{ s.sealed ? '查看快照' : '继续作答' }}</NButton>
                  <NButton v-if="!s.sealed" size="tiny" type="warning" secondary @click="sealSessionById(Number(s.id))">{{ s.kind === 'FIRST' ? '封存首刷' : '封存本轮' }}</NButton>
                  <NButton size="tiny" quaternary @click="exportSessionPdf(Number(s.id))">导出 PDF</NButton>
                  <NButton v-if="!s.sealed" size="tiny" quaternary type="error" @click="removeSession(s)">删除</NButton>
                </div>
              </div>
            </div>
          </div>

          <div class="paper-card" style="padding:18px; margin-top:12px">
            <div style="display:flex; justify-content:space-between; align-items:center; gap:8px; flex-wrap:wrap; margin-bottom:10px">
              <b>PDF 批改报告归档</b>
              <NButton size="small" secondary :loading="reportGenerating" @click="generateSummaryPdf">生成整卷 PDF 报告</NButton>
            </div>
            <NSpin :show="reportsLoading">
              <AppEmpty v-if="!shownReports.length" size="small" description="暂无批改报告；判卷或导出批次 PDF 后会归档到这里。" />
              <div v-else style="display:flex; flex-direction:column; gap:6px">
                <a v-for="r in shownReports" :key="r.id || r.url" :href="reportHref(r)" target="_blank" rel="noopener" class="report-link">
                  <AppIcon name="FileText" :size="14" />
                  <span style="flex:1; min-width:0; overflow:hidden; text-overflow:ellipsis; white-space:nowrap">{{ r.title || r.name || r.fileName || ('报告 #' + r.id) }}</span>
                  <span class="muted-sm">{{ String(r.createdAt || r.created_at || '').slice(0, 16).replace('T', ' ') }}</span>
                </a>
              </div>
            </NSpin>
          </div>
        </div>

        <NDrawer v-model:show="showSheetMobile" placement="left" style="width:300px; max-width:calc(100vw - 90px)">
          <NDrawerContent title="答题卡导航" closable>
            <div class="qs-vs-grid"><button v-for="(q, idx) in filteredItems" :key="q.id" class="qs-vs-cell" :class="sheetCls(q)" :title="sheetTip(q, idx)" @click="showSheetMobile = false; scrollToQ(q)">{{ sheetLabel(q, idx) }}</button></div>
          </NDrawerContent>
        </NDrawer>
      </template>
    </NSpin>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" @changed="refreshDirectorySoft" />
    <ViewItemsDrawer v-model:show="showItemsDrawer" :view="viewObj" @changed="refreshDirectorySoft(); loadDirectory(); loadWrongPool()" />
    <MountViewToMenuModal v-model:show="mountMenuShow" :preset-view="viewObj" />
    <CopyViewModal v-model:show="copyModalShow" :source-view="viewObj" />
  </div>
</template>

<style scoped>
/* 轻量筛选与批次操作工具条吸顶；完整卷头在文档流中自然滚动让位。高度由 ResizeObserver 写入 --qs-sticky-h 供锚点与答题卡联动 */
.qs-sticky { position: sticky; top: 0; z-index: 60; background: var(--paper-bg); padding: 8px 0 0; margin: -8px 0 12px; }
.qs-sticky .qs-filter { margin-bottom: 0; }
.qs-sticky-stats { font-size: 12px; color: var(--ink-secondary); white-space: nowrap; }
.qs-sticky-stats b { color: var(--ink-primary); }
.qs-head-pop { display: flex; flex-direction: column; gap: 10px; width: min(390px, calc(100vw - 48px)); }
.qs-head-pop-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.qs-head-pop-title { font-weight: 600; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.qs-head-pop-btns { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.qs-head { padding: 16px 20px 12px; margin-bottom: 12px; }
.qs-head-top { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.qs-title { margin: 0; font-size: 19px; line-height: 1.3; }
.qs-head-ops { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.qs-nav-bar { display: flex; align-items: center; justify-content: space-between; gap: 14px; flex-wrap: wrap; margin-top: 12px; padding-top: 10px; border-top: 1px solid var(--border-soft); }
.qs-inline-stats { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; font-size: 12.5px; color: var(--ink-secondary); }
.qs-inline-stats b { color: var(--ink-primary); font-size: 14px; }
.qs-score-num { color: var(--brand) !important; }
.qs-c-ok { color: var(--st-right-text); } .qs-c-warn { color: var(--st-part-text); } .qs-c-bad { color: var(--st-wrong-text); }
.qs-filter { padding: 8px 12px; margin-bottom: 12px; display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; }
.qs-pills { display: flex; gap: 6px; flex-wrap: wrap; }
.qs-pill { border: 1px solid transparent; background: var(--paper-bg-soft); color: var(--ink-secondary); padding: 3px 10px; border-radius: 99px; font-size: 12px; cursor: pointer; }
.qs-pill.on { background: var(--brand); color: var(--on-brand); }
.qs-grid { display: grid; grid-template-columns: 196px minmax(0, 1fr); gap: 14px; align-items: start; }
.qs-grid.qs-sheet-collapsed { grid-template-columns: 38px minmax(0, 1fr); gap: 12px; }
@media (max-width: 1080px) { .qs-grid, .qs-grid.qs-sheet-collapsed { grid-template-columns: minmax(0, 1fr); } .qs-sheet-slot { display: none; } .mobile-sheet-btn { display: inline-flex !important; } }
.mobile-sheet-btn { display: none; }
.qs-sheet-slot { position: sticky; top: calc(var(--qs-sticky-h, 0px) + 12px); max-height: calc(100vh - var(--qs-sticky-h, 0px) - 80px); z-index: 20; }
.qs-sheet-slot.is-hover-open { z-index: 70; }
.qs-sheet { max-height: calc(100vh - var(--qs-sticky-h, 0px) - 80px); overflow-y: auto; padding: 10px; }
.qs-sheet-head { display: flex; justify-content: space-between; align-items: center; gap: 4px; margin-bottom: 8px; font-size: 12.5px; }
.qs-sheet-title { display: flex; align-items: center; gap: 6px; min-width: 0; white-space: nowrap; }
.qs-sheet-title b { color: var(--ink-primary); }
.qs-sheet-ops { display: flex; align-items: center; gap: 2px; }
.qs-sheet-handle {
  width: 38px; min-height: 142px; padding: 9px 0; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 8px;
  cursor: pointer; user-select: none; color: var(--ink-secondary); transition: border-color .15s, background .15s, color .15s;
}
.qs-sheet-handle:hover, .qs-sheet-handle.active { border-color: var(--brand-border); background: var(--brand-soft); color: var(--brand); }
.qs-handle-icon { display: inline-flex; }
.qs-handle-text { writing-mode: vertical-rl; letter-spacing: 3px; font-size: 12px; font-weight: 600; color: inherit; }
.qs-handle-progress { font-size: 10px; color: var(--ink-muted, var(--ink-secondary)); white-space: nowrap; }
.qs-handle-pin { display: inline-flex; opacity: .65; }
.qs-sheet-pop {
  position: absolute; left: 0; top: 0; width: 210px; z-index: 5;
  box-shadow: 0 14px 36px rgba(0, 0, 0, .32); border-color: var(--brand-border);
  animation: qsSheetPopIn .15s ease-out;
}
@keyframes qsSheetPopIn { from { opacity: 0; transform: translateX(-6px); } to { opacity: 1; transform: translateX(0); } }
.qs-vs-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 5px; }
.qs-vs-cell { height: 28px; border: 1px solid var(--border-soft); border-radius: 6px; font-size: 11.5px; font-weight: 600; cursor: pointer; background: var(--paper-bg-soft); color: var(--ink-secondary); padding: 0; }
.qs-vs-cell.s-answered { background: var(--st-mine-bg); color: var(--st-mine-text); border-color: var(--st-mine-border, var(--brand)); }
.qs-vs-cell { position: relative; transition: box-shadow .25s ease, border-color .25s ease; }
.qs-vs-cell.s-right { background: var(--st-right-bg); color: var(--st-right-text); border-color: var(--st-right-border); }
.qs-vs-cell.s-part { background: var(--st-part-bg); color: var(--st-part-text); border-color: var(--st-part-border); }
.qs-vs-cell.s-wrong { background: var(--st-wrong-bg); color: var(--st-wrong-text); border-color: var(--st-wrong-border); }
.qs-vs-cell.cur { outline: 2px solid var(--brand); outline-offset: 1px; }
.qs-vs-cell.is-grading { border-color: rgba(20,184,166,.85); animation: qsGradeGlow 1.5s ease-in-out infinite; }
.qs-vs-cell.is-ai-gen { border-color: rgba(139,92,246,.85); animation: qsAiGenGlow 1.7s ease-in-out infinite; }
.qs-vs-cell.is-ai-queued { border-style: dashed; border-color: rgba(139,92,246,.55); }
@keyframes qsGradeGlow {
  0%, 100% { box-shadow: 0 0 0 1px rgba(20,184,166,.4), 0 0 5px rgba(20,184,166,.25); }
  50% { box-shadow: 0 0 0 3px rgba(20,184,166,.7), 0 0 14px rgba(20,184,166,.65); }
}
@keyframes qsAiGenGlow {
  0%, 100% { box-shadow: 0 0 0 1px rgba(139,92,246,.4), 0 0 5px rgba(139,92,246,.25); }
  50% { box-shadow: 0 0 0 3px rgba(139,92,246,.7), 0 0 14px rgba(139,92,246,.6); }
}
.qs-legend .lg-live { font-weight: 600; }
.lg.lg-grading { background: rgba(20,184,166,.18); border-color: #14b8a6; box-shadow: 0 0 5px rgba(20,184,166,.5); }
.lg.lg-ai-gen { background: rgba(139,92,246,.15); border-color: #8b5cf6; box-shadow: 0 0 5px rgba(139,92,246,.45); }
.lg.lg-ai-que { background: transparent; border: 1px dashed rgba(139,92,246,.65); }
.qs-legend { display: flex; flex-wrap: wrap; gap: 8px; font-size: 11px; margin-top: 10px; align-items: center; }
.qs-legend .lg { display: inline-block; width: 9px; height: 9px; border-radius: 3px; margin-right: 3px; vertical-align: -1px; border: 1px solid var(--border-soft); }
.lg.s-right { background: var(--st-right-bg); border-color: var(--st-right-border); }
.lg.s-wrong { background: var(--st-wrong-bg); border-color: var(--st-wrong-border); }
.lg.s-answered { background: var(--st-mine-bg); border-color: var(--st-mine-border, var(--brand)); }
.lg.s-blank { background: var(--paper-bg-soft); }
.sess-row { display: flex; justify-content: space-between; align-items: center; gap: 12px; padding: 11px 14px; border: 1px solid var(--border-soft); border-radius: 10px; flex-wrap: wrap; }
.sess-row.current { border-color: var(--brand); background: rgba(46,120,102,.04); }
.report-link { display: flex; align-items: center; gap: 8px; padding: 7px 10px; border-radius: 8px; background: var(--paper-bg); text-decoration: none; color: inherit; font-size: 12.5px; }
.report-link:hover { background: var(--brand-soft); }
.qs-cards.cols-1 { display: block; }
.qs-cards.cols-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); column-gap: 12px; align-items: stretch; }
/* 双列并排时同一行两张题卡等高：卡片根节点（子组件根元素带父级 scope id）拉满网格单元并纵向 flex，
   经 .aq-body 把剩余高度传给 .aq-split，使两卡边框与分栏线对齐 */
.qs-cards.cols-2 .aq-card { height: 100%; display: flex; flex-direction: column; }
.qs-cards.cols-2 :deep(.aq-body) { flex: 1 1 auto; min-height: 0; display: flex; flex-direction: column; }
.qs-cards.cols-2 :deep(.aq-split) { flex: 1 1 auto; min-height: 0; }
@media (max-width: 1520px) { .qs-cards.cols-2 { grid-template-columns: minmax(0, 1fr); } }
/* 两列卡片较窄时上下排布题干与模块面板，避免左右栏挤压出现横向滚动条；堆叠态不套用侧并排的列最小高度基线 */
@media (min-width: 1520px) {
  .qs-cards.cols-2 :deep(.aq-split) { grid-template-columns: minmax(0, 1fr); --aq-col-min: 0px; }
  .qs-cards.cols-2 :deep(.aq-stem-col) { border-right: none; border-bottom: 1px dashed var(--border-soft); }
  .qs-cards.cols-2 :deep(.aq-stem-col), .qs-cards.cols-2 :deep(.aq-mod-col) { height: auto; max-height: var(--aq-col-h); }
}
.qs-compact .qs-head { padding-top: 12px; }
.qs-compact .qs-filter { padding: 6px 12px; margin-bottom: 8px; }
.qs-compact :deep(.aq-card) { margin-bottom: 8px; }
</style>
