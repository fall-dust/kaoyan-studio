<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { NButton, NInput, NSpace, NSpin, NEmpty, NModal, NList, NListItem, useMessage } from 'naive-ui'
import { aiApi } from '@/api'
import MarkdownView from '@/components/MarkdownView.vue'
import AppIcon from '@/components/AppIcon.vue'
import { useDanger } from '@/composables/useDanger'

const message = useMessage()
const { plainConfirm } = useDanger()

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

onMounted(loadSessions)
onUnmounted(() => { if (evtSource) evtSource.close() })

async function loadSessions(selectFirst = true) {
  loadingList.value = true
  try {
    sessions.value = await aiApi.sessions()
    if (selectFirst && !activeId.value && sessions.value.length) {
      await selectSession(sessions.value[0].id)
    }
  } finally { loadingList.value = false }
}

async function newSession() {
  const s: any = await aiApi.createSession('新会话')
  await loadSessions(false)
  if (s?.id) await selectSession(s.id)
}

async function selectSession(id: number) {
  if (streaming.value) { message.warning('请等待当前回复完成后再切换会话'); return }
  activeId.value = id
  loadingMsg.value = true
  try {
    messages.value = await aiApi.messages(id)
    scrollBottom()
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
  if (!activeId.value) await newSession()
  const sid = activeId.value
  if (!sid) return
  input.value = ''
  // 铁律：用户消息立即显示，不等模型回复，同时先落库
  const tempItem = { id: 'tmp-' + Date.now(), role: 'user', content: text, createdAt: new Date().toISOString() }
  messages.value.push(tempItem)
  scrollBottom()
  try {
    const saved: any = await aiApi.sendMessage(sid, text)
    if (saved?.userMessageId) tempItem.id = saved.userMessageId
  } catch {
    // 落库失败保留提示
    return
  }
  // 启动 SSE 流式接收助手回复
  streaming.value = true
  streamText.value = ''
  messages.value.push({ id: 'ai-stream', role: 'assistant', content: '' })
  scrollBottom()

  evtSource = new EventSource(`/api/ai/chat/stream?sessionId=${sid}`)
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
  evtSource.addEventListener('done', () => {
    const last = messages.value[messages.value.length - 1]
    if (last && last.id === 'ai-stream') { last.id = 'done-' + Date.now(); last.content = streamText.value }
    streaming.value = false
    evtSource?.close()
    evtSource = null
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
          <NEmpty v-if="!sessions.length && !loadingList" description="暂无会话" size="small" style="padding:24px 0" />
        </div>
      </aside>

      <!-- 对话区 -->
      <section class="chat-col">
        <div ref="scrollRef" class="msg-scroll">
          <NSpin :show="loadingMsg">
            <div v-if="messages.length" class="msg-flow">
              <div v-for="m in messages" :key="m.id" class="msg-row" :class="m.role">
                <div class="msg-bubble" :class="m.role">
                  <div class="msg-role">{{ m.role === 'user' ? '我' : '书斋 AI' }}</div>
                  <MarkdownView v-if="m.role !== 'user'" :text="m.content" />
                  <div v-else style="white-space:pre-wrap; line-height:1.65">{{ m.content }}</div>
                </div>
              </div>
            </div>
            <NEmpty v-else description="开始你的提问（AI 可读取系统真实页面与菜单清单）" style="padding:48px 0" />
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
            <span class="muted-sm">消息发送后立即显示并落库；AI 流式回复实时渲染 Markdown 与公式</span>
            <NButton type="primary" :loading="streaming" :disabled="!input.trim()" @click="send">
              <template #icon><AppIcon name="Send" :size="14" /></template>{{ streaming ? '生成中…' : '发送' }}
            </NButton>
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
.msg-scroll { flex: 1; overflow-y: auto; padding: 20px 24px; }
.msg-flow { display: flex; flex-direction: column; gap: 16px; }
.msg-row { display: flex; }
.msg-row.user { justify-content: flex-end; }
.msg-bubble { max-width: 84%; padding: 12px 16px; border-radius: 12px; }
.msg-bubble.assistant { background: var(--paper-bg-soft); border: 1px solid var(--border-soft); }
.msg-bubble.user { background: var(--brand); color: #fff; }
.msg-bubble.user .msg-role { color: rgba(255,255,255,0.8); }
.msg-role { font-size: 11px; color: var(--brand); font-weight: 600; margin-bottom: 6px; }
.input-bar { border-top: 1px solid var(--border-soft); padding: 14px 20px; }
@media (max-width: 900px) { .chat-layout { grid-template-columns: 1fr; } .session-col { display: none; } }
</style>
