<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSelect, NSwitch, NSpin, NAlert, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import SecretInput from '@/components/SecretInput.vue'
import { aiApi, aiActionApi, aiEvalApi, aiRolloutApi } from '@/api'
import { useDanger } from '@/composables/useDanger'
import { useAuthStore } from '@/stores/auth'
import { AI_PROVIDER_PRESETS, guessModelVision, isNonChatModelId } from '@/utils/aiProviderPresets'

const message = useMessage()
const { plainConfirm } = useDanger()
const router = useRouter()
const auth = useAuthStore()

// 与后端 @PreAuthorize("hasAuthority('system:admin')") 精确对齐（不受前端 isAdmin 角色放宽影响）
const canManagePrompts = computed(() => (auth.user?.permissions || []).includes('system:admin'))

// ---- 我的模型与密钥（严格私有，仅本人可见可用，系统不提供公共密钥） ----
const providers = ref<any[]>([])
const loadingProviders = ref(false)
const showProviderModal = ref(false)
const providerForm = ref<any>({ id: null, name: '', baseUrl: '', model: '', apiKeyInput: '', enabled: true })
const originalBaseUrl = ref('')
const savingProvider = ref(false)
const testing = ref(false)
const testingRowId = ref<number | null>(null)
const testResult = ref<any>(null)
const showTestModal = ref(false)
// 卡片明文展示缓存：仅保存在当前页面内存，刷新即清空；编辑弹窗回填独立处理
const revealedKeys = ref<Record<number, string>>({})
const revealingId = ref<number | null>(null)
const formRevealing = ref(false)
const providerFormSession = ref(0)

const activeProvider = computed(() => providers.value.find((p: any) => p.isActive && p.enabled !== false) || null)

async function loadProviders() {
  loadingProviders.value = true
  try { providers.value = await aiApi.providers() } catch { providers.value = [] } finally { loadingProviders.value = false }
}

// ---- 服务商模板与模型拉取（模板仅预填起步，名称/BaseURL/模型均可自由改，也支持纯自定义） ----
const selectedPresetKey = ref('deepseek')
const remoteModels = ref<string[]>([])
const remoteVisionMap = ref<Record<string, boolean>>({})
const loadingModels = ref(false)
const testingSaving = ref(false)

const presetGroupOptions = computed(() => {
  const groups: { type: 'group'; label: string; key: string; children: { label: string; value: string }[] }[] = []
  for (const p of AI_PROVIDER_PRESETS) {
    let g = groups.find(x => x.label === p.group)
    if (!g) {
      g = { type: 'group', label: p.group, key: 'grp_' + p.group, children: [] }
      groups.push(g)
    }
    g.children.push({ label: p.name, value: p.key })
  }
  return groups
})
const currentPreset = computed(() => AI_PROVIDER_PRESETS.find(x => x.key === selectedPresetKey.value) || null)

const modelSelectOptions = computed(() => {
  const seen = new Set<string>()
  const out: { label: string; value: string; vision: boolean }[] = []
  const push = (id: string) => {
    if (!id || seen.has(id)) return
    seen.add(id)
    out.push({ label: id, value: id, vision: remoteVisionMap.value[id] !== undefined ? remoteVisionMap.value[id] : guessModelVision(id, currentPreset.value) })
  }
  ;(currentPreset.value?.models || []).forEach((m: any) => push(m.id))
  remoteModels.value.forEach(id => push(id))
  return out
})

function renderModelLabel(opt: any) {
  return h('div', { style: 'display:flex;align-items:center;justify-content:space-between;gap:10px;width:100%' }, [
    h('span', { style: 'word-break:break-all' }, opt.label),
    opt.vision ? h(NTag, { size: 'tiny', type: 'success', bordered: false }, { default: () => '支持看图' }) : null,
  ])
}

// 防止浏览器把模型名搜索框自动填入表单内容（API Key 由 SecretInput 统一规避密码管理器）
const modelInputProps = { autocomplete: 'off', name: 'aiModelSearch', 'data-1p-ignore': 'true', 'data-lpignore': 'true' }

const modelVisionHint = computed(() => {
  const m = String(providerForm.value.model || '').trim()
  if (!m) return null
  if (isNonChatModelId(m)) {
    return { ok: false, isError: true, text: '这不是对话模型（疑似向量嵌入 / 绘图 / 语音模型），调聊天接口会报 404。请点「拉取可用模型」挑选对话模型，或填 ep- 接入点 ID' }
  }
  const vision = remoteVisionMap.value[m] !== undefined ? remoteVisionMap.value[m] : guessModelVision(m, currentPreset.value)
  if (vision) {
    return { ok: true, isError: false, text: '当前模型支持图片输入，可用于复现看图判题与精讲读图' }
  }
  return { ok: false, isError: false, text: '当前为纯文本模型：看图判题与带图精讲将降级为纯文本读题（可换视觉模型或自定义模型名）' }
})

// 用户手输了模型名未按回车就点外部/保存时，把下拉过滤框中的文字同步进 model，保证自定义输入不丢失
function onModelBlur(e: FocusEvent) {
  const root = e.currentTarget as HTMLElement | null
  const fi = root?.querySelector('.n-base-selection-input') as HTMLInputElement | null
  const v = fi?.value?.trim()
  if (v) providerForm.value.model = v
}

function openProvider(p?: any) {
  providerFormSession.value += 1
  originalBaseUrl.value = p?.baseUrl || ''
  remoteModels.value = []
  remoteVisionMap.value = {}
  if (p) {
    providerForm.value = { id: p.id, name: p.name, baseUrl: p.baseUrl, model: p.model, apiKeyInput: '', enabled: p.enabled !== false }
    const hit = AI_PROVIDER_PRESETS.find(pr => pr.baseUrl && pr.baseUrl.replace(/\/+$/, '') === String(p.baseUrl || '').replace(/\/+$/, ''))
    selectedPresetKey.value = hit ? hit.key : 'custom'
  } else {
    const def = AI_PROVIDER_PRESETS[0]
    selectedPresetKey.value = def.key
    providerForm.value = { id: null, name: def.name, baseUrl: def.baseUrl, model: def.defaultModel, apiKeyInput: '', enabled: true }
  }
  showProviderModal.value = true
}

function onPresetChange(key: string) {
  selectedPresetKey.value = key
  remoteModels.value = []
  remoteVisionMap.value = {}
  // 自定义模式保留用户当前已输入的所有字段，不覆盖
  if (key === 'custom') return
  const p = AI_PROVIDER_PRESETS.find(x => x.key === key)
  if (!p) return
  providerForm.value.name = p.name
  providerForm.value.baseUrl = p.baseUrl
  providerForm.value.model = p.defaultModel
  if (key === 'ollama' && !providerForm.value.apiKeyInput) providerForm.value.apiKeyInput = 'ollama'
}

async function fetchRemoteModels() {
  const f = providerForm.value
  if (!f.baseUrl) { message.warning('请先填写 Base URL'); return }
  if (!f.id && !f.apiKeyInput) { message.warning('请先填写 API Key 再拉取模型列表'); return }
  loadingModels.value = true
  try {
    const list = await aiApi.listRemoteModels({
      providerId: f.id || undefined,
      baseUrl: f.baseUrl,
      apiKey: f.apiKeyInput || undefined,
    })
    const raw = Array.isArray(list) ? list : []
    const ids: string[] = []
    const vmap: Record<string, boolean> = {}
    for (const item of raw as any[]) {
      const id = typeof item === 'string' ? item : String(item?.id || '').trim()
      if (!id || ids.includes(id)) continue
      ids.push(id)
      if (item && typeof item === 'object' && typeof item.vision === 'boolean') vmap[id] = item.vision
    }
    remoteModels.value = ids
    remoteVisionMap.value = vmap
    // 模型为空时只从已过滤的对话模型里选第一个，不再盲挑带 vision 字样的 embedding 模型
    if (!String(f.model || '').trim() && ids.length) {
      f.model = ids[0]
    }
    message.success(`已拉取到 ${ids.length} 个可用对话模型（已隐藏向量/绘图等非对话模型），点开模型下拉挑选`)
    if (isNonChatModelId(f.model || '')) {
      message.warning('当前填写的模型名属于向量/绘图等非对话模型，请从下拉列表中换一个对话模型再测试')
    }
  } catch { /* 错误提示已由 api client 统一弹出 */ } finally {
    loadingModels.value = false
  }
}

async function saveProvider(silentSuccess = false) {
  if (!providerForm.value.name || !providerForm.value.baseUrl || !providerForm.value.model) { message.warning('请填写名称、接口地址和模型名'); return false }
  if (!providerForm.value.id && !providerForm.value.apiKeyInput) { message.warning('请填写你自己的 API Key（系统不提供公共密钥）'); return false }
  const body: any = { ...providerForm.value }
  if (!body.apiKeyInput) delete body.apiKeyInput
  savingProvider.value = true
  try {
    if (body.id) await aiApi.updateProvider(body.id, body)
    else await aiApi.createProvider(body)
    showProviderModal.value = false
    if (!silentSuccess) message.success('我的模型配置已保存')
    await loadProviders()
    return true
  } catch { /* 错误提示已由 api client 统一弹出 */ return false } finally {
    savingProvider.value = false
  }
}

async function testAndSaveProvider() {
  const f = providerForm.value
  if (!f.name || !f.baseUrl || !f.model) { message.warning('请填写名称、接口地址和模型名'); return }
  if (!f.id && !f.apiKeyInput) { message.warning('请填写你自己的 API Key（系统不提供公共密钥）'); return }
  const norm = (s: string) => String(s || '').trim().replace(/\/+$/, '')
  if (f.id && !f.apiKeyInput && originalBaseUrl.value && norm(f.baseUrl) !== norm(originalBaseUrl.value)) {
    message.warning('你已修改接口地址但未填写 API Key：为保护已存密钥，请填写新地址对应的 API Key 后再测试保存')
    return
  }
  if (isNonChatModelId(f.model || '')) {
    message.error('当前选中的模型是向量嵌入/绘图/语音等非对话模型，不支持聊天测试，请从「拉取可用模型」列表或预设中换一个对话模型')
    return
  }
  testingSaving.value = true
  try {
    const r: any = await aiApi.testProvider({
      providerId: f.id || undefined,
      baseUrl: f.baseUrl || undefined,
      model: f.model || undefined,
      apiKey: f.apiKeyInput || undefined,
    })
    if (r?.ok) {
      await saveProvider(true)
      message.success(`测试通过（${r.latencyMs}ms），模型配置已保存`)
    } else {
      testResult.value = r
      showTestModal.value = true
      message.warning('模型连接测试未通过，请检查 Base URL、模型名或 API Key 后重试')
    }
  } catch { /* 错误提示已由 api client 统一弹出 */ } finally {
    testingSaving.value = false
  }
}

async function activateProvider(p: any) {
  try {
    await aiApi.activateProvider(p.id)
    message.success(`已激活「${p.name}」，后续 AI 功能将使用它`)
    await loadProviders()
  } catch { /* 错误提示已由 api client 统一弹出 */ }
}

function toggleProvider(p: any) {
  aiApi.toggleProvider(p.id, !p.enabled).then(() => { message.success(p.enabled ? '已停用' : '已启用'); loadProviders() }).catch(() => {})
}

function deleteProvider(p: any) {
  plainConfirm('移除模型提供商？', `确定移除你的「${p.name}」吗？若它是当前激活项，移除后你将需要重新激活其它模型才能使用 AI。`, async () => {
    await aiApi.deleteProvider(p.id)
    message.success('提供商已移除')
    await loadProviders()
  }, '移除提供商')
}

async function toggleRevealCard(p: any) {
  if (revealedKeys.value[p.id] !== undefined) {
    const next = { ...revealedKeys.value }
    delete next[p.id]
    revealedKeys.value = next
    return
  }
  revealingId.value = p.id
  try {
    const r: any = await aiApi.revealProviderKey(p.id)
    revealedKeys.value = { ...revealedKeys.value, [p.id]: String(r?.apiKey || '') }
  } catch { /* 错误提示已由 api client 统一弹出 */ } finally { revealingId.value = null }
}

async function revealIntoForm() {
  if (!providerForm.value.id) return
  formRevealing.value = true
  try {
    const r: any = await aiApi.revealProviderKey(providerForm.value.id)
    providerForm.value.apiKeyInput = String(r?.apiKey || '')
    message.success('已填入当前密钥，点击输入框右侧眼睛图标即可查看或复制')
  } catch { /* 错误提示已由 api client 统一弹出 */ } finally { formRevealing.value = false }
}

async function copyKeyText(text: string) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text)
    } else {
      const ta = document.createElement('textarea')
      ta.value = text
      ta.style.position = 'fixed'
      ta.style.opacity = '0'
      document.body.appendChild(ta)
      ta.select()
      document.execCommand('copy')
      document.body.removeChild(ta)
    }
    message.success('API Key 已复制到剪贴板')
  } catch {
    message.warning('自动复制失败，请手动选中密钥复制')
  }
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
  } catch { /* 错误提示已由 api client 统一弹出 */ }
  finally { testing.value = false; testingRowId.value = null }
}

function testActiveProvider() {
  if (!activeProvider.value) { message.warning('你还没有已激活且启用的模型，请先添加并「设为激活」'); return }
  runProviderTest({ providerId: activeProvider.value.id }, null)
}
function testProviderRow(p: any) {
  runProviderTest({ providerId: p.id }, p.id)
}
function testFormProvider() {
  const f = providerForm.value
  if (isNonChatModelId(f.model || '')) {
    message.error('当前选中的模型是向量嵌入/绘图/语音等非对话模型，不能调聊天接口，请换一个对话模型后再测试')
    return
  }
  const norm = (s: string) => String(s || '').trim().replace(/\/+$/, '')
  if (f.id && !f.apiKeyInput && originalBaseUrl.value && norm(f.baseUrl) !== norm(originalBaseUrl.value)) {
    message.warning('你已修改接口地址但未填写 API Key：为保护已存密钥，请填写新地址对应的 API Key 后再测试')
    return
  }
  runProviderTest({
    providerId: f.id || undefined,
    baseUrl: f.baseUrl || undefined,
    model: f.model || undefined,
    apiKey: f.apiKeyInput || undefined,
  }, null)
}

onMounted(loadProviders)

// ---- 我的记忆：AI 长期记忆（严格按账号隔离，可暂停/删除） ----
const memories = ref<any[]>([])
const memoryDraft = ref('')
const memoryKind = ref('PREF')
const memorySaving = ref(false)
const canMemory = computed(() => (auth.user?.permissions || []).includes('ai:memory'))
const memoryKindOptions = [
  { label: '偏好（回答风格 / 习惯）', value: 'PREF' },
  { label: '个人情况（目标院校 / 科目 / 作息）', value: 'PROFILE' },
  { label: '学习状态（薄弱章节 / 进度）', value: 'LEARNING_STATE' },
  { label: '阶段结论（复盘 / 总结）', value: 'EPISODE_SUMMARY' },
]

async function loadMemories() {
  if (!canMemory.value) return
  try { memories.value = (await aiActionApi.memory()) || [] } catch { /* 静默，面板展示空态 */ }
}

async function addMemory() {
  const content = memoryDraft.value.trim()
  if (!content) { message.warning('请填写要记住的内容'); return }
  memorySaving.value = true
  try {
    const saved: any = await aiActionApi.remember({ content, memoryType: memoryKind.value })
    memoryDraft.value = ''
    await loadMemories()
    message.success(saved?.deduped ? '已有相同内容，已直接复用该条记忆' : '已记入长期记忆，之后的回答会参考它')
  } catch (e: any) {
    message.error(e?.message || '保存失败')
  } finally {
    memorySaving.value = false
  }
}

async function toggleMemory(m: any) {
  try {
    await aiActionApi.pauseMemory(m.id, !m.paused)
    m.paused = !m.paused
  } catch (e: any) {
    message.error(e?.message || '操作失败')
  }
}

async function confirmMemory(m: any) {
  try {
    await aiActionApi.confirmMemory(m.id)
    await loadMemories()
    message.success('已确认，这条记忆会参与之后的回答')
  } catch (e: any) {
    message.error(e?.message || '确认失败')
  }
}

async function removeMemory(m: any) {
  try {
    await aiActionApi.forgetMemory(m.id)
    await loadMemories()
    message.success('已让该记忆失效，不再参与任何回答（可在失效谱系中留痕）')
  } catch (e: any) {
    message.error(e?.message || '操作失败')
  }
}

function memoryKindLabel(k: string) {
  return {
    PREF: '偏好', PROFILE: '个人情况', LEARNING_STATE: '学习状态', EPISODE_SUMMARY: '阶段结论',
    // 兼容历史 kind 取值
    FACT: '个人情况', MISTAKE: '学习状态', SUMMARY: '阶段结论',
  }[k] || k || '记忆'
}

function memorySourceLabel(m: any) {
  const by = m.createdBy === 'AUTO' ? 'AI 提取' : m.createdBy === 'IMPORTED' ? '历史导入' : '你本人写入'
  const src = m.sourceType ? ` · 来源 ${m.sourceType}` : ''
  return `${by}${src}`
}

// ---- AI 操作记录：能力调用审计（只读） ----
const actionLogs = ref<any[]>([])
const logsLoading = ref(false)

async function loadActionLogs() {
  logsLoading.value = true
  try { actionLogs.value = (await aiActionApi.logs(30)) || [] } catch { /* 静默 */ } finally { logsLoading.value = false }
}

function riskLabel(r: number) {
  return ['只读', '小改', '破坏性', '管理级'][r] ?? `L${r}`
}

// ---- 离线评测（切片 4/17/20 界面接入，仅系统管理员）：七场景离线套件 + 历史记录 ----
const evalRuns = ref<any[]>([])
const evalLoading = ref(false)
const evalRunning = ref(false)
const evalDetail = ref<any>(null)
const evalDetailLoading = ref(false)
const latestSummary = ref<any>(null)

const evalKindLabel = (k: string) => ({
  OFFLINE_SUITE: '七场景离线套件', OBJECTIVE_GRADING: '客观题判分一致性', CAPABILITY_SAFETY: '能力执行安全',
}[k] || k || '—')

async function loadEvals() {
  if (!canManagePrompts.value) return
  evalLoading.value = true
  try { evalRuns.value = (await aiEvalApi.list())?.items || [] } catch { evalRuns.value = [] } finally { evalLoading.value = false }
}

async function runOfflineSuite() {
  evalRunning.value = true
  latestSummary.value = null
  try {
    const r = await aiEvalApi.run('OFFLINE_SUITE')
    latestSummary.value = r
    const m = r?.metrics || {}
    message.success(`离线套件完成：${r?.totalScenarios ?? 0} 个场景，${m.measuredScenarios ?? r?.measuredScenarios ?? 0} 个有实测数值，${m.notMeasuredScenarios ?? 0} 个因缺少真实模型输出标为未测量`)
    await loadEvals()
    if (r?.id) await openEval(r.id)
  } catch (e: any) {
    message.error(e?.message || '离线评测运行失败')
  } finally { evalRunning.value = false }
}

async function openEval(id: number) {
  evalDetailLoading.value = true
  evalDetail.value = null
  try { evalDetail.value = await aiEvalApi.detail(id) } catch (e: any) { message.error(e?.message || '评测详情读取失败') }
  finally { evalDetailLoading.value = false }
}

function scenarioTitle(c: any) {
  return c?.scenario || c?.name || c?.key || c?.id || '场景'
}
function scenarioStatusLabel(c: any) {
  return c?.status === 'MEASURED' ? '已实测' : c?.status === 'NOT_MEASURED' ? '未测量（缺真实模型输出）' : (c?.status || '—')
}
function prettyJson(v: any) {
  try { return JSON.stringify(v, null, 2) } catch { return String(v) }
}

// ---- 灰度发布与回滚（切片 17/20，仅系统管理员）：提示词金丝雀 + 其它维度版本盘点 ----
const rollout = ref<any>(null)
const rolloutLoading = ref(false)
const rolloutSlot = ref<string | null>(null)
const rolloutVersions = ref<any[]>([])
const rolloutVersionsLoading = ref(false)
const rolloutForm = ref<{ versionId: number | null; percent: number; uidText: string }>({ versionId: null, percent: 10, uidText: '' })
const rolloutBusy = ref(false)

// ---- 通用维度灰度（切片 21）：模型 / Embedding / 检索策略 / 能力 Schema ----
const ROLLOUT_DIMENSIONS = ['MODEL', 'EMBEDDING', 'RETRIEVAL', 'CAPABILITY_SCHEMA'] as const
const rolloutDimLabels: Record<string, string> = {
  MODEL: '模型（MODEL）', EMBEDDING: 'Embedding', RETRIEVAL: '检索策略（RETRIEVAL）', CAPABILITY_SCHEMA: '能力 Schema',
}
const dimOpen = ref<string | null>(null)
const dimVersions = ref<Record<string, any[]>>({})
const dimVersionsLoading = ref<string | null>(null)
const dimForms = ref<Record<string, { versionKey: string | null; percent: number; uidText: string }>>({})
const dimNewForms = ref<Record<string, { versionKey: string; title: string; note: string; configText: string }>>({})
const dimBusy = ref(false)

function dimData(dim: string) {
  return rollout.value?.dimensions?.[dim] || null
}
function currentDimVersions(dim: string) {
  return dimVersions.value[dim] || dimData(dim)?.versions || []
}
function ensureDimForms(dim: string) {
  const d = dimData(dim)
  if (!dimForms.value[dim]) {
    const items = d?.versions || []
    const candidate = items.find((v: any) => !v.active) || items[0]
    dimForms.value[dim] = {
      versionKey: candidate?.versionKey || d?.activeVersionKey || null,
      percent: d?.canary?.percent ?? 10,
      uidText: (d?.canary?.canaryUids || []).join(', '),
    }
  }
  if (!dimNewForms.value[dim]) dimNewForms.value[dim] = { versionKey: '', title: '', note: '', configText: '{}' }
}
async function refreshDimension(dim: string) {
  dimVersionsLoading.value = dim
  try {
    const r = await aiRolloutApi.dimensionVersions(dim)
    dimVersions.value = { ...dimVersions.value, [dim]: r?.items || [] }
    ensureDimForms(dim)
    const form = dimForms.value[dim]
    if (!form.versionKey || !(r?.items || []).some((v: any) => v.versionKey === form.versionKey)) {
      const items = r?.items || []
      const candidate = items.find((v: any) => !v.active) || items[0]
      form.versionKey = candidate?.versionKey || null
    }
  } catch (e: any) {
    message.error(e?.message || '维度版本列表读取失败')
  } finally {
    if (dimVersionsLoading.value === dim) dimVersionsLoading.value = null
  }
}
function toggleDimension(dim: string) {
  if (dimOpen.value === dim) { dimOpen.value = null; return }
  dimOpen.value = dim
  ensureDimForms(dim)
  refreshDimension(dim)
}
async function startDimensionCanary(dim: string) {
  ensureDimForms(dim)
  const f = dimForms.value[dim]
  if (!f.versionKey) { message.warning('请选择要灰度的版本'); return }
  const percent = Number(f.percent)
  if (!Number.isFinite(percent) || percent < 0 || percent > 100) { message.warning('灰度比例需在 0–100 之间'); return }
  const canaryUids = f.uidText.split(/[,，\s]+/).map(s => s.trim()).filter(Boolean)
  dimBusy.value = true
  try {
    const r = await aiRolloutApi.dimensionCanary(dim, { versionKey: String(f.versionKey), percent, canaryUids })
    const note = r?.note ? `；${r.note}` : ''
    message.success(`已为 ${rolloutDimLabels[dim] || dim} 开启灰度：${percent}% 用户 + 指定 ${canaryUids.length} 个账号命中 ${f.versionKey}${note}`)
    await loadRollout()
    await refreshDimension(dim)
  } catch (e: any) { message.error(e?.message || '开启灰度失败') } finally { dimBusy.value = false }
}
async function stopDimensionCanary(dim: string) {
  dimBusy.value = true
  try {
    await aiRolloutApi.dimensionStopCanary(dim)
    message.success(`已停止 ${rolloutDimLabels[dim] || dim} 的金丝雀，全部用户回到当前激活版本`)
    await loadRollout()
    if (dimOpen.value === dim) await refreshDimension(dim)
  } catch (e: any) { message.error(e?.message || '停止灰度失败') } finally { dimBusy.value = false }
}
function switchDimensionVersion(dim: string, action: 'SWITCH' | 'ROLLBACK') {
  ensureDimForms(dim)
  const f = dimForms.value[dim]
  if (!f.versionKey) { message.warning('请选择目标版本'); return }
  const target = String(f.versionKey)
  plainConfirm(action === 'ROLLBACK' ? `回滚 ${rolloutDimLabels[dim] || dim}？` : `切换 ${rolloutDimLabels[dim] || dim} 激活版本？`,
    action === 'ROLLBACK'
      ? `将 ${rolloutDimLabels[dim] || dim} 的激活指针回退到 ${target} 并清掉金丝雀配置；历史版本不会删除。`
      : `将 ${rolloutDimLabels[dim] || dim} 的激活指针切到 ${target} 并清掉金丝雀配置；真实请求立即按该版本生效，历史版本仍保留可随时切回。`,
    async () => {
      dimBusy.value = true
      try {
        await aiRolloutApi.dimensionSwitchPointer(dim, { versionKey: target, action })
        message.success(action === 'ROLLBACK' ? '已回滚并停止灰度' : '已切换激活版本')
        await loadRollout()
        await refreshDimension(dim)
      } catch (e: any) { message.error(e?.message || '切换失败') } finally { dimBusy.value = false }
    }, action === 'ROLLBACK' ? '回滚' : '切换')
}
async function createDimensionVersion(dim: string) {
  ensureDimForms(dim)
  const f = dimNewForms.value[dim]
  const key = f.versionKey.trim()
  if (!/^[A-Za-z0-9][A-Za-z0-9_.-]{0,79}$/.test(key)) {
    message.warning('versionKey 只能包含字母、数字、下划线、点和连字符，长度 1–80'); return
  }
  let config: Record<string, any> = {}
  try {
    const parsed = JSON.parse(f.configText || '{}')
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('must be object')
    config = parsed
  } catch { message.warning('配置需为 JSON 对象，例如 {"rrfK":40,"semanticWeight":1.4}'); return }
  dimBusy.value = true
  try {
    await aiRolloutApi.dimensionCreateVersion(dim, { versionKey: key, title: f.title.trim(), note: f.note.trim(), config })
    message.success(`已新建 ${rolloutDimLabels[dim] || dim} 版本 ${key}`)
    dimNewForms.value[dim] = { versionKey: '', title: '', note: '', configText: '{}' }
    dimForms.value[dim].versionKey = key
    await loadRollout()
    await refreshDimension(dim)
  } catch (e: any) { message.error(e?.message || '新建版本失败') } finally { dimBusy.value = false }
}

async function loadRollout() {
  if (!canManagePrompts.value) return
  rolloutLoading.value = true
  try { rollout.value = await aiRolloutApi.overview() } catch { rollout.value = null } finally { rolloutLoading.value = false }
}

async function toggleRolloutSlot(p: any) {
  if (rolloutSlot.value === p.slotKey) { rolloutSlot.value = null; return }
  rolloutSlot.value = p.slotKey
  rolloutVersions.value = []
  rolloutForm.value = { versionId: null, percent: p.canary?.percent ?? 10, uidText: (p.canary?.canaryUids || []).join(', ') }
  rolloutVersionsLoading.value = true
  try {
    const items = (await aiRolloutApi.promptVersions(p.slotKey))?.items || []
    rolloutVersions.value = items
    // 默认选「非当前激活的最新版本」，方便直接对新版本开灰度或切换
    const candidate = items.find((v: any) => !Number(v.active)) || items[0]
    rolloutForm.value.versionId = candidate ? Number(candidate.id) : (p.canary?.versionId || null)
  } catch (e: any) {
    message.error(e?.message || '版本列表读取失败')
  } finally { rolloutVersionsLoading.value = false }
}

async function startCanary(p: any) {
  if (!rolloutForm.value.versionId) { message.warning('请选择要灰度的版本'); return }
  const percent = Number(rolloutForm.value.percent)
  if (!Number.isFinite(percent) || percent < 0 || percent > 100) { message.warning('灰度比例需在 0–100 之间'); return }
  const canaryUids = rolloutForm.value.uidText.split(/[,，\s]+/).map(s => s.trim()).filter(Boolean)
  rolloutBusy.value = true
  try {
    await aiRolloutApi.canary(p.slotKey, { versionId: Number(rolloutForm.value.versionId), percent, canaryUids })
    message.success(`已为「${p.title || p.slotKey}」开启金丝雀：${percent}% 用户 + 指定 ${canaryUids.length} 个账号命中该版本，其余用户仍用激活版本`)
    await loadRollout()
  } catch (e: any) { message.error(e?.message || '开启灰度失败') } finally { rolloutBusy.value = false }
}

async function stopCanary(p: any) {
  rolloutBusy.value = true
  try {
    await aiRolloutApi.stopCanary(p.slotKey)
    message.success(`已停止「${p.title || p.slotKey}」的金丝雀，全部用户回到当前激活版本`)
    await loadRollout()
  } catch (e: any) { message.error(e?.message || '停止灰度失败') } finally { rolloutBusy.value = false }
}

async function switchVersion(p: any, action: 'SWITCH' | 'ROLLBACK') {
  const vid = action === 'ROLLBACK' ? Number(p.activeVersionId) : Number(rolloutForm.value.versionId)
  if (!vid) { message.warning('请选择目标版本'); return }
  plainConfirm(action === 'ROLLBACK' ? '回滚提示词版本？' : '切换提示词激活版本？',
    action === 'ROLLBACK'
      ? `将「${p.title || p.slotKey}」回退到当前激活版本 #${vid} 并清掉金丝雀配置；历史版本不会删除。`
      : `将「${p.title || p.slotKey}」的激活指针切到版本 #${vid} 并清掉金丝雀配置；所有用户立即生效，历史版本仍保留可随时切回。`,
    async () => {
      rolloutBusy.value = true
      try {
        await aiRolloutApi.switchPointer(p.slotKey, { versionId: vid, action })
        message.success(action === 'ROLLBACK' ? '已回滚并停止灰度' : '已切换激活版本')
        await loadRollout()
      } catch (e: any) { message.error(e?.message || '切换失败') } finally { rolloutBusy.value = false }
    }, action === 'ROLLBACK' ? '回滚' : '切换')
}

onMounted(() => { loadMemories(); loadActionLogs(); loadEvals(); loadRollout() })
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">AI 工坊</h1>
        <div class="page-subtitle">我的模型与 API Key · 仅本人可见可用，系统不提供公共密钥</div>
      </div>
      <NSpace>
        <NButton v-if="canManagePrompts" quaternary type="primary" @click="router.push('/ai/prompts')">系统提示词治理 →</NButton>
        <NButton secondary :loading="testing" @click="testActiveProvider">测试当前激活模型</NButton>
        <NButton type="primary" @click="openProvider()">新增我的模型</NButton>
      </NSpace>
    </div>

    <NAlert v-if="activeProvider" type="success" :bordered="false" style="margin-bottom:14px">
      当前激活模型：<strong>{{ activeProvider.name }}</strong>（{{ activeProvider.model }}）。AI 对话、主观题判卷、AI 精讲与复现看图判题都会优先使用它。
    </NAlert>
    <NAlert v-else-if="providers.length" type="warning" :bordered="false" style="margin-bottom:14px">
      你已添加模型，但当前没有已激活且启用的模型。点击卡片上的「设为激活」即可恢复使用 AI 功能。
    </NAlert>

    <NCard class="paper-card" :bordered="false">
      <NSpin :show="loadingProviders">
        <AppEmpty v-if="!providers.length" description="你还没有配置模型密钥。点击右上角「新增我的模型」添加你自己的 API Key（系统不提供公共密钥）" style="padding:36px 0" />
        <div v-else class="provider-grid">
          <div v-for="p in providers" :key="p.id" class="paper-card prov-card" :style="p.isActive && p.enabled !== false ? 'border-color: var(--brand)' : ''">
            <div style="display:flex; justify-content:space-between; align-items:center; gap:6px">
              <strong style="font-size:15px">{{ p.name }}</strong>
              <NSpace size="small" :wrap="false">
                <NTag v-if="p.isActive && p.enabled !== false" size="tiny" type="success" :bordered="false">当前激活</NTag>
                <NTag v-else-if="p.enabled === false" size="tiny" type="warning" :bordered="false">已停用</NTag>
              </NSpace>
            </div>
            <div class="muted-sm" style="margin:10px 0 4px; word-break:break-all">接口：{{ p.baseUrl }}</div>
            <div class="muted-sm" style="word-break:break-all">模型：{{ p.model }}</div>
            <div class="muted-sm" style="margin-top:4px; display:flex; align-items:center; gap:8px; flex-wrap:wrap">
              <span style="word-break:break-all">密钥：{{ revealedKeys[p.id] !== undefined ? revealedKeys[p.id] : (p.apiKeyMasked || '未设置') }}</span>
              <NButton size="tiny" quaternary type="primary" :loading="revealingId === p.id" @click="toggleRevealCard(p)">{{ revealedKeys[p.id] !== undefined ? '隐藏' : '查看' }}</NButton>
              <NButton v-if="revealedKeys[p.id]" size="tiny" quaternary type="info" @click="copyKeyText(revealedKeys[p.id])">复制</NButton>
            </div>
            <div style="display:flex; gap:6px; flex-wrap:wrap; margin-top:14px">
              <NButton v-if="!p.isActive || p.enabled === false" size="tiny" type="primary" @click="activateProvider(p)">设为激活</NButton>
              <NButton size="tiny" type="info" secondary :loading="testingRowId === p.id" @click="testProviderRow(p)">测试</NButton>
              <NButton size="tiny" secondary @click="toggleProvider(p)">{{ p.enabled !== false ? '停用' : '启用' }}</NButton>
              <NButton size="tiny" @click="openProvider(p)">编辑</NButton>
              <NButton size="tiny" type="error" quaternary @click="deleteProvider(p)">移除</NButton>
            </div>
          </div>
        </div>
      </NSpin>
    </NCard>

    <!-- 我的记忆：AI 长期记忆 -->
    <NCard v-if="canMemory" class="paper-card" :bordered="false" style="margin-top:14px">
      <div class="sec-head">
        <div>
          <h2 class="sec-title">我的记忆</h2>
          <p class="sec-hint">AI 生成前只读取「已确认、未过期、且当前场景允许」的记忆做个性化；严格按账号隔离，可暂停或随时让它失效。</p>
        </div>
        <NButton text size="tiny" @click="loadMemories">刷新</NButton>
      </div>
      <div class="mem-form">
        <NSelect v-model:value="memoryKind" :options="memoryKindOptions" size="small" style="width:210px" />
        <NInput v-model:value="memoryDraft" size="small" placeholder="例如：备考 408，数据结构薄弱，讲题先讲原理再举例" @keyup.enter="addMemory" />
        <NButton size="small" type="primary" :loading="memorySaving" @click="addMemory">记住</NButton>
      </div>
      <ul v-if="memories.length" class="mem-list">
        <li v-for="m in memories" :key="m.id" :class="{ paused: m.paused }">
          <NTag size="tiny" :bordered="false" type="info">{{ memoryKindLabel(m.memoryType || m.kind) }}</NTag>
          <span class="mem-text">
            {{ m.content }}
            <span class="mem-meta">{{ memorySourceLabel(m) }} · 置信度 {{ m.confidence ?? 50 }}<template v-if="m.expiresAt"> · 到期 {{ m.expiresAt }}</template></span>
          </span>
          <NTag v-if="m.status === 'CANDIDATE'" size="tiny" :bordered="false" type="warning">待你确认</NTag>
          <NTag v-else size="tiny" :bordered="false" type="default">{{ m.paused ? '已暂停' : '生效中' }}</NTag>
          <NButton v-if="m.status === 'CANDIDATE'" size="tiny" text type="primary" @click="confirmMemory(m)">确认</NButton>
          <NButton size="tiny" text @click="toggleMemory(m)">{{ m.paused ? '恢复' : '暂停' }}</NButton>
          <NButton size="tiny" text type="error" @click="removeMemory(m)">忘掉</NButton>
        </li>
      </ul>
      <AppEmpty v-else size="small" description="还没有长期记忆" hint="告诉 AI 一次「记住……」或在对话里让它记住你的偏好" />
    </NCard>

    <!-- AI 操作记录：能力调用审计 -->
    <NCard class="paper-card" :bordered="false" style="margin-top:14px">
      <div class="sec-head">
        <div>
          <h2 class="sec-title">AI 操作记录</h2>
          <p class="sec-hint">AI 代你执行的每一次操作都会在此留痕（含被拒绝的越权尝试），权限与界面完全一致。</p>
        </div>
        <NButton text size="tiny" :loading="logsLoading" @click="loadActionLogs">刷新</NButton>
      </div>
      <NSpin :show="logsLoading">
        <table v-if="actionLogs.length" class="log-table">
          <thead>
            <tr><th>时间</th><th>能力</th><th>风险</th><th>阶段</th><th>结果</th><th>耗时</th><th>说明</th></tr>
          </thead>
          <tbody>
            <tr v-for="l in actionLogs" :key="l.id">
              <td class="dim">{{ l.createdAt }}</td>
              <td>{{ l.capabilityKey }}</td>
              <td><NTag size="tiny" :bordered="false" :type="l.risk >= 2 ? 'warning' : 'default'">{{ riskLabel(l.risk) }}</NTag></td>
              <td class="dim">{{ l.phase }}</td>
              <td><NTag size="tiny" :bordered="false" :type="l.ok ? 'success' : 'error'">{{ l.ok ? '成功' : '失败' }}</NTag></td>
              <td class="dim">{{ l.latencyMs }}ms</td>
              <td class="dim">{{ l.errMsg || '—' }}</td>
            </tr>
          </tbody>
        </table>
        <AppEmpty v-else size="small" description="还没有 AI 操作记录" hint="在 AI 对话里让它新建笔记、调整菜单顺序等，这里会出现执行回执" />
      </NSpin>
    </NCard>


    <!-- 离线评测（管理员）：七场景离线套件，实测与未测量如实展示 -->
    <NCard v-if="canManagePrompts" class="paper-card" :bordered="false" style="margin-top:14px">
      <div class="sec-head">
        <div>
          <h2 class="sec-title">离线评测</h2>
          <p class="sec-hint">一键运行七场景离线套件（知识检索、AI 精讲、客观题判分、主观题判分、能力安全、记忆卫生、每日一句）；AI 精讲与主观判分的指标由冻结的真实模型输出 + 人工标注条件/锚点确定性计算，样本文件缺失时才标为「未测量」，不伪造数值。</p>
        </div>
        <NSpace :wrap="false">
          <NButton text size="tiny" :loading="evalLoading" @click="loadEvals">刷新</NButton>
          <NButton size="small" type="primary" :loading="evalRunning" @click="runOfflineSuite">运行离线评测套件</NButton>
        </NSpace>
      </div>
      <NAlert v-if="latestSummary" type="success" :bordered="false" style="margin-bottom:10px">
        最近一次：{{ latestSummary.totalScenarios ?? 0 }} 个场景 · 已实测 {{ latestSummary.metrics?.measuredScenarios ?? latestSummary.measuredScenarios ?? 0 }} ·
        未测量 {{ latestSummary.metrics?.notMeasuredScenarios ?? 0 }} · 安全泄漏数 {{ latestSummary.metrics?.securityLeakCountTotal ?? 0 }}（目标 0，{{ latestSummary.metrics?.securityTargetZeroMet ?? false ? '达标' : '未达标' }}）
      </NAlert>
      <NSpin :show="evalLoading || evalDetailLoading">
        <table v-if="evalRuns.length" class="log-table">
          <thead>
            <tr><th>时间</th><th>评测类型</th><th>状态</th><th>断言通过</th><th>指标摘要</th><th></th></tr>
          </thead>
          <tbody>
            <tr v-for="r in evalRuns" :key="r.id">
              <td class="dim">{{ r.createdAt }}</td>
              <td>{{ evalKindLabel(r.kind) }}</td>
              <td><NTag size="tiny" :bordered="false" :type="r.state === 'COMPLETED' ? 'success' : 'warning'">{{ r.state }}</NTag></td>
              <td>{{ r.passedCases ?? 0 }} / {{ r.totalCases ?? 0 }}</td>
              <td class="dim">
                <template v-if="r.metrics?.scenarioCount != null">实测 {{ r.metrics.measuredScenarios }}/{{ r.metrics.scenarioCount }} 场景 · 泄漏 {{ r.metrics.securityLeakCountTotal }}</template>
                <template v-else>—</template>
              </td>
              <td><NButton size="tiny" text type="primary" @click="openEval(Number(r.id))">查看</NButton></td>
            </tr>
          </tbody>
        </table>
        <AppEmpty v-else size="small" description="还没有评测记录" hint="点击右上角「运行离线评测套件」，几秒内完成并落库" />
      </NSpin>
      <div v-if="evalDetail" class="eval-detail">
        <div class="eval-detail-head">
          <strong>#{{ evalDetail.id }} · {{ evalKindLabel(evalDetail.kind) }}</strong>
          <NButton size="tiny" text @click="evalDetail = null">收起</NButton>
        </div>
        <div v-if="evalDetail.metrics" class="eval-metrics">
          <span v-for="(v, k) in evalDetail.metrics" :key="k" class="eval-metric">
            <em>{{ k }}</em>{{ typeof v === 'object' ? prettyJson(v) : v }}
          </span>
        </div>
        <div v-if="Array.isArray(evalDetail.cases) && evalDetail.cases.length" class="eval-cases">
          <details v-for="(c, i) in evalDetail.cases" :key="i" class="eval-case">
            <summary>
              <span>{{ scenarioTitle(c) }}</span>
              <NTag size="tiny" :bordered="false" :type="c?.status === 'MEASURED' ? 'success' : 'warning'">{{ scenarioStatusLabel(c) }}</NTag>
            </summary>
            <pre class="json-pre">{{ prettyJson(c) }}</pre>
          </details>
        </div>
      </div>
    </NCard>

    <!-- 灰度发布与回滚（管理员）：提示词金丝雀、版本切换与回滚 -->
    <NCard v-if="canManagePrompts" class="paper-card" :bordered="false" style="margin-top:14px">
      <div class="sec-head">
        <div>
          <h2 class="sec-title">灰度与回滚</h2>
          <p class="sec-hint">提示词槽位与模型 / Embedding / 检索策略 / 能力 Schema 均可按账号白名单或百分比开启金丝雀：命中用户走灰度版本，其余用户仍用当前激活版本；只切版本指针、不删历史版本，随时可回滚。Embedding 灰度优先匹配已建索引的激活版本，未命中时请求侧安全回落并在结果中标注。</p>
        </div>
        <NButton text size="tiny" :loading="rolloutLoading" @click="loadRollout">刷新</NButton>
      </div>
      <NSpin :show="rolloutLoading">
        <template v-if="rollout">
          <div v-if="(rollout.prompts || []).length" class="rollout-list">
            <div v-for="p in rollout.prompts" :key="p.slotKey" class="rollout-row">
              <div class="rollout-main">
                <button class="rollout-title" @click="toggleRolloutSlot(p)">
                  <strong>{{ p.title || p.slotKey }}</strong>
                  <span class="dim">{{ p.slotKey }}</span>
                </button>
                <div class="rollout-tags">
                  <NTag size="tiny" :bordered="false" type="info">激活 v{{ p.activeVersionNo ?? '—' }}</NTag>
                  <NTag size="tiny" :bordered="false">共 {{ p.versionCount ?? 0 }} 个版本</NTag>
                  <NTag v-if="p.canary" size="tiny" :bordered="false" type="warning">
                    金丝雀 v{{ p.canary.versionId }} · {{ p.canary.percent }}%<template v-if="(p.canary.canaryUids || []).length"> · 白名单 {{ p.canary.canaryUids.length }} 人</template>
                  </NTag>
                </div>
              </div>
              <NSpace :wrap="false" size="small">
                <NButton size="tiny" secondary @click="toggleRolloutSlot(p)">{{ rolloutSlot === p.slotKey ? '收起' : '管理灰度' }}</NButton>
                <NButton v-if="p.canary" size="tiny" type="warning" secondary :loading="rolloutBusy" @click="stopCanary(p)">停止灰度</NButton>
              </NSpace>
              <div v-if="rolloutSlot === p.slotKey" class="rollout-panel">
                <NSpin :show="rolloutVersionsLoading">
                  <div class="rollout-form">
                    <NSelect
                      v-model:value="rolloutForm.versionId"
                      :options="rolloutVersions.map((v: any) => ({ label: `v${v.versionNo}${Number(v.active) ? '（当前激活）' : ''}${v.note ? ' · ' + v.note : ''}`, value: Number(v.id) }))"
                      placeholder="选择目标版本" size="small" style="min-width: 220px; flex: 1"
                    />
                    <label class="rollout-pct">灰度比例 <input v-model.number="rolloutForm.percent" type="number" min="0" max="100" step="5" /> %</label>
                    <NInput v-model:value="rolloutForm.uidText" size="small" placeholder="白名单账号 uid（逗号分隔，可空，只按比例分流）" style="flex: 1; min-width: 200px" />
                  </div>
                  <div class="rollout-ops">
                    <NButton size="tiny" type="primary" :loading="rolloutBusy" :disabled="!rolloutVersions.length" @click="startCanary(p)">开启 / 调整灰度</NButton>
                    <NButton size="tiny" secondary :loading="rolloutBusy" :disabled="!rolloutForm.versionId" @click="switchVersion(p, 'SWITCH')">切换激活到所选版本</NButton>
                    <NButton v-if="p.canary" size="tiny" type="warning" secondary :loading="rolloutBusy" @click="switchVersion(p, 'ROLLBACK')">回滚到激活版本并停灰度</NButton>
                    <span class="dim">版本列表为空时请先在「系统提示词治理」为该提示词保存新版本。</span>
                  </div>
                </NSpin>
              </div>
            </div>
          </div>
          <AppEmpty v-else size="small" description="还没有可灰度的提示词槽位" hint="前往「系统提示词治理」创建并保存版本后再回来" />
          <div class="rollout-other">
            <div class="rollout-other-title"><strong>模型 / Embedding / 检索策略 / 能力 Schema 灰度</strong><span class="dim">按账号白名单 + 百分比分桶命中；切换指针立即生效，历史版本全部保留可回滚</span></div>
            <div v-for="dim in ROLLOUT_DIMENSIONS" :key="dim" class="rollout-row">
              <div class="rollout-main">
                <button class="rollout-title" @click="toggleDimension(dim)">
                  <strong>{{ rolloutDimLabels[dim] }}</strong>
                  <span class="dim">{{ dim }}</span>
                </button>
                <div class="rollout-tags">
                  <NTag size="tiny" :bordered="false" type="info">激活 {{ dimData(dim)?.activeVersionKey || '—' }}</NTag>
                  <NTag size="tiny" :bordered="false">共 {{ (dimData(dim)?.versions || []).length }} 个版本</NTag>
                  <NTag v-if="dimData(dim)?.canary" size="tiny" :bordered="false" type="warning">
                    金丝雀 {{ dimData(dim).canary.versionKey }} · {{ dimData(dim).canary.percent }}%<template v-if="(dimData(dim).canary.canaryUids || []).length"> · 白名单 {{ dimData(dim).canary.canaryUids.length }} 人</template>
                  </NTag>
                  <NTag v-if="dim === 'EMBEDDING' && (dimData(dim)?.indexedActiveModels || []).length" size="tiny" :bordered="false" type="success">
                    已索引模型 {{ (dimData(dim).indexedActiveModels || []).join(' / ') }}
                  </NTag>
                </div>
              </div>
              <NSpace :wrap="false" size="small">
                <NButton size="tiny" secondary @click="toggleDimension(dim)">{{ dimOpen === dim ? '收起' : '管理灰度' }}</NButton>
                <NButton v-if="dimData(dim)?.canary" size="tiny" type="warning" secondary :loading="dimBusy" @click="stopDimensionCanary(dim)">停止灰度</NButton>
              </NSpace>
              <div v-if="dimOpen === dim" class="rollout-panel">
                <NSpin :show="dimVersionsLoading === dim">
                  <div v-if="dim === 'EMBEDDING'" class="rollout-meta" style="margin-bottom:8px">
                    <span v-if="rollout.embedding">当前向量模型 {{ rollout.embedding.currentModel }}（{{ rollout.embedding.dim }} 维）· 已激活索引模型：{{ (dimData(dim)?.indexedActiveModels || []).join(' / ') || '无' }}</span>
                    <em>{{ rollout.embedding?.rollbackNote }}</em>
                  </div>
                  <div class="rollout-form">
                    <NSelect
                      v-model:value="dimForms[dim].versionKey"
                      :options="currentDimVersions(dim).map((v: any) => ({ label: `${v.versionKey}${v.active ? '（当前激活）' : ''}${v.canary ? '（灰度中）' : ''}${v.title ? ' · ' + v.title : ''}`, value: v.versionKey }))"
                      placeholder="选择目标版本" size="small" style="min-width: 240px; flex: 1"
                    />
                    <label class="rollout-pct">灰度比例 <input v-model.number="dimForms[dim].percent" type="number" min="0" max="100" step="5" /> %</label>
                    <NInput v-model:value="dimForms[dim].uidText" size="small" placeholder="白名单账号 uid（逗号分隔，可空，只按比例分流）" style="flex: 1; min-width: 200px" />
                  </div>
                  <div class="rollout-ops">
                    <NButton size="tiny" type="primary" :loading="dimBusy" :disabled="!currentDimVersions(dim).length" @click="startDimensionCanary(dim)">开启 / 调整灰度</NButton>
                    <NButton size="tiny" secondary :loading="dimBusy" :disabled="!dimForms[dim]?.versionKey" @click="switchDimensionVersion(dim, 'SWITCH')">切换激活到所选版本</NButton>
                    <NButton v-if="dimData(dim)?.canary" size="tiny" type="warning" secondary :loading="dimBusy" :disabled="!dimForms[dim]?.versionKey" @click="switchDimensionVersion(dim, 'ROLLBACK')">回滚到所选版本并停灰度</NButton>
                    <span class="dim">回滚：选择历史版本后点「回滚」，只切指针并清掉金丝雀，不删除历史版本。</span>
                  </div>
                  <details class="dim-create">
                    <summary>新建版本（自定义 JSON 配置）</summary>
                    <div class="rollout-form" style="margin-top:8px">
                      <NInput v-model:value="dimNewForms[dim].versionKey" size="small" placeholder="versionKey（字母/数字/._-）" style="width:200px" />
                      <NInput v-model:value="dimNewForms[dim].title" size="small" placeholder="标题（可选）" style="width:180px" />
                      <NInput v-model:value="dimNewForms[dim].note" size="small" placeholder="说明（可选）" style="flex:1; min-width:160px" />
                    </div>
                    <textarea v-model="dimNewForms[dim].configText" class="dim-config" rows="3" placeholder='版本配置 JSON，例如 {"rrfK":40,"lexicalWeight":0.6,"semanticWeight":1.4,"candidateMultiplier":4}' />
                    <div class="rollout-ops">
                      <NButton size="tiny" type="primary" :loading="dimBusy" @click="createDimensionVersion(dim)">保存新版本</NButton>
                      <span class="dim">保存后即可在上方选择该版本开灰度或切换激活。</span>
                    </div>
                  </details>
                </NSpin>
              </div>
            </div>
          </div>
        </template>
        <AppEmpty v-else size="small" description="灰度信息读取失败" hint="需要系统管理员权限（system:admin）并确认后端 /api/ai/v2/rollout 可用" />
      </NSpin>
    </NCard>

    <NModal v-model:show="showTestModal" preset="card" title="模型连通测试结果" style="width:min(560px,92vw)" :bordered="false">
      <template v-if="testResult">
        <NAlert :type="testResult.ok ? 'success' : 'error'" :bordered="false" style="margin-bottom:10px">
          {{ testResult.ok ? `连接成功（模型回复：${testResult.reply}）` : `连接失败：${testResult.error}` }}
        </NAlert>
        <div class="muted-sm">目标接口：{{ testResult.baseUrl }}</div>
        <div class="muted-sm">测试模型：{{ testResult.model }} · 耗时 {{ testResult.latencyMs }} ms<span v-if="testResult.providerId"> · 提供商 #{{ testResult.providerId }}</span></div>
        <div v-if="!testResult.ok && /404|does not exist|no access|not found/i.test(String(testResult.error || ''))" class="muted-sm" style="margin-top:8px; color:#e05252; line-height:1.5">
          排查建议：① 模型名是否写错或选成了向量/绘图等非对话模型；② 该平台是否尚未在你的账号开通此型号（点「拉取可用模型」挑选对话型号，或在控制台复制已开通的 ep- 接入点 ID 填入模型框）。
        </div>
      </template>
    </NModal>

    <!-- 提供商弹窗（模板预填 + 自定义自由编辑） -->
    <NModal v-model:show="showProviderModal" preset="card" :title="providerForm.id ? '编辑我的模型配置' : '新增我的模型配置'" style="width:min(600px,94vw)" :bordered="false">
      <NForm label-placement="top" autocomplete="off">
        <NFormItem label="服务商模板（选择后自动填好接口地址与推荐模型，下方每项仍可自由改）">
          <NSelect :value="selectedPresetKey" :options="presetGroupOptions" @update:value="onPresetChange" />
        </NFormItem>

        <div v-if="currentPreset" class="preset-hint">
          <div style="flex:1; min-width:0">{{ currentPreset.docsHint }}</div>
          <NButton v-if="currentPreset.keyUrl" size="tiny" type="primary" tag="a" :href="currentPreset.keyUrl" target="_blank" rel="noopener" style="flex-shrink:0">官方 Key 控制台 ↗</NButton>
        </div>

        <NFormItem label="自定义名称"><NInput v-model:value="providerForm.name" :input-props="{ autocomplete: 'off' }" placeholder="如 DeepSeek 官方 / Kimi / 我的专属网关" /></NFormItem>
        <NFormItem label="Base URL（OpenAI 兼容接口前缀，无需加 /chat/completions）"><NInput v-model:value="providerForm.baseUrl" :input-props="{ autocomplete: 'off' }" placeholder="如 https://api.xxx.com/v1，支持任意自定义地址" /></NFormItem>
        <NFormItem label="模型名 Model（下拉挑选 / 拉取可用模型 / 直接输入回车自定义）">
          <div style="width:100%">
            <div style="display:flex; gap:8px; width:100%">
              <NSelect
                style="flex:1; min-width:0"
                v-model:value="providerForm.model"
                :options="modelSelectOptions"
                :render-label="renderModelLabel"
                :input-props="modelInputProps"
                filterable
                tag
                placeholder="下拉挑选，或直接输入模型名后回车"
                @blur="onModelBlur"
              />
              <NButton secondary type="info" :loading="loadingModels" @click="fetchRemoteModels">拉取可用模型</NButton>
            </div>
            <div v-if="modelVisionHint" style="margin-top:6px; font-size:12px; line-height:1.5" :style="{ color: modelVisionHint.isError ? '#e05252' : (modelVisionHint.ok ? 'var(--brand)' : 'var(--ink-muted, #8a94a6)'), fontWeight: modelVisionHint.isError ? 600 : 400 }">{{ modelVisionHint.text }}</div>
          </div>
        </NFormItem>
        <NFormItem>
          <template #label>
            <div style="display:flex; justify-content:space-between; align-items:center; width:100%; gap:8px">
              <span>{{ providerForm.id ? 'API Key（不修改可直接保存；点右侧可查看当前密钥）' : 'API Key（仅保存在你自己的账号下）' }}</span>
              <NButton v-if="providerForm.id" size="tiny" quaternary type="primary" :loading="formRevealing" @click="revealIntoForm">查看当前密钥</NButton>
            </div>
          </template>
          <SecretInput :key="providerFormSession" v-model:value="providerForm.apiKeyInput" input-name="aiProviderSecretToken" placeholder="sk-..." />
        </NFormItem>
        <NFormItem label="是否启用"><NSwitch v-model:value="providerForm.enabled" /></NFormItem>
      </NForm>
      <template #footer>
        <div style="display:flex; justify-content:space-between; width:100%; gap:10px; flex-wrap:wrap">
          <NButton secondary type="info" :loading="testing" :disabled="testingSaving || savingProvider" @click="testFormProvider">仅测试连接</NButton>
          <NSpace justify="end">
            <NButton :disabled="testingSaving" @click="showProviderModal = false">取消</NButton>
            <NButton secondary :loading="savingProvider" :disabled="testingSaving" @click="saveProvider()">直接保存</NButton>
            <NButton type="primary" :loading="testingSaving" :disabled="savingProvider" @click="testAndSaveProvider">测试并保存</NButton>
          </NSpace>
        </div>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.provider-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(300px, 1fr)); gap: 12px; }
.prov-card { padding: 16px 18px; }
.preset-hint { display: flex; align-items: center; justify-content: space-between; gap: 12px; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: 8px; padding: 10px 12px; margin: -4px 0 14px; font-size: 12.5px; line-height: 1.6; color: var(--ink-secondary); }

.sec-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; margin-bottom: 12px; }
.sec-title { margin: 0; font-family: var(--font-serif); font-size: 16px; color: var(--ink-primary); }
.sec-hint { margin: 4px 0 0; font-size: 12px; color: var(--ink-muted); line-height: 1.6; }

.mem-form { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; margin-bottom: 12px; }
.mem-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 6px; }
.mem-list li {
  display: flex; align-items: center; gap: 10px; padding: 8px 12px;
  background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: var(--radius-sm);
  transition: opacity var(--dur-fast) var(--ease-out);
}
.mem-list li.paused { opacity: .55; }
.mem-text { flex: 1; min-width: 0; font-size: 12.5px; color: var(--ink-primary); line-height: 1.6; }
.mem-weight { font-size: 11px; color: var(--ink-muted); }
.mem-meta { display: block; font-size: 11px; color: var(--ink-muted); margin-top: 2px; }

.log-table { width: 100%; border-collapse: collapse; font-size: 12.5px; }
.log-table th {
  text-align: left; font-weight: 500; font-size: 11.5px; color: var(--ink-muted);
  padding: 6px 8px; border-bottom: 1px solid var(--border-soft);
}
.log-table td { padding: 8px; border-bottom: 1px solid var(--border-soft); color: var(--ink-secondary); }
.log-table .dim { color: var(--ink-muted); font-size: 11.5px; }
.eval-detail { margin-top: 12px; padding: 10px 12px; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: var(--radius-sm); }
.eval-detail-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 8px; font-size: 13px; }
.eval-metrics { display: flex; flex-wrap: wrap; gap: 6px 10px; margin-bottom: 8px; }
.eval-metric { font-size: 11.5px; color: var(--ink-secondary); background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: var(--radius-xs); padding: 3px 7px; word-break: break-all; }
.eval-metric em { font-style: normal; color: var(--ink-muted); margin-right: 4px; }
.eval-cases { display: flex; flex-direction: column; gap: 5px; }
.eval-case { border: 1px solid var(--border-soft); border-radius: var(--radius-xs); background: var(--paper-card); padding: 5px 8px; }
.eval-case summary { display: flex; align-items: center; gap: 8px; cursor: pointer; font-size: 12px; color: var(--ink-primary); }
.json-pre { margin: 6px 0 2px; padding: 8px; max-height: 240px; overflow: auto; font-size: 11px; line-height: 1.55; background: var(--paper-bg-soft); border-radius: var(--radius-xs); white-space: pre-wrap; word-break: break-all; }
.rollout-list { display: flex; flex-direction: column; gap: 8px; }
.rollout-row { padding: 9px 12px; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: var(--radius-sm); display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; }
.rollout-main { display: flex; flex-direction: column; gap: 4px; min-width: 0; flex: 1; }
.rollout-title { display: flex; align-items: baseline; gap: 8px; border: 0; background: transparent; padding: 0; cursor: pointer; text-align: left; flex-wrap: wrap; }
.rollout-title strong { font-size: 13px; color: var(--ink-primary); font-weight: 600; }
.rollout-tags { display: flex; flex-wrap: wrap; gap: 5px; }
.rollout-panel { flex-basis: 100%; margin-top: 4px; padding-top: 8px; border-top: 1px dashed var(--border-soft); }
.rollout-form { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.rollout-pct { display: inline-flex; align-items: center; gap: 4px; font-size: 12px; color: var(--ink-secondary); }
.rollout-pct input { width: 64px; padding: 3px 6px; border: 1px solid var(--border-soft); border-radius: var(--radius-xs); background: var(--paper-card); color: var(--ink-primary); font-size: 12px; }
.rollout-ops { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-top: 8px; }
.rollout-other { margin-top: 12px; padding-top: 10px; border-top: 1px dashed var(--border-soft); display: flex; flex-direction: column; gap: 8px; }
.rollout-other-title { display: flex; flex-wrap: wrap; align-items: baseline; gap: 8px; }
.rollout-other-title strong { font-size: 12.5px; color: var(--ink-primary); }
.rollout-other-title .dim { font-size: 11px; color: var(--ink-muted); }
.dim-create { margin-top: 10px; padding-top: 8px; border-top: 1px dashed var(--border-soft); }
.dim-create summary { cursor: pointer; font-size: 12px; color: var(--ink-secondary); }
.dim-config { width: 100%; margin-top: 8px; padding: 6px 8px; border: 1px solid var(--border-soft); border-radius: var(--radius-xs); background: var(--paper-card); color: var(--ink-primary); font-size: 11.5px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; resize: vertical; }
.rollout-meta { display: flex; flex-direction: column; gap: 2px; font-size: 12px; color: var(--ink-secondary); }
.rollout-meta strong { font-size: 12px; color: var(--ink-primary); }
.rollout-meta em { font-style: normal; font-size: 11px; color: var(--ink-muted); line-height: 1.6; }
.rollout-ops .dim, .rollout-title .dim { color: var(--ink-muted); font-size: 11px; }
</style>
