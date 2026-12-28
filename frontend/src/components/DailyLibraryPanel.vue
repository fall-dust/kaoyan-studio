<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSelect, NAlert, NScrollbar, useMessage } from 'naive-ui'
import { opsApi } from '@/api'
import { useDanger } from '@/composables/useDanger'
import { useAppStore } from '@/stores/app'

const emit = defineEmits<{ (e: 'changed'): void }>()
const message = useMessage()
const { dangerConfirm } = useDanger()
const appStore = useAppStore()

const loading = ref(false)
const categories = ref<any[]>([])
const lines = ref<any[]>([])
const catFilter = ref<number | null>(null)
const kw = ref('')

const showCatModal = ref(false)
const catForm = ref<any>({ id: undefined, label: '', comment: '' })
const showLineModal = ref(false)
const lineForm = ref<any>({ id: undefined, categoryId: null, text: '', characterName: '', source: '', note: '' })
const savingLine = ref(false)

async function load() {
  loading.value = true
  try {
    const r = await opsApi.daily()
    categories.value = r?.categories || []
    lines.value = r?.lines || []
  } finally { loading.value = false }
}
function catLabel(cid?: any) {
  const c = categories.value.find(x => Number(x.id) === Number(cid))
  return c ? (c.label || c.name || '未命名') : '未分类'
}
function lineCatId(l: any) { return l.categoryId ?? l.category_id ?? null }
function lineChar(l: any) { return l.characterName || l.character_name || '' }

const filteredLines = computed(() => {
  const k = kw.value.trim().toLowerCase()
  return lines.value.filter(l => {
    if (catFilter.value && Number(lineCatId(l)) !== Number(catFilter.value)) return false
    if (k && !`${l.text || ''} ${lineChar(l)} ${l.source || ''}`.toLowerCase().includes(k)) return false
    return true
  })
})

function openNewCat() { catForm.value = { id: undefined, label: '', comment: '' }; showCatModal.value = true }
function openEditCat(c: any) { catForm.value = { id: c.id, label: c.label || c.name || '', comment: c.comment || '' }; showCatModal.value = true }
async function saveCat() {
  if (!catForm.value.label.trim()) { message.warning('请输入分类名称'); return }
  await opsApi.saveDailyCategory({ id: catForm.value.id, label: catForm.value.label.trim(), comment: catForm.value.comment })
  showCatModal.value = false
  message.success('分类已保存')
  await load()
  emit('changed')
}

function openNewLine() {
  lineForm.value = { id: undefined, categoryId: catFilter.value || categories.value[0]?.id || null, text: '', characterName: '', source: '', note: '' }
  showLineModal.value = true
}
function openEditLine(l: any) {
  lineForm.value = { id: l.id, categoryId: lineCatId(l), text: l.text || '', characterName: lineChar(l), source: l.source || '', note: l.note || '' }
  showLineModal.value = true
}
async function saveLine() {
  if (!lineForm.value.text.trim()) { message.warning('句子正文不能为空'); return }
  if (!lineForm.value.categoryId) { message.warning('请选择所属分类'); return }
  savingLine.value = true
  try {
    await opsApi.saveDailyLine({
      id: lineForm.value.id,
      categoryId: lineForm.value.categoryId,
      text: lineForm.value.text.trim(),
      characterName: lineForm.value.characterName || '',
      source: lineForm.value.source || '',
      note: lineForm.value.note || '',
    })
    showLineModal.value = false
    message.success('句子已保存')
    await load()
    emit('changed')
  } finally { savingLine.value = false }
}
function removeLine(l: any) {
  dangerConfirm('OPS_DELETE', { kind: 'daily-line', id: l.id }, {
    title: '删除这条每日一句？',
    onDone: async () => { await appStore.refreshUndo(); await load(); emit('changed') },
  })
}

onMounted(load)
defineExpose({ load })
</script>

<template>
  <div>
    <div style="display:flex; justify-content:space-between; align-items:center; gap:10px; flex-wrap:wrap; margin-bottom:12px">
      <NSpace size="small" :wrap="true">
        <NSelect v-model:value="catFilter" clearable placeholder="按分类筛选" style="width:170px" size="small"
          :options="categories.map(c => ({ label: `${c.label || c.name} (${lines.filter(l => Number(lineCatId(l)) === Number(c.id)).length})`, value: c.id }))" />
        <NInput v-model:value="kw" clearable size="small" placeholder="搜句子 / 人物 / 出处…" style="width:200px" />
      </NSpace>
      <NSpace size="small">
        <NButton size="small" secondary @click="openNewCat">新建分类</NButton>
        <NButton size="small" type="primary" secondary @click="openNewLine">手动新增句子</NButton>
      </NSpace>
    </div>

    <div style="margin-bottom:12px; display:flex; flex-wrap:wrap; gap:6px">
      <NTag v-for="c in categories" :key="c.id" size="small" :bordered="false" style="cursor:pointer" @click="openEditCat(c)">{{ c.label || c.name }} · 改</NTag>
    </div>

    <NAlert type="info" :bordered="false" style="margin-bottom:10px">当前筛选出 {{ filteredLines.length }} 句（句库共 {{ lines.length }} 句）。点击句子可编辑，也可直接删除（删除后可在底部撤回栏恢复）。</NAlert>

    <NScrollbar style="max-height:360px">
      <div v-if="filteredLines.length" style="display:flex; flex-direction:column; gap:8px; padding-right:6px">
        <div v-for="l in filteredLines" :key="l.id" :style="{ padding:'10px 12px', border:'1px solid var(--border-soft)', borderRadius:'8px', cursor:'pointer' }" @click="openEditLine(l)">
          <div style="display:flex; justify-content:space-between; gap:10px; align-items:flex-start">
            <div style="flex:1; line-height:1.6">「{{ l.text }}」</div>
            <NButton size="tiny" quaternary type="error" @click.stop="removeLine(l)">删除</NButton>
          </div>
          <div class="muted-sm" style="margin-top:4px">
            —— {{ lineChar(l) || '佚名' }} · {{ l.source || '出处未填' }}
            <NTag size="tiny" :bordered="false" style="margin-left:8px">{{ catLabel(lineCatId(l)) }}</NTag>
          </div>
        </div>
      </div>
      <div v-else class="muted-sm" style="text-align:center; padding:28px">暂无匹配的句子</div>
    </NScrollbar>

    <NModal v-model:show="showCatModal" preset="card" :title="catForm.id ? '编辑分类' : '新建分类'" style="width:400px" :bordered="false">
      <NForm label-placement="left" label-width="80">
        <NFormItem label="分类名称"><NInput v-model:value="catForm.label" placeholder="如：励志名言 / 古诗词 / 动漫台词" /></NFormItem>
        <NFormItem label="备注"><NInput v-model:value="catForm.comment" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showCatModal=false">取消</NButton><NButton type="primary" @click="saveCat">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showLineModal" preset="card" :title="lineForm.id ? '编辑句子' : '新增句子'" style="width:540px" :bordered="false">
      <NForm label-placement="left" label-width="80">
        <NFormItem label="所属分类">
          <NSelect v-model:value="lineForm.categoryId" :options="categories.map(c => ({ label: c.label || c.name, value: c.id }))" placeholder="选择分类" />
        </NFormItem>
        <NFormItem label="句子正文"><NInput v-model:value="lineForm.text" type="textarea" :autosize="{ minRows: 2, maxRows: 4 }" /></NFormItem>
        <NFormItem label="人物/作者"><NInput v-model:value="lineForm.characterName" placeholder="可留空" /></NFormItem>
        <NFormItem label="出处"><NInput v-model:value="lineForm.source" placeholder="如：苏轼《晁错论》" /></NFormItem>
        <NFormItem label="背景备注"><NInput v-model:value="lineForm.note" type="textarea" :autosize="{ minRows: 1, maxRows: 3 }" /></NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton v-if="lineForm.id" quaternary type="error" style="margin-right:auto" @click="() => { const l = lines.find(x => x.id === lineForm.id); showLineModal=false; if (l) removeLine(l) }">删除</NButton>
          <NButton @click="showLineModal=false">取消</NButton>
          <NButton type="primary" :loading="savingLine" @click="saveLine">保存</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>
