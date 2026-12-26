<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NSpin, NEmpty, NButton, NTabs, NTabPane, NInput, NTag, NDrawer, NDrawerContent, NSpace, NTooltip, NAlert, NProgress, NCheckbox, NPagination, useMessage,
} from 'naive-ui'
import { studyApi, aiApi, opsApi, paperApi, viewApi } from '@/api'
import PracticeWorkspace from '@/components/PracticeWorkspace.vue'
import ArchiveQuestionCard from '@/components/ArchiveQuestionCard.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import AppIcon from '@/components/AppIcon.vue'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const router = useRouter()
const message = useMessage()
const auth = useAuthStore()
const canWriteContent = computed(() => auth.hasPerm('content:write'))

const viewKey = computed(() => decodeURIComponent(String(route.params.viewKey || '')))
// 视图身份以数值主键 view.id 为准；URL 中的 viewKey 参数只作为入口承载，纯数字按主键查，旧 slug 加载后原位替换为 /view/<viewId>
const isNumericViewRef = computed(() => /^\d+$/.test(viewKey.value))
function fetchDirectory() {
  return isNumericViewRef.value ? studyApi.directory({ viewId: Number(viewKey.value) }) : studyApi.directory({ viewKey: viewKey.value })
}
const loading = ref(true)
const data = ref<any>(null)
const entries = ref<any[]>([])
const summary = ref<any>({})
const topMode = ref<'archive' | 'practice' | 'reports'>(String(route.query.mode || '') === 'practice' ? 'practice' : 'archive')
const filterKey = ref<'all' | 'wrongAll' | 'part' | 'right' | 'blank' | 'starred' | 'note'>('all')
const kw = ref('')
const expandedMap = reactive<Record<number, boolean>>({})
const activeAnchorId = ref<number | null>(null)
const showSheetMobile = ref(false)

// inode 缓存池（key 为 questionId，绝不整卷重拉大字段）
const inodeCache = reactive<Record<number, any>>({})
const inodeLoading = reactive<Record<number, boolean>>({})
const inodePromises = new Map<number, Promise<any>>()

const detailId = ref<number | null>(null)
const showDetail = ref(false)

const reports = ref<any[]>([])
const reportsLoading = ref(false)
const reportGenerating = ref(false)
const batchGen = ref({ running: false, done: 0, total: 0 })
const dirDirtyPending = ref(false)

const viewObj = computed(() => {
  if (!data.value?.view) return null
  const v = data.value.view
  return { ...v, paperId: v.paperId, viewKey: v.viewKey }
})
const paperObj = computed(() => data.value?.paper || null)
const blocks = computed(() => {
  const cfg = viewObj.value?.config
  return cfg && Array.isArray(cfg.blocks) ? cfg.blocks : []
})
const isCustomBlocksView = computed(() => blocks.value.length > 0 && !viewObj.value?.paperId)

const filteredItems = computed(() => {
  const k = String(kw.value || '').trim().toLowerCase()
  return entries.value.filter(q => {
    if (filterKey.value === 'wrongAll' && q.state !== 'wrong' && q.state !== 'part') return false
    if (filterKey.value === 'part' && q.state !== 'part') return false
    if (filterKey.value === 'right' && q.state !== 'right') return false
    if (filterKey.value === 'blank' && q.state !== 'blank') return false
    if (filterKey.value === 'starred' && !q.myMeta?.starred) return false
    if (filterKey.value === 'note' && !q.myMeta?.hasNote) return false
    if (k && !String(q.searchText || '').includes(k)) return false
    return true
  })
})

const filterTabs = computed(() => {
  const s = summary.value
  return [
    { key: 'all', label: `全部 ${s.count || 0}` },
    { key: 'wrongAll', label: `错题 ${(s.wrongCount || 0) + (s.partCount || 0)}` },
    { key: 'part', label: `部分得分 ${s.partCount || 0}` },
    { key: 'right', label: `答对 ${s.rightCount || 0}` },
    { key: 'blank', label: `未判 ${s.blankCount || 0}` },
    { key: 'starred', label: `已加星 ${s.starredCount || 0}` },
    { key: 'note', label: `有笔记 ${s.noteCount || 0}` },
  ]
})

// 四色答题卡格内显示真实原卷题号（一眼看出已收录哪些题号，不把未收录题号伪装成连续序号）
function sheetLabel(e: any, idx: number) {
  if (e.subNo && /^\d+$/.test(String(e.subNo))) return String(e.subNo)
  if (String(e.qid || '').startsWith('M-')) {
    const m = String(e.qid).match(/(\d+)$/)
    if (m) return m[1]
  }
  return String(idx + 1)
}

// inode 幂等加载 + 简单并发限制
function ensureInode(id: number, force = false): Promise<any> {
  if (!force && inodeCache[id]) return Promise.resolve(inodeCache[id])
  if (inodePromises.has(id)) return inodePromises.get(id)!
  inodeLoading[id] = true
  const p = studyApi.inode(id).then((d: any) => {
    inodeCache[id] = d
    return d
  }).catch((e: any) => {
    message.error(e?.message || `加载第 #${id} 题详情失败`)
    throw e
  }).finally(() => {
    inodeLoading[id] = false
    inodePromises.delete(id)
  })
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

async function refreshDirectorySoft() {
  try {
    const d = await fetchDirectory()
    const prevStay = new Map<number, number>(entries.value.map(e => [e.id, Number(e.staySeconds || 0)]))
    summary.value = d.summary || {}
    entries.value = (d.entries || []).map((e: any) => {
      // 保留前端刚上报尚未落库的计时增量最大差值防回跳
      if (prevStay.has(e.id) && Number(e.staySeconds || 0) < prevStay.get(e.id)!) e.staySeconds = prevStay.get(e.id)
      return e
    })
  } catch {}
}
watch(() => entries.value.filter(e => e.answerRecord?.score).map(e => `${e.id}:${e.answerRecord?.score}`).join(','), (n, o) => {
  if (n !== o && o !== '') refreshDirectorySoft()
})

async function load() {
  loading.value = true
  try {
    const d = await fetchDirectory()
    data.value = d
    summary.value = d.summary || {}
    entries.value = d.entries || []
    entries.value.forEach((e, i) => { expandedMap[e.id] = i < 8 })
    const first8 = entries.value.slice(0, 8).map(e => e.id)
    preloadQueue(first8, 4) // 后台预读前 8 个 inode，不阻塞首屏目录渲染
    cardPage.value = 1
    if (!isNumericViewRef.value && d.view?.id) {
      // 旧年份 slug 或别名地址自动规范化为纯数值视图主键 URL，watch 中会做同 ID 去重不重复加载
      router.replace({ path: `/view/${d.view.id}`, query: route.query })
    }
    restoreTodos()
    loadSiblings()
  } catch (e: any) {
    message.error(e?.message || '加载试卷做题目录失败')
    data.value = null; entries.value = []
  } finally { loading.value = false }
}

// 年份切换胶囊（同类别其它已建卷，内部以数值 paperId / viewId 关联）
const siblingItems = ref<{ paperId: number; year: number | string; label: string; viewId: number; active: boolean }[]>([])
async function loadSiblings() {
  siblingItems.value = []
  if (!paperObj.value) return
  try {
    const [ps, vs] = await Promise.all([paperApi.list(), viewApi.list()])
    const curCat = paperObj.value.category
    const curIsMath = curCat ? String(curCat) === 'math' : (String(paperObj.value.title || '').includes('数学') || paperObj.value.extra?.legacySubject === 'math')
    const samePapers = (ps || []).filter((p: any) => {
      const pm = p.category ? String(p.category) === 'math' : (String(p.title || '').includes('数学') || p.extra?.legacySubject === 'math')
      return pm === curIsMath && p.year
    }).sort((a: any, b: any) => Number(a.year) - Number(b.year) || Number(a.id) - Number(b.id))
    const out: any[] = []
    for (const p of samePapers) {
      const v = (vs || []).find((x: any) => Number(x.paperId) === Number(p.id) && String(x.kind || '').includes('paper')) || (vs || []).find((x: any) => Number(x.paperId) === Number(p.id))
      if (v) out.push({ paperId: Number(p.id), year: p.year, label: `${p.year}`, viewId: Number(v.id), active: Number(v.id) === Number(viewObj.value?.id) })
    }
    siblingItems.value = out
  } catch {}
}
function switchPaperYear(s: { viewId: number; paperId: number }) {
  if (Number(s.paperId) === Number(viewObj.value?.paperId) && Number(s.viewId) === Number(viewObj.value?.id)) return
  router.push({ path: `/view/${s.viewId}` })
}

// 答题卡 / 定位跳题
// 长卷卡片流分页（降低整卷一次性挂载的 DOM 规模；答题卡保留全量定位）
const cardPage = ref(1)
const cardPageSize = 20
const pagedCards = computed(() => filteredItems.value.slice((cardPage.value - 1) * cardPageSize, cardPage.value * cardPageSize))
watch([filterKey, kw], () => { cardPage.value = 1 })
watch(() => filteredItems.value.length, () => {
  const maxP = Math.max(1, Math.ceil(filteredItems.value.length / cardPageSize))
  if (cardPage.value > maxP) cardPage.value = maxP
})

function isExpanded(q: any) { return !!expandedMap[q.id] }
function toggleCard(q: any) { expandedMap[q.id] = !expandedMap[q.id]; if (expandedMap[q.id]) ensureInode(q.id) }
function setExpandAll(expand: boolean) {
  const targets = expand ? pagedCards.value : entries.value
  targets.forEach(q => { expandedMap[q.id] = expand })
  if (expand) preloadQueue(pagedCards.value.map(q => q.id), 4)
}
function scrollToQ(q: any) {
  const idx = filteredItems.value.findIndex(x => x.id === q.id)
  if (idx >= 0) cardPage.value = Math.floor(idx / cardPageSize) + 1
  expandedMap[q.id] = true
  activeAnchorId.value = q.id
  showSheetMobile.value = false
  ensureInode(q.id).finally(() => {
    nextTick(() => {
      const el = document.getElementById('qcard-' + q.id)
      if (el) {
        const y = el.getBoundingClientRect().top + window.scrollY - 76
        window.scrollTo({ top: y, behavior: 'smooth' })
      }
    })
  })
}
function sheetCls(q: any) {
  return 's-' + (q.state || 'blank')
}

// 滚动监听高亮答题卡当前位置
let scrollRaf = 0
function onScrollSpy() {
  if (scrollRaf || topMode.value !== 'archive') return
  scrollRaf = requestAnimationFrame(() => {
    scrollRaf = 0
    let cur: number | null = null
    for (const q of filteredItems.value) {
      const el = document.getElementById('qcard-' + q.id)
      if (el && el.getBoundingClientRect().top <= 140) cur = q.id
    }
    if (cur !== null) activeAnchorId.value = cur
  })
}

function patchEntry(id: number, patch: Record<string, any>) {
  const e = entries.value.find(x => x.id === id)
  if (e) Object.assign(e, patch)
  // 局部重算轻量计数（无需重新请求接口）
  const s = summary.value
  if (patch.myMeta && ('starred' in patch.myMeta)) {
    s.starredCount = entries.value.filter(x => x.myMeta?.starred).length
  }
  if (patch.myMeta && ('hasNote' in patch.myMeta)) {
    s.noteCount = entries.value.filter(x => x.myMeta?.hasNote).length
  }
}
function onTickTime(id: number, seconds: number) {
  studyApi.logTime(id, seconds).catch(() => {})
  patchEntry(id, { staySeconds: Number((entries.value.find(e => e.id === id)?.staySeconds) || 0) + seconds })
}
function onReloadInode(id: number) {
  ensureInode(id, true)
  refreshDirectorySoft()
}

const totalStayText = computed(() => {
  const s = Number(summary.value.totalStaySeconds || 0)
  if (!s) return ''
  return `${Math.floor(s / 3600) ? Math.floor(s / 3600) + 'h ' : ''}${Math.floor((s % 3600) / 60)}m ${s % 60}s`
})

function openDetail(id: number) { detailId.value = id; showDetail.value = true }
function goPracticeAll() { topMode.value = 'practice' }
function goBankFill() { router.push({ path: '/bank-admin', query: { search: paperObj.value?.year ? String(paperObj.value.year) : '' } }) }

async function generateAllAi() {
  const targets = filteredItems.value.length ? filteredItems.value : entries.value
  const need = targets.filter(q => !q.hasAi)
  if (!need.length) { message.info('当前筛选范围内题目都已有 AI 精编解析，可在单题「AI」模块单独重编'); return }
  batchGen.value = { running: true, done: 0, total: need.length }
  for (const q of need) {
    try { await aiApi.createTask({ questionId: q.id }) } catch {}
    batchGen.value.done++
  }
  batchGen.value.running = false
  message.success(`已提交 ${need.length} 道题的 AI 解析生成任务，可在「AI 工坊」查看生成进度`)
}

async function loadReports() {
  reportsLoading.value = true
  try { reports.value = await studyApi.reports() } catch { reports.value = [] } finally { reportsLoading.value = false }
}
async function generatePdf() {
  if (!viewObj.value) return
  reportGenerating.value = true
  try {
    const r = await studyApi.generateReport({ viewId: viewObj.value.id, paperId: viewObj.value.paperId })
    message.success('PDF 批改报告已生成并归档')
    if (r?.url) window.open(r.url, '_blank')
    await loadReports()
  } catch (e: any) { message.error(e?.message || '生成报告失败') } finally { reportGenerating.value = false }
}

// 自定义工作台组件块实数据渲染
const dash408 = ref<any>(null)
async function loadDashForBlocks() {
  if (dash408.value || !isCustomBlocksView.value) return
  try { dash408.value = await opsApi.statsDashboard('408') } catch {}
}
// 自定义工作台 checklist：按当前登录用户（uid）持久化勾选到后端 user-kv，跨设备不串状态
const todoStateMap = ref<Record<string, boolean>>({})
const todoKey = computed(() => 'wb-todo:' + String(viewObj.value?.viewKey || viewKey.value).replace(/[^A-Za-z0-9_.:-]/g, '_'))
async function restoreTodos() {
  try {
    const r: any = await opsApi.userKvGet(todoKey.value)
    const map = (r && typeof r.value === 'object' && r.value) ? r.value as Record<string, boolean> : {}
    todoStateMap.value = { ...map }
    blocks.value.forEach((b: any, bi: number) => {
      if (b.kind === 'checklist' && Array.isArray(b.items)) {
        b.items.forEach((it: any, i: number) => {
          const k = `${bi}:${i}`
          if (Object.prototype.hasOwnProperty.call(map, k)) it.done = map[k]
        })
      }
    })
  } catch {}
}
async function toggleTodoItem(b: any, bi: number, ii: number, done: boolean) {
  if (b?.items?.[ii]) b.items[ii].done = done
  todoStateMap.value = { ...todoStateMap.value, [`${bi}:${ii}`]: done }
  try { await opsApi.userKvPut(todoKey.value, todoStateMap.value) } catch { message.warning('待办状态保存失败，请重试') }
}
function metricVal(dataKey: string) {
  const d = dash408.value
  if (dataKey === 'countdown.days') {
    const now = new Date()
    let y = now.getFullYear()
    let target = new Date(`${y}-12-19T08:30:00`)
    if (now.getTime() > target.getTime() + 3 * 86400000) { y++; target = new Date(`${y}-12-19T08:30:00`) }
    const diff = Math.ceil((target.getTime() - now.getTime()) / 86400000)
    return diff >= 0 ? String(diff) + ' 天' : '已结束'
  }
  if (dataKey === 'stats.408.years') return String((d?.paperScores || []).filter((p: any) => Number(p.earned) > 0).length)
  if (dataKey === 'stats.408.latestScore') {
    const ps = (d?.paperScores || []).filter((p: any) => Number(p.earned) > 0).slice().sort((a: any, b: any) => Number(a.year || 0) - Number(b.year || 0))
    return ps.length ? `${ps[ps.length - 1].earned}` : '—'
  }
  if (dataKey === 'time.total') return (d?.kpi?.studyHours ?? '—') + ' 小时'
  return dataKey
}
function tableRows(b: any) {
  const ps = (dash408.value?.paperScores || []).filter((p: any) => Number(p.earned) > 0)
  return ps.map((p: any) => [String(p.year || ''), String(p.earned), String(p.fullScore), p.rate + '%'])
}
function colTitle(c: any) {
  const m = String(c).match(/label=([^},]+)/)
  return m ? m[1] : String(c)
}
function openLink(href: string) {
  const h = String(href || '')
  if (h.includes('/pool')) router.push('/pool?scope=408')
  else if (h.includes('408')) router.push('/papers?scope=408')
  else if (h.startsWith('#/')) router.push(h.slice(1))
  else router.push(h)
}

watch(isCustomBlocksView, v => { if (v) loadDashForBlocks() }, { immediate: true })
watch(topMode, m => { if (m === 'reports') loadReports() })
watch(viewKey, (nv) => {
  // 旧 slug 规范化跳转到同一视图数值主键时，无需整页重拉
  if (data.value?.view?.id != null && String(data.value.view.id) === String(nv)) return
  topMode.value = String(route.query.mode || '') === 'practice' ? 'practice' : 'archive'
  filterKey.value = 'all'; kw.value = ''
  Object.keys(expandedMap).forEach(k => delete expandedMap[Number(k)])
  Object.keys(inodeCache).forEach(k => delete inodeCache[Number(k)])
  load()
})
onMounted(() => {
  load()
  window.addEventListener('scroll', onScrollSpy, { passive: true })
})
onBeforeUnmount(() => {
  window.removeEventListener('scroll', onScrollSpy)
  if (scrollRaf) cancelAnimationFrame(scrollRaf)
})
</script>

<template>
  <div class="page-wrap view-archive-page">
    <NSpin :show="loading">
      <template v-if="data">
        <!-- 顶部总览头卡 -->
        <div class="paper-card v-head-card">
          <div class="v-head-top">
            <div>
              <div class="v-title-row">
                <h1 class="page-title" style="margin:0">{{ viewObj.name }}</h1>
                <NTag v-if="viewObj.paperId" size="small" :bordered="false" type="primary">做题档案详情</NTag>
                <NTag v-else-if="isCustomBlocksView" size="small" :bordered="false" type="warning">自定义组件工作台</NTag>
                <NTag v-else size="small" :bordered="false" type="info">视图题集档案</NTag>
                <NTag v-if="paperObj?.headline" size="small" :bordered="false" type="warning">{{ paperObj.headline }}</NTag>
              </div>
              <div class="v-sub">查看你的首刷得分、作答记录、四要素判卷讲评与完整解析子模块；点「重做整张卷」或单题「二刷本题」才重新作答</div>
            </div>
            <NSpace>
              <NButton size="small" type="primary" @click="goPracticeAll">
                <template #icon><AppIcon name="Play" :size="13" /></template>重做 / 刷这张卷
              </NButton>
              <NButton size="small" secondary @click="router.push({ path: '/drill', query: viewObj.paperId ? { viewId: String(viewObj.id) } : {} })">错题复现</NButton>
              <NButton size="small" secondary :loading="reportGenerating" @click="generatePdf">导出 PDF 批改报告</NButton>
              <NButton size="small" @click="topMode = 'reports'">历史报告</NButton>
            </NSpace>
          </div>

          <!-- 年份切换胶囊 -->
          <div v-if="siblingItems.length > 1" class="year-switch-bar">
            <span class="muted-sm" style="margin-right:4px">同科目年份：</span>
            <button
              v-for="s in siblingItems" :key="s.paperId"
              class="yr-pill" :class="{ on: s.active }"
              @click="switchPaperYear(s)"
            >{{ s.year }}</button>
          </div>

          <div v-if="!isCustomBlocksView" class="v-kpi-bar">
            <div class="vk-score">
              <span class="vk-label">{{ summary.isPartial ? '已录题目得分 / 已录满分' : '我的卷面成绩' }}</span>
              <div><b class="vk-big">{{ summary.earnedSum ?? summary.earned ?? 0 }}</b><span class="vk-full"> / {{ summary.recordedFull || summary.fullScore || 0 }} 分</span></div>
              <span v-if="summary.isPartial" class="muted-sm" style="display:block; font-size:11px; margin-top:2px">原卷满分 {{ summary.fullScore }} 分</span>
            </div>
            <div class="vk-cell">
              <div class="vk-label">已录题得分率</div>
              <div class="vk-val accent">{{ summary.rateByRecorded ?? summary.rate ?? 0 }}%</div>
            </div>
            <div class="vk-cell">
              <div class="vk-label">题量构成</div>
              <div class="vk-val-sm">已收录 {{ summary.count }} 题（选择 {{ summary.choiceCount }} · 填空 {{ summary.fillCount }} · 解答/综合 {{ summary.essayCount }}）</div>
            </div>
            <div class="vk-cell">
              <div class="vk-label">四色掌握 / 超时</div>
              <div class="vk-val-sm">对 {{ summary.rightCount }} · 部分 {{ summary.partCount }} · 错 {{ summary.wrongCount }}<span v-if="summary.overtimeMinutes" class="ot-tag">超时 {{ summary.overtimeMinutes }} 分钟</span></div>
            </div>
            <div class="vk-cell" v-if="totalStayText">
              <div class="vk-label">逐题累计停留</div>
              <div class="vk-val-sm">⏱ {{ totalStayText }}</div>
            </div>
          </div>

          <NTabs v-model:value="topMode" type="line" size="medium" class="v-mode-tabs">
            <NTabPane name="archive" :tab="isCustomBlocksView ? '工作台总览' : '做题详情（首刷档案 + 子模块）'" />
            <NTabPane name="practice" tab="重做整张卷 / 整卷研习" />
            <NTabPane name="reports" tab="历史 PDF 报告" />
          </NTabs>
        </div>

        <!-- Tab 1：做题详情 -->
        <div v-show="topMode === 'archive'" class="v-archive-wrap">
          <div v-if="isCustomBlocksView" class="wb-blocks">
            <div class="wb-grid">
              <div
                v-for="(b, bi) in blocks" :key="b.id || bi"
                class="paper-card wb-block"
                :style="{ gridColumn: b.span && Number(b.span) <= 6 ? 'span 6' : 'span 12' }"
              >
                <h3 v-if="b.title && b.kind !== 'hero'" class="wb-title">{{ b.title }}</h3>
                <template v-if="b.kind === 'hero'">
                  <h2 class="wb-hero-title">{{ b.title }}</h2>
                  <p v-if="b.text" class="wb-text">{{ b.text }}</p>
                </template>
                <p v-else-if="b.text && b.kind !== 'notice'" class="wb-text">{{ b.text }}</p>
                <p v-else-if="b.kind === 'notice'" class="wb-notice">{{ b.text }}</p>
                <div v-if="b.kind === 'metrics' && b.items" class="wb-metrics">
                  <div v-for="(it, i) in b.items" :key="i" class="wb-metric">
                    <div class="wb-m-val">{{ metricVal(it.data) }}</div>
                    <div class="wb-m-lab">{{ it.label }}</div>
                  </div>
                </div>
                <div v-if="b.kind === 'links' && b.items" class="wb-links">
                  <button v-for="(it, i) in b.items" :key="i" class="wb-link-btn" @click="openLink(it.href)">{{ it.label || it.title }} →</button>
                </div>
                <ul v-if="b.kind === 'checklist' && b.items" class="wb-check">
                  <li v-for="(it, i) in b.items" :key="i" :class="{ done: it.done }">
                    <NCheckbox :checked="!!it.done" size="small" @update:checked="(v: boolean) => toggleTodoItem(b, bi, i, v)">
                      <span :style="it.done ? 'text-decoration:line-through; color:var(--ink-muted)' : ''">{{ it.label }}</span>
                    </NCheckbox>
                  </li>
                </ul>
                <table v-if="b.kind === 'table'" class="wb-table">
                  <thead><tr><th v-for="(c, i) in b.columns" :key="i">{{ colTitle(c) }}</th></tr></thead>
                  <tbody><tr v-for="(row, ri) in tableRows(b)" :key="ri"><td v-for="(cell, ci) in row" :key="ci">{{ cell }}</td></tr></tbody>
                </table>
                <div v-if="b.html" class="rich-body" v-html="b.html" />
              </div>
            </div>
          </div>

          <!-- 部分收录说明：解释「缺题」真相（满分 150 只录了部分错题而非数据丢失） -->
          <NAlert v-if="summary.isPartial && !isCustomBlocksView" type="info" :bordered="false" class="partial-note">
            <template #header>本卷在题库中已收录 {{ summary.count }} 道题（原卷满分 {{ summary.fullScore }} 分）</template>
            <div style="display:flex; justify-content:space-between; align-items:center; flex-wrap:wrap; gap:10px">
              <span>题库对这些年份原本只录入了部分错题/重点题（共 {{ summary.count }} 题，已录题分值合计 {{ summary.recordedFull }} 分），并非题目丢失。左侧答题卡格内显示的是<strong>真实原卷题号</strong>；可在题库管理中向该卷对应题库补录缺失原题。</span>
              <NButton size="tiny" type="primary" secondary @click="goBankFill">去题库管理补录 / 查看题目</NButton>
            </div>
          </NAlert>

          <!-- 筛选栏 -->
          <div class="paper-card v-filter-bar">
            <div class="v-pills">
              <button
                v-for="f in filterTabs" :key="f.key"
                class="v-pill" :class="{ on: filterKey === f.key }"
                @click="filterKey = f.key as any"
              >{{ f.label }}</button>
            </div>
            <div class="v-filter-right">
              <NInput v-model:value="kw" size="small" clearable placeholder="搜题干 / 章节 / 题号" style="width:210px">
                <template #prefix><AppIcon name="Search" :size="13" /></template>
              </NInput>
              <NButton size="small" quaternary @click="setExpandAll(true)">全部展开</NButton>
              <NButton size="small" quaternary @click="setExpandAll(false)">全部收起</NButton>
              <NTooltip v-if="canWriteContent">
                <template #trigger>
                  <NButton size="small" secondary type="primary" :loading="batchGen.running" @click="generateAllAi">
                    一键解析<template v-if="batchGen.running"> ({{ batchGen.done }}/{{ batchGen.total }})</template>
                  </NButton>
                </template>
                为当前筛选下尚未生成 AI 解析的题目批量提交后台编排任务
              </NTooltip>
              <NButton size="small" class="mobile-sheet-btn" @click="showSheetMobile = true">答题卡</NButton>
            </div>
          </div>
          <NProgress v-if="batchGen.running" type="line" :percentage="batchGen.total ? Math.round(batchGen.done * 100 / batchGen.total) : 0" :show-indicator="false" style="margin:-8px 0 10px" />

          <div class="v-archive-grid">
            <!-- 左侧四色答题卡 -->
            <aside class="v-sheet paper-card">
              <div class="vs-head">答题卡 <span>{{ filteredItems.length }}/{{ summary.count }}</span></div>
              <div class="vs-sub-tip">格内为原卷题号 · 点击展开跳转</div>
              <div class="vs-summary">对 {{ summary.rightCount }} · 部分 {{ summary.partCount }} · 错 {{ summary.wrongCount }} · 未判 {{ summary.blankCount }}</div>
              <div class="vs-grid">
                <NTooltip v-for="(q, idx) in filteredItems" :key="q.id">
                  <template #trigger>
                    <button class="vs-cell" :class="[sheetCls(q), { cur: activeAnchorId === q.id }]" @click="scrollToQ(q)">{{ sheetLabel(q, idx) }}</button>
                  </template>
                  {{ q.qid }} · {{ q.state === 'blank' ? '未判卷' : `得分 ${q.answerRecord?.score ?? 0}/${q.maxScore} 分` }} · 点击跳题
                </NTooltip>
              </div>
              <div class="vs-legend">
                <span><i class="lg r" />对</span>
                <span><i class="lg p" />部分</span>
                <span><i class="lg w" />错</span>
                <span><i class="lg b" />未判</span>
              </div>
              <div v-if="totalStayText" class="vs-time">累计停留：{{ totalStayText }}</div>
            </aside>

            <!-- 目录 dentry 卡片流：默认展开前 8 个 inode，其余按需懒读 -->
            <div class="v-cards">
              <template v-if="filteredItems.length">
                <ArchiveQuestionCard
                  v-for="(q, i) in pagedCards"
                  :key="q.id"
                  :item="q"
                  :detail="inodeCache[q.id] || null"
                  :loading-detail="!!inodeLoading[q.id]"
                  :seq="(cardPage - 1) * cardPageSize + i + 1"
                  :expanded="isExpanded(q)"
                  :view-id="viewObj.id"
                  @toggle="toggleCard(q)"
                  @need-inode="ensureInode(q.id)"
                  @reload-inode="onReloadInode(q.id)"
                  @patch-entry="(p: any) => patchEntry(q.id, p)"
                  @tick-time="(sec: number) => onTickTime(q.id, sec)"
                  @directory-dirty="refreshDirectorySoft"
                  @open-detail="openDetail"
                />
              </template>
              <div v-else class="paper-card" style="padding:40px">
                <NEmpty description="当前筛选条件下没有题目，可切换上方分类查看全部判卷记录" />
              </div>
              <div v-if="filteredItems.length > cardPageSize" style="display:flex; justify-content:center; align-items:center; gap:12px; margin-top:14px">
                <NPagination v-model:page="cardPage" :page-size="cardPageSize" :item-count="filteredItems.length" size="small" />
                <span class="muted-sm">每页 {{ cardPageSize }} 题 · 共 {{ filteredItems.length }} 题（答题卡点击任意题号自动跳页）</span>
              </div>
            </div>
          </div>
        </div>

        <!-- Tab 2：重做整张卷 -->
        <div v-if="topMode === 'practice'" class="paper-card" style="padding:18px; margin-top:12px">
          <div class="muted-sm" style="margin-bottom:10px">当前为重新作答模式。复现与重刷记录与首刷档案分开保存，只有你显式勾选「覆盖已有首刷档案」时才改动首刷。</div>
          <PracticeWorkspace :view="viewObj" :heading="viewObj.name" />
        </div>

        <!-- Tab 3：历史报告 -->
        <div v-if="topMode === 'reports'" class="paper-card" style="padding:20px; margin-top:12px">
          <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:14px">
            <h3 style="margin:0">我的批改报告档案</h3>
            <NButton type="primary" size="small" :loading="reportGenerating" @click="generatePdf">生成本卷批改报告 PDF</NButton>
          </div>
          <NSpin :show="reportsLoading">
            <div v-if="reports.length" class="rep-list">
              <div v-for="r in reports" :key="r.id" class="rep-row">
                <div>
                  <div class="rep-title">{{ r.title }}</div>
                  <div class="muted-sm">{{ r.scopeLabel }} · {{ String(r.createdAt || '').slice(0, 16).replace('T', ' ') }}</div>
                </div>
                <a :href="`/api/reports/${r.id}/download`" target="_blank" style="text-decoration:none">
                  <NButton size="small" type="primary" secondary>在线查看 / 下载 PDF</NButton>
                </a>
              </div>
            </div>
            <NEmpty v-else description="还没有批改报告，点击右上角生成第一份 PDF 报告" style="padding:30px 0" />
          </NSpin>
        </div>

        <NDrawer v-model:show="showSheetMobile" placement="left" style="width:300px; max-width:calc(100vw - 90px)">
          <NDrawerContent title="答题卡导航" closable>
            <div class="vs-grid">
              <button v-for="(q, idx) in filteredItems" :key="q.id" class="vs-cell" :class="sheetCls(q)" @click="scrollToQ(q)">{{ sheetLabel(q, idx) }}</button>
            </div>
          </NDrawerContent>
        </NDrawer>
      </template>

      <div v-else-if="!loading" class="paper-card" style="padding:32px">
        <NEmpty :description="`未找到 viewKey 为「${viewKey}」的视图定义`">
          <template #extra><NButton type="primary" @click="router.push('/views')">前往视图管理</NButton></template>
        </NEmpty>
      </div>
    </NSpin>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" @changed="refreshDirectorySoft" />
  </div>
</template>

<style scoped>
.v-head-card { padding: 20px 24px 0; margin-bottom: 14px; }
.v-head-top { display: flex; justify-content: space-between; align-items: flex-start; gap: 14px; flex-wrap: wrap; }
.v-title-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.v-sub { font-size: 12.5px; color: var(--ink-muted); margin-top: 6px; }
.year-switch-bar { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; margin-top: 12px; padding: 8px 10px; background: var(--paper-bg); border-radius: 9px; }
.yr-pill { border: 1px solid var(--border-soft); background: var(--paper-card); color: var(--ink-secondary); font-size: 12px; border-radius: 99px; padding: 2px 10px; cursor: pointer; }
.yr-pill:hover { color: var(--brand); border-color: var(--brand); }
.yr-pill.on { background: var(--brand); color: #fff; border-color: var(--brand); font-weight: 600; }
.v-kpi-bar { display: flex; align-items: center; gap: 28px; padding: 16px 0 6px; flex-wrap: wrap; }
.vk-label { font-size: 12px; color: var(--ink-muted); margin-bottom: 4px; }
.vk-big { font-size: 34px; font-family: var(--font-serif); color: var(--accent); line-height: 1; }
.vk-full { font-size: 14px; color: var(--ink-secondary); margin-left: 4px; }
.vk-val { font-size: 22px; font-weight: 700; font-family: var(--font-serif); color: var(--ink-primary); }
.vk-val.accent { color: var(--brand); }
.vk-val-sm { font-size: 13px; color: var(--ink-primary); }
.ot-tag { margin-left: 10px; font-size: 11px; color: var(--accent); background: var(--accent-soft); padding: 2px 8px; border-radius: 99px; }
.v-mode-tabs { margin-top: 8px; }

.partial-note { margin-bottom: 12px; border-radius: 10px; font-size: 12.5px; }
.v-filter-bar { padding: 10px 14px; margin-bottom: 14px; display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.v-pills { display: flex; gap: 6px; flex-wrap: wrap; }
.v-pill { border: 1px solid transparent; background: var(--paper-bg-soft); color: var(--ink-secondary); padding: 4px 11px; border-radius: 99px; font-size: 12.5px; cursor: pointer; }
.v-pill.on { background: var(--brand); color: #fff; }
.v-filter-right { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }

.v-archive-grid { display: grid; grid-template-columns: 212px minmax(0, 1fr); gap: 16px; align-items: start; }
@media (max-width: 1080px) {
  .v-archive-grid { grid-template-columns: minmax(0, 1fr); }
  .v-sheet { display: none; }
  .mobile-sheet-btn { display: inline-flex !important; }
}
.mobile-sheet-btn { display: none; }
.v-sheet { position: sticky; top: 76px; max-height: calc(100vh - 96px); overflow-y: auto; padding: 14px; }
.vs-head { font-weight: 700; font-size: 13.5px; display: flex; justify-content: space-between; color: var(--ink-primary); }
.vs-sub-tip { font-size: 10.5px; color: var(--ink-muted); margin-top: 2px; }
.vs-summary { font-size: 11px; color: var(--ink-muted); margin: 6px 0 10px; }
.vs-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 6px; }
.vs-cell { height: 32px; border: 1px solid transparent; border-radius: 6px; font-size: 12px; font-weight: 600; cursor: pointer; background: var(--paper-bg-soft); color: var(--ink-secondary); transition: transform .12s; }
.vs-cell:hover { transform: scale(1.08); }
.vs-cell.s-right { background: rgba(59, 155, 118, 0.22); color: #2c7d5d; }
.vs-cell.s-part { background: rgba(212, 154, 42, 0.26); color: #9c6d0f; }
.vs-cell.s-wrong { background: rgba(211, 84, 69, 0.22); color: #c44334; }
.vs-cell.s-blank { background: var(--paper-bg-soft); border-color: var(--border-soft); }
.vs-cell.cur { outline: 2px solid var(--brand); outline-offset: 1px; }
.vs-legend { display: flex; justify-content: space-between; margin-top: 12px; font-size: 11px; color: var(--ink-secondary); }
.lg { display: inline-block; width: 9px; height: 9px; border-radius: 2px; margin-right: 3px; }
.lg.r { background: rgba(59,155,118,.6); } .lg.p { background: rgba(212,154,42,.7); } .lg.w { background: rgba(211,84,69,.6); } .lg.b { background: var(--ink-muted); }
.vs-time { margin-top: 10px; font-size: 11px; color: var(--ink-muted); border-top: 1px dashed var(--border-soft); padding-top: 8px; }

.wb-blocks { margin-bottom: 14px; }
.wb-grid { display: grid; grid-template-columns: repeat(12, 1fr); gap: 12px; }
@media (max-width: 960px) { .wb-grid .wb-block { grid-column: span 12 !important; } }
.wb-block { padding: 16px 20px; }
.wb-title { margin: 0 0 8px; font-family: var(--font-serif); color: var(--brand); }
.wb-metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(140px, 1fr)); gap: 12px; margin-top: 10px; }
.wb-metric { background: var(--paper-bg); padding: 12px; border-radius: 9px; text-align: center; }
.wb-m-val { font-size: 22px; font-weight: 700; color: var(--brand); }
.wb-m-lab { font-size: 12px; color: var(--ink-muted); margin-top: 4px; }
.wb-links { display: flex; gap: 8px; flex-wrap: wrap; }
.wb-hero-title { margin: 0 0 8px; font-size: 22px; font-family: var(--font-serif); color: var(--brand); }
.wb-text { margin: 0; color: var(--ink-secondary); font-size: 13.5px; line-height: 1.7; }
.wb-notice { margin: 0; padding: 10px 14px; border-left: 3px solid var(--accent); background: var(--accent-soft); border-radius: 6px; color: var(--ink-primary); font-size: 13.5px; }
.wb-link-btn { border: none; cursor: pointer; padding: 7px 16px; background: var(--brand); color: #fff; border-radius: 99px; font-size: 13px; margin-right: 8px; }
.wb-check { list-style: none; padding: 0; margin: 0; }
.wb-check li { display: flex; align-items: center; gap: 10px; padding: 8px 0; border-bottom: 1px dashed var(--border-soft); font-size: 13.5px; color: var(--ink-primary); }
.wb-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.wb-table th, .wb-table td { padding: 8px 10px; border-bottom: 1px solid var(--border-soft); text-align: left; color: var(--ink-primary); }
.wb-table th { color: var(--ink-muted); font-weight: 600; }

.rep-list { display: flex; flex-direction: column; gap: 10px; }
.rep-row { display: flex; justify-content: space-between; align-items: center; padding: 12px 14px; border: 1px solid var(--border-soft); border-radius: 9px; }
.rep-title { font-weight: 600; color: var(--ink-primary); }
</style>
