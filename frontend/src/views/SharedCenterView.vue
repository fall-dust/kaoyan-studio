<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  NAlert, NButton, NCard, NCheckbox, NCheckboxGroup, NCollapse, NCollapseItem, NEmpty, NInput, NModal, NPagination,
  NSelect, NSpace, NSpin, NTab, NTabs, NTag, useMessage,
} from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import PackLabelEditor from '@/components/PackLabelEditor.vue'
import UserAvatar from '@/components/UserAvatar.vue'
import SubjectTag from '@/components/SubjectTag.vue'
import { bankApi, sharePackApi } from '@/api'
import { SUBJECT_CODE_OPTIONS, refreshDictCatalog, subjectCodeByName, subjectDisplayLabel } from '@/utils/subjectScope'
import { renderSubjectOption } from '@/utils/subjectRender'
import SubjectLabel from '@/components/SubjectLabel.vue'
import { groupBankOptions, bankOptionFilter } from '@/utils/bankOptions'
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
/** 共享包快照只存科目名称；能对上本账号科目字典的补上代码，统一走「名称（代码）」 */
const subjectFilterOptions = computed(() => facets.value.subjects.map(s => {
  const code = subjectCodeByName(s.name)
  return {
    // label 保留「名称（代码）」纯文本供 filterable 过滤；视觉由 render-label 渲染成灰色小字代码
    label: code ? subjectDisplayLabel(s.name, code) : s.name,
    value: s.name,
    // 能反查到本账号科目代码时交给 render-label 渲染「名称 + 灰色代码」；查不到则纯文本显示快照名
    code: code || '',
    name: s.name,
  }
}))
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
    message.success('共享包已撤回，可在「我的发布」编辑信息、重新发布或以它为底新建')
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

// ---------------- 编辑基本信息 / 重新发布 / 归档 / 以旧包为底新建 ----------------
const editShow = ref(false)
const editTarget = ref<string | null>(null)
const editTitle = ref('')
const editDescription = ref('')
const editLabels = ref<{ name: string; color: string }[]>([])
const editSaving = ref(false)

function openEdit(p: any) {
  editTarget.value = p.packUid
  editTitle.value = p.title || ''
  editDescription.value = p.description || ''
  editLabels.value = (p.labels || [])
    .filter((l: any) => String(l?.name || '').trim())
    .map((l: any) => ({ name: String(l.name).trim(), color: /^#[0-9a-fA-F]{6}$/.test(String(l.color || '')) ? l.color : '#224D48' }))
  editShow.value = true
}

async function saveEdit() {
  if (!editTarget.value || editSaving.value) return
  if (!editTitle.value.trim()) { message.warning('请填写包名'); return }
  editSaving.value = true
  try {
    const pu = editTarget.value
    await sharePackApi.updateBasicInfo(pu, {
      title: editTitle.value.trim(),
      description: editDescription.value.trim(),
      labels: editLabels.value,
    })
    message.success('基本信息已更新')
    editShow.value = false
    await loadMine()
    if (detailShow.value && detailData.value?.packUid === pu) {
      openDetail(pu, detailCheckedIds.value.length ? detailCheckedIds.value : undefined)
    }
    loadMarketFacets()
  } catch {
  } finally {
    editSaving.value = false
  }
}

const republishing = ref<string | null>(null)
async function doRepublish(p: any) {
  if (!p?.packUid || republishing.value) return
  republishing.value = p.packUid
  try {
    const r = await sharePackApi.republish(p.packUid)
    message.success(r?.republished === false ? '该共享包已处于公开状态' : '已原样重新上架，题目内容未变动')
    await loadMine()
    if (detailShow.value && detailData.value?.packUid === p.packUid) {
      openDetail(p.packUid, detailCheckedIds.value.length ? detailCheckedIds.value : undefined)
    }
    loadMarket(); loadMarketFacets()
  } catch {
  } finally {
    republishing.value = null
  }
}

const archiveTarget = ref<any | null>(null)
const archiving = ref(false)
function askArchive(p: any) { archiveTarget.value = p }
async function doArchive() {
  if (!archiveTarget.value || archiving.value) return
  archiving.value = true
  try {
    const pu = archiveTarget.value.packUid
    await sharePackApi.archive(pu)
    message.success('已从「我的发布」隐藏该记录（包仍保留，已引入用户不受影响）')
    archiveTarget.value = null
    if (detailData.value?.packUid === pu) detailShow.value = false
    await loadMine()
  } catch {
  } finally {
    archiving.value = false
  }
}

const forking = ref<string | null>(null)
/** 以旧包为底新建：只把旧包基本信息与能按内容指纹匹配到的本地题带入发布表单，发布时生成新包。 */
async function useAsDraft(p: any) {
  const packUid = typeof p === 'string' ? p : p?.packUid
  if (!packUid || forking.value) return
  forking.value = packUid
  try {
    const d = await sharePackApi.forkDraft(packUid)
    if (!publishInitDone) await initPublishData()
    title.value = d.title || ''
    description.value = d.description || ''
    packLabels.value = (d.labels || [])
      .filter((l: any) => String(l?.name || '').trim())
      .map((l: any) => ({ name: String(l.name).trim(), color: /^#[0-9a-fA-F]{6}$/.test(String(l.color || '')) ? l.color : '#224D48' }))
    includeSourceInfo.value = (d.optionalFields || []).length > 0
    const next = new Map<number, any>()
    for (const q of (d.questions || [])) next.set(Number(q.id), q)
    selectedMap.value = next
    detailShow.value = false
    activeTab.value = 'publish'
    if (Number(d.unmatchedCount || 0) > 0) {
      message.warning(`已带入基本信息和 ${next.size} 道题；另有 ${d.unmatchedCount} 道题在现有本地题中未匹配到（可能已删除或改过题干/选项），请手动补选`, { duration: 6000 })
    } else {
      message.success(`已带入旧包的基本信息和全部 ${next.size} 道题，可修改后发布为新包`)
    }
    loadMine()
  } catch {
  } finally {
    forking.value = null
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
  // 保留原始科目名/代码，展示统一交给 SubjectLabel（名称 + 灰色小字代码）
  const subjectNames = overrideOpt
    ? [String(overrideOpt.value)]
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
const importModeItems = [
  { value: 'NEW_BANK' as const, label: '新建本地题库' },
  { value: 'EXISTING_BANK' as const, label: '引入已有本地题库' },
]
const importBankName = ref('')
const importBankId = ref<number | null>(null)
const importOverrideSubject = ref<string | null>(null)
const importSyncTags = ref(true)
const importDedupe = ref(true)
const importUpdateBody = ref(false)
const importPlan = ref<any | null>(null)
const importPlanLoading = ref(false)
// 新建题库且全部题目都复用自其它题库时，目标新库会是空库：直接拦住并提示改用已有题库或复制新题
const importAllReusedNoNewBank = computed(() =>
  importMode.value === 'NEW_BANK' && importDedupe.value && !!importPlan.value && !importPlanLoading.value
  && Number(importPlan.value.resultingBankCount || 0) === 0)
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
      syncTags: importSyncTags.value,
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

watch([importCheckedIds, importMode, importBankId, importDedupe, importSyncTags], () => {
  scheduleImportPlan()
}, { deep: true })

const importSubmitting = ref(false)
const banksCache = ref<any[]>([])
const importBankGroups = ref<any[]>([])
let importBanksLoaded = false

const localBankOptions = computed(() =>
  groupBankOptions(
    banksCache.value.filter(b => (b as any).scopeType === 'USER' && (b as any).kind !== 'WRONG'),
    importBankGroups.value,
  )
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
  importUpdateBody.value = false
  if (!importBanksLoaded) {
    try {
      const b = await bankApi.list()
      banksCache.value = b.banks || []
      importBankGroups.value = (b as any).groups || []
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
  if (a.action === 'REUSE_IMPORTED' || a.action === 'REUSE_CONTENT') {
    if (a.alreadyInTarget) return { label: '已在目标库·复用', type: 'success' as const }
    if (a.canUpdateBody && importUpdateBody.value) return { label: '复用并更新答案', type: 'warning' as const }
    if (a.bodyDiff) return { label: '复用·答案差异保留', type: 'default' as const }
    if (a.sourceFillCount > 0) return { label: '复用+补空出处', type: 'success' as const }
    return { label: a.action === 'REUSE_IMPORTED' ? '复用已引入题' : '复用本地题', type: 'success' as const }
  }
  return { label: '复制新建', type: 'info' as const }
}

async function submitImport() {
  if (!importDetail.value || importSubmitting.value) return
  if (!importCheckedIds.value.length) { message.warning('请至少勾选一道要引入的题目'); return }
  if (importMode.value === 'EXISTING_BANK' && !importBankId.value) { message.warning('请选择要接收的本地题库'); return }
  if (importMode.value === 'NEW_BANK' && !importBankName.value.trim()) { message.warning('请填写新题库名称'); return }
  if (importAllReusedNoNewBank.value) { message.warning('所选题目本地均已存在并保留在原题库，新建题库会是空库；请选择「引入已有本地题库」，或关闭自动去重改为复制新建'); return }
  importSubmitting.value = true
  try {
    const res = await sharePackApi.importPack(importDetail.value.packUid, {
      targetMode: importMode.value,
      bankId: importMode.value === 'EXISTING_BANK' ? importBankId.value : undefined,
      bankName: importMode.value === 'NEW_BANK' ? importBankName.value.trim() : undefined,
      itemIds: importCheckedIds.value,
      subjectCode: importOverrideSubject.value || undefined,
      syncTags: importSyncTags.value,
      updateBodyDiff: importUpdateBody.value,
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
const ALL_SOURCE_FIELDS = ['bookName', 'chapterName', 'section', 'part', 'subNo', 'sourceNote', 'meta.exam']

const packLabels = ref<{ name: string; color: string }[]>([])

const pickBanks = ref<any[]>([])
const pickBankGroups = ref<any[]>([])
const pickBankId = ref<number | null>(null)
const pickSubject = ref<string | null>(null)
const pickKw = ref('')
const candidates = ref<any[]>([])
const candidatesLoading = ref(false)
let pickSeq = 0

const pickBankOptions = computed(() =>
  groupBankOptions(
    pickBanks.value.filter(b => (b as any).kind !== 'WRONG' && (b as any).scopeType === 'USER'),
    pickBankGroups.value,
  )
)
const selectedList = computed(() => Array.from(selectedMap.value.values()))

async function initPublishData() {
  publishInitDone = true
  refreshDictCatalog(true)
  loadMine()
  try {
    const b = await bankApi.list()
    pickBanks.value = b.banks || []
    pickBankGroups.value = (b as any).groups || []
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

// 同名提示：发布前对照「我的发布」里未归档的包（同名多半是想改原包，而不是发新包）
const dupTitlePack = computed(() => {
  const t = title.value.trim()
  if (!t) return null
  return mineList.value.find((p: any) => String(p.title || '').trim() === t) || null
})

function fmtTime(v: any) { return v ? String(v).slice(0, 16).replace('T', ' ') : '' }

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
              <NSelect v-model:value="subjectNameFilter" clearable filterable placeholder="按科目筛选" :options="subjectFilterOptions" :render-label="renderSubjectOption" style="flex: 0 1 260px; min-width: 180px" />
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
                <NTag v-for="s in (p.subjectNames || []).slice(0, 3)" :key="'s'+s" size="small" type="info" :bordered="false"><SubjectLabel :name="s" :code="subjectCodeByName(s) || undefined" size="tiny" /></NTag>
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
                <UserAvatar :size="22" :src="p.authorAvatar" :name="p.authorName" />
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
              <PackLabelEditor v-model="packLabels" />
            </div>
            <div>
              <div class="field-label">是否附带出处信息</div>
              <NCheckbox v-model:checked="includeSourceInfo">附带教材与出处信息（教材名、原资料章节、卷内板块、题号、已登记的真题年份标记等）</NCheckbox>
              <div class="muted-text" style="margin-top:6px; line-height:1.7">
                勾上后对方能看到题目出自哪本教材或资料的哪一章，方便查找；不想透露资料来源可以不勾。题目上的科目和标签会自动随包带上，对方本地没有会自动新建；你自己的作答、笔记、错题状态不会发布。
              </div>
            </div>
          </NSpace>
        </NCard>

        <NCard title="2. 挑选题目（可跨题库/筛选累积）">
          <NSpace vertical :size="10" style="width:100%">
            <NSpace wrap align="center" :size="8">
              <NSelect v-model:value="pickBankId" size="small" clearable filterable :filter="bankOptionFilter" placeholder="输入题库名或分组名搜索（默认：我的本地题目）" :options="pickBankOptions" style="width: 220px" @update:value="loadCandidates" />
              <NSelect v-model:value="pickSubject" size="small" clearable placeholder="全部科目" :options="SUBJECT_CODE_OPTIONS" :render-label="renderSubjectOption" style="width: 220px" @update:value="loadCandidates" />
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
                    <NTag size="tiny" :bordered="false" style="margin-right:6px"><SubjectLabel :code="q.subjectCode || undefined" :name="q.subjectCode ? undefined : q.subjectName" size="tiny" /></NTag>
                    {{ qTypeLabel(q.qType) }} · {{ q.qid }}<span v-if="q.bookName"> · {{ q.bookName }}</span>
                    <NTag v-for="t in (q.tags || []).slice(0, 4)" :key="t.id" size="tiny" :color="tagChipColor({ color: t.color })" :title="'标签类别：' + (t.categoryName || '')" style="margin-left:4px">{{ t.name }}</NTag>
                  </div>
                </div>
              </div>
              <div v-if="!candidates.length && !candidatesLoading" class="muted-text" style="text-align:center; padding: 30px 0">没有匹配的题目</div>
            </div>
            <div class="publish-foot">
  <NSpace :size="8" align="center">
    <NTag size="small" :bordered="false" :type="title.trim() ? 'success' : 'default'">包名{{ title.trim() ? '已填' : '未填' }}</NTag>
    <NTag size="small" :bordered="false" :type="selectedList.length ? 'success' : 'default'">已选 {{ selectedList.length }} 题</NTag>
    <span class="muted-text">两项都就绪即可发布；发布后题目快照不可改</span>
  </NSpace>
  <NButton type="primary" size="medium" @click="askPublish">发布共享包</NButton>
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
                <NTag v-for="s in (p.subjectNames || []).slice(0, 3)" :key="'s'+s" size="small" type="info" :bordered="false"><SubjectLabel :name="s" :code="subjectCodeByName(s) || undefined" size="tiny" /></NTag>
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
              <div class="muted-text" style="margin-top:auto; padding-top:10px; font-size:12px">
                {{ p.republishedAt ? `重新发布于 ${fmtTime(p.republishedAt)}` : `发布于 ${fmtTime(p.publishedAt)}` }}<template v-if="p.status !== 'PUBLISHED' && p.withdrawnAt"> · 撤回于 {{ fmtTime(p.withdrawnAt) }}</template>
              </div>
            </div>
            <template #footer>
              <div class="card-footer-row" style="flex-wrap: wrap; gap: 6px">
                <span class="count-text">共 {{ p.itemCount }} 题</span>
                <NSpace :size="6" wrap>
                  <NButton size="small" secondary @click="openDetail(p.packUid)">查看详情</NButton>
                  <NButton size="small" secondary @click="openEdit(p)">编辑信息</NButton>
                  <NButton v-if="p.status === 'PUBLISHED'" size="small" type="error" secondary @click="askWithdraw(p.packUid)">撤回</NButton>
                  <template v-else>
                    <NButton size="small" type="primary" secondary :loading="republishing === p.packUid" :disabled="!!republishing" @click="doRepublish(p)">重新发布</NButton>
                    <NButton size="small" secondary :loading="forking === p.packUid" :disabled="!!forking" @click="useAsDraft(p)">以旧包新建</NButton>
                    <NButton size="small" text type="error" @click="askArchive(p)">不再显示</NButton>
                  </template>
                </NSpace>
              </div>
            </template>
          </NCard>
        </div>
        <NCard v-else><NEmpty description="你还没有发布过共享包，去「发布共享包」分享你的题目吧" /></NCard>
      </NSpin>
    </div>

    <!-- 包详情弹窗 -->
    <NModal v-model:show="detailShow" preset="card" class="pack-detail-modal" :style="{ width: '760px', maxWidth: '94vw' }" :title="detailData ? detailData.title : '共享包详情'">
      <NSpin :show="detailLoading">
        <template v-if="detailData">
          <div class="detail-meta">
            <NSpace align="center" :size="10" wrap>
              <UserAvatar :size="28" :src="detailData.authorAvatar" :name="detailData.authorName" />
              <span>{{ detailData.authorName }}</span>
              <NTag :type="detailData.status === 'PUBLISHED' ? 'success' : 'default'" size="small">{{ detailData.status === 'PUBLISHED' ? '公开中' : '已撤回' }}</NTag>
              <span v-if="detailData.status !== 'PUBLISHED' && detailData.withdrawnAt" class="muted-text">撤回于 {{ fmtTime(detailData.withdrawnAt) }}</span>
              <span v-if="detailData.republishedAt" class="muted-text">重新发布于 {{ fmtTime(detailData.republishedAt) }}</span>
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
          <NCollapse class="detail-attr-collapse" :default-expanded-names="[]" style="margin: 8px 0 12px">
            <NCollapseItem :title="`包内涉及的属性（${(detailData.fieldSummary?.subjects || []).length} 个科目 / ${detailData.fieldSummary?.tags?.length || 0} 个标签，引入时同步到本地）`" name="attrs">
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
            </NCollapseItem>
          </NCollapse>

          <div class="detail-items">
            <div v-for="(it, idx) in (detailData.items || [])" :key="it.itemId" class="detail-item">
              <div style="display:flex; gap:10px; align-items:flex-start">
                <NCheckbox v-if="detailData.status === 'PUBLISHED'" :checked="detailCheckedIds.includes(Number(it.itemId))" @update:checked="(v: boolean) => { const id = Number(it.itemId); detailCheckedIds = v ? [...detailCheckedIds, id] : detailCheckedIds.filter(x => x !== id) }" />
                <div style="flex:1; min-width:0">
                  <NSpace align="center" :size="6" style="margin-bottom:6px">
                    <SubjectTag size="tiny" :tag-type="it.subject?.tagType || 'info'"><SubjectLabel :name="it.subject?.name" :code="subjectCodeByName(it.subject?.name) || undefined" size="tiny" /></SubjectTag>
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
        <NSpace justify="end" wrap>
          <template v-if="detailData?.isAuthor">
            <NButton secondary @click="openEdit(detailData)">编辑信息</NButton>
            <NButton v-if="detailData.status === 'PUBLISHED'" type="error" secondary @click="askWithdraw(detailData.packUid)">撤回发布</NButton>
            <template v-else>
              <NButton type="primary" secondary :loading="republishing === detailData.packUid" :disabled="!!republishing" @click="doRepublish(detailData)">重新发布</NButton>
              <NButton secondary :loading="forking === detailData.packUid" :disabled="!!forking" @click="useAsDraft(detailData)">以旧包新建</NButton>
              <NButton text type="error" @click="askArchive(detailData)">不再显示</NButton>
            </template>
          </template>
          <NButton @click="detailShow = false">关闭</NButton>
          <NButton v-if="detailData?.status === 'PUBLISHED'" type="primary" @click="openImport(detailData.packUid, detailCheckedIds.length ? detailCheckedIds : undefined)">
            引入{{ detailCheckedIds.length ? `所选（${detailCheckedIds.length} 题）` : '整包' }}
          </NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 引入弹窗（唯一一套） -->
    <NModal v-model:show="importShow" preset="card" class="import-pack-modal" :style="{ width: '680px', maxWidth: '94vw' }" title="引入共享包到本地" :mask-closable="false">
      <NSpin :show="importDetailLoading">
<NSpace v-if="importDetail" vertical :size="8" style="width:100%">
          <div class="muted-text" style="overflow:hidden; text-overflow:ellipsis; white-space:nowrap" :title="importDetail.title">包名：<b style="color:inherit">{{ importDetail.title }}</b>（共 {{ importDetail.itemCount }} 题）</div>
          <div style="display:flex; align-items:center; justify-content:space-between; gap:8px; flex-wrap:wrap">
            <span class="field-label" style="margin:0">目标位置</span>
            <SegmentedSlider v-model="importMode" :items="importModeItems" />
          </div>
          <NInput v-if="importMode === 'NEW_BANK'" v-model:value="importBankName" size="small" maxlength="120" placeholder="新本地题库名称" />
          <NSelect v-else v-model:value="importBankId" size="small" filterable :filter="bankOptionFilter" :options="localBankOptions" placeholder="输入题库名或分组名搜索我自己的本地题库（不含错题总库）" />
          <div>
            <div class="field-label" style="margin-bottom:4px">统一指定科目（可选，默认按科目名自动匹配/新建）</div>
            <NSelect v-model:value="importOverrideSubject" size="small" clearable :options="SUBJECT_CODE_OPTIONS" :render-label="renderSubjectOption" placeholder="自动按名称匹配我的科目，没有则新建" />
          </div>
          <div style="border:1px solid rgba(128,128,128,.18); border-radius:6px; padding:6px 10px">
            <NSpace vertical :size="2">
              <NCheckbox v-model:checked="importDedupe" size="small">自动去重：本地已有的相同题目直接复用（保留在原题库，不迁入本次目标库）</NCheckbox>
              <NCheckbox v-model:checked="importSyncTags" size="small">同步题目标签到我的标签库（按类别名/标签名并集补齐，不删已有标签）</NCheckbox>
            </NSpace>
            <div v-if="importPreview.qCount" class="preview-attrs-box">
              <div>
                <span class="muted-text">涉及科目：</span>
                <template v-if="importPreview.subjectNames.length">
                  <span v-for="n in importPreview.subjectNames" :key="n" class="mini-sub-chip"><SubjectLabel :name="n" :code="subjectCodeByName(n) || undefined" size="tiny" /></span>
                </template>
                <span v-else class="muted-text">（随统一指定科目）</span>
              </div>
              <div v-if="importSyncTags && importPreview.tags.length" style="margin-top:3px">
                <span class="muted-text">包内标签：</span>
                <span class="tag-wrap-box">
                  <NTag v-for="t in importPreview.tags" :key="t.categoryName + '-' + t.name" size="tiny" :color="tagChipColor(t)" :title="'类别：' + t.categoryName" style="margin:1px 3px 1px 0">{{ t.name }}</NTag>
                  <span v-if="importPreview.extraTagCount" class="muted-text">+{{ importPreview.extraTagCount }}</span>
                </span>
              </div>
            </div>
          </div>
          <NAlert v-if="importCheckedIds.length" type="info" :bordered="false" :show-icon="false" style="padding:7px 10px">
            <div v-if="importPlan && !importPlanLoading" style="font-size:12px; line-height:1.6">
              <div v-if="importDedupe">
                已选 <b>{{ importPlan.selectedCount }}</b> 题：复制新建 <b>{{ importPlan.createCount }}</b> 题，直接复用本地已有题 <b>{{ importPlan.reuseCount }}</b> 题<template v-if="importPlan.alreadyInTargetCount">（其中 {{ importPlan.alreadyInTargetCount }} 题已在目标库）</template>
              </div>
              <div v-else>已关闭去重：全部 <b>{{ importPlan.selectedCount }}</b> 道勾选题各新建一份本地副本。</div>
              <div v-if="importDedupe && importPlan.resultingBankCount != null" class="preview-sub-line">本次目标题库将包含 <b>{{ importPlan.resultingBankCount }}</b> 题。</div>
              <div v-if="importDedupe && importPlan.reusedElsewhereCount > 0" class="preview-sub-line">有 <b>{{ importPlan.reusedElsewhereCount }}</b> 道相同题已在你的其它题库中复用，保留原归属、不会迁入本次目标题库；如需本库也保有一份，请关闭「自动去重」改为复制新建。</div>
              <div v-if="importDedupe && importPlan.reusedUnassignedCount > 0" class="preview-sub-line">有 <b>{{ importPlan.reusedUnassignedCount }}</b> 道复用题尚未归入任何题库，本次将归入目标题库。</div>
              <div v-if="importDedupe && importPlan.reuseSourceFillCount > 0" class="preview-sub-line">出处只补空：将为 <b>{{ importPlan.reuseSourceFillCount }}</b> 道复用的本地私有题补齐空缺的出处字段（你已有的值不覆盖）</div>
              <div v-if="importDedupe && importSyncTags && importPlan.reuseTagAddCount > 0" class="preview-sub-line">标签并集：为复用题新挂本地缺少的标签，不删除已有标签</div>
            </div>
            <div v-else style="font-size:12px">正在计算本次引入方式…</div>
          </NAlert>
          <NAlert v-if="importPlan && importPlan.bodyDiffCount > 0 && !importPlanLoading" type="warning" :bordered="false" :show-icon="false" style="padding:7px 10px">
            <div style="font-size:12px; line-height:1.6">
              <NCheckbox v-model:checked="importUpdateBody" size="small" :disabled="importPlan.updateableBodyDiffCount === 0">
                用包内答案/解析/满分更新有差异的本地私有题（<b>{{ importPlan.updateableBodyDiffCount }}</b> 题可更新）
              </NCheckbox>
              <div class="muted-text" style="margin-top:2px">
                共 {{ importPlan.bodyDiffCount }} 道复用题与包内答案/解析/满分不同<template v-if="importPlan.bodyDiffCount > importPlan.updateableBodyDiffCount">；其余 {{ importPlan.bodyDiffCount - importPlan.updateableBodyDiffCount }} 题不可原地更新，保持本地</template>。题干与本地标签均不动。
              </div>
            </div>
          </NAlert>
          <div>
            <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:4px">
              <span class="field-label" style="margin:0">勾选题目（已选 {{ importCheckedIds.length }} / {{ importDetail.items?.length || 0 }}）</span>
              <NButton size="tiny" text type="primary" @click="toggleAllImportItems">{{ importCheckedIds.length === (importDetail.items?.length || 0) ? '清空' : '全选' }}</NButton>
            </div>
            <div class="import-item-list">
              <NCheckboxGroup v-model:value="importCheckedIds">
                <div v-for="it in (importDetail.items || [])" :key="it.itemId" class="import-check-row">
                  <div style="display:flex; align-items:center; justify-content:space-between; gap:8px">
                    <NCheckbox :value="Number(it.itemId)" size="small" style="flex:1; min-width:0">
                      <span style="font-size:12px; margin-right:6px">[{{ it.subject?.name }}]</span>
                      <span class="muted-text" style="font-size:12px">{{ it.stemBrief }}</span>
                    </NCheckbox>
                    <NTag v-if="importCheckedIds.includes(Number(it.itemId)) && importItemChip(it)" :type="importItemChip(it)!.type" size="tiny" :bordered="false" style="flex-shrink:0">
                      {{ importItemChip(it)!.label }}
                    </NTag>
                  </div>
                </div>
              </NCheckboxGroup>
            </div>
          </div>
          <div class="muted-text" style="line-height:1.5; font-size:11.5px">
            规则：一题一库，复用不重复建题、不改题干；本地已有相同题保留在原题库、不迁入本次库（未归库的复用题会归入目标库）；空出处自动补、标签取并集；答案差异仅勾选后才更新你的私有题。关闭自动去重可强制复制多份副本。
          </div>
        </NSpace>
      </NSpin>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="importSubmitting" @click="importShow = false">取消</NButton>
          <NButton type="primary" :loading="importSubmitting" :disabled="importSubmitting || !importDetail || importAllReusedNoNewBank" @click="submitImport">确认引入</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 引入结果弹窗 -->
    <NModal v-model:show="importResultShow" preset="card" :style="{ width: '460px' }" title="引入完成">
      <template v-if="importResult">
        <p style="margin:0 0 10px">已写入本地题库：<b>{{ importResult.localBankName }}</b></p>
        <p style="margin:0 0 6px">本次新建题目：<b>{{ importResult.createdCount }}</b> 题；复用本地已有题目：<b>{{ importResult.reusedCount }}</b> 题<span v-if="importResult.reusedElsewhereCount">，其中 <b>{{ importResult.reusedElsewhereCount }}</b> 题保留在原题库、未迁入本库</span>。</p>
        <p v-if="importResult.resultingBankCount !== undefined" style="margin:0 0 6px">目标题库当前包含：<b>{{ importResult.resultingBankCount }}</b> 题。</p>
        <p v-if="importResult.sourceFilledCount" style="margin:0 0 6px">复用题补齐空缺的出处：<b>{{ importResult.sourceFilledCount }}</b> 道（本地已有的出处值未覆盖）。</p>
        <p v-if="importResult.bodyUpdatedCount" style="margin:0 0 6px">复用题更新包内答案/解析/满分：<b>{{ importResult.bodyUpdatedCount }}</b> 道（仅你的本地私有题）。</p>
        <p v-if="importResult.syncTags !== false" style="margin:0 0 6px">本次新挂到本地题的标签：<b>{{ importResult.syncedTagCount || 0 }}</b> 个（按并集补齐，不删已有）；其中新建立标签 <b>{{ importResult.createdTagCount || 0 }}</b> 个（涉及新建类别 <b>{{ importResult.createdTagCategoryCount || 0 }}</b> 个）。</p>
        <p v-if="importResult.createdSubjectCount !== undefined" style="margin:0 0 6px">本次为你的科目表新建科目：<b>{{ importResult.createdSubjectCount || 0 }}</b> 个（同名科目直接复用）。</p>
        <p class="muted-text" style="margin:0">这些题在你本地独立保存，源包之后修改或撤回都不影响；复用不改动题干与你的科目归属，未勾选的答案差异也不会动。</p>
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
            <div class="muted-text">[<SubjectLabel :code="q.subjectCode || undefined" :name="q.subjectCode ? undefined : q.subjectName" size="tiny" />] {{ q.qid }}</div>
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
        <li>出处信息：{{ includeSourceInfo ? '附带（教材、原资料章节、板块、小问序号、已登记的真题年份标记等）' : '不附带（只发布题目本体）' }}</li>
      </ul>
      <NAlert v-if="dupTitlePack" type="warning" :bordered="false" style="margin-bottom:10px">
        你已有一个同名共享包（{{ dupTitlePack.status === 'PUBLISHED' ? '公开中' : '已撤回' }}）。如果只是给原包改信息或重新上架，请到「我的发布」用「编辑信息」或「重新发布」；确为修订后的新版本可以继续发布为新包。
      </NAlert>
      <NAlert type="warning" :bordered="false">发布后包里的题目内容就固定了（包名、简介和包标签之后仍可编辑；题目内容想改，可以撤回后「以旧包新建」发布新版本）；即使撤回，别人已经引入到本地的题也不会被收回。你自己的作答、错题状态、笔记和收藏不会发布。</NAlert>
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
      <p class="muted-text" style="margin:0">已经复制引入到其他用户本地的题目<strong>不受影响</strong>。撤回后仍可在「我的发布」编辑基本信息、原样重新发布，或以它为底新建修订包。</p>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="withdrawing" @click="withdrawTarget = null">取消</NButton>
          <NButton type="error" :loading="withdrawing" :disabled="withdrawing" @click="doWithdraw">确认撤回</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 编辑基本信息（只改标题/简介/包标签，不动题目快照） -->
    <NModal v-model:show="editShow" preset="card" :style="{ width: '560px', maxWidth: '94vw' }" title="编辑共享包基本信息" :mask-closable="false">
      <NSpace vertical :size="12" style="width:100%">
        <div>
          <div class="field-label">包名（必填）</div>
          <NInput v-model:value="editTitle" maxlength="120" show-count placeholder="共享包名称" />
        </div>
        <div>
          <div class="field-label">简介</div>
          <NInput v-model:value="editDescription" type="textarea" :rows="4" maxlength="2000" show-count placeholder="介绍这个包适合谁、包含哪些内容、建议使用顺序等" />
        </div>
        <div>
          <div class="field-label">包标签（仅用于在共享题库中展示和查找，不写入对方题目的标签）</div>
          <PackLabelEditor v-model="editLabels" />
        </div>
        <div class="muted-text" style="font-size:12px; line-height:1.7">这里只改包名、简介和包标签；包内题目内容、顺序和题数不会变化。</div>
      </NSpace>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="editSaving" @click="editShow = false">取消</NButton>
          <NButton type="primary" :loading="editSaving" :disabled="editSaving || !editTitle.trim()" @click="saveEdit">保存</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 归档（不再显示）确认 -->
    <NModal :show="!!archiveTarget" preset="card" :style="{ width: '480px' }" title="不再显示该共享包" :mask-closable="false" @update:show="(v: boolean) => { if (!v) archiveTarget = null }">
      <p style="margin:0 0 8px">已撤回的共享包「{{ archiveTarget?.title }}」将从「我的发布」列表隐藏，之后的编辑、重新发布与以旧包新建入口一并移除。</p>
      <p class="muted-text" style="margin:0">包本身与包内题目快照仍保留，已复制引入到其他用户本地的题目<strong>不受影响</strong>；此操作不可在界面上撤销。</p>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="archiving" @click="archiveTarget = null">取消</NButton>
          <NButton type="error" :loading="archiving" :disabled="archiving" @click="doArchive">确认不再显示</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.publish-foot { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; padding-top: 6px; }
.tab-pane { margin-top: 16px; }
.filter-stack { display: flex; flex-direction: column; gap: 10px; }
.filter-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px 16px; }
.filter-left { flex: 1 1 520px; display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.filter-meta { display: flex; align-items: center; gap: 10px; margin-left: auto; }
.label-filter-row { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding-top: 8px; border-top: 1px dashed rgba(128,128,128,.18); }
.clickable-label { cursor: pointer; }
.clickable-label:hover { opacity: 0.85; }
.pack-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(300px, 1fr)); gap: 14px; align-items: stretch; }
@media (max-width: 660px) { .pack-grid { grid-template-columns: 1fr; } }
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
.detail-items { display: flex; flex-direction: column; gap: 10px; }
.detail-attr-collapse :deep(.n-collapse-item__header) { font-size: 12.5px; }
.detail-item { padding: 10px 12px; border: 1px solid rgba(128,128,128,.18); border-radius: 8px; }
.md-body { font-size: 13px; line-height: 1.7; }
.md-body :deep(p) { margin: 4px 0; }
.md-body :deep(img) { max-width: 100%; }
.opt-list { margin: 4px 0; padding-left: 20px; font-size: 13px; line-height: 1.8; }
.ans-details { margin-top: 6px; font-size: 12px; }
.ans-details summary { cursor: pointer; opacity: 0.75; }
.analysis-box { margin-top: 6px; padding-top: 6px; border-top: 1px dashed rgba(128,128,128,.25); }
.import-item-list { max-height: clamp(110px, 20vh, 180px); overflow-y: auto; border: 1px solid rgba(128,128,128,.18); border-radius: 6px; padding: 4px 8px; }
.preview-attrs-box { margin-top:6px; font-size:11.5px; line-height:1.5; }
.mini-sub-chip { display:inline-block; margin:2px 4px 2px 0; padding:0 5px; border-radius:4px; background:rgba(32,128,118,.12); font-size:11.5px; }
.tag-wrap-box { display:inline-block; max-height:40px; overflow-y:auto; vertical-align:middle; }
.preview-sub-line { color:#2b6e63; margin-top:2px; }
:global(.import-pack-modal) { display: flex; flex-direction: column; max-height: min(84vh, 740px); }
:global(.import-pack-modal .n-card-content),
:global(.import-pack-modal .n-card__content) { flex: 1 1 auto; min-height: 0; overflow-y: auto; }
:global(.import-pack-modal .n-card__footer) { flex: 0 0 auto; }
:global(.import-pack-modal .n-card-header) { flex: 0 0 auto; }
/* 包详情弹窗与引入弹窗同一套限高布局：整窗不超出视口，仅内容区滚动，头尾固定 */
:global(.pack-detail-modal) { display: flex; flex-direction: column; max-height: min(84vh, 680px); }
:global(.pack-detail-modal .n-card-content),
:global(.pack-detail-modal .n-card__content) { flex: 1 1 auto; min-height: 0; overflow-y: auto; }
:global(.pack-detail-modal .n-card__footer),
:global(.pack-detail-modal .n-card-header) { flex: 0 0 auto; }
.import-check-row { padding: 1px 0; }
.import-check-row :deep(.n-checkbox) { align-items: flex-start; }
.import-check-row :deep(.n-checkbox__label) { white-space: normal; line-height: 1.45; }
</style>

