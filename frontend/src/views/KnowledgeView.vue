<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NButton, NInput, NModal, NForm, NFormItem, NSwitch, NSelect, NTag, NSpin, NSpace, useMessage, NPopconfirm, NDrawer, NDrawerContent,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { opsApi } from '@/api'
import MarkdownView from '@/components/MarkdownView.vue'
import MdEditor from '@/components/MdEditor.vue'
import AppIcon from '@/components/AppIcon.vue'
import { useSpaceParam } from '@/utils/spaceEnv'

const route = useRoute()
const router = useRouter()
const message = useMessage()

const loading = ref(false)
const list = ref<any[]>([])
const selectedId = ref<number | null>(null)
const kw = ref('')
const catParam = useSpaceParam('cat', '')
const catFilter = ref<string | null>(catParam.value || null)
const collapsedCats = ref<Record<string, boolean>>({})
const mobileListOpen = ref(false)

const editing = ref(false)
const saving = ref(false)
const form = ref<{ id?: number; title: string; category: string; space_key: string; contentMd: string; pinned: boolean }>({
  title: '', category: '我的笔记', space_key: 'kb', contentMd: '', pinned: false,
})

const spaceFilter = computed(() => {
  const s = String(route.query.space || '')
  return s && s !== 'all' ? s : null
})
const spaceDocs = computed(() => {
  if (!spaceFilter.value) return list.value
  if (spaceFilter.value === '408') return list.value.filter(d => d.space_key === '408')
  if (spaceFilter.value === 'math') return list.value.filter(d => d.space_key === 'math')
  return list.value.filter(d => (d.space_key || 'kb') === spaceFilter.value)
})
const selected = computed(() => spaceDocs.value.find(d => d.id === selectedId.value) || spaceDocs.value[0] || null)
const categories = computed(() => {
  const m = new Map<string, number>()
  for (const d of spaceDocs.value) {
    const c = d.category || '未分类'
    m.set(c, (m.get(c) || 0) + 1)
  }
  return Array.from(m.entries()).map(([name, count]) => ({ name, count }))
})
const filtered = computed(() => {
  const k = kw.value.trim().toLowerCase()
  return spaceDocs.value.filter(d => {
    if (catFilter.value && (d.category || '未分类') !== catFilter.value) return false
    if (k && !(String(d.title).toLowerCase().includes(k) || String(d.content_md).toLowerCase().includes(k))) return false
    return true
  })
})
const groupedDocs = computed(() => {
  const out: { name: string; docs: any[] }[] = []
  const catOrder = categories.value.map(c => c.name)
  for (const cat of catOrder) {
    const docs = filtered.value.filter(d => (d.category || '未分类') === cat)
    if (docs.length) out.push({ name: cat, docs })
  }
  return out
})
const catOptions = computed(() => categories.value.map(c => ({ label: c.name, value: c.name })))

async function load(keepId?: number) {
  loading.value = true
  try {
    list.value = await opsApi.kb()
    const target = keepId || selectedId.value
    selectedId.value = (target && list.value.some(d => d.id === target)) ? target : (list.value[0]?.id || null)
  } catch (e: any) { message.error(e?.message || '加载知识库失败') } finally { loading.value = false }
}

function startCreate() {
  form.value = { title: '', category: catFilter.value || '我的笔记', space_key: spaceFilter.value || 'kb', contentMd: '', pinned: false }
  editing.value = true
}
function startEdit(doc: any) {
  form.value = { id: doc.id, title: doc.title, category: doc.category || '默认分类', space_key: doc.space_key || 'kb', contentMd: doc.content_md, pinned: !!doc.pinned }
  editing.value = true
}
const findKw = ref('')
const replaceKw = ref('')
const findMsg = ref('')
function doFindNext() {
  if (!findKw.value) { findMsg.value = '请输入查找内容'; return }
  const cnt = form.value.contentMd.split(findKw.value).length - 1
  findMsg.value = cnt > 0 ? `共找到 ${cnt} 处匹配` : '未找到匹配内容'
}
function doReplaceAll() {
  if (!findKw.value) { message.warning('请输入查找内容'); return }
  const parts = form.value.contentMd.split(findKw.value)
  const cnt = parts.length - 1
  if (cnt === 0) { findMsg.value = '未找到可替换内容'; return }
  form.value.contentMd = parts.join(replaceKw.value)
  findMsg.value = `已替换 ${cnt} 处`
}

function closeEditor() { editing.value = false }

async function save() {
  if (!form.value.title.trim()) { message.warning('请填写笔记标题'); return }
  saving.value = true
  try {
    const saved = await opsApi.saveKb(form.value)
    message.success('笔记已保存')
    editing.value = false
    await load(saved?.id || form.value.id)
  } finally { saving.value = false }
}

async function removeDoc(doc: any) {
  await opsApi.deleteKb(doc.id)
  message.success('笔记已删除')
  editing.value = false
  await load()
}

const fileInput = ref<HTMLInputElement | null>(null)
async function onPickImg(e: Event) {
  const f = (e.target as HTMLInputElement).files?.[0]
  if (!f) return
  try {
    const r = await opsApi.upload(f, 'kb-notes')
    form.value.contentMd += `\n\n![${f.name}](${r.url})\n`
    message.success('图片已插入笔记正文')
  } catch (err: any) { message.error(err?.message || '上传失败') }
  if (fileInput.value) fileInput.value.value = ''
}

function selectDoc(d: any) {
  selectedId.value = d.id
  mobileListOpen.value = false
}

function setCatFilter(c: string | null) {
  catFilter.value = c
  const q: Record<string, any> = { ...route.query }
  if (c) q.cat = c
  else delete q.cat
  router.replace({ path: route.path, query: q }).catch(() => {})
}
watch(() => route.query.space, () => {
  catFilter.value = catParam.value || null
  selectedId.value = null
}, { immediate: false })
watch(catParam, (v) => {
  const next = v || null
  if (catFilter.value !== next) catFilter.value = next
}, { immediate: false })
onMounted(() => load())
</script>

<template>
  <div class="page-wrap kb-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">我的笔记与知识库</h1>
        <div class="page-subtitle">已找回全部历史专题笔记（408易错点速记、数学8篇专题、英语模板与评分标准）、USER.md 学习档案与复盘日志；支持分类管理与 Markdown 自由编辑</div>
      </div>
      <NSpace>
        <NButton secondary @click="mobileListOpen = true" class="kb-mobile-btn">浏览全部 ({{ list.length }})</NButton>
        <NButton type="primary" @click="startCreate">
          <template #icon><AppIcon name="Plus" :size="15" /></template>新建笔记
        </NButton>
      </NSpace>
    </div>

    <NSpin :show="loading">
      <div class="kb-layout">
        <!-- 左侧分类 + 文档树 -->
        <aside class="kb-side paper-card">
          <div class="kb-search">
            <NInput v-model:value="kw" size="small" clearable placeholder="搜索标题或正文…">
              <template #prefix><AppIcon name="Search" :size="13" /></template>
            </NInput>
          </div>
          <div class="kb-cats-bar">
            <span class="kb-all" :class="{ on: !catFilter }" @click="setCatFilter(null)">{{ spaceFilter ? `${spaceFilter} 空间全部` : '全部分类' }} {{ spaceDocs.length }}</span>
            <NButton v-if="spaceFilter" size="tiny" quaternary style="margin-left:6px" @click="router.replace({ path: '/knowledge' })">查看全部空间笔记</NButton>
          </div>
          <div class="kb-cat-tags">
            <NTag
              v-for="c in categories" :key="c.name" size="tiny" round
              :bordered="false" :type="catFilter === c.name ? 'primary' : 'default'"
              style="cursor:pointer; margin:0 4px 4px 0"
              @click="setCatFilter(catFilter === c.name ? null : c.name)"
            >{{ c.name }} {{ c.count }}</NTag>
          </div>

          <div class="kb-tree">
            <div v-for="g in groupedDocs" :key="g.name" class="kb-cat-group">
              <div class="kb-cat-head" @click="collapsedCats[g.name] = !collapsedCats[g.name]">
                <AppIcon :name="collapsedCats[g.name] ? 'ChevronRight' : 'ChevronDown'" :size="13" />
                <span>{{ g.name }}</span>
                <em>{{ g.docs.length }}</em>
              </div>
              <template v-if="!collapsedCats[g.name]">
                <div
                  v-for="d in g.docs" :key="d.id"
                  class="kb-doc-item" :class="{ active: selectedId === d.id }"
                  :title="d.title" @click="selectDoc(d)"
                >
                  <AppIcon v-if="d.pinned" name="Pin" :size="11" style="flex-shrink:0; color:var(--accent)" />
                  <span class="kdi-title">{{ d.title }}</span>
                </div>
              </template>
            </div>
          </div>
        </aside>

        <!-- 右侧阅读 / 编辑区 -->
        <section class="kb-main paper-card">
          <!-- 编辑器 -->
          <div v-if="editing" class="kb-editor">
            <NForm label-placement="top" size="small">
              <div class="kb-form-grid">
                <NFormItem label="笔记标题" required>
                  <NInput v-model:value="form.title" placeholder="输入笔记标题" />
                </NFormItem>
                <NFormItem label="所属分类">
                  <NSelect v-model:value="form.category" :options="catOptions" filterable tag placeholder="选已有分类或输入新分类名" />
                </NFormItem>
                <NFormItem label="置顶显示">
                  <NSwitch v-model:value="form.pinned" />
                </NFormItem>
              </div>
            </NForm>
            <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px; flex-wrap:wrap; gap:8px">
              <span class="muted-sm">支持 Markdown、KaTeX 公式、撤销重做（Ctrl+Z / Ctrl+Y）、工具栏或粘贴/拖拽图片插入光标处</span>
              <div style="display:flex; gap:8px">
                <NButton size="small" @click="closeEditor">取消</NButton>
                <NButton size="small" type="primary" :loading="saving" @click="save">保存</NButton>
              </div>
            </div>
            <div style="display:flex; gap:6px; align-items:center; flex-wrap:wrap; margin-bottom:8px; padding:6px 10px; background:var(--paper-bg-soft); border-radius:6px">
              <NInput v-model:value="findKw" size="tiny" placeholder="查找内容" style="width:170px" @keyup.enter="doFindNext" />
              <NInput v-model:value="replaceKw" size="tiny" placeholder="替换为" style="width:170px" />
              <NButton size="tiny" secondary @click="doFindNext">统计匹配</NButton>
              <NButton size="tiny" secondary @click="doReplaceAll">全部替换</NButton>
              <span class="muted-sm">{{ findMsg }}</span>
            </div>
            <MdEditor v-model="form.contentMd" height="480px" />
          </div>

          <!-- 阅读器 -->
          <template v-else-if="selected">
            <div class="kb-reader-head">
              <div>
                <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap">
                  <NTag size="tiny" :bordered="false" type="primary">{{ selected.category }}</NTag>
                  <NTag v-if="selected.pinned" size="tiny" :bordered="false" type="warning">置顶</NTag>
                </div>
                <h2 class="kb-doc-title">{{ selected.title }}</h2>
                <div class="muted-sm">共 {{ String(selected.content_md || '').length }} 字 · 更新于 {{ String(selected.updated_at || '').slice(0, 16).replace('T', ' ') }}</div>
              </div>
              <NSpace>
                <NButton size="small" secondary type="primary" @click="startEdit(selected)">
                  <template #icon><AppIcon name="Pencil" :size="13" /></template>编辑
                </NButton>
                <NPopconfirm @positive-click="removeDoc(selected)">
                  <template #trigger><NButton size="small" type="error" ghost>删除</NButton></template>
                  确定删除「{{ selected.title }}」这篇笔记吗？（仅删知识库条目，原磁盘档案不受影响）
                </NPopconfirm>
              </NSpace>
            </div>
            <div class="kb-reader-body">
              <MarkdownView :text="selected.content_md" />
            </div>
          </template>
          <AppEmpty v-else description="点击左侧任意笔记阅读，或点击右上角新建笔记" style="padding:90px 0" />
        </section>
      </div>
    </NSpin>

    <!-- 窄屏浏览抽屉 -->
    <NDrawer v-model:show="mobileListOpen" placement="left" style="width:310px; max-width:calc(100vw - 90px)">
      <NDrawerContent title="全部笔记目录" closable>
        <NInput v-model:value="kw" size="small" clearable placeholder="搜索笔记…" style="margin-bottom:10px" />
        <div v-for="g in groupedDocs" :key="'m' + g.name" style="margin-bottom:10px">
          <div class="muted-sm" style="font-weight:700; margin:6px 0">{{ g.name }}</div>
          <div v-for="d in g.docs" :key="d.id" style="padding:6px 8px; cursor:pointer; border-radius:6px; font-size:13px" :style="{ background: selectedId === d.id ? 'var(--brand-soft)' : 'transparent' }" @click="selectDoc(d)">{{ d.title }}</div>
        </div>
      </NDrawerContent>
    </NDrawer>
  </div>
</template>

<style scoped>
.kb-layout { display: grid; grid-template-columns: 300px minmax(0, 1fr); gap: 16px; align-items: start; }
@media (max-width: 960px) {
  .kb-layout { grid-template-columns: minmax(0, 1fr); }
  .kb-side { display: none; }
  .kb-mobile-btn { display: inline-flex !important; }
}
.kb-mobile-btn { display: none; }
.kb-side { position: sticky; top: 76px; max-height: calc(100vh - 96px); display: flex; flex-direction: column; overflow: hidden; padding: 12px; }
.kb-search { flex-shrink: 0; }
.kb-cats-bar { margin-top: 10px; font-size: 12px; }
.kb-all { cursor: pointer; color: var(--ink-secondary); }
.kb-all.on { color: var(--brand); font-weight: 700; }
.kb-cat-tags { margin: 8px 0 6px; flex-shrink: 0; }
.kb-tree { overflow-y: auto; flex: 1; min-height: 0; padding-right: 4px; }
.kb-cat-group { margin-bottom: 4px; }
.kb-cat-head { display: flex; align-items: center; gap: 6px; padding: 7px 6px; font-size: 12.5px; font-weight: 700; color: var(--ink-primary); cursor: pointer; border-radius: 6px; }
.kb-cat-head:hover { background: var(--paper-bg-soft); }
.kb-cat-head em { font-style: normal; font-weight: 400; font-size: 11px; color: var(--ink-muted); margin-left: auto; }
.kb-doc-item { display: flex; align-items: center; gap: 5px; padding: 7px 8px 7px 24px; border-radius: 7px; cursor: pointer; font-size: 12.8px; color: var(--ink-secondary); }
.kb-doc-item:hover { background: var(--paper-bg-soft); color: var(--ink-primary); }
.kb-doc-item.active { background: var(--brand-soft); color: var(--brand); font-weight: 600; }
.kdi-title { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.kb-main { padding: 22px 26px; min-height: 70vh; }
.kb-reader-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; border-bottom: 1px solid var(--border-soft); padding-bottom: 14px; margin-bottom: 18px; flex-wrap: wrap; }
.kb-doc-title { font-family: var(--font-serif); font-size: 23px; margin: 8px 0 6px; color: var(--ink-primary); }
.kb-reader-body { font-size: 14.5px; line-height: 1.85; color: var(--ink-primary); }
.kb-form-grid { display: grid; grid-template-columns: 1fr 260px 90px; gap: 12px; align-items: center; }
@media (max-width: 800px) { .kb-form-grid { grid-template-columns: 1fr; } }
.kb-md-textarea :deep(textarea) { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 13px; line-height: 1.65; }
</style>
