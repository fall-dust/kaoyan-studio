<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NAlert, NButton, NInput, NProgress, NSpace, NSpin, NModal, NList, NListItem, NSelect, NSwitch, NTag, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { aiApi, aiActionApi, aiRunV2Api, kbV2Api, undoApi, viewApi, type AiRunDetail } from '@/api'
import { useAppStore } from '@/stores/app'
import { buildViewGroupOptions } from '@/utils/viewScope'
import MarkdownView from '@/components/MarkdownView.vue'
import AppIcon from '@/components/AppIcon.vue'
import { useDanger } from '@/composables/useDanger'

const message = useMessage()
const { plainConfirm } = useDanger()
const router = useRouter()
const hasOwnActiveModel = ref(true)

async function checkOwnProvider() {
  try {
    const list: any[] = (await aiApi.providers()) || []
    hasOwnActiveModel.value = list.some(p => p.isActive && p.enabled !== false)
  } catch { /* 保持默认，不打扰已有提示 */ }
}

const sessions = ref<any[]>([])
const activeId = ref<number | null>(null)
const messages = ref<any[]>([])
const input = ref('')
const loadingList = ref(false)
const loadingMsg = ref(false)
const streaming = ref(false)
const streamText = ref('')
const scrollRef = ref<HTMLElement | null>(null)
let evtSource: EventSource | null = null
const pendingActions = ref<any[]>([])
/** 知识库开关：关闭后本轮对话不检索、不注入引用（与后端 useKnowledge 对齐） */
const useKnowledge = ref(localStorage.getItem('ks.ai.useKnowledge') !== '0')
function persistUseKnowledge(v: boolean) {
  useKnowledge.value = v
  localStorage.setItem('ks.ai.useKnowledge', v ? '1' : '0')
}

/** 消息携带的引用来源与 AI 操作回执（流式时存内存，刷新后读 meta_json） */
function metaOf(m: any): { citations: any[]; actions: any[] } {
  if (!m) return { citations: [], actions: [] }
  if (m.citations || m.actions) return { citations: m.citations || [], actions: m.actions || [] }
  if (m.meta) {
    try {
      const parsed = typeof m.meta === 'string' ? JSON.parse(m.meta) : m.meta
      return { citations: parsed?.citations || [], actions: parsed?.actions || [] }
    } catch { return { citations: [], actions: [] } }
  }
  return { citations: [], actions: [] }
}

function citeLabel(c: any) {
  if (c.refType === 'QUESTION') return `题目 ${c.refName || c.docTitle}`
  if (c.refType === 'NOTE') return `笔记《${c.refName || c.docTitle}》`
  if (c.refType === 'STATS') return '学习画像'
  return `文档《${c.docTitle}》${c.heading ? ' · ' + c.heading : ''}`
}

function openCitation(c: any) {
  if (c.refType === 'QUESTION' && c.refId) router.push({ path: '/bank-admin', query: { qid: c.refId } })
  else if (c.refType === 'NOTE') router.push('/notes')
  else if (c.docId) router.push(`/kb/docs/${c.docId}`)
}

async function confirmAction(action: any) {
  try {
    const res: any = await aiActionApi.execute(action.key, action.args || {}, true, activeId.value || undefined)
    action.needConfirm = false
    action.ok = !!res?.ok
    action.undoBatchCode = res?.undoBatchCode || null
    action.result = res?.result
    if (!res?.ok) message.error(res?.error || '执行失败')
    else message.success(`${action.title || action.key} 已执行${res?.undoBatchCode ? '，可点撤销' : ''}`)
  } catch (e: any) {
    message.error(e?.message || '执行失败')
  }
}

async function undoAction(batchCode: string) {
  try {
    await undoApi.undo(batchCode)
    message.success('已撤销本次 AI 操作')
  } catch (e: any) {
    message.error(e?.message || '撤销失败')
  }
}

/** 补偿动作：如「撤回共享包」后用「重新上架」恢复 */
async function runRevert(action: any) {
  const revert = action?.result?.revert
  if (!revert?.key) return
  try {
    const res: any = await aiActionApi.execute(revert.key, revert.args || {}, true, activeId.value || undefined)
    if (res?.ok) {
      action.reverted = true
      message.success(`已${revert.label || '恢复'}`)
    } else {
      message.error(res?.error || '恢复失败')
    }
  } catch (e: any) {
    message.error(e?.message || '恢复失败')
  }
}

const views = ref<any[]>([])
const NONE_CTX = '__none__'

const contextOptions = computed(() => [
  { label: '通用书斋上下文（注入系统真实菜单与页面清单）', value: NONE_CTX },
  ...buildViewGroupOptions(views.value, v => `视图：${v.name}（${v.viewKey}）`, v => 'view:' + v.viewKey),
])
const currentContextVal = computed(() => {
  if (!activeId.value) return draftContextKey.value || NONE_CTX
  const cur = sessions.value.find(s => s.id === activeId.value)
  return cur?.contextViewKey || cur?.context_view_key || draftContextKey.value || NONE_CTX
})
const draftContextKey = ref<string | null>(null)

async function changeContext(val: string) {
  const ck = val === NONE_CTX ? '' : String(val || '').trim()
  // 草稿态只记录到本地，首条消息创建会话时一并写入
  draftContextKey.value = ck || null
  if (!activeId.value) return
  await aiApi.updateSession(activeId.value, { contextViewKey: ck || null } as any)
  const cur = sessions.value.find(s => s.id === activeId.value)
  if (cur) cur.contextViewKey = ck || null
  message.success(ck ? `已绑定上下文：${ck}（下一条提问起生效）` : '已恢复通用书斋上下文')
}

onMounted(async () => {
  loadSessions()
  checkOwnProvider()
  try { views.value = await viewApi.list() || [] } catch {}
})
onUnmounted(() => { if (evtSource) evtSource.close() })

async function loadSessions(selectFirst = true) {
  loadingList.value = true
  try {
    sessions.value = (await aiApi.sessions()) || []
    if (selectFirst && !activeId.value && sessions.value.length) {
      await selectSession(sessions.value[0].id)
    }
  } finally { loadingList.value = false }
}

// 豆包式草稿态：点击新会话只切到本地空白草稿，不落库、不在左侧生成「新会话」记录；重复点击保持同一草稿页
function newSession() {
  if (streaming.value) { message.warning('请等待当前回复完成后再新建会话'); return }
  const ctxVal = currentContextVal.value
  draftContextKey.value = ctxVal && ctxVal !== NONE_CTX ? String(ctxVal) : null
  activeId.value = null
  messages.value = []
}

async function selectSession(id: number) {
  if (streaming.value) { message.warning('请等待当前回复完成后再切换会话'); return }
  if (activeId.value === id) return
  activeId.value = id
  draftContextKey.value = null
  loadingMsg.value = true
  try {
    messages.value = await aiApi.messages(id)
    scrollBottom()
  } catch (e: any) {
    messages.value = []
    message.error(e?.message || '会话消息加载失败，会话可能已被删除')
  } finally { loadingMsg.value = false }
}

async function renameSession(s: any) {
  const title = promptFreeTitle.value.trim()
  if (!title) { message.warning('请输入会话名称'); return }
  await aiApi.renameSession(s.id, title)
  renameModalShow.value = false
  await loadSessions(false)
}
const renameModalShow = ref(false)
const renameTarget = ref<any>(null)
const promptFreeTitle = ref('')
function openRename(s: any) {
  renameTarget.value = s
  promptFreeTitle.value = s.title
  renameModalShow.value = true
}

function deleteSession(s: any) {
  plainConfirm('删除该会话？', `将永久删除会话「${s.title}」及其全部聊天记录，删除后不可通过回撤恢复。`, async () => {
    await aiApi.deleteSession(s.id)
    if (activeId.value === s.id) { activeId.value = null; messages.value = []; await loadSessions(true) } else await loadSessions(false)
  }, '永久删除会话')
}

async function send() {
  const text = input.value.trim()
  if (!text || streaming.value) return
  input.value = ''
  // 铁律：用户消息立即显示，不等建会话或模型回复
  const tempItem: any = { id: 'tmp-' + Date.now(), role: 'user', content: text, createdAt: new Date().toISOString() }
  messages.value.push(tempItem)
  scrollBottom()

  let sid = activeId.value
  try {
    // 草稿态首条消息才真正落库创建会话，标题由后端按首条提问自动生成
    if (!sid) {
      const ctx = draftContextKey.value || undefined
      const s: any = await aiApi.createSession('新会话', ctx)
      sid = s?.id || null
      if (!sid) throw new Error('创建会话失败')
      activeId.value = sid
      await loadSessions(false)
    }
    const saved: any = await aiApi.sendMessage(sid, text)
    if (saved?.userMessageId) tempItem.id = saved.userMessageId
    loadSessions(false)
  } catch (e: any) {
    message.error(e?.message || '消息发送失败，请重试')
    messages.value = messages.value.filter(m => m.id !== tempItem.id)
    input.value = text
    return
  }
  // 启动 SSE 流式接收助手回复
  streaming.value = true
  streamText.value = ''
  pendingActions.value = []
  messages.value.push({ id: 'ai-stream', role: 'assistant', content: '' })
  scrollBottom()

  evtSource = new EventSource(`/api/ai/chat/stream?sessionId=${sid}&useKnowledge=${useKnowledge.value ? 'true' : 'false'}`)
  evtSource.addEventListener('actions', (ev: MessageEvent) => {
    try { pendingActions.value = JSON.parse(ev.data)?.actions || [] } catch { /* 忽略解析失败 */ }
  })
  evtSource.addEventListener('delta', (ev: MessageEvent) => {
    try {
      const data = JSON.parse(ev.data)
      streamText.value += data.text || ''
    } catch {
      streamText.value += ev.data
    }
    const last = messages.value[messages.value.length - 1]
    if (last && last.id === 'ai-stream') last.content = streamText.value
    scrollBottom()
  })
  evtSource.addEventListener('done', (ev: MessageEvent) => {
    let finalContent = streamText.value
    let stoppedByServer = false
    let citations: any[] = []
    let actions: any[] = pendingActions.value
    if (ev && ev.data) {
      try {
        const d = JSON.parse(ev.data)
        if (d.content) finalContent = d.content
        stoppedByServer = !!d.stopped
        citations = d.citations || []
        if (Array.isArray(d.actions) && d.actions.length) actions = d.actions
      } catch {}
    }
    const last = messages.value[messages.value.length - 1]
    if (last && last.id === 'ai-stream') {
      last.id = 'done-' + Date.now()
      last.content = finalContent
      last.citations = citations
      last.actions = actions
    }
    pendingActions.value = []
    streaming.value = false
    evtSource?.close()
    evtSource = null
    if (activeId.value) aiApi.messages(activeId.value).then(list => { messages.value = list; scrollBottom() }).catch(() => {})
    if (stoppedByServer) message.info('生成已停止，已保留当前已输出内容')
    loadSessions(false)
    scrollBottom()
  })
  evtSource.addEventListener('error', (ev: MessageEvent) => {
    let msg = '模型回复中断或未返回，请检查 AI 提供商配置'
    if (ev?.data) {
      try { msg = JSON.parse(ev.data).message || msg } catch {}
    }
    message.error(msg)
    streaming.value = false
    evtSource?.close()
    evtSource = null
    // 重新拉取持久化消息
    if (activeId.value) aiApi.messages(activeId.value).then(list => { messages.value = list })
  })
  evtSource.onerror = () => {
    if (streaming.value) {
      // 若已收 done 会 close，不会走到这里；网络异常兜底
      streaming.value = false
      evtSource?.close()
      evtSource = null
      if (activeId.value) aiApi.messages(activeId.value).then(list => { messages.value = list })
    }
  }
}

async function stopGenerating() {
  if (!streaming.value || !activeId.value) return
  try { await aiApi.stopChat(activeId.value) } catch {}
  if (evtSource) { evtSource.close(); evtSource = null }
  streaming.value = false
  try {
    messages.value = await aiApi.messages(activeId.value)
  } catch {}
  message.info('已停止生成，已保留已生成内容并落库')
  loadSessions(false)
}

function scrollBottom() {
  nextTick(() => {
    if (scrollRef.value) scrollRef.value.scrollTop = scrollRef.value.scrollHeight
  })
}

// ==================== 全站学习 Copilot（切片 3/9：持久化 AI 运行 V2 的只读与草稿模式） ====================
// 同一 AI 工作台承接页面上下文与统一计划 / 引用 / 确认 / 结果卡；写操作只在后端 ActionIntent 确认后发生。
const route = useRoute()
const appStore = useAppStore()
type CopilotMode = 'draft' | 'explain' | 'evidence' | 'action' | 'bg'
const COPILOT_MODES: CopilotMode[] = ['draft', 'explain', 'evidence', 'action', 'bg']
const requestedMode = String(route.query.mode || '')
const workMode = ref<'chat' | CopilotMode>(
  COPILOT_MODES.includes(requestedMode as CopilotMode)
    ? (requestedMode as CopilotMode)
    : route.query.runId ? 'draft' : 'chat')

interface CopilotModeMeta {
  kind: string
  title: string
  hint: string
  questionPlaceholder: string
  submit: string
  footerHint: string
  busyText: string
}
const COPILOT_MODE_META: Record<CopilotMode, CopilotModeMeta> = {
  explain: {
    kind: 'copilot_explain',
    title: '只解释',
    hint: '只读链路：生成解释 → 查看结果（不检索、不写库）',
    questionPlaceholder: '需要解释的题目 / 知识点（如：为什么 FCFS 对长作业不利）',
    submit: '生成解释',
    footerHint: '纯模型讲解，不检索知识库、不写入任何数据',
    busyText: '创建解释运行失败',
  },
  evidence: {
    kind: 'copilot_evidence',
    title: '检索依据',
    hint: '只读链路：查依据 → 查看引用（点击引用可重新鉴权）',
    questionPlaceholder: '检索主题 / 题目内容（如：FCFS 与 RR 的区别）',
    submit: '检索依据',
    footerHint: '走统一混合检索并记录检索台账，权限过滤下推，不调用模型、不写库',
    busyText: '创建检索依据运行失败',
  },
  draft: {
    kind: 'copilot_note_draft',
    title: '生成笔记草稿',
    hint: '受控链路：查依据 → 生成草稿 → 确认保存 → 查看结果（写操作必经确认卡）',
    questionPlaceholder: '题目内容 / 检索主题（如：FCFS 与 RR 进程调度的区别）',
    submit: '查依据并生成草稿',
    footerHint: '保存使用 L2 能力 note.create.confirmed，确认前不落库',
    busyText: '创建笔记草稿运行失败',
  },
  action: {
    kind: 'copilot_action',
    title: '执行操作',
    hint: '受控链路：解析操作 → 白名单/权限校验 → 确认（L2）→ 幂等执行 → 回执（模型只提议，不直接写库）',
    questionPlaceholder: '操作指令（如：把以下内容保存为笔记：…；修改笔记 12 的标题为…；新建知识文档…；记住我晚上效率更高）',
    submit: '解析操作',
    footerHint: '仅支持保存笔记 / 修改笔记 / 新建知识文档 / 记住一条记忆；保存笔记的题目关联只取上方页面上下文题目 ID',
    busyText: '创建执行操作运行失败',
  },
  bg: {
    kind: 'copilot_background_task',
    title: '发起后台任务',
    hint: '受控链路：校验上下文题目 → 确认发起（L2）→ 后台任务中心跟踪进度 / 取消 / 结果',
    questionPlaceholder: '任务要求（可选，如：重点讲解时间片轮转；留空按默认 AI 精讲）',
    submit: '准备发起任务',
    footerHint: '1 道题发起单题 AI 精讲，多道题发起批量 AI 精讲；确认后入队，进度与取消在后台任务中心',
    busyText: '创建后台任务运行失败',
  },
}
const modeMeta = computed<CopilotModeMeta>(() =>
  COPILOT_MODE_META[workMode.value === 'chat' ? 'draft' : workMode.value])

const draftTitle = ref('')
const draftQuestion = ref('')
const draftQuestionIdsText = ref('')
const draftQuestionIds = computed<number[]>(() => {
  const seen = new Set<number>()
  for (const part of draftQuestionIdsText.value.split(/[,\s，、]+/)) {
    const n = Number(part.trim())
    if (part.trim() && Number.isInteger(n) && n > 0 && !seen.has(n)) seen.add(n)
  }
  return [...seen]
})

const activeRun = ref<AiRunDetail | null>(null)
const runSince = ref(0)
const runBusy = ref(false)
const allowUnknownRetry = ref(false)
let runTimer: ReturnType<typeof setTimeout> | null = null

const isRunTerminal = (s?: string) => !!s && ['SUCCESS', 'FAILED', 'PARTIAL', 'CANCELLED'].includes(s)
const runRunning = computed(() => !!activeRun.value && !isRunTerminal(activeRun.value.state) && activeRun.value.state !== 'WAITING_CONFIRM')

function stepByKey(key: string) {
  return activeRun.value?.steps?.find(s => s.key === key) || null
}
const evidenceOut = computed<Record<string, any>>(() => stepByKey('evidence')?.output || {})
const explainOut = computed<Record<string, any>>(() => stepByKey('explain')?.output || {})
const draftOut = computed<Record<string, any>>(() => stepByKey('draft')?.output || {})
const planOut = computed<Record<string, any>>(() => stepByKey('plan')?.output || {})
const prepOut = computed<Record<string, any>>(() => stepByKey('prepare')?.output || {})
const waitConfirmStep = computed(() => activeRun.value?.steps?.find(s => s.state === 'WAITING_CONFIRM') || null)
const waitConfirmKey = computed(() => String(waitConfirmStep.value?.capabilityKey || ''))
const confirmTitle = computed(() =>
  waitConfirmKey.value === 'tutor.start' ? '发起后台任务确认卡（需你确认才会入队）' : '保存确认卡（需你确认才会写入）')
const confirmButtonLabel = computed(() => {
  if (waitConfirmKey.value === 'tutor.start') return '确认发起任务'
  if (waitConfirmKey.value === 'note.create.confirmed' || activeRun.value?.kind === 'copilot_note_draft') return '确认保存笔记'
  return '确认执行'
})
const confirmQuestionIdsText = computed(() => {
  const ids = activeRun.value?.context?.questionIds
  if (Array.isArray(ids) && ids.length) return ids.join(', ')
  return draftQuestionIds.value.join(', ')
})
const resultRefSafe = computed(() => String(activeRun.value?.resultRef || ''))
const resultCardTitle = computed(() => {
  const ref = resultRefSafe.value
  if (ref.startsWith('tutor-run:')) return '已发起 AI 精讲后台任务'
  if (ref.startsWith('tutor-batch:')) return '已发起批量 AI 精讲后台任务'
  if (ref.startsWith('note:')) return '笔记已保存'
  if (ref.startsWith('kb-doc:')) return '知识文档已创建'
  if (ref.startsWith('memory:')) return '记忆已保存'
  if (ref.startsWith('plan:')) return '学习计划已生效'
  if (ref.startsWith('question-import:')) return '题目导入完成'
  return '操作已完成'
})
const resultAction = computed<{ label: string; run: () => void } | null>(() => {
  const ref = resultRefSafe.value
  if (ref.startsWith('note:')) return { label: '查看笔记', run: () => router.push('/notes') }
  if (ref.startsWith('kb-doc:')) {
    const id = ref.slice('kb-doc:'.length)
    return { label: '查看知识文档', run: () => router.push(`/kb/docs/${id}`) }
  }
  if (ref.startsWith('tutor-run:')) {
    const qid = Number(activeRun.value?.context?.questionIds?.[0] || 0)
    if (qid > 0) return { label: '查看 AI 精讲', run: () => appStore.openTutorTask(qid) }
    return null
  }
  if (ref.startsWith('tutor-batch:')) {
    const bid = Number(ref.slice('tutor-batch:'.length))
    if (bid > 0) return { label: '查看批次详情', run: () => appStore.openTaskBatch(bid) }
    return null
  }
  return null
})

function removeQuestionChip(id: number) {
  const rest = draftQuestionIds.value.filter(x => x !== id)
  draftQuestionIdsText.value = rest.join(', ')
}

function stepLabel(key: string) {
  const kind = activeRun.value?.kind
  if (kind === 'copilot_action') {
    if (key === 'plan') return '1. 解析操作意图'
    if (key === 'execute') return '2. 确认并执行操作'
  }
  if (kind === 'copilot_background_task') {
    if (key === 'prepare') return '1. 校验题目上下文'
    if (key === 'start') return '2. 确认发起后台任务'
  }
  if (key === 'explain') return '1. 生成解释'
  if (key === 'evidence') return kind === 'copilot_evidence' ? '1. 检索依据' : '1. 查依据'
  if (key === 'draft') return '2. 生成笔记草稿'
  if (key === 'save') return '3. 确认保存'
  return key
}

function openCopilotMode(mode: CopilotMode) {
  workMode.value = mode
  // 切换到不同场景时清空上一个场景的展示状态（历史运行仍在运行事实源与任务中心里）
  if (activeRun.value && activeRun.value.kind !== COPILOT_MODE_META[mode].kind) {
    stopRunPoll()
    activeRun.value = null
    runSince.value = 0
  }
  if (activeRun.value && !isRunTerminal(activeRun.value.state) && activeRun.value.state !== 'WAITING_CONFIRM') {
    scheduleRunPoll()
  }
}

function initDraftContextFromRoute() {
  const q = route.query
  const question = q.question || q.query
  if (question) draftQuestion.value = String(question)
  const qid = q.questionId || q.qid
  if (qid && Number(qid) > 0) {
    const ids = new Set(draftQuestionIds.value)
    ids.add(Number(qid))
    draftQuestionIdsText.value = [...ids].join(', ')
  } else if (currentContextVal.value.startsWith('q:')) {
    const n = Number(currentContextVal.value.slice(2))
    if (n > 0) draftQuestionIdsText.value = String(n)
  }
}

function importContextIntoDraft() {
  const cur = currentContextVal.value
  if (cur.startsWith('q:')) {
    const n = Number(cur.slice(2))
    if (n > 0 && !draftQuestionIds.value.includes(n)) {
      draftQuestionIdsText.value = [...draftQuestionIds.value, n].join(', ')
      message.success(`已注入题目上下文 q:${n}`)
    }
  } else {
    message.info('可在上方对话上下文选择题目（q:题目ID），或直接输入题目 ID')
  }
}

function stopRunPoll() {
  if (runTimer !== null) {
    clearTimeout(runTimer)
    runTimer = null
  }
}

function scheduleRunPoll() {
  stopRunPoll()
  if (!activeRun.value || isRunTerminal(activeRun.value.state) || activeRun.value.state === 'WAITING_CONFIRM') return
  runTimer = setTimeout(() => loadRun(activeRun.value!.runId, true), 1500)
}

async function loadRun(id: number, quiet = false) {
  try {
    const page = await aiRunV2Api.events(id, runSince.value)
    if (page.nextSince) runSince.value = page.nextSince
    const detail = await aiRunV2Api.detail(id)
    activeRun.value = detail
    if (isRunTerminal(detail.state) || detail.state === 'WAITING_CONFIRM') {
      stopRunPoll()
      appStore.refreshBackgroundTasks().catch(() => {})
    } else {
      scheduleRunPoll()
    }
  } catch (e: any) {
    stopRunPoll()
    if (!quiet) message.error(e?.message || '加载 AI 运行失败')
  }
}

async function startCopilotRun() {
  const mode: CopilotMode = workMode.value === 'chat' ? 'draft' : workMode.value
  const meta = COPILOT_MODE_META[mode]
  if (mode === 'bg') {
    if (!draftQuestionIds.value.length) { message.warning('发起后台任务需至少一道本人题目 ID（可点击「带入当前上下文题目」）'); return }
  } else if (!draftQuestion.value.trim()) { message.warning('请填写题目或主题内容'); return }
  if (mode === 'draft' && !draftQuestionIds.value.length) { message.warning('生成笔记草稿需至少关联一道本人题目 ID'); return }
  runBusy.value = true
  try {
    stopRunPoll()
    runSince.value = 0
    allowUnknownRetry.value = false
    const idem = (typeof crypto !== 'undefined' && crypto.randomUUID) ? crypto.randomUUID() : `${mode}-${Date.now()}-${Math.random().toString(36).slice(2)}`
    const context: Record<string, any> = {
      question: draftQuestion.value.trim(),
      scope: 'all',
      // 检索依据模式的目的就是查知识库，不受对话页知识库开关影响；其余模式遵循开关
      knowledgeEnabled: mode === 'evidence' ? true : useKnowledge.value,
    }
    if (mode === 'draft' || mode === 'action' || mode === 'bg') context.questionIds = draftQuestionIds.value
    const h = await aiRunV2Api.create({
      kind: meta.kind,
      title: draftTitle.value.trim() || undefined,
      idempotencyKey: idem,
      context,
    })
    activeRun.value = await aiRunV2Api.detail(h.runId)
    router.replace({ query: { ...route.query, mode, runId: String(h.runId) } })
    appStore.refreshBackgroundTasks().catch(() => {})
    if (activeRun.value.state === 'FAILED') message.error(activeRun.value.error || '运行失败，可重试')
    else if (activeRun.value.state === 'WAITING_CONFIRM') message.info(mode === 'bg' ? '已生成任务预览，请确认后发起' : '已生成执行方案，请确认后继续')
    else if (isRunTerminal(activeRun.value.state)) appStore.refreshBackgroundTasks().catch(() => {})
    else scheduleRunPoll()
  } catch (e: any) {
    message.error(e?.message || meta.busyText)
  } finally {
    runBusy.value = false
  }
}

async function confirmDraftRun() {
  if (!activeRun.value || !waitConfirmStep.value) return
  runBusy.value = true
  try {
    const d = await aiRunV2Api.confirm(activeRun.value.runId, String(waitConfirmStep.value.argsHash || ''))
    activeRun.value = d
    if (d.state === 'SUCCESS') message.success(resultCardTitle.value || '操作已完成')
    else if (d.state === 'FAILED') message.error(d.error || '执行失败，可重试')
    else scheduleRunPoll()
  } catch (e: any) {
    message.error(e?.message || '确认执行失败')
    await loadRun(activeRun.value.runId, true)
  } finally {
    runBusy.value = false
  }
}

async function cancelDraftRun() {
  if (!activeRun.value) return
  runBusy.value = true
  try {
    await aiRunV2Api.cancel(activeRun.value.runId)
    stopRunPoll()
    await loadRun(activeRun.value.runId, true)
    message.info('已取消后续步骤（已保存的结果不会被自动撤销）')
  } catch (e: any) {
    message.error(e?.message || '取消失败')
  } finally {
    runBusy.value = false
  }
}

async function retryDraftRun() {
  if (!activeRun.value) return
  runBusy.value = true
  try {
    await aiRunV2Api.retry(activeRun.value.runId, allowUnknownRetry.value)
    await loadRun(activeRun.value.runId, true)
  } catch (e: any) {
    message.error(e?.message || '重试失败')
  } finally {
    runBusy.value = false
  }
}

function resetDraftForNew() {
  stopRunPoll()
  activeRun.value = null
  runSince.value = 0
  allowUnknownRetry.value = false
  router.replace({ query: { mode: workMode.value === 'chat' ? 'draft' : workMode.value } })
}

async function openRunCitation(c: any) {
  const rid = activeRun.value?.retrievalId
  const no = Number(String(c.no || '').replace(/^K/i, ''))
  if (!rid || !no) { openCitation(c); return }
  try {
    const ref: any = await kbV2Api.reference(rid, no)
    if (c.refType === 'QUESTION' && c.refId) router.push({ path: '/bank-admin', query: { qid: c.refId } })
    else if (ref?.docId) router.push(`/kb/docs/${ref.docId}`)
  } catch (e: any) {
    message.error(e?.message || '引用鉴权未通过或已过期')
  }
}

function stateTagType(st: string): 'success' | 'error' | 'warning' | 'info' | 'default' {
  if (st === 'SUCCESS') return 'success'
  if (st === 'FAILED') return 'error'
  if (st === 'WAITING_CONFIRM') return 'warning'
  if (st === 'RUNNING') return 'info'
  return 'default'
}

onMounted(() => {
  initDraftContextFromRoute()
  const rid = Number(route.query.runId)
  if (rid > 0) loadRun(rid, true)
})
watch(() => route.query.runId, val => {
  const rid = Number(val)
  if (rid > 0 && (!activeRun.value || activeRun.value.runId !== rid)) {
    workMode.value = 'draft'
    runSince.value = 0
    loadRun(rid, true)
  }
})
onUnmounted(stopRunPoll)
</script>

<template>
  <div class="page-wrap chat-page">
    <div class="chat-layout paper-card">
      <!-- 会话侧栏 -->
      <aside class="session-col">
        <div class="session-top">
          <strong style="font-family:var(--font-serif); font-size:15px">AI 工作台会话</strong>
          <NButton size="small" type="primary" secondary @click="newSession">
            <template #icon><AppIcon name="Plus" :size="14" /></template>新会话
          </NButton>
        </div>
        <div class="session-list">
          <div v-for="s in sessions" :key="s.id" class="session-item" :class="{ active: activeId === s.id }" @click="selectSession(s.id)">
            <div class="session-title" :title="s.title">{{ s.title }}</div>
            <div class="session-ops" @click.stop>
              <button class="s-btn" title="重命名" @click="openRename(s)">✎</button>
              <button class="s-btn del" title="删除" @click="deleteSession(s)">×</button>
            </div>
          </div>
          <AppEmpty v-if="!sessions.length && !loadingList" description="暂无会话" size="small" style="padding:24px 0" />
        </div>
      </aside>

      <!-- 对话区 -->
      <section class="chat-col">
        <NAlert v-if="!hasOwnActiveModel" type="warning" :bordered="false" style="margin:10px 12px 0">
          <div style="display:flex; justify-content:space-between; align-items:center; gap:12px; flex-wrap:wrap">
            <span>AI 对话需要使用你自己的模型密钥（系统不提供公共密钥）。请先添加并激活你的 API Key。</span>
            <NButton size="tiny" type="primary" secondary @click="router.push('/ai/studio')">去 AI 工坊</NButton>
          </div>
        </NAlert>
        <div class="chat-context-bar">
          <NSpace size="small" style="margin-right:6px;flex-shrink:0">
            <NButton size="tiny" :type="workMode === 'chat' ? 'primary' : 'default'" secondary @click="workMode = 'chat'">对话</NButton>
            <NButton size="tiny" :type="workMode === 'explain' ? 'primary' : 'default'" secondary @click="openCopilotMode('explain')">只解释</NButton>
            <NButton size="tiny" :type="workMode === 'evidence' ? 'primary' : 'default'" secondary @click="openCopilotMode('evidence')">检索依据</NButton>
            <NButton size="tiny" :type="workMode === 'draft' ? 'primary' : 'default'" secondary @click="openCopilotMode('draft')">笔记草稿 Copilot</NButton>
            <NButton size="tiny" :type="workMode === 'action' ? 'primary' : 'default'" secondary @click="openCopilotMode('action')">执行操作</NButton>
            <NButton size="tiny" :type="workMode === 'bg' ? 'primary' : 'default'" secondary @click="openCopilotMode('bg')">发起后台任务</NButton>
          </NSpace>
          <template v-if="workMode === 'chat'">
            <span class="muted-sm" style="white-space:nowrap">对话上下文：</span>
            <NSelect
              :value="currentContextVal"
              size="small"
              filterable
              tag
              :options="contextOptions"
              style="flex:1; min-width:0"
              placeholder="选择关联视图，或输入 q:题目ID（如 q:283）"
              @update:value="changeContext"
            />
            <NTag v-if="currentContextVal !== NONE_CTX" size="tiny" type="success" :bordered="false">已注入题目/视图上下文</NTag>
          </template>
          <span v-else class="muted-sm" style="flex:1">{{ modeMeta.hint }}</span>
          <label class="kb-toggle" title="关闭后回答不再检索知识库，也不带引用来源">
            <NSwitch size="small" :value="useKnowledge" @update:value="persistUseKnowledge" />
            <span>知识库</span>
          </label>
        </div>

        <!-- 全站学习 Copilot（只解释 / 检索依据 / 笔记草稿）：统一计划 / 引用 / 确认 / 结果卡 -->
        <div v-if="workMode !== 'chat'" class="draft-copilot">
          <div class="dc-form paper-card">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:10px">
              <strong>{{ modeMeta.title }}</strong>
              <NSpace size="small">
                <NButton v-if="activeRun" size="tiny" quaternary @click="resetDraftForNew">新建任务</NButton>
                <NButton v-if="workMode === 'draft' || workMode === 'action' || workMode === 'bg'" size="tiny" secondary @click="importContextIntoDraft">带入当前上下文题目</NButton>
              </NSpace>
            </div>
            <NSpace vertical size="small">
              <NInput v-model:value="draftTitle" size="small" :placeholder="workMode === 'draft' ? '笔记标题（可选，留空由 AI 生成）' : '任务标题（可选）'" />
              <NInput v-if="workMode === 'action' || workMode === 'bg'" v-model:value="draftQuestion" type="textarea" :autosize="{ minRows: 2, maxRows: 6 }" size="small" :placeholder="modeMeta.questionPlaceholder" />
              <NInput v-else v-model:value="draftQuestion" size="small" :placeholder="modeMeta.questionPlaceholder" />
              <div v-if="workMode === 'draft' || workMode === 'action' || workMode === 'bg'">
                <NInput v-model:value="draftQuestionIdsText" size="small" :placeholder="workMode === 'bg' ? '待精讲本人题目 ID（必填，逗号分隔，如 283, 291）' : '关联本人题目 ID（保存笔记必填，逗号分隔，如 283, 291）'" />
                <div style="display:flex;flex-wrap:wrap;gap:6px;margin-top:6px">
                  <NTag v-for="id in draftQuestionIds" :key="id" size="tiny" closable type="success" :bordered="false" @close="removeQuestionChip(id)">
                    题目 #{{ id }}
                  </NTag>
                  <span v-if="!draftQuestionIds.length" class="muted-sm">尚未关联题目 · 题目 ID 只取页面上下文，不采信模型生成的 ID</span>
                </div>
              </div>
              <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px">
                <span class="muted-sm">{{ modeMeta.footerHint }}</span>
                <NButton type="primary" size="small" :loading="runBusy" :disabled="runRunning" @click="startCopilotRun">{{ modeMeta.submit }}</NButton>
              </div>
            </NSpace>
          </div>

          <template v-if="activeRun">
            <!-- 进度与计划卡 -->
            <div class="dc-card paper-card">
              <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:8px">
                <strong>运行 #{{ activeRun.runId }} · 计划进度</strong>
                <NTag size="tiny" :type="stateTagType(activeRun.state)" :bordered="false">{{ activeRun.state }}</NTag>
              </div>
              <NProgress type="line" :percentage="activeRun.progress || 0" :height="6" style="margin-bottom:10px" />
              <div class="dc-steps">
                <div v-for="s in activeRun.steps" :key="s.key" class="dc-step">
                  <span class="dc-step-name">{{ stepLabel(s.key) }}</span>
                  <NTag size="tiny" :type="stateTagType(s.state)" :bordered="false">{{ s.state }}</NTag>
                  <span v-if="s.error" class="dc-err">{{ s.error }}</span>
                </div>
              </div>
              <div v-if="activeRun.error" style="margin-top:8px">
                <NAlert :type="activeRun.partial ? 'warning' : 'error'" :bordered="false">{{ activeRun.error }}</NAlert>
              </div>
              <div style="display:flex;gap:8px;flex-wrap:wrap;margin-top:10px;align-items:center">
                <NButton v-if="activeRun.state === 'RUNNING' || activeRun.state === 'DRAFT' || activeRun.state === 'PLANNING'" size="tiny" secondary @click="loadRun(activeRun.runId)">刷新状态</NButton>
                <NButton v-if="!isRunTerminal(activeRun.state)" size="tiny" type="error" quaternary :loading="runBusy" @click="cancelDraftRun">取消运行</NButton>
                <template v-if="activeRun.state === 'FAILED' || activeRun.state === 'PARTIAL'">
                  <NButton size="tiny" type="primary" secondary :loading="runBusy" @click="retryDraftRun">重试（不重跑已成功步骤）</NButton>
                  <label v-if="activeRun.error && activeRun.error.includes('OUTCOME_UNKNOWN')" class="kb-toggle">
                    <input v-model="allowUnknownRetry" type="checkbox" /> 已知晓上次模型结果未知，仍允许重试
                  </label>
                </template>
              </div>
            </div>

            <!-- 引用卡（点击重新鉴权） -->
            <div v-if="evidenceOut.knowledgeStatus" class="dc-card paper-card">
              <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:6px">
                <strong>检索依据</strong>
                <NTag size="tiny" :type="evidenceOut.degraded ? 'warning' : 'success'" :bordered="false">
                  {{ evidenceOut.knowledgeStatus }}{{ evidenceOut.degraded ? ' · 非完整混合检索' : '' }}
                </NTag>
              </div>
              <p v-if="!evidenceOut.hasEvidence" class="muted-sm" style="margin:4px 0 8px">
                未检索到完整依据（{{ evidenceOut.knowledgeStatus }}）；{{ activeRun.kind === 'copilot_evidence' ? '未找到可用命中片段。' : '草稿不会声称引用了知识库内容。' }}
              </p>
              <div class="ai-cites">
                <button v-for="c in evidenceOut.citations || []" :key="c.no" class="ai-cite" :title="c.snippet" @click="openRunCitation(c)">
                  <span class="ai-cite-no">{{ c.no }}</span>{{ citeLabel(c) }}
                </button>
              </div>
            </div>

            <!-- 只解释结果卡 -->
            <div v-if="explainOut.answerMd" class="dc-card paper-card">
              <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:6px">
                <strong>解释结果</strong>
                <NTag v-if="explainOut.model" size="tiny" :bordered="false">模型 {{ explainOut.model }}</NTag>
              </div>
              <MarkdownView :text="explainOut.answerMd" />
              <p class="muted-sm" style="margin:8px 0 0">只解释模式不检索知识库、不写入任何数据；需要引用可切换到「检索依据」。</p>
            </div>

            <!-- 草稿预览 -->
            <div v-if="draftOut.contentMd" class="dc-card paper-card">
              <strong>笔记草稿预览</strong>
              <div style="margin-top:8px;border:1px solid var(--border-soft);border-radius:8px;padding:10px 12px">
                <div style="font-weight:600;margin-bottom:6px">{{ draftOut.title }}</div>
                <MarkdownView :text="draftOut.contentMd" />
              </div>
            </div>

            <!-- 执行操作：模型只做操作规划，尚未执行 -->
            <div v-if="activeRun.kind === 'copilot_action' && planOut.capabilityKey" class="dc-card paper-card">
              <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:6px">
                <strong>操作规划（仅规划，尚未执行）</strong>
                <NTag size="tiny" :bordered="false">{{ planOut.capabilityKey }}</NTag>
              </div>
              <p style="margin:4px 0 0;font-size:13px">{{ planOut.summary }}</p>
              <p class="muted-sm" style="margin:6px 0 0">
                能力：{{ planOut.capabilityTitle || planOut.capabilityKey }}；需要确认的操作会在下方确认卡暂停，确认前不落库。
              </p>
            </div>

            <!-- 发起后台任务：任务预览（尚未入队） -->
            <div v-if="activeRun.kind === 'copilot_background_task' && prepOut.count" class="dc-card paper-card">
              <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:6px">
                <strong>将发起的后台任务</strong>
                <NTag size="tiny" :bordered="false">{{ prepOut.taskType === 'batch' ? '批量 AI 精讲' : '单题 AI 精讲' }}</NTag>
              </div>
              <p style="margin:4px 0 0;font-size:13px">题目：{{ (prepOut.questionIds || []).join(', ') }}（共 {{ prepOut.count }} 题）</p>
              <p v-if="prepOut.feedback" class="muted-sm" style="margin:6px 0 0">任务要求：{{ prepOut.feedback }}</p>
            </div>

            <!-- 统一确认卡（按能力动态展示：保存笔记 / 发起后台任务等 L2 操作） -->
            <div v-if="activeRun.state === 'WAITING_CONFIRM' && waitConfirmStep" class="dc-card paper-card dc-confirm">
              <div style="display:flex;justify-content:space-between;align-items:center;gap:8px">
                <strong>{{ confirmTitle }}</strong>
                <NTag size="tiny" type="warning" :bordered="false">L2 风险</NTag>
              </div>
              <p style="margin:8px 0 4px;font-size:13px">
                {{ waitConfirmStep.output?.preview?.summary || (waitConfirmKey === 'tutor.start' ? '将发起 AI 精讲后台任务' : '将执行该操作') }}
              </p>
              <p class="muted-sm" style="margin:0 0 10px">
                {{ waitConfirmKey === 'tutor.start'
                  ? `待处理题目：${confirmQuestionIdsText || '—'}（确认后进入后台任务中心，可随时取消）`
                  : `关联题目：${confirmQuestionIdsText || '—'}（仅取页面上下文）` }}
              </p>
              <NSpace size="small">
                <NButton type="primary" size="small" :loading="runBusy" @click="confirmDraftRun">{{ confirmButtonLabel }}</NButton>
                <NButton size="small" quaternary :loading="runBusy" @click="cancelDraftRun">取消</NButton>
              </NSpace>
            </div>

            <!-- 结果卡 -->
            <div v-if="activeRun.resultRef && (activeRun.state === 'SUCCESS' || activeRun.state === 'PARTIAL')" class="dc-card paper-card">
              <div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap">
                <div>
                  <strong>{{ activeRun.state === 'PARTIAL' ? '部分完成（存在未撤销影响）' : resultCardTitle }}</strong>
                  <span class="muted-sm" style="margin-left:8px">结果引用 {{ activeRun.resultRef }}</span>
                </div>
                <NSpace size="small">
                  <NButton v-if="workMode === 'bg'" size="small" secondary @click="appStore.refreshBackgroundTasks()">刷新任务中心</NButton>
                  <NButton v-if="resultAction" size="small" type="primary" @click="resultAction.run()">{{ resultAction.label }}</NButton>
                </NSpace>
              </div>
            </div>
            <div v-else-if="activeRun.state === 'CANCELLED'" class="muted-sm" style="font-size:12px">
              本次运行已取消（内部审计保留，不进入「最近完成」）。
            </div>
          </template>
        </div>
        <div v-show="workMode === 'chat'" ref="scrollRef" class="msg-scroll">
          <NSpin :show="loadingMsg">
            <div v-if="messages.length" class="msg-flow">
              <div v-for="m in messages" :key="m.id" class="msg-row" :class="m.role">
                <div class="msg-bubble" :class="m.role">
                  <div class="msg-role">{{ m.role === 'user' ? '我' : '书斋 AI' }}</div>
                  <MarkdownView v-if="m.role !== 'user'" :text="m.content" />
                  <div v-else style="white-space:pre-wrap; line-height:1.65">{{ m.content }}</div>
                  <div v-if="m.role !== 'user' && metaOf(m).actions.length" class="ai-actions">
                    <div v-for="(a, ai) in metaOf(m).actions" :key="ai" class="ai-action">
                      <span class="ai-action-name">{{ a.title || a.key }}</span>
                      <NTag size="tiny" :bordered="false" :type="a.ok === false ? 'error' : a.needConfirm ? 'warning' : 'success'">
                        {{ a.ok === false ? '失败' : a.needConfirm ? '待确认' : '已执行' }}
                      </NTag>
                      <span v-if="a.preview?.summary" class="ai-action-sum">{{ a.preview.summary }}</span>
                      <span v-else-if="a.error" class="ai-action-sum">{{ a.error }}</span>
                      <NButton v-if="a.needConfirm" size="tiny" type="primary" @click="confirmAction(a)">确认执行</NButton>
                      <NButton v-if="a.undoBatchCode" size="tiny" text type="error" @click="undoAction(a.undoBatchCode)">撤销</NButton>
                      <NButton v-if="a.result?.revert && !a.reverted" size="tiny" secondary @click="runRevert(a)">{{ a.result.revert.label || '恢复' }}</NButton>
                    </div>
                  </div>
                  <div v-if="m.role !== 'user' && metaOf(m).citations.length" class="ai-cites">
                    <button v-for="c in metaOf(m).citations" :key="c.no" class="ai-cite" @click="openCitation(c)">
                      <span class="ai-cite-no">{{ c.no }}</span>{{ citeLabel(c) }}
                    </button>
                  </div>
                </div>
              </div>
            </div>
            <div v-else class="draft-welcome">
              <template v-if="activeId">
                <AppEmpty description="开始你的提问（AI 可读取系统真实页面与菜单清单）" />
              </template>
              <AppEmpty v-else description="新会话草稿 · 发送第一条消息后自动创建会话并生成标题">
                <template #extra>
                  <span class="muted-sm">支持选择上方上下文视图或输入 q:题目ID 绑定题目</span>
                </template>
              </AppEmpty>
            </div>
          </NSpin>
        </div>

        <div v-show="workMode === 'chat'" class="input-bar">
          <NInput
            v-model:value="input"
            type="textarea"
            :rows="3"
            placeholder="输入问题…（Enter 发送，Shift+Enter 换行）"
            :disabled="streaming"
            @keydown.enter.exact.prevent="send"
          />
          <div style="display:flex; justify-content:space-between; align-items:center; margin-top:8px">
            <span class="muted-sm">消息发送后立即显示并落库；AI 流式回复实时渲染 Markdown 与公式，可随时停止生成</span>
            <NSpace size="small">
              <NButton v-if="streaming" type="error" secondary @click="stopGenerating">■ 停止生成</NButton>
              <NButton v-else type="primary" :disabled="!input.trim()" @click="send">
                <template #icon><AppIcon name="Send" :size="14" /></template>发送
              </NButton>
            </NSpace>
          </div>
        </div>
      </section>
    </div>

    <NModal v-model:show="renameModalShow" preset="card" title="重命名会话" style="width:400px" :bordered="false">
      <NInput v-model:value="promptFreeTitle" placeholder="会话名称" @keyup.enter="renameSession(renameTarget)" />
      <template #footer>
        <NSpace justify="end">
          <NButton @click="renameModalShow = false">取消</NButton>
          <NButton type="primary" @click="renameSession(renameTarget)">保存</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.chat-page { height: calc(100vh - 58px); display: flex; flex-direction: column; padding-bottom: 20px; }
.chat-layout { flex: 1; min-height: 0; display: grid; grid-template-columns: 250px 1fr; overflow: hidden; }
.session-col { border-right: 1px solid var(--border-soft); display: flex; flex-direction: column; min-height: 0; background: var(--paper-bg-soft); }
.session-top { padding: 14px; border-bottom: 1px solid var(--border-soft); display: flex; justify-content: space-between; align-items: center; gap: 6px; }
.session-list { flex: 1; overflow-y: auto; padding: 8px; }
.session-item { display: flex; align-items: center; justify-content: space-between; padding: 9px 10px; border-radius: 8px; cursor: pointer; gap: 6px; }
.session-item:hover { background: var(--paper-card); }
.session-item.active { background: var(--brand-soft); border: 1px solid var(--brand-border); }
.session-title { font-size: 12.5px; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; flex: 1; }
.s-btn { border: none; background: transparent; cursor: pointer; color: var(--ink-muted); font-size: 13px; padding: 0 3px; }
.s-btn.del:hover { color: var(--accent); }
.chat-col { display: flex; flex-direction: column; min-height: 0; }
.chat-context-bar { display: flex; align-items: center; gap: 10px; padding: 10px 20px; border-bottom: 1px solid var(--border-soft); background: var(--paper-card); }
.kb-toggle { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; color: var(--ink-muted); white-space: nowrap; cursor: pointer; user-select: none; }
.msg-scroll { flex: 1; overflow-y: auto; padding: 20px 24px; }
.draft-welcome { padding: 40px 0; }
.msg-flow { display: flex; flex-direction: column; gap: 16px; }
.msg-row { display: flex; }
.msg-row.user { justify-content: flex-end; }
.msg-bubble { max-width: 84%; padding: 12px 16px; border-radius: 12px; }
.msg-bubble.assistant { background: var(--paper-bg-soft); border: 1px solid var(--border-soft); }
.msg-bubble.user { background: var(--brand); color: var(--on-brand); }
.msg-bubble.user .msg-role { color: var(--on-brand); opacity: .78; }
.msg-role { font-size: 11px; color: var(--brand); font-weight: 600; margin-bottom: 6px; }
.ai-actions { margin-top: 10px; display: flex; flex-direction: column; gap: 6px; }
.ai-action {
  display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
  padding: 7px 10px; border-radius: var(--radius-sm);
  background: var(--paper-card); border: 1px solid var(--border-soft);
}
.ai-action-name { font-size: 12.5px; color: var(--ink-primary); font-weight: 500; }
.ai-action-sum { font-size: 11.5px; color: var(--ink-muted); }
.ai-cites { margin-top: 10px; display: flex; flex-wrap: wrap; gap: 6px; }
.ai-cite {
  display: inline-flex; align-items: center; gap: 5px; cursor: pointer;
  border: 1px solid var(--brand-border); background: var(--brand-soft);
  color: var(--brand); font-size: 11.5px; padding: 3px 9px; border-radius: var(--radius-pill);
  transition: transform var(--dur-fast) var(--ease-out);
}
.ai-cite:hover { transform: translateY(-1px); }
.ai-cite-no { font-family: var(--font-serif); font-size: 11px; opacity: .85; }
.input-bar { border-top: 1px solid var(--border-soft); padding: 14px 20px; }
.draft-copilot { flex: 1; overflow-y: auto; padding: 16px 20px; display: flex; flex-direction: column; gap: 12px; background: var(--paper-bg-soft); }
.dc-form, .dc-card { padding: 14px 16px; }
.dc-steps { display: flex; flex-direction: column; gap: 6px; }
.dc-step { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12.5px; }
.dc-step-name { font-weight: 500; color: var(--ink-primary); }
.dc-err { color: var(--accent); font-size: 12px; }
.dc-confirm { border-color: var(--brand-border); background: var(--brand-soft); }
@media (max-width: 900px) { .chat-layout { grid-template-columns: 1fr; } .session-col { display: none; } }
</style>
