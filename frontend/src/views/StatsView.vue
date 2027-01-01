<script setup lang="ts">
import { computed, h, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { NSpin, NTag, NSelect, NButton } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import SubjectLabel from '@/components/SubjectLabel.vue'
import * as echarts from 'echarts'
import { opsApi, dictApi } from '@/api'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import LearningLoopPanel from '@/components/LearningLoopPanel.vue'
import { useSpaceParam, useSpaceEnv, firstQueryStr } from '@/utils/spaceEnv'
import { normalizeSubjectCode, subjectDisplayLabel, subjectLabel } from '@/utils/subjectScope'
import { renderSubjectOption } from '@/utils/subjectRender'
import { useThemeStore } from '@/stores/theme'
import { useRoute, useRouter } from 'vue-router'

const route = useRoute()
const router = useRouter()
const themeStore = useThemeStore()
const scopeParam = useSpaceParam('scope', '')
const { env: spaceEnv } = useSpaceEnv()

function parseScope(v: unknown): string {
  const s = String(v ?? '').trim()
  return s || 'all'
}
const scope = ref<string>(parseScope(scopeParam.value))
watch(scopeParam, v => {
  const next = parseScope(v)
  if (scope.value !== next) scope.value = next
})

/** 科目下拉项来自用户「我的科目」字典（含自定义科目），不再写死 408/数二/数据库/英语 */
const subjectOptions = ref<{ label: string; value: string; code?: string; name?: string }[]>([{ label: '全部科目', value: 'all' }])
const subjectNameMap = ref<Record<string, string>>({})
const scopeLabel = computed(() => {
  if (scope.value === 'all') return '全部科目'
  return subjectNameMap.value[scope.value]
    || subjectOptions.value.find(o => o.value === scope.value)?.label
    || scope.value
})

// 空间环境变量来源追踪（契约：URL 显式 query > 当前空间 settingsJson.env.scope > 默认 'all'）
const urlScopeExplicit = computed(() => firstQueryStr(route.query.scope) !== '')
const envScopeDefault = computed(() => normalizeSubjectCode(String(spaceEnv.value.scope ?? '')))
const scopeFromEnv = computed(() => !urlScopeExplicit.value && !!envScopeDefault.value)
const envScopeLabel = computed(() => subjectNameMap.value[envScopeDefault.value] || subjectLabel(envScopeDefault.value) || envScopeDefault.value)

function onScopeChange(v: string) {
  const s = parseScope(v)
  scope.value = s
  const cur = route.query.scope ? String(route.query.scope) : ''
  if (cur === s) return
  router.replace({ query: { ...route.query, scope: s } })
}
/** 清除 URL 中的临时 scope 覆盖，交还给当前空间环境变量 settingsJson.env.scope */
function resetToEnvScope() {
  const q: Record<string, any> = { ...route.query }
  delete q.scope
  router.replace({ query: q })
}
function onExamSubjectChange(v: string) { examSubject.value = String(v) }
function onExamModeChange(v: string | number | boolean) { examViewMode.value = v === 'paper' ? 'paper' : 'source' }
function onModuleDimChange(v: string | number) {
  const s = String(v)
  moduleDim.value = s === 'section' || s === 'chapter' ? s : 'book'
}
const examModeItems: { value: 'source' | 'paper'; label: string }[] = [
  { value: 'source', label: '来源年份掌握度' },
  { value: 'paper', label: '真题整卷首刷' },
]
const moduleDimItems: { value: 'book' | 'section' | 'chapter'; label: string }[] = [
  { value: 'book', label: '资料来源' },
  { value: 'section', label: '板块' },
  { value: 'chapter', label: '章节' },
]

const loading = ref(false)
const d = ref<any>(null)
const detailId = ref<number | null>(null)
const showDetail = ref(false)

// 真题专区内部视图偏好：支持空间 settingsJson.env 预置（examSubject / examMode / moduleDim），
// 但科目范围不再独立解耦——选定具体科目 scope 时，真题专区严格只展示该科目的数据。
const examSubject = ref('')
const examViewMode = ref<'source' | 'paper'>('source')
const moduleDim = ref<'section' | 'book' | 'chapter'>('book')
const examSubjectParam = useSpaceParam('examSubject', '')
const examModeParam = useSpaceParam('examMode', '')
const moduleDimParam = useSpaceParam('moduleDim', '')
watch(examSubjectParam, v => { if (v) examSubject.value = v }, { immediate: true })
watch(examModeParam, v => { if (v === 'paper' || v === 'source') examViewMode.value = v }, { immediate: true })
watch(moduleDimParam, v => { if (v === 'book' || v === 'section' || v === 'chapter') moduleDim.value = v }, { immediate: true })

const examStats = computed(() => d.value?.examStats || { tracks: [], mockPapers: [] })
const tracks = computed<any[]>(() => {
  const all = examStats.value.tracks || []
  return scope.value === 'all' ? all : all.filter((t: any) => String(t.subjectCode || '') === scope.value)
})
const mockPapers = computed<any[]>(() => {
  const all = examStats.value.mockPapers || []
  return scope.value === 'all' ? all : all.filter((m: any) => String(m.subjectCode || '') === scope.value)
})
/** 真题专区生效科目：全部科目时可在专区 tab 内切换 408/数二；选定具体科目时锁定该科目 */
const effectiveExamSubject = computed(() => scope.value !== 'all' ? scope.value : examSubject.value)

const examSubjectOptions = computed(() => {
  const map = new Map<string, string>()
  for (const t of tracks.value) map.set(String(t.subjectCode), subjectDisplayLabel(t.subjectName, t.subjectCode))
  for (const m of mockPapers.value) {
    const sc = String(m.subjectCode || '')
    if (sc && !map.has(sc)) map.set(sc, subjectNameMap.value[sc] || subjectLabel(sc))
  }
  return [...map.entries()].map(([value, label]) => ({ label, value }))
})

/** 真题专区科目分段控件：标签渲染为「名称 + 灰色小字代码」VNode（字符串 label 仍保留给纯文本上下文） */
const examSubjectSegItems = computed(() => examSubjectOptions.value.map(o => ({
  value: o.value,
  label: h(SubjectLabel, { code: o.value, size: 'small' }),
})))

const activeExamSubjectLabel = computed(() => {
  if (scope.value !== 'all') return scopeLabel.value
  return examSubjectOptions.value.find(o => o.value === effectiveExamSubject.value)?.label
    || subjectNameMap.value[effectiveExamSubject.value]
    || '当前科目'
})
/** 其它科目预测卷跳转只在「全部科目」下提供，具体科目下绝不跨科目引导 */
const otherMockSubjects = computed(() => {
  if (scope.value !== 'all') return []
  const list = examSubjectOptions.value
    .filter(o => o.value !== effectiveExamSubject.value)
    .map(o => ({ ...o, count: mockPapers.value.filter(m => String(m.subjectCode || '') === o.value).length }))
  return list.filter(o => o.count > 0)
})

const activeExamTrack = computed(() =>
  tracks.value.find(t => String(t.subjectCode) === effectiveExamSubject.value) || null
)
const filteredMocks = computed(() => {
  if (!effectiveExamSubject.value) return mockPapers.value
  return mockPapers.value.filter(m => String(m.subjectCode || '') === effectiveExamSubject.value)
})
const subjectPaperYears = computed<any[]>(() => {
  const list = activeExamTrack.value?.paperYears || []
  return effectiveExamSubject.value ? list.filter((p: any) => !p.subjectCode || p.subjectCode === effectiveExamSubject.value) : list
})

const examEmptyHint = computed(() => {
  if (examViewMode.value === 'paper') return '当前科目暂无已完成首刷判卷的整张真题记录；完成一套真题首刷后，这里会按年份展示整卷得分率'
  return '当前科目暂无带 exam 标记的真题题目；可在题目「扩展字段 JSON」标记 meta.exam（如 {"exam":{"year":2013,"kind":"PAST"}}）后自动纳入'
})
/** 两个视图的口径说明：来源年份图与整卷首刷图在整卷真题上必须同源一致，避免封存后重判导致分叉 */
const examAxisHint = computed(() => examViewMode.value === 'source'
  ? '来源年份按真题整卷首刷封存快照聚合，与「真题整卷首刷」同源；未进整卷的来源题按当前判分投影 · 纵轴为得分率（0–100%）'
  : '整卷首刷封存成绩（同卷优先已封存批次） · 纵轴为得分率（0–100%）')

function fmtDuration(secRaw: any): string {
  const sec = Math.max(0, Math.round(Number(secRaw) || 0))
  if (sec >= 3600) return (sec / 3600).toFixed(1).replace(/\.0$/, '') + ' 小时'
  if (sec >= 60) return Math.round(sec / 60) + ' 分钟'
  return sec + ' 秒'
}
const kpis = computed(() => {
  const k = d.value?.kpi || {}
  const f = d.value?.funnel || {}
  return [
    { label: '题库题目总数', val: k.totalQ ?? 0, sub: `已判 ${k.gradedQ ?? 0} 题 · 完成度 ${k.completionRate != null ? k.completionRate + '%' : '—'}` },
    { label: '当前判对率', val: `${k.okRate ?? 0}%`, sub: `按已判 ${k.gradedQ ?? 0} 题计算（与得分率同分母）` },
    { label: '满分加权得分率', val: k.gradedScoreRate != null ? `${k.gradedScoreRate}%` : '—', sub: 'Σ实得分 / Σ已判题满分（不按题数等权平均）' },
    { label: '错题库在池题数', val: k.inPool ?? 0, sub: `其中已判对仍留池 ${f.inPoolAlsoOk ?? 0} 题（见闭环漏斗）` },
    { label: '累计学习时长', val: `${k.studyHours ?? 0}h`, sub: `${k.timedQ ?? 0} 道题有本人停留计时记录` },
    { label: '题内笔记 / 加星收藏', val: `${k.myNotes ?? 0} / ${k.starred ?? 0}`, sub: '个人笔记题数 / 加星收藏题数' },
  ]
})

const moduleRows = computed<any[]>(() => {
  const mr = d.value?.moduleRates || {}
  const list = mr[moduleDim.value] || []
  return list.filter((x: any) => x.scoreRate != null)
})
const moduleDimLabel = computed(() => ({ section: '板块', book: '资料来源', chapter: '章节' }[moduleDim.value]))
const moduleDimSub = computed(() => moduleDim.value === 'chapter'
  ? '当前维度：章节（按已判题数最多的前 12 个章节展示，避免单题 0% 冷门细点刷屏） · 得分率均以已判题满分计'
  : `当前维度：${moduleDimLabel.value}（按得分率从低到高） · 得分率与判对率均以已判题为准`)
const viewScoreRows = computed<any[]>(() => (d.value?.viewScores || []).filter((v: any) => v.scoreRate != null))
const viewScoresEmptyHint = computed(() => scope.value === 'all'
  ? '完成非真题/预测类练习卷判分后，在此对比各卷得分率；真题与预测卷请见上方专区'
  : '当前科目的真题与预测专区卷已归入上方「真题与预测专区」，不在此重复计入；切回「全部科目」可查看其它科目的练习卷')

/** 已明确归因（排除「未记录错因」）的分类与样本量 */
const lossAttributed = computed<any[]>(() =>
  (d.value?.lossReasons || []).filter((x: any) => x.name !== '未记录错因' && Number(x.value) > 0)
)
const lossAttributedTotal = computed(() => lossAttributed.value.reduce((s: number, x: any) => s + Number(x.value || 0), 0))

const chartEls: Record<string, HTMLElement | null> = {}
let charts: echarts.ECharts[] = []
let chartPalette: Record<string, any> = {}
let resizeObserver: ResizeObserver | null = null

function syncResizeObserver() {
  if (typeof ResizeObserver === 'undefined') return
  if (!resizeObserver) {
    resizeObserver = new ResizeObserver((entries) => {
      for (const entry of entries) {
        const w = Math.floor(entry.contentRect.width)
        const h = Math.floor(entry.contentRect.height)
        if (w <= 0 || h <= 0) continue
        const el = entry.target as HTMLElement
        const c = echarts.getInstanceByDom(el)
        if (c && (c.getWidth() !== w || c.getHeight() !== h)) c.resize({ width: w, height: h })
      }
    })
  }
  resizeObserver.disconnect()
  Object.values(chartEls).forEach(el => { if (el) resizeObserver!.observe(el) })
}

function setEl(key: string) {
  return (el: any) => { chartEls[key] = el as HTMLElement | null }
}
function openQ(id: number) { detailId.value = id; showDetail.value = true }

function renderCharts() {
  charts.forEach(c => c.dispose())
  charts = []
  if (!d.value) return
  const isDark = themeStore.dark
  const css = getComputedStyle(document.documentElement)
  const readVar = (name: string, fallback: string) => (css.getPropertyValue(name) || '').trim() || fallback
  const cardBg = readVar('--paper-card', isDark ? '#1c2129' : '#fdfbf6')
  const cardHover = readVar('--paper-card-hover', isDark ? '#232935' : '#f8f5ee')
  const axisColor = readVar('--ink-secondary', isDark ? '#c8d0da' : '#4a555b')
  const labelColor = readVar('--ink-primary', isDark ? '#e8edf3' : '#263033')
  const axisLineColor = readVar('--ink-muted', isDark ? '#4c5766' : '#cbd2d6')
  const splitColor = readVar('--border-soft', isDark ? 'rgba(255,255,255,.075)' : 'rgba(34,60,56,.08)')
  const baseText = { color: axisColor }
  chartPalette = { isDark, cardBg, cardHover, axisColor, labelColor, axisLineColor, splitColor, tooltipText: labelColor, tooltipBorder: splitColor }
  const grid = { left: 50, right: 24, top: 42, bottom: 36, containLabel: true }

  // 1. 真题趋势（得分率 0–100%；「来源年份掌握度」与「真题整卷首刷」二选一，不再从标题抠年份）
  if (examViewMode.value === 'source') {
    const sy = (activeExamTrack.value?.sourceYears || []).slice().sort((a: any, b: any) => Number(a.year) - Number(b.year))
    if (sy.length) {
      make('examTrend', {
        tooltip: {
          trigger: 'axis',
          formatter: (params: any) => {
            const r = sy[params?.[0]?.dataIndex]
            if (!r) return ''
            const snapN = Number(r.snapshotCount || 0)
            const projN = Number(r.projectionCount || 0)
            const sourceLine = snapN > 0
              ? (projN > 0
                ? `<br/>首刷封存快照 ${snapN} 题 · 其余 ${projN} 题按当前判分投影`
                : '<br/>口径：真题整卷首刷封存快照，与「真题整卷首刷」同源')
              : '<br/>口径：当前判分投影（无整卷首刷记录的来源题）'
            return `<b>${r.year} 年来源题</b><br/>已判 ${r.gradedCount}/${r.questionCount} 题 · 实得分 ${r.got}/${r.full} 分${sourceLine}<br/>得分率：${r.scoreRate != null ? r.scoreRate + '%' : '尚未判分'}`
          },
        },
        grid,
        xAxis: { type: 'category', data: sy.map((r: any) => `${r.year}`), axisLabel: { interval: 0, rotate: sy.length > 10 ? 38 : 0, fontSize: 11, ...baseText } },
        yAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
        series: [{
          name: '来源年份得分率', type: 'bar', barMaxWidth: 32,
          data: sy.map((r: any) => r.scoreRate),
          itemStyle: { color: themeStore.primary || '#3fa796', borderRadius: [4, 4, 0, 0] },
          labelLayout: { hideOverlap: true },
          label: { show: true, position: 'top', formatter: (p: any) => p.value != null ? `${Math.round(Number(p.value))}%` : '', color: axisColor, fontSize: 11 },
        }],
      })
    } else clearChart('examTrend')
  } else {
    const py = subjectPaperYears.value.slice().sort((a: any, b: any) => Number(a.year) - Number(b.year))
    if (py.length) {
      make('examTrend', {
        tooltip: {
          trigger: 'axis',
          formatter: (params: any) => {
            const p = py[params?.[0]?.dataIndex]
            if (!p) return ''
            return `<b>${p.title}</b>（${p.year} 年）<br/>首刷实得分：${p.earned} / ${p.maxScore} 分<br/>得分率：${p.scoreRate != null ? p.scoreRate + '%' : '—'}<br/>判卷时间：${p.gradedAt || ''}`
          },
        },
        grid,
        xAxis: { type: 'category', data: py.map((p: any) => String(p.year)), axisLabel: { rotate: py.length > 12 ? 35 : 0, fontSize: 11, ...baseText } },
        yAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
        series: [{
          name: '真题整卷首刷得分率', type: 'bar', barMaxWidth: 32,
          data: py.map((p: any) => p.scoreRate),
          itemStyle: { color: '#3f7d74', borderRadius: [4, 4, 0, 0] },
          labelLayout: { hideOverlap: true },
          label: { show: true, position: 'top', formatter: (p: any) => p.value != null ? `${Math.round(Number(p.value))}%` : '', color: axisColor, fontSize: 11 },
        }],
      })
    } else clearChart('examTrend')
  }

  // 2. 一般练习视图得分率对比（排除真题与预测专区视图；优先完整会话，无完整会话按已判题满分加权）
  const vs = viewScoreRows.value.slice().sort((a: any, b: any) => Number(b.scoreRate) - Number(a.scoreRate)).slice(0, 12).reverse()
  if (vs.length) {
    make('viewScores', {
      tooltip: {
        trigger: 'axis',
        formatter: (params: any) => {
          const r = vs[params?.[0]?.dataIndex]
          if (!r) return ''
          const cov = r.questionCount ? `<br/>已判 ${r.gradedCount}/${r.questionCount} 题` : ''
          return `<b>${r.title}</b><br/>${r.sessionKindLabel} · 实得分 ${r.earned} / ${r.fullScore} 分${cov}<br/>得分率：${r.scoreRate}%`
        },
      },
      grid: { ...grid, left: 12, right: 64, top: 16, bottom: 30 },
      xAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
      yAxis: { type: 'category', data: vs.map((r: any) => String(r.title)), axisTick: { show: false }, axisLabel: { interval: 0, fontSize: 11, width: 150, margin: 14, overflow: 'truncate', ...baseText } },
      series: [{
        name: '得分率', type: 'bar', barMaxWidth: 14,
        data: vs.map((r: any) => r.scoreRate),
        label: { show: true, position: 'right', distance: 6, formatter: '{c}%', color: labelColor, fontSize: 11 },
        itemStyle: { color: '#5b8db8', borderRadius: [0, 4, 4, 0] },
      }],
    })
  } else clearChart('viewScores')

  // 3. 模块/资料/章节得分率（同一套 okRate 与 scoreRate 分母 = 已判题数）
  const mr = moduleRows.value
  if (mr.length) {
    const show = mr.slice(0, 12).reverse()
    make('module', {
      tooltip: {
        trigger: 'axis',
        formatter: (params: any) => {
          const r = show[params?.[0]?.dataIndex]
          if (!r) return ''
          return `<b>${r.label}</b><br/>已判 ${r.judged}/${r.total} 题 · 判对率 ${r.okRate}% · 得分率 ${r.scoreRate != null ? r.scoreRate + '%' : '—'}`
        },
      },
      grid: { ...grid, left: 12, right: 64, top: 16, bottom: 34 },
      xAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
      yAxis: { type: 'category', data: show.map((b: any) => String(b.label)), axisTick: { show: false }, axisLabel: { interval: 0, fontSize: 11, width: 140, margin: 14, overflow: 'truncate', ...baseText } },
      series: [{
        name: '得分率', type: 'bar', barMaxWidth: 14,
        data: show.map((b: any) => b.scoreRate),
        label: { show: true, position: 'right', distance: 6, formatter: '{c}%', color: labelColor, fontWeight: 600 },
        itemStyle: { color: themeStore.primary || '#3fa796', borderRadius: [0, 4, 4, 0] },
      }],
    })
  } else clearChart('module')

  // 4. 题型得分率（四类固定协议条形图：绝不把「各题型得分率」当饼图份额相加）
  const tr = d.value.typeRates || []
  make('type', {
    tooltip: {
      trigger: 'axis',
      formatter: (params: any) => {
        const r = tr[params?.[0]?.dataIndex]
        if (!r) return ''
        return `<b>${r.label}</b><br/>已判 ${r.judged}/${r.total} 题 · 判对率 ${r.okRate}%<br/>得分率：${r.scoreRate != null ? r.scoreRate + '%' : '尚未判分'}`
      },
    },
    grid: { ...grid, top: 28, left: 40 },
    xAxis: { type: 'category', data: tr.map((t: any) => t.label), axisLabel: { fontSize: 11, ...baseText } },
    yAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
    series: [{
      type: 'bar', barMaxWidth: 44,
      data: tr.map((t: any) => t.scoreRate),
      itemStyle: { color: (p: any) => ['#4a9e92', '#3d70a6', '#d49a2a', '#c46a58'][p.dataIndex % 4], borderRadius: [4, 4, 0, 0] },
      label: { show: true, position: 'top', formatter: (p: any) => p.value != null ? `${p.value}%` : '未判', color: labelColor, fontSize: 11, fontWeight: 600 },
    }],
  })

  // 5. 错题闭环漏斗（严格嵌套子集：N1 ≥ N2 ≥ N3 ≥ N4）
  const steps = d.value.funnel?.steps || []
  const fVals = steps.map((s: any) => Number(s.value || 0))
  const colors = ['#b54534', '#a87318', '#3d70a6', '#2b7f62']
  make('funnel', {
    tooltip: { trigger: 'item', formatter: (p: any) => `${p.name}：${p.value} 题` },
    series: [{
      type: 'funnel', left: '4%', width: '92%', top: 12, bottom: 12,
      sort: 'none', minSize: '34%', maxSize: '100%', gap: 6,
      label: { show: true, position: 'inside', formatter: '{b}：{c}', color: '#ffffff', fontSize: 12, fontWeight: 600, textBorderWidth: 0, textShadowColor: 'rgba(0,0,0,.38)', textShadowBlur: 4 },
      labelLine: { show: false },
      data: steps.map((s: any, i: number) => ({ name: s.label, value: fVals[i], itemStyle: { color: colors[i % 4] } })),
    }],
  })

  // 6. 近 30 天作答节奏（首刷 / 重刷研习 / 复现 按次作答流水）
  const dr = d.value.dailyRhythm || []
  make('rhythm', {
    tooltip: { trigger: 'axis' },
    legend: { data: ['首刷', '重刷/研习', '错题复现', '判对次数'], textStyle: baseText, top: 0 },
    grid: { ...grid, left: 36, top: 44 },
    xAxis: { type: 'category', data: dr.map((r: any) => r.date), axisLabel: { fontSize: 10, rotate: 40, ...baseText } },
    yAxis: { type: 'value', minInterval: 1, axisLabel: baseText },
    series: [
      { name: '首刷', type: 'bar', stack: 'act', data: dr.map((r: any) => r.first), itemStyle: { color: '#3f7d74' } },
      { name: '重刷/研习', type: 'bar', stack: 'act', data: dr.map((r: any) => r.study), itemStyle: { color: '#5b8db8' } },
      { name: '错题复现', type: 'bar', stack: 'act', data: dr.map((r: any) => r.drill), itemStyle: { color: '#d49a2a', borderRadius: [3, 3, 0, 0] } },
      { name: '判对次数', type: 'line', smooth: true, data: dr.map((r: any) => r.ok), itemStyle: { color: '#b54534' }, lineStyle: { width: 2 } },
    ],
  })

  // 7. 失分归因（只对「已记录明确错因」的样本画构成饼图；未记录错因单独在卡片中披露，不稀释构成）
  const lr = lossAttributed.value
  const countByName: Record<string, number> = {}
  for (const x of lr) countByName[x.name] = Number(x.value || 0)
  if (lr.length) {
    make('loss', {
      tooltip: { trigger: 'item', formatter: (p: any) => `${p.name}：${p.value} 条（占已归因 ${p.percent}%）` },
      legend: {
        type: 'scroll', orient: 'vertical', right: 0, top: 'middle', width: 155, itemGap: 8, textStyle: { fontSize: 11, ...baseText },
        formatter: (name: string) => `${name}（${countByName[name] ?? 0}）`,
      },
      series: [{
        type: 'pie', radius: ['30%', '52%'], center: ['33%', '50%'], avoidLabelOverlap: true,
        data: lr.map((x: any, i: number) => {
          const show = Number((x.value / Math.max(1, lossAttributedTotal.value)) * 100) >= 5
          return {
            name: x.name, value: x.value,
            itemStyle: { color: ['#5b8db8', '#d49a2a', '#b54534', '#8a6fb0', '#4aa381', '#c46a58', '#7a8891', '#3f8ea6'][i % 8], borderColor: cardBg, borderWidth: 2 },
            label: { show },
            labelLine: { show },
          }
        }),
        label: { show: true, formatter: (p: any) => `${Math.round(Number(p.percent))}%`, color: labelColor, fontSize: 11 },
        labelLayout: { hideOverlap: true },
      }],
    })
  } else clearChart('loss')

  // 8. 薄弱章节（按分值失分率，而非单纯错题数）
  const wc = (d.value.weakChapters || []).filter((w: any) => w.lossRate != null).slice(0, 12).reverse()
  if (wc.length) {
    make('weak', {
      tooltip: {
        trigger: 'axis',
        formatter: (params: any) => {
          const w = wc[params?.[0]?.dataIndex]
          if (!w) return ''
          return `<b>${w.chapter}</b><br/>已判 ${w.gradedCnt} 题 · 未判对 ${w.wrongCnt} 题（题次错误率 ${w.errorRate}%）<br/>分值失分率：${w.lossRate}%`
        },
      },
      grid: { left: 8, right: 60, top: 12, bottom: 28, containLabel: true },
      xAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
      yAxis: { type: 'category', data: wc.map((w: any) => String(w.chapter)), axisTick: { show: false }, axisLabel: { fontSize: 11, width: 150, margin: 14, overflow: 'truncate', ...baseText } },
      series: [{
        name: '失分率', type: 'bar', barMaxWidth: 18,
        data: wc.map((w: any) => w.lossRate),
        itemStyle: { color: '#c46a58', borderRadius: [0, 4, 4, 0] },
        label: { show: true, position: 'right', distance: 6, formatter: '{c}%', color: labelColor, fontWeight: 600 },
      }],
    })
  } else clearChart('weak')
  syncResizeObserver()
}

function clearChart(key: string) {
  const el = chartEls[key]
  if (!el) return
  const inst = echarts.getInstanceByDom(el)
  if (inst) inst.clear()
}

function make(key: string, opt: any) {
  const el = chartEls[key]
  if (!el) return
  const p = chartPalette
  const isDark = !!p.isDark
  for (const axisKey of ['xAxis', 'yAxis']) {
    const ax = opt[axisKey]
    if (!ax || Array.isArray(ax)) continue
    ax.axisLabel = { color: p.axisColor, ...ax.axisLabel }
    if (ax.type === 'category') ax.axisTick = { alignWithLabel: true, ...(ax.axisTick || {}) }
    ax.axisLine = { lineStyle: { color: p.axisLineColor }, ...(ax.axisLine || {}) }
    ax.splitLine = { lineStyle: { color: p.splitColor }, ...(ax.splitLine || {}) }
  }
  if (opt.legend) opt.legend.textStyle = { color: p.axisColor, ...(opt.legend.textStyle || {}) }
  opt.textStyle = { color: p.labelColor, ...(opt.textStyle || {}) }
  opt.tooltip = {
    backgroundColor: isDark ? p.cardHover : '#ffffff',
    borderColor: p.tooltipBorder,
    textStyle: { color: p.tooltipText },
    confine: true,
    extraCssText: 'border-radius:8px;box-shadow:0 4px 16px rgba(0,0,0,.18);max-width:min(320px,78vw);white-space:normal;word-break:break-word;line-height:1.5;',
    ...(opt.tooltip || {}),
  }
  if (opt.tooltip.trigger === 'axis') {
    opt.tooltip.position = (point: number[], _params: any, _dom: any, _rect: any, size: any) => {
      const pt = Array.isArray(point) ? point : [0, 0]
      const cw = Number(size?.contentSize?.[0] || 220)
      const chh = Number(size?.contentSize?.[1] || 60)
      const vw = Number(size?.viewSize?.[0] || 320)
      const vh = Number(size?.viewSize?.[1] || 200)
      let x = pt[0] - cw / 2
      let y = pt[1] - chh - 14
      if (y < 6) y = pt[1] + 18
      x = Math.max(6, Math.min(x, vw - cw - 6))
      y = Math.max(6, Math.min(y, vh - chh - 6))
      return [x, y]
    }
  }
  const existing = echarts.getInstanceByDom(el)
  if (existing) existing.dispose()
  const c = echarts.init(el)
  c.setOption({ animation: false, ...opt })
  charts.push(c)
}

// 请求序号 + scope 双重防串：空间列表异步就绪会触发 'all' -> 空间 env.scope 连跳，慢的全量响应若晚到不得覆盖当前科目
let loadSeq = 0
const loadedScope = ref('')
async function load() {
  const reqScope = scope.value
  const seq = ++loadSeq
  loading.value = true
  try {
    const res = await opsApi.statsDashboard(reqScope)
    if (seq !== loadSeq || scope.value !== reqScope) return
    if (res && res.scope && String(res.scope) !== reqScope) return
    d.value = res
    loadedScope.value = reqScope
    if (reqScope === 'all') {
      const codes = examSubjectOptions.value.map(o => o.value)
      if (!examSubject.value || !codes.includes(examSubject.value)) {
        examSubject.value = codes[0] || ''
      }
    }
    await nextTick()
    if (seq !== loadSeq || scope.value !== reqScope) return
    renderCharts()
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

async function loadSubjects() {
  try {
    const list = await dictApi.subjectsManage()
    const names: Record<string, string> = {}
    const opts = (Array.isArray(list) ? list : []).map((s: any) => {
      const code = String(s.code || '')
      // 科目下拉与页内科目名统一展示「名称（代码）」，避免同名科目分不清
      const label = subjectDisplayLabel(s.name, code)
      names[code] = label
      return { label, value: code, code, name: String(s.name || '') }
    }).filter(o => o.value)
    subjectNameMap.value = names
    subjectOptions.value = [{ label: '全部科目', value: 'all' }, ...opts]
  } catch { /* 字典拉取失败时保留「全部科目」 */ }
}

watch(scope, load)
watch([examViewMode, examSubject, moduleDim], async () => {
  if (!d.value) return
  await nextTick()
  renderCharts()
})
watch(() => [themeStore.dark, themeStore.primary, themeStore.presetKey, themeStore.customBg, themeStore.customCard], () => {
  if (d.value) nextTick(() => renderCharts())
})
function onResize() { charts.forEach(c => c.resize()) }
onMounted(() => { loadSubjects(); load(); window.addEventListener('resize', onResize); nextTick(() => syncResizeObserver()) })
onUnmounted(() => { window.removeEventListener('resize', onResize); resizeObserver?.disconnect(); resizeObserver = null; charts.forEach(c => c.dispose()) })
</script>

<template>
  <div class="page-wrap stats-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">学习数据</h1>
        <div class="page-subtitle">范围「{{ scopeLabel }}」的判分投影与作答流水实时聚合；真题年份只认扩展字段 exam 白名单</div>
      </div>
      <div class="st-head-right">
        <span class="ui-label">科目范围</span>
        <NSelect :value="scope" :options="subjectOptions" :render-label="renderSubjectOption" size="small" style="width:260px" @update:value="onScopeChange" />
        <NButton
          v-if="scopeFromEnv || (urlScopeExplicit && envScopeDefault && scope !== envScopeDefault)"
          size="tiny" quaternary type="primary"
          :title="scopeFromEnv ? '当前科目来自所在空间 settingsJson.env.scope' : '清除 URL 中临时指定的 scope，恢复使用空间环境变量'"
          @click="resetToEnvScope"
        >{{ scopeFromEnv ? `空间默认 · ${envScopeLabel}` : `恢复默认（${envScopeLabel}）` }}</NButton>
      </div>
    </div>

    <NSpin :show="loading">
      <div v-if="d && loadedScope === scope">
      <div class="st-kpis ks-stagger">
        <div v-for="(k, i) in kpis" :key="k.label" class="paper-card st-kpi ks-lift">
          <div class="stk-lab">{{ k.label }}</div>
          <div class="stk-val ks-num">{{ k.val }}</div>
          <div class="stk-sub">{{ k.sub }}</div>
          <span class="stk-accent" :style="{ opacity: 0.28 + (i % 3) * 0.22 }" aria-hidden="true" />
        </div>
      </div>

      <!-- 真题与预测专区（跟随顶部科目筛选：选哪个科目只看哪个科目；全部科目时可切换专区 tab） -->
      <div class="paper-card st-panel st-exam-panel">
        <div class="stp-head st-exam-head">
          <div>
            <h3>真题与预测专区</h3>
            <span class="muted-sm">{{ scope === 'all' ? '当前范围：全部科目 · 只统计题目扩展字段 exam 标记（PAST 真题 / PREDICT 预测 / MOCK 模拟）' : `当前范围：${activeExamSubjectLabel} · 只统计本科目扩展字段 exam 标记数据，不混入其它科目` }}</span>
          </div>
          <NTag v-if="scope !== 'all'" type="primary" :bordered="false" round><SubjectLabel :code="effectiveExamSubject" size="tiny" /></NTag>
          <SegmentedSlider
            v-else-if="examSubjectSegItems.length"
            :model-value="effectiveExamSubject"
            :items="examSubjectSegItems"
            @update:model-value="onExamSubjectChange"
          />
        </div>

        <div class="st-exam-body">
          <div class="st-exam-trend">
            <div class="st-subbar">
              <SegmentedSlider :model-value="examViewMode" :items="examModeItems" @update:model-value="onExamModeChange" />
              <span class="muted-sm st-exam-hint">{{ examAxisHint }}</span>
            </div>
            <div v-show="examViewMode === 'source' ? (activeExamTrack?.sourceYears || []).length : subjectPaperYears.length" :ref="setEl('examTrend')" class="st-chart" style="height:300px" />
            <div v-if="examViewMode === 'source' ? !(activeExamTrack?.sourceYears || []).length : !subjectPaperYears.length" class="st-exam-empty">
              <AppEmpty
                size="small"
                :description="`「${activeExamSubjectLabel}」暂无${examViewMode === 'source' ? '真题来源年份' : '真题整卷首刷'}数据`"
                :hint="examEmptyHint"
              />
              <NButton v-if="scope !== 'all'" size="small" type="primary" secondary round @click="onScopeChange('all')">查看全部科目的真题统计</NButton>
            </div>
          </div>

          <div class="st-mock-box">
            <div class="st-subbar"><b>预测卷 / 模拟卷表现</b><span class="muted-sm">与真题轴隔离 · 按作答时间</span></div>
            <div v-if="filteredMocks.length" class="st-mock-list">
              <div v-for="(m, i) in filteredMocks.slice().reverse().slice(0, 10)" :key="m.sessionId || i" class="st-mock-row">
                <div class="st-mock-top">
                  <NTag size="tiny" :bordered="false" type="warning">{{ m.examKindLabel || '预测卷' }}</NTag>
                  <span class="st-mock-title" :title="m.title">{{ m.title }}</span>
                </div>
                <div class="st-mock-meta">
                  <span>{{ m.sessionKindLabel }} · {{ String(m.gradedAt || '').slice(5, 16).replace('T', ' ') }}</span>
                  <b>{{ m.scoreRate != null ? m.scoreRate + '%' : '—' }}<small>（{{ m.earned }}/{{ m.maxScore }}）</small></b>
                </div>
              </div>
            </div>
            <div v-else class="st-mock-empty">
              <AppEmpty size="small" :description="`「${activeExamSubjectLabel}」暂无预测/模拟卷作答记录`" />
              <div v-if="otherMockSubjects.length" class="st-mock-jump">
                <span class="muted-sm">其他科目有作答记录：</span>
                <NTag v-for="o in otherMockSubjects" :key="o.value" size="small" type="primary" :bordered="false" class="st-jump-tag" @click="examSubject = o.value">
                  {{ o.label }}（{{ o.count }} 份）→
                </NTag>
              </div>
            </div>
          </div>
        </div>
      </div>

      <!-- 通用统计图表面板 -->
      <div class="st-grid">
        <div class="paper-card st-panel">
          <div class="stp-head">
            <h3>练习视图得分率对比</h3>
            <span class="muted-sm">排除真题与预测专区 · 优先完整卷会话（覆盖≥80%），无完整会话按已判题满分计</span>
          </div>
          <div v-if="viewScoreRows.length" :ref="setEl('viewScores')" class="st-chart" style="height:320px" />
          <AppEmpty v-else size="small" description="当前筛选下暂无独立练习卷的判分记录" :hint="viewScoresEmptyHint" />
        </div>

        <div class="paper-card st-panel">
          <div class="stp-head">
            <h3>模块得分率</h3>
            <SegmentedSlider :model-value="moduleDim" :items="moduleDimItems" @update:model-value="onModuleDimChange" />
          </div>
          <div class="muted-sm" style="margin-bottom:6px">{{ moduleDimSub }}</div>
          <div v-show="moduleRows.length" :ref="setEl('module')" class="st-chart" style="height:340px" />
          <AppEmpty v-if="!moduleRows.length" size="small" description="当前筛选科目下暂无已判题目" />
        </div>

        <div class="paper-card st-panel">
          <div class="stp-head"><h3>题型得分率</h3><span class="muted-sm">各题型独立得分率（纵轴统一 0–100%，不相加成饼图）</span></div>
          <div :ref="setEl('type')" class="st-chart" />
          <div class="st-type-summary">
            <div v-for="t in (d?.typeRates || [])" :key="t.key" class="st-type-cell">
              <b>{{ t.label }}</b>
              <span>{{ t.scoreRate != null ? t.scoreRate + '%' : '未判分' }}</span>
              <small>已判 {{ t.judged }}/{{ t.total }} 题</small>
            </div>
          </div>
        </div>

        <div class="paper-card st-panel">
          <div class="stp-head">
            <h3>错题闭环漏斗</h3>
            <span class="muted-sm">逐级严格子集 · 原池 {{ d?.funnel?.poolTotal ?? 0 }} 题（含已判对仍留池 {{ d?.funnel?.inPoolAlsoOk ?? 0 }} 题）</span>
          </div>
          <div :ref="setEl('funnel')" class="st-chart" />
        </div>

        <div class="paper-card st-panel span2">
          <div class="stp-head"><h3>近 30 天作答节奏</h3><span class="muted-sm">按作答发生时间统计（含首刷、重刷/研习、错题复现流水）</span></div>
          <div :ref="setEl('rhythm')" class="st-chart" />
        </div>

        <div class="paper-card st-panel">
          <div class="stp-head"><h3>失分错因构成</h3><span class="muted-sm">按讲评诊断正文关键词归类（已写明确错因 {{ lossAttributedTotal }} 条）</span></div>
          <div v-show="lossAttributedTotal > 0" :ref="setEl('loss')" class="st-chart" />
          <AppEmpty v-if="lossAttributedTotal === 0" size="small" description="当前科目错题尚未记录明确错因" hint="在判卷依据讲评中写明错因后，这里会按诊断正文统计分布" />
          <div v-if="(d?.lossUnattributedCount || 0) > 0" class="st-loss-unattr">
            另有 <b>{{ d.lossUnattributedCount }}</b> 条未判对记录未写明具体错因（只记选项/得分，或讲评仅复述做对步骤，未混入上方饼图）。补充讲评中的原因分析后，归因会更准。
          </div>
        </div>

        <div class="paper-card st-panel">
          <div class="stp-head"><h3>薄弱章节 Top 12</h3><span class="muted-sm">按分值失分率排序（优先已判 ≥3 题章节）</span></div>
          <div v-show="(d?.weakChapters || []).length" :ref="setEl('weak')" class="st-chart" style="height:320px" />
          <AppEmpty v-if="!(d?.weakChapters || []).length" size="small" description="暂无章节判分数据" />
        </div>
      </div>

      <!-- 明细表格 -->
      <div class="st-tables">
        <div class="paper-card st-table-card">
          <div class="stp-head"><h3>停留时长 Top 10 题目</h3><span class="muted-sm">当前范围：{{ scopeLabel }} · 仅统计本人累计 ≥30 秒 · 点击看判卷详情</span></div>
          <div v-if="(d?.timeTop || []).length" class="tt-list">
            <div v-for="(t, i) in d?.timeTop || []" :key="t.id" class="tt-row" @click="openQ(t.id)">
              <span class="tt-rank">{{ i + 1 }}</span>
              <div class="tt-body">
                <NTag v-if="scope === 'all'" size="tiny" type="primary" :bordered="false" style="margin-right:6px"><SubjectLabel :code="t.subjectCode" size="tiny" /></NTag>
                <b>{{ t.qid }}</b>
                <span class="tt-prev">{{ String(t.preview || '').replace(/<[^>]+>|\$/g, '').slice(0, 50) }}…</span>
              </div>
              <NTag size="small" :bordered="false" type="warning">{{ fmtDuration(t.seconds) }}</NTag>
            </div>
          </div>
          <AppEmpty v-else size="small" :description="`「${scopeLabel}」暂无本人停留计时记录`" />
        </div>
        <div class="paper-card st-table-card">
          <div class="stp-head"><h3>最近判卷动态</h3><span class="muted-sm">当前范围：{{ scopeLabel }} · 最新 15 条判分记录</span></div>
          <div v-if="(d?.recentJudge || []).length" class="tt-list">
            <div v-for="(r, i) in d?.recentJudge || []" :key="i" class="tt-row" @click="openQ(r.questionId)">
              <NTag size="small" round :bordered="false" :type="r.isOk ? 'success' : 'error'">{{ r.isOk ? '对' : '错' }}</NTag>
              <div class="tt-body">
                <NTag v-if="scope === 'all'" size="tiny" type="primary" :bordered="false" style="margin-right:6px"><SubjectLabel :code="r.subjectCode" size="tiny" /></NTag>
                <b>{{ r.qid }}</b> <span class="tt-prev">{{ String(r.judgedAt || '').slice(5, 16).replace('T', ' ') }}</span>
              </div>
              <span class="tt-score">{{ r.score }} / {{ r.maxScore }}</span>
            </div>
          </div>
          <AppEmpty v-else size="small" :description="`「${scopeLabel}」暂无判分记录`" />
        </div>
      </div>
      </div>
    </NSpin>

    <LearningLoopPanel />

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" />
  </div>
</template>

<style scoped>
.stats-page .page-head { flex-wrap: wrap; gap: 12px; }
.st-head-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.st-kpis { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 12px; margin-bottom: 16px; }
@media (max-width: 1680px) { .st-kpis { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 960px) { .st-kpis { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
.st-kpi { position: relative; padding: 14px 16px; min-width: 0; overflow: hidden; }
.stk-accent { position: absolute; left: 0; top: 0; bottom: 0; width: 3px; background: var(--grad-brand); }
.stk-lab { font-size: 12px; color: var(--ink-muted); }
.stk-val { font-size: 27px; font-weight: 700; font-family: var(--font-serif); color: var(--brand); margin: 4px 0; line-height: 1.15; }
.stk-sub { font-size: 11px; color: var(--ink-secondary); line-height: 1.5; }
.st-panel { padding: 16px 18px; min-width: 0; }
.st-exam-panel { margin-bottom: 14px; }
.st-exam-head { flex-wrap: wrap; gap: 10px; align-items: center; }
.st-exam-head h3 { margin: 0 0 3px; }
/* 统一软胶囊分段切换器（复用 NTabs segment + 全局 --brand-soft / --brand-border 令牌，亮暗与多色主题通用） */
.st-seg { width: fit-content; max-width: 100%; }
.st-seg :deep(.n-tabs-nav) { width: fit-content; max-width: 100%; }
.st-seg :deep(.n-tabs-rail) {
  background: var(--paper-bg-soft);
  border: 1px solid var(--border-soft);
  border-radius: 10px;
  padding: 3px;
}
.st-seg :deep(.n-tabs-capsule) {
  background: var(--brand-soft) !important;
  border: 1px solid var(--brand-border);
  box-shadow: none !important;
  border-radius: 8px;
}
.st-seg :deep(.n-tabs-tab) {
  border-radius: 8px;
  color: var(--ink-secondary);
  font-size: 12.5px;
  padding: 5px 16px !important;
  flex: 0 0 auto !important;
  transition: color .18s ease;
}
.st-seg :deep(.n-tabs-tab:hover) { color: var(--ink-primary); }
.st-seg :deep(.n-tabs-tab.n-tabs-tab--active),
.st-seg :deep(.n-tabs-tab--active .n-tabs-tab__label) { color: var(--brand) !important; }
.st-seg :deep(.n-tabs-tab.n-tabs-tab--active) { font-weight: 600; }
.st-seg :deep(.n-tabs-pane-wrapper) { display: none; }
.st-seg-subject { flex-shrink: 0; }
.st-exam-empty {
  margin-top: 4px;
  padding: 22px 16px 20px;
  border: 1px dashed var(--border-soft);
  border-radius: 12px;
  background: color-mix(in srgb, var(--paper-bg-soft) 55%, transparent);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  text-align: center;
}
.st-exam-body { display: grid; grid-template-columns: minmax(0, 2.2fr) minmax(260px, 1fr); gap: 16px; margin-top: 10px; }
@media (max-width: 1350px) { .st-exam-body { grid-template-columns: minmax(0, 1fr); } }
.st-exam-trend { min-width: 0; border-right: 1px solid var(--border-soft); padding-right: 16px; }
@media (max-width: 1350px) { .st-exam-trend { border-right: 0; padding-right: 0; } }
.st-mock-box { min-width: 0; }
.st-subbar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 8px; font-size: 12px; }
.st-subbar b { color: var(--ink-primary); font-size: 13px; }
.st-exam-hint { min-width: 0; text-align: right; line-height: 1.6; }
@media (max-width: 1100px) { .st-exam-hint { flex-basis: 100%; text-align: left; } }
.st-mock-list { display: flex; flex-direction: column; gap: 8px; max-height: 300px; overflow-y: auto; }
.st-mock-row { background: color-mix(in srgb, var(--ink-primary) 3.5%, transparent); border-radius: 8px; padding: 9px 11px; transition: background var(--dur-base) ease, transform var(--dur-base) var(--ease-out); }
.st-mock-row:hover { background: var(--brand-soft); transform: translateY(-1px); }
.st-mock-top { display: flex; align-items: center; gap: 7px; min-width: 0; }
.st-mock-title { font-size: 12.5px; font-weight: 600; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.st-mock-meta { display: flex; justify-content: space-between; align-items: center; margin-top: 6px; font-size: 11px; color: var(--ink-muted); }
.st-mock-meta b { color: var(--brand); font-size: 13px; }
.st-mock-meta small { font-weight: 400; font-size: 11px; color: var(--ink-secondary); }
.st-mock-jump { display: flex; flex-wrap: wrap; align-items: center; justify-content: center; gap: 6px; margin-top: 4px; }
.st-jump-tag { cursor: pointer; }
.st-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; }
.st-panel.span2 { grid-column: span 2; }
@media (max-width: 1120px) { .st-grid { grid-template-columns: minmax(0, 1fr); } .st-panel.span2 { grid-column: auto; } }
.stp-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 8px; }
.stp-head h3 { margin: 0; font-size: 15px; font-family: var(--font-serif); color: var(--ink-primary); }
.st-chart { height: 280px; width: 100%; }
.st-type-summary { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 8px; margin-top: 4px; }
.st-type-cell { background: color-mix(in srgb, var(--ink-primary) 3.5%, transparent); border-radius: 8px; padding: 7px 10px; display: flex; flex-direction: column; gap: 2px; min-width: 0; transition: background var(--dur-base) ease; }
.st-type-cell:hover { background: var(--brand-soft); }
.st-type-cell b { font-size: 11.5px; color: var(--ink-secondary); font-weight: 500; }
.st-type-cell span { font-size: 15px; font-weight: 700; color: var(--brand); }
.st-type-cell small { font-size: 11px; color: var(--ink-muted); }
.st-loss-unattr { margin-top: 6px; padding: 8px 10px; border-radius: 8px; background: var(--paper-bg); font-size: 12px; line-height: 1.6; color: var(--ink-secondary); }
.st-loss-unattr b { color: var(--ink-primary); font-size: 13px; }
.st-tables { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; margin-top: 14px; }
@media (max-width: 960px) { .st-tables { grid-template-columns: minmax(0, 1fr); } }
.st-table-card { padding: 16px 18px; min-width: 0; }
.tt-list { display: flex; flex-direction: column; gap: 6px; min-width: 0; }
.tt-row { display: flex; align-items: center; gap: 10px; padding: 7px 10px; border-radius: 8px; background: color-mix(in srgb, var(--ink-primary) 3.5%, transparent); cursor: pointer; min-width: 0; transition: background var(--dur-base) ease, transform var(--dur-base) var(--ease-out); }
.tt-row:hover { background: var(--brand-soft); transform: translateX(2px); }
.tt-rank { width: 22px; flex-shrink: 0; font-weight: 700; color: var(--accent); font-family: var(--font-serif); text-align: center; }
.tt-body { flex: 1; min-width: 0; font-size: 12.5px; color: var(--ink-primary); display: flex; gap: 8px; align-items: center; }
.tt-prev { min-width: 0; flex: 1; color: var(--ink-muted); font-size: 11.5px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.tt-score { flex-shrink: 0; font-weight: 700; font-size: 12.5px; color: var(--brand); }
</style>
