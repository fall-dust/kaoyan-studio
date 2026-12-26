<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref } from 'vue'
import { NTabs, NTabPane, NCard, NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSwitch, NSelect, NSpin, NAlert, NCheckbox, NCheckboxGroup, NEmpty, useMessage } from 'naive-ui'
import { aiApi, questionApi } from '@/api'
import MarkdownView from '@/components/MarkdownView.vue'
import { useDanger } from '@/composables/useDanger'
import { useAppStore } from '@/stores/app'

const message = useMessage()
const { plainConfirm, dangerConfirm } = useDanger()
const appStore = useAppStore()

const activeTab = ref('providers')

// ---- 提供商 ----
const providers = ref<any[]>([])
const loadingProviders = ref(false)
const showProviderModal = ref(false)
const providerForm = ref<any>({ id: null, name: '', baseUrl: '', model: '', apiKeyInput: '', enabled: true })
const testing = ref(false)
const testingRowId = ref<number | null>(null)
const testResult = ref<any>(null)
const showTestModal = ref(false)

async function loadProviders() {
  loadingProviders.value = true
  try { providers.value = await aiApi.providers() } finally { loadingProviders.value = false }
}

function openProvider(p?: any) {
  providerForm.value = p
    ? { id: p.id, name: p.name, baseUrl: p.baseUrl, model: p.model, apiKeyInput: '', enabled: p.enabled !== false }
    : { id: null, name: '', baseUrl: 'https://api.deepseek.com', model: 'deepseek-chat', apiKeyInput: '', enabled: true }
  showProviderModal.value = true
}

async function saveProvider() {
  if (!providerForm.value.name || !providerForm.value.baseUrl || !providerForm.value.model) { message.warning('请填写名称、接口地址和模型名'); return }
  const body: any = { ...providerForm.value }
  if (!body.apiKeyInput) delete body.apiKeyInput
  if (body.id) await aiApi.updateProvider(body.id, body)
  else await aiApi.createProvider(body)
  showProviderModal.value = false
  message.success('提供商已保存')
  await loadProviders()
}

function toggleProvider(p: any) {
  aiApi.toggleProvider(p.id, !p.enabled).then(() => { message.success(p.enabled ? '已停用' : '已启用'); loadProviders() })
}

function deleteProvider(p: any) {
  plainConfirm('移除模型提供商？', `确定移除「${p.name}」吗？移除后将从列表删除（不可恢复，但可重新添加）。`, async () => {
    await aiApi.deleteProvider(p.id)
    message.success('提供商已移除')
    await loadProviders()
  }, '移除提供商')
}

async function runProviderTest(payload: any, rowId?: number | null) {
  if (rowId) testingRowId.value = rowId
  else testing.value = true
  try {
    const r: any = await aiApi.testProvider(payload)
    testResult.value = r
    showTestModal.value = true
    if (r?.ok) message.success(`连通正常：${r.model}（${r.latencyMs}ms）`)
    else message.error(`目标配置测试失败：${r?.error || '未知错误'}`)
    return r
  } finally { testing.value = false; testingRowId.value = null }
}

function testActiveProvider() {
  const active = providers.value.find(p => p.isActive)
  runProviderTest(active ? { providerId: active.id, baseUrl: active.baseUrl, model: active.model } : {}, null)
}
function testProviderRow(p: any) {
  runProviderTest({ providerId: p.id, baseUrl: p.baseUrl, model: p.model }, p.id)
}
function testFormProvider() {
  const f = providerForm.value
  runProviderTest({
    providerId: f.id || undefined,
    baseUrl: f.baseUrl || undefined,
    model: f.model || undefined,
    apiKey: f.apiKeyInput || undefined,
  }, null)
}

// ---- 提示词 ----
const prompts = ref<any[]>([])
const showPromptModal = ref(false)
const promptForm = ref<any>({ slotKey: '', title: '', content: '', note: '' })

async function loadPrompts() { prompts.value = await aiApi.prompts() }

function editPrompt(p: any, version?: any) {
  promptForm.value = { slotKey: p.slotKey || p.slot_key || p.code, title: version?.title || p.title || '', content: version?.content || p.content || '', note: '基于当前版本微调后另存新版本' }
  showPromptModal.value = true
}

async function savePrompt() {
  await aiApi.savePrompt(promptForm.value)
  message.success('已保存为新提示词版本')
  showPromptModal.value = false
  await loadPrompts()
}

async function activatePromptVersion(id: number) {
  await aiApi.activatePromptVersion(id)
  message.success('已激活该提示词版本')
  await loadPrompts()
}

// ---- DAG 任务 ----
const tasks = ref<any[]>([])
const taskDetail = ref<any>(null)
const showTaskCreate = ref(false)
const taskForm = ref<{ questionIdText: string; modules: string }>({ questionIdText: '', modules: '题干精讲,答案推导,易错点诊断' })

async function loadTasks() {
  tasks.value = await aiApi.tasks()
  if (taskDetail.value) {
    try { taskDetail.value = await aiApi.taskDetail(taskDetail.value.id) } catch { taskDetail.value = null }
  }
}

async function createTask() {
  const qidStr = taskForm.value.questionIdText.trim()
  if (!qidStr) { message.warning('请输入题目 qid 或数字 ID'); return }
  let qNumId = 0
  if (/^\d+$/.test(qidStr)) qNumId = Number(qidStr)
  else {
    const list = await questionApi.search({ keyword: qidStr })
    const match = (list || []).find(q => q.qid === qidStr) || list?.[0]
    if (!match) { message.warning('未找到对应题目，请确认 qid 或数字 ID'); return }
    qNumId = match.id
  }
  const modules = taskForm.value.modules.split(/[,，]/).map(s => s.trim()).filter(Boolean)
  const created = await aiApi.createTask({ questionId: qNumId, modules: modules.length ? modules : undefined })
  message.success('AI 解析 DAG 任务已创建')
  showTaskCreate.value = false
  await loadTasks()
  if (created?.id) viewTask(created.id)
}

async function viewTask(id: number) {
  try { taskDetail.value = await aiApi.taskDetail(id) } catch { taskDetail.value = null }
}

function taskStateOf(t: any) { return String(t.state || t.status || 'PENDING') }
function stepStateOf(st: any) { return String(st.state || st.status || 'PENDING') }
function taskTagType(s: string): 'success' | 'error' | 'warning' | 'info' | 'default' {
  return s === 'SUCCESS' || s === 'DONE' ? 'success' : s === 'FAILED' ? 'error' : s === 'CANCELLED' ? 'warning' : s === 'RUNNING' ? 'info' : 'default'
}

function retryStep(taskId: number, st: any, idx: number) {
  const key = String(st.step_key || st.stepKey || ('step_' + idx))
  aiApi.retryStep(taskId, key).then(async () => {
    message.success('已重新触发该步骤')
    await loadTasks()
  }).catch((e: any) => message.error(e?.message || '重试失败'))
}

async function cancelTask(t: any) {
  plainConfirm('取消 DAG 解析任务？', `确定取消任务 #${t.id} 吗？当前正在执行的单步模型调用结束后不再启动后续步骤，已生成的步骤结果保留。`, async () => {
    await aiApi.cancelTask(t.id)
    message.success('已发送取消指令，任务状态已标记取消')
    await loadTasks()
  }, '取消任务')
}

function deleteTask(t: any) {
  plainConfirm('删除该任务记录？', `确定删除任务 #${t.id} 及其步骤记录吗？若任务仍在运行会先将其标记取消（已生成的 AI 版本不受影响）。`, async () => {
    await aiApi.deleteTask(t.id)
    if (taskDetail.value?.id === t.id) taskDetail.value = null
    message.success('任务记录已删除')
    await loadTasks()
  }, '删除任务')
}

// ---- 按 qid 查 AI 解析版本 ----
const versionQidInput = ref('')
const versionQuestion = ref<any>(null)
const versionList = ref<any[]>([])
const previewVersionDetail = ref<any>(null)
const previewIndices = ref<number[]>([])

async function searchVersionQuestion() {
  const kw = versionQidInput.value.trim()
  if (!kw) { message.warning('请输入题号 qid'); return }
  const list = await questionApi.search({ keyword: kw })
  const q = (list || []).find(x => x.qid === kw) || list?.[0]
  if (!q) { message.warning('未找到该题目'); return }
  versionQuestion.value = q
  versionList.value = await aiApi.versions(q.id)
  previewVersionDetail.value = null
}
async function viewVerDetail(vid: number) {
  const d = await aiApi.versionDetail(vid)
  previewVersionDetail.value = d
  previewIndices.value = (d?.blocks || []).map((_: any, i: number) => i)
}
function blockText(b: any) { return String(b?.content ?? b?.md ?? b?.html ?? b?.text ?? '').trim() }
async function applyVerBlocks(all = false) {
  if (!versionQuestion.value || !previewVersionDetail.value) return
  const indices = all ? undefined : previewIndices.value
  if (indices && !indices.length) { message.warning('请先勾选要回填的模块'); return }
  await aiApi.applyVersion(versionQuestion.value.id, previewVersionDetail.value.id, indices ? { indices, syncAnalysis: true, setActive: true } : { setActive: true })
  message.success(`已回填 ${indices ? indices.length : '全部'} 个模块并激活该版本`)
  await searchVersionQuestion()
}
function removeVer(v: any) {
  dangerConfirm('AI_VERSION_DELETE', { versionId: v.id }, {
    title: `删除 AI 版本 #${v.id}？`,
    onDone: async () => {
      previewVersionDetail.value = null
      if (versionQuestion.value) versionList.value = await aiApi.versions(versionQuestion.value.id)
      await appStore.refreshUndo()
    },
  })
}

let pollTimer: any = null
onMounted(() => {
  loadProviders()
  loadPrompts()
  loadTasks()
  pollTimer = setInterval(() => {
    if (tasks.value.some(t => taskStateOf(t) === 'RUNNING')) loadTasks().catch(() => {})
  }, 5000)
})
onBeforeUnmount(() => { if (pollTimer) clearInterval(pollTimer) })
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">AI 工坊</h1>
        <div class="page-subtitle">多模型提供商插拔与切换 · 精准目标连通测试 · 提示词版本治理 · 固定 DAG 多步解析任务（可取消/删除/重试）</div>
      </div>
      <NSpace>
        <NButton secondary :loading="testing" @click="testActiveProvider">测试当前激活提供商</NButton>
      </NSpace>
    </div>

    <NCard class="paper-card" :bordered="false">
      <NTabs v-model:value="activeTab" type="line" animated>
        <!-- 提供商 -->
        <NTabPane name="providers" tab="模型提供商">
          <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:14px">
            <span class="muted" style="font-size:13px">支持单家新增、改名、启停、激活切换与移除，列表绝不只增不减；「测试」严格针对该行/表单填写的 Base URL 与模型配置。</span>
            <NButton type="primary" size="small" @click="openProvider()">新增提供商</NButton>
          </div>
          <NSpin :show="loadingProviders">
            <div class="provider-grid">
              <div v-for="p in providers" :key="p.id" class="paper-card prov-card" :style="p.isActive ? 'border-color: var(--brand)' : ''">
                <div style="display:flex; justify-content:space-between; align-items:center">
                  <strong style="font-size:15px">{{ p.name }}</strong>
                  <NSpace size="small">
                    <NTag v-if="p.isActive" size="tiny" type="success" :bordered="false">当前激活</NTag>
                    <NTag v-if="!p.enabled" size="tiny" type="warning" :bordered="false">已停用</NTag>
                  </NSpace>
                </div>
                <div class="muted-sm" style="margin:8px 0 4px">接口：{{ p.baseUrl }}</div>
                <div class="muted-sm">模型：{{ p.model }} · 密钥：{{ p.apiKeyMasked || '未设置' }}</div>
                <div style="display:flex; gap:6px; flex-wrap:wrap; margin-top:12px">
                  <NButton v-if="!p.isActive" size="tiny" type="primary" @click="aiApi.activateProvider(p.id).then(() => loadProviders())">设为激活</NButton>
                  <NButton size="tiny" type="info" secondary :loading="testingRowId === p.id" @click="testProviderRow(p)">测试</NButton>
                  <NButton size="tiny" secondary @click="toggleProvider(p)">{{ p.enabled ? '停用' : '启用' }}</NButton>
                  <NButton size="tiny" @click="openProvider(p)">编辑</NButton>
                  <NButton size="tiny" type="error" quaternary @click="deleteProvider(p)">移除</NButton>
                </div>
              </div>
            </div>
          </NSpin>
        </NTabPane>

        <!-- 提示词 -->
        <NTabPane name="prompts" tab="提示词版本">
          <div class="prompt-list">
            <div v-for="p in prompts" :key="p.slotKey || p.id" class="paper-card" style="padding:14px 16px; margin-bottom:10px">
              <div style="display:flex; justify-content:space-between; align-items:center">
                <div>
                  <strong>{{ p.title || p.slotKey || p.slot_key }}</strong>
                  <NTag size="tiny" :bordered="false" type="info" style="margin-left:8px">{{ p.slotKey || p.slot_key }}</NTag>
                </div>
                <NButton size="tiny" secondary type="primary" @click="editPrompt(p)">编辑并另存新版本</NButton>
              </div>
              <pre class="prompt-pre">{{ String(p.content || p.currentContent || '').slice(0, 360) }}{{ String(p.content || p.currentContent || '').length > 360 ? '…' : '' }}</pre>
              <div v-if="p.versions?.length" style="margin-top:8px; display:flex; gap:6px; flex-wrap:wrap">
                <NTag v-for="v in p.versions.slice(0, 8)" :key="v.id" size="tiny" :type="v.is_active ? 'success' : 'default'" :bordered="false" style="cursor:pointer" @click="activatePromptVersion(v.id)">
                  v{{ v.version_no || v.id }} {{ v.is_active ? '（生效中）' : '点击激活' }}
                </NTag>
              </div>
            </div>
          </div>
        </NTabPane>

        <!-- 任务 -->
        <NTabPane name="tasks" tab="DAG 解析任务">
          <div style="display:flex; justify-content:space-between; margin-bottom:12px">
            <span class="muted" style="font-size:12.5px">单次 AI 请求拆为固定 DAG 多模块分步执行；支持取消运行中的任务、删除任务记录、单步失败重试（运行中自动刷新状态）。</span>
            <NSpace size="small">
              <NButton size="small" quaternary @click="loadTasks">刷新</NButton>
              <NButton type="primary" size="small" @click="showTaskCreate = true">创建解析任务</NButton>
            </NSpace>
          </div>
          <div style="display:grid; grid-template-columns: 1fr 1.3fr; gap:14px">
            <div style="display:flex; flex-direction:column; gap:8px; max-height:62vh; overflow-y:auto">
              <div v-for="t in tasks" :key="t.id" class="paper-card" :style="{ padding:'10px 12px', cursor:'pointer', borderColor: taskDetail?.id === t.id ? 'var(--brand)' : undefined }" @click="viewTask(t.id)">
                <div style="display:flex; justify-content:space-between">
                  <strong>任务 #{{ t.id }}（{{ t.task_code }}）</strong>
                  <NTag size="tiny" :type="taskTagType(taskStateOf(t))" :bordered="false">{{ taskStateOf(t) }}</NTag>
                </div>
                <div class="muted-sm" style="margin-top:4px">questionId={{ t.question_id || t.questionId }} · 进度 {{ t.finished_steps }}/{{ t.total_steps }} · {{ String(t.created_at || '').slice(0, 19) }}</div>
              </div>
              <NEmpty v-if="!tasks.length" description="暂无解析任务" size="small" style="padding:20px 0" />
            </div>
            <div v-if="taskDetail" class="paper-card" style="padding:14px; max-height:62vh; overflow-y:auto">
              <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:10px; flex-wrap:wrap; gap:8px">
                <h4 style="margin:0">任务 #{{ taskDetail.id }} 步骤详情 <NTag size="tiny" :type="taskTagType(taskStateOf(taskDetail))" :bordered="false">{{ taskStateOf(taskDetail) }}</NTag></h4>
                <NSpace size="small">
                  <NButton v-if="taskStateOf(taskDetail) === 'RUNNING' || taskStateOf(taskDetail) === 'PENDING'" size="tiny" type="warning" secondary @click="cancelTask(taskDetail)">取消任务</NButton>
                  <NButton size="tiny" type="error" quaternary @click="deleteTask(taskDetail)">删除任务</NButton>
                </NSpace>
              </div>
              <div v-if="taskDetail.steps?.length" style="margin-top:8px">
                <div v-for="(st, i) in taskDetail.steps" :key="st.id || i" style="padding:8px 0; border-top:1px solid var(--border-soft); font-size:12.5px">
                  <div style="display:flex; justify-content:space-between; align-items:center">
                    <span><strong>Step {{ i + 1 }}</strong>：{{ st.title }} <NTag size="tiny" :type="taskTagType(stepStateOf(st))" :bordered="false">{{ stepStateOf(st) }}</NTag></span>
                    <NButton v-if="stepStateOf(st) === 'FAILED' || stepStateOf(st) === 'ERROR' || stepStateOf(st) === 'CANCELLED'" size="tiny" type="warning" @click="retryStep(taskDetail.id, st, i)">重试本步</NButton>
                  </div>
                  <div v-if="st.output_text" class="step-out"><MarkdownView :text="String(st.output_text)" compact /></div>
                </div>
              </div>
            </div>
          </div>
        </NTabPane>

        <!-- AI 版本查询 -->
        <NTabPane name="versions" tab="题目 AI 解析版本">
          <div style="display:flex; gap:10px; margin-bottom:14px">
            <NInput v-model:value="versionQidInput" placeholder="输入题号 qid，如 2009-1 或 2018-1" style="width:260px" @keyup.enter="searchVersionQuestion" />
            <NButton type="primary" size="small" @click="searchVersionQuestion">查询解析版本</NButton>
          </div>
          <div v-if="versionQuestion" style="margin-bottom:10px">题目：<strong>{{ versionQuestion.qid }}</strong>（{{ versionList.length }} 个版本）</div>
          <div v-for="v in versionList" :key="v.id" style="display:flex; justify-content:space-between; align-items:center; padding:8px 12px; border:1px solid var(--border-soft); border-radius:8px; margin-bottom:6px">
            <span>{{ v.label || v.versionCode || v.version_code }} <span class="muted-sm">{{ v.model }}</span> <NTag v-if="v.isActive || v.is_active" size="tiny" type="success" :bordered="false">生效中</NTag></span>
            <NSpace size="small">
              <NButton size="tiny" quaternary @click="viewVerDetail(v.id)">预览并勾选模块</NButton>
              <NButton size="tiny" secondary @click="aiApi.activateVersion(versionQuestion.id, v.id).then(() => { message.success('已激活'); searchVersionQuestion() })">激活</NButton>
              <NButton size="tiny" tertiary type="primary" @click="applyVerBlocks(true)">全量回填</NButton>
              <NButton size="tiny" quaternary type="error" @click="removeVer(v)">删除</NButton>
            </NSpace>
          </div>
          <div v-if="previewVersionDetail" class="paper-card" style="padding:14px; margin-top:12px">
            <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:10px">
              <strong>版本 #{{ previewVersionDetail.id }} 模块预览（勾选部分回填）</strong>
              <NSpace size="small">
                <NButton size="tiny" type="primary" :disabled="!previewIndices.length" @click="applyVerBlocks(false)">回填勾选模块（{{ previewIndices.length }}）</NButton>
                <NButton size="tiny" quaternary @click="previewVersionDetail = null">关闭</NButton>
              </NSpace>
            </div>
            <NCheckboxGroup v-model:value="previewIndices">
              <div v-for="(b, idx) in (previewVersionDetail.blocks || [])" :key="idx" style="margin-bottom:10px; padding:8px 10px; background:var(--paper-bg-soft); border-radius:6px">
                <NCheckbox :value="idx"><strong style="color:var(--brand)">{{ b.title || ('模块 ' + (idx + 1)) }}</strong></NCheckbox>
                <MarkdownView :text="blockText(b)" compact />
              </div>
            </NCheckboxGroup>
          </div>
        </NTabPane>
      </NTabs>
    </NCard>

    <!-- 提供商精准测试弹窗 -->
    <NModal v-model:show="showTestModal" preset="card" title="模型连通测试结果" style="width:min(560px,92vw)" :bordered="false">
      <template v-if="testResult">
        <NAlert :type="testResult.ok ? 'success' : 'error'" :bordered="false" style="margin-bottom:10px">
          {{ testResult.ok ? `连接成功（模型回复：${testResult.reply}）` : `连接失败：${testResult.error}` }}
        </NAlert>
        <div class="muted-sm">目标接口：{{ testResult.baseUrl }}</div>
        <div class="muted-sm">测试模型：{{ testResult.model }} · 耗时 {{ testResult.latencyMs }} ms<span v-if="testResult.providerId"> · 提供商 #{{ testResult.providerId }}</span></div>
      </template>
    </NModal>

    <!-- 提供商弹窗 -->
    <NModal v-model:show="showProviderModal" preset="card" :title="providerForm.id ? '编辑提供商' : '新增提供商'" style="width:min(520px,92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="自定义名称"><NInput v-model:value="providerForm.name" placeholder="如 DeepSeek 官方 / Kimi / 通义千问" /></NFormItem>
        <NFormItem label="Base URL"><NInput v-model:value="providerForm.baseUrl" placeholder="https://api.deepseek.com" /></NFormItem>
        <NFormItem label="模型名 Model"><NInput v-model:value="providerForm.model" placeholder="deepseek-chat" /></NFormItem>
        <NFormItem :label="providerForm.id ? 'API Key（留空保持原密钥不变；测试时也会用原密钥）' : 'API Key'"><NInput v-model:value="providerForm.apiKeyInput" type="password" show-password-on="click" placeholder="sk-..." /></NFormItem>
        <NFormItem label="是否启用"><NSwitch v-model:value="providerForm.enabled" /></NFormItem>
      </NForm>
      <template #footer>
        <div style="display:flex; justify-content:space-between; width:100%">
          <NButton secondary type="info" :loading="testing" @click="testFormProvider">测试当前表单配置</NButton>
          <NSpace justify="end">
            <NButton @click="showProviderModal = false">取消</NButton>
            <NButton type="primary" @click="saveProvider">保存</NButton>
          </NSpace>
        </div>
      </template>
    </NModal>

    <!-- 提示词弹窗 -->
    <NModal v-model:show="showPromptModal" preset="card" title="编辑提示词（另存新版本）" style="width:min(760px,92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="槽位 Key"><NInput v-model:value="promptForm.slotKey" disabled /></NFormItem>
        <NFormItem label="版本说明 Note"><NInput v-model:value="promptForm.note" /></NFormItem>
        <NFormItem label="提示词正文"><NInput v-model:value="promptForm.content" type="textarea" :rows="12" style="font-family:monospace" /></NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showPromptModal = false">取消</NButton>
          <NButton type="primary" @click="savePrompt">保存新版本</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 新建任务弹窗 -->
    <NModal v-model:show="showTaskCreate" preset="card" title="创建固定 DAG 解析任务" style="width:min(520px,92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="目标题目 qid 或数字 ID"><NInput v-model:value="taskForm.questionIdText" placeholder="如 2009-1" /></NFormItem>
        <NFormItem label="解析模块序列（用逗号分隔，每个模块对应 DAG 一步）"><NInput v-model:value="taskForm.modules" type="textarea" rows="2" /></NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showTaskCreate = false">取消</NButton>
          <NButton type="primary" @click="createTask">创建</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.provider-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(300px, 1fr)); gap: 12px; }
.prov-card { padding: 14px 16px; }
.prompt-pre { white-space: pre-wrap; word-break: break-all; font-size: 12px; background: var(--paper-bg-soft); padding: 10px; border-radius: 8px; margin: 10px 0 0; color: var(--ink-secondary); }
.step-out { margin-top: 6px; max-height: 160px; overflow-y: auto; background: var(--paper-bg-soft); padding: 8px 10px; border-radius: 6px; }
</style>
