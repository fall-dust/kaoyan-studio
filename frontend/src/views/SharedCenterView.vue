<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  NAlert, NAvatar, NButton, NCard, NCheckbox, NCheckboxGroup, NColorPicker, NEmpty, NInput, NModal, NPagination, NRadioButton,
  NRadioGroup, NSelect, NSpace, NSpin, NTab, NTabs, NTag, useMessage,
} from 'naive-ui'
import { bankApi, sharePackApi } from '@/api'
import { SUBJECT_CODE_OPTIONS, refreshDictCatalog } from '@/utils/subjectScope'
import { qTypeLabel, normalizeOptions, optionLetter } from '@/utils/questionOptions'
import { renderMarkdown } from '@/utils/markdown'

type TabKey = 'market' | 'publish' | 'mine'
const router = useRouter()
const message = useMessage()
const activeTab = ref<TabKey>('market')

// ---------------- 市场 ----------------
const marketLoading = ref(false)
let marketSeq = 0
const keyword = ref('')
const subjectNameFilter = ref<string | null>(null)
const labelFilter = ref('')
const hideImported = ref(false)
const sortBy = ref<'latest' | 'count' | 'title'>('latest')
const sortOptions = [
  { label: '最新发布', value: 'latest' },
  { label: '题数最多', value: 'count' },
  { label: '按标题排序', value: 'title' },
]
const facets = ref<{ subjects: { name: string; packCount: number }[]; labels: { name: string; color: string; packCount: number }[] }>({ subjects: [], labels: [] })
const subjectFilterOptions = computed(() => facets.value.subjects.map(s => ({ label: s.name, value: s.name })))
const hasActiveFilter = computed(() => Boolean(
  keyword.value.trim() || subjectNameFilter.value || labelFilter.value || hideImported.value || sortBy.value !== 'latest'
))
const marketPage = ref(1)
const marketSize = ref(24)
const marketTotal = ref(0)
const marketList = ref<any[]>([])
let marketSearchTimer: ReturnType<typeof setTimeout> | null = null

async function loadMarket() {
  const seq = ++marketSeq
  marketLoading.value = true
  try {
    const res = await sharePackApi.market({
      keyword: keyword.value.trim() || undefined,
      subjectName: subjectNameFilter.value || undefined,
      label: labelFilter.value || undefined,
      hideImported: hideImported.value || undefined,
      sortBy: sortBy.value,
      page: marketPage.value,
      size: marketSize.value,
    })
    if (seq !== marketSeq) return
    marketList.value = res?.list || []
    marketTotal.value = Number(res?.total || 0)
  } finally {
    if (seq === marketSeq) marketLoading.value = false
  }
}

async function loadMarketFacets() {
  try { facets.value = await sharePackApi.marketFacets() } catch { /* 筛选项字典失败不阻塞列表 */ }
}

function searchMarket() {
  if (marketSearchTimer) clearTimeout(marketSearchTimer)
  marketPage.value = 1
  loadMarket()
}

function scheduleMarketSearch(delay = 300) {
  if (marketSearchTimer) clearTimeout(marketSearchTimer)
  marketPage.value = 1
  marketSearchTimer = setTimeout(() => { loadMarket() }, delay)
}

function toggleLabelFilter(name: string) {
  labelFilter.value = labelFilter.value === name ? '' : name
}

function clearMarketFilters() {
  keyword.value = ''
  subjectNameFilter.value = null
  labelFilter.value = ''
  hideImported.value = false
  sortBy.value = 'latest'
  searchMarket()
}

watch(keyword, () => scheduleMarketSearch(350))
watch([subjectNameFilter, labelFilter, hideImported, sortBy], () => scheduleMarketSearch(120))

// ---------------- 我的发布 ----------------
const mineLoading = ref(false)
const mineList = ref<any[]>([])
async function loadMine() {
  mineLoading.value = true
  try { mineList.value = await sharePackApi.mine() } finally { mineLoading.value = false }
}

function switchTab(tab: string) {
  activeTab.value = tab as TabKey
  if (tab === 'market') { loadMarket(); loadMarketFacets() }
  if (tab === 'mine') loadMine()
  if (tab === 'publish' && !publishInitDone) initPublishData()
}

// ---------------- 详情弹窗（市场与我的发布共用） ----------------
const detailShow = ref(false)
const detailLoading = ref(false)
const detailData = ref<any | null>(null)
const detailCheckedIds = ref<number[]>([])

async function openDetail(packUid: string, initialSelectedIds?: number[]) {
  detailShow.value = true
  detailLoading.value = true
  detailData.value = null
  try {
    const d = await sharePackApi.detail(packUid)
    detailData.value = d
    detailCheckedIds.value = initialSelectedIds
      ? (d.items || []).filter((i: any) => initialSelectedIds.includes(Number(i.itemId))).map((i: any) => Number(i.itemId))
      : (d.items || []).map((i: any) => Number(i.itemId))
  } catch {
    detailShow.value = false
  } finally {
    detailLoading.value = false
  }
}

// ---------------- 撤回 ----------------
const withdrawTarget = ref<string | null>(null)
const withdrawing = ref(false)
function askWithdraw(packUid: string) { withdrawTarget.value = packUid }
async function doWithdraw() {
  if (!withdrawTarget.value || withdrawing.value) return
  withdrawing.value = true
  try {
    await sharePackApi.withdraw(withdrawTarget.value)
    message.success('共享包已撤回，已停止新的引入')
    const pu = withdrawTarget.value
    withdrawTarget.value = null
    await loadMine()
    if (detailData.value?.packUid === pu && detailShow.value) openDetail(pu)
    if (activeTab.value === 'market') { loadMarket(); loadMarketFacets() }
  } catch {
  } finally {
    withdrawing.value = false
  }
}

// 标签 chip 样式：同类同色（取类别代表色），页面只显示标签名
function tagChipColor(t: any) {
  const col = (t?.color && /^#[0-9a-fA-F]{6}$/.test(t.color)) ? t.color : '#224D48'
  return { color: col + '1f', textColor: col, borderColor: 'transparent' }
}

// 引入前实时预览：当前勾选题目会同步哪些科目名和标签名
const importPreview = computed(() => {
  const items = (importDetail.value?.items || []).filter((it: any) => importCheckedIds.value.includes(Number(it.itemId)))
  const subjectSet = new Set<string>()
  const tagMap = new Map<string, any>()
  for (const it of items) {
    if (!importOverrideSubject.value) {
      const n = it.subject?.name ? String(it.subject.name) : ''
      if (n) subjectSet.add(n)
    }
    for (const t of (it.tags || [])) {
      const name = String(t.name || '').trim()
      if (!name) continue
      const key = String(t.categoryName || '') + '\n' + name
      if (!tagMap.has(key)) tagMap.set(key, { name, categoryName: t.categoryName || '', color: t.categoryColor })
    }
  }
  const overrideOpt = importOverrideSubject.value
    ? (SUBJECT_CODE_OPTIONS as any[]).find(o => o.value === importOverrideSubject.value)
    : null
  const subjectNames = overrideOpt
    ? [String(overrideOpt.label)]
    : Array.from(subjectSet)
  const allTags = Array.from(tagMap.values())
  return { subjectNames, tags: allTags.slice(0, 12), extraTagCount: Math.max(0, allTags.length - 12), qCount: items.length }
})
// ---------------- 引入弹窗（唯一一套实现） ----------------
const importShow = ref(false)
const importDetailLoading = ref(false)
const importDetail = ref<any | null>(null)
const importCheckedIds = ref<number[]>([])
const importMode = ref<'NEW_BANK' | 'EXISTING_BANK'>('NEW_BANK')
const importBankName = ref('')
const importBankId = ref<number | null>(null)
const importOverrideSubject = ref<string | null>(null)
const importSyncTags = ref(true)
const importDedupe = ref(true)
const importPlan = ref<any | null>(null)
const importPlanLoading = ref(false)
let importPlanSeq = 0
let importPlanTimer: ReturnType<typeof setTimeout> | null = null

const importActionMap = computed(() => {
  const m = new Map<number, any>()
  for (const a of (importPlan.value?.itemActions || [])) m.set(Number(a.itemId), a)
  return m
})

async function loadImportPlan() {
  const packUid = importDetail.value?.packUid
  if (!packUid || !importShow.value) return
  const seq = ++importPlanSeq
  importPlanLoading.value = true
  try {
    const res = await sharePackApi.importPreview(packUid, {
      targetMode: importMode.value,
      bankId: importMode.value === 'EXISTING_BANK' ? importBankId.value : undefined,
      itemIds: importCheckedIds.value,
      dedupe: importDedupe.value,
    })
    if (seq === importPlanSeq) importPlan.value = res
  } catch {
    if (seq === importPlanSeq) importPlan.value = null
  } finally {
    if (seq === importPlanSeq) importPlanLoading.value = false
  }
}

function scheduleImportPlan() {
  importPlanSeq++
  if (importPlanTimer) clearTimeout(importPlanTimer)
  if (!importShow.value || !importDetail.value) return
  importPlanTimer = setTimeout(() => { loadImportPlan() }, 180)
}

watch([importCheckedIds, importMode, importBankId, importDedupe], () => {
  scheduleImportPlan()
}, { deep: true })

const importSubmitting = ref(false)
const banksCache = ref<any[]>([])
let importBanksLoaded = false

const localBankOptions = computed(() =>
  banksCache.value
    .filter(b => (b as any).scopeType === 'USER' && (b as any).kind !== 'WRONG')
    .map(b => ({ label: b.name, value: b.id }))
)

async function openImport(packUid: string, initialIds?: number[], modeOverride?: 'NEW_BANK' | 'EXISTING_BANK') {
  detailShow.value = false
  importShow.value = true
  importDetailLoading.value = true
  importDetail.value = null
  importPlan.value = null
  importMode.value = modeOverride || 'NEW_BANK'
  importOverrideSubject.value = null
  importSyncTags.value = true
  importDedupe.value = true
  if (!importBanksLoaded) {
    try {
      const b = await bankApi.list()
      banksCache.value = b.banks || []
      importBanksLoaded = true
    } catch { /* 后续重试 */ }
  }
  try {
    const d = await sharePackApi.detail(packUid)
    importDetail.value = d
    importBankName.value = `${d.title}（共享引入）`.slice(0, 120)
    importCheckedIds.value = initialIds && initialIds.length
      ? (d.items || []).filter((it: any) => initialIds.includes(Number(it.itemId))).map((it: any) => Number(it.itemId))
      : (d.items || []).map((it: any) => Number(it.itemId))
    if (!importBankId.value || !localBankOptions.value.some(o => o.value === importBankId.value)) {
      importBankId.value = localBankOptions.value[0]?.value ?? null
    }
    await loadImportPlan()
  } catch {
    importShow.value = false
  } finally {
    importDetailLoading.value = false
  }
}

function toggleAllImportItems() {
  const all = (importDetail.value?.items || []).map((it: any) => Number(it.itemId))
  importCheckedIds.value = importCheckedIds.value.length === all.length ? [] : all
}

function importItemChip(it: any) {
  const a = importActionMap.value.get(Number(it.itemId))
  if (!importDedupe.value || !a) return null
  if (a.action === 'REUSE_IMPORTED') {
    if (a.alreadyInTarget) return { label: '已在目标题库，不重复加', type: 'success' as const }
    return { label: '复用之前引入的题', type: 'success' as const }
  }
  if (a.action === 'REUSE_CONTENT') {
    if (a.alreadyInTarget) return { label: '已在目标题库，不重复加', type: 'success' as const }
    return { label: '复用本地已有原题（不新建）', type: 'success' as const }
  }
  return { label: '复制新建一份本地题', type: 'info' as const }
}

async function submitImport() {
  if (!importDetail.value || importSubmitting.value) return
  if (!importCheckedIds.value.length) { message.warning('请至少勾选一道要引入的题目'); return }
  if (importMode.value === 'EXISTING_BANK' && !importBankId.value) { message.warning('请选择要接收的本地题库'); return }
  if (importMode.value === 'NEW_BANK' && !importBankName.value.trim()) { message.warning('请填写新题库名称'); return }
  importSubmitting.value = true
  try {
    const res = await sharePackApi.importPack(importDetail.value.packUid, {
      targetMode: importMode.value,
      bankId: importMode.value === 'EXISTING_BANK' ? importBankId.value : undefined,
      bankName: importMode.value === 'NEW_BANK' ? importBankName.value.trim() : undefined,
      itemIds: importCheckedIds.value,
      subjectCode: importOverrideSubject.value || undefined,
      syncTags: importSyncTags.value,
      dedupe: importDedupe.value,
    })
    importShow.value = false
    importResult.value = res
    importResultShow.value = true
    refreshDictCatalog(true)
    if (activeTab.value === 'market') { loadMarket(); loadMarketFacets() }
  } catch {
  } finally {
    importSubmitting.value = false
  }
}

const importResultShow = ref(false)
const importResult = ref<any | null>(null)

// ---------------- 发布共享包 ----------------
let publishInitDone = false
const title = ref('')
const description = ref('')
const selectedMap = ref<Map<number, any>>(new Map())
const includeSourceInfo = ref(true)
const ALL_SOURCE_FIELDS = ['bookName', 'chapterName', 'section', 'part', 'subNo', 'sourceNote']

const packLabels = ref<{ name: string; color: string }[]>([])
const labelInput = ref('')
const labelColor = ref('#224D48')

function addPackLabel() {
  const n = labelInput.value.trim()
  if (!n) return
  if (packLabels.value.some(l => l.name === n)) { message.warning('标签名重复'); return }
  if (packLabels.value.length >= 12) { message.warning('包标签最多 12 个'); return }
  packLabels.value.push({ name: n, color: labelColor.value })
  labelInput.value = ''
}

const pickBanks = ref<any[]>([])
const pickBankId = ref<number | null>(null)
const pickSubject = ref<string | null>(null)
const pickKw = ref('')
const candidates = ref<any[]>([])
const candidatesLoading = ref(false)
let pickSeq = 0

const pickBankOptions = computed(() =>
  pickBanks.value.filter(b => (b as any).kind !== 'WRONG').map(b => ({
    label: `${b.name}${(b as any).scopeType === 'SYSTEM' ? '（公共）' : ''}`,
    value: b.id,
  }))
)
const selectedList = computed(() => Array.from(selectedMap.value.values()))

async function initPublishData() {
  publishInitDone = true
  refreshDictCatalog(true)
  try {
    const b = await bankApi.list()
    pickBanks.value = b.banks || []
  } catch {}
  await loadCandidates()
}

async function loadCandidates() {
  const seq = ++pickSeq
  candidatesLoading.value = true
  try {
    const rows = await sharePackApi.selectableQuestions({
      bankId: pickBankId.value || undefined,
      keyword: pickKw.value.trim() || undefined,
      subject: pickSubject.value || undefined,
    })
    if (seq !== pickSeq) return
    candidates.value = rows || []
  } finally {
    if (seq === pickSeq) candidatesLoading.value = false
  }
}

function isSelected(id: number) { return selectedMap.value.has(Number(id)) }

function toggleCandidate(q: any, checked: boolean) {
  const next = new Map(selectedMap.value)
  if (checked) next.set(Number(q.id), q)
  else next.delete(Number(q.id))
  selectedMap.value = next
}

function selectCurrentPage(checked: boolean) {
  const next = new Map(selectedMap.value)
  for (const q of candidates.value) {
    if (checked) next.set(Number(q.id), q)
    else next.delete(Number(q.id))
  }
  selectedMap.value = next
}

function removeSelected(id: number) {
  const next = new Map(selectedMap.value)
  next.delete(Number(id))
  selectedMap.value = next
}

const selectedModalShow = ref(false)
const confirmPublishShow = ref(false)
const publishing = ref(false)

function askPublish() {
  if (!title.value.trim()) { message.warning('请填写包名'); return }
  if (!selectedMap.value.size) { message.warning('请至少勾选一道题目'); return }
  confirmPublishShow.value = true
}

async function doPublish() {
  if (publishing.value) return
  publishing.value = true
  try {
    const d = await sharePackApi.publish({
      title: title.value.trim(),
      description: description.value.trim(),
      questionIds: selectedList.value.map(q => Number(q.id)),
      optionalFields: includeSourceInfo.value ? ALL_SOURCE_FIELDS : [],
      labels: packLabels.value,
      confirmPublic: true,
    })
    confirmPublishShow.value = false
    message.success(`共享包「${d.title}」已发布（${d.items?.length || 0} 题）`)
    loadMarketFacets()
    title.value = ''
    description.value = ''
    packLabels.value = []
    includeSourceInfo.value = true
    selectedMap.value = new Map()
    switchTab('mine')
  } catch {
  } finally {
    publishing.value = false
  }
}

onMounted(() => {
  refreshDictCatalog(true)
  loadMarket()
  loadMarketFacets()
})
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">共享题库</h1>
        <div class="page-subtitle">这里汇集大家公开发布的「共享包」。挑中后一键引入，题目会复制成你自己的本地题，本地缺少的科目和标签会自动补齐；之后包被作者撤回也不影响你已引入的题目。</div>
      </div>
    </div>

    <NTabs :value="activeTab" type="line" animated @update:value="switchTab">
      <NTab name="market" tab="发现共享包" />
      <NTab name="publish" tab="发布共享包" />
      <NTab name="mine" tab="我的发布" />
    </NTabs>

    <!-- 发现共享包 -->
    <div v-if="activeTab === 'market'" class="tab-pane">
      <NCard size="small" style="margin-bottom: 14px" :content-style="{ padding: '10px 14px' }">
        <div class="filter-stack">
          <div class="filter-bar">
            <div class="filter-left">
              <NInput v-model:value="keyword" clearable placeholder="搜索包名、简介、包标签或题干内容" style="flex: 1 1 230px; min-width: 180px; max-width: 360px" @keyup.enter="searchMarket" />
              <NSelect v-model:value="subjectNameFilter" clearable filterable placeholder="按科目筛选" :options="subjectFilterOptions" style="flex: 0 1 210px; min-width: 140px" />
              <NSelect v-model:value="sortBy" :options="sortOptions" style="width: 136px" />
              <NCheckbox v-model:checked="hideImported" style="white-space: nowrap">只看未引入过的</NCheckbox>
            </div>
            <div class="filter-meta">
              <span class="muted-text" style="white-space:nowrap">共 <b style="color:inherit">{{ marketTotal }}</b> 个共享包</span>
              <NButton v-if="hasActiveFilter" size="tiny" text type="primary" @click="clearMarketFilters">清空筛选</NButton>
            </div>
          </div>
          <div v-if="facets.labels.length" class="label-filter-row">
            <span class="muted-text" style="font-size:12px; white-space:nowrap">包标签：</span>
            <NTag
              v-for="l in facets.labels" :key="l.name" size="small" :bordered="false"
              :color="tagChipColor(l)" class="clickable-label"
              :class="{ 'label-active': labelFilter === l.name }"
              :style="labelFilter === l.name ? { boxShadow: '0 0 0 1.5px ' + l.color } : {}"
              title="点击按此包标签筛选，再次点击取消"
              @click="toggleLabelFilter(l.name)"
            >{{ l.name }}</NTag>
          </div>
        </div>
      </NCard>

      <NSpin :show="marketLoading">
        <div v-if="marketList.length" class="pack-grid">
          <NCard v-for="p in marketList" :key="p.packUid" class="pack-card" :bordered="true" size="small">
            <template #header>
              <div class="card-title-line">
                <span class="card-title" :title="p.title">{{ p.title }}</span>
                <NTag v-if="p.imported" type="success" size="tiny" :bordered="false">已引入过</NTag>
              </div>
            </template>
            <div class="pack-body">
              <div class="desc-line" :class="{ 'desc-empty': !p.description }">{{ p.description || '作者暂未填写简介' }}</div>
              <div v-if="p.subjectNames?.length || p.labels?.length" class="tag-row">
                <NTag v-for="s in (p.subjectNames || []).slice(0, 3)" :key="'s'+s" size="small" type="info" :bordered="false">{{ s }}</NTag>
                <NTag v-for="l in (p.labels || []).slice(0, 3)" :key="'l'+l.name" size="small" :bordered="false" :color="tagChipColor(l)" class="clickable-label" title="点击按此包标签筛选" @click="toggleLabelFilter(l.name)">{{ l.name }}</NTag>
              </div>
              <div v-if="p.fieldSummary?.tags?.length" class="tag-row tag-subrow">
                <span class="muted-text mini-label">标签</span>
                <NTag v-for="t in p.fieldSummary.tags.slice(0, 4)" :key="t.categoryName + '-' + t.name" size="tiny" :bordered="false" :color="tagChipColor(t)" :title="'标签类别：' + t.categoryName">{{ t.name }}</NTag>
                <span v-if="p.fieldSummary.tags.length > 4" class="muted-text" style="font-size:11px; white-space:nowrap">+{{ p.fieldSummary.tags.length - 4 }}</span>
              </div>
              <div v-if="p.fieldSummary?.qTypes?.length" class="qtype-line">
                <span v-for="(qt, i) in p.fieldSummary.qTypes" :key="qt.code">{{ i ? ' · ' : '' }}{{ qt.name }} {{ qt.count }} 题</span>
              </div>
              <div v-if="p.previewStems?.length" class="preview-box">
                <div v-for="(st, i) in p.previewStems.slice(0, 2)" :key="i" class="preview-line" :title="st">{{ i + 1 }}. {{ st }}</div>
              </div>
              <div class="author-line">
                <NAvatar :size="22" round :src="p.authorAvatar || undefined">{{ String(p.authorName || 'U').slice(0, 1) }}</NAvatar>
                <span class="muted-text" style="font-size:12px">发布者</span>
                <span class="author-name">{{ p.authorName }}</span>
              </div>
            </div>
            <template #footer>
              <div class="card-footer-row">
                <span class="count-text">共 {{ p.itemCount }} 题</span>
                <NSpace :size="8">
                  <NButton size="small" secondary @click="openDetail(p.packUid)">查看详情</NButton>
                  <NButton size="small" type="primary" @click="openImport(p.packUid)">引入</NButton>
                </NSpace>
              </div>
            </template>
          </NCard>
        </div>
        <NCard v-else>
          <NEmpty description="暂时没有符合条件的共享包，换个关键词或去发布第一个共享包">
            <template #extra>
              <NButton size="small" type="primary" secondary @click="switchTab('publish')">去发布共享包</NButton>
            </template>
          </NEmpty>
        </NCard>
      </NSpin>

      <div v-if="marketTotal > marketSize || marketSize !== 24" style="display:flex; justify-content:center; margin-top:16px">
        <NPagination
          :page="marketPage" :page-size="marketSize" :item-count="marketTotal"
          show-size-picker :page-sizes="[24, 48, 96]"
          @update:page="(pg: number) => { marketPage = pg; loadMarket() }"
          @update:page-size="(sz: number) => { marketSize = sz; marketPage = 1; loadMarket() }"
        />
      </div>
    </div>

    <!-- 发布共享包 -->
    <div v-else-if="activeTab === 'publish'" class="tab-pane">
      <div class="publish-grid">
        <NCard title="1. 包的基本信息">
          <NSpace vertical :size="12" style="width:100%">
            <div>
              <div class="field-label">包名（必填）</div>
              <NInput v-model:value="title" maxlength="120" show-count placeholder="例如：操作系统期末精选 30 题 + 英语翻译小练" />
            </div>
            <div>
              <div class="field-label">简介</div>
              <NInput v-model:value="description" type="textarea" :rows="4" maxlength="2000" show-count placeholder="介绍这个包适合谁、包含哪些内容、建议使用顺序等" />
            </div>
            <div>
              <div class="field-label">包标签（仅用于在共享题库中展示和查找，不写入对方题目的标签）</div>
              <NSpace align="center" wrap :size="8">
                <NTag v-for="(l, i) in packLabels" :key="l.name" closable size="small" :color="{ borderColor: l.color, color: l.color + '18', textColor: l.color }" @close="packLabels.splice(i, 1)">{{ l.name }}</NTag>
                <NInput v-model:value="labelInput" size="small" placeholder="标签名" style="width: 130px" @keyup.enter="addPackLabel" />
                <NColorPicker v-model:value="labelColor" size="small" style="width: 64px" :show-alpha="false" />
                <NButton size="small" secondary @click="addPackLabel">添加</NButton>
              </NSpace>
            </div>
            <div>
              <div class="field-label">是否附带出处信息</div>
              <NCheckbox v-model:checked="includeSourceInfo">附带教材与出处信息（教材名、原资料章节、卷内板块、题号等）</NCheckbox>
              <div class="muted-text" style="margin-top:6px; line-height:1.7">
                勾上后对方能看到题目出自哪本教材或资料的哪一章，方便查找；不想透露资料来源可以不勾。题目上的科目和标签会自动随包带上，对方本地没有会自动新建；你自己的作答、笔记、错题状态不会发布。
              </div>
            </div>
          </NSpace>
        </NCard>

        <NCard title="2. 挑选题目（可跨题库/筛选累积）">
          <NSpace vertical :size="10" style="width:100%">
            <NSpace wrap align="center" :size="8">
              <NSelect v-model:value="pickBankId" size="small" clearable filterable placeholder="默认：我的本地题目" :options="pickBankOptions" style="width: 220px" @update:value="loadCandidates" />
              <NSelect v-model:value="pickSubject" size="small" clearable placeholder="全部科目" :options="SUBJECT_CODE_OPTIONS" style="width: 150px" @update:value="loadCandidates" />
              <NInput v-model:value="pickKw" size="small" clearable placeholder="搜索题干 / 题号" style="width: 190px" @keyup.enter="loadCandidates" />
              <NButton size="small" secondary :loading="candidatesLoading" @click="loadCandidates">查询</NButton>
            </NSpace>
            <NSpace align="center" justify="space-between" wrap>
              <NSpace :size="8">
                <NButton size="tiny" secondary @click="selectCurrentPage(true)">全选当前列表</NButton>
                <NButton size="tiny" secondary @click="selectCurrentPage(false)">取消当前列表</NButton>
              </NSpace>
              <NSpace :size="8" align="center">
                <NTag type="primary" size="small" :bordered="false">已选 {{ selectedList.length }} 题</NTag>
                <NButton size="tiny" text type="primary" @click="selectedModalShow = true">查看已选</NButton>
                <NButton v-if="selectedList.length" size="tiny" text type="error" @click="selectedMap = new Map()">清空</NButton>
              </NSpace>
            </NSpace>
            <div style="max-height: 480px; overflow: auto; border-top: 1px solid rgba(128,128,128,.16)">
              <div v-for="q in candidates" :key="q.id" class="pick-row">
                <NCheckbox :checked="isSelected(q.id)" @update:checked="(v: boolean) => toggleCandidate(q, v)" />
                <div style="flex:1; min-width:0">
                  <div class="pick-stem">{{ q.stemBrief || q.qid }}</div>
                  <div class="muted-text" style="margin-top:4px">
                    <NTag size="tiny" :bordered="false" style="margin-right:6px">{{ q.subjectName }}</NTag>
                    {{ qTypeLabel(q.qType) }} · {{ q.qid }}<span v-if="q.bookName"> · {{ q.bookName }}</span>
                    <NTag v-for="t in (q.tags || []).slice(0, 4)" :key="t.id" size="tiny" :color="tagChipColor({ color: t.color })" :title="'标签类别：' + (t.categoryName || '')" style="margin-left:4px">{{ t.name }}</NTag>
                  </div>
                </div>
              </div>
              <div v-if="!candidates.length && !candidatesLoading" class="muted-text" style="text-align:center; padding: 30px 0">没有匹配的题目</div>
            </div>
            <div style="display:flex; justify-content:flex-end; padding-top:6px">
              <NButton type="primary" size="medium" :disabled="!title.trim() || !selectedList.length" @click="askPublish">发布共享包</NButton>
            </div>
          </NSpace>
        </NCard>
      </div>
    </div>

    <!-- 我的发布 -->
    <div v-else class="tab-pane">
      <NSpin :show="mineLoading">
        <div v-if="mineList.length" class="pack-grid">
          <NCard v-for="p in mineList" :key="p.packUid" class="pack-card" :bordered="true" size="small">
            <template #header>
              <div class="card-title-line">
                <span class="card-title" :title="p.title">{{ p.title }}</span>
                <NTag v-if="p.status === 'PUBLISHED'" type="success" size="tiny" :bordered="false">已发布</NTag>
                <NTag v-else size="tiny" :bordered="false">已撤回</NTag>
              </div>
            </template>
            <div class="pack-body">
              <div class="desc-line" :class="{ 'desc-empty': !p.description }">{{ p.description || '暂未填写简介' }}</div>
              <div v-if="p.subjectNames?.length || p.labels?.length" class="tag-row">
                <NTag v-for="s in (p.subjectNames || []).slice(0, 3)" :key="'s'+s" size="small" type="info" :bordered="false">{{ s }}</NTag>
                <NTag v-for="l in (p.labels || []).slice(0, 3)" :key="'l'+l.name" size="small" :bordered="false" :color="tagChipColor(l)" class="clickable-label" title="点击按此包标签筛选" @click="toggleLabelFilter(l.name)">{{ l.name }}</NTag>
              </div>
              <div v-if="p.fieldSummary?.tags?.length" class="tag-row tag-subrow">
                <span class="muted-text mini-label">标签</span>
                <NTag v-for="t in p.fieldSummary.tags.slice(0, 4)" :key="t.categoryName + '-' + t.name" size="tiny" :bordered="false" :color="tagChipColor(t)" :title="'标签类别：' + t.categoryName">{{ t.name }}</NTag>
                <span v-if="p.fieldSummary.tags.length > 4" class="muted-text" style="font-size:11px; white-space:nowrap">+{{ p.fieldSummary.tags.length - 4 }}</span>
              </div>
              <div v-if="p.fieldSummary?.qTypes?.length" class="qtype-line">
                <span v-for="(qt, i) in p.fieldSummary.qTypes" :key="qt.code">{{ i ? ' · ' : '' }}{{ qt.name }} {{ qt.count }} 题</span>
              </div>
              <div class="muted-text" style="margin-top:auto; padding-top:10px; font-size:12px">发布于 {{ String(p.publishedAt || '').slice(0, 16).replace('T', ' ') }}</div>
            </div>
            <template #footer>
              <div class="card-footer-row">
                <span class="count-text">共 {{ p.itemCount }} 题</span>
                <NSpace :size="8">
                  <NButton size="small" secondary @click="openDetail(p.packUid)">查看详情</NButton>
                  <NButton v-if="p.status === 'PUBLISHED'" size="small" type="error" secondary @click="askWithdraw(p.packUid)">撤回</NButton>
                </NSpace>
              </div>
            </template>
          </NCard>
        </div>
        <NCard v-else><NEmpty description="你还没有发布过共享包，去「发布共享包」分享你的题目吧" /></NCard>
      </NSpin>
    </div>

    <!-- 包详情弹窗 -->
    <NModal v-model:show="detailShow" preset="card" :style="{ width: '920px' }" :title="detailData ? detailData.title : '共享包详情'" style="max-width: 96vw">
      <NSpin :show="detailLoading">
        <template v-if="detailData">
          <div class="detail-meta">
            <NSpace align="center" :size="10" wrap>
              <NAvatar :size="28" round :src="detailData.authorAvatar || undefined">{{ String(detailData.authorName || 'U').slice(0, 1) }}</NAvatar>
              <span>{{ detailData.authorName }}</span>
              <NTag :type="detailData.status === 'PUBLISHED' ? 'success' : 'default'" size="small">{{ detailData.status === 'PUBLISHED' ? '公开中' : '已撤回' }}</NTag>
              <span class="muted-text">共 {{ detailData.itemCount }} 题</span>
              <NTag v-for="l in (detailData.labels || [])" :key="l.name" size="tiny">{{ l.name }}</NTag>
            </NSpace>
          </div>
          <div v-if="detailData.description" class="desc-line" style="margin: 10px 0; white-space: pre-wrap">{{ detailData.description }}</div>
          <NAlert v-if="detailData.myImports && detailData.myImports.length" type="success" :bordered="false" style="margin-bottom: 10px">
            你已引入过该包（例如：{{ detailData.myImports.map((m: any) => `${m.bankName}·${m.copiedCount}题`).join('、') }}）。再次引入时会自动识别本地已有的相同题目，默认复用而不重复建题。
          </NAlert>
          <div v-if="detailData.status === 'PUBLISHED'" style="display:flex; justify-content:space-between; align-items:center; margin: 8px 0 12px">
            <span class="muted-text">勾选详情中的题目后点击底部「引入所选」，也可以直接引入全部：</span>
            <NCheckbox
              :checked="detailCheckedIds.length === (detailData.items || []).length && detailCheckedIds.length > 0"
              :indeterminate="detailCheckedIds.length > 0 && detailCheckedIds.length < (detailData.items || []).length"
              @update:checked="(v: boolean) => { detailCheckedIds = v ? (detailData.items || []).map((i: any) => Number(i.itemId)) : [] }"
            >全选</NCheckbox>
          </div>
          <NCard size="small" title="包内涉及的属性（引入时会同步到你的本地）" style="margin: 10px 0 14px">
            <NSpace vertical :size="8">
              <div>
                <span class="muted-text" style="font-size:12px; margin-right:8px">科目：</span>
                <NTag v-for="s in (detailData.fieldSummary?.subjects || [])" :key="s.name" size="small" type="info" :bordered="false" style="margin:2px 4px 2px 0">{{ s.name }} × {{ s.count }}</NTag>
              </div>
              <div>
                <span class="muted-text" style="font-size:12px; margin-right:8px">题目标签：</span>
                <template v-if="detailData.fieldSummary?.tags?.length">
                  <NTag v-for="t in detailData.fieldSummary.tags" :key="t.categoryName + '-' + t.name" size="small" :color="tagChipColor(t)" :title="'标签类别：' + t.categoryName + '（同色同类）'" style="margin:2px 4px 2px 0">{{ t.name }}</NTag>
                </template>
                <span v-else class="muted-text" style="font-size:12px">包内题目暂未打标签</span>
              </div>
              <div class="muted-text" style="font-size:12px">
                题型构成：<span v-for="(qt, i) in (detailData.fieldSummary?.qTypes || [])" :key="qt.code">{{ i ? ' · ' : '' }}{{ qt.name }} {{ qt.count }} 题</span>
              </div>
              <template v-if="detailData.fieldSummary?.sources?.length">
                <div v-for="src in detailData.fieldSummary.sources" :key="src.field" class="muted-text" style="font-size:12px">
                  {{ src.label }}：<span style="color:inherit">{{ src.values.join('、') }}</span><span v-if="src.totalDistinct > src.values.length"> 等 {{ src.totalDistinct }} 项</span>
                </div>
              </template>
              <div class="muted-text" style="font-size:12px; line-height:1.6">
                同步规则：科目按「科目名称」在你的科目表里匹配、缺则自动新建；标签按「类别名 + 标签名」在你的标签库里匹配、缺则自动新建。新建的本地题会挂上包里的标签；如果复用了你本地已有的题，则保留你原来的标签和修改，不会被覆盖。
              </div>
            </NSpace>
          </NCard>

          <div class="detail-items">
            <div v-for="(it, idx) in (detailData.items || [])" :key="it.itemId" class="detail-item">
              <div style="display:flex; gap:10px; align-items:flex-start">
                <NCheckbox v-if="detailData.status === 'PUBLISHED'" :checked="detailCheckedIds.includes(Number(it.itemId))" @update:checked="(v: boolean) => { const id = Number(it.itemId); detailCheckedIds = v ? [...detailCheckedIds, id] : detailCheckedIds.filter(x => x !== id) }" />
                <div style="flex:1; min-width:0">
                  <NSpace align="center" :size="6" style="margin-bottom:6px">
                    <NTag size="tiny" :type="it.subject?.tagType || 'info'" :bordered="false">{{ it.subject?.name }}</NTag>
                    <NTag v-for="t in (it.tags || [])" :key="t.categoryName + '-' + t.name" size="tiny" :color="tagChipColor({ color: t.categoryColor })" :title="'标签类别：' + t.categoryName">{{ t.name }}</NTag>
                    <span class="muted-text">#{{ idx + 1 }} · {{ qTypeLabel(it.qType) }} · 满分 {{ it.body?.maxScore }}</span>
                  </NSpace>
                  <div class="md-body" v-html="renderMarkdown(it.body?.stemMd || '')" />
                  <ul v-if="normalizeOptions(it.body?.opts).length" class="opt-list">
                    <li v-for="(opt, oi) in normalizeOptions(it.body?.opts)" :key="oi">
                      <b>{{ optionLetter(oi) }}.</b> <span v-if="opt.html" v-html="opt.html" /><span v-else>{{ opt.text }}</span>
                    </li>
                  </ul>
                  <div v-if="it.body?.bookName" class="muted-text" style="margin-top:4px">来源：{{ it.body.bookName }}<span v-if="it.body.chapterName"> · {{ it.body.chapterName }}</span></div>
                  <details class="ans-details">
                    <summary>查看参考答案与解析</summary>
                    <div class="md-body" v-html="renderMarkdown(it.body?.answerMd || '')" />
                    <div v-if="it.body?.analysisMd" class="md-body analysis-box" v-html="renderMarkdown(it.body.analysisMd)" />
                  </details>
                </div>
              </div>
            </div>
          </div>
        </template>
      </NSpin>
      <template #footer>
        <NSpace justify="end">
          <NButton v-if="detailData?.isAuthor && detailData?.status === 'PUBLISHED'" type="error" secondary @click="askWithdraw(detailData.packUid)">撤回发布</NButton>
          <NButton @click="detailShow = false">关闭</NButton>
          <NButton v-if="detailData?.status === 'PUBLISHED'" type="primary" @click="openImport(detailData.packUid, detailCheckedIds.length ? detailCheckedIds : undefined)">
            引入{{ detailCheckedIds.length ? `所选（${detailCheckedIds.length} 题）` : '整包' }}
          </NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 引入弹窗（唯一一套） -->
    <NModal v-model:show="importShow" preset="card" :style="{ width: '680px' }" title="引入共享包到本地" :mask-closable="false">
      <NSpin :show="importDetailLoading">
        <NSpace v-if="importDetail" vertical :size="12" style="width:100%">
          <div class="muted-text">包名：<b style="color:inherit">{{ importDetail.title }}</b>（共 {{ importDetail.itemCount }} 题）</div>
          <div>
            <div class="field-label">目标位置</div>
            <NRadioGroup v-model:value="importMode" size="small">
              <NRadioButton value="NEW_BANK">新建本地题库</NRadioButton>
              <NRadioButton value="EXISTING_BANK">引入已有本地题库</NRadioButton>
            </NRadioGroup>
          </div>
          <NInput v-if="importMode === 'NEW_BANK'" v-model:value="importBankName" maxlength="120" placeholder="新本地题库名称" />
          <NSelect v-else v-model:value="importBankId" filterable :options="localBankOptions" placeholder="选择我自己的本地题库（不含错题总库）" />
          <div>
            <div class="field-label">统一指定科目（可选，默认按包内各题科目名称自动匹配/新建）</div>
            <NSelect v-model:value="importOverrideSubject" clearable :options="SUBJECT_CODE_OPTIONS" placeholder="自动按名称匹配我的科目，没有则新建" />
          </div>
          <div style="border:1px solid rgba(128,128,128,.18); border-radius:8px; padding:10px 12px">
            <NSpace vertical :size="8">
              <NCheckbox v-model:checked="importDedupe">自动去重：本地已有的相同题目直接复用，不重复建题（推荐）</NCheckbox>
              <NCheckbox v-model:checked="importSyncTags">同步题目上的标签到我的标签库（本地没有的类别或标签自动新建）</NCheckbox>
            </NSpace>
            <div v-if="importPreview.qCount" style="margin-top:8px; font-size:12px; line-height:1.7">
              <div>
                <span class="muted-text">本次所选将涉及科目：</span>
                <template v-if="importPreview.subjectNames.length">
                  <span v-for="n in importPreview.subjectNames" :key="n" style="display:inline-block; margin:2px 4px 2px 0; padding:0 6px; border-radius:4px; background:rgba(32,128,118,.12)">{{ n }}</span>
                </template>
                <span v-else class="muted-text">（仅统一指定科目或所选题为同名科目）</span>
              </div>
              <div v-if="importSyncTags" style="margin-top:4px">
                <span class="muted-text">本次所选将同步标签：</span>
                <template v-if="importPreview.tags.length">
                  <NTag v-for="t in importPreview.tags" :key="t.categoryName + '-' + t.name" size="tiny" :color="tagChipColor(t)" :title="'类别：' + t.categoryName" style="margin:2px 4px 2px 0">{{ t.name }}</NTag>
                  <span v-if="importPreview.extraTagCount" class="muted-text">+{{ importPreview.extraTagCount }}</span>
                </template>
                <span v-else class="muted-text">所选题目没有标签</span>
              </div>
            </div>
          </div>
          <NAlert v-if="importCheckedIds.length" type="info" :bordered="false" :show-icon="false">
            <div v-if="importPlan && !importPlanLoading">
              <span v-if="importDedupe">
                本次已选 <b>{{ importPlan.selectedCount }}</b> 题：复制新建 <b>{{ importPlan.createCount }}</b> 题，
                直接复用本地已有题 <b>{{ importPlan.reuseCount }}</b> 题（复用只是把已有原题加进目标题库，不新建题目行，也不改它的标签）<template v-if="importPlan.alreadyInTargetCount">；其中 {{ importPlan.alreadyInTargetCount }} 题已在目标题库里，不会重复加入</template>。
              </span>
              <span v-else>已关闭去重：本次将为全部 <b>{{ importPlan.selectedCount }}</b> 道勾选题各新建一份本地副本。</span>
            </div>
            <div v-else>正在计算本次会新建多少题、复用多少题…</div>
          </NAlert>
          <div>
            <div style="display:flex; justify-content:space-between; margin-bottom:6px">
              <span class="field-label" style="margin:0">勾选要引入的题目（已选 {{ importCheckedIds.length }} / {{ importDetail.items?.length || 0 }}）</span>
              <NButton size="tiny" text type="primary" @click="toggleAllImportItems">{{ importCheckedIds.length === (importDetail.items?.length || 0) ? '清空' : '全选' }}</NButton>
            </div>
            <div class="import-item-list">
              <NCheckboxGroup v-model:value="importCheckedIds">
                <div v-for="it in (importDetail.items || [])" :key="it.itemId" class="import-check-row">
                  <div style="display:flex; align-items:flex-start; justify-content:space-between; gap:8px">
                    <NCheckbox :value="Number(it.itemId)" style="flex:1; min-width:0">
                      <span style="font-size:12px; margin-right:6px">[{{ it.subject?.name }}]</span>
                      <span class="muted-text">{{ it.stemBrief }}</span>
                    </NCheckbox>
                    <NTag v-if="importCheckedIds.includes(Number(it.itemId)) && importItemChip(it)" :type="importItemChip(it)!.type" size="tiny" :bordered="false" style="flex-shrink:0; margin-top:2px">
                      {{ importItemChip(it)!.label }}
                    </NTag>
                  </div>
                </div>
              </NCheckboxGroup>
            </div>
          </div>
          <div class="muted-text" style="line-height:1.7">
            「复制新建」会在你本地新存一份独立的题（你的私人题库内已有的私有题、或你题库里已收录的相同题会自动识别为复用，直接放进目标题库而不重复建行）。复用时保留原题原有的标签与内容，不会被覆盖；确需多份副本时可取消「自动去重」。
          </div>
        </NSpace>
      </NSpin>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="importSubmitting" @click="importShow = false">取消</NButton>
          <NButton type="primary" :loading="importSubmitting" :disabled="importSubmitting || !importDetail" @click="submitImport">确认引入</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 引入结果弹窗 -->
    <NModal v-model:show="importResultShow" preset="card" :style="{ width: '460px' }" title="引入完成">
      <template v-if="importResult">
        <p style="margin:0 0 10px">已写入本地题库：<b>{{ importResult.localBankName }}</b></p>
        <p style="margin:0 0 6px">本次新建题目：<b>{{ importResult.createdCount }}</b> 题；复用本地已有题目：<b>{{ importResult.reusedCount }}</b> 题<span v-if="importResult.reusedCount">（直接放入目标题库，没有重复建题）</span>。</p>
        <p v-if="importResult.syncTags !== false" style="margin:0 0 6px">本次同步标签到本地题：<b>{{ importResult.syncedTagCount || 0 }}</b> 个；其中新建立标签 <b>{{ importResult.createdTagCount || 0 }}</b> 个（涉及新建类别 <b>{{ importResult.createdTagCategoryCount || 0 }}</b> 个）。</p>
        <p v-if="importResult.createdSubjectCount !== undefined" style="margin:0 0 6px">本次为你的科目表新建科目：<b>{{ importResult.createdSubjectCount || 0 }}</b> 个（同名科目直接复用）。</p>
        <p class="muted-text" style="margin:0">你本地的这些题独立保存，源包之后修改或撤回都不会影响它们；复用的本地原有题保留了你自己的题干修改和标签。</p>
      </template>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="importResultShow = false">继续浏览</NButton>
          <NButton type="primary" @click="importResultShow = false; router.push('/bank-admin')">去题库管理查看</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 查看已选弹窗 -->
    <NModal v-model:show="selectedModalShow" preset="card" :style="{ width: '680px' }" :title="`已选题目（${selectedList.length}）`">
      <div class="import-item-list" style="max-height: 52vh">
        <div v-for="(q, i) in selectedList" :key="q.id" style="display:flex; justify-content:space-between; align-items:center; padding:8px 4px; border-bottom:1px solid rgba(128,128,128,.12)">
          <div style="min-width:0; flex:1">
            <div style="font-size:13px">{{ i + 1 }}. {{ q.stemBrief || q.qid }}</div>
            <div class="muted-text">[{{ q.subjectName }}] {{ q.qid }}</div>
          </div>
          <NButton size="tiny" text type="error" @click="removeSelected(Number(q.id))">移除</NButton>
        </div>
      </div>
      <template #footer>
        <NSpace justify="end">
          <NButton type="error" secondary @click="selectedMap = new Map()">清空全部</NButton>
          <NButton type="primary" @click="selectedModalShow = false">完成</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 公开发布二次确认 -->
    <NModal v-model:show="confirmPublishShow" preset="card" :style="{ width: '500px' }" title="确认公开发布共享包" :mask-closable="false">
      <p style="margin:0 0 8px">即将把以下 <b>{{ selectedList.length }}</b> 道题打包公开发布到「共享题库」：</p>
      <ul style="margin:0 0 10px; padding-left:20px; line-height:1.8">
        <li>包名：<b>{{ title }}</b></li>
        <li>包含题目：{{ selectedList.slice(0, 3).map(q => (q.stemBrief || q.qid || '').slice(0, 24)).join('；') }}{{ selectedList.length > 3 ? ' 等' : '' }}</li>
        <li>出处信息：{{ includeSourceInfo ? '附带（教材、原资料章节、板块、小问序号等）' : '不附带（只发布题目本体）' }}</li>
      </ul>
      <NAlert type="warning" :bordered="false">发布后包里的题目内容就固定了（想改可以撤回后重新发布新包）；即使撤回，别人已经引入到本地的题也不会被收回。你自己的作答、错题状态、笔记和收藏不会发布。</NAlert>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="publishing" @click="confirmPublishShow = false">取消</NButton>
          <NButton type="primary" :loading="publishing" :disabled="publishing" @click="doPublish">确认公开发布</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 撤回确认 -->
    <NModal :show="!!withdrawTarget" preset="card" :style="{ width: '460px' }" title="确认撤回该共享包" :mask-closable="false" @update:show="(v: boolean) => { if (!v) withdrawTarget = null }">
      <p style="margin:0 0 8px">撤回后，该包将立即从「共享题库」下架，其他用户无法再新引入。</p>
      <p class="muted-text" style="margin:0">已经复制引入到其他用户本地的题目<strong>不受影响</strong>。撤回后本包不会重新上架；如想再次分享，可重新发布一个新包。</p>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="withdrawing" @click="withdrawTarget = null">取消</NButton>
          <NButton type="error" :loading="withdrawing" :disabled="withdrawing" @click="doWithdraw">确认撤回</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.tab-pane { margin-top: 16px; }
.filter-stack { display: flex; flex-direction: column; gap: 10px; }
.filter-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px 16px; }
.filter-left { flex: 1 1 520px; display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.filter-meta { display: flex; align-items: center; gap: 10px; margin-left: auto; }
.label-filter-row { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding-top: 8px; border-top: 1px dashed rgba(128,128,128,.18); }
.clickable-label { cursor: pointer; }
.clickable-label:hover { opacity: 0.85; }
.pack-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(100%, 340px), 380px)); gap: 14px; justify-content: start; align-items: stretch; }
.pack-card { display: flex; flex-direction: column; width: 100%; }
.pack-card :deep(.n-card__content) { flex: 1 1 auto; }
.pack-body { display: flex; flex-direction: column; gap: 10px; }
.card-title-line { display: flex; align-items: center; justify-content: space-between; gap: 10px; min-width: 0; }
.card-title { font-weight: 600; font-size: 14.5px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.desc-line { font-size: 12px; opacity: 0.84; line-height: 1.6; min-height: 38px; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.desc-empty { opacity: 0.5; }
.tag-row { display: flex; flex-wrap: wrap; align-items: center; gap: 5px; }
.tag-subrow { gap: 4px; }
.mini-label { font-size: 11.5px; margin-right: 2px; }
.qtype-line { font-size: 12px; opacity: 0.78; line-height: 1.5; }
.preview-box { background: rgba(128,128,128,.08); border-radius: 6px; padding: 7px 10px; display: flex; flex-direction: column; gap: 4px; }
.preview-line { font-size: 12px; line-height: 1.5; opacity: 0.78; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.author-line { display: flex; align-items: center; gap: 6px; margin-top: 2px; }
.author-name { font-size: 12.5px; font-weight: 500; }
.card-footer-row { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.count-text { font-size: 12.5px; font-weight: 600; opacity: 0.85; }
.muted-text { font-size: 12px; opacity: 0.7; }
.publish-grid { display: grid; grid-template-columns: minmax(320px, 0.85fr) minmax(420px, 1.15fr); gap: 14px; align-items: start; }
@media (max-width: 1100px) { .publish-grid { grid-template-columns: 1fr; } }
.field-label { font-size: 12px; font-weight: 600; margin-bottom: 6px; }
.pick-row { display: flex; gap: 10px; align-items: flex-start; padding: 9px 4px; border-bottom: 1px solid rgba(128,128,128,.12); }
.pick-stem { font-size: 13px; line-height: 1.5; }
.detail-meta { margin-bottom: 4px; }
.detail-items { display: flex; flex-direction: column; gap: 10px; max-height: 54vh; overflow-y: auto; }
.detail-item { padding: 10px 12px; border: 1px solid rgba(128,128,128,.18); border-radius: 8px; }
.md-body { font-size: 13px; line-height: 1.7; }
.md-body :deep(p) { margin: 4px 0; }
.md-body :deep(img) { max-width: 100%; }
.opt-list { margin: 4px 0; padding-left: 20px; font-size: 13px; line-height: 1.8; }
.ans-details { margin-top: 6px; font-size: 12px; }
.ans-details summary { cursor: pointer; opacity: 0.75; }
.analysis-box { margin-top: 6px; padding-top: 6px; border-top: 1px dashed rgba(128,128,128,.25); }
.import-item-list { max-height: 240px; overflow-y: auto; border: 1px solid rgba(128,128,128,.18); border-radius: 6px; padding: 6px 10px; }
.import-check-row { padding: 3px 0; }
.import-check-row :deep(.n-checkbox) { align-items: flex-start; }
.import-check-row :deep(.n-checkbox__label) { white-space: normal; line-height: 1.45; }
</style>

