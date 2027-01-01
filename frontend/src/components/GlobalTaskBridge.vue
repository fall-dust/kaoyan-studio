<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { NButton, NDrawer, NDrawerContent, NEmpty, NSpin, NTag, useNotification } from 'naive-ui'
import { useRouter } from 'vue-router'
import { useAppStore } from '@/stores/app'
import { tutorApi } from '@/api'
import DailyLibraryPanel from '@/components/DailyLibraryPanel.vue'
import TutorPanel from '@/components/TutorPanel.vue'

/**
 * 全局后台任务桥接（挂载于 App.vue 的 NNotificationProvider / NMessageProvider 内）：
 * 1. 监听四类任务完成/失败/部分完成跃迁事件，按 kind 弹出对应标题与文案的全局通知，「查看结果」直达对应结果载体；
 * 2. 通过 BroadcastChannel + localStorage 去重，避免同时打开多个标签页时同一条完成通知重复弹窗；
 * 3. 托管全局唯一 DailyLibraryPanel、单题精讲 NDrawer（内嵌 TutorPanel，不跳研习卷故不影响浏览位置）与批量详情 NDrawer。
 */
const router = useRouter()
const appStore = useAppStore()
const notification = useNotification()

const panelShow = computed({
  get: () => appStore.dailyPanelShow,
  set: (v: boolean) => { appStore.dailyPanelShow = v },
})
const tutorDrawerShow = computed({
  get: () => appStore.tutorTaskDrawerShow,
  set: (v: boolean) => { appStore.tutorTaskDrawerShow = v },
})
const batchDrawerShow = computed({
  get: () => appStore.batchTaskDrawerShow,
  set: (v: boolean) => { appStore.batchTaskDrawerShow = v },
})

let notifyChannel: BroadcastChannel | null = null
try {
  if (typeof BroadcastChannel !== 'undefined') notifyChannel = new BroadcastChannel('kaoyan-bg-task-notify')
} catch { notifyChannel = null }

function alreadyNotified(key: string): boolean {
  if (!key) return false
  try {
    const raw = localStorage.getItem('ks-bg-notified:' + key)
    if (raw && Date.now() - Number(raw) < 10 * 60 * 1000) return true
  } catch { /* localStorage 不可用时退化为内存去重 */ }
  return false
}
function markNotified(key: string) {
  if (!key) return
  try { localStorage.setItem('ks-bg-notified:' + key, String(Date.now())) } catch { /* 忽略 */ }
  try { notifyChannel?.postMessage(key) } catch { /* 忽略 */ }
}

function openTaskResult(task: any, bar: any) {
  bar?.destroy()
  if (String(task?.kind || '') === 'ai_run') {
    appStore.markTaskSeen(task).catch(() => {})
    router.push({ path: '/ai/chat', query: { mode: 'draft', runId: String(task.taskId) } })
    return
  }
  appStore.openTaskResult(task)
}

function notifyContent(lines: string[]) {
  return () => h('div', { style: 'display:flex;flex-direction:column;gap:4px;line-height:1.5;word-break:break-word' },
    lines.filter(Boolean).map(s => h('div', s)))
}

const KIND_LABEL: Record<string, string> = {
  daily_gen_preview: '每日一句 AI 生成候选',
  daily_auto_check: '每日一句自动核对',
  tutor_run: '题目 AI 精讲',
  tutor_batch: '批量 AI 精讲',
  ai_run: 'AI 学习助手运行',
}
const ACTION_LABEL: Record<string, { ok: string; fail: string }> = {
  daily_gen_preview: { ok: '查看结果', fail: '查看详情 / 重试' },
  daily_auto_check: { ok: '查看句库', fail: '查看句库' },
  tutor_run: { ok: '查看精讲讲义', fail: '查看讲义 / 重试' },
  tutor_batch: { ok: '查看批次详情', fail: '查看批次 / 重试' },
}
/** 成功类任务完成通知的停留时长：8 秒后自动消失（失败/部分完成仍常驻，需人工处理，点按钮或手动关闭） */
const BG_TASK_OK_NOTIFY_MS = 8000

function onTaskFinished(e: Event) {
  const task: any = (e as CustomEvent).detail
  if (!task) return
  const kind = String(task.kind || 'daily_gen_preview')
  const dedupKey = `${task.key || kind}:${task.taskId}:${task.finishedAt || ''}`
  if (alreadyNotified(dedupKey)) return
  markNotified(dedupKey)

  const kindLabel = KIND_LABEL[kind] || '后台任务'
  const actionText = (ACTION_LABEL[kind] || { ok: '查看结果', fail: '查看详情' })
  const failed = task.status === 'FAILED'
  const partial = failed && !!task.partial

  if (failed) {
    const bar = notification[partial ? 'warning' : 'error']({
      title: partial ? `${kindLabel}：部分完成` : `后台任务失败：${kindLabel}`,
      content: notifyContent([
        task.subtitle || task.title || '',
        task.detail || task.error || '',
        '结果记录已保留在任务中心，可随时查看或重试。',
      ]),
      duration: 0, // 失败/部分完成常驻：需要用户看到原因并决定是否重试
      action: () => h(NButton, {
        size: 'small', type: partial ? 'warning' : 'primary', secondary: true,
        onClick: () => openTaskResult(task, bar),
      }, { default: () => actionText.fail }),
    })
  } else {
    const defaultOkDetail: Record<string, string> = {
      daily_gen_preview: '候选已生成，点击「查看结果」确认后入库',
      daily_auto_check: '专属句库核对完成，可查看各句核对状态',
      tutor_run: '精讲讲义已生成，点击查看讲义详情',
      tutor_batch: '批量精讲全部完成，点击查看批次详情',
      ai_run: 'AI 运行已完成，点击查看结果',
    }
    const bar = notification.success({
      title: `${kindLabel}${kind === 'daily_gen_preview' ? '已生成' : '已完成'}`,
      content: notifyContent([
        task.subtitle || '',
        task.detail || defaultOkDetail[kind] || '任务已完成',
      ]),
      duration: BG_TASK_OK_NOTIFY_MS,
      action: () => h(NButton, {
        size: 'small', type: 'primary',
        onClick: () => openTaskResult(task, bar),
      }, { default: () => actionText.ok }),
    })
  }
  appStore.refreshBackgroundTasks().catch(() => {})
}

function onBridgeOpenLibrary(e: Event) {
  const d: any = (e as CustomEvent).detail || {}
  appStore.openDailyLibrary(d.tab || 'mine', d.jobId || '')
}

function onPanelSaved() {
  appStore.notifyDailySaved()
}

/* ---- 批次详情抽屉（复用 tutorApi.batchDetail） ---- */
const batchLoading = ref(false)
const batchDetail = ref<any>(null)
let batchFetchSeq = 0

async function loadBatchDetail(batchId: number) {
  const seq = ++batchFetchSeq
  batchLoading.value = true
  try {
    const res = await tutorApi.batchDetail(batchId)
    if (seq === batchFetchSeq) batchDetail.value = res
  } catch {
    if (seq === batchFetchSeq) batchDetail.value = null
  } finally {
    if (seq === batchFetchSeq) batchLoading.value = false
  }
}

function batchItemTagType(st: string) {
  if (st === 'SUCCESS') return 'success'
  if (st === 'FAILED') return 'error'
  if (st === 'RUNNING' || st === 'PENDING') return 'info'
  return 'default'
}

function batchStateLabel(b: any) {
  if (!b) return ''
  const s = String(b.state || '')
  if (s === 'PARTIAL') return '部分完成'
  if (s === 'SUCCESS') return '已完成'
  if (s === 'FAILED') return '失败'
  if (s === 'RUNNING') return '进行中'
  return s
}

function itemStateLabel(st: string) {
  if (st === 'SUCCESS') return '成功'
  if (st === 'FAILED') return '失败'
  if (st === 'RUNNING') return '生成中'
  if (st === 'SKIPPED') return '已跳过'
  return st || '待处理'
}

function viewItemTutor(item: any) {
  if (item?.questionId) appStore.openTutorTask(Number(item.questionId))
}

onMounted(() => {
  window.addEventListener('studio:bg-task-finished', onTaskFinished)
  window.addEventListener('studio:open-daily-library', onBridgeOpenLibrary)
  if (notifyChannel) {
    notifyChannel.onmessage = (ev: MessageEvent) => {
      const key = String(ev.data || '')
      // 其他标签页已通知：本标签页本轮轮询若也拿到同一完成跃迁则不再重复弹（本地内存记录到 notified 集合由 appStore 处理）
      if (key) {
        try { localStorage.setItem('ks-bg-notified:' + key, String(Date.now())) } catch { /* 忽略 */ }
      }
    }
  }
})
onBeforeUnmount(() => {
  window.removeEventListener('studio:bg-task-finished', onTaskFinished)
  window.removeEventListener('studio:open-daily-library', onBridgeOpenLibrary)
  if (notifyChannel) { try { notifyChannel.close() } catch { /* 忽略 */ } notifyChannel = null }
})

watch(() => [appStore.batchTaskDrawerShow, appStore.tutorBatchId], ([show, id]) => {
  if (show && id) loadBatchDetail(Number(id))
})
</script>

<template>
  <DailyLibraryPanel
    v-model:show="panelShow"
    :initial-tab="appStore.dailyPanelTab"
    :job-id="appStore.dailyPanelJobId"
    :open-tick="appStore.dailyPanelTick"
    @saved="onPanelSaved"
  />

  <NDrawer v-model:show="tutorDrawerShow" placement="right" :width="780" resizable>
    <NDrawerContent
      :title="`题目 AI 精讲${appStore.tutorTaskQuestionId ? ' · #' + appStore.tutorTaskQuestionId : ''}`"
      closable
      body-content-style="padding: 0 22px 24px"
    >
      <TutorPanel
        v-if="appStore.tutorTaskQuestionId"
        :key="appStore.tutorTaskQuestionId"
        :question-id="appStore.tutorTaskQuestionId"
        @settled="appStore.refreshBackgroundTasks().catch(() => {})"
      />
    </NDrawerContent>
  </NDrawer>

  <NDrawer v-model:show="batchDrawerShow" placement="right" :width="680" resizable>
    <NDrawerContent
      :title="`批量 AI 精讲详情${appStore.tutorBatchId ? ' · 批次 #' + appStore.tutorBatchId : ''}`"
      closable
    >
      <NSpin :show="batchLoading">
        <div v-if="batchDetail" class="bt-batch-body">
          <div class="bt-batch-summary">
            <NTag :type="batchDetail.state === 'SUCCESS' ? 'success' : (batchDetail.state === 'PARTIAL' || batchDetail.state === 'FAILED' ? 'warning' : 'info')" size="small" :bordered="false">
              {{ batchStateLabel(batchDetail) }}
            </NTag>
            <span>共 {{ batchDetail.totalCount }} 题</span>
            <span style="color:var(--success-color,#18a058)">成功 {{ batchDetail.successCount }}</span>
            <span style="color:var(--error-color,#d03050)">失败 {{ batchDetail.failedCount }}</span>
            <span v-if="batchDetail.skippedCount">跳过 {{ batchDetail.skippedCount }}</span>
            <NButton size="tiny" quaternary type="primary" @click="appStore.tutorBatchId && loadBatchDetail(appStore.tutorBatchId)">刷新</NButton>
          </div>
          <div v-if="!batchDetail.items || !batchDetail.items.length" class="bt-empty"><NEmpty description="该批次暂无题目记录" /></div>
          <div v-for="it in (batchDetail.items || [])" :key="it.questionId || it.runId" class="bt-item">
            <div class="bt-item-main">
              <div class="bt-item-stem" :title="it.question?.stemBrief">
                {{ it.question?.stemBrief || ('题目 #' + it.questionId) }}
              </div>
              <div v-if="it.message && it.status === 'FAILED'" class="bt-item-err">{{ it.message }}</div>
            </div>
            <NTag size="tiny" :bordered="false" :type="batchItemTagType(it.status)">{{ itemStateLabel(it.status) }}</NTag>
            <NButton size="tiny" quaternary type="primary" @click="viewItemTutor(it)">查看精讲</NButton>
          </div>
        </div>
        <div v-else class="bt-empty"><NEmpty description="批次详情加载失败或已不存在" /></div>
      </NSpin>
    </NDrawerContent>
  </NDrawer>
</template>

<style scoped>
.bt-batch-body { display: flex; flex-direction: column; gap: 10px; }
.bt-batch-summary { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; font-size: 12.5px; color: var(--ink-secondary); padding-bottom: 10px; border-bottom: 1px solid var(--border-soft); }
.bt-item { display: flex; align-items: center; gap: 8px; padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 8px; }
.bt-item-main { flex: 1; min-width: 0; }
.bt-item-stem { font-size: 12.5px; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.bt-item-err { margin-top: 4px; font-size: 11.5px; color: var(--error-color, #d03050); word-break: break-word; }
.bt-empty { padding: 40px 0; display: flex; justify-content: center; }
</style>
