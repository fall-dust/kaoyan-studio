<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { NSpin, NModal, NTag, NInput, NButton } from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import AppEmpty from '@/components/AppEmpty.vue'
import { studyApi } from '@/api'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import { useAppStore } from '@/stores/app'
import { useSpaceParam } from '@/utils/spaceEnv'
import { SUBJECT_CS408, SUBJECT_MATH, normalizeSubjectCode } from '@/utils/subjectScope'

const route = useRoute()
const app = useAppStore()
const BOOK_OPTIONS = [
  { value: 'ds', label: '数据结构' },
  { value: 'co', label: '计算机组成原理' },
  { value: 'os', label: '操作系统' },
  { value: 'net', label: '计算机网络' },
  { value: 'math-gs', label: '高等数学' },
  { value: 'math-xd', label: '线性代数' },
]
// 优先取 URL ?scope=，其次空间显式环境变量 env.scope，再次回落当前所在原生空间；总览/公共入口展示全部科目
const scopeParam = useSpaceParam('scope', '')
const bookParam = useSpaceParam('book', '')
const scope = computed(() => {
  const s = normalizeSubjectCode(scopeParam.value)
  if (s === SUBJECT_CS408 || s === SUBJECT_MATH) return s
  // 未带 scope 参数时回落当前原生空间（空间 code=math 是空间标识，科目代码是 302）
  const cur = app.subsystems.find(x => x.id === app.activeSubsystemId) as any
  const c = String(cur?.code || '')
  return c === '408' ? SUBJECT_CS408 : c === 'math' ? SUBJECT_MATH : 'all'
})
const bookOptions = computed(() => {
  if (scope.value === SUBJECT_MATH) return BOOK_OPTIONS.filter(b => b.value === 'math-gs' || b.value === 'math-xd')
  if (scope.value === SUBJECT_CS408) return BOOK_OPTIONS.filter(b => !b.value.startsWith('math'))
  return BOOK_OPTIONS
})
function pickInitialBook() {
  const q = bookParam.value
  if (q && bookOptions.value.some(b => b.value === q)) return q
  return bookOptions.value[0]?.value || 'ds'
}
const book = ref(pickInitialBook())
const loading = ref(false)
const data = ref<any>({ cols: [], years: [], groups: [] })
const kw = ref('')
const sortMode = ref<'frequency' | 'order' | 'weak'>('frequency')
const sortModeItems = [
  { value: 'frequency' as const, label: '考频优先' },
  { value: 'order' as const, label: '大纲顺序' },
  { value: 'weak' as const, label: '薄弱优先' },
]
const expandedKeys = ref<string[]>([])
const cellModal = ref(false)
const cellInfo = ref<{ title: string; list: any[] } | null>(null)
const detailId = ref<number | null>(null)
const showDetail = ref(false)

interface Stats { total: number; ok: number; bad: number; unjudged: number; got: number; full: number; papers: Set<number | string> }

function allItems(node: any): any[] {
  const out: any[] = []
  for (const list of Object.values(node?.cells || {})) {
    if (Array.isArray(list)) out.push(...(list as any[]))
  }
  return out
}
function nodeStats(node: any): Stats {
  const s: Stats = { total: 0, ok: 0, bad: 0, unjudged: 0, got: 0, full: 0, papers: new Set() }
  const cells = node?.cells || {}
  for (const [colKey, list] of Object.entries(cells)) {
    if (!Array.isArray(list)) continue
    if (colKey !== 'unassigned') s.papers.add(colKey)
    for (const q of list as any[]) {
      s.total++
      if (q.isOk === 1) s.ok++
      else if (q.isOk === 0) s.bad++
      else s.unjudged++
      if (q.isOk === 1 || q.isOk === 0) {
        const got = Number(q.score || 0)
        const full = Number(q.maxScore || 0)
        if (full > 0) { s.got += got; s.full += full }
      }
    }
  }
  return s
}
function avgRatePct(node: any): number | null {
  const s = nodeStats(node)
  if (s.full <= 0) return null
  return Math.round((s.got / s.full) * 100)
}
function rateText(node: any): string {
  const p = avgRatePct(node)
  return p === null ? '未判分' : `${p}%`
}
function barClass(node: any): string {
  const p = avgRatePct(node)
  if (p === null) return 'b-none'
  if (p >= 80) return 'b-ok'
  if (p >= 60) return 'b-mid'
  return 'b-low'
}

const filteredGroups = computed(() => {
  const k = kw.value.trim().toLowerCase()
  const groups: any[] = data.value.groups || []
  let list = groups.map(g => {
    if (!k) return g
    const gMatch = String(g.name).toLowerCase().includes(k)
    if (gMatch) return g
    const ch = (g.children || []).filter((c: any) =>
      String(c.name).toLowerCase().includes(k) ||
      allItems(c).some(q => String(q.qid || '').toLowerCase().includes(k))
    )
    return { ...g, children: ch }
  }).filter(g => !k || (g.children || []).length > 0 || String(g.name).toLowerCase().includes(k))

  list = [...list].sort((a, b) => {
    if (sortMode.value === 'order') return (a.order ?? 0) - (b.order ?? 0) || b.total - a.total
    if (sortMode.value === 'weak') {
      const ra = avgRatePct(a), rb = avgRatePct(b)
      if (ra === null && rb === null) return b.total - a.total
      if (ra === null) return 1
      if (rb === null) return -1
      return ra - rb || b.total - a.total
    }
    return b.total - a.total || (a.order ?? 0) - (b.order ?? 0)
  })
  return list
})

const overview = computed(() => {
  const chapters = filteredGroups.value.length
  const s: Stats = { total: 0, ok: 0, bad: 0, unjudged: 0, got: 0, full: 0, papers: new Set() }
  for (const g of filteredGroups.value) {
    const gs = nodeStats(g)
    s.total += gs.total; s.ok += gs.ok; s.bad += gs.bad; s.unjudged += gs.unjudged
    s.got += gs.got; s.full += gs.full
    gs.papers.forEach(p => s.papers.add(p))
  }
  const rate = s.full > 0 ? Math.round((s.got / s.full) * 100) : null
  return { chapters, total: s.total, papers: s.papers.size, ok: s.ok, bad: s.bad, unjudged: s.unjudged, rate }
})

function isExpanded(g: any): boolean {
  if (kw.value.trim()) return true
  return expandedKeys.value.includes(g.key)
}
function toggleGroup(key: string) {
  if (expandedKeys.value.includes(key)) expandedKeys.value = expandedKeys.value.filter(k => k !== key)
  else expandedKeys.value = [...expandedKeys.value, key]
}
function expandAll() {
  expandedKeys.value = filteredGroups.value.map(g => g.key)
}
function collapseAll() { expandedKeys.value = [] }

async function load() {
  loading.value = true
  expandedKeys.value = []
  try { data.value = await studyApi.kpIndex(book.value) } finally { loading.value = false }
}
watch(book, load)
watch(() => [scopeParam.value, bookParam.value, app.activeSubsystemId], () => {
  const q = bookParam.value
  if (q && bookOptions.value.some(b => b.value === q) && book.value !== q) book.value = q
  else if (!bookOptions.value.some(b => b.value === book.value)) book.value = bookOptions.value[0]?.value || 'ds'
})
onMounted(load)

function openCell(nodeName: string, col: any, list: any[]) {
  if (!list || !list.length) return
  cellInfo.value = {
    title: `${col.paperTitle || col.label}${nodeName ? ' · ' + nodeName : ''}`,
    list,
  }
  cellModal.value = true
}
function openDetail(id: number) { detailId.value = id; showDetail.value = true }
function cellClass(list: any[]) {
  const items = list || []
  if (items.some(q => q.isOk === 0)) return 'c-bad'
  if (items.length && items.every(q => q.isOk === 1)) return 'c-ok'
  return 'c-part'
}
// 格内单题显示题号尾数（仅作展示缩写，列关联与身份一律走稳定 key 与 question.id）
function qnoText(q: any): string {
  const s = String(q?.qid || '')
  // 优先取「选择/填空/解答」后的题号，兼容 M-2021-解答20(2)、解答22情形一 等小问拆题 qid
  const typed = s.match(/(?:选择|填空|解答)\s*(\d+)/)
  if (typed) return typed[1]
  const tail = s.match(/(\d+)\D*$/)
  return tail ? tail[1] : '题'
}
function cellTitle(list: any[]): string {
  if (!list || !list.length) return ''
  return list.map(q => `${q.qid}｜${q.chapterName}｜${q.isOk === 1 ? '判对' : q.isOk === 0 ? '判错' : '未判'}（${q.isOk === 1 || q.isOk === 0 ? `${q.score ?? 0}/${q.maxScore}分` : `满分${q.maxScore}分`}）`).join('\n')
}
function statusMeta(q: any) {
  if (q.isOk === 1) return { label: '判对', type: 'success' as const }
  if (q.isOk === 0) return { label: '判错', type: 'error' as const }
  return { label: '未判', type: 'default' as const }
}
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">考点索引</h1>
        <div class="page-subtitle">纵轴为大纲主章（可展开细考点），横轴按题目来源聚合；格内数字为题号尾数，多题为「N题」，点击查看明细</div>
      </div>
      <div class="kp-head-right">
        <SegmentedSlider v-model="book" :items="bookOptions" />
        <NInput v-model:value="kw" size="small" clearable placeholder="搜索主章 / 细考点 / 题号…" style="width:220px" />
      </div>
    </div>

    <div class="paper-card kp-ctrl-card">
      <div class="kp-overview">
        <div class="ov-item"><span class="ov-num ks-num">{{ overview.chapters }}</span><span class="ov-lbl">大纲主章</span></div>
        <div class="ov-sep" />
        <div class="ov-item"><span class="ov-num ks-num">{{ overview.total }}</span><span class="ov-lbl">题目数</span></div>
        <div class="ov-sep" />
        <div class="ov-item"><span class="ov-num ks-num">{{ overview.papers }}</span><span class="ov-lbl">覆盖来源</span></div>
        <div class="ov-sep" />
        <div class="ov-item"><span class="ov-num ks-num c-txt-ok">{{ overview.ok }}</span><span class="ov-lbl">判对</span></div>
        <div class="ov-sep" />
        <div class="ov-item"><span class="ov-num ks-num c-txt-bad">{{ overview.bad }}</span><span class="ov-lbl">判错</span></div>
        <div class="ov-sep" />
        <div class="ov-item"><span class="ov-num ks-num">{{ overview.rate === null ? '—' : overview.rate + '%' }}</span><span class="ov-lbl">平均得分率</span></div>
        <span class="ui-toolbar-gap" />
        <span class="kp-auto-pill">判对与得分率仅统计本人作答</span>
      </div>

      <div class="kp-ctrl-bottom">
        <div class="kp-ctrl-left">
          <span class="ctrl-lbl">排序</span>
          <SegmentedSlider v-model="sortMode" :items="sortModeItems" />
          <NButton size="small" quaternary @click="expandAll">展开细考点</NButton>
          <NButton size="small" quaternary @click="collapseAll">全部收起</NButton>
        </div>
        <div class="kp-legend">
          <span class="lg"><i class="dot bg-ok"></i>全对</span>
          <span class="lg"><i class="dot bg-bad"></i>有判错</span>
          <span class="lg"><i class="dot bg-part"></i>未判</span>
        </div>
      </div>
    </div>

    <div class="paper-card kp-matrix-card">
      <div class="kp-matrix-head">
        <div class="ui-sec-title"><i class="ui-sec-dot" />章节 × 来源矩阵</div>
        <span class="muted-sm">共 {{ filteredGroups.length }} 个主章 · 点题干展开细考点，横向滚动查看更多来源</span>
      </div>
      <NSpin :show="loading">
        <div class="kp-scroll" v-if="filteredGroups.length || loading">
          <table class="kp-table">
            <thead>
              <tr>
                <th class="col-chap">大纲主章 / 细考点</th>
                <th v-for="col in data.cols" :key="col.key" class="col-yr" :title="col.paperTitle || col.label">{{ col.label }}</th>
                <th class="col-sum">题量 · 得分率</th>
              </tr>
            </thead>
            <tbody>
              <template v-for="g in filteredGroups" :key="g.key">
                <tr class="kp-g-row" :class="{ 'is-expanded': isExpanded(g) }">
                  <td class="col-chap">
                    <div class="g-head-inner" @click="toggleGroup(g.key)">
                      <svg class="chev" :class="{ open: isExpanded(g) }" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><polyline points="9 18 15 12 9 6"/></svg>
                      <span class="g-name" :title="g.name">{{ g.name }}</span>
                      <span class="g-count">{{ g.total }}题</span>
                    </div>
                  </td>
                  <td v-for="col in data.cols" :key="col.key" class="col-yr cell-td">
                    <button
                      v-if="g.cells && g.cells[col.key] && g.cells[col.key].length"
                      class="cell-chip"
                      :class="cellClass(g.cells[col.key])"
                      :title="cellTitle(g.cells[col.key])"
                      @click.stop="openCell(g.name, col, g.cells[col.key])"
                    >{{ g.cells[col.key].length === 1 ? qnoText(g.cells[col.key][0]) : g.cells[col.key].length + '题' }}</button>
                    <span v-else class="cell-dot" aria-hidden="true" />
                  </td>
                  <td class="col-sum">
                    <div class="sum-top"><span>{{ g.total }}题</span><b :class="barClass(g)">{{ rateText(g) }}</b></div>
                    <div class="sum-bar"><i :class="barClass(g)" :style="{ width: (avgRatePct(g) ?? 0) + '%' }"></i></div>
                  </td>
                </tr>
                <template v-if="isExpanded(g)">
                  <tr v-for="ch in g.children" :key="ch.key" class="kp-c-row">
                    <td class="col-chap is-child">
                      <span class="c-dot-mark"></span>
                      <span class="c-name" :title="ch.name">{{ ch.name }}</span>
                    </td>
                    <td v-for="col in data.cols" :key="col.key" class="col-yr cell-td">
                      <button
                        v-if="ch.cells && ch.cells[col.key] && ch.cells[col.key].length"
                        class="cell-chip"
                        :class="cellClass(ch.cells[col.key])"
                        :title="cellTitle(ch.cells[col.key])"
                        @click.stop="openCell(ch.name, col, ch.cells[col.key])"
                      >{{ ch.cells[col.key].length === 1 ? qnoText(ch.cells[col.key][0]) : ch.cells[col.key].length + '题' }}</button>
                      <span v-else class="cell-dot" aria-hidden="true" />
                    </td>
                    <td class="col-sum is-child">
                      <div class="sum-top"><span>{{ ch.total }}题</span><b :class="barClass(ch)">{{ rateText(ch) }}</b></div>
                    </td>
                  </tr>
                </template>
              </template>
            </tbody>
          </table>
        </div>
        <div v-else style="padding:30px 0">
          <AppEmpty description="当前筛选下没有匹配的章节考点" />
        </div>
      </NSpin>
    </div>

    <NModal v-model:show="cellModal" preset="card" style="width:680px; max-width:94vw" :title="cellInfo?.title || '题目明细'">
      <div class="kp-modal-list">
        <div v-for="q in cellInfo?.list || []" :key="q.id" class="kp-modal-item" @click="openDetail(Number(q.id))">
          <NTag size="small" :type="statusMeta(q).type" :bordered="false">{{ statusMeta(q).label }}</NTag>
          <span class="mi-qid">{{ q.qid }}</span>
          <span class="mi-chap">{{ q.chapterName }}</span>
          <span class="mi-score">{{ q.isOk === 1 || q.isOk === 0 ? (q.score ?? 0) + ' / ' + q.maxScore + ' 分' : '未判分（满分 ' + q.maxScore + ' 分）' }}</span>
          <span class="mi-link">查看题目 →</span>
        </div>
      </div>
    </NModal>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" />
  </div>
</template>

<style scoped>
.kp-head-right { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.kp-ctrl-card { padding: 14px 18px; margin-bottom: 14px; }
.kp-auto-pill { font-size: 12px; color: var(--ink-muted); background: color-mix(in srgb, var(--brand) 8%, transparent); border: 1px solid color-mix(in srgb, var(--brand) 22%, transparent); padding: 3px 10px; border-radius: 999px; }
.kp-overview { display: flex; align-items: center; flex-wrap: wrap; gap: 16px; margin-bottom: 12px; padding: 11px 15px; border-radius: var(--radius-sm); background: color-mix(in srgb, var(--ink-primary) 3.5%, transparent); }
.ov-item { display: flex; align-items: baseline; gap: 7px; }
.ov-num { font-size: 19px; font-weight: 700; color: var(--ink-primary); }
.ov-lbl { font-size: 12px; color: var(--ink-muted); }
.ov-sep { width: 1px; height: 18px; background: var(--border-soft); }

.kp-matrix-card { padding: 0; overflow: hidden; }
.kp-matrix-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; padding: 12px 16px; border-bottom: 1px solid var(--border-soft); }
.c-txt-ok { color: var(--st-right-text) !important; }
.c-txt-bad { color: var(--st-wrong-text) !important; }

.kp-ctrl-bottom { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 10px; }
.kp-ctrl-left { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.ctrl-lbl { font-size: 12px; color: var(--ink-muted); }
.kp-legend { display: flex; align-items: center; gap: 12px; font-size: 12px; color: var(--ink-primary); }
.lg { display: inline-flex; align-items: center; gap: 5px; }
.lg.muted { color: var(--ink-muted); }
.dot { width: 9px; height: 9px; border-radius: 3px; display: inline-block; }
.bg-ok { background: var(--st-right-text); } .bg-bad { background: var(--st-wrong-text); } .bg-part { background: var(--st-part-text); }

.kp-scroll { overflow: auto; max-height: calc(100vh - 336px); }
.kp-table { border-collapse: separate; border-spacing: 0; width: 100%; font-size: 12px; color: var(--ink-primary); }
.kp-table thead th {
  position: sticky; top: 0; z-index: 4; background: var(--paper-card);
  border-bottom: 1px solid var(--border-soft, rgba(128,128,128,.25));
  font-weight: 600; color: var(--ink-muted); padding: 9px 4px; text-align: center; white-space: nowrap;
}
.kp-table thead th.col-chap { text-align: left; padding-left: 14px; }
.kp-table .col-chap {
  position: sticky; left: 0; z-index: 2; background: var(--paper-card);
  min-width: 248px; max-width: 300px; border-right: 1px solid var(--border-soft, rgba(128,128,128,.22));
}
.kp-table .col-yr { width: 46px; min-width: 46px; text-align: center; }
.kp-table .col-sum { min-width: 118px; padding: 0 12px; border-left: 1px solid var(--border-soft, rgba(128,128,128,.2)); }

.kp-g-row td { padding: 8px 4px; border-bottom: 1px solid var(--border-soft, rgba(128,128,128,.16)); background: color-mix(in srgb, var(--ink-primary) 2.5%, var(--paper-card)); }
.kp-g-row td.col-chap { background: color-mix(in srgb, var(--ink-primary) 3%, var(--paper-card)); }
.kp-g-row:hover td { background: color-mix(in srgb, var(--brand) 6%, var(--paper-card)); }
.kp-c-row { animation: ks-fade 240ms var(--ease-out) both; }
.kp-c-row td { padding: 5px 4px; border-bottom: 1px dashed var(--border-soft, rgba(128,128,128,.14)); }
.kp-c-row:hover td { background: color-mix(in srgb, var(--brand) 4%, var(--paper-card)); }
.kp-c-row:hover td.col-chap { background: color-mix(in srgb, var(--brand) 4%, var(--paper-card)); }

.g-head-inner { display: flex; align-items: center; gap: 7px; cursor: pointer; padding-right: 10px; user-select: none; }
.chev { flex: none; color: var(--ink-muted); transition: transform .15s ease; }
.chev.open { transform: rotate(90deg); color: var(--brand); }
.g-name { font-weight: 600; font-size: 13px; color: var(--ink-primary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; flex: 1; }
.g-count { flex: none; font-size: 11px; color: var(--brand); background: color-mix(in srgb, var(--brand) 10%, transparent); padding: 1px 7px; border-radius: 999px; }

.kp-c-row td.col-chap.is-child { padding-left: 34px; display: flex; align-items: center; gap: 8px; min-height: 33px; box-sizing: border-box; }
.c-dot-mark { flex: none; width: 4px; height: 4px; border-radius: 50%; background: var(--ink-muted); opacity: .6; }
.c-name { color: var(--ink-primary); opacity: .85; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

.cell-td { text-align: center; }
.cell-chip {
  display: inline-flex; align-items: center; justify-content: center;
  min-width: 32px; height: 24px; padding: 0 4px; border-radius: 5px;
  font-size: 11.5px; font-weight: 700; cursor: pointer; border: 1px solid transparent;
  font-variant-numeric: tabular-nums; transition: transform .12s ease, box-shadow .12s ease;
}
.cell-chip:hover { transform: translateY(-1px); box-shadow: 0 2px 6px rgba(0,0,0,.16); }
.cell-chip.c-ok { background: var(--st-right-bg); color: var(--st-right-text); border-color: var(--st-right-border); }
.cell-chip.c-bad { background: var(--st-wrong-bg); color: var(--st-wrong-text); border-color: var(--st-wrong-border); }
.cell-chip.c-part { background: var(--st-part-bg); color: var(--st-part-text); border-color: var(--st-part-border); }
/* 空单元格不再放「·」占位字符，改为极淡圆点，避免整张矩阵被无用标记塞满 */
.cell-dot { display: block; width: 4px; height: 4px; margin: 0 auto; border-radius: 50%; background: var(--ink-muted); opacity: .16; }

.sum-top { display: flex; justify-content: space-between; align-items: center; font-size: 11.5px; color: var(--ink-muted); gap: 8px; }
.sum-top b { font-weight: 600; }
.sum-bar { height: 3px; border-radius: 2px; background: color-mix(in srgb, var(--ink-muted) 14%, transparent); margin-top: 4px; overflow: hidden; }
.sum-bar i { display: block; height: 100%; border-radius: 2px; }
.b-ok { color: var(--st-right-text) !important; } .sum-bar i.b-ok { background: var(--st-right-text) !important; }
.b-mid { color: var(--st-part-text) !important; } .sum-bar i.b-mid { background: var(--st-part-text) !important; }
.b-low { color: var(--st-wrong-text) !important; } .sum-bar i.b-low { background: var(--st-wrong-text) !important; }
.b-none { color: var(--ink-muted) !important; }

.kp-modal-list { display: flex; flex-direction: column; gap: 8px; max-height: 62vh; overflow: auto; }
.kp-modal-item { display: flex; align-items: center; gap: 10px; padding: 10px 12px; border: 1px solid var(--border-soft, rgba(128,128,128,.22)); border-radius: 8px; cursor: pointer; }
.kp-modal-item:hover { border-color: var(--brand); }
.mi-qid { font-weight: 600; font-family: monospace; font-size: 12.5px; color: var(--ink-primary); }
.mi-chap { color: var(--ink-muted); font-size: 12px; flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mi-score { font-size: 12px; color: var(--ink-primary); font-variant-numeric: tabular-nums; }
.mi-link { font-size: 12px; color: var(--brand); }
</style>
