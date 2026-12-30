<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted } from 'vue'
import { NButton, useNotification } from 'naive-ui'
import { useAppStore } from '@/stores/app'
import DailyLibraryPanel from '@/components/DailyLibraryPanel.vue'

/**
 * 全局后台任务桥接（挂载于 App.vue 的 NNotificationProvider / NMessageProvider 内）：
 * 1. 监听任务完成/失败跃迁事件，无论用户当前在哪个页面、抽屉是否关闭，都弹出全局持久通知，并提供「查看结果」一键直达；
 * 2. 托管全局唯一一份 <DailyLibraryPanel />，避免首页卡片/顶栏任务/通知各开各的抽屉导致状态不一致。
 */
const appStore = useAppStore()
const notification = useNotification()

const panelShow = computed({
  get: () => appStore.dailyPanelShow,
  set: (v: boolean) => { appStore.dailyPanelShow = v },
})

function openJobResult(task: any, bar: any) {
  const jobId = String(task.jobId || task.taskId || '').replace(/^daily-gen-/, '')
  bar?.destroy()
  appStore.openDailyLibrary('studio', jobId)
}

function notifyContent(lines: string[]) {
  return () => h('div', { style: 'display:flex;flex-direction:column;gap:4px;line-height:1.5;word-break:break-word' },
    lines.filter(Boolean).map(s => h('div', s)))
}

function onTaskFinished(e: Event) {
  const task: any = (e as CustomEvent).detail
  if (!task) return
  const jobId = String(task.jobId || task.taskId || '')
  if (task.status === 'FAILED') {
    const bar = notification.error({
      title: '后台任务失败：每日一句 AI 生成候选',
      content: notifyContent([
        task.subtitle || '',
        task.detail || task.error || '',
        '失败记录已保留，不会丢失，可随时查看重试。',
      ]),
      duration: 0,
      action: () => h(NButton, {
        size: 'small', type: 'primary', secondary: true,
        onClick: () => openJobResult(task, bar),
      }, { default: () => '查看详情 / 重试' }),
    })
  } else {
    const bar = notification.success({
      title: '每日一句 AI 候选已生成',
      content: notifyContent([
        task.subtitle || '',
        task.detail || '候选已生成，点击「查看结果」确认后入库',
      ]),
      duration: 15000,
      action: () => h(NButton, {
        size: 'small', type: 'primary',
        onClick: () => openJobResult(task, bar),
      }, { default: () => '查看结果' }),
    })
  }
  if (jobId) appStore.refreshBackgroundTasks().catch(() => {})
}

function onBridgeOpenLibrary(e: Event) {
  const d: any = (e as CustomEvent).detail || {}
  appStore.openDailyLibrary(d.tab || 'mine', d.jobId || '')
}

function onPanelSaved() {
  appStore.notifyDailySaved()
}

onMounted(() => {
  window.addEventListener('studio:bg-task-finished', onTaskFinished)
  window.addEventListener('studio:open-daily-library', onBridgeOpenLibrary)
})
onBeforeUnmount(() => {
  window.removeEventListener('studio:bg-task-finished', onTaskFinished)
  window.removeEventListener('studio:open-daily-library', onBridgeOpenLibrary)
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
</template>
