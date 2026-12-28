<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { NButton, NInput, NSelect, NTag, NSpin, NPagination, NDrawer, NDrawerContent, NDescriptions, NDescriptionsItem } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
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
const filter = ref('all')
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
function bookLabel(b?: string) { return ({ ds: '数据结构', co: '组成原理', os: '操作系统', net: '计算机网络', 数学: '数学' } as any)[b || ''] || b || '—' }
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">判分记录档案</h1>
        <div class="page-subtitle">按判卷时间回溯每一次首刷判分结果、我的作答与思路断点（数据来自后端首刷档案表）</div>
      </div>
    </div>

    <div class="paper-card" style="padding:14px 18px; margin-bottom:14px; display:flex; gap:10px; flex-wrap:wrap; align-items:center">
      <NSelect v-model:value="scope" style="width:140px" size="small" :options="[{label:'全部科目',value:'all'},{label:'只看 408',value:SUBJECT_CS408},{label:'只看数学（二）',value:SUBJECT_MATH},{label:'只看数据库',value:SUBJECT_DB},{label:'只看英语（二）',value:SUBJECT_ENGLISH}]" />
      <NSelect v-model:value="filter" style="width:160px" size="small" :options="[{label:'全部判分记录',value:'all'},{label:'只看判对题',value:'right'},{label:'只看失分题',value:'wrong'},{label:'只看部分得分题',value:'part'}]" />
      <NSelect v-model:value="qType" style="width:140px" size="small" clearable placeholder="题型筛选（全部）" :options="[{label:'选择题',value:'choice'},{label:'填空题',value:'fill'},{label:'解答题',value:'essay'}]" />
      <NInput v-model:value="kw" size="small" clearable placeholder="搜题号 / 题干 / 章节，回车搜索" style="width:260px" @keyup.enter="page = 1; load()" />
      <NButton size="small" type="primary" secondary @click="page = 1; load()">查询</NButton>
      <span style="flex:1" />
      <span class="muted-sm">共 {{ total }} 条记录</span>
    </div>

    <NSpin :show="loading">
      <div class="jlog-list">
        <div v-for="r in rows" :key="r.questionId" class="paper-card jlog-card" @click="openRow(r)">
          <div class="jl-left">
            <NTag size="small" round :bordered="false" :type="r.isOk ? 'success' : 'error'">{{ r.isOk ? '判对' : (Number(r.score) > 0 ? '部分得分' : '失分') }}</NTag>
            <div class="jl-score">{{ r.score }} <span>/ {{ r.maxScore }}</span></div>
          </div>
          <div class="jl-main">
            <div class="jl-line1">
              <b>{{ r.qid }}</b>
              <NTag size="tiny" :bordered="false">{{ bookLabel(r.bookName) }}</NTag>
              <NTag size="tiny" type="info" :bordered="false">{{ ({ choice: '选择', fill: '填空', essay: '解答' } as any)[r.qType] || r.qType || '题' }}</NTag>
              <span v-if="r.chapterName" class="muted-sm">{{ r.chapterName }}</span>
              <span style="flex:1" />
              <span class="muted-sm">{{ String(r.judgedAt || '').slice(0, 19).replace('T', ' ') }}</span>
            </div>
            <div class="jl-prev">{{ String(r.preview || '').replace(/<[^>]+>|\$/g, '').slice(0, 110) }}</div>
            <div v-if="r.noteMd" class="jl-note">{{ r.noteMd.replace(/\n+/g, ' ').slice(0, 130) }}</div>
          </div>
        </div>
        <div v-if="!rows.length && !loading" class="paper-card" style="padding:40px"><AppEmpty description="暂无符合条件的判分记录" /></div>
      </div>

      <div style="display:flex; justify-content:center; margin-top:18px">
        <NPagination v-model:page="page" :page-size="pageSize" :item-count="total" @update:page="load" />
      </div>
    </NSpin>

    <NDrawer v-model:show="showPreview" width="min(720px, calc(100vw - 90px))" placement="right">
      <NDrawerContent closable>
        <template #header>判分详情 · {{ previewRow?.qid }}</template>
        <template v-if="previewRow">
          <NDescriptions :column="2" size="small" bordered>
            <NDescriptionsItem label="判分得分">{{ previewRow.score }} / {{ previewRow.maxScore }}</NDescriptionsItem>
            <NDescriptionsItem label="判定结果">{{ previewRow.isOk ? '正确' : '未满分/失分' }}</NDescriptionsItem>
            <NDescriptionsItem label="判卷时间" :span="2">{{ String(previewRow.judgedAt).replace('T', ' ') }}</NDescriptionsItem>
            <NDescriptionsItem label="我的作答" :span="2">{{ previewRow.userAnswer || '（未留文本作答）' }}</NDescriptionsItem>
          </NDescriptions>
          <div style="margin-top:16px"><h4>判卷讲评</h4><MarkdownView :text="previewRow.noteMd || '无'" /></div>
          <div style="margin-top:12px"><NButton type="primary" size="small" @click="detailId = previewRow.questionId; showDetail = true">打开完整题目与解析 →</NButton></div>
        </template>
      </NDrawerContent>
    </NDrawer>
    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" />
  </div>
</template>

<style scoped>
.jlog-list { display: flex; flex-direction: column; gap: 10px; }
.jlog-card { padding: 13px 18px; display: flex; gap: 16px; cursor: pointer; align-items: flex-start; }
.jlog-card:hover { background: var(--paper-card-hover); }
.jl-left { width: 90px; flex-shrink: 0; text-align: center; }
.jl-score { font-size: 20px; font-weight: 700; color: var(--brand); font-family: var(--font-serif); margin-top: 6px; }
.jl-score span { font-size: 12px; color: var(--ink-muted); font-weight: 400; }
.jl-main { flex: 1; min-width: 0; }
.jl-line1 { display: flex; align-items: center; gap: 8px; font-size: 14px; color: var(--ink-primary); }
.jl-prev { font-size: 12.5px; color: var(--ink-secondary); margin-top: 6px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.jl-note { font-size: 12px; color: var(--brand); margin-top: 5px; background: var(--brand-soft); padding: 5px 9px; border-radius: 6px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
</style>
