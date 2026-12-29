<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import {
  NButton, NTag, NText, NSkeleton, NAlert, NEmpty, NCollapseTransition, NModal, NRadioGroup, NRadioButton, NInput, useMessage,
} from 'naive-ui'
import { dailyApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import { useDanger, refreshTick } from '@/composables/useDanger'
import DailyLibraryPanel from '@/components/DailyLibraryPanel.vue'

const message = useMessage()
const auth = useAuthStore()
const { dangerConfirm } = useDanger()

const data = ref<any>(null)
const initialLoading = ref(true)
const switching = ref(false)
const loadError = ref('')
const genError = ref('')
const showDetail = ref(false)
const drawerShow = ref(false)
const checkingCurrent = ref(false)
const fbModalShow = ref(false)
const fbAdviceLoading = ref(false)
const fbSubmitting = ref(false)
const fbForm = reactive({ verdict: 'ok' as 'ok' | 'suspect', note: '' })

function openFeedback() {
  if (!line.value || line.value.isMine) return
  fbForm.verdict = (line.value.myFeedbackVerdict || (line.value.verified ? 'ok' : 'suspect')) as 'ok' | 'suspect'
  fbForm.note = line.value.myFeedbackNote || ''
  fbModalShow.value = true
}

async function runFeedbackAdvice() {
  if (!line.value || fbAdviceLoading.value) return
  fbAdviceLoading.value = true
  try {
    const r: any = await dailyApi.checkAdvice(line.value.id)
    fbForm.verdict = r.verdict === 'ok' ? 'ok' : 'suspect'
    if (r.reason) fbForm.note = r.reason
    message.info('AI 参考核对已生成（未改动公共句状态），可修改后提交为你的核对意见')
  } catch { /* 拦截器提示 */ } finally {
    fbAdviceLoading.value = false
  }
}

async function submitFeedback() {
  if (!line.value || fbSubmitting.value) return
  if (fbForm.verdict === 'suspect' && !fbForm.note.trim()) {
    message.warning('选择「存疑有误」时请简要填写具体疑点或正确出处')
    return
  }
  fbSubmitting.value = true
  try {
    const updated: any = await dailyApi.submitFeedback(line.value.id, { verdict: fbForm.verdict, note: fbForm.note.trim() })
    if (data.value?.line?.id === line.value.id) data.value = { ...data.value, line: updated }
    fbModalShow.value = false
    message.success('已提交你的核对意见，管理员核实后会更新公共句状态')
  } catch { /* 拦截器提示 */ } finally {
    fbSubmitting.value = false
  }
}

const line = computed(() => data.value?.line || null)
const draw = computed(() => data.value?.draw || null)
const canWrite = computed(() => auth.hasPerm('content:write'))
const canAi = computed(() => auth.hasPerm('ai:use'))
const canCheckCurrent = computed(() => canAi.value && !!line.value && !line.value.verified && !!(line.value.isMine || canWrite.value))

async function loadToday(silent = false) {
  if (!silent) initialLoading.value = true
  loadError.value = ''
  try {
    const r: any = await dailyApi.today()
    data.value = r
    genError.value = r?.genError || ''
    showDetail.value = false
  } catch (e: any) {
    if (!silent) loadError.value = e?.message || '每日一句加载失败'
  } finally {
    if (!silent) initialLoading.value = false
  }
}

async function nextLine() {
  if (switching.value) return
  switching.value = true
  genError.value = ''
  try {
    const r: any = await dailyApi.next()
    data.value = r
    genError.value = r?.genError || ''
    showDetail.value = false
  } catch { /* 全局请求拦截器已弹出错误提示 */ } finally {
    switching.value = false
  }
}

async function checkCurrent() {
  if (!line.value || checkingCurrent.value) return
  checkingCurrent.value = true
  try {
    await dailyApi.check({ ids: [line.value.id], scope: line.value.isMine ? 'mine' : 'public' })
    await loadToday(true)
    if (line.value.verified) message.success('出处核对通过，已标为已核')
    else message.warning(line.value.checkNote || '核对后仍有疑点，保留待核')
  } catch { /* 拦截器提示 */ } finally {
    checkingCurrent.value = false
  }
}

function onLibraryChanged() {
  loadToday(true)
}

watch(refreshTick, () => loadToday(true))
onMounted(() => loadToday())
</script>

<template>
  <div class="dq-card">
    <div class="dq-head">
      <div class="dq-title-wrap">
        <h3 class="dq-title">每日一句</h3>
        <NText v-if="draw" depth="3" class="dq-seq-note">
          {{ draw.seq === 1 ? '今日首句' : `第 ${draw.seq} 句` }} · {{ draw.from === 'ai' ? 'AI 现写' : '句库抽取' }}
        </NText>
      </div>
      <div class="dq-actions">
        <NButton
          size="small" type="primary" secondary
          :loading="switching" :disabled="switching || initialLoading || !line"
          @click="nextLine"
        >换一句</NButton>
        <NButton size="small" quaternary @click="drawerShow = true">句库与我的句子</NButton>
      </div>
    </div>

    <NSkeleton v-if="initialLoading" :sharp="false" :repeat="3" text style="margin: 22px 0" />
    <div v-else-if="loadError" class="dq-empty">
      <NEmpty description="今日一句加载失败" size="small">
        <template #extra><NButton size="small" @click="loadToday()">重新加载</NButton></template>
      </NEmpty>
    </div>
    <div v-else-if="!line" class="dq-empty">
      <NEmpty description="当前抽句范围内暂时没有句子" size="small">
        <template #extra><NButton size="small" type="primary" @click="drawerShow = true">去添加私有句或调整抽句分类</NButton></template>
      </NEmpty>
    </div>

    <template v-else>
      <NAlert v-if="genError" type="warning" size="small" closable :show-icon="false" class="dq-gen-alert" @close="genError = ''">
        {{ genError }}
      </NAlert>

      <Transition name="dq-fade" mode="out-in">
        <div :key="(draw?.id || 0) + '-' + line.id" class="dq-switch">
          <div class="dq-body">
            <div class="dq-quote-mark" aria-hidden="true">“</div>
            <blockquote class="dq-text" :class="{ 'dq-text-long': line.text.length > 56 }">{{ line.text }}</blockquote>
            <div class="dq-meta">
              <div class="dq-from">
                <span v-if="line.characterName || line.source">—— {{ [line.characterName, line.source].filter(Boolean).join(' · ') }}</span>
              </div>
              <div class="dq-tags">
                <span v-if="line.categoryLabel" class="dq-cat-plain">{{ line.categoryLabel }}</span>
                <NTag v-if="line.isMine" size="tiny" type="primary" :bordered="false">我的</NTag>
                <NTag v-if="line.origin === 'ai'" size="tiny" type="info" :bordered="false">AI</NTag>
                <NTag size="small" :type="line.verified ? 'success' : 'warning'" :bordered="false">
                  {{ line.verified ? '已核' : '待核' }}
                </NTag>
              </div>
            </div>
          </div>

          <div v-if="!line.verified && line.checkNote" class="dq-check-note">核对疑点：{{ line.checkNote }}</div>

          <div v-if="draw?.comment" class="dq-comment">
            <span class="dq-comment-label">今日短评</span>
            <span class="dq-comment-text">{{ draw.comment }}</span>
          </div>

          <div class="dq-foot">
            <div class="dq-foot-left">
              <NButton
                v-if="line.originalText || line.note" text size="tiny"
                @click="showDetail = !showDetail"
              >{{ showDetail ? '收起原文与背景' : '展开原文与背景' }}</NButton>
            </div>
            <div class="dq-foot-right" style="display:flex; align-items:center; gap:8px">
              <span v-if="!line.isMine && (line.feedbackOk || line.feedbackSuspect)" class="dq-fb-summary">
                {{ [line.feedbackOk ? line.feedbackOk + ' 人确认无误' : '', line.feedbackSuspect ? line.feedbackSuspect + ' 人存疑' : ''].filter(Boolean).join(' · ') }}
              </span>
              <NButton v-if="canCheckCurrent" text size="tiny" type="warning" :loading="checkingCurrent" :disabled="checkingCurrent" @click="checkCurrent">AI 核对这句</NButton>
              <NButton v-if="!line.isMine" text size="tiny" type="primary" @click="openFeedback">核对 / 反馈</NButton>
            </div>
          </div>

          <NCollapseTransition>
            <div v-show="showDetail" class="dq-detail">
              <div v-if="line.originalText" class="dq-detail-row">
                <span class="dq-detail-k">原文</span>
                <span class="dq-detail-orig">{{ line.originalText }}</span>
              </div>
              <div v-if="line.note" class="dq-detail-row">
                <span class="dq-detail-k">背景</span>
                <span class="dq-detail-v">{{ line.note }}</span>
              </div>
            </div>
          </NCollapseTransition>
        </div>
      </Transition>
    </template>

    <NModal v-model:show="fbModalShow" preset="card" title="核对这句公共句" style="width: min(500px, 94vw)" :bordered="false">
      <template v-if="line">
        <blockquote style="margin:0 0 8px; font-family: var(--font-serif); font-size:16px; line-height:1.7">{{ line.text }}</blockquote>
        <div class="dq-from" style="margin-bottom:12px">{{ [line.characterName, line.source].filter(Boolean).join(' · ') || '未注明角色/出处' }}</div>
        <NAlert type="info" :bordered="false" size="small" style="margin-bottom:12px">
          普通用户可参与核对并提交核对意见，但不会直接改动全站「已核」标记；管理员核实（或 AI 核对）后公共句状态才更新。
        </NAlert>
        <div v-if="canAi" style="margin-bottom:12px">
          <NButton size="small" secondary :loading="fbAdviceLoading" @click="runFeedbackAdvice">AI 帮我核对（参考结论自动填入下方）</NButton>
        </div>
        <NRadioGroup v-model:value="fbForm.verdict" size="small" style="margin-bottom:10px">
          <NRadioButton value="ok">确认无误</NRadioButton>
          <NRadioButton value="suspect">存疑 / 有误</NRadioButton>
        </NRadioGroup>
        <NInput
          v-model:value="fbForm.note" type="textarea" :autosize="{ minRows: 3, maxRows: 5 }"
          :placeholder="fbForm.verdict === 'suspect' ? '请写明疑点或正确出处（必填），例如：角色写错了，这句实际出自……' : '核对依据（可选），例如：与官方设定集第 X 条一致'"
        />
        <div v-if="line.feedbacks?.length" style="margin-top:12px; border-top:1px solid var(--border-soft); padding-top:8px; max-height:160px; overflow:auto">
          <div style="font-size:12px; color:var(--ink-muted); margin-bottom:6px">最近的公开核对意见</div>
          <div v-for="(fb, idx) in line.feedbacks.slice(0, 5)" :key="idx" style="font-size:12px; margin-bottom:5px; line-height:1.5">
            <NTag size="tiny" :type="fb.verdict === 'ok' ? 'success' : 'warning'" :bordered="false">{{ fb.verdict === 'ok' ? '无误' : '存疑' }}</NTag>
            <span style="margin: 0 6px">{{ fb.userName }}</span>
            <span>{{ fb.note || '（未附说明）' }}</span>
          </div>
        </div>
      </template>
      <template #footer>
        <div style="display:flex; justify-content:flex-end; gap:8px">
          <NButton size="small" @click="fbModalShow = false">取消</NButton>
          <NButton size="small" type="primary" :loading="fbSubmitting" @click="submitFeedback">提交核对意见</NButton>
        </div>
      </template>
    </NModal>

    <DailyLibraryPanel v-model:show="drawerShow" @saved="onLibraryChanged" />
  </div>
</template>

<style scoped>
.dq-card { padding: 20px 22px; position: relative; }
.dq-head { display: flex; justify-content: space-between; align-items: center; gap: 10px; margin-bottom: 10px; }
.dq-title-wrap { display: flex; flex-direction: column; align-items: flex-start; gap: 3px; min-width: 0; flex: 1 1 auto; }
.dq-title { font-family: var(--font-serif); font-size: 17px; margin: 0; color: var(--ink-primary); letter-spacing: 1px; }
.dq-seq-note { font-size: 12px; white-space: nowrap; }
.dq-actions { display: flex; gap: 6px; flex-shrink: 0; }
.dq-body { position: relative; padding: 8px 0 4px; }
.dq-quote-mark { font-family: Georgia, serif; font-size: 52px; line-height: 1; color: var(--brand); opacity: .22; height: 26px; user-select: none; }
.dq-text { margin: 2px 0 0; padding: 0; border: 0; font-family: var(--font-serif); font-size: 20px; line-height: 1.78; color: var(--ink-primary); letter-spacing: .3px; }
.dq-text-long { font-size: 17.5px; }
.dq-meta { margin-top: 14px; display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
.dq-from { font-size: 13px; color: var(--ink-secondary); }
.dq-tags { display: flex; align-items: center; gap: 6px; }
.dq-cat-plain { font-size: 12px; color: var(--ink-muted); margin-right: 2px; }
.dq-fb-summary { font-size: 12px; color: var(--ink-muted); }
.dq-check-note { margin-top: 8px; font-size: 12px; color: var(--st-part-text); }
.dq-gen-alert { margin: 8px 0 12px; }
.dq-comment { margin-top: 16px; padding: 2px 0 2px 12px; border-left: 2px solid var(--brand-border); display: flex; flex-direction: column; gap: 4px; }
.dq-comment-label { font-size: 11.5px; color: var(--brand); letter-spacing: 1px; font-weight: 600; }
.dq-comment-text { font-family: var(--font-serif); font-size: 14.5px; line-height: 1.7; color: var(--ink-secondary); }
.dq-foot { margin-top: 14px; min-height: 22px; display: flex; justify-content: space-between; align-items: center; }
.dq-detail { margin-top: 10px; padding-top: 10px; border-top: 1px solid var(--border-soft); display: flex; flex-direction: column; gap: 8px; }
.dq-detail-row { display: flex; gap: 10px; font-size: 12.5px; line-height: 1.65; }
.dq-detail-k { flex-shrink: 0; color: var(--ink-muted); width: 28px; }
.dq-detail-orig { font-family: var(--font-serif); font-style: italic; color: var(--ink-secondary); word-break: break-word; }
.dq-detail-v { color: var(--ink-secondary); }
.dq-empty { padding: 16px 0; }
.dq-fade-enter-active, .dq-fade-leave-active { transition: opacity .2s ease, transform .2s ease; }
.dq-fade-enter-from { opacity: 0; transform: translateY(5px); }
.dq-fade-leave-to { opacity: 0; transform: translateY(-4px); }
</style>
