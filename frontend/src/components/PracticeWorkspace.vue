<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { NButton, NTag, NSpace, NRadioGroup, NRadioButton, NSpin, NEmpty, NCard, NAlert, NSelect, NInput, useMessage } from 'naive-ui'
import { viewApi, bankApi, studyApi } from '@/api'
import type { QuestionItem } from '@/types'
import PracticeQuestionItem from './PracticeQuestionItem.vue'
import AppIcon from './AppIcon.vue'
import { useDanger, refreshTick } from '@/composables/useDanger'

const props = defineProps<{
  view?: any | null
  bank?: any | null
  heading: string
  scope?: string | null
}>()

const message = useMessage()
const { plainConfirm } = useDanger()

const loading = ref(false)
const questions = ref<QuestionItem[]>([])
const mode = ref<'study' | 'drill'>('study')
const displayMode = ref<'single' | 'list'>('single')
const currentIndex = ref(0)
const filterStatus = ref<'ALL' | 'UNSEEN' | 'OK' | 'WRONG' | 'SKIP'>('ALL')
const qTypeFilter = ref<string | null>(null)
const kwSearch = ref('')
watch([qTypeFilter, kwSearch], () => { currentIndex.value = 0 })
const roundNo = ref(1)
const paperId = computed(() => props.view?.paperId || null)

const counts = computed(() => {
  const c = { UNSEEN: 0, OK: 0, WRONG: 0, SKIP: 0 }
  for (const q of questions.value) {
    const s = q.drillStatus || 'UNSEEN'
    if (s in c) (c as any)[s]++
    else c.UNSEEN++
  }
  return c
})

const firstUnseenIndex = computed(() => questions.value.findIndex(q => !q.drillStatus || q.drillStatus === 'UNSEEN'))

const displaySource = computed(() => {
  let list = questions.value
  if (mode.value === 'drill' && filterStatus.value !== 'ALL') {
    list = list.filter(q => (q.drillStatus || 'UNSEEN') === filterStatus.value)
  }
  if (qTypeFilter.value) list = list.filter(q => String((q as any).qType || '') === qTypeFilter.value)
  const k = kwSearch.value.trim().toLowerCase()
  if (k) {
    list = list.filter(q =>
      String(q.qid || '').toLowerCase().includes(k)
      || String((q as any).stemMd || '').toLowerCase().includes(k)
      || String((q as any).chapterName || '').toLowerCase().includes(k))
  }
  return list
})

const visibleQuestions = computed(() => {
  const list = displaySource.value
  if (displayMode.value === 'single') {
    const target = list[currentIndex.value] || list[0]
    return target ? [target] : []
  }
  return list
})

onMounted(() => {
  mode.value = props.bank ? 'drill' : 'study'
  loadQuestions()
})
watch(() => [props.view?.id, props.bank?.id, props.scope] as const, () => {
  currentIndex.value = 0
  loadQuestions()
})
watch(refreshTick, () => loadQuestions())

function matchSubjectScope(q: any, scope?: string | null): boolean {
  if (!scope || scope === 'all') return true
  const qid = String(q.qid || '')
  const isMath = q.bookName === '数学' || qid.startsWith('M-') || qid.startsWith('math-') || Number(q.subsystemId) === 4
  return scope === 'math' ? isMath : !isMath
}

async function loadQuestions() {
  loading.value = true
  try {
    let list: QuestionItem[] = []
    if (props.view?.id) {
      list = await viewApi.questions(props.view.id) || []
    } else if (props.bank?.id) {
      list = await bankApi.questions(props.bank.id) || []
    }
    questions.value = list.filter(q => matchSubjectScope(q, props.scope))
  } finally {
    loading.value = false
  }
}

function selectQ(i: number) {
  currentIndex.value = i
  displayMode.value = 'single'
}

function jumpToQuestion(idx: number) {
  const q = questions.value[idx]
  if (!q) return
  filterStatus.value = 'ALL'
  currentIndex.value = idx
  displayMode.value = 'single'
  nextTick(() => {
    document.getElementById(`pq-${q.id}`)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
  })
}

function goFirstUnseen() {
  if (firstUnseenIndex.value === -1) { message.success('所有题目本轮均已处理完毕！'); return }
  jumpToQuestion(firstUnseenIndex.value)
}

async function finishRound() {
  const unfinished = questions.value.filter(q => !q.drillStatus || q.drillStatus === 'UNSEEN')
  if (unfinished.length) {
    message.warning(`还有 ${unfinished.length} 道题未判过也未标跳过，本轮暂不能收口。已为你定位到第一道未收口题。`)
    const idx = questions.value.findIndex(q => q.id === unfinished[0].id)
    jumpToQuestion(idx)
    return
  }
  if (props.view?.id) {
    await studyApi.saveProgress({ viewId: props.view.id, queue: questions.value.map(q => q.id), currentQid: null, roundNo: roundNo.value, finished: true })
  }
  message.success(`第 ${roundNo.value} 轮复现已全部收口！共判对 ${counts.value.OK} 题、判错 ${counts.value.WRONG} 题、跳过 ${counts.value.SKIP} 题。`)
}

async function startNewRound() {
  plainConfirm('开启新一轮复现？', '开启后当前列表内题目的本轮复现状态将重置为「未复现」，但所有历史作答与复核记录完整保留，且绝不修改首刷档案。', async () => {
    if (props.view?.id) {
      await studyApi.resetView(props.view.id, 'all')
    } else {
      // 题库直接复现模式：按当前已按科目过滤的题目列表分块重置复现四态
      const ids = questions.value.map(q => q.id)
      for (let i = 0; i < ids.length; i += 20) {
        await Promise.all(ids.slice(i, i + 20).map(qid => studyApi.resetState(qid, null as any)))
      }
    }
    roundNo.value += 1
    currentIndex.value = 0
    filterStatus.value = 'ALL'
    await loadQuestions()
    message.success('已开启新一轮复现（历史记录已保留）')
  }, '开启新一轮')
}

async function generateFullPdf() {
  const res = await studyApi.generateReport({
    viewId: props.view?.id || undefined,
    questionIds: questions.value.map(q => q.id),
    paperId: paperId.value || undefined,
  })
  if (res?.url) window.open(res.url, '_blank')
}
</script>

<template>
  <div>
    <div class="ws-head paper-card">
      <div class="ws-head-row">
        <div>
          <div class="ws-title">{{ heading }}</div>
          <div class="muted" style="font-size:12.5px; margin-top:4px">
            {{ view ? `视图主键 ID：${view.id}` : `题库直接复现（全局错题库或任意题库）` }} · 共 {{ questions.length }} 道题
          </div>
        </div>
        <NSpace>
          <NRadioGroup v-model:value="mode" size="small">
            <NRadioButton value="study">整卷研习判卷</NRadioButton>
            <NRadioButton value="drill">错题复现</NRadioButton>
          </NRadioGroup>
          <NButton size="small" secondary @click="generateFullPdf">
            <template #icon><AppIcon name="FileDown" :size="14" /></template>PDF 报告
          </NButton>
        </NSpace>
      </div>

      <!-- 四态统计 -->
      <div class="stat-pills">
        <div class="stat-pill" :class="{ on: mode === 'drill' && filterStatus === 'ALL' }" @click="mode = 'drill'; filterStatus = 'ALL'">
          <span>全部</span><strong>{{ questions.length }}</strong>
        </div>
        <div class="stat-pill st-unseen" :class="{ on: mode === 'drill' && filterStatus === 'UNSEEN' }" @click="mode = 'drill'; filterStatus = 'UNSEEN'">
          <span>未复现</span><strong>{{ counts.UNSEEN }}</strong>
        </div>
        <div class="stat-pill st-ok" :class="{ on: mode === 'drill' && filterStatus === 'OK' }" @click="mode = 'drill'; filterStatus = 'OK'">
          <span>对</span><strong>{{ counts.OK }}</strong>
        </div>
        <div class="stat-pill st-err" :class="{ on: mode === 'drill' && filterStatus === 'WRONG' }" @click="mode = 'drill'; filterStatus = 'WRONG'">
          <span>错</span><strong>{{ counts.WRONG }}</strong>
        </div>
        <div class="stat-pill st-skip" :class="{ on: mode === 'drill' && filterStatus === 'SKIP' }" @click="mode = 'drill'; filterStatus = 'SKIP'">
          <span>跳过</span><strong>{{ counts.SKIP }}</strong>
        </div>
        <div style="flex:1" />
        <NSpace size="small">
          <NButton v-if="mode === 'drill'" size="tiny" secondary type="primary" @click="goFirstUnseen">定位第一道未复现题</NButton>
          <NButton v-if="mode === 'drill'" size="tiny" secondary type="success" @click="finishRound">结束本轮（收口检查）</NButton>
          <NButton v-if="mode === 'drill'" size="tiny" quaternary @click="startNewRound">开启新一轮</NButton>
          <NButton size="tiny" tertiary :type="displayMode === 'single' ? 'primary' : 'default'" @click="displayMode = displayMode === 'single' ? 'list' : 'single'">
            {{ displayMode === 'single' ? '单题模式' : '列表模式' }}
          </NButton>
        </NSpace>
      </div>

      <!-- 补充筛选维度：题型、题号/年份数字/关键词（不引入派生年份属性，直接检索原题 qid 与题干） -->
      <div style="display:flex; gap:10px; flex-wrap:wrap; align-items:center; margin:4px 0 12px">
        <NSelect v-model:value="qTypeFilter" size="small" clearable placeholder="题型筛选（全部题型）" style="width:180px" :options="[{label:'选择题',value:'choice'},{label:'填空题',value:'fill'},{label:'解答题',value:'essay'}]" />
        <NInput v-model:value="kwSearch" size="small" clearable placeholder="搜题号 / 题干关键词 / 章节考点" style="width:280px" />
        <span class="muted-sm">当前筛选出 {{ displaySource.length }} / {{ questions.length }} 题</span>
        <NButton v-if="qTypeFilter || kwSearch" size="tiny" quaternary @click="qTypeFilter = null; kwSearch = ''">清除筛选</NButton>
      </div>

      <!-- 答题卡导航网格 -->
      <div class="nav-grid">
        <div
          v-for="(q, i) in displaySource"
          :key="q.id"
          class="nav-cell"
          :class="[
            mode === 'drill'
              ? (q.drillStatus === 'OK' ? 'c-ok' : q.drillStatus === 'WRONG' ? 'c-err' : q.drillStatus === 'SKIP' ? 'c-skip' : 'c-unseen')
              : (q.first?.graded ? (q.first.isOk ? 'c-ok' : 'c-err') : 'c-unseen'),
            { active: displayMode === 'single' && displaySource[currentIndex]?.id === q.id }
          ]"
          :title="`${q.qid} ${q.qType}`"
          @click="selectQ(i)"
        >{{ questions.indexOf(q) + 1 }}</div>
      </div>
    </div>

    <NSpin :show="loading">
      <div v-if="visibleQuestions.length" class="pq-list">
        <div v-for="q in visibleQuestions" :key="q.id" :id="`pq-${q.id}`">
          <PracticeQuestionItem :question="q" :mode="mode" :view-id="view?.id || null" :view-key="view?.viewKey || null" :paper-id="paperId" @updated="loadQuestions" />
        </div>
        <div v-if="displayMode === 'single'" style="display:flex; justify-content:space-between; margin-top:12px">
          <NButton size="small" :disabled="currentIndex <= 0" @click="currentIndex--">← 上一题</NButton>
          <span class="muted-sm" style="align-self:center">第 {{ Math.min(currentIndex + 1, displaySource.length) }} / {{ displaySource.length }} 题</span>
          <NButton size="small" :disabled="currentIndex >= displaySource.length - 1" @click="currentIndex++">下一题 →</NButton>
        </div>
      </div>
      <NEmpty v-else description="当前筛选条件下暂无题目" style="padding:40px 0" />
    </NSpin>
  </div>
</template>

<style scoped>
.ws-head { padding: 16px 20px; margin-bottom: 16px; }
.ws-head-row { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; }
.ws-title { font-family: var(--font-serif); font-size: 21px; font-weight: 700; color: var(--ink-primary); }
.stat-pills { display: flex; align-items: center; gap: 8px; margin-top: 14px; flex-wrap: wrap; }
.stat-pill { display: flex; align-items: center; gap: 8px; padding: 4px 12px; border-radius: 999px; border: 1px solid var(--border-soft); font-size: 12px; cursor: pointer; background: var(--paper-bg-soft); }
.stat-pill.on { outline: 2px solid var(--brand-border); background: var(--paper-card); }
.stat-pill strong { font-size: 14px; }
.st-ok strong { color: #2c8a6b; }
.st-err strong { color: #c44332; }
.st-skip strong { color: #c98a2b; }
.st-unseen strong { color: var(--ink-secondary); }

.nav-grid { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 14px; max-height: 130px; overflow-y: auto; }
.nav-cell { width: 32px; height: 30px; border-radius: 7px; font-size: 12px; display: flex; align-items: center; justify-content: center; cursor: pointer; font-weight: 600; border: 1px solid transparent; transition: transform .12s; }
.nav-cell:hover { transform: scale(1.08); }
.nav-cell.active { box-shadow: 0 0 0 2px var(--brand); }
.c-ok { background: rgba(44, 138, 107, 0.16); color: #26735a; }
.c-err { background: rgba(196, 67, 50, 0.15); color: #b53b2b; }
.c-skip { background: rgba(201, 138, 43, 0.18); color: #9e6b1a; }
.c-unseen { background: var(--paper-bg-soft); color: var(--ink-secondary); }

.pq-list { display: flex; flex-direction: column; gap: 14px; }
</style>
