<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NButton, NInput, NSelect, NCheckbox, NTag, NModal, NPagination, NSpin, NAlert, useMessage, useDialog,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import AppIcon from '@/components/AppIcon.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import FavoriteButton from '@/components/FavoriteButton.vue'
import AppColorPicker from '@/components/AppColorPicker.vue'
import SubjectTag from '@/components/SubjectTag.vue'
import { favApi, questionApi, bankApi } from '@/api'
import { useAppStore } from '@/stores/app'
import { SUBJECT_CODE_OPTIONS, subjectLabel } from '@/utils/subjectScope'
import { renderSubjectOption } from '@/utils/subjectRender'

/**
 * 收藏模块（从零设计）：
 * - 与题目绑定：星标即收藏，收藏夹只装题目（一题可进多夹）
 * - 不属于任何空间：不读取 scope / 空间环境变量，也不挂题库分类；切换空间后仍是同一份收藏
 */
const router = useRouter()
const route = useRoute()
const message = useMessage()
const dialog = useDialog()
const app = useAppStore()

const loading = ref(false)
const overview = ref<any>({ folders: [], allCount: 0, ungroupedCount: 0, chapters: [], qTypes: [] })
const folders = computed<any[]>(() => overview.value.folders || [])

type Mode = 'all' | 'ungrouped' | 'folder'
const mode = ref<Mode>('all')
const activeFolderId = ref<number | null>(null)
const activeFolder = computed(() => folders.value.find((f: any) => Number(f.id) === activeFolderId.value) || null)

const filters = reactive({
  keyword: '',
  subject: (SUBJECT_CODE_OPTIONS.some(o => o.value === route.query.subject) ? String(route.query.subject) : null) as string | null,
  qType: null as string | null,
  chapter: null as string | null,
  tagId: null as number | null,
  bankIds: [] as number[],
  sort: 'starred_desc',
})

const bankOptions = ref<any[]>([])
let banksLoaded = false

const page = ref(1)
const size = 30
const total = ref(0)
const items = ref<any[]>([])
const checkedIds = ref<number[]>([])

const tagOptions = ref<any[]>([])
let tagsLoaded = false

const detailId = ref<number | null>(null)
const showDetail = ref(false)

const sortOptions = [
  { label: '最近加星优先', value: 'starred_desc' },
  { label: '最早加星优先', value: 'starred_asc' },
  { label: '按题号排序', value: 'qid_asc' },
]
const qTypeOptions = [
  { label: '选择题', value: 'choice' },
  { label: '填空题', value: 'fill' },
  { label: '主观/综合题', value: 'essay' },
]
const chapterOptions = computed(() => (overview.value.chapters || []).map((c: string) => ({ label: c, value: c })))
const subjectOptions = computed(() => SUBJECT_CODE_OPTIONS.map(o => ({ label: o.label, value: o.value })))
const selectedBankNames = computed(() => filters.bankIds.map((id: number) => bankOptions.value.find((b: any) => Number(b.value) === Number(id))?.label || `#${id}`))

const activeTitle = computed(() => {
  if (mode.value === 'all') return '全部收藏'
  if (mode.value === 'ungrouped') return '未归夹的收藏题'
  return activeFolder.value?.name || '收藏夹'
})

function qTypeLabel(t?: string) {
  return t === 'choice' ? '选择题' : t === 'fill' ? '填空题' : '主观/综合题'
}
function plainStem(q: any) {
  return String(q?.stemMd || '').replace(/<[^>]+>/g, ' ').replace(/[#>*`~_\\]/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 170)
}
function fmtTime(v: any) {
  return String(v || '').replace('T', ' ').slice(5, 16)
}

async function loadOverview() {
  const ov = await favApi.overview({ subject: filters.subject || undefined })
  overview.value = ov || { folders: [], allCount: 0, ungroupedCount: 0, chapters: [], qTypes: [] }
  if (mode.value === 'folder' && !activeFolder.value) {
    mode.value = 'all'
    activeFolderId.value = null
  }
}

async function loadItems() {
  loading.value = true
  checkedIds.value = []
  try {
    const params: any = {
      keyword: filters.keyword.trim() || undefined,
      subject: filters.subject || undefined,
      qType: filters.qType || undefined,
      chapter: filters.chapter || undefined,
      tagId: filters.tagId || undefined,
      sort: filters.sort,
      page: page.value,
      size,
    }
    if (filters.bankIds.length) params.bankIds = filters.bankIds.join(',')
    if (mode.value === 'folder' && activeFolderId.value) params.folderId = activeFolderId.value
    if (mode.value === 'ungrouped') params.ungroupedOnly = true
    const res = await favApi.items(params)
    items.value = res?.items || []
    total.value = res?.total || 0
  } catch (e: any) {
    message.error(e?.message || '读取收藏失败')
  } finally {
    loading.value = false
  }
}

async function reload(resetPage = false) {
  if (resetPage) page.value = 1
  await Promise.all([loadOverview(), loadItems()])
}

function selectAll() { mode.value = 'all'; activeFolderId.value = null; reload(true) }
function selectUngrouped() { mode.value = 'ungrouped'; activeFolderId.value = null; reload(true) }
function selectFolder(id: number) { mode.value = 'folder'; activeFolderId.value = id; reload(true) }

function onSubjectFilterChange() {
  filters.chapter = null
  reload(true)
}

function resetFilters() {
  filters.keyword = ''
  filters.subject = null
  filters.qType = null
  filters.chapter = null
  filters.tagId = null
  filters.bankIds = []
  filters.sort = 'starred_desc'
  reload(true)
}

async function ensureBanks() {
  if (banksLoaded) return
  banksLoaded = true
  try {
    const r: any = await bankApi.list()
    bankOptions.value = (r?.banks || []).map((b: any) => ({
      label: b.kind === 'WRONG' ? `${b.name || '错题总库'}（错题）` : b.name,
      value: Number(b.id),
    }))
  } catch { banksLoaded = false }
}

async function ensureTags() {
  if (tagsLoaded) return
  tagsLoaded = true
  try {
    const r = await questionApi.tagList()
    const cats = r.categories || []
    const all = r.tags || []
    const groups = cats.map((c: any) => ({
      label: c.name, type: 'group', key: 'tg' + c.id,
      children: all.filter((t: any) => Number(t.categoryId) === Number(c.id)).map((t: any) => ({ label: t.name, value: t.id })),
    })).filter((g: any) => g.children.length)
    tagOptions.value = groups.length ? groups : all.map((t: any) => ({ label: t.name, value: t.id }))
  } catch { tagsLoaded = false }
}

/* ============ 收藏夹管理 ============ */
const showFolderModal = ref(false)
const folderSaving = ref(false)
const folderForm = reactive({ id: null as number | null, name: '', color: '#224D48' })

function openNewFolder() {
  folderForm.id = null; folderForm.name = ''; folderForm.color = '#224D48'
  showFolderModal.value = true
}
function openEditFolder(f: any) {
  folderForm.id = Number(f.id); folderForm.name = f.name || ''; folderForm.color = f.color || '#224D48'
  showFolderModal.value = true
}

async function saveFolder() {
  const name = folderForm.name.trim()
  if (!name) { message.warning('请填写收藏夹名称'); return }
  folderSaving.value = true
  try {
    if (folderForm.id) {
      await favApi.updateFolder(folderForm.id, { name, color: folderForm.color })
      message.success('收藏夹已更新')
    } else {
      await favApi.createFolder({ name, color: folderForm.color })
      message.success(`已新建收藏夹「${name}」`)
    }
    showFolderModal.value = false
    await reload()
  } catch (e: any) {
    message.error(e?.message || '保存收藏夹失败')
  } finally { folderSaving.value = false }
}

function confirmDeleteFolder(f: any) {
  // 后端要求至少保留一个收藏夹：只剩一个时直接给出明确提示，不再发出必然失败（400）的请求
  if (folders.value.length <= 1) {
    message.warning('至少保留一个收藏夹，当前只剩这一个，不能删除；请先新建一个收藏夹，再删除它')
    return
  }
  const cnt = Number(f.itemCount ?? 0)
  dialog.warning({
    title: `删除收藏夹「${f.name}」？`,
    content: cnt > 0
      ? `删除后将取消夹内 ${cnt} 道题的星标收藏（同时在其他收藏夹中的归属也会一并移出）；不会删除题目本身，可在右上角「撤回」完整恢复。`
      : '若夹内仍有题目，删除后也会一并取消收藏（不删除题目本身）；可在右上角「撤回」完整恢复。',
    positiveText: '删除并取消收藏',
    negativeText: '取消',
    onPositiveClick: async () => {
      try {
        await favApi.deleteFolder(Number(f.id))
        message.success(cnt > 0 ? `收藏夹已删除，${cnt} 道题已取消收藏（可在右上角撤回恢复）` : '空收藏夹已删除（可在右上角撤回恢复）')
        if (activeFolderId.value === Number(f.id)) { mode.value = 'all'; activeFolderId.value = null }
        await reload(true)
      } catch (e: any) { message.error(e?.message || '删除收藏夹失败') }
    },
  })
}

async function moveFolder(index: number, dir: -1 | 1) {
  const target = index + dir
  if (target < 0 || target >= folders.value.length) return
  const list = folders.value.map((f: any) => ({ id: Number(f.id), sortOrder: 0 }))
  const tmp = list[index]; list[index] = list[target]; list[target] = tmp
  list.forEach((x: any, i: number) => { x.sortOrder = (i + 1) * 10 })
  try {
    await favApi.reorderFolders(list)
    await loadOverview()
  } catch (e: any) { message.error(e?.message || '调整顺序失败') }
}

/* ============ 勾选与批量动作 ============ */
function toggleCheck(id: number, v: boolean) {
  if (v) { if (!checkedIds.value.includes(id)) checkedIds.value.push(id) }
  else checkedIds.value = checkedIds.value.filter(x => x !== id)
}
function checkPageAll() {
  if (items.value.length && checkedIds.value.length === items.value.length) {
    checkedIds.value = []
  } else {
    checkedIds.value = items.value.map((q: any) => Number(q.id))
  }
}

const showAssign = ref(false)
const assignIds = ref<number[]>([])
const assignFolderIds = ref<number[]>([])
const assignSaving = ref(false)

function openAssignForChecked() {
  if (!checkedIds.value.length) { message.warning('请先勾选要归入收藏夹的题目'); return }
  assignIds.value = [...checkedIds.value]
  assignFolderIds.value = []
  showAssign.value = true
}
function toggleAssignFolder(id: number, v: boolean) {
  if (v) { if (!assignFolderIds.value.includes(id)) assignFolderIds.value.push(id) }
  else assignFolderIds.value = assignFolderIds.value.filter(x => x !== id)
}
async function confirmAssign() {
  if (!assignFolderIds.value.length) { message.warning('请选择至少一个收藏夹'); return }
  assignSaving.value = true
  try {
    const res: any = await favApi.addItems(assignFolderIds.value, assignIds.value)
    const added = Number(res?.addedLinks ?? 0)
    message.success(added > 0
      ? `已把 ${assignIds.value.length} 道题归入 ${assignFolderIds.value.length} 个收藏夹（新挂载 ${added} 条），同时点亮星标`
      : '所选题目已在这些收藏夹中，无需重复归入')
    showAssign.value = false
    checkedIds.value = []
    await reload()
  } catch (e: any) {
    message.error(e?.message || '归入收藏夹失败')
  } finally { assignSaving.value = false }
}

async function removeFromCurrent() {
  if (!activeFolderId.value || !checkedIds.value.length) return
  try {
    const res: any = await favApi.removeItems(activeFolderId.value, checkedIds.value)
    message.success(`已从本夹移出 ${checkedIds.value.length} 道题（仍保持星标收藏，可在右上角撤回恢复）`)
    if (checkedIds.value.length) await reload()
    return res
  } catch (e: any) { message.error(e?.message || '移出失败') }
}

async function unstarMany(ids: number[]) {
  if (!ids.length) return
  try {
    await favApi.unstar(ids)
    message.success(ids.length === 1 ? '已取消收藏（可在右上角撤回恢复）' : `已取消 ${ids.length} 道题的收藏（可在右上角撤回恢复）`)
    await reload()
  } catch (e: any) { message.error(e?.message || '取消收藏失败') }
}

function unstarChecked() {
  if (!checkedIds.value.length) { message.warning('请先勾选题目'); return }
  unstarMany([...checkedIds.value])
}

function openDetail(id: number) {
  detailId.value = id
  showDetail.value = true
}

/* ============ 用收藏题生成研习视图 ============ */
const showViewModal = ref(false)
const viewSaving = ref(false)
const viewForm = reactive({ title: '', subsystemId: 0 })

const subsystemOptions = computed(() => [
  { label: '不挂空间（仅存入视图库）', value: 0 },
  ...(app.subsystems || []).map((s: any) => ({ label: s.name, value: Number(s.id) })),
])

function openCreateView() {
  if (!total.value && !checkedIds.value.length) { message.warning('当前没有可用于生成研习视图的收藏题'); return }
  const d = new Date()
  viewForm.title = `收藏研习-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
  viewForm.subsystemId = 0
  showViewModal.value = true
}

async function confirmCreateView() {
  viewSaving.value = true
  try {
    const payload: any = {
      title: viewForm.title.trim(),
      subsystemId: viewForm.subsystemId || undefined,
    }
    if (checkedIds.value.length) {
      payload.questionIds = [...checkedIds.value]
    } else {
      const f: any = {
        keyword: filters.keyword.trim() || undefined,
        subject: filters.subject || undefined,
        qType: filters.qType || undefined,
        chapter: filters.chapter || undefined,
        tagId: filters.tagId || undefined,
      }
      if (filters.bankIds.length) f.bankIds = filters.bankIds.join(',')
      if (mode.value === 'folder' && activeFolderId.value) f.folderId = activeFolderId.value
      if (mode.value === 'ungrouped') f.ungroupedOnly = true
      payload.filters = f
    }
    const res: any = await favApi.toView(payload)
    message.success(`已生成研习视图「${res?.name || viewForm.title}」，含 ${res?.count ?? 0} 道题`)
    showViewModal.value = false
    checkedIds.value = []
    if (res?.id) router.push(`/view/${res.id}`)
  } catch (e: any) {
    message.error(e?.message || '生成研习视图失败')
  } finally { viewSaving.value = false }
}

watch(() => app.activeSubsystemId, () => {
  // 切换空间不改变收藏模块的数据范围；如仍在收藏页只做静默刷新，避免残留状态
  if (route.path === '/favorites') reload()
})

onMounted(async () => {
  await reload()
  ensureTags()
  ensureBanks()
})
</script>

<template>
  <div class="page-wrap fav-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">收藏 · 题目收藏夹</h1>
        <div class="page-subtitle">
          收藏只与题目绑定：加星即收藏，收藏夹只用来把题目归类；不归属任何空间，切换空间后仍是同一份收藏。
        </div>
      </div>
      <div class="ph-ops">
        <NButton size="small" secondary @click="openCreateView">
          <template #icon><AppIcon name="Layers" :size="14" /></template>
          用当前筛选生成研习视图
        </NButton>
        <NButton size="small" type="primary" @click="openNewFolder">
          <template #icon><AppIcon name="FolderPlus" :size="14" /></template>
          新建收藏夹
        </NButton>
      </div>
    </div>

    <div class="fav-layout">
      <aside class="paper-card fav-side">
        <div class="side-h">收藏范围</div>
        <button type="button" class="side-item" :class="{ active: mode === 'all' }" @click="selectAll">
          <span class="si-left"><AppIcon name="Star" :size="14" /><span>全部收藏</span></span>
          <em>{{ overview.allCount }}</em>
        </button>
        <button type="button" class="side-item" :class="{ active: mode === 'ungrouped' }" @click="selectUngrouped">
          <span class="si-left"><AppIcon name="Inbox" :size="14" /><span>未归夹</span></span>
          <em>{{ overview.ungroupedCount }}</em>
        </button>

        <div class="side-sep"><span>我的收藏夹</span><span class="muted-sm">{{ folders.length }}</span></div>
        <div v-if="folders.length" class="folder-list">
          <div v-for="(f, idx) in folders" :key="f.id" class="side-item folder-item" :class="{ active: mode === 'folder' && activeFolderId === Number(f.id) }" @click="selectFolder(Number(f.id))">
            <span class="si-left fname-wrap"><i class="fdot" :style="{ background: f.color || '#224D48' }" /><span class="fname" :title="f.name">{{ f.name }}</span></span>
            <em>{{ f.itemCount }}</em>
            <div class="folder-ops" @click.stop>
              <button type="button" title="上移" :disabled="idx === 0" @click="moveFolder(idx, -1)"><AppIcon name="ChevronUp" :size="12" /></button>
              <button type="button" title="下移" :disabled="idx === folders.length - 1" @click="moveFolder(idx, 1)"><AppIcon name="ChevronDown" :size="12" /></button>
              <button type="button" title="改名 / 换色" @click="openEditFolder(f)"><AppIcon name="Pencil" :size="12" /></button>
              <button type="button" :title="folders.length <= 1 ? '至少保留一个收藏夹，不能删除' : '删除收藏夹'" @click="confirmDeleteFolder(f)"><AppIcon name="Trash2" :size="12" /></button>
            </div>
          </div>
        </div>
        <div v-else class="side-empty muted-sm">
          还没有收藏夹。新建收藏夹后，可以把题目归入一个或多个夹；不归夹的收藏题会留在「未归夹」。
        </div>
        <div class="side-foot">
          <NButton size="tiny" quaternary block @click="openNewFolder">
            <template #icon><AppIcon name="Plus" :size="13" /></template>
            新建收藏夹
          </NButton>
        </div>
      </aside>

      <section class="fav-main">
        <div class="paper-card fav-toolbar">
          <div class="tb-top">
            <div class="tb-title">
              <b>{{ activeTitle }}</b>
              <span class="muted-sm">共 {{ total }} 道题</span>
            </div>
            <div class="tb-quick">
              <NButton size="tiny" secondary :disabled="!total" @click="checkPageAll">{{ checkedIds.length === items.length && items.length ? '取消本页全选' : '全选本页' }}</NButton>
            </div>
          </div>
          <div class="tb-filters">
            <NInput v-model:value="filters.keyword" size="small" clearable placeholder="搜索题号 / 题干 / 章节，回车检索" style="width: 230px" @keyup.enter="reload(true)" @clear="reload(true)">
              <template #prefix><AppIcon name="Search" :size="13" /></template>
            </NInput>
            <NSelect v-model:value="filters.subject" size="small" clearable placeholder="全部科目" :options="subjectOptions" :render-label="renderSubjectOption" style="width: 220px" @update:value="onSubjectFilterChange" />
            <NSelect v-model:value="filters.qType" size="small" clearable placeholder="题型" :options="qTypeOptions" style="width: 118px" @update:value="reload(true)" />
            <NSelect v-model:value="filters.chapter" size="small" clearable filterable placeholder="章节" :options="chapterOptions" style="width: 180px" @update:value="reload(true)" />
            <NSelect v-model:value="filters.tagId" size="small" clearable filterable placeholder="标签" :options="tagOptions" style="width: 150px" @update:value="reload(true)" @focus="ensureTags" />
            <NSelect :value="filters.bankIds" size="small" multiple clearable filterable placeholder="按题库筛选（多选取交集）" :options="bankOptions" style="width: 250px" @update:value="(v: number[] | null) => { filters.bankIds = v || []; reload(true) }" @focus="ensureBanks" />
            <NTag v-if="filters.bankIds.length" size="small" type="info" :bordered="false" closable @close="() => { filters.bankIds = []; reload(true) }">
              {{ filters.bankIds.length === 1 ? `题库：${selectedBankNames[0]}` : `题库交集：${selectedBankNames.slice(0, 2).join(' ∩ ')}${selectedBankNames.length > 2 ? ` 等 ${selectedBankNames.length} 库` : ''}` }}
            </NTag>
            <div class="tb-grow" />
            <NSelect v-model:value="filters.sort" size="small" :options="sortOptions" style="width: 140px" @update:value="reload(true)" />
            <NButton size="small" quaternary @click="resetFilters">重置</NButton>
          </div>
          <div v-if="checkedIds.length" class="tb-batch">
            <span>已选 <b>{{ checkedIds.length }}</b> 道</span>
            <NButton size="tiny" type="primary" @click="openAssignForChecked">
              <template #icon><AppIcon name="FolderInput" :size="13" /></template>
              归入收藏夹
            </NButton>
            <NButton v-if="mode === 'folder'" size="tiny" secondary @click="removeFromCurrent">移出本夹</NButton>
            <NButton size="tiny" secondary type="warning" @click="unstarChecked">取消收藏</NButton>
            <NButton size="tiny" quaternary @click="checkedIds = []">取消选择</NButton>
          </div>
        </div>

        <div class="fav-list">
          <NSpin :show="loading">
            <template v-if="items.length">
              <article v-for="q in items" :key="q.id" class="paper-card q-card">
                <div class="q-check">
                  <NCheckbox :checked="checkedIds.includes(Number(q.id))" @update:checked="(v: boolean) => toggleCheck(Number(q.id), v)" />
                </div>
                <div class="q-main" @click="openDetail(Number(q.id))">
                  <div class="q-top">
                    <b class="q-qid">{{ q.qid }}</b>
                    <SubjectTag v-if="q.subjectCode" :subject-code="q.subjectCode" size="tiny" />
                    <NTag size="tiny" :bordered="false" type="info">{{ qTypeLabel(q.qType) }}</NTag>
                    <NTag size="tiny" :bordered="false">{{ q.maxScore }} 分</NTag>
                    <span v-if="q.chapterName" class="muted-sm">{{ q.chapterName }}</span>
                    <span v-if="q.score !== null && q.score !== undefined" class="q-score" :class="q.isOk ? 'ok' : 'bad'">
                      {{ q.isOk ? '✓ 首刷对' : '✗ 首刷错' }} · {{ q.score }}/{{ q.maxScore }}
                    </span>
                  </div>
                  <div class="q-stem">{{ plainStem(q) || '（题干仅含图片，点击查看原题）' }}</div>
                  <div class="q-meta">
                    <span v-for="f in (q.folders || [])" :key="f.id" class="folder-chip" :style="{ '--fc': f.color || '#224D48' }">{{ f.name }}</span>
                    <span v-for="t in (q.tags || []).slice(0, 4)" :key="t.id" class="tag-chip" :style="{ background: (t.color || '#224d48') + '20', color: t.color || 'var(--brand)' }">{{ t.name }}</span>
                    <span v-if="q.myMeta?.hasNote" class="note-chip"><AppIcon name="NotebookPen" :size="12" /> 笔记 {{ q.myMeta.noteCount || 1 }}</span>
                  </div>
                </div>
                <div class="q-side">
                  <FavoriteButton :question-id="Number(q.id)" :starred="true" variant="star" @changed="() => reload()" />
                  <span class="muted-sm">{{ fmtTime(q.starredAt) }} 收藏</span>
                </div>
              </article>
            </template>
            <AppEmpty
              v-else
              :description="filters.subject ? `当前科目「${subjectLabel(filters.subject)}」下没有符合条件的收藏题，可切换或清空科目筛选` : filters.bankIds.length ? '当前所选题库（多选为交集）下没有符合条件的收藏题，可调整或清空题库筛选' : mode === 'folder' ? '这个收藏夹里还没有题目：在题卡上收藏题目时会让你选择收藏夹' : '还没有收藏题：在题卡右上角点 ☆，收藏时选择收藏夹即可'"
              style="padding: 60px 0"
            />
          </NSpin>
          <div v-if="total > size" class="pager">
            <NPagination v-model:page="page" :item-count="total" :page-size="size" @update:page="loadItems" />
          </div>
        </div>
      </section>
    </div>

    <!-- 新建 / 编辑收藏夹 -->
    <NModal v-model:show="showFolderModal" preset="card" :title="folderForm.id ? '编辑收藏夹' : '新建收藏夹'" style="width: 440px" :bordered="false">
      <div class="fm-label">收藏夹名称</div>
      <NInput v-model:value="folderForm.name" maxlength="80" show-count placeholder="例如：二刷易错、公式速查、冲刺重点" @keyup.enter="saveFolder" />
      <div class="fm-label" style="margin-top: 14px">标记颜色（可自定义取色或输入色值）</div>
      <AppColorPicker v-model:value="folderForm.color" />
      <div class="muted-sm" style="margin-top: 12px">收藏夹只属于你本人，只装题目，不挂任何空间或题库分类。</div>
      <template #footer>
        <div class="modal-foot">
          <NButton size="small" @click="showFolderModal = false">取消</NButton>
          <NButton size="small" type="primary" :loading="folderSaving" @click="saveFolder">{{ folderForm.id ? '保存修改' : '创建收藏夹' }}</NButton>
        </div>
      </template>
    </NModal>

    <!-- 归入收藏夹 -->
    <NModal v-model:show="showAssign" preset="card" title="归入收藏夹" style="width: 460px" :bordered="false">
      <div class="muted-sm" style="margin-bottom: 10px">将 <b>{{ assignIds.length }}</b> 道题归入所选收藏夹（可多选）；题目会同时点亮星标。</div>
      <div v-if="folders.length" class="assign-list">
        <div v-for="f in folders" :key="f.id" class="assign-item" @click="toggleAssignFolder(Number(f.id), !assignFolderIds.includes(Number(f.id)))">
          <NCheckbox :checked="assignFolderIds.includes(Number(f.id))" @update:checked="(v: boolean) => toggleAssignFolder(Number(f.id), v)" @click.stop />
          <i class="fdot" :style="{ background: f.color || '#224D48' }" />
          <span class="assign-name">{{ f.name }}</span>
          <span class="muted-sm">{{ f.itemCount }} 道</span>
        </div>
      </div>
      <NAlert v-else type="info" :bordered="false">还没有收藏夹，请先关闭本窗口并在左侧「新建收藏夹」。</NAlert>
      <template #footer>
        <div class="modal-foot">
          <NButton size="small" @click="showAssign = false">取消</NButton>
          <NButton size="small" type="primary" :loading="assignSaving" :disabled="!folders.length" @click="confirmAssign">确认归入</NButton>
        </div>
      </template>
    </NModal>

    <!-- 生成研习视图 -->
    <NModal v-model:show="showViewModal" preset="card" title="用收藏题生成研习视图" style="width: 480px" :bordered="false">
      <div class="fm-label">视图名称</div>
      <NInput v-model:value="viewForm.title" maxlength="120" placeholder="例如：收藏研习-12-28" />
      <div class="fm-label" style="margin-top: 12px">题目来源</div>
      <NAlert type="info" :bordered="false" style="margin-bottom: 10px">
        {{ checkedIds.length ? `使用已勾选的 ${checkedIds.length} 道题` : `使用当前列表筛选结果：${activeTitle}（共 ${total} 道题）` }}
      </NAlert>
      <div class="fm-label">挂到哪个空间（仅影响生成后的视图归属，收藏本身不属于任何空间）</div>
      <NSelect v-model:value="viewForm.subsystemId" :options="subsystemOptions" />
      <template #footer>
        <div class="modal-foot">
          <NButton size="small" @click="showViewModal = false">取消</NButton>
          <NButton size="small" type="primary" :loading="viewSaving" @click="confirmCreateView">生成研习视图</NButton>
        </div>
      </template>
    </NModal>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" @changed="() => reload()" />
  </div>
</template>

<style scoped>
.ph-ops { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.fav-layout { display: grid; grid-template-columns: 248px minmax(0, 1fr); gap: 16px; align-items: start; }
@media (max-width: 1080px) { .fav-layout { grid-template-columns: 1fr; } }

.fav-side { padding: 14px 10px 10px; position: sticky; top: 12px; }
.side-h { font-size: 12px; font-weight: 700; color: var(--ink-muted); letter-spacing: .06em; padding: 0 8px 8px; }
.side-item { width: 100%; display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 8px 10px; border: none; border-radius: 8px; background: transparent; color: var(--ink-primary); cursor: pointer; font-size: 13px; text-align: left; transition: background .15s; }
.side-item:hover { background: var(--paper-bg-soft); }
.side-item.active { background: color-mix(in srgb, var(--brand) 12%, transparent); color: var(--brand); font-weight: 600; }
.si-left { display: inline-flex; align-items: center; gap: 7px; min-width: 0; }
.side-item em { font-style: normal; font-size: 11.5px; color: var(--ink-muted); flex-shrink: 0; }
.side-item.active em { color: var(--brand); }
.side-sep { display: flex; align-items: center; justify-content: space-between; padding: 14px 8px 6px; font-size: 12px; font-weight: 700; color: var(--ink-muted); }
.folder-list { display: flex; flex-direction: column; gap: 2px; }
.folder-item { padding-right: 6px; }
.fname-wrap { min-width: 0; flex: 1; }
.fdot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; flex-shrink: 0; }
.fname { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.folder-ops { display: none; align-items: center; gap: 1px; flex-shrink: 0; }
.folder-item:hover .folder-ops, .folder-item.active .folder-ops { display: inline-flex; }
.folder-item:hover em, .folder-item.active em { display: none; }
.folder-ops button { border: none; background: transparent; color: var(--ink-muted); cursor: pointer; padding: 2px; border-radius: 4px; display: inline-flex; }
.folder-ops button:hover:not(:disabled) { color: var(--brand); background: var(--paper-bg-soft); }
.folder-ops button:disabled { opacity: .3; cursor: default; }
.side-empty { padding: 6px 10px 10px; line-height: 1.7; }
.side-foot { margin-top: 10px; padding-top: 10px; border-top: 1px dashed var(--border-soft); }

.fav-main { min-width: 0; }
.fav-toolbar { padding: 12px 14px; margin-bottom: 12px; display: flex; flex-direction: column; gap: 10px; }
.tb-top { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.tb-title { display: flex; align-items: baseline; gap: 10px; min-width: 0; }
.tb-title b { font-size: 16px; color: var(--ink-primary); font-family: var(--font-serif); }
.tb-filters { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.tb-grow { flex: 1; min-width: 8px; }
.tb-batch { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; padding: 8px 10px; border-radius: 8px; background: color-mix(in srgb, var(--brand) 8%, transparent); font-size: 12.5px; }

.fav-list { min-height: 200px; }
.q-card { display: flex; align-items: stretch; gap: 10px; padding: 13px 14px; margin-bottom: 10px; transition: box-shadow .16s, border-color .16s; }
.q-card:hover { box-shadow: 0 6px 20px rgba(25, 48, 42, .07); }
.q-check { padding-top: 3px; flex-shrink: 0; }
.q-main { flex: 1; min-width: 0; cursor: pointer; }
.q-top { display: flex; align-items: center; gap: 7px; flex-wrap: wrap; }
.q-qid { font-size: 14.5px; color: var(--brand); }
.q-score { font-size: 11.5px; padding: 1px 7px; border-radius: 99px; }
.q-score.ok { color: var(--st-right-text); background: var(--st-right-bg); }
.q-score.bad { color: var(--st-wrong-text); background: var(--st-wrong-bg); }
.q-stem { margin-top: 5px; font-size: 13px; line-height: 1.65; color: var(--ink-secondary); display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.q-meta { margin-top: 7px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.folder-chip { font-size: 11px; padding: 1px 8px; border-radius: 99px; border: 1px solid color-mix(in srgb, var(--fc) 55%, transparent); color: var(--fc); background: color-mix(in srgb, var(--fc) 8%, transparent); }
.note-chip { display: inline-flex; align-items: center; gap: 3px; font-size: 11px; padding: 1px 8px; border-radius: 99px; background: color-mix(in srgb, var(--brand) 10%, transparent); color: var(--brand); }
.q-side { flex-shrink: 0; display: flex; flex-direction: column; align-items: flex-end; justify-content: space-between; gap: 8px; }
.q-side-btns { display: flex; align-items: center; gap: 4px; }
.icon-btn { border: none; background: transparent; color: var(--ink-muted); cursor: pointer; padding: 4px; border-radius: 6px; display: inline-flex; align-items: center; justify-content: center; font-size: 18px; line-height: 1; }
.icon-btn:hover { color: var(--brand); background: var(--paper-bg-soft); }
.icon-btn.star.on { color: #d49a2a; }
.pager { display: flex; justify-content: center; padding: 14px 0 4px; }

.fm-label { font-size: 12.5px; font-weight: 600; color: var(--ink-secondary); margin-bottom: 6px; }
.color-row { display: flex; gap: 8px; flex-wrap: wrap; }
.modal-foot { display: flex; justify-content: flex-end; gap: 8px; }
.assign-list { display: flex; flex-direction: column; gap: 6px; max-height: 300px; overflow-y: auto; }
.assign-item { display: flex; align-items: center; gap: 8px; padding: 8px 10px; border: 1px solid var(--border-soft); border-radius: 8px; cursor: pointer; background: var(--paper-bg); }
.assign-item:hover { background: var(--paper-card-hover); }
.assign-name { flex: 1; font-size: 13px; }
</style>