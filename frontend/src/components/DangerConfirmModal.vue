<script setup lang="ts">
import { computed } from 'vue'
import { NModal, NButton, NSpace, NCheckbox, NAlert, NSpin, NDescriptions, NDescriptionsItem } from 'naive-ui'
import { dangerState, useDanger } from '@/composables/useDanger'

const { executeConfirmed, changeDangerOption } = useDanger()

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
    groupCount: '分组（个）',
    mountCount: '挂载关系（条）',
    targetBankCount: '目标题库（个）',
    noteCount: '一并删除的笔记（篇）',
    retainedSharedNoteCount: '保留但摘除本题关联的笔记（篇）',
    unassignedQuestionCount: '移入「未分库」保留的私有题（道）',
    timeLogCount: '解除题目关联的时长记录（条）',
  }
  return Object.entries(imp)
    .filter(([, v]) => v !== undefined && v !== null && !(typeof v === 'number' && v === 0))
    .map(([k, v]) => ({ label: labels[k] || k, value: typeof v === 'object' ? JSON.stringify(v) : String(v) }))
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
          <div v-if="dangerState.option" style="margin-bottom: 12px; padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-bg-soft)">
            <NCheckbox :checked="dangerState.optionValue" :disabled="dangerState.loading || dangerState.executing" @update:checked="changeDangerOption">
              {{ dangerState.option.label(dangerState.preview.impact || {}) }}
            </NCheckbox>
            <div v-if="dangerState.option.hint" style="font-size: 12px; color: var(--ink-secondary); margin-top: 4px; line-height: 1.5; padding-left: 22px">
              {{ dangerState.option.hint }}
            </div>
          </div>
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
