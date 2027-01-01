<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { NButton, NEmpty, NModal, NProgress, NSpin, NTag, useMessage } from 'naive-ui'
import { aiRunV2Api, learningV2Api } from '@/api'
import type { AiRunDetail, MasteryItem, StudyPlanDetail, StudyPlanSummary } from '@/api'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import SubjectLabel from '@/components/SubjectLabel.vue'

/**
 * 学习闭环面板（切片 4，方案 10.2）：
 * 程序诊断展示真实掌握度与可回链证据（证据不足标「不确定」）；计划先预演推荐理由与证据，
 * 用户确认（argsHash 冻结参数）后才经 study.plan.activate 生效；支持周期复评 delta 与完成状态标记。
 */
const message = useMessage()

const loading = ref(false)
const acting = ref(false)
const states = ref<MasteryItem[]>([])
const plans = ref<StudyPlanSummary[]>([])
const selectedPlan = ref<StudyPlanDetail | null>(null)
const reviewedAt = ref('')
const aiDiagnosedNote = ref('')
const expandedKp = ref<Set<string>>(new Set())

const activeRun = ref<AiRunDetail | null>(null)
const runTimer = ref<ReturnType<typeof setTimeout> | null>(null)
const confirmModal = ref(false)

const detailId = ref<number | null>(null)
const showQuestion = ref(false)

const weakCount = computed(() => states.value.filter(s => s.status === 'WEAK').length)
const insufficientCount = computed(() => states.value.filter(s => s.status === 'INSUFFICIENT').length)

const recommendStep = computed(() => activeRun.value?.steps.find(s => s.key === 'recommend') || null)
const previewData = computed<Record<string, any>>(() => {
  const out = recommendStep.value?.output
  return out && typeof out === 'object' ? out : {}
})
const previewItems = computed<any[]>(() => Array.isArray(previewData.value.items) ? previewData.value.items : [])
const writeStep = computed(() => activeRun.value?.steps.find(s => s.capabilityKey === 'study.plan.activate' || s.key === 'save') || null)
const canConfirmPlan = computed(() => activeRun.value?.state === 'WAITING_CONFIRM' && !!writeStep.value?.argsHash)
const runInFlight = computed(() => {
  const st = activeRun.value?.state
  return !!st && !['SUCCESS', 'FAILED', 'PARTIAL', 'CANCELLED', 'EXPIRED'].includes(st) && st !== 'WAITING_CONFIRM'
})

function tagType(status: string): 'error' | 'warning' | 'success' | 'default' {
  if (status === 'WEAK') return 'error'
  if (status === 'STEADY') return 'warning'
  if (status === 'MASTERED') return 'success'
  return 'default'
}

function masteryText(s: MasteryItem) {
  if (s.status === 'INSUFFICIENT' || s.masteryScore == null) return '不确定（证据不足）'
  return `${s.masteryScore} 分`
}

function deltaText(s: MasteryItem) {
  if (s.delta == null) return ''
  const n = Number(s.delta)
  return `${n >= 0 ? '+' : ''}${n} 分`
}

function toggleEvidence(kpKey: string) {
  const next = new Set(expandedKp.value)
  if (next.has(kpKey)) next.delete(kpKey)
  else next.add(kpKey)
  expandedKp.value = next
}

function openQuestion(qid: number) {
  detailId.value = qid
  showQuestion.value = true
}

async function loadAll() {
  loading.value = true
  try {
    const [m, p] = await Promise.all([learningV2Api.mastery(), learningV2Api.plans()])
    states.value = m.items || []
    plans.value = p.items || []
    if (selectedPlan.value) {
      const still = plans.value.find(x => x.id === selectedPlan.value!.id)
      if (still) await openPlan(still.id)
    }
  } catch (e: any) {
    message.error(e?.message || '加载学习诊断失败')
  } finally {
    loading.value = false
  }
}

async function recompute() {
  acting.value = true
  try {
    const r = await learningV2Api.recomputeMastery()
    states.value = r.items || []
    message.success('已按最新判分作答重算学习状态')
  } catch (e: any) {
    message.error(e?.message || '重算失败')
  } finally {
    acting.value = false
  }
}

async function runReview() {
  acting.value = true
  try {
    const r = await learningV2Api.review()
    states.value = r.items || []
    reviewedAt.value = String(r.reviewedAt || '').slice(0, 19)
    message.success(`周期复评完成：薄弱 ${r.weakCount} 个，证据不足 ${r.insufficientCount} 个`)
  } catch (e: any) {
    message.error(e?.message || '复评失败')
  } finally {
    acting.value = false
  }
}

async function runDiagnose() {
  acting.value = true
  aiDiagnosedNote.value = ''
  try {
    const r = await learningV2Api.diagnose({ useAi: true })
    states.value = r.items || []
    if (r.aiDiagnosed) {
      aiDiagnosedNote.value = r.droppedCitations > 0
        ? `AI 解释已生成（已剔除 ${r.droppedCitations} 条未在证据白名单内的题目引用，未改动程序掌握度）`
        : 'AI 解释已生成（仅作学习建议，不改变程序计算出的掌握度）'
      message.success('AI 诊断解释已更新')
    } else {
      aiDiagnosedNote.value = r.aiError
        ? `AI 解释暂不可用（程序状态与证据链不受影响）：${r.aiError}`
        : '已重算程序学习状态（未调用 AI 解释）'
      if (r.aiError) message.warning(aiDiagnosedNote.value)
    }
  } catch (e: any) {
    message.error(e?.message || '诊断解释失败')
  } finally {
    acting.value = false
  }
}

function stopPoll() {
  if (runTimer.value) clearTimeout(runTimer.value)
  runTimer.value = null
}

function schedulePoll() {
  stopPoll()
  if (!activeRun.value) return
  runTimer.value = setTimeout(async () => {
    if (!activeRun.value) return
    try {
      activeRun.value = await aiRunV2Api.detail(activeRun.value.runId)
      if (activeRun.value.state === 'SUCCESS' || activeRun.value.state === 'PARTIAL') {
        await afterPlanRunFinished()
      } else if (activeRun.value.state === 'FAILED' || activeRun.value.state === 'CANCELLED') {
        message.error(activeRun.value.error || '计划运行未成功')
      }
    } catch {
      // 网络瞬时抖动：下一轮重试
    }
    if (runInFlight.value) schedulePoll()
  }, 1500)
}

async function startPlanPreview() {
  stopPoll()
  acting.value = true
  try {
    const idem = (typeof crypto !== 'undefined' && crypto.randomUUID) ? crypto.randomUUID() : `plan-${Date.now()}`
    const h = await aiRunV2Api.create({
      kind: 'study_plan',
      title: '薄弱点练习计划（预演）',
      idempotencyKey: idem,
      context: { limit: 8 },
    })
    activeRun.value = await aiRunV2Api.detail(h.runId)
    if (activeRun.value.state === 'WAITING_CONFIRM') confirmModal.value = true
    else schedulePoll()
  } catch (e: any) {
    message.error(e?.message || '生成计划预演失败')
  } finally {
    acting.value = false
  }
}

async function confirmPlan() {
  if (!activeRun.value || !writeStep.value) return
  acting.value = true
  try {
    const d = await aiRunV2Api.confirm(activeRun.value.runId, String(writeStep.value.argsHash))
    activeRun.value = await aiRunV2Api.detail(d.runId ?? activeRun.value.runId)
    if (activeRun.value.state === 'SUCCESS') {
      confirmModal.value = false
      await afterPlanRunFinished()
      message.success('学习计划已确认并生效')
    } else if (activeRun.value.state === 'FAILED') {
      message.error(activeRun.value.error || '计划生效失败')
    } else {
      schedulePoll()
    }
  } catch (e: any) {
    message.error(e?.message || '确认失败（参数哈希可能已变化，请刷新重试）')
    if (activeRun.value) activeRun.value = await aiRunV2Api.detail(activeRun.value.runId).catch(() => activeRun.value!)
  } finally {
    acting.value = false
  }
}

async function cancelPlanRun() {
  if (!activeRun.value) return
  acting.value = true
  try {
    await aiRunV2Api.cancel(activeRun.value.runId)
    activeRun.value = await aiRunV2Api.detail(activeRun.value.runId)
    confirmModal.value = false
    stopPoll()
    message.info('已取消本次计划预演，未写入学习计划')
  } catch (e: any) {
    message.error(e?.message || '取消失败')
  } finally {
    acting.value = false
  }
}

async function retryPlanRun() {
  if (!activeRun.value) return
  acting.value = true
  try {
    await aiRunV2Api.retry(activeRun.value.runId)
    activeRun.value = await aiRunV2Api.detail(activeRun.value.runId)
    schedulePoll()
  } catch (e: any) {
    message.error(e?.message || '重试失败')
  } finally {
    acting.value = false
  }
}

async function afterPlanRunFinished() {
  const p = await learningV2Api.plans()
  plans.value = p.items || []
  // run resultRef 形如 plan:<id> 或包含数字 id 的引用，优先匹配新计划
  const refStr = String(activeRun.value?.resultRef || '')
  const runId = activeRun.value?.runId
  const matched = plans.value.find(x => runId && x.runId === runId)
    || plans.value.find(x => refStr === `plan:${x.id}`)
  if (matched) await openPlan(matched.id)
  else if (plans.value[0]) await openPlan(plans.value[0].id)
  const m = await learningV2Api.mastery()
  states.value = m.items || []
}

async function openPlan(id: number) {
  try {
    selectedPlan.value = await learningV2Api.planDetail(id)
  } catch (e: any) {
    message.error(e?.message || '加载计划详情失败')
  }
}

async function markItem(planId: number, itemId: number, status: 'PENDING' | 'DONE' | 'SKIPPED') {
  try {
    selectedPlan.value = await learningV2Api.markItem(planId, itemId, status)
  } catch (e: any) {
    message.error(e?.message || '更新状态失败')
  }
}

onMounted(loadAll)
onUnmounted(stopPoll)
</script>

<template>
  <div class="paper-card ll-panel">
    <div class="ll-head">
      <div>
        <h3>学习诊断与练习计划 <NTag size="small" type="info" :bordered="false" round>证据驱动 · 确认后生效</NTag></h3>
        <p class="muted-sm">
          程序按真实判分流水计算掌握度；证据不足（少于 3 次判分或不足 2 道题）显示「不确定」。练习计划先预演推荐理由与证据，确认后才会写入你的计划。
        </p>
      </div>
      <div class="ll-actions">
        <NButton size="small" :loading="acting" @click="recompute">重算状态</NButton>
        <NButton size="small" :loading="acting" @click="runReview">周期复评</NButton>
        <NButton size="small" :loading="acting" @click="runDiagnose">AI 诊断解释</NButton>
        <NButton size="small" type="primary" :loading="acting" @click="startPlanPreview">生成练习计划</NButton>
      </div>
    </div>

    <div class="ll-meta muted-sm">
      当前薄弱 {{ weakCount }} 个 · 证据不足 {{ insufficientCount }} 个
      <span v-if="reviewedAt"> · 最近复评 {{ reviewedAt }}</span>
    </div>
    <div v-if="aiDiagnosedNote" class="ll-note">{{ aiDiagnosedNote }}</div>

    <NSpin :show="loading">
      <div v-if="states.length" class="ll-states">
        <div v-for="s in states" :key="s.kpKey" class="ll-state" :class="{ 'll-state-weak': s.status === 'WEAK' }">
          <div class="lls-main">
            <div class="lls-left">
              <NTag size="small" :type="tagType(s.status)" :bordered="false" round>{{ s.statusLabel }}</NTag>
              <strong><SubjectLabel :code="s.subjectCode" size="small" /> · {{ s.chapterName }}</strong>
              <span class="lls-score">{{ masteryText(s) }}</span>
              <span v-if="deltaText(s)" class="lls-delta" :class="{ pos: (s.delta || 0) > 0 }">较上次 {{ deltaText(s) }}</span>
            </div>
            <NButton size="tiny" quaternary type="primary" @click="toggleEvidence(s.kpKey)">
              {{ expandedKp.has(s.kpKey) ? '收起证据' : `证据 ${s.attempts} 次 / ${s.questionCount} 题` }}
            </NButton>
          </div>
          <div class="muted-sm lls-sub">
            观测得分率 {{ s.avgScoreRatio != null ? Math.round(s.avgScoreRatio * 100) + '%' : '暂无' }} · 置信度 {{ s.confidence }}
          </div>
          <div v-if="s.aiSummary" class="lls-ai">AI 建议：{{ s.aiSummary }}</div>
          <div v-if="expandedKp.has(s.kpKey)" class="lls-ev">
            <div v-if="!s.evidence?.length" class="muted-sm">暂无可回链的判分证据</div>
            <div v-for="ev in (s.evidence || []).slice(0, 8)" :key="ev.itemId" class="lls-ev-row">
              <NTag size="tiny" :type="Number(ev.isOk) === 1 ? 'success' : 'error'" :bordered="false">
                {{ ev.got }}/{{ ev.max }}
              </NTag>
              <span class="lls-ev-stem">{{ ev.stemBrief || ('题目 #' + ev.questionId) }}</span>
              <span class="muted-sm">{{ String(ev.judgedAt || '').slice(0, 16) }}</span>
              <NButton size="tiny" text type="primary" @click="openQuestion(ev.questionId)">原题</NButton>
            </div>
          </div>
        </div>
      </div>
      <NEmpty v-else description="还没有判分证据：完成并判分一批练习后，这里会给出带证据链的学习状态（在此之前推荐也会明确标注用于探测）" size="small" />
    </NSpin>

    <!-- 已生效计划 -->
    <div class="ll-plans">
      <div class="ll-subhead"><h4>我的已生效练习计划</h4><span class="muted-sm">只有确认后的计划才出现在这里</span></div>
      <div v-if="plans.length" class="llp-layout">
        <div class="llp-list">
          <div
            v-for="p in plans" :key="p.id"
            class="llp-item" :class="{ active: selectedPlan?.id === p.id }"
            @click="openPlan(p.id)"
          >
            <div class="llp-title">{{ p.title }}</div>
            <div class="muted-sm">{{ p.itemCount }} 题 · {{ String(p.confirmedAt || '').slice(0, 16) }}</div>
          </div>
        </div>
        <div v-if="selectedPlan" class="llp-detail">
          <div class="llp-goal"><strong>{{ selectedPlan.title }}</strong>：{{ selectedPlan.goal }}</div>
          <div v-for="it in selectedPlan.items" :key="it.id" class="llp-q" :class="{ done: it.status === 'DONE' }">
            <div class="llpq-row">
              <NTag size="tiny" :bordered="false" type="primary">{{ it.priority }}</NTag>
              <span class="llpq-stem" @click="openQuestion(it.questionId)">{{ it.stemBrief || ('题目 #' + it.questionId) }}</span>
              <NTag size="tiny" :bordered="false" :type="it.status === 'DONE' ? 'success' : it.status === 'SKIPPED' ? 'default' : 'warning'">
                {{ it.status === 'DONE' ? '已完成' : it.status === 'SKIPPED' ? '已跳过' : '待练习' }}
              </NTag>
            </div>
            <div class="llpq-reason">推荐理由：{{ it.reason }}</div>
            <div class="llpq-ops">
              <NButton size="tiny" quaternary type="primary" @click="openQuestion(it.questionId)">去做题</NButton>
              <NButton size="tiny" quaternary @click="markItem(selectedPlan!.id, it.id, 'DONE')">标为完成</NButton>
              <NButton size="tiny" quaternary @click="markItem(selectedPlan!.id, it.id, 'SKIPPED')">跳过</NButton>
              <NButton v-if="it.status !== 'PENDING'" size="tiny" quaternary @click="markItem(selectedPlan!.id, it.id, 'PENDING')">重置</NButton>
            </div>
          </div>
        </div>
      </div>
      <NEmpty v-else description="暂无已生效计划：点击上方「生成练习计划」先预演推荐理由与证据" size="small" />
    </div>

    <!-- 计划预演与确认卡 -->
    <NModal v-model:show="confirmModal" preset="card" title="练习计划确认（确认后才会写入学习计划）" style="width: min(760px, 94vw)" :mask-closable="false">
      <div v-if="activeRun" class="lpr-body">
        <NProgress v-if="runInFlight" type="line" :percentage="activeRun.progress || 10" status="info" processing />
        <div v-if="activeRun.state === 'FAILED' || activeRun.state === 'PARTIAL'" class="ll-note ll-note-err">
          运行未完成：{{ activeRun.error || '部分步骤失败' }}
        </div>

        <template v-if="canConfirmPlan">
          <div v-if="previewData.insufficientOnly" class="ll-note ll-note-warn">
            当前证据不足以判断明确薄弱点：以下题目用于「补充诊断证据（不确定是否薄弱）」，不会假装你已掌握或未掌握某章节。
          </div>
          <div class="muted-sm" style="margin-bottom:8px">{{ previewData.diagnosisSummary || previewData.summary || '' }}</div>
          <div class="lpr-items">
            <div v-for="(it, i) in previewItems" :key="it.questionId" class="lpr-item">
              <div><NTag size="tiny" :bordered="false">{{ i + 1 }}</NTag> <strong>{{ it.chapterName }}</strong> · 题目 #{{ it.questionId }}</div>
              <div class="muted-sm">{{ it.reason }}</div>
            </div>
          </div>
          <p class="muted-sm" style="margin:10px 0 0">确认将调用 L2 能力 study.plan.activate（参数哈希已冻结），把上述 {{ previewItems.length }} 道题保存为 ACTIVE 计划。</p>
        </template>
      </div>
      <template #footer>
        <div class="ll-foot">
          <NButton v-if="runInFlight || canConfirmPlan" :loading="acting" @click="cancelPlanRun">取消</NButton>
          <NButton v-if="activeRun?.state === 'FAILED' || activeRun?.state === 'PARTIAL'" :loading="acting" @click="retryPlanRun">重试</NButton>
          <NButton type="primary" :disabled="!canConfirmPlan" :loading="acting" @click="confirmPlan">确认并生效学习计划</NButton>
        </div>
      </template>
    </NModal>

    <QuestionDetailDrawer v-model:show="showQuestion" :question-id="detailId" />
  </div>
</template>

<style scoped>
.ll-panel { margin-top: 18px; padding: 18px 20px; }
.ll-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; }
.ll-head h3 { margin: 0 0 6px; font-size: 16px; display: flex; align-items: center; gap: 8px; }
.ll-head p { margin: 0; max-width: 760px; line-height: 1.6; }
.ll-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.ll-meta { margin: 12px 0 8px; }
.ll-note { padding: 8px 12px; border-radius: 8px; background: var(--n-color-embedded, rgba(32,128,240,.08)); font-size: 12px; margin-bottom: 10px; }
.ll-note-warn { background: rgba(230,160,30,.12); color: #9a6700; }
.ll-note-err { background: rgba(208,48,80,.1); color: #c03050; }
.ll-states { display: flex; flex-direction: column; gap: 10px; margin-top: 6px; }
.ll-state { border: 1px solid rgba(128,128,128,.18); border-radius: 10px; padding: 10px 12px; }
.ll-state-weak { border-color: rgba(208,48,80,.28); }
.lls-main { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; }
.lls-left { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.lls-score { font-weight: 700; }
.lls-delta { font-size: 12px; color: #888; }
.lls-delta.pos { color: #18a058; }
.lls-sub { margin-top: 4px; }
.lls-ai { margin-top: 6px; font-size: 13px; line-height: 1.55; opacity: .92; }
.lls-ev { margin-top: 8px; border-top: 1px dashed rgba(128,128,128,.25); padding-top: 6px; }
.lls-ev-row { display: flex; align-items: center; gap: 8px; font-size: 12px; padding: 3px 0; }
.lls-ev-stem { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ll-plans { margin-top: 20px; border-top: 1px solid rgba(128,128,128,.15); padding-top: 14px; }
.ll-subhead { display: flex; align-items: baseline; gap: 10px; margin-bottom: 10px; }
.ll-subhead h4 { margin: 0; font-size: 14px; }
.llp-layout { display: grid; grid-template-columns: 240px 1fr; gap: 14px; }
.llp-list { display: flex; flex-direction: column; gap: 8px; max-height: 420px; overflow: auto; }
.llp-item { padding: 10px; border-radius: 8px; border: 1px solid rgba(128,128,128,.2); cursor: pointer; }
.llp-item.active { border-color: #2080f0; background: rgba(32,128,240,.06); }
.llp-title { font-weight: 600; font-size: 13px; margin-bottom: 4px; }
.llp-goal { margin-bottom: 10px; font-size: 13px; line-height: 1.5; }
.llp-q { border: 1px solid rgba(128,128,128,.16); border-radius: 8px; padding: 8px 10px; margin-bottom: 8px; }
.llp-q.done { opacity: .7; }
.llpq-row { display: flex; align-items: center; gap: 8px; }
.llpq-stem { flex: 1; font-size: 13px; cursor: pointer; }
.llpq-stem:hover { text-decoration: underline; }
.llpq-reason { font-size: 12px; margin-top: 5px; opacity: .85; line-height: 1.5; }
.llpq-ops { display: flex; gap: 8px; margin-top: 4px; }
.lpr-items { max-height: 360px; overflow: auto; display: flex; flex-direction: column; gap: 8px; }
.lpr-item { padding: 8px 10px; border: 1px solid rgba(128,128,128,.18); border-radius: 8px; font-size: 13px; }
.ll-foot { display: flex; justify-content: flex-end; gap: 10px; }
@media (max-width: 860px) { .llp-layout { grid-template-columns: 1fr; } }
</style>
