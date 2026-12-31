<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { NModal, NSelect, NInput, NButton, NSpace, NTag, NCheckbox, NSpin, NRadioGroup, NRadio, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { bankApi, questionApi } from '@/api'
import type { Bank, BankGroup, QuestionItem } from '@/types'
import { groupBankOptions, bankOptionFilter } from '@/utils/bankOptions'
import MarkdownView from './MarkdownView.vue'

const props = defineProps<{
  show: boolean
  title?: string
  excludeBankId?: number | null
  singleSourceBank?: boolean
}>()
const emit = defineEmits<{ (e: 'update:show', v: boolean): void; (e: 'pick', questionIds: number[], sourceBankId?: number): void }>()

const message = useMessage()
const loading = ref(false)
const banks = ref<Bank[]>([])
const bankGroups = ref<BankGroup[]>([])
const selectedBankIds = ref<number[]>([])
const keyword = ref('')
const qType = ref<string | null>(null)
const questions = ref<QuestionItem[]>([])
const selectedIds = ref<number[]>([])
const page = ref(1)
const pageSize = 20

watch(() => props.show, async (v) => {
  if (!v) return
  selectedIds.value = []
  keyword.value = ''
  page.value = 1
  selectedBankIds.value = props.excludeBankId ? [] : []
  await loadBanks()
  await search()
})

async function loadBanks() {
  const res = await bankApi.list()
  banks.value = res.banks || []
  bankGroups.value = res.groups || []
}

async function search() {
  loading.value = true
  try {
    // 如果选了具体题库，以第一个非 WRONG 库或合并多个库成员检索；跨库任选采用全局检索 + 按库过滤交集
    const params: any = { keyword: keyword.value || undefined, qType: qType.value || undefined }
    if (props.singleSourceBank && selectedBankIds.value.length) {
      const firstBankId = selectedBankIds.value[0]
      const inBank = await bankApi.questions(firstBankId, params)
      questions.value = (inBank || []).filter(q => q.id !== undefined)
    } else {
      const all = await questionApi.search(params)
      let filtered = all || []
      if (selectedBankIds.value.length) {
        const bankResults = await Promise.all(selectedBankIds.value.map(bid => bankApi.questions(bid).catch(() => [])))
        const idSet = new Set<number>()
        for (const arr of bankResults) for (const q of arr || []) idSet.add(q.id)
        filtered = filtered.filter(q => idSet.has(q.id))
      }
      questions.value = filtered
    }
  } finally {
    loading.value = false
  }
}

const bankOptions = computed(() => groupBankOptions(banks.value, bankGroups.value))
const sourceBankSingle = computed<number | null>({
  get: () => selectedBankIds.value[0] ?? null,
  set: (v) => {
    selectedBankIds.value = v ? [v] : []
    selectedIds.value = []
    search()
  },
})
const paged = computed(() => questions.value.slice((page.value - 1) * pageSize, page.value * pageSize))
const totalPages = computed(() => Math.max(1, Math.ceil(questions.value.length / pageSize)))

function toggleOne(id: number, checked: boolean) {
  if (checked) { if (!selectedIds.value.includes(id)) selectedIds.value.push(id) }
  else selectedIds.value = selectedIds.value.filter(x => x !== id)
}

function toggleAllPage(checked: boolean) {
  const ids = paged.value.map(q => q.id)
  if (checked) selectedIds.value = Array.from(new Set([...selectedIds.value, ...ids]))
  else selectedIds.value = selectedIds.value.filter(x => !ids.includes(x))
}

function confirmPick() {
  if (props.singleSourceBank && !selectedBankIds.value.length) { message.warning('请先选择来源题库'); return }
  if (!selectedIds.value.length) { message.warning('请先勾选至少一道题目'); return }
  emit('pick', [...selectedIds.value], selectedBankIds.value[0])
  emit('update:show', false)
}
</script>

<template>
  <NModal :show="show" preset="card" :title="title || '跨题库任选题目'" style="width: min(1080px, 95vw)" :bordered="false" @update:show="(v: boolean) => emit('update:show', v)">
    <div style="display:flex; gap:10px; flex-wrap:wrap; margin-bottom:12px">
      <NSelect v-if="!singleSourceBank" v-model:value="selectedBankIds" multiple clearable filterable :filter="bankOptionFilter" :max-tag-count="'responsive'" :options="bankOptions" placeholder="输入题库名或分组名搜索来源题库（可多选跨库，不选则搜索全题库）" style="flex:2; min-width:280px" @update:value="search" />
      <NSelect v-else v-model:value="sourceBankSingle" filterable :filter="bankOptionFilter" clearable :options="bankOptions" placeholder="第一步：输入题库名或分组名搜索并选择来源题库（单选）" style="flex:2; min-width:280px" />
      <NInput v-model:value="keyword" placeholder="搜题干 / qid / 章节" clearable style="flex:1; min-width:180px" @keyup.enter="search" @clear="search" />
      <NSelect v-model:value="qType" clearable placeholder="题型" style="width:130px" :options="[{label:'选择题',value:'choice'},{label:'填空题',value:'fill'},{label:'主观题',value:'essay'}]" @update:value="search" />
      <NButton type="primary" secondary @click="search">搜索</NButton>
    </div>

    <div style="display:flex; justify-content:space-between; align-items:center; padding:8px 10px; background:var(--paper-bg-soft); border-radius:8px; margin-bottom:10px; font-size:12.5px">
      <NSpace align="center">
        <NCheckbox :checked="paged.length > 0 && paged.every(q => selectedIds.includes(q.id))" @update:checked="toggleAllPage">全选本页</NCheckbox>
        <span class="muted">共匹配 {{ questions.length }} 题</span>
      </NSpace>
      <span>已选 <strong style="color:var(--brand)">{{ selectedIds.length }}</strong> 道</span>
    </div>

    <NSpin :show="loading">
      <div class="picker-list">
        <div v-for="q in paged" :key="q.id" class="picker-item" @click="toggleOne(q.id, !selectedIds.includes(q.id))">
          <NCheckbox :checked="selectedIds.includes(q.id)" @click.stop @update:checked="(c: boolean) => toggleOne(q.id, c)" />
          <div style="flex:1; min-width:0">
            <div style="display:flex; gap:6px; align-items:center; flex-wrap:wrap; margin-bottom:4px">
              <NTag size="tiny" :bordered="false" type="info">{{ q.qid }}</NTag>
              <NTag size="tiny" :bordered="false" v-if="q.subNo">小题 {{ q.subNo }}</NTag>
              <NTag size="tiny" :bordered="false">{{ q.qType === 'choice' ? '选择' : q.qType === 'fill' ? '填空' : '主观' }}</NTag>
              <span class="muted-sm" v-if="q.chapterName">{{ q.chapterName }}</span>
            </div>
            <MarkdownView :text="q.stemMd" compact />
          </div>
        </div>
        <AppEmpty v-if="!paged.length && !loading" description="没有符合条件的题目" style="padding:24px 0" />
      </div>
    </NSpin>

    <div style="display:flex; justify-content:space-between; align-items:center; margin-top:12px">
      <NSpace>
        <NButton size="small" :disabled="page <= 1" @click="page--">上一页</NButton>
        <span class="muted-sm">{{ page }} / {{ totalPages }} 页</span>
        <NButton size="small" :disabled="page >= totalPages" @click="page++">下一页</NButton>
      </NSpace>
      <NSpace>
        <NButton @click="emit('update:show', false)">取消</NButton>
        <NButton type="primary" @click="confirmPick">确认选择（{{ selectedIds.length }} 题）</NButton>
      </NSpace>
    </div>
  </NModal>
</template>

<style scoped>
.picker-list { max-height: 54vh; overflow-y: auto; display: flex; flex-direction: column; gap: 8px; }
.picker-item { display: flex; gap: 10px; align-items: flex-start; padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 8px; cursor: pointer; }
.picker-item:hover { background: var(--brand-soft); border-color: var(--brand-border); }
</style>
