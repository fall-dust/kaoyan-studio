<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import {
  NDrawer, NDrawerContent, NTabs, NTabPane, NCard, NButton, NInput, NInputNumber, NSelect, NSwitch,
  NSpace, NTag, NTooltip, NModal, NForm, NFormItem, NGrid, NGridItem, NCheckbox, NCheckboxGroup, NPagination, NEmpty,
  NRadioGroup, NRadioButton, NAlert, useMessage,
} from 'naive-ui'
import { dailyApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import { useRouter } from 'vue-router'
import { useDanger, refreshTick } from '@/composables/useDanger'

const props = defineProps<{ show: boolean }>()
const emit = defineEmits<{ (e: 'update:show', v: boolean): void; (e: 'saved'): void }>()
const visible = computed({ get: () => props.show, set: v => emit('update:show', v) })

const message = useMessage()
const router = useRouter()
const auth = useAuthStore()
const { dangerConfirm, plainConfirm } = useDanger()

const canWrite = computed(() => auth.hasPerm('content:write'))
const canAi = computed(() => auth.hasPerm('ai:use'))
const activeTab = ref('mine')

const ORIGIN_LABELS: Record<string, string> = {
  seed: '内置精选', ai: 'AI 生成', manual: '手动录入', import: '原文导入', library: '句库原有',
}
const ORIGIN_TYPES: Record<string, 'success' | 'info' | 'primary' | 'default' | 'warning'> = {
  seed: 'success', ai: 'info', manual: 'primary', import: 'default', library: 'default',
}

/* ---------------- 分类（公共分类全局只读 + 个人抽句勾选） ---------------- */
const categories = ref<any[]>([])
const loadingCats = ref(false)
const catModalShow = ref(false)
const savingCat = ref(false)
const catForm = reactive({ id: null as number | null, code: '', label: '', descr: '', enabled: true, allowGen: true, sortOrder: 99 })
const togglingPersonalCat = ref(false)

async function loadCategories() {
  loadingCats.value = true
  try { categories.value = await dailyApi.categories() } catch {} finally { loadingCats.value = false }
}

function openCatModal(c?: any) {
  catForm.id = c?.id ?? null
  catForm.code = c?.code || ''
  catForm.label = c?.label || ''
  catForm.descr = c?.descr || ''
  catForm.enabled = c ? !!c.enabled : true
  catForm.allowGen = c ? !!c.allowGen : true
  catForm.sortOrder = c?.sortOrder ?? (categories.value.length + 1)
  catModalShow.value = true
}

async function saveCat() {
  if (!catForm.label.trim()) { message.warning('请填写分类名称'); return }
  if (savingCat.value) return
  savingCat.value = true
  try {
    await dailyApi.saveCategory({
      id: catForm.id ?? undefined, label: catForm.label.trim(), descr: catForm.descr,
      enabled: catForm.enabled, allowGen: catForm.allowGen, sortOrder: catForm.sortOrder,
    })
    message.success(catForm.id ? '分类已更新' : '分类已新建')
    catModalShow.value = false
    await refreshLists(true)
  } catch {} finally { savingCat.value = false }
}

async function quickToggleCat(c: any, field: 'enabled' | 'allowGen', v: boolean) {
  const old = c[field]
  c[field] = v
  try {
    await dailyApi.saveCategory({ ...c, [field]: v })
    emit('saved')
  } catch { c[field] = old }
}

function removeCategory(c: any) {
  if (!c.canDelete) return
  dangerConfirm('OPS_DELETE', { kind: 'daily-category', id: c.id }, {
    title: '删除空分类',
    onDone: async () => { await refreshLists(true) },
  })
}

function personalCatChecked(id: number) {
  return prefsForm.enabledCatIds.includes(id)
}

async function togglePersonalCat(c: any, checked: boolean) {
  if (togglingPersonalCat.value) return
  const prev = [...prefsForm.enabledCatIds]
  const next = checked ? [...new Set([...prev, c.id])] : prev.filter(id => id !== c.id)
  if (!next.length) { message.warning('请至少勾选一个个人抽句分类（也可到「偏好」里把抽句来源设为「只抽公共句库」）'); return }
  prefsForm.enabledCatIds = next
  togglingPersonalCat.value = true
  try {
    const p: any = await dailyApi.savePrefs({ enabledCatIds: next })
    prefsForm.enabledCatIds = Array.isArray(p.enabledCatIds) ? p.enabledCatIds : next
    emit('saved')
  } catch {
    prefsForm.enabledCatIds = prev
  } finally { togglingPersonalCat.value = false }
}

/* ---------------- 我的私有句库列表 ---------------- */
const myFilterCat = ref<number | null>(null)
const myFilterStatus = ref('all')
const myKeyword = ref('')
const myPage = ref(1)
const myPageSize = 10
const myLinesState = ref<any>({ items: [], total: 0, pendingAll: 0, totalAll: 0 })
const loadingMyLines = ref(false)

async function loadMyLines() {
  loadingMyLines.value = true
  try {
    myLinesState.value = await dailyApi.lines({
      scope: 'mine',
      categoryId: myFilterCat.value || undefined,
      status: myFilterStatus.value,
      keyword: myKeyword.value.trim() || undefined,
      page: myPage.value,
      size: myPageSize,
    })
  } catch {} finally { loadingMyLines.value = false }
}

watch([myFilterCat, myFilterStatus], () => { myPage.value = 1; loadMyLines() })

/* ---------------- 公共句库列表 ---------------- */
const filterCat = ref<number | null>(null)
const filterStatus = ref('all')
const filterOrigin = ref('all')
const keyword = ref('')
const page = ref(1)
const pageSize = 10
const linesState = ref<any>({ items: [], total: 0, pendingAll: 0, totalAll: 0 })
const loadingLines = ref(false)
const checkingLineId = ref<number | null>(null)
const batchChecking = ref(false)

async function loadLines() {
  loadingLines.value = true
  try {
    linesState.value = await dailyApi.lines({
      scope: 'public',
      categoryId: filterCat.value || undefined,
      status: filterStatus.value,
      origin: filterOrigin.value,
      keyword: keyword.value.trim() || undefined,
      page: page.value,
      size: pageSize,
    })
  } catch {} finally { loadingLines.value = false }
}

watch([filterCat, filterStatus, filterOrigin], () => { page.value = 1; loadLines() })

function searchLines() { page.value = 1; loadLines() }

/* ---------------- 公共库投稿收编箱（仅 content:write） ---------------- */
const inboxPage = ref(1)
const inboxState = ref<any>({ items: [], total: 0, totalAll: 0 })
const loadingInbox = ref(false)

async function loadInbox() {
  if (!canWrite.value) return
  loadingInbox.value = true
  try {
    inboxState.value = await dailyApi.lines({ scope: 'inbox', page: inboxPage.value, size: 10 })
  } catch {} finally { loadingInbox.value = false }
}

/* ---------------- 句子编辑弹窗（按目标归属隔离） ---------------- */
const lineModalShow = ref(false)
const savingLine = ref(false)
const lineScope = ref<'mine' | 'public'>('mine')
const lineForm = reactive({
  id: null as number | null, categoryId: undefined as number | undefined, text: '', characterName: '', source: '',
  note: '', originalText: '', tags: '', origin: 'manual', verified: true, checkNote: '',
})

const lineModalTitle = computed(() => {
  if (lineForm.id) return lineScope.value === 'mine' ? '编辑我的私有句' : '编辑公共句'
  return lineScope.value === 'mine' ? '新建我的私有句' : '新建公共句'
})

function openLineModal(l?: any, targetScope?: 'mine' | 'public') {
  const scope: 'mine' | 'public' = l ? (l.isPrivate ? 'mine' : 'public') : (targetScope || 'mine')
  lineScope.value = scope
  lineForm.id = l?.id ?? null
  lineForm.categoryId = l?.categoryId || (scope === 'mine' ? myFilterCat.value : filterCat.value) || categories.value[0]?.id
  lineForm.text = l?.text || ''
  lineForm.characterName = l?.characterName || ''
  lineForm.source = l?.source || ''
  lineForm.note = l?.note || ''
  lineForm.originalText = l?.originalText || ''
  lineForm.tags = l?.tags || ''
  lineForm.origin = l?.origin || 'manual'
  lineForm.verified = l ? !!l.verified : true
  lineForm.checkNote = l?.checkNote || ''
  lineModalShow.value = true
}

async function saveLine() {
  if (!lineForm.text.trim()) { message.warning('句子正文不能为空'); return }
  if (!lineForm.categoryId) { message.warning('请选择所属分类'); return }
  if (savingLine.value) return
  savingLine.value = true
  try {
    await dailyApi.saveLine({ ...lineForm, targetScope: lineScope.value })
    message.success(lineForm.id ? '句子已更新' : (lineScope.value === 'mine' ? '已添加到你的私有句库' : '已添加到公共句库'))
    lineModalShow.value = false
    await refreshLists(true)
  } catch {} finally { savingLine.value = false }
}

function removeLine(l: any) {
  dangerConfirm('OPS_DELETE', { kind: 'daily-line', id: l.id }, {
    title: l.isPrivate ? '删除我的私有句子' : '删除公共句库句子',
    onDone: async () => { await refreshLists(true) },
  })
}

async function checkOne(l: any) {
  if (checkingLineId.value) return
  const scope = l.isPrivate ? 'mine' : 'public'
  checkingLineId.value = l.id
  try {
    await dailyApi.check({ ids: [l.id], scope })
    await refreshLists(false)
    const list = scope === 'mine' ? myLinesState.value.items : linesState.value.items
    const fresh = list.find((x: any) => x.id === l.id)
    if (fresh?.verified) message.success('核对通过，已标为已核')
    else message.warning(fresh?.checkNote ? `核对存疑：${fresh.checkNote}` : '核对后仍为待核')
  } catch {} finally { checkingLineId.value = null }
}

async function checkBatch() {
  if (batchChecking.value) return
  batchChecking.value = true
  try {
    const r: any = await dailyApi.check({ limit: 5, categoryId: filterCat.value || undefined, scope: 'public' })
    message.success(`公共库核对完成：通过 ${r.ok}，存疑 ${r.suspect}${r.skipped ? `，${r.skipped} 条未返回结论仍为待核` : ''}`)
    await refreshLists(false)
  } catch {} finally { batchChecking.value = false }
}

async function markVerified(l: any, verified: boolean) {
  try {
    await dailyApi.verify({ id: l.id, verified, targetScope: l.isPrivate ? 'mine' : 'public' })
    message.success(verified ? '已人工标为已核' : '已标回待核')
    await refreshLists(false)
  } catch {}
}

function recommendLine(l: any) {
  if (l.recommendStatus === 'requested') {
    plainConfirm('撤回这次公共库推荐？', '撤回后管理员收编箱里将不再显示这句；你的私有原句完全保留。', async () => {
      await dailyApi.recommendLine(l.id, 'cancel')
      message.success('已撤回推荐')
      await refreshLists(true)
    }, '确认撤回')
    return
  }
  plainConfirm(
    '推荐这句到全站公共库？',
    '推荐后会进入管理员的「投稿收编」列表，由管理员审核是否收编。收编只会新增一条独立公共句，你的私有原句保持不变，也不会额外消耗模型调用。',
    async () => {
      await dailyApi.recommendLine(l.id, 'request')
      message.success('已推荐到公共库投稿箱，可在本卡片查看推荐状态')
      await refreshLists(false)
    },
    '确认推荐',
  )
}

function adoptInbox(l: any) {
  plainConfirm(
    '收编这句进全站公共句库？',
    `将把「${l.ownerName || '投稿用户'}」推荐的句子复制为一条独立的公共「待核」句（不直接继承个人标记的已核状态、不修改对方私有原句）。收编后可在上方公共句库点「AI 核对」转已核。`,
    async () => {
      const r: any = await dailyApi.adoptLine(l.id)
      if (r.existed) message.info(r.message)
      else message.success(r.message || '已收编进公共句库')
      await refreshLists(true)
    },
    '确认收编',
  )
}

/* ---------------- AI 补句与原文导入（目标可选：我的私有库 / 公共库） ---------------- */
const genTargetScope = ref<'mine' | 'public'>('mine')
const genForm = reactive({ categoryId: undefined as number | undefined, count: 1, theme: '' })
const genLoading = ref(false)
const genAutoCheck = ref(true)
const fbModalShow = ref(false)
const fbTarget = ref<any>(null)
const fbAdviceLoading = ref(false)
const fbSubmitting = ref(false)
const fbForm = reactive({ verdict: 'ok' as 'ok' | 'suspect', note: '' })

function openPublicFeedback(l: any) {
  fbTarget.value = l
  fbForm.verdict = (l.myFeedbackVerdict || (l.verified ? 'ok' : 'suspect')) as 'ok' | 'suspect'
  fbForm.note = l.myFeedbackNote || ''
  fbModalShow.value = true
}

async function runPanelAdvice() {
  if (!fbTarget.value || fbAdviceLoading.value) return
  fbAdviceLoading.value = true
  try {
    const r: any = await dailyApi.checkAdvice(fbTarget.value.id)
    fbForm.verdict = r.verdict === 'ok' ? 'ok' : 'suspect'
    if (r.reason) fbForm.note = r.reason
    message.info('AI 参考核对已生成（未改动公共句状态），可修改后提交为核对意见')
  } catch {} finally { fbAdviceLoading.value = false }
}

async function submitPanelFeedback() {
  if (!fbTarget.value || fbSubmitting.value) return
  if (fbForm.verdict === 'suspect' && !fbForm.note.trim()) {
    message.warning('选择「存疑有误」时请简要填写具体疑点或正确出处')
    return
  }
  fbSubmitting.value = true
  try {
    const updated: any = await dailyApi.submitFeedback(fbTarget.value.id, { verdict: fbForm.verdict, note: fbForm.note.trim() })
    fbTarget.value = updated
    await refreshLists(false)
    message.success('已提交你的核对意见')
  } catch {} finally { fbSubmitting.value = false }
}

async function checkInboxBatch() {
  if (batchChecking.value) return
  batchChecking.value = true
  try {
    const r: any = await dailyApi.check({ limit: 5, scope: 'inbox' })
    message.success(`投稿核对完成：通过 ${r.ok}，存疑 ${r.suspect}${r.skipped ? `，${r.skipped} 条未返回结论` : ''}`)
    await refreshLists(true)
  } catch {} finally { batchChecking.value = false }
}
const genCandidates = ref<any[]>([])
const adoptingGen = ref(false)

const genCatOptions = computed(() => categories.value.filter(c => c.allowGen).map(c => ({ label: c.label, value: c.id })))
const allCatOptions = computed(() => categories.value.map(c => ({ label: c.label, value: c.id })))
const genSelectedCount = computed(() => genCandidates.value.filter(c => c.checked && !c.exists && !c.adopted).length)
const existPoolLabel = computed(() => genTargetScope.value === 'mine' ? '你的可见句库（公共+你的私有）已存在' : '公共句库已存在')

async function runGenPreview() {
  if (!genForm.categoryId) { message.warning('请选择目标分类'); return }
  if (genLoading.value) return
  genLoading.value = true
  try {
    const r: any = await dailyApi.genPreview({
      categoryId: genForm.categoryId, count: genForm.count, theme: genForm.theme.trim() || undefined, targetScope: genTargetScope.value,
    })
    genCandidates.value = (r.items || []).map((it: any) => ({ ...it, checked: !it.exists, adopted: false }))
    message.success(`生成 ${r.count} 条候选（尚未入库），确认并编辑后点「采纳所选」`)
  } catch {} finally { genLoading.value = false }
}

function toggleAllGen(v: boolean) {
  genCandidates.value.forEach(c => { if (!c.exists && !c.adopted) c.checked = v })
}

async function adoptGen() {
  const chosen = genCandidates.value.filter(c => c.checked && !c.exists && !c.adopted)
  if (!chosen.length || adoptingGen.value) return
  adoptingGen.value = true
  try {
    const r: any = await dailyApi.batchAddLines({
      items: chosen.map(c => ({
        categoryId: c.categoryId || genForm.categoryId, text: c.text, characterName: c.characterName,
        source: c.source, note: c.note, originalText: c.originalText, tags: c.tags,
      })),
      origin: 'ai', verified: false, targetScope: genTargetScope.value,
    })
    chosen.forEach(c => { c.adopted = true; c.checked = false })
    await refreshLists(true)
    const toPublic = genTargetScope.value === 'public'
    const ids: number[] = (r.items || []).map((it: any) => it.id).filter(Boolean)
    if (toPublic && genAutoCheck.value && canAi.value && ids.length) {
      try {
        const cr: any = await dailyApi.check({ ids, scope: 'public' })
        message.success(`已入公共库 ${r.saved} 句并完成 AI 核对：${cr.ok} 句通过转「已核」（全站优先抽取），${cr.suspect} 句存疑保留待核`)
      } catch {
        message.warning(`已入公共句库 ${r.saved} 句（当前为待核），但 AI 核对未成功，请稍后手动点「AI 核对」`)
      }
    } else {
      const where = toPublic ? '全站公共句库待核区' : '我的私有句库'
      message.success(`已入库 ${r.saved} 句到${where}${r.duplicates ? `，跳过重复 ${r.duplicates} 句` : ''}`)
    }
  } catch {} finally { adoptingGen.value = false }
}

const parseText = ref('')
const parseCatId = ref<number | undefined>(undefined)
const parseVerified = ref(true)
const parseLoading = ref(false)
const adoptingParse = ref(false)
const parseCandidates = ref<any[]>([])
const parseSelectedCount = computed(() => parseCandidates.value.filter(c => c.checked && !c.exists && !c.adopted).length)

async function runParsePreview() {
  if (!parseText.value.trim()) { message.warning('请粘贴要拆条的原文'); return }
  if (parseLoading.value) return
  parseLoading.value = true
  try {
    const r: any = await dailyApi.parsePreview(parseText.value, parseCatId.value || undefined, genTargetScope.value)
    parseCandidates.value = (r.items || []).map((it: any) => ({ ...it, checked: !it.exists, adopted: false }))
    message.success(`解析出 ${r.count} 条候选，确认后采纳才入库`)
  } catch {} finally { parseLoading.value = false }
}

async function adoptParse() {
  const chosen = parseCandidates.value.filter(c => c.checked && !c.exists && !c.adopted)
  if (!chosen.length || adoptingParse.value) return
  adoptingParse.value = true
  try {
    const r: any = await dailyApi.batchAddLines({
      items: chosen.map(c => ({
        categoryId: c.categoryId || parseCatId.value, text: c.text, characterName: c.characterName,
        source: c.source, note: c.note, originalText: c.originalText, tags: c.tags,
      })),
      origin: 'import', verified: parseVerified.value, targetScope: genTargetScope.value,
    })
    chosen.forEach(c => { c.adopted = true; c.checked = false })
    const where = genTargetScope.value === 'mine' ? '我的私有句库' : '全站公共句库'
    message.success(`导入成功 ${r.saved} 句到${where}${r.duplicates ? `，跳过重复 ${r.duplicates} 句` : ''}`)
    await refreshLists(true)
  } catch {} finally { adoptingParse.value = false }
}

/* ---------------- 偏好与提示词 ---------------- */
const prefsForm = reactive({ genEvery: 4, commentEnabled: true, autoCheckDaily: 2, drawScope: 'mix', enabledCatIds: [] as number[] })
const savingPrefs = ref(false)
const prompts = ref<any[]>([])

async function loadPrefsAndPrompts() {
  try {
    const p: any = await dailyApi.prefs()
    prefsForm.genEvery = p.genEvery
    prefsForm.commentEnabled = p.commentEnabled
    prefsForm.autoCheckDaily = p.autoCheckDaily
    prefsForm.drawScope = p.drawScope || 'mix'
    prefsForm.enabledCatIds = Array.isArray(p.enabledCatIds) ? p.enabledCatIds : []
  } catch {}
  try { prompts.value = await dailyApi.prompts() } catch {}
}

async function savePrefs(showTip = true) {
  if (savingPrefs.value) return
  savingPrefs.value = true
  try {
    const p: any = await dailyApi.savePrefs({ ...prefsForm, enabledCatIds: prefsForm.enabledCatIds })
    prefsForm.enabledCatIds = Array.isArray(p.enabledCatIds) ? p.enabledCatIds : prefsForm.enabledCatIds
    prefsForm.drawScope = p.drawScope || prefsForm.drawScope
    if (showTip) message.success('出句偏好已保存，下次「换一句」起生效')
    emit('saved')
  } catch {} finally { savingPrefs.value = false }
}

async function refreshLists(emitSaved = true) {
  const tasks = [loadCategories(), loadMyLines(), loadLines()]
  if (canWrite.value) tasks.push(loadInbox())
  await Promise.all(tasks)
  if (emitSaved) emit('saved')
}

watch(() => props.show, (v) => {
  if (!v) return
  loadCategories().then(() => {
    if (!genForm.categoryId) genForm.categoryId = genCatOptions.value[0]?.value
    if (!parseCatId.value) parseCatId.value = categories.value[0]?.id
  })
  loadPrefsAndPrompts()
  loadMyLines()
  loadLines()
  loadInbox()
})
watch(refreshTick, () => { if (props.show) refreshLists(false) })
</script>

<template>
  <NDrawer v-model:show="visible" width="960" placement="right">
    <NDrawerContent closable>
      <template #header>
        <div>
          <div style="font-family: var(--font-serif); font-size: 18px; font-weight: 700">句库与每日一句</div>
          <div class="muted-sm" style="margin-top: 4px">个人私有句库按账号隔离，默认只有自己能抽 · 全站公共句库由内容管理员维护</div>
        </div>
      </template>

      <NTabs v-model:value="activeTab" type="line">
        <!-- 1. 我的专属句库（所有登录用户可用） -->
        <NTabPane name="mine" tab="我的专属句库">
          <NAlert type="info" :bordered="false" style="margin-bottom: 14px">
            这里是你自己的句子仓库：<strong>手动录入、AI 按主题生成、粘贴原文拆条</strong>都会写进这里，只有你本人能抽到，绝不会改动公共句库。觉得特别好的私有句可点「推荐到公共库」投稿给管理员收编。
          </NAlert>

          <div class="dl-section-head">
            <div>
              <strong>我的私有句</strong>
              <span class="muted-sm" style="margin-left: 8px">共 {{ myLinesState.totalAll }} 句 · 待核 {{ myLinesState.pendingAll }} 句</span>
            </div>
            <NSpace :size="8">
              <NButton v-if="canAi" size="small" secondary @click="genTargetScope = 'mine'; activeTab = 'studio'">AI 生成 / 原文拆条 →</NButton>
              <NButton size="small" type="primary" @click="openLineModal(undefined, 'mine')">手动添加我的句子</NButton>
            </NSpace>
          </div>

          <NCard size="small" :bordered="false" style="background: var(--paper-bg-soft); margin: 10px 0 12px">
            <div class="dl-filter-bar">
              <NSelect v-model:value="myFilterCat" clearable placeholder="全部分类" :options="categories.map(c => ({ label: c.label, value: c.id }))" style="width: 160px" size="small" />
              <NSelect v-model:value="myFilterStatus" size="small" style="width: 118px" :options="[{ label: '全部状态', value: 'all' }, { label: '已核', value: 'verified' }, { label: '待核', value: 'pending' }]" />
              <NInput v-model:value="myKeyword" size="small" clearable placeholder="搜索句子/作者/出处/标签" style="width: 220px" @keyup.enter="myPage = 1; loadMyLines()" />
              <NButton size="small" secondary @click="myPage = 1; loadMyLines()">查询</NButton>
              <span class="muted-sm" style="margin-left: auto">想只抽我的私有句？到「偏好与提示词」把抽句来源设为「只抽我的」</span>
            </div>
          </NCard>

          <div :class="{ 'dl-loading-dim': loadingMyLines }">
            <div v-if="!myLinesState.items.length && !loadingMyLines">
              <NEmpty description="你的私有句库还是空的，点上方「手动添加」或「AI 生成 / 原文拆条」马上定制第一句" size="small" />
            </div>
            <div v-for="l in myLinesState.items" :key="l.id" class="dl-line-card">
              <div class="dl-line-meta">
                <NSpace :size="6" align="center">
                  <NTag size="small" type="primary" :bordered="false">我的</NTag>
                  <NTag size="small" :type="ORIGIN_TYPES[l.origin] || 'default'" :bordered="false">{{ ORIGIN_LABELS[l.origin] || l.origin }}</NTag>
                  <NTag size="small" :type="l.verified ? 'success' : 'warning'" :bordered="false">{{ l.verified ? '已核' : '待核' }}</NTag>
                  <span class="muted-sm">{{ l.categoryLabel }}<template v-if="l.tags"> · {{ l.tags }}</template></span>
                </NSpace>
                <NSpace :size="4" align="center">
                  <NTag v-if="l.recommendStatus === 'requested'" size="tiny" type="warning" :bordered="false">已推荐待收编</NTag>
                  <NTag v-else-if="l.recommendStatus === 'adopted'" size="tiny" type="success" :bordered="false">已收编进公共库</NTag>
                  <NButton v-if="canAi" size="tiny" text type="info" :loading="checkingLineId === l.id" @click="checkOne(l)">{{ l.verified ? '复核' : 'AI 核对' }}</NButton>
                  <NButton v-if="!l.verified" size="tiny" text type="success" @click="markVerified(l, true)">标为已核</NButton>
                  <NButton v-else size="tiny" text @click="markVerified(l, false)">标待核</NButton>
                  <NButton v-if="l.recommendStatus !== 'adopted'" size="tiny" text type="primary" @click="recommendLine(l)">
                    {{ l.recommendStatus === 'requested' ? '撤回推荐' : '推荐到公共库' }}
                  </NButton>
                  <NButton size="tiny" secondary @click="openLineModal(l)">编辑</NButton>
                  <NButton size="tiny" type="error" quaternary @click="removeLine(l)">删除</NButton>
                </NSpace>
              </div>
              <div class="dl-line-text">{{ l.text }}</div>
              <div class="muted-sm" style="margin-top: 4px">
                <span v-if="l.characterName || l.source">—— {{ [l.characterName, l.source].filter(Boolean).join(' · ') }}</span>
              </div>
              <div v-if="l.originalText" class="muted-sm" style="margin-top: 4px; font-style: italic">原文：{{ l.originalText }}</div>
              <div v-if="l.note" class="muted-sm" style="margin-top: 4px">背景：{{ l.note }}</div>
              <div v-if="!l.verified && l.checkNote" style="margin-top: 4px; font-size: 12px; color: var(--st-part-text)">疑点：{{ l.checkNote }}</div>
            </div>
          </div>

          <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 12px">
            <span class="muted-sm">当前筛选共 {{ myLinesState.total }} 条</span>
            <NPagination :page="myPage" :page-size="myPageSize" :item-count="myLinesState.total" @update:page="(p: number) => { myPage = p; loadMyLines() }" />
          </div>
        </NTabPane>

        <!-- 2. AI 生成与导入（有 ai:use 即可用，目标默认我的私有库） -->
        <NTabPane v-if="canAi" name="studio" tab="AI 生成与导入">
          <NCard size="small" :bordered="false" style="background: var(--paper-bg-soft); margin-bottom: 14px">
            <div style="display:flex; justify-content:space-between; align-items:center; gap:12px; flex-wrap:wrap">
              <NSpace align="center" :size="10">
                <span style="font-weight: 600; font-size: 13px">本次生成 / 导入写入：</span>
                <NRadioGroup v-model:value="genTargetScope" size="small" type="button">
                  <NRadioButton value="mine">我的私有句库（仅自己可见）</NRadioButton>
                  <NRadioButton v-if="canWrite" value="public">全站公共句库</NRadioButton>
                </NRadioGroup>
              </NSpace>
              <span class="muted-sm">{{ genTargetScope === 'mine' ? '产物只进你的私有句库（AI 句默认待核，可自行 AI 核对）；觉得好再点「推荐到公共库」投稿，管理员收编。' : '无需先放个人句库：预览勾选后直接写入公共库，可先 AI 核对转「已核」再供全站抽取。' }}</span>
            </div>
          </NCard>

          <NGrid cols="1 l:2" x-gap="16" y-gap="16" responsive="screen">
            <NGridItem>
              <NCard size="small" title="AI 生成候选（先预览，采纳才入库）">
                <NForm label-placement="top" size="small">
                  <NFormItem label="目标分类（仅限开启「允许 AI 补句」）">
                    <NSelect v-model:value="genForm.categoryId" :options="genCatOptions" placeholder="选择目标分类" />
                  </NFormItem>
                  <NFormItem label="本次生成条数（1–3，与提示词约定一致）">
                    <NInputNumber v-model:value="genForm.count" :min="1" :max="3" style="width: 100%" />
                  </NFormItem>
                  <NFormItem label="我的主题与偏好要求（可选，原样作为「本次补充要求」传给模型）">
                    <NInput v-model:value="genForm.theme" placeholder="例如：想要考研坚持/自律主题的句子；或指定喜欢的人物、游戏角色风格" />
                  </NFormItem>
                </NForm>
                <NButton type="primary" block :loading="genLoading" :disabled="genLoading" @click="runGenPreview">生成候选预览（不落库）</NButton>
                <div v-if="genTargetScope === 'public' && canAi" style="margin-top:10px; display:flex; align-items:center; gap:8px">
                  <NSwitch v-model:value="genAutoCheck" size="small" />
                  <span class="muted-sm">采纳进公共库后立即 AI 核对，通过者自动转为「已核」（存疑者留待核区并附疑点）</span>
                </div>

                <div v-if="genCandidates.length" style="margin-top: 14px">
                  <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
                    <NSpace :size="10"><NCheckbox @update:value="toggleAllGen">全选未入库</NCheckbox><span class="muted-sm">已选 {{ genSelectedCount }} 条</span></NSpace>
                    <NButton size="small" type="success" :disabled="!genSelectedCount" :loading="adoptingGen" @click="adoptGen">
                      采纳到{{ genTargetScope === 'mine' ? '我的句库' : '公共库' }}{{ genTargetScope === 'public' && genAutoCheck && canAi ? '并 AI 核对' : '（标待核）' }}
                    </NButton>
                  </div>
                  <div v-for="(c, i) in genCandidates" :key="i" class="dl-cand-card" :class="{ 'dl-cand-done': c.adopted || c.exists }">
                    <div style="display:flex; justify-content:space-between; gap:8px; align-items:center">
                      <NCheckbox v-model:checked="c.checked" :disabled="c.exists || c.adopted">
                        <span class="muted-sm">{{ c.adopted ? '已采纳入库' : (c.exists ? existPoolLabel + '，已跳过' : '待采纳（可编辑下方文本）') }}</span>
                      </NCheckbox>
                    </div>
                    <NInput v-model:value="c.text" type="textarea" size="small" :autosize="{ minRows: 2, maxRows: 4 }" style="margin-top: 6px" :disabled="c.adopted" />
                    <NSpace style="margin-top: 6px" :size="6">
                      <NInput v-model:value="c.characterName" size="tiny" placeholder="角色/作者" style="width: 110px" :disabled="c.adopted" />
                      <NInput v-model:value="c.source" size="tiny" placeholder="作品/语音出处" style="width: 200px" :disabled="c.adopted" />
                    </NSpace>
                    <NInput v-model:value="c.note" size="tiny" placeholder="背景（可空）" style="margin-top: 6px" :disabled="c.adopted" />
                  </div>
                </div>
              </NCard>
            </NGridItem>

            <NGridItem>
              <NCard size="small" title="原文拆条导入（可导入你喜欢的语录或台词）">
                <NForm label-placement="top" size="small">
                  <NFormItem label="归入分类">
                    <NSelect v-model:value="parseCatId" :options="allCatOptions" placeholder="选择分类" />
                  </NFormItem>
                  <NFormItem label="原文文本（AI 提示词从提示词治理 daily_parse 读取）">
                    <NInput v-model:value="parseText" type="textarea" :autosize="{ minRows: 6, maxRows: 10 }" placeholder="粘贴书籍段落、台词清单或摘抄；AI 失败会直接报错，不再静默按标点乱拆" />
                  </NFormItem>
                </NForm>
                <div style="display:flex; align-items:center; justify-content:space-between; gap:10px">
                  <span class="muted-sm">导入后标为已核 <NSwitch v-model:value="parseVerified" size="small" /></span>
                  <NButton type="primary" :loading="parseLoading" :disabled="parseLoading" @click="runParsePreview">AI 解析预览（不落库）</NButton>
                </div>

                <div v-if="parseCandidates.length" style="margin-top: 14px">
                  <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
                    <span class="muted-sm">已选 {{ parseSelectedCount }} 条</span>
                    <NButton size="small" type="success" :disabled="!parseSelectedCount" :loading="adoptingParse" @click="adoptParse">
                      采纳到{{ genTargetScope === 'mine' ? '我的句库' : '公共库' }}
                    </NButton>
                  </div>
                  <div v-for="(c, i) in parseCandidates" :key="i" class="dl-cand-card" :class="{ 'dl-cand-done': c.adopted || c.exists }">
                    <NCheckbox v-model:checked="c.checked" :disabled="c.exists || c.adopted">
                      <span class="muted-sm">{{ c.adopted ? '已导入' : (c.exists ? existPoolLabel + '，跳过' : '待导入') }}</span>
                    </NCheckbox>
                    <NInput v-model:value="c.text" type="textarea" size="small" :autosize="{ minRows: 2, maxRows: 3 }" style="margin-top: 6px" :disabled="c.adopted" />
                    <NSpace style="margin-top: 6px" :size="6">
                      <NInput v-model:value="c.characterName" size="tiny" placeholder="人物/作者" style="width: 110px" :disabled="c.adopted" />
                      <NInput v-model:value="c.source" size="tiny" placeholder="出处" style="width: 200px" :disabled="c.adopted" />
                    </NSpace>
                  </div>
                </div>
              </NCard>
            </NGridItem>
          </NGrid>
        </NTabPane>

        <!-- 3. 公共句库（分类个人勾选 + 公共库浏览/管理员维护） -->
        <NTabPane name="library" tab="公共句库">
          <div class="dl-section-head">
            <div>
              <span style="font-weight: 600">分类与我的抽句勾选</span>
              <span class="muted-sm" style="margin-left: 8px">「我抽这一类」只影响你自己的换一句范围；「全站启用 / AI 补句」为全站配置{{ canWrite ? '' : '（仅管理员可改）' }}</span>
            </div>
            <NButton v-if="canWrite" size="small" type="primary" secondary :loading="loadingCats" @click="openCatModal()">新建公共分类</NButton>
          </div>

          <div class="dl-cat-list">
            <div v-for="c in categories" :key="c.id" class="dl-cat-card">
              <div class="dl-cat-top">
                <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap">
                  <strong>{{ c.label }}</strong>
                  <NTag v-if="!c.enabled" size="small" type="default" :bordered="false">全站已停用</NTag>
                  <span class="muted-sm">公共 {{ c.lineCount }} 句 · 我的私有 {{ c.myCount }} 句</span>
                </div>
                <NSpace :size="12" align="center">
                  <NTooltip placement="top">
                    <template #trigger>
                      <span class="muted-sm" style="color: var(--brand); font-weight: 600">我抽这一类 <NSwitch size="small" :value="personalCatChecked(c.id)" :disabled="!c.enabled || togglingPersonalCat" @update:value="(v: boolean) => togglePersonalCat(c, v)" /></span>
                    </template>
                    只影响你自己的抽取范围，不影响其他用户
                  </NTooltip>
                  <template v-if="canWrite">
                    <span class="muted-sm">全站启用 <NSwitch size="small" :value="c.enabled" @update:value="(v: boolean) => quickToggleCat(c, 'enabled', v)" /></span>
                    <NTooltip :disabled="c.code !== 'real'" placement="top">
                      <template #trigger>
                        <span class="muted-sm">允许 AI 补句 <NSwitch size="small" :value="c.allowGen" :disabled="c.code === 'real'" @update:value="(v: boolean) => quickToggleCat(c, 'allowGen', v)" /></span>
                      </template>
                      内置保护：真实语录不参与 AI 生成
                    </NTooltip>
                  </template>
                </NSpace>
              </div>
              <div v-if="c.descr" class="muted-sm" style="margin-top: 6px">{{ c.descr }}</div>
              <div class="dl-cat-bottom">
                <div class="muted-sm">
                  <template v-if="canWrite">{{ c.canDelete ? '当前为全空分类（无公共句及任何用户私有句），可删除并可撤回' : c.deleteReason }}</template>
                  <template v-else>个人抽句勾选按你的账号保存，点右上角开关即可</template>
                </div>
                <NSpace v-if="canWrite" :size="6">
                  <NButton size="tiny" secondary @click="openCatModal(c)">编辑</NButton>
                  <NButton size="tiny" type="error" quaternary :disabled="!c.canDelete" @click="removeCategory(c)">删除</NButton>
                </NSpace>
              </div>
            </div>
          </div>

          <div class="dl-section-head" style="margin-top: 18px">
            <div>
              <span style="font-weight: 600">全站公共句库句子</span>
              <span class="muted-sm" style="margin-left: 8px">大家共享的句库，抽句优先抽取「已核」句；所有人都能参与核对提交意见，写入与已核裁决由内容管理员负责</span>
            </div>
            <NSpace v-if="canWrite" :size="6">
              <NButton v-if="canAi" size="small" secondary :loading="batchChecking" @click="checkBatch">批量 AI 核对公共库</NButton>
              <NButton size="small" type="primary" @click="openLineModal(undefined, 'public')">新建公共句</NButton>
            </NSpace>
          </div>

          <NCard size="small" :bordered="false" style="background: var(--paper-bg-soft); margin-top: 8px">
            <div class="dl-filter-bar">
              <NSelect v-model:value="filterCat" clearable placeholder="全部分类" :options="categories.map(c => ({ label: c.label, value: c.id }))" style="width: 160px" size="small" />
              <NSelect v-model:value="filterStatus" size="small" style="width: 118px" :options="[{ label: '全部状态', value: 'all' }, { label: '已核', value: 'verified' }, { label: '待核', value: 'pending' }]" />
              <NSelect v-model:value="filterOrigin" size="small" style="width: 132px" :options="[{ label: '全部来源', value: 'all' }, ...Object.entries(ORIGIN_LABELS).map(([value, label]) => ({ label, value }))]" />
              <NInput v-model:value="keyword" size="small" clearable placeholder="搜索句子/角色/出处/标签" style="width: 210px" @keyup.enter="searchLines" @clear="searchLines" />
              <NButton size="small" secondary @click="searchLines">查询</NButton>
            </div>
          </NCard>

          <div style="margin-top: 12px" :class="{ 'dl-loading-dim': loadingLines }">
            <div v-if="!linesState.items.length && !loadingLines"><NEmpty description="公共句库中没有符合条件的句子" size="small" /></div>
            <div v-for="l in linesState.items" :key="l.id" class="dl-line-card">
              <div class="dl-line-meta">
                <NSpace :size="6" align="center">
                  <NTag size="small" :type="ORIGIN_TYPES[l.origin] || 'default'" :bordered="false">{{ ORIGIN_LABELS[l.origin] || l.origin }}</NTag>
                  <NTag size="small" :type="l.verified ? 'success' : 'warning'" :bordered="false">{{ l.verified ? '已核' : '待核' }}</NTag>
                  <span class="muted-sm">{{ l.categoryLabel }}<template v-if="l.tags"> · {{ l.tags }}</template></span>
                  <NTag v-if="l.feedbackOk" size="tiny" type="success" :bordered="false">{{ l.feedbackOk }} 人确认无误</NTag>
                  <NTag v-if="l.feedbackSuspect" size="tiny" type="warning" :bordered="false">{{ l.feedbackSuspect }} 人反馈疑点</NTag>
                </NSpace>
                <NSpace v-if="canWrite" :size="4">
                  <NButton v-if="canAi" size="tiny" text type="info" :loading="checkingLineId === l.id" @click="checkOne(l)">{{ l.verified ? '复核' : 'AI 核对' }}</NButton>
                  <NButton v-if="!l.verified" size="tiny" text type="success" @click="markVerified(l, true)">标为已核</NButton>
                  <NButton v-else size="tiny" text @click="markVerified(l, false)">标待核</NButton>
                  <NButton size="tiny" secondary @click="openLineModal(l)">编辑</NButton>
                  <NButton size="tiny" type="error" quaternary @click="removeLine(l)">删除</NButton>
                  <NButton v-if="l.feedbackOk || l.feedbackSuspect" size="tiny" text type="primary" @click="openPublicFeedback(l)">看反馈</NButton>
                </NSpace>
                <NSpace v-else :size="6">
                  <NButton size="tiny" secondary @click="openPublicFeedback(l)">{{ l.myFeedbackVerdict ? '我的核对意见' : '核对 / 反馈' }}</NButton>
                </NSpace>
              </div>
              <div class="dl-line-text">{{ l.text }}</div>
              <div class="muted-sm" style="margin-top: 4px">
                <span v-if="l.characterName || l.source">—— {{ [l.characterName, l.source].filter(Boolean).join(' · ') }}</span>
              </div>
              <div v-if="l.originalText" class="muted-sm" style="margin-top: 4px; font-style: italic">原文：{{ l.originalText }}</div>
              <div v-if="l.note" class="muted-sm" style="margin-top: 4px">背景：{{ l.note }}</div>
              <div v-if="!l.verified && l.checkNote" style="margin-top: 4px; font-size: 12px; color: var(--st-part-text)">疑点：{{ l.checkNote }}</div>
            </div>
          </div>

          <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 12px; flex-wrap: wrap; gap: 8px">
            <span class="muted-sm">当前筛选共 {{ linesState.total }} 条（公共库 {{ linesState.totalAll }} 句 · 待核 {{ linesState.pendingAll }} 句）</span>
            <NPagination :page="page" :page-size="pageSize" :item-count="linesState.total" @update:page="(p: number) => { page = p; loadLines() }" />
          </div>
        </NTabPane>

        <!-- 4. 投稿收编（仅 content:write） -->
        <NTabPane v-if="canWrite" name="inbox" tab="投稿收编">
          <NAlert type="info" :bordered="false" style="margin-bottom: 12px">
            这里只显示用户主动「推荐到公共库」的私有句，其他未公开的个人私有句对管理员也不可见。收编会复制为一条独立的公共「待核」句（不改动对方私有原句），经 AI 核对或人工核对转为已核后优先被全站抽取。
          </NAlert>
          <NSpace v-if="canAi && inboxState.items.length" style="margin-bottom: 12px">
            <NButton size="small" secondary :loading="batchChecking" @click="checkInboxBatch">AI 核对投稿（每批最多 5 条待核）</NButton>
          </NSpace>
          <div :class="{ 'dl-loading-dim': loadingInbox }">
            <div v-if="!inboxState.items.length && !loadingInbox">
              <NEmpty description="暂时没有待收编的用户投稿" size="small" />
            </div>
            <div v-for="l in inboxState.items" :key="l.id" class="dl-line-card">
              <div class="dl-line-meta">
                <NSpace :size="6" align="center">
                  <NTag size="small" type="warning" :bordered="false">投稿待收编</NTag>
                  <NTag size="small" type="info" :bordered="false">投稿人：{{ l.ownerName || '已注销用户' }}</NTag>
                  <NTag size="small" :type="l.verified ? 'success' : 'warning'" :bordered="false">{{ l.verified ? '已核' : '待核' }}</NTag>
                  <span class="muted-sm">{{ l.categoryLabel }} · 推荐于 {{ l.recommendedAt }}</span>
                </NSpace>
                <NButton size="tiny" type="primary" @click="adoptInbox(l)">收编进公共句库</NButton>
              </div>
              <div class="dl-line-text">{{ l.text }}</div>
              <div class="muted-sm" style="margin-top: 4px">
                <span v-if="l.characterName || l.source">—— {{ [l.characterName, l.source].filter(Boolean).join(' · ') }}</span>
              </div>
              <div v-if="l.note" class="muted-sm" style="margin-top: 4px">背景：{{ l.note }}</div>
            </div>
          </div>
          <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 12px">
            <span class="muted-sm">共 {{ inboxState.total }} 条待收编投稿</span>
            <NPagination :page="inboxPage" :page-size="10" :item-count="inboxState.total" @update:page="(p: number) => { inboxPage = p; loadInbox() }" />
          </div>
        </NTabPane>

        <!-- 5. 偏好与提示词 -->
        <NTabPane name="prefs" tab="偏好与提示词">
          <NCard size="small" title="我的出句偏好（按当前账号隔离保存）">
            <NForm label-placement="top" size="small">
              <NFormItem label="抽句来源（决定换一句从哪里抽）">
                <NRadioGroup v-model:value="prefsForm.drawScope">
                  <NRadioButton value="mix">公共句库 + 我的私有句（混合）</NRadioButton>
                  <NRadioButton value="mine">只抽我的私有句</NRadioButton>
                  <NRadioButton value="public">只抽公共句库</NRadioButton>
                </NRadioGroup>
              </NFormItem>
              <NFormItem label="个人想抽取的分类（只影响你自己的抽句范围，不影响全站启用状态）">
                <NCheckboxGroup v-model:value="prefsForm.enabledCatIds" class="dl-cat-checks">
                  <NCheckbox v-for="c in categories.filter(x => x.enabled)" :key="c.id" :value="c.id">{{ c.label }}</NCheckbox>
                </NCheckboxGroup>
              </NFormItem>
              <NFormItem label="换一句每 N 次触发一次 AI 现写并写入「我的私有句库」（0 = 关闭自动 AI 出句）">
                <NInputNumber v-model:value="prefsForm.genEvery" :min="0" :max="20" style="width: 200px" />
              </NFormItem>
              <div class="muted-sm" style="margin: -8px 0 14px">所有拥有 AI 使用权限（ai:use）的账号都可开启；自动写句只进你的私有句库并标待核，不会污染公共句库。</div>
              <NFormItem label="每次出句生成 AI 短评（取提示词 daily_comment，结果缓存当次记录）">
                <NSwitch v-model:value="prefsForm.commentEnabled" />
              </NFormItem>
              <NFormItem label="每日首次出句后台自动核对「我的私有句库」待核句数量（0 = 关闭，单批最多 10 条）">
                <NInputNumber v-model:value="prefsForm.autoCheckDaily" :min="0" :max="10" style="width: 200px" />
              </NFormItem>
              <NButton type="primary" size="small" :loading="savingPrefs" @click="savePrefs(true)">保存我的偏好</NButton>
            </NForm>
          </NCard>

          <div style="display:flex; justify-content:space-between; align-items:center; margin: 18px 0 10px">
            <div>
              <strong>本功能提示词（当前对我实际生效的模板）</strong>
              <div class="muted-sm">展示全局模板叠加你个人偏好或私有副本后的实际来源；全局模板由管理员维护，个人定制只影响你自己的每日一句。</div>
            </div>
            <NButton v-if="(auth.user?.permissions || []).includes('system:admin')" size="small" type="primary" quaternary @click="visible = false; router.push({ path: '/ai/prompts', query: { slot: prompts[0]?.slotKey || 'daily_generate' } })">去提示词治理 →</NButton>
            <NButton v-else size="small" type="primary" secondary @click="visible = false; router.push({ path: '/my/prompts', query: { slot: prompts[0]?.slotKey || 'daily_generate' } })">定制我的提示词 →</NButton>
          </div>
          <NCard v-for="p in prompts" :key="p.slotKey" size="small" :title="p.title + '（' + p.slotKey + '）'" style="margin-bottom: 10px">
            <template #header-extra>
              <div style="display:flex; gap:10px">
                <NButton v-if="(auth.user?.permissions || []).includes('system:admin')" size="tiny" text type="primary" @click="visible = false; router.push({ path: '/ai/prompts', query: { slot: p.slotKey } })">编辑全局模板 →</NButton>
                <NButton size="tiny" text type="primary" @click="visible = false; router.push({ path: '/my/prompts', query: { slot: p.slotKey } })">我的个人定制 →</NButton>
              </div>
            </template>
            <div class="muted-sm" style="margin-bottom: 4px">System 提示词（来源：{{ p.sourceLabel || '全局当前生效版' }}）</div>
            <pre class="dl-prompt-pre">{{ p.content }}</pre>
            <template v-if="p.userTemplate">
              <div class="muted-sm" style="margin: 8px 0 4px">User 消息模板</div>
              <pre class="dl-prompt-pre">{{ p.userTemplate }}</pre>
            </template>
            <template v-if="p.extraInstruction">
              <div class="muted-sm" style="margin: 8px 0 4px">我的个人偏好追加</div>
              <pre class="dl-prompt-pre">{{ p.extraInstruction }}</pre>
            </template>
            <div v-if="p.protocolFragmentTitle" class="muted-sm" style="margin-top: 8px">协议保护：运行时自动附带「{{ p.protocolFragmentTitle }}」，个人风格设置不会破坏判分/解析格式。</div>
            <div class="muted-sm" style="margin-top: 8px"><b>拼装说明：</b>{{ p.assemblyDesc || '按模板变量渲染' }}<template v-if="p.userSpec">；{{ p.userSpec }}</template></div>
          </NCard>
        </NTabPane>
      </NTabs>

      <!-- 分类编辑弹窗 -->
      <NModal v-model:show="catModalShow" preset="card" :title="catForm.id ? '编辑分类' : '新建分类'" style="width: min(520px, 94vw)">
        <NForm label-placement="top">
          <NFormItem label="分类名称"><NInput v-model:value="catForm.label" placeholder="例如：英雄联盟 / 鲁迅杂文" /></NFormItem>
          <NFormItem label="分类说明（作为 user 消息「分类说明」传给生成模型）"><NInput v-model:value="catForm.descr" type="textarea" :autosize="{ minRows: 2, maxRows: 4 }" /></NFormItem>
          <NSpace size="large" style="margin-bottom: 12px">
            <span>全站启用 <NSwitch v-model:value="catForm.enabled" /></span>
            <span>允许 AI 补句 <NSwitch v-model:value="catForm.allowGen" :disabled="catForm.code === 'real'" /></span>
          </NSpace>
          <div v-if="catForm.code === 'real'" class="muted-sm" style="margin-bottom: 8px">内置「真实语录」分类已锁定不允许 AI 补句，以保证原句真实性；AI 生成的新分类请保持「允许 AI 补句」开启。</div>
          <NFormItem label="排序号（小在前）"><NInputNumber v-model:value="catForm.sortOrder" :min="1" style="width: 160px" /></NFormItem>
        </NForm>
        <template #footer>
          <div style="display:flex; justify-content:flex-end; gap:8px">
            <NButton @click="catModalShow = false">取消</NButton>
            <NButton type="primary" :loading="savingCat" :disabled="savingCat" @click="saveCat">保存</NButton>
          </div>
        </template>
      </NModal>

      <!-- 句子编辑弹窗 -->
      <NModal v-model:show="lineModalShow" preset="card" :title="lineModalTitle" style="width: min(620px, 95vw)">
        <NAlert v-if="lineScope === 'mine'" type="success" :bordered="false" size="small" style="margin-bottom: 12px">
          这句属于「我的私有句库」，只有你自己能看到和抽取。
        </NAlert>
        <NForm label-placement="top" size="small">
          <NFormItem label="所属分类"><NSelect v-model:value="lineForm.categoryId" :options="allCatOptions" /></NFormItem>
          <NFormItem label="句子正文"><NInput v-model:value="lineForm.text" type="textarea" :autosize="{ minRows: 3, maxRows: 6 }" /></NFormItem>
          <NGrid cols="2" x-gap="12">
            <NGridItem><NFormItem label="角色 / 作者"><NInput v-model:value="lineForm.characterName" /></NFormItem></NGridItem>
            <NGridItem><NFormItem label="出处"><NInput v-model:value="lineForm.source" /></NFormItem></NGridItem>
          </NGrid>
          <NFormItem label="外文/古籍原文（可选，在首页「展开原文与背景」展示）"><NInput v-model:value="lineForm.originalText" type="textarea" :autosize="{ minRows: 2, maxRows: 3 }" /></NFormItem>
          <NFormItem label="标签（顿号分隔）"><NInput v-model:value="lineForm.tags" placeholder="如：坚持、积累" /></NFormItem>
          <NFormItem label="背景解读（可选）"><NInput v-model:value="lineForm.note" type="textarea" :autosize="{ minRows: 2, maxRows: 3 }" /></NFormItem>
          <span>已核对 <NSwitch v-model:value="lineForm.verified" /></span>
        </NForm>
        <template #footer>
          <div style="display:flex; justify-content:flex-end; gap:8px">
            <NButton @click="lineModalShow = false">取消</NButton>
            <NButton type="primary" :loading="savingLine" :disabled="savingLine" @click="saveLine">保存</NButton>
          </div>
        </template>
      </NModal>
    </NDrawerContent>
  
  <NModal v-model:show="fbModalShow" preset="card" title="公共句核对与意见反馈" style="width: min(520px, 94vw)" :bordered="false">
    <template v-if="fbTarget">
      <blockquote style="margin:0 0 6px; font-size:15px; line-height:1.7">{{ fbTarget.text }}</blockquote>
      <div class="muted-sm" style="margin-bottom:10px">{{ [fbTarget.characterName, fbTarget.source].filter(Boolean).join(' · ') || '未注明角色/出处' }}</div>
      <NAlert type="info" :bordered="false" size="small" style="margin-bottom:12px">
        你提交的是核对意见（同一账号对同一句只保留最新一条），不会直接改动公共「已核」状态；管理员会根据大家反馈与 AI 核对结果统一处理。
      </NAlert>
      <div v-if="canAi" style="margin-bottom:12px">
        <NButton size="small" secondary :loading="fbAdviceLoading" @click="runPanelAdvice">AI 帮我核对（参考结论自动填入）</NButton>
      </div>
      <NRadioGroup v-model:value="fbForm.verdict" size="small" style="margin-bottom:10px">
        <NRadioButton value="ok">确认无误</NRadioButton>
        <NRadioButton value="suspect">存疑 / 有误</NRadioButton>
      </NRadioGroup>
      <NInput
        v-model:value="fbForm.note" type="textarea" :autosize="{ minRows: 3, maxRows: 5 }"
        :placeholder="fbForm.verdict === 'suspect' ? '请写明疑点或正确出处（必填）' : '核对依据（可选）'"
      />
      <div v-if="fbTarget.feedbacks?.length" style="margin-top:12px; border-top:1px solid var(--border-soft); padding-top:8px; max-height:200px; overflow:auto">
        <div class="muted-sm" style="margin-bottom:6px">最近的公开核对意见</div>
        <div v-for="(fb, idx) in fbTarget.feedbacks" :key="idx" style="font-size:12px; margin-bottom:6px; line-height:1.5">
          <NTag size="tiny" :type="fb.verdict === 'ok' ? 'success' : 'warning'" :bordered="false">{{ fb.verdict === 'ok' ? '无误' : '存疑' }}</NTag>
          <span style="margin: 0 6px">{{ fb.userName }}</span>
          <span>{{ fb.note || '（未附说明）' }}</span>
          <span class="muted-sm" style="margin-left:6px">{{ fb.time }}</span>
        </div>
      </div>
    </template>
    <template #footer>
      <div style="display:flex; justify-content:flex-end; gap:8px">
        <NButton size="small" @click="fbModalShow = false">关闭</NButton>
        <NButton size="small" type="primary" :loading="fbSubmitting" @click="submitPanelFeedback">提交核对意见</NButton>
      </div>
    </template>
  </NModal>
</NDrawer>
</template>

<style scoped>
.dl-section-head { display: flex; justify-content: space-between; align-items: center; gap: 10px; margin-bottom: 10px; flex-wrap: wrap; }
.dl-cat-list { display: grid; grid-template-columns: repeat(auto-fill, minmax(410px, 1fr)); gap: 10px; }
.dl-cat-card { padding: 12px 14px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-card); }
.dl-cat-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
.dl-cat-bottom { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-top: 8px; flex-wrap: wrap; }
.dl-filter-bar { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.dl-cat-checks { display: grid; grid-template-columns: repeat(auto-fill, minmax(150px, 1fr)); gap: 6px 12px; }
.dl-line-card { padding: 12px 14px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-card); margin-bottom: 8px; }
.dl-line-meta { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 6px; }
.dl-line-text { font-family: var(--font-serif); font-size: 16px; line-height: 1.65; color: var(--ink-primary); }
.dl-cand-card { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 8px; margin-bottom: 8px; background: var(--paper-card); }
.dl-cand-done { opacity: .68; }
.dl-prompt-pre { margin: 0; white-space: pre-wrap; word-break: break-word; font-family: inherit; font-size: 13px; line-height: 1.7; color: var(--ink-secondary); }
.dl-loading-dim { opacity: .6; transition: opacity .15s; }
</style>
