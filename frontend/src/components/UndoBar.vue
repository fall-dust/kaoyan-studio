<script setup lang="ts">
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { NButton, NPopover, NTag, useMessage } from 'naive-ui'
import { useAppStore } from '@/stores/app'
import { useDanger } from '@/composables/useDanger'
import AppIcon from '@/components/AppIcon.vue'

const appStore = useAppStore()
const message = useMessage()
const { undoBatch, dismissBatch } = useDanger()

// 本地倒计时表（秒）
const ticks = ref<Record<string, number>>({})
let timer: any = null

function syncTicks() {
  const next: Record<string, number> = {}
  for (const item of appStore.undoList) {
    const code = item.batchCode || item.batch_code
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
  <Transition name="fade">
    <div v-if="appStore.undoList.length" class="undo-bar">
      <div class="undo-bar-head">
        <AppIcon name="Undo2" :size="15" />
        <span>可撤回操作（{{ appStore.undoList.length }}）</span>
        <NTag size="tiny" :bordered="false" type="success">有效期内可还原</NTag>
      </div>
      <div class="undo-list">
        <div v-for="item in appStore.undoList.slice(0, 3)" :key="item.batchCode" class="undo-item">
          <span class="undo-summary" :title="item.summary">{{ item.summary }}</span>
          <span class="undo-time">{{ fmt(ticks[item.batchCode] ?? 0) }}</span>
          <NButton size="tiny" type="primary" secondary :disabled="(ticks[item.batchCode] ?? 0) <= 0" @click="doUndo(item.batchCode)">撤回</NButton>
          <NButton size="tiny" quaternary circle title="收起（不撤回）" @click="dismissBatch(item.batchCode)">
            <template #icon><AppIcon name="X" :size="12" /></template>
          </NButton>
        </div>
      </div>
    </div>
  </Transition>
</template>

<style scoped>
.undo-bar {
  position: fixed;
  right: 22px;
  bottom: 20px;
  z-index: 1500;
  background: var(--paper-card);
  border: 1px solid var(--brand-border);
  box-shadow: 0 10px 32px rgba(20, 40, 36, 0.18);
  border-radius: 12px;
  min-width: 300px;
  max-width: 440px;
  padding: 10px 14px;
  color: var(--ink-primary);
}
.undo-bar-head { display: flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 600; color: var(--brand); margin-bottom: 8px; }
.undo-list { display: flex; flex-direction: column; gap: 6px; }
.undo-item { display: flex; align-items: center; gap: 8px; font-size: 12.5px; }
.undo-summary { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.undo-time { color: var(--ink-muted); font-variant-numeric: tabular-nums; font-size: 11.5px; }
</style>
