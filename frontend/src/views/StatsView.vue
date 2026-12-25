<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NCard, NSpin, NSelect } from 'naive-ui'
import { opsApi, questionApi, bankApi } from '@/api'

const loading = ref(true)
const overview = ref<any>({})
const questions = ref<any[]>([])
const banks = ref<any[]>([])

onMounted(async () => {
  try {
    const [ov, qs, bs] = await Promise.all([
      opsApi.stats().catch(() => ({})),
      questionApi.search().catch(() => []),
      bankApi.list().catch(() => ({ banks: [] })),
    ])
    overview.value = ov || {}
    questions.value = qs || []
    banks.value = bs.banks || []
  } finally {
    loading.value = false
  }
})

const byType = computed(() => {
  const m: Record<string, number> = {}
  for (const q of questions.value) { const k = q.qType || 'other'; m[k] = (m[k] || 0) + 1 }
  return Object.entries(m).map(([k, v]) => ({ label: k === 'choice' ? '选择题' : k === 'fill' ? '填空题' : '主观/综合题', value: v }))
})

const chapterTop = computed(() => {
  const m: Record<string, number> = {}
  for (const q of questions.value) {
    const ch = q.chapterName || '未标注章节'
    m[ch] = (m[ch] || 0) + 1
  }
  return Object.entries(m).map(([name, count]) => ({ name, count })).sort((a, b) => b.count - a.count).slice(0, 12)
})

const maxChapter = computed(() => Math.max(1, ...chapterTop.value.map(x => x.count)))
const studyHours = computed(() => ((overview.value.studySeconds || 0) / 3600).toFixed(1))
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">统计看板</h1>
        <div class="page-subtitle">全部数字与分布均由后端运行时 API 实时聚合供给，不打包任何冻结数据</div>
      </div>
    </div>

    <NSpin :show="loading">
      <div class="kpis">
        <div class="paper-card kpi" v-for="c in [
          { label:'题目总量', val: overview.questionTotal, sub:'题库独立对象' },
          { label:'题库总量', val: overview.bankTotal, sub:'含全局错题库与同名库' },
          { label:'试卷份数', val: overview.paperTotal, sub:'code 随机编码标识' },
          { label:'错题池规模', val: overview.poolTotal, sub:'in_pool 有效成员' },
          { label:'首刷已判', val: overview.gradedTotal, sub:'首刷判卷档案' },
          { label:'累计研习时长', val: studyHours + ' h', sub:'question_time 日志' },
        ]" :key="c.label">
          <div class="kpi-val">{{ c.val ?? '—' }}</div>
          <div class="kpi-label">{{ c.label }}</div>
          <div class="muted-sm" style="margin-top:2px">{{ c.sub }}</div>
        </div>
      </div>

      <div style="display:grid; grid-template-columns: 1fr 1.6fr; gap:16px; margin-top:16px">
        <div class="paper-card" style="padding:20px">
          <h3 style="margin:0 0 16px; font-family:var(--font-serif)">题型构成</h3>
          <div v-for="t in byType" :key="t.label" style="margin-bottom:14px">
            <div style="display:flex; justify-content:space-between; font-size:13px; margin-bottom:4px">
              <span>{{ t.label }}</span><strong>{{ t.value }}（{{ ((t.value / Math.max(1, questions.length)) * 100).toFixed(1) }}%）</strong>
            </div>
            <div class="bar-bg"><div class="bar-fill" :style="{ width: (t.value / Math.max(1, questions.length) * 100) + '%' }" /></div>
          </div>
          <div class="muted-sm" style="margin-top:18px">知识库文档 {{ overview.kbTotal ?? '—' }} 篇 · 题库展示分组 {{ overview.bankGroupTotal ?? '—' }} 个</div>
        </div>

        <div class="paper-card" style="padding:20px">
          <h3 style="margin:0 0 16px; font-family:var(--font-serif)">题量最多章节 Top 12</h3>
          <div v-for="c in chapterTop" :key="c.name" style="margin-bottom:10px">
            <div style="display:flex; justify-content:space-between; font-size:12.5px; margin-bottom:3px">
              <span class="muted">{{ c.name }}</span><strong>{{ c.count }} 题</strong>
            </div>
            <div class="bar-bg"><div class="bar-fill" :style="{ width: (c.count / maxChapter * 100) + '%' }" /></div>
          </div>
        </div>
      </div>
    </NSpin>
  </div>
</template>

<style scoped>
.kpis { display:grid; grid-template-columns:repeat(6, 1fr); gap:14px; }
.kpi { padding:16px; }
.kpi-val { font-size:26px; font-weight:700; color:var(--brand); font-variant-numeric:tabular-nums; }
.kpi-label { font-size:13px; font-weight:600; color:var(--ink-primary); margin-top:4px; }
.bar-bg { height:8px; border-radius:6px; background:var(--paper-bg-soft); overflow:hidden; }
.bar-fill { height:100%; background:var(--brand); border-radius:6px; transition:width .4s ease; }
@media (max-width: 1200px) { .kpis { grid-template-columns:repeat(3, 1fr); } }
</style>
