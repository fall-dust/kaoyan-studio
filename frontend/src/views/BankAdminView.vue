<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NInput, NSelect, NSpace, NTag, NCheckbox, NModal, NForm, NFormItem, NColorPicker, NDropdown, NSpin, NEmpty, NPagination, NTabs, NTabPane, useMessage, NAlert } from 'naive-ui'
import { bankApi, questionApi, viewApi, undoApi } from '@/api'
import { buildViewGroupOptions } from '@/utils/viewScope'
import type { Bank, BankGroup, QuestionItem, TagCategory, TagItem } from '@/types'
import MarkdownView from '@/components/MarkdownView.vue'
import QuestionEditModal from '@/components/QuestionEditModal.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import CrossBankPickerModal from '@/components/CrossBankPickerModal.vue'
import AppIcon from '@/components/AppIcon.vue'
import { useDanger, refreshTick } from '@/composables/useDanger'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const router = useRouter()
const message = useMessage()
const { dangerConfirm, plainConfirm } = useDanger()
const appStore = useAppStore()
const auth = useAuthStore()
const canWriteSystem = computed(() => auth.hasPerm('content:write'))
function canEditBank(b: any) { return !!b && (b.scopeType === 'USER' || canWriteSystem.value) }
function canEditGroup(g: any) { return !!g && (g.scopeType === 'USER' || canWriteSystem.value) }

const banksLoading = ref(false)
const listLoading = ref(false)
const banks = ref<Bank[]>([])
const groups = ref<BankGroup[]>([])
const selectedBankId = ref<number | null>(null)
const questions = ref<QuestionItem[]>([])

// 左侧筛选与收纳（严格两级：用户自定义分类 → 题库，不设写死类型分类）
const bankFilterKw = ref('')
const collapsedMap = ref<Partial<Record<number | 'ungrouped', boolean>>>({})

// 右侧筛选与分页
const kw = ref(String(route.query.kw || ''))
const qType = ref<string | null>(null)
const tagId = ref<number | null>(null)
const onlyStarred = ref(false)
const onlyInPool = ref(false)
const page = ref(1)
const pageSize = ref(15)
const checkedIds = ref<number[]>([])
const allTags = ref<TagItem[]>([])
const tagCategories = ref<TagCategory[]>([])

// 弹窗与抽屉
const showEditModal = ref(false)
const editingQuestion = ref<QuestionItem | null>(null)
const detailId = ref<number | null>(null)
const showDetail = ref(false)
const showPicker = ref(false)
const pickerMode = ref<'copy' | 'move'>('copy')
const showGroupModal = ref(false)
const groupForm = ref<{ id?: number; name: string; color: string }>({ name: '', color: '#224d48' })
const showBankModal = ref(false)
const bankForm = ref<{ id?: number; name: string; kind: 'PAPER' | 'CUSTOM'; groupId: number | null; color: string; descr: string }>({ name: '', kind: 'CUSTOM', groupId: null, color: '#224d48', descr: '' })

// 挂载到视图
const showMountModal = ref(false)
const viewList = ref<any[]>([])
const mountTargetViewId = ref<number | null>(null)
const mountQuestionIds = ref<number[]>([])

const currentBank = computed(() => banks.value.find(b => b.id === selectedBankId.value) || null)

const groupSections = computed(() => {
  const kwLower = bankFilterKw.value.trim().toLowerCase()
  const matchBank = (b: Bank) => {
    if (kwLower && !b.name.toLowerCase().includes(kwLower) && !(b.descr || '').toLowerCase().includes(kwLower)) return false
    return true
  }
  const list: Array<{ key: number | string; title: string; color: string; group: BankGroup | null; banks: Bank[]; allCount: number }> = groups.value.slice().sort((a, b) => (a.sortOrder || 0) - (b.sortOrder || 0)).map(g => ({
    key: g.id as number,
    title: g.name,
    color: g.color || '#224d48',
    group: g,
    banks: banks.value.filter(b => b.groupId === g.id && matchBank(b)),
    allCount: banks.value.filter(b => b.groupId === g.id).length,
  })).filter(s => s.banks.length || !kwLower)
  const ungrouped = banks.value.filter(b => !b.groupId || !groups.value.some(g => g.id === b.groupId)).filter(matchBank)
  list.push({ key: 'ungrouped', title: '未分类', color: '#7c8b88', group: null, banks: ungrouped, allCount: ungrouped.length })
  return list
})

const totalPages = computed(() => Math.max(1, Math.ceil(questions.value.length / pageSize.value)))
const pagedQuestions = computed(() => questions.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value))

onMounted(async () => {
  await Promise.all([loadBanks(), loadTags()])
  const qBankId = Number(route.query.bankId || 0)
  if (qBankId) selectedBankId.value = qBankId
  else if (!selectedBankId.value && banks.value.length) {
    const wrong = banks.value.find(b => b.kind === 'WRONG')
    selectedBankId.value = (wrong || banks.value[0]).id
  }
  if (selectedBankId.value) await loadQuestions()
  viewList.value = await viewApi.list().catch(() => [])
})

watch(refreshTick, () => {
  loadBanks()
  if (selectedBankId.value) loadQuestions()
})

async function loadBanks() {
  banksLoading.value = true
  try {
    const res = await bankApi.list()
    banks.value = res.banks || []
    groups.value = res.groups || []
  } finally {
    banksLoading.value = false
  }
}

async function loadTags() {
  try {
    const res = await questionApi.tagList()
    allTags.value = res.tags || []
    tagCategories.value = res.categories || []
  } catch {}
}

async function selectBank(b: Bank) {
  selectedBankId.value = b.id
  checkedIds.value = []
  page.value = 1
  router.replace({ path: '/bank-admin', query: { bankId: b.id } })
  await loadQuestions()
}

async function loadQuestions() {
  if (!selectedBankId.value) { questions.value = []; return }
  listLoading.value = true
  try {
    const q = await bankApi.questions(selectedBankId.value, { keyword: kw.value || undefined, qType: qType.value || undefined })
    let list = q || []
    if (tagId.value) list = list.filter(x => x.tags?.some(t => t.id === tagId.value))
    if (onlyStarred.value) list = list.filter(x => x.myMeta?.starred)
    if (onlyInPool.value) list = list.filter(x => x.myMeta?.inPool)
    questions.value = list
  } finally {
    listLoading.value = false
  }
}

const tagOptions = computed(() => allTags.value.map(t => ({ label: `${t.name}`, value: t.id })))
const groupOptions = computed(() => [{ label: '未分组', value: null }, ...groups.value.map(g => ({ label: g.name, value: g.id }))])

function toggleSelectAllPage(checked: boolean) {
  const ids = pagedQuestions.value.map(q => q.id)
  if (checked) checkedIds.value = Array.from(new Set([...checkedIds.value, ...ids]))
  else checkedIds.value = checkedIds.value.filter(id => !ids.includes(id))
}

function toggleOne(id: number, c: boolean) {
  if (c) { if (!checkedIds.value.includes(id)) checkedIds.value.push(id) }
  else checkedIds.value = checkedIds.value.filter(x => x !== id)
}

// ========== 题库与分组 CRUD ==========
function openNewBank(groupId: number | null = null) {
  bankForm.value = { name: '', kind: 'CUSTOM', groupId, color: '#224d48', descr: '' }
  showBankModal.value = true
}

function openEditBank(b: Bank) {
  bankForm.value = { id: b.id, name: b.name, kind: (b.kind === 'WRONG' ? 'CUSTOM' : b.kind) as any, groupId: b.groupId, color: b.color || '#224d48', descr: b.descr || '' }
  showBankModal.value = true
}

async function saveBank() {
  if (!bankForm.value.name.trim()) { message.warning('题库名称不能为空'); return }
  try {
    if (bankForm.value.id) {
      await bankApi.update(bankForm.value.id, {
        name: bankForm.value.name.trim(),
        groupId: bankForm.value.groupId,
        color: bankForm.value.color,
        descr: bankForm.value.descr,
      })
      message.success('题库信息已更新')
    } else {
      const nb = await bankApi.create({
        name: bankForm.value.name.trim(),
        kind: bankForm.value.kind,
        groupId: bankForm.value.groupId,
        color: bankForm.value.color,
        descr: bankForm.value.descr,
      })
      selectedBankId.value = nb.id
      message.success('已创建新题库')
    }
    showBankModal.value = false
    await loadBanks()
    await loadQuestions()
  } catch {}
}

function deleteBank(b: Bank) {
  if (b.kind === 'WRONG') { message.warning('错题库是你个人的错题总库，不可删除'); return }
  dangerConfirm('BANK_DELETE', { ids: [b.id] }, {
    title: `删除题库「${b.name}」？`,
    onDone: async () => {
      if (selectedBankId.value === b.id) {
        const next = banks.value.find(x => x.kind === 'WRONG') || banks.value[0]
        selectedBankId.value = next ? next.id : null
        await loadQuestions()
      }
    },
  })
}

function openNewGroup() {
  groupForm.value = { name: '', color: '#224d48' }
  showGroupModal.value = true
}

function openEditGroup(g: BankGroup) {
  groupForm.value = { id: g.id, name: g.name, color: g.color || '#224d48' }
  showGroupModal.value = true
}

async function saveGroup() {
  if (!groupForm.value.name.trim()) { message.warning('分组名称不能为空'); return }
  try {
    if (groupForm.value.id) await bankApi.updateGroup(groupForm.value.id, { name: groupForm.value.name.trim(), color: groupForm.value.color })
    else await bankApi.createGroup({ name: groupForm.value.name.trim(), color: groupForm.value.color, collapsed: false })
    showGroupModal.value = false
    message.success('分组已保存')
    await loadBanks()
  } catch {}
}

async function toggleGroupCollapsed(g: BankGroup) {
  const cur = collapsedMap.value[g.id] ?? !!g.collapsed
  collapsedMap.value[g.id] = !cur
  try { await bankApi.updateGroup(g.id, { ...g, collapsed: !cur }) } catch {}
}

function deleteGroup(g: BankGroup) {
  dangerConfirm('GROUP_DELETE', { groupIds: [g.id] }, { title: `解散分组「${g.name}」？` })
}

// ========== 题目操作 ==========
function openNewQuestion() {
  editingQuestion.value = null
  showEditModal.value = true
}

function openEditQuestion(q: QuestionItem) {
  editingQuestion.value = q
  showEditModal.value = true
}

function openDetail(q: QuestionItem) {
  detailId.value = q.id
  showDetail.value = true
}

function openPicker(mode: 'copy' | 'move') {
  pickerMode.value = mode
  showPicker.value = true
}

async function onPickQuestions(ids: number[], sourceBankId?: number) {
  if (!selectedBankId.value) return
  if (pickerMode.value === 'copy') {
    await undoApi.executeDirect('BANK_ITEM_ADD', { bankId: selectedBankId.value, questionIds: ids })
    await appStore.refreshUndo()
    message.success(`已把 ${ids.length} 道题加入当前题库（原题库仍保留，可在底部撤回）`)
    await loadBanks()
    await loadQuestions()
  } else if (sourceBankId) {
    dangerConfirm('BANK_MOVE', { targetBankId: selectedBankId.value, questionIds: ids, sourceBankId }, { title: '从来源库移动这些题目到当前题库？' })
  } else {
    message.warning('请先指定来源题库')
  }
}

function removeFromBank(qIds: number[]) {
  if (!selectedBankId.value) return
  dangerConfirm('BANK_ITEM_REMOVE', { bankId: selectedBankId.value, questionIds: qIds }, {
    title: '从当前题库移出这些题目？',
    onDone: () => { checkedIds.value = [] },
  })
}

function deleteQuestions(qIds: number[]) {
  dangerConfirm('QUESTION_DELETE', { questionIds: qIds }, {
    title: `彻底删除 ${qIds.length} 道题目？`,
    onDone: () => { checkedIds.value = [] },
  })
}

// 移至其它题库（单题与批量共用同一弹窗和 BANK_MOVE 撤回通道）
const showMoveModal = ref(false)
const moveTargetBankId = ref<number | null>(null)
const moveQuestionIds = ref<number[]>([])
const moveBankOptions = computed(() => banks.value
  .filter(b => b.id !== selectedBankId.value && b.kind !== 'WRONG' && canEditBank(b))
  .map(b => ({ label: `${b.name}（${b.scopeType === 'SYSTEM' ? '公共题库' : '我的题库'}）`, value: b.id })))

function openMoveToBank(qIds: number[]) {
  if (!selectedBankId.value || !canEditBank(currentBank.value)) return
  moveQuestionIds.value = qIds.slice()
  moveTargetBankId.value = null
  showMoveModal.value = true
}

function submitMoveToBank() {
  if (!moveTargetBankId.value) { message.warning('请选择目标题库'); return }
  if (!selectedBankId.value || !moveQuestionIds.value.length) return
  const targetId = moveTargetBankId.value
  const targetName = banks.value.find(b => b.id === targetId)?.name || '目标题库'
  const sourceName = currentBank.value?.name || '当前题库'
  const count = moveQuestionIds.value.length
  showMoveModal.value = false
  dangerConfirm('BANK_MOVE', { targetBankId: targetId, sourceBankId: selectedBankId.value, questionIds: moveQuestionIds.value }, {
    title: `把 ${count} 道题从「${sourceName}」移至「${targetName}」？`,
    onDone: () => { checkedIds.value = [] },
  })
}

async function toggleStarOne(q: QuestionItem) {
  await questionApi.meta(q.id, { starred: !q.myMeta?.starred })
  await loadQuestions()
}

function openMountToView(qIds?: number[]) {
  mountQuestionIds.value = qIds || []
  mountTargetViewId.value = null
  showMountModal.value = true
}

async function submitMountToView() {
  if (!mountTargetViewId.value) { message.warning('请选择目标视图'); return }
  const data: any = {}
  if (mountQuestionIds.value.length) data.questionIds = mountQuestionIds.value
  else if (selectedBankId.value) data.bankIds = [selectedBankId.value]
  if (!data.questionIds && !data.bankIds) { message.warning('没有可挂载的题目或题库'); return }
  await viewApi.mount(mountTargetViewId.value, data)
  message.success('已成功挂载到目标视图，立即生效')
  showMountModal.value = false
}

const viewOptions = computed(() => buildViewGroupOptions(
  viewList.value.filter(v => v.scopeType === 'USER' || canWriteSystem.value),
  v => `${v.name}（${v.questionCount ?? 0} 题）`,
))
</script>

<template>
  <div class="page-wrap bank-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">题库管理工作台</h1>
        <div class="page-subtitle">题目是独立对象 · 题库只是收纳容器 · 默认错题库 + 我的私有题库（自建 / 试卷同名库），自由组卷与挂载</div>
      </div>
      <NSpace>
        <NButton @click="openNewGroup">
          <template #icon><AppIcon name="FolderPlus" :size="15" /></template>新建分组
        </NButton>
        <NButton type="primary" @click="openNewBank(null)">
          <template #icon><AppIcon name="Plus" :size="16" /></template>新建题库
        </NButton>
      </NSpace>
    </div>

    <div class="bank-layout">
      <!-- 左侧：严格两级「自定义分类 → 题库」收纳栏 -->
      <aside class="bank-sidebar paper-card">
        <div class="side-toolbar">
          <NInput v-model:value="bankFilterKw" size="small" placeholder="搜索分类或题库名…" clearable>
            <template #prefix><AppIcon name="Search" :size="13" /></template>
          </NInput>
        </div>

        <NSpin :show="banksLoading" class="side-spin">
          <div class="side-scroll">
            <div v-for="sec in groupSections" :key="sec.key" class="group-block">
              <div class="group-head" :class="{ 'is-plain': !sec.group }" @click="sec.group ? toggleGroupCollapsed(sec.group) : (collapsedMap.ungrouped = !collapsedMap.ungrouped)">
                <AppIcon :name="(sec.group ? (collapsedMap[sec.key] ?? !!sec.group.collapsed) : collapsedMap.ungrouped) ? 'ChevronRight' : 'ChevronDown'" :size="14" />
                <span class="group-dot" :style="{ background: sec.color }" />
                <span class="group-title">{{ sec.title }}</span>
                <span class="group-cnt" :title="`该分类下 ${sec.allCount} 个题库`">{{ sec.allCount }}</span>
                <NDropdown
                  v-if="sec.group && canEditGroup(sec.group)" trigger="click"
                  :options="[
                    { label: '重命名 / 换颜色', key: 'edit' },
                    { label: '解散此分类（题库移入未分类，可回撤）', key: 'del' },
                  ]"
                  @select="(k: string) => k === 'edit' ? openEditGroup(sec.group!) : deleteGroup(sec.group!)"
                >
                  <button class="icon-mini group-more" title="分类操作" @click.stop><AppIcon name="MoreHorizontal" :size="13" /></button>
                </NDropdown>
              </div>

              <template v-if="!(sec.group ? (collapsedMap[sec.key] ?? !!sec.group.collapsed) : collapsedMap.ungrouped)">
                <div
                  v-for="b in sec.banks"
                  :key="b.id"
                  class="bank-item"
                  :class="{ active: selectedBankId === b.id }"
                  @click="selectBank(b)"
                >
                  <div class="bank-item-main">
                    <div class="bank-item-name">{{ b.name }}</div>
                  </div>
                  <span class="bank-q-cnt">{{ b.questionCount ?? 0 }} 题</span>
                  <NDropdown
                    v-if="canEditBank(b)"
                    trigger="click"
                    :options="[
                      { label: '重命名 / 移到其它分类', key: 'edit' },
                      ...(b.kind !== 'WRONG' ? [{ label: '删除题库（危险·可回撤）', key: 'del' }] : []),
                    ]"
                    @select="(k: string) => k === 'edit' ? openEditBank(b) : deleteBank(b)"
                  >
                    <NButton size="tiny" quaternary circle class="bank-op" title="题库操作" @click.stop>
                      <template #icon><AppIcon name="MoreHorizontal" :size="13" /></template>
                    </NButton>
                  </NDropdown>
                </div>
                <div v-if="!sec.banks.length" class="muted-sm" style="padding:4px 32px">分类下还没有题库</div>
              </template>
            </div>
          </div>
        </NSpin>
      </aside>

      <!-- 右侧：题库成员与题目管理 -->
      <section class="bank-main">
        <div v-if="currentBank" class="paper-card bank-head-card">
          <div class="bank-head-top">
            <div>
              <div style="display:flex; align-items:center; gap:10px; flex-wrap:wrap">
                <h2 class="bank-current-name">{{ currentBank.name }}</h2>
                  <NTag size="small" :bordered="false" :type="currentBank.kind === 'WRONG' ? 'error' : currentBank.kind === 'PAPER' ? 'info' : 'success'">
                  {{ currentBank.kind === 'WRONG' ? '我的错题库' : currentBank.kind === 'PAPER' ? (currentBank.scopeType === 'USER' ? '私有试卷题库' : '公共试卷题库') : (currentBank.scopeType === 'USER' ? '我的自建库' : '公共自建库') }}
                </NTag>
                <span class="muted">共 {{ questions.length }} 道题</span>
              </div>
              <div class="muted" style="font-size:12.5px; margin-top:4px">{{ currentBank.descr || '可浏览题库内容并挂载到本人视图；本人私有题库可自由维护成员与分组。' }}</div>
            </div>
            <NSpace>
              <NButton v-if="canEditBank(currentBank)" size="small" @click="openEditBank(currentBank)">
                <template #icon><AppIcon name="Pencil" :size="13" /></template>题库设置
              </NButton>
              <NButton size="small" secondary type="primary" @click="openMountToView()">
                <template #icon><AppIcon name="Layers" :size="14" /></template>挂载本库到视图
              </NButton>
              <NButton size="small" @click="router.push('/drill')">
                <template #icon><AppIcon name="RotateCcw" :size="13" /></template>去复现
              </NButton>
            </NSpace>
          </div>

          <div v-if="canWriteSystem || canEditBank(currentBank)" class="bank-actions-row">
            <NSpace>
              <NButton v-if="canEditBank(currentBank)" type="primary" size="small" data-testid="bank-create-question" @click="openNewQuestion">
                <template #icon><AppIcon name="Plus" :size="14" /></template>新建题目到此库
              </NButton>
              <NButton v-if="canEditBank(currentBank)" size="small" secondary @click="openPicker('copy')">
                <template #icon><AppIcon name="Copy" :size="14" /></template>跨库选题加入（复制共享）
              </NButton>
              <NButton v-if="canEditBank(currentBank)" size="small" secondary type="warning" @click="openPicker('move')">
                <template #icon><AppIcon name="FolderInput" :size="14" /></template>跨库移入
              </NButton>
            </NSpace>
          </div>
        </div>

        <!-- 筛选工具栏 -->
        <div class="paper-card filter-card">
          <div style="display:flex; gap:10px; flex-wrap:wrap; align-items:center">
            <NInput v-model:value="kw" size="small" placeholder="搜题干 / qid / 章节" clearable style="width:230px" @keyup.enter="loadQuestions" @clear="loadQuestions">
              <template #prefix><AppIcon name="Search" :size="13" /></template>
            </NInput>
            <NSelect v-model:value="qType" size="small" clearable placeholder="全部题型" style="width:130px" :options="[{label:'选择题',value:'choice'},{label:'填空题',value:'fill'},{label:'主观题',value:'essay'}]" @update:value="loadQuestions" />
            <NSelect v-model:value="tagId" size="small" clearable filterable placeholder="按标签筛选" style="width:160px" :options="tagOptions" @update:value="loadQuestions" />
            <NCheckbox v-model:checked="onlyStarred" size="small" @update:checked="loadQuestions">仅星标</NCheckbox>
            <NCheckbox v-model:checked="onlyInPool" size="small" @update:checked="loadQuestions">仅错题池</NCheckbox>
            <NButton size="small" secondary type="primary" @click="loadQuestions">刷新列表</NButton>
          </div>

          <div v-if="checkedIds.length" class="batch-bar">
            <span style="font-size:12.5px">已勾选 <strong>{{ checkedIds.length }}</strong> 题</span>
            <NSpace size="small" :wrap="true">
              <NButton size="tiny" type="primary" secondary @click="openMountToView(checkedIds)">挂载所选到视图</NButton>
              <NButton v-if="selectedBankId && canEditBank(currentBank)" size="tiny" secondary type="info" @click="openMoveToBank(checkedIds)">移至其它题库</NButton>
              <NButton v-if="selectedBankId && canEditBank(currentBank)" size="tiny" secondary type="warning" @click="removeFromBank(checkedIds)">从当前库移出（可回撤）</NButton>
              <NButton v-if="canWriteSystem" size="tiny" type="error" @click="deleteQuestions(checkedIds)">彻底删除所选（可回撤）</NButton>
              <NButton size="tiny" quaternary @click="checkedIds = []">取消勾选</NButton>
            </NSpace>
          </div>
        </div>

        <!-- 题目列表 -->
        <NSpin :show="listLoading">
          <div v-if="pagedQuestions.length" class="q-list">
            <div v-for="(q, idx) in pagedQuestions" :key="q.id" class="paper-card q-card">
              <div class="q-left">
                <NCheckbox :checked="checkedIds.includes(q.id)" @update:checked="(c: boolean) => toggleOne(q.id, c)" />
                <span class="q-index">{{ (page - 1) * pageSize + idx + 1 }}</span>
              </div>
              <div class="q-body" @dblclick="openDetail(q)">
                <div class="q-meta-row">
                  <NTag size="tiny" type="info" :bordered="false">{{ q.qid }}</NTag>
                  <NTag size="tiny" :bordered="false">{{ q.qType === 'choice' ? '选择题' : q.qType === 'fill' ? '填空题' : '主观题' }}</NTag>
                  <span class="muted-sm">{{ q.maxScore }} 分</span>
                  <span v-if="q.chapterName" class="muted-sm">· {{ q.chapterName }}</span>
                  <span v-if="q.myMeta?.inPool" class="pool-dot" title="在错题池中">在错题池</span>
                  <span v-if="q.myMeta?.starred" class="star-mark" title="已加星">★</span>
                  <!-- 标签只显示标签名，同类标签同色 -->
                  <span v-for="t in (q.tags || [])" :key="t.id" class="tag-chip" :style="{ background: (t.color || '#224d48') + '1c', color: t.color || 'var(--brand)' }">{{ t.name }}</span>
                  <NTag v-if="q.drillStatus && q.drillStatus !== 'UNSEEN'" size="tiny" :bordered="false" :type="q.drillStatus === 'OK' ? 'success' : q.drillStatus === 'WRONG' ? 'error' : 'warning'">
                    {{ q.drillStatus === 'OK' ? '复现对' : q.drillStatus === 'WRONG' ? '复现错' : '跳过' }}
                  </NTag>
                </div>
                <MarkdownView :text="q.stemMd" compact />
              </div>
              <div class="q-ops">
                <NButton size="tiny" secondary type="primary" @click="openDetail(q)">详情</NButton>
                <NButton v-if="canWriteSystem || (q.scopeType === 'USER' && q.uid === auth.user?.uid)" size="tiny" @click="openEditQuestion(q)">编辑</NButton>
                <NButton size="tiny" quaternary :type="q.myMeta?.starred ? 'warning' : 'default'" @click="toggleStarOne(q)" title="加星/取消星标">★</NButton>
                <NButton v-if="selectedBankId && canEditBank(currentBank)" size="tiny" quaternary type="info" title="移至其它题库：从当前库移出并加入所选目标库（可撤回）" @click="openMoveToBank([q.id])">移至题库</NButton>
                <NButton v-if="selectedBankId && canEditBank(currentBank)" size="tiny" quaternary type="warning" @click="removeFromBank([q.id])">移出库</NButton>
                <NButton v-if="canWriteSystem" size="tiny" quaternary type="error" @click="deleteQuestions([q.id])">删除</NButton>
              </div>
            </div>
          </div>
          <NEmpty v-else-if="!listLoading" description="当前题库暂无匹配题目，可点击上方「新建题目到此库」或「跨库选题加入」" style="padding:40px 0" />
        </NSpin>

        <div style="display:flex; justify-content:flex-end; margin-top:16px">
          <NPagination v-model:page="page" :page-count="totalPages" :page-size="pageSize" show-size-picker :page-sizes="[10, 15, 30, 50]" @update:page-size="(s) => { pageSize = s; page = 1 }" />
        </div>
      </section>
    </div>

    <!-- 新建/编辑题目 -->
    <QuestionEditModal v-model:show="showEditModal" :question="editingQuestion" :default-bank-id="selectedBankId" @saved="loadBanks(); loadQuestions()" />

    <!-- 全字段详情 -->
    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" @changed="loadBanks(); loadQuestions()" />

    <!-- 移至其它题库（选择目标库） -->
    <NModal v-model:show="showMoveModal" preset="card" title="移至其它题库" style="width: min(480px, 92vw)" :bordered="false">
      <div style="display:flex; flex-direction:column; gap:12px">
        <div style="font-size:13px; color:var(--ink-secondary)">
          将把选中的 <strong>{{ moveQuestionIds.length }}</strong> 道题从「{{ currentBank?.name }}」移出，并加入目标题库末尾。
        </div>
        <NSelect
          v-model:value="moveTargetBankId"
          :options="moveBankOptions"
          filterable
          clearable
          placeholder="选择目标题库（可输入名称搜索）…"
        />
        <NAlert v-if="!moveBankOptions.length" type="info" :bordered="false" title="暂无其它可移入的题库">
          错题总库由错题状态自动维护，不作为手动移动目标；公共题库也只有管理员可写入。你可以先点右上角「新建题库」建一个自己的题库。
        </NAlert>
        <NAlert v-else type="info" :bordered="false">
          题目本体、个人作答记录与星标不受影响，只调整两个题库的成员归属；完成后可在底部撤回条一键撤销。
        </NAlert>
      </div>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showMoveModal = false">取消</NButton>
          <NButton type="primary" :disabled="!moveTargetBankId" @click="submitMoveToBank">确认移至</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 跨题库选题 -->
    <CrossBankPickerModal v-model:show="showPicker" :title="pickerMode === 'copy' ? '跨题库任选题目加入本库（共享题目对象）' : '跨题库选择题移动到本库'" :exclude-bank-id="selectedBankId" :single-source-bank="pickerMode === 'move'" @pick="onPickQuestions" />

    <!-- 题库编辑/新建弹窗 -->
    <NModal v-model:show="showBankModal" preset="card" :title="bankForm.id ? '题库设置' : '新建题库'" style="width: min(520px, 92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="题库名称">
          <NInput v-model:value="bankForm.name" placeholder="如 数据结构专题库 / 2027 年 408 试卷" />
        </NFormItem>
        <NFormItem v-if="!bankForm.id" label="题库类型（仅三种，不按科目隔离）">
          <NSpace>
            <NTag size="small" type="success" :bordered="false">自建题库（CUSTOM）</NTag>
          </NSpace>
        </NFormItem>
        <NFormItem label="所属展示分组（仅用于左侧收纳，不改变数据归属）">
          <NSelect v-model:value="bankForm.groupId" :options="groupOptions" />
        </NFormItem>
        <NFormItem label="主题色标记">
          <NColorPicker v-model:value="bankForm.color" :show-alpha="false" style="width:140px" />
        </NFormItem>
        <NFormItem label="描述说明">
          <NInput v-model:value="bankForm.descr" type="textarea" rows="2" placeholder="描述这个题库收纳什么样的题目" />
        </NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showBankModal = false">取消</NButton>
          <NButton type="primary" @click="saveBank">保存</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 分组编辑/新建弹窗 -->
    <NModal v-model:show="showGroupModal" preset="card" :title="groupForm.id ? '编辑分组' : '新建题库展示分组'" style="width: min(460px, 92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="分组名称">
          <NInput v-model:value="groupForm.name" placeholder="如 408 试卷、数学试卷、我的专题合集" />
        </NFormItem>
        <NFormItem label="分组标记色">
          <NColorPicker v-model:value="groupForm.color" :show-alpha="false" style="width:140px" />
        </NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showGroupModal = false">取消</NButton>
          <NButton type="primary" @click="saveGroup">保存</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 挂载到视图弹窗 -->
    <NModal v-model:show="showMountModal" preset="card" title="挂载到研习/复现视图" style="width: min(500px, 92vw)" :bordered="false">
      <p class="muted" style="font-size:13px">
        {{ mountQuestionIds.length ? `将挂载勾选的 ${mountQuestionIds.length} 道题目到目标视图。` : `将当前题库「${currentBank?.name}」整库挂载到目标视图，之后题库里新增题目会自动同步出现在视图中。` }}
      </p>
      <NFormItem label="目标视图">
        <NSelect v-model:value="mountTargetViewId" filterable :options="viewOptions" placeholder="选择目标视图" />
      </NFormItem>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showMountModal = false">取消</NButton>
          <NButton type="primary" @click="submitMountToView">确认挂载</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.bank-page { max-width: 1780px; }
.bank-layout { display: grid; grid-template-columns: 292px 1fr; gap: 18px; align-items: start; }
.bank-sidebar { position: sticky; top: 4px; height: calc(100vh - 124px); display: flex; flex-direction: column; overflow: hidden; }
.side-spin { flex: 1; min-height: 0; display: flex; flex-direction: column; }
.side-spin :deep(.n-spin-content) { flex: 1; min-height: 0; display: flex; flex-direction: column; overflow: hidden; }
.side-scroll { flex: 1; min-height: 0; overflow-y: auto; padding: 8px; }
.side-toolbar { padding: 12px 12px 8px; border-bottom: 1px solid var(--border-soft); }
.group-more { opacity: 0; transition: opacity .15s; margin-left: 2px; }
.group-head:hover .group-more { opacity: 1; }
.group-head.is-plain .group-title { color: var(--ink-muted); font-weight: 500; }
.bank-q-cnt { font-size: 11.5px; color: var(--ink-muted); white-space: nowrap; flex-shrink: 0; }
.bank-item { display: flex; align-items: center; gap: 6px; }
.bank-item-main { flex: 1; min-width: 0; }
.bank-op { opacity: 0; flex-shrink: 0; }
.bank-item:hover .bank-op, .bank-item.active .bank-op { opacity: 1; }
.kind-pills { display: none; }
.kind-pill { font-size: 11.5px; padding: 2px 8px; border-radius: 6px; cursor: pointer; color: var(--ink-secondary); background: var(--paper-bg-soft); }
.kind-pill.on { background: var(--brand-soft); color: var(--brand); font-weight: 600; }
.group-block { margin-bottom: 8px; }
.group-head { display: flex; align-items: center; gap: 6px; padding: 7px 6px; font-size: 12.5px; font-weight: 600; color: var(--ink-primary); cursor: pointer; border-radius: 6px; }
.group-head:hover { background: var(--paper-bg-soft); }
.group-dot { width: 8px; height: 8px; border-radius: 50%; }
.group-title { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.group-cnt { font-size: 11px; color: var(--ink-muted); background: var(--paper-bg-soft); padding: 0 6px; border-radius: 8px; }
.icon-mini { border: none; background: transparent; cursor: pointer; color: var(--ink-muted); padding: 2px; border-radius: 4px; display: inline-flex; }
.icon-mini:hover { color: var(--brand); background: var(--brand-soft); }
.icon-mini.danger:hover { color: var(--accent); }
.bank-item { display: flex; align-items: center; gap: 8px; padding: 8px 8px; margin: 2px 0; border-radius: 8px; cursor: pointer; border: 1px solid transparent; }
.bank-item:hover { background: var(--paper-bg-soft); }
.bank-item.active { background: var(--brand-soft); border-color: var(--brand-border); }
.bank-color-bar { width: 3px; height: 28px; border-radius: 3px; flex-shrink: 0; }
.bank-item-main { flex: 1; min-width: 0; }
.bank-item-name { font-size: 13px; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-weight: 500; }
.bank-item-meta { display: flex; align-items: center; gap: 6px; margin-top: 2px; }
.kind-mini { font-size: 10px; padding: 0 4px; border-radius: 3px; }
.kind-mini.wrong { background: var(--accent-soft); color: var(--accent); }
.kind-mini.paper { background: var(--brand-soft); color: var(--brand); }
.kind-mini.custom { background: rgba(44,138,107,0.12); color: #2c8a6b; }

.bank-head-card { padding: 16px 18px; margin-bottom: 12px; }
.bank-head-top { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; }
.bank-current-name { font-family: var(--font-serif); font-size: 20px; margin: 0; color: var(--ink-primary); }
.bank-actions-row { margin-top: 14px; padding-top: 12px; border-top: 1px dashed var(--border-soft); }

.filter-card { padding: 12px 14px; margin-bottom: 12px; }
.batch-bar { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-top: 10px; padding-top: 10px; border-top: 1px solid var(--border-soft); flex-wrap: wrap; }

.q-list { display: flex; flex-direction: column; gap: 10px; }
.q-card { display: flex; align-items: flex-start; gap: 12px; padding: 14px 16px; transition: border-color .15s; }
.q-card:hover { border-color: var(--brand-border); }
.q-left { display: flex; flex-direction: column; align-items: center; gap: 8px; padding-top: 2px; width: 28px; flex-shrink: 0; }
.q-index { font-size: 12px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }
.q-body { flex: 1; min-width: 0; }
.q-meta-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 6px; }
.pool-dot { font-size: 11px; color: var(--accent); background: var(--accent-soft); padding: 0 6px; border-radius: 5px; }
.star-mark { color: #d89614; font-size: 13px; }
.q-ops { display: flex; flex-direction: column; gap: 5px; align-items: stretch; flex-shrink: 0; }

@media (max-width: 920px) { .bank-layout { grid-template-columns: 1fr; } .bank-sidebar { position: sticky; height: 280px; max-height: 280px; } }
</style>
