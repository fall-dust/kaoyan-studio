<script setup lang="ts">
import { computed, ref } from 'vue'
import { NBadge, NButton, NPopconfirm, NPopover, NProgress, NSpace, NTag, useMessage } from 'naive-ui'
import { useAppStore } from '@/stores/app'
import { dailyApi, tutorApi } from '@/api'
import AppIcon from '@/components/AppIcon.vue'

const appStore = useAppStore()
const message = useMessage()
const cancellingKey = ref('')
const popoverShow = ref(false)
const retryingJobId = ref('')
const deletingJobId = ref('')

const unreadRecentCount = computed(() => appStore.bgRecent.filter(r => !r.seen && r.status !== 'RUNNING').length)

async function cancelTask(task: any) {
  if (cancellingKey.value) return
  cancellingKey.value = task.key
  try {
    if (task.kind === 'tutor_batch') await tutorApi.cancelBatch(Number(task.taskId))
    else await tutorApi.cancel(Number(task.taskId))
    message.success('已取消该后台任务，已生成的内容会保留')
    await appStore.refreshBackgroundTasks()
  } catch (e: any) {
    message.error(e?.message || '取消后台任务失败')
  } finally {
    cancellingKey.value = ''
  }
}

function openResult(task: any) {
  const jobId = String(task.jobId || task.taskId || '')
  popoverShow.value = false
  appStore.openDailyLibrary('studio', jobId)
}

async function retryTask(task: any) {
  if (retryingJobId.value) return
  retryingJobId.value = task.taskId
  try {
    const p = task.params || {}
    const job: any = await dailyApi.startGenJob({
      categoryCode: p.categoryCode, count: Number(p.count || 1), theme: p.theme || undefined, targetScope: p.targetScope || 'mine',
    })
    message.success(job?.reused ? '已有正在运行的生成任务，已为你接上进度' : '已重新提交生成任务')
    await appStore.refreshBackgroundTasks()
    popoverShow.value = false
    appStore.openDailyLibrary('studio', String(job?.jobId || ''))
  } catch (e: any) {
    message.error(e?.message || '重试提交失败')
  } finally {
    retryingJobId.value = ''
  }
}

async function removeRecent(task: any) {
  if (deletingJobId.value) return
  deletingJobId.value = task.taskId
  try {
    await dailyApi.deleteGenJob(task.taskId)
    await appStore.refreshBackgroundTasks()
  } catch {
    message.warning('删除失败，请稍后重试')
  } finally {
    deletingJobId.value = ''
  }
}
</script>

<template>
  <!-- 顶栏后台任务中心：常驻入口，既看运行进度，也保留最近完成/失败结果与查看入口 -->
  <NPopover v-model:show="popoverShow" trigger="click" placement="bottom-end" :width="440" class="bg-task-popover">
    <template #trigger>
      <span class="bg-task-trigger-wrap" data-testid="background-task-entry">
        <NBadge
          :value="appStore.bgTasks.length || unreadRecentCount"
          :max="99"
          :dot="false"
          :show="appStore.bgTasks.length > 0 || unreadRecentCount > 0"
          :type="appStore.bgTasks.length ? 'info' : 'warning'"
          :offset="[-2, 2]"
        >
          <NButton quaternary circle size="small" title="后台任务中心（进行中与最近完成）" aria-label="后台任务中心（进行中与最近完成）">
            <template #icon><AppIcon name="Hourglass" :size="16" /></template>
          </NButton>
        </NBadge>
      </span>
    </template>
    <div class="bg-task-panel">
      <div class="bg-task-panel-head">
        <div class="bg-task-panel-title">
          <AppIcon name="Hourglass" :size="14" />
          <strong>后台任务中心</strong>
        </div>
        <NTag size="tiny" :bordered="false" type="info">{{ appStore.bgTasks.length ? `${appStore.bgTasks.length} 个运行中` : '后台持续运行' }}</NTag>
      </div>

      <div class="bg-section-title">进行中（{{ appStore.bgTasks.length }}）</div>
      <div v-if="appStore.bgTasks.length" class="bg-task-list">
        <div v-for="task in appStore.bgTasks" :key="task.key" class="bg-task-card">
          <div class="bg-task-row">
            <span class="bg-task-title" :title="task.title">{{ task.title }}</span>
            <span class="bg-task-count">{{ task.total ? `${task.done}/${task.total}` : (Number(task.percent) > 0 ? `${Math.round(Number(task.percent))}%` : '运行中') }}</span>
          </div>
          <div v-if="task.subtitle" class="bg-task-sub" :title="task.subtitle">{{ task.subtitle }}</div>
          <NProgress
            v-if="task.total > 0 || Number(task.percent) > 0"
            :percentage="Number(task.percent) || 0"
            :show-indicator="false"
            :height="6"
            status="info"
            :processing="true"
          />
          <div v-else class="bg-task-indeterminate"><span /></div>
          <div class="bg-task-foot">
            <span class="bg-task-detail" :title="task.detail">{{ task.detail }}</span>
            <NPopconfirm v-if="task.kind === 'tutor_batch' || task.kind === 'tutor_run'" @positive-click="cancelTask(task)">
              <template #trigger>
                <NButton size="tiny" quaternary type="error" :loading="cancellingKey === task.key">取消</NButton>
              </template>
              取消这个后台任务？已生成的步骤和内容会保留。
            </NPopconfirm>
            <NButton v-else-if="task.kind === 'daily_gen_preview'" size="tiny" quaternary type="primary" @click="openResult({ ...task, jobId: task.taskId })">查看</NButton>
          </div>
        </div>
      </div>
      <div v-else class="bg-empty-sm">当前没有正在运行的后台任务</div>

      <div class="bg-section-title bg-section-recent">
        <span>最近完成（{{ appStore.bgRecent.length }}）</span>
        <NTag v-if="unreadRecentCount" size="tiny" type="warning" :bordered="false">{{ unreadRecentCount }} 条未查看</NTag>
      </div>
      <div v-if="appStore.bgRecent.length" class="bg-task-list">
        <div v-for="task in appStore.bgRecent.slice(0, 6)" :key="task.key" class="bg-task-card" :class="{ 'bg-task-unread': !task.seen }">
          <div class="bg-task-row">
            <NSpace :size="6" align="center" style="min-width:0;overflow:hidden">
              <NTag size="tiny" :type="task.status === 'SUCCESS' ? 'success' : 'error'" :bordered="false" style="flex-shrink:0">
                {{ task.status === 'SUCCESS' ? '已完成' : '失败' }}
              </NTag>
              <span class="bg-task-title" :title="task.subtitle">{{ task.subtitle }}</span>
            </NSpace>
            <span class="bg-task-time">{{ String(task.finishedAt || '').slice(5, 16) }}</span>
          </div>
          <div class="bg-task-detail-full" :title="task.detail || task.error">{{ task.status === 'FAILED' ? (task.error || task.detail) : (task.detail || '候选已生成') }}</div>
          <div v-if="task.notice" class="bg-task-notice" :title="task.notice">{{ task.notice }}</div>
          <div class="bg-task-actions">
            <NButton size="tiny" type="primary" secondary @click="openResult(task)">
              {{ task.status === 'SUCCESS' ? '查看结果' : '查看详情' }}
            </NButton>
            <NButton size="tiny" quaternary :loading="retryingJobId === task.taskId" @click="retryTask(task)">
              <template #icon><AppIcon name="RotateCcw" :size="12" /></template>
              重试
            </NButton>
            <NButton size="tiny" quaternary circle title="删除此记录（不影响已入库句子）" :loading="deletingJobId === task.taskId" @click="removeRecent(task)">
              <template #icon><AppIcon name="Trash2" :size="12" /></template>
            </NButton>
          </div>
        </div>
      </div>
      <div v-else class="bg-empty-sm">暂无最近完成的生成任务</div>

      <div class="bg-task-tip">任务在后台持续运行，关闭弹窗或切换页面不影响；完成/失败会弹出全局通知，记录保留在「最近完成」中可随时查看。</div>
    </div>
  </NPopover>
</template>

<style scoped>
.bg-task-trigger-wrap { display: inline-flex; align-items: center; margin-right: 4px; }
.bg-task-panel-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; padding-bottom: 8px; border-bottom: 1px solid var(--border-soft); margin-bottom: 8px; font-size: 12.5px; color: var(--ink-primary); }
.bg-task-panel-title { display: flex; align-items: center; gap: 6px; }
.bg-section-title { display: flex; align-items: center; justify-content: space-between; font-size: 12px; font-weight: 600; color: var(--ink-secondary); margin: 6px 0 6px; }
.bg-section-recent { margin-top: 12px; padding-top: 10px; border-top: 1px solid var(--border-soft); }
.bg-task-list { display: flex; flex-direction: column; gap: 8px; max-height: 340px; overflow-y: auto; }
.bg-task-card { padding: 9px 10px; border: 1px solid var(--border-soft); border-radius: 8px; background: var(--surface-2, transparent); display: flex; flex-direction: column; gap: 5px; }
.bg-task-unread { border-color: var(--brand-border, var(--border-soft)); }
.bg-task-row { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.bg-task-title { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 12.5px; font-weight: 600; color: var(--ink-primary); }
.bg-task-time { flex-shrink: 0; font-size: 11px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }
.bg-task-count { flex-shrink: 0; font-size: 12px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }
.bg-task-sub { font-size: 12px; color: var(--ink-secondary); overflow: hidden; display: -webkit-box; -webkit-line-clamp: 1; -webkit-box-orient: vertical; line-height: 1.45; word-break: break-word; }
.bg-task-indeterminate { position: relative; height: 6px; border-radius: 999px; background: var(--border-soft); overflow: hidden; }
.bg-task-indeterminate span { position: absolute; top: 0; bottom: 0; width: 38%; border-radius: 999px; background: #5eb5a7; animation: bg-task-slide 1.4s ease-in-out infinite; }
@keyframes bg-task-slide { 0% { left: -38%; } 100% { left: 100%; } }
.bg-task-foot { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; }
.bg-task-detail { flex: 1; min-width: 0; font-size: 11.5px; color: var(--ink-muted); overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; line-height: 1.45; word-break: break-word; }
.bg-task-detail-full { font-size: 12px; color: var(--ink-secondary); line-height: 1.45; word-break: break-word; }
.bg-task-notice { font-size: 11px; color: var(--ink-muted); line-height: 1.45; overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.bg-task-actions { display: flex; align-items: center; gap: 6px; margin-top: 2px; }
.bg-empty-sm { font-size: 12px; color: var(--ink-muted); padding: 4px 2px 8px; }
.bg-task-tip { margin-top: 8px; padding-top: 8px; border-top: 1px solid var(--border-soft); font-size: 11.5px; color: var(--ink-muted); line-height: 1.5; }
</style>
