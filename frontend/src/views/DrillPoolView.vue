<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NSelect, NSpace, NTag, NSpin, useMessage } from 'naive-ui'
import { bankApi, viewApi } from '@/api'
import PracticeWorkspace from '@/components/PracticeWorkspace.vue'

const message = useMessage()
const loading = ref(true)
const banks = ref<any[]>([])
const views = ref<any[]>([])
const sourceType = ref<'bank' | 'view'>('bank')
const selectedBankId = ref<number | null>(null)
const selectedViewId = ref<number | null>(null)

onMounted(async () => {
  try {
    const [bs, vs] = await Promise.all([bankApi.list(), viewApi.list()])
    banks.value = bs.banks || []
    views.value = vs || []
    const wrong = banks.value.find(b => b.kind === 'WRONG')
    if (wrong) selectedBankId.value = wrong.id
    else if (banks.value.length) selectedBankId.value = banks.value[0].id
  } finally {
    loading.value = false
  }
})

const currentBank = computed(() => banks.value.find(b => b.id === selectedBankId.value) || null)
const currentView = computed(() => views.value.find(v => v.id === selectedViewId.value) || null)

const bankOptions = computed(() => banks.value.map(b => ({ label: `${b.name}（${b.questionCount ?? 0} 题）`, value: b.id })))
const viewOptions = computed(() => views.value.map(v => ({ label: `${v.name}（${v.questionCount ?? 0} 题）`, value: v.id })))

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
