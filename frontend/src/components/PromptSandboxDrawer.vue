<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { NButton, NCheckbox, NFormItem, NInput, NModal, NRadioButton, NRadioGroup, NSpace, useMessage } from 'naive-ui'

type VarRow = { name: string; label?: string; required?: boolean; sample?: string }

const props = withDefaults(defineProps<{
  show: boolean
  title: string
  slotKey: string
  objectType?: string
  variables?: VarRow[]
  baseContent?: string
  baseUserTemplate?: string
  baseVariables?: VarRow[]
  initialUseDraft?: boolean
  effectiveLabel?: string
  draftLabel?: string
  extraInstruction?: string
  runRequest: (payload: any) => Promise<any>
}>(), {
  objectType: 'RUNTIME',
  variables: () => [],
  baseContent: '',
  baseUserTemplate: '',
  initialUseDraft: false,
  effectiveLabel: '当前生效配置',
  draftLabel: '使用草稿模板',
  extraInstruction: undefined,
})

const emit = defineEmits<{ (e: 'update:show', v: boolean): void }>()
const message = useMessage()

const useDraft = ref(false)
const jsonMode = ref(false)
const running = ref(false)
const result = ref<any>(null)
const tab = ref<'output' | 'system' | 'user' | 'reasoning'>('output')
const varValues = ref<Record<string, string>>({})
const imageUrlsText = ref('')
const localContent = ref('')
const localUserTemplate = ref('')

const activeVarDefs = computed<VarRow[]>(() => {
  const raw = useDraft.value && props.baseVariables ? props.baseVariables : props.variables
  return (raw || []).filter((v: any) => v && String(v.name || '').trim())
})

function fillSamples(keepExisting: boolean) {
  const next: Record<string, string> = {}
  for (const v of activeVarDefs.value) {
    const old = varValues.value[v.name]
    const autoCtx = v.name === 'learnerContext' || v.name === 'subjectContext'
    next[v.name] = autoCtx ? '' : (keepExisting && old !== undefined && old !== '' ? old : (v.sample || ''))
  }
  varValues.value = next
}

function openInit() {
  useDraft.value = !!props.initialUseDraft
  localContent.value = props.baseContent || ''
  localUserTemplate.value = props.baseUserTemplate || ''
  result.value = null
  tab.value = 'output'
  imageUrlsText.value = ''
  fillSamples(false)
}

watch(() => props.show, (v) => {
  if (v) openInit()
})

watch(useDraft, () => {
  if (props.show) fillSamples(true)
})

function fillAllSamples() {
  fillSamples(false)
  message.success('已按变量契约填入示例值')
}

async function run() {
  if (running.value) return
  running.value = true
  result.value = null
  try {
    const payload: any = {
      slotKey: props.slotKey,
      vars: { ...varValues.value },
      jsonMode: jsonMode.value,
      imageUrls: imageUrlsText.value.split(/[\n,]/).map(s => s.trim()).filter(Boolean),
    }
    if (useDraft.value) {
      payload.useDraft = true
      payload.content = localContent.value
      payload.userTemplate = props.objectType === 'FRAGMENT' ? '' : localUserTemplate.value
      payload.variables = activeVarDefs.value.map(v => ({ name: v.name, required: v.required !== false }))
      if (props.extraInstruction !== undefined) payload.extraInstruction = props.extraInstruction
    } else {
      payload.useDraft = false
    }
    const res: any = await props.runRequest(payload)
    result.value = res
    tab.value = 'output'
    message.success(`试运行完成，耗时 ${res.elapsedMs} ms`)
  } catch {
    // 拦截器统一提示
  } finally {
    running.value = false
  }
}

async function copyText(text: string) {
  if (!text) { message.info('暂无可复制内容'); return }
  try {
    await navigator.clipboard.writeText(text)
    message.success('已复制当前展示文本')
  } catch {
    const ta = document.createElement('textarea')
    ta.value = text
    document.body.appendChild(ta)
    ta.select()
    document.execCommand('copy')
    document.body.removeChild(ta)
    message.success('已复制当前展示文本')
  }
}
</script>

<template>
  <NModal
    :show="show"
    preset="card"
    :title="`沙盒试运行 · ${title}`"
    class="psb-modal"
    style="width:min(980px,95vw)"
    :bordered="false"
    @update:show="(v: boolean) => emit('update:show', v)"
  >
    <div class="psb-box">
      <div class="psb-toolbar">
        <NRadioGroup v-model:value="useDraft" size="small" type="button">
          <NRadioButton :value="false">{{ effectiveLabel }}</NRadioButton>
          <NRadioButton :value="true">{{ draftLabel }}</NRadioButton>
        </NRadioGroup>
        <NSpace size="small" align="center" wrap>
          <NCheckbox v-model:checked="jsonMode">JSON 输出模式</NCheckbox>
          <NButton size="tiny" secondary @click="fillAllSamples">一键填示例值</NButton>
          <NButton size="tiny" type="primary" :loading="running" @click="run">运行模型测试</NButton>
        </NSpace>
      </div>
      <div class="psb-muted">
        试运行使用你在「AI 工坊」自己的私有激活密钥，仅本人可见；后端统一渲染 System 与 User（含变量、个人偏好与协议兜底），下方展示逐字原文。
      </div>

      <div v-if="useDraft" class="psb-draft-edit">
        <div class="psb-grid-2">
          <NFormItem label="草稿 System 模板（仅本次试运行，不落库）">
            <NInput v-model:value="localContent" type="textarea" :autosize="{ minRows: 4, maxRows: 10 }" class="psb-editor" />
          </NFormItem>
          <NFormItem v-if="objectType !== 'FRAGMENT'" label="草稿 User 模板（仅本次试运行，不落库）">
            <NInput v-model:value="localUserTemplate" type="textarea" :autosize="{ minRows: 4, maxRows: 10 }" class="psb-editor" />
          </NFormItem>
        </div>
      </div>

      <div class="psb-section-title">传入变量值（{{ activeVarDefs.length }} 项；learnerContext / subjectContext 留空则自动注入）</div>
      <div class="psb-vars">
        <NFormItem
          v-for="v in activeVarDefs"
          :key="v.name"
          size="small"
          label-placement="left"
          :label="`${v.name}${v.required !== false ? ' *' : ''}`"
          label-style="width: 142px; flex-shrink:0"
        >
          <NInput v-model:value="varValues[v.name]" type="textarea" :autosize="{ minRows: 1, maxRows: 4 }" :placeholder="v.label || '填入变量值（留空可自动注入上下文）'" />
        </NFormItem>
        <div v-if="!activeVarDefs.length" class="psb-muted">本对象无占位变量，可直接运行。</div>
      </div>
      <NFormItem size="small" label-placement="left" label="可选图片 URL" label-style="width: 142px">
        <NInput v-model:value="imageUrlsText" size="tiny" placeholder="可选：视觉识别时填图片 URL，多个用逗号分隔" />
      </NFormItem>

      <template v-if="result">
        <div class="psb-meta-line">
          模型 <code>{{ result.model }}</code>（{{ result.providerName }}） · 耗时 {{ result.elapsedMs }} ms · finishReason={{ result.finishReason }}
        </div>
        <div class="psb-result-bar">
          <NRadioGroup v-model:value="tab" size="small" type="button">
            <NRadioButton value="output">模型逐字产出</NRadioButton>
            <NRadioButton value="system">实际发送 System</NRadioButton>
            <NRadioButton value="user">实际发送 User</NRadioButton>
            <NRadioButton value="reasoning">思考过程 reasoning</NRadioButton>
          </NRadioGroup>
          <NButton size="tiny" secondary @click="copyText(tab === 'output' ? result.output : tab === 'system' ? result.renderedSystem : tab === 'user' ? result.renderedUser : result.reasoning)">复制当前展示</NButton>
        </div>
        <pre class="psb-pre">{{ tab === 'output' ? result.output : tab === 'system' ? result.renderedSystem : tab === 'user' ? result.renderedUser : (result.reasoning || '（模型未返回思考过程）') }}</pre>
      </template>
    </div>
  </NModal>
</template>

<style>
.psb-modal { transition: none !important; animation: none !important; }
.psb-modal-enter-active, .psb-modal-leave-active { transition: none !important; animation: none !important; }
</style>

<style scoped>
.psb-box { display: flex; flex-direction: column; gap: 6px; }
.psb-toolbar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 6px; }
.psb-muted { font-size: 12px; color: var(--ink-muted, #8a857b); line-height: 1.6; margin-bottom: 8px; }
.psb-draft-edit { padding: 10px 12px 0; border: 1px solid var(--border-soft, rgba(0,0,0,.08)); border-radius: 10px; background: var(--paper-bg-soft, rgba(0,0,0,.02)); margin-bottom: 10px; }
.psb-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
@media (max-width: 860px) { .psb-grid-2 { grid-template-columns: 1fr; } }
.psb-editor :deep(textarea) { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12.5px; }
.psb-section-title { font-size: 12.5px; font-weight: 600; color: var(--ink-primary); margin: 8px 0; }
.psb-vars { display: grid; grid-template-columns: 1fr 1fr; gap: 0 16px; }
@media (max-width: 860px) { .psb-vars { grid-template-columns: 1fr; } }
.psb-meta-line { margin-top: 10px; padding: 10px 12px; border-radius: 8px; background: var(--paper-bg-soft); font-size: 12.5px; color: var(--ink-secondary); }
.psb-result-bar { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin: 12px 0 8px; }
.psb-pre { margin: 0; white-space: pre-wrap; word-break: break-word; font-family: inherit; font-size: 13px; line-height: 1.8; background: var(--paper-bg-soft); color: var(--ink-primary); padding: 14px 16px; border-radius: 10px; max-height: 38vh; overflow-y: auto; }
</style>
