<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { NButton, NInput, NSpace, NTag, NInputNumber, NCollapse, NCollapseItem, useMessage, NAlert } from 'naive-ui'
import { studyApi, aiApi } from '@/api'
import type { QuestionItem } from '@/types'
import MarkdownView from './MarkdownView.vue'
import ImageAnswerInput from './ImageAnswerInput.vue'

const props = defineProps<{
  question: QuestionItem
  mode: 'study' | 'drill'
  viewId?: number | null
  viewKey?: string | null
  paperId?: number | null
}>()
const emit = defineEmits<{ (e: 'updated'): void }>()

const message = useMessage()

const choiceLetter = ref('')
const fillText = ref('')
const essayText = ref('')
const manualScoreVal = ref<number | null>(null)
const overwriteFirst = ref(false)
const busy = ref(false)
const gradeResult = ref<any>(null)

const drillContent = ref('')
const drillImages = ref<string[]>([])
const drillManual = ref<string | null>(null)
const showHistory = ref(false)
const attempts = ref<any[]>([])
const loadingAttempts = ref(false)

watch(() => props.question.id, () => {
  gradeResult.value = null
}, { immediate: true })

const opts = computed(() => (props.question.opts || []).map((o: any, i: number) => ({
  label: String.fromCharCode(65 + i),
  text: typeof o === 'string' ? o : (o?.text ?? o?.label ?? String(o ?? '')),
})))

const correctLetter = computed(() => {
  const a = (props.question.answerMd || '').trim().toUpperCase()
  const m = a.match(/[A-Z]/)
  return m ? m[0] : ''
})

const drillStatusInfo = computed(() => {
  const s = props.question.drillStatus || 'UNSEEN'
  return s === 'OK' ? { t: '复现对', type: 'success' } : s === 'WRONG' ? { t: '复现错', type: 'error' } : s === 'SKIP' ? { t: '本轮跳过', type: 'warning' } : { t: '未复现', type: 'default' }
})

function currentUserAnswer(): { userAnswer: string; userBlanks?: string[] } {
  if (props.question.qType === 'choice') return { userAnswer: choiceLetter.value }
  if (props.question.qType === 'fill') {
    const blanks = fillText.value.split(/[\n;；|]+/).map(s => s.trim()).filter(Boolean)
    return { userAnswer: fillText.value, userBlanks: blanks }
  }
  return { userAnswer: essayText.value }
}

async function submitFirstGrade() {
  const { userAnswer, userBlanks } = currentUserAnswer()
  if (!userAnswer && manualScoreVal.value === null) { message.warning('请先填写答案后再提交判卷'); return }
  busy.value = true
  try {
    const body: any = { questionId: props.question.id, userAnswer, paperId: props.paperId || undefined, overwrite: overwriteFirst.value }
    if (userBlanks) body.userBlanks = userBlanks
    if (manualScoreVal.value !== null && manualScoreVal.value !== undefined && props.question.qType === 'essay') {
      body.manualScore = manualScoreVal.value
    }
    gradeResult.value = await studyApi.grade(body)
    if (gradeResult.value?.alreadyGraded) {
      message.info('该题已有首刷档案。若要覆盖重判请勾选「覆盖已有首刷档案」；若只是二刷请切到「错题复现」模式（不影响首刷）。')
    } else {
      message.success('判卷完成' + (gradeResult.value?.pdfReport ? '，已生成 PDF 批改报告' : ''))
    }
    emit('updated')
  } catch {} finally { busy.value = false }
}

async function doManualScore() {
  if (manualScoreVal.value === null || manualScoreVal.value === undefined) { message.warning('请输入核定分数'); return }
  busy.value = true
  try {
    await studyApi.manualScore({ questionId: props.question.id, score: manualScoreVal.value, userAnswer: essayText.value || choiceLetter.value || fillText.value, paperId: props.paperId || undefined })
    message.success('手动核定分数已写入首刷档案')
    overwriteFirst.value = true
    emit('updated')
  } finally { busy.value = false }
}

async function submitDrill(skip = false) {
  busy.value = true
  try {
    if (skip) {
      await studyApi.drillSkip({ questionId: props.question.id, viewId: props.viewId || undefined })
      message.success('本轮已标跳过（可随时点「撤回跳过」）')
    } else {
      const content = drillContent.value.trim() || (props.question.qType === 'choice' ? choiceLetter.value : fillText.value || essayText.value)
      const body: any = { questionId: props.question.id, viewId: props.viewId || undefined, contentMd: content, images: drillImages.value }
      if (drillManual.value === 'OK' || drillManual.value === 'WRONG') body.manualResult = drillManual.value
      await studyApi.drillSubmit(body)
      message.success('复现提交完成（复核结论仅写入复现历史，不影响首刷档案）')
      showHistory.value = true
      await loadAttempts()
    }
    emit('updated')
  } catch {} finally { busy.value = false }
}

async function undoSkip() {
  await studyApi.resetState(props.question.id, props.viewKey || undefined)
  message.success('已撤回跳过标记')
  emit('updated')
}

async function loadAttempts() {
  loadingAttempts.value = true
  try { attempts.value = await studyApi.attempts(props.question.id) } catch {} finally { loadingAttempts.value = false }
}

async function openReport() {
  const res = await studyApi.generateReport({ questionIds: [props.question.id], viewId: props.viewId || undefined, paperId: props.paperId || undefined })
  if (res?.url) window.open(res.url, '_blank')
}
</script>

<template>
  <div class="pq-card paper-card">
    <div class="pq-head">
      <div class="pq-meta">
        <NTag size="tiny" type="info" :bordered="false">{{ question.qid }}</NTag>
        <NTag size="tiny" :bordered="false">{{ question.qType === 'choice' ? '选择题' : question.qType === 'fill' ? '填空题' : '主观题' }}</NTag>
        <span class="muted-sm">满分 {{ question.maxScore }} 分</span>
        <span v-if="question.chapterName" class="muted-sm">· {{ question.chapterName }}</span>
        <NTag v-if="mode === 'drill'" size="tiny" :bordered="false" :type="(drillStatusInfo.type as any)">{{ drillStatusInfo.t }}</NTag>
        <NTag v-else-if="question.first?.graded" size="tiny" :bordered="false" :type="question.first.isOk ? 'success' : 'error'">首刷 {{ question.first.score }}/{{ question.maxScore }}</NTag>
      </div>
      <div v-for="t in (question.tags || [])" :key="t.id" class="tag-chip" :style="{ background: (t.color || '#224d48') + '1c', color: t.color || 'var(--brand)' }">{{ t.name }}</div>
    </div>

    <div class="pq-stem">
      <MarkdownView :text="question.stemMd" />
    </div>

    <!-- 作答区：研习模式 -->
    <div v-if="mode === 'study'" class="answer-area">
      <div v-if="question.qType === 'choice'" class="opt-grid">
        <div v-for="o in opts" :key="o.label" class="opt-choice" :class="{ picked: choiceLetter === o.label }" @click="choiceLetter = o.label">
          <span class="opt-letter">{{ o.label }}</span>
          <MarkdownView :text="o.text" compact />
        </div>
      </div>
      <NInput v-else-if="question.qType === 'fill'" v-model:value="fillText" placeholder="填写答案；多空用分号或换行分隔（判分只按空对错给满分或 0）" size="small" style="max-width:520px" />
      <template v-else>
        <NInput v-model:value="essayText" type="textarea" :rows="4" placeholder="输入你的主观题作答过程（支持 Markdown）…" />
        <div style="display:flex; align-items:center; gap:8px; margin-top:8px; flex-wrap:wrap">
          <span class="muted-sm">或手动核定分：</span>
          <NInputNumber v-model:value="manualScoreVal" :min="0" :max="question.maxScore" :step="1" size="small" placeholder="分数" style="width:120px" />
          <NButton size="tiny" tertiary @click="doManualScore">手动给分</NButton>
        </div>
      </template>

      <div style="display:flex; align-items:center; justify-content:space-between; margin-top:12px; flex-wrap:wrap; gap:8px">
        <label style="display:flex; align-items:center; gap:6px; font-size:12px; color:var(--ink-secondary)">
          <input type="checkbox" v-model="overwriteFirst" /> 覆盖已有首刷档案（二刷不建议覆盖）
        </label>
        <NSpace size="small">
          <NButton size="small" tertiary @click="openReport">PDF 报告</NButton>
          <NButton type="primary" size="small" :loading="busy" @click="submitFirstGrade">提交判卷</NButton>
        </NSpace>
      </div>

      <NAlert v-if="gradeResult && !gradeResult.alreadyGraded" type="info" :bordered="false" style="margin-top:10px">
        <div style="font-weight:600; margin-bottom:4px">判卷得分：{{ gradeResult.score ?? gradeResult.record?.got_score ?? '—' }} 分</div>
        <div v-if="gradeResult.comment || gradeResult.note || gradeResult.reviewDetail?.comment" style="font-size:12.5px">{{ gradeResult.comment || gradeResult.note || gradeResult.reviewDetail?.comment }}</div>
      </NAlert>
    </div>

    <!-- 作答区：复现模式 -->
    <div v-else class="answer-area">
      <div v-if="question.qType === 'choice' && !drillContent" class="opt-grid" style="margin-bottom:8px">
        <div v-for="o in opts" :key="o.label" class="opt-choice" :class="{ picked: choiceLetter === o.label }" @click="choiceLetter = o.label">
          <span class="opt-letter">{{ o.label }}</span>
          <MarkdownView :text="o.text" compact />
        </div>
      </div>
      <NInput v-model:value="drillContent" type="textarea" :rows="3" placeholder="复现作答：可写选项字母/解题过程 Markdown（也可直接上传作答图片由 AI 读图判题）" size="small" style="margin-bottom:8px" />
      <ImageAnswerInput v-model="drillImages" />

      <div style="display:flex; justify-content:space-between; align-items:center; margin-top:10px; flex-wrap:wrap; gap:8px">
        <NSpace size="small" align="center">
          <span class="muted-sm">复核方式：</span>
          <NTag v-if="drillManual" size="tiny" closable :type="drillManual === 'OK' ? 'success' : 'error'" @close="drillManual = null">
            {{ drillManual === 'OK' ? '手动判对' : '手动判错' }}
          </NTag>
          <NButton v-if="!drillManual" size="tiny" quaternary @click="drillManual = 'OK'">手动判对</NButton>
          <NButton v-if="!drillManual" size="tiny" quaternary @click="drillManual = 'WRONG'">手动判错</NButton>
        </NSpace>
        <NSpace size="small">
          <NButton size="small" secondary type="warning" :loading="busy" @click="submitDrill(true)">本轮跳过</NButton>
          <NButton v-if="question.drillStatus === 'SKIP'" size="small" tertiary @click="undoSkip">撤回跳过</NButton>
          <NButton type="primary" size="small" :loading="busy" @click="submitDrill(false)">提交复现判题</NButton>
        </NSpace>
      </div>

      <div style="margin-top:8px">
        <NButton size="tiny" quaternary @click="showHistory = !showHistory; if (showHistory && !attempts.length) loadAttempts()">
          {{ showHistory ? '收起复现历史' : '查看复现历史与 AI 复核记录' }}
        </NButton>
      </div>
      <div v-if="showHistory" class="history-box">
        <div v-if="loadingAttempts" class="muted-sm">加载中…</div>
        <div v-else-if="attempts.length" style="display:flex; flex-direction:column; gap:8px">
          <div v-for="att in attempts" :key="att.id" class="attempt-item">
            <div style="display:flex; gap:8px; align-items:center; margin-bottom:4px">
              <NTag size="tiny" :bordered="false" :type="att.verdict === 'OK' ? 'success' : att.verdict === 'WRONG' ? 'error' : 'warning'">{{ att.verdict }}</NTag>
              <span class="muted-sm">{{ att.created_at }}</span>
            </div>
            <MarkdownView v-if="att.content_md" :text="att.content_md" compact />
            <div v-if="att.ai_review_json" class="muted-sm" style="white-space:pre-wrap; margin-top:4px; font-size:11.5px">{{ typeof att.ai_review_json === 'string' ? att.ai_review_json.slice(0, 600) : JSON.stringify(att.ai_review_json).slice(0, 600) }}</div>
          </div>
        </div>
        <div v-else class="muted-sm">暂无历史记录</div>
      </div>
    </div>

    <!-- 答案与解析 -->
    <NCollapse style="margin-top:12px">
      <NCollapseItem title="参考答案与解析" name="ans">
        <div class="ans-block">
          <div class="sec-h">参考答案</div>
          <MarkdownView :text="question.answerMd" />
        </div>
        <div v-if="question.analysisMd" class="ans-block">
          <div class="sec-h">文字解析</div>
          <MarkdownView :text="question.analysisMd" />
        </div>
      </NCollapseItem>
    </NCollapse>
  </div>
</template>

<style scoped>
.pq-card { padding: 16px 20px; }
.pq-head { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 10px; }
.pq-meta { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.pq-stem { padding-bottom: 6px; }
.answer-area { margin-top: 12px; padding: 12px 14px; background: var(--paper-bg-soft); border-radius: 10px; border: 1px solid var(--border-soft); }
.opt-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; margin-bottom: 8px; }
.opt-choice { display: flex; align-items: flex-start; gap: 8px; padding: 8px 10px; background: var(--paper-card); border: 1.5px solid var(--border-soft); border-radius: 8px; cursor: pointer; }
.opt-choice.picked { border-color: var(--brand); background: var(--brand-soft); }
.opt-letter { width: 22px; height: 22px; border-radius: 50%; background: var(--brand); color: #fff; font-size: 12px; font-weight: 700; display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
.ans-block { margin-bottom: 10px; }
.sec-h { font-weight: 600; font-size: 12.5px; color: var(--brand); margin-bottom: 4px; }
.history-box { margin-top: 6px; padding: 10px; background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 8px; }
.attempt-item { padding: 8px; border-bottom: 1px dashed var(--border-soft); }
.attempt-item:last-child { border-bottom: none; }
@media (max-width: 760px) { .opt-grid { grid-template-columns: 1fr; } }
</style>
