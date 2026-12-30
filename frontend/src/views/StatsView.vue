<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { NSpin, NButton, NRadioGroup, NRadioButton, NTag } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import * as echarts from 'echarts'
import { opsApi, studyApi } from '@/api'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import { useSpaceParam } from '@/utils/spaceEnv'
import { useThemeStore } from '@/stores/theme'
import { SUBJECT_CS408, SUBJECT_DB, SUBJECT_ENGLISH, SUBJECT_MATH, SUBJECT_SCOPE_VALUES, normalizeSubjectCode } from '@/utils/subjectScope'
import { useRoute, useRouter } from 'vue-router'

type SubjectScopeVal = 'all' | typeof SUBJECT_CS408 | typeof SUBJECT_MATH | typeof SUBJECT_DB | typeof SUBJECT_ENGLISH
function parseScope(v: unknown): SubjectScopeVal {
  const s = normalizeSubjectCode(String(v ?? ''))
  return (SUBJECT_SCOPE_VALUES.includes(s) ? s : 'all') as SubjectScopeVal
}
const route = useRoute()
const router = useRouter()
const themeStore = useThemeStore()
const scopeParam = useSpaceParam('scope', '')
const scope = ref<SubjectScopeVal>(parseScope(scopeParam.value))
watch(scopeParam, v => {
  const next = parseScope(v)
  if (scope.value !== next) scope.value = next
})
/** 页内切换科目时同步写回 URL，避免 URL 仍残留 ?scope=302 而页面已是全部科目，刷新后又跳回数学 */
function onScopeChange(v: any) {
  const s = parseScope(v)
  scope.value = s
  const cur = route.query.scope ? String(route.query.scope) : ''
  if (cur === s) return
  router.replace({ query: { ...route.query, scope: s } })
}
const loading = ref(false)
const d = ref<any>(null)
const detailId = ref<number | null>(null)
const showDetail = ref(false)

const chartEls: Record<string, HTMLElement | null> = {}
let charts: echarts.ECharts[] = []
let chartPalette: Record<string, any> = {}

function setEl(key: string) {
  return (el: any) => { chartEls[key] = el as HTMLElement | null }
}

function openQ(id: number) { detailId.value = id; showDetail.value = true }

const kpis = computed(() => {
  const k = d.value?.kpi || {}
  return [
    { label: '题库题目总数', val: k.totalQ ?? 0, sub: Number(k.qOther || 0) > 0 ? `408 题 ${k.q408 ?? 0} · 数学（二） ${k.qMath ?? 0} · 其他 ${k.qOther}` : `408 题 ${k.q408 ?? 0} · 数学（二） ${k.qMath ?? 0}` },
    { label: '首刷已判题数', val: k.gradedQ ?? 0, sub: `整体判对率 ${k.okRate ?? 0}%` },
    { label: '错题库在池题数', val: k.inPool ?? 0, sub: '点击「错题闭环」查看掌握情况' },
    { label: '累计学习时长', val: `${k.studyHours ?? 0}h`, sub: `${k.timedQ ?? 0} 道题有停留计时记录` },
    { label: '题内个人笔记', val: k.myNotes ?? 0, sub: '已找回历史逐题笔记，可在做题详情查看' },
    { label: '加星收藏题', val: k.starred ?? 0, sub: '在学习中心「收藏」标签集中查看' },
    { label: '题库均分得分率', val: (d.value?.bookRates || []).length ? avgBookRate() + '%' : '—', sub: '各科目模块得分率均值' },
  ]
})
function avgBookRate() {
  const br = d.value?.bookRates || []
  if (!br.length) return 0
  return Math.round(br.reduce((a: number, b: any) => a + Number(b.scoreRate || 0), 0) / br.length * 10) / 10
}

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

  // 1. 历年卷得分走势（408 与数学分开成独立系列，避免不同满分/收录范围交错成锯齿）
  const allPs = d.value.paperScores || []
  const isMathPaper = (p: any) => String(p.title || '').includes('数学') || normalizeSubjectCode(p.category) === SUBJECT_MATH || normalizeSubjectCode(p.subject) === SUBJECT_MATH
  const qPs = allPs.filter((p: any) => !isMathPaper(p)).sort((a: any, b: any) => Number(a.year) - Number(b.year))
  const mPs = allPs.filter((p: any) => isMathPaper(p)).sort((a: any, b: any) => Number(a.year) - Number(b.year))
  if (scope.value === SUBJECT_MATH) {
    make('paper', {
      tooltip: { trigger: 'axis', formatter: (params: any) => { const p = mPs[params?.[0]?.dataIndex]; return p ? `${p.title}<br/>已录题实得分：${p.earned} 分` : '' } },
      grid,
      xAxis: { type: 'category', data: mPs.map((p: any) => p.year), axisLabel: { rotate: 35, fontSize: 11, ...baseText } },
      yAxis: { type: 'value', max: 150, axisLabel: baseText },
      series: [{ name: '数学已录题实得分', type: 'bar', data: mPs.map((p: any) => p.earned), itemStyle: { color: '#d49a2a', borderRadius: [4, 4, 0, 0] } }],
    })
  } else {
    const years = qPs.map((p: any) => String(p.year))
    const series: any[] = [{ name: '408 实得分', type: 'bar', data: qPs.map((p: any) => p.earned), itemStyle: { color: '#3f7d74', borderRadius: [4, 4, 0, 0] } }]
    if (scope.value === 'all') {
      series.push({ name: '数学已录题得分', type: 'line', connectNulls: true, data: qPs.map((p: any) => { const m = mPs.find((x: any) => Number(x.year) === Number(p.year)); return m ? Number(m.earned) : null }), itemStyle: { color: '#d49a2a' }, lineStyle: { width: 2.5 } })
    }
    series.push({ name: '原卷满分 150', type: 'line', data: qPs.map(() => 150), symbol: 'none', itemStyle: { color: '#b54534' }, lineStyle: { type: 'dashed' } })
    make('paper', {
      tooltip: { trigger: 'axis' },
      legend: { data: series.map(s => s.name), textStyle: baseText, top: 0 },
      grid: { ...grid, top: 48 },
      xAxis: { type: 'category', data: years, axisLabel: { rotate: 35, fontSize: 11, ...baseText } },
      yAxis: { type: 'value', max: 150, axisLabel: baseText },
      series,
    })
  }
  // 2. 科目模块得分率
  const br = d.value.bookRates || []
  make('book', {
    tooltip: { trigger: 'axis' },
    grid: { ...grid, left: 110 },
    xAxis: { type: 'value', max: 100, axisLabel: { formatter: '{value}%', ...baseText } },
    yAxis: { type: 'category', data: br.map((b: any) => b.label), axisLabel: baseText },
    series: [
      { name: '得分率', type: 'bar', barWidth: 22, data: br.map((b: any) => b.scoreRate), label: { show: true, position: 'right', formatter: '{c}%', color: labelColor, fontWeight: 600 }, itemStyle: { color: themeStore.primary || '#3fa796', borderRadius: [0, 6, 6, 0] } },
    ],
  })
  // 3. 得分结构环图
  const tr = d.value.typeRates || []
  make('type', {
    tooltip: { trigger: 'item', formatter: '{b}: 得分率 {d}%' },
    legend: { bottom: 0, textStyle: { color: labelColor, fontSize: 12 } },
    series: [{
      type: 'pie', radius: ['45%', '68%'], center: ['50%', '44%'],
      data: tr.map((t: any) => ({ name: t.qType === 'choice' ? '选择题' : t.qType === 'fill' ? '填空题' : '综合/解答题', value: t.scoreRate, itemStyle: { color: t.qType === 'choice' ? '#4a9e92' : t.qType === 'fill' ? '#d49a2a' : '#c45040', borderColor: cardBg, borderWidth: 2 } })),
      label: { formatter: '{b}\n{c}%', color: labelColor, fontSize: 12.5, lineHeight: 18, fontWeight: 600 },
      labelLine: { length: 14, length2: 12, lineStyle: { color: isDark ? '#7b8797' : '#9aa5b1' } },
      emphasis: { label: { show: true, color: labelColor, fontWeight: 700 } },
    }],
  })
  // 4. 错题闭环漏斗（固定业务顺序 + 最小层高 + 间隙，避免 0 值层塌缩叠字；白字去同色描边）
  const f = d.value.funnel || {}
  make('funnel', {
    tooltip: { trigger: 'item', formatter: '{b}：{c}' },
    series: [{
      type: 'funnel', left: '3%', width: '94%', top: 12, bottom: 12,
      sort: 'none', minSize: '40%', maxSize: '100%', gap: 6,
      label: { show: true, position: 'inside', formatter: '{b}：{c}', color: '#ffffff', fontSize: 11.5, fontWeight: 600, textBorderWidth: 0, textShadowColor: 'rgba(0,0,0,.38)', textShadowBlur: 4 },
      labelLine: { show: false },
      data: [
        { name: '首刷未判对', value: Number(f.firstWrong || 0), itemStyle: { color: '#b54534' } },
        { name: '当前在错题池', value: Number(f.inPool || 0), itemStyle: { color: '#a87318' } },
        { name: '已进入复现作答', value: Number(f.reviewed || 0), itemStyle: { color: '#3d70a6' } },
        { name: '复现已判对', value: Number(f.drillOk || 0), itemStyle: { color: '#2b7f62' } },
        { name: '首刷错→复现对闭环', value: Number(f.closedLoop || 0), itemStyle: { color: '#1e6b52' } },
      ],
    }],
  })
  // 5. 近 30 天判卷节奏
  const dr = d.value.dailyRhythm || []
  make('rhythm', {
    tooltip: { trigger: 'axis' },
    grid: { ...grid, left: 36, bottom: 40 },
    xAxis: { type: 'category', data: dr.map((r: any) => r.date), axisLabel: { fontSize: 10, rotate: 40, ...baseText } },
    yAxis: { type: 'value', minInterval: 1, axisLabel: baseText },
    series: [
      { name: '判卷数', type: 'bar', data: dr.map((r: any) => r.count), itemStyle: { color: '#3f7d74', borderRadius: [3, 3, 0, 0] } },
      { name: '判对数', type: 'line', smooth: true, data: dr.map((r: any) => r.ok), itemStyle: { color: '#b54534' } },
    ],
  })
  // 6. 失分归因
  const lr = (d.value.lossReasons || []).filter((x: any) => x.value > 0)
  make('loss', {
    tooltip: { trigger: 'item' },
    legend: { type: 'scroll', orient: 'vertical', right: 0, top: 'middle', textStyle: { fontSize: 11, ...baseText } },
    series: [{
      type: 'pie', radius: '64%', center: ['40%', '50%'],
      data: lr.map((x: any, i: number) => ({ ...x, itemStyle: { color: ['#b54534', '#d49a2a', '#5b8db8', '#8a6fb0', '#4aa381', '#78909c'][i % 6] } })),
      label: { show: false },
    }],
  })
  // 7. 薄弱章节横向条
  const wc = (d.value.weakChapters || []).slice().reverse()
  make('weak', {
    tooltip: { trigger: 'axis' },
    grid: { left: 8, right: 36, top: 10, bottom: 24, containLabel: true },
    xAxis: { type: 'value', minInterval: 1, axisLabel: baseText },
    yAxis: { type: 'category', data: wc.map((w: any) => String(w.chapter).slice(0, 12)), axisLabel: { fontSize: 11, ...baseText } },
    series: [{ type: 'bar', data: wc.map((w: any) => w.wrongCnt), itemStyle: { color: '#c46a58', borderRadius: [0, 4, 4, 0] }, label: { show: true, position: 'right', color: labelColor, fontWeight: 600 } }],
  })
}

function make(key: string, opt: any) {
  const el = chartEls[key]
  if (!el) return
  const p = chartPalette
  const isDark = !!p.isDark
  // 统一坐标轴文字、轴线、柔和网格线、图例与提示框对比度（暗色主题下不再出现深灰字或刺眼白网格）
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
    // confine：提示框永远夹在图表画布内，贴底/贴右时不再被容器裁掉（图表页曾出现悬停低柱、提示框下半截被裁且压住年份标签）
    confine: true,
    // 长标题（如「考研数学（二）· 导入首刷档案（封存）」）自动换行，不靠把提示框撑宽到出界
    extraCssText: 'border-radius:8px;box-shadow:0 4px 16px rgba(0,0,0,.18);max-width:min(320px,78vw);white-space:normal;word-break:break-word;line-height:1.5;',
    ...(opt.tooltip || {}),
  }
  if (opt.tooltip.trigger === 'axis') {
    // 轴触发的提示框默认落在鼠标下方，柱子低时正好压住 x 轴年份标签并溢出画布（用户反馈「被遮挡」）。
    // 统一改成：优先显示在指针点上方 → 顶部放不下时回落到下方 → 水平居中并整块夹在画布内。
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
  const c = echarts.init(el)
  c.setOption(opt)
  charts.push(c)
}

async function load() {
  loading.value = true
  try {
    d.value = await opsApi.statsDashboard(scope.value)
    setTimeout(renderCharts, 80)
  } finally { loading.value = false }
}
function onResize() { charts.forEach(c => c.resize()) }
watch(scope, load)
watch(() => [themeStore.dark, themeStore.primary, themeStore.presetKey, themeStore.customBg, themeStore.customCard], () => {
  if (d.value) setTimeout(renderCharts, 60)
})
onMounted(() => { load(); window.addEventListener('resize', onResize) })
onUnmounted(() => { window.removeEventListener('resize', onResize); charts.forEach(c => c.dispose()) })
</script>

<template>
  <div class="page-wrap stats-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">学习数据统计大盘</h1>
        <div class="page-subtitle">全部指标来自后端实时数据库聚合（作答判分、错题闭环、逐题停留计时、失分讲评归因）</div>
      </div>
      <NRadioGroup :value="scope" size="small" @update:value="onScopeChange">
        <NRadioButton value="all">全部科目</NRadioButton>
        <NRadioButton :value="SUBJECT_CS408">只看 408</NRadioButton>
        <NRadioButton :value="SUBJECT_MATH">只看数学（二）</NRadioButton>
        <NRadioButton :value="SUBJECT_DB">只看数据库</NRadioButton>
        <NRadioButton :value="SUBJECT_ENGLISH">只看英语（二）</NRadioButton>
      </NRadioGroup>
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

      <!-- 图表面板 -->
      <div class="st-grid">
        <div class="paper-card st-panel span2">
          <div class="stp-head"><h3>各套试卷得分走势</h3><span class="muted-sm">{{ scope === SUBJECT_MATH ? '数学（二）已收录题实得分（原卷满分 150）' : '墨青柱为 408 实得分，琥珀折线为数学（二）已录题得分（分系列不混排）' }}</span></div>
          <div :ref="setEl('paper')" class="st-chart" />
        </div>
        <div class="paper-card st-panel">
          <div class="stp-head"><h3>科目模块得分率</h3><span class="muted-sm">{{ scope === SUBJECT_MATH ? '考研数学（二）模块' : scope === SUBJECT_CS408 ? '408 四科' : '各科目模块' }}</span></div>
          <div :ref="setEl('book')" class="st-chart" />
        </div>
        <div class="paper-card st-panel">
          <div class="stp-head"><h3>题型得分结构</h3><span class="muted-sm">按题型得分率占比</span></div>
          <div :ref="setEl('type')" class="st-chart" />
        </div>
        <div class="paper-card st-panel">
          <div class="stp-head"><h3>错题闭环漏斗</h3><span class="muted-sm">首刷未对 → 入池 → 复现 → 答对闭环</span></div>
          <div :ref="setEl('funnel')" class="st-chart" />
        </div>
        <div class="paper-card st-panel">
          <div class="stp-head"><h3>失分归因分析</h3><span class="muted-sm">自动分析 806 条判卷讲评里的思路断点</span></div>
          <div v-if="(d?.lossReasons || []).some((x: any) => x.value > 0)" :ref="setEl('loss')" class="st-chart" />
          <AppEmpty v-else description="暂未检测到失分讲评" style="padding:40px 0" />
        </div>
        <div class="paper-card st-panel span2">
          <div class="stp-head"><h3>近 30 天作答判卷节奏</h3><span class="muted-sm">按判卷完成日期统计</span></div>
          <div :ref="setEl('rhythm')" class="st-chart" />
        </div>
        <div class="paper-card st-panel span2">
          <div class="stp-head"><h3>薄弱章节 / 来源 Top 12</h3><span class="muted-sm">按首刷失分题数聚合</span></div>
          <div :ref="setEl('weak')" class="st-chart" style="height:340px" />
        </div>
      </div>

      <!-- 明细表格 -->
      <div class="st-tables">
        <div class="paper-card st-table-card">
          <div class="stp-head"><h3>停留时长 Top 10 题目</h3><span class="muted-sm">点击直接看该题判卷详情</span></div>
          <div class="tt-list">
            <div v-for="(t, i) in d?.timeTop || []" :key="t.id" class="tt-row" @click="openQ(t.id)">
              <span class="tt-rank">{{ i + 1 }}</span>
              <div class="tt-body">
                <b>{{ t.qid }}</b>
                <span class="tt-prev">{{ String(t.preview || '').replace(/<[^>]+>|\$/g, '').slice(0, 50) }}…</span>
              </div>
              <NTag size="small" :bordered="false" type="warning">{{ Math.round(Number(t.seconds) / 60) }} 分钟</NTag>
            </div>
          </div>
        </div>
        <div class="paper-card st-table-card">
          <div class="stp-head"><h3>最近判卷动态</h3><span class="muted-sm">最新 15 条判分记录</span></div>
          <div class="tt-list">
            <div v-for="(r, i) in d?.recentJudge || []" :key="i" class="tt-row" @click="openQ(r.questionId)">
              <NTag size="small" round :bordered="false" :type="r.isOk ? 'success' : 'error'">{{ r.isOk ? '对' : '错' }}</NTag>
              <div class="tt-body"><b>{{ r.qid }}</b> <span class="tt-prev">{{ String(r.judgedAt || '').slice(5, 16).replace('T', ' ') }}</span></div>
              <span class="tt-score">{{ r.score }} / {{ r.maxScore }}</span>
            </div>
          </div>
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
.st-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 14px; }
@media (max-width: 1400px) { .st-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 800px) { .st-grid { grid-template-columns: 1fr; } .st-panel.span2 { grid-column: span 1 !important; } }
.st-panel { padding: 16px 18px; grid-column: span 2; }
.stp-head { display: flex; justify-content: space-between; align-items: baseline; margin-bottom: 8px; }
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

