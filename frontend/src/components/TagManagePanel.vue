<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSelect, NInputNumber, useMessage } from 'naive-ui'
import { questionApi } from '@/api'
import AppColorPicker from '@/components/AppColorPicker.vue'
import SortModeSelect from '@/components/SortModeSelect.vue'
import AppIcon from '@/components/AppIcon.vue'
import { sortByMode, pickSortOptions } from '@/utils/sortItems'
import { useSortMode } from '@/composables/useSortMode'
import { useDanger } from '@/composables/useDanger'
import { useAppStore } from '@/stores/app'

const emit = defineEmits<{ (e: 'changed'): void }>()
const message = useMessage()
const { dangerConfirm } = useDanger()
const appStore = useAppStore()
const canWrite = computed(() => true)


const tagCats = ref<any[]>([])
const tags = ref<any[]>([])
const loading = ref(false)
const kw = ref('')

const showCatModal = ref(false)
const catForm = ref<any>({ id: undefined, name: '', color: '#224d48', sortOrder: 10 })
const showTagModal = ref(false)
const tagForm = ref<any>({ id: undefined, name: '', categoryId: null, color: '' })
const tagSaving = ref(false)
const catSaving = ref(false)

async function loadTags() {
  loading.value = true
  try {
    const r = await questionApi.tagList()
    tagCats.value = r.categories || []
    tags.value = r.tags || []
  } finally { loading.value = false }
}

// 分类与标签排序：自定义顺序可拖拽分类调整 sortOrder，其它按拼音/标签数即时排序
const tagCatSort = useSortMode('tags.categories', 'manual')
const tagItemSort = useSortMode('tags.items', 'manual')
const tagCatSortOptions = pickSortOptions(
  ['manual', '自定义顺序（可拖拽分类）'],
  ['name-asc', '名称拼音 A → Z'], ['name-desc', '名称拼音 Z → A'], ['count-desc', '标签数（多 → 少）'],
)
const tagItemSortOptions = pickSortOptions(
  ['manual', '自定义顺序'], ['name-asc', '名称拼音 A → Z'], ['name-desc', '名称拼音 Z → A'],
)
const sortedTagCats = computed(() => sortByMode(tagCats.value, tagCatSort.value, {
  countOf: c => tags.value.filter(t => t.categoryId === c.id).length,
}))

function openNewCat() {
  const maxSo = tagCats.value.reduce((m, c) => Math.max(m, Number(c.sortOrder || 0)), 0)
  catForm.value = { id: undefined, name: '', color: '#224d48', sortOrder: maxSo + 10 }
  showCatModal.value = true
}
function openEditCat(c: any) { catForm.value = { id: c.id, name: c.name, color: c.color || '#224d48', sortOrder: c.sortOrder || 10 }; showCatModal.value = true }
async function saveCat() {
  if (catSaving.value) return
  if (!catForm.value.name.trim()) { message.warning('请输入分类名称'); return }
  catSaving.value = true
  try {
    const payload = { name: catForm.value.name.trim(), color: catForm.value.color || '#224d48', sortOrder: catForm.value.sortOrder }
    if (catForm.value.id) await questionApi.updateCategory(catForm.value.id, payload)
    else await questionApi.createCategory(payload)
    showCatModal.value = false
    message.success('标签分类已保存')
    await loadTags()
    emit('changed')
  } finally { catSaving.value = false }
}
function deleteCat(c: any) {
  dangerConfirm('OPS_DELETE', { kind: 'tag-category', id: c.id }, {
    title: `删除标签类别「${c.name}」？`,
    onDone: async () => { await appStore.refreshUndo(); await loadTags(); emit('changed') },
  })
}
function openNewTag(cat?: any) {
  const c = cat || tagCats.value[0]
  tagForm.value = { id: undefined, name: '', categoryId: c?.id || null, color: c?.color || '#224d48' }
  showTagModal.value = true
}
function openEditTag(t: any) {
  if (!canWrite.value) return
  const cat = tagCats.value.find(c => c.id === t.categoryId)
  tagForm.value = { id: t.id, name: t.name, categoryId: t.categoryId ?? null, color: cat?.color || t.color || '#224d48' }
  showTagModal.value = true
}
function onTagCatChange(cid: number) {
  const cat = tagCats.value.find(c => c.id === cid)
  if (cat) tagForm.value.color = cat.color || '#224d48'
}
async function saveTag() {
  if (tagSaving.value) return
  if (!tagForm.value.name.trim()) { message.warning('标签名不能为空'); return }
  tagSaving.value = true
  try {
    const cat = tagCats.value.find(c => c.id === tagForm.value.categoryId)
    const color = cat?.color || tagForm.value.color || '#224d48'
    const payload = { name: tagForm.value.name.trim(), categoryId: tagForm.value.categoryId, color }
    if (tagForm.value.id) await questionApi.updateTag(tagForm.value.id, payload)
    else await questionApi.createTag(payload)
    showTagModal.value = false
    message.success(tagForm.value.id ? '标签已更新（同步类别色）' : '标签已创建')
    await loadTags()
    emit('changed')
  } finally { tagSaving.value = false }
}
function deleteTag(t: any) {
  dangerConfirm('OPS_DELETE', { kind: 'tag', id: t.id }, {
    title: `删除标签「${t.name}」？`,
    onDone: async () => { await appStore.refreshUndo(); await loadTags(); emit('changed') },
  })
}
function tagStyle(c: any) {
  const col = c?.color || '#224d48'
  return { color: col + '1c', textColor: col, borderColor: 'transparent' }
}
function tagsInCat(cid: number) {
  const k = kw.value.trim().toLowerCase()
  const filtered = tags.value.filter(t => t.categoryId === cid && (!k || String(t.name).toLowerCase().includes(k)))
  return sortByMode(filtered, tagItemSort.value)
}
const uncategorizedTags = computed(() => {
  const k = kw.value.trim().toLowerCase()
  return sortByMode(tags.value.filter(t => (!t.categoryId || !tagCats.value.some(c => c.id === t.categoryId)) && (!k || String(t.name).toLowerCase().includes(k))), tagItemSort.value)
})

// 分类手柄拖拽调序：落库 sort_order，失败回滚重载
const catDragId = ref<number | null>(null)
const catOverId = ref<number | null>(null)
function resetCatDrag() { catDragId.value = null; catOverId.value = null }
function onWindowCatDropCleanup() { window.setTimeout(resetCatDrag, 0) }
onMounted(() => {
  window.addEventListener('dragend', resetCatDrag, true)
  window.addEventListener('drop', onWindowCatDropCleanup, true)
})
onBeforeUnmount(() => {
  window.removeEventListener('dragend', resetCatDrag, true)
  window.removeEventListener('drop', onWindowCatDropCleanup, true)
})
function startCatDrag(e: DragEvent, c: any) {
  if (!canWrite.value || tagCatSort.value !== 'manual') { e.preventDefault(); return }
  e.stopPropagation()
  catDragId.value = Number(c.id)
  catOverId.value = null
  if (e.dataTransfer) { e.dataTransfer.effectAllowed = 'move'; e.dataTransfer.setData('text/plain', `tag-cat:${c.id}`) }
}
function onCatDragOver(e: DragEvent, c: any) {
  if (catDragId.value == null || tagCatSort.value !== 'manual') return
  e.preventDefault()
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'move'
  catOverId.value = Number(c.id)
}
async function dropCatOn(targetC: any) {
  const draggedId = catDragId.value
  catDragId.value = null
  catOverId.value = null
  if (!draggedId || draggedId === Number(targetC.id)) return
  const arr = sortByMode(tagCats.value, 'manual')
  const from = arr.findIndex(c => Number(c.id) === draggedId)
  const to = arr.findIndex(c => Number(c.id) === Number(targetC.id))
  if (from < 0 || to < 0) return
  const next = arr.slice()
  const [moved] = next.splice(from, 1)
  next.splice(to, 0, moved)
  const prevMap = new Map(tagCats.value.map(c => [Number(c.id), Number(c.sortOrder || 0)]))
  const updated = next.map((c, i) => ({ ...c, sortOrder: (i + 1) * 10 }))
  tagCats.value = updated
  try {
    for (const c of updated) {
      if (prevMap.get(Number(c.id)) !== Number(c.sortOrder)) {
        await questionApi.updateCategory(c.id, { name: c.name, color: c.color || '#224d48', sortOrder: Number(c.sortOrder) })
      }
    }
    message.success('标签分类顺序已保存')
    emit('changed')
  } catch (e: any) {
    message.error(e?.message || '分类顺序保存失败')
    await loadTags()
  }
}

onMounted(loadTags)
defineExpose({ loadTags })
</script>

<template>
  <div>
    <div style="display:flex; justify-content:space-between; align-items:center; gap:12px; margin-bottom:12px; flex-wrap:wrap">
      <NSpace size="small" wrap align="center">
        <NInput v-model:value="kw" size="small" clearable placeholder="搜索标签名…" style="width:200px" />
        <SortModeSelect v-model="tagCatSort" label="分类" :options="tagCatSortOptions" :width="186" size="small" />
        <SortModeSelect v-model="tagItemSort" label="标签" :options="tagItemSortOptions" :width="168" size="small" />
      </NSpace>
      <NSpace v-if="canWrite" size="small">
        <NButton size="small" secondary type="primary" @click="openNewCat">新建标签分类</NButton>
        <NButton size="small" @click="openNewTag()">新建标签</NButton>
        <NButton size="small" quaternary @click="loadTags">刷新</NButton>
      </NSpace>
    </div>
    <div class="muted-sm" style="margin-bottom:12px">
      我的标签只属于你本人，每个账号一套、互不影响。同类标签同色、页面只显示标签名；点击标签可重命名或调整类别。共 {{ tags.length }} 个标签。
    </div>


    <div
      v-for="c in sortedTagCats" :key="c.id" v-show="!kw.trim() || tagsInCat(c.id).length"
      style="margin-bottom:14px; padding:14px; border:1px solid var(--border-soft); border-radius:10px"
      :style="catOverId === Number(c.id) ? 'box-shadow:0 -2px 0 var(--brand, #1f5c5a)' : ''"
      @dragover="onCatDragOver($event, c)" @drop.prevent.stop="dropCatOn(c)"
    >
      <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:10px; flex-wrap:wrap; gap:8px">
        <div style="display:flex; align-items:center; gap:8px">
          <span
            v-if="canWrite && tagCatSort === 'manual'" class="cat-drag-grip" draggable="true" title="按住拖拽调整分类顺序"
            @dragstart="startCatDrag($event, c)" @dragend="catDragId = null; catOverId = null"
          ><AppIcon name="GripVertical" :size="14" /></span>
          <span :style="{ width:'10px', height:'10px', borderRadius:'50%', background: c.color || '#224d48' }" />
          <strong>{{ c.name }}</strong>
          <span class="muted-sm">{{ tagsInCat(c.id).length }} 个</span>
        </div>
        <NSpace v-if="canWrite" size="small">
          <NButton size="tiny" secondary @click="openNewTag(c)">在此类下加标签</NButton>
          <NButton size="tiny" secondary @click="openEditCat(c)">编辑分类</NButton>
          <NButton size="tiny" quaternary type="error" @click="deleteCat(c)">删除分类</NButton>
        </NSpace>
      </div>
      <div style="display:flex; flex-wrap:wrap; gap:8px">
        <NTag
          v-for="t in tagsInCat(c.id)" :key="t.id"
          :color="tagStyle(c)" :closable="canWrite" style="cursor:pointer"
          @click="openEditTag(t)" @close.stop="deleteTag(t)"
        >
          {{ t.name }}
        </NTag>
      </div>
    </div>
    <div v-if="uncategorizedTags.length" style="margin-bottom:14px; padding:14px; border:1px dashed var(--border-soft); border-radius:10px">
      <strong style="font-size:13px">未归类标签</strong>
      <div style="display:flex; flex-wrap:wrap; gap:8px; margin-top:8px">
        <NTag v-for="t in uncategorizedTags" :key="t.id" :closable="canWrite" style="cursor:pointer" @click="openEditTag(t)" @close.stop="deleteTag(t)">{{ t.name }}</NTag>
      </div>
    </div>
    <div v-if="!tags.length && !loading" class="muted-sm" style="text-align:center; padding:24px">暂无标签</div>

    <NModal v-model:show="showCatModal" preset="card" :title="catForm.id ? '编辑标签分类' : '新建标签分类'" style="width:420px" :bordered="false">
      <NForm label-placement="left" label-width="80">
        <NFormItem label="分类名称"><NInput v-model:value="catForm.name" placeholder="如：408考点 / 数学章节" /></NFormItem>
        <NFormItem label="代表颜色"><AppColorPicker v-model:value="catForm.color" /></NFormItem>
        <NFormItem label="排序"><NInputNumber v-model:value="catForm.sortOrder" :min="1" style="width:100%" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showCatModal=false">取消</NButton><NButton type="primary" :loading="catSaving" :disabled="catSaving" @click="saveCat">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showTagModal" preset="card" :title="tagForm.id ? '编辑标签' : '新建标签'" style="width:420px" :bordered="false">
      <NForm label-placement="left" label-width="80">
        <NFormItem label="标签名称"><NInput v-model:value="tagForm.name" placeholder="标签名（展示时只显示它）" /></NFormItem>
        <NFormItem label="所属分类">
          <NSelect v-model:value="tagForm.categoryId" :options="sortedTagCats.map(c => ({ label: c.name, value: c.id }))" placeholder="未选分类时自动放入「默认标签」" @update:value="onTagCatChange" />
        </NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton v-if="tagForm.id" quaternary type="error" style="margin-right:auto" @click="() => { const t = tags.find(x => x.id === tagForm.id); showTagModal=false; if (t) deleteTag(t) }">删除标签</NButton>
          <NButton @click="showTagModal=false">取消</NButton>
          <NButton type="primary" :loading="tagSaving" :disabled="tagSaving" @click="saveTag">保存</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.cat-drag-grip { display:inline-flex; align-items:center; color:var(--ink-muted,#7c8b88); cursor:grab; padding:2px 1px; border-radius:4px; }
.cat-drag-grip:hover { color:var(--brand,#1f5c5a); background:var(--brand-soft); }
</style>


