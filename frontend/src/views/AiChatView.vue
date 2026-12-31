<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { NAlert, NButton, NInput, NSpace, NSpin, NModal, NList, NListItem, NSelect, NSwitch, NTag, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { aiApi, aiActionApi, undoApi, viewApi } from '@/api'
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
          <label class="kb-toggle" title="关闭后回答不再检索知识库，也不带引用来源">
            <NSwitch size="small" :value="useKnowledge" @update:value="persistUseKnowledge" />
            <span>知识库</span>
          </label>
        </div>
        <div ref="scrollRef" class="msg-scroll">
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

        <div class="input-bar">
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
@media (max-width: 900px) { .chat-layout { grid-template-columns: 1fr; } .session-col { display: none; } }
</style>
