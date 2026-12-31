<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NInput, NSwitch, NTag, useMessage } from 'naive-ui'
import { Bot, Send, X, Sparkles } from '@lucide/vue'
import { aiApi, aiActionApi, undoApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import MarkdownView from '@/components/MarkdownView.vue'

/**
 * 全局 AI 助手：任意页面 Ctrl/⌘+K 唤起，带当前页面上下文与本人权限；
 * 知识引用、AI 操作回执（含 L2 确认与撤销）与「AI 对话」页同源同规则。
 */
const route = useRoute()
const router = useRouter()
const message = useMessage()
const auth = useAuthStore()

const open = ref(false)
const sessionId = ref<number | null>(null)
const messages = ref<any[]>([])
const draft = ref('')
const streaming = ref(false)
const streamText = ref('')
const pendingActions = ref<any[]>([])
const listRef = ref<HTMLElement | null>(null)
const inputRef = ref<any>(null)
let evtSource: EventSource | null = null
/** 与 AI 对话页共用同一开关，关闭后不注入知识库引用 */
const useKnowledge = ref(localStorage.getItem('ks.ai.useKnowledge') !== '0')
function persistUseKnowledge(v: boolean) {
  useKnowledge.value = v
  localStorage.setItem('ks.ai.useKnowledge', v ? '1' : '0')
}

const canUseAi = computed(() => (auth.user?.permissions || []).includes('ai:use'))
const pageTitle = computed(() => (route.meta?.title as string) || '')

// ---- 快捷指令：本地可配置（一行一条，格式「标签|提问内容」） ----
const QUICK_KEY = 'ks.globalAssistant.quicks'
const DEFAULT_QUICK = [
  '最近学习情况|帮我统计一下我最近的学习情况',
  '检索知识库|在知识库里检索一下「进程调度」',
  '我有哪些菜单|我当前有哪些菜单？',
].join('\n')
const quickRaw = ref(DEFAULT_QUICK)
const quickDraft = ref('')
const editingQuick = ref(false)
const quicks = computed(() =>
  quickRaw.value
    .split('\n')
    .map(line => line.trim())
    .filter(Boolean)
    .map(line => {
      const idx = line.indexOf('|')
      return idx < 0 ? { label: line.slice(0, 10), text: line } : { label: line.slice(0, idx), text: line.slice(idx + 1) }
    })
    .filter(q => q.text.trim())
    .slice(0, 6),
)

function loadQuicks() {
  const saved = localStorage.getItem(QUICK_KEY)
  quickRaw.value = saved && saved.trim() ? saved : DEFAULT_QUICK
}

function startEditQuick() {
  quickDraft.value = quickRaw.value
  editingQuick.value = true
}

function saveQuicks() {
  quickRaw.value = quickDraft.value.trim() || DEFAULT_QUICK
  localStorage.setItem(QUICK_KEY, quickRaw.value)
  editingQuick.value = false
  message.success('快捷指令已保存到本机')
}

function resetQuicks() {
  quickDraft.value = DEFAULT_QUICK
}

function askQuick(text: string) {
  draft.value = text
  send()
}

function toggle() {
  if (!canUseAi.value) {
    message.warning('当前账号没有 AI 使用权限')
    return
  }
  open.value = !open.value
  if (open.value) {
    nextTick(() => inputRef.value?.focus?.())
    scrollToBottom()
  }
}

function onKey(ev: KeyboardEvent) {
  if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === 'k') {
    ev.preventDefault()
    toggle()
  } else if (ev.key === 'Escape' && open.value) {
    open.value = false
  }
}

function scrollToBottom() {
  nextTick(() => {
    if (listRef.value) listRef.value.scrollTop = listRef.value.scrollHeight
  })
}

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

async function ensureSession(): Promise<number> {
  if (sessionId.value) return sessionId.value
  const res: any = await aiApi.createSession('快速助手', String(route.name || ''))
  sessionId.value = res?.id ?? res
  return sessionId.value as number
}

async function send() {
  const content = draft.value.trim()
  if (!content || streaming.value) return
  draft.value = ''
  streaming.value = true
  streamText.value = ''
  pendingActions.value = []
  messages.value.push({ id: 'u-' + Date.now(), role: 'user', content })
  messages.value.push({ id: 'a-stream', role: 'assistant', content: '' })
  scrollToBottom()

  let sid = 0
  try {
    sid = await ensureSession()
    await aiApi.sendMessage(sid, content)
  } catch (e: any) {
    streaming.value = false
    message.error(e?.message || '发送失败')
    return
  }

  if (evtSource) evtSource.close()
  evtSource = new EventSource(`/api/ai/chat/stream?sessionId=${sid}&useKnowledge=${useKnowledge.value ? 'true' : 'false'}`)
  evtSource.addEventListener('delta', (ev: MessageEvent) => {
    try {
      const d = JSON.parse(ev.data)
      streamText.value += d.text || ''
      const last = messages.value[messages.value.length - 1]
      if (last && last.id === 'a-stream') last.content = streamText.value
      scrollToBottom()
    } catch { /* 忽略单帧解析失败 */ }
  })
  evtSource.addEventListener('actions', (ev: MessageEvent) => {
    try { pendingActions.value = JSON.parse(ev.data)?.actions || [] } catch { /* 忽略 */ }
  })
  evtSource.addEventListener('done', (ev: MessageEvent) => {
    let content = streamText.value
    let citations: any[] = []
    let actions = pendingActions.value
    try {
      const d = JSON.parse(ev.data)
      if (d.content) content = d.content
      citations = d.citations || []
      if (Array.isArray(d.actions) && d.actions.length) actions = d.actions
    } catch { /* 兼容无 body 的 done */ }
    const last = messages.value[messages.value.length - 1]
    if (last && last.id === 'a-stream') {
      last.id = 'a-done-' + Date.now()
      last.content = content
      last.citations = citations
      last.actions = actions
    }
    finishStream()
  })
  evtSource.addEventListener('error', () => finishStream())
}

function finishStream() {
  streaming.value = false
  pendingActions.value = []
  if (evtSource) { evtSource.close(); evtSource = null }
  scrollToBottom()
}

async function stop() {
  const sid = sessionId.value
  if (!sid) return
  try { await aiApi.stopChat(sid) } catch { /* 忽略 */ }
  finishStream()
}

async function confirmAction(action: any) {
  try {
    const res: any = await aiActionApi.execute(action.key, action.args || {}, true, sessionId.value || undefined)
    action.needConfirm = false
    action.ok = !!res?.ok
    action.undoBatchCode = res?.undoBatchCode || null
    if (!res?.ok) message.error(res?.error || '执行失败')
    else message.success(`${action.title || action.key} 已执行`)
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

/** 补偿动作：如「撤回共享包」后用「重新上架」恢复（对外可见性变更不适合快照回滚） */
async function runRevert(action: any) {
  const revert = action?.result?.revert
  if (!revert?.key) return
  try {
    const res: any = await aiActionApi.execute(revert.key, revert.args || {}, true, sessionId.value || undefined)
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

function openCitation(c: any) {
  if (c.refType === 'QUESTION' && c.refId) router.push({ path: '/bank-admin', query: { qid: c.refId } })
  else if (c.refType === 'NOTE') router.push('/notes')
  else if (c.docId) router.push(`/kb/docs/${c.docId}`)
  open.value = false
}

function resetChat() {
  finishStream()
  sessionId.value = null
  messages.value = []
  draft.value = ''
}

onMounted(() => {
  loadQuicks()
  window.addEventListener('keydown', onKey)
})
onUnmounted(() => {
  window.removeEventListener('keydown', onKey)
  if (evtSource) evtSource.close()
})
</script>

<template>
  <div v-if="canUseAi">
    <button class="ga-fab" :class="{ on: open }" title="AI 助手（Ctrl+K）" @click="toggle">
      <Bot v-if="!open" :size="20" />
      <X v-else :size="20" />
    </button>

    <transition name="ga-pop">
      <section v-if="open" class="ga-panel">
        <header class="ga-head">
          <div class="ga-title">
            <Sparkles :size="15" />
            <span>书斋 AI 助手</span>
            <NTag v-if="pageTitle" size="tiny" :bordered="false">{{ pageTitle }}</NTag>
          </div>
          <div class="ga-head-ops">
            <label class="ga-kb-toggle" title="关闭后不检索知识库、不带引用">
              <NSwitch size="small" :value="useKnowledge" @update:value="persistUseKnowledge" />
              <span>知识库</span>
            </label>
            <NButton text size="tiny" @click="resetChat">新对话</NButton>
            <NButton text size="tiny" @click="router.push('/ai/chat'); open = false">完整页</NButton>
          </div>
        </header>

        <div ref="listRef" class="ga-list">
          <div v-if="!messages.length" class="ga-empty">
            <p class="ga-empty-title">可以问我任何关于书斋的事</p>
            <p class="ga-empty-hint">查题、检索知识库、看学习画像，甚至让我新建笔记、调整菜单顺序——权限和你本人完全一致。</p>
            <div class="ga-chips">
              <button v-for="q in quicks" :key="q.label" @click="askQuick(q.text)">{{ q.label }}</button>
              <button class="ga-chips-edit" @click="startEditQuick">编辑快捷指令</button>
            </div>
            <div v-if="editingQuick" class="ga-quick-edit">
              <NInput v-model:value="quickDraft" type="textarea" size="small" :autosize="{ minRows: 3, maxRows: 8 }" placeholder="一行一条，格式：标签|提问内容" />
              <div class="ga-quick-ops">
                <NButton size="tiny" text @click="resetQuicks">恢复默认</NButton>
                <NButton size="tiny" @click="editingQuick = false">取消</NButton>
                <NButton size="tiny" type="primary" @click="saveQuicks">保存</NButton>
              </div>
            </div>
          </div>

          <div v-for="m in messages" :key="m.id" class="ga-msg" :class="m.role">
            <div class="ga-bubble">
              <MarkdownView v-if="m.role === 'assistant'" :text="m.content" />
              <span v-else>{{ m.content }}</span>
            </div>
            <div v-if="m.role === 'assistant' && metaOf(m).actions.length" class="ga-actions">
              <div v-for="(a, i) in metaOf(m).actions" :key="i" class="ga-action">
                <span class="ga-action-name">{{ a.title || a.key }}</span>
                <NTag size="tiny" :bordered="false" :type="a.ok === false ? 'error' : a.needConfirm ? 'warning' : 'success'">
                  {{ a.ok === false ? '失败' : a.needConfirm ? '待确认' : '已执行' }}
                </NTag>
                <span v-if="a.preview?.summary" class="ga-action-sub">{{ a.preview.summary }}</span>
                <span v-else-if="a.error" class="ga-action-sub">{{ a.error }}</span>
                <NButton v-if="a.needConfirm" size="tiny" type="primary" @click="confirmAction(a)">确认</NButton>
                <NButton v-if="a.undoBatchCode" size="tiny" text type="error" @click="undoAction(a.undoBatchCode)">撤销</NButton>
                <NButton v-if="a.result?.revert && !a.reverted" size="tiny" secondary @click="runRevert(a)">{{ a.result.revert.label || '恢复' }}</NButton>
              </div>
            </div>
            <div v-if="m.role === 'assistant' && metaOf(m).citations.length" class="ga-cites">
              <button v-for="c in metaOf(m).citations" :key="c.no" class="ga-cite" @click="openCitation(c)">
                <b>{{ c.no }}</b>
                <span>{{ c.refType === 'QUESTION' ? '题目 ' + (c.refName || '') : c.refType === 'NOTE' ? '笔记《' + (c.refName || '') + '》' : c.refType === 'STATS' ? '学习画像' : '《' + c.docTitle + '》' }}</span>
              </button>
            </div>
          </div>
        </div>

        <footer class="ga-foot">
          <NInput
            ref="inputRef"
            v-model:value="draft"
            type="textarea"
            size="small"
            :autosize="{ minRows: 1, maxRows: 4 }"
            placeholder="输入问题，Enter 发送"
            @keydown.enter.exact.prevent="send"
          />
          <NButton v-if="streaming" size="small" secondary @click="stop">停止</NButton>
          <NButton v-else size="small" type="primary" :disabled="!draft.trim()" @click="send">
            <template #icon><Send :size="14" /></template>
          </NButton>
        </footer>
      </section>
    </transition>
  </div>
</template>

<style scoped>
.ga-fab {
  position: fixed; right: 24px; bottom: 96px; z-index: 900;
  width: 46px; height: 46px; border-radius: 50%; cursor: pointer; border: 1px solid var(--brand-border);
  background: var(--brand); color: #fff; display: flex; align-items: center; justify-content: center;
  box-shadow: var(--elev-2); transition: transform var(--dur-base) var(--ease-out), box-shadow var(--dur-base) var(--ease-out);
}
.ga-fab:hover { transform: translateY(-3px) scale(1.04); box-shadow: var(--elev-3); }
.ga-fab.on { background: var(--paper-card); color: var(--brand); }

.ga-panel {
  position: fixed; right: 24px; bottom: 152px; z-index: 900;
  width: min(420px, calc(100vw - 32px)); height: min(600px, calc(100vh - 200px));
  display: flex; flex-direction: column;
  background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: var(--radius-lg);
  box-shadow: var(--elev-3); overflow: hidden;
}
.ga-head {
  display: flex; align-items: center; justify-content: space-between; gap: 8px;
  padding: 10px 12px; border-bottom: 1px solid var(--border-soft); background: var(--paper-bg-soft);
}
.ga-title { display: flex; align-items: center; gap: 6px; font-size: 13px; font-weight: 600; color: var(--ink-primary); }
.ga-head-ops { display: flex; align-items: center; gap: 8px; }
.ga-kb-toggle { display: inline-flex; align-items: center; gap: 5px; font-size: 11px; color: var(--ink-muted); cursor: pointer; user-select: none; }

.ga-list { flex: 1; overflow-y: auto; padding: 12px; display: flex; flex-direction: column; gap: 10px; }
.ga-empty { padding: 12px 4px; }
.ga-empty-title { margin: 0 0 6px; font-family: var(--font-serif); font-size: 15px; color: var(--ink-primary); }
.ga-empty-hint { margin: 0 0 12px; font-size: 12px; color: var(--ink-muted); line-height: 1.7; }
.ga-chips { display: flex; flex-wrap: wrap; gap: 6px; }
.ga-chips button {
  border: 1px solid var(--border-soft); background: var(--paper-bg-soft); color: var(--ink-secondary);
  font-size: 11.5px; padding: 5px 10px; border-radius: var(--radius-pill); cursor: pointer;
  transition: all var(--dur-fast) var(--ease-out);
}
.ga-chips button:hover { color: var(--brand); border-color: var(--brand-border); background: var(--brand-soft); }
.ga-chips-edit { border-style: dashed !important; color: var(--ink-muted) !important; }
.ga-quick-edit { margin-top: 10px; display: flex; flex-direction: column; gap: 6px; }
.ga-quick-ops { display: flex; justify-content: flex-end; gap: 8px; }

.ga-msg { display: flex; flex-direction: column; gap: 6px; }
.ga-msg.user { align-items: flex-end; }
.ga-bubble {
  max-width: 92%; padding: 8px 11px; border-radius: var(--radius-md); font-size: 12.5px; line-height: 1.7;
  background: var(--paper-bg-soft); border: 1px solid var(--border-soft); color: var(--ink-primary);
  word-break: break-word;
}
.ga-msg.user .ga-bubble { background: var(--brand-soft); border-color: var(--brand-border); }
.ga-actions { display: flex; flex-direction: column; gap: 5px; }
.ga-action {
  display: flex; align-items: center; gap: 6px; flex-wrap: wrap;
  padding: 6px 9px; border-radius: var(--radius-sm); border: 1px solid var(--border-soft); background: var(--paper-card);
}
.ga-action-name { font-size: 12px; font-weight: 500; color: var(--ink-primary); }
.ga-action-sub { font-size: 11px; color: var(--ink-muted); }
.ga-cites { display: flex; flex-wrap: wrap; gap: 5px; }
.ga-cite {
  display: inline-flex; align-items: center; gap: 4px; cursor: pointer;
  border: 1px solid var(--brand-border); background: var(--brand-soft); color: var(--brand);
  font-size: 11px; padding: 2px 8px; border-radius: var(--radius-pill);
}
.ga-foot { display: flex; align-items: flex-end; gap: 8px; padding: 10px 12px; border-top: 1px solid var(--border-soft); }
.ga-foot :deep(.n-input) { flex: 1; }

.ga-pop-enter-active, .ga-pop-leave-active { transition: opacity var(--dur-base) var(--ease-out), transform var(--dur-base) var(--ease-out); }
.ga-pop-enter-from, .ga-pop-leave-to { opacity: 0; transform: translateY(12px) scale(.98); }
</style>
