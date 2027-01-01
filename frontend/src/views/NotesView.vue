<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NButton, NInput, NSelect, NTag, NSpin, NPagination, NEmpty, NTabs, NTab, NPopconfirm, useMessage, useDialog,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import AppIcon from '@/components/AppIcon.vue'
import MarkdownView from '@/components/MarkdownView.vue'
import MdEditor from '@/components/MdEditor.vue'
import CrossBankPickerModal from '@/components/CrossBankPickerModal.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import SubjectTag from '@/components/SubjectTag.vue'
import { noteApi, questionApi, bankApi } from '@/api'
import { SUBJECT_CODE_OPTIONS, subjectLabel } from '@/utils/subjectScope'
import { renderSubjectOption } from '@/utils/subjectRender'

/**
 * 笔记模块（从零设计）：
 * - 与题目绑定：每篇笔记有标题 + Markdown 正文，通过「关联题目」挂到至少 1 道题上，可同时挂多道题；
 * - 不属于任何空间：不读取 scope / 空间环境变量，没有文件夹与空间分组，切换空间后仍是同一份笔记；
 * - 不再有不挂题的独立笔记。
 */
const route = useRoute()
const router = useRouter()
const message = useMessage()
const dialog = useDialog()

const PAGE_SIZE = 12
const SORTS = [
  { label: '最近更新', value: 'updated_desc' },
  { label: '最近创建', value: 'created_desc' },
  { label: '按标题', value: 'title_asc' },
]

const loading = ref(false)
const overview = ref<any>({ total: 0, questionCount: 0, publicCount: 0 })
const items = ref<any[]>([])
const total = ref(0)
const page = ref(1)
const keyword = ref('')
const sort = ref('updated_desc')
const bankIds = ref<number[]>([])
const subject = ref<string | null>(SUBJECT_CODE_OPTIONS.some(o => o.value === route.query.subject) ? String(route.query.subject) : null)
const subjectOptions = computed(() => SUBJECT_CODE_OPTIONS.map(o => ({ label: o.label, value: o.value })))
const bankOptions = ref<any[]>([])
let banksLoaded = false
const selectedBankNames = computed(() => bankIds.value.map((id: number) => bankOptions.value.find((b: any) => Number(b.value) === Number(id))?.label || `#${id}`))
const qFilter = ref<{ id: number; qid?: string } | null>(null)

type Mode = 'list' | 'detail' | 'edit'
const mode = ref<Mode>('list')
const detail = ref<any | null>(null)
const detailLoading = ref(false)

const form = reactive({
  id: null as number | null,
  title: '',
  contentMd: '',
  linked: [] as any[],
})
const saving = ref(false)
const pickerShow = ref(false)

const qDetailId = ref<number | null>(null)
const showQDetail = ref(false)

const isNew = computed(() => mode.value === 'edit' && !form.id)

function plainText(s: any) {
  return String(s || '')
    .replace(/```[\s\S]*?```/g, ' ')
    .replace(/!\[[^\]]*\]\([^)]*\)(\{width:[^}]*\})?/g, ' ')
    .replace(/<img[^>]*>/gi, ' ')
    .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
    .replace(/<[^>]+>/g, ' ')
    .replace(/[#>*`~_|]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
}
function previewText(s: any) { return plainText(s).slice(0, 150) }
function stemBrief(s: any) { return plainText(s).slice(0, 80) }
function fmtTime(v: any) { return String(v || '').replace('T', ' ').slice(0, 16) }
function qTypeLabel(t?: string) { return t === 'choice' ? '选择题' : t === 'fill' ? '填空题' : '主观/综合题' }

// 本组件自身改写 URL 时记录下来，避免路由监听把用户正在编辑的表单重置
let selfWrittenQuery = ''
function serializeQuery(q: Record<string, any>) {
  return Object.keys(q)
    .filter(k => q[k] !== undefined && q[k] !== null && q[k] !== '')
    .sort()
    .map(k => `${k}=${Array.isArray(q[k]) ? q[k].join(',') : q[k]}`)
    .join('&')
}
function replaceUrl(query: Record<string, any> = {}) {
  selfWrittenQuery = serializeQuery(query)
  router.replace({ path: '/notes', query })
}

async function loadOverview() {
  try { overview.value = (await noteApi.overview()) || { total: 0, questionCount: 0 } } catch { /* ignore */ }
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

async function loadList(resetPage = false) {
  if (resetPage) page.value = 1
  loading.value = true
  try {
    const params: any = { keyword: keyword.value.trim() || undefined, subject: subject.value || undefined, sort: sort.value, page: page.value, size: PAGE_SIZE }
    if (qFilter.value?.id) params.questionId = qFilter.value.id
    if (bankIds.value.length) params.bankIds = bankIds.value.join(',')
    const res = await noteApi.list(params)
    items.value = res?.items || []
    total.value = res?.total || 0
  } catch (e: any) {
    message.error(e?.message || '读取笔记失败')
  } finally { loading.value = false }
}

async function refreshAll() {
  await Promise.all([loadOverview(), loadList()])
}

function goList() {
  mode.value = 'list'
  detail.value = null
  dialog.destroyAll()
  replaceUrl(qFilter.value?.id ? { questionId: String(qFilter.value.id) } : {})
  loadOverview(); loadList()
}

function clearQuestionFilter() {
  qFilter.value = null
  replaceUrl({})
  loadList(true)
}

async function openDetail(id: number) {
  if (!id) return
  detailLoading.value = true
  mode.value = 'detail'
  try {
    detail.value = await noteApi.detail(id)
    replaceUrl({ open: String(id) })
  } catch (e: any) {
    message.error(e?.message || '打开笔记失败')
    goList()
  } finally { detailLoading.value = false }
}

async function openNew(preset?: { id: number; qid?: string; subNo?: string; chapterName?: string; qType?: string; stemBrief?: string }) {
  form.id = null
  form.title = ''
  form.contentMd = ''
  form.linked = preset ? [{
    id: preset.id,
    qid: preset.qid || `#${preset.id}`,
    subNo: preset.subNo || '',
    chapterName: preset.chapterName || '',
    qType: preset.qType || '',
    stemBrief: preset.stemBrief || '',
  }] : []
  detail.value = null
  mode.value = 'edit'
  replaceUrl(preset ? { newFor: String(preset.id), qid: preset.qid || '' } : { new: '1' })
}

function openEdit() {
  if (!detail.value) return
  form.id = Number(detail.value.id)
  form.title = detail.value.title || ''
  form.contentMd = detail.value.contentMd || ''
  form.linked = (detail.value.linkedQuestions || []).map((q: any) => ({ ...q }))
  mode.value = 'edit'
  replaceUrl({ open: String(detail.value.id), edit: '1' })
}

function cancelEdit() {
  if (form.id && detail.value) {
    mode.value = 'detail'
    replaceUrl({ open: String(detail.value.id) })
  } else {
    goList()
  }
}

async function onPickQuestions(ids: number[]) {
  pickerShow.value = false
  if (!ids || !ids.length) return
  const exist = new Set(form.linked.map((x: any) => Number(x.id)))
  const addIds = ids.filter((id: number) => !exist.has(Number(id)))
  if (!addIds.length) { message.info('所选题目都已关联到本篇笔记'); return }
  const added: any[] = []
  // 并行读取题目详情：关联较多题目时避免逐个串行等待，导致用户以为「没反应」
  const details = await Promise.all(addIds.map((id: number) => questionApi.detail(id).catch(() => null)))
  for (const d of details as any[]) {
    if (!d) continue
    added.push({
      id: Number(d.id),
      qid: d.qid,
      subNo: d.subNo || '',
      chapterName: d.chapterName || '',
      qType: d.qType,
      stemBrief: stemBrief(d.stemMd),
    })
  }
  form.linked.push(...added)
  if (!added.length) message.error('所选题目读取失败，未关联成功；请刷新页面后重试')
  else if (added.length < addIds.length) message.warning('部分题目不可读，已跳过')
}

function removeLinked(id: number) {
  form.linked = form.linked.filter((x: any) => Number(x.id) !== Number(id))
}

async function save() {
  const content = form.contentMd || ''
  const title = form.title.trim()
  if (!title && !content.trim()) { message.warning('请填写笔记标题或正文'); return }
  if (!form.linked.length) { message.warning('笔记必须至少关联一道题目，请先点「关联题目」'); return }
  saving.value = true
  try {
    const res: any = await noteApi.save({
      id: form.id || undefined,
      title,
      contentMd: content,
      questionIds: form.linked.map((x: any) => Number(x.id)),
    })
    message.success(form.id ? '笔记已保存' : '笔记已创建并绑定到所选题目')
    detail.value = res
    form.id = Number(res.id)
    mode.value = 'detail'
    replaceUrl({ open: String(res.id) })
    await refreshAll()
  } catch (e: any) {
    message.error(e?.message || '保存笔记失败')
  } finally { saving.value = false }
}

function confirmDelete() {
  if (!detail.value) return
  const target = detail.value
  dialog.warning({
    title: `删除笔记「${target.title}」？`,
    content: '笔记正文与全部题目关联会被删除（不会删除题目本身），可在右上角「撤回」恢复。',
    positiveText: '删除笔记',
    negativeText: '取消',
    onPositiveClick: async () => {
      try {
        await noteApi.remove(Number(target.id))
        message.success('笔记已删除，可在右上角撤回恢复')
        mode.value = 'list'
        detail.value = null
        replaceUrl(qFilter.value?.id ? { questionId: String(qFilter.value.id) } : {})
        await refreshAll()
      } catch (e: any) { message.error(e?.message || '删除笔记失败') }
    },
  })
}

function openQuestion(id: number) {
  qDetailId.value = id
  showQDetail.value = true
}

async function handleRouteInit() {
  const q = route.query
  if (q.open) {
    await openDetail(Number(q.open))
    if (q.edit && detail.value) openEdit()
    return
  }
  if (q.newFor) {
    const qid = q.qid ? String(q.qid) : ''
    let preset: any = { id: Number(q.newFor), qid }
    try {
      const d: any = await questionApi.detail(Number(q.newFor))
      preset = { id: Number(d.id), qid: d.qid, subNo: d.subNo || '', chapterName: d.chapterName || '', qType: d.qType, stemBrief: stemBrief(d.stemMd) }
    } catch { /* 用 query 里的 qid 兜底 */ }
    await openNew(preset)
    return
  }
  if (q.questionId) {
    qFilter.value = { id: Number(q.questionId) }
    try {
      const d: any = await questionApi.detail(Number(q.questionId))
      qFilter.value.qid = d.qid
    } catch { /* ignore */ }
    loadList(true)
    return
  }
  if (q.new) { openNew(); return }
  if (q.keyword) { keyword.value = String(q.keyword) }
  // 浏览器前进/后退回到无参数地址时退回列表，避免停留在上一次的编辑/阅读视图
  if (mode.value !== 'list') { mode.value = 'list'; detail.value = null }
  loadList(true)
}

onMounted(async () => {
  ensureBanks()
  await loadOverview()
  await handleRouteInit()
})

// 从题卡抽屉 / 题目详情等外部入口跳转到 /notes?newFor=… 时，组件可能已挂载，
// 仅靠 onMounted 不会重新初始化，表现为「点了写笔记却没反应」；这里补上路由参数监听。
watch(() => serializeQuery(route.query as Record<string, any>), (q) => {
  if (q === selfWrittenQuery) return
  handleRouteInit()
})
</script>

<template>
  <div class="page-wrap note-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">笔记 · 题目笔记</h1>
        <div class="page-subtitle">
          每篇笔记都绑定在题目上：必须关联至少一道题，一篇笔记可同时关联多道题；不归属任何空间，切换空间后仍是同一份笔记。
        </div>
      </div>
      <div class="ph-ops">
        <span class="stat-pill">共 <b>{{ overview.total ?? 0 }}</b> 篇</span>
        <span class="stat-pill">覆盖 <b>{{ overview.questionCount ?? 0 }}</b> 道题</span>
        <NButton v-if="mode !== 'list'" size="small" secondary @click="goList">
          <template #icon><AppIcon name="ArrowLeft" :size="14" /></template>
          返回列表
        </NButton>
        <NButton size="small" type="primary" @click="openNew()">
          <template #icon><AppIcon name="SquarePen" :size="14" /></template>
          新建笔记
        </NButton>
      </div>
    </div>

    <!-- ============ 列表视图 ============ -->
    <template v-if="mode === 'list'">
      <div class="paper-card note-toolbar">
        <div class="nt-left">
          <NInput v-model:value="keyword" size="small" clearable placeholder="搜索笔记标题 / 正文" style="width: 300px" @keyup.enter="loadList(true)" @clear="loadList(true)">
            <template #prefix><AppIcon name="Search" :size="13" /></template>
          </NInput>
          <NSelect v-model:value="sort" size="small" :options="SORTS" style="width: 140px" @update:value="loadList(true)" />
          <NSelect v-model:value="subject" size="small" clearable placeholder="全部科目" :options="subjectOptions" :render-label="renderSubjectOption" style="width: 220px" @update:value="loadList(true)" />
          <NSelect :value="bankIds" size="small" multiple clearable filterable placeholder="按题库筛选（多选取交集）" :options="bankOptions" style="width: 250px" @update:value="(v: number[] | null) => { bankIds = v || []; loadList(true) }" @focus="ensureBanks" />
          <NTag v-if="bankIds.length" closable type="info" :bordered="false" @close="() => { bankIds = []; loadList(true) }">
            {{ bankIds.length === 1 ? `题库：${selectedBankNames[0]}` : `题库交集：${selectedBankNames.slice(0, 2).join(' ∩ ')}${selectedBankNames.length > 2 ? ` 等 ${selectedBankNames.length} 库` : ''}` }}
          </NTag>
          <NTag v-if="qFilter" closable type="info" :bordered="false" @close="clearQuestionFilter">
            只看关联题目 {{ qFilter.qid || ('#' + qFilter.id) }}
          </NTag>
        </div>
        <span class="muted-sm">{{ total }} 篇笔记</span>
      </div>

      <NSpin :show="loading">
        <div v-if="items.length" class="note-grid">
          <article v-for="n in items" :key="n.id" class="paper-card note-card" @click="openDetail(Number(n.id))">
            <div class="nc-head">
              <AppIcon name="NotebookPen" :size="15" class="nc-icon" />
              <h3 class="nc-title">{{ n.title }}</h3>
            </div>
            <div class="nc-qs">
              <span v-for="q in (n.linkedQuestions || []).slice(0, 3)" :key="q.id" class="q-chip">
                <SubjectTag v-if="q.subjectCode" :subject-code="q.subjectCode" size="tiny" class="q-sub-tag" />
                {{ q.qid }}<em v-if="q.chapterName"> · {{ q.chapterName }}</em>
              </span>
              <span v-if="(n.questionCount || 0) > 3" class="q-chip more">+{{ n.questionCount - 3 }}</span>
              <span v-if="!n.questionCount" class="q-chip more">暂无可读关联题</span>
            </div>
            <div v-if="n.coverImage" class="nc-cover">
              <img :src="n.coverImage" alt="笔记图片预览" loading="lazy" />
              <span v-if="(n.imageCount || 1) > 1" class="nc-cover-count">共 {{ n.imageCount }} 张图</span>
            </div>
            <p v-if="previewText(n.preview) || !n.coverImage" class="nc-preview">{{ previewText(n.preview) || '（正文为空）' }}</p>
            <div class="nc-foot">
              <span class="muted-sm" style="font-size:12px">{{ fmtTime(n.updatedAt) }} 更新</span>
              <span class="nc-more">阅读 <AppIcon name="ChevronRight" :size="13" /></span>
            </div>
          </article>
        </div>
        <AppEmpty
          v-else
          :description="subject ? `当前科目「${subjectLabel(subject)}」下没有关联笔记，可切换或清空科目筛选` : bankIds.length ? '当前所选题库（多选为交集）下没有关联笔记，可调整或清空题库筛选' : qFilter ? '这道题还没有关联笔记，点击右上角「新建笔记」写一篇会自动绑定本题' : '还没有题目笔记：在题卡「笔记」页写一篇，或点击右上角「新建笔记」并关联题目'"
          style="padding: 70px 0"
        />
      </NSpin>

      <div v-if="total > PAGE_SIZE" class="pager">
        <NPagination v-model:page="page" :item-count="total" :page-size="PAGE_SIZE" @update:page="loadList()" />
      </div>
    </template>

    <!-- ============ 阅读视图 ============ -->
    <template v-else-if="mode === 'detail'">
      <NSpin :show="detailLoading">
        <div v-if="detail" class="note-detail-wrap">
          <div class="paper-card note-reader">
            <div class="nr-head">
              <div class="nr-title-wrap">
                <h2 class="nr-title">{{ detail.title }}</h2>
                <div class="muted-sm" style="display:flex; align-items:center; gap:6px; flex-wrap:wrap">
                  <span>私人笔记</span>
                  <span>创建于 {{ fmtTime(detail.createdAt) }} · 最近更新 {{ fmtTime(detail.updatedAt) }}</span>
                </div>
              </div>
              <div class="nr-ops">
                <NButton size="small" secondary @click="openEdit">
                  <template #icon><AppIcon name="Pencil" :size="13" /></template>
                  编辑
                </NButton>
                <NButton size="small" ghost type="error" @click="confirmDelete">
                  <template #icon><AppIcon name="Trash2" :size="13" /></template>
                  删除
                </NButton>
              </div>
            </div>
            <div class="nr-divider" />
            <div class="nr-md">
              <MarkdownView v-if="String(detail.contentMd || '').trim()" :text="detail.contentMd" />
              <div v-else class="muted-sm">（本篇笔记正文为空）</div>
            </div>
            <div class="muted-sm" style="margin-top:14px; font-size:12px">私人笔记：仅你自己可见；所有笔记都绑定在题目上，可在题目详情的「笔记」页直接查看与编辑。</div>
          </div>

          <aside class="note-linked paper-card">
            <div class="nl-title">关联题目 <span class="muted-sm">{{ detail.linkedQuestions?.length || 0 }} 道</span></div>
            <div class="nl-hint muted-sm">这篇笔记绑定在这些题目上；点击任意题目可查看原题。</div>
            <div v-if="(detail.linkedQuestions || []).length" class="nl-list">
              <button v-for="q in detail.linkedQuestions" :key="q.id" type="button" class="nl-item" @click="openQuestion(Number(q.id))">
                <div class="nl-top">
                  <b>{{ q.qid }}</b>
                  <NTag v-if="q.subNo" size="tiny" :bordered="false">小题 {{ q.subNo }}</NTag>
                  <NTag size="tiny" :bordered="false" type="info">{{ qTypeLabel(q.qType) }}</NTag>
                  <span v-if="q.chapterName" class="muted-sm nl-chapter">{{ q.chapterName }}</span>
                </div>
                <div class="nl-stem">{{ q.stemBrief || '（点击查看题干）' }}</div>
                <div class="nl-go">查看原题 <AppIcon name="ArrowUp" :size="12" style="transform: rotate(45deg)" /></div>
              </button>
            </div>
            <div v-else class="muted-sm">暂无可读的关联题目</div>
            <NButton v-if="detail.mine" size="small" secondary block style="margin-top: 12px" @click="openEdit">
              <template #icon><AppIcon name="Link2" :size="13" /></template>
              编辑关联题目
            </NButton>
          </aside>
        </div>
      </NSpin>
    </template>

    <!-- ============ 新建 / 编辑视图 ============ -->
    <template v-else-if="mode === 'edit'">
      <div class="paper-card note-editor">
        <div class="ne-head">
          <h2 class="ne-title">{{ isNew ? '新建笔记' : '编辑笔记' }}</h2>
          <span class="muted-sm">笔记必须至少关联一道题，可同时关联多道题</span>
        </div>
        <div class="ne-field">
          <div class="ne-label">标题</div>
          <NInput v-model:value="form.title" maxlength="200" show-count placeholder="笔记标题（留空则保存时自动取正文首行）" />
        </div>
        <div class="ne-field">
          <div class="ne-label">关联题目 <span class="req">*</span> <span class="muted-sm">已关联 {{ form.linked.length }} 道</span></div>
          <div class="linked-box">
            <div v-if="form.linked.length" class="linked-list">
              <div v-for="q in form.linked" :key="q.id" class="linked-item">
                <b>{{ q.qid }}</b>
                <NTag v-if="q.subNo" size="tiny" :bordered="false">小题 {{ q.subNo }}</NTag>
                <NTag v-if="q.qType" size="tiny" :bordered="false" type="info">{{ qTypeLabel(q.qType) }}</NTag>
                <span v-if="q.chapterName" class="muted-sm">{{ q.chapterName }}</span>
                <span class="li-stem">{{ q.stemBrief || '' }}</span>
                <button type="button" class="li-x" title="取消关联这道题" @click="removeLinked(Number(q.id))"><AppIcon name="X" :size="13" /></button>
              </div>
            </div>
            <div v-else class="muted-sm" style="padding: 4px 0">还没有关联题目，点下方按钮从题库选择（至少 1 道）。</div>
            <NButton size="small" secondary @click="pickerShow = true">
              <template #icon><AppIcon name="Plus" :size="13" /></template>
              关联题目
            </NButton>
          </div>
        </div>
        <div class="ne-field">
          <div class="ne-label">正文（Markdown，支持公式与图片）</div>
          <MdEditor v-model="form.contentMd" height="460px" default-preview />
        </div>
        <div class="ne-foot">
          <NButton size="small" @click="cancelEdit">取消</NButton>
          <NButton size="small" type="primary" :loading="saving" @click="save">{{ isNew ? '保存并绑定题目' : '保存修改' }}</NButton>
        </div>
      </div>
    </template>

    <CrossBankPickerModal v-model:show="pickerShow" title="选择要关联的题目（可跨题库多选）" @pick="onPickQuestions" />
    <QuestionDetailDrawer v-model:show="showQDetail" :question-id="qDetailId" />
  </div>
</template>

<style scoped>
.ph-ops { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.stat-pill { font-size: 12px; color: var(--ink-secondary); padding: 3px 10px; border-radius: 99px; background: var(--paper-bg-soft); }
.stat-pill b { color: var(--brand); font-size: 13px; }

.note-toolbar { padding: 11px 14px; margin-bottom: 12px; display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.nt-left { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.note-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(330px, 1fr)); gap: 14px; }
.note-card { padding: 15px 16px 11px; cursor: pointer; display: flex; flex-direction: column; gap: 9px; transition: box-shadow .18s, transform .18s; min-height: 188px; }
.note-card:hover { transform: translateY(-2px); box-shadow: 0 10px 26px rgba(20, 50, 42, .1); }
.nc-head { display: flex; align-items: flex-start; gap: 7px; }
.nc-icon { color: var(--brand); flex-shrink: 0; margin-top: 3px; }
.nc-title { margin: 0; font-size: 15.5px; font-family: var(--font-serif); color: var(--ink-primary); line-height: 1.45; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.nc-qs { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
.q-chip { font-size: 11px; padding: 1px 8px; border-radius: 99px; background: color-mix(in srgb, var(--brand) 10%, transparent); color: var(--brand); white-space: nowrap; display: inline-flex; align-items: center; gap: 4px; }
.q-sub-tag { margin-right: 1px; }
.q-chip em { font-style: normal; opacity: .75; }
.q-chip.more { background: var(--paper-bg-soft); color: var(--ink-muted); }
.nc-cover { position: relative; border-radius: 9px; overflow: hidden; height: 136px; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); flex-shrink: 0; }
.nc-cover img { width: 100%; height: 100%; object-fit: cover; object-position: top center; display: block; transition: transform .22s ease; }
.note-card:hover .nc-cover img { transform: scale(1.035); }
.nc-cover-count { position: absolute; right: 7px; bottom: 7px; font-size: 11px; padding: 1px 7px; border-radius: 99px; background: rgba(0, 0, 0, .62); color: #fff; backdrop-filter: blur(4px); }
.nc-preview { margin: 0; flex: 1; font-size: 12.5px; line-height: 1.7; color: var(--ink-secondary); display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
.nc-foot { display: flex; align-items: center; justify-content: space-between; padding-top: 8px; border-top: 1px dashed var(--border-soft); }
.note-tabs-bar { margin-bottom: 4px; }
.note-tabs-bar :deep(.n-tabs-tab-pad) { padding-top: 4px !important; padding-bottom: 8px !important; }
.nc-author { font-size: 12px; margin-top: -4px; }
.nc-stats { display: inline-flex; align-items: center; gap: 10px; font-size: 11.5px; }
.nc-stat { display: inline-flex; align-items: center; gap: 3px; }
.nc-stat.liked { color: var(--brand); font-weight: 700; }
.nc-more { display: inline-flex; align-items: center; gap: 2px; font-size: 12px; color: var(--brand); font-weight: 600; }
.nr-social { margin-top: 22px; padding-top: 16px; border-top: 1px solid var(--border-soft); }
.nr-private-hint { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; font-size: 12.5px; padding: 4px 0; }
.pager { display: flex; justify-content: center; padding: 16px 0 4px; }

.note-detail-wrap { display: grid; grid-template-columns: minmax(0, 1fr) 300px; gap: 16px; align-items: start; }
@media (max-width: 1080px) { .note-detail-wrap { grid-template-columns: 1fr; } }
.note-reader { padding: 20px 24px 26px; min-height: 320px; }
.nr-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.nr-title { margin: 0 0 5px; font-family: var(--font-serif); font-size: 21px; color: var(--ink-primary); line-height: 1.4; }
.nr-ops { display: flex; gap: 8px; flex-shrink: 0; }
.nr-divider { height: 1px; background: var(--border-soft); margin: 14px 0 16px; }
.nr-md { font-size: 14px; line-height: 1.85; }

.note-linked { padding: 15px 14px; position: sticky; top: 12px; }
.nl-title { font-size: 14px; font-weight: 700; color: var(--ink-primary); display: flex; align-items: baseline; gap: 8px; }
.nl-hint { margin: 5px 0 10px; line-height: 1.6; }
.nl-list { display: flex; flex-direction: column; gap: 8px; }
.nl-item { text-align: left; border: 1px solid var(--border-soft); border-radius: 9px; background: var(--paper-bg); padding: 9px 10px; cursor: pointer; display: flex; flex-direction: column; gap: 4px; transition: border-color .15s, background .15s; width: 100%; }
.nl-item:hover { border-color: var(--brand); background: var(--paper-card-hover); }
.nl-top { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.nl-top b { color: var(--brand); font-size: 13px; }
.nl-chapter { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 110px; }
.nl-stem { font-size: 12px; color: var(--ink-secondary); line-height: 1.55; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.nl-go { font-size: 11.5px; color: var(--brand); display: inline-flex; align-items: center; gap: 2px; font-weight: 600; }

.note-editor { padding: 18px 22px 20px; }
.ne-head { display: flex; align-items: baseline; gap: 12px; flex-wrap: wrap; margin-bottom: 14px; }
.ne-title { margin: 0; font-family: var(--font-serif); font-size: 19px; color: var(--ink-primary); }
.ne-field { margin-bottom: 16px; }
.ne-label { font-size: 12.5px; font-weight: 600; color: var(--ink-secondary); margin-bottom: 7px; }
.req { color: #c0392b; font-weight: 700; }
.linked-box { border: 1px dashed var(--border-soft); border-radius: 10px; padding: 10px 12px; background: var(--paper-bg); display: flex; flex-direction: column; gap: 9px; align-items: flex-start; }
.linked-list { display: flex; flex-direction: column; gap: 6px; width: 100%; }
.linked-item { display: flex; align-items: center; gap: 7px; padding: 6px 9px; border-radius: 7px; background: var(--paper-card); border: 1px solid var(--border-soft); font-size: 12.5px; }
.linked-item b { color: var(--brand); flex-shrink: 0; }
.li-stem { flex: 1; min-width: 0; color: var(--ink-secondary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.li-x { border: none; background: transparent; color: var(--ink-muted); cursor: pointer; padding: 2px; border-radius: 4px; display: inline-flex; flex-shrink: 0; }
.li-x:hover { color: #c0392b; background: var(--paper-bg-soft); }
.ne-foot { display: flex; justify-content: flex-end; gap: 8px; }
</style>