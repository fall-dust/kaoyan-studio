<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import {
  NDrawer, NDrawerContent, NTabs, NTabPane, NCard, NButton, NInput, NInputNumber, NSelect, NSwitch,
  NSpace, NTag, NTooltip, NModal, NForm, NFormItem, NGrid, NGridItem, NCheckbox, NCheckboxGroup, NPagination, NEmpty,
  NRadioGroup, NRadioButton, NAlert, NColorPicker, NProgress, NSpin, useMessage,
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

/* ==================== 我的分类（个人命名空间，按 category_code 关联，与我的科目/标签同范式） ==================== */
const categories = ref<any[]>([])
const loadingCats = ref(false)
const togglingCatId = ref<number | null>(null)
const syncingCats = ref(false)
const publicCatTags = ref<any[]>([])
const catModalShow = ref(false)
const savingCat = ref(false)
const catForm = reactive({
  id: null as number | null, code: '', label: '', descr: '', color: '#224D48',
  enabled: true, allowGen: true, sortOrder: 100,
})

const myCatOptions = computed(() => categories.value.map(c => ({ label: c.label, value: c.code })))
const genCatOptions = computed(() => categories.value.filter(c => c.allowGen).map(c => ({ label: c.label, value: c.code })))
const pubFilterCatOptions = computed(() => {
  const opts = categories.value.map(c => ({ label: c.label, value: c.code }))
  for (const t of publicCatTags.value) {
    if (t.inMyCats || opts.some(o => o.value === t.code)) continue
    opts.push({ label: `${t.label || t.code}（公共分类）`, value: t.code })
  }
  return opts
})
const lineCatOptions = computed(() => {
  const opts = [...myCatOptions.value]
  const cur = lineForm.categoryCode
  if (cur && !opts.some(o => o.value === cur)) {
    opts.unshift({ label: `${lineForm.categoryLabel || cur}（当前分类）`, value: cur })
  }
  return opts
})

async function loadCategories() {
  loadingCats.value = true
  try {
    categories.value = await dailyApi.categories()
    prefsCatIds.value = categories.value.filter(c => c.enabled).map(c => c.id)
    if (!genForm.categoryCode || !genCatOptions.value.some(o => o.value === genForm.categoryCode)) {
      genForm.categoryCode = genCatOptions.value[0]?.value
    }
    if (!parseCatCode.value || !categories.value.some(c => c.code === parseCatCode.value)) {
      parseCatCode.value = categories.value[0]?.code
    }
  } catch {} finally { loadingCats.value = false }
}

async function loadPublicCatTags() {
  try { publicCatTags.value = await dailyApi.publicCatTags() } catch {}
}

function openCatModal(c?: any) {
  catForm.id = c?.id ?? null
  catForm.code = c?.code || ''
  catForm.label = c?.label || ''
  catForm.descr = c?.descr || ''
  catForm.color = c?.color || '#224D48'
  catForm.enabled = c ? !!c.enabled : true
  catForm.allowGen = c ? !!c.allowGen : true
  catForm.sortOrder = c?.sortOrder ?? (categories.value.length ? Math.max(...categories.value.map(x => Number(x.sortOrder) || 0)) + 10 : 10)
  catModalShow.value = true
}

async function saveCat() {
  if (!catForm.label.trim()) { message.warning('请填写分类名称'); return }
  if (savingCat.value) return
  savingCat.value = true
  try {
    const wasNew = !catForm.id
    await dailyApi.saveCategory({
      id: catForm.id ?? undefined, label: catForm.label.trim(), descr: catForm.descr,
      color: catForm.color, enabled: catForm.enabled, allowGen: catForm.allowGen, sortOrder: catForm.sortOrder,
    })
    message.success(wasNew ? '我的分类已创建（已默认开启「我抽这一类」）' : '分类已更新')
    catModalShow.value = false
    await refreshLists(true)
  } catch {} finally { savingCat.value = false }
}

async function quickToggleCat(c: any, field: 'enabled' | 'allowGen', v: boolean) {
  if (togglingCatId.value) return
  const old = c[field]
  c[field] = v
  togglingCatId.value = c.id
  try {
    await dailyApi.saveCategory({
      id: c.id, label: c.label, descr: c.descr, color: c.color,
      enabled: field === 'enabled' ? v : c.enabled,
      allowGen: field === 'allowGen' ? v : c.allowGen,
      sortOrder: c.sortOrder,
    })
    if (field === 'enabled') prefsCatIds.value = categories.value.filter(x => x.enabled).map(x => x.id)
    emit('saved')
  } catch { c[field] = old } finally { togglingCatId.value = null }
}

function removeCategory(c: any) {
  if (!c.canDelete) { message.warning(c.deleteReason); return }
  dangerConfirm('OPS_DELETE', { kind: 'daily-category', id: c.id }, {
    title: '删除我的分类',
    onDone: async () => {
      if (myFilterCat.value === c.code) myFilterCat.value = null
      await refreshLists(true)
    },
  })
}

async function syncPublicCatsToMine() {
  if (syncingCats.value) return
  syncingCats.value = true
  try {
    const r: any = await dailyApi.syncPublicCategories()
    await Promise.all([loadCategories(), loadPublicCatTags()])
    emit('saved')
    if (Number(r.created || 0) === 0) message.info('公共句库中的分类已全部在你的「我的分类」里（或同名已复用），无需新建')
    else message.success(`已同步 ${r.created} 个公共分类到你的「我的分类」并默认开启抽取（同名分类已自动复用）`)
  } catch {} finally { syncingCats.value = false }
}

function focusMyCatFilter(code: string) {
  myFilterCat.value = myFilterCat.value === code ? null : code
}

/* ==================== 我的私有句库列表与一键核对 ==================== */
const myFilterCat = ref<string | null>(null)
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
      categoryCode: myFilterCat.value || undefined,
      status: myFilterStatus.value,
      keyword: myKeyword.value.trim() || undefined,
      page: myPage.value,
      size: myPageSize,
    })
  } catch {} finally { loadingMyLines.value = false }
}

watch([myFilterCat, myFilterStatus], () => { myPage.value = 1; loadMyLines() })

const checkingLineId = ref<number | null>(null)
const batchChecking = ref(false)
const myBatchChecking = ref(false)
const myBatchDone = ref(0)
const myBatchOk = ref(0)
const myBatchSuspect = ref(0)
const myBatchTargetCount = ref(0)
const myBatchPercent = computed(() => myBatchTargetCount.value > 0
  ? Math.min(100, Math.round((myBatchDone.value / myBatchTargetCount.value) * 100))
  : (myBatchDone.value > 0 ? 100 : 0))

function checkMyBatch() {
  if (myBatchChecking.value) return
  if (!canAi.value) { message.warning('当前账号缺少 AI 使用权限（ai:use），可用「标为已核」人工核对'); return }
  if (!myLinesState.value.pendingAll) {
    message.info(myFilterCat.value ? '当前分类下没有待核私有句' : '你的私有句库已全部核对完成，没有待核句')
    return
  }
  const scopeDesc = myFilterCat.value
    ? `当前筛选分类「${categories.value.find(c => c.code === myFilterCat.value)?.label || myFilterCat.value}」`
    : '我的全部私有句'
  plainConfirm(
    '一键核对专属句库的待核句？',
    `将分批调用 AI 核对（每批最多 10 句），核对通过的自动标为「已核」，存疑句保留「待核」并写明疑点原因。范围：${scopeDesc}。单次最多连续处理 300 句，剩余可再次点击继续。`,
    () => runCheckMyBatchLoop(),
    '开始一键核对',
  )
}

async function runCheckMyBatchLoop() {
  myBatchChecking.value = true
  myBatchDone.value = 0
  myBatchOk.value = 0
  myBatchSuspect.value = 0
  myBatchTargetCount.value = myLinesState.value.pendingAll
  try {
    for (let batch = 0; batch < 30; batch++) {
      const r: any = await dailyApi.check({ scope: 'mine', limit: 10, categoryCode: myFilterCat.value || undefined })
      const checked = Number(r.checked || 0)
      myBatchDone.value += checked
      myBatchOk.value += Number(r.ok || 0)
      myBatchSuspect.value += Number(r.suspect || 0)
      if (batch % 2 === 1) loadMyLines()
      if (checked === 0) break
    }
    await refreshLists(false)
    myBatchTargetCount.value = Math.max(myBatchTargetCount.value, myBatchDone.value)
    const remain = Number(myLinesState.value.pendingAll || 0)
    message.success(`一键核对完成：本轮核对 ${myBatchDone.value} 句（通过 ${myBatchOk.value}，存疑留待核 ${myBatchSuspect.value}）${remain > 0 ? `；仍有 ${remain} 句待核，可再次点击继续` : '，当前范围内待核句已全部处理完毕'}`)
  } catch {
    message.warning(`批量核对提前结束：已处理 ${myBatchDone.value} 句（通过 ${myBatchOk.value}，存疑 ${myBatchSuspect.value}），可再次点击继续`)
  } finally {
    myBatchChecking.value = false
    await loadMyLines()
  }
}

/* ==================== 公共句库列表 ==================== */
const filterCat = ref<string | null>(null)
const filterStatus = ref('all')
const filterOrigin = ref('all')
const keyword = ref('')
const page = ref(1)
const pageSize = 10
const linesState = ref<any>({ items: [], total: 0, pendingAll: 0, totalAll: 0 })
const loadingLines = ref(false)
const forkingIds = ref<number[]>([])

async function loadLines() {
  loadingLines.value = true
  try {
    linesState.value = await dailyApi.lines({
      scope: 'public',
      categoryCode: filterCat.value || undefined,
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

async function forkToMine(l: any) {
  if (forkingIds.value.includes(l.id)) return
  forkingIds.value.push(l.id)
  try {
    const r: any = await dailyApi.forkLine(l.id)
    if (r.forked) message.success(r.message || '已收进我的专属句库')
    else message.info(r.message || '你的专属句库已有这句')
    await loadCategories()
    if (activeTab.value === 'mine') await loadMyLines()
    emit('saved')
  } catch {} finally {
    forkingIds.value = forkingIds.value.filter(x => x !== l.id)
  }
}

/* ==================== 公共库投稿收编箱（仅 content:write） ==================== */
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

/* ==================== 句子编辑弹窗 ==================== */
const lineModalShow = ref(false)
const savingLine = ref(false)
const lineScope = ref<'mine' | 'public'>('mine')
const lineForm = reactive({
  id: null as number | null, categoryCode: '' as string, categoryLabel: '',
  text: '', characterName: '', source: '', note: '', originalText: '', tags: '',
  origin: 'manual', verified: true, checkNote: '',
})

const lineModalTitle = computed(() => {
  if (lineForm.id) return lineScope.value === 'mine' ? '编辑我的私有句' : '编辑公共句'
  return lineScope.value === 'mine' ? '新建我的私有句' : '新建公共句'
})

const linePrecheck = ref<any>({ pubExact: null, similars: [], mineExactId: null })
const linePrechecking = ref(false)

function resetLinePrecheck() {
  linePrecheck.value = { pubExact: null, similars: [], mineExactId: null }
}

async function runLinePrecheck() {
  const text = lineForm.text.trim()
  if (!text) { resetLinePrecheck(); return }
  linePrechecking.value = true
  try {
    linePrecheck.value = await dailyApi.dedupPrecheck(text)
  } catch {} finally { linePrechecking.value = false }
}

function openLineModal(l?: any, targetScope?: 'mine' | 'public') {
  resetLinePrecheck()
  const scope: 'mine' | 'public' = l ? (l.isPrivate ? 'mine' : 'public') : (targetScope || 'mine')
  lineScope.value = scope
  lineForm.id = l?.id ?? null
  let initCode = l?.categoryCode || (scope === 'mine' ? myFilterCat.value : filterCat.value) || ''
  if (scope === 'public' && initCode && !categories.value.some(c => c.code === initCode) && !l?.categoryCode) initCode = ''
  if (!initCode) initCode = categories.value[0]?.code || ''
  lineForm.categoryCode = initCode
  lineForm.categoryLabel = l?.categoryLabel || categories.value.find(c => c.code === initCode)?.label || ''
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
  if (!lineForm.categoryCode) { message.warning('请选择所属分类'); return }
  if (savingLine.value) return
  savingLine.value = true
  try {
    const lbl = categories.value.find(c => c.code === lineForm.categoryCode)?.label || lineForm.categoryLabel
    await dailyApi.saveLine({ ...lineForm, categoryLabel: lbl, targetScope: lineScope.value })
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

async function checkBatchPublic() {
  if (batchChecking.value) return
  batchChecking.value = true
  try {
    const r: any = await dailyApi.check({ limit: 5, categoryCode: filterCat.value || undefined, scope: 'public' })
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
  if (l.pubExact) {
    openPublicDetailModal(l.pubExact.id, l)
    return
  }
  plainConfirm(
    '推荐这句到全站公共库？',
    '推荐后会进入管理员的「投稿收编」列表，由管理员审核收编。若提交时公共库已存在相同原句（忽略标点/空格后正文一致），系统会直接拦截重复投稿，并为你打开已有公共句供核对反馈；你的私有原句保持不变。',
    async () => {
      try {
        await dailyApi.recommendLine(l.id, 'request')
        message.success('已推荐到公共库投稿箱')
      } catch (e: any) {
        message.warning(e?.message || '推荐未成功，请稍后重试')
      }
      await refreshLists(true)
    },
    '确认推荐',
  )
}

/* ---------------- 已有公共句查看 / 对照弹窗（投稿撞重、私有句已入公共库共用） ---------------- */
const pubCompareShow = ref(false)
const pubCompareLoading = ref(false)
const pubCompareLine = ref<any>(null)
const pubCompareSource = ref<any>(null)

async function openPublicDetailModal(pubId: number, sourceLine?: any) {
  pubCompareShow.value = true
  pubCompareLoading.value = true
  pubCompareSource.value = sourceLine || null
  pubCompareLine.value = null
  try {
    pubCompareLine.value = await dailyApi.lineDetail(pubId)
  } catch {} finally { pubCompareLoading.value = false }
}

function locatePublicLineInLibrary(pubLine: any) {
  pubCompareShow.value = false
  activeTab.value = 'public'
  filterCat.value = null
  keyword.value = String(pubLine?.text || '').slice(0, 12)
  page.value = 1
  loadLines()
}

function feedbackOnPublicLine(pubLine: any) {
  pubCompareShow.value = false
  openPublicFeedback(pubLine)
}

/* ---------------- 直接入公共库弹窗（管理员直发私有句 + 收编投稿共用） ---------------- */
const publishModalShow = ref(false)
const publishingLine = ref<any>(null)
const publishing = ref(false)
const publishSimilars = ref<any[]>([])
const publishForm = reactive({ categoryCode: null as string | null, autoCheck: true })

function openPublishModal(l: any, defaultAutoCheck = true) {
  publishingLine.value = l
  publishSimilars.value = []
  publishForm.categoryCode = null
  publishForm.autoCheck = defaultAutoCheck && canAi.value
  publishModalShow.value = true
}

async function submitPublish(forceNew = false) {
  if (!publishingLine.value || publishing.value) return
  publishing.value = true
  try {
    const r: any = await dailyApi.publishLine(publishingLine.value.id, {
      categoryCode: publishForm.categoryCode || undefined,
      autoCheck: publishForm.autoCheck && canAi.value,
      forceNew,
    })
    if (r.needConfirm) {
      publishSimilars.value = r.similars || []
      message.warning('发现疑似相似的公共句，请先对照确认是否属于同一句')
      return
    }
    publishSimilars.value = []
    if (r.existed) {
      if (r.merged) message.success(r.message)
      else message.info(r.message)
    }
    else if (r.autoCheckError) message.warning(r.message)
    else message.success(r.message || '已直接入公共句库')
    publishModalShow.value = false
    await refreshLists(true)
  } catch {} finally { publishing.value = false }
}

/* ==================== AI 补句与原文导入 ==================== */
const genTargetScope = ref<'mine' | 'public'>('mine')
const genForm = reactive({ categoryCode: undefined as string | undefined, count: 1, theme: '' })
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

const genSelectedCount = computed(() => genCandidates.value.filter(c => c.checked && !c.exists && !c.adopted).length)
const existPoolLabel = computed(() => genTargetScope.value === 'mine' ? '你的专属句库' : '公共句库')
function similarBrief(s: any) {
  const kind = s.relation === 'contain' ? '局部重合' : '文本相似'
  const snippet = String(s.text || '').slice(0, 26)
  return `#${s.id} · ${kind} ${s.similarity}% · ${snippet}${String(s.text || '').length > 26 ? '…' : ''}`
}

watch(genTargetScope, () => {
  genCandidates.value = []
  parseCandidates.value = []
})

async function runGenPreview() {
  if (!genForm.categoryCode) { message.warning('请选择目标分类'); return }
  if (genLoading.value) return
  genLoading.value = true
  try {
    const r: any = await dailyApi.genPreview({
      categoryCode: genForm.categoryCode, count: genForm.count, theme: genForm.theme.trim() || undefined, targetScope: genTargetScope.value,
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
        categoryCode: c.categoryCode || genForm.categoryCode, text: c.text, characterName: c.characterName,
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
        message.success(`已入公共库 ${r.saved} 句并完成 AI 核对：${cr.ok} 句通过转「已核」，${cr.suspect} 句存疑保留待核`)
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
const parseCatCode = ref<string | undefined>(undefined)
const parseVerified = ref(true)
const parseLoading = ref(false)
const adoptingParse = ref(false)
const parseCandidates = ref<any[]>([])
const parseSelectedCount = computed(() => parseCandidates.value.filter(c => c.checked && !c.exists && !c.adopted).length)

async function runParsePreview() {
  if (!parseText.value.trim()) { message.warning('请粘贴要拆条的原文'); return }
  if (!parseCatCode.value) { message.warning('请选择归入分类'); return }
  if (parseLoading.value) return
  parseLoading.value = true
  try {
    const r: any = await dailyApi.parsePreview(parseText.value, parseCatCode.value, genTargetScope.value)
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
        categoryCode: c.categoryCode || parseCatCode.value, text: c.text, characterName: c.characterName,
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

/* ==================== 偏好与提示词 ==================== */
const prefsForm = reactive({ genEvery: 4, commentEnabled: true, autoCheckDaily: 2, drawScope: 'mix' })
const prefsCatIds = ref<number[]>([])
const savingPrefs = ref(false)
const prompts = ref<any[]>([])

async function loadPrefsAndPrompts() {
  try {
    const p: any = await dailyApi.prefs()
    prefsForm.genEvery = p.genEvery
    prefsForm.commentEnabled = p.commentEnabled
    prefsForm.autoCheckDaily = p.autoCheckDaily
    prefsForm.drawScope = p.drawScope || 'mix'
  } catch {}
  try { prompts.value = await dailyApi.prompts() } catch {}
}

async function savePrefs(showTip = true) {
  if (savingPrefs.value) return
  if (!prefsCatIds.value.length) { message.warning('请至少勾选一个「我的分类」用于抽取（若只抽公共句库也可保留 1 个勾选）'); return }
  savingPrefs.value = true
  try {
    await Promise.all([
      dailyApi.savePrefs({ ...prefsForm }),
      dailyApi.batchCategoryEnabled(prefsCatIds.value),
    ])
    await loadCategories()
    if (showTip) message.success('出句偏好与分类勾选已保存，下次「换一句」起生效')
    emit('saved')
  } catch {} finally { savingPrefs.value = false }
}

async function refreshLists(emitSaved = true) {
  const tasks = [loadCategories(), loadPublicCatTags(), loadMyLines(), loadLines()]
  if (canWrite.value) tasks.push(loadInbox())
  await Promise.all(tasks)
  if (emitSaved) emit('saved')
}

watch(() => props.show, (v) => {
  if (!v) return
  if (!canWrite.value && genTargetScope.value === 'public') genTargetScope.value = 'mine'
  loadCategories().then(() => {
    if (!genForm.categoryCode || !genCatOptions.value.some(o => o.value === genForm.categoryCode)) {
      genForm.categoryCode = genCatOptions.value[0]?.value
    }
    if (!parseCatCode.value) parseCatCode.value = categories.value[0]?.code
  })
  loadPublicCatTags()
  loadPrefsAndPrompts()
  loadMyLines()
  loadLines()
  loadInbox()
})
watch(refreshTick, () => { if (props.show) refreshLists(false) })
</script>

<template>
  <NDrawer v-model:show="visible" width="1000" placement="right">
    <NDrawerContent closable>
      <template #header>
        <div>
          <div style="font-family: var(--font-serif); font-size: 18px; font-weight: 700">句库与每日一句</div>
          <div class="muted-sm" style="margin-top: 4px">「我的分类」与「我的科目 / 我的标签」同一套规则：每人一套自己的分类与颜色，共享同步时按名称/代码在本地匹配或自动新建，绝不用别人的分类 ID</div>
        </div>
      </template>

      <NTabs v-model:value="activeTab" type="line">
        <!-- 1. 我的专属句库 -->
        <NTabPane name="mine" tab="我的专属句库">
          <NAlert type="info" :bordered="false" style="margin-bottom: 14px">
            这里的私有句与分类都只属于你本人。<strong>普通用户</strong>可通过「推荐到公共库」投稿给管理员审核；<strong>内容管理员</strong>可直接把私有句「入公共库」（自动同步分类快照，可选立即 AI 核对转已核）。
          </NAlert>

          <!-- 我的分类管理卡片 -->
          <NCard size="small" :bordered="false" style="background: var(--paper-bg-soft); margin-bottom: 14px">
            <template #header>
              <NSpace align="center" :size="8">
                <strong>我的分类</strong>
                <span class="muted-sm">共 {{ categories.length }} 个</span>
                <span v-if="myFilterCat" class="muted-sm">· 正在按「{{ categories.find(c => c.code === myFilterCat)?.label || myFilterCat }}」筛选</span>
              </NSpace>
            </template>
            <template #header-extra>
              <NSpace :size="8">
                <NTooltip placement="bottom">
                  <template #trigger>
                    <NButton size="tiny" secondary :loading="syncingCats" @click="syncPublicCatsToMine">同步公共分类到我的句库</NButton>
                  </template>
                  把公共句库中你还没有的分类按名称/代码匹配补齐到你的分类里（本地同名自动复用）
                </NTooltip>
                <NButton size="tiny" type="primary" secondary @click="openCatModal()">+ 新建我的分类</NButton>
              </NSpace>
            </template>

            <div v-if="!categories.length && !loadingCats"><NEmpty description="暂无个人分类" size="small" /></div>
            <div class="dl-mycat-grid">
              <div v-for="c in categories" :key="c.id" class="dl-mycat-card" :class="{ 'dl-mycat-active': myFilterCat === c.code }" @click="focusMyCatFilter(c.code)">
                <div class="dl-mycat-top">
                  <NSpace :size="8" align="center" :wrap="false">
                    <span class="dl-cat-dot" :style="{ backgroundColor: c.color || '#224D48' }" />
                    <strong style="color: var(--ink-primary)">{{ c.label }}</strong>
                  </NSpace>
                  <NSpace :size="4" align="center" @click.stop>
                    <NButton size="tiny" text type="primary" @click="openCatModal(c)">编辑</NButton>
                    <NTooltip :disabled="c.canDelete" placement="top">
                      <template #trigger>
                        <span><NButton size="tiny" text type="error" :disabled="!c.canDelete" @click="removeCategory(c)">删除</NButton></span>
                      </template>
                      {{ c.deleteReason }}
                    </NTooltip>
                  </NSpace>
                </div>
                <div class="muted-sm" style="margin-top: 6px">我的私有 {{ c.myCount }} 句 · 公共库同名分类 {{ c.lineCount }} 句</div>
                <div class="dl-mycat-bottom" @click.stop>
                  <NTooltip :disabled="c.code !== 'real'" placement="top">
                    <template #trigger>
                      <span class="muted-sm">AI 补句 <NSwitch size="small" :value="c.allowGen" :disabled="c.code === 'real' || togglingCatId === c.id" @update:value="(v: boolean) => quickToggleCat(c, 'allowGen', v)" /></span>
                    </template>
                    真实语录保护原句真实性，不允许 AI 生成；自建分类可开启
                  </NTooltip>
                  <span class="muted-sm" style="font-weight: 600">我抽这一类 <NSwitch size="small" :value="c.enabled" :disabled="togglingCatId === c.id" @update:value="(v: boolean) => quickToggleCat(c, 'enabled', v)" /></span>
                </div>
                <div v-if="!c.canDelete" class="muted-sm" style="margin-top: 4px; font-size: 11px; opacity: .85">非空分类不可删（也可先关闭「我抽这一类」或点上方卡片筛选清空）</div>
              </div>
            </div>
          </NCard>

          <!-- 一键核对与私有句列表操作 -->
          <div class="dl-section-head">
            <div>
              <strong>我的私有句</strong>
              <span class="muted-sm" style="margin-left: 8px">共 {{ myLinesState.totalAll }} 句 · 待核 {{ myLinesState.pendingAll }} 句</span>
            </div>
            <NSpace :size="8" :wrap="true">
              <NButton size="small" type="warning" :loading="myBatchChecking" :disabled="myBatchChecking || !myLinesState.pendingAll" @click="checkMyBatch">
                {{ myBatchChecking ? `正在核对 ${myBatchDone} 句…` : `一键核对待核（${myLinesState.pendingAll}）` }}
              </NButton>
              <NButton v-if="canAi" size="small" secondary @click="genTargetScope = 'mine'; activeTab = 'studio'">AI 生成 / 原文拆条 →</NButton>
              <NButton size="small" type="primary" @click="openLineModal(undefined, 'mine')">手动添加我的句子</NButton>
            </NSpace>
          </div>

          <div v-if="myBatchChecking || myBatchDone > 0" style="margin: 0 0 12px; padding: 10px 14px; border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-bg-soft)">
            <NSpace justify="space-between" align="center" style="margin-bottom: 4px">
              <span class="muted-sm">{{ myBatchChecking ? '正在分批调用 AI 核对（每批 10 句），已通过核对的句子实时转为已核' : '最近一次一键核对汇总' }}</span>
              <span style="font-size: 13px; font-weight: 600">已核对 {{ myBatchDone }} 句 · 通过 {{ myBatchOk }} · 存疑 {{ myBatchSuspect }}</span>
            </NSpace>
            <NProgress type="line" :percentage="myBatchPercent" :show-indicator="false" processing />
          </div>

          <NCard size="small" :bordered="false" style="background: var(--paper-bg-soft); margin: 10px 0 12px">
            <div class="dl-filter-bar">
              <NSelect v-model:value="myFilterCat" clearable placeholder="全部分类" :options="myCatOptions" style="width: 150px" size="small" />
              <NSelect v-model:value="myFilterStatus" size="small" style="width: 118px" :options="[{ label: '全部状态', value: 'all' }, { label: '已核', value: 'verified' }, { label: '待核', value: 'pending' }]" />
              <NInput v-model:value="myKeyword" size="small" clearable placeholder="搜索句子/作者/出处/标签" style="width: 220px" @keyup.enter="myPage = 1; loadMyLines()" />
              <NButton size="small" secondary @click="myPage = 1; loadMyLines()">查询</NButton>
              <span class="muted-sm" style="margin-left: auto">一键核对只处理你本人的待核私有句，不会触碰公共库</span>
            </div>
          </NCard>

          <div :class="{ 'dl-loading-dim': loadingMyLines }">
            <div v-if="!myLinesState.items.length && !loadingMyLines">
              <NEmpty description="你的私有句库暂无符合条件的句子，可手动添加、AI 生成，或去「公共句库」点「收进我的句库」" size="small" />
            </div>
            <div v-for="l in myLinesState.items" :key="l.id" class="dl-line-card">
              <div class="dl-line-meta">
                <NSpace :size="6" align="center">
                  <span class="dl-cat-inline"><span class="dl-cat-dot" :style="{ backgroundColor: l.categoryColor || '#224D48' }" />{{ l.categoryLabel }}</span>
                  <NTag size="small" :type="ORIGIN_TYPES[l.origin] || 'default'" :bordered="false">{{ ORIGIN_LABELS[l.origin] || l.origin }}</NTag>
                  <NTag size="small" :type="l.verified ? 'success' : 'warning'" :bordered="false">{{ l.verified ? '已核' : '待核' }}</NTag>
                  <NTag v-if="l.pubExact" size="tiny" type="info" :bordered="false">公共库已有</NTag>
                  <NTooltip v-else-if="l.similars && l.similars.length">
                    <template #trigger><NTag size="tiny" type="warning" :bordered="false">近似公共句 {{ l.similars[0].similarity }}%</NTag></template>
                    <div v-for="s in l.similars" :key="s.id" style="max-width: 360px; margin-bottom: 4px">{{ similarBrief(s) }}</div>
                  </NTooltip>
                  <span v-if="l.tags" class="muted-sm">{{ l.tags }}</span>
                </NSpace>
                <NSpace :size="6" align="center" :wrap="true">
                  <NTag v-if="l.recommendStatus === 'requested'" size="tiny" type="warning" :bordered="false">已投稿待收编</NTag>
                  <NTag v-else-if="l.recommendStatus === 'adopted'" size="tiny" type="success" :bordered="false">已入公共库 / 收编</NTag>
                  <NButton v-if="l.adoptedPublicId" size="tiny" text type="primary" @click="openPublicDetailModal(l.adoptedPublicId, l)">查看公共版</NButton>
                  <NButton v-if="canAi" size="tiny" text type="info" :loading="checkingLineId === l.id" @click="checkOne(l)">{{ l.verified ? '复核' : 'AI 核对' }}</NButton>
                  <NButton v-if="!l.verified" size="tiny" text type="success" @click="markVerified(l, true)">标为已核</NButton>
                  <NButton v-else size="tiny" text @click="markVerified(l, false)">标待核</NButton>
                  <NButton v-if="canWrite" size="tiny" text type="success" @click="openPublishModal(l, true)">{{ l.pubExact ? '归并到公共库' : '直接入公共库' }}</NButton>
                  <NButton v-if="l.pubExact && l.recommendStatus !== 'adopted'" size="tiny" text type="info" @click="openPublicDetailModal(l.pubExact.id, l)">对公共版反馈</NButton>
                  <NButton v-else-if="!l.pubExact && l.recommendStatus !== 'adopted'" size="tiny" text type="primary" @click="recommendLine(l)">
                    {{ l.recommendStatus === 'requested' ? '撤回推荐' : '推荐到公共库' }}
                  </NButton>
                  <NButton size="tiny" secondary @click="openLineModal(l)">编辑</NButton>
                  <NButton size="tiny" type="error" quaternary @click="removeLine(l)">删除</NButton>
                </NSpace>
              </div>
              <div class="dl-line-text">{{ l.text }}</div>
              <div v-if="l.characterName || l.source" class="muted-sm" style="margin-top: 4px">—— {{ [l.characterName, l.source].filter(Boolean).join(' · ') }}</div>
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

        <!-- 2. AI 生成与导入 -->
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
              <span class="muted-sm">{{ genTargetScope === 'mine' ? '产物只进你的私有句库（AI 句默认待核，可用上方一键核对批量核对）；觉得好可再推荐或入公共库。' : '管理员专属：预览勾选后直接写入公共库，可立即 AI 核对转「已核」供全站抽取。' }}</span>
            </div>
          </NCard>

          <NGrid cols="1 l:2" x-gap="16" y-gap="16" responsive="screen">
            <NGridItem>
              <NCard size="small" title="AI 生成候选（先预览，采纳才入库）">
                <NForm label-placement="top" size="small">
                  <NFormItem label="目标分类（从我的分类中选「允许 AI 补句」的分类）">
                    <NSelect v-model:value="genForm.categoryCode" :options="genCatOptions" placeholder="选择目标分类（没有可先在「我的分类」新建并开启 AI 补句）" />
                  </NFormItem>
                  <NFormItem label="本次生成条数（1–3，与提示词约定一致）">
                    <NInputNumber v-model:value="genForm.count" :min="1" :max="3" style="width: 100%" />
                  </NFormItem>
                  <NFormItem label="我的主题与偏好要求（可选，原样作为「本次补充要求」传给模型）">
                    <NInput v-model:value="genForm.theme" placeholder="例如：考研坚持自律 / 喜欢的人物角色 / 励志英文台词" />
                  </NFormItem>
                </NForm>
                <NButton type="primary" block :loading="genLoading" :disabled="genLoading || !genCatOptions.length" @click="runGenPreview">生成候选预览（不落库）</NButton>
                <div v-if="genTargetScope === 'public' && canAi" style="margin-top:10px; display:flex; align-items:center; gap:8px">
                  <NSwitch v-model:value="genAutoCheck" size="small" />
                  <span class="muted-sm">采纳进公共库后立即 AI 核对，通过者自动转为「已核」</span>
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
                    <div style="margin-top: 6px">
                  <span class="muted-sm">{{ c.adopted ? '已采纳入库' : (c.exists ? existPoolLabel + '，已跳过' : '待采纳（可编辑下方文本）') }}</span>
                  <NTag v-if="!c.exists && c.inPublic" size="tiny" type="info" :bordered="false" style="margin-left: 6px">公共库已有，采纳即收为私有副本</NTag>
                  <NTooltip v-if="!c.exists && c.similars && c.similars.length">
                    <template #trigger><NTag size="tiny" type="warning" :bordered="false" style="margin-left: 6px">疑似近似公共句（{{ c.similars[0].similarity }}%）</NTag></template>
                    <div v-for="s in c.similars" :key="s.id" style="max-width: 360px; margin-bottom: 4px">{{ similarBrief(s) }}</div>
                  </NTooltip>
                </div>
                <NInput v-model:value="c.text" type="textarea" size="small" :autosize="{ minRows: 2, maxRows: 4 }" style="margin-top: 6px" :disabled="c.adopted" />
                    <NSpace style="margin-top: 6px" :size="6">
                      <NInput v-model:value="c.characterName" size="tiny" placeholder="角色/作者" style="width: 110px" :disabled="c.adopted" />
                      <NInput v-model:value="c.source" size="tiny" placeholder="作品/出处" style="width: 200px" :disabled="c.adopted" />
                    </NSpace>
                    <NInput v-model:value="c.note" size="tiny" placeholder="背景（可空）" style="margin-top: 6px" :disabled="c.adopted" />
                  </div>
                </div>
              </NCard>
            </NGridItem>

            <NGridItem>
              <NCard size="small" title="原文拆条导入（可导入你喜欢的语录或台词）">
                <NForm label-placement="top" size="small">
                  <NFormItem label="归入我的分类">
                    <NSelect v-model:value="parseCatCode" :options="myCatOptions" placeholder="选择我的分类" />
                  </NFormItem>
                  <NFormItem label="原文文本（AI 提示词从提示词治理 daily_parse 读取）">
                    <NInput v-model:value="parseText" type="textarea" :autosize="{ minRows: 6, maxRows: 10 }" placeholder="粘贴书籍段落、台词清单或摘抄；AI 失败会直接报错，不静默按标点乱拆" />
                  </NFormItem>
                </NForm>
                <div style="display:flex; align-items:center; justify-content:space-between; gap:10px">
                  <span class="muted-sm">导入后标为已核 <NSwitch v-model:value="parseVerified" size="small" /></span>
                  <NButton type="primary" :loading="parseLoading" :disabled="parseLoading" @click="runParsePreview">AI 解析预览（不落库）</NButton>
                </div>

                <div v-if="parseCandidates.length" style="margin-top: 14px">
                  <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
                    <span class="muted-sm">已选 {{ parseSelectedCount }} 条</span>
                    <NButton size="small" type="success" :disabled="!parseSelectedCount" :loading="adoptingParse" @click="adoptParse">采纳到{{ genTargetScope === 'mine' ? '我的句库' : '公共库' }}</NButton>
                  </div>
                  <div v-for="(c, i) in parseCandidates" :key="i" class="dl-cand-card" :class="{ 'dl-cand-done': c.adopted || c.exists }">
                    <NCheckbox v-model:checked="c.checked" :disabled="c.exists || c.adopted">
                      <span class="muted-sm">{{ c.adopted ? '已导入' : (c.exists ? existPoolLabel + '，跳过' : '待导入') }}</span>
                    </NCheckbox>
                    <NTag v-if="!c.exists && c.inPublic" size="tiny" type="info" :bordered="false" style="margin-left: 6px">公共库已有，采纳即收为私有副本</NTag>
                    <NTooltip v-if="!c.exists && c.similars && c.similars.length">
                      <template #trigger><NTag size="tiny" type="warning" :bordered="false" style="margin-left: 6px">疑似近似公共句（{{ c.similars[0].similarity }}%）</NTag></template>
                      <div v-for="s in c.similars" :key="s.id" style="max-width: 360px; margin-bottom: 4px">{{ similarBrief(s) }}</div>
                    </NTooltip>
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

        <!-- 3. 公共句库 -->
        <NTabPane name="library" tab="公共句库">
          <NCard size="small" :bordered="false" style="background: var(--paper-bg-soft); margin-bottom: 12px">
            <div class="dl-section-head" style="margin-bottom: 8px">
              <div>
                <strong>公共分类与我的分类同步</strong>
                <span class="muted-sm" style="margin-left: 8px">同步只按分类代码/名称把公共分类映射到你的个人字典（同名复用、缺则新建），不写入别人的分类 ID</span>
              </div>
              <NButton size="small" type="primary" secondary :loading="syncingCats" @click="syncPublicCatsToMine">一键同步公共分类</NButton>
            </div>
            <NSpace :size="8" style="flex-wrap: wrap">
              <NTag v-for="t in publicCatTags" :key="t.code" size="small" :type="t.inMyCats ? 'success' : 'default'" :bordered="false" style="cursor: pointer" @click="filterCat = t.localCode || t.code">
                {{ t.label || t.code }} · {{ t.lineCount }} 句{{ t.inMyCats ? '' : '（未同步）' }}
              </NTag>
              <span v-if="!publicCatTags.length" class="muted-sm">公共句库暂无分类标签统计</span>
            </NSpace>
          </NCard>

          <div class="dl-section-head">
            <div>
              <span style="font-weight: 600">全站公共句库句子</span>
              <span class="muted-sm" style="margin-left: 8px">所有人都能「收进我的句库」与提交核对反馈；写入公共库与已核裁决由内容管理员负责</span>
            </div>
            <NSpace v-if="canWrite" :size="6">
              <NButton v-if="canAi" size="small" secondary :loading="batchChecking" @click="checkBatchPublic">批量 AI 核对公共库</NButton>
              <NButton size="small" type="primary" @click="openLineModal(undefined, 'public')">新建公共句</NButton>
            </NSpace>
          </div>

          <NCard size="small" :bordered="false" style="background: var(--paper-bg-soft); margin-top: 8px">
            <div class="dl-filter-bar">
              <NSelect v-model:value="filterCat" clearable placeholder="全部公共分类" :options="pubFilterCatOptions" style="width: 200px" size="small" />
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
                  <span class="dl-cat-inline"><span class="dl-cat-dot" :style="{ backgroundColor: l.categoryColor || '#224D48' }" />{{ l.categoryLabel }}</span>
                  <NTag size="small" :type="ORIGIN_TYPES[l.origin] || 'default'" :bordered="false">{{ ORIGIN_LABELS[l.origin] || l.origin }}</NTag>
                  <NTag size="small" :type="l.verified ? 'success' : 'warning'" :bordered="false">{{ l.verified ? '已核' : '待核' }}</NTag>
                  <NTag v-if="l.feedbackOk" size="tiny" type="success" :bordered="false">{{ l.feedbackOk }} 人确认无误</NTag>
                  <NTag v-if="l.feedbackSuspect" size="tiny" type="warning" :bordered="false">{{ l.feedbackSuspect }} 人反馈疑点</NTag>
                </NSpace>
                <NSpace :size="6" align="center" :wrap="true">
                  <NButton size="tiny" secondary type="primary" :loading="forkingIds.includes(l.id)" @click="forkToMine(l)">收进我的句库</NButton>
                  <template v-if="canWrite">
                    <NButton v-if="canAi" size="tiny" text type="info" :loading="checkingLineId === l.id" @click="checkOne(l)">{{ l.verified ? '复核' : 'AI 核对' }}</NButton>
                    <NButton v-if="!l.verified" size="tiny" text type="success" @click="markVerified(l, true)">标为已核</NButton>
                    <NButton v-else size="tiny" text @click="markVerified(l, false)">标待核</NButton>
                    <NButton size="tiny" secondary @click="openLineModal(l)">编辑</NButton>
                    <NButton size="tiny" type="error" quaternary @click="removeLine(l)">删除</NButton>
                  </template>
                  <NButton size="tiny" text type="primary" @click="openPublicFeedback(l)">{{ l.myFeedbackVerdict ? '我的核对意见' : (canWrite && (l.feedbackOk || l.feedbackSuspect) ? '看反馈' : '核对 / 反馈') }}</NButton>
                </NSpace>
              </div>
              <div class="dl-line-text">{{ l.text }}</div>
              <div v-if="l.characterName || l.source" class="muted-sm" style="margin-top: 4px">—— {{ [l.characterName, l.source].filter(Boolean).join(' · ') }}</div>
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
            这里只显示用户主动「推荐到公共库」的私有句。收编时选择公共分类（默认自动同步作者原分类名到公共库）并可立即 AI 核对，复制为独立公共句，不改动对方私有原句。
          </NAlert>
          <NSpace v-if="canAi && inboxState.items.length" style="margin-bottom: 12px">
            <NButton size="small" secondary :loading="batchChecking" @click="checkInboxBatch">AI 核对投稿（每批最多 5 条待核）</NButton>
          </NSpace>
          <div :class="{ 'dl-loading-dim': loadingInbox }">
            <div v-if="!inboxState.items.length && !loadingInbox"><NEmpty description="暂时没有待收编的用户投稿" size="small" /></div>
            <div v-for="l in inboxState.items" :key="l.id" class="dl-line-card">
              <div class="dl-line-meta">
                <NSpace :size="6" align="center">
                  <NTag size="small" type="warning" :bordered="false">投稿待收编</NTag>
                  <NTag size="small" type="info" :bordered="false">投稿人：{{ l.ownerName || '已注销用户' }}</NTag>
                  <NTag size="small" :type="l.verified ? 'success' : 'warning'" :bordered="false">{{ l.verified ? '已核' : '待核' }}</NTag>
                  <span class="muted-sm">{{ l.categoryLabel }} · 推荐于 {{ l.recommendedAt }}</span>
                </NSpace>
                <NButton size="tiny" type="primary" @click="openPublishModal(l, true)">收编进公共句库</NButton>
              </div>
              <div class="dl-line-text">{{ l.text }}</div>
              <div v-if="l.characterName || l.source" class="muted-sm" style="margin-top: 4px">—— {{ [l.characterName, l.source].filter(Boolean).join(' · ') }}</div>
              <div v-if="l.note" class="muted-sm" style="margin-top: 4px">背景：{{ l.note }}</div>
              <NAlert v-if="l.pubExact" type="warning" :bordered="false" size="small" style="margin-top: 8px">
                <div>公共句库已存在相同原句（条目 #{{ l.pubExact.id }}，忽略标点/空格后正文一致），收编不会重复新建，会把本句里更完整的空字段补进该公共句。</div>
                <div style="margin-top: 4px; color: var(--ink-primary)">公共原句：{{ l.pubExact.text }}</div>
                <NButton size="tiny" secondary style="margin-top: 6px" @click="openPublicDetailModal(l.pubExact.id, l)">对照公共原句</NButton>
              </NAlert>
              <NAlert v-else-if="l.similars && l.similars.length" type="info" :bordered="false" size="small" style="margin-top: 8px" title="疑似与以下公共句相似（请对照后再收编）">
                <div v-for="s in l.similars" :key="s.id" style="margin-top: 3px">{{ similarBrief(s) }}</div>
              </NAlert>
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
              <NFormItem label="个人想抽取的「我的分类」（只影响你自己的抽句范围）">
                <NCheckboxGroup v-model:value="prefsCatIds" class="dl-cat-checks">
                  <NCheckbox v-for="c in categories" :key="c.id" :value="c.id">{{ c.label }}</NCheckbox>
                </NCheckboxGroup>
              </NFormItem>
              <NFormItem label="换一句每 N 次触发一次 AI 现写并写入「我的私有句库」（0 = 关闭自动 AI 出句）">
                <NInputNumber v-model:value="prefsForm.genEvery" :min="0" :max="20" style="width: 200px" />
              </NFormItem>
              <div class="muted-sm" style="margin: -8px 0 14px">自动写句从「我的分类」中开启 AI 补句且勾选抽取的分类里轮换挑选，只进你的私有句库并标待核。</div>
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
            <div v-if="p.protocolFragmentTitle" class="muted-sm" style="margin-top: 8px">协议保护：运行时自动附带「{{ p.protocolFragmentTitle }}」，个人风格设置不会破坏解析格式。</div>
            <div class="muted-sm" style="margin-top: 8px"><b>拼装说明：</b>{{ p.assemblyDesc || '按模板变量渲染' }}<template v-if="p.userSpec">；{{ p.userSpec }}</template></div>
          </NCard>
        </NTabPane>
      </NTabs>

      <!-- 我的分类编辑弹窗 -->
      <NModal v-model:show="catModalShow" preset="card" :title="catForm.id ? '编辑我的分类' : '新建我的分类'" style="width: min(520px, 94vw)">
        <NForm label-placement="top">
          <NFormItem label="分类名称（你的个人字典内唯一；共享同步时也按名称识别同名分类）">
            <NInput v-model:value="catForm.label" placeholder="例如：考研励志 / 英雄联盟 / 我的摘抄" maxlength="80" />
          </NFormItem>
          <NFormItem label="分类颜色（同类同色，随分类同步展示；可自选任意颜色）">
            <NColorPicker v-model:value="catForm.color" :show-alpha="false" :modes="['hex']" style="width: 200px" />
          </NFormItem>
          <NFormItem label="分类说明（作为「分类说明」传给生成模型）">
            <NInput v-model:value="catForm.descr" type="textarea" :autosize="{ minRows: 2, maxRows: 4 }" placeholder="描述这类句子的风格与主题，AI 生成时参考" />
          </NFormItem>
          <NSpace size="large" style="margin-bottom: 12px">
            <span>我抽这一类 <NSwitch v-model:value="catForm.enabled" /></span>
            <span>允许 AI 补句 <NSwitch v-model:value="catForm.allowGen" :disabled="catForm.code === 'real'" /></span>
          </NSpace>
          <div v-if="catForm.code === 'real'" class="muted-sm" style="margin-bottom: 8px">「真实语录」保护原句真实性，锁定不允许 AI 补句；自建分类默认可开启。</div>
          <NFormItem label="排序号（小在前）"><NInputNumber v-model:value="catForm.sortOrder" :min="1" style="width: 160px" /></NFormItem>
        </NForm>
        <template #footer>
          <div style="display:flex; justify-content:flex-end; gap:8px">
            <NButton @click="catModalShow = false">取消</NButton>
            <NButton type="primary" :loading="savingCat" :disabled="savingCat" @click="saveCat">保存</NButton>
          </div>
        </template>
      </NModal>

      <!-- 直接入公共库 / 收编投稿弹窗 -->
      <NModal v-model:show="publishModalShow" preset="card" :title="publishingLine?.recommendStatus === 'requested' ? '收编投稿进全站公共句库' : '把私有句直接入公共句库'" style="width: min(560px, 94vw)">
        <template v-if="publishingLine">
          <blockquote style="margin: 0 0 6px; font-size: 15px; line-height: 1.7">{{ publishingLine.text }}</blockquote>
          <div class="muted-sm" style="margin-bottom: 12px">
            <template v-if="publishingLine.ownerName">作者：{{ publishingLine.ownerName }} · </template>原分类：{{ publishingLine.categoryLabel }}<template v-if="publishingLine.source"> · {{ publishingLine.source }}</template>
          </div>
          <NAlert v-if="publishingLine?.pubExact" type="warning" :bordered="false" size="small" style="margin-bottom: 12px">
            公共句库已存在相同原句（#{{ publishingLine.pubExact.id }}，忽略标点/空格后正文一致）。本次不会重复新建公共句：只会把你这句里公共句缺失的角色/作者、出处、原文、背景或标签补入该公共句，并关联到你的私有原句。
          </NAlert>
          <NAlert v-else type="info" :bordered="false" size="small" style="margin-bottom: 12px">
            将在全站公共句库新建一条独立公共句（按强规范化正文指纹去重），原私有句保持不变并关联公共句 ID。若发现疑似近似的公共句会先请你确认。
          </NAlert>
          <NAlert v-if="publishSimilars.length" type="warning" :bordered="false" size="small" title="发现疑似相似的公共句，请对照确认" style="margin-bottom: 12px">
            <div v-for="s in publishSimilars" :key="s.id" style="margin-top: 6px">
              <div style="font-weight: 600">{{ similarBrief(s) }}</div>
              <div style="color: var(--ink-primary)">{{ s.text }}</div>
            </div>
            <div class="muted-sm" style="margin-top: 6px">如果它们其实应当合并，请点「取消」不要入库；如果确认是不同的句子（如不同译本或完整版），可点右下角「仍作为新句入库」。</div>
          </NAlert>
          <NForm label-placement="top" size="small">
            <NFormItem label="公共句归属分类代码（从你自己的分类字典选，公共库抽取与筛选按该代码关联）">
              <NSelect
                v-model:value="publishForm.categoryCode" clearable
                placeholder="留空：自动把原分类按代码/名称同步到我的分类字典"
                :options="myCatOptions"
              />
            </NFormItem>
            <div v-if="!publishForm.categoryCode" class="muted-sm" style="margin: -10px 0 12px">
              当前将自动处理原分类「{{ publishingLine.categoryLabel }}」：你的分类里已有同代码/同名的直接复用；没有则在你的分类字典中自动新建同名分类。
            </div>
            <NFormItem v-if="canAi" label="入公共库后立即 AI 核对（通过则直接标为全站可优先抽取的「已核」）">
              <NSwitch v-model:value="publishForm.autoCheck" />
            </NFormItem>
          </NForm>
        </template>
        <template #footer>
          <div style="display:flex; justify-content:flex-end; gap:8px">
            <NButton @click="publishModalShow = false">取消</NButton>
            <NButton type="primary" :loading="publishing" :disabled="publishing" @click="submitPublish(publishSimilars.length > 0)">
              {{ publishingLine?.pubExact ? '确认归并到公共原句' : (publishSimilars.length ? '仍作为新句入库' : '确认入公共库') }}
            </NButton>
          </div>
        </template>
      </NModal>

      <!-- 句子编辑弹窗 -->
      <NModal v-model:show="lineModalShow" preset="card" :title="lineModalTitle" style="width: min(620px, 95vw)">
        <NAlert v-if="lineScope === 'mine'" type="success" :bordered="false" size="small" style="margin-bottom: 12px">
          这句属于「我的私有句库」，只有你自己能看到和抽取。
        </NAlert>
        <NForm label-placement="top" size="small">
          <NFormItem label="所属分类（从你的分类字典选择）"><NSelect v-model:value="lineForm.categoryCode" :options="lineCatOptions" /></NFormItem>
          <NFormItem label="句子正文">
            <div style="width: 100%">
              <NInput v-model:value="lineForm.text" type="textarea" :autosize="{ minRows: 3, maxRows: 6 }" @blur="runLinePrecheck" />
              <div v-if="linePrechecking" class="muted-sm" style="margin-top: 4px">正在比对公共句库重复情况…</div>
              <NAlert v-if="linePrecheck.mineExactId && linePrecheck.mineExactId !== lineForm.id && lineScope === 'mine'" type="warning" :bordered="false" size="small" style="margin-top: 8px">
                你的专属句库已经收过这句（条目 #{{ linePrecheck.mineExactId }}，忽略标点/空格后正文相同），保存时会被拦截去重。
              </NAlert>
              <NAlert v-else-if="linePrecheck.pubExact" type="info" :bordered="false" size="small" style="margin-top: 8px">
                <div>公共句库已有这句原句（条目 #{{ linePrecheck.pubExact.id }}）：
                  <NButton size="tiny" text type="primary" @click="openPublicDetailModal(linePrecheck.pubExact.id)">查看公共版</NButton>
                </div>
                <div class="muted-sm" style="margin-top: 2px">仍可保存到你的私有句库并归入自己的分类；混合抽句会按文本指纹合并去重，不会和公共版重复抽到。</div>
              </NAlert>
              <NAlert v-else-if="linePrecheck.similars && linePrecheck.similars.length" type="warning" :bordered="false" size="small" style="margin-top: 8px" title="与公共库下列句子疑似相似（不会拦截保存，仅供参考）">
                <div v-for="s in linePrecheck.similars" :key="s.id" style="margin-top: 3px">{{ similarBrief(s) }}</div>
              </NAlert>
            </div>
          </NFormItem>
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

      <!-- 已有公共句查看 / 投稿撞重对照弹窗 -->
      <NModal v-model:show="pubCompareShow" preset="card" :title="pubCompareSource ? '公共句库已有相同原句' : '公共句详情'" style="width: min(600px, 94vw)">
        <NSpin :show="pubCompareLoading">
          <div v-if="pubCompareSource" style="margin-bottom: 12px">
            <div class="muted-sm" style="margin-bottom: 4px">你私有的原句（保持不变，不会被删除）：</div>
            <blockquote style="margin: 0; font-size: 14px; line-height: 1.7; padding: 8px 12px; background: var(--paper-bg-soft); border-left: 3px solid var(--border-soft)">{{ pubCompareSource.text }}</blockquote>
          </div>
          <template v-if="pubCompareLine">
            <NAlert type="info" :bordered="false" size="small" style="margin-bottom: 12px">
              {{ pubCompareSource ? '这句原句在全站公共句库中已经存在（忽略标点、空格、引号后正文一致），无需重复投稿。' : '以下为全站公共句库中的原句。' }}
            </NAlert>
            <div style="font-size: 16px; line-height: 1.8; font-weight: 600">{{ pubCompareLine.text }}</div>
            <div class="muted-sm" style="margin-top: 6px">
              条目 #{{ pubCompareLine.id }} · {{ pubCompareLine.categoryLabel }} ·
              <NTag size="tiny" :type="pubCompareLine.verified ? 'success' : 'warning'" :bordered="false">{{ pubCompareLine.verified ? '已核' : '待核' }}</NTag>
            </div>
            <div v-if="pubCompareLine.characterName || pubCompareLine.source" class="muted-sm" style="margin-top: 6px">—— {{ [pubCompareLine.characterName, pubCompareLine.source].filter(Boolean).join(' · ') }}</div>
            <div v-if="pubCompareLine.originalText" class="muted-sm" style="margin-top: 6px; font-style: italic">原文：{{ pubCompareLine.originalText }}</div>
            <div v-if="pubCompareLine.note" class="muted-sm" style="margin-top: 6px">背景：{{ pubCompareLine.note }}</div>
            <div class="muted-sm" style="margin-top: 12px">若公共版的出处、原文或文字有误，请直接提交核对/修正反馈，管理员核实后会统一修订公共句。</div>
          </template>
          <NEmpty v-else-if="!pubCompareLoading" description="公共句加载失败或已被移除" size="small" />
        </NSpin>
        <template #footer>
          <div style="display:flex; justify-content:space-between; gap:8px; flex-wrap:wrap">
            <NButton v-if="pubCompareLine" secondary @click="locatePublicLineInLibrary(pubCompareLine)">去公共句库定位</NButton>
            <NSpace size="small">
              <NButton @click="pubCompareShow = false">关闭</NButton>
              <NButton v-if="pubCompareLine" type="primary" @click="feedbackOnPublicLine(pubCompareLine)">对公共版核对 / 反馈</NButton>
            </NSpace>
          </div>
        </template>
      </NModal>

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
.dl-mycat-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(270px, 1fr)); gap: 8px; }
.dl-mycat-card { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 9px; background: var(--paper-card); cursor: pointer; transition: border-color .15s; }
.dl-mycat-card:hover { border-color: var(--brand); }
.dl-mycat-active { border-color: var(--brand); box-shadow: 0 0 0 1px var(--brand); }
.dl-mycat-top { display: flex; justify-content: space-between; align-items: center; gap: 6px; flex-wrap: wrap; }
.dl-mycat-bottom { display: flex; justify-content: space-between; align-items: center; gap: 6px; margin-top: 8px; flex-wrap: wrap; }
.dl-cat-dot { display: inline-block; width: 10px; height: 10px; border-radius: 50%; flex-shrink: 0; border: 1px solid rgba(127, 127, 127, .25); }
.dl-cat-inline { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; color: var(--ink-secondary); }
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
