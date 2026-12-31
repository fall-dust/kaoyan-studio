<script setup lang="ts">
import { computed, getCurrentInstance, reactive, ref, watch } from 'vue'
import {
  NButton, NTag, NAlert, NModal, NInput, NEmpty, NSpace, NCollapseTransition, useMessage,
} from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import { dailyApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import { useDanger } from '@/composables/useDanger'

const props = defineProps<{ show: boolean; line: any | null }>()
const emit = defineEmits<{
  (e: 'update:show', v: boolean): void
  (e: 'updated', line: any): void
  (e: 'edit', line: any): void
}>()

const message = useMessage()
const auth = useAuthStore()
const { plainConfirm } = useDanger()
const instance = getCurrentInstance()

const isAdmin = computed(() => auth.hasPerm('content:write') || auth.hasPerm('system:admin'))
const canAi = computed(() => auth.hasPerm('ai:use'))
const canEmitEdit = computed(() => isAdmin.value && !!instance?.vnode.props?.onEdit)

const current = ref<any>(null)
const fbForm = reactive({ verdict: null as 'ok' | 'suspect' | null, note: '' })
// 核对结论：不默认预选，未选择时滑块隐藏
const verdictItems = [
  { value: 'ok' as const, label: '确认无误' },
  { value: 'suspect' as const, label: '存疑 / 有误' },
]
const fbAdviceLoading = ref(false)
const fbSubmitting = ref(false)
const fbWithdrawing = ref(false)
const fbResolving = ref(false)
const showHistory = ref(false)

function resetForm() {
  fbForm.verdict = (current.value?.myFeedbackVerdict || null) as 'ok' | 'suspect' | null
  fbForm.note = current.value?.myFeedbackNote || ''
  showHistory.value = false
}

watch(() => props.show, (v) => {
  if (v) {
    current.value = props.line ? { ...props.line } : null
    resetForm()
  }
})
watch(() => props.line?.id, (id, oldId) => {
  if (props.show && id !== oldId) {
    current.value = props.line ? { ...props.line } : null
    resetForm()
  }
})

const openItems = computed(() => (current.value?.feedbacks || []).filter((f: any) => f.status === 'open'))
const historyItems = computed(() => (current.value?.feedbacks || []).filter((f: any) => f.status !== 'open'))

function statusLabel(st: string) {
  return st === 'open' ? '待处理' : st === 'resolved' ? '已结案' : '已驳回'
}
function statusTagType(st: string): 'warning' | 'success' | 'default' {
  return st === 'open' ? 'warning' : st === 'resolved' ? 'success' : 'default'
}

async function runAdvice() {
  if (!current.value || fbAdviceLoading.value) return
  fbAdviceLoading.value = true
  try {
    const r: any = await dailyApi.checkAdvice(current.value.id)
    fbForm.verdict = r.verdict === 'ok' ? 'ok' : 'suspect'
    if (r.reason) {
      const existing = fbForm.note.trim()
      if (!existing) fbForm.note = r.reason
      else if (!existing.includes(r.reason)) fbForm.note = (existing + '\nAI 参考：' + r.reason).slice(0, 500)
    }
    message.info(fbForm.note.trim() ? '已参考 AI 结论填入（保留了你已写的内容，可修改后提交）' : '已参考 AI 结论填入，可修改后提交为你的核对意见')
  } catch { /* 拦截器提示 */ } finally {
    fbAdviceLoading.value = false
  }
}

function applyUpdated(updated: any) {
  current.value = updated
  emit('updated', updated)
}

async function submitFeedback() {
  if (!current.value || fbSubmitting.value) return
  if (!fbForm.verdict) {
    message.warning('请先主动选择「确认无误」或「存疑 / 有误」再提交（系统不默认预选结论）')
    return
  }
  if (fbForm.verdict === 'suspect' && !fbForm.note.trim()) {
    message.warning('选择「存疑有误」时请简要填写具体疑点或正确出处')
    return
  }
  fbSubmitting.value = true
  try {
    const updated: any = await dailyApi.submitFeedback(current.value.id, { verdict: fbForm.verdict, note: fbForm.note.trim() })
    applyUpdated(updated)
    message.success('已提交你的核对意见，管理员处理后可在本弹窗查看进度')
  } catch { /* 拦截器提示 */ } finally {
    fbSubmitting.value = false
  }
}

function withdrawMine() {
  if (!current.value || fbWithdrawing.value) return
  const lineId = current.value.id
  plainConfirm(
    '撤回我的核对意见？',
    '撤回后你的这条核对记录与说明将被删除，不再计入待处理反馈统计；公共句当前的已核状态保持不变。',
    async () => {
      fbWithdrawing.value = true
      try {
        const updated: any = await dailyApi.withdrawFeedback(lineId)
        applyUpdated(updated)
        resetForm()
        message.success('已撤回你的核对意见')
      } catch { /* 拦截器提示 */ } finally {
        fbWithdrawing.value = false
      }
    },
    '确认撤回',
  )
}

function resolveOpen(action: 'adopt' | 'reject' | 'close') {
  if (!current.value || fbResolving.value || !openItems.value.length) return
  const lineId = current.value.id
  const n = openItems.value.length
  if (action === 'adopt') {
    plainConfirm(
      '采纳核对意见并标回待核？',
      `将把这句公共句标为「待核」，把存疑说明汇总写入核对疑点，并将当前 ${n} 条待处理意见全部结案。`,
      async () => doResolve(lineId, { action: 'adopt' }, '已采纳反馈：公共句已标回待核，相关意见已结案'),
      '采纳并转待核',
    )
  } else if (action === 'reject') {
    plainConfirm(
      '驳回这 ' + n + ' 条待处理意见？',
      '适用于核实后认为属于误报的情况：这些意见将标为「已驳回」并不再计入待处理人数；公共句当前已核状态不变（驳回不会把待核句自动升回已核）。',
      async () => doResolve(lineId, { action: 'reject' }, '已驳回待处理核对意见'),
      '确认驳回',
    )
  } else {
    plainConfirm(
      '结案全部 ' + n + ' 条待处理意见？',
      '适用于你已经通过编辑修正或 AI 复核处理完毕的情况：待处理意见将标为「已结案」并不再计入统计，公共句已核状态保持现状（如需恢复已核请在卡片上点「标为已核」）。',
      async () => doResolve(lineId, { action: 'close' }, '已将待处理意见结案'),
      '确认结案',
    )
  }
}

async function doResolve(lineId: number, payload: any, okMsg: string) {
  fbResolving.value = true
  try {
    const updated: any = await dailyApi.resolveFeedback(lineId, payload)
    applyUpdated(updated)
    message.success(okMsg)
  } catch { /* 拦截器提示 */ } finally {
    fbResolving.value = false
  }
}

function openEdit() {
  if (!current.value) return
  emit('edit', current.value)
}
</script>

<template>
  <NModal
    :show="show" @update:show="(v: boolean) => emit('update:show', v)"
    preset="card" :title="isAdmin ? '公共句核对与意见处理' : '核对这句公共句'"
    style="width: min(560px, 94vw)" :bordered="false"
  >
    <template v-if="current">
      <blockquote style="margin:0 0 6px; font-size:15px; line-height:1.7; font-family: var(--font-serif); color: var(--ink-primary)">{{ current.text }}</blockquote>
      <div style="margin-bottom:10px; font-size:12px; color: var(--ink-muted)">{{ [current.characterName, current.source].filter(Boolean).join(' · ') || '未注明角色/出处' }}</div>
      <NSpace :size="6" align="center" style="margin-bottom:12px">
        <NTag size="tiny" :type="current.verified ? 'success' : 'warning'" :bordered="false">{{ current.verified ? '已核' : '待核' }}</NTag>
        <NTag v-if="current.feedbackOk" size="tiny" type="success" :bordered="false">{{ current.feedbackOk }} 人确认无误（待处理）</NTag>
        <NTag v-if="current.feedbackSuspect" size="tiny" type="warning" :bordered="false">{{ current.feedbackSuspect }} 人反馈存疑（待处理）</NTag>
      </NSpace>

      <NAlert type="info" :bordered="false" size="small" style="margin-bottom:12px">
        <template v-if="isAdmin">
          待处理意见只有你看得到详情，普通用户彼此看不到昵称和备注。2 人及以上待处理存疑会自动把「已核」公共句降级为待核。
        </template>
        <template v-else>
          你提交的是给管理员的核对反馈，不直接改动全站「已核」标记；备注详情仅管理员可见，他人只看到匿名人数统计。同一句只保留你的最新一条，可随时撤回。
        </template>
      </NAlert>

      <!-- 提交/修改我的意见 -->
      <div style="border-top:1px solid var(--border-soft); padding-top:10px; margin-top:10px">
        <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
          <span style="font-size:13px; font-weight:600; color: var(--ink-primary)">{{ current.myFeedbackVerdict ? '修改我的核对意见' : '提交我的核对意见' }}</span>
          <NButton v-if="canAi" size="small" secondary :loading="fbAdviceLoading" @click="runAdvice">AI 帮我核对（参考填入）</NButton>
        </div>
        <SegmentedSlider v-model="fbForm.verdict" :items="verdictItems" style="margin-bottom:8px" />
        <div v-if="!fbForm.verdict" style="font-size:12px; color: var(--ink-muted); margin-bottom:8px">请主动选择核对结论（系统不默认预选，防止误点提交）</div>
        <NInput
          v-model:value="fbForm.note" type="textarea" :autosize="{ minRows: 3, maxRows: 5 }"
          :placeholder="fbForm.verdict === 'suspect' ? '请写明具体疑点或正确出处（必填，不能只填数字），例如：这句话是笛卡尔的名言，不是张良……' : '核对依据（可选），例如：与官方设定集第 X 条一致'"
        />
      </div>

      <!-- 管理员：完整工单列表与处置动作 -->
      <div v-if="isAdmin" style="margin-top:14px; border-top:1px solid var(--border-soft); padding-top:10px">
        <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
          <span style="font-size:13px; font-weight:600; color: var(--ink-primary)">待处理核对意见（{{ openItems.length }}）</span>
          <NButton v-if="canEmitEdit" size="tiny" secondary @click="openEdit">编辑句子内容 / 出处</NButton>
        </div>
        <div v-if="openItems.length" style="max-height:180px; overflow:auto">
          <div v-for="fb in openItems" :key="fb.id" style="padding:7px 10px; margin-bottom:6px; border-radius:6px; background: var(--paper-bg-soft); font-size:12px; line-height:1.55">
            <div style="display:flex; align-items:center; gap:6px; flex-wrap:wrap">
              <NTag size="tiny" :type="fb.verdict === 'ok' ? 'success' : 'warning'" :bordered="false">{{ fb.verdict === 'ok' ? '确认无误' : '存疑' }}</NTag>
              <span style="font-weight:600; color: var(--ink-primary)">{{ fb.userName }}</span>
              <NTag v-if="fb.mine" size="tiny" type="info" :bordered="false">本人</NTag>
              <span style="margin-left:auto; color: var(--ink-muted)">{{ fb.time }}</span>
            </div>
            <div style="margin-top:4px; color: var(--ink-primary)">{{ fb.note || '（未附说明）' }}</div>
          </div>
        </div>
        <div v-else style="font-size:12px; color: var(--ink-muted); margin-bottom:8px">当前没有待处理的核对意见。</div>
        <NSpace :size="8" style="margin-top:8px" :wrap="true">
          <NButton size="small" type="warning" secondary :disabled="!openItems.length" :loading="fbResolving" @click="resolveOpen('adopt')">采纳并标回待核</NButton>
          <NButton size="small" type="primary" secondary :disabled="!openItems.length" :loading="fbResolving" @click="resolveOpen('close')">已修正/复核无误，结案</NButton>
          <NButton size="small" type="error" quaternary :disabled="!openItems.length" :loading="fbResolving" @click="resolveOpen('reject')">驳回误报</NButton>
        </NSpace>

        <div v-if="historyItems.length" style="margin-top:10px">
          <NButton size="tiny" text type="primary" @click="showHistory = !showHistory">{{ showHistory ? '收起' : '查看' }}已处理历史（{{ historyItems.length }}）</NButton>
          <NCollapseTransition>
            <div v-show="showHistory" style="max-height:160px; overflow:auto; margin-top:6px">
              <div v-for="fb in historyItems" :key="fb.id" style="font-size:12px; line-height:1.5; margin-bottom:6px; color: var(--ink-muted)">
                <NTag size="tiny" :type="statusTagType(fb.status)" :bordered="false">{{ statusLabel(fb.status) }}</NTag>
                <span style="margin: 0 6px; color: var(--ink-primary)">{{ fb.userName }}</span>
                <NTag size="tiny" :type="fb.verdict === 'ok' ? 'success' : 'warning'" :bordered="false" style="margin-right:6px">{{ fb.verdict === 'ok' ? '无误' : '存疑' }}</NTag>
                <span>{{ fb.note || '（未附说明）' }}</span>
                <span v-if="fb.handleNote">（处理备注：{{ fb.handleNote }}）</span>
                <span style="margin-left:6px">{{ fb.time }}</span>
              </div>
            </div>
          </NCollapseTransition>
        </div>
      </div>

      <!-- 普通用户：只看自己的意见与处理进度，不看他人明细 -->
      <div v-else-if="current.myFeedbackVerdict" style="margin-top:14px; border-top:1px solid var(--border-soft); padding-top:10px">
        <div style="font-size:13px; font-weight:600; margin-bottom:6px; color: var(--ink-primary)">我的核对进度</div>
        <div style="padding:8px 10px; border-radius:6px; background: var(--paper-bg-soft); font-size:12px; line-height:1.6">
          <NTag size="tiny" :type="current.myFeedbackVerdict === 'ok' ? 'success' : 'warning'" :bordered="false">{{ current.myFeedbackVerdict === 'ok' ? '确认无误' : '存疑' }}</NTag>
          <NTag size="tiny" :type="statusTagType(current.myFeedbackStatus)" :bordered="false" style="margin-left:6px">{{ statusLabel(current.myFeedbackStatus) }}</NTag>
          <span style="margin-left:6px; color: var(--ink-muted)">{{ current.myFeedbackTime }}</span>
          <div style="margin-top:4px; color: var(--ink-primary)">{{ current.myFeedbackNote || '（未附说明）' }}</div>
        </div>
      </div>
      <NEmpty v-else style="margin-top:14px; padding:8px 0" size="small" description="你还没有对这句提交过核对意见" />
    </template>

    <template #footer>
      <div style="display:flex; justify-content:space-between; align-items:center; gap:8px; flex-wrap:wrap">
        <div>
          <NButton v-if="current?.myFeedbackVerdict" size="small" text type="error" :loading="fbWithdrawing" @click="withdrawMine">撤回我的意见</NButton>
        </div>
        <NSpace size="small">
          <NButton size="small" @click="emit('update:show', false)">关闭</NButton>
          <NButton size="small" type="primary" :loading="fbSubmitting" @click="submitFeedback">{{ current?.myFeedbackVerdict ? '更新我的意见' : '提交核对意见' }}</NButton>
        </NSpace>
      </div>
    </template>
  </NModal>
</template>
