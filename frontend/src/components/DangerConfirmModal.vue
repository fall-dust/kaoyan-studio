<script setup lang="ts">
import { computed } from 'vue'
import { NModal, NButton, NSpace, NTag, NAlert, NSpin, NDescriptions, NDescriptionsItem, NScrollbar } from 'naive-ui'
import { dangerState, useDanger } from '@/composables/useDanger'

const { executeConfirmed } = useDanger()

const impactEntries = computed(() => {
  const imp = dangerState.preview?.impact
  if (!imp || typeof imp !== 'object') return []
  const labels: Record<string, string> = {
    bankCount: '涉及题库（个）',
    memberCount: '题库成员关系（条）',
    questionCount: '题目（道）',
    viewCount: '涉及视图（个）',
    menuCount: '撤下的菜单入口（个）',
    sessionCount: '一并清除的作答批次（个）',
    drillProgressCount: '一并清除的复现进度（条）',
    groupCount: '分组（个）',
    mountCount: '挂载关系（条）',
    targetBankCount: '目标题库（个）',
  }
  return Object.entries(imp).filter(([, v]) => v !== undefined && v !== null).map(([k, v]) => ({ label: labels[k] || k, value: typeof v === 'object' ? JSON.stringify(v) : String(v) }))
})
</script>

<template>
  <NModal :show="dangerState.show" preset="card" :title="dangerState.title" style="width: min(580px, 92vw)" :bordered="false" segment-style="outer" :mask-closable="!dangerState.executing" @update:show="(v) => { if (!v && !dangerState.executing) dangerState.show = false }">
    <NSpin :show="dangerState.loading">
      <div v-if="dangerState.mode === 'undo'">
        <template v-if="dangerState.preview">
          <div style="font-size: 15px; font-weight: 600; margin-bottom: 12px; color: var(--ink-primary)">
            {{ dangerState.preview.summary }}
          </div>
          <NAlert v-if="dangerState.preview.warning" type="warning" :bordered="false" style="margin-bottom: 12px">
            {{ dangerState.preview.warning }}
          </NAlert>
          <NDescriptions v-if="impactEntries.length" label-placement="left" :column="1" bordered size="small" style="margin-bottom: 12px">
            <NDescriptionsItem v-for="it in impactEntries" :key="it.label" :label="it.label">{{ it.value }}</NDescriptionsItem>
          </NDescriptions>
          <NAlert type="info" :bordered="false">
            执行后系统会保留可撤回快照，你可以点击页面右上角顶栏的「撤回」图标（带数量角标），在有效期内一键还原。
          </NAlert>
        </template>
      </div>
      <div v-else>
        <NAlert type="warning" :bordered="false" style="margin-bottom: 8px">
          该操作直接由后端接口处理，不进入统一回撤批次，请确认无误后再执行。
        </NAlert>
        <div style="color: var(--ink-primary); line-height: 1.7; white-space: pre-wrap">{{ dangerState.content }}</div>
      </div>
    </NSpin>
    <template #footer>
      <NSpace justify="end">
        <NButton :disabled="dangerState.executing" @click="dangerState.show = false">取消</NButton>
        <NButton type="error" :loading="dangerState.executing" :disabled="dangerState.loading || (dangerState.mode === 'undo' && !dangerState.preview)" @click="executeConfirmed">
          {{ dangerState.confirmText }}
        </NButton>
      </NSpace>
    </template>
  </NModal>
</template>
