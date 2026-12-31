<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import {
  NButton, NInput, NSelect, NTag, NSpin, NPagination,
  NDrawer, NDrawerContent, NDescriptions, NDescriptionsItem,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import { studyApi } from '@/api'
import MarkdownView from '@/components/MarkdownView.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import { useSpaceParam } from '@/utils/spaceEnv'
import { SUBJECT_CS408, SUBJECT_DB, SUBJECT_ENGLISH, SUBJECT_MATH, SUBJECT_SCOPE_VALUES, normalizeSubjectCode } from '@/utils/subjectScope'

const route = useRoute()
const scopeParam = useSpaceParam('scope', '')
type JudgeScopeVal = 'all' | typeof SUBJECT_CS408 | typeof SUBJECT_MATH | typeof SUBJECT_DB | typeof SUBJECT_ENGLISH
const normScopeVal = (v: unknown): JudgeScopeVal => {
  const s = normalizeSubjectCode(String(v ?? ''))
  return (SUBJECT_SCOPE_VALUES.includes(s) ? s : 'all') as JudgeScopeVal
}
const scope = ref<JudgeScopeVal>(normScopeVal(scopeParam.value))
const filter = ref<'all' | 'right' | 'wrong' | 'part'>('all')
const qType = ref<string | null>(null)
const kw = ref('')
const page = ref(1)
const pageSize = ref(25)
const loading = ref(false)
const total = ref(0)
const rows = ref<any[]>([])

const detailId = ref<number | null>(null)
const showDetail = ref(false)
const previewRow = ref<any | null>(null)
const showPreview = ref(false)

const scopeItems: { value: JudgeScopeVal; label: string }[] = [
  { value: 'all', label: '全部科目' },
  { value: normScopeVal(SUBJECT_CS408), label: '408' },
  { value: normScopeVal(SUBJECT_MATH), label: '数学二' },
  { value: normScopeVal(SUBJECT_DB), label: '数据库' },
  { value: normScopeVal(SUBJECT_ENGLISH), label: '英语二' },
]
const filterItems: { value: 'all' | 'right' | 'wrong' | 'part'; label: string }[] = [
  { value: 'all', label: '全部' },
  { value: 'right', label: '判对' },
  { value: 'wrong', label: '失分' },
  { value: 'part', label: '部分得分' },
]
const qTypeOptions = [
  { label: '选择题', value: 'choice' },
  { label: '填空题', value: 'fill' },
  { label: '解答题', value: 'essay' },
]

async function load() {
  loading.value = true
  try {
    const r = await studyApi.judgeLog({ scope: scope.value, filter: filter.value, qType: qType.value || undefined, keyword: kw.value, page: page.value, size: pageSize.value })
    total.value = r.total || 0
    rows.value = r.rows || []
  } finally { loading.value = false }
}
watch([scope, filter, qType], () => { page.value = 1; load() })
watch(scopeParam, v => { scope.value = normScopeVal(v) })
onMounted(load)

function openRow(r: any) { previewRow.value = r; showPreview.value = true }
function bookLabel(b?: string) { return ({ ds: '数据结构', co: '组成原理', os: '操作系统', net: '计算机网络', 数学: '数学' } as any)[b || ''] || b || '未标注来源' }
function typeLabel(t?: string) { return ({ choice: '选择', fill: '填空', essay: '解答' } as any)[t || ''] || '客观题' }
function timeText(t: any) { return String(t || '').replace('T', ' ').slice(0, 16) }

/** 当前页三态分布与平均得分率：只描述「这一页」，避免与全局统计口径混淆 */
const pageStat = computed(() => {
  const list = rows.value || []
  let ok = 0, bad = 0, part = 0, got = 0, full = 0
  for (const r of list) {
    const s = Number(r.score) || 0
    const m = Number(r.maxScore) || 0
    if (m > 0) { got += s; full += m }
    if (r.isOk) ok++
    else if (s > 0) part++
    else bad++
  }
  return {
    ok, part, bad,
    rate: full > 0 ? Math.round((got / full) * 100) : null,
  }
})

function verdict(r: any) {
  if (r.isOk) return { key: 'ok', label: '判对', type: 'success' as const }
  if (Number(r.score) > 0) return { key: 'part', label: '部分得分', type: 'warning' as const }
  return { key: 'bad', label: '失分', type: 'error' as const }
}
function onSearch() { page.value = 1; load() }
</script>

<template>
  <div class="page-wrap jl-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">判分记录</h1>
        <div class="page-subtitle">按判卷时间倒序回溯每一次首刷判分结果、本人作答与讲评断点，点击任一记录查看完整判分依据</div>
      </div>
      <div class="jl-head-stat">
        <div class="jl-hs-item">
          <span class="ui-label">符合条件</span>
          <b class="ks-num">{{ total }}</b>
        </div>
        <span class="jl-hs-sep" />
        <div class="jl-hs-item">
          <span class="ui-label">本页判对</span>
          <b class="ks-num">{{ pageStat.ok }}</b>
        </div>
        <span class="jl-hs-sep" />
        <div class="jl-hs-item">
          <span class="ui-label">本页得分率</span>
          <b class="ks-num">{{ pageStat.rate === null ? '—' : pageStat.rate + '%' }}</b>
        </div>
      </div>
    </div>

    <!-- 筛选工具栏 -->
    <div class="paper-card ui-toolbar jl-toolbar">
      <SegmentedSlider v-model="scope" :items="scopeItems" />
      <span class="jl-tb-sep" />
      <SegmentedSlider v-model="filter" :items="filterItems" />
      <NSelect
        v-model:value="qType"
        size="small"
        clearable
        placeholder="全部题型"
        :options="qTypeOptions"
        :consistent-menu-width="false"
        style="width:126px"
      />
      <NInput
        v-model:value="kw"
        size="small"
        clearable
        placeholder="搜题号 / 题干 / 章节，回车查询"
        style="width:250px"
        @keyup.enter="onSearch"
      />
      <NButton size="small" type="primary" secondary @click="onSearch">查询</NButton>
      <span class="ui-toolbar-gap" />
      <div class="jl-tb-legend">
        <span class="jl-lg ok">判对 {{ pageStat.ok }}</span>
        <span class="jl-lg part">部分 {{ pageStat.part }}</span>
        <span class="jl-lg bad">失分 {{ pageStat.bad }}</span>
      </div>
    </div>

    <NSpin :show="loading">
      <div v-if="rows.length" class="jl-list ks-stagger">
        <article
          v-for="r in rows"
          :key="r.questionId"
          class="paper-card jl-card ks-lift"
          :class="'is-' + verdict(r).key"
          role="button"
          tabindex="0"
          @click="openRow(r)"
          @keydown.enter.prevent="openRow(r)"
        >
          <span class="jl-accent" aria-hidden="true" />
          <div class="jl-verdict">
            <NTag size="small" round :bordered="false" :type="verdict(r).type">{{ verdict(r).label }}</NTag>
            <div class="jl-score ks-num">
              {{ r.score }}<span>/{{ r.maxScore }}</span>
            </div>
          </div>
          <div class="jl-main">
            <div class="jl-line1">
              <b class="jl-qid">{{ r.qid }}</b>
              <span class="ui-chip">{{ bookLabel(r.bookName) }}</span>
              <span class="ui-chip is-plain">{{ typeLabel(r.qType) }}</span>
              <span v-if="r.chapterName" class="jl-chap" :title="r.chapterName">{{ r.chapterName }}</span>
              <span class="ui-toolbar-gap" />
              <time class="jl-time">{{ timeText(r.judgedAt) }}</time>
            </div>
            <p class="jl-prev">{{ String(r.preview || '').replace(/<[^>]+>|\$/g, '').trim() }}</p>
            <p v-if="r.noteMd" class="jl-note">{{ String(r.noteMd).replace(/[#*`>]/g, '').replace(/\n+/g, ' ').slice(0, 120) }}</p>
          </div>
          <span class="jl-arrow" aria-hidden="true">→</span>
        </article>
      </div>

      <div v-else-if="!loading" class="paper-card ui-empty-box">
        <AppEmpty :description="kw || qType || filter !== 'all' ? '当前筛选条件下没有判分记录，试着放宽条件或清空搜索词' : '还没有判分记录，完成一次首刷判卷后这里会自动归档'" />
      </div>

      <div v-if="total > pageSize" class="jl-pager">
        <NPagination v-model:page="page" :page-size="pageSize" :item-count="total" @update:page="load" />
      </div>
    </NSpin>

    <NDrawer v-model:show="showPreview" width="min(760px, calc(100vw - 90px))" placement="right">
      <NDrawerContent closable>
        <template #header>
          <div class="jl-dw-head">
            <span>判分详情 · {{ previewRow?.qid }}</span>
            <NTag v-if="previewRow" size="small" round :bordered="false" :type="verdict(previewRow).type">{{ verdict(previewRow).label }}</NTag>
          </div>
        </template>
        <template v-if="previewRow">
          <div class="jl-dw-score">
            <div class="jl-dw-num ks-num">{{ previewRow.score }}<span>/{{ previewRow.maxScore }}</span></div>
            <div class="jl-dw-rate">
              <div class="jl-dw-rate-track">
                <i :style="{ width: Math.round((Number(previewRow.score) || 0) * 100 / Math.max(1, Number(previewRow.maxScore) || 1)) + '%' }" />
              </div>
              <span class="muted-sm">本题得分率 {{ Math.round((Number(previewRow.score) || 0) * 100 / Math.max(1, Number(previewRow.maxScore) || 1)) }}%</span>
            </div>
          </div>
          <NDescriptions :column="2" size="small" bordered class="jl-dw-desc">
            <NDescriptionsItem label="判卷时间" :span="2">{{ String(previewRow.judgedAt).replace('T', ' ').slice(0, 19) }}</NDescriptionsItem>
            <NDescriptionsItem label="题目来源">{{ bookLabel(previewRow.bookName) }}</NDescriptionsItem>
            <NDescriptionsItem label="章节">{{ previewRow.chapterName || '未标注章节' }}</NDescriptionsItem>
            <NDescriptionsItem label="我的作答" :span="2">{{ previewRow.userAnswer || '（本题未留文本作答）' }}</NDescriptionsItem>
          </NDescriptions>
          <div class="jl-dw-note">
            <h4>判卷讲评</h4>
            <MarkdownView :text="previewRow.noteMd || '暂无讲评内容'" />
          </div>
          <div class="jl-dw-actions">
            <NButton type="primary" size="small" @click="detailId = previewRow.questionId; showDetail = true">打开完整题目与解析 →</NButton>
          </div>
        </template>
      </NDrawerContent>
    </NDrawer>
    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" />
  </div>
</template>

<style scoped>
.jl-wrap { max-width: 1320px; }
.jl-head-stat { display: flex; align-items: center; gap: 16px; padding: 10px 18px; border-radius: var(--radius-md); background: var(--paper-card); border: 1px solid var(--border-soft); box-shadow: var(--elev-1); }
.jl-hs-item { display: flex; flex-direction: column; gap: 2px; }
.jl-hs-item b { font-size: 18px; color: var(--ink-primary); }
.jl-hs-sep { width: 1px; height: 26px; background: var(--border-soft); }

.jl-toolbar { gap: 10px; }
.jl-tb-sep { width: 1px; height: 20px; background: var(--border-soft); }
.jl-tb-legend { display: flex; align-items: center; gap: 8px; }
.jl-lg { font-size: 11.5px; padding: 2px 9px; border-radius: var(--radius-pill); border: 1px solid; }
.jl-lg.ok { color: var(--st-right-text); background: var(--st-right-bg); border-color: var(--st-right-border); }
.jl-lg.part { color: var(--st-part-text); background: var(--st-part-bg); border-color: var(--st-part-border); }
.jl-lg.bad { color: var(--st-wrong-text); background: var(--st-wrong-bg); border-color: var(--st-wrong-border); }

.jl-list { display: flex; flex-direction: column; gap: 10px; }
.jl-card {
  position: relative; display: flex; align-items: flex-start; gap: 16px;
  padding: 14px 18px 14px 20px; cursor: pointer; overflow: hidden; outline: none;
}
.jl-card:focus-visible { box-shadow: 0 0 0 2px var(--brand-border), var(--elev-2); }
.jl-accent { position: absolute; left: 0; top: 0; bottom: 0; width: 3px; background: var(--ink-muted); }
.jl-card.is-ok .jl-accent { background: var(--st-right-text); }
.jl-card.is-part .jl-accent { background: var(--st-part-text); }
.jl-card.is-bad .jl-accent { background: var(--st-wrong-text); }
.jl-verdict { width: 86px; flex: none; display: flex; flex-direction: column; align-items: center; gap: 6px; }
.jl-score { font-size: 21px; font-weight: 700; color: var(--brand); font-family: var(--font-serif); line-height: 1.1; }
.jl-score span { font-size: 12px; font-weight: 400; color: var(--ink-muted); }
.jl-main { flex: 1; min-width: 0; }
.jl-line1 { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.jl-qid { font-size: 14px; color: var(--ink-primary); }
.ui-chip.is-plain { background: color-mix(in srgb, var(--ink-primary) 5%, transparent); color: var(--ink-secondary); border-color: var(--border-soft); }
.jl-chap { font-size: 12px; color: var(--ink-muted); max-width: 260px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.jl-time { font-size: 11.5px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }
.jl-prev { margin: 7px 0 0; font-size: 12.8px; line-height: 1.6; color: var(--ink-secondary); display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.jl-note { margin: 6px 0 0; font-size: 12px; color: var(--brand); background: var(--brand-soft); border-radius: var(--radius-xs); padding: 5px 10px; display: -webkit-box; -webkit-line-clamp: 1; -webkit-box-orient: vertical; overflow: hidden; }
.jl-arrow { align-self: center; color: var(--ink-muted); opacity: 0; transform: translateX(-4px); transition: opacity var(--dur-base) ease, transform var(--dur-base) var(--ease-out); }
.jl-card:hover .jl-arrow { opacity: 1; transform: none; }

.jl-pager { display: flex; justify-content: center; margin-top: 18px; }

.jl-dw-head { display: flex; align-items: center; gap: 10px; }
.jl-dw-score { display: flex; align-items: center; gap: 20px; padding: 14px 18px; border-radius: var(--radius-md); background: var(--brand-soft); margin-bottom: 16px; }
.jl-dw-num { font-size: 30px; font-weight: 700; color: var(--brand); font-family: var(--font-serif); }
.jl-dw-num span { font-size: 14px; color: var(--ink-muted); font-weight: 400; }
.jl-dw-rate { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 6px; }
.jl-dw-rate-track { height: 7px; border-radius: 4px; background: color-mix(in srgb, var(--ink-muted) 20%, transparent); overflow: hidden; }
.jl-dw-rate-track i { display: block; height: 100%; border-radius: 4px; background: var(--brand); animation: ks-grow-x 620ms var(--ease-out) both; transform-origin: left; }
.jl-dw-desc { margin-bottom: 6px; }
.jl-dw-note h4 { margin: 16px 0 8px; font-size: 14px; color: var(--ink-primary); }
.jl-dw-actions { margin-top: 16px; }

@media (max-width: 720px) {
  .jl-card { flex-wrap: wrap; }
  .jl-verdict { width: 100%; flex-direction: row; align-items: center; justify-content: space-between; }
  .jl-score { font-size: 18px; }
}
</style>
