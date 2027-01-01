<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { NBadge, NButton, NCheckbox, NPopconfirm, NPopover, NProgress, NSelect, NSpace, NTag, useMessage } from 'naive-ui'
import { useRouter } from 'vue-router'
import { useAppStore } from '@/stores/app'
import { backgroundTaskApi } from '@/api'
import AppIcon from '@/components/AppIcon.vue'

const router = useRouter()
const appStore = useAppStore()
const message = useMessage()
const cancellingKey = ref('')
const popoverShow = ref(false)
const retryingKey = ref('')
const busyAction = ref(false)

const kindFilter = ref('')
const failedOnly = ref(false)
const kindOptions = [
  { label: '全部类型', value: '' },
  { label: '每日一句生成', value: 'daily_gen_preview' },
  { label: '自动核对', value: 'daily_auto_check' },
  { label: '单题精讲', value: 'tutor_run' },
  { label: '批量精讲', value: 'tutor_batch' },
  { label: 'AI 运行', value: 'ai_run' },
]

// 面板列表按「类型/状态」向服务端拉取：筛选在 SQL 内完成，不会受全局最近 20 条窗口影响
const recentList = ref<any[]>([])
const recentLimit = ref(20)
const recentLoading = ref(false)
const hasMoreRecent = computed(() => recentList.value.length >= recentLimit.value && recentLimit.value < 50)

const unreadRecentCount = computed(() => appStore.bgRecent.filter(r => !r.seen && r.status !== 'RUNNING').length)
const panelUnreadCount = computed(() => recentList.value.filter(t => !t.seen).length)
// 角标 = 运行中数量 + 最近完成未读数（运行中优先蓝色提示）
const badgeCount = computed(() => appStore.bgTasks.length + unreadRecentCount.value)

async function loadRecent() {
  recentLoading.value = true
  try {
    const list: any[] = await backgroundTaskApi
      .recent(recentLimit.value, failedOnly.value ? 'FAILED' : undefined, kindFilter.value || undefined)
      .then(r => (Array.isArray(r) ? r : []))
    recentList.value = list
  } catch {
    // 静默失败：保留上一次列表，后台轮询会继续刷新
  } finally {
    recentLoading.value = false
  }
}

async function refreshAll() {
  await Promise.all([appStore.refreshBackgroundTasks(), loadRecent()])
}

watch([kindFilter, failedOnly], () => {
  recentLimit.value = 20
  loadRecent()
})
watch(popoverShow, v => {
  // 打开面板立即拉取一次，避免最长 10 秒的空闲轮询延迟
  if (v) refreshAll()
})
onMounted(loadRecent)

function loadMore() {
  recentLimit.value = Math.min(50, recentLimit.value + 20)
  loadRecent()
}

async function cancelTask(task: any) {
  if (cancellingKey.value) return
  cancellingKey.value = task.key
  try {
    await backgroundTaskApi.cancel({ kind: task.kind, taskId: String(task.taskId) })
    message.success('已取消任务并回退到发起前')
    await refreshAll()
  } catch (e: any) {
    message.error(e?.message || '取消后台任务失败')
    await refreshAll()
  } finally {
    cancellingKey.value = ''
  }
}

function openResult(task: any) {
  popoverShow.value = false
  // 点开即视为已读：立刻消掉未读标记与计数，不必再回列表里找
  if (!task.seen) {
    task.seen = true
    backgroundTaskApi.markSeen({ kind: task.kind, taskId: String(task.taskId) }).catch(() => { task.seen = false })
  }
  if (task.kind === 'ai_run') {
    router.push({ path: '/ai/chat', query: { mode: 'draft', runId: String(task.taskId) } })
    return
  }
  appStore.openTaskResult(task)
}

async function retryTask(task: any) {
  if (retryingKey.value) return
  retryingKey.value = task.key
  try {
    const res: any = await backgroundTaskApi.retry({ kind: task.kind, taskId: String(task.taskId) })
    await refreshAll()
    popoverShow.value = false
    if (task.kind === 'daily_gen_preview') {
      message.success(res?.reused ? '已有同主题生成任务在运行，已为你接上进度' : '已重新提交生成任务')
      appStore.openDailyLibrary('studio', String(res?.jobId || res?.jobKey || ''))
    } else if (task.kind === 'tutor_run') {
      message.success('已从失败步骤重新发起精讲')
      appStore.openTaskResult({ ...task, seen: true })
    } else if (task.kind === 'tutor_batch') {
      message.success(`已重新提交 ${res?.retriedCount || ''} 道失败题目`)
    } else if (task.kind === 'ai_run') {
      message.success('已重试 AI 运行（已成功的步骤不会重跑）')
      router.push({ path: '/ai/chat', query: { mode: 'draft', runId: String(task.taskId) } })
    } else {
      message.success('已重新提交自动核对任务')
    }
  } catch (e: any) {
    message.error(e?.message || '重试提交失败')
  } finally {
    retryingKey.value = ''
  }
}

async function removeRecent(task: any) {
  if (busyAction.value) return
  busyAction.value = true
  try {
    await backgroundTaskApi.hide({ kind: task.kind, taskId: String(task.taskId) })
    await refreshAll()
  } catch (e: any) {
    message.warning(e?.message || '移除失败，请稍后重试')
  } finally {
    busyAction.value = false
  }
}

async function markAllSeen() {
  if (busyAction.value) return
  busyAction.value = true
  try {
    await backgroundTaskApi.markAllSeen()
    await refreshAll()
  } catch (e: any) {
    message.warning(e?.message || '标记已读失败，请稍后重试')
  } finally {
    busyAction.value = false
  }
}

async function clearRecent() {
  if (busyAction.value) return
  busyAction.value = true
  try {
    await backgroundTaskApi.clearRecent()
    await refreshAll()
    message.success('已清空最近完成列表')
  } catch (e: any) {
    message.warning(e?.message || '清空失败，请稍后重试')
  } finally {
    busyAction.value = false
  }
}
</script>

<template>
  <!-- 顶栏后台任务中心：四类后台任务统一进度、取消、查看、重试、已读与逻辑隐藏 -->
  <NPopover v-model:show="popoverShow" trigger="click" placement="bottom-end" :width="460" class="bg-task-popover">
    <template #trigger>
      <span class="bg-task-trigger-wrap" data-testid="background-task-entry">
        <NBadge
          :value="badgeCount"
          :max="99"
          :dot="false"
          :show="badgeCount > 0"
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
      <div v-if="appStore.bgTasks.length" class="bg-task-list bg-active-list">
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
            <NSpace :size="4" :wrap="false">
              <NButton size="tiny" quaternary type="primary" @click="openResult(task)">查看</NButton>
              <NPopconfirm @positive-click="cancelTask(task)">
                <template #trigger>
                  <NButton size="tiny" quaternary type="error" :loading="cancellingKey === task.key">取消</NButton>
                </template>
                取消这个后台任务？将终止并回退到发起前，不会在「最近完成」留下已取消记录。
              </NPopconfirm>
            </NSpace>
          </div>
        </div>
      </div>
      <div v-else class="bg-empty-sm">当前没有正在运行的后台任务</div>

      <div class="bg-section-title bg-section-recent">
        <span>最近完成（{{ recentList.length }}）</span>
        <NSpace :size="6" align="center">
          <NTag v-if="panelUnreadCount" size="tiny" type="warning" :bordered="false">{{ panelUnreadCount }} 条未读</NTag>
          <NButton size="tiny" quaternary type="primary" :disabled="!panelUnreadCount" :loading="busyAction" @click="markAllSeen">全部已读</NButton>
          <NPopconfirm @positive-click="clearRecent">
            <template #trigger>
              <NButton size="tiny" quaternary :disabled="!recentList.length">清空</NButton>
            </template>
            清空全部最近完成记录？仅不再在本列表显示，不影响已生成的讲义与已入库句子。
          </NPopconfirm>
        </NSpace>
      </div>
      <div class="bg-filter-bar">
        <NSelect v-model:value="kindFilter" :options="kindOptions" size="tiny" style="width: 132px" />
        <NCheckbox :checked="failedOnly" size="small" @update:checked="(v: boolean) => failedOnly = v">只看失败</NCheckbox>
      </div>
      <div v-if="recentList.length" class="bg-task-list">
        <div v-for="task in recentList" :key="task.key" class="bg-task-card" :class="{ 'bg-task-unread': !task.seen }">
          <div class="bg-task-row">
            <NSpace :size="6" align="center" style="min-width:0;overflow:hidden">
              <NTag v-if="!task.seen" size="tiny" type="warning" :bordered="false" style="flex-shrink:0">未读</NTag>
              <NTag v-if="task.partial" size="tiny" type="warning" :bordered="false" style="flex-shrink:0">部分完成</NTag>
              <NTag v-else size="tiny" :type="task.status === 'SUCCESS' ? 'success' : 'error'" :bordered="false" style="flex-shrink:0">
                {{ task.status === 'SUCCESS' ? '已完成' : '失败' }}
              </NTag>
              <span class="bg-task-title" :title="task.title || task.subtitle">{{ task.title || task.subtitle }}</span>
            </NSpace>
            <span class="bg-task-time">{{ String(task.finishedAt || '').slice(5, 16) }}</span>
          </div>
          <div v-if="task.subtitle" class="bg-task-sub" :title="task.subtitle">{{ task.subtitle }}</div>
          <div class="bg-task-detail-full" :title="task.detail || task.error">{{ task.status === 'FAILED' ? (task.error || task.detail) : (task.detail || '任务已完成') }}</div>
          <div v-if="task.notice" class="bg-task-notice" :title="task.notice">{{ task.notice }}</div>
          <div class="bg-task-actions">
            <NButton size="tiny" type="primary" secondary @click="openResult(task)">
              {{ task.status === 'SUCCESS' ? '查看结果' : '查看详情' }}
            </NButton>
            <NButton v-if="task.status === 'FAILED'" size="tiny" quaternary :loading="retryingKey === task.key" @click="retryTask(task)">
              <template #icon><AppIcon name="RotateCcw" :size="12" /></template>
              重试
            </NButton>
            <NPopconfirm @positive-click="removeRecent(task)">
              <template #trigger>
                <NButton size="tiny" quaternary circle style="margin-left:auto" title="移除该条记录（不影响已生成内容与已入库句子）">
                  <template #icon><AppIcon name="Trash2" :size="12" /></template>
                </NButton>
              </template>
              移除这条记录？仅不再在列表显示，不影响已生成的讲义与已入库句子。
            </NPopconfirm>
          </div>
        </div>
      </div>
      <div v-else class="bg-empty-sm">{{ recentLoading ? '加载中…' : ((kindFilter || failedOnly) ? '当前筛选条件下没有记录' : '暂无最近完成的后台任务记录') }}</div>
      <div v-if="hasMoreRecent" class="bg-more-recent">
        <NButton size="tiny" quaternary :loading="recentLoading" @click="loadMore">加载更多（最多 50 条）</NButton>
      </div>

      <div class="bg-task-tip">任务在后台持续运行，关闭弹窗或切换页面不影响；完成/失败/部分完成会弹出全局通知，取消的任务自动回退不保留卡片。</div>
    </div>
  </NPopover>
</template>

<style scoped>
.bg-task-trigger-wrap { display: inline-flex; align-items: center; margin-right: 4px; }
.bg-task-panel-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; padding-bottom: 8px; border-bottom: 1px solid var(--border-soft); margin-bottom: 8px; font-size: 12.5px; color: var(--ink-primary); }
.bg-task-panel-title { display: flex; align-items: center; gap: 6px; }
.bg-section-title { display: flex; align-items: center; justify-content: space-between; font-size: 12px; font-weight: 600; color: var(--ink-secondary); margin: 6px 0 6px; }
.bg-section-recent { margin-top: 12px; padding-top: 10px; border-top: 1px solid var(--border-soft); }
.bg-filter-bar { display: flex; align-items: center; gap: 10px; margin-bottom: 8px; }
.bg-task-list { display: flex; flex-direction: column; gap: 8px; max-height: 340px; overflow-y: auto; }
.bg-active-list { max-height: 200px; }
.bg-task-card { padding: 9px 10px; border: 1px solid var(--border-soft); border-radius: 8px; background: var(--surface-2, transparent); display: flex; flex-direction: column; gap: 5px; }
.bg-task-unread { border-color: var(--brand-border, var(--border-soft)); background: var(--paper-bg-soft); box-shadow: inset 3px 0 0 var(--brand, #224D48); }
.bg-task-row { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.bg-task-title { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 12.5px; font-weight: 600; color: var(--ink-primary); }
.bg-task-time { flex-shrink: 0; font-size: 11px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }
.bg-task-count { flex-shrink: 0; font-size: 12px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }
.bg-task-sub { font-size: 12px; color: var(--ink-secondary); overflow: hidden; display: -webkit-box; -webkit-line-clamp: 1; -webkit-box-orient: vertical; line-height: 1.45; word-break: break-word; }
.bg-task-indeterminate { position: relative; height: 6px; border-radius: 999px; background: var(--border-soft); overflow: hidden; }
.bg-task-indeterminate span { position: absolute; top: 0; bottom: 0; width: 38%; border-radius: 999px; background: #5eb5a7; animation: bg-task-slide 1.4s ease-in-out infinite; }
@keyframes bg-task-slide { 0% { left: -38%; } 100% { left: 100%; } }
.bg-task-foot { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.bg-task-detail { flex: 1; min-width: 0; font-size: 11.5px; color: var(--ink-muted); overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; line-height: 1.45; word-break: break-word; }
.bg-task-detail-full { font-size: 12px; color: var(--ink-secondary); line-height: 1.45; word-break: break-word; }
.bg-task-notice { font-size: 11px; color: var(--ink-muted); line-height: 1.45; overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.bg-task-actions { display: flex; align-items: center; gap: 6px; margin-top: 2px; }
.bg-empty-sm { font-size: 12px; color: var(--ink-muted); padding: 4px 2px 8px; }
.bg-more-recent { display: flex; justify-content: center; padding: 6px 0 2px; }
.bg-task-tip { margin-top: 8px; padding-top: 8px; border-top: 1px solid var(--border-soft); font-size: 11.5px; color: var(--ink-muted); line-height: 1.5; }
</style>
