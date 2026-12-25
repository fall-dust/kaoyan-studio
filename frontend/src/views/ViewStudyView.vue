<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NSpin, NEmpty, NButton, NTabs, NTabPane, NInput, NTag, NProgress, NDrawer, NDrawerContent, NSpace, useMessage, NTooltip,
} from 'naive-ui'
import { studyApi, aiApi, opsApi } from '@/api'
import PracticeWorkspace from '@/components/PracticeWorkspace.vue'
import ArchiveQuestionCard from '@/components/ArchiveQuestionCard.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import AppIcon from '@/components/AppIcon.vue'

const route = useRoute()
const router = useRouter()
const message = useMessage()

const viewKey = computed(() => decodeURIComponent(String(route.params.viewKey || '')))
const loading = ref(true)
const data = ref<any>(null)
const topMode = ref<'archive' | 'practice' | 'drill' | 'reports'>('archive')
const filterKey = ref<'all' | 'wrongAll' | 'wrong' | 'part' | 'right' | 'blank' | 'starred' | 'note'>('all')
const kw = ref('')
const collapsedIds = ref<Record<number, boolean>>({})
const expandAllState = ref(true)
const showSheetMobile = ref(false)
const activeAnchorId = ref<number | null>(null)

const detailId = ref<number | null>(null)
const showDetail = ref(false)

// 历史报告
const reports = ref<any[]>([])
const reportsLoading = ref(false)
const reportGenerating = ref(false)

// 批量 AI 解析生成
const batchGen = ref({ running: false, done: 0, total: 0 })

const viewObj = computed(() => {
  if (!data.value?.view) return null
  const v = data.value.view
  // 兼容 PracticeWorkspace 需要的 paperId（camelCase 已在接口返回）
  return { ...v, paperId: v.paperId, viewKey: v.viewKey }
})
const summary = computed(() => data.value?.summary || {})
const items = computed<any[]>(() => data.value?.items || [])
const blocks = computed(() => {
  const cfg = viewObj.value?.config
  return cfg && Array.isArray(cfg.blocks) ? cfg.blocks : []
})
const isCustomBlocksView = computed(() => blocks.value.length > 0 && !viewObj.value?.paperId)

const filteredItems = computed(() => {
  const k = String(kw.value || '').trim().toLowerCase()
  return items.value.filter(q => {
    const r = q.answerRecord || {}
    const max = Number(r.maxScore ?? q.maxScore ?? 0)
    const got = Number(r.score ?? 0)
    const graded = !!(r.graded || r.noteMd)
    const isRight = graded && (r.isOk || (max > 0 && got >= max))
    const isPart = graded && !isRight && got > 0
    const isWrong = graded && !isRight && !isPart
    if (filterKey.value === 'wrongAll' && !isWrong && !isPart) return false
    if (filterKey.value === 'wrong' && !isWrong) return false
    if (filterKey.value === 'part' && !isPart) return false
    if (filterKey.value === 'right' && !isRight) return false
    if (filterKey.value === 'blank' && graded) return false
    if (filterKey.value === 'starred' && !q.myMeta?.starred) return false
    if (filterKey.value === 'note' && !q.myMeta?.personalNote) return false
    if (k) {
      const hay = `${q.qid} ${q.chapterName || ''} ${q.stemMd || ''}`.toLowerCase()
      if (!hay.includes(k)) return false
    }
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

async function load(keepExpand = false) {
  loading.value = true
  try {
    const d = await studyApi.archive({ viewKey: viewKey.value })
    data.value = d
    if (!keepExpand) {
      // 默认全部展开前 12 题，其余可一键全部展开，避免长卷一次性 DOM 卡顿又方便看详情
      collapsedIds.value = {}
      items.value.forEach((q, i) => { if (i >= 12) collapsedIds.value[q.id] = true })
      expandAllState.value = false
    }
  } catch (e: any) {
    message.error(e?.message || '加载试卷做题详情失败')
    data.value = null
  } finally {
    loading.value = false
  }
}

function setExpandAll(expand: boolean) {
  expandAllState.value = expand
  items.value.forEach(q => { collapsedIds.value[q.id] = !expand })
}
function isExpanded(q: any, idx: number) {
  // 折叠优先级高于默认展开
  return collapsedIds.value[q.id] !== true && (expandAllState.value || idx < 12 || collapsedIds.value[q.id] === false)
}
function toggleCard(q: any, idx: number) {
  collapsedIds.value[q.id] = isExpanded(q, idx)
}

const totalStayText = computed(() => {
  const s = Number(summary.value.totalStaySeconds || 0)
  if (!s) return ''
  return `${Math.floor(s / 60)} 分 ${s % 60} 秒`
})
function overtimeMin() {
  const ex = data.value?.paper?.extra
  return ex && (ex.overtime || ex.overtimeMinutes) ? (ex.overtime || ex.overtimeMinutes) : 0
}

function scrollToQ(q: any) {
  const i = items.value.indexOf(q)
  collapsedIds.value[q.id] = false
  activeAnchorId.value = q.id
  nextTick(() => {
    const el = document.getElementById('qcard-' + q.id)
    if (el) {
      const y = el.getBoundingClientRect().top + window.scrollY - 80
      window.scrollTo({ top: y, behavior: 'smooth' })
    }
  })
  showSheetMobile.value = false
}
function sheetCls(q: any) {
  const r = q.answerRecord || {}
  if (!r.graded && !r.noteMd) return 's-blank'
  const max = Number(r.maxScore ?? q.maxScore ?? 0), got = Number(r.score ?? 0)
  if (r.isOk || (max > 0 && got >= max)) return 's-right'
  if (got > 0) return 's-part'
  return 's-wrong'
}

function openDetail(id: number) { detailId.value = id; showDetail.value = true }
function goPracticeAll() { topMode.value = 'practice' }
function practiceOne() {
  topMode.value = 'practice'
  message.info('已进入本卷重刷模式，未勾选「覆盖已有首刷档案」时不会改动首刷成绩')
}

async function generateAllAi() {
  const targets = filteredItems.value.length ? filteredItems.value : items.value
  const need = targets.filter(q => !q.aiBlocks?.length)
  if (!need.length) { message.info('当前范围内题目都已有 AI 精编解析，可在单题「答案与解析」里单独重做'); return }
  batchGen.value = { running: true, done: 0, total: need.length }
  for (const q of need) {
    try { await aiApi.createTask({ questionId: q.id }) } catch {}
    batchGen.value.done++
  }
  batchGen.value.running = false
  message.success(`已提交 ${need.length} 道题的 AI 解析生成任务，后台正在逐题编排解析模块（可在「AI 工坊」查看进度）`)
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

const dash408 = ref<any>(null)
async function loadDashForBlocks() {
  if (dash408.value || !isCustomBlocksView.value) return
  try { dash408.value = await opsApi.statsDashboard('408') } catch {}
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
  if (dataKey === 'time.total') {
    return (d?.kpi?.studyHours ?? '—') + ' 小时'
  }
  return dataKey
}
function tableRows(b: any) {
  const ps = (dash408.value?.paperScores || []).filter((p: any) => Number(p.earned) > 0)
  return ps.map((p: any) => [String(p.year || ''), String(p.earned), String(p.fullScore), p.rate + '%'])
}
function colTitle(c: any) {
  const s = String(c)
  const m = s.match(/label=([^},]+)/)
  return m ? m[1] : s
}
function openLink(href: string) {
  const h = String(href || '')
  if (h.includes('/pool')) router.push('/pool?scope=408')
  else if (h.includes('408')) router.push('/papers?scope=408')
  else if (h.startsWith('#/')) router.push(h.slice(1))
  else router.push(h)
}
watch(isCustomBlocksView, (v) => { if (v) loadDashForBlocks() }, { immediate: true })

watch(topMode, (m) => { if (m === 'reports') loadReports() })
onMounted(load)
watch(viewKey, () => { topMode.value = 'archive'; filterKey.value = 'all'; load() })

function renderBlock(b: any) {
  return b
}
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
                <NTag v-if="viewObj.paperId" size="small" :bordered="false" type="primary">整卷做题档案</NTag>
                <NTag v-else-if="isCustomBlocksView" size="small" :bordered="false" type="warning">自定义组件工作台</NTag>
                <NTag v-else size="small" :bordered="false" type="info">视图题集档案</NTag>
              </div>
              <div class="v-sub">查看你的首刷判卷成绩、我的作答、四要素讲评与解析；「重做整张卷」才是重新作答</div>
            </div>
            <NSpace>
              <NButton size="small" secondary type="primary" @click="goPracticeAll">
                <template #icon><AppIcon name="Play" :size="13" /></template>重做 / 刷这张卷
              </NButton>
              <NButton size="small" secondary @click="router.push({ path: '/drill', query: viewObj.paperId ? { viewId: String(viewObj.id) } : {} })">错题复现</NButton>
              <NButton size="small" @click="topMode = 'reports'; loadReports()">历史批改报告</NButton>
            </NSpace>
          </div>

          <!-- 成绩指标条（纯自定义组件工作台不显示卷面分） -->
          <div v-if="!isCustomBlocksView" class="v-kpi-bar">
            <div class="vk-score">
              <span class="vk-label">我的卷面成绩</span>
              <div><b class="vk-big">{{ summary.earned ?? 0 }}</b><span class="vk-full"> / {{ summary.fullScore || 0 }} 分</span></div>
            </div>
            <div class="vk-cell">
              <div class="vk-label">得分率</div>
              <div class="vk-val accent">{{ summary.rate ?? 0 }}%</div>
            </div>
            <div class="vk-cell">
              <div class="vk-label">题量构成</div>
              <div class="vk-val-sm">共 {{ summary.count }} 题（选择 {{ summary.choiceCount }} · 填空 {{ summary.fillCount }} · 综合/解答 {{ summary.essayCount }}）</div>
            </div>
            <div class="vk-cell" v-if="totalStayText">
              <div class="vk-label">逐题累计停留</div>
              <div class="vk-val-sm">⏱ {{ totalStayText }}<span v-if="overtimeMin()" class="ot-tag">超时 {{ overtimeMin() }} 分钟</span></div>
            </div>
          </div>

          <NTabs v-model:value="topMode" type="line" size="medium" class="v-mode-tabs">
            <NTabPane name="archive" :tab="isCustomBlocksView ? '工作台总览' : '做题详情（首刷判卷档案）'" />
            <NTabPane name="practice" tab="重做 / 整卷研习" />
            <NTabPane name="drill" tab="复现模式" />
            <NTabPane name="reports" tab="历史 PDF 报告" />
          </NTabs>
        </div>

        <!-- Tab 1：做题详情 -->
        <div v-show="topMode === 'archive'" class="v-archive-wrap">
          <!-- 自由工作台组件视图（如「考前 20 天冲刺」6 类组件块实数据渲染） -->
          <div v-if="isCustomBlocksView" class="wb-blocks">
            <div class="wb-grid">
              <div
                v-for="b in blocks" :key="b.id"
                class="paper-card wb-block"
                :style="{ gridColumn: b.span && Number(b.span) <= 6 ? 'span 6' : 'span 12' }"
              >
                <h3 v-if="b.title && b.kind !== 'hero'" class="wb-title">{{ b.title }}</h3>
                <template v-if="b.kind === 'hero'">
                  <h2 class="wb-hero-title">{{ b.title }}</h2>
                  <p v-if="b.text" class="wb-text">{{ b.text }}</p>
                </template>
                <p v-else-if="b.text && b.kind !== 'notice'" class="wb-text">{{ b.text }}</p>
                <template v-else-if="b.kind === 'notice'">
                  <p class="wb-notice">{{ b.text }}</p>
                </template>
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
                    <NTag size="tiny" :type="it.done ? 'success' : 'default'" :bordered="false">{{ it.done ? '已完成' : '待办' }}</NTag>
                    <span>{{ it.label }}</span>
                  </li>
                </ul>
                <table v-if="b.kind === 'table'" class="wb-table">
                  <thead><tr><th v-for="(c, i) in b.columns" :key="i">{{ colTitle(c) }}</th></tr></thead>
                  <tbody>
                    <tr v-for="(row, ri) in tableRows(b)" :key="ri"><td v-for="(cell, ci) in row" :key="ci">{{ cell }}</td></tr>
                  </tbody>
                </table>
                <div v-if="b.html" class="rich-body" v-html="b.html" />
              </div>
            </div>
            <div v-if="items.length" class="muted-sm" style="margin:14px 0 8px">该视图挂载的 {{ items.length }} 道题（首刷判卷档案如下）：</div>
          </div>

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
              <NTooltip>
                <template #trigger>
                  <NButton size="small" secondary type="primary" :loading="batchGen.running" @click="generateAllAi">一键生成解析</NButton>
                </template>
                为当前筛选下还没有 AI 解析的题目批量提交生成任务
              </NTooltip>
              <NButton size="small" class="mobile-sheet-btn" @click="showSheetMobile = true">答题卡</NButton>
            </div>
          </div>

          <div class="v-archive-grid">
            <!-- 左侧四色答题卡（吸顶独立滚动） -->
            <aside class="v-sheet paper-card">
              <div class="vs-head">答题卡 <span>{{ filteredItems.length }}/{{ summary.count }}</span></div>
              <div class="vs-summary">对 {{ summary.rightCount }} · 部分 {{ summary.partCount }} · 错 {{ summary.wrongCount }} · 未判 {{ summary.blankCount }}</div>
              <div class="vs-grid">
                <NTooltip v-for="(q, idx) in filteredItems" :key="q.id">
                  <template #trigger>
                    <button class="vs-cell" :class="[sheetCls(q), { cur: activeAnchorId === q.id }]" @click="scrollToQ(q)">{{ idx + 1 }}</button>
                  </template>
                  {{ q.qid }} · 得分 {{ q.answerRecord?.score ?? '—' }}/{{ q.maxScore }} · 点击定位
                </NTooltip>
              </div>
              <div class="vs-legend">
                <span><i class="lg r" />对</span>
                <span><i class="lg p" />部分</span>
                <span><i class="lg w" />错</span>
                <span><i class="lg b" />未判</span>
              </div>
            </aside>

            <!-- 做题详情题卡流 -->
            <div class="v-cards">
              <template v-if="filteredItems.length">
                <ArchiveQuestionCard
                  v-for="(q, idx) in filteredItems"
                  :key="q.id"
                  :item="q"
                  :seq="idx + 1"
                  :expanded="isExpanded(q, idx)"
                  @toggle="toggleCard(q, items.indexOf(q))"
                  @refresh="load(true)"
                  @open-detail="openDetail"
                  @practice-one="practiceOne"
                />
              </template>
              <div v-else class="paper-card" style="padding:40px">
                <NEmpty description="当前筛选条件下没有题目，可切换上方分类查看全部判卷记录" />
              </div>
            </div>
          </div>
        </div>

        <!-- Tab 2/3：重做/复现（显式切换后才进入答题器） -->
        <div v-if="topMode === 'practice' || topMode === 'drill'" class="paper-card" style="padding:18px; margin-top:12px">
          <div class="muted-sm" style="margin-bottom:10px">当前为重新作答模式。复现记录与首刷档案分开保存，只有你显式勾选「覆盖已有首刷档案」并提交时才改动首刷。</div>
          <PracticeWorkspace :view="viewObj" :heading="viewObj.name" />
        </div>

        <!-- Tab 4：历史报告 -->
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
              <button v-for="(q, idx) in filteredItems" :key="q.id" class="vs-cell" :class="sheetCls(q)" @click="scrollToQ(q)">{{ idx + 1 }}</button>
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

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" @changed="load(true)" />
  </div>
</template>

<style scoped>
.v-head-card { padding: 20px 24px 0; margin-bottom: 14px; }
.v-head-top { display: flex; justify-content: space-between; align-items: flex-start; gap: 14px; flex-wrap: wrap; }
.v-title-row { display: flex; align-items: center; gap: 10px; }
.v-sub { font-size: 12.5px; color: var(--ink-muted); margin-top: 6px; }
.v-kpi-bar { display: flex; align-items: center; gap: 28px; padding: 16px 0 6px; flex-wrap: wrap; }
.vk-label { font-size: 12px; color: var(--ink-muted); margin-bottom: 4px; }
.vk-big { font-size: 34px; font-family: var(--font-serif); color: var(--accent); line-height: 1; }
.vk-full { font-size: 14px; color: var(--ink-secondary); margin-left: 4px; }
.vk-val { font-size: 22px; font-weight: 700; font-family: var(--font-serif); color: var(--ink-primary); }
.vk-val.accent { color: var(--brand); }
.vk-val-sm { font-size: 13px; color: var(--ink-primary); }
.ot-tag { margin-left: 10px; font-size: 11px; color: var(--accent); background: var(--accent-soft); padding: 2px 8px; border-radius: 99px; }
.v-mode-tabs { margin-top: 8px; }

.v-filter-bar { padding: 10px 14px; margin-bottom: 14px; display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.v-pills { display: flex; gap: 6px; flex-wrap: wrap; }
.v-pill {
  border: 1px solid transparent; background: var(--paper-bg-soft); color: var(--ink-secondary);
  padding: 4px 11px; border-radius: 99px; font-size: 12.5px; cursor: pointer;
}
.v-pill.on { background: var(--brand); color: #fff; }
.v-filter-right { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }

.v-archive-grid { display: grid; grid-template-columns: 210px minmax(0, 1fr); gap: 16px; align-items: start; }
@media (max-width: 1080px) {
  .v-archive-grid { grid-template-columns: minmax(0, 1fr); }
  .v-sheet { display: none; }
  .mobile-sheet-btn { display: inline-flex !important; }
}
.mobile-sheet-btn { display: none; }
.v-sheet { position: sticky; top: 76px; max-height: calc(100vh - 96px); overflow-y: auto; padding: 14px; }
.vs-head { font-weight: 700; font-size: 13.5px; display: flex; justify-content: space-between; color: var(--ink-primary); }
.vs-summary { font-size: 11px; color: var(--ink-muted); margin: 6px 0 10px; }
.vs-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 6px; }
.vs-cell {
  height: 32px; border: none; border-radius: 6px; font-size: 12px; font-weight: 600; cursor: pointer;
  background: var(--paper-bg-soft); color: var(--ink-secondary); transition: transform .12s;
}
.vs-cell:hover { transform: scale(1.08); }
.vs-cell.s-right { background: rgba(59, 155, 118, 0.2); color: #2c7d5d; }
.vs-cell.s-part { background: rgba(212, 154, 42, 0.24); color: #9c6d0f; }
.vs-cell.s-wrong { background: rgba(211, 84, 69, 0.2); color: #c44334; }
.vs-cell.cur { outline: 2px solid var(--brand); outline-offset: 1px; }
.vs-legend { display: flex; justify-content: space-between; margin-top: 12px; font-size: 11px; color: var(--ink-secondary); }
.lg { display: inline-block; width: 9px; height: 9px; border-radius: 2px; margin-right: 3px; }
.lg.r { background: rgba(59,155,118,.6); } .lg.p { background: rgba(212,154,42,.7); } .lg.w { background: rgba(211,84,69,.6); } .lg.b { background: var(--ink-muted); }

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
.wb-check li.done span { text-decoration: line-through; color: var(--ink-muted); }
.wb-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.wb-table th, .wb-table td { padding: 8px 10px; border-bottom: 1px solid var(--border-soft); text-align: left; color: var(--ink-primary); }
.wb-table th { color: var(--ink-muted); font-weight: 600; }
.wb-link-btn:hover { opacity: .9; }

.rep-list { display: flex; flex-direction: column; gap: 10px; }
.rep-row { display: flex; justify-content: space-between; align-items: center; padding: 12px 14px; border: 1px solid var(--border-soft); border-radius: 9px; }
.rep-title { font-weight: 600; color: var(--ink-primary); }
</style>
