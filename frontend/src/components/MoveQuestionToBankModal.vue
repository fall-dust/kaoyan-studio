<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { NModal, NForm, NFormItem, NSelect, NAlert, NSpace, NButton, useMessage } from 'naive-ui'
import { bankApi } from '@/api'
import { useDanger } from '@/composables/useDanger'
import { groupBankOptions, bankOptionFilter } from '@/utils/bankOptions'
import { useAuthStore } from '@/stores/auth'

/**
 * 通用「移至题库」选择弹窗：题库管理与题目详情抽屉共用同一套组件与撤回通道。
 * - 目标题库：所有可写普通题库（不限于错题库；错题库由错题状态自动维护，不作为移动目标）。
 * - 支持指定固定来源库（BANK_MOVE）、从全部私有库移出（BANK_MOVE 不带 sourceBankId）或仅加入目标库（BANK_ITEM_ADD）。
 */
const props = withDefaults(defineProps<{
  show: boolean
  questionIds: number[]
  defaultSourceBankId?: number | null
  lockSource?: boolean
  questionBanks?: Array<{ id: number; name: string }>
}>(), {
  defaultSourceBankId: null,
  lockSource: false,
  questionBanks: () => [],
})
const emit = defineEmits<{
  (e: 'update:show', v: boolean): void
  (e: 'saved'): void
}>()

const message = useMessage()
const auth = useAuthStore()
const { dangerConfirm } = useDanger()
const canWriteSystem = computed(() => auth.hasPerm('content:write'))
function canEditBank(b: any): boolean { return !!b && (b.scopeType === 'USER' || canWriteSystem.value) }

const banks = ref<any[]>([])
const loadingBanks = ref(false)
const targetBankId = ref<number | null>(null)
const sourceChoice = ref<number | string | null>(null)

watch(() => props.show, async (v) => {
  if (!v) return
  targetBankId.value = null
  sourceChoice.value = props.defaultSourceBankId ?? (props.lockSource ? null : 'ADD_ONLY')
  loadingBanks.value = true
  try {
    const res: any = await bankApi.list()
    banks.value = res?.banks || []
    bankGroups.value = res?.groups || []
    if (!props.lockSource) {
      const firstOwned = (props.questionBanks || [])
        .map(qb => banks.value.find((b: any) => Number(b.id) === Number(qb.id)))
        .find((b: any) => canEditBank(b))
      if (firstOwned) sourceChoice.value = Number(firstOwned.id)
      else sourceChoice.value = 'ADD_ONLY'
    }
  } catch {
    banks.value = []
  } finally {
    loadingBanks.value = false
  }
})

const currentSourceBankId = computed<number | null>(() => {
  if (typeof sourceChoice.value === 'number') return sourceChoice.value
  return null
})
const sourceBankObj = computed(() => banks.value.find((b: any) => Number(b.id) === Number(currentSourceBankId.value)) || null)
const targetBankObj = computed(() => banks.value.find((b: any) => Number(b.id) === Number(targetBankId.value)) || null)

const sourceOptions = computed(() => {
  if (props.lockSource) return []
  const opts: any[] = []
  for (const qb of props.questionBanks || []) {
    const b = banks.value.find((x: any) => Number(x.id) === Number(qb.id))
    if (canEditBank(b)) opts.push({ label: `从「${qb.name}」移出`, value: Number(qb.id) })
  }
  opts.push({ label: '从我的全部私有题库移出（保留公共题库归属）', value: 'ALL_USER' })
  opts.push({ label: '仅加入目标题库，不移出其它题库（共享保留）', value: 'ADD_ONLY' })
  return opts
})

const bankGroups = ref<any[]>([])
const targetOptions = computed(() => groupBankOptions(
  banks.value.filter(b => b.kind !== 'WRONG' && canEditBank(b) && Number(b.id) !== Number(currentSourceBankId.value)),
  bankGroups.value,
  { labelOf: b => `${b.name}（${b.scopeType === 'SYSTEM' ? '公共题库' : '我的题库'}）` },
))

const sourceSummary = computed(() => {
  if (props.lockSource || typeof sourceChoice.value === 'number') return `从「${sourceBankObj.value?.name || '当前题库'}」移出`
  if (sourceChoice.value === 'ALL_USER') return '从我的全部私有题库移出（公共题库归属保留）'
  return '不移出其它题库（共享加入）'
})

function submit() {
  if (!targetBankId.value) { message.warning('请选择目标题库'); return }
  const ids = (props.questionIds || []).map(Number).filter(Boolean)
  if (!ids.length) { message.warning('缺少要移动的题目'); return }
  const targetId = Number(targetBankId.value)
  if (currentSourceBankId.value && targetId === Number(currentSourceBankId.value)) {
    message.warning('目标题库与来源题库相同，无需移动')
    return
  }
  const targetName = targetBankObj.value?.name || '目标题库'
  const count = ids.length
  emit('update:show', false)

  if (sourceChoice.value === 'ADD_ONLY' && !props.lockSource) {
    dangerConfirm('BANK_ITEM_ADD', { bankId: targetId, questionIds: ids }, {
      title: `把 ${count} 道题加入题库「${targetName}」（保留原题库归属）？`,
      onDone: () => { emit('saved') },
    })
    return
  }
  const srcId = props.lockSource
    ? (props.defaultSourceBankId != null ? Number(props.defaultSourceBankId) : null)
    : (typeof sourceChoice.value === 'number' ? sourceChoice.value : null)
  dangerConfirm('BANK_MOVE', { targetBankId: targetId, sourceBankId: srcId, questionIds: ids }, {
    title: `把 ${count} 道题移至题库「${targetName}」？`,
    onDone: () => { emit('saved') },
  })
}
</script>

<template>
  <NModal
    :show="show"
    preset="card"
    title="移至题库"
    style="width: min(500px, 92vw)"
    :bordered="false"
    @update:show="(v: boolean) => emit('update:show', v)"
  >
    <NForm label-placement="top">
      <NFormItem v-if="lockSource" label="来源题库">
        <NAlert type="info" :bordered="false">从当前题库「{{ sourceBankObj?.name || '当前题库' }}」移出，并加入目标题库末尾</NAlert>
      </NFormItem>
      <NFormItem v-else label="来源 / 移出方式">
        <NSelect v-model:value="sourceChoice" :options="sourceOptions" />
      </NFormItem>
      <NFormItem label="目标题库（任意可写普通题库）">
        <NSelect
          v-model:value="targetBankId"
          :options="targetOptions"
          :loading="loadingBanks"
          filterable
          :filter="bankOptionFilter"
          clearable
          placeholder="输入题库名或分组名搜索（不限于错题库）…"
        />
      </NFormItem>
      <NAlert v-if="!loadingBanks && !targetOptions.length" type="warning" :bordered="false" title="暂无可移入的目标题库">
        错题库由错题状态自动维护，不作为移动目标；公共题库需有题库管理权限才可写入。可先在「题库管理」新建一个自己的题库。
      </NAlert>
      <NAlert v-else type="info" :bordered="false">
        将{{ sourceSummary }}，并加入「{{ targetBankObj?.name || '目标题库' }}」。只调整题库成员归属，题目本体、作答记录、标签与星标均不受影响，完成后可点击页面右上角顶栏的「撤回」图标（带数量角标）一键撤销。
      </NAlert>
    </NForm>
    <template #footer>
      <NSpace justify="end">
        <NButton @click="emit('update:show', false)">取消</NButton>
        <NButton type="primary" :disabled="!targetBankId" @click="submit">确认移至</NButton>
      </NSpace>
    </template>
  </NModal>
</template>
