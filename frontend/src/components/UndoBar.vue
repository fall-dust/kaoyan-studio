<script setup lang="ts">
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { NButton, NPopover, NTag, NBadge, useMessage } from 'naive-ui'
import { useAppStore } from '@/stores/app'
import { useDanger } from '@/composables/useDanger'
import AppIcon from '@/components/AppIcon.vue'

const appStore = useAppStore()
const message = useMessage()
const { undoBatch, dismissBatch } = useDanger()

// 本地倒计时表（秒）
const ticks = ref<Record<string, number>>({})
let timer: any = null

function keyOf(item: any) {
  return item.batchCode || item.batch_code
}

function syncTicks() {
  const next: Record<string, number> = {}
  for (const item of appStore.undoList) {
    const code = keyOf(item)
    const prev = ticks.value[code]
    next[code] = prev !== undefined ? Math.min(prev, Number(item.secondsLeft ?? item.seconds_left ?? 1800)) : Number(item.secondsLeft ?? item.seconds_left ?? 1800)
  }
  ticks.value = next
}

watch(() => appStore.undoList, syncTicks, { deep: true, immediate: true })

onMounted(() => {
  timer = setInterval(() => {
    for (const k of Object.keys(ticks.value)) {
      ticks.value[k] = Math.max(0, ticks.value[k] - 1)
    }
  }, 1000)
})
onUnmounted(() => clearInterval(timer))

function fmt(sec: number) {
  const m = Math.floor(sec / 60)
  const s = sec % 60
  return `${m}分${String(s).padStart(2, '0')}秒`
}

async function doUndo(code: string) {
  try {
    await undoBatch(code)
    message.success('已撤回该批次操作，数据已还原')
  } catch {
    appStore.refreshUndo()
  }
}
</script>

<template>
  <!-- 改为顶栏轻量入口：不再固定悬浮右下角遮挡内容；无撤回任务时完全不显示 -->
  <NPopover v-if="appStore.undoList.length" trigger="click" placement="bottom-end" :width="380" class="undo-popover">
    <template #trigger>
      <span class="undo-trigger-wrap" data-testid="undo-entry">
        <NBadge :value="appStore.undoList.length" :max="99" :offset="[-2, 2]">
          <NButton quaternary circle size="small" title="撤回操作入口（点击展开可撤回列表）" aria-label="撤回操作入口（点击展开可撤回列表）">
            <template #icon><AppIcon name="Undo2" :size="16" /></template>
          </NButton>
        </NBadge>
      </span>
    </template>
    <div class="undo-panel">
      <div class="undo-panel-head">
        <div style="display:flex;align-items:center;gap:6px">
          <AppIcon name="Undo2" :size="14" />
          <strong>可撤回操作（{{ appStore.undoList.length }}）</strong>
        </div>
        <NTag size="tiny" :bordered="false" type="success">有效期内可还原</NTag>
      </div>
      <div class="undo-list">
        <div v-for="item in appStore.undoList" :key="keyOf(item)" class="undo-item">
          <span class="undo-summary" :title="item.summary">{{ item.summary }}</span>
          <span class="undo-time">{{ fmt(ticks[keyOf(item)] ?? 0) }}</span>
          <NButton size="tiny" type="primary" secondary :disabled="(ticks[keyOf(item)] ?? 0) <= 0" @click="doUndo(keyOf(item))">撤回</NButton>
          <NButton size="tiny" quaternary circle title="收起（不撤回）" @click="dismissBatch(keyOf(item))">
            <template #icon><AppIcon name="X" :size="12" /></template>
          </NButton>
        </div>
      </div>
    </div>
  </NPopover>
</template>

<style scoped>
.undo-trigger-wrap { display: inline-flex; align-items: center; margin-right: 4px; }
.undo-panel-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; padding-bottom: 8px; border-bottom: 1px solid var(--border-soft); margin-bottom: 8px; font-size: 12.5px; color: var(--ink-primary); }
.undo-list { display: flex; flex-direction: column; gap: 6px; max-height: 300px; overflow-y: auto; }
.undo-item { display: flex; align-items: center; gap: 8px; font-size: 12.5px; color: var(--ink-primary); }
.undo-summary { flex: 1; min-width: 0; overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; line-height: 1.4; word-break: break-all; }
.undo-time { color: var(--ink-muted); font-variant-numeric: tabular-nums; font-size: 11.5px; flex-shrink: 0; }
</style>

