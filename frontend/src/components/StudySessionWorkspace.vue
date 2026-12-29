<script setup lang="ts">
import { computed, defineComponent, h, onMounted, reactive, ref, watch } from 'vue'
import {
  NAlert, NButton, NCollapseTransition, NInput, NInputNumber, NProgress, NSelect, NSpin, NTag, NSpace, useDialog, useMessage,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { sessionApi } from '@/api'
import { useAppStore } from '@/stores/app'
import MarkdownView from '@/components/MarkdownView.vue'
import OptionContent from '@/components/OptionContent.vue'
import AppIcon from '@/components/AppIcon.vue'
import { isChoiceType, normalizeOptions, qTypeLabel, userLettersFromAnswer } from '@/utils/questionOptions'

/**
 * 单一作答工作台：所有作答与判分都发生在「作答批次」上。
 * - 首刷批次（kind='FIRST'）封存后永久只读；研习批次（STUDY）相互独立、可反复重刷。
 * - 标签、错题池、个人笔记仍按题目全局共享，不在此处分叉。
 */
const props = defineProps<{ view: any }>()
const emit = defineEmits<{ (e: 'changed'): void }>()

const message = useMessage()
const dialog = useDialog()
const appStore = useAppStore()

const loadingList = ref(false)
const loadingDetail = ref(false)
const saving = ref(false)
const gradingObj = ref(false)
const aiRunning = ref(false)
const aiProgress = reactive({ done: 0, total: 0 })
let stopAiFlag = false
const exporting = ref(false)
const busyAction = ref(false)

const sessionsInfo = ref<any>({ items: [], firstSession: null, activeSession: null, latestStudySession: null })
const cur = ref<any>(null)
const selectedId = ref<number | null>(null)
const localAns = reactive<Record<number, string>>({})
const manualMap = reactive<Record<number, number | null>>({})
const dirtyIds = reactive(new Set<number>())

const AnswerBlock = defineComponent({
  props: { answerMd: { type: String, default: '' } },
  setup(p) {
    const open = ref(false)
    return () => h('div', { style: 'width:100%; text-align:right' }, [
      h(NButton, { size: 'tiny', quaternary: true, onClick: () => { open.value = !open.value } }, () => open.value ? '收起参考答案' : '查看参考答案'),
      open.value ? h(NCollapseTransition, null, () => h('div', { style: 'text-align:left; padding:8px 12px; margin-top:6px; border-radius:8px; background:var(--paper-bg-soft)' }, [h(MarkdownView, { text: p.answerMd || '' })])) : null,
    ])
  },
})

const items = computed<any[]>(() => cur.value?.items || [])
const isSealed = computed(() => !!cur.value?.sealed)
const isFirstKind = computed(() => cur.value?.kind === 'FIRST')
const hasSealedFirst = computed(() => (sessionsInfo.value.items || []).some((s: any) => s.kind === 'FIRST' && s.sealed))
const hasUnsealedFirst = computed(() => (sessionsInfo.value.items || []).some((s: any) => s.kind === 'FIRST' && !s.sealed))
const canWrite = computed(() => !!cur.value && !cur.value.sealed)

const sessionOptions = computed(() => (sessionsInfo.value.items || []).map((s: any) => ({
  label: String(s.title || ''),
  value: Number(s.id),
})))
/** 下拉选项鼠标停留显示完整名称 */
const sessionOptionNodeProps = (opt: any) => ({ title: String(opt?.label ?? '') })

const answeredNow = computed(() => items.value.filter(it => String(localAns[it.questionId] ?? '').trim() !== '').length)

function applyDetailToLocal(d: any, fullResetAns: boolean) {
  cur.value = d
  selectedId.value = d ? Number(d.id) : null
  for (const k of Object.keys(localAns)) delete localAns[Number(k)]
  if (fullResetAns && d?.items) {
    for (const it of d.items) {
      localAns[it.questionId] = it.userAnswer || ''
      manualMap[it.questionId] = it.gotScore != null ? Number(it.gotScore) : null
    }
  }
  dirtyIds.clear()
}

/** 判分返回后仅合并后端快照字段，保留用户其它题尚未保存的输入 */
function mergeDetailPartial(d: any) {
  if (!cur.value || !d) return
  const map = new Map<number, any>((d.items || []).map((it: any) => [Number(it.questionId), it]))
  for (const it of cur.value.items) {
    const u = map.get(Number(it.questionId))
    if (!u) continue
    const preserved = localAns[it.questionId]
    const isDirty = dirtyIds.has(Number(it.questionId))
    Object.assign(it, u)
    if (!isDirty) {
      localAns[it.questionId] = u.userAnswer || ''
      manualMap[it.questionId] = u.gotScore != null ? Number(it.gotScore) : null
    } else {
      localAns[it.questionId] = preserved
    }
  }
  cur.value = { ...cur.value, totalScore: d.totalScore, maxScore: d.maxScore, gradedCount: d.gradedCount, itemCount: d.itemCount, status: d.status, sealed: d.sealed, sumGot: d.sumGot, pdfUrl: d.pdfUrl, updatedAt: d.updatedAt }
}

async function loadSessions(preserveCurId?: number | null) {
  if (!props.view?.id) return
  loadingList.value = true
  try {
    sessionsInfo.value = await sessionApi.listByView(Number(props.view.id))
  } finally { loadingList.value = false }
  const list: any[] = sessionsInfo.value.items || []
  let targetId = preserveCurId != null ? Number(preserveCurId) : (selectedId.value && list.some(s => Number(s.id) === selectedId.value) ? selectedId.value : null)
  if (!targetId && list.length) {
    // 一刷尚未封存时优先落回首刷批次（继续一刷），避免新卷或首刷中途误入研习批次
    const unsealedFirst = list.find((s: any) => s.kind === 'FIRST' && !s.sealed)
    const pick = unsealedFirst || sessionsInfo.value.activeSession || sessionsInfo.value.firstSession || sessionsInfo.value.latestStudySession || list[0]
    targetId = Number(pick.id)
  }
  if (targetId) await openSession(targetId)
  else applyDetailToLocal(null, true)
}

async function openSession(id: number) {
  if (!id) return
  loadingDetail.value = true
  try {
    const d = await sessionApi.detail(Number(id))
    applyDetailToLocal(d, true)
  } finally { loadingDetail.value = false }
}

function onAnsChange(qid: number, val: string) {
  localAns[qid] = val
  dirtyIds.add(Number(qid))
}

function optsOf(it: any) { return normalizeOptions(it.opts) }

function choiceLetters(it: any): string {
  if (!isChoiceType(it.qType)) return ''
  return userLettersFromAnswer(localAns[it.questionId] ?? it.userAnswer ?? '')
}
function isOptSelected(it: any, label: string) {
  return choiceLetters(it).split('').includes(String(label).toUpperCase())
}
function toggleOpt(it: any, label: string) {
  if (!canWrite.value) return
  const L = String(label || '').toUpperCase()
  if (!/^[A-Z]$/.test(L)) return
  let next = ''
  if (it.qType === 'multi') {
    const set = new Set(choiceLetters(it).split('').filter(Boolean))
    if (set.has(L)) set.delete(L); else set.add(L)
    next = Array.from(set).sort().join('')
  } else next = L
  onAnsChange(it.questionId, next)
}

async function saveDirty(showToast = true): Promise<boolean> {
  if (!cur.value || !dirtyIds.size) { if (showToast) message.info('当前没有未保存的作答修改'); return true }
  if (!canWrite.value) return false
  saving.value = true
  try {
    const payload = Array.from(dirtyIds).map(qid => ({ questionId: qid, userAnswer: localAns[qid] ?? '' }))
    await sessionApi.saveAnswers(Number(cur.value.id), payload)
    dirtyIds.clear()
    if (showToast) message.success(`已保存 ${payload.length} 道题的作答`)
    return true
  } catch { return false } finally { saving.value = false }
}

async function gradeObjective() {
  if (!canWrite.value || gradingObj.value) return
  gradingObj.value = true
  try {
    if (dirtyIds.size && !(await saveDirty(false))) return
    const ids = items.value.filter(it => isChoiceType(it.qType) || it.qType === 'fill').map(it => Number(it.questionId))
    if (!ids.length) { message.info('本批次没有选择题或填空题'); return }
    const d = await sessionApi.grade(Number(cur.value.id), { questionIds: ids, useAi: false })
    mergeDetailPartial(d)
    message.success(`客观题判卷完成：本次判 ${d.gradedCountNow ?? ids.length} 题，当前批次 ${d.totalScore ?? 0}/${d.maxScore ?? 0} 分；错题已自动进入错题库`)
    appStore.loadBanks().catch(() => {})
    emit('changed')
  } catch {} finally { gradingObj.value = false }
}

const aiItems = computed(() => items.value.filter(it => !isChoiceType(it.qType) && it.qType !== 'fill'))
async function gradeAiBatch(ids?: number[]) {
  if (!canWrite.value || aiRunning.value) return
  if (dirtyIds.size && !(await saveDirty(false))) return
  const targets = ids || aiItems.value.map(it => Number(it.questionId))
  if (!targets.length) { message.info('没有需要 AI 判分的解答题'); return }
  aiRunning.value = true
  stopAiFlag = false
  aiProgress.done = 0
  aiProgress.total = targets.length
  let failed = 0
  try {
    for (const qid of targets) {
      if (stopAiFlag) break
      try {
        const d = await sessionApi.grade(Number(cur.value.id), { questionIds: [qid], useAi: true })
        mergeDetailPartial(d)
        if (Array.isArray(d.errors) && d.errors.length) failed++
      } catch { failed++ }
      aiProgress.done++
    }
    if (failed) message.warning(`AI 判题结束：成功 ${aiProgress.done - failed} 题，失败 ${failed} 题（失败题未记 0 分，可重试或手动核定）`)
    else if (stopAiFlag) message.info(`已停止后续 AI 判题，已完成 ${aiProgress.done} 题`)
    else message.success(`AI 判题全部完成（${targets.length} 题），当前批次 ${cur.value?.totalScore ?? 0}/${cur.value?.maxScore ?? 0} 分；错题已自动进入错题库`)
    appStore.loadBanks().catch(() => {})
    emit('changed')
  } finally { aiRunning.value = false }
}
function stopAi() { stopAiFlag = true }

async function manualGrade(it: any) {
  if (!canWrite.value) return
  const score = Number(manualMap[it.questionId] ?? 0)
  if (score > Number(it.maxScore) + 1e-6) { message.warning(`得分不能超过本题满分 ${it.maxScore}`); return }
  try {
    const d = await sessionApi.grade(Number(cur.value.id), { questionIds: [Number(it.questionId)], score })
    mergeDetailPartial(d)
    const full = score >= Number(it.maxScore)
    message.success(full ? `第 ${it.label || it.seqNo} 题已核定为满分 ${score} 分` : `第 ${it.label || it.seqNo} 题已核定为 ${score} / ${it.maxScore} 分，错题已自动进入错题库`)
    appStore.loadBanks().catch(() => {})
    emit('changed')
  } catch {}
}

async function startBatch(kind: 'FIRST' | 'STUDY') {
  if (busyAction.value || !props.view?.id) return
  if (kind === 'FIRST' && hasSealedFirst.value) { message.warning('首刷批次已封存，请开启研习批次继续练习'); return }
  if (kind === 'STUDY') {
    const items = sessionsInfo.value.items || []
    const unsealedFirst = items.find((s: any) => s.kind === 'FIRST' && !s.sealed)
    if (unsealedFirst || !hasSealedFirst.value) {
      message.warning(unsealedFirst ? '首刷尚未封存：请先完成并封存首刷后，再开启研习批次' : '请先完成并封存首刷后，再开启研习第 1 轮')
      return
    }
    const openStudy = items.find((s: any) => s.kind === 'STUDY' && !s.sealed)
    if (openStudy) {
      message.warning(`当前研习批次「${openStudy.title}」尚未封存，请先封存本轮研习后再开启下一轮`)
      return
    }
  }
  busyAction.value = true
  const wasUnsealedFirst = hasUnsealedFirst.value
  try {
    const fresh = kind !== 'FIRST'
    const d = await sessionApi.start({ viewId: Number(props.view.id), kind, fresh })
    await loadSessions(Number(d.id))
    emit('changed')
    message.success(kind === 'FIRST' ? (wasUnsealedFirst ? '已继续首刷（一刷）批次，判错题目自动进入错题库' : '已开启首刷（一刷）作答，判错题目自动进入错题库') : '已开启新研习批次（与首刷及其它批次互不影响）')
  } catch (e: any) { message.error(e?.message || '开启批次失败') } finally { busyAction.value = false }
}

async function startOrContinueFirst() {
  if (!props.view?.id || busyAction.value) return
  if (hasSealedFirst.value) {
    const f = sessionsInfo.value.firstSession || (sessionsInfo.value.items || []).find((s: any) => s.kind === 'FIRST')
    if (f?.id) await openSession(Number(f.id))
    return
  }
  await startBatch('FIRST')
}

function sealCurrent() {
  if (!cur.value || cur.value.sealed) return
  const first = isFirstKind.value
  if (first && !(Number(cur.value.gradedCount ?? 0) > 0)) {
    message.warning('首刷批次还没有判分题目，请先判卷后再封存')
    return
  }
  const ungraded = Math.max(0, Number(cur.value.items?.length ?? cur.value.itemCount ?? 0) - Number(cur.value.gradedCount ?? 0))
  const warnPart = ungraded > 0 ? `\n注意：当前还有 ${ungraded} 题未判卷（已判 ${cur.value.gradedCount}/${cur.value.items?.length ?? cur.value.itemCount} 题），未判题将不计分。` : ''
  dialog.warning({
    title: first ? '封存首刷批次？' : `封存研习批次「${cur.value.title || ''}」？`,
    content: first
      ? `封存后本批次的作答与分数将永久定格为只读档案（当前 ${cur.value.totalScore ?? 0}/${cur.value.maxScore ?? 0} 分），不可再修改或重开。封存前请确认答案均已保存。${warnPart}`
      : `封存后本轮研习作答与分数永久只读定格（当前 ${cur.value.totalScore ?? 0}/${cur.value.maxScore ?? 0} 分），封存后才能开启下一轮研习。${warnPart}`,
    positiveText: first ? '确认封存首刷' : '确认封存本轮', negativeText: '再检查一下',
    onPositiveClick: async () => {
      if (dirtyIds.size && !(await saveDirty(false))) return
      busyAction.value = true
      try {
        await sessionApi.seal(Number(cur.value.id))
        await loadSessions(Number(cur.value.id))
        emit('changed')
        message.success(first ? '首刷批次已封存，作答与成绩永久只读' : '本轮研习已封存，现在可以开启下一轮研习')
      } finally { busyAction.value = false }
    },
  })
}

async function reopenCurrent() {
  if (!cur.value || cur.value.sealed) return
  try {
    const d = await sessionApi.reopen(Number(cur.value.id))
    mergeDetailPartial(d)
    await loadSessions(Number(cur.value.id))
    message.success('批次已切回作答中，可继续修改后重新判分')
  } catch {}
}

async function exportPdf() {
  if (!cur.value) return
  exporting.value = true
  try {
    const r = await sessionApi.exportPdf(Number(cur.value.id))
    if (r?.url) { window.open(r.url, '_blank'); message.success('批次 PDF 报告已生成并归档') }
    await loadSessions(Number(cur.value.id))
    emit('changed')
  } catch {} finally { exporting.value = false }
}

function jumpTo(qid: number) {
  const el = document.getElementById(`sess-q-${qid}`)
  if (el) el.scrollIntoView({ behavior: 'smooth', block: 'start' })
}
function itemState(it: any): string {
  if (it.gotScore == null) return 'blank'
  const got = Number(it.gotScore), mx = Number(it.maxScore || 0)
  if (it.isOk || (mx > 0 && got >= mx)) return 'right'
  return got > 0 ? 'part' : 'wrong'
}

watch(() => props.view?.id, async () => { selectedId.value = null; applyDetailToLocal(null, true); await loadSessions() })
onMounted(() => loadSessions())

defineExpose({
  async openSessionById(id: number) { await openSession(Number(id)) },
  async refresh() { await loadSessions(cur.value?.id) },
  startOrContinueFirst,
})
</script>

<template>
  <div class="ssw-root">
    <div class="ssw-toolbar">
      <div class="ssw-sel">
        <span class="muted-sm">当前作答批次</span>
        <NSelect
          :value="selectedId"
          :options="sessionOptions"
          :node-props="sessionOptionNodeProps"
          filterable
          size="small"
          placeholder="选择批次"
          style="min-width:300px; max-width:100%"
          @update:value="(v: number) => openSession(Number(v))"
        />
      </div>
      <NSpace size="small" wrap>
        <NButton v-if="!hasSealedFirst" size="small" type="primary" :loading="busyAction" :disabled="!view?.id" @click="startBatch('FIRST')">
          <template #icon><AppIcon name="Edit3" :size="13" /></template>{{ hasUnsealedFirst ? '继续一刷（首刷批次）' : '开启首刷（一刷作答）' }}
        </NButton>
        <NButton size="small" :type="hasSealedFirst ? 'primary' : 'default'" :secondary="!hasSealedFirst" :loading="busyAction" :disabled="!view?.id" @click="startBatch('STUDY')">
          <template #icon><AppIcon name="Plus" :size="13" /></template>{{ hasSealedFirst ? (sessionsInfo.items?.length ? '新研习批次' : '开启研习作答') : '开启研习批次（建议先一刷）' }}
        </NButton>
        <NButton v-if="cur" size="small" secondary :loading="exporting" @click="exportPdf">导出本批 PDF</NButton>
      </NSpace>
    </div>

    <NSpin :show="loadingDetail">
      <div v-if="!cur && !loadingDetail" class="ssw-empty">
        <AppEmpty :description="hasSealedFirst ? '当前未打开作答批次。首刷档案已封存，可开启研习批次反复重刷。' : '这是一张尚未首刷的试卷。首刷（一刷）作答判卷后错题自动进入错题库，封存后首刷成绩永久只读；研习批次用于后续重刷。'">
          <template #extra>
            <NSpace justify="center">
              <NButton v-if="!hasSealedFirst" type="primary" @click="startBatch('FIRST')">开启首刷（一刷作答）</NButton>
              <NButton type="primary" :secondary="!hasSealedFirst" @click="startBatch('STUDY')">开启研习批次</NButton>
            </NSpace>
          </template>
        </AppEmpty>
      </div>

      <template v-if="cur">
        <NAlert v-if="!isFirstKind && !hasSealedFirst" type="info" :bordered="false" style="margin-bottom:12px">
          本卷还没有完成首刷（一刷）。当前打开的是研习批次，建议先完成一刷作答，判错的题目会自动进入错题库。
          <NButton size="tiny" type="primary" style="margin-left:10px" @click="startOrContinueFirst">去一刷</NButton>
        </NAlert>
        <div class="ssw-summary">
          <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap">
            <b style="font-size:15px">{{ cur.title }}</b>
            <NTag size="tiny" :bordered="false" :type="isFirstKind ? 'warning' : 'info'">{{ isFirstKind ? '首刷批次' : '研习批次' }}</NTag>
            <NTag v-if="isSealed" size="tiny" :bordered="false" type="default">🔒 已封存只读</NTag>
            <NTag v-else size="tiny" :bordered="false" :type="cur.status === 'GRADED' ? 'success' : 'primary'">{{ cur.status === 'GRADED' ? '已判卷（未封存可修改）' : '作答中' }}</NTag>
          </div>
          <div class="ssw-kpis">
            <div class="ssw-kpi"><span class="muted-sm">批次总分</span><b>{{ cur.totalScore ?? 0 }} <small>/ {{ cur.maxScore ?? 0 }}</small></b></div>
            <div class="ssw-kpi"><span class="muted-sm">已作答</span><b>{{ answeredNow }} <small>/ {{ items.length }}</small></b></div>
            <div class="ssw-kpi"><span class="muted-sm">已判分</span><b>{{ cur.gradedCount ?? 0 }} <small>/ {{ items.length }}</small></b></div>
            <div class="ssw-kpi" v-if="dirtyIds.size"><span class="muted-sm">未保存改动</span><b style="color:var(--warning, #d98a1d)">{{ dirtyIds.size }} 题</b></div>
          </div>
        </div>

        <NAlert v-if="isSealed" type="info" :bordered="false" style="margin-bottom:12px">
          这是已封存的历史批次快照，作答与判分结果永久只读。需要继续练习请点击右上角「新研习批次」，新批次不会覆盖首刷成绩。
        </NAlert>
        <NAlert v-else type="success" :bordered="false" style="margin-bottom:12px">
          当前批次的判分、手动核定与改分只影响本批次（更新跨视图「最近判分摘要」），绝不会覆盖已封存的首刷档案。
        </NAlert>

        <div class="ssw-ops">
          <NSpace size="small" wrap align="center">
            <template v-if="canWrite">
              <NButton size="small" type="primary" :loading="saving" @click="saveDirty(true)">保存作答{{ dirtyIds.size ? ` (${dirtyIds.size})` : '' }}</NButton>
              <NButton size="small" secondary type="primary" :loading="gradingObj" @click="gradeObjective">判选择题与填空</NButton>
              <NButton v-if="!aiRunning" size="small" secondary type="warning" @click="gradeAiBatch()">AI 判解答题（{{ aiItems.length }}）</NButton>
              <NButton v-else size="small" type="error" secondary @click="stopAi">停止 AI 判题（{{ aiProgress.done }}/{{ aiProgress.total }}）</NButton>
              <NButton size="small" type="warning" :loading="busyAction" @click="sealCurrent">{{ isFirstKind ? '封存首刷批次' : '封存本轮研习' }}</NButton>
              <NButton v-if="cur.status === 'GRADED' && !isFirstKind" size="small" quaternary @click="reopenCurrent">标记为继续作答</NButton>
            </template>
            <span v-if="isSealed" class="muted-sm">已封存 · 可切换上方批次或开启新研习批次</span>
          </NSpace>
          <NProgress v-if="aiRunning" type="line" :percentage="aiProgress.total ? Math.round(aiProgress.done * 100 / aiProgress.total) : 0" :height="6" style="margin-top:8px; max-width:460px" />
        </div>

        <div class="ssw-body">
          <aside class="ssw-sheet">
            <div class="muted-sm" style="margin-bottom:6px">题号导航（共 {{ items.length }} 题）</div>
            <div class="ssw-cells">
              <button v-for="it in items" :key="it.questionId" class="ssw-cell" :class="'c-' + itemState(it)" :title="`${it.label || it.seqNo} · ${it.gotScore != null ? it.gotScore + '/' + it.maxScore : '未判'}`" @click="jumpTo(it.questionId)">
                {{ it.label || it.seqNo }}
              </button>
            </div>
          </aside>

          <div class="ssw-items">
            <div v-for="it in items" :key="it.questionId" :id="'sess-q-' + it.questionId" class="ssw-qcard">
              <div class="ssw-qhead">
                <div style="display:flex; align-items:center; gap:6px; flex-wrap:wrap">
                  <b style="font-size:14.5px">第 {{ it.label || it.seqNo }} 题</b>
                  <NTag size="tiny" :bordered="false">{{ qTypeLabel(it.qType) }}</NTag>
                  <span class="muted-sm">{{ it.qid }}</span>
                </div>
                <div style="display:flex; align-items:center; gap:6px">
                  <NTag v-if="it.gotScore != null" size="small" :bordered="false" :type="itemState(it) === 'right' ? 'success' : itemState(it) === 'part' ? 'warning' : 'error'">{{ it.gotScore }} / {{ it.maxScore }} 分</NTag>
                  <NTag v-else size="small" :bordered="false" type="default">未判 · 满分 {{ it.maxScore }}</NTag>
                </div>
              </div>

              <MarkdownView :text="it.stemMd || ''" />
              <div v-if="optsOf(it).length" class="ssw-opts">
                <div
                  v-for="o in optsOf(it)" :key="o.label"
                  class="ssw-opt"
                  :class="{ on: isChoiceType(it.qType) && isOptSelected(it, o.label), disabled: !canWrite || !isChoiceType(it.qType) }"
                  @click="isChoiceType(it.qType) && toggleOpt(it, o.label)"
                >
                  <b class="opt-l">{{ o.label }}</b>
                  <OptionContent :text="o.text" :html="o.html" :img="o.img" />
                </div>
              </div>

              <div class="ssw-ans" style="margin-top:12px">
                <template v-if="isChoiceType(it.qType)">
                  <span class="muted-sm">当前所选：<b style="color:var(--brand); font-size:14px">{{ choiceLetters(it) || '（未选）' }}</b><template v-if="canWrite"> · 点击上方选项作答</template></span>
                </template>
                <NInput v-else-if="it.qType === 'fill'" :value="localAns[it.questionId] ?? ''" size="small" placeholder="填写答案（多空请按题目顺序分隔）" :disabled="!canWrite" @update:value="(v: string) => onAnsChange(it.questionId, v)" />
                <NInput v-else :value="localAns[it.questionId] ?? ''" type="textarea" :rows="4" placeholder="输入作答过程（支持 Markdown）…" :disabled="!canWrite" @update:value="(v: string) => onAnsChange(it.questionId, v)" />
              </div>

              <div v-if="it.gotScore != null || it.noteMd" class="ssw-judge">
                <div v-if="it.noteMd" style="font-size:12.5px; color:var(--ink-secondary); margin-bottom:6px">{{ it.noteMd }}</div>
                <div v-if="it.review && (it.review.comment || it.review.feedback)" style="font-size:12.5px; margin-bottom:6px">{{ it.review.comment || it.review.feedback }}</div>
              </div>

              <div class="ssw-qfoot">
                <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap" v-if="canWrite">
                  <span class="muted-sm">手动核定分</span>
                  <NInputNumber :value="manualMap[it.questionId]" :min="0" :max="Number(it.maxScore || 0)" :show-button="false" size="tiny" style="width:110px" placeholder="分数" @update:value="(v: number | null) => { manualMap[it.questionId] = v }" />
                  <NButton size="tiny" tertiary type="primary" @click="manualGrade(it)">核定本题</NButton>
                  <NButton v-if="!isChoiceType(it.qType) && it.qType !== 'fill'" size="tiny" quaternary @click="gradeAiBatch([Number(it.questionId)])">AI 判本题</NButton>
                </div>
                <AnswerBlock :answer-md="it.answerMd" />
              </div>
            </div>
          </div>
        </div>
      </template>
    </NSpin>
  </div>
</template>

<style scoped>
.ssw-root { padding-bottom: 24px; }
.ssw-toolbar { display: flex; justify-content: space-between; align-items: flex-end; gap: 12px; flex-wrap: wrap; margin-bottom: 14px; }
.ssw-sel { display: flex; flex-direction: column; gap: 4px; min-width: 0; }
.ssw-empty { padding: 36px; border: 1px dashed var(--border-soft); border-radius: 12px; }
.ssw-summary { display: flex; justify-content: space-between; align-items: center; gap: 16px; flex-wrap: wrap; margin-bottom: 10px; }
.ssw-kpis { display: flex; gap: 26px; flex-wrap: wrap; }
.ssw-kpi span { display: block; font-size: 11.5px; }
.ssw-kpi b { font-size: 20px; color: var(--brand); }
.ssw-kpi small { font-size: 13px; font-weight: 500; color: var(--ink-secondary); }
.ssw-ops { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-bg-soft); margin-bottom: 14px; }
.ssw-body { display: grid; grid-template-columns: 156px minmax(0, 1fr); gap: 16px; align-items: start; }
.ssw-sheet { position: sticky; top: 76px; padding: 10px; border: 1px solid var(--border-soft); border-radius: 10px; max-height: calc(100vh - 110px); overflow-y: auto; }
.ssw-cells { display: grid; grid-template-columns: repeat(4, 1fr); gap: 5px; }
.ssw-cell { height: 28px; border: 1px solid var(--border-soft); border-radius: 6px; background: var(--paper-bg-soft); font-size: 11.5px; font-weight: 600; cursor: pointer; overflow: hidden; }
.c-right { background: var(--st-right-bg); color: var(--st-right-text); }
.c-part { background: var(--st-part-bg); color: var(--st-part-text); }
.c-wrong { background: var(--st-wrong-bg); color: var(--st-wrong-text); }
.ssw-qcard { padding: 16px 18px; border: 1px solid var(--border-soft); border-radius: 12px; background: var(--paper-bg, #fff); margin-bottom: 12px; scroll-margin-top: 90px; }
.ssw-qhead { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 8px; }
.ssw-opts { display: flex; flex-direction: column; gap: 6px; margin-top: 10px; }
.ssw-opt { display: flex; gap: 10px; align-items: flex-start; padding: 7px 11px; border: 1px solid var(--border-soft); border-radius: 8px; }
.ssw-opt.on { border-color: var(--brand); background: var(--brand-soft); }
.ssw-opt:not(.disabled):not(.ssw-opt-disabled):hover { border-color: var(--brand); cursor: pointer; }
.ssw-opt.disabled { cursor: default; }
.opt-l { min-width: 18px; }
.ssw-judge { margin-top: 10px; padding-top: 8px; border-top: 1px dashed var(--border-soft); }
.ssw-qfoot { margin-top: 10px; padding-top: 8px; border-top: 1px dashed var(--border-soft); display: flex; flex-direction: column; gap: 4px; }
@media (max-width: 960px) { .ssw-body { grid-template-columns: minmax(0, 1fr); } .ssw-sheet { display: none; } }
</style>
