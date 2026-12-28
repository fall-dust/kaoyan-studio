<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue'
import { NCard, NInput, NSelect, NButton, NSpace, NDataTable, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import type { DataTableColumns } from 'naive-ui'
import { studyApi } from '@/api'
import AppIcon from '@/components/AppIcon.vue'

const message = useMessage()
const loading = ref(false)
const reports = ref<any[]>([])
const kw = ref('')
const scopeFilter = ref<string | null>(null)

async function loadReports() {
  loading.value = true
  try {
    reports.value = (await studyApi.reports()) || []
  } catch (e: any) {
    message.error(e?.message || '加载批改报告失败')
  } finally { loading.value = false }
}

const scopeOptions = computed(() => {
  const set = new Set<string>()
  for (const r of reports.value) if (r.scopeLabel) set.add(String(r.scopeLabel))
  return [...set].map(s => ({ label: s, value: s }))
})

const filtered = computed(() => {
  const k = kw.value.trim().toLowerCase()
  return reports.value.filter(r => {
    if (scopeFilter.value && r.scopeLabel !== scopeFilter.value) return false
    if (k && !`${r.title || ''} ${r.scopeLabel || ''}`.toLowerCase().includes(k)) return false
    return true
  })
})

function reportHref(r: any) {
  return r.url || r.meta?.url || `/api/reports/${r.id}/download`
}
function fmtTime(t: string) { return String(t || '').replace('T', ' ').slice(0, 19) }

const columns: DataTableColumns<any> = [
  {
    title: '报告标题', key: 'title', ellipsis: { tooltip: true },
    render: (r: any) => r.title || `报告 #${r.id}`,
  },
  {
    title: '归属范围', key: 'scopeLabel', width: 170,
    render: (r: any) => r.scopeLabel || '—',
  },
  {
    title: '生成时间', key: 'createdAt', width: 185,
    render: (r: any) => fmtTime(r.createdAt),
  },
  {
    title: '操作', key: 'actions', width: 190, fixed: 'right' as const,
    render: (r: any) =>
      h(NSpace, { size: 'small' }, {
        default: () => [
          h(NButton, { size: 'tiny', secondary: true, type: 'primary', tag: 'a', href: reportHref(r), target: '_blank' }, { default: () => '在线预览' }),
          h(NButton, { size: 'tiny', quaternary: true, tag: 'a', href: reportHref(r), download: `${r.title || '报告'}.pdf` }, { default: () => '下载' }),
        ],
      }),
  },
]

onMounted(loadReports)
</script>

<template>
  <div class="page-wrap">
    <div class="page-head" style="display:flex; justify-content:space-between; align-items:flex-start; flex-wrap:wrap; gap:12px">
      <div>
        <h1 class="page-title">批改报告</h1>
        <div class="page-subtitle">本账号历次判卷归档的 PDF 批改报告，可按归属范围与关键字筛选、在线预览或下载</div>
      </div>
      <NButton secondary :loading="loading" @click="loadReports">刷新</NButton>
    </div>

    <NCard :bordered="false" style="margin-bottom:14px">
      <NSpace align="center" :wrap="true">
        <NInput v-model:value="kw" clearable placeholder="搜索报告标题 / 范围…" style="width:280px">
          <template #prefix><AppIcon name="Search" :size="14" /></template>
        </NInput>
        <NSelect v-model:value="scopeFilter" clearable filterable placeholder="按归属范围筛选" style="width:220px" :options="scopeOptions" />
        <span class="muted-sm">共 {{ reports.length }} 份报告，当前显示 {{ filtered.length }} 份</span>
      </NSpace>
    </NCard>

    <NCard :bordered="false">
      <NDataTable
        :loading="loading"
        :columns="columns"
        :data="filtered"
        :row-key="(r: any) => r.id"
        :pagination="{ pageSize: 20, showSizePicker: true, pageSizes: [10, 20, 50, 100] }"
        :scroll-x="760"
      >
        <template #empty><AppEmpty description="当前账号暂无匹配的批改报告" /></template>
      </NDataTable>
    </NCard>
  </div>
</template>
