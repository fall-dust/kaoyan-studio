<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  NButton, NTag, NModal, NInputNumber, NInput, NSelect, NSkeleton, NSpin, NDescriptions, NDescriptionsItem, NAlert, NTabs, NTab, NPopconfirm, NRadioGroup, NRadioButton, useMessage, useDialog,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { questionApi, studyApi, noteApi, sessionApi } from '@/api'
import FavoriteButton from './FavoriteButton.vue'
import { useAuthStore } from '@/stores/auth'
import MarkdownView from './MarkdownView.vue'
import MdEditor from './MdEditor.vue'
import TutorPanel from './TutorPanel.vue'
import AppIcon from './AppIcon.vue'
import OptionContent from './OptionContent.vue'
import QuestionFigures from './QuestionFigures.vue'
import ImageAnswerInput from './ImageAnswerInput.vue'
import { normalizeOptions, isChoiceType, standardLettersFallback, userLettersFromAnswer } from '@/utils/questionOptions'
import { parseJudgeNote, composeJudgeNoteMarkdown } from '@/utils/judgeNote'

/**
 * 试卷子模块题卡（目录 dentry + inode 按需数据）：
 * - props.entry：轻量目录元数据，秒级渲染卡片头与折叠摘要；
 * - props.detail：按 inode 号加载的完整题目对象（展开时才拉取，父组件缓存）。
 * 右侧子模块严格分「可编排」（判卷恒第一 + 答案 + AI/自定义各模块标题独立 Tab）与「固定」（资料/历史/笔记/AI）。
 */
const props = defineProps<{
  item: any // 目录项（兼容字段名 item）
  detail?: any | null
  loadingDetail?: boolean
  seq: number
  expanded: boolean
  viewId?: number | null
  initialTab?: string
  readonlySnapshot?: boolean
  // 当前作答批次上下文：答案、得分与输入草稿直接来自当前选中的作答批次
  sessionItem?: any | null
  sessionId?: number | null
  canWriteBatch?: boolean
  answerDraft?: string
  answerDirty?: boolean
  gradingItem?: boolean
  aiGenerating?: boolean
  timerActive?: boolean
  /** 首刷盲答：隐藏官方答案、解析、判卷讲评、AI 精讲、标签、历史、笔记与题目档案，且不标绿正确选项 */
  hideAnswer?: boolean
  /** 错题复现模式：手动改分与重置改由外层复现接口处理 */
  drillContext?: boolean
  /** 复现提交锁定：已提交的作答原文只读不可改，仍可查看讲评与追加手动核定 */
  drillLocked?: boolean
  /** 复现「重新作答」重答草稿态：视觉上整体暂时回到未复现（盲答）——不显示正确答案/官方答案/旧得分/旧存档/讲评，只保留重答提示条 */
  drillDraft?: boolean
}>()
const auth = useAuthStore()
const canWriteContent = computed(() => auth.hasPerm('content:write'))
const emit = defineEmits<{
  (e: 'toggle'): void
  (e: 'need-inode'): void
  (e: 'reload-inode'): void
  (e: 'note-saved', payload: { questionId: number; noteMd: string }): void
  (e: 'patch-entry', patch: Record<string, any>): void
  (e: 'tick-time', seconds: number): void
  (e: 'activate-timer'): void
  (e: 'open-detail', id: number): void
  (e: 'directory-dirty'): void
  (e: 'answer-change', value: string): void
  (e: 'grade-item', useAi: boolean): void
  (e: 'tutor-busy-change'): void
  (e: 'drill-manual-score', score: number): void
  (e: 'drill-reset-item'): void
}>()

const router = useRouter()
const message = useMessage()
const dialog = useDialog()
const activeTab = ref(props.initialTab || 'judge')
watch(() => props.initialTab, (v) => { if (v) activeTab.value = v })

const canAnswer = computed(() => props.canWriteBatch !== false && !props.readonlySnapshot && !(props.drillContext && props.drillLocked))
const hasAi = computed(() => Boolean(props.item.hasAi ?? props.detail?.hasAi))
const currentDraft = computed(() => props.answerDraft !== undefined && props.answerDraft !== null
  ? String(props.answerDraft)
  : String(props.sessionItem?.userAnswer ?? props.item.answerRecord?.userAnswer ?? ''))

const rec = computed(() => {
  const s = props.sessionItem
  const base: any = s
    ? {
        graded: s.gotScore != null, score: s.gotScore, maxScore: s.maxScore ?? props.item.maxScore,
        isOk: s.isOk, noteMd: s.noteMd || '', userAnswer: s.userAnswer || '', gradedAt: s.gradedAt || null,
        review: s.review,
      }
    : (props.item.answerRecord || props.detail?.answerRecord || {})
  base.userAnswer = currentDraft.value
  return base
})
const isGraded = computed(() => !!rec.value?.graded)
// 复现四态（大写）：用于重答提示条与跳过态文案
const drillStateUpper = computed(() => String(props.item.state || props.item.drillState || 'UNSEEN').toUpperCase())
const drillStateIsSkip = computed(() => drillStateUpper.value === 'SKIP')
const drillHeldStateLabel = computed(() => ({ OK: '对', WRONG: '错', SKIP: '跳过' } as Record<string, string>)[drillStateUpper.value] || '未复现')
// 批改过的题解锁答案等信息；未判分的首刷题继续保持盲答；复现重答草稿态无条件回到未复现盲答外观
const cardBlind = computed(() => Boolean(props.drillDraft) || (props.hideAnswer && !isGraded.value))
// 判卷后又改了答案：先按未判卷蓝色高亮新选项，避免旧分数颜色误导
// 复现模式不启用首刷那套「已改答案待重判」提示：重答草稿态由 answerDraft 驱动，四态与已提交原文在提交前保持原样
const modifiedAfterGrade = computed(() => props.drillContext ? false : (!!props.answerDirty || (isGraded.value && !!props.sessionItem && String(currentDraft.value) !== String(props.sessionItem.userAnswer || ''))))
const showGradedStyle = computed(() => !cardBlind.value && isGraded.value && !modifiedAfterGrade.value)
const myMeta = computed(() => ({ ...(props.item.myMeta || {}), ...(props.detail?.myMeta || {}) }))

const statusKind = computed<'right' | 'part' | 'wrong' | 'blank'>(() => {
  if (props.drillContext) {
    if (props.drillDraft) return 'blank'
    const st = String(props.item.state || props.item.drillState || 'UNSEEN').toUpperCase()
    if (st === 'OK') return 'right'
    if (st === 'WRONG') return 'wrong'
    if (st === 'SKIP') return 'part'
    return 'blank'
  }
  if (!showGradedStyle.value) return 'blank'
  const r = rec.value
  const got = Number(r.score ?? 0)
  const max = Number(r.maxScore ?? props.item.maxScore ?? 0)
  if (r.isOk || (max > 0 && got >= max)) return 'right'
  if (got > 0) return 'part'
  return 'wrong'
})
const statusBadge = computed(() => {
  const max = Number(rec.value.maxScore ?? props.item.maxScore ?? 0)
  const got = rec.value.score !== undefined && rec.value.score !== null ? Number(rec.value.score) : 0
  if (props.drillContext) {
    if (props.drillDraft) return { text: '未复现', type: 'default' as const }
    const st = String(props.item.state || props.item.drillState || 'UNSEEN').toUpperCase()
    if (st === 'OK') return { text: '对', type: 'success' as const }
    if (st === 'WRONG') return { text: '错', type: 'error' as const }
    if (st === 'SKIP') return { text: '跳过', type: 'warning' as const }
    return { text: '未复现', type: 'default' as const }
  }
  if (modifiedAfterGrade.value) return { text: '已改答案 · 待重判', type: 'warning' as const }
  if (statusKind.value === 'blank') return { text: currentDraft.value.trim() ? '已答待判' : '未作答', type: currentDraft.value.trim() ? ('info' as const) : ('default' as const) }
  if (statusKind.value === 'right') return { text: `✓ 对 · ${got}/${max}`, type: 'success' as const }
  if (statusKind.value === 'part') return { text: `◐ ${got}/${max}`, type: 'warning' as const }
  return { text: `✗ 得 ${got}/${max}`, type: 'error' as const }
})
const qTypeLabel = computed(() => props.item.qType === 'choice' ? '选择题' : props.item.qType === 'multi' ? '多选题' : props.item.qType === 'fill' ? '填空题' : '解答/综合')
const bookLabel = computed(() => ({ ds: '数据结构', co: '组成原理', os: '操作系统', net: '计网', 数学: '数学二' } as any)[props.item.bookName] || props.item.bookName || '')
const cleanPart = computed(() => {
  const p = String(props.item.part || '').trim()
  return p && !/得\s*\d/.test(p) && !/^\d+(\.\d+)?$/.test(p) ? p : ''
})

// ---------------- 停留计时（全局仅 timerActive 一张卡走字；展开 + 在视口 + 页面在前台才计时，15s 节流落盘） ----------------
const rootEl = ref<HTMLElement | null>(null)
const isVisible = ref(true)
const extraSec = ref(0)
let timer: any = null
let io: IntersectionObserver | null = null

const isTimingNow = computed(() => Boolean(props.timerActive && props.expanded && isVisible.value))
const totalStaySec = computed(() => Number(props.item.staySeconds || 0) + extraSec.value)
const stayText = computed(() => {
  const s = totalStaySec.value
  if (!s) return ''
  return s >= 60 ? `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}` : `${s}s`
})
function flushTimer() {
  if (extraSec.value > 0) {
    emit('tick-time', extraSec.value)
    extraSec.value = 0
  }
}
onMounted(() => {
  if ('IntersectionObserver' in window && rootEl.value) {
    io = new IntersectionObserver(entries => { isVisible.value = entries[0]?.isIntersecting ?? true }, { threshold: 0.15 })
    io.observe(rootEl.value)
  }
  timer = setInterval(() => {
    if (props.timerActive && props.expanded && isVisible.value && document.visibilityState === 'visible') {
      extraSec.value += 1
      if (extraSec.value >= 15) flushTimer()
    }
  }, 1000)
})
onBeforeUnmount(() => { if (timer) clearInterval(timer); if (io) io.disconnect(); flushTimer() })
watch(() => props.timerActive, (v, old) => { if (old && !v) flushTimer() })
watch(() => props.expanded, (v, old) => {
  if (v) emit('need-inode')
  if (old && !v) flushTimer()
}, { immediate: true })

// ---------------- 答案与选项解析 ----------------
const correctLetters = computed(() => {
  const fromApi = props.detail?.correctLetters || props.item.correctLetters
  if (fromApi) return String(fromApi)
  return standardLettersFallback(props.detail?.answerMd, props.detail?.analysisMd, props.item.answerBrief)
})
const correctLetterSet = computed(() => new Set(correctLetters.value.split('').filter(Boolean)))
const myLetters = computed(() => isChoiceType(props.item.qType) ? userLettersFromAnswer(extractTextPart(currentDraft.value)) : '')
const myLetterSet = computed(() => new Set(myLetters.value.split('').filter(Boolean)))
const opts = computed(() => normalizeOptions(props.detail?.opts || props.sessionItem?.opts))
const isMultiQ = computed(() => props.item.qType === 'multi')
const drillIsChoice = computed(() => isChoiceType(props.item.qType))
const isMultiLineInput = computed(() => !isChoiceType(props.item.qType) && props.item.qType !== 'fill')

// ---------------- 作答图片（Markdown 图片标签存于作答草稿，随自动保存持久化） ----------------
const imageInputRef = ref<any>(null)
const answerImages = computed<string[]>(() => {
  const text = String(currentDraft.value || '')
  const out: string[] = []
  for (const m of text.matchAll(/!\[[^\]]*\]\(([^)\s]+)\)/g)) {
    if (m[1] && !out.includes(m[1])) out.push(m[1])
  }
  return out
})
const MD_IMG_RE = /!\[[^\]]*\]\([^)\s]+\)/g
// 文本框只展示纯文字；图片以 Markdown 标签统一放在作答数据末尾持久化，不在输入框内裸露
function extractTextPart(raw: string) {
  return String(raw || '').replace(MD_IMG_RE, '').replace(/\s+$/, '')
}
function composeAnswerWithImages(text: string, urls: string[]) {
  const imgsBlock = urls.map(u => `![作答图片](${u})`).join('\n\n')
  if (!imgsBlock) return text
  const t = String(text || '').replace(/\s+$/, '')
  return t ? t + '\n\n' + imgsBlock : imgsBlock
}
const textDraftInput = ref(extractTextPart(currentDraft.value))
let lastEmittedDraft: string | null = null
watch(currentDraft, (nv) => {
  if (nv === lastEmittedDraft) return
  textDraftInput.value = extractTextPart(nv)
})
watch(() => props.item.id, () => {
  lastEmittedDraft = null
  textDraftInput.value = extractTextPart(currentDraft.value)
})
function onAnswerImagesChange(urls: string[]) {
  const next = composeAnswerWithImages(textDraftInput.value, urls)
  lastEmittedDraft = next
  emit('answer-change', next)
}
function onAnswerAreaPaste(e: ClipboardEvent) {
  if ((e.target as HTMLElement | null)?.closest('.img-answer-box')) return
  const files: File[] = []
  for (const item of Array.from(e.clipboardData?.items || [])) {
    if (item.kind === 'file') { const f = item.getAsFile(); if (f && f.type.startsWith('image/')) files.push(f) }
  }
  if (files.length) { e.preventDefault(); imageInputRef.value?.uploadFiles(files) }
}
function onAnswerAreaDrop(e: DragEvent) {
  if ((e.target as HTMLElement | null)?.closest('.img-answer-box')) return
  e.preventDefault()
  const files = Array.from(e.dataTransfer?.files || [])
  if (files.length) imageInputRef.value?.uploadFiles(files)
}

// ---------------- 题卡作答：直接写入当前作答批次（无批次时父组件自动开启一刷首刷） ----------------
const itemGrading = computed(() => !!props.gradingItem)
function onOptClick(label: string) {
  if (!canAnswer.value || !drillIsChoice.value) return
  if (isMultiQ.value) {
    const set = new Set(currentDraft.value.split('').filter(ch => /[A-Z]/.test(ch)))
    if (set.has(label)) set.delete(label); else set.add(label)
    emit('answer-change', Array.from(set).sort().join(''))
  } else {
    nextTickSafeToggle(label)
  }
}
function nextTickSafeToggle(label: string) {
  emit('answer-change', currentDraft.value.trim() === label && !showGradedStyle.value ? '' : label)
}
function onTextAnswer(v: string) {
  if (!canAnswer.value) return
  textDraftInput.value = v
  const next = composeAnswerWithImages(v, answerImages.value)
  lastEmittedDraft = next
  emit('answer-change', next)
}

// ---------------- 四要素讲评拆分 ----------------
const parsedJudgeNote = computed(() => parseJudgeNote(String(rec.value.noteMd || '')))
const noteSections = computed(() => parsedJudgeNote.value.sections)
/** 四要素卡片之后的 Markdown 尾部（如修订后并入讲评全文的「### 详细判分解析」） */
const judgeNoteTail = computed(() => parsedJudgeNote.value.tail)
const judgeNoteEdited = computed(() => rec.value.review?.noteEditedByUser === true)
const reviewExtra = computed(() => {
  const rev = rec.value.review
  if (!rev || judgeNoteEdited.value) return ''
  if (typeof rev === 'string') return rev
  if (rev.answer && String(rev.answer).length > 30) return String(rev.answer)
  return ''
})
const lostPointsList = computed<string[]>(() => {
  const arr = rec.value.review?.lostPoints
  return Array.isArray(arr) ? arr.map((x: any) => String(x || '').trim()).filter(Boolean) : []
})
// 旧记录 note_md 只存了一句笼统 comment 时，把 review.lostPoints 里未包含进 note_md 的点单独列出，避免与新版合成 note_md 重复
const extraLostPoints = computed(() => {
  if (judgeNoteEdited.value) return []
  const nm = String(rec.value.noteMd || '')
  return lostPointsList.value.filter(p => !nm.includes(p))
})

// ---------------- 页签与题干配图标记 ----------------
const hasStemImage = computed(() => String(props.detail?.stemMd || '').includes('/uploads/'))
const panesSignature = computed(() => {
  return ['judge', 'official', 'tutor', 'src', 'hist', 'note'].includes(activeTab.value) ? 'ok' : ''
})
watch(panesSignature, (sig) => {
  if (!sig) activeTab.value = 'judge'
})
// ---------------- 收藏（统一收藏按钮，收藏时选择收藏夹） / 标签 ----------------
function onFavChanged(payload: { starred: boolean; folderIds: number[] }) {
  const prevAt = myMeta.value.starredAt
  const nextAt = payload.starred ? (prevAt || new Date().toISOString()) : null
  emit('patch-entry', { myMeta: { ...myMeta.value, starred: payload.starred, starredAt: nextAt } })
  if (props.detail?.myMeta) { props.detail.myMeta.starred = payload.starred; props.detail.myMeta.starredAt = nextAt }
}

// 本题关联的笔记（统一来自 studio_note ↔ studio_note_question，一篇可关联多题）
const qNotes = ref<any[]>([])
async function loadQuestionNotes() {
  const qid = props.item.id
  if (!qid) { qNotes.value = []; return }
  try { qNotes.value = await noteApi.byQuestion(Number(qid)) } catch { qNotes.value = [] }
}
watch([activeTab, () => props.item.id, cardBlind], async ([t, qid, blind]) => {
  if (t === 'note' && qid && !blind) { await loadQuestionNotes() }
}, { immediate: true })

const tagOptions = ref<{ label: string; value: number }[]>([])
const selTags = ref<number[]>([])
const tagSaving = ref(false)
async function ensureTagOptions() {
  if (!tagOptions.value.length) {
    const r = await questionApi.tagList()
    const cats = r.categories || []
    const allTags = r.tags || []
    const groups = cats.map((c: any) => ({
      label: c.name, type: 'group', key: 'g' + c.id,
      children: allTags.filter((t: any) => Number(t.categoryId) === Number(c.id)).map((t: any) => ({ label: t.name, value: t.id }))
    })).filter((g: any) => g.children.length)
    tagOptions.value = (groups.length ? groups : allTags.map((t: any) => ({ label: t.name, value: t.id }))) as any
  }
  selTags.value = (props.detail?.tags || props.item.tags || []).map((t: any) => t.id)
}
watch(() => activeTab.value, (t) => { if (t === 'src' && props.detail) ensureTagOptions() })
async function saveTags() {
  if (tagSaving.value) return
  tagSaving.value = true
  try {
    await questionApi.tags(props.item.id, selTags.value)
    message.success('题目标签已保存')
    emit('reload-inode')
  } catch (e: any) { message.error(e?.message || '标签保存失败') } finally { tagSaving.value = false }
}

// ---------------- 笔记（与题目绑定，统一走笔记模块） ----------------
const editingNote = ref(false)
const editingNoteId = ref<number | null>(null)
const noteTitle = ref('')
const noteDraft = ref('')
const noteSaving = ref(false)
function openNoteTab() {
  activeTab.value = 'note'
  if (!props.expanded) emit('toggle')
  loadQuestionNotes()
}
function syncNoteMeta() {
  const count = qNotes.value.length
  if (props.detail) {
    if (!props.detail.myMeta) props.detail.myMeta = {}
    Object.assign(props.detail.myMeta, { hasNote: count > 0, noteCount: count })
  }
  emit('patch-entry', { myMeta: { ...myMeta.value, hasNote: count > 0, noteCount: count } })
}
function startCreateNote() {
  editingNoteId.value = null
  noteTitle.value = ''
  noteDraft.value = ''
  editingNote.value = true
}
function startEditNote(n: any) {
  editingNoteId.value = Number(n.id)
  noteTitle.value = n.title || ''
  noteDraft.value = n.contentMd || ''
  editingNote.value = true
}
async function saveNote() {
  if (!noteTitle.value.trim() && !noteDraft.value.trim()) {
    message.warning('请填写笔记标题或正文')
    return
  }
  noteSaving.value = true
  try {
    const editing = editingNoteId.value ? qNotes.value.find((x: any) => Number(x.id) === Number(editingNoteId.value)) : null
    const questionIds = editing && Array.isArray(editing.questionIds) && editing.questionIds.length
      ? editing.questionIds.map(Number)
      : [Number(props.item.id)]
    await noteApi.save({
      id: editingNoteId.value || undefined,
      title: noteTitle.value,
      contentMd: noteDraft.value,
      questionIds,
    })
    const wasEdit = !!editingNoteId.value
    editingNote.value = false
    await loadQuestionNotes()
    syncNoteMeta()
    message.success(wasEdit ? '笔记已更新' : '笔记已保存并绑定当前题目')
    emit('reload-inode')
  } catch (e: any) { message.error(e?.message || '笔记保存失败') } finally { noteSaving.value = false }
}
function removeNote(n: any) {
  dialog.warning({
    title: `删除笔记「${n.title}」？`,
    content: '笔记正文与全部题目关联会删除（不删除题目本身），可在右上角「撤回」恢复。',
    positiveText: '删除',
    negativeText: '取消',
    onPositiveClick: async () => {
      try {
        await noteApi.remove(Number(n.id))
        message.success('笔记已删除，可在右上角撤回恢复')
        await loadQuestionNotes()
        syncNoteMeta()
        emit('reload-inode')
      } catch (e: any) { message.error(e?.message || '删除笔记失败') }
    },
  })
}


// ---------------- 手动核定改分（保留四要素讲评，局部刷新，展示新 PDF 报告） ----------------
const showScoreModal = ref(false)
const scoreVal = ref<number | null>(0)
const scoreSaving = ref(false)
const latestPdfUrl = ref('')
const latestScoreText = ref('')
function openScoreModal() {
  scoreVal.value = rec.value.score !== undefined && rec.value.score !== null ? Number(rec.value.score) : 0
  showScoreModal.value = true
}
async function saveManualScore() {
  if (props.readonlySnapshot) { message.warning('正在回看历史批次快照（只读），如需改分请切回该批次的研习作答'); return }
  if (props.drillContext) {
    emit('drill-manual-score', Number(scoreVal.value ?? 0))
    showScoreModal.value = false
    return
  }
  scoreSaving.value = true
  try {
    const res: any = await studyApi.manualScore({ questionId: props.item.id, score: scoreVal.value ?? 0, viewId: props.viewId || undefined, sessionId: props.sessionId || undefined })
    latestScoreText.value = `${res?.score ?? scoreVal.value} / ${res?.maxScore || rec.value?.maxScore || props.item.maxScore} 分`
    if (res?.pdfReport) {
      latestPdfUrl.value = res.pdfReport
      message.success(`已核定为 ${latestScoreText.value}，PDF 批改报告已重新生成`)
    } else {
      message.warning(`分数已核定为 ${latestScoreText.value}${res?.pdfError ? '，但 PDF 生成异常：' + res.pdfError : '（未返回 PDF 链接）'}`)
    }
    showScoreModal.value = false
    emit('reload-inode')
    emit('directory-dirty')
  } catch (e: any) { message.error(e?.message || '改分失败') } finally { scoreSaving.value = false }
}


// ---------------- 判卷诊断与讲评修订（整块 Markdown：四要素正文 + 详细判分解析 + 具体失分点；不改分数/作答/封存状态） ----------------
const canEditJudgeNote = computed(() => !props.drillContext && !!props.sessionId && !!props.sessionItem
  && (isGraded.value || !!String(rec.value.noteMd || '').trim()))
const showNoteModal = ref(false)
const noteEditVal = ref('')
const noteEditMode = ref<'edit' | 'split' | 'preview'>('split')
const noteEditSaving = ref(false)
function openNoteEdit() {
  // 编辑器载入「判卷依据」整块内容：正文 + 旧 AI 详细判分解析（HTML→Markdown）+ 未并入正文的失分点
  noteEditVal.value = composeJudgeNoteMarkdown(rec.value)
  noteEditMode.value = 'split'
  showNoteModal.value = true
}
async function saveNoteEdit() {
  if (!props.sessionId || !props.sessionItem) return
  noteEditSaving.value = true
  try {
    const res = await sessionApi.updateNote(Number(props.sessionId), Number(props.item.id), noteEditVal.value)
    const saved = res?.noteMd !== undefined ? String(res.noteMd) : noteEditVal.value.trim()
    emit('note-saved', { questionId: Number(props.item.id), noteMd: saved })
    message.success('判卷诊断与讲评已更新')
    showNoteModal.value = false
  } catch (e: any) { message.error(e?.message || '讲评保存失败') } finally { noteEditSaving.value = false }
}

// ---------------- 历史与 AI 面板 ----------------
const drillStateText = computed(() => {
  const s = String(props.item.drillState || props.detail?.drillState?.state || '').toUpperCase()
  return { OK: '对', WRONG: '错', SKIP: '跳过', UNSEEN: '未复现', '': '未复现' }[s] || '未复现'
})
const resetLoading = ref(false)
function resetDrillState() {
  if (props.drillContext) {
    dialog.warning({
      title: '重置本题复现进度为未复现？',
      content: '将本题全局复现四态重置为「未复现」并开启可写作答草稿。已提交的历史作答留档全部保留不删除，不影响首刷成绩与错题池在池状态。',
      positiveText: '确认重置', negativeText: '取消',
      onPositiveClick: () => emit('drill-reset-item'),
    })
    return
  }
  dialog.warning({
    title: '重置本题复现状态？',
    content: '将本题全局复现四态重置为「未复现」，历史作答留档全部保留，不会影响首刷判卷成绩。',
    positiveText: '确认重置', negativeText: '取消',
    onPositiveClick: async () => {
      resetLoading.value = true
      try {
        await studyApi.resetState(props.item.id)
        emit('patch-entry', { drillState: 'UNSEEN' })
        message.success('本题复现状态已重置为未复现')
      } catch (e: any) { message.error(e?.message || '重置失败') } finally { resetLoading.value = false }
    },
  })
}

function attemptTagType(a: any): 'success' | 'error' | 'warning' | 'default' {
  const v = String(a?.verdict || a?.result || a?.state || '').toUpperCase()
  if (v === 'OK' || v === 'RIGHT') return 'success'
  if (v === 'SKIP') return 'warning'
  if (v === 'WRONG' || v === 'ERR') return 'error'
  return 'default'
}
function attemptTagText(a: any): string {
  const v = String(a?.verdict || a?.result || a?.state || '').toUpperCase()
  if (v === 'OK' || v === 'RIGHT') return '对'
  if (v === 'SKIP') return '跳过'
  if (v === 'WRONG' || v === 'ERR') return '错'
  return v || '记录'
}
function attemptAnswerText(a: any): string {
  const r = (a?.recognizedAnswer && String(a.recognizedAnswer).trim()) ? String(a.recognizedAnswer) : String(a?.content_md || a?.contentMd || '')
  return r.replace(/!\[[^\]]*\]\([^)]*\)(\{width:[^}]*\})?/g, '').replace(/[#>*`]/g, '').trim()
}
function attemptComment(a: any): string {
  const c = a?.noteMd || a?.note_md || a?.comment
  if (c) return String(c)
  const raw = a?.ai_review_json
  if (raw) {
    try { const j = typeof raw === 'string' ? JSON.parse(raw) : raw; return String(j?.comment || j?.noteMd || '') } catch { return String(raw).slice(0, 300) }
  }
  return ''
}
function attemptLostPoints(a: any): string[] {
  const arr = a?.lostPoints || a?.review?.lostPoints
  return Array.isArray(arr) ? arr.map((x: any) => String(x || '').trim()).filter(Boolean) : []
}
function attemptImages(a: any): string[] {
  if (Array.isArray(a?.images) && a.images.length) return a.images.map(String).filter(Boolean)
  const out: string[] = []
  const text = String(a?.content_md || '')
  const re = /!\[[^\]]*\]\(([^)\s]+)\)/g
  let m: RegExpExecArray | null
  while ((m = re.exec(text)) !== null) { if (!out.includes(m[1])) out.push(m[1]) }
  if (a?.images_json) {
    try { const arr = JSON.parse(a.images_json); if (Array.isArray(arr)) arr.forEach((u: any) => { const s = String(u); if (!out.includes(s)) out.push(s) }) } catch { /* ignore */ }
  }
  return out
}
// 卡片头点击展开/收起
function onHeaderClick() { emit('toggle') }
</script>

<template>
  <article ref="rootEl" :id="'qcard-' + item.id" class="aq-card paper-card" :class="['st-' + statusKind, { 'is-open': expanded }]" @pointerdown.capture="emit('activate-timer')" @focusin.capture="emit('activate-timer')">
    <!-- 目录 dentry 头部：不依赖 inode 即可秒显 -->
    <header class="aq-head" @click="onHeaderClick">
      <div class="aq-seq" :class="'bg-' + statusKind">{{ seq }}</div>
      <div class="aq-head-main">
        <div class="aq-badges">
          <b class="aq-qid">第 {{ item.subNo && /^\d+$/.test(String(item.subNo)) ? item.subNo : seq }} 题</b>
          <span class="aq-qid-code">{{ item.qid }}</span>
          <NTag size="tiny" :bordered="false" type="info">{{ qTypeLabel }}</NTag>
          <NTag size="tiny" :bordered="false">{{ item.maxScore }} 分</NTag>
          <NTag v-if="item.chapterName || bookLabel" size="tiny" :bordered="false" type="default">{{ item.chapterName || bookLabel }}</NTag>
          <NTag size="small" round :bordered="false" :type="statusBadge.type">{{ statusBadge.text }}</NTag>
          <span v-if="hasAi && !cardBlind" class="mini-flag ai" title="已有生效的新版 AI 精讲">🤖 AI</span>
          <span v-if="!cardBlind && (myMeta.hasNote || qNotes.length)" class="mini-flag note" title="有我的题目笔记（点击切到笔记模块）" @click.stop="openNoteTab">📝 笔记</span>
          <span v-if="!drillContext && !cardBlind && item.drillState && item.drillState !== 'UNSEEN' && item.drillState !== ''" class="mini-flag drill">复现：{{ drillStateText }}</span>
          <span v-if="stayText || isTimingNow" class="mini-flag stay" :class="{ 'is-timing': isTimingNow }" :title="isTimingNow ? '本题正在计时（点击其它题卡可切换计时）' : '本题累计用时（点击卡片切换计时到此题）'">⏱ {{ stayText || '0s' }}</span>
        </div>
        <div v-if="!expanded && item.stemBrief" class="aq-brief">{{ item.stemBrief }}</div>
      </div>
      <div class="aq-head-ops" @click.stop>
        <FavoriteButton :question-id="Number(item.id)" :starred="!!myMeta.starred" variant="star" @changed="onFavChanged" />
        <NButton size="tiny" quaternary :title="expanded ? '收起题卡' : '展开题卡（加载完整解析与讲评）'" @click="emit('toggle')">
          <AppIcon :name="expanded ? 'ChevronUp' : 'ChevronDown'" :size="16" />
        </NButton>
      </div>
    </header>

    <!-- 展开态：inode 内容体按需加载 -->
    <div v-if="expanded" class="aq-body">
      <div v-if="!detail && loadingDetail" class="aq-loading">
        <NSkeleton :rows="5" animated />
        <div class="muted-sm" style="margin-top:8px">正在读取题目完整内容（inode #{{ item.id }}）…</div>
      </div>
      <div v-else-if="!detail" class="aq-loading">
        <AppEmpty size="small" description="题目内容尚未加载">
          <template #extra><NButton size="small" type="primary" @click="emit('need-inode')">立即加载</NButton></template>
        </AppEmpty>
      </div>

      <div v-else class="aq-split">
        <!-- 左列：题干与原卷选项 -->
        <section class="aq-stem-col">
          <div class="aq-col-title">原卷题干 <span class="aq-qid-note">{{ item.qid }}</span></div>
          <div v-if="drillContext && canAnswer && drillDraft" class="aq-reanswer-bar">
            正在重新作答：作答区已暂时清空并回到未复现外观（不显示正确答案与旧判卷内容），提交前四态保持「{{ drillHeldStateLabel }}」不变；点「提交判分」后才会写入新作答记录并更新四态。
          </div>
          <div class="aq-stem-md"><MarkdownView :text="detail.stemMd" /><QuestionFigures :figures="detail.figures" /></div>

          <!-- 选择题 / 多选题选项：直接点选作答，自动保存到当前批次 -->
          <div v-if="opts.length" class="aq-opts" :class="{ clickable: canAnswer }">
            <div
              v-for="o in opts" :key="o.label"
              class="aq-opt"
              :class="{
                'is-correct': showGradedStyle && correctLetterSet.has(o.label),
                'is-mine': !showGradedStyle && myLetterSet.has(o.label),
                'is-mine-wrong': showGradedStyle && myLetterSet.has(o.label) && !correctLetterSet.has(o.label),
                'is-mine-right': showGradedStyle && myLetterSet.has(o.label) && correctLetterSet.has(o.label),
                readonly: !canAnswer,
              }"
              @click="onOptClick(o.label)"
            >
              <div class="aq-opt-main">
                <span class="aq-opt-letter">{{ o.label }}</span>
                <OptionContent :text="o.text" :html="o.html" :img="o.img" compact class="aq-opt-md" />
              </div>
              <div v-if="myLetterSet.has(o.label) || (showGradedStyle && correctLetterSet.has(o.label))" class="opt-tags">
                <em v-if="myLetterSet.has(o.label)" class="opt-tag mine">{{ showGradedStyle ? '我的作答' : '已选' }}</em>
                <em v-if="showGradedStyle && correctLetterSet.has(o.label)" class="opt-tag right">正确答案</em>
              </div>
            </div>
          </div>

          <!-- 填空 / 解答题文本作答（选择题无选项时兜底填字母） -->
          <div v-if="!drillIsChoice || !opts.length" style="margin-top:12px" @dragover.prevent @drop="onAnswerAreaDrop" @paste="onAnswerAreaPaste">
            <NInput
              v-if="canAnswer"
              :value="textDraftInput"
              :type="isMultiLineInput ? 'textarea' : 'text'"
              :rows="isMultiLineInput ? 4 : 1"
              :placeholder="drillIsChoice ? '填写选项字母（多选连写如 AC）' : (isMultiLineInput ? '输入作答过程或关键步骤，支持 Markdown，也可直接粘贴截图（自动保存）…' : '填写答案（多空按顺序分隔），支持粘贴/拖入图片，自动保存…')"
              @update:value="onTextAnswer"
            />
            <ImageAnswerInput
              v-if="canAnswer"
              ref="imageInputRef"
              style="margin-top:10px"
              :model-value="answerImages"
              @update:model-value="onAnswerImagesChange"
            />
            <div v-if="!canAnswer && currentDraft" class="my-ans-box">
              <div class="my-ans-label">{{ drillContext && drillLocked ? '本次作答（只读）：' : '本批次作答：' }}</div>
              <MarkdownView :text="currentDraft" compact />
            </div>
            <div v-if="!canAnswer && !currentDraft && drillContext" class="muted-sm" style="margin-top:12px">{{ drillStateIsSkip ? '本题已跳过（跳过不算作答、不写作答历史）；点上方「撤回跳过」可回到未复现继续作答' : '（本次提交未填写文字作答）' }}</div>
          </div>

          <div class="aq-stem-ops">
            <span v-if="canAnswer" class="muted-sm" style="font-size:12px">
              {{ drillContext ? (drillIsChoice ? '点击选项选择作答，完成后点上方「提交判分」' : '输入答案自动保存草稿，完成后点上方「提交判分」') : (drillIsChoice ? `当前已选：${myLetters || '未选'} · 点击选项作答并自动保存` : '输入答案自动保存到当前批次') }}
            </span>
            <span v-else class="muted-sm" style="font-size:12px">{{ drillContext && drillLocked ? '已提交锁定 · 作答原文不可更改（点上方「重新作答」只暂时清空作答框，提交前四态不变）' : '已封存批次只读回看' }}</span>
            <span style="flex:1"></span>
            <span v-if="gradingItem" class="aq-task-pill grade">{{ drillIsChoice || item.qType === 'fill' ? '判卷中…' : 'AI 判卷中…' }}</span>
            <NButton v-if="canAnswer" size="tiny" type="primary" secondary :loading="itemGrading" @click.stop="emit('grade-item', !drillIsChoice && item.qType !== 'fill')">
              {{ answerImages.length && !drillIsChoice ? 'AI 看图判本题' : (!drillIsChoice && item.qType !== 'fill' ? 'AI 判本题' : '判本题') }}
            </NButton>
            <NButton v-if="!cardBlind" size="tiny" quaternary @click.stop="emit('open-detail', item.id)">题目档案</NButton>
          </div>
        </section>

        <!-- 右列：旧版全功能双区胶囊子模块导航 -->
        <section class="aq-mod-col">
          <!-- 首刷盲答面板：只显示本批次作答与得分数字，绝不渲染答案/解析/标签/历史 -->
          <template v-if="cardBlind">
            <div class="qmodtabs-wrap">
              <div class="qmodtabs-row">
                <button type="button" class="qmod-tab core on">{{ drillContext ? '本次作答' : '本批次作答' }}</button>
                <NTag size="tiny" :bordered="true" :type="drillContext ? 'default' : undefined" :color="drillContext ? undefined : { color: 'var(--st-part-bg)', textColor: 'var(--st-part-text)', borderColor: 'var(--st-part-border)' }">{{ drillContext ? '未复现' : '首刷作答中' }}</NTag>
              </div>
            </div>
            <div class="aq-pane-body">
              <div class="judge-top">
                <div class="jt-score">
                  <span class="jt-lab">{{ drillContext ? '本次得分' : '本批次得分' }}</span>
                  <b class="txt-blank">{{ showGradedStyle && rec.score !== undefined && rec.score !== null ? rec.score : '—' }}</b>
                  <span class="jt-max">/ {{ rec.maxScore || item.maxScore }} 分</span>
                  <NTag v-if="modifiedAfterGrade" size="tiny" type="warning" :bordered="false" style="margin-left:6px">已改答案，待重判</NTag>
                </div>
              </div>
              <div class="my-answer-strip">
                <b>{{ drillContext ? '我的作答：' : '本批次作答：' }}</b>
                <span v-if="myLetters" class="c-mine">{{ myLetters }}（已选）</span>
                <MarkdownView v-else-if="currentDraft" :text="String(currentDraft)" compact />
                <span v-else class="muted-sm">尚未作答</span>
              </div>
              <div class="muted-sm" style="padding:8px 2px; line-height:1.7">
              <template v-if="drillContext">当前为「未复现」作答草稿：可直接作答（支持粘贴/拖入截图），完成后点上方「提交判分」或题干下方「判本题」；提交后四态更新为「对」或「错」并锁定原文，提交前不显示官方答案。</template>
              <template v-else>本题尚未判分：作答框支持直接粘贴截图（Ctrl+V）、拖入图片文件或点「选图片」上传，上传后点左下「AI 看图判本题」即可看图判分。本题一经判分就会立即显示官方答案、解析与全部资料页签。</template>
            </div>
            </div>
          </template>
          <template v-else>
          <div class="qmodtabs-wrap is-line-tabs">
            <NTabs v-model:value="activeTab" type="line" size="small" :animated="false" class="qmod-ntabs">
              <NTab name="judge" label="判卷依据" />
              <NTab name="official" label="官方答案与评分" />
              <NTab name="src" label="资料与标签" />
              <NTab name="hist" label="历史" />
              <NTab name="note">
                <span class="qmod-tab-label">笔记<em v-if="myMeta.hasNote || qNotes.length" class="qmod-dot note" /></span>
              </NTab>
              <NTab name="tutor">
                <span class="qmod-tab-label" :title="aiGenerating ? '本题 AI 精讲正在生成中…' : 'AI 精讲'">
                  AI 精讲<em v-if="aiGenerating" class="qmod-dot pulse" /><em v-else-if="hasAi" class="qmod-dot" />
                </span>
              </NTab>
            </NTabs>
          </div>

          <div class="aq-pane-body" :class="{ 'is-tutor': activeTab === 'tutor' }">
            <!-- 判卷模块（四要素） -->
            <div v-if="activeTab === 'judge'" class="pane-judge">
              <div class="judge-top">
                <div class="jt-score">
                  <span class="jt-lab">{{ drillContext ? '本次复现得分' : '本批次得分' }}</span>
                  <b :class="'txt-' + statusKind">{{ showGradedStyle && rec.score !== undefined && rec.score !== null ? rec.score : '—' }}</b>
                  <span class="jt-max">/ {{ rec.maxScore || item.maxScore }} 分</span>
                  <NTag v-if="modifiedAfterGrade" size="tiny" type="warning" :bordered="false" style="margin-left:6px">已改答案，重判后更新</NTag>
                </div>
                <div class="jt-ops">
                  <span v-if="rec.gradedAt && showGradedStyle" class="muted-sm">判于 {{ String(rec.gradedAt).slice(0, 16).replace('T', ' ') }}</span>
                  <NButton v-if="canEditJudgeNote" size="small" secondary @click="openNoteEdit">编辑讲评</NButton>
                  <NButton v-if="!drillContext ? canAnswer : (isGraded && !readonlySnapshot && !canAnswer)" size="small" secondary @click="openScoreModal">手动改分</NButton>
                </div>
              </div>
              <NAlert v-if="latestPdfUrl" type="success" :bordered="false" style="margin-bottom:12px">
                已手动核定 {{ latestScoreText }}（原四要素讲评已保留），<a :href="latestPdfUrl" target="_blank" rel="noopener" style="color:var(--brand); font-weight:600; text-decoration:underline">打开本次批改 PDF 报告 ↗</a>
              </NAlert>

              <div v-if="drillContext && canAnswer && sessionItem && sessionItem.userAnswer" class="my-answer-strip">
                <b>已提交存档（只读）：</b>
                <MarkdownView :text="String(sessionItem.userAnswer)" compact />
              </div>
              <div v-if="currentDraft" class="my-answer-strip">
                <b>{{ drillContext ? (canAnswer ? '正在重答的草稿：' : '本次作答：') : '本批次作答：' }}</b>
                <template v-if="drillIsChoice && myLetters">
                  <span v-if="!showGradedStyle" class="c-mine">{{ myLetters }}（已选，待判卷）</span>
                  <span v-else :class="myLetters === correctLetters ? 'c-green' : 'c-red'">{{ myLetters }}{{ myLetters === correctLetters ? '（正确）' : `（正确答案 ${correctLetters || '—'}）` }}</span>
                </template>
                <MarkdownView v-else :text="String(currentDraft)" compact />
              </div>

              <!-- 本人修订过的讲评：完全按修订稿 Markdown 原样渲染，不再自动拆分/套用四要素卡片样式 -->
              <template v-if="judgeNoteEdited">
                <div v-if="String(rec.noteMd || '').trim()" class="judge-note-plain">
                  <MarkdownView :text="rec.noteMd" compact />
                </div>
                <div v-else class="muted-sm" style="padding:8px 2px">讲评内容为空，可点「编辑讲评」补充。</div>
              </template>
              <template v-else>
                <template v-if="noteSections.length">
                  <div v-for="(s, i) in noteSections" :key="i" class="four-card" :class="'fc-' + s.kind">
                    <div class="fc-title">{{ s.icon }} {{ s.title }}</div>
                    <MarkdownView :text="s.body" compact />
                  </div>
                </template>
                <div v-else-if="rec.noteMd" class="four-card fc-judge">
                  <div class="fc-title">📝 判卷诊断与讲评</div>
                  <MarkdownView :text="rec.noteMd" compact />
                </div>

                <div v-if="judgeNoteTail" class="review-extra judge-note-tail">
                  <MarkdownView :text="judgeNoteTail" compact />
                </div>

                <div v-if="reviewExtra" class="review-extra">
                  <div class="muted-sm" style="margin-bottom:4px; font-weight:600">详细判分解析</div>
                  <MarkdownView :text="reviewExtra" compact />
                </div>
                <div v-if="extraLostPoints.length" class="four-card fc-loss" style="margin-top:10px">
                  <div class="fc-title">🔍 具体失分点</div>
                  <ol class="diag-lost-list"><li v-for="(p, i) in extraLostPoints" :key="i">{{ p }}</li></ol>
                </div>
                <div v-if="!noteSections.length && !rec.noteMd && !reviewExtra && !judgeNoteTail" class="muted-sm" style="padding:8px 2px">
                  {{ showGradedStyle ? '本题已判分，暂无四要素讲评文字；可切到「官方答案与评分」核对解析。' : '作答后点击题干下方「判本题」或右上角「判卷」出分；判错的题目会自动进入错题库。' }}
                </div>
              </template>
            </div>

            <!-- 官方答案与参考解析模块（保留原录入解析与自定义模块，不被 AI 精讲覆盖） -->
            <div v-else-if="activeTab === 'official'">
              <div class="mod-src-line"><NTag size="tiny" type="primary" :bordered="false">官方答案锚点</NTag><span>判卷与核对以官方答案为准</span></div>
              <MarkdownView v-if="detail.answerMd" :text="detail.answerMd" />
              <AppEmpty v-else size="small" description="题库暂无录入官方答案文本" />
              <div v-if="detail.analysisMd && String(detail.analysisMd).trim()" style="margin-top:14px; padding-top:12px; border-top:1px dashed var(--border-soft)">
                <div class="muted-sm" style="margin-bottom:8px; font-weight:700">原录入参考解析</div>
                <MarkdownView :text="detail.analysisMd" />
              </div>
            </div>

            <!-- 资料 -->
            <div v-else-if="activeTab === 'src'">
              <NDescriptions bordered size="small" :column="1">
                <NDescriptionsItem label="inode 编号">#{{ detail.id }}（系统内部唯一标识，非试卷年份）</NDescriptionsItem>
                <NDescriptionsItem label="原题号 / 题型">{{ detail.qid }} · {{ qTypeLabel }} · 满分 {{ detail.maxScore }} 分</NDescriptionsItem>
                <NDescriptionsItem label="科目 / 书目">{{ bookLabel || '—' }}</NDescriptionsItem>
                <NDescriptionsItem label="章节">{{ detail.chapterName || '—' }}</NDescriptionsItem>
                <NDescriptionsItem v-if="cleanPart" label="卷面位置">{{ cleanPart }}</NDescriptionsItem>
                <NDescriptionsItem label="挂载视图">
                  <span v-if="(detail.mountedViews || []).length">
                    <NTag v-for="(v, i) in detail.mountedViews" :key="i" size="small" :bordered="false" style="margin:2px 4px 2px 0">{{ v.name || v.view_name || v.title || v.viewKey || v }}</NTag>
                  </span>
                  <span v-else class="muted-sm">暂未挂载到其它视图</span>
                </NDescriptionsItem>
                <NDescriptionsItem v-if="(detail.banks || []).length" label="所在题库">
                  <NTag v-for="(b, i) in detail.banks" :key="i" size="small" type="info" :bordered="false" style="margin:2px 4px 2px 0">{{ b.name || b }}</NTag>
                </NDescriptionsItem>
              </NDescriptions>
              <div style="margin-top:14px">
                <div class="muted-sm" style="margin-bottom:6px; font-weight:600">标签</div>
                <div v-if="(detail.tags || item.tags || []).length" style="margin-bottom:8px; display:flex; gap:6px; flex-wrap:wrap">
                  <span v-for="tg in (detail.tags || item.tags || [])" :key="tg.id || tg.name" :style="{ borderColor: tg.color || 'var(--border-soft)', color: tg.color || 'var(--ink-text)' }" style="border:1px solid; border-radius:999px; padding:2px 10px; font-size:12px">{{ tg.name }}</span>
                </div>
                <NSelect v-model:value="selTags" multiple filterable :options="tagOptions" placeholder="选择我的标签（可在「标签管理」中新建）" />
                <NButton size="small" type="primary" secondary style="margin-top:8px" :loading="tagSaving" @click="saveTags">保存标签</NButton>
              </div>
            </div>

            <!-- 历史 -->
            <div v-else-if="activeTab === 'hist'">
              <NDescriptions bordered size="small" :column="1">
                <NDescriptionsItem label="首刷判卷状态">{{ rec.graded ? `${rec.score}/${rec.maxScore} 分（${statusKind === 'right' ? '答对' : statusKind === 'part' ? '部分得分' : '失分'}）` : '未判卷' }}</NDescriptionsItem>
                <NDescriptionsItem label="首刷判卷时间">{{ rec.gradedAt ? String(rec.gradedAt).replace('T', ' ').slice(0, 19) : '—' }}</NDescriptionsItem>
                <NDescriptionsItem label="当前复现四态">{{ drillStateText }}</NDescriptionsItem>
                <NDescriptionsItem label="累计停留时长">{{ item.staySeconds }} 秒</NDescriptionsItem>
              </NDescriptions>
              <div style="margin-top:12px">
                <NButton v-if="!drillContext" size="small" secondary :loading="resetLoading" @click="resetDrillState">重置复现状态</NButton>
                <span class="muted-sm" :style="!drillContext ? 'margin-left:8px' : ''">{{ drillContext ? '首刷与复现记录合并显示如下；重新作答请点题卡上方「重新作答」，提交前四态不变，作答历史不会删除。' : '二刷作答只写复现历史，绝不覆盖首刷档案' }}</span>
              </div>
              <div v-if="(detail.recentAttempts || []).length" style="margin-top:12px">
                <div class="muted-sm" style="font-weight:600; margin-bottom:8px">作答历史（首刷与复现）</div>
                <div v-for="(a, i) in detail.recentAttempts.slice(0, 20)" :key="i" class="att-card">
                  <div class="att-head">
                    <NTag size="tiny" :type="attemptTagType(a)" :bordered="false">{{ attemptTagText(a) }}</NTag>
                    <NTag size="tiny" :type="a.sourceLabel === '首刷' ? 'info' : 'primary'" :bordered="false">{{ a.sourceLabel || '复现' }}</NTag>
                    <span v-if="a.score !== null && a.score !== undefined" class="muted-sm">得分 {{ a.score }}<template v-if="a.maxScore"> / {{ a.maxScore }}</template> 分</span>
                    <span class="muted-sm">{{ String(a.created_at || a.createdAt || '').replace('T', ' ').slice(0, 19) }}</span>
                  </div>
                  <div v-if="attemptAnswerText(a)" class="att-answer">作答：{{ attemptAnswerText(a) }}</div>
                  <NImageGroup v-if="attemptImages(a).length" class="att-imgs">
                    <NImage v-for="(u, ui) in attemptImages(a)" :key="ui" :src="u" width="96" height="72" object-fit="contain" style="border:1px solid var(--border-soft);border-radius:6px;background:var(--img-paper)" />
                  </NImageGroup>
                  <div v-if="attemptComment(a)" class="att-note">{{ attemptComment(a) }}</div>
                  <ul v-if="attemptLostPoints(a).length" class="att-loss">
                    <li v-for="(lp, li) in attemptLostPoints(a)" :key="li">{{ lp }}</li>
                  </ul>
                </div>
              </div>
              <AppEmpty v-else size="small" description="暂无作答历史；首刷判卷或复现提交后都会记录在这里" style="padding:16px 0" />
            </div>

            <!-- 笔记（与题目绑定，统一走笔记模块；仅本人可见） -->
            <div v-else-if="activeTab === 'note'">
              <div v-if="!editingNote">
                <div v-if="qNotes.length" class="muted-sm" style="font-weight:600; margin-bottom:6px">我的笔记（{{ qNotes.length }}）</div>
                <div v-if="qNotes.length" class="qnote-list">
                  <div v-for="n in qNotes" :key="n.id" class="qnote-item">
                    <div class="qnote-head">
                      <b class="qnote-title">{{ n.title }}</b>
                      <span v-if="(n.questionCount || 1) > 1" class="muted-sm">关联 {{ n.questionCount }} 题</span>
                      <span class="muted-sm" style="margin-left:auto">{{ String(n.updatedAt || '').replace('T', ' ').slice(5, 16) }}</span>
                      <NButton size="tiny" quaternary @click="startEditNote(n)">编辑</NButton>
                      <NButton size="tiny" quaternary type="error" @click="removeNote(n)">删除</NButton>
                    </div>
                    <MarkdownView :text="n.contentMd" compact />
                  </div>
                </div>
                <AppEmpty v-else size="small" description="这道题还没有笔记。写一篇会自动绑定本题，仅你自己可见" style="padding:18px 0" />
                <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap; margin-top:6px">
                  <NButton size="small" type="primary" secondary @click="startCreateNote">+ 写一篇笔记</NButton>
                  <NButton size="small" quaternary @click="router.push({ path: '/notes', query: { questionId: item.id } })">在笔记模块中查看本题笔记</NButton>
                </div>
                <div class="muted-sm" style="margin-top:8px; font-size:12px">笔记为私人笔记，仅自己可见；一篇笔记可关联多道题，可在「笔记」模块统一管理。</div>
              </div>
              <div v-else class="qnote-editor">
                <NInput v-model:value="noteTitle" size="small" maxlength="200" placeholder="笔记标题（留空则取正文首行）" style="margin-bottom:8px" />
                <MdEditor v-model="noteDraft" height="340px" />
                <div class="muted-sm" style="margin-top:6px">{{ editingNoteId ? '保存会更新这篇笔记，它关联的其他题目不受影响' : '保存后自动绑定当前题目；之后可在笔记模块继续关联其他题目' }}</div>
                <div style="margin-top:8px; display:flex; gap:8px">
                  <NButton size="small" type="primary" :loading="noteSaving" @click="saveNote">保存笔记</NButton>
                  <NButton size="small" @click="editingNote = false">取消</NButton>
                </div>
              </div>
            </div>

            <!-- 全新 AI 精讲面板（块序列讲义 + DAG 过程可观测 + 版本回滚） -->
            <div v-else-if="activeTab === 'tutor'">
              <TutorPanel :question-id="item.id" :has-question-image="hasStemImage" @settled="emit('directory-dirty')" @busy-change="emit('tutor-busy-change')" />
            </div>
          </div>
          </template>
        </section>
      </div>
    </div>

    <!-- 手动改分弹窗 -->
    <NModal v-model:show="showScoreModal" preset="card" title="手动核定得分" style="width:380px" :bordered="false">
      <div style="margin: 10px 0 6px" class="muted-sm">调整后的得分（满分 {{ rec.maxScore || item.maxScore }}）：</div>
      <NInputNumber v-model:value="scoreVal" :min="0" :max="Number(rec.maxScore || item.maxScore)" :precision="1" style="width:100%" />
      <p class="muted-sm" style="margin-top:10px">{{ drillContext ? '复现手动核定会追加一条新留档并更新全局四态：保留上次作答原文与讲评，历史留档不删除。' : '只更新得分与对错标记，原有的四要素判卷讲评与作答内容会完整保留。' }}</p>
      <template #footer>
        <div style="display:flex; justify-content:flex-end; gap:8px">
          <NButton size="small" @click="showScoreModal = false">取消</NButton>
          <NButton size="small" type="primary" :loading="scoreSaving" @click="saveManualScore">确认改分</NButton>
        </div>
      </template>
    </NModal>

    <!-- 判卷诊断与讲评编辑弹窗：整块 Markdown 编辑 + 与判卷依据页同源的实时预览 -->
    <NModal v-model:show="showNoteModal" preset="card" title="编辑判卷诊断与讲评" style="width:min(1160px, 96vw)" :bordered="false">
      <div class="note-edit-head">
        <p class="muted-sm" style="margin:0; line-height:1.7">
          以下已载入本题「判卷依据」整块分析：四要素讲评、详细判分解析（原 HTML 已转为 Markdown 表格/段落）与具体失分点，均支持 Markdown 编辑与粘贴外部批改报告。保存后按修订稿 Markdown <b>原样渲染</b>（标题、加粗、列表、表格、公式等样式由你写的 Markdown 决定，不再自动拆成彩色卡片），且只更新讲评文字，<b>不改动得分、对错、作答原文与批次封存状态</b>。
        </p>
        <NRadioGroup v-model:value="noteEditMode" size="small" class="note-edit-mode">
          <NRadioButton value="edit">编辑</NRadioButton>
          <NRadioButton value="split">分屏预览</NRadioButton>
          <NRadioButton value="preview">预览</NRadioButton>
        </NRadioGroup>
      </div>
      <div class="note-edit-grid" :class="'mode-' + noteEditMode">
        <div v-show="noteEditMode !== 'preview'" class="note-edit-pane">
          <MdEditor v-model="noteEditVal" height="480px" :hide-preview-toggle="true" placeholder="填写或粘贴本题整块判卷诊断与讲评（支持 Markdown 标题、列表、表格、LaTeX 公式与图片）…" />
        </div>
        <div v-if="noteEditMode !== 'edit'" class="note-preview-pane">
          <div class="note-preview-title muted-sm">预览 · 判卷依据页最终展示效果</div>
          <div class="note-preview-scroll judge-note-preview">
            <div v-if="noteEditVal.trim()" class="judge-note-plain">
              <MarkdownView :text="noteEditVal" compact />
            </div>
            <AppEmpty v-else size="small" description="暂无讲评内容，可在左侧直接输入 Markdown" />
          </div>
        </div>
      </div>
      <template #footer>
        <div style="display:flex; justify-content:flex-end; gap:8px">
          <NButton size="small" @click="showNoteModal = false">取消</NButton>
          <NButton size="small" type="primary" :loading="noteEditSaving" @click="saveNoteEdit">保存讲评</NButton>
        </div>
      </template>
    </NModal>
  </article>
</template>

<style scoped>
.aq-card { margin-bottom: 14px; overflow: hidden; transition: border-color .2s, box-shadow .2s; scroll-margin-top: var(--qs-card-anchor, 84px); }
.aq-card.is-open { box-shadow: 0 8px 26px rgba(25, 48, 42, .06); }
.aq-head { display: flex; align-items: center; gap: 12px; padding: 13px 18px; cursor: pointer; user-select: none; }
.aq-card.is-open .aq-head { border-bottom: 1px solid var(--border-soft); background: var(--paper-bg); }
.aq-seq { width: 38px; height: 38px; border-radius: 10px; display: flex; align-items: center; justify-content: center; font-weight: 700; font-size: 14px; flex-shrink: 0; font-family: var(--font-serif); }
.bg-right { background: var(--st-right-bg); color: var(--st-right-text); }
.bg-part { background: var(--st-part-bg); color: var(--st-part-text); }
.bg-wrong { background: var(--st-wrong-bg); color: var(--st-wrong-text); }
.bg-blank { background: var(--paper-bg-soft); color: var(--ink-secondary); }
.aq-head-main { flex: 1; min-width: 0; }
.aq-badges { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.aq-qid { font-size: 15px; color: var(--ink-primary); }
.aq-qid-code { font-size: 11.5px; color: var(--ink-muted); font-family: Consolas, monospace; }
.aq-brief { margin-top: 5px; font-size: 12.5px; color: var(--ink-secondary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mini-flag { font-size: 11px; padding: 1px 7px; border-radius: 99px; background: var(--paper-bg-soft); color: var(--ink-secondary); cursor: default; }
.mini-flag.note { color: var(--brand); cursor: pointer; background: rgba(46, 120, 102, .1); }
.mini-flag.ai { color: var(--brand); background: color-mix(in srgb, var(--brand) 12%, transparent); }
.mini-flag.stay { font-variant-numeric: tabular-nums; }
.mini-flag.drill { color: var(--st-right-text); }
.aq-head-ops { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }

.aq-loading { padding: 24px; }
.aq-split { display: grid; grid-template-columns: minmax(0, 5fr) minmax(0, 7fr); gap: 0; align-items: start; }
@media (max-width: 1180px) { .aq-split { grid-template-columns: minmax(0, 1fr); } .aq-mod-col { border-left: none !important; border-top: 1px solid var(--border-soft); } }
.aq-stem-col { padding: 18px 22px; border-right: 1px dashed var(--border-soft); min-width: 0; }
.aq-col-title { font-size: 12.5px; font-weight: 700; color: var(--brand); margin-bottom: 10px; display: flex; justify-content: space-between; }
.aq-stem-md { padding-bottom: 8px; }

.aq-opts { margin-top: 10px; display: flex; flex-direction: column; gap: 8px; }
.aq-opt { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; padding: 9px 13px; border-radius: 9px; background: var(--paper-bg); border: 1.5px solid var(--border-soft); transition: border-color .15s, background .15s; }
.aq-opts.clickable .aq-opt { cursor: pointer; }
.aq-opts.clickable .aq-opt:hover { border-color: var(--brand); background: var(--brand-soft); }
.aq-opts.clickable .aq-opt.is-mine:hover, .aq-opts.clickable .aq-opt.is-mine-right:hover { border-color: var(--st-mine-border, var(--brand)); background: var(--st-mine-bg); }
.aq-opts.clickable .aq-opt.is-mine-wrong:hover { border-color: var(--st-wrong-border); background: var(--st-wrong-bg); }
.aq-opts.clickable .aq-opt.is-correct:hover:not(.is-mine-right):not(.is-mine-wrong) { border-color: var(--st-right-border); background: var(--st-right-bg); }
.aq-opt.is-correct { border-color: var(--st-right-border); background: var(--st-right-bg); }
.aq-opt.is-mine { border-color: var(--st-mine-border); background: var(--st-mine-bg); }
.aq-opt.is-mine-right { border-color: var(--st-right-border); background: var(--st-right-bg); }
.aq-opt.is-mine-wrong { border-color: var(--st-wrong-border); background: var(--st-wrong-bg); }
.aq-opt.is-picked { border-color: var(--brand); background: var(--brand-soft); }
.aq-opt-md { flex: 1; min-width: 0; }
.aq-opt-main { display: flex; align-items: flex-start; gap: 10px; flex: 1; min-width: 0; }
.aq-opt-letter { flex-shrink: 0; width: 24px; height: 24px; border-radius: 6px; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); font-weight: 700; font-size: 12.5px; display: inline-flex; align-items: center; justify-content: center; color: var(--ink-secondary); }
.opt-tags { display: flex; flex-direction: column; gap: 4px; align-items: flex-end; flex-shrink: 0; }
.opt-tag { font-style: normal; font-size: 11px; padding: 2px 8px; border-radius: 99px; white-space: nowrap; font-weight: 600; }
.opt-tag.mine { background: var(--st-mine-bg); color: var(--st-mine-text); border: 1px solid var(--st-mine-border); }
.opt-tag.right { background: var(--st-right-bg); color: var(--st-right-text); border: 1px solid var(--st-right-border); }

.my-ans-box { margin-top: 12px; background: var(--paper-bg); border-radius: 8px; padding: 9px 12px; font-size: 13px; }
.aq-reanswer-bar { margin: 6px 0 8px; padding: 6px 10px; border-radius: 8px; font-size: 12px; line-height: 1.5; color: var(--brand); background: var(--brand-soft); border: 1px solid var(--brand-border); }
.my-ans-label { font-weight: 600; color: var(--ink-secondary); font-size: 12px; margin-bottom: 2px; }
.drill-box { margin-top: 14px; padding: 12px; border-radius: 10px; background: var(--brand-soft); border: 1px dashed var(--brand); }
.drill-btns { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 10px; }
.drill-res { margin-top: 8px; font-size: 13px; font-weight: 600; }
.drill-res.ok { color: var(--st-right-text); } .drill-res.no { color: var(--st-wrong-text); }
.aq-stem-ops { display: flex; align-items: center; gap: 8px; margin-top: 12px; flex-wrap: wrap; }

/* 右列双区胶囊标签 */
.aq-mod-col { min-width: 0; border-left: 0; }
.qmodtabs-wrap { padding: 12px 18px 8px; background: var(--paper-card); border-bottom: 1px solid var(--border-soft); display: flex; flex-direction: column; gap: 6px; }
.qmodtabs-row { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding-bottom: 2px; }
.mod-grp-lab { font-size: 10.5px; color: var(--ink-muted); background: var(--paper-bg-soft); padding: 2px 7px; border-radius: 4px; flex-shrink: 0; letter-spacing: .5px; }
.qmod-tab {
  flex-shrink: 0; border: 1px solid transparent; background: var(--paper-bg-soft); color: var(--ink-secondary);
  border-radius: 99px; padding: 4px 12px; font-size: 12.5px; cursor: pointer; transition: all .15s;
  max-width: 170px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; position: relative;
}
.qmod-tab.core { font-weight: 600; }
.qmod-tab.empty { border-style: dashed; border-color: var(--border-soft); background: transparent; }
.qmod-tab:hover { color: var(--brand); border-color: var(--brand-border); }
.qmod-tab.on { background: var(--brand) !important; color: var(--on-brand) !important; border-color: var(--brand) !important; font-weight: 600; }
.qmod-tab .dot { position: absolute; top: 3px; right: 4px; width: 5px; height: 5px; border-radius: 50%; background: var(--st-part-text); }
/* 右列 Naive UI 横线页签：缩窄页签间距与字号，保证 6 个页签（含 AI 精讲）在常见宽度下全部可见、不横向裁切；AI 精讲不再单独用紫色 */
.qmodtabs-wrap.is-line-tabs { padding: 2px 12px 0; border-bottom: none; }
.qmod-ntabs :deep(.n-tabs-tab) { font-size: 12px; padding: 6px 0; }
.qmod-ntabs :deep(.n-tabs-tab-pad) { width: 8px !important; }
.qmod-ntabs :deep(.n-tabs-tab__label) { white-space: nowrap; }
.qmod-tab-label { display: inline-flex; align-items: center; gap: 5px; }
.qmod-dot { display: inline-block; width: 5px; height: 5px; border-radius: 50%; background: var(--brand); opacity: .85; }
.qmod-dot.note { background: var(--st-part-text); }
.qmod-dot.pulse { animation: aqDotPulse 1.3s ease-in-out infinite; }
.aq-qid-note { font-size: 11.5px; font-weight: 400; color: var(--ink-muted); font-family: Consolas, monospace; }
.aq-task-pill { display: inline-flex; align-items: center; font-size: 11px; line-height: 20px; padding: 0 8px; border-radius: 99px; white-space: nowrap; font-weight: 600; }
.aq-task-pill.grade { background: var(--st-right-bg); color: var(--st-right-text); border: 1px solid var(--st-right-border); animation: aqPillPulse 1.5s ease-in-out infinite; }
.aq-task-pill.ai { background: var(--st-mine-bg); color: var(--st-mine-text); border: 1px solid var(--st-mine-border); animation: aqPillPulse 1.7s ease-in-out infinite; }
@keyframes aqDotPulse { 0%,100% { box-shadow: 0 0 0 1px var(--st-mine-border), 0 0 3px var(--st-mine-border); opacity: .75; } 50% { box-shadow: 0 0 0 3px var(--st-mine-border), 0 0 10px var(--st-mine-text); opacity: 1; } }
@keyframes aqPillPulse { 0%,100% { opacity: .78; } 50% { opacity: 1; } }

.aq-pane-body { padding: 16px 20px; max-height: min(58vh, 520px); overflow-y: auto; overscroll-behavior-y: auto; }
.aq-pane-body.is-tutor { max-height: min(54vh, 500px); padding-top: 10px; }
.judge-top { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px; padding: 10px 14px; background: var(--paper-bg); border-radius: 10px; margin-bottom: 12px; }
.jt-score { display: flex; align-items: baseline; gap: 6px; }
.jt-lab { font-size: 12px; color: var(--ink-muted); margin-right: 6px; }
.jt-score b { font-size: 28px; font-family: var(--font-serif); }
.jt-max { font-size: 13px; color: var(--ink-secondary); }
.txt-right { color: var(--st-right-text); } .txt-part { color: var(--st-part-text); } .txt-wrong { color: var(--st-wrong-text); } .txt-blank { color: var(--ink-secondary); }
.jt-ops { display: flex; align-items: center; gap: 10px; }

.my-answer-strip { margin-bottom: 10px; font-size: 13px; padding: 7px 12px; border-radius: 8px; background: var(--st-mine-bg); }
.diag-title { font-weight: 700; font-size: 13px; margin: 12px 0 8px; color: var(--ink-primary); }
.diag-lost-list { margin: 8px 0 0; padding-left: 20px; font-size: 13px; line-height: 1.7; color: var(--ink-primary); }
.diag-lost-list li { margin-bottom: 6px; }
.c-green { color: var(--st-right-text); font-weight: 700; } .c-red { color: var(--st-wrong-text); font-weight: 700; } .c-mine { color: var(--st-mine-text); font-weight: 700; }

.four-card { border-left: 4px solid; border-radius: 0 10px 10px 0; padding: 10px 14px; margin-bottom: 10px; background: var(--paper-bg); }
.fc-title { font-weight: 700; font-size: 13.5px; margin-bottom: 4px; }
.fc-judge { border-color: var(--st-mine-border); background: var(--st-mine-bg); } .fc-judge .fc-title { color: var(--st-mine-text); }
.fc-loss { border-color: var(--st-wrong-border); background: var(--st-wrong-bg); } .fc-loss .fc-title { color: var(--st-wrong-text); }
.fc-path { border-color: var(--st-right-border); background: var(--st-right-bg); } .fc-path .fc-title { color: var(--st-right-text); }
.fc-tip { border-color: var(--st-part-border); background: var(--st-part-bg); } .fc-tip .fc-title { color: var(--st-part-text); }
.fc-plain { border-color: var(--brand); }

.review-extra { margin-top: 10px; padding-top: 10px; border-top: 1px dashed var(--border-soft); font-size: 13px; }
.judge-note-tail :deep(.q-md h1), .judge-note-tail :deep(.q-md h2), .judge-note-tail :deep(.q-md h3) { margin-top: 0; }
.judge-note-plain { padding: 2px 1px; }
.judge-note-plain :deep(.q-md > :first-child) { margin-top: 0; }
.note-edit-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 14px; margin-bottom: 10px; }
.note-edit-mode { flex: none; }
.note-edit-grid.mode-split { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 12px; }
.note-edit-grid.mode-edit, .note-edit-grid.mode-preview { display: block; }
.note-edit-pane { min-width: 0; }
.note-preview-pane { min-width: 0; border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-bg); padding: 10px 12px; }
.note-preview-title { margin-bottom: 8px; font-weight: 600; }
.note-preview-scroll { height: 480px; overflow-y: auto; padding-right: 4px; }
@media (max-width: 860px) {
  .note-edit-head { flex-direction: column; }
  .note-edit-grid.mode-split { grid-template-columns: 1fr; }
  .note-preview-scroll { height: auto; max-height: 340px; }
}
.mod-src-line { display: flex; align-items: center; gap: 8px; font-size: 12.5px; font-weight: 600; color: var(--ink-secondary); margin-bottom: 10px; }
.note-view-card { background: var(--paper-bg); padding: 12px 14px; border-radius: 8px; border: 1px dashed var(--border-soft); }
.related-notes-box { margin-top:14px; padding-top:12px; border-top:1px dashed var(--border-soft); }
.rn-title { font-size:12.5px; font-weight:600; color:var(--ink-secondary); margin-bottom:8px; }
.rn-list { display:flex; flex-direction:column; gap:6px; }
.rn-item { display:flex; align-items:center; gap:6px; padding:7px 10px; border-radius:7px; background:var(--paper-bg-soft); cursor:pointer; font-size:12.5px; }
.rn-item:hover { background:var(--brand-soft); }
.rn-name { flex:1; min-width:0; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; color:var(--ink-primary); }

.ai-ops-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.active-ver-box { font-size: 12px; color: var(--st-right-text); background: var(--st-right-bg); padding: 7px 11px; border-radius: 7px; margin-bottom: 10px; }
.ver-card { border: 1px solid var(--border-soft); border-radius: 8px; padding: 9px 12px; margin-bottom: 8px; }
.ver-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.ver-title { font-weight: 600; font-size: 13px; }
.ver-btns { display: flex; align-items: center; gap: 6px; margin-top: 6px; flex-wrap: wrap; }
.ver-preview { margin-top: 8px; padding-top: 8px; border-top: 1px dashed var(--border-soft); max-height: 420px; overflow-y: auto; }
.ver-blk { margin-bottom: 10px; }
.ver-blk-title { font-weight: 600; font-size: 13px; color: var(--brand); margin-bottom: 4px; }
.att-row { display: flex; align-items: center; gap: 8px; padding: 5px 0; border-bottom: 1px dashed var(--border-soft); font-size: 12px; }

.mini-flag.stay.is-timing { color: var(--nav-accent, #3fa796); background: var(--brand-soft); }
.mini-flag.stay.is-timing::after { content: ''; display: inline-block; width: 5px; height: 5px; border-radius: 50%; background: currentColor; margin-left: 3px; vertical-align: middle; animation: stayPulse 1.6s ease-in-out infinite; }
@keyframes stayPulse { 0%, 100% { opacity: .35; } 50% { opacity: 1; } }
.qnote-list { display: flex; flex-direction: column; gap: 10px; }
.qnote-item { border: 1px solid var(--border-soft); border-radius: 9px; background: var(--paper-card); padding: 10px 12px; }
.qnote-head { display: flex; align-items: center; gap: 7px; flex-wrap: wrap; margin-bottom: 6px; }
.qnote-title { font-size: 13.5px; color: var(--brand); }
.qnote-editor { border: 1px solid var(--border-soft); border-radius: 10px; padding: 10px 12px; background: var(--paper-card); }
.att-card { border: 1px solid var(--border-soft); border-radius: 8px; padding: 8px 10px; margin-bottom: 8px; background: var(--paper-card); }
.att-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 4px; }
.att-answer { font-size: 12.5px; color: var(--ink-primary); white-space: pre-wrap; word-break: break-word; margin: 2px 0 4px; }
.att-imgs { display: flex; gap: 8px; flex-wrap: wrap; margin: 6px 0; }
.att-note { font-size: 12px; color: var(--ink-secondary); white-space: pre-wrap; word-break: break-word; margin-top: 4px; line-height: 1.6; }
.att-loss { margin: 4px 0 0; padding-left: 18px; font-size: 12px; color: var(--st-part-text); }
</style>


