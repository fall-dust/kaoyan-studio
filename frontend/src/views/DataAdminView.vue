<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NTabs, NTabPane, NCard, NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSelect, NSwitch, NInputNumber, NSpin, NColorPicker, NCheckbox, NAlert, NEmpty, useMessage } from 'naive-ui'
import { opsApi, questionApi, studyApi } from '@/api'
import { useDanger } from '@/composables/useDanger'
import { useAppStore } from '@/stores/app'

const message = useMessage()
const { plainConfirm, dangerConfirm } = useDanger()
const appStore = useAppStore()
const activeTab = ref('dm')

// ================= 自定义数据模块 =================
const dms = ref<any[]>([])
const selectedDmId = ref<number | null>(null)
const records = ref<any[]>([])
const showDmModal = ref(false)
const dmForm = ref<any>({ id: undefined, title: '', descr: '', idPrefix: 'R' })
const showFieldModal = ref(false)
const fieldForm = ref<any>({ fieldKey: '', label: '', fieldType: 'text', required: false, hint: '' })
const showRecModal = ref(false)
const recForm = ref<any>({ id: undefined, values: {} as Record<string, any> })

const currentDm = computed(() => dms.value.find(m => m.id === selectedDmId.value) || null)

async function loadDms() {
  const list = await opsApi.dataModules()
  dms.value = list || []
  if (selectedDmId.value && !dms.value.some(m => m.id === selectedDmId.value)) {
    selectedDmId.value = dms.value[0]?.id || null
  }
  if (!selectedDmId.value && dms.value.length) selectedDmId.value = dms.value[0].id
  if (selectedDmId.value) await loadRecords()
  else records.value = []
}

async function loadRecords() {
  if (!selectedDmId.value) { records.value = []; return }
  records.value = await opsApi.dataRecords(selectedDmId.value)
}

function openNewDm() { dmForm.value = { id: undefined, title: '', descr: '', idPrefix: 'R' }; showDmModal.value = true }
function openEditDm(m: any) { dmForm.value = { id: m.id, title: m.title, descr: m.descr || '', idPrefix: m.id_prefix || 'R' }; showDmModal.value = true }
async function saveDm() {
  if (!dmForm.value.title.trim()) { message.warning('模块名称不能为空'); return }
  await opsApi.createDataModule({ ...dmForm.value, shortName: dmForm.value.title })
  showDmModal.value = false
  message.success('数据模块已保存')
  await loadDms()
}
function deleteDm(m: any) {
  dangerConfirm('OPS_DELETE', { kind: 'data-module', id: m.id }, {
    title: `删除自定义数据模块「${m.title}」？`,
    onDone: async () => {
      if (selectedDmId.value === m.id) selectedDmId.value = null
      await loadDms()
      await appStore.refreshUndo()
    },
  })
}

const showRecycleModal = ref(false)
const deletedDms = ref<any[]>([])
async function openRecycle() {
  deletedDms.value = await opsApi.deletedDataModules() || []
  showRecycleModal.value = true
}
async function restoreDm(m: any) {
  await opsApi.restoreDataModule(m.id)
  message.success(`已恢复数据模块「${m.title}」`)
  await openRecycle()
  await loadDms()
}

function openNewField() { fieldForm.value = { fieldKey: 'f_' + Date.now().toString(36).slice(-5), label: '', fieldType: 'text', required: false, hint: '' }; showFieldModal.value = true }
async function saveField() {
  if (!fieldForm.value.label.trim()) { message.warning('字段显示名称不能为空'); return }
  await opsApi.saveDataField(currentDm.value.id, fieldForm.value)
  showFieldModal.value = false
  await loadDms()
}
function deleteField(f: any) {
  plainConfirm('删除该字段定义？', `删除字段「${f.label}」后，已有记录中的对应 JSON 值保留在原文中但不再作为列展示（删除后可点底部撤回恢复）。`, async () => {
    await opsApi.deleteDataField(f.id)
    await appStore.refreshUndo()
    await loadDms()
  })
}

function openNewRecord() {
  const vals: any = {}
  for (const f of currentDm.value?.fields || []) vals[f.field_key] = ''
  recForm.value = { id: undefined, values: vals }
  showRecModal.value = true
}
function openEditRecord(r: any) { recForm.value = { id: r.id, values: { ...(r.body || {}) } }; showRecModal.value = true }
async function saveRecord() {
  await opsApi.saveDataRecord(currentDm.value.id, recForm.value.id ? { id: recForm.value.id, body: recForm.value.values } : { body: recForm.value.values })
  showRecModal.value = false
  await loadRecords()
  await loadDms()
}
function deleteRecord(r: any) {
  plainConfirm('删除这条记录？', `确定删除记录 ${r.record_key} 吗？（底部可撤回）`, async () => {
    await opsApi.deleteDataRecord(r.id)
    await appStore.refreshUndo()
    await loadRecords()
    await loadDms()
  })
}

// ================= 标签管理 =================
const tagCats = ref<any[]>([])
const tags = ref<any[]>([])
const showCatModal = ref(false)
const catForm = ref<any>({ id: undefined, name: '', color: '#224d48' })
const showTagModal = ref(false)
const tagForm = ref<any>({ id: undefined, name: '', categoryId: null, color: '' })
const tagSaving = ref(false)

async function loadTags() {
  const r = await questionApi.tagList()
  tagCats.value = r.categories || []
  tags.value = r.tags || []
}
function openNewCat() { catForm.value = { id: undefined, name: '', color: '#224d48' }; showCatModal.value = true }
function openEditCat(c: any) { catForm.value = { id: c.id, name: c.name, color: c.color || '#224d48' }; showCatModal.value = true }
async function saveCat() {
  if (!catForm.value.name.trim()) { message.warning('请输入分类名称'); return }
  if (catForm.value.id) await questionApi.updateCategory(catForm.value.id, { name: catForm.value.name.trim(), color: catForm.value.color || '#224d48' })
  else await questionApi.createCategory({ name: catForm.value.name.trim(), color: catForm.value.color || '#224d48' })
  if (catForm.value.id) {
    for (const t of tags.value.filter(x => x.categoryId === catForm.value.id && x.color !== catForm.value.color)) {
      await questionApi.updateTag(t.id, { name: t.name, categoryId: t.categoryId, color: catForm.value.color })
    }
  }
  showCatModal.value = false
  message.success('标签类别已保存')
  loadTags()
}
function deleteCat(c: any) {
  dangerConfirm('OPS_DELETE', { kind: 'tag-category', id: c.id }, {
    title: `删除标签类别「${c.name}」？`,
    onDone: async () => { await appStore.refreshUndo(); await loadTags() },
  })
}
function openNewTag() { tagForm.value = { id: undefined, name: '', categoryId: tagCats[0]?.id || null, color: tagCats[0]?.color || '#224d48' }; showTagModal.value = true }
function openEditTag(t: any) {
  const cat = tagCats.value.find(c => c.id === t.categoryId)
  tagForm.value = { id: t.id, name: t.name, categoryId: t.categoryId ?? null, color: cat?.color || t.color || '#224d48' }
  showTagModal.value = true
}
function onTagCatChange(cid: number) {
  const cat = tagCats.value.find(c => c.id === cid)
  if (cat) tagForm.value.color = cat.color || '#224d48'
}
async function saveTag() {
  if (!tagForm.value.name.trim()) { message.warning('标签名不能为空'); return }
  tagSaving.value = true
  try {
    const cat = tagCats.value.find(c => c.id === tagForm.value.categoryId)
    const color = cat?.color || tagForm.value.color || '#224d48'
    const payload = { name: tagForm.value.name.trim(), categoryId: tagForm.value.categoryId, color }
    if (tagForm.value.id) await questionApi.updateTag(tagForm.value.id, payload)
    else await questionApi.createTag(payload)
    showTagModal.value = false
    message.success(tagForm.value.id ? '标签已更新（改名/改色/改分类已同步）' : '标签已创建')
    loadTags()
  } finally { tagSaving.value = false }
}
function deleteTag(t: any) {
  dangerConfirm('OPS_DELETE', { kind: 'tag', id: t.id }, {
    title: `删除标签「${t.name}」？`,
    onDone: async () => { await appStore.refreshUndo(); await loadTags() },
  })
}
function tagStyle(c: any) {
  const col = c?.color || '#224d48'
  return { color: col + '1c', textColor: col, borderColor: 'transparent' }
}
const uncategorizedTags = computed(() => tags.value.filter(t => !t.categoryId || !tagCats.value.some(c => c.id === t.categoryId)))

// ================= 每日一句 =================
const dailyData = ref<any>({ categories: [], lines: [] })
const showDailyCatModal = ref(false)
const dailyCatForm = ref({ name: '', sortOrder: 10 })
const showDailyLineModal = ref(false)
const dailyLineForm = ref<any>({ id: undefined, categoryId: null, text: '', characterName: '', source: '', note: '' })

async function loadDaily() { dailyData.value = await opsApi.daily() }
async function saveDailyCat() {
  if (!dailyCatForm.value.name.trim()) { message.warning('请输入分类名称'); return }
  await opsApi.saveDailyCategory({ name: dailyCatForm.value.name.trim(), sort_order: dailyCatForm.value.sortOrder })
  showDailyCatModal.value = false
  await loadDaily()
}
function openNewDailyLine() {
  dailyLineForm.value = { id: undefined, categoryId: dailyData.value.categories?.[0]?.id || null, text: '', characterName: '', source: '', note: '' }
  showDailyLineModal.value = true
}
function openEditDailyLine(l: any) {
  dailyLineForm.value = {
    id: l.id, categoryId: l.category_id ?? l.categoryId,
    text: l.text || '', characterName: l.character_name || '', source: l.source || '', note: l.note || '',
  }
  showDailyLineModal.value = true
}
async function saveDailyLine() {
  if (!dailyLineForm.value.text.trim()) { message.warning('句子内容不能为空'); return }
  if (!dailyLineForm.value.categoryId) { message.warning('请先选择句子分类（没有分类请先「新建句子分类」）'); return }
  await opsApi.saveDailyLine({ ...dailyLineForm.value, categoryId: Number(dailyLineForm.value.categoryId) })
  showDailyLineModal.value = false
  message.success(dailyLineForm.value.id ? '句子已更新' : '句子已保存')
  await loadDaily()
}
function deleteDailyLine(l: any) {
  plainConfirm('删除该句子？', `确定删除「${String(l.text).slice(0, 24)}…」吗？（底部可撤回）`, async () => {
    await opsApi.deleteDailyLine(l.id)
    await appStore.refreshUndo()
    await loadDaily()
  })
}

// 每日一句 AI：文本解析预览与生成预览
const dailyAiText = ref('')
const dailyParseBusy = ref(false)
const dailyParsed = ref<any[]>([])
const dailyGenTheme = ref('')
const dailyGenCount = ref(3)
const dailyGenBusy = ref(false)
const dailyGenItems = ref<any[]>([])

async function runDailyParse() {
  if (!dailyAiText.value.trim()) { message.warning('请先粘贴要解析的台词/句子文本'); return }
  dailyParseBusy.value = true
  try {
    const r: any = await opsApi.dailyParse(dailyAiText.value, dailyLineForm.value.categoryId || undefined)
    dailyParsed.value = (r?.items || []).map((x: any) => ({ ...x, checked: true, categoryId: x.categoryId || dailyLineForm.value.categoryId || dailyData.value.categories?.[0]?.id || null }))
    if (!dailyParsed.value.length) message.info('未解析出独立句子，可尝试在句子之间换行')
    else message.success(`解析出 ${dailyParsed.value.length} 句，请核对后勾选入库`)
  } finally { dailyParseBusy.value = false }
}
async function saveParsedDailyLines() {
  const chosen = dailyParsed.value.filter(x => x.checked && x.text?.trim())
  if (!chosen.length) { message.warning('请勾选至少一句再入库'); return }
  for (const x of chosen) {
    if (!x.categoryId) { message.warning('请为解析出的句子选择分类'); return }
    await opsApi.saveDailyLine({ categoryId: Number(x.categoryId), text: x.text.trim(), characterName: x.characterName || '', source: x.source || '', note: x.note || '' })
  }
  message.success(`已入库 ${chosen.length} 句`)
  dailyParsed.value = dailyParsed.value.filter(x => !x.checked)
  await loadDaily()
}
async function runDailyGen() {
  dailyGenBusy.value = true
  try {
    const r: any = await opsApi.dailyGen({ categoryId: dailyLineForm.value.categoryId || undefined, theme: dailyGenTheme.value || undefined, count: dailyGenCount.value || 3, save: false })
    dailyGenItems.value = (r?.items || []).map((x: any) => ({ ...x, verifyNote: '', categoryId: x.categoryId || dailyLineForm.value.categoryId || dailyData.value.categories?.[0]?.id || null }))
    message.success(`AI 已生成 ${dailyGenItems.value.length} 条候选句子（尚未入库，请逐条核查或采纳）`)
  } catch (e: any) {
    message.error('AI 生成失败：' + (e?.message || '请检查 AI 提供商配置'))
  } finally { dailyGenBusy.value = false }
}
async function verifyGenItem(item: any) {
  try {
    const r: any = await opsApi.dailyVerify(item.text, item.source || '', item.characterName || '')
    item.verifyNote = `${r?.verdict || '已核查'}：${r?.note || ''}`
  } catch (e: any) { item.verifyNote = '核查失败：' + (e?.message || '') }
}
async function adoptGenItem(item: any, idx: number) {
  if (!item.categoryId) { message.warning('请为该句选择分类'); return }
  await opsApi.saveDailyLine({ categoryId: Number(item.categoryId), text: item.text, characterName: item.characterName || '', source: item.source || '', note: item.note || item.verifyNote || '' })
  dailyGenItems.value.splice(idx, 1)
  message.success('已采纳入库')
  await loadDaily()
}

// ================= 文件与报告 =================
const files = ref<any[]>([])
const reports = ref<any[]>([])
async function loadFilesReports() {
  files.value = await opsApi.files().catch(() => [])
  reports.value = await studyApi.reports().catch(() => [])
}

onMounted(() => { loadDms(); loadTags(); loadDaily(); loadFilesReports() })
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">数据管理</h1>
        <div class="page-subtitle">自定义数据模块全 CRUD（含回收站与撤回） · 标签改名/改色/改分类与同类同色 · 每日一句 AI 解析生成 · 文件与 PDF 批改报告</div>
      </div>
    </div>

    <NCard class="paper-card" :bordered="false">
      <NTabs v-model:value="activeTab" type="line" animated>
        <!-- 自定义数据模块 -->
        <NTabPane name="dm" tab="自定义数据模块">
          <div style="display:flex; justify-content:space-between; margin-bottom:12px; flex-wrap:wrap; gap:8px">
            <NSpace>
              <NButton v-for="m in dms" :key="m.id" size="small" :type="selectedDmId === m.id ? 'primary' : 'default'" secondary @click="selectedDmId = m.id; loadRecords()">
                {{ m.title }}（{{ m.recordCount || 0 }}）
              </NButton>
            </NSpace>
            <NSpace size="small">
              <NButton size="small" secondary @click="openRecycle">已删模块回收站</NButton>
              <NButton size="small" @click="openNewDm">新建数据模块</NButton>
              <template v-if="currentDm">
                <NButton size="small" @click="openEditDm(currentDm)">重命名/说明</NButton>
                <NButton size="small" type="error" quaternary @click="deleteDm(currentDm)">删除模块</NButton>
              </template>
            </NSpace>
          </div>

          <div v-if="currentDm">
            <div class="dm-fields-bar">
              <div style="display:flex; gap:6px; flex-wrap:wrap; align-items:center">
                <span class="muted-sm">字段：</span>
                <NTag v-for="f in currentDm.fields" :key="f.id" size="small" closable :type="f.required ? 'warning' : 'default'" @close="deleteField(f)">
                  {{ f.label }}<span v-if="f.required" style="color:var(--accent)">*</span>
                </NTag>
                <NButton size="tiny" tertiary @click="openNewField">+ 字段</NButton>
              </div>
              <NButton size="small" type="primary" @click="openNewRecord">新增记录</NButton>
            </div>

            <div style="overflow-x:auto; margin-top:10px">
              <table class="dm-table">
                <thead>
                  <tr>
                    <th style="width:90px">编号</th>
                    <th v-for="f in currentDm.fields" :key="f.id">{{ f.label }}</th>
                    <th style="width:130px">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="r in records" :key="r.id">
                    <td class="muted-sm">{{ r.record_key }}</td>
                    <td v-for="f in currentDm.fields" :key="f.id">{{ r.body?.[f.field_key] ?? '—' }}</td>
                    <td>
                      <NButton size="tiny" quaternary @click="openEditRecord(r)">编辑</NButton>
                      <NButton size="tiny" quaternary type="error" @click="deleteRecord(r)">删除</NButton>
                    </td>
                  </tr>
                  <tr v-if="!records.length"><td :colspan="currentDm.fields.length + 2" class="muted-sm" style="text-align:center; padding:20px">暂无记录</td></tr>
                </tbody>
              </table>
            </div>
          </div>
          <NEmpty v-else description="尚未创建自定义数据模块" style="padding:30px 0" />
        </NTabPane>

        <!-- 标签 -->
        <NTabPane name="tags" tab="标签分类管理">
          <NSpace style="margin-bottom:14px">
            <NButton size="small" type="primary" secondary @click="openNewCat">新建标签类别</NButton>
            <NButton size="small" @click="openNewTag">新建标签</NButton>
          </NSpace>
          <div class="muted-sm" style="margin-bottom:12px">铁律：标签按类别分类、同类标签同色、页面只显示标签名。点击标签名即可重命名或调整所属类别（自动同步类别代表色）。</div>
          <div v-for="c in tagCats" :key="c.id" style="margin-bottom:16px; padding:14px; border:1px solid var(--border-soft); border-radius:10px">
            <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:10px">
              <div style="display:flex; align-items:center; gap:8px">
                <span :style="{ width:'10px', height:'10px', borderRadius:'50%', background: c.color || '#224d48' }" />
                <strong>{{ c.name }}</strong>
                <span class="muted-sm">同类标签共享此色 · {{ tags.filter((x: any) => x.categoryId === c.id).length }} 个</span>
              </div>
              <NSpace size="small">
                <NButton size="tiny" secondary @click="openEditCat(c)">编辑类别/颜色</NButton>
                <NButton size="tiny" quaternary type="error" @click="deleteCat(c)">删除类别</NButton>
              </NSpace>
            </div>
            <div style="display:flex; flex-wrap:wrap; gap:8px">
              <NTag
                v-for="t in tags.filter((x: any) => x.categoryId === c.id)" :key="t.id"
                :color="tagStyle(c)" closable style="cursor:pointer"
                @click="openEditTag(t)" @close.stop="deleteTag(t)"
              >
                {{ t.name }}
              </NTag>
            </div>
          </div>
          <div v-if="uncategorizedTags.length" style="margin-bottom:16px; padding:14px; border:1px dashed var(--border-soft); border-radius:10px">
            <strong style="font-size:13px">未归类标签</strong>
            <div style="display:flex; flex-wrap:wrap; gap:8px; margin-top:8px">
              <NTag v-for="t in uncategorizedTags" :key="t.id" closable style="cursor:pointer" @click="openEditTag(t)" @close.stop="deleteTag(t)">{{ t.name }}</NTag>
            </div>
          </div>
        </NTabPane>

        <!-- 每日一句 -->
        <NTabPane name="daily" tab="每日一句">
          <NSpace style="margin-bottom:12px">
            <NButton size="small" secondary type="primary" @click="showDailyCatModal = true">新建句子分类</NButton>
            <NButton size="small" @click="openNewDailyLine">新增句子</NButton>
            <NButton size="small" quaternary @click="loadDaily">刷新</NButton>
          </NSpace>
          <div class="muted-sm" style="margin-bottom:8px">分类：{{ (dailyData.categories || []).map((c: any) => c.name).join(' / ') || '（暂无分类，请先新建分类）' }}</div>

          <!-- AI 工具箱 -->
          <div style="display:grid; grid-template-columns:1fr 1fr; gap:14px; margin:12px 0 16px">
            <div class="dm-ai-box">
              <strong style="font-size:13px">AI 批量解析文本</strong>
              <div class="muted-sm" style="margin:4px 0 8px">粘贴多行台词/名言，AI 自动拆分句子、人物与出处，预览核对后再入库。</div>
              <NInput v-model:value="dailyAiText" type="textarea" :rows="3" placeholder="每行一句或整段台词，例如：&#10;鲁路修：错的不是我，是这个世界。——《Code Geass》" />
              <div style="display:flex; justify-content:space-between; align-items:center; margin-top:8px">
                <NSelect
                  :value="dailyLineForm.categoryId"
                  size="tiny"
                  placeholder="默认目标分类"
                  style="width:160px"
                  :options="(dailyData.categories || []).map((c: any) => ({ label: c.name, value: c.id }))"
                  @update:value="v => dailyLineForm.categoryId = v"
                />
                <NButton size="small" type="primary" secondary :loading="dailyParseBusy" @click="runDailyParse">AI 解析预览</NButton>
              </div>
              <div v-if="dailyParsed.length" style="margin-top:10px">
                <div style="max-height:200px; overflow-y:auto">
                  <div v-for="(it, i) in dailyParsed" :key="i" style="display:flex; gap:8px; align-items:center; padding:5px 0; border-bottom:1px solid var(--border-soft); font-size:12px">
                    <NCheckbox v-model:checked="it.checked" />
                    <span style="flex:1">{{ it.text }}<em class="muted-sm" style="margin-left:4px">{{ it.characterName || '' }}</em></span>
                    <NSelect v-model:value="it.categoryId" size="tiny" style="width:100px" :options="(dailyData.categories || []).map((c: any) => ({ label: c.name, value: c.id }))" />
                  </div>
                </div>
                <NButton size="tiny" type="success" style="margin-top:8px" @click="saveParsedDailyLines">入库勾选句子</NButton>
              </div>
            </div>

            <div class="dm-ai-box">
              <strong style="font-size:13px">AI 生成佳句（预览 → 出处核查 → 采纳）</strong>
              <div class="muted-sm" style="margin:4px 0 8px">只预览不入库；入库前可对出处与人物做 AI 核查，防止编造。</div>
              <div style="display:flex; gap:8px">
                <NInput v-model:value="dailyGenTheme" size="small" placeholder="主题/出处（如：热血动漫、苏轼）" style="flex:1" />
                <NInputNumber v-model:value="dailyGenCount" size="small" :min="1" :max="10" style="width:90px" />
                <NButton size="small" type="primary" :loading="dailyGenBusy" @click="runDailyGen">生成预览</NButton>
              </div>
              <div v-if="dailyGenItems.length" style="margin-top:10px; max-height:230px; overflow-y:auto">
                <div v-for="(it, i) in dailyGenItems" :key="i" style="padding:7px 0; border-bottom:1px solid var(--border-soft); font-size:12px">
                  <div style="display:flex; justify-content:space-between; align-items:flex-start; gap:8px">
                    <div style="flex:1"><b>{{ it.text }}</b><div class="muted-sm">{{ it.characterName || '—' }} · {{ it.source || '未知出处' }}</div></div>
                    <NSelect v-model:value="it.categoryId" size="tiny" style="width:96px" :options="(dailyData.categories || []).map((c: any) => ({ label: c.name, value: c.id }))" />
                  </div>
                  <div v-if="it.verifyNote" class="muted-sm" style="margin-top:4px; color:var(--brand)">核查：{{ it.verifyNote }}</div>
                  <NSpace :size="4" style="margin-top:5px">
                    <NButton size="tiny" quaternary @click="verifyGenItem(it)">核查出处</NButton>
                    <NButton size="tiny" secondary type="success" @click="adoptGenItem(it, i)">采纳入库</NButton>
                  </NSpace>
                </div>
              </div>
            </div>
          </div>

          <table class="dm-table">
            <thead><tr><th>句子</th><th>出处角色</th><th>来源</th><th style="width:120px">操作</th></tr></thead>
            <tbody>
              <tr v-for="l in dailyData.lines || []" :key="l.id">
                <td>{{ l.text }}</td>
                <td>{{ l.character_name || l.characterName || '—' }}</td>
                <td class="muted-sm">{{ l.source }}</td>
                <td>
                  <NButton size="tiny" quaternary @click="openEditDailyLine(l)">编辑</NButton>
                  <NButton size="tiny" quaternary type="error" @click="deleteDailyLine(l)">删除</NButton>
                </td>
              </tr>
            </tbody>
          </table>
        </NTabPane>

        <!-- 文件与报告 -->
        <NTabPane name="files" tab="文件与批改报告">
          <div style="display:grid; grid-template-columns:1fr 1fr; gap:16px">
            <div>
              <div style="display:flex; justify-content:space-between; margin-bottom:8px">
                <strong>已上传文件（{{ files.length }}）</strong>
                <NButton size="tiny" quaternary @click="loadFilesReports">刷新</NButton>
              </div>
              <div style="max-height:56vh; overflow-y:auto">
                <div v-for="f in files" :key="f.id" style="display:flex; justify-content:space-between; padding:7px 0; border-bottom:1px solid var(--border-soft); font-size:12.5px">
                  <a :href="'/uploads/' + f.relPath" target="_blank" style="color:var(--brand); text-decoration:none; flex:1; overflow:hidden; text-overflow:ellipsis; white-space:nowrap">{{ f.originalName }}</a>
                  <NButton size="tiny" quaternary type="error" @click="plainConfirm('删除文件？', `删除文件「${f.originalName}」将从磁盘移除，若题干引用了此 URL 会失效（底部可撤回记录）。`, async () => { await opsApi.deleteFile(f.id); await appStore.refreshUndo(); await loadFilesReports() })">删除</NButton>
                </div>
              </div>
            </div>
            <div>
              <strong style="display:block; margin-bottom:8px">PDF 批改报告归档（{{ reports.length }}）</strong>
              <div style="max-height:56vh; overflow-y:auto">
                <div v-for="r in reports" :key="r.id" style="display:flex; justify-content:space-between; align-items:center; padding:7px 0; border-bottom:1px solid var(--border-soft); font-size:12.5px">
                  <span style="flex:1">{{ r.file_name || r.fileName || r.rel_path }}</span>
                  <NButton size="tiny" secondary type="primary" tag="a" :href="`/api/reports/${r.id}/download`" target="_blank">查看 PDF</NButton>
                </div>
                <div v-if="!reports.length" class="muted-sm">暂无报告记录</div>
              </div>
            </div>
          </div>
        </NTabPane>
      </NTabs>
    </NCard>

    <!-- 数据模块回收站弹窗 -->
    <NModal v-model:show="showRecycleModal" preset="card" title="已删除的数据模块回收站" style="width:560px" :bordered="false">
      <div v-for="m in deletedDms" :key="m.id" style="display:flex; justify-content:space-between; align-items:center; padding:10px 0; border-bottom:1px solid var(--border-soft)">
        <div>
          <strong>{{ m.title }}</strong>
          <div class="muted-sm">删除于 {{ String(m.deleted_at || '').replace('T', ' ').slice(0, 19) }}</div>
        </div>
        <NButton size="small" type="primary" secondary @click="restoreDm(m)">恢复模块</NButton>
      </div>
      <NEmpty v-if="!deletedDms.length" description="回收站为空" size="small" style="padding:20px 0" />
    </NModal>

    <!-- 弹窗 -->
    <NModal v-model:show="showDmModal" preset="card" :title="dmForm.id ? '编辑数据模块' : '新建数据模块'" style="width:460px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="模块名称"><NInput v-model:value="dmForm.title" placeholder="如 政治错题考点 / 复试备考清单" /></NFormItem>
        <NFormItem label="记录编号前缀"><NInput v-model:value="dmForm.idPrefix" placeholder="R" /></NFormItem>
        <NFormItem label="模块说明"><NInput v-model:value="dmForm.descr" type="textarea" rows="2" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showDmModal = false">取消</NButton><NButton type="primary" @click="saveDm">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showFieldModal" preset="card" title="新增字段" style="width:480px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="字段显示名称"><NInput v-model:value="fieldForm.label" /></NFormItem>
        <NFormItem label="字段标识 fieldKey"><NInput v-model:value="fieldForm.fieldKey" /></NFormItem>
        <NFormItem label="字段类型"><NSelect v-model:value="fieldForm.fieldType" :options="[{label:'文本',value:'text'},{label:'多行文本',value:'textarea'},{label:'数字',value:'number'},{label:'日期',value:'date'},{label:'下拉选项',value:'select'}]" /></NFormItem>
        <NFormItem label="是否必填"><NSwitch v-model:value="fieldForm.required" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showFieldModal = false">取消</NButton><NButton type="primary" @click="saveField">保存字段</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showRecModal" preset="card" :title="recForm.id ? '编辑记录' : '新增记录'" style="width:560px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem v-for="f in currentDm?.fields || []" :key="f.id" :label="f.label + (f.required ? '（必填）' : '')">
          <NInput v-model:value="recForm.values[f.field_key]" :type="f.field_type === 'textarea' ? 'textarea' : 'text'" />
        </NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showRecModal = false">取消</NButton><NButton type="primary" @click="saveRecord">保存记录</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showCatModal" preset="card" :title="catForm.id ? '编辑标签类别' : '新建标签类别'" style="width:400px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="类别名称"><NInput v-model:value="catForm.name" /></NFormItem>
        <NFormItem label="类别代表色（同类标签同色）">
          <NColorPicker v-model:value="catForm.color" :show-alpha="false" style="width:220px" />
        </NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showCatModal = false">取消</NButton><NButton type="primary" @click="saveCat">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showTagModal" preset="card" :title="tagForm.id ? '编辑标签' : '新建标签'" style="width:420px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="标签名称（页面只显示名字）"><NInput v-model:value="tagForm.name" /></NFormItem>
        <NFormItem label="所属类别（自动采用类别代表色）">
          <NSelect v-model:value="tagForm.categoryId" :options="tagCats.map(c => ({ label: c.name, value: c.id }))" @update:value="onTagCatChange" />
        </NFormItem>
        <NFormItem label="标签颜色（同类同色，改类别颜色请用「编辑类别」）">
          <NColorPicker :value="tagForm.color || '#224d48'" :show-alpha="false" disabled style="width:220px" />
        </NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showTagModal = false">取消</NButton><NButton type="primary" :loading="tagSaving" @click="saveTag">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showDailyCatModal" preset="card" title="新建句子分类" style="width:380px" :bordered="false">
      <NInput v-model:value="dailyCatForm.name" placeholder="如 诗词 / 动漫台词 / 名人名言" />
      <template #footer><NSpace justify="end"><NButton @click="showDailyCatModal = false">取消</NButton><NButton type="primary" @click="saveDailyCat">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showDailyLineModal" preset="card" :title="dailyLineForm.id ? '编辑每日一句' : '新增每日一句'" style="width:500px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="分类"><NSelect v-model:value="dailyLineForm.categoryId" :options="(dailyData.categories || []).map((c: any) => ({ label: c.name, value: c.id }))" /></NFormItem>
        <NFormItem label="句子内容"><NInput v-model:value="dailyLineForm.text" type="textarea" rows="2" /></NFormItem>
        <NFormItem label="角色/人物"><NInput v-model:value="dailyLineForm.characterName" /></NFormItem>
        <NFormItem label="出处"><NInput v-model:value="dailyLineForm.source" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showDailyLineModal = false">取消</NButton><NButton type="primary" @click="saveDailyLine">保存</NButton></NSpace></template>
    </NModal>
  </div>
</template>

<style scoped>
.dm-fields-bar { display:flex; justify-content:space-between; align-items:center; flex-wrap:wrap; gap:10px; padding:10px 12px; background:var(--paper-bg-soft); border-radius:8px; }
.dm-ai-box { padding:12px 14px; border:1px solid var(--border-soft); border-radius:10px; background:var(--paper-bg-soft); }
.dm-table { width:100%; border-collapse:collapse; font-size:13px; background:var(--paper-card); }
.dm-table th, .dm-table td { border:1px solid var(--border-soft); padding:8px 10px; text-align:left; }
.dm-table th { background:var(--paper-bg-soft); font-weight:600; color:var(--brand); }
</style>
