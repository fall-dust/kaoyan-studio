<script setup lang="ts">
import { ref } from 'vue'
import { NBadge, NButton, NPopconfirm, NPopover, NProgress, NTag, useMessage } from 'naive-ui'
import { useAppStore } from '@/stores/app'
import { tutorApi } from '@/api'
import AppIcon from '@/components/AppIcon.vue'

const appStore = useAppStore()
const message = useMessage()
const cancellingKey = ref('')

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
</script>

<template>
  <!-- 顶栏后台耗时任务进度入口：有任务运行时才显示，样式与撤回入口保持一致 -->
  <NPopover v-if="appStore.bgTasks.length" trigger="click" placement="bottom-end" :width="420" class="bg-task-popover">
    <template #trigger>
      <span class="bg-task-trigger-wrap" data-testid="background-task-entry">
        <NBadge :value="appStore.bgTasks.length" :max="99" :offset="[-2, 2]" type="info">
          <NButton quaternary circle size="small" title="后台任务进度（点击展开查看）" aria-label="后台任务进度（点击展开查看）">
            <template #icon><AppIcon name="Hourglass" :size="16" /></template>
          </NButton>
        </NBadge>
      </span>
    </template>
    <div class="bg-task-panel">
      <div class="bg-task-panel-head">
        <div class="bg-task-panel-title">
          <AppIcon name="Hourglass" :size="14" />
          <strong>后台任务进行中（{{ appStore.bgTasks.length }}）</strong>
        </div>
        <NTag size="tiny" :bordered="false" type="info">实时刷新</NTag>
      </div>
      <div class="bg-task-list">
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
          </div>
        </div>
      </div>
      <div class="bg-task-tip">任务在后台持续运行，关闭弹窗不影响；完成后入口自动消失。</div>
    </div>
  </NPopover>
</template>

<style scoped>
.bg-task-trigger-wrap { display: inline-flex; align-items: center; margin-right: 4px; }
.bg-task-panel-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; padding-bottom: 8px; border-bottom: 1px solid var(--border-soft); margin-bottom: 8px; font-size: 12.5px; color: var(--ink-primary); }
.bg-task-panel-title { display: flex; align-items: center; gap: 6px; }
.bg-task-list { display: flex; flex-direction: column; gap: 8px; max-height: 360px; overflow-y: auto; }
.bg-task-card { padding: 9px 10px; border: 1px solid var(--border-soft); border-radius: 8px; background: var(--surface-2, transparent); display: flex; flex-direction: column; gap: 5px; }
.bg-task-row { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.bg-task-title { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 13px; font-weight: 600; color: var(--ink-primary); }
.bg-task-count { flex-shrink: 0; font-size: 12px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }
.bg-task-sub { font-size: 12px; color: var(--ink-secondary); overflow: hidden; display: -webkit-box; -webkit-line-clamp: 1; -webkit-box-orient: vertical; line-height: 1.45; word-break: break-word; }
.bg-task-indeterminate { position: relative; height: 6px; border-radius: 999px; background: var(--border-soft); overflow: hidden; }
.bg-task-indeterminate span { position: absolute; top: 0; bottom: 0; width: 38%; border-radius: 999px; background: #5eb5a7; animation: bg-task-slide 1.4s ease-in-out infinite; }
@keyframes bg-task-slide { 0% { left: -38%; } 100% { left: 100%; } }
.bg-task-foot { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; }
.bg-task-detail { flex: 1; min-width: 0; font-size: 11.5px; color: var(--ink-muted); overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; line-height: 1.45; word-break: break-word; }
.bg-task-tip { margin-top: 8px; padding-top: 8px; border-top: 1px solid var(--border-soft); font-size: 11.5px; color: var(--ink-muted); line-height: 1.5; }
</style>