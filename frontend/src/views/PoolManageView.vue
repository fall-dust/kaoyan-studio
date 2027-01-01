<script setup lang="ts">
import { computed, h, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { DataTableColumns } from 'naive-ui'
import {
  NButton, NCard, NDataTable, NEmpty, NInput, NSelect, NSpace, NTag,
  NTooltip, useDialog, useMessage,
} from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import SubjectLabel from '@/components/SubjectLabel.vue'
import { poolApi, questionApi } from '@/api'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import { useSpaceParam } from '@/utils/spaceEnv'
import { SUBJECT_CODE_OPTIONS, SUBJECT_MATH, SUBJECT_SCOPE_VALUES, normalizeSubjectCode, subjectLabel } from '@/utils/subjectScope'

const route = useRoute()
const router = useRouter()
const message = useMessage()
const dialog = useDialog()

const scopeParam = useSpaceParam('scope', '')
function initSubject(): string {
  const code = normalizeSubjectCode(String(route.query.scope || scopeParam.value || ''))
  if (SUBJECT_SCOPE_VALUES.includes(code)) return code
  // 未带 scope 时默认错题池科目为数学（二）
  return SUBJECT_SCOPE_VALUES.includes(SUBJECT_MATH) ? SUBJECT_MATH : (SUBJECT_SCOPE_VALUES[0] || SUBJECT_MATH)
}
const activeSubject = ref<string>(initSubject())

const summaryAll = ref<any | null>(null)
const summaryScope = ref<any | null>(null)
const summaryLoading = ref(false)

const statusFilter = ref<'IN' | 'OUT' | 'ALL'>('IN')
const statusFilterItems = [
  { value: 'IN' as const, label: '在池中' },
  { value: 'OUT' as const, label: '手动移出' },
  { value: 'ALL' as const, label: '全部（含已移出）' },
]
const stateFilter = ref<string>('')
const kw = ref('')
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const list = ref<any[]>([])
const loadingList = ref(false)

const detailShow = ref(false)
const detailQid = ref<number | null>(null)
const busyMap = reactive<Record<number, boolean>>({})

const stateOptions = [
  { label: '全部四态', value: '' },
  { label: '未复现', value: 'UNSEEN' },
  { label: '对', value: 'OK' },
  { label: '错', value: 'WRONG' },
  { label: '跳过', value: 'SKIP' },
]
function stateTag(state: string) {
  const s = String(state || 'UNSEEN').toUpperCase()
  if (s === 'OK') return { text: '对', color: { color: 'var(--st-right-bg)', textColor: 'var(--st-right-text)', borderColor: 'var(--st-right-border)' } }
  if (s === 'WRONG') return { text: '错', color: { color: 'var(--st-wrong-bg)', textColor: 'var(--st-wrong-text)', borderColor: 'var(--st-wrong-border)' } }
  if (s === 'SKIP') return { text: '跳过', color: { color: 'var(--st-part-bg)', textColor: 'var(--st-part-text)', borderColor: 'var(--st-part-border)' } }
  return { text: '未复现', color: { color: 'var(--paper-bg-soft)', textColor: 'var(--ink-secondary)', borderColor: 'var(--border-soft)' } }
}
const BRAND_TAG_C = { color: 'var(--brand-soft)', textColor: 'var(--brand)', borderColor: 'var(--brand-border)' }
const POOL_TAG_C = { color: 'var(--st-wrong-bg)', textColor: 'var(--st-wrong-text)', borderColor: 'var(--st-wrong-border)' }
const OUT_TAG_C = { color: 'var(--st-part-bg)', textColor: 'var(--st-part-text)', borderColor: 'var(--st-part-border)' }
const NEUTRAL_TAG_C = { color: 'var(--paper-bg-soft)', textColor: 'var(--ink-secondary)', borderColor: 'var(--border-soft)' }
function qTypeLabel(qt: string) {
  const s = String(qt || '').toLowerCase()
  if (s === 'choice' || s === 'single') return '单选'
  if (s === 'multi') return '多选'
  if (s === 'fill') return '填空'
  return qt || '主观'
}
function subjCount(code: string): number {
  const row = (summaryAll.value?.bySubject || []).find((x: any) => x.subjectCode === code)
  return row ? Number(row.inPool || 0) : 0
}

async function loadSummary() {
  summaryLoading.value = true
  try {
    const [all, scoped] = await Promise.all([poolApi.summary(), poolApi.summary(activeSubject.value)])
    summaryAll.value = all
    summaryScope.value = scoped
  } catch { /* 列表仍可加载 */ } finally { summaryLoading.value = false }
}
async function loadList() {
  loadingList.value = true
  try {
    const res = await poolApi.items({
      scope: activeSubject.value,
      status: statusFilter.value,
      state: stateFilter.value || undefined,
      kw: kw.value.trim() || undefined,
      page: page.value,
      size: pageSize.value,
    })
    list.value = res?.list || []
    total.value = Number(res?.total || 0)
  } catch (e: any) { message.error(e?.message || '加载错题池列表失败') } finally { loadingList.value = false }
}
let kwTimer: ReturnType<typeof setTimeout> | null = null
function reloadFromFirstPage() { page.value = 1; void loadList() }

watch(activeSubject, () => { page.value = 1; stateFilter.value = ''; void loadSummary(); void loadList() })
watch([statusFilter, stateFilter], reloadFromFirstPage)
watch(kw, () => { if (kwTimer) clearTimeout(kwTimer); kwTimer = setTimeout(reloadFromFirstPage, 350) })

// 外部（错题复现 Tab）携带 scope 跳入管理 Tab 时同步当前科目
watch(() => route.query.scope, (v) => {
  if (!v) return
  const code = normalizeSubjectCode(String(v))
  if (code && code !== activeSubject.value) activeSubject.value = code
})

function goDrill() {
  const q: Record<string, any> = { scope: activeSubject.value }
  if (route.query.space) q.space = route.query.space
  router.push({ path: '/drill', query: q })
}

async function changePool(row: any, action: 'in' | 'out' | 'restore') {
  const qid = Number(row.id || row.questionId)
  if (action === 'out') {
    const ok = await new Promise<boolean>((resolve) => {
      dialog.warning({
        title: '将该题手动移出错题池？',
        content: '移出后该题不再进入错题复现队列；后续首刷或复现再次答错也不会自动拉回（可随时在这里一键放回）。',
        positiveText: '确认移出', negativeText: '取消',
        onPositiveClick: () => resolve(true),
        onNegativeClick: () => resolve(false),
        onClose: () => resolve(false),
      })
    })
    if (!ok) return
  }
  busyMap[qid] = true
  try {
    await questionApi.pool(qid, action)
    message.success(action === 'out' ? '已移出错题池' : '已放回错题池')
    await Promise.all([loadSummary(), loadList()])
  } catch (e: any) { message.error(e?.message || '操作失败') } finally { busyMap[qid] = false }
}

function openDetail(id: number) {
  detailQid.value = Number(id)
  detailShow.value = true
}
function onDetailChanged() { void Promise.all([loadSummary(), loadList()]) }

const columns = computed<DataTableColumns<any>>(() => [
  {
    title: '题目（点击打开档案维护标签/章节/备注）',
    key: 'qid',
    minWidth: 280,
    render: (row) => h('div', { style: 'cursor:pointer', onClick: () => openDetail(Number(row.id || row.questionId)) }, [
      h('div', { style: 'display:flex;align-items:center;gap:6px;flex-wrap:wrap;margin-bottom:4px' }, [
        h(NTag, { size: 'small', bordered: true, color: BRAND_TAG_C }, { default: () => row.qid || ('#' + row.id) }),
        h(NTag, { size: 'small', bordered: true, color: NEUTRAL_TAG_C }, { default: () => qTypeLabel(row.qType) }),
        row.maxScore != null ? h('span', { style: 'font-size:12px;color:var(--ink-secondary)' }, `${row.maxScore}分`) : null,
      ]),
      h('div', { style: 'font-size:13px;color:var(--ink-primary);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:440px' }, row.stemBrief || '（无题干摘要）'),
    ]),
  },
  { title: '章节', key: 'chapterName', width: 170, render: (row) => h('span', { style: 'font-size:12px;color:var(--ink-secondary)' }, row.chapterName || '—') },
  {
    title: '最近四态', key: 'drillState', width: 96,
    render: (row) => { const m = stateTag(row.drillState); return h(NTag, { size: 'small', bordered: true, color: m.color }, { default: () => m.text }) },
  },
  {
    title: '池状态', key: 'inPool', width: 110,
    render: (row) => row.inPool
      ? h(NTag, { size: 'small', bordered: true, color: POOL_TAG_C }, { default: () => '在池中' })
      : h(NTooltip, null, {
          trigger: () => h(NTag, { size: 'small', bordered: true, color: OUT_TAG_C }, { default: () => '手动移出' }),
          default: () => '后续答错不会自动拉回，可一键放回',
        }),
  },
  {
    title: '累计错次 / 最近错误', key: 'wrongCount', width: 150,
    render: (row) => h('div', { style: 'font-size:12px;color:var(--ink-secondary);line-height:1.5' }, [
      h('div', `错 ${row.wrongCount ?? 0} 次`),
      h('div', { style: 'color:var(--ink-muted)' }, String(row.lastWrongAt || '').replace('T', ' ').slice(0, 10) || '—'),
    ]),
  },
  {
    title: '操作', key: 'ops', width: 210, fixed: 'right',
    render: (row) => {
      const qid = Number(row.id || row.questionId)
      return h(NSpace, { size: 'small' }, {
        default: () => [
          h(NButton, { size: 'small', secondary: true, onClick: () => openDetail(qid) }, { default: () => '标签/备注' }),
          row.inPool
            ? h(NButton, { size: 'small', quaternary: true, type: 'error', loading: !!busyMap[qid], onClick: () => changePool(row, 'out') }, { default: () => '移出池' })
            : h(NButton, { size: 'small', type: 'primary', secondary: true, loading: !!busyMap[qid], onClick: () => changePool(row, 'restore') }, { default: () => '一键放回' }),
        ],
      })
    },
  },
])

const fourStateOfSubject = computed(() => {
  // summaryScope 是按 activeSubject 过滤后的汇总（PoolService 汇总池内四态）
  const fs = summaryScope.value?.fourState || {}
  return { UNSEEN: Number(fs.UNSEEN || 0), OK: Number(fs.OK || 0), WRONG: Number(fs.WRONG || 0), SKIP: Number(fs.SKIP || 0) }
})
const inPoolScoped = computed(() => {
  const row = (summaryAll.value?.bySubject || []).find((x: any) => x.subjectCode === activeSubject.value)
  return row ? Number(row.inPool || 0) : Number(summaryScope.value?.inPool || 0)
})
const manualOutScoped = computed(() => {
  const row = (summaryAll.value?.bySubject || []).find((x: any) => x.subjectCode === activeSubject.value)
  return row ? Number(row.manualOut || 0) : Number(summaryScope.value?.manualOut || 0)
})

onMounted(() => { void loadSummary(); void loadList() })
</script>

<template>
  <div class="pm-page">
    <NCard class="pm-head" :bordered="true">
      <div class="pm-top">
        <div>
          <h2 class="pm-h2">错题池管理</h2>
          <p class="pm-sub">每道题的池状态、标签、章节与备注都持久化在题目自身；错题池管理按科目查看与维护，复现时严格不跨科混刷。</p>
        </div>
        <NSpace size="small" align="center">
          <NButton secondary @click="() => { void loadSummary(); void loadList() }">刷新</NButton>
          <NButton type="primary" @click="goDrill">开始本科目复现（{{ subjectLabel(activeSubject) }}）→</NButton>
        </NSpace>
      </div>

      <div class="pm-subj-tabs">
        <button
          v-for="opt in SUBJECT_CODE_OPTIONS" :key="opt.value" type="button"
          class="pm-subj-tab" :class="{ active: activeSubject === opt.value }" @click="activeSubject = opt.value"
        >
          <SubjectLabel :code="opt.value" size="small" />
          <span class="pm-subj-badge">{{ subjCount(opt.value) }}</span>
        </button>
      </div>

      <div class="pm-kpis">
        <div class="pm-kpi"><div class="pm-kpi-n">{{ inPoolScoped }}</div><div class="pm-kpi-l">在池题目</div></div>
        <div class="pm-kpi"><div class="pm-kpi-n c-warn">{{ manualOutScoped }}</div><div class="pm-kpi-l">手动移出（不自动拉回）</div></div>
        <div class="pm-kpi"><div class="pm-kpi-n">{{ fourStateOfSubject.UNSEEN }}</div><div class="pm-kpi-l">池内最近结果·未复现</div></div>
        <div class="pm-kpi"><div class="pm-kpi-n c-ok">{{ fourStateOfSubject.OK }}</div><div class="pm-kpi-l">池内最近结果·对</div></div>
        <div class="pm-kpi"><div class="pm-kpi-n c-bad">{{ fourStateOfSubject.WRONG }}</div><div class="pm-kpi-l">池内最近结果·错</div></div>
        <div class="pm-kpi"><div class="pm-kpi-n c-warn">{{ fourStateOfSubject.SKIP }}</div><div class="pm-kpi-l">池内最近结果·跳过</div></div>
      </div>
    </NCard>

    <NCard>
      <div class="pm-filter-bar">
        <NSpace size="small" align="center" :wrap="true">
          <SegmentedSlider v-model="statusFilter" :items="statusFilterItems" />
          <NSelect v-model:value="stateFilter" :options="stateOptions" size="small" style="width:140px" />
          <NInput v-model:value="kw" size="small" clearable placeholder="搜索题号 / 题干 / 章节" style="width:240px" />
          <span class="pm-sub">共 {{ total }} 题</span>
        </NSpace>
        <NTag v-if="statusFilter === 'OUT'" size="small" type="warning" :bordered="false">手动移出的题目后续答错不会自动拉回</NTag>
      </div>

      <NDataTable
        :columns="columns" :data="list" :loading="loadingList" :row-key="(r: any) => r.id || r.questionId"
        :pagination="{
          page, pageSize, itemCount: total, showSizePicker: true, pageSizes: [10, 20, 50, 100],
          prefix: ({ itemCount }: any) => `共 ${itemCount} 条`,
          onUpdatePage: (p: number) => { page = p; void loadList() },
          onUpdatePageSize: (s: number) => { pageSize = s; page = 1; void loadList() },
        }"
        :scroll-x="1050" striped size="small"
      />
      <div v-if="!loadingList && !list.length" style="padding:24px 0"><NEmpty description="该筛选条件下没有错题池题目" /></div>
    </NCard>

    <QuestionDetailDrawer v-model:show="detailShow" :question-id="detailQid" @changed="onDetailChanged" />
  </div>
</template>

<style scoped>
.pm-page { display: flex; flex-direction: column; gap: 14px; }
.pm-head { border-radius: 12px; }
.pm-top { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; }
.pm-h2 { margin: 0 0 6px; font-size: 20px; }
.pm-sub { font-size: 12.5px; color: var(--ink-secondary); margin: 0; }
.pm-subj-tabs { display: flex; gap: 8px; flex-wrap: wrap; margin-top: 14px; }
.pm-subj-tab {
  border: 1px solid var(--border-soft); background: var(--paper-bg-soft); border-radius: 20px; padding: 6px 14px; cursor: pointer;
  font-size: 13px; display: flex; align-items: center; gap: 8px; color: var(--ink-primary);
}
.pm-subj-tab:hover { border-color: var(--brand-border); }
.pm-subj-tab.active { background: var(--brand-soft); color: var(--brand); border-color: var(--brand); font-weight: 600; }
.pm-subj-badge { font-size: 11px; padding: 0 6px; border-radius: 10px; background: rgba(127,127,127,.14); }
.pm-subj-tab.active .pm-subj-badge { background: var(--brand-soft); }
.pm-kpis { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 10px; margin-top: 14px; }
.pm-kpi { background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: 10px; padding: 10px 12px; }
.pm-kpi-n { font-size: 22px; font-weight: 700; color: var(--ink-primary); }
.pm-kpi-l { font-size: 12px; color: var(--ink-secondary); margin-top: 2px; }
.pm-kpi-n.c-ok { color: var(--st-right-text); }
.pm-kpi-n.c-bad { color: var(--st-wrong-text); }
.pm-kpi-n.c-warn { color: var(--st-part-text); }
.pm-filter-bar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 12px; }
</style>



