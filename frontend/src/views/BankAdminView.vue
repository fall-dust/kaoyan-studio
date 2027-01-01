<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NInput, NSelect, NSpace, NTag, NCheckbox, NModal, NForm, NFormItem, NDropdown, NPopover, NSpin, NPagination, NTabs, NTabPane, NAlert, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import AppColorPicker from '@/components/AppColorPicker.vue'
import SubjectTag from '@/components/SubjectTag.vue'
import SubjectLabel from '@/components/SubjectLabel.vue'
import { bankApi, questionApi, viewApi, undoApi } from '@/api'
import { buildViewGroupOptions } from '@/utils/viewScope'
import type { Bank, BankGroup, QuestionItem, TagCategory, TagItem } from '@/types'
import MarkdownView from '@/components/MarkdownView.vue'
import QuestionEditModal from '@/components/QuestionEditModal.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import FavoriteButton from '@/components/FavoriteButton.vue'
import CrossBankPickerModal from '@/components/CrossBankPickerModal.vue'
import MoveQuestionToBankModal from '@/components/MoveQuestionToBankModal.vue'
import TagManagePanel from '@/components/TagManagePanel.vue'
import AppIcon from '@/components/AppIcon.vue'
import SortModeSelect from '@/components/SortModeSelect.vue'
import { sortByMode, pickSortOptions } from '@/utils/sortItems'
import { useSortMode } from '@/composables/useSortMode'
import { useSpaceParam } from '@/utils/spaceEnv'
import { SUBJECT_CODE_OPTIONS, subjectLabel } from '@/utils/subjectScope'
import { renderSubjectOption } from '@/utils/subjectRender'
import { QTYPE_OPTIONS, qTypeLabel } from '@/utils/questionOptions'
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
// 虚拟入口：-2 全部题目（可读全集）；-1 未分库题目（未挂任何普通题库的本人私有题）
const VIRTUAL_ALL = -2
const VIRTUAL_UNASSIGNED = -1
const selectedBankId = ref<number | null>(VIRTUAL_ALL)
const unassignedCount = ref(0)
const isVirtualView = computed(() => selectedBankId.value === VIRTUAL_ALL || selectedBankId.value === VIRTUAL_UNASSIGNED)
const questions = ref<QuestionItem[]>([])

// 左侧筛选与收纳（严格两级：用户自定义分类 → 题库，不设写死类型分类）
const bankFilterKw = ref('')
const collapsedMap = ref<Partial<Record<number | 'ungrouped', boolean>>>({})

// 右侧筛选与分页
const kw = ref(String(route.query.kw || ''))
const subject = ref<string | null>(route.query.subject ? String(route.query.subject) : null)
const subjectOptions = computed(() => SUBJECT_CODE_OPTIONS.map(o => ({ label: o.label, value: o.value })))
const displayedBanks = computed<Bank[]>(() => {
  const s = subject.value
  if (!s) return banks.value
  return banks.value
    .filter((b: any) => Number(b.subjectCounts?.[s] || 0) > 0)
    .map((b: any) => ({ ...b, questionCount: Number(b.subjectCounts?.[s] || 0) }))
})
const qType = ref<string | null>(route.query.qType ? String(route.query.qType) : null)
const filterTipDismissed = ref(false)
const matchingBankCount = computed(() => banks.value.filter(b => !subject.value || Number((b as any).subjectCounts?.[subject.value!] || 0) > 0).length)
const tagId = ref<number | null>(null)
let questionLoadSeq = 0
const onlyStarred = ref(false)
const onlyInPool = ref(false)
const intersectBankIds = ref<number[]>([])
const intersectOptions = computed(() => {
  const sel = selectedBankId.value
  return banks.value
    .filter(b => Number(b.id) !== Number(sel))
    .map(b => ({
      label: `${b.name}（${b.questionCount ?? 0} 题）`,
      value: Number(b.id),
    }))
})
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
const showGroupModal = ref(false)
const groupForm = ref<{ id?: number; name: string; color: string }>({ name: '', color: '#224d48' })
const showBankModal = ref(false)
const bankForm = ref<{ id?: number; name: string; kind: string; groupId: number | null; color: string; descr: string }>({ name: '', kind: 'CUSTOM', groupId: null, color: '#224d48', descr: '' })

// 挂载到视图
const showMountModal = ref(false)
const viewList = ref<any[]>([])
const mountTargetViewId = ref<number | null>(null)
const mountQuestionIds = ref<number[]>([])

const currentBank = computed(() => banks.value.find(b => b.id === selectedBankId.value) || null)
// 与后端 OwnershipGuard.assertQuestionWritable 一致：题目彻底私有化，只有归属人本人可读写、可彻底删除
const deletableCheckedIds = computed(() =>
  checkedIds.value.filter(id => {
    const q: any = questions.value.find((x: any) => Number(x.id) === Number(id))
    return !!q && q.scopeType === 'USER' && q.uid === auth.user?.uid
  }),
)

// 分类与题库多方式排序（自定义 sortOrder 可拖拽，或按拼音/时间/数量只读排序）
const bankGroupSort = useSortMode('banks.groups', 'manual')
const bankItemSort = useSortMode('banks.items', 'manual')
const bankGroupSortOptions = pickSortOptions(
  ['manual', '自定义顺序'],
  ['name-asc', '拼音 A → Z'], ['name-desc', '拼音 Z → A'],
  ['created-desc', '创建时间（新 → 旧）'], ['created-asc', '创建时间（旧 → 新）'],
  ['updated-desc', '最近更新'], ['count-desc', '题库数（多 → 少）'],
)
const bankItemSortOptions = pickSortOptions(
  ['manual', '自定义顺序'],
  ['name-asc', '拼音 A → Z'], ['name-desc', '拼音 Z → A'],
  ['created-desc', '创建时间（新 → 旧）'], ['created-asc', '创建时间（旧 → 新）'],
  ['updated-desc', '最近更新'], ['count-desc', '题目数（多 → 少）'],
)

const sortedBankGroups = computed(() => sortByMode(groups.value, bankGroupSort.value, {
  countOf: g => banks.value.filter(b => b.groupId === g.id).length,
}))

const groupSections = computed(() => {
  const kwLower = bankFilterKw.value.trim().toLowerCase()
  const matchBank = (b: Bank) => {
    if (kwLower && !b.name.toLowerCase().includes(kwLower) && !(b.descr || '').toLowerCase().includes(kwLower)) return false
    return true
  }
  const list: Array<{ key: number | string; title: string; color: string; group: BankGroup | null; banks: Bank[]; allCount: number }> = sortedBankGroups.value.map(g => ({
    key: g.id as number,
    title: g.name,
    color: g.color || '#224d48',
    group: g,
    banks: sortByMode(banks.value.filter(b => b.groupId === g.id && matchBank(b)), bankItemSort.value),
    allCount: banks.value.filter(b => b.groupId === g.id).length,
  })).filter(s => s.banks.length || !kwLower)
  const ungrouped = sortByMode(banks.value.filter(b => !b.groupId || !groups.value.some(g => g.id === b.groupId)).filter(matchBank), bankItemSort.value)
  list.push({ key: 'ungrouped', title: '未分类', color: '#7c8b88', group: null, banks: ungrouped, allCount: ungrouped.length })
  return list
})

// ================= 分类与题库结构（顶部工具条切换；持久化接口保留给批量排序/未来拖拽） =================
/** 批量改科目的下拉与全站科目选项同源（label 已统一为「名称（代码）」），避免同名科目难以区分 */
const batchSubjectOptions = computed(() => SUBJECT_CODE_OPTIONS.map(o => ({ label: o.label, value: o.value })))

/** 顶部工具条：题库选择器（全部题目 / 未分库 / 分类 → 题库） */
const bankPickerValue = computed(() => {
  if (selectedBankId.value === VIRTUAL_ALL) return 'ALL'
  if (selectedBankId.value === VIRTUAL_UNASSIGNED) return 'UNASSIGNED'
  return selectedBankId.value
})
const bankPickerOptions = computed(() => {
  const total = banks.value.reduce((n: number, b: any) => n + Number(b.questionCount || 0), 0)
  const opts: any[] = [{ type: 'group', label: '常用', key: 'common', children: [
    { label: `全部题目（${total} 题）`, value: 'ALL' },
    { label: `未分库题目（${unassignedCount.value} 题）`, value: 'UNASSIGNED' },
  ] }]
  for (const s of groupSections.value) {
    if (!s.banks.length) continue
    opts.push({ type: 'group', label: s.title, key: 'g-' + s.key, children: s.banks.map(b => ({ label: `${b.name}（${b.questionCount ?? 0} 题）`, value: b.id })) })
  }
  return opts
})
function onPickBank(v: any) {
  if (v === 'ALL') { selectVirtual(VIRTUAL_ALL); return }
  if (v === 'UNASSIGNED') { selectVirtual(VIRTUAL_UNASSIGNED); return }
  const bank = banks.value.find((b: any) => Number(b.id) === Number(v))
  if (bank) selectBank(bank)
}

/** 顶部工具条：分类管理（重命名 / 解散） */
const groupManageOptions = computed(() => {
  if (!sortedBankGroups.value.length) return [{ label: '还没有分类', key: 'none', disabled: true }]
  return sortedBankGroups.value.map(g => ({ label: g.name, key: 'g-' + g.id, children: [
    { label: '重命名 / 改配色', key: 'rename-' + g.id },
    { label: '解散分类（题库移入未分类，可回撤）', key: 'delete-' + g.id },
  ] }))
})
function onGroupManage(key: string) {
  if (key.startsWith('rename-')) {
    const g = groups.value.find((x: any) => Number(x.id) === Number(key.slice(7)))
    if (g) openEditGroup(g)
  } else if (key.startsWith('delete-')) {
    const g = groups.value.find((x: any) => Number(x.id) === Number(key.slice(7)))
    if (g) deleteGroup(g)
  }
}

const totalPages = computed(() => Math.max(1, Math.ceil(questions.value.length / pageSize.value)))
const pagedQuestions = computed(() => questions.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value))

const bankIdParam = useSpaceParam('bankId', '')
onMounted(async () => {
  await Promise.all([loadBanks(), loadTags()])
  const qBankId = Number(bankIdParam.value || 0)
  if (qBankId) selectedBankId.value = qBankId
  else selectedBankId.value = VIRTUAL_ALL
  if (selectedBankId.value) await loadQuestions()
  // 从「科目与题型」查看绑定题目跳入时：优先选中「非错题库」中匹配题最多的题库（错题库只是错题集合，不代表全量归属）
  if ((route.query.subject || route.query.qType) && banks.value.length) {
    const sub = subject.value || ''
    const nonWrong = banks.value.filter(b => b.kind !== 'WRONG')
    let target: any = null
    if (sub) {
      const scored = nonWrong
        .map(b => ({ b, n: Number((b as any).subjectCounts?.[sub] || 0) }))
        .filter(x => x.n > 0)
        .sort((a, b) => b.n - a.n)
      target = scored[0]?.b || null
      if (!target) {
        // 非错题库暂无该科题时，再退到含该科的其它题库
        const w = banks.value.find((b: any) => Number(b.subjectCounts?.[sub] || 0) > 0)
        target = w || null
      }
    } else {
      const params = { qType: qType.value || undefined }
      for (const b of nonWrong.slice(0, 16)) {
        try {
          const list = await bankApi.questions(b.id, params)
          if (Array.isArray(list) && list.length) { target = b; break }
        } catch {}
      }
    }
    if (target) {
      selectedBankId.value = target.id
      page.value = 1
      await loadQuestions()
    }
  }
  viewList.value = await viewApi.list().catch(() => [])
})

watch(bankIdParam, async v => {
  const id = Number(v || 0)
  if (id && id !== selectedBankId.value && (id < 0 || banks.value.some(b => Number(b.id) === id))) {
    selectedBankId.value = id
    await loadQuestions()
  }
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
    unassignedCount.value = Number(res.unassignedCount || 0)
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
const showTagManager = ref(false)
async function onTagManagerChanged() {
  await loadTags()
  await loadQuestions()
}

async function selectBank(b: Bank) {
  selectedBankId.value = b.id
  checkedIds.value = []
  page.value = 1
  if (intersectBankIds.value.includes(b.id)) intersectBankIds.value = intersectBankIds.value.filter(x => x !== b.id)
  router.replace({ path: '/bank-admin', query: { bankId: b.id } })
  await loadQuestions()
}

async function selectVirtual(vId: number) {
  selectedBankId.value = vId
  checkedIds.value = []
  page.value = 1
  intersectBankIds.value = []
  router.replace({ path: '/bank-admin' })
  await loadQuestions()
}

function onIntersectChange() {
  page.value = 1
  checkedIds.value = []
  loadQuestions()
}

function onSubjectChange() {
  page.value = 1
  checkedIds.value = []
  loadQuestions()
}


async function loadQuestions() {
  const seq = ++questionLoadSeq
  const bankId = selectedBankId.value
  if (bankId === null) { questions.value = []; return }
  listLoading.value = true
  try {
    const q = await bankApi.questions(bankId, {
      keyword: kw.value || undefined,
      subject: subject.value || undefined,
      qType: qType.value || undefined,
      intersectBankIds: intersectBankIds.value.length ? intersectBankIds.value.join(',') : undefined,
    })
    if (seq !== questionLoadSeq || selectedBankId.value !== bankId) return
    let list = q || []
    if (tagId.value) list = list.filter(x => x.tags?.some(t => t.id === tagId.value))
    if (onlyStarred.value) list = list.filter(x => x.myMeta?.starred)
    if (onlyInPool.value) list = list.filter(x => x.myMeta?.inPool)
    questions.value = list
    const maxPage = Math.max(1, Math.ceil(list.length / pageSize.value))
    if (page.value > maxPage) page.value = maxPage
  } finally {
    if (seq === questionLoadSeq) listLoading.value = false
  }
}

const tagOptions = computed(() => allTags.value.map(t => ({ label: `${t.name}`, value: t.id })))
const groupOptions = computed(() => [{ label: '未分组', value: null }, ...sortedBankGroups.value.map(g => ({ label: g.name, value: g.id }))])

// 全选覆盖「当前筛选结果的全部题目」（不只当前页），未全选时显示半选态
const checkedIdSet = computed(() => new Set(checkedIds.value))
const allChecked = computed(() => questions.value.length > 0 && questions.value.every(q => checkedIdSet.value.has(q.id)))
const partiallyChecked = computed(() => !allChecked.value && questions.value.some(q => checkedIdSet.value.has(q.id)))

function toggleSelectAll(checked: boolean) {
  checkedIds.value = checked ? questions.value.map(q => q.id) : []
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
  bankForm.value = { id: b.id, name: b.name, kind: b.kind === 'WRONG' ? 'WRONG' : 'CUSTOM', groupId: b.groupId, color: b.color || '#224d48', descr: b.descr || '' }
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
  dangerConfirm('BANK_DELETE', { ids: [b.id] }, {
    title: `删除题库「${b.name}」？`,
    option: {
      key: 'purgeOrphanQuestions',
      defaultValue: false,
      label: (imp: any) => `连同仅属于本题库的私有题一并彻底删除（当前会涉及 ${Number(imp?.questionCount || 0)} 道题）`,
      hint: '不勾选时：删库后不再属于任何普通题库的私有题会保留到左侧「未分库题目」，题目与关联笔记都不删。勾选后：连这些孤儿私有题及其中「只关联它们的笔记」一起删除（仍挂在其它库的题与共关联笔记按规则保留）。',
    },
    onDone: async () => {
      checkedIds.value = []
      if (selectedBankId.value === b.id) {
        selectedBankId.value = VIRTUAL_ALL
        router.replace({ path: '/bank-admin' })
      }
      await loadBanks()
      await loadQuestions()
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

function openPicker() {
  showPicker.value = true
}

async function onPickQuestions(ids: number[], sourceBankId?: number) {
  if (!selectedBankId.value) return
  if (sourceBankId) {
    dangerConfirm('BANK_MOVE', { targetBankId: selectedBankId.value, questionIds: ids, sourceBankId }, {
      title: '从来源库移动这些题目到当前题库？（一题一库，原题库归属会被替换）',
    })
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
  const deletable = qIds.filter(id => {
    const q: any = questions.value.find((x: any) => Number(x.id) === Number(id))
    return !!q && q.scopeType === 'USER' && q.uid === auth.user?.uid
  })
  if (!deletable.length) { message.warning('题目已彻底私有化，只能彻底删除本人的私有题目'); return }
  if (deletable.length < qIds.length) message.info('所选包含他人题目，本次只对其中你的私有题发起彻底删除')
  dangerConfirm('QUESTION_DELETE', { questionIds: deletable }, {
    title: `彻底删除 ${deletable.length} 道题目？`,
    option: {
      key: 'alsoDeleteSharedNotes',
      defaultValue: false,
      label: () => '连同相关笔记一并删除（含还关联其它题的笔记）',
      hint: '不勾选：只删除「失去全部题目关联」的孤儿笔记，同时关联其它题的笔记保留正文、仅去掉本题关联。勾选：关联到这些被删题的笔记全部连正文删除。错题池记录随彻底删题一并清除；从题库移出则完全不影响错题池。',
    },
    onDone: () => { checkedIds.value = [] },
  })
}

// 移至其它题库（单题与批量、详情抽屉共用 MoveQuestionToBankModal）
const showMoveModal = ref(false)
const moveQuestionIds = ref<number[]>([])

function openMoveToBank(qIds: number[]) {
  if (!selectedBankId.value || !canEditBank(currentBank.value)) return
  moveQuestionIds.value = qIds.slice()
  showMoveModal.value = true
}

function openMountToView(qIds?: number[]) {
  mountQuestionIds.value = qIds || []
  mountTargetViewId.value = null
  showMountModal.value = true
}

// 批量修改科目：只作用于本人私有题，目标科目须已在「我的科目」中
const showBatchSubjectModal = ref(false)
const batchSubjectCode = ref<string | null>(null)
const batchSubjectSaving = ref(false)

function openBatchSubject() {
  if (!checkedIds.value.length) { message.warning('请先勾选要改科目的题目'); return }
  batchSubjectCode.value = subject.value || null
  showBatchSubjectModal.value = true
}

async function submitBatchSubject() {
  if (!batchSubjectCode.value) { message.warning('请选择目标科目'); return }
  if (batchSubjectSaving.value) return
  batchSubjectSaving.value = true
  try {
    const r: any = await questionApi.batchSubject(checkedIds.value.slice(), batchSubjectCode.value)
    const skipped = Number(r?.skipped || 0)
    message.success(`已把 ${r?.updated ?? 0} 道题改为科目「${subjectLabel(r?.subjectCode || batchSubjectCode.value)}」${skipped ? `，另有 ${skipped} 道非本人题目已跳过` : ''}`)
    showBatchSubjectModal.value = false
    checkedIds.value = []
    await loadQuestions()
  } finally {
    batchSubjectSaving.value = false
  }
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
        <div class="page-subtitle">题目是独立对象 · 题库只是普通收纳容器（试卷同名库也是普通题库）· 顶部工具条切换题库 / 排序，自由组卷与挂载</div>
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

    <div class="paper-card bank-toolbar">
      <div class="bank-toolbar-row">
        <NSelect
          :value="bankPickerValue"
          :options="bankPickerOptions"
          filterable
          clearable
          placeholder="选择题库 / 分类（可直接输入题库名搜索）"
          style="width:min(340px, 46vw)"
          @update:value="onPickBank"
        />
        <NDropdown trigger="click" :options="groupManageOptions" @select="onGroupManage">
          <NButton size="small" secondary>
            <template #icon><AppIcon name="Folder" :size="13" /></template>分类管理
          </NButton>
        </NDropdown>
        <NButton v-if="currentBank && canEditBank(currentBank)" size="small" @click="openEditBank(currentBank)">重命名 / 移动</NButton>
        <NButton v-if="currentBank && canEditBank(currentBank)" size="small" secondary type="error" @click="deleteBank(currentBank)">删除题库</NButton>
        <NPopover trigger="click" placement="bottom-start">
          <template #trigger>
            <NButton size="small" secondary>排序方式</NButton>
          </template>
          <div class="bank-sort-panel">
            <div class="bank-sort-label">分类顺序</div>
            <NSelect v-model:value="bankGroupSort" size="small" :options="bankGroupSortOptions as any" />
            <div class="bank-sort-label">题库顺序</div>
            <NSelect v-model:value="bankItemSort" size="small" :options="bankItemSortOptions as any" />
          </div>
        </NPopover>
        <span class="muted-sm bank-toolbar-hint">题库只是普通收纳容器 · 切换后列表即时刷新</span>
      </div>
    </div>

      <!-- 题库成员与题目管理 -->
      <section class="bank-main">
        <div v-if="currentBank || isVirtualView" class="paper-card bank-head-card">
          <div class="bank-head-top">
            <div>
              <div style="display:flex; align-items:center; gap:10px; flex-wrap:wrap">
                <h2 class="bank-current-name">{{ currentBank ? currentBank.name : (selectedBankId === VIRTUAL_UNASSIGNED ? '未分库题目' : '全部题目') }}</h2>
                <NTag v-if="!currentBank" size="small" :bordered="false" :type="selectedBankId === VIRTUAL_UNASSIGNED ? 'warning' : 'info'">
                  {{ selectedBankId === VIRTUAL_UNASSIGNED ? '未归入任何普通题库' : '跨库汇总' }}
                </NTag>
                <NTag v-else size="small" :bordered="false" :type="currentBank.scopeType === 'USER' ? 'success' : 'info'">
                  {{ currentBank.scopeType === 'USER' ? '我的私有题库' : '平台题库' }}
                </NTag>
                <span class="muted">共 {{ questions.length }} 道题</span>
              </div>
              <div class="muted" style="font-size:12.5px; margin-top:4px">
                {{ currentBank
                  ? (currentBank.descr || '普通题库是题目的唯一归属容器：一道题只属于一个普通题库；删库或移出不会抹掉题目与笔记。')
                  : selectedBankId === VIRTUAL_UNASSIGNED
                    ? '这里的私有题目前不属于任何一个普通题库（如从库移出或删库后保留的题），题目与笔记都会保留；点「编辑」即可选择一个所属普通题库。'
                    : '汇总你当前账号的全部私有题目（含未分库题）。一道题只属于一个普通题库；错题是作答状态，统一在左侧「错题」菜单管理。' }}
              </div>
            </div>
            <NSpace>
              <NButton v-if="currentBank && canEditBank(currentBank)" size="small" @click="openEditBank(currentBank)">
                <template #icon><AppIcon name="Pencil" :size="13" /></template>题库设置
              </NButton>
              <NButton v-if="currentBank" size="small" secondary type="primary" @click="openMountToView()">
                <template #icon><AppIcon name="Layers" :size="14" /></template>挂载本库到视图
              </NButton>
              <NButton size="small" @click="router.push('/drill')">
                <template #icon><AppIcon name="RotateCcw" :size="13" /></template>去错题
              </NButton>
            </NSpace>
          </div>

          <div v-if="currentBank && canEditBank(currentBank)" class="bank-actions-row">
            <NSpace>
              <NButton v-if="canEditBank(currentBank)" type="primary" size="small" data-testid="bank-create-question" @click="openNewQuestion">
                <template #icon><AppIcon name="Plus" :size="14" /></template>新建题目到此库
              </NButton>
              <NButton v-if="canEditBank(currentBank)" size="small" secondary type="warning" @click="openPicker">
                <template #icon><AppIcon name="FolderInput" :size="14" /></template>跨库移入
              </NButton>
            </NSpace>
          </div>
        </div>

        <NAlert
          v-if="currentBank && (subject || qType) && !filterTipDismissed"
          type="info"
          size="small"
          closable
          :bordered="false"
          style="margin-bottom:10px"
          @close="filterTipDismissed = true"
        >
          正在按{{ subject ? `科目「${subjectLabel(subject)}」` : '' }}{{ qType ? `题型「${qTypeLabel(qType)}」` : '' }}筛选。当前显示题库「<b>{{ currentBank?.name }}</b>」内匹配的 <b>{{ questions.length }}</b> 道题；左侧已只列出含该科目的题库（共 {{ matchingBankCount }} 个），点击左侧其它题库可切换查看其下的匹配题。
        </NAlert>

        <!-- 筛选工具栏 -->
        <div class="paper-card filter-card">
          <div style="display:flex; gap:10px; flex-wrap:wrap; align-items:center">
            <NInput v-model:value="kw" size="small" placeholder="搜题干 / qid / 章节" clearable style="width:230px" @keyup.enter="loadQuestions" @clear="loadQuestions">
              <template #prefix><AppIcon name="Search" :size="13" /></template>
            </NInput>
            <NSelect v-model:value="subject" size="small" clearable placeholder="全部科目" style="width:220px" :options="subjectOptions" :render-label="renderSubjectOption" @update:value="onSubjectChange" />

            <NSelect v-model:value="qType" size="small" clearable placeholder="全部题型" style="width:130px" :options="QTYPE_OPTIONS" @update:value="loadQuestions" />
            <NSelect v-model:value="tagId" size="small" clearable filterable placeholder="按标签筛选" style="width:160px" :options="tagOptions" @update:value="loadQuestions" />
            <NButton size="small" secondary @click="showTagManager = true">
              <template #icon><AppIcon name="Tag" :size="13" /></template>标签管理
            </NButton>
            <NButton size="small" secondary @click="router.push('/subject-type-admin')">
              <template #icon><AppIcon name="Settings" :size="13" /></template>我的科目
            </NButton>
            <NCheckbox v-model:checked="onlyStarred" size="small" @update:checked="loadQuestions">仅星标</NCheckbox>
            <NCheckbox v-model:checked="onlyInPool" size="small" @update:checked="loadQuestions">仅错题池</NCheckbox>
            <NButton size="small" secondary type="primary" @click="loadQuestions">刷新列表</NButton>
          </div>
          <div style="display:flex; gap:10px; align-items:center; margin-top:8px; flex-wrap:wrap">
            <span class="muted-sm" style="white-space:nowrap; font-size:12px">与多题库取交集</span>
            <NSelect
              :value="intersectBankIds"
              size="small"
              multiple
              filterable
              clearable
              placeholder="选择其它题库（可多选，取当前题库与所选题库的共同题目）"
              style="min-width:260px; flex:1; max-width:680px"
              :options="intersectOptions"
              @update:value="(v: number[]) => { intersectBankIds = v || []; onIntersectChange() }"
            />
            <NTag v-if="intersectBankIds.length" size="small" type="info" closable @close="() => { intersectBankIds = []; onIntersectChange() }">
              交集筛选中：当前库 ∩ {{ intersectBankIds.length }} 个题库
            </NTag>

            <SubjectTag v-if="subject" :subject-code="subject" size="small" closable @close="subject = null; onSubjectChange()">
              科目：<SubjectLabel :code="subject" size="tiny" />（左侧仅显示含此科的题库）
            </SubjectTag>
          </div>

        </div>

        <!-- 列表操作栏：全选与批量操作紧贴题目列表，作用域一眼可见 -->
        <div class="paper-card list-bar">
          <NCheckbox
            size="small"
            :checked="allChecked"
            :indeterminate="partiallyChecked"
            :disabled="!questions.length"
            @update:checked="toggleSelectAll"
          >
            全选当前筛选结果（{{ questions.length }} 题，跨页生效）
          </NCheckbox>
          <span class="muted-sm list-bar-hint">
            {{ checkedIds.length ? `已勾选 ${checkedIds.length} 题` : '勾选后可批量挂载 / 改科目 / 移库 / 删除' }}
          </span>
          <NSpace v-if="checkedIds.length" size="small" :wrap="true" class="list-bar-ops">
            <NButton size="tiny" type="primary" secondary @click="openMountToView(checkedIds)">挂载所选到视图</NButton>
            <NButton size="tiny" secondary type="primary" @click="openBatchSubject">批量改科目</NButton>
            <NButton v-if="currentBank && canEditBank(currentBank)" size="tiny" secondary type="info" @click="openMoveToBank(checkedIds)">移至其它题库</NButton>
            <NButton v-if="currentBank && canEditBank(currentBank)" size="tiny" secondary type="warning" @click="removeFromBank(checkedIds)">从当前库移出</NButton>
            <NButton v-if="deletableCheckedIds.length" size="tiny" type="error" @click="deleteQuestions(deletableCheckedIds)">彻底删除所选（可回撤）</NButton>
            <NButton size="tiny" quaternary @click="checkedIds = []">取消勾选</NButton>
          </NSpace>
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
                  <span v-if="q.subNo" class="sub-no" title="小题号 subNo">小题 {{ q.subNo }}</span>
                  <SubjectTag v-if="q.subjectCode" :subject-code="q.subjectCode" size="tiny" />
                  <NTag size="tiny" :bordered="false">{{ qTypeLabel(q.qType) }}</NTag>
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
                <NButton v-if="q.scopeType === 'USER' && q.uid === auth.user?.uid" size="tiny" @click="openEditQuestion(q)">编辑</NButton>
                <FavoriteButton :question-id="Number(q.id)" :starred="!!q.myMeta?.starred" variant="tiny" @changed="() => loadQuestions()" />
                <NButton v-if="currentBank && canEditBank(currentBank)" size="tiny" quaternary type="info" title="移至其它题库：从当前库移出并加入所选目标库（可撤回）" @click="openMoveToBank([q.id])">移至题库</NButton>
                <NButton v-if="currentBank && canEditBank(currentBank)" size="tiny" quaternary type="warning" @click="removeFromBank([q.id])">移出库</NButton>
                <NButton v-if="q.scopeType === 'USER' && q.uid === auth.user?.uid" size="tiny" quaternary type="error" title="彻底删除这道私有题（删除后关联笔记按弹窗选项处理，可在右上角撤回）" @click="deleteQuestions([q.id])">删除</NButton>
              </div>
            </div>
          </div>
          <AppEmpty v-else-if="!listLoading" :description="subject ? `当前题库在「${subjectLabel(subject)}」科目下暂无匹配题目，可切换或清空科目筛选` : '当前题库暂无匹配题目，可点击上方「新建题目到此库」或「跨库移入」'" style="padding:40px 0" />
        </NSpin>

        <div style="display:flex; justify-content:flex-end; margin-top:16px">
          <NPagination
            v-model:page="page"
            :page-count="totalPages"
            :page-size="pageSize"
            :item-count="questions.length"
            :page-slot="7"
            show-quick-jumper
            show-size-picker
            :page-sizes="[10, 15, 30, 50, 100]"
            @update:page-size="(s) => { pageSize = s; page = 1 }"
          >
            <template #prefix="{ itemCount }">共 {{ itemCount }} 题</template>
          </NPagination>
        </div>
      </section>
    <!-- 新建/编辑题目 -->
    <QuestionEditModal v-model:show="showEditModal" :question="editingQuestion" :default-bank-id="currentBank ? currentBank.id : null" @saved="loadBanks(); loadQuestions()" />

    <!-- 全字段详情 -->
    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" @changed="loadBanks(); loadQuestions()" />

    <!-- 移至其它题库（公共组件，与题目详情抽屉同一套交互与撤回通道） -->
    <MoveQuestionToBankModal v-model:show="showMoveModal" :question-ids="moveQuestionIds" :default-source-bank-id="currentBank ? currentBank.id : null" :lock-source="!!currentBank" @saved="checkedIds = []; loadBanks(); loadQuestions()" />

    <!-- 跨题库选题 -->
    <CrossBankPickerModal v-model:show="showPicker" title="跨题库选择题移动到本库（一题一库，原库归属会被替换）" :exclude-bank-id="selectedBankId" :single-source-bank="true" @pick="onPickQuestions" />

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
          <AppColorPicker v-model:value="bankForm.color" />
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
          <AppColorPicker v-model:value="groupForm.color" />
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

    <!-- 批量修改科目 -->
    <NModal v-model:show="showBatchSubjectModal" preset="card" title="批量修改科目" style="width:min(460px,92vw)" :bordered="false">
      <p class="muted" style="font-size:13px; margin-top:0">
        把勾选的 <b>{{ checkedIds.length }}</b> 道题统一改为下列科目。只改科目标签，不影响题库归属、标签与错题状态；目标科目须已存在于「我的科目」中。
      </p>
      <NFormItem label="目标科目">
        <NSelect v-model:value="batchSubjectCode" :options="batchSubjectOptions" :render-label="renderSubjectOption" filterable placeholder="选择目标科目（名称 + 代码）" />
      </NFormItem>
      <div class="muted-sm" style="font-size:12px">需要新科目请先到「我的科目」创建；确认后列表会立即刷新。</div>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showBatchSubjectModal = false">取消</NButton>
          <NButton type="primary" :loading="batchSubjectSaving" @click="submitBatchSubject">确认修改</NButton>
        </NSpace>
      </template>
    </NModal>

    <NModal v-model:show="showTagManager" preset="card" title="标签管理" style="width:min(920px,94vw)" :bordered="false">
      <TagManagePanel @changed="onTagManagerChanged" />
    </NModal>
  </div>
</template>

<style scoped>
.unassigned-entry {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 10px;
  margin: 2px 2px 8px;
  border-radius: 7px;
  cursor: pointer;
  transition: background 0.16s ease;
}
.unassigned-entry:hover {
  background: var(--paper-bg-soft);
}
.unassigned-entry.active {
  background: color-mix(in srgb, var(--brand) 14%, transparent);
  color: var(--brand);
}
.unassigned-cnt {
  font-size: 12px;
  color: var(--ink-secondary);
  font-variant-numeric: tabular-nums;
}
.unassigned-entry.active .unassigned-cnt {
  color: var(--brand);
  font-weight: 600;
}
.bank-page { max-width: 1780px; }
.bank-toolbar { padding: 10px 14px; margin-bottom: 12px; }
.bank-toolbar-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.bank-toolbar-hint { margin-left: auto; font-size: 12px; }
.bank-sort-panel { display: flex; flex-direction: column; gap: 8px; min-width: 240px; }
.bank-sort-label { font-size: 12px; color: var(--ink-secondary); }
.bank-sidebar { position: sticky; top: 4px; height: calc(100vh - 124px); display: flex; flex-direction: column; overflow: hidden; }
.side-spin { flex: 1; min-height: 0; display: flex; flex-direction: column; }
.side-spin :deep(.n-spin-content) { flex: 1; min-height: 0; display: flex; flex-direction: column; overflow: hidden; }
.side-scroll { flex: 1; min-height: 0; overflow-y: auto; padding: 8px; }
.side-toolbar { padding: 12px 12px 8px; border-bottom: 1px solid var(--border-soft); }
.side-sort-rows { margin-top: 8px; display: flex; flex-direction: column; gap: 5px; }
.side-sort-flex { width: 100%; display: flex; }
.side-sort-flex :deep(.n-select) { flex: 1; width: auto !important; }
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
.side-grip { display:inline-flex; align-items:center; color:var(--ink-muted); opacity:.45; cursor:grab; flex-shrink:0; padding:2px 0; border-radius:4px; }
.side-grip:hover { opacity:1; color:var(--brand); }
.bank-item:hover .side-grip, .group-head:hover .side-grip { opacity:.9; }
.bank-item.bank-drop-over { box-shadow: 0 -2px 0 var(--brand); }
.group-block.side-drop-over > .group-head { outline: 1.5px dashed var(--brand); background: var(--brand-soft); }
.bank-color-bar { width: 3px; height: 28px; border-radius: 3px; flex-shrink: 0; }
.bank-item-main { flex: 1; min-width: 0; }
.bank-item-name { font-size: 13px; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-weight: 500; display: flex; align-items: center; gap: 4px; }
.bank-lock-ic { flex-shrink: 0; color: var(--ink-muted); }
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
/* 列表操作栏：与题目卡片左对齐，全选紧贴列表 */
.list-bar { display: flex; align-items: center; gap: 12px; padding: 9px 14px; margin-bottom: 10px; flex-wrap: wrap; }
.list-bar-hint { font-size: 12px; }
.list-bar-ops { margin-left: auto; }
.sub-no { font-size: 11.5px; color: var(--ink-secondary); background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: 5px; padding: 0 6px; line-height: 18px; font-variant-numeric: tabular-nums; }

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

</style>

