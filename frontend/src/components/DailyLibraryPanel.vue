<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import {
  NDrawer, NDrawerContent, NTabs, NTabPane, NCard, NButton, NInput, NInputNumber, NSelect, NSwitch,
  NSpace, NTag, NTooltip, NModal, NForm, NFormItem, NGrid, NGridItem, NCheckbox, NPagination, NEmpty, useMessage,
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
const { dangerConfirm } = useDanger()

const canWrite = computed(() => auth.hasPerm('content:write'))
const canAi = computed(() => auth.hasPerm('ai:use'))
const activeTab = ref('library')

const ORIGIN_LABELS: Record<string, string> = {
  seed: '内置精选', ai: 'AI 生成', manual: '手动录入', import: '原文导入', library: '句库原有',
}
const ORIGIN_TYPES: Record<string, 'success' | 'info' | 'primary' | 'default' | 'warning'> = {
  seed: 'success', ai: 'info', manual: 'primary', import: 'default', library: 'default',
}

/* ---------------- 分类 ---------------- */
const categories = ref<any[]>([])
const loadingCats = ref(false)
const catModalShow = ref(false)
const savingCat = ref(false)
const catForm = reactive({ id: null as number | null, code: '', label: '', descr: '', enabled: true, allowGen: true, sortOrder: 99 })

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
    await refreshAfterWrite()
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
    onDone: async () => { await refreshAfterWrite() },
  })
}

/* ---------------- 句子列表 ---------------- */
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

const lineModalShow = ref(false)
const savingLine = ref(false)
const lineForm = reactive({
  id: null as number | null, categoryId: undefined as number | undefined, text: '', characterName: '', source: '',
  note: '', originalText: '', tags: '', origin: 'manual', verified: true, checkNote: '',
})

function openLineModal(l?: any) {
  lineForm.id = l?.id ?? null
  lineForm.categoryId = l?.categoryId || filterCat.value || categories.value[0]?.id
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
    await dailyApi.saveLine({ ...lineForm, id: lineForm.id ?? undefined })
    message.success(lineForm.id ? '句子已更新' : '句子已入库')
    lineModalShow.value = false
    await refreshAfterWrite()
  } catch {} finally { savingLine.value = false }
}

function removeLine(l: any) {
  dangerConfirm('OPS_DELETE', { kind: 'daily-line', id: l.id }, {
    title: '删除句库句子',
    onDone: async () => { await refreshAfterWrite() },
  })
}

async function checkOne(l: any) {
  if (checkingLineId.value) return
  checkingLineId.value = l.id
  try {
    await dailyApi.check({ ids: [l.id] })
    await refreshAfterWrite(false)
    const fresh = linesState.value.items.find((x: any) => x.id === l.id)
    if (fresh?.verified) message.success('核对通过，已标为已核')
    else message.warning(fresh?.checkNote ? `核对存疑：${fresh.checkNote}` : '核对后仍为待核')
  } catch {} finally { checkingLineId.value = null }
}

async function checkBatch() {
  if (batchChecking.value) return
  batchChecking.value = true
  try {
    const r: any = await dailyApi.check({ limit: 5, categoryId: filterCat.value || undefined })
    message.success(`核对完成：通过 ${r.ok}，存疑 ${r.suspect}${r.skipped ? `，${r.skipped} 条未返回结论仍为待核` : ''}`)
    await refreshAfterWrite(false)
  } catch {} finally { batchChecking.value = false }
}

async function markVerified(l: any, verified: boolean) {
  try {
    await dailyApi.verify({ id: l.id, verified })
    message.success(verified ? '已人工标为已核' : '已标回待核')
    await refreshAfterWrite(false)
  } catch {}
}

/* ---------------- AI 补句与原文导入 ---------------- */
const genForm = reactive({ categoryId: undefined as number | undefined, count: 1, theme: '' })
const genLoading = ref(false)
const genCandidates = ref<any[]>([])
const adoptingGen = ref(false)

const genCatOptions = computed(() => categories.value.filter(c => c.allowGen).map(c => ({ label: c.label, value: c.id })))
const allCatOptions = computed(() => categories.value.map(c => ({ label: `${c.label}（${c.lineCount} 句）`, value: c.id })))
const genSelectedCount = computed(() => genCandidates.value.filter(c => c.checked && !c.exists && !c.adopted).length)

async function runGenPreview() {
  if (!genForm.categoryId) { message.warning('请选择目标分类'); return }
  if (genLoading.value) return
  genLoading.value = true
  try {
    const r: any = await dailyApi.genPreview({ categoryId: genForm.categoryId, count: genForm.count, theme: genForm.theme.trim() || undefined })
    genCandidates.value = (r.items || []).map((it: any) => ({ ...it, checked: !it.exists, adopted: false }))
    message.success(`生成 ${r.count} 条候选（尚未入库），核对并编辑后点「采纳所选」`)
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
      origin: 'ai', verified: false,
    })
    chosen.forEach(c => { c.adopted = true; c.checked = false })
    message.success(`已入库 ${r.saved} 句${r.duplicates ? `，跳过重复 ${r.duplicates} 句` : ''}（标记 AI 待核，可点句子「AI 核对」）`)
    await refreshAfterWrite()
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
    const r: any = await dailyApi.parsePreview(parseText.value, parseCatId.value || undefined)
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
      origin: 'import', verified: parseVerified.value,
    })
    chosen.forEach(c => { c.adopted = true; c.checked = false })
    message.success(`导入成功 ${r.saved} 句${r.duplicates ? `，跳过重复 ${r.duplicates} 句` : ''}`)
    await refreshAfterWrite()
  } catch {} finally { adoptingParse.value = false }
}

/* ---------------- 偏好与提示词 ---------------- */
const prefsForm = reactive({ genEvery: 4, commentEnabled: true, autoCheckDaily: 2 })
const savingPrefs = ref(false)
const prompts = ref<any[]>([])

const PROMPT_INPUT_NOTES: Record<string, string> = {
  daily_generate: '用户消息（user）传入：目标分类、分类说明、本次需要条数（1–3）、本次补充要求（仅填写时）、已有角色与条数（按条数升序）、最近刚写过的角色、本类最近 500 句队列。上方 system 原文原样调用，不在代码中拼接额外规则。',
  daily_check: '用户消息（user）传入：待核对清单 JSON（含 id、text、character、source）。返回 id 匹配的条目才更新核验状态，未返回结论的条目不误标。',
  daily_comment: '用户消息（user）传入：台词原文、角色/作者、出处。结果缓存到当次出句记录，刷新页面不重复调用模型。',
  daily_parse: '用户消息（user）传入：你粘贴的原文全文（单次上限 12000 字）。只预览不落库，采纳时才批量入库。',
}

async function loadPrefsAndPrompts() {
  try {
    const p = await dailyApi.prefs()
    prefsForm.genEvery = p.genEvery; prefsForm.commentEnabled = p.commentEnabled; prefsForm.autoCheckDaily = p.autoCheckDaily
  } catch {}
  try { prompts.value = await dailyApi.prompts() } catch {}
}

async function savePrefs() {
  if (savingPrefs.value) return
  savingPrefs.value = true
  try {
    await dailyApi.savePrefs({ ...prefsForm })
    message.success('出句偏好已保存（对当前账号生效）')
  } catch {} finally { savingPrefs.value = false }
}

async function refreshAfterWrite(emitSaved = true) {
  await Promise.all([loadCategories(), loadLines()])
  if (emitSaved) emit('saved')
}

watch(() => props.show, (v) => {
  if (!v) return
  loadCategories().then(() => {
    if (!genForm.categoryId) genForm.categoryId = genCatOptions.value[0]?.value
    if (!parseCatId.value) parseCatId.value = categories.value[0]?.id
  })
  loadLines()
  loadPrefsAndPrompts()
})
watch(refreshTick, () => { if (props.show) { loadCategories(); loadLines() } })
</script>

<template>
  <NDrawer v-model:show="visible" width="940" placement="right">
    <NDrawerContent closable>
      <template #header>
        <div>
          <div style="font-family: var(--font-serif); font-size: 18px; font-weight: 700">句库与每日一句管理</div>
          <div class="muted-sm" style="margin-top: 4px">全局共享句库 · 今日句与换一句记录按账号独立</div>
        </div>
      </template>

      <NTabs v-model:value="activeTab" type="line" animated>
        <!-- 1. 句子库 + 分类 -->
        <NTabPane name="library" tab="句子库（含分类）">
          <div class="dl-section-head">
            <div>
              <span style="font-weight: 600">分类管理</span>
              <span class="muted-sm" style="margin-left: 8px">关闭「启用」后不再参与换一句；AI 补句仅限开启「允许 AI 补句」的分类</span>
            </div>
            <NButton v-if="canWrite" size="small" type="primary" secondary :loading="loadingCats" @click="openCatModal()">新建分类</NButton>
          </div>

          <div class="dl-cat-list">
            <div v-for="c in categories" :key="c.id" class="dl-cat-card">
              <div class="dl-cat-top">
                <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap">
                  <strong>{{ c.label }}</strong>
                  <NTag v-if="!c.enabled" size="small" type="default" :bordered="false">已停用</NTag>
                  <span class="muted-sm">{{ c.lineCount }} 句 · 待核 {{ c.pendingCount }}</span>
                </div>
                <NSpace :size="14" align="center">
                  <span class="muted-sm">启用 <NSwitch size="small" :value="c.enabled" :disabled="!canWrite" @update:value="(v: boolean) => quickToggleCat(c, 'enabled', v)" /></span>
                  <NTooltip :disabled="c.code !== 'real'" placement="top">
                    <template #trigger>
                      <span class="muted-sm">允许 AI 补句 <NSwitch size="small" :value="c.allowGen" :disabled="!canWrite || c.code === 'real'" @update:value="(v: boolean) => quickToggleCat(c, 'allowGen', v)" /></span>
                    </template>
                    内置保护：真实语录不参与 AI 生成
                  </NTooltip>
                </NSpace>
              </div>
              <div v-if="c.descr" class="muted-sm" style="margin-top: 6px">{{ c.descr }}</div>
              <div class="dl-cat-bottom">
                <div class="muted-sm">
                  <template v-if="canWrite">{{ c.canDelete ? '当前为空分类，可删除并可撤回' : c.deleteReason }}</template>
                  <template v-else>只读浏览</template>
                </div>
                <NSpace v-if="canWrite" :size="6">
                  <NButton size="tiny" secondary @click="openCatModal(c)">编辑</NButton>
                  <NButton size="tiny" type="error" quaternary :disabled="!c.canDelete" @click="removeCategory(c)">删除</NButton>
                </NSpace>
              </div>
            </div>
          </div>

          <NCard size="small" :bordered="false" style="background: var(--paper-bg-soft); margin-top: 16px">
            <div class="dl-filter-bar">
              <NSelect v-model:value="filterCat" clearable placeholder="全部分类" :options="categories.map(c => ({ label: c.label, value: c.id }))" style="width: 160px" size="small" />
              <NSelect v-model:value="filterStatus" size="small" style="width: 118px" :options="[{ label: '全部状态', value: 'all' }, { label: '已核', value: 'verified' }, { label: '待核', value: 'pending' }]" />
              <NSelect v-model:value="filterOrigin" size="small" style="width: 132px" :options="[{ label: '全部来源', value: 'all' }, ...Object.entries(ORIGIN_LABELS).map(([value, label]) => ({ label, value }))]" />
              <NInput v-model:value="keyword" size="small" clearable placeholder="搜索句子/角色/出处/标签" style="width: 210px" @keyup.enter="searchLines" @clear="searchLines" />
              <NButton size="small" secondary @click="searchLines">查询</NButton>
              <NSpace style="margin-left: auto" :size="6">
                <NButton v-if="canWrite && canAi" size="small" secondary :loading="batchChecking" @click="checkBatch">批量 AI 核对</NButton>
                <NButton v-if="canWrite" size="small" type="primary" @click="openLineModal()">新建句子</NButton>
              </NSpace>
            </div>
          </NCard>

          <div style="margin-top: 12px" :class="{ 'dl-loading-dim': loadingLines }">
            <div v-if="!linesState.items.length && !loadingLines"><NEmpty description="没有符合条件的句子" size="small" /></div>
            <div v-for="l in linesState.items" :key="l.id" class="dl-line-card">
              <div class="dl-line-meta">
                <NSpace :size="6" align="center">
                  <NTag size="small" :type="ORIGIN_TYPES[l.origin] || 'default'" :bordered="false">{{ ORIGIN_LABELS[l.origin] || l.origin }}</NTag>
                  <NTag size="small" :type="l.verified ? 'success' : 'warning'" :bordered="false">{{ l.verified ? '已核' : '待核' }}</NTag>
                  <span class="muted-sm">{{ l.categoryLabel }}<template v-if="l.tags"> · {{ l.tags }}</template></span>
                </NSpace>
                <NSpace v-if="canWrite" :size="4">
                  <NButton v-if="canAi" size="tiny" text type="info" :loading="checkingLineId === l.id" @click="checkOne(l)">{{ l.verified ? '复核' : 'AI 核对' }}</NButton>
                  <NButton v-if="!l.verified" size="tiny" text type="success" @click="markVerified(l, true)">标为已核</NButton>
                  <NButton v-else size="tiny" text @click="markVerified(l, false)">标待核</NButton>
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

          <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 12px; flex-wrap: wrap; gap: 8px">
            <span class="muted-sm">共 {{ linesState.total }} 条（全库 {{ linesState.totalAll }} 句 · 待核 {{ linesState.pendingAll }} 句）</span>
            <NPagination :page="page" :page-size="pageSize" :item-count="linesState.total" @update:page="(p: number) => { page = p; loadLines() }" />
          </div>
        </NTabPane>

        <!-- 2. AI 补句与导入 -->
        <NTabPane v-if="canWrite && canAi" name="studio" tab="AI 补句与导入">
          <NGrid cols="1 l:2" x-gap="16" y-gap="16" responsive="screen">
            <NGridItem>
              <NCard size="small" title="AI 补句候选（先预览，采纳才入库）">
                <NForm label-placement="top" size="small">
                  <NFormItem label="目标分类（仅限开启「允许 AI 补句」）">
                    <NSelect v-model:value="genForm.categoryId" :options="genCatOptions" placeholder="选择目标分类" />
                  </NFormItem>
                  <NFormItem label="本次生成条数（1–3，与提示词约定一致）">
                    <NInputNumber v-model:value="genForm.count" :min="1" :max="3" style="width: 100%" />
                  </NFormItem>
                  <NFormItem label="本次补充要求（可选，原样作为「本次补充要求」传给模型）">
                    <NInput v-model:value="genForm.theme" placeholder="例如：这次多补冷门法师/边路角色，避免热门老角色" />
                  </NFormItem>
                </NForm>
                <NButton type="primary" block :loading="genLoading" :disabled="genLoading" @click="runGenPreview">生成候选预览（不落库）</NButton>

                <div v-if="genCandidates.length" style="margin-top: 14px">
                  <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
                    <NSpace :size="10"><NCheckbox @update:value="toggleAllGen">全选未入库</NCheckbox><span class="muted-sm">已选 {{ genSelectedCount }} 条</span></NSpace>
                    <NButton size="small" type="success" :disabled="!genSelectedCount" :loading="adoptingGen" @click="adoptGen">采纳所选（标待核）</NButton>
                  </div>
                  <div v-for="(c, i) in genCandidates" :key="i" class="dl-cand-card" :class="{ 'dl-cand-done': c.adopted || c.exists }">
                    <div style="display:flex; justify-content:space-between; gap:8px; align-items:center">
                      <NCheckbox v-model:checked="c.checked" :disabled="c.exists || c.adopted">
                        <span class="muted-sm">{{ c.adopted ? '已采纳入库' : (c.exists ? '句库中已存在，已自动跳过' : '待采纳（可编辑下方文本）') }}</span>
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
              <NCard size="small" title="原文拆条导入（可导入真实语录或台词）">
                <NForm label-placement="top" size="small">
                  <NFormItem label="归入分类">
                    <NSelect v-model:value="parseCatId" :options="allCatOptions" placeholder="选择分类" />
                  </NFormItem>
                  <NFormItem label="原文文本（AI 提示词从提示词治理 daily_parse 读取）">
                    <NInput v-model:value="parseText" type="textarea" :autosize="{ minRows: 6, maxRows: 10 }" placeholder="粘贴原文、台词清单或书籍段落；AI 失败会直接报错，不再静默按标点乱拆" />
                  </NFormItem>
                </NForm>
                <div style="display:flex; align-items:center; justify-content:space-between; gap:10px">
                  <span class="muted-sm">导入后标为已核 <NSwitch v-model:value="parseVerified" size="small" /></span>
                  <NButton type="primary" :loading="parseLoading" :disabled="parseLoading" @click="runParsePreview">AI 解析预览（不落库）</NButton>
                </div>

                <div v-if="parseCandidates.length" style="margin-top: 14px">
                  <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
                    <span class="muted-sm">已选 {{ parseSelectedCount }} 条</span>
                    <NButton size="small" type="success" :disabled="!parseSelectedCount" :loading="adoptingParse" @click="adoptParse">采纳所选导入</NButton>
                  </div>
                  <div v-for="(c, i) in parseCandidates" :key="i" class="dl-cand-card" :class="{ 'dl-cand-done': c.adopted || c.exists }">
                    <NCheckbox v-model:checked="c.checked" :disabled="c.exists || c.adopted">
                      <span class="muted-sm">{{ c.adopted ? '已导入' : (c.exists ? '句库已存在，跳过' : '待导入') }}</span>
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

        <!-- 3. 偏好与提示词 -->
        <NTabPane name="prefs" tab="偏好与提示词">
          <NCard size="small" title="我的出句偏好（按当前账号隔离保存）">
            <NForm label-placement="top" size="small">
              <NFormItem label="换一句每 N 次触发一次 AI 现写并入库（0 = 关闭自动 AI 出句，仅抽句库）">
                <NInputNumber v-model:value="prefsForm.genEvery" :min="0" :max="20" style="width: 200px" />
              </NFormItem>
              <div class="muted-sm" style="margin: -8px 0 14px">为避免污染公共句库，自动 AI 入库仅对拥有「内容写入 content:write」权限的账号生效；其余账号换一句只从共享句库去重抽取。</div>
              <NFormItem label="每次出句生成 AI 短评（取提示词 daily_comment，结果缓存当次记录）">
                <NSwitch v-model:value="prefsForm.commentEnabled" />
              </NFormItem>
              <NFormItem label="每日首次出句后台自动核对「待核」句子数量（0 = 关闭，单批最多 10 条）">
                <NInputNumber v-model:value="prefsForm.autoCheckDaily" :min="0" :max="10" style="width: 200px" />
              </NFormItem>
              <NButton type="primary" size="small" :loading="savingPrefs" @click="savePrefs">保存我的偏好</NButton>
            </NForm>
          </NCard>

          <div style="display:flex; justify-content:space-between; align-items:center; margin: 18px 0 10px">
            <div>
              <strong>本功能生效中的 AI 提示词（只读）</strong>
              <div class="muted-sm">以下 4 个槽位均来自「提示词治理」当前生效版本，系统提示词原样传给模型，不做隐藏拼接</div>
            </div>
            <NButton v-if="(auth.user?.permissions || []).includes('system:admin')" size="small" type="primary" quaternary @click="visible = false; router.push({ path: '/ai/prompts', query: { slot: prompts[0]?.slotKey || 'daily_generate' } })">去提示词治理 →</NButton>
          </div>
          <NCard v-for="p in prompts" :key="p.slotKey" size="small" :title="p.title + '（' + p.slotKey + '）'" style="margin-bottom: 10px">
            <template v-if="(auth.user?.permissions || []).includes('system:admin')" #header-extra>
              <NButton size="tiny" text type="primary" @click="visible = false; router.push({ path: '/ai/prompts', query: { slot: p.slotKey } })">编辑此提示词 →</NButton>
            </template>
            <pre class="dl-prompt-pre">{{ p.content }}</pre>
            <div class="muted-sm" style="margin-top: 8px">{{ PROMPT_INPUT_NOTES[p.slotKey] }}</div>
          </NCard>
        </NTabPane>
      </NTabs>

      <!-- 分类编辑弹窗 -->
      <NModal v-model:show="catModalShow" preset="card" :title="catForm.id ? '编辑分类' : '新建分类'" style="width: min(520px, 94vw)">
        <NForm label-placement="top">
          <NFormItem label="分类名称"><NInput v-model:value="catForm.label" placeholder="例如：英雄联盟 / 鲁迅杂文" /></NFormItem>
          <NFormItem label="分类说明（作为 user 消息「分类说明」传给生成模型）"><NInput v-model:value="catForm.descr" type="textarea" :autosize="{ minRows: 2, maxRows: 4 }" /></NFormItem>
          <NSpace size="large" style="margin-bottom: 12px">
            <span>启用 <NSwitch v-model:value="catForm.enabled" /></span>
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
      <NModal v-model:show="lineModalShow" preset="card" :title="lineForm.id ? '编辑句子' : '手动新建句子'" style="width: min(620px, 95vw)">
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
  </NDrawer>
</template>

<style scoped>
.dl-section-head { display: flex; justify-content: space-between; align-items: center; gap: 10px; margin-bottom: 10px; flex-wrap: wrap; }
.dl-cat-list { display: grid; grid-template-columns: repeat(auto-fill, minmax(400px, 1fr)); gap: 10px; }
.dl-cat-card { padding: 12px 14px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-card); }
.dl-cat-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
.dl-cat-bottom { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-top: 8px; flex-wrap: wrap; }
.dl-filter-bar { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.dl-line-card { padding: 12px 14px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-card); margin-bottom: 8px; }
.dl-line-meta { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 6px; }
.dl-line-text { font-family: var(--font-serif); font-size: 16px; line-height: 1.65; color: var(--ink-primary); }
.dl-cand-card { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 8px; margin-bottom: 8px; background: var(--paper-card); }
.dl-cand-done { opacity: .68; }
.dl-prompt-pre { margin: 0; white-space: pre-wrap; word-break: break-word; font-family: inherit; font-size: 13px; line-height: 1.7; color: var(--ink-secondary); }
.dl-loading-dim { opacity: .6; transition: opacity .15s; }
</style>
