<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { NCard, NTag, NButton, NGrid, NGridItem, NSpin } from 'naive-ui'
import { opsApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import MarkdownView from '@/components/MarkdownView.vue'
import AppIcon from '@/components/AppIcon.vue'

const router = useRouter()
const auth = useAuthStore()
const loading = ref(true)
const stats = ref<any>({})
const today = ref<any>(null)

import { useAppStore } from '@/stores/app'

const app = useAppStore()
const activeSub = computed(() => app.subsystems.find((s: any) => s.id === app.activeSubsystemId) || null)
const spaceScope = computed(() => {
  const code = String(activeSub.value?.code || '')
  return code === '408' ? '408' : code === 'math' ? 'math' : ''
})
const spaceKpi = ref<any | null>(null)

async function loadSpaceKpi() {
  if (!spaceScope.value) { spaceKpi.value = null; return }
  try { spaceKpi.value = (await opsApi.statsDashboard(spaceScope.value))?.kpi || {} } catch { spaceKpi.value = {} }
}
watch(() => app.activeSubsystemId, () => loadSpaceKpi(), { immediate: true })

onMounted(async () => {
  try {
    const [s, t] = await Promise.all([opsApi.stats().catch(() => ({})), opsApi.dailyToday().catch(() => null)])
    stats.value = s || {}
    today.value = t
  } finally {
    loading.value = false
  }
})

const shortcuts = computed(() => {
  const q = spaceScope.value ? { scope: spaceScope.value } : {}
  const sp = activeSub.value?.code && !spaceScope.value ? { space: activeSub.value.code } : {}
  return [
    { label: '题库管理工作台', desc: '子题库分组、跨库挂载与题目全字段维护', icon: 'Database', to: { path: '/bank-admin', query: q } },
    { label: '试卷库', desc: '试卷卡片与同名题库一键直达', icon: 'BookOpen', to: { path: '/papers', query: { ...q, ...sp } } },
    { label: '视图与挂载', desc: '整库/单题跨库挂载与取消回撤', icon: 'Layers', to: { path: '/views', query: q } },
    { label: '错题复现', desc: '四态复现、图片作答与 AI 复核', icon: 'RotateCcw', to: { path: '/drill', query: q } },
    { label: 'AI 工作台', desc: '流式对话、系统上下文感知', icon: 'MessageSquare', to: '/ai/chat' },
    { label: 'AI 工坊', desc: '多模型提供商、提示词版本与任务', icon: 'Wand2', to: '/ai/studio' },
  ]
})

const statCards = [
  { label: '题目总数', key: 'questionTotal', unit: '道' },
  { label: '题库总数', key: 'bankTotal', unit: '个' },
  { label: '试卷总数', key: 'paperTotal', unit: '份' },
  { label: '错题池规模', key: 'poolTotal', unit: '道' },
  { label: '首刷已判题', key: 'gradedTotal', unit: '道' },
  { label: '视图总数', key: 'viewTotal', unit: '个' },
]
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">{{ auth.user?.displayName || '研友' }}，今日宜温书</h1>
        <div class="page-subtitle">
          <NTag v-if="activeSub" size="small" type="primary" :bordered="false" style="margin-right:8px">当前空间：{{ activeSub.name }}</NTag>
          <span v-else style="margin-right:8px">全部空间（总览）</span>
          题库与视图彻底解耦 · 所有数据实时来自后端运行时接口
        </div>
      </div>
      <NButton type="primary" @click="router.push('/bank-admin')">
        <template #icon><AppIcon name="Database" :size="16" /></template>
        进入题库工作台
      </NButton>
    </div>

    <NSpin :show="loading">
      <div v-if="spaceKpi" class="stat-grid" style="margin-bottom: 16px">
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.q408 ?? spaceKpi.totalQ ?? 0 }}<span class="stat-unit">道</span></div><div class="stat-label">本空间题目数</div></div>
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.gradedQ ?? 0 }}<span class="stat-unit">道</span></div><div class="stat-label">本空间首刷已判</div></div>
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.okRate ?? 0 }}<span class="stat-unit">%</span></div><div class="stat-label">本空间判对率</div></div>
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.inPool ?? 0 }}<span class="stat-unit">道</span></div><div class="stat-label">错题池在池</div></div>
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.myNotes ?? 0 }}<span class="stat-unit">篇</span></div><div class="stat-label">题内个人笔记</div></div>
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.studyHours ?? 0 }}<span class="stat-unit">h</span></div><div class="stat-label">累计学习时长</div></div>
      </div>
      <div v-else class="stat-grid">
        <div v-for="c in statCards" :key="c.key" class="paper-card stat-card">
          <div class="stat-num">{{ stats[c.key] ?? '—' }}<span class="stat-unit">{{ c.unit }}</span></div>
          <div class="stat-label">{{ c.label }}</div>
        </div>
      </div>

      <div class="home-columns">
        <div class="paper-card" style="padding: 20px">
          <h3 class="sec-title">功能速览</h3>
          <div class="shortcut-grid">
            <div v-for="s in shortcuts" :key="s.label" class="shortcut-card" @click="router.push(s.to)">
              <div class="shortcut-icon"><AppIcon :name="s.icon" :size="20" /></div>
              <div>
                <div class="shortcut-title">{{ s.label }}</div>
                <div class="shortcut-desc">{{ s.desc }}</div>
              </div>
            </div>
          </div>
        </div>

        <div class="paper-card" style="padding: 20px">
          <h3 class="sec-title">每日一句</h3>
          <div v-if="today" class="daily-box">
            <div class="daily-text">「{{ today.text || today.line?.text || JSON.stringify(today) }}」</div>
            <div class="daily-from muted" v-if="today.character_name || today.source">
              —— {{ [today.character_name, today.source].filter(Boolean).join(' · ') }}
            </div>
          </div>
          <div v-else class="muted">暂无今日句子，可前往「数据管理 → 每日一句」维护句子库。</div>
          <div style="margin-top: 18px; display: flex; gap: 8px">
            <NTag size="small" type="info" :bordered="false">后端实时统计</NTag>
            <NTag size="small" type="success" :bordered="false">可回撤保护</NTag>
          </div>
        </div>
      </div>
    </NSpin>
  </div>
</template>

<style scoped>
.stat-grid { display: grid; grid-template-columns: repeat(6, 1fr); gap: 14px; margin-bottom: 20px; }
.stat-card { padding: 16px 18px; }
.stat-num { font-size: 26px; font-weight: 700; color: var(--brand); font-variant-numeric: tabular-nums; }
.stat-unit { font-size: 12px; color: var(--ink-muted); font-weight: 400; margin-left: 5px; }
.stat-label { font-size: 12.5px; color: var(--ink-secondary); margin-top: 4px; }
.home-columns { display: grid; grid-template-columns: 1.6fr 1fr; gap: 18px; }
.sec-title { font-family: var(--font-serif); font-size: 17px; margin: 0 0 14px; color: var(--ink-primary); }
.shortcut-grid { display: grid; grid-template-columns: repeat(2, 1fr); gap: 12px; }
.shortcut-card { display: flex; gap: 12px; padding: 14px; border: 1px solid var(--border-soft); border-radius: 10px; cursor: pointer; transition: all .18s; }
.shortcut-card:hover { border-color: var(--brand-border); background: var(--brand-soft); transform: translateY(-1px); }
.shortcut-icon { width: 38px; height: 38px; border-radius: 10px; background: var(--brand-soft); color: var(--brand); display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.shortcut-title { font-weight: 600; font-size: 14px; color: var(--ink-primary); }
.shortcut-desc { font-size: 12px; color: var(--ink-secondary); margin-top: 4px; }
.daily-text { font-family: var(--font-serif); font-size: 19px; line-height: 1.7; color: var(--ink-primary); }
.daily-from { margin-top: 12px; font-size: 12px; }
@media (max-width: 1200px) { .stat-grid { grid-template-columns: repeat(3, 1fr); } .home-columns { grid-template-columns: 1fr; } }
</style>
