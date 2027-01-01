<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  NButton, NCheckbox, NDrawer, NDrawerContent, NEmpty, NImage, NImageGroup, NInput, NProgress,
  NSelect, NSpace, NSpin, NTag, useDialog, useMessage,
} from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import SubjectLabel from '@/components/SubjectLabel.vue'
import { drillRoundApi, questionApi, studyApi } from '@/api'
import ArchiveQuestionCard from '@/components/ArchiveQuestionCard.vue'
import AppEmpty from '@/components/AppEmpty.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import MarkdownView from '@/components/MarkdownView.vue'
import { subjectLabel } from '@/utils/subjectScope'
import { ATTEMPT_SOURCES, attemptSourceLabelOf, attemptSourceTagType } from '@/utils/attemptSource'

/**
 * 错题复现统一面板（全局一题一份四态，布局参考旧版复现视图）：
 * - 四态唯一颜色含义：未复现（灰）/ 对（绿）/ 错（红）/ 跳过（琥珀），标签文字只出「未复现/对/错/跳过」
 * - 提交即锁档：作答原文只读；「重新作答」只暂时清空作答框（draft_active=1 重答草稿态），提交前四态不变，提交后才写入新存档并更新四态；「取消重答」只丢弃未提交草稿
 * - 跳过：只对未复现题开放，是「先放一放」不是作答——不写作答历史、不计入已复现进度；「撤回跳过」一律回到「未复现」继续作答，不复活旧判分
 * - 选题重刷（批量）：只针对已复现（对/错/跳过）的题，显式重置为「未复现」；未复现题不可勾选；历史作答完整保留
 * - 进入落点：首个「未复现」题；筛选/列表为空时不再跳转
 * - 作答历史：首刷与复现合并一份流水（抽屉与题卡「历史」页签同源）
 * - 批次/轮次概念已取消；复现来源固定为错题池（研习卷复现走 VIEW 来源），来源维度收进筛选器（章节/标签/来源题库/题型/关键词/收藏）
 */
const props = withDefaults(defineProps<{
  subject?: string
  sourceType?: 'POOL' | 'VIEW' | 'BANK'
  sourceId?: number | null
  showSourceBar?: boolean
}>(), {
  subject: '',
  sourceType: 'POOL',
  sourceId: null,
  showSourceBar: false,
})

const router = useRouter()
const message = useMessage()
const dialog = useDialog()

const resolvedSubject = ref('')
const candidatesInfo = ref<any | null>(null)
const items = ref<any[]>([])
const loadingItems = ref(false)
const booting = ref(false)
const exporting = ref(false)
const lastPdfUrl = ref('')
const hasSealedFirst = ref(true)
const lockReason = ref('')
const sourceLabel = ref('')
let loadSeq = 0

const drafts = reactive<Record<number, string>>({})
const gradingMap = reactive<Record<number, boolean>>({})
const suppressedMap = reactive<Record<number, boolean>>({})
const poolUpdating = reactive<Record<number, boolean>>({})
const inodeCache = reactive<Record<number, any>>({})
const inodeLoading = reactive<Record<number, boolean>>({})
const inodePromises = new Map<number, Promise<any>>()
const draftTimers: Record<number, ReturnType<typeof setTimeout>> = {}

const currentQid = ref<number | null>(null)
const stateFilter = ref<'ALL' | 'UNSEEN' | 'OK' | 'WRONG' | 'SKIP'>('ALL')
const typeFilter = ref<'ALL' | 'choice' | 'fill' | 'other'>('ALL')
const kw = ref('')
// 筛选器扩展维度：章节 / 标签 / 来源题库 / 仅收藏
const chapterFilter = ref<any>(null)
const tagFilter = ref<any>(null)
const bankFilter = ref<any>(null)
const starOnly = ref(false)

// 选题重刷（仅已复现题可选，选中后状态直接改为未复现）
const picking = ref(false)
const selectedMap = reactive<Record<number, boolean>>({})
const batchLoading = ref(false)

// 作答历史抽屉（首刷 + 复现共用）
const historyVisible = ref(false)
const historyLoading = ref(false)
const historyQid = ref<number | null>(null)
const historyList = ref<any[]>([])
const historySourceFilter = ref<'ALL' | 'DRILL' | 'FIRST' | 'STUDY' | 'REDO'>('ALL')
// 作答历史来源页签：带各类计数
const historySourceItems = computed(() => [
  { value: 'ALL' as const, label: `全部（${historyList.value.length}）` },
  { value: 'FIRST' as const, label: `首刷（${historyFirstCount.value}）` },
  { value: 'STUDY' as const, label: `研习（${historyStudyCount.value}）` },
  { value: 'REDO' as const, label: `重刷（${historyRedoCount.value}）` },
  { value: 'DRILL' as const, label: `复现（${historyDrillCount.value}）` },
])

const detailDrawerShow = ref(false)
const detailDrawerQid = ref<number | null>(null)

// 复现来源固定由路由/入口决定（错题池或研习卷），不再在页内切换「指定题库错题」；
// 想限定某个题库的错题，直接在右侧筛选器的「来源题库」里选即可
const effSourceType = computed<'POOL' | 'VIEW'>(() => (props.sourceType === 'VIEW' ? 'VIEW' : 'POOL'))
const effSourceId = computed<number | null>(() => (effSourceType.value === 'VIEW' ? (props.sourceId ?? null) : null))
const queueSubject = computed(() => String(props.subject || resolvedSubject.value || '').trim())
const queueSubjectLabel = computed(() => queueSubject.value ? subjectLabel(queueSubject.value) : '待选科目')
const scopeKey = computed(() => `${effSourceType.value}|${effSourceId.value ?? ''}|${queueSubject.value}`)

const STATE_META: Record<string, { label: string; color: string; textColor: string; borderColor: string; cssCls: string }> = {
  UNSEEN: { label: '未复现', color: 'var(--paper-bg-soft)', textColor: 'var(--ink-secondary)', borderColor: 'var(--border-soft)', cssCls: 'sm-unseen' },
  OK: { label: '对', color: 'var(--st-right-bg)', textColor: 'var(--st-right-text)', borderColor: 'var(--st-right-border)', cssCls: 'sm-ok' },
  WRONG: { label: '错', color: 'var(--st-wrong-bg)', textColor: 'var(--st-wrong-text)', borderColor: 'var(--st-wrong-border)', cssCls: 'sm-wrong' },
  SKIP: { label: '跳过', color: 'var(--st-part-bg)', textColor: 'var(--st-part-text)', borderColor: 'var(--st-part-border)', cssCls: 'sm-skip' },
}
function stateMeta(s: string) { return STATE_META[s] || STATE_META.UNSEEN }
function stateTagColor(s: string) {
  const m = stateMeta(s)
  return { color: m.color, textColor: m.textColor, borderColor: m.borderColor }
}
function stateOf(it: any): string { return String(it?.state || it?.drillState || 'UNSEEN').toUpperCase() }
// 未复现：从未提交，天然可写作答（盲答）
function isUnseen(it: any): boolean { return stateOf(it) === 'UNSEEN' }
// 可写作答态（编辑中）：未复现，或已复现题点了「重新作答」处于重答草稿态；此时四态仍保持原值不变
function isEditing(it: any): boolean { return isUnseen(it) || !!it?.draftActive }
// 已复现题的重答草稿态：四态存档仍是原值（对/错/跳过），但界面各处暂时完全按「未复现」呈现
function isDraftReanswer(it: any): boolean { return !isUnseen(it) && !!it?.draftActive }
function displayStateOf(it: any): string { return isDraftReanswer(it) ? 'UNSEEN' : stateOf(it) }

const summary = computed(() => {
  let ok = 0, wrong = 0, skip = 0, unseen = 0
  for (const it of items.value) {
    const st = stateOf(it)
    if (st === 'OK') ok++
    else if (st === 'WRONG') wrong++
    else if (st === 'SKIP') skip++
    else unseen++
  }
  const total = items.value.length
  // 已复现 = 判过对/错；跳过只是「先放一放」，不算已复现
  const handled = ok + wrong
  return { total, ok, wrong, skip, unseen, handled, percent: total ? Math.round(handled / total * 100) : 0 }
})

const qTypeOptions = [
  { label: '全部题型', value: 'ALL' },
  { label: '选择题', value: 'choice' },
  { label: '填空题', value: 'fill' },
  { label: '解答与综合', value: 'other' },
]
function typeGroupOf(it: any): 'choice' | 'fill' | 'other' {
  const qt = String(it.qType || '')
  if (qt === 'choice' || qt === 'multi') return 'choice'
  if (qt === 'fill') return 'fill'
  return 'other'
}
function qTypeShort(it: any): string {
  const g = typeGroupOf(it)
  return g === 'choice' ? (it.qType === 'multi' ? '多选题' : '选择题') : g === 'fill' ? '填空题' : '解答题'
}

const chapterOptions = computed(() => {
  const cnt = new Map<string, number>()
  for (const it of items.value) {
    const c = String(it.chapterName || '').trim()
    if (c) cnt.set(c, (cnt.get(c) || 0) + 1)
  }
  return Array.from(cnt.entries())
    .sort((a, b) => a[0].localeCompare(b[0], 'zh-Hans-CN'))
    .map(([name, n]) => ({ label: `${name}（${n}）`, value: name }))
})
const tagOptions = computed(() => {
  const cnt = new Map<number, { name: string; n: number }>()
  for (const it of items.value) {
    for (const t of (Array.isArray(it.tags) ? it.tags : [])) {
      const id = Number(t?.id)
      if (!Number.isFinite(id)) continue
      const cur = cnt.get(id) || { name: String(t?.name || `标签${id}`), n: 0 }
      cur.n++
      cnt.set(id, cur)
    }
  }
  return Array.from(cnt.entries()).map(([id, v]) => ({ label: `${v.name}（${v.n}）`, value: id }))
})
const bankOptions = computed(() => {
  const cnt = new Map<string, number>()
  for (const it of items.value) {
    for (const b of (Array.isArray(it.bankNames) ? it.bankNames : [])) {
      const name = String(b || '').trim()
      if (name) cnt.set(name, (cnt.get(name) || 0) + 1)
    }
  }
  return Array.from(cnt.entries()).map(([name, n]) => ({ label: `${name}（${n}）`, value: name }))
})

const hasActiveFilter = computed(() => stateFilter.value !== 'ALL' || typeFilter.value !== 'ALL' || !!kw.value.trim()
  || chapterFilter.value !== null || tagFilter.value !== null || bankFilter.value !== null || starOnly.value)

const visibleItems = computed(() => {
  const q = kw.value.trim().toLowerCase()
  return items.value.filter((it) => {
    if (stateFilter.value !== 'ALL' && stateOf(it) !== stateFilter.value) return false
    if (typeFilter.value !== 'ALL' && typeGroupOf(it) !== typeFilter.value) return false
    if (chapterFilter.value !== null && String(it.chapterName || '').trim() !== String(chapterFilter.value)) return false
    if (tagFilter.value !== null && !(Array.isArray(it.tags) && it.tags.some((t: any) => Number(t?.id) === Number(tagFilter.value)))) return false
    if (bankFilter.value !== null && !(Array.isArray(it.bankNames) && it.bankNames.includes(String(bankFilter.value)))) return false
    if (starOnly.value && !it.myMeta?.starred) return false
    if (!q) return true
    const tagStr = Array.isArray(it.tags) ? it.tags.map((t: any) => String(t?.name || '')).join(' ') : ''
    const hay = `${it.qid || ''} ${it.label || ''} ${it.chapterName || ''} ${it.bookName || ''} ${it.stemBrief || ''} ${tagStr} ${it.seqNo || ''}`.toLowerCase()
    return hay.includes(q)
  })
})
const currentItem = computed<any | null>(() => {
  const list = visibleItems.value
  if (!list.length) return null
  return list.find(x => Number(x.id) === Number(currentQid.value)) || list[0]
})
const currentIdx = computed(() => {
  if (!currentItem.value) return -1
  const idx = visibleItems.value.findIndex(x => Number(x.id) === Number(currentItem.value.id))
  return idx >= 0 ? idx : 0
})

// 选题重刷：只有已复现（对/错/跳过）的题可进入重刷集合
const reanswerableItems = computed(() => visibleItems.value.filter(it => !isUnseen(it)))
const allVisibleReproducedChecked = computed(() => {
  const list = reanswerableItems.value
  return list.length > 0 && list.every(x => !!selectedMap[Number(x.id)])
})
const selectedIds = computed(() => {
  const visibleSet = new Set(visibleItems.value.map(x => Number(x.id)))
  return items.value
    .filter(x => selectedMap[Number(x.id)] && !isUnseen(x) && visibleSet.has(Number(x.id)))
    .map(x => Number(x.id))
})

const historyItem = computed(() => items.value.find(x => Number(x.id) === Number(historyQid.value)) || null)
const historySourceOf = (r: any) => attemptSourceLabelOf(r)
const filteredHistoryList = computed(() => historyList.value.filter((r) => {
  if (historySourceFilter.value === 'ALL') return true
  const hit = ATTEMPT_SOURCES.find(s => s.key === historySourceFilter.value)
  return historySourceOf(r) === (hit ? hit.label : '')
}))
const countSource = (label: string) => historyList.value.filter(r => historySourceOf(r) === label).length
const historyDrillCount = computed(() => countSource('复现'))
const historyFirstCount = computed(() => countSource('首刷'))
const historyStudyCount = computed(() => countSource('研习'))
const historyRedoCount = computed(() => countSource('重刷'))

const subjectCandidatesForPicker = computed(() => {
  const list = Array.isArray(candidatesInfo.value?.subjects) ? candidatesInfo.value.subjects : []
  return list.filter((s: any) => Number(s.count) > 0)
})
const needPickSubject = computed(() => !props.subject && !queueSubject.value && subjectCandidatesForPicker.value.length > 1)

function draftOf(it: any): string {
  if (!isEditing(it)) return String(it.userAnswer || '')
  return drafts[it.id] !== undefined ? drafts[it.id] : String(it.draftAnswer || '')
}
function hideAnswerFor(it: any): boolean {
  // 未复现与重答草稿态都走盲答：重答时暂时完全回到未复现外观，不暴露正确答案与旧判卷内容
  return isEditing(it)
}

function sessionItemOf(it: any) {
  const st = stateOf(it)
  const graded = st === 'OK' || st === 'WRONG'
  return {
    questionId: Number(it.id),
    // 已提交的作答原文始终取存档（userAnswer），重答草稿只走 answer-draft，不覆盖已提交原文
    userAnswer: String(it.userAnswer || ''),
    gotScore: graded ? (it.gotScore !== undefined ? it.gotScore : null) : null,
    maxScore: it.maxScore,
    isOk: st === 'OK',
    noteMd: graded ? (it.noteMd || '') : '',
    review: graded ? it.review : null,
    gradedAt: graded ? (it.judgedAt || null) : null,
    opts: inodeCache[it.id]?.opts,
  }
}

function ensureInode(id: number, force = false): Promise<any> {
  if (!force && inodeCache[id]) return Promise.resolve(inodeCache[id])
  if (inodePromises.has(id)) return inodePromises.get(id)!
  inodeLoading[id] = true
  const p = studyApi.inode(id).then((d: any) => {
    inodeCache[id] = d
    return d
  }).finally(() => { inodeLoading[id] = false; inodePromises.delete(id) })
  inodePromises.set(id, p)
  return p
}

function preloadAround(centerId: number | null) {
  if (!centerId) return
  const idx = items.value.findIndex(x => Number(x.id) === Number(centerId))
  if (idx < 0) return
  const queue: number[] = []
  for (let d = 0; d <= 3; d++) {
    for (const cand of [idx + d, idx - d]) {
      if (cand >= 0 && cand < items.value.length) {
        const id = Number(items.value[cand].id)
        if (!queue.includes(id)) queue.push(id)
      }
    }
  }
  queue.forEach(id => { void ensureInode(id).catch(() => null) })
}

function clearDraftTimer(qid: number) {
  if (draftTimers[qid]) { clearTimeout(draftTimers[qid]); delete draftTimers[qid] }
}

function applyItemResult(res: any) {
  const qid = Number(res?.questionId)
  if (!qid) return
  clearDraftTimer(qid)
  const it = items.value.find(x => Number(x.id) === qid)
  if (it) {
    const st = res.state || 'UNSEEN'
    it.state = st
    it.drillState = st
    it.gotScore = st === 'UNSEEN' || st === 'SKIP' ? null : (res.gotScore ?? null)
    it.isOk = st === 'OK'
    it.noteMd = st === 'UNSEEN' ? '' : (res.noteMd || '')
    it.review = st === 'UNSEEN' ? {} : (res.review || {})
    if (res.userAnswer !== undefined && st !== 'UNSEEN') it.userAnswer = String(res.userAnswer || '')
    it.draftAnswer = res.draftAnswer !== undefined && res.draftAnswer !== null ? String(res.draftAnswer || '') : ''
    // draftActive 由后端权威返回：重答草稿态（对/错/跳过的题点「重新作答」）为 true，四态不变
    it.draftActive = res.draftActive !== undefined ? !!res.draftActive : st === 'UNSEEN'
    it.attemptId = res.attemptId ?? null
    it.lastAttemptId = res.lastAttemptId !== undefined ? res.lastAttemptId : (res.attemptId ?? null)
    if (res.recordCount !== undefined) it.recordCount = Number(res.recordCount)
    it.judgedAt = res.judgedAt ?? null
    if (Array.isArray(res.images)) it.images = res.images
    drafts[qid] = it.draftAnswer
    if (res.poolInfo) {
      const inf = res.poolInfo
      it.myMeta = { ...(it.myMeta || {}), inPool: !!inf.inPool, poolManualOut: !!inf.manualOut, manualOut: !!inf.manualOut }
      it.poolInfo = { ...(it.poolInfo || {}), inPool: !!inf.inPool, manualOut: !!inf.manualOut }
      if (inf.suppressedByManualOut) suppressedMap[qid] = true
      else if (inf.inPool) delete suppressedMap[qid]
    }
    if (res.suppressedByManualOut) suppressedMap[qid] = true
    void ensureInode(qid, true).catch(() => null)
  }
}

function applyScopeData(d: any, keepCurrentId?: number | null) {
  hasSealedFirst.value = d?.hasSealedFirst !== false
  lockReason.value = d?.lockReason || ''
  sourceLabel.value = d?.sourceLabel || ''
  const list = Array.isArray(d?.items) ? d.items : []
  for (const k of Object.keys(draftTimers)) clearDraftTimer(Number(k))
  for (const k of Object.keys(drafts)) delete drafts[Number(k)]
  items.value = list.map((it: any) => {
    const st = String(it.state || 'UNSEEN').toUpperCase()
    return {
      ...it,
      state: st,
      id: Number(it.id || it.questionId),
      drillState: st,
      draftActive: it.draftActive !== undefined ? !!it.draftActive : st === 'UNSEEN',
      hasAi: Boolean(it.hasAi),
    }
  })
  for (const it of items.value) {
    drafts[it.id] = String(it.draftAnswer || '')
  }
  // 刷新后清理已不存在的筛选项值，避免筛选条件悬空
  if (chapterFilter.value !== null && !chapterOptions.value.some(o => o.value === chapterFilter.value)) chapterFilter.value = null
  if (tagFilter.value !== null && !tagOptions.value.some(o => o.value === Number(tagFilter.value))) tagFilter.value = null
  if (bankFilter.value !== null && !bankOptions.value.some(o => o.value === bankFilter.value)) bankFilter.value = null
  const wantId = keepCurrentId !== undefined ? keepCurrentId : currentQid.value
  const exists = wantId != null && items.value.some(x => Number(x.id) === Number(wantId))
  const nextId = exists ? Number(wantId) : landingId()
  currentQid.value = nextId
  ensureVisibleFocus()
  preloadAround(currentItem.value ? Number(currentItem.value.id) : nextId)
}

// 进入/换范围落点：当前可见列表里第一道「未复现」的题；没有未复现则第一道重答草稿题；再没有退回第一题
function landingId(): number | null {
  const vis = visibleItems.value
  if (!vis.length) return items.value[0]?.id ?? null
  const unseen = vis.find(it => isUnseen(it))
  if (unseen) return Number(unseen.id)
  const editing = vis.find(it => isEditing(it))
  if (editing) return Number(editing.id)
  return Number(vis[0].id)
}

function ensureVisibleFocus() {
  const vis = visibleItems.value
  if (!vis.length) return
  if (!vis.some(x => Number(x.id) === Number(currentQid.value))) {
    currentQid.value = landingId()
  }
  if (currentItem.value) preloadAround(Number(currentItem.value.id))
}

function resetFilters() {
  stateFilter.value = 'ALL'
  typeFilter.value = 'ALL'
  kw.value = ''
  chapterFilter.value = null
  tagFilter.value = null
  bankFilter.value = null
  starOnly.value = false
}

async function loadCandidates(): Promise<void> {
  try {
    const c = await drillRoundApi.candidates({
      subject: props.subject || undefined,
      sourceType: effSourceType.value,
      sourceId: effSourceId.value ?? undefined,
    })
    candidatesInfo.value = c
  } catch (e: any) {
    candidatesInfo.value = null
    message.error(e?.message || '加载复现来源失败')
  }
}

async function loadItems(keepCurrentId?: number | null): Promise<void> {
  loadingItems.value = true
  const seq = loadSeq
  try {
    const d = await drillRoundApi.items({
      subject: queueSubject.value || undefined,
      sourceType: effSourceType.value,
      sourceId: effSourceId.value ?? undefined,
    })
    if (seq !== loadSeq) return
    applyScopeData(d, keepCurrentId)
  } catch (e: any) {
    if (seq !== loadSeq) return
    items.value = []
    message.error(e?.message || '加载复现题目失败')
  } finally {
    if (seq === loadSeq) loadingItems.value = false
  }
}

async function bootstrap(): Promise<void> {
  const seq = ++loadSeq
  booting.value = true
  try {
    if (effSourceType.value === 'VIEW' && !effSourceId.value) { items.value = []; return }
    await loadCandidates()
    if (seq !== loadSeq) return
    if (!props.subject && !resolvedSubject.value && subjectCandidatesForPicker.value.length === 1) {
      resolvedSubject.value = subjectCandidatesForPicker.value[0].subjectCode
      return
    }
    if (needPickSubject.value) { items.value = []; return }
    await loadItems()
  } finally {
    if (seq === loadSeq) booting.value = false
  }
}

function pickSubject(code: string) {
  resolvedSubject.value = code
}

// ---------------- 作答草稿 / 提交判分 / 重新作答 / 跳过与撤回 ----------------

function onAnswerChange(it: any, val: string) {
  if (!isEditing(it)) return
  drafts[it.id] = val
  clearDraftTimer(it.id)
  const qid = Number(it.id)
  const baseAttemptId = it.lastAttemptId ?? it.attemptId ?? null
  draftTimers[qid] = setTimeout(() => {
    delete draftTimers[qid]
    if (!isEditing(it)) return
    drillRoundApi.saveDraft(qid, drafts[qid] || '', baseAttemptId).then((res: any) => {
      if (res?.saved && !res?.stale && drafts[qid] === val) it.draftAnswer = val
    }).catch(() => { /* 下次输入自动重试 */ })
  }, 600)
}

// 重新作答（单题）：只暂时清空作答框进入重答草稿态，提交前四态保持不变
async function startReanswer(it: any) {
  if (!it || isUnseen(it) || isEditing(it)) return
  const qid = Number(it.id)
  const heldLabel = stateMeta(stateOf(it)).label
  clearDraftTimer(qid)
  gradingMap[qid] = true
  try {
    const res = await drillRoundApi.startReanswer(qid)
    applyItemResult(res)
    drafts[qid] = ''
    message.success(`已暂时清空作答框进入重新作答；提交前四态仍为「${heldLabel}」，点「提交判分」后才会更新`)
  } catch (e: any) { message.error(e?.message || '进入重新作答失败') } finally { gradingMap[qid] = false }
}

// 取消重答：只丢弃未提交的重答草稿，恢复已提交锁定展示，四态不变
async function cancelReanswer(it: any) {
  if (!it || isUnseen(it) || !it.draftActive) return
  const qid = Number(it.id)
  const heldLabel = stateMeta(stateOf(it)).label
  clearDraftTimer(qid)
  gradingMap[qid] = true
  try {
    const res = await drillRoundApi.cancelReanswer(qid)
    applyItemResult(res)
    drafts[qid] = ''
    message.info(`已放弃本次重答草稿，四态保持「${heldLabel}」不变`)
  } catch (e: any) { message.error(e?.message || '取消重答失败') } finally { gradingMap[qid] = false }
}

async function gradeItem(it: any, useAi: boolean) {
  if (!it) return
  if (!isEditing(it)) { message.warning('本题已提交锁定；如需再答请先点上方「重新作答」'); return }
  const qid = Number(it.id)
  clearDraftTimer(qid)
  const ua = draftOf(it)
  const hasImg = /!\[[^\]]*\]\([^)]+\)/.test(ua)
  gradingMap[qid] = true
  try {
    const res = await drillRoundApi.submitGrade({
      questionId: qid, userAnswer: ua, useAi: useAi || hasImg,
      sourceType: effSourceType.value, sourceId: effSourceId.value ?? undefined,
    })
    applyItemResult(res)
    if (res.state === 'OK') message.success('已提交并判对（满分）：四态记「对」，作答已锁定')
    else if (res.state === 'WRONG') message.warning('已提交并判错（未满分）：四态记「错」，作答已锁定')
  } catch (e: any) {
    message.error(e?.message || '判题失败')
  } finally { gradingMap[qid] = false }
}

async function manualScoreItem(it: any, score: number) {
  const qid = Number(it.id)
  clearDraftTimer(qid)
  gradingMap[qid] = true
  try {
    const res = await drillRoundApi.submitGrade({
      questionId: qid, score,
      sourceType: effSourceType.value, sourceId: effSourceId.value ?? undefined,
    })
    applyItemResult(res)
    message.success(`已核定得分 ${score} 分并记入作答历史（原作答原文未改动）`)
  } catch (e: any) { message.error(e?.message || '手动核定失败') } finally { gradingMap[qid] = false }
}

// 跳过：只对未复现题开放；不算作答、不写作答历史
async function skipItem(it: any) {
  if (!it || !isUnseen(it)) return
  const qid = Number(it.id)
  clearDraftTimer(qid)
  gradingMap[qid] = true
  try {
    const res = await drillRoundApi.submitSkip(qid, draftOf(it))
    applyItemResult(res)
    message.info('已标记为「跳过」：不算作答、不写作答历史；点「撤回跳过」可回到未复现继续作答')
  } catch (e: any) { message.error(e?.message || '跳过失败') } finally { gradingMap[qid] = false }
}

async function unskipItem(it: any) {
  if (!it || stateOf(it) !== 'SKIP') return
  const qid = Number(it.id)
  clearDraftTimer(qid)
  gradingMap[qid] = true
  try {
    const res = await drillRoundApi.unskip(qid)
    applyItemResult(res)
    message.success('已撤回跳过，回到「未复现」，可继续作答')
  } catch (e: any) { message.error(e?.message || '撤回跳过失败') } finally { gradingMap[qid] = false }
}

// ---------------- 选题重刷（只选已复现题，重置为未复现） ----------------

function togglePicking() {
  picking.value = !picking.value
  for (const k of Object.keys(selectedMap)) delete selectedMap[Number(k)]
}
function toggleRowCheck(it: any, checked: boolean) {
  if (isUnseen(it)) {
    message.info('选题重刷只针对已复现（对/错/跳过）的题；未复现题本来就在待答状态')
    return
  }
  selectedMap[Number(it.id)] = checked
}
function onRowClick(it: any) {
  if (picking.value) {
    if (isUnseen(it)) {
      message.info('未复现题无需重刷，请勾选已复现的题')
      return
    }
    toggleRowCheck(it, !selectedMap[Number(it.id)])
    return
  }
  currentQid.value = Number(it.id)
  preloadAround(Number(it.id))
}
function selectVisibleReproduced(checked: boolean) {
  for (const it of reanswerableItems.value) selectedMap[Number(it.id)] = checked
}

function confirmBatchReanswer() {
  const ids = selectedIds.value
  if (!ids.length) { message.warning('请先勾选已复现（对/错/跳过）的题目'); return }
  dialog.warning({
    title: `将选中的 ${ids.length} 题重置为「未复现」？`,
    content: '这些题的全局四态会直接变为「未复现」并进入待作答状态（作答框清空）。所有历史作答记录完整保留，不影响首刷成绩与错题池归属。',
    positiveText: '重置为未复现',
    negativeText: '取消',
    onPositiveClick: async () => {
      batchLoading.value = true
      try {
        const res: any = await drillRoundApi.openReanswer({ questionIds: ids })
        for (const qid of ids) clearDraftTimer(Number(qid))
        for (const k of Object.keys(selectedMap)) delete selectedMap[Number(k)]
        picking.value = false
        stateFilter.value = 'ALL'
        const firstId = (Array.isArray(res?.questionIds) && res.questionIds.length ? Number(res.questionIds[0]) : ids[0])
        currentQid.value = firstId
        await loadItems(firstId)
        currentQid.value = firstId
        message.success(`已将 ${Number(res?.count ?? ids.length)} 题重置为「未复现」，现在可重新作答`)
      } catch (e: any) { message.error(e?.message || '批量重刷失败') } finally { batchLoading.value = false }
    },
  })
}

async function changePoolMembership(it: any, action: 'in' | 'out' | 'restore') {
  const qid = Number(it.id)
  if (action === 'out') {
    const ok = await new Promise<boolean>((resolve) => {
      dialog.warning({
        title: '将该题手动移出错题池？',
        content: '移出后后续首刷/复现再次答错也不会自动拉回错题池（可在这里或错题池管理中放回）。',
        positiveText: '确认移出', negativeText: '取消',
        onPositiveClick: () => resolve(true),
        onNegativeClick: () => resolve(false),
        onClose: () => resolve(false),
      })
    })
    if (!ok) return
  }
  poolUpdating[qid] = true
  try {
    await questionApi.pool(qid, action)
    const inPool = action !== 'out'
    it.myMeta = { ...(it.myMeta || {}), inPool, poolManualOut: !inPool, manualOut: !inPool }
    it.poolInfo = { ...(it.poolInfo || {}), inPool, manualOut: !inPool, poolStatus: inPool ? 'IN' : 'OUT' }
    if (inPool) delete suppressedMap[qid]
    message.success(inPool ? '已加入/放回错题池' : '已手动移出错题池')
    ensureInode(qid, true).catch(() => null)
  } catch (e: any) { message.error(e?.message || '错题池状态修改失败') } finally { poolUpdating[qid] = false }
}

async function exportPdfFlow(useVisibleOnly: boolean) {
  const ids = useVisibleOnly ? visibleItems.value.map(x => Number(x.id)) : undefined
  if (useVisibleOnly && (!ids || !ids.length)) { message.warning('当前筛选范围内没有题目可导出'); return }
  exporting.value = true
  try {
    const res: any = await drillRoundApi.exportPdf({
      subject: queueSubject.value || undefined,
      sourceType: effSourceType.value,
      sourceId: effSourceId.value ?? undefined,
      questionIds: ids,
    })
    if (res?.pdfUrl) {
      lastPdfUrl.value = res.pdfUrl
      window.open(res.pdfUrl, '_blank')
      message.success(`已生成 ${res.count ?? ''} 题的复现进度 PDF`)
    }
  } catch (e: any) { message.error(e?.message || '导出 PDF 失败') } finally { exporting.value = false }
}

// ---------------- 作答历史（首刷 + 复现共用） ----------------

function extraImages(r: any): string[] {
  const text = String(r?.contentMd || r?.content_md || '')
  const imgs: string[] = Array.isArray(r?.images) ? r.images.map(String).filter(Boolean) : []
  return imgs.filter(u => !text.includes(u))
}

async function openHistoryDrawer(it: any) {
  if (!it) return
  historyQid.value = Number(it.id)
  historySourceFilter.value = 'ALL'
  historyVisible.value = true
  historyLoading.value = true
  try {
    historyList.value = await studyApi.attempts(Number(it.id)) || []
  } catch (e: any) { message.error(e?.message || '加载作答历史失败') } finally { historyLoading.value = false }
}

function stepItem(delta: number) {
  const list = visibleItems.value
  if (!list.length) return
  const next = Math.max(0, Math.min(list.length - 1, (currentIdx.value >= 0 ? currentIdx.value : 0) + delta))
  currentQid.value = Number(list[next].id)
  preloadAround(currentQid.value)
  window.scrollTo({ top: 0, behavior: 'smooth' })
}

function openQuestionDetail(id: number) {
  detailDrawerQid.value = Number(id)
  detailDrawerShow.value = true
}
function onDetailDrawerChanged() {
  if (detailDrawerQid.value) ensureInode(detailDrawerQid.value, true).catch(() => null)
}
function onPatchEntry(it: any, patch: any) {
  if (patch?.myMeta) it.myMeta = { ...(it.myMeta || {}), ...patch.myMeta }
}

watch([stateFilter, kw, typeFilter, chapterFilter, tagFilter, bankFilter, starOnly], () => { ensureVisibleFocus() })
// 题目状态变化（提交/跳过/撤回/重置）导致当前题被筛掉时，自动落到当前筛选内首个未复现题
watch(visibleItems, (vis) => {
  if (!vis.length) return
  if (!vis.some(x => Number(x.id) === Number(currentQid.value))) ensureVisibleFocus()
})
watch(currentQid, (id) => { if (id != null) void ensureInode(Number(id)) })
watch(scopeKey, (to, from) => {
  if (to !== from) {
    picking.value = false
    for (const k of Object.keys(selectedMap)) delete selectedMap[Number(k)]
    // 换科目/换来源重新进入：清掉当前题，按「首个未复现」落点重新定位
    currentQid.value = null
  }
  void bootstrap()
})

onMounted(() => {
  void bootstrap()
})
onBeforeUnmount(() => {
  for (const k of Object.keys(draftTimers)) clearTimeout(draftTimers[Number(k)])
})
</script>

<template>
  <div class="drp-wrap">
    <!-- 未锁科目且候选多科时先选科目，不跨科混刷 -->
    <div v-if="needPickSubject" class="paper-card drp-subject-pick">
      <h3 class="drp-h3">请选择本次复现科目</h3>
      <p class="drp-muted">复现队列按科目筛选不跨科混刷；每道题的四态跨入口共享。</p>
      <div class="drp-subject-cards">
        <button
          v-for="s in subjectCandidatesForPicker" :key="s.subjectCode" type="button"
          class="drp-subject-card" :class="{ active: queueSubject === s.subjectCode }"
          @click="pickSubject(s.subjectCode)"
        >
          <div class="drp-subject-name"><SubjectLabel :code="s.subjectCode" size="medium" /></div>
          <div class="drp-subject-count">{{ s.count }} 题在池</div>
        </button>
      </div>
    </div>

    <template v-else>
      <NSpin :show="booting && !items.length">
        <div v-if="!hasSealedFirst" class="paper-card drp-empty-box">
          <NEmpty description="本卷错题复现暂未开放">
            <template #extra>
              <p class="drp-muted">{{ lockReason }}</p>
              <NButton size="small" type="primary" secondary @click="router.back()">返回</NButton>
            </template>
          </NEmpty>
        </div>

        <div v-else-if="!items.length && !loadingItems" class="paper-card drp-empty-box">
          <NEmpty :description="`${queueSubjectLabel}在当前来源下暂无可复现错题`">
            <template #extra>
              <NSpace :size="8" justify="center">
                <NButton v-if="effSourceType === 'POOL'" size="small" secondary @click="router.push({ path: '/pool', query: queueSubject ? { scope: queueSubject } : {} })">去错题池管理</NButton>
                <NButton size="small" quaternary @click="bootstrap">刷新</NButton>
              </NSpace>
            </template>
          </NEmpty>
        </div>

        <template v-else>
          <!-- 顶部精简控制条（四态筛选 + 进度 + 操作入口，不堆大看板） -->
          <section class="paper-card drp-top-card">
            <div class="drp-top-row">
              <div class="drp-source-box">
                <span class="drp-source-caption">{{ queueSubjectLabel }}复现</span>
                <span class="drp-muted">{{ sourceLabel || '错题池' }}</span>
              </div>
              <div class="drp-top-actions">
                <NButton size="small" :type="picking ? 'primary' : 'default'" secondary @click="togglePicking">
                  {{ picking ? '退出选题' : '选题重刷' }}
                </NButton>
                <NButton size="small" quaternary :loading="exporting" @click="exportPdfFlow(hasActiveFilter)">
                  {{ hasActiveFilter ? '导出筛选 PDF' : '导出 PDF' }}
                </NButton>
                <a v-if="lastPdfUrl" :href="lastPdfUrl" target="_blank" rel="noopener" class="drp-pdf-link">打开 PDF ↗</a>
              </div>
            </div>

            <div class="drp-filter-row">
              <div class="drp-chips">
                <button type="button" class="drp-chip" :class="{ active: stateFilter === 'ALL' }" @click="stateFilter = 'ALL'">
                  全部 <b>{{ summary.total }}</b>
                </button>
                <button type="button" class="drp-chip sm-unseen" :class="{ active: stateFilter === 'UNSEEN' }" @click="stateFilter = stateFilter === 'UNSEEN' ? 'ALL' : 'UNSEEN'">
                  未复现 <b>{{ summary.unseen }}</b>
                </button>
                <button type="button" class="drp-chip sm-ok" :class="{ active: stateFilter === 'OK' }" @click="stateFilter = stateFilter === 'OK' ? 'ALL' : 'OK'">
                  对 <b>{{ summary.ok }}</b>
                </button>
                <button type="button" class="drp-chip sm-wrong" :class="{ active: stateFilter === 'WRONG' }" @click="stateFilter = stateFilter === 'WRONG' ? 'ALL' : 'WRONG'">
                  错 <b>{{ summary.wrong }}</b>
                </button>
                <button type="button" class="drp-chip sm-skip" :class="{ active: stateFilter === 'SKIP' }" @click="stateFilter = stateFilter === 'SKIP' ? 'ALL' : 'SKIP'">
                  跳过 <b>{{ summary.skip }}</b>
                </button>
              </div>
              <div class="drp-mini-progress">
                <NProgress type="line" :percentage="summary.percent" :show-indicator="false" style="width:90px" :height="6" />
                <span class="drp-muted">已复现 {{ summary.handled }}/{{ summary.total }}（跳过单列，不算已复现）</span>
              </div>
            </div>

            <div v-if="picking" class="drp-pick-strip">
              <NCheckbox :checked="allVisibleReproducedChecked" @update:checked="selectVisibleReproduced">
                全选当前筛选已复现题（{{ reanswerableItems.length }}）
              </NCheckbox>
              <span class="drp-muted">已勾选 {{ selectedIds.length }} 题（未复现题无需重刷）</span>
              <span style="flex:1"></span>
              <NButton size="small" type="primary" :disabled="!selectedIds.length" :loading="batchLoading" @click="confirmBatchReanswer">
                重置为未复现（{{ selectedIds.length }}）
              </NButton>
            </div>
          </section>

          <!-- 主舞台：左侧单题主卡 + 右侧题目列表（旧复现视图范式） -->
          <div class="drp-stage">
            <main class="drp-main">
              <div v-if="currentItem" class="drp-stage-bar">
                <div class="drp-stage-nav">
                  <NButton size="small" quaternary :disabled="currentIdx <= 0" @click="stepItem(-1)">‹ 上一题</NButton>
                  <span class="drp-stage-pos">第 {{ currentIdx + 1 }} / {{ visibleItems.length }} 题</span>
                  <NButton size="small" quaternary :disabled="currentIdx >= visibleItems.length - 1" @click="stepItem(1)">下一题 ›</NButton>
                </div>

                <div class="drp-stage-ops">
                  <template v-if="isEditing(currentItem)">
                    <NButton size="medium" type="primary" :loading="!!gradingMap[currentItem.id]" @click="gradeItem(currentItem, true)">
                      提交判分
                    </NButton>
                    <NButton v-if="isUnseen(currentItem)" size="small" type="warning" secondary :loading="!!gradingMap[currentItem.id]" @click="skipItem(currentItem)">
                      跳过本题
                    </NButton>
                    <NButton v-else size="small" secondary :loading="!!gradingMap[currentItem.id]" @click="cancelReanswer(currentItem)">
                      取消重答
                    </NButton>
                  </template>
                  <template v-else>
                    <NButton size="medium" type="primary" :loading="!!gradingMap[currentItem.id]" @click="startReanswer(currentItem)">
                      重新作答
                    </NButton>
                    <NButton v-if="stateOf(currentItem) === 'SKIP'" size="small" type="warning" secondary :loading="!!gradingMap[currentItem.id]" @click="unskipItem(currentItem)">
                      撤回跳过
                    </NButton>
                  </template>
                  <NButton size="small" secondary quaternary @click="openHistoryDrawer(currentItem)">
                    作答历史
                  </NButton>
                </div>
              </div>

              <div v-if="!currentItem" class="paper-card drp-empty-box">
                <NEmpty description="当前筛选条件下没有题目" />
              </div>
              <template v-else>
                <ArchiveQuestionCard
                  :key="currentItem.id"
                  :item="{ ...currentItem, drillState: currentItem.state }"
                  :detail="inodeCache[currentItem.id] || null"
                  :loading-detail="!!inodeLoading[currentItem.id]"
                  :seq="currentItem.seqNo || 1"
                  :expanded="true"
                  :session-item="sessionItemOf(currentItem)"
                  :can-write-batch="true"
                  :readonly-snapshot="false"
                  :drill-locked="!isEditing(currentItem)"
                  :drill-draft="isDraftReanswer(currentItem)"
                  :hide-answer="hideAnswerFor(currentItem)"
                  :answer-draft="draftOf(currentItem)"
                  :answer-dirty="false"
                  :grading-item="!!gradingMap[currentItem.id]"
                  :drill-context="true"
                  @need-inode="ensureInode(Number(currentItem.id))"
                  @reload-inode="ensureInode(Number(currentItem.id), true)"
                  @answer-change="(v: string) => onAnswerChange(currentItem, v)"
                  @grade-item="(useAi: boolean) => gradeItem(currentItem, useAi)"
                  @drill-manual-score="(score: number) => manualScoreItem(currentItem, score)"
                  @open-detail="openQuestionDetail"
                  @patch-entry="(patch: any) => onPatchEntry(currentItem, patch)"
                />

                <div class="drp-bottom-meta">
                  <span class="drp-muted">{{ currentItem.chapterName || '' }} · {{ sourceLabel || queueSubjectLabel + '错题池' }}</span>
                  <span style="flex:1"></span>
                  <template v-if="suppressedMap[currentItem.id]">
                    <span class="drp-muted">该题曾手动移出池，本次答错未自动拉回</span>
                    <NButton size="tiny" text type="primary" :loading="poolUpdating[currentItem.id]" @click="changePoolMembership(currentItem, 'restore')">放回错题池</NButton>
                  </template>
                  <NButton
                    v-if="!currentItem.myMeta?.inPool" size="tiny" quaternary type="primary"
                    :loading="poolUpdating[currentItem.id]"
                    @click="changePoolMembership(currentItem, currentItem.myMeta?.manualOut ? 'restore' : 'in')"
                  >{{ currentItem.myMeta?.manualOut ? '放回错题池' : '加入错题池' }}</NButton>
                  <NButton v-else size="tiny" quaternary :loading="poolUpdating[currentItem.id]" @click="changePoolMembership(currentItem, 'out')">移出错题池</NButton>
                  <NButton size="tiny" quaternary @click="openQuestionDetail(currentItem.id)">题目档案</NButton>
                </div>
              </template>
            </main>

            <!-- 右侧题目列表：四态汇总 + 多维筛选 + 行式列表（与旧复现视图一致的信息架构） -->
            <aside class="paper-card drp-side">
              <div class="drp-side-head">
                <b>题目列表</b>
                <span class="drp-muted">{{ visibleItems.length }} / {{ items.length }}</span>
              </div>
              <div class="drp-ds-grid">
                <button type="button" class="drp-ds-cell" :class="{ active: stateFilter === 'ALL' }" @click="stateFilter = 'ALL'">
                  <b>{{ summary.total }}</b><span>全部</span>
                </button>
                <button type="button" class="drp-ds-cell sm-unseen" :class="{ active: stateFilter === 'UNSEEN' }" @click="stateFilter = stateFilter === 'UNSEEN' ? 'ALL' : 'UNSEEN'">
                  <b>{{ summary.unseen }}</b><span>未复现</span>
                </button>
                <button type="button" class="drp-ds-cell sm-ok" :class="{ active: stateFilter === 'OK' }" @click="stateFilter = stateFilter === 'OK' ? 'ALL' : 'OK'">
                  <b>{{ summary.ok }}</b><span>对</span>
                </button>
                <button type="button" class="drp-ds-cell sm-wrong" :class="{ active: stateFilter === 'WRONG' }" @click="stateFilter = stateFilter === 'WRONG' ? 'ALL' : 'WRONG'">
                  <b>{{ summary.wrong }}</b><span>错</span>
                </button>
                <button type="button" class="drp-ds-cell sm-skip" :class="{ active: stateFilter === 'SKIP' }" @click="stateFilter = stateFilter === 'SKIP' ? 'ALL' : 'SKIP'">
                  <b>{{ summary.skip }}</b><span>跳过</span>
                </button>
              </div>
              <div class="drp-side-filters">
                <NInput v-model:value="kw" size="small" clearable placeholder="搜索题号 / 章节 / 题干 / 标签" />
                <div class="drp-filter-grid">
                  <NSelect v-model:value="typeFilter" size="small" :options="qTypeOptions" />
                  <NSelect v-model:value="chapterFilter" size="small" :options="chapterOptions" filterable clearable placeholder="全部章节" />
                  <NSelect v-model:value="tagFilter" size="small" :options="tagOptions" filterable clearable placeholder="全部标签" />
                  <NSelect v-if="bankOptions.length" v-model:value="bankFilter" size="small" :options="bankOptions" filterable clearable placeholder="全部来源题库" />
                </div>
                <div class="drp-filter-foot">
                  <NCheckbox v-model:checked="starOnly" size="small">仅看收藏</NCheckbox>
                  <span style="flex:1"></span>
                  <span v-if="hasActiveFilter" class="drp-muted">命中 {{ visibleItems.length }} 题</span>
                  <NButton v-if="hasActiveFilter" size="tiny" quaternary type="primary" @click="resetFilters">清除筛选</NButton>
                </div>
              </div>
              <div class="drp-side-list">
                <div
                  v-for="it in visibleItems" :key="it.id"
                  class="drp-srow"
                  :class="{ active: currentItem && Number(currentItem.id) === Number(it.id), 'is-checked': picking && selectedMap[Number(it.id)], 'is-disabled': picking && isUnseen(it) }"
                  @click="onRowClick(it)"
                >
                  <NCheckbox
                    v-if="picking" :checked="!!selectedMap[Number(it.id)]" :disabled="isUnseen(it)"
                    class="drp-srow-check" @click.stop @update:checked="(v: boolean) => toggleRowCheck(it, v)"
                  />
                  <span class="drp-srow-seq">{{ it.seqNo }}</span>
                  <div class="drp-srow-info">
                    <b>{{ it.qid || it.label }}</b>
                    <span>{{ it.chapterName || qTypeShort(it) }}</span>
                  </div>
                  <NTag size="tiny" :bordered="false" :color="stateTagColor(displayStateOf(it))" class="drp-srow-tag">
                    {{ stateMeta(displayStateOf(it)).label }}
                  </NTag>
                </div>
                <NEmpty v-if="!visibleItems.length" size="small" description="无匹配题目" style="padding:24px 0" />
              </div>
            </aside>
          </div>
        </template>
      </NSpin>
    </template>

    <!-- 作答历史抽屉：首刷与复现共用一份历史流水 -->
    <NDrawer v-model:show="historyVisible" :width="680" placement="right">
      <NDrawerContent :title="historyItem ? `作答历史 · ${historyItem.qid || historyItem.label}` : '作答历史'" closable>
        <NSpin :show="historyLoading">
          <div class="drp-hist-head">
            <div class="drp-hist-summary" v-if="historyItem">
              <span class="drp-muted">当前四态：</span>
              <NTag size="tiny" :bordered="true" :color="stateTagColor(stateOf(historyItem))">{{ stateMeta(stateOf(historyItem)).label }}</NTag>
              <span class="drp-muted">首刷、研习与复现共用同一份作答历史，每次作答单独记录，作答原文不可更改；跳过不是作答、不写历史。</span>
            </div>
            <SegmentedSlider v-model="historySourceFilter" :items="historySourceItems" />
          </div>

          <AppEmpty v-if="!filteredHistoryList.length && !historyLoading" size="small" description="该来源下暂无作答历史记录" style="padding:24px 0" />

          <div v-for="r in filteredHistoryList" :key="String(r.id)" class="drp-hist-card">
            <div class="drp-hist-top">
              <NSpace align="center" :size="8" :wrap="true">
                <NTag size="tiny" :bordered="false" :color="stateTagColor(r.verdict)">{{ stateMeta(r.verdict).label }}</NTag>
                <NTag size="tiny" :type="attemptSourceTagType(r.sourceLabel)" :bordered="false">{{ r.sourceLabel || '复现' }}</NTag>
                <span v-if="r.score !== null && r.score !== undefined" class="drp-hist-score">{{ r.score }} / {{ r.maxScore ?? historyItem?.maxScore }} 分</span>
                <span v-if="r.manual" class="drp-muted">手动核定</span>
                <span v-if="historyItem && Number(historyItem.lastAttemptId || historyItem.attemptId) === Number(r.id) && stateOf(historyItem) !== 'UNSEEN'" class="drp-muted">（当前四态依据）</span>
              </NSpace>
              <span class="drp-muted">{{ String(r.createdAt || r.created_at || '').slice(0, 19) }}</span>
            </div>
            <div class="drp-hist-body">
              <MarkdownView v-if="r.contentMd || r.content_md" :text="String(r.contentMd || r.content_md)" compact />
              <div v-else class="drp-muted">（本次作答未填写文字）</div>
              <NImageGroup v-if="extraImages(r).length" class="drp-hist-imgs">
                <NImage
                  v-for="(u, ui) in extraImages(r)" :key="ui" :src="u" width="96" height="72"
                  object-fit="contain" style="border:1px solid var(--border-soft);border-radius:6px;background:var(--img-paper)"
                />
              </NImageGroup>
            </div>
            <div v-if="r.noteMd" class="drp-hist-note">
              <div class="drp-hist-note-title">判卷讲评</div>
              <MarkdownView :text="String(r.noteMd)" compact />
            </div>
            <ul v-if="Array.isArray(r.lostPoints) && r.lostPoints.length" class="drp-hist-loss">
              <li v-for="(lp, li) in r.lostPoints" :key="li">{{ lp }}</li>
            </ul>
          </div>
        </NSpin>
      </NDrawerContent>
    </NDrawer>

    <QuestionDetailDrawer v-model:show="detailDrawerShow" :question-id="detailDrawerQid" @changed="onDetailDrawerChanged" />
  </div>
</template>

<style scoped>
.drp-wrap { display: flex; flex-direction: column; gap: 12px; }
.drp-muted { font-size: 12px; color: var(--ink-secondary); }
.drp-pdf-link { font-size: 12px; color: var(--brand); text-decoration: none; font-weight: 600; }

.drp-top-card { padding: 10px 14px; display: flex; flex-direction: column; gap: 9px; }
.drp-top-row { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.drp-source-box { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.drp-source-caption { font-size: 14px; font-weight: 700; color: var(--ink-primary); }
.drp-top-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.drp-filter-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.drp-chips { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.drp-chip {
  border: 1px solid var(--border-soft); background: var(--paper-card); color: var(--ink-secondary);
  border-radius: 999px; padding: 3px 12px; font-size: 12px; cursor: pointer; display: inline-flex; align-items: center; gap: 5px;
  transition: border-color .15s, background .15s;
}
.drp-chip b { font-weight: 700; color: var(--ink-primary); }
.drp-chip:hover { border-color: var(--brand-border); }
.drp-chip.active { border-color: var(--brand); background: var(--brand-soft); color: var(--brand); }
.drp-chip.active b { color: var(--brand); }
.drp-chip.sm-ok:not(.active) b { color: var(--st-right-text); }
.drp-chip.sm-wrong:not(.active) b { color: var(--st-wrong-text); }
.drp-chip.sm-skip:not(.active) b { color: var(--st-part-text); }
.drp-mini-progress { display: flex; align-items: center; gap: 8px; }

.drp-pick-strip {
  display: flex; align-items: center; gap: 12px; flex-wrap: wrap;
  padding-top: 8px; border-top: 1px dashed var(--border-soft);
}

.drp-stage { display: grid; grid-template-columns: minmax(0, 1fr) 300px; gap: 14px; align-items: start; }
.drp-main { display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.drp-stage-bar {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 2px 2px 4px;
}
.drp-stage-nav { display: flex; align-items: center; gap: 6px; }
.drp-stage-pos { font-size: 13px; font-weight: 600; color: var(--ink-primary); padding: 0 4px; }
.drp-stage-ops { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.drp-bottom-meta { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; padding: 0 4px; }

.drp-side {
  padding: 12px; position: sticky; top: 10px; max-height: calc(100vh - 24px); display: flex; flex-direction: column; gap: 10px;
}
.drp-side-head { display: flex; align-items: center; justify-content: space-between; }
.drp-side-head b { font-size: 14px; color: var(--ink-primary); }
.drp-ds-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 4px; }
.drp-ds-cell {
  border: 1px solid var(--border-soft); background: var(--paper-bg-soft); border-radius: 8px;
  padding: 5px 2px; display: flex; flex-direction: column; align-items: center; cursor: pointer; color: var(--ink-primary);
}
.drp-ds-cell b { font-size: 14px; line-height: 1.2; }
.drp-ds-cell span { font-size: 10px; margin-top: 2px; color: var(--ink-secondary); }
.drp-ds-cell.active { border-color: var(--brand); box-shadow: 0 0 0 1px var(--brand); background: var(--brand-soft); }
.drp-ds-cell.sm-ok b { color: var(--st-right-text); }
.drp-ds-cell.sm-wrong b { color: var(--st-wrong-text); }
.drp-ds-cell.sm-skip b { color: var(--st-part-text); }

.drp-side-filters { display: flex; flex-direction: column; gap: 6px; }
.drp-filter-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 6px; }
.drp-filter-foot { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.drp-side-list {
  flex: 1; min-height: 160px; overflow-y: auto; display: flex; flex-direction: column; gap: 4px; padding-right: 2px;
}
.drp-srow {
  display: flex; align-items: center; gap: 7px; padding: 6px 8px; border-radius: 8px; cursor: pointer;
  border: 1px solid transparent; background: var(--paper-bg-soft); transition: background .12s, border-color .12s;
}
.drp-srow:hover { border-color: var(--brand-border); }
.drp-srow.active { border-color: var(--brand); background: var(--brand-soft); }
.drp-srow.is-checked { border-color: var(--brand); background: var(--brand-soft); }
.drp-srow.is-disabled { opacity: 0.62; }
.drp-srow-check { flex-shrink: 0; }
.drp-srow-seq { font-size: 11px; color: var(--ink-secondary); width: 22px; flex-shrink: 0; text-align: right; }
.drp-srow-info { flex: 1; min-width: 0; display: flex; flex-direction: column; }
.drp-srow-info b { font-size: 12.5px; color: var(--ink-primary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.drp-srow-info span { font-size: 11px; color: var(--ink-secondary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.drp-srow-tag { flex-shrink: 0; }

.drp-empty-box { padding: 36px 20px; }
.drp-subject-pick { padding: 20px; }
.drp-h3 { margin: 0 0 8px; font-size: 16px; color: var(--ink-primary); }
.drp-subject-cards { display: grid; grid-template-columns: repeat(auto-fill, minmax(170px, 1fr)); gap: 12px; margin-top: 14px; }
.drp-subject-card { text-align: left; border: 1px solid var(--border-soft); background: var(--paper-bg-soft); border-radius: 10px; padding: 14px; cursor: pointer; }
.drp-subject-card.active, .drp-subject-card:hover { border-color: var(--brand); background: var(--brand-soft); }
.drp-subject-name { font-weight: 700; color: var(--ink-primary); font-size: 15px; }
.drp-subject-count { font-size: 12px; color: var(--ink-secondary); margin-top: 4px; }

.drp-hist-head { display: flex; flex-direction: column; gap: 10px; margin-bottom: 14px; }
.drp-hist-summary { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.drp-hist-card { border: 1px solid var(--border-soft); background: var(--paper-bg-soft); border-radius: 10px; padding: 11px 13px; margin-bottom: 10px; }
.drp-hist-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.drp-hist-score { font-size: 12px; font-weight: 600; color: var(--ink-primary); }
.drp-hist-body { margin-top: 8px; padding: 8px 10px; border-radius: 8px; background: var(--paper-card); border: 1px solid var(--border-soft); color: var(--ink-primary); }
.drp-hist-imgs { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 8px; }
.drp-hist-note { margin-top: 8px; padding: 8px 10px; border-radius: 8px; background: var(--paper-card); border: 1px dashed var(--border-soft); color: var(--ink-primary); }
.drp-hist-note-title { font-size: 12px; font-weight: 600; color: var(--ink-secondary); margin-bottom: 4px; }
.drp-hist-loss { margin: 8px 0 0; padding-left: 18px; font-size: 12px; color: var(--ink-secondary); }

@media (max-width: 1100px) {
  .drp-stage { grid-template-columns: minmax(0, 1fr); }
  .drp-side { position: static; max-height: none; order: -1; }
  .drp-side-list { max-height: 260px; }
}
</style>