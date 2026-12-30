<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { NSpin, NTag, NRadioGroup, NRadioButton, NSelect, NTabs, NTab } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import * as echarts from 'echarts'
import { opsApi, dictApi } from '@/api'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import { useSpaceParam } from '@/utils/spaceEnv'
import { useThemeStore } from '@/stores/theme'
import { useRoute, useRouter } from 'vue-router'

const route = useRoute()
const router = useRouter()
const themeStore = useThemeStore()
const scopeParam = useSpaceParam('scope', '')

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
const subjectOptions = ref<{ label: string; value: string }[]>([{ label: '全部科目', value: 'all' }])
const subjectNameMap = ref<Record<string, string>>({})

function onScopeChange(v: string) {
  const s = parseScope(v)
  scope.value = s
  const cur = route.query.scope ? String(route.query.scope) : ''
  if (cur === s) return
  router.replace({ query: { ...route.query, scope: s } })
}
function onExamSubjectChange(v: string) { examSubject.value = String(v) }
function onExamModeChange(v: string | number | boolean) { examViewMode.value = v === 'paper' ? 'paper' : 'source' }
function onModuleDimChange(v: string | number) {
  const s = String(v)
  moduleDim.value = s === 'section' || s === 'chapter' ? s : 'book'
}

const loading = ref(false)
const d = ref<any>(null)
const detailId = ref<number | null>(null)
const showDetail = ref(false)

// 真题专区独立科目筛选（与顶部全局科目筛选解耦）
const examSubject = ref('')
const examViewMode = ref<'source' | 'paper'>('source')
const moduleDim = ref<'section' | 'book' | 'chapter'>('book')

const examStats = computed(() => d.value?.examStats || { tracks: [], mockPapers: [] })
const tracks = computed<any[]>(() => examStats.value.tracks || [])
const mockPapers = computed<any[]>(() => examStats.value.mockPapers || [])

const examSubjectOptions = computed(() => {
  const map = new Map<string, string>()
  for (const t of tracks.value) map.set(String(t.subjectCode), String(t.subjectName || t.subjectCode))
  for (const m of mockPapers.value) {
    const sc = String(m.subjectCode || '')
    if (sc && !map.has(sc)) map.set(sc, subjectNameMap.value[sc] || sc)
  }
  return [...map.entries()].map(([value, label]) => ({ label, value }))
})

const activeExamTrack = computed(() =>
  tracks.value.find(t => String(t.subjectCode) === examSubject.value) || null
)
const filteredMocks = computed(() => {
  if (!examSubject.value) return mockPapers.value
  return mockPapers.value.filter(m => String(m.subjectCode || '') === examSubject.value)
})
const subjectPaperYears = computed<any[]>(() => {
  const list = activeExamTrack.value?.paperYears || []
  return examSubject.value ? list.filter((p: any) => !p.subjectCode || p.subjectCode === examSubject.value) : list
})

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

const chartEls: Record<string, HTMLElement | null> = {}
let charts: echarts.ECharts[] = []
let chartPalette: Record<string, any> = {}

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
            return `<b>${r.year} 年来源题</b><br/>已判 ${r.gradedCount}/${r.questionCount} 题 · 实得分 ${r.got}/${r.full} 分<br/>得分率：${r.scoreRate != null ? r.scoreRate + '%' : '尚未判分'}`
          },
        },
        grid,
        xAxis: { type: 'category', data: sy.map((r: any) => `${r.year}`), axisLabel: { ...baseText } },
        yAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
        series: [{
          name: '来源年份得分率', type: 'bar', barMaxWidth: 32,
          data: sy.map((r: any) => r.scoreRate),
          itemStyle: { color: themeStore.primary || '#3fa796', borderRadius: [4, 4, 0, 0] },
          label: { show: true, position: 'top', formatter: (p: any) => p.value != null ? `${p.value}%` : '未判', color: axisColor, fontSize: 11 },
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
          label: { show: true, position: 'top', formatter: '{c}%', color: axisColor, fontSize: 11 },
        }],
      })
    } else clearChart('examTrend')
  }

  // 2. 一般练习视图得分率对比（排除真题与预测专区视图；使用各卷真实满分）
  const vs = (d.value.viewScores || []).filter((v: any) => v.scoreRate != null).slice(0, 15).reverse()
  if (vs.length) {
    make('viewScores', {
      tooltip: {
        trigger: 'axis',
        formatter: (params: any) => {
          const r = vs[params?.[0]?.dataIndex]
          if (!r) return ''
          return `<b>${r.title}</b><br/>${r.sessionKindLabel} · 实得分 ${r.earned} / ${r.fullScore} 分 · 得分率 ${r.scoreRate}%`
        },
      },
      grid: { ...grid, left: 12, right: 56, top: 16 },
      xAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
      yAxis: { type: 'category', data: vs.map((r: any) => `${r.title}（${r.sessionKindLabel}）`), axisLabel: { fontSize: 11, width: 180, overflow: 'truncate', ...baseText } },
      series: [{
        name: '得分率', type: 'bar', barMaxWidth: 18,
        data: vs.map((r: any) => r.scoreRate),
        label: { show: true, position: 'right', formatter: '{c}%', color: labelColor, fontSize: 11 },
        itemStyle: { color: '#5b8db8', borderRadius: [0, 4, 4, 0] },
      }],
    })
  } else clearChart('viewScores')

  // 3. 模块/资料/章节得分率（同一套 okRate 与 scoreRate 分母 = 已判题数）
  const mr = moduleRows.value
  if (mr.length) {
    const show = mr.slice(0, 20).reverse()
    make('module', {
      tooltip: {
        trigger: 'axis',
        formatter: (params: any) => {
          const r = show[params?.[0]?.dataIndex]
          if (!r) return ''
          return `<b>${r.label}</b><br/>已判 ${r.judged}/${r.total} 题 · 判对率 ${r.okRate}% · 得分率 ${r.scoreRate != null ? r.scoreRate + '%' : '—'}`
        },
      },
      grid: { ...grid, left: 12, right: 56, top: 16 },
      xAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
      yAxis: { type: 'category', data: show.map((b: any) => String(b.label)), axisLabel: { fontSize: 11, width: 130, overflow: 'truncate', ...baseText } },
      series: [{
        name: '得分率', type: 'bar', barMaxWidth: 18,
        data: show.map((b: any) => b.scoreRate),
        label: { show: true, position: 'right', formatter: '{c}%', color: labelColor, fontWeight: 600 },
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

  // 7. 失分归因（每条讲评只归入一类，各扇区之和 = 有效讲评条数）
  const lr = (d.value.lossReasons || []).filter((x: any) => Number(x.value) > 0)
  if (lr.length) {
    make('loss', {
      tooltip: { trigger: 'item', formatter: '{b}：{c} 条（{d}%）' },
      legend: { type: 'scroll', orient: 'vertical', right: 0, top: 'middle', textStyle: { fontSize: 11, ...baseText } },
      series: [{
        type: 'pie', radius: ['36%', '62%'], center: ['38%', '50%'],
        data: lr.map((x: any, i: number) => ({ name: x.name, value: x.value, itemStyle: { color: ['#b54534', '#d49a2a', '#5b8db8', '#8a6fb0', '#4aa381', '#78909c', '#c46a58', '#7a8891'][i % 8], borderColor: cardBg, borderWidth: 2 } })),
        label: { show: false },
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
      grid: { left: 8, right: 52, top: 12, bottom: 28, containLabel: true },
      xAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
      yAxis: { type: 'category', data: wc.map((w: any) => String(w.chapter)), axisLabel: { fontSize: 11, width: 150, overflow: 'truncate', ...baseText } },
      series: [{
        name: '失分率', type: 'bar', barMaxWidth: 18,
        data: wc.map((w: any) => w.lossRate),
        itemStyle: { color: '#c46a58', borderRadius: [0, 4, 4, 0] },
        label: { show: true, position: 'right', formatter: '{c}%', color: labelColor, fontWeight: 600 },
      }],
    })
  } else clearChart('weak')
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
  c.setOption(opt)
  charts.push(c)
}

async function load() {
  loading.value = true
  try {
    d.value = await opsApi.statsDashboard(scope.value)
    const codes = examSubjectOptions.value.map(o => o.value)
    if (!examSubject.value || !codes.includes(examSubject.value)) {
      examSubject.value = codes.includes(scope.value) ? scope.value : (codes[0] || '')
    }
    await nextTick()
    renderCharts()
  } finally { loading.value = false }
}

async function loadSubjects() {
  try {
    const list = await dictApi.subjectsManage()
    const names: Record<string, string> = {}
    const opts = (Array.isArray(list) ? list : []).map((s: any) => {
      const code = String(s.code || '')
      names[code] = String(s.name || code)
      return { label: String(s.name || code), value: code }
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
onMounted(() => { loadSubjects(); load(); window.addEventListener('resize', onResize) })
onUnmounted(() => { window.removeEventListener('resize', onResize); charts.forEach(c => c.dispose()) })
</script>

<template>
  <div class="page-wrap stats-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">学习数据统计大盘</h1>
        <div class="page-subtitle">指标实时聚合自判分投影与按次作答流水；真题年份只认扩展字段 exam 白名单，绝不从标题猜年份</div>
      </div>
      <NSelect :value="scope" :options="subjectOptions" size="small" style="width:220px" @update:value="onScopeChange" />
    </div>

    <NSpin :show="loading">
      <!-- KPI 网格 -->
      <div class="st-kpis">
        <div v-for="k in kpis" :key="k.label" class="paper-card st-kpi">
          <div class="stk-lab">{{ k.label }}</div>
          <div class="stk-val">{{ k.val }}</div>
          <div class="stk-sub">{{ k.sub }}</div>
        </div>
      </div>

      <!-- 真题与预测专区（独立科目切换，与顶部科目筛选解耦） -->
      <div class="paper-card st-panel st-exam-panel">
        <div class="stp-head st-exam-head">
          <div>
            <h3>真题与预测专区</h3>
            <span class="muted-sm">只统计题目扩展字段 exam 标记（PAST 真题 / PREDICT 预测 / MOCK 模拟），按科目独立查看</span>
          </div>
          <NRadioGroup v-if="examSubjectOptions.length" :value="examSubject" size="small" @update:value="onExamSubjectChange">
            <NRadioButton v-for="o in examSubjectOptions" :key="o.value" :value="o.value">{{ o.label }}</NRadioButton>
          </NRadioGroup>
        </div>

        <div class="st-exam-body">
          <div class="st-exam-trend">
            <div class="st-subbar">
              <NRadioGroup :value="examViewMode" size="small" @update:value="onExamModeChange">
                <NRadioButton value="source">来源年份掌握度</NRadioButton>
                <NRadioButton value="paper">真题整卷首刷</NRadioButton>
              </NRadioGroup>
              <span class="muted-sm">纵轴统一为得分率（0–100%）</span>
            </div>
            <div v-show="examViewMode === 'source' ? (activeExamTrack?.sourceYears || []).length : subjectPaperYears.length" :ref="setEl('examTrend')" class="st-chart" style="height:300px" />
            <AppEmpty
              v-if="examViewMode === 'source' ? !(activeExamTrack?.sourceYears || []).length : !subjectPaperYears.length"
              size="small"
              description="当前科目暂无对应真题数据"
              hint="可在题目「扩展字段 JSON」标记 meta.exam（如 {&quot;exam&quot;:{&quot;year&quot;:2013,&quot;kind&quot;:&quot;PAST&quot;}}）；整卷首刷模式还需完成一次首刷判卷"
            />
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
                  <span>{{ m.sessionKindLabel }} · {{ String(m.gradedAt || '').slice(5, 16) }}</span>
                  <b>{{ m.scoreRate != null ? m.scoreRate + '%' : '—' }}<small>（{{ m.earned }}/{{ m.maxScore }}）</small></b>
                </div>
              </div>
            </div>
            <AppEmpty v-else size="small" description="该科目暂无预测/模拟卷作答记录" />
          </div>
        </div>
      </div>

      <!-- 通用统计图表面板 -->
      <div class="st-grid">
        <div class="paper-card st-panel">
          <div class="stp-head">
            <h3>练习视图得分率对比</h3>
            <span class="muted-sm">排除真题与预测专区卷 · 按各卷真实满分计</span>
          </div>
          <div v-show="(d?.viewScores || []).length" :ref="setEl('viewScores')" class="st-chart" style="height:320px" />
          <AppEmpty v-if="!(d?.viewScores || []).length" size="small" description="暂无一般练习卷的已判会话" />
        </div>

        <div class="paper-card st-panel">
          <div class="stp-head">
            <h3>模块得分率</h3>
            <NTabs :value="moduleDim" size="small" type="line" animated @update:value="onModuleDimChange">
              <NTab name="book">资料来源</NTab>
              <NTab name="section">板块</NTab>
              <NTab name="chapter">章节</NTab>
            </NTabs>
          </div>
          <div class="muted-sm" style="margin-bottom:6px">当前维度：{{ moduleDimLabel }} · 得分率与判对率均以已判题为准</div>
          <div v-show="moduleRows.length" :ref="setEl('module')" class="st-chart" style="height:300px" />
          <AppEmpty v-if="!moduleRows.length" size="small" description="当前筛选科目下暂无已判题目" />
        </div>

        <div class="paper-card st-panel">
          <div class="stp-head"><h3>题型得分率</h3><span class="muted-sm">选择 / 多选 / 填空 / 解答四类各自得分率（不相加成饼图）</span></div>
          <div :ref="setEl('type')" class="st-chart" />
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
          <div class="stp-head"><h3>失分归因分析</h3><span class="muted-sm">共统计 {{ d?.lossSampleCount ?? 0 }} 条讲评 · 每条只归入一类</span></div>
          <div v-show="(d?.lossSampleCount || 0) > 0" :ref="setEl('loss')" class="st-chart" />
          <AppEmpty v-if="!(d?.lossSampleCount || 0)" size="small" description="当前筛选科目下暂无失分讲评" />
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
          <div class="stp-head"><h3>停留时长 Top 10 题目</h3><span class="muted-sm">仅统计本人计时 · 点击直接看该题判卷详情</span></div>
          <div v-if="(d?.timeTop || []).length" class="tt-list">
            <div v-for="(t, i) in d?.timeTop || []" :key="t.id" class="tt-row" @click="openQ(t.id)">
              <span class="tt-rank">{{ i + 1 }}</span>
              <div class="tt-body">
                <b>{{ t.qid }}</b>
                <span class="tt-prev">{{ String(t.preview || '').replace(/<[^>]+>|\$/g, '').slice(0, 50) }}…</span>
              </div>
              <NTag size="small" :bordered="false" type="warning">{{ Math.round(Number(t.seconds) / 60) }} 分钟</NTag>
            </div>
          </div>
          <AppEmpty v-else size="small" description="暂无本人停留计时记录" />
        </div>
        <div class="paper-card st-table-card">
          <div class="stp-head"><h3>最近判卷动态</h3><span class="muted-sm">最新 15 条判分记录</span></div>
          <div v-if="(d?.recentJudge || []).length" class="tt-list">
            <div v-for="(r, i) in d?.recentJudge || []" :key="i" class="tt-row" @click="openQ(r.questionId)">
              <NTag size="small" round :bordered="false" :type="r.isOk ? 'success' : 'error'">{{ r.isOk ? '对' : '错' }}</NTag>
              <div class="tt-body"><b>{{ r.qid }}</b> <span class="tt-prev">{{ String(r.judgedAt || '').slice(5, 16).replace('T', ' ') }}</span></div>
              <span class="tt-score">{{ r.score }} / {{ r.maxScore }}</span>
            </div>
          </div>
          <AppEmpty v-else size="small" description="暂无判分记录" />
        </div>
      </div>
    </NSpin>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" />
  </div>
</template>

<style scoped>
.st-kpis { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 12px; margin-bottom: 16px; }
.st-kpi { padding: 14px 16px; }
.stk-lab { font-size: 12px; color: var(--ink-muted); }
.stk-val { font-size: 28px; font-weight: 700; font-family: var(--font-serif); color: var(--brand); margin: 4px 0; }
.stk-sub { font-size: 11px; color: var(--ink-secondary); }
.st-panel { padding: 16px 18px; grid-column: span 2; }
.st-exam-panel { margin-bottom: 14px; grid-column: auto; }
.st-exam-head { flex-wrap: wrap; gap: 10px; align-items: center; }
.st-exam-head h3 { margin: 0 0 3px; }
.st-exam-body { display: grid; grid-template-columns: minmax(0, 2fr) minmax(0, 1fr); gap: 16px; margin-top: 10px; }
@media (max-width: 1000px) { .st-exam-body { grid-template-columns: 1fr; } }
.st-exam-trend { border-right: 1px solid var(--border-soft); padding-right: 16px; }
@media (max-width: 1000px) { .st-exam-trend { border-right: 0; padding-right: 0; } }
.st-subbar { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 8px; font-size: 12px; }
.st-subbar b { color: var(--ink-primary); font-size: 13px; }
.st-mock-list { display: flex; flex-direction: column; gap: 8px; max-height: 300px; overflow-y: auto; }
.st-mock-row { background: var(--paper-bg); border-radius: 8px; padding: 9px 11px; }
.st-mock-top { display: flex; align-items: center; gap: 7px; min-width: 0; }
.st-mock-title { font-size: 12.5px; font-weight: 600; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.st-mock-meta { display: flex; justify-content: space-between; align-items: center; margin-top: 6px; font-size: 11px; color: var(--ink-muted); }
.st-mock-meta b { color: var(--brand); font-size: 13px; }
.st-mock-meta small { font-weight: 400; font-size: 11px; color: var(--ink-secondary); }
.st-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 14px; }
@media (max-width: 1400px) { .st-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 800px) { .st-grid { grid-template-columns: 1fr; } .st-panel.span2 { grid-column: span 1 !important; } }
.stp-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 8px; }
.stp-head h3 { margin: 0; font-size: 15px; font-family: var(--font-serif); color: var(--ink-primary); }
.st-chart { height: 280px; width: 100%; }
.st-tables { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; margin-top: 14px; }
@media (max-width: 900px) { .st-tables { grid-template-columns: 1fr; } }
.st-table-card { padding: 16px 18px; }
.tt-list { display: flex; flex-direction: column; gap: 6px; }
.tt-row { display: flex; align-items: center; gap: 10px; padding: 7px 10px; border-radius: 8px; background: var(--paper-bg); cursor: pointer; }
.tt-row:hover { background: var(--paper-card-hover); }
.tt-rank { width: 22px; font-weight: 700; color: var(--accent); font-family: var(--font-serif); text-align: center; }
.tt-body { flex: 1; min-width: 0; font-size: 12.5px; color: var(--ink-primary); display: flex; gap: 8px; align-items: center; }
.tt-prev { color: var(--ink-muted); font-size: 11.5px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.tt-score { font-weight: 700; font-size: 12.5px; color: var(--brand); }
</style>
