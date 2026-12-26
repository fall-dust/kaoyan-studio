<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { NSelect, NSpace, NTag, NSpin } from 'naive-ui'
import { bankApi, viewApi } from '@/api'
import { buildViewGroupOptions, naturalSortViews } from '@/utils/viewScope'
import PracticeWorkspace from '@/components/PracticeWorkspace.vue'

const route = useRoute()
const loading = ref(true)
const banks = ref<any[]>([])
const views = ref<any[]>([])
const sourceType = ref<'bank' | 'view'>('bank')
const selectedBankId = ref<number | null>(null)
const selectedViewId = ref<number | null>(null)

const scope = computed(() => String(route.query.scope || 'all'))
const scopeLabel = computed(() => scope.value === 'math' ? '数学（二）' : scope.value === '408' ? '408 计算机' : '全部科目')

function matchesScope(name: string, s: string) {
  if (!s || s === 'all') return true
  if (s === '408') return !/数学|math/i.test(name)
  if (s === 'math') return /数学|math/i.test(name)
  return true
}
function matchViewScope(v: any, s: string) {
  if (!s || s === 'all') return true
  const nm = String(v.name || '')
  const sub = Number(v.subsystemId || v.subsystem_id || 0)
  const isMath = /数学|线性代数|高等数学/i.test(nm) || sub === 4
  return s === 'math' ? isMath : !isMath
}

const bankOptions = computed(() => {
  // 全局错题库本身跨科共享（用户铁律），数学/408 入口选中后由 PracticeWorkspace 按科目严格过滤队列
  const list = banks.value
    .filter(b => b.kind === 'WRONG' && (b.name === '错题库' || matchesScope(b.name, scope.value)))
    .sort((a, b) => {
      const rank = (x: any) => (x.name !== '错题库' && matchesScope(x.name, scope.value) ? 0 : 1)
      return rank(a) - rank(b) || a.id - b.id
    })
  return list.map(b => ({ label: `${b.name}（${b.questionCount ?? 0} 题，已按当前科目过滤）`, value: b.id }))
})
const scopedViews = computed(() => views.value.filter(v => matchViewScope(v, scope.value)))
const viewOptions = computed(() => buildViewGroupOptions(scopedViews.value, v => `${v.name}（${v.questionCount ?? 0} 题）`))

function applyDefaultSelection() {
  const filteredB = bankOptions.value
  if (!filteredB.some(b => b.value === selectedBankId.value)) {
    selectedBankId.value = filteredB[0]?.value || null
  }
  const filteredV = naturalSortViews(scopedViews.value)
  if (!filteredV.some(v => v.id === selectedViewId.value)) {
    selectedViewId.value = filteredV[0]?.id || null
  }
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

const currentBank = computed(() => banks.value.find(b => b.id === selectedBankId.value) || null)
const currentView = computed(() => scopedViews.value.find(v => v.id === selectedViewId.value) || null)

const heading = computed(() => {
  const prefix = scope.value !== 'all' ? `${scopeLabel.value} · ` : ''
  if (sourceType.value === 'view') return prefix + (currentView.value ? `${currentView.value.name} · 复现` : '视图复现')
  return prefix + (currentBank.value ? `${currentBank.value.name} · 错题复现` : '错题复现')
})
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">错题复现池 <NTag v-if="scope !== 'all'" size="small" type="primary" :bordered="false" style="vertical-align:middle">{{ scopeLabel }}</NTag></h1>
        <div class="page-subtitle">复现状态只有四态：未复现 / 对 / 错 / 跳过 · 严格按科目过滤队列，绝不跨科串题 · 二刷复核只存复现历史，绝不覆盖首刷档案</div>
      </div>
      <NSpace align="center">
        <NSelect v-model:value="sourceType" size="small" style="width:130px" :options="[{label:'从题库复现',value:'bank'},{label:'从视图复现',value:'view'}]" />
        <NSelect v-if="sourceType === 'bank'" v-model:value="selectedBankId" size="small" filterable :options="bankOptions" style="width:290px" placeholder="选择当前科目的错题库" />
        <NSelect v-else v-model:value="selectedViewId" size="small" filterable :options="viewOptions" style="width:270px" placeholder="选择复现挂载视图" />
      </NSpace>
    </div>

    <NSpin :show="loading">
      <PracticeWorkspace
        v-if="(sourceType === 'bank' && currentBank) || (sourceType === 'view' && currentView)"
        :view="sourceType === 'view' ? currentView : null"
        :bank="sourceType === 'bank' ? currentBank : null"
        :scope="scope"
        :heading="heading"
      />
      <div v-else class="paper-card" style="padding:32px; text-align:center; color:var(--ink-secondary)">当前科目下暂无可复现的题库或视图</div>
    </NSpin>
  </div>
</template>
