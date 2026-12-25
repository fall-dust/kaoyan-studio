<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NTabs, NTabPane, NCard, NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSwitch, NTable, NSelect, NInputNumber, NSpin, NAlert, useMessage } from 'naive-ui'
import { aiApi, questionApi } from '@/api'
import MarkdownView from '@/components/MarkdownView.vue'
import { useDanger } from '@/composables/useDanger'

const message = useMessage()
const { plainConfirm } = useDanger()

const activeTab = ref('providers')

// ---- 提供商 ----
const providers = ref<any[]>([])
const loadingProviders = ref(false)
const showProviderModal = ref(false)
const providerForm = ref<any>({ id: null, name: '', baseUrl: '', model: '', apiKeyInput: '', enabled: true })
const testing = ref(false)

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
  message.success('提供商配置已保存')
  showProviderModal.value = false
  await loadProviders()
}

async function toggleProvider(p: any) {
  await aiApi.toggleProvider(p.id, !p.enabled)
  await loadProviders()
}

function deleteProvider(p: any) {
  plainConfirm('移除该 AI 提供商？', `确定移除「${p.name}」（${p.baseUrl}）吗？若它是当前激活提供商请先切换其它激活项。`, async () => {
    await aiApi.deleteProvider(p.id)
    await loadProviders()
    message.success('已移除')
  }, '移除提供商')
}

async function testProvider() {
  testing.value = true
  try {
    const r = await aiApi.testProvider({ prompt: '请回复“连接正常”' })
    message.success('模型连通测试返回：' + (r?.reply || '正常'))
  } finally { testing.value = false }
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

// ---- 任务 ----
const tasks = ref<any[]>([])
const taskDetail = ref<any>(null)
const showTaskCreate = ref(false)
const taskForm = ref<{ questionIdText: string; modules: string }>({ questionIdText: '', modules: '题干精讲,答案推导,易错点诊断' })

async function loadTasks() { tasks.value = await aiApi.tasks() }

async function createTask() {
  const qidStr = taskForm.value.questionIdText.trim()
  // 支持输入 qid（如 2009-1）或数字 ID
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
  taskDetail.value = await aiApi.taskDetail(id)
}

function retryStep(taskId: number, stepIndex: number) {
  aiApi.retryStep(taskId, stepIndex).then(async () => {
    message.success('已重新触发该步骤')
    await loadTasks()
    if (taskDetail.value?.id === taskId) taskDetail.value = await aiApi.taskDetail(taskId)
  })
}

// ---- 按 qid 查 AI 解析版本 ----
const versionQidInput = ref('')
const versionQuestion = ref<any>(null)
const versionList = ref<any[]>([])
const previewVersionDetail = ref<any>(null)

async function searchVersionQuestion() {
  const list = await questionApi.search({ keyword: versionQidInput.value.trim() })
  const q = (list || []).find(x => x.qid === versionQidInput.value.trim()) || list?.[0]
  if (!q) { message.warning('未找到该题目'); return }
  versionQuestion.value = q
  versionList.value = await aiApi.versions(q.id)
}
async function viewVerDetail(vid: number) { previewVersionDetail.value = await aiApi.versionDetail(vid) }

onMounted(() => {
  loadProviders()
  loadPrompts()
  loadTasks()
})
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">AI 工坊</h1>
        <div class="page-subtitle">多模型提供商插拔与切换 · 提示词版本治理 · 固定 DAG 多步解析任务</div>
      </div>
      <NSpace>
        <NButton secondary :loading="testing" @click="testProvider">测试当前模型连通</NButton>
      </NSpace>
    </div>

    <NCard class="paper-card" :bordered="false">
      <NTabs v-model:value="activeTab" type="line" animated>
        <!-- 提供商 -->
        <NTabPane name="providers" tab="模型提供商">
          <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:14px">
            <span class="muted" style="font-size:13px">支持单家新增、改名、启停、激活切换与移除，列表绝不只增不减。</span>
            <NButton type="primary" size="small" @click="openProvider()">新增提供商</NButton>
          </div>
          <NSpin :show="loadingProviders">
            <div class="provider-grid">
              <div v-for="p in providers" :key="p.id" class="paper-card prov-card" :style="p.isActive ? 'border-color: var(--brand)' : ''">
                <div style="display:flex; justify-content:space-between; align-items:center">
                  <strong style="font-size:15px">{{ p.name }}</strong>
                  <NSpace size="small">
                    <NTag v-if="p.isActive" size="tiny" type="success" :bordered="false">当前激活</NTag>
                    <NTag size="tiny" :type="p.enabled ? 'info' : 'default'" :bordered="false">{{ p.enabled ? '已启用' : '已停用' }}</NTag>
                  </NSpace>
                </div>
                <div class="muted-sm" style="margin:8px 0 4px">接口：{{ p.baseUrl }}</div>
                <div class="muted-sm">模型：{{ p.model }} · 密钥：{{ p.apiKeyMasked || '未设置' }}</div>
                <div style="display:flex; gap:6px; flex-wrap:wrap; margin-top:12px">
                  <NButton v-if="!p.isActive" size="tiny" type="primary" @click="aiApi.activateProvider(p.id).then(() => loadProviders())">设为激活</NButton>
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
            <span class="muted" style="font-size:12.5px">单次 AI 请求拆为固定 DAG 多模块分步执行，支持单步失败重试。</span>
            <NButton type="primary" size="small" @click="showTaskCreate = true">创建解析任务</NButton>
          </div>
          <div style="display:grid; grid-template-columns: 1fr 1.2fr; gap:14px">
            <div style="display:flex; flex-direction:column; gap:8px; max-height:62vh; overflow-y:auto">
              <div v-for="t in tasks" :key="t.id" class="paper-card" :style="{ padding:'10px 12px', cursor:'pointer', borderColor: taskDetail?.id === t.id ? 'var(--brand)' : undefined }" @click="viewTask(t.id)">
                <div style="display:flex; justify-content:space-between">
                  <strong>任务 #{{ t.id }}</strong>
                  <NTag size="tiny" :type="t.status === 'DONE' || t.status === 'SUCCESS' ? 'success' : t.status === 'FAILED' ? 'error' : 'info'" :bordered="false">{{ t.status }}</NTag>
                </div>
                <div class="muted-sm" style="margin-top:4px">questionId={{ t.question_id || t.questionId }} · {{ t.created_at || t.createdAt }}</div>
              </div>
            </div>
            <div v-if="taskDetail" class="paper-card" style="padding:14px; max-height:62vh; overflow-y:auto">
              <h4 style="margin:0 0 10px">任务 #{{ taskDetail.id }} 步骤详情</h4>
              <pre class="prompt-pre">{{ JSON.stringify(taskDetail, null, 2).slice(0, 3500) }}</pre>
              <div v-if="taskDetail.steps?.length" style="margin-top:10px">
                <div v-for="(st, i) in taskDetail.steps" :key="i" style="display:flex; justify-content:space-between; padding:6px 0; border-top:1px solid var(--border-soft); font-size:12.5px">
                  <span>Step {{ i + 1 }}：{{ st.title || st.moduleTitle || st.name }}（{{ st.status }}）</span>
                  <NButton v-if="st.status === 'FAILED' || st.status === 'ERROR'" size="tiny" type="warning" @click="retryStep(taskDetail.id, i)">重试本步</NButton>
                </div>
              </div>
            </div>
          </div>
        </NTabPane>

        <!-- AI 版本查询 -->
        <NTabPane name="versions" tab="题目 AI 解析版本">
          <div style="display:flex; gap:10px; margin-bottom:14px">
            <NInput v-model:value="versionQidInput" placeholder="输入题号 qid，如 2009-1" style="width:260px" @keyup.enter="searchVersionQuestion" />
            <NButton type="primary" size="small" @click="searchVersionQuestion">查询解析版本</NButton>
          </div>
          <div v-if="versionQuestion" style="margin-bottom:10px">题目：<strong>{{ versionQuestion.qid }}</strong>（{{ versionList.length }} 个版本）</div>
          <div v-for="v in versionList" :key="v.id" style="display:flex; justify-content:space-between; align-items:center; padding:8px 12px; border:1px solid var(--border-soft); border-radius:8px; margin-bottom:6px">
            <span>{{ v.label || v.version_code }} <span class="muted-sm">{{ v.model }}</span> <NTag v-if="v.is_active" size="tiny" type="success" :bordered="false">生效中</NTag></span>
            <NSpace size="small">
              <NButton size="tiny" quaternary @click="viewVerDetail(v.id)">预览</NButton>
              <NButton size="tiny" secondary @click="aiApi.activateVersion(versionQuestion.id, v.id).then(() => { message.success('已激活'); searchVersionQuestion() })">激活</NButton>
              <NButton size="tiny" tertiary type="primary" @click="aiApi.applyVersion(versionQuestion.id, v.id).then(() => message.success('已回填题目字段'))">回填题目</NButton>
            </NSpace>
          </div>
          <div v-if="previewVersionDetail" class="paper-card" style="padding:12px; margin-top:12px">
            <NButton size="tiny" quaternary style="float:right" @click="previewVersionDetail = null">关闭</NButton>
            <pre class="prompt-pre">{{ JSON.stringify(previewVersionDetail, null, 2).slice(0, 4000) }}</pre>
          </div>
        </NTabPane>
      </NTabs>
    </NCard>

    <!-- 提供商弹窗 -->
    <NModal v-model:show="showProviderModal" preset="card" :title="providerForm.id ? '编辑提供商' : '新增提供商'" style="width:min(520px,92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="自定义名称"><NInput v-model:value="providerForm.name" placeholder="如 DeepSeek 官方 / Kimi / 通义千问" /></NFormItem>
        <NFormItem label="Base URL"><NInput v-model:value="providerForm.baseUrl" placeholder="https://api.deepseek.com" /></NFormItem>
        <NFormItem label="模型名 Model"><NInput v-model:value="providerForm.model" placeholder="deepseek-chat" /></NFormItem>
        <NFormItem :label="providerForm.id ? 'API Key（留空保持原密钥不变）' : 'API Key'"><NInput v-model:value="providerForm.apiKeyInput" type="password" show-password-on="click" placeholder="sk-..." /></NFormItem>
        <NFormItem label="是否启用"><NSwitch v-model:value="providerForm.enabled" /></NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showProviderModal = false">取消</NButton>
          <NButton type="primary" @click="saveProvider">保存</NButton>
        </NSpace>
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
</style>
