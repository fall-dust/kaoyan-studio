<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { NSelect, NSpace, NTag, NSpin, useMessage } from 'naive-ui'
import { bankApi, viewApi } from '@/api'
import PracticeWorkspace from '@/components/PracticeWorkspace.vue'

const route = useRoute()
const message = useMessage()
const loading = ref(true)
const banks = ref<any[]>([])
const views = ref<any[]>([])
const sourceType = ref<'bank' | 'view'>('bank')
const selectedBankId = ref<number | null>(null)
const selectedViewId = ref<number | null>(null)

function applyDefaultSelection() {
  const scope = String(route.query.scope || '')
  if (sourceType.value === 'view') {
    const filteredV = viewOptions.value
    if (!filteredV.some(v => v.value === selectedViewId.value)) selectedViewId.value = filteredV[0]?.value || null
    return
  }
  const filteredB = bankOptions.value
  if (!filteredB.some(b => b.value === selectedBankId.value)) {
    const wrong = filteredB.find(b => banks.value.find(x => x.id === b.value)?.kind === 'WRONG')
    selectedBankId.value = (wrong || filteredB[0])?.value || null
  }
  if (!selectedBankId.value) {
    const wrong = banks.value.find(b => b.kind === 'WRONG' && matchesScope(b.name, scope))
    selectedBankId.value = wrong?.id || banks.value[0]?.id || null
  }
}
function matchesScope(name: string, scope: string) {
  if (!scope || scope === 'all') return true
  if (scope === '408') return !/数学/.test(name)
  if (scope === 'math') return /数学|math/i.test(name)
  return true
}

onMounted(async () => {
  try {
    const [bs, vs] = await Promise.all([bankApi.list(), viewApi.list()])
    banks.value = bs.banks || []
    views.value = vs || []
    applyDefaultSelection()
  } finally {
    loading.value = false
  }
})
watch(() => [route.query.scope, sourceType.value], () => applyDefaultSelection())

const scopedViews = computed(() => {
  const scope = String(route.query.scope || '')
  if (scope === '408') return views.value.filter(v => v.subsystemId === 1 || v.subsystem_id === 1 || /408/.test(v.name))
  if (scope === 'math') return views.value.filter(v => v.subsystemId === 4 || v.subsystem_id === 4 || /数学/.test(v.name))
  return views.value
})
const currentBank = computed(() => banks.value.find(b => b.id === selectedBankId.value) || null)
const currentView = computed(() => views.value.find(v => v.id === selectedViewId.value) || null)

const bankOptions = computed(() => {
  const scope = String(route.query.scope || '')
  const list = banks.value.filter(b => b.kind === 'WRONG' || matchesScope(b.name, scope))
  return list.map(b => ({ label: `${b.name}（${b.questionCount ?? 0} 题）`, value: b.id }))
})
const viewOptions = computed(() => scopedViews.value.map(v => ({ label: `${v.name}（${v.questionCount ?? 0} 题）`, value: v.id })))

const heading = computed(() => {
  if (sourceType.value === 'view') return currentView.value ? `${currentView.value.name} · 复现` : '视图复现'
  return currentBank.value ? `${currentBank.value.name} · 错题复现` : '错题复现'
})
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">错题复现池</h1>
        <div class="page-subtitle">复现状态只有四态：未复现 / 对 / 错 / 跳过 · 二刷复核只存复现历史，绝不覆盖首刷档案</div>
      </div>
      <NSpace align="center">
        <NSelect v-model:value="sourceType" size="small" style="width:130px" :options="[{label:'从题库复现',value:'bank'},{label:'从视图复现',value:'view'}]" />
        <NSelect v-if="sourceType === 'bank'" v-model:value="selectedBankId" size="small" filterable :options="bankOptions" style="width:270px" placeholder="选择题库（默认全局错题库）" />
        <NSelect v-else v-model:value="selectedViewId" size="small" filterable :options="viewOptions" style="width:270px" placeholder="选择复现挂载视图" />
      </NSpace>
    </div>

    <NSpin :show="loading">
      <PracticeWorkspace
        v-if="(sourceType === 'bank' && currentBank) || (sourceType === 'view' && currentView)"
        :view="sourceType === 'view' ? currentView : null"
        :bank="sourceType === 'bank' ? currentBank : null"
        :heading="heading"
      />
      <div v-else class="paper-card" style="padding:32px; text-align:center; color:var(--ink-secondary)">请选择一个题库或视图开始复现</div>
    </NSpin>
  </div>
</template>
