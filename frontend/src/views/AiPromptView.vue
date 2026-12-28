<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSpin, NResult, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { aiApi } from '@/api'
import { useDanger } from '@/composables/useDanger'
import { useAuthStore } from '@/stores/auth'

const message = useMessage()
const { plainConfirm } = useDanger()
const router = useRouter()
const auth = useAuthStore()

// 与后端 @PreAuthorize("hasAuthority('system:admin')") 精确对齐（不受前端 isAdmin 角色放宽影响）
const canManage = computed(() => (auth.user?.permissions || []).includes('system:admin'))

// 各系统提示词槽位的业务消费方说明（仅作界面中文标注，key 保持后端原值）
const SLOT_LABELS: Record<string, string> = {
  grade_subjective: '主观题判卷',
  grade_english: '英语主观题档次判分',
  drill_vision: '复现看图判题',
  chat: 'AI 工作台对话',
}
function slotKeyOf(p: any) { return p.slotKey || p.slot_key || p.code || '' }
function slotTitle(p: any) { return SLOT_LABELS[slotKeyOf(p)] || p.title || slotKeyOf(p) }
function isActiveVersion(p: any, v: any) { return Number(p.current_version_id || p.currentVersionId) === Number(v.id) }
function fmtT(s: any) { return s ? String(s).replace('T', ' ').slice(0, 19) : '' }

const prompts = ref<any[]>([])
const loading = ref(false)
const selectedSlot = ref('')
const showPromptModal = ref(false)
const savingPrompt = ref(false)
const promptForm = ref<any>({ slotKey: '', title: '', content: '', note: '' })

const current = computed(() => prompts.value.find((p: any) => slotKeyOf(p) === selectedSlot.value) || null)
const currentVersionNo = computed(() => {
  if (!current.value) return null
  const hit = (current.value.versions || []).find((v: any) => isActiveVersion(current.value, v))
  return hit ? (hit.version_no || hit.id) : null
})

async function loadPrompts() {
  if (!canManage.value) return
  loading.value = true
  try {
    prompts.value = await aiApi.prompts()
    if (!prompts.value.some((p: any) => slotKeyOf(p) === selectedSlot.value)) {
      selectedSlot.value = prompts.value.length ? slotKeyOf(prompts.value[0]) : ''
    }
  } catch { prompts.value = [] } finally { loading.value = false }
}

function editPrompt(p: any) {
  promptForm.value = {
    slotKey: slotKeyOf(p),
    title: p.title || '',
    content: p.content || p.currentContent || '',
    note: '基于当前版本微调后另存新版本',
  }
  showPromptModal.value = true
}

async function savePrompt() {
  if (!String(promptForm.value.content || '').trim()) { message.warning('提示词正文不能为空'); return }
  savingPrompt.value = true
  try {
    await aiApi.savePrompt(promptForm.value)
    message.success('已保存并启用为新提示词版本')
    showPromptModal.value = false
    await loadPrompts()
  } catch { /* 错误提示已由 api client 统一弹出 */ } finally { savingPrompt.value = false }
}

function confirmActivate(p: any, v: any) {
  if (isActiveVersion(p, v)) return
  plainConfirm('切换提示词生效版本？', `确定将「${slotTitle(p)}」切换为 v${v.version_no || v.id} 吗？保存后全站对应 AI 功能立即使用该版本提示词。`, async () => {
    await aiApi.activatePromptVersion(v.id)
    message.success('已切换该提示词版本')
    await loadPrompts()
  }, '确认切换')
}

onMounted(() => { if (canManage.value) loadPrompts() })
</script>

<template>
  <div class="page-wrap">
    <div v-if="!canManage" style="margin:40px auto; max-width:640px">
      <NResult status="403" title="暂无访问权限" description="提示词治理属于系统级配置，仅对拥有 system:admin 权限的账号开放。">
        <template #footer>
          <NButton type="primary" @click="router.push('/ai/studio')">返回 AI 工坊</NButton>
        </template>
      </NResult>
    </div>

    <template v-else>
      <div class="page-head">
        <div>
          <h1 class="page-title">提示词治理</h1>
          <div class="page-subtitle">全站系统级提示词槽位与版本 · 保存或切换后立即作用于全站对应 AI 功能</div>
        </div>
        <NButton secondary size="small" @click="router.push('/ai/studio')">去 AI 工坊配置模型密钥</NButton>
      </div>

      <NSpin :show="loading">
        <div class="prompt-layout">
          <div class="slot-list">
            <div
              v-for="p in prompts"
              :key="slotKeyOf(p)"
              class="paper-card slot-item"
              :class="{ on: selectedSlot === slotKeyOf(p) }"
              @click="selectedSlot = slotKeyOf(p)"
            >
              <strong style="font-size:14px">{{ slotTitle(p) }}</strong>
              <div style="margin-top:6px">
                <NTag size="tiny" type="info" :bordered="false">{{ slotKeyOf(p) }}</NTag>
              </div>
            </div>
            <AppEmpty v-if="!prompts.length" description="暂无系统提示词槽位" size="small" />
          </div>

          <NCard v-if="current" class="paper-card" :bordered="false">
            <div style="display:flex; justify-content:space-between; align-items:center; gap:10px; flex-wrap:wrap; margin-bottom:12px">
              <div>
                <strong style="font-size:16px">{{ slotTitle(current) }}</strong>
                <NTag v-if="currentVersionNo" size="tiny" type="success" :bordered="false" style="margin-left:8px">生效中 v{{ currentVersionNo }}</NTag>
              </div>
              <NButton size="small" type="primary" @click="editPrompt(current)">编辑并另存新版本</NButton>
            </div>

            <div class="muted-sm" style="margin-bottom:6px">当前生效正文</div>
            <pre class="prompt-pre prompt-pre-full">{{ current.content || '' }}</pre>

            <div style="margin:16px 0 8px; font-weight:600; font-size:13.5px">历史版本（点击切换立即生效）</div>
            <div v-if="current.versions?.length" style="display:flex; flex-direction:column; gap:6px">
              <div v-for="v in current.versions" :key="v.id" class="ver-row">
                <div style="flex:1; min-width:0">
                  <NSpace size="small" align="center">
                    <strong>v{{ v.version_no || v.id }}</strong>
                    <NTag v-if="isActiveVersion(current, v)" size="tiny" type="success" :bordered="false">生效中</NTag>
                    <span v-if="v.note" class="muted-sm" style="word-break:break-all">{{ v.note }}</span>
                  </NSpace>
                </div>
                <span class="muted-sm" style="flex-shrink:0">{{ fmtT(v.created_at) }}</span>
                <NButton v-if="!isActiveVersion(current, v)" size="tiny" quaternary type="primary" @click="confirmActivate(current, v)">激活此版本</NButton>
              </div>
            </div>
          </NCard>
        </div>
      </NSpin>

      <!-- 提示词弹窗 -->
      <NModal v-model:show="showPromptModal" preset="card" title="编辑提示词（另存新版本并启用）" style="width:min(760px,92vw)" :bordered="false">
        <NForm label-placement="top">
          <NFormItem label="槽位 Key"><NInput v-model:value="promptForm.slotKey" disabled /></NFormItem>
          <NFormItem label="版本说明 Note"><NInput v-model:value="promptForm.note" /></NFormItem>
          <NFormItem label="提示词正文"><NInput v-model:value="promptForm.content" type="textarea" :rows="12" style="font-family:monospace" /></NFormItem>
        </NForm>
        <template #footer>
          <NSpace justify="end">
            <NButton @click="showPromptModal = false">取消</NButton>
            <NButton type="primary" :loading="savingPrompt" @click="savePrompt">保存新版本</NButton>
          </NSpace>
        </template>
      </NModal>
    </template>
  </div>
</template>

<style scoped>
.prompt-layout { display: grid; grid-template-columns: 270px 1fr; gap: 14px; align-items: start; }
.slot-list { display: flex; flex-direction: column; gap: 8px; }
.slot-item { padding: 12px 14px; cursor: pointer; }
.slot-item.on { border-color: var(--brand); }
.prompt-pre { white-space: pre-wrap; word-break: break-word; font-size: 12.5px; line-height: 1.65; background: var(--paper-bg-soft); padding: 12px 14px; border-radius: 8px; margin: 0; color: var(--ink-secondary); }
.prompt-pre-full { max-height: 40vh; overflow-y: auto; }
.ver-row { display: flex; justify-content: space-between; align-items: center; gap: 10px; padding: 8px 10px; border: 1px solid var(--border-soft); border-radius: 8px; font-size: 12.5px; }
@media (max-width: 860px) { .prompt-layout { grid-template-columns: 1fr; } }
</style>
