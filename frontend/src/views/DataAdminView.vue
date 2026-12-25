<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NTabs, NTabPane, NCard, NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSelect, NSwitch, NInputNumber, NCheckbox, NSpin, NTable, NEmpty, useMessage } from 'naive-ui'
import { opsApi, questionApi, studyApi } from '@/api'
import AppIcon from '@/components/AppIcon.vue'
import { useDanger } from '@/composables/useDanger'

const message = useMessage()
const { plainConfirm } = useDanger()
const activeTab = ref('dm')

// ================= 自定义数据模块 =================
const dms = ref<any[]>([])
const selectedDmId = ref<number | null>(null)
const records = ref<any[]>([])
const loadingDm = ref(false)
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
  if (!selectedDmId.value && dms.value.length) selectedDmId.value = dms.value[0].id
  if (selectedDmId.value) await loadRecords()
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
  await loadDms()
}
function deleteDm(m: any) {
  plainConfirm('删除数据模块？', `确定删除自定义数据模块「${m.title}」吗？`, async () => {
    await opsApi.deleteDataModule(m.id)
    if (selectedDmId.value === m.id) selectedDmId.value = null
    await loadDms()
  })
}

function openNewField() { fieldForm.value = { fieldKey: 'f_' + Date.now().toString(36).slice(-5), label: '', fieldType: 'text', required: false, hint: '' }; showFieldModal.value = true }
async function saveField() {
  if (!fieldForm.value.label.trim()) { message.warning('字段显示名称不能为空'); return }
  await opsApi.saveDataField(currentDm.value.id, fieldForm.value)
  showFieldModal.value = false
  await loadDms()
}
function deleteField(f: any) {
  plainConfirm('删除该字段定义？', `删除字段「${f.label}」后，已有记录中的对应 JSON 值保留在原文中但不再作为列展示。`, async () => {
    await opsApi.deleteDataField(f.id)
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
  plainConfirm('删除这条记录？', `确定删除记录 ${r.record_key} 吗？`, async () => {
    await opsApi.deleteDataRecord(r.id)
    await loadRecords()
  })
}

// ================= 标签管理 =================
const tagCats = ref<any[]>([])
const tags = ref<any[]>([])
const showCatModal = ref(false)
const catForm = ref<any>({ name: '', color: '#224d48' })
const showTagModal = ref(false)
const tagForm = ref<any>({ name: '', categoryId: null, color: '' })

async function loadTags() {
  const r = await questionApi.tagList()
  tagCats.value = r.categories || []
  tags.value = r.tags || []
}
async function saveCat() {
  if (!catForm.value.name.trim()) { message.warning('请输入分类名称'); return }
  await questionApi.createCategory(catForm.value)
  showCatModal.value = false
  loadTags()
}
function deleteCat(c: any) {
  plainConfirm('删除标签类别？', `确定删除类别「${c.name}」吗？（该类别下已有标签请先调整类别）`, async () => {
    await questionApi.deleteCategory(c.id)
    await loadTags()
  })
}
async function saveTag() {
  if (!tagForm.value.name.trim()) { message.warning('标签名不能为空'); return }
  await questionApi.createTag(tagForm.value)
  showTagModal.value = false
  loadTags()
}
function deleteTag(t: any) {
  plainConfirm('删除标签？', `确定删除标签「${t.name}」吗？题目身上的此标签关联也会一并解除。`, async () => {
    await questionApi.deleteTag(t.id)
    await loadTags()
  })
}

// ================= 每日一句 =================
const dailyData = ref<any>({ categories: [], lines: [] })
const showDailyCatModal = ref(false)
const dailyCatForm = ref({ name: '', sortOrder: 10 })
const showDailyLineModal = ref(false)
const dailyLineForm = ref<any>({ categoryId: null, text: '', characterName: '', source: '', note: '' })

async function loadDaily() { dailyData.value = await opsApi.daily() }
async function saveDailyCat() {
  await opsApi.saveDailyCategory({ name: dailyCatForm.value.name, sort_order: dailyCatForm.value.sortOrder })
  showDailyCatModal.value = false
  await loadDaily()
}
async function saveDailyLine() {
  if (!dailyLineForm.value.text.trim()) { message.warning('句子内容不能为空'); return }
  await opsApi.saveDailyLine({ ...dailyLineForm.value, category_id: dailyLineForm.value.categoryId, character_name: dailyLineForm.value.characterName })
  showDailyLineModal.value = false
  await loadDaily()
}
function deleteDailyLine(l: any) {
  plainConfirm('删除该句子？', `确定删除「${String(l.text).slice(0, 24)}…」吗？`, async () => {
    await opsApi.deleteDailyLine(l.id)
    await loadDaily()
  })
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
        <div class="page-subtitle">自定义数据模块全 CRUD · 标签与同类同色 · 每日一句 · 文件与 PDF 批改报告</div>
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
            <NButton size="small" type="primary" secondary @click="catForm = { name: '', color: '#224d48' }; showCatModal = true">新建标签类别</NButton>
            <NButton size="small" @click="tagForm = { name: '', categoryId: tagCats[0]?.id || null, color: '' }; showTagModal = true">新建标签</NButton>
          </NSpace>
          <div v-for="c in tagCats" :key="c.id" style="margin-bottom:16px; padding:14px; border:1px solid var(--border-soft); border-radius:10px">
            <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:10px">
              <div style="display:flex; align-items:center; gap:8px">
                <span :style="{ width:'10px', height:'10px', borderRadius:'50%', background: c.color || '#224d48' }" />
                <strong>{{ c.name }}</strong>
                <span class="muted-sm">同类标签共享此色</span>
              </div>
              <NButton size="tiny" quaternary type="error" @click="deleteCat(c)">删除类别</NButton>
            </div>
            <div style="display:flex; flex-wrap:wrap; gap:8px">
              <NTag v-for="t in tags.filter(x => x.categoryId === c.id)" :key="t.id" :color="{ color: (c.color || '#224d48') + '1c', textColor: c.color || '#224d48', borderColor: 'transparent' }" closable @close="deleteTag(t)">
                {{ t.name }}
              </NTag>
            </div>
          </div>
        </NTabPane>

        <!-- 每日一句 -->
        <NTabPane name="daily" tab="每日一句">
          <NSpace style="margin-bottom:12px">
            <NButton size="small" secondary type="primary" @click="showDailyCatModal = true">新建句子分类</NButton>
            <NButton size="small" @click="dailyLineForm = { categoryId: dailyData.categories?.[0]?.id || null, text: '', characterName: '', source: '', note: '' }; showDailyLineModal = true">新增句子</NButton>
          </NSpace>
          <div class="muted-sm" style="margin-bottom:8px">分类：{{ (dailyData.categories || []).map((c: any) => c.name).join(' / ') }}</div>
          <table class="dm-table">
            <thead><tr><th>句子</th><th>出处角色</th><th>来源</th><th style="width:80px">操作</th></tr></thead>
            <tbody>
              <tr v-for="l in dailyData.lines || []" :key="l.id">
                <td>{{ l.text }}</td>
                <td>{{ l.character_name || l.characterName || '—' }}</td>
                <td class="muted-sm">{{ l.source }}</td>
                <td><NButton size="tiny" quaternary type="error" @click="deleteDailyLine(l)">删除</NButton></td>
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
                  <NButton size="tiny" quaternary type="error" @click="plainConfirm('删除文件？', `删除文件「${f.originalName}」将从磁盘移除，若题干引用了此 URL 会失效。`, () => opsApi.deleteFile(f.id).then(loadFilesReports))">删除</NButton>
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

    <NModal v-model:show="showCatModal" preset="card" title="新建标签类别" style="width:400px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="类别名称"><NInput v-model:value="catForm.name" /></NFormItem>
        <NFormItem label="类别代表色（同类标签同色）"><input type="color" v-model="catForm.color" style="width:60px; height:32px; border:none; background:none" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showCatModal = false">取消</NButton><NButton type="primary" @click="saveCat">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showTagModal" preset="card" title="新建标签" style="width:420px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="标签名称（页面只显示名字）"><NInput v-model:value="tagForm.name" /></NFormItem>
        <NFormItem label="所属类别"><NSelect v-model:value="tagForm.categoryId" :options="tagCats.map(c => ({ label: c.name, value: c.id }))" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showTagModal = false">取消</NButton><NButton type="primary" @click="saveTag">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showDailyCatModal" preset="card" title="新建句子分类" style="width:380px" :bordered="false">
      <NInput v-model:value="dailyCatForm.name" placeholder="如 诗词 / 动漫台词 / 名人名言" />
      <template #footer><NSpace justify="end"><NButton @click="showDailyCatModal = false">取消</NButton><NButton type="primary" @click="saveDailyCat">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showDailyLineModal" preset="card" title="新增每日一句" style="width:500px" :bordered="false">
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
.dm-table { width:100%; border-collapse:collapse; font-size:13px; background:var(--paper-card); }
.dm-table th, .dm-table td { border:1px solid var(--border-soft); padding:8px 10px; text-align:left; }
.dm-table th { background:var(--paper-bg-soft); font-weight:600; color:var(--brand); }
</style>
