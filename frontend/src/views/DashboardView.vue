<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { NCard, NTag, NButton, NGrid, NGridItem, NSpin, NModal, NTabs, NTabPane, NInput, NInputNumber, NSelect, NSpace, useMessage } from 'naive-ui'
import { opsApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import MarkdownView from '@/components/MarkdownView.vue'
import AppIcon from '@/components/AppIcon.vue'
import DailyLibraryPanel from '@/components/DailyLibraryPanel.vue'

const router = useRouter()
const auth = useAuthStore()
const canWriteContent = computed(() => auth.hasPerm('content:write'))
const loading = ref(true)
const stats = ref<any>({})
const today = ref<any>(null)
const message = useMessage()

// 每日一句增强：换一句 / 原文背景 / AI 生成预览、核对、拆条与提示词持久化
const dailyLines = ref<any[]>([])
const dailyCats = ref<any[]>([])
const dailyCursor = ref(0)
const showDailyModal = ref(false)
const dailyPrompt = ref('')
const savingPrompt = ref(false)
const genTheme = ref('')
const genCount = ref(2)
const genCatId = ref<number | undefined>(undefined)
const genItems = ref<any[]>([])
const genLoading = ref(false)
const parseText = ref('')
const parseItems = ref<any[]>([])
const parseLoading = ref(false)
const verifyMap = ref<Record<number, any>>({})
const adoptedMap = ref<Record<string, boolean>>({})
let dailyLoadedAt = 0

async function ensureDailyPool() {
  if (Date.now() - dailyLoadedAt < 60000 && dailyLines.value.length) return
  try {
    const r: any = await opsApi.daily()
    const lines = r?.lines || r?.records || r?.list || (Array.isArray(r) ? r : [])
    dailyLines.value = Array.isArray(lines) ? lines : []
    dailyCats.value = r?.categories || []
    dailyLoadedAt = Date.now()
  } catch { dailyLines.value = [] }
}

async function nextDaily() {
  await ensureDailyPool()
  if (!dailyLines.value.length) { message.info('句子库暂无可切换的句子'); return }
  dailyCursor.value = (dailyCursor.value + 1) % dailyLines.value.length
  const item = dailyLines.value[dailyCursor.value]
  verifyMap.value = {}
  today.value = { ...item, character_name: item.character_name ?? item.characterName, characterName: item.characterName ?? item.character_name }
}

function catName(cid?: number) { const c = dailyCats.value.find(x => Number(x.id) === Number(cid)); return c ? (c.label || c.name || '默认分类') : '默认分类' }

async function openDailyTools() {
  showDailyModal.value = true
  await ensureDailyPool()
  try {
    const r: any = await opsApi.userKvGet('daily-custom-prompt')
    if (r?.value != null) dailyPrompt.value = typeof r.value === 'string' ? r.value : String(r.value?.text || '')
  } catch {}
  genCatId.value = genCatId.value || dailyCats.value[0]?.id
}

async function onDailyLibChanged() {
  dailyLoadedAt = 0
  await ensureDailyPool()
}

async function savePromptPref() {
  savingPrompt.value = true
  try {
    await opsApi.userKvPut('daily-custom-prompt', dailyPrompt.value)
    message.success('自定义提示词已持久化到当前账号（生成时自动作为风格要求）')
  } finally { savingPrompt.value = false }
}

function extractItems(res: any): any[] {
  if (Array.isArray(res)) return res
  const arr = res?.items || res?.lines || res?.records || res?.list || res?.data?.items
  return Array.isArray(arr) ? arr : []
}

async function runGenPreview() {
  genLoading.value = true
  try {
    const theme = [genTheme.value.trim(), dailyPrompt.value.trim()].filter(Boolean).join('；风格要求：') || '考研励志与文学名句'
    const res: any = await opsApi.dailyGen({ categoryId: genCatId.value, theme, count: genCount.value, save: false })
    genItems.value = extractItems(res)
    verifyMap.value = {}
    if (!genItems.value.length) message.info('本次 AI 未返回候选句子，可换个主题重试或在 AI 工坊检查提示词与模型')
    else message.success(`已生成 ${genItems.value.length} 条候选（尚未入库），可核对出处后逐条采纳`)
  } catch (e: any) { message.error(e?.message || 'AI 生成失败') } finally { genLoading.value = false }
}

async function runParsePreview() {
  if (!parseText.value.trim()) { message.warning('请粘贴要拆条的原文文本'); return }
  parseLoading.value = true
  try {
    const res: any = await opsApi.dailyParse(parseText.value, genCatId.value)
    parseItems.value = extractItems(res).map(it => ({ ...it, categoryId: it.categoryId || genCatId.value }))
    if (!parseItems.value.length) message.info('未从文本中解析出条目，请检查文本是否包含引文与出处')
    else message.success(`解析出 ${parseItems.value.length} 条候选，确认后可逐条采纳入库`)
  } catch (e: any) { message.error(e?.message || '拆条失败') } finally { parseLoading.value = false }
}

async function verifyCandidate(item: any, idx: number, src: 'gen' | 'parse') {
  const key = `${src}:${idx}`
  verifyMap.value = { ...verifyMap.value, [key]: { loading: true } }
  try {
    const r: any = await opsApi.dailyVerify(item.text || '', item.source || '', item.characterName || item.character_name || '')
    verifyMap.value = { ...verifyMap.value, [key]: { loading: false, verdict: r?.verdict || '已核对', note: r?.note || '' } }
  } catch (e: any) {
    verifyMap.value = { ...verifyMap.value, [key]: { loading: false, verdict: '核对失败', note: e?.message || '' } }
  }
}

async function adoptCandidate(item: any, idx: number, src: 'gen' | 'parse') {
  await opsApi.saveDailyLine({
    categoryId: item.categoryId || genCatId.value || dailyCats.value[0]?.id,
    text: item.text,
    characterName: item.characterName || item.character_name || '',
    source: item.source || '',
    note: item.note || '',
  })
  adoptedMap.value = { ...adoptedMap.value, [`${src}:${idx}`]: true }
  dailyLoadedAt = 0
  message.success('已采纳入每日一句台词库')
}

import { useAppStore } from '@/stores/app'
import { useSpaceParam } from '@/utils/spaceEnv'
import { SUBJECT_SCOPE_VALUES, normalizeSubjectCode } from '@/utils/subjectScope'

const app = useAppStore()
const activeSub = computed(() => app.subsystems.find((s: any) => s.id === app.activeSubsystemId) || null)
const spaceScopeParam = useSpaceParam('scope', '')
const spaceScope = computed(() => {
  const s = normalizeSubjectCode(spaceScopeParam.value)
  return SUBJECT_SCOPE_VALUES.includes(s) ? s : ''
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
  const list = [
    { label: '题库管理工作台', desc: '公共题库浏览与我的私有题库、分组管理', icon: 'Database', to: { path: '/bank-admin', query: q } },
    { label: '视图研习', desc: '打开题集视图，跨库组合题单与首刷/研习批次作答', icon: 'BookOpen', to: { path: '/views', query: { ...q, ...sp } } },
    { label: '视图管理', desc: '管理视图题单、拖拽调序与挂载菜单', icon: 'Layers', to: { path: '/views', query: q } },
    { label: '错题复现', desc: '四态复现、图片作答与 AI 复核', icon: 'RotateCcw', to: { path: '/drill', query: q } },
    { label: '收藏', desc: '题目星标与个人收藏夹，不归属任何空间', icon: 'Star', to: '/favorites' },
    { label: '笔记', desc: '与题目绑定的笔记，一篇可关联多道题', icon: 'NotebookPen', to: '/notes' },
    { label: 'AI 工作台', desc: '流式对话、系统上下文感知', icon: 'MessageSquare', to: '/ai/chat' },
  ] as Array<{ label: string; desc: string; icon: string; to: any }>
  list.push({ label: 'AI 工坊', desc: '配置我自己的模型与 API Key（仅本人可用）', icon: 'KeyRound', to: '/ai/studio' })
  return list
})

const statCards = [
  { label: '题目总数', key: 'questionTotal', unit: '道' },
  { label: '题库总数', key: 'bankTotal', unit: '个' },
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
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.totalQ ?? 0 }}<span class="stat-unit">道</span></div><div class="stat-label">本空间题目数</div></div>
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.gradedQ ?? 0 }}<span class="stat-unit">道</span></div><div class="stat-label">本空间首刷已判</div></div>
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.okRate ?? 0 }}<span class="stat-unit">%</span></div><div class="stat-label">本空间判对率</div></div>
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.inPool ?? 0 }}<span class="stat-unit">道</span></div><div class="stat-label">错题池在池</div></div>
        <div class="paper-card stat-card"><div class="stat-num">{{ spaceKpi.myNotes ?? 0 }}<span class="stat-unit">篇</span></div><div class="stat-label">已写笔记题数</div></div>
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
          <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:12px">
            <h3 class="sec-title" style="margin:0">每日一句</h3>
            <NSpace :size="4">
              <NButton size="tiny" secondary @click="nextDaily">换一句</NButton>
              <NButton size="tiny" type="primary" quaternary @click="openDailyTools">AI 工具与句子库</NButton>
            </NSpace>
          </div>
          <div v-if="today" class="daily-box">
            <div class="daily-text">「{{ today.text || today.line?.text }}」</div>
            <div class="daily-from muted" v-if="today.character_name || today.characterName || today.source">
              —— {{ [today.character_name || today.characterName, today.source].filter(Boolean).join(' · ') }}
            </div>
            <div v-if="today.note" class="muted-sm" style="margin-top:8px; line-height:1.6; color:var(--ink-secondary)">背景解读：{{ today.note }}</div>
          </div>
          <div v-else class="muted">暂无今日句子，可点击「AI 工具与提示词」生成新句子或维护台词库。</div>
          <div style="margin-top: 18px; display: flex; gap: 8px">
            <NTag size="small" type="info" :bordered="false">后端实时统计</NTag>
            <NTag size="small" type="success" :bordered="false">可回撤保护</NTag>
          </div>
        </div>
      </div>
    </NSpin>

    <!-- 每日一句 AI 工具箱 -->
    <NModal v-model:show="showDailyModal" preset="card" title="每日一句 · AI 生成、拆条与提示词配置" style="width:min(860px,95vw)" :bordered="false">
      <div style="display:flex; gap:12px; align-items:center; margin-bottom:12px; flex-wrap:wrap">
        <span class="muted-sm">目标分类：</span>
        <NSelect v-model:value="genCatId" style="width:200px" size="small" :options="dailyCats.map(c => ({ label: c.label || c.name, value: c.id }))" placeholder="选择台词分类" />
        <span class="muted-sm">当前自定义提示词摘要：{{ dailyPrompt ? (dailyPrompt.slice(0, 30) + '…') : '未设置（用下方主题与提示词页配置）' }}</span>
      </div>
      <NTabs type="line">
        <NTabPane name="gen" tab="AI 生成预览（核对后入库）">
          <div style="display:flex; gap:10px; margin-bottom:12px; flex-wrap:wrap; align-items:center">
            <NInput v-model:value="genTheme" size="small" placeholder="主题或题材，如： perseverance / 苏轼豁达 / 自律坚持" style="flex:1; min-width:240px" />
            <NInputNumber v-model:value="genCount" :min="1" :max="6" size="small" style="width:110px" placeholder="数量" />
            <NButton type="primary" size="small" :loading="genLoading" @click="runGenPreview">生成候选预览</NButton>
          </div>
          <div v-for="(it, i) in genItems" :key="i" class="cand-card">
            <div style="font-weight:600; line-height:1.65">「{{ it.text }}」</div>
            <div class="muted-sm" style="margin-top:4px">—— {{ it.characterName || it.character_name || '佚名' }} · {{ it.source || '来源待核对' }} · 分类：{{ catName(it.categoryId || genCatId) }}</div>
            <div v-if="it.note" class="muted-sm" style="margin-top:4px">背景：{{ it.note }}</div>
            <div v-if="verifyMap[`gen:${i}`]?.verdict" class="muted-sm" style="margin-top:6px; color:var(--brand)">核查结论：{{ verifyMap[`gen:${i}`].verdict }} — {{ verifyMap[`gen:${i}`].note }}</div>
            <div style="margin-top:8px; display:flex; justify-content:space-between; align-items:center">
              <NButton size="tiny" secondary :loading="verifyMap[`gen:${i}`]?.loading" @click="verifyCandidate(it, i, 'gen')">核对出处</NButton>
              <NButton size="tiny" type="success" :disabled="adoptedMap[`gen:${i}`]" @click="adoptCandidate(it, i, 'gen')">{{ adoptedMap[`gen:${i}`] ? '已入库' : '采纳入库' }}</NButton>
            </div>
          </div>
          <div v-if="!genItems.length" class="muted-sm" style="padding:24px; text-align:center">点击上方「生成候选预览」，AI 生成的句子先预览、核对出处后再决定采纳，不直接污染台词库。</div>
        </NTabPane>

        <NTabPane name="parse" tab="原文拆条导入">
          <NInput v-model:value="parseText" type="textarea" :autosize="{ minRows: 4, maxRows: 8 }" placeholder="粘贴多行名句原文，例如：&#10;古之立大事者，不惟有超世之才，亦必有坚忍不拔之志。——苏轼《晁错论》&#10;…" />
          <div style="margin:10px 0"><NButton type="primary" size="small" :loading="parseLoading" @click="runParsePreview">AI 解析拆条预览</NButton></div>
          <div v-for="(it, i) in parseItems" :key="i" class="cand-card">
            <div style="font-weight:600">「{{ it.text }}」</div>
            <div class="muted-sm">—— {{ it.characterName || it.character_name || '' }} · {{ it.source || '' }}</div>
            <div style="margin-top:8px; display:flex; justify-content:flex-end; gap:8px">
              <NButton size="tiny" secondary @click="verifyCandidate(it, i, 'parse')">核对出处</NButton>
              <NButton size="tiny" type="success" :disabled="adoptedMap[`parse:${i}`]" @click="adoptCandidate(it, i, 'parse')">{{ adoptedMap[`parse:${i}`] ? '已入库' : '采纳入库' }}</NButton>
            </div>
            <div v-if="verifyMap[`parse:${i}`]?.verdict" class="muted-sm" style="margin-top:4px; color:var(--brand)">核查：{{ verifyMap[`parse:${i}`].verdict }} — {{ verifyMap[`parse:${i}`].note }}</div>
          </div>
        </NTabPane>

        <NTabPane name="prompt" tab="提示词配置">
          <div class="muted-sm" style="margin-bottom:8px">此处配置的是你的<strong>个人专属生成提示词</strong>（持久化保存在后端当前账号下，点击「AI 生成」时自动附加到生成要求中）：</div>
          <NInput v-model:value="dailyPrompt" type="textarea" :autosize="{ minRows: 4, maxRows: 8 }" placeholder="例如：优先选取中国古代文学家（苏轼、辛弃疾、李白）的豁达名句；出处必须精确到篇名；背景解读控制在 60 字以内。" />
          <div style="display:flex; justify-content:space-between; margin-top:12px">
            <NButton v-if="(auth.user?.permissions || []).includes('system:admin')" size="small" quaternary @click="router.push('/ai/prompts')">去提示词治理管理系统级提示词 →</NButton>
            <NButton type="primary" size="small" :loading="savingPrompt" @click="savePromptPref">保存个人提示词</NButton>
          </div>
        </NTabPane>

        <NTabPane v-if="canWriteContent" name="lib" tab="句子库与分类管理">
          <DailyLibraryPanel @changed="onDailyLibChanged" />
        </NTabPane>
      </NTabs>
    </NModal>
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
.cand-card { padding: 12px 14px; border: 1px solid var(--border-soft); border-radius: 8px; margin-bottom: 10px; background: var(--paper-card); }
@media (max-width: 1200px) { .stat-grid { grid-template-columns: repeat(3, 1fr); } .home-columns { grid-template-columns: 1fr; } }
</style>
