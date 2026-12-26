<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  NButton, NTag, NModal, NInputNumber, NInput, NSelect, NSkeleton, NDescriptions, NDescriptionsItem, NEmpty, NCheckboxGroup, NCheckbox, NAlert, useMessage, useDialog,
} from 'naive-ui'
import { questionApi, studyApi, aiApi } from '@/api'
import { useDanger } from '@/composables/useDanger'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import MarkdownView from './MarkdownView.vue'
import MdEditor from './MdEditor.vue'
import AppIcon from './AppIcon.vue'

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
}>()
const auth = useAuthStore()
const canWriteContent = computed(() => auth.hasPerm('content:write'))
const emit = defineEmits<{
  (e: 'toggle'): void
  (e: 'need-inode'): void
  (e: 'reload-inode'): void
  (e: 'patch-entry', patch: Record<string, any>): void
  (e: 'tick-time', seconds: number): void
  (e: 'open-detail', id: number): void
  (e: 'directory-dirty'): void
}>()

const router = useRouter()
const message = useMessage()
const dialog = useDialog()
const activeTab = ref('judge')

const rec = computed(() => props.detail?.answerRecord || props.item.answerRecord || {})
const myMeta = computed(() => props.detail?.myMeta || props.item.myMeta || {})

const statusKind = computed<'right' | 'part' | 'wrong' | 'blank'>(() => {
  const r = rec.value
  if (!r || !r.graded) return 'blank'
  const got = Number(r.score ?? 0)
  const max = Number(r.maxScore ?? props.item.maxScore ?? 0)
  if (r.isOk || (max > 0 && got >= max)) return 'right'
  if (got > 0) return 'part'
  return 'wrong'
})
const statusBadge = computed(() => {
  const max = Number(rec.value.maxScore ?? props.item.maxScore ?? 0)
  const got = rec.value.score !== undefined && rec.value.score !== null ? Number(rec.value.score) : 0
  if (statusKind.value === 'blank') return { text: '未判卷', type: 'default' as const }
  if (statusKind.value === 'right') return { text: `✓ 对 · ${got}/${max}`, type: 'success' as const }
  if (statusKind.value === 'part') return { text: `◐ ${got}/${max}`, type: 'warning' as const }
  return { text: `✗ 得 ${got}/${max}`, type: 'error' as const }
})
const qTypeLabel = computed(() => props.item.qType === 'choice' ? '选择题' : props.item.qType === 'fill' ? '填空题' : '解答/综合')
const bookLabel = computed(() => ({ ds: '数据结构', co: '组成原理', os: '操作系统', net: '计网', 数学: '数学二' } as any)[props.item.bookName] || props.item.bookName || '')
const cleanPart = computed(() => {
  const p = String(props.item.part || '').trim()
  return p && !/得\s*\d/.test(p) && !/^\d+(\.\d+)?$/.test(p) ? p : ''
})

// ---------------- 停留计时（展开 + 在视口 + 页面在前台才计时，15s 节流落盘） ----------------
const rootEl = ref<HTMLElement | null>(null)
const isVisible = ref(true)
const extraSec = ref(0)
let flushSec = 0
let timer: any = null
let io: IntersectionObserver | null = null

const totalStaySec = computed(() => Number(props.item.staySeconds || 0) + extraSec.value)
const stayText = computed(() => {
  const s = totalStaySec.value
  if (!s) return ''
  return s >= 60 ? `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}` : `${s}s`
})
function flushTimer() {
  if (extraSec.value >= 5) {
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
    if (props.expanded && isVisible.value && document.visibilityState === 'visible') {
      extraSec.value += 1
      if (extraSec.value - flushSec >= 15) { flushSec = extraSec.value; emit('tick-time', 15); extraSec.value -= 15; flushSec = 0 }
    }
  }, 1000)
})
onBeforeUnmount(() => { if (timer) clearInterval(timer); if (io) io.disconnect(); flushTimer() })
watch(() => props.expanded, (v, old) => {
  if (v) emit('need-inode')
  if (old && !v) flushTimer()
}, { immediate: true })

// ---------------- 答案与选项解析 ----------------
function stripHtml(s: any) { return String(s || '').replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ').trim() }
const correctLetter = computed(() => {
  const t = stripHtml(props.detail?.answerMd || props.item.answerBrief || '').trim().toUpperCase()
  const m = t.match(/\b([A-D])\b/) || t.match(/^([A-D])/)
  return m ? m[1] : ''
})
const myLetter = computed(() => {
  const t = String(rec.value.userAnswer || '').trim().toUpperCase()
  const m = t.match(/^([A-D])\b/) || t.match(/\b([A-D])\b/)
  return m ? m[1] : ''
})
const opts = computed(() => {
  let raw: any = props.detail?.opts
  if (typeof raw === 'string') { try { raw = JSON.parse(raw) } catch { raw = null } }
  if (!Array.isArray(raw)) return []
  return raw.map((o: any, i: number) => {
    const label = typeof o === 'object' && o !== null ? String(o.label || o.key || String.fromCharCode(65 + i)) : String.fromCharCode(65 + i)
    const text = typeof o === 'string' ? o : String(o?.text ?? o?.content ?? JSON.stringify(o))
    const letter = label.replace(/[^A-D]/gi, '').charAt(0).toUpperCase() || String.fromCharCode(65 + i)
    return { label: letter, text, full: `${letter}. ${text.replace(/^[A-D][\.、．\s]*/i, '')}` }
  })
})

// ---------------- 二刷重做（只写复现，不改首刷） ----------------
const drillMode = ref(false)
const drillChoice = ref('')
const drillText = ref('')
const drillResult = ref<any | null>(null)
const drillSubmitting = ref(false)
function startDrill() { drillMode.value = true; drillChoice.value = ''; drillText.value = ''; drillResult.value = null }
async function submitDrill(manualResult?: 'OK' | 'WRONG') {
  if (!props.item.qType || (props.item.qType === 'choice' && !drillChoice.value)) { message.warning('请先选择一个选项'); return }
  drillSubmitting.value = true
  try {
    const contentMd = props.item.qType === 'choice' ? drillChoice.value : drillText.value
    const r = await studyApi.drillSubmit({
      questionId: props.item.id, viewId: props.viewId || undefined,
      contentMd, ...(manualResult ? { manualResult } : {}),
    })
    drillResult.value = r
    const v = r?.verdict || (manualResult || 'OK')
    emit('patch-entry', { drillState: v })
    message.success(`二刷已完成：${v === 'OK' ? '判对' : v === 'SKIP' ? '跳过' : '判错'} · 首刷成绩未改动`)
    emit('reload-inode')
  } catch (e: any) { message.error(e?.message || '二刷提交失败') } finally { drillSubmitting.value = false }
}

// ---------------- 四要素讲评拆分 ----------------
const noteSections = computed(() => {
  const text = String(rec.value.noteMd || '').trim()
  if (!text) return []
  const re = /([①②③④⑤⑥])\s*([^：:\n<]{1,16})[：:]\s*/g
  const matches = Array.from(text.matchAll(re))
  if (matches.length < 2) return []
  const out: { icon: string; title: string; body: string; kind: string }[] = []
  matches.forEach((m, i) => {
    const start = (m.index || 0) + m[0].length
    const end = i + 1 < matches.length ? matches[i + 1].index! : text.length
    const title = m[2].trim()
    let kind = 'plain'
    if (title.includes('断点') || title.includes('错因')) kind = 'loss'
    else if (title.includes('判定') || title.includes('作答')) kind = 'judge'
    else if (title.includes('提醒') || title.includes('易错')) kind = 'tip'
    else if (title.includes('路径') || title.includes('正解')) kind = 'path'
    out.push({ icon: m[1], title, body: text.slice(start, end).trim(), kind })
  })
  return out
})
const aiBlockByTitle = (kw: string) => (props.detail?.aiBlocks || []).filter((b: any) => String(b?.title || '').trim() === kw)
const judgeAiHtml = computed(() => aiBlockByTitle('判卷').map((b: any) => b.content || b.html || '').filter(Boolean).join('\n\n'))
const answerAiHtml = computed(() => aiBlockByTitle('答案').map((b: any) => b.content || b.html || '').filter(Boolean).join('\n\n'))
const reviewExtra = computed(() => {
  const rev = rec.value.review
  if (!rev) return ''
  if (typeof rev === 'string') return rev
  if (rev.answer && String(rev.answer).length > 30) return String(rev.answer)
  return ''
})

// ---------------- 可编排子模块标签（对齐旧 cardSchema 语义） ----------------
interface ModPane { key: string; title: string; html: string; source: string; isAi?: boolean }
const dynamicModules = computed<ModPane[]>(() => {
  const d = props.detail
  if (!d) return []
  const list: ModPane[] = []
  // 1. AI 编排内容模块（排除已归入核心固定 Tab 的 判卷 / 答案）
  for (const b of d.aiBlocks || []) {
    const title = String(b?.title || '').trim() || '模块'
    if (title === '判卷' || title === '答案') continue
    const html = String(b.html || b.content || b.body || b.text || '')
    const found = list.find(x => x.title === title)
    if (found) { found.html += '\n\n---\n\n' + html; found.isAi = true }
    else list.push({ key: 'ai_' + list.length, title, html, source: 'AI 编排', isAi: true })
  }
  // 2. 原卷解析 analysisMd 补充
  if (d.analysisMd && String(d.analysisMd).trim() && !list.some(x => x.title.includes('解析'))) {
    list.push({ key: 'ana', title: '解析', html: String(d.analysisMd), source: '题目解析' })
  }
  // 3. 题目自带 modules_json 自定义模块（按各自标题独立成 Tab，与同名去重）
  let ms: any = d.modules
  if (typeof ms === 'string') { try { ms = JSON.parse(ms) } catch { ms = null } }
  if (Array.isArray(ms)) {
    for (const m of ms) {
      const title = String(m?.title || '补充模块').trim()
      if (title === '判卷' || title === '答案') continue
      const html = String(m?.html || m?.content || '')
      if (list.some(x => x.title === title)) continue
      list.push({ key: 'cm_' + list.length, title, html, source: '自定义模块' })
    }
  }
  return list
})
const panesSignature = computed(() => {
  const base = `judge|official|${dynamicModules.value.map(m => m.title).join(',')}|src|hist|note|ai`
  return activeTab.value === 'judge' || activeTab.value === 'official' || activeTab.value === 'src' || activeTab.value === 'hist' || activeTab.value === 'note' || activeTab.value === 'ai' || dynamicModules.value.some(m => m.key === activeTab.value) ? base : ''
})
watch(panesSignature, (sig) => {
  if (!sig) activeTab.value = 'judge'
})
const activeDynamicMod = computed(() => dynamicModules.value.find(m => m.key === activeTab.value))

// ---------------- 收藏星 / 标签 ----------------
const starLoading = ref(false)
async function toggleStar() {
  starLoading.value = true
  try {
    const next = !myMeta.value.starred
    await questionApi.meta(props.item.id, { starred: next })
    emit('patch-entry', { myMeta: { ...myMeta.value, starred: next } })
    if (props.detail?.myMeta) props.detail.myMeta.starred = next
  } catch (e: any) { message.error(e?.message || '收藏操作失败') } finally { starLoading.value = false }
}

const tagOptions = ref<{ label: string; value: number }[]>([])
const selTags = ref<number[]>([])
const tagSaving = ref(false)
async function ensureTagOptions() {
  if (!tagOptions.value.length) {
    const r = await questionApi.tagList()
    tagOptions.value = (r.tags || []).map((t: any) => ({ label: t.name, value: t.id }))
  }
  selTags.value = (props.detail?.tags || props.item.tags || []).map((t: any) => t.id)
}
watch(() => activeTab.value, (t) => { if (t === 'src' && props.detail) ensureTagOptions() })
async function saveTags() {
  tagSaving.value = true
  try {
    await questionApi.tags(props.item.id, selTags.value)
    message.success('题目标签已保存')
    emit('reload-inode')
  } catch (e: any) { message.error(e?.message || '标签保存失败') } finally { tagSaving.value = false }
}

// ---------------- 笔记（复用共用 MdEditor） ----------------
const editingNote = ref(false)
const noteDraft = ref('')
const noteSaving = ref(false)
function openNoteTab() {
  activeTab.value = 'note'
  if (!props.expanded) emit('toggle')
}
function startEditNote() { noteDraft.value = myMeta.value.personalNote || ''; editingNote.value = true }
async function saveNote() {
  noteSaving.value = true
  try {
    await questionApi.meta(props.item.id, { personalNote: noteDraft.value })
    if (props.detail) { if (!props.detail.myMeta) props.detail.myMeta = {}; props.detail.myMeta.personalNote = noteDraft.value }
    emit('patch-entry', { myMeta: { ...myMeta.value, personalNote: undefined, hasNote: !!noteDraft.value.trim() } })
    editingNote.value = false
    message.success('个人笔记已保存到题目')
  } catch (e: any) { message.error(e?.message || '笔记保存失败') } finally { noteSaving.value = false }
}

const { dangerConfirm } = useDanger()
const appStore = useAppStore()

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
  scoreSaving.value = true
  try {
    const res: any = await studyApi.manualScore({ questionId: props.item.id, score: scoreVal.value ?? 0 })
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


// ---------------- 历史与 AI 面板 ----------------
const drillStateText = computed(() => {
  const s = String(props.item.drillState || props.detail?.drillState?.state || '').toUpperCase()
  return { OK: '对', WRONG: '错', SKIP: '跳过', UNSEEN: '未复现', '': '未复现' }[s] || '未复现'
})
const resetLoading = ref(false)
function resetDrillState() {
  dialog.warning({
    title: '重置本题复现状态？',
    content: '将清除本题的复现四态标记，不会影响首刷判卷成绩与历史判卷讲评。',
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

const genLoading = ref(false)
const lastTaskId = ref<string | number | null>(null)
async function generateAi() {
  genLoading.value = true
  try {
    const r: any = await aiApi.createTask({ questionId: props.item.id })
    lastTaskId.value = r?.id || null
    message.success('已提交 AI 解析生成任务，后台正在分步编排模块，可稍后点击「刷新版本」查看')
  } catch (e: any) { message.error(e?.message || '提交生成任务失败') } finally { genLoading.value = false }
}
const expandVerId = ref<number | null>(null)
const verDetailMap = ref<Record<number, any>>({})
const verCheckedMap = ref<Record<number, number[]>>({})
const verBusyId = ref<number | null>(null)

function blockContent(b: any): string {
  return String(b?.content ?? b?.html ?? b?.markdown ?? b?.text ?? '').trim()
}

async function viewVersion(vid: number) {
  if (expandVerId.value === vid) { expandVerId.value = null; return }
  expandVerId.value = vid
  if (!verDetailMap.value[vid]) {
    try {
      const d = await aiApi.versionDetail(vid)
      verDetailMap.value[vid] = d
      const blocks = d?.blocks || []
      verCheckedMap.value[vid] = blocks.map((_: any, i: number) => i)
    } catch { verDetailMap.value[vid] = { blocks: [] } }
  } else if (!verCheckedMap.value[vid]) {
    verCheckedMap.value[vid] = (verDetailMap.value[vid]?.blocks || []).map((_: any, i: number) => i)
  }
}
async function activateVersion(vid: number) {
  try {
    await aiApi.activateVersion(props.item.id, vid)
    message.success('已切换生效解析版本')
    emit('reload-inode')
  } catch (e: any) { message.error(e?.message || '切换版本失败') }
}
async function applyVersion(vid: number, all = false) {
  const indices = all ? null : (verCheckedMap.value[vid] || null)
  if (indices && !indices.length) { message.warning('请先勾选至少一个要回填的模块'); return }
  const isAll = !indices || indices.length === (verDetailMap.value[vid]?.blocks || []).length
  dialog.warning({
    title: indices && !isAll ? `回填勾选的 ${indices.length} 个模块到卷面？` : '全量回填该版本模块到卷面字段？',
    content: '将按模块标题合并写入 modules_json（不动题干 stem_md），并同步更新判卷模块与题面解析，回填后自动生效该版本。旧版模块保留可回退。确定执行吗？',
    positiveText: '确认回填', negativeText: '取消',
    onPositiveClick: async () => {
      verBusyId.value = vid
      try {
        const r: any = await aiApi.applyVersion(props.item.id, vid, indices ? { indices, syncAnalysis: true, setActive: true } : { setActive: true })
        message.success(`已回填 ${r?.appliedModules ?? (indices?.length || '全部')} 个模块并更新生效版本`)
        emit('reload-inode')
      } catch (e: any) { message.error(e?.message || '回填失败') } finally { verBusyId.value = null }
    },
  })
}
function deleteVersion(v: any) {
  dangerConfirm('AI_VERSION_DELETE', { versionId: v.id }, {
    title: `删除 AI 版本 #${v.id}（${v.label || v.version_code || ''}）？`,
    onDone: async () => {
      if (props.detail && Array.isArray(props.detail.aiVersions)) {
        props.detail.aiVersions = props.detail.aiVersions.filter((x: any) => x.id !== v.id)
      }
      emit('reload-inode')
      emit('directory-dirty')
      await appStore.refreshUndo()
    },
  })
}

// 卡片头点击展开/收起
function onHeaderClick() { emit('toggle') }
</script>

<template>
  <article ref="rootEl" :id="'qcard-' + item.id" class="aq-card paper-card" :class="['st-' + statusKind, { 'is-open': expanded }]">
    <!-- 目录 dentry 头部：不依赖 inode 即可秒显 -->
    <header class="aq-head" @click="onHeaderClick">
      <div class="aq-seq" :class="'bg-' + statusKind">{{ seq }}</div>
      <div class="aq-head-main">
        <div class="aq-badges">
          <b class="aq-qid">第 {{ item.subNo && /^\d+$/.test(String(item.subNo)) && item.qid && !String(item.qid).startsWith('M-') ? item.subNo : seq }} 题</b>
          <span class="aq-qid-code">{{ item.qid }}</span>
          <NTag size="tiny" :bordered="false" type="info">{{ qTypeLabel }}</NTag>
          <NTag size="tiny" :bordered="false">{{ item.maxScore }} 分</NTag>
          <NTag v-if="item.chapterName || bookLabel" size="tiny" :bordered="false" type="default">{{ item.chapterName || bookLabel }}</NTag>
          <NTag size="small" round :bordered="false" :type="statusBadge.type">{{ statusBadge.text }}</NTag>
          <span v-if="item.hasAi" class="mini-flag ai" title="已有 AI 精编解析版本">🤖 AI</span>
          <span v-if="myMeta.hasNote || myMeta.personalNote" class="mini-flag note" title="有我的个人笔记（点击切到笔记模块）" @click.stop="openNoteTab">📝 笔记</span>
          <span v-if="item.drillState && item.drillState !== 'UNSEEN' && item.drillState !== ''" class="mini-flag drill">复现：{{ drillStateText }}</span>
          <span v-if="stayText" class="mini-flag stay" title="本题累计停留时长">⏱ {{ stayText }}</span>
        </div>
        <div v-if="!expanded && item.stemBrief" class="aq-brief">{{ item.stemBrief }}</div>
      </div>
      <div class="aq-head-ops" @click.stop>
        <button class="star-btn" :class="{ on: myMeta.starred }" :title="myMeta.starred ? '取消收藏' : '加星收藏'" :disabled="starLoading" @click="toggleStar">{{ myMeta.starred ? '★' : '☆' }}</button>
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
        <NEmpty size="small" description="题目内容尚未加载">
          <template #extra><NButton size="small" type="primary" @click="emit('need-inode')">立即加载</NButton></template>
        </NEmpty>
      </div>

      <div v-else class="aq-split">
        <!-- 左列：题干与原卷选项 -->
        <section class="aq-stem-col">
          <div class="aq-col-title">原卷题干 <span class="muted-sm">inode #{{ detail.id }} · {{ item.qid }}</span></div>
          <div class="aq-stem-md"><MarkdownView :text="detail.stemMd" /></div>

          <!-- 选择题选项 -->
          <div v-if="opts.length" class="aq-opts" :class="{ drill: drillMode }">
            <div
              v-for="o in opts" :key="o.label"
              class="aq-opt"
              :class="{
                'is-correct': !drillMode && correctLetter && o.label === correctLetter,
                'is-mine-wrong': !drillMode && myLetter && o.label === myLetter && o.label !== correctLetter,
                'is-mine-right': !drillMode && myLetter && o.label === myLetter && o.label === correctLetter,
                'is-picked': drillMode && drillChoice === o.label,
              }"
              @click="drillMode && (drillChoice = o.label)"
            >
              <MarkdownView :text="o.full" compact class="aq-opt-md" />
              <div v-if="!drillMode" class="opt-tags">
                <em v-if="myLetter === o.label" class="opt-tag mine">我的首刷选择</em>
                <em v-if="correctLetter === o.label" class="opt-tag right">正确答案</em>
              </div>
            </div>
          </div>

          <!-- 首刷文本作答（非纯选项字母时展示） -->
          <div v-if="!drillMode && rec.userAnswer && (!opts.length || myLetter !== String(rec.userAnswer).trim())" class="my-ans-box">
            <div class="my-ans-label">我的首刷作答：</div>
            <MarkdownView :text="String(rec.userAnswer)" compact />
          </div>

          <!-- 二刷重做交互区（仅用户显式点击后才进入作答） -->
          <div v-if="drillMode" class="drill-box">
            <template v-if="item.qType !== 'choice'">
              <NInput v-model:value="drillText" type="textarea" :rows="3" placeholder="可输入你的二刷答案或关键步骤（也可留空直接用下方自评按钮）…" />
            </template>
            <div class="drill-btns">
              <template v-if="item.qType === 'choice'">
                <NButton size="small" type="primary" :loading="drillSubmitting" :disabled="!drillChoice" @click="submitDrill()">提交二刷选择（已选 {{ drillChoice || '—' }}）</NButton>
              </template>
              <template v-else>
                <NButton size="small" type="success" secondary :loading="drillSubmitting" @click="submitDrill('OK')">✓ 我做对了</NButton>
                <NButton size="small" type="error" secondary :loading="drillSubmitting" @click="submitDrill('WRONG')">✗ 我还是错</NButton>
                <NButton size="small" type="primary" secondary :loading="drillSubmitting" @click="submitDrill()">AI 按文本判</NButton>
              </template>
              <NButton size="small" quaternary @click="drillMode = false">退出二刷</NButton>
            </div>
            <div v-if="drillResult" class="drill-res" :class="(drillResult.verdict === 'OK') ? 'ok' : 'no'">
              本次二刷结果：{{ drillResult.verdict === 'OK' ? '判对 ✓' : '未通过 ✗' }}<template v-if="drillResult.score !== undefined"> · {{ drillResult.score }} 分</template>（首刷档案未改动）
            </div>
          </div>

          <div class="aq-stem-ops">
            <NButton v-if="!drillMode" size="small" type="primary" secondary round @click="startDrill">
              <template #icon><AppIcon name="Play" :size="12" /></template>二刷本题
            </NButton>
            <NButton size="small" quaternary @click="emit('open-detail', item.id)">完整题目档案 / 编辑 →</NButton>
          </div>
        </section>

        <!-- 右列：旧版全功能双区胶囊子模块导航 -->
        <section class="aq-mod-col">
          <div class="qmodtabs-wrap">
            <div class="qmodtabs-row">
              <span class="mod-grp-lab" title="AI 可编排的解析模块（判卷槽位固定第一）">可编排</span>
              <button class="qmod-tab core" :class="{ on: activeTab === 'judge' }" @click="activeTab = 'judge'">判卷</button>
              <button class="qmod-tab" :class="{ on: activeTab === 'official', empty: !detail.answerMd && !answerAiHtml }" @click="activeTab = 'official'">答案</button>
              <button
                v-for="m in dynamicModules" :key="m.key"
                class="qmod-tab" :class="{ on: activeTab === m.key, ai: m.isAi, empty: !m.html }"
                :title="m.title + '（' + m.source + '）'"
                @click="activeTab = m.key"
              >{{ m.title }}</button>
            </div>
            <div class="qmodtabs-row fixed-row">
              <span class="mod-grp-lab" title="固定档案与工具模块">固定</span>
              <button class="qmod-tab fix" :class="{ on: activeTab === 'src' }" @click="activeTab = 'src'">资料</button>
              <button class="qmod-tab fix" :class="{ on: activeTab === 'hist' }" @click="activeTab = 'hist'">历史</button>
              <button class="qmod-tab fix" :class="{ on: activeTab === 'note' }" @click="activeTab = 'note'">笔记<em v-if="myMeta.personalNote" class="dot" /></button>
              <button class="qmod-tab fix" :class="{ on: activeTab === 'ai' }" @click="activeTab = 'ai'">AI<em v-if="item.hasAi" class="dot purple" /></button>
            </div>
          </div>

          <div class="aq-pane-body">
            <!-- 判卷模块（四要素） -->
            <div v-if="activeTab === 'judge'" class="pane-judge">
              <div class="judge-top">
                <div class="jt-score">
                  <span class="jt-lab">首刷得分</span>
                  <b :class="'txt-' + statusKind">{{ rec.score !== undefined && rec.score !== null ? rec.score : '—' }}</b>
                  <span class="jt-max">/ {{ rec.maxScore || item.maxScore }} 分</span>
                </div>
                <div class="jt-ops">
                  <span v-if="rec.gradedAt" class="muted-sm">判于 {{ String(rec.gradedAt).slice(0, 16).replace('T', ' ') }}</span>
                  <NButton size="small" secondary type="primary" @click="openScoreModal">手动核定改分</NButton>
                </div>
              </div>
              <NAlert v-if="latestPdfUrl" type="success" :bordered="false" style="margin-bottom:12px">
                已手动核定 {{ latestScoreText }}（原四要素讲评已保留），<a :href="latestPdfUrl" target="_blank" rel="noopener" style="color:var(--brand); font-weight:600; text-decoration:underline">打开本次批改 PDF 报告 ↗</a>
              </NAlert>

              <div v-if="rec.userAnswer" class="my-answer-strip">
                <b>首刷作答：</b>
                <span v-if="opts.length && myLetter" :class="myLetter === correctLetter ? 'c-green' : 'c-red'">{{ myLetter }}{{ myLetter === correctLetter ? '（正确）' : `（正确答案 ${correctLetter || '—'}）` }}</span>
                <MarkdownView v-else :text="String(rec.userAnswer)" compact />
              </div>

              <template v-if="noteSections.length">
                <div v-for="(s, i) in noteSections" :key="i" class="four-card" :class="'fc-' + s.kind">
                  <div class="fc-title">{{ s.icon }} {{ s.title }}</div>
                  <MarkdownView :text="s.body" compact />
                </div>
              </template>
              <div v-else-if="rec.noteMd" class="four-card fc-judge">
                <div class="fc-title">📝 判卷讲评（四要素正文）</div>
                <MarkdownView :text="rec.noteMd" compact />
              </div>

              <div v-if="reviewExtra" class="review-extra">
                <div class="muted-sm" style="margin-bottom:4px; font-weight:600">详细判分解析</div>
                <MarkdownView :text="reviewExtra" compact />
              </div>
              <div v-if="judgeAiHtml" class="review-extra">
                <div class="muted-sm" style="margin-bottom:4px; font-weight:600">AI 判卷模块详评</div>
                <MarkdownView :text="judgeAiHtml" compact />
              </div>
              <NEmpty v-if="!noteSections.length && !rec.noteMd && !judgeAiHtml" size="small" description="本题暂无讲评文字（可点击右上角改分或通过 AI 生成解析）" style="padding:18px 0" />
            </div>

            <!-- 官方答案模块 -->
            <div v-else-if="activeTab === 'official'">
              <MarkdownView v-if="detail.answerMd" :text="detail.answerMd" />
              <NEmpty v-else size="small" description="题库暂无录入官方答案文本" />
              <div v-if="answerAiHtml" style="margin-top:12px; padding-top:10px; border-top:1px dashed var(--border-soft)">
                <div class="muted-sm" style="margin-bottom:6px; font-weight:600">AI 标准答案与正解</div>
                <MarkdownView :text="answerAiHtml" compact />
              </div>
            </div>

            <!-- 动态编排子模块（推演/精讲/图示/自定义标题等） -->
            <div v-else-if="activeDynamicMod">
              <div class="mod-src-line"><NTag size="tiny" :bordered="false" :type="activeDynamicMod.isAi ? 'info' : 'default'">{{ activeDynamicMod.source }}</NTag><span>{{ activeDynamicMod.title }}</span></div>
              <MarkdownView v-if="activeDynamicMod.html" :text="activeDynamicMod.html" />
              <NEmpty v-else size="small" description="该模块暂无内容" />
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
                <div class="muted-sm" style="margin-bottom:6px; font-weight:600">标签管理（同类同色，可搜索添加）</div>
                <NSelect v-model:value="selTags" multiple filterable tag :options="tagOptions" placeholder="选择或输入标签" />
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
                <NButton size="small" secondary :loading="resetLoading" @click="resetDrillState">重置复现状态</NButton>
                <span class="muted-sm" style="margin-left:8px">二刷作答只写复现历史，绝不覆盖首刷档案</span>
              </div>
              <div v-if="(detail.recentAttempts || []).length" style="margin-top:12px">
                <div class="muted-sm" style="font-weight:600; margin-bottom:6px">最近作答记录</div>
                <div v-for="(a, i) in detail.recentAttempts.slice(0, 10)" :key="i" class="att-row">
                  <NTag size="tiny" :type="(a.verdict || a.result) === 'OK' ? 'success' : 'error'" :bordered="false">{{ a.verdict || a.result || '记录' }}</NTag>
                  <span class="muted-sm">{{ String(a.created_at || a.createdAt || '').replace('T', ' ').slice(0, 19) }}</span>
                </div>
              </div>
              <NEmpty v-else size="small" description="暂无复现作答历史，点击左侧「二刷本题」开始记录" style="padding:16px 0" />
            </div>

            <!-- 笔记 -->
            <div v-else-if="activeTab === 'note'">
              <div v-if="!editingNote">
                <div v-if="myMeta.personalNote" class="note-view-card"><MarkdownView :text="myMeta.personalNote" /></div>
                <NEmpty v-else size="small" description="这道题还没有写笔记。在这里记录思路、易错点或贴图，笔记会自动回到学习中心" style="padding:18px 0" />
                <NButton size="small" type="primary" secondary style="margin-top:10px" @click="startEditNote">{{ myMeta.personalNote ? '编辑笔记' : '+ 写一篇笔记' }}</NButton>
              </div>
              <div v-else>
                <MdEditor v-model="noteDraft" height="360px" />
                <div style="margin-top:8px; display:flex; gap:8px">
                  <NButton size="small" type="primary" :loading="noteSaving" @click="saveNote">保存笔记</NButton>
                  <NButton size="small" @click="editingNote = false">取消</NButton>
                </div>
              </div>
            </div>

            <!-- AI -->
            <div v-else-if="activeTab === 'ai'">
              <div class="ai-ops-bar">
                <NButton v-if="canWriteContent" size="small" type="primary" :loading="genLoading" @click="generateAi">✨ AI 生成 / 重编解析</NButton>
                <NButton size="small" secondary @click="emit('reload-inode')">刷新版本列表</NButton>
                <NButton v-if="canWriteContent" size="small" quaternary @click="router.push('/ai/studio')">去 AI 工坊 →</NButton>
              </div>
              <div v-if="detail.activeAiVersion" class="active-ver-box">
                当前生效：#{{ detail.activeAiVersion.id }} · {{ detail.activeAiVersion.model || detail.activeAiVersion.provider || 'AI' }} · {{ String(detail.activeAiVersion.created_at || detail.activeAiVersion.createdAt || '').slice(0, 16).replace('T', ' ') }}
              </div>
              <NEmpty v-if="!(detail.aiVersions || []).length" size="small" :description="canWriteContent ? '暂无历史 AI 解析版本，点击上方按钮生成' : '暂无 AI 解析版本'" style="padding:16px 0" />
              <div v-for="v in (detail.aiVersions || [])" :key="v.id" class="ver-card">
                <div class="ver-head">
                  <NTag size="tiny" :type="v.is_active || v.isActive ? 'success' : 'default'" :bordered="false">{{ (v.is_active || v.isActive) ? '生效中' : '版本 #' + v.id }}</NTag>
                  <span class="ver-title">{{ v.label || v.version_code || v.model || v.provider || '解析版本' }}</span>
                  <span class="muted-sm">{{ String(v.created_at || v.createdAt || '').slice(0, 16).replace('T', ' ') }}</span>
                </div>
                <div class="ver-btns">
                  <NButton size="tiny" quaternary @click="viewVersion(v.id)">{{ expandVerId === v.id ? '收起模块预览' : (canWriteContent ? '预览模块并勾选回填' : '预览解析模块') }}</NButton>
                  <template v-if="canWriteContent">
                    <NButton v-if="!(v.is_active || v.isActive)" size="tiny" secondary type="primary" @click="activateVersion(v.id)">设为生效</NButton>
                    <NButton size="tiny" secondary :loading="verBusyId === v.id" @click="applyVersion(v.id, false)">{{ verCheckedMap[v.id] && verCheckedMap[v.id].length < (verDetailMap[v.id]?.blocks?.length || 0) ? `回填勾选模块 (${verCheckedMap[v.id].length})` : '回填全部模块' }}</NButton>
                    <NButton size="tiny" tertiary type="error" @click="deleteVersion(v)">删除版本</NButton>
                  </template>
                </div>
                <div v-if="expandVerId === v.id" class="ver-preview">
                  <div style="margin-bottom:8px" class="muted-sm">{{ canWriteContent ? '勾选要回填的模块（默认全选；图示 SVG 与 Markdown 均原样渲染预览）：' : '模块内容预览（只读）：' }}</div>
                  <NCheckboxGroup v-if="canWriteContent" v-model:value="verCheckedMap[v.id]">
                    <div v-for="(b, bi) in (verDetailMap[v.id]?.blocks || [])" :key="bi" class="ver-blk">
                      <NCheckbox :value="bi" style="display:block; margin-bottom:4px">
                        <span class="ver-blk-title" style="display:inline">{{ b.title || '模块 ' + (bi + 1) }}</span>
                      </NCheckbox>
                      <MarkdownView :text="blockContent(b)" compact />
                    </div>
                  </NCheckboxGroup>
                  <template v-else>
                    <div v-for="(b, bi) in (verDetailMap[v.id]?.blocks || [])" :key="bi" class="ver-blk" style="margin-bottom:10px">
                      <div class="ver-blk-title" style="font-weight:600; margin-bottom:4px">{{ b.title || '模块 ' + (bi + 1) }}</div>
                      <MarkdownView :text="blockContent(b)" compact />
                    </div>
                  </template>
                  <div v-if="!(verDetailMap[v.id]?.blocks || []).length" class="muted-sm">该版本无可展示模块</div>
                </div>
              </div>
            </div>
          </div>
        </section>
      </div>
    </div>

    <!-- 手动改分弹窗 -->
    <NModal v-model:show="showScoreModal" preset="card" title="手动核定首刷得分" style="width:380px" :bordered="false">
      <div style="margin: 10px 0 6px" class="muted-sm">调整后的得分（满分 {{ rec.maxScore || item.maxScore }}）：</div>
      <NInputNumber v-model:value="scoreVal" :min="0" :max="Number(rec.maxScore || item.maxScore)" :precision="1" style="width:100%" />
      <p class="muted-sm" style="margin-top:10px">只更新得分与对错标记，原有的四要素判卷讲评与作答内容会完整保留。</p>
      <template #footer>
        <div style="display:flex; justify-content:flex-end; gap:8px">
          <NButton size="small" @click="showScoreModal = false">取消</NButton>
          <NButton size="small" type="primary" :loading="scoreSaving" @click="saveManualScore">确认改分</NButton>
        </div>
      </template>
    </NModal>
  </article>
</template>

<style scoped>
.aq-card { margin-bottom: 14px; overflow: hidden; transition: border-color .2s, box-shadow .2s; }
.aq-card.is-open { box-shadow: 0 8px 26px rgba(25, 48, 42, .06); }
.aq-head { display: flex; align-items: center; gap: 12px; padding: 13px 18px; cursor: pointer; user-select: none; }
.aq-card.is-open .aq-head { border-bottom: 1px solid var(--border-soft); background: var(--paper-bg); }
.aq-seq { width: 38px; height: 38px; border-radius: 10px; display: flex; align-items: center; justify-content: center; font-weight: 700; font-size: 14px; flex-shrink: 0; font-family: var(--font-serif); }
.bg-right { background: rgba(59,155,118,.16); color: #2b7a5c; }
.bg-part { background: rgba(212,154,42,.2); color: #9c6b10; }
.bg-wrong { background: rgba(211,84,69,.16); color: #c44334; }
.bg-blank { background: var(--paper-bg-soft); color: var(--ink-secondary); }
.aq-head-main { flex: 1; min-width: 0; }
.aq-badges { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.aq-qid { font-size: 15px; color: var(--ink-primary); }
.aq-qid-code { font-size: 11.5px; color: var(--ink-muted); font-family: Consolas, monospace; }
.aq-brief { margin-top: 5px; font-size: 12.5px; color: var(--ink-secondary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mini-flag { font-size: 11px; padding: 1px 7px; border-radius: 99px; background: var(--paper-bg-soft); color: var(--ink-secondary); cursor: default; }
.mini-flag.note { color: var(--brand); cursor: pointer; background: rgba(46, 120, 102, .1); }
.mini-flag.ai { color: #7856b6; background: rgba(120, 86, 182, .12); }
.mini-flag.stay { font-variant-numeric: tabular-nums; }
.mini-flag.drill { color: #2b7a5c; }
.aq-head-ops { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }
.star-btn { border: none; background: transparent; font-size: 20px; color: var(--ink-muted); cursor: pointer; line-height: 1; padding: 4px; border-radius: 6px; }
.star-btn.on, .star-btn:hover { color: #d49a2a; }

.aq-loading { padding: 24px; }
.aq-split { display: grid; grid-template-columns: minmax(0, 5fr) minmax(0, 7fr); gap: 0; align-items: start; }
@media (max-width: 1180px) { .aq-split { grid-template-columns: minmax(0, 1fr); } .aq-mod-col { border-left: none !important; border-top: 1px solid var(--border-soft); } }
.aq-stem-col { padding: 18px 22px; border-right: 1px dashed var(--border-soft); min-width: 0; }
.aq-col-title { font-size: 12.5px; font-weight: 700; color: var(--brand); margin-bottom: 10px; display: flex; justify-content: space-between; }
.aq-stem-md { padding-bottom: 8px; }

.aq-opts { margin-top: 10px; display: flex; flex-direction: column; gap: 8px; }
.aq-opt { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; padding: 9px 13px; border-radius: 9px; background: var(--paper-bg); border: 1.5px solid var(--border-soft); }
.aq-opts.drill .aq-opt { cursor: pointer; }
.aq-opts.drill .aq-opt:hover { border-color: var(--brand); }
.aq-opt.is-correct { border-color: rgba(59,155,118,.55); background: rgba(59,155,118,.09); }
.aq-opt.is-mine-right { border-color: rgba(59,155,118,.55); background: rgba(59,155,118,.09); }
.aq-opt.is-mine-wrong { border-color: rgba(211,84,69,.55); background: rgba(211,84,69,.09); }
.aq-opt.is-picked { border-color: var(--brand); background: rgba(46,120,102,.12); }
.aq-opt-md { flex: 1; min-width: 0; }
.opt-tags { display: flex; flex-direction: column; gap: 4px; align-items: flex-end; flex-shrink: 0; }
.opt-tag { font-style: normal; font-size: 11px; padding: 1px 7px; border-radius: 99px; white-space: nowrap; }
.opt-tag.mine { background: rgba(64, 126, 176, .14); color: #3b75a5; }
.opt-tag.right { background: rgba(59,155,118,.2); color: #267455; }

.my-ans-box { margin-top: 12px; background: var(--paper-bg); border-radius: 8px; padding: 9px 12px; font-size: 13px; }
.my-ans-label { font-weight: 600; color: var(--ink-secondary); font-size: 12px; margin-bottom: 2px; }
.drill-box { margin-top: 14px; padding: 12px; border-radius: 10px; background: rgba(46,120,102,.07); border: 1px dashed var(--brand); }
.drill-btns { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 10px; }
.drill-res { margin-top: 8px; font-size: 13px; font-weight: 600; }
.drill-res.ok { color: #267455; } .drill-res.no { color: #c44334; }
.aq-stem-ops { display: flex; align-items: center; gap: 8px; margin-top: 16px; flex-wrap: wrap; }

/* 右列双区胶囊标签 */
.aq-mod-col { min-width: 0; border-left: 0; }
.qmodtabs-wrap { padding: 12px 18px 8px; background: var(--paper-card); border-bottom: 1px solid var(--border-soft); display: flex; flex-direction: column; gap: 6px; }
.qmodtabs-row { display: flex; align-items: center; gap: 6px; overflow-x: auto; padding-bottom: 2px; scrollbar-width: thin; }
.mod-grp-lab { font-size: 10.5px; color: var(--ink-muted); background: var(--paper-bg-soft); padding: 2px 7px; border-radius: 4px; flex-shrink: 0; letter-spacing: .5px; }
.qmod-tab {
  flex-shrink: 0; border: 1px solid transparent; background: var(--paper-bg-soft); color: var(--ink-secondary);
  border-radius: 99px; padding: 4px 12px; font-size: 12.5px; cursor: pointer; transition: all .15s;
  max-width: 170px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; position: relative;
}
.qmod-tab.core { font-weight: 600; }
.qmod-tab.ai { background: rgba(120,86,182,.08); color: #6c48a8; }
.qmod-tab.empty { border-style: dashed; border-color: var(--border-soft); background: transparent; }
.qmod-tab:hover { color: var(--brand); border-color: rgba(46,120,102,.35); }
.qmod-tab.on { background: var(--brand) !important; color: #fff !important; border-color: var(--brand) !important; font-weight: 600; }
.qmod-tab.on.ai { background: #7856b6 !important; border-color: #7856b6 !important; }
.qmod-tab .dot { position: absolute; top: 3px; right: 4px; width: 5px; height: 5px; border-radius: 50%; background: #d49a2a; }
.qmod-tab .dot.purple { background: #b18ae0; }

.aq-pane-body { padding: 16px 20px; max-height: 720px; overflow-y: auto; }
.judge-top { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px; padding: 10px 14px; background: var(--paper-bg); border-radius: 10px; margin-bottom: 12px; }
.jt-score { display: flex; align-items: baseline; gap: 6px; }
.jt-lab { font-size: 12px; color: var(--ink-muted); margin-right: 6px; }
.jt-score b { font-size: 28px; font-family: var(--font-serif); }
.jt-max { font-size: 13px; color: var(--ink-secondary); }
.txt-right { color: #267455; } .txt-part { color: #b57b12; } .txt-wrong { color: #c44334; } .txt-blank { color: var(--ink-secondary); }
.jt-ops { display: flex; align-items: center; gap: 10px; }

.my-answer-strip { margin-bottom: 10px; font-size: 13px; padding: 7px 12px; border-radius: 8px; background: rgba(64,126,176,.07); }
.c-green { color: #267455; font-weight: 700; } .c-red { color: #c44334; font-weight: 700; }

.four-card { border-left: 4px solid; border-radius: 0 10px 10px 0; padding: 10px 14px; margin-bottom: 10px; background: var(--paper-bg); }
.fc-title { font-weight: 700; font-size: 13.5px; margin-bottom: 4px; }
.fc-judge { border-color: #3f7cac; } .fc-judge .fc-title { color: #34698f; }
.fc-loss { border-color: #d35445; background: rgba(211,84,69,.045); } .fc-loss .fc-title { color: #c44334; }
.fc-path { border-color: #3b9b76; background: rgba(59,155,118,.055); } .fc-path .fc-title { color: #267455; }
.fc-tip { border-color: #d49a2a; background: rgba(212,154,42,.06); } .fc-tip .fc-title { color: #a87412; }
.fc-plain { border-color: var(--brand); }

.review-extra { margin-top: 10px; padding-top: 10px; border-top: 1px dashed var(--border-soft); font-size: 13px; }
.mod-src-line { display: flex; align-items: center; gap: 8px; font-size: 12.5px; font-weight: 600; color: var(--ink-secondary); margin-bottom: 10px; }
.note-view-card { background: var(--paper-bg); padding: 12px 14px; border-radius: 8px; border: 1px dashed var(--border-soft); }

.ai-ops-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.active-ver-box { font-size: 12px; color: #267455; background: rgba(59,155,118,.09); padding: 7px 11px; border-radius: 7px; margin-bottom: 10px; }
.ver-card { border: 1px solid var(--border-soft); border-radius: 8px; padding: 9px 12px; margin-bottom: 8px; }
.ver-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.ver-title { font-weight: 600; font-size: 13px; }
.ver-btns { display: flex; align-items: center; gap: 6px; margin-top: 6px; flex-wrap: wrap; }
.ver-preview { margin-top: 8px; padding-top: 8px; border-top: 1px dashed var(--border-soft); max-height: 420px; overflow-y: auto; }
.ver-blk { margin-bottom: 10px; }
.ver-blk-title { font-weight: 600; font-size: 13px; color: var(--brand); margin-bottom: 4px; }
.att-row { display: flex; align-items: center; gap: 8px; padding: 5px 0; border-bottom: 1px dashed var(--border-soft); font-size: 12px; }
</style>

