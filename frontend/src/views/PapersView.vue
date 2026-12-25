<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NInput, NSelect, NSpace, NTag, NModal, NForm, NFormItem, NInputNumber, NSpin, NEmpty, useMessage } from 'naive-ui'
import { paperApi, viewApi, bankApi } from '@/api'
import type { PaperItem } from '@/types'
import AppIcon from '@/components/AppIcon.vue'

const route = useRoute()
const router = useRouter()
const message = useMessage()
const loading = ref(false)
const papers = ref<PaperItem[]>([])
const views = ref<any[]>([])
const banks = ref<any[]>([])

const kw = ref('')
const yearFilter = ref<number | null>(null)
const catFilter = ref<string | null>(null)

const showModal = ref(false)
const form = ref<any>({ id: undefined, title: '', year: null, category: '408', fullScore: 150, headline: '', viewKey: '' })

onMounted(loadAll)

async function loadAll() {
  loading.value = true
  try {
    const [ps, vs, bs] = await Promise.all([paperApi.list(), viewApi.list(), bankApi.list()])
    papers.value = ps || []
    views.value = vs || []
    banks.value = bs.banks || []
  } finally {
    loading.value = false
  }
}

const yearOptions = computed(() => {
  const ys = Array.from(new Set(papers.value.map(p => p.year).filter((y): y is number => !!y))).sort((a, b) => b - a)
  return ys.map(y => ({ label: `${y} 年`, value: y }))
})
const catOptions = computed(() => {
  const cs = Array.from(new Set(papers.value.map(p => p.category).filter(Boolean))) as string[]
  return cs.map(c => ({ label: c, value: c }))
})

const spaceScope = computed(() => {
  const s = String(route.query.scope || '')
  return s === '408' || s === 'math' ? s : null
})
const filteredPapers = computed(() => {
  return papers.value.filter(p => {
    if (spaceScope.value && p.category !== spaceScope.value) return false
    if (route.query.space === 'eng' && !/英|eng/i.test(p.category || p.title)) return false
    if (yearFilter.value && p.year !== yearFilter.value) return false
    if (catFilter.value && p.category !== catFilter.value) return false
    if (kw.value && !p.title.toLowerCase().includes(kw.value.toLowerCase())) return false
    return true
  })
})

function paperBank(p: PaperItem) {
  return banks.value.find(b => b.kind === 'PAPER' && (b.paperId === p.id || b.name === p.title))
}
function paperView(p: PaperItem) {
  return views.value.find(v => v.paperId === p.id || (p.viewKey && v.viewKey === p.viewKey))
}

function openCreate() {
  form.value = { id: undefined, title: '', year: new Date().getFullYear(), category: '408', fullScore: 150, headline: '', viewKey: '' }
  showModal.value = true
}
function openEdit(p: PaperItem) {
  form.value = { id: p.id, title: p.title, year: p.year, category: p.category || '408', fullScore: p.fullScore || 150, headline: p.headline || '', viewKey: p.viewKey || '' }
  showModal.value = true
}

async function savePaper() {
  if (!form.value.title.trim()) { message.warning('试卷名称不能为空'); return }
  try {
    if (form.value.id) {
      await paperApi.update(form.value.id, { ...form.value })
      message.success('试卷信息已更新')
    } else {
      await paperApi.create({ ...form.value })
      message.success('已创建试卷及同名题库')
    }
    showModal.value = false
    await loadAll()
  } catch {}
}

async function goStudy(p: PaperItem) {
  let v = paperView(p)
  if (!v) {
    // 没有视图则自动为试卷创建一个挂载同名试卷库的视图
    const vb = paperBank(p)
    v = await viewApi.create({ viewKey: `view-paper-${p.code}`, name: p.title, icon: 'FileText', renderer: 'mounted', kind: 'MOUNT', paperId: p.id, enabled: true })
    if (vb) await viewApi.mount(v.id, { bankIds: [vb.id] })
    await loadAll()
  }
  router.push(`/view/${encodeURIComponent(v.viewKey)}`)
}

function goBank(p: PaperItem) {
  const b = paperBank(p)
  if (b) router.push({ path: '/bank-admin', query: { bankId: b.id } })
  else message.info('该试卷暂无同名题库')
}
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">试卷库</h1>
        <div class="page-subtitle">每份试卷对应一个独立 ID（code）与同名的子题库 · 年份仅作检索属性</div>
      </div>
      <NButton type="primary" @click="openCreate">
        <template #icon><AppIcon name="Plus" :size="16" /></template>新建试卷
      </NButton>
    </div>

    <div class="paper-card" style="padding: 14px 16px; margin-bottom: 18px; display:flex; gap:10px; flex-wrap:wrap">
      <NInput v-model:value="kw" placeholder="搜索试卷名称…" clearable style="width:260px">
        <template #prefix><AppIcon name="Search" :size="14" /></template>
      </NInput>
      <NSelect v-model:value="yearFilter" :options="yearOptions" placeholder="按年份筛选（可选）" clearable style="width:180px" />
      <NSelect v-model:value="catFilter" :options="catOptions" placeholder="按类别筛选（可选）" clearable style="width:150px" />
      <span class="muted" style="font-size:12.5px; align-self:center">共 {{ filteredPapers.length }} 份试卷</span>
    </div>

    <NSpin :show="loading">
      <div class="papers-grid">
        <div v-for="p in filteredPapers" :key="p.id" class="paper-card paper-tile">
          <div class="paper-tile-top">
            <div class="paper-badge">卷</div>
            <div style="flex:1; min-width:0">
              <div class="paper-tile-title">{{ p.title }}</div>
              <div class="paper-tile-tags">
                <NTag v-if="p.year" size="tiny" :bordered="false">{{ p.year }} 年</NTag>
                <NTag v-if="p.category" size="tiny" type="info" :bordered="false">{{ p.category }}</NTag>
                <span class="muted-sm">编号 {{ p.code }}</span>
              </div>
            </div>
          </div>
          <div v-if="p.headline" class="muted-sm" style="margin-top:8px; line-height:1.5">{{ p.headline }}</div>
          <div class="paper-tile-foot">
            <span class="muted-sm">{{ paperBank(p)?.questionCount ?? 0 }} 道题入库 · 同名题库</span>
            <NSpace size="small">
              <NButton size="tiny" quaternary @click="openEdit(p)">编辑</NButton>
              <NButton size="tiny" secondary @click="goBank(p)">同名题库</NButton>
              <NButton size="tiny" type="primary" @click="goStudy(p)">研习</NButton>
            </NSpace>
          </div>
        </div>
      </div>
      <NEmpty v-if="!filteredPapers.length && !loading" description="暂无符合条件的试卷" style="padding:40px 0" />
    </NSpin>

    <NModal v-model:show="showModal" preset="card" :title="form.id ? '编辑试卷信息' : '新建试卷'" style="width: min(560px, 92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="试卷名称（保存时自动创建/关联同名题库）">
          <NInput v-model:value="form.title" placeholder="如 2027 年计算机学科专业基础综合真题" />
        </NFormItem>
        <div style="display:grid; grid-template-columns: 1fr 1fr; gap:12px">
          <NFormItem label="年份（仅作属性，不作 ID）">
            <NInputNumber v-model:value="form.year" style="width:100%" placeholder="如 2027" />
          </NFormItem>
          <NFormItem label="类别">
            <NInput v-model:value="form.category" placeholder="如 408 / 数学 / 英语" />
          </NFormItem>
          <NFormItem label="满分">
            <NInputNumber v-model:value="form.fullScore" style="width:100%" />
          </NFormItem>
          <NFormItem label="封面副标题">
            <NInput v-model:value="form.headline" placeholder="可选" />
          </NFormItem>
        </div>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showModal = false">取消</NButton>
          <NButton type="primary" @click="savePaper">保存试卷</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.papers-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(340px, 1fr)); gap: 14px; }
.paper-tile { padding: 16px; display: flex; flex-direction: column; justify-content: space-between; gap: 12px; transition: transform .15s, border-color .15s; }
.paper-tile:hover { border-color: var(--brand-border); transform: translateY(-2px); }
.paper-tile-top { display: flex; gap: 12px; align-items: flex-start; }
.paper-badge { width: 42px; height: 50px; border-radius: 6px; background: var(--brand); color: #f8f2e7; font-family: var(--font-serif); font-size: 20px; font-weight: 700; display: flex; align-items: center; justify-content: center; flex-shrink: 0; box-shadow: 3px 0 0 var(--brand-border); }
.paper-tile-title { font-family: var(--font-serif); font-size: 16.5px; font-weight: 700; color: var(--ink-primary); line-height: 1.4; }
.paper-tile-tags { display: flex; gap: 6px; align-items: center; margin-top: 6px; flex-wrap: wrap; }
.paper-tile-foot { display: flex; justify-content: space-between; align-items: center; border-top: 1px dashed var(--border-soft); padding-top: 10px; flex-wrap: wrap; gap: 8px; }
</style>
