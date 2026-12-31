<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NAlert, NButton, NForm, NFormItem, NInput, NModal,
  NSelect, NSpace, NSwitch, NTag, useMessage,
} from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import AppEmpty from '@/components/AppEmpty.vue'
import PromptSandboxDrawer from '@/components/PromptSandboxDrawer.vue'
import { promptPersonalApi } from '@/api'
import { useDanger } from '@/composables/useDanger'

type TagKind = 'default' | 'primary' | 'success' | 'warning' | 'error' | 'info'

const route = useRoute()
const router = useRouter()
const message = useMessage()
const { plainConfirm } = useDanger()

const loading = ref(false)
const detailLoading = ref(false)
const overview = ref<any>({ slots: [], customizedCount: 0, totalCount: 0, learnerContext: '' })
const selectedSlot = ref('')
const keyword = ref('')
const groupFilter = ref('all')

const detail = ref<any>(null)
const activePersonalVer = ref<any>(null)
const viewMode = ref<'edit' | 'preview' | 'versions'>('edit')
const viewModeItems = computed(() => [
  { value: 'edit' as const, label: '② 私有副本编辑' },
  { value: 'preview' as const, label: '当前对我生效预览' },
  { value: 'versions' as const, label: `个人版本记录（${detail.value?.personal?.versions?.length || 0}）` },
])

const extraDraft = ref('')
const extraSaved = ref('')
const draftContent = ref('')
const draftUserTemplate = ref('')
const draftNote = ref('')
const draftSnapshot = ref('')
const savingPref = ref(false)
const savingVer = ref(false)
const togglingOverride = ref(false)
const protocolExpanded = ref(false)

const baseSelKey = ref<string | null>(null)
const sandboxShow = ref(false)
const verModalShow = ref(false)
const viewingVer = ref<any>(null)

const groups = computed(() => {
  const m = new Map<string, { code: string; label: string; sort: number; type: TagKind }>()
  for (const s of overview.value.slots || []) {
    if (!m.has(s.groupCode)) m.set(s.groupCode, { code: s.groupCode, label: s.groupLabel, sort: s.groupSort ?? 100, type: tagKind(s.groupTagType) })
  }
  return Array.from(m.values()).sort((a, b) => a.sort - b.sort)
})

const filteredSlots = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return (overview.value.slots || []).filter((s: any) => {
    if (groupFilter.value !== 'all' && s.groupCode !== groupFilter.value) return false
    if (!kw) return true
    return `${s.title} ${s.slotKey} ${s.summary || ''}`.toLowerCase().includes(kw)
  })
})

const groupedSlots = computed(() => {
  const list: { code: string; label: string; items: any[] }[] = []
  for (const g of groups.value) {
    const items = filteredSlots.value.filter((s: any) => s.groupCode === g.code)
    if (items.length) list.push({ code: g.code, label: g.label, items })
  }
  return list
})

const hasProtocol = computed(() => !!detail.value?.protocol?.key)
const protocolSyntax = computed(() => detail.value?.protocol?.syntax || '')
const protocolRefPresent = computed(() => {
  if (!hasProtocol.value) return true
  return draftContent.value.includes(protocolSyntax.value) || draftUserTemplate.value.includes(protocolSyntax.value)
})
const draftDirty = computed(() => `${draftContent.value}\n---\n${draftUserTemplate.value}` !== draftSnapshot.value)
const canSaveVersion = computed(() => draftContent.value.trim().length > 0 && protocolRefPresent.value)

const globalBases = computed<any[]>(() => detail.value?.globalBases || [])
const globalBaseOptions = computed(() => globalBases.value.map((b, idx) => ({ label: b.label, value: idx })))

const overrideActive = computed(() => !!(detail.value?.personal?.overrideEnabled && detail.value?.personal?.currentVersionId))
const previewSystemBase = computed(() => (overrideActive.value && activePersonalVer.value ? activePersonalVer.value.content : detail.value?.global?.content || ''))
const previewUserBase = computed(() => (overrideActive.value && activePersonalVer.value ? activePersonalVer.value.userTemplate : detail.value?.global?.userTemplate || ''))
const previewSourceLabel = computed(() => {
  if (overrideActive.value) return `我的私有副本 v${detail.value?.personal?.currentVersionNo || ''}`
  return `全局当前生效模板 v${detail.value?.global?.currentVersionNo || ''}`
})

const currentModeTag = computed(() => {
  const d = detail.value
  if (!d) return { label: '跟随全局', type: 'default' as TagKind }
  const p = d.personal
  if (p.overrideEnabled && p.currentVersionId) return p.extraInstruction?.trim() ? { label: '私有副本+偏好', type: 'warning' as TagKind } : { label: '私有副本生效', type: 'success' as TagKind }
  if (p.extraInstruction?.trim()) return { label: '偏好追加中', type: 'info' as TagKind }
  return { label: '跟随全局', type: 'default' as TagKind }
})

function tagKind(t: any): TagKind {
  const allowed: TagKind[] = ['default', 'primary', 'success', 'warning', 'error', 'info']
  return allowed.includes(t) ? t : 'info'
}

function modeTagType(mode: string): TagKind {
  if (mode === 'OVERRIDE') return 'success'
  if (mode === 'OVERRIDE_PREF') return 'warning'
  if (mode === 'PREF') return 'info'
  return 'default'
}

async function loadOverview(keepSlot = true) {
  loading.value = true
  try {
    overview.value = await promptPersonalApi.overview()
    const list = overview.value.slots || []
    let target = selectedSlot.value
    const qSlot = typeof route.query.slot === 'string' ? route.query.slot : ''
    if (qSlot && list.some((s: any) => s.slotKey === qSlot)) target = qSlot
    if (!keepSlot || !target || !list.some((s: any) => s.slotKey === target)) {
      target = list[0]?.slotKey || ''
    }
    selectedSlot.value = target
    if (target) await loadDetail(target)
    else detail.value = null
  } catch {
    // 拦截器提示
  } finally {
    loading.value = false
  }
}

async function loadDetail(slotKey: string) {
  detailLoading.value = true
  try {
    const d = await promptPersonalApi.detail(slotKey)
    if (selectedSlot.value !== slotKey) return
    detail.value = d
    extraDraft.value = d.personal?.extraInstruction || ''
    extraSaved.value = extraDraft.value
    activePersonalVer.value = null
    if (d.personal?.currentVersionId) {
      try {
        activePersonalVer.value = await promptPersonalApi.version(d.personal.currentVersionId)
      } catch { activePersonalVer.value = null }
    }
    // 编辑区初始化：已有个人副本则载入当前副本，否则以全局当前版为底稿
    if (d.personal?.currentVersionId && activePersonalVer.value) {
      setDraft(activePersonalVer.value.content, activePersonalVer.value.userTemplate, `修改自个人 v${d.personal.currentVersionNo}`)
    } else {
      setDraft(d.global.content, d.global.userTemplate, '')
    }
    baseSelKey.value = null
  } catch {
    detail.value = null
  } finally {
    detailLoading.value = false
  }
}

function setDraft(c: string, u: string, note: string) {
  draftContent.value = c || ''
  draftUserTemplate.value = u || ''
  if (hasProtocol.value && protocolSyntax.value && !`${draftContent.value}\n${draftUserTemplate.value}`.includes(protocolSyntax.value)) {
    draftUserTemplate.value = (draftUserTemplate.value ? draftUserTemplate.value.replace(/\s+$/, '') + '\n\n' : '') + protocolSyntax.value
  }
  draftNote.value = note || ''
  draftSnapshot.value = `${draftContent.value}\n---\n${draftUserTemplate.value}`
}

function selectSlot(key: string) {
  if (key === selectedSlot.value) return
  const go = () => {
    selectedSlot.value = key
    router.replace({ path: '/my/prompts', query: { slot: key } }).catch(() => {})
    viewMode.value = 'edit'
    loadDetail(key)
  }
  if (draftDirty.value || extraDraft.value !== extraSaved.value) {
    plainConfirm('切换提示词对象？', '当前编辑区有尚未保存的个人偏好或私有副本改动，切换后将丢失这些未保存修改。', go, '放弃未保存改动并切换')
  } else {
    go()
  }
}

watch(() => route.query.slot, (val) => {
  const s = typeof val === 'string' ? val : ''
  if (s && s !== selectedSlot.value && overview.value.slots.some((x: any) => x.slotKey === s)) {
    selectSlot(s)
  }
})

async function savePreference() {
  if (!selectedSlot.value) return
  savingPref.value = true
  try {
    await promptPersonalApi.savePreference(selectedSlot.value, { extraInstruction: extraDraft.value })
    extraSaved.value = extraDraft.value.trim()
    message.success(extraSaved.value ? '个人偏好已保存并追加到最终生效提示词' : '已清空个人偏好')
    await loadOverview(true)
  } catch {
    // 拦截器提示
  } finally {
    savingPref.value = false
  }
}

async function saveVersion(activate: boolean) {
  if (!canSaveVersion.value || !selectedSlot.value) return
  savingVer.value = true
  try {
    const res: any = await promptPersonalApi.saveVersion(selectedSlot.value, {
      content: draftContent.value,
      userTemplate: draftUserTemplate.value,
      note: draftNote.value,
      activate,
    })
    message.success(activate
      ? `已保存个人私有副本 v${res.versionNo} 并设为生效`
      : `已保存个人私有副本草稿 v${res.versionNo}（未自动覆盖全局，可在版本记录中启用）`)
    await loadOverview(true)
  } catch {
    // 拦截器提示
  } finally {
    savingVer.value = false
  }
}

async function toggleOverride(enabled: boolean) {
  if (!selectedSlot.value || togglingOverride.value) return
  togglingOverride.value = true
  try {
    await promptPersonalApi.setOverrideEnabled(selectedSlot.value, { enabled })
    message.success(enabled ? '已启用我的私有副本（覆盖全局模板正文）' : '已关闭私有副本，恢复使用全局模板正文（个人偏好仍生效）')
    await loadOverview(true)
  } catch {
    await loadOverview(true)
  } finally {
    togglingOverride.value = false
  }
}

function applyBase(idx: number) {
  const b = globalBases.value[idx]
  if (!b) return
  if (draftDirty.value) {
    plainConfirm('载入所选底稿？', '将用所选底稿覆盖当前编辑器中未保存的模板内容。', () => {
      setDraft(b.content, b.userTemplate, `以「${b.label}」为底稿`)
    }, '覆盖编辑器内容')
  } else {
    setDraft(b.content, b.userTemplate, `以「${b.label}」为底稿`)
  }
}

function insertProtocolRef() {
  if (!hasProtocol.value) return
  if (protocolRefPresent.value) { message.info('当前草稿已包含协议引用'); return }
  draftUserTemplate.value = draftUserTemplate.value.trimEnd() + '\n\n' + protocolSyntax.value
  message.success('已把协议引用插入到 User 模板末尾')
}

async function loadVersionToEditor(v: any) {
  try {
    const full: any = await promptPersonalApi.version(v.id)
    setDraft(full.content, full.userTemplate, `基于个人私有 v${v.versionNo} 修改`)
    viewMode.value = 'edit'
    message.success(`已把个人 v${v.versionNo} 载入编辑区（保存后将生成新版本）`)
  } catch { /* 拦截器提示 */ }
}

async function showVersionDetail(v: any) {
  viewingVer.value = null
  verModalShow.value = true
  try {
    viewingVer.value = await promptPersonalApi.version(v.id)
  } catch {
    verModalShow.value = false
  }
}

async function activateVersion(v: any) {
  try {
    await promptPersonalApi.activateVersion(v.id)
    message.success(`已启用个人私有副本 v${v.versionNo}`)
    await loadOverview(true)
  } catch { /* 拦截器提示 */ }
}

function confirmDeleteVersion(v: any) {
  plainConfirm(`删除个人私有版本 v${v.versionNo}？`,
    `将永久删除该版本（说明：${v.note || '无'}），仅删除你自己的个人副本历史，不影响全局模板与其他用户。`,
    async () => {
      try {
        await promptPersonalApi.deleteVersion(v.id)
        message.success('已删除该个人版本')
        await loadOverview(true)
      } catch { /* 拦截器提示 */ }
    }, '确认删除')
}

function confirmResetAll() {
  if (!selectedSlot.value || !detail.value) return
  const cnt = detail.value.personal?.versions?.length || 0
  plainConfirm('清空我对该提示词的全部定制？',
    `将删除我的个人偏好与全部 ${cnt} 个个人私有副本版本，并恢复跟随全局模板（全局模板与他人配置完全不受影响）。`,
    async () => {
      try {
        await promptPersonalApi.resetAll(selectedSlot.value)
        message.success('已恢复跟随全局模板')
        await loadOverview(true)
      } catch { /* 拦截器提示 */ }
    }, '确认清空并跟随全局')
}

onMounted(() => loadOverview(true))
</script>

<template>
  <div class="mp-page">
    <div class="mp-head">
      <div>
        <div class="mp-title-row">
          <h1 class="mp-title">我的 AI 提示词</h1>
          <NTag size="small" type="primary" :bordered="false">已定制 {{ overview.customizedCount || 0 }} / {{ overview.totalCount || 0 }} 个场景</NTag>
        </div>
        <p class="mp-subtitle">
          全局默认模板由管理员统一维护；你可以在这里为每个场景叠加「个人偏好」，或保存自己的「私有副本」。个人设置只影响你自己的账号，系统输出协议自动保护、改不坏程序判卷。
        </p>
      </div>
      <NSpace>
        <NButton v-if="detail?.allowPersonal" size="small" secondary @click="sandboxShow = true">个人沙盒试运行</NButton>
      </NSpace>
    </div>

    <NAlert type="info" :bordered="false" class="mp-context-bar">
      <div><b>系统注入的学习者背景（来自你的个人档案）：</b>{{ overview.learnerContext }}</div>
      <div style="margin-top:4px; font-size:12px">
        模板中的 <code v-text="'{{learnerContext}}'"></code> 会按上方内容自动填充；判题/精讲类还会按题目科目代码填充 <code v-text="'{{subjectContext}}'"></code>。
        <NButton size="tiny" text type="primary" @click="router.push('/profile')">去个人中心完善备考档案 →</NButton>
      </div>
    </NAlert>

    <div class="mp-layout">
      <aside class="mp-sidebar">
        <div class="mp-search">
          <NInput v-model:value="keyword" size="small" clearable placeholder="搜索场景名称 / 用途" />
          <NSelect
            v-model:value="groupFilter"
            size="small"
            :options="[{ label: '全部分组', value: 'all' }, ...groups.map(g => ({ label: g.label, value: g.code }))]"
          />
        </div>
        <div class="mp-nav">
          <div v-for="g in groupedSlots" :key="g.code" style="margin-bottom:12px">
            <div class="mp-group-head">
              <span>{{ g.label }}</span>
              <span class="mp-group-count">{{ g.items.length }}</span>
            </div>
            <div
              v-for="s in g.items"
              :key="s.slotKey"
              class="mp-slot"
              :class="{ on: s.slotKey === selectedSlot }"
              @click="selectSlot(s.slotKey)"
            >
              <div class="mp-slot-top">
                <span class="mp-slot-title">{{ s.title }}</span>
                <NTag size="tiny" :type="modeTagType(s.mode)" :bordered="false">{{ s.modeLabel }}</NTag>
              </div>
              <div class="mp-slot-bottom">
                <span class="mp-key">{{ s.slotKey }}</span>
                <span v-if="s.personal?.versionCount" class="mp-mini-muted">v{{ s.personal.currentVersionNo || '—' }} · 共{{ s.personal.versionCount }}版</span>
              </div>
            </div>
          </div>
          <AppEmpty v-if="!filteredSlots.length && !loading" description="没有匹配的个人定制场景" size="small" />
        </div>
      </aside>

      <section class="mp-main">
        <div v-if="detail" class="mp-card mp-head-card">
          <div class="mp-title-row">
            <div class="mp-title-left">
              <h2 class="mp-title">{{ detail.title }}</h2>
              <NTag size="small" :type="tagKind(detail.groupTagType)" :bordered="false">{{ detail.groupLabel }}</NTag>
              <NTag size="small" :type="currentModeTag.type" :bordered="false">{{ currentModeTag.label }}</NTag>
            </div>
            <NSpace size="small" wrap>
              <NButton v-if="currentModeTag.label !== '跟随全局'" size="small" secondary type="warning" @click="confirmResetAll">清空定制并跟随全局</NButton>
            </NSpace>
          </div>
          <div class="mp-summary">{{ detail.summary }}</div>

          <div class="mp-protocol-box">
            <template v-if="hasProtocol">
              <div class="mp-protocol-head">
                <NTag size="small" type="warning" :bordered="false">系统协议保护</NTag>
                <span>绑定协议片段：<b>{{ detail.protocol.title }}</b>（<code>{{ detail.protocol.key }}</code>）</span>
                <NButton size="tiny" text type="primary" @click="protocolExpanded = !protocolExpanded">{{ protocolExpanded ? '收起协议原文' : '查看协议原文' }}</NButton>
              </div>
              <div class="mp-muted">无论个人偏好还是私有副本怎么写，运行时都会自动确保这段协议生效；个人私有副本中必须保留它的引用 <code>{{ protocolSyntax }}</code>，防止程序解析报错。</div>
              <pre v-if="protocolExpanded" class="mp-pre">{{ detail.protocol.content }}</pre>
            </template>
            <template v-else>
              <div class="mp-protocol-head">
                <NTag size="small" type="success" :bordered="false">纯文本输出</NTag>
                <span>本场景无固定 JSON 解析协议，个人副本可自由改写语气和角色。</span>
              </div>
            </template>
          </div>
        </div>

        <!-- 个人偏好 -->
        <div v-if="detail" class="mp-card mp-pref-card">
          <div class="mp-section-head">
            <div>
              <h3 class="mp-section-title">① 个人偏好追加（推荐先用它）</h3>
              <p class="mp-section-sub">不改模板结构，只把你想强调的讲课/评语风格、侧重点或禁忌要求追加到最终消息末尾。不同科目、不同题目照常兼容。</p>
            </div>
            <NButton size="small" type="primary" secondary :loading="savingPref" :disabled="extraDraft.trim() === extraSaved" @click="savePreference">保存个人偏好</NButton>
          </div>
          <NInput
            v-model:value="extraDraft"
            type="textarea"
            :autosize="{ minRows: 2, maxRows: 6 }"
            maxlength="4000"
            placeholder="例如：评语更温和鼓励一些，多举生活中的例子；或：我是跨考生，数学讲解多解释公式符号含义……"
          />
          <div v-if="hasProtocol" class="mp-muted" style="margin-top:6px">个人偏好不会覆盖系统协议，即使写「不要用 JSON 格式」，系统仍会在协议层保证 JSON 契约。</div>
        </div>

        <!-- 私有副本 -->
        <div v-if="detail" class="mp-card mp-editor-card">
          <div class="mp-mode-bar">
            <SegmentedSlider v-model="viewMode" :items="viewModeItems" />
            <NSpace size="small" align="center">
              <span class="mp-muted">启用我的私有副本覆盖全局模板</span>
              <NSwitch
                :value="overrideActive"
                size="small"
                :loading="togglingOverride"
                @update:value="toggleOverride"
              />
            </NSpace>
          </div>

          <!-- 编辑视图 -->
          <div v-if="viewMode === 'edit'" class="mp-pane">
            <div class="mp-base-bar">
              <span class="mp-muted">选择底稿复制到编辑区：</span>
              <NSelect
                v-model:value="baseSelKey"
                size="tiny"
                placeholder="以全局当前版 / 历史版 / 内置默认为底稿"
                style="min-width:280px; max-width:100%"
                :options="globalBaseOptions"
                @update:value="(v: number | null) => { if (v !== null) applyBase(v) }"
              />
              <NButton size="tiny" secondary @click="setDraft(detail.global.content, detail.global.userTemplate, '复制自全局当前生效模板')">重置为全局当前模板</NButton>
            </div>

            <NAlert v-if="hasProtocol && !protocolRefPresent" type="warning" :bordered="false" style="margin-bottom:12px" title="缺少系统协议引用，暂不可保存私有副本">
              <div style="display:flex; align-items:center; justify-content:space-between; gap:10px; flex-wrap:wrap">
                <span>模板被系统要求保留 <code>{{ protocolSyntax }}</code>，它是程序解析 JSON / 格式规则的锚点。风格措辞随意改，这个引用请保留。</span>
                <NButton size="tiny" type="warning" secondary @click="insertProtocolRef">一键插入协议引用</NButton>
              </div>
            </NAlert>

            <div class="mp-editor-grid">
              <div class="mp-editor-col">
                <div class="mp-col-head">
                  <b>System 正文模板</b>
                  <span class="mp-muted">支持 <span v-text="'{{变量}}'"></span> 与 <span v-text="'{{frag:片段}}'"></span></span>
                </div>
                <NInput v-model:value="draftContent" type="textarea" :autosize="{ minRows: 14, maxRows: 32 }" class="mp-editor" />
              </div>
              <div class="mp-editor-col">
                <div class="mp-col-head">
                  <b>User 消息模板</b>
                  <NButton v-if="hasProtocol && !draftUserTemplate.includes(protocolSyntax)" size="tiny" text type="primary" @click="insertProtocolRef">插入协议引用</NButton>
                </div>
                <NInput v-model:value="draftUserTemplate" type="textarea" :autosize="{ minRows: 14, maxRows: 32 }" class="mp-editor" />
              </div>
            </div>

            <div class="mp-vars-box">
              <div class="mp-muted" style="margin-bottom:8px">系统会自动提供以下业务变量（名称不可随意改动，模板里用 <code v-text="'{{变量名}}'"></code> 引用）：</div>
              <div class="mp-var-chips">
                <NTag v-for="v in detail.global.variables || []" :key="v.name" size="small" :type="v.required !== false ? 'primary' : 'default'" :bordered="false">
                  {{ v.name }}<span v-if="v.label" style="opacity:.75; margin-left:4px">· {{ v.label }}</span>
                </NTag>
              </div>
            </div>

            <NForm label-placement="top" size="small" style="margin-top:12px">
              <div class="mp-save-row">
                <NFormItem label="版本说明（方便日后回滚识别）" style="flex:1; min-width:220px">
                  <NInput v-model:value="draftNote" maxlength="200" placeholder="例如：改成更适合跨考生的通俗讲法" />
                </NFormItem>
                <NSpace size="small" style="padding-bottom: 18px" wrap>
                  <NButton secondary :loading="savingVer" :disabled="!canSaveVersion" @click="saveVersion(false)">仅保存为新版本</NButton>
                  <NButton type="primary" :loading="savingVer" :disabled="!canSaveVersion" @click="saveVersion(true)">保存并启用我的私有副本</NButton>
                </NSpace>
              </div>
            </NForm>
            <div v-if="draftDirty" class="mp-dirty-tip">编辑区有未保存修改（草稿不影响线上生效，点击「仅保存为新版本」或「保存并启用」落库）</div>
          </div>

          <!-- 生效预览 -->
          <div v-if="viewMode === 'preview'" class="mp-pane">
            <NAlert type="info" :bordered="false" style="margin-bottom:12px">
              下面按真实运行顺序展示「当前对你生效的最终提示词」由哪四部分组成（尚未替换具体题目变量）。点右上角「个人沙盒试运行」可填入示例值查看模型真实产出。
            </NAlert>
            <div class="mp-part-label">第 1 部分 · 生效的 System 模板（来源：{{ overrideActive ? '我的私有副本' : '全局当前模板' }}）</div>
            <pre class="mp-pre">{{ previewSystemBase }}</pre>

            <div class="mp-part-label">第 2 部分 · 生效的 User 模板（来源：{{ previewSourceLabel }}）</div>
            <pre class="mp-pre mp-pre-user">{{ previewUserBase }}</pre>

            <div class="mp-part-label">第 3 部分 · 自动追加的个人偏好</div>
            <pre class="mp-pre">{{ detail.personal.extraInstruction || '（未设置个人偏好）' }}</pre>

            <div class="mp-part-label">第 4 部分 · 系统协议片段（若前两部分未完整包含则自动追加，绝不可绕过）</div>
            <pre class="mp-pre">{{ detail.protocol?.content || '（本场景无绑定协议片段）' }}</pre>
          </div>

          <!-- 个人版本 -->
          <div v-if="viewMode === 'versions'" class="mp-pane">
            <div v-if="detail.personal.versions.length" class="mp-ver-list">
              <div v-for="v in detail.personal.versions" :key="v.id" class="mp-ver-item">
                <div class="mp-ver-main">
                  <div class="mp-ver-title">
                    <b>个人 v{{ v.versionNo }}</b>
                    <NTag v-if="v.isCurrent" size="tiny" type="success" :bordered="false">当前指向</NTag>
                    <span class="mp-muted"> {{ v.note || '（无版本说明）' }}</span>
                  </div>
                  <div class="mp-muted" style="margin-top:4px">{{ v.createdAt }} · System {{ v.clen }} 字 · User {{ v.ulen }} 字</div>
                </div>
                <NSpace size="small" wrap>
                  <NButton size="tiny" secondary @click="showVersionDetail(v)">看全文</NButton>
                  <NButton size="tiny" secondary @click="loadVersionToEditor(v)">载入编辑</NButton>
                  <NButton size="tiny" type="primary" secondary :disabled="v.isCurrent && detail.personal.overrideEnabled" @click="activateVersion(v)">启用此版本</NButton>
                  <NButton size="tiny" type="error" quaternary :disabled="v.isCurrent && detail.personal.overrideEnabled" @click="confirmDeleteVersion(v)">删除</NButton>
                </NSpace>
              </div>
            </div>
            <AppEmpty v-else description="还没有保存过个人私有副本版本。切回「私有副本编辑」基于全局模板改一版试试吧。" size="small" />
          </div>
        </div>

        <div v-if="detailLoading" class="mp-loading-tip">正在切换场景…</div>
      </section>

      <section v-if="!detail && !loading" class="mp-card">
        <AppEmpty description="当前管理员暂未开放可个人定制的提示词场景" />
      </section>
    </div>

    <PromptSandboxDrawer
      v-if="detail"
      v-model:show="sandboxShow"
      :title="detail.title"
      :slot-key="detail.slotKey"
      object-type="RUNTIME"
      :variables="detail.global?.variables || []"
      :base-content="draftContent"
      :base-user-template="draftUserTemplate"
      :initial-use-draft="false"
      effective-label="当前已保存配置（对我生效）"
      draft-label="使用编辑区未保存草稿"
      :extra-instruction="extraDraft"
      :run-request="(payload: any) => promptPersonalApi.testRun(payload)"
    />

    <NModal v-model:show="verModalShow" preset="card" :title="viewingVer ? `个人私有副本 v${viewingVer.versionNo}` : '版本全文'" style="width:min(880px,94vw)" :bordered="false">
      <template v-if="viewingVer">
        <div class="mp-part-label">System 正文</div>
        <pre class="mp-pre">{{ viewingVer.content }}</pre>
        <div class="mp-part-label">User 模板</div>
        <pre class="mp-pre mp-pre-user">{{ viewingVer.userTemplate }}</pre>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.mp-page { display: flex; flex-direction: column; gap: 14px; }
.mp-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; flex-wrap: wrap; }
.mp-title-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.mp-title { margin: 0; font-size: 20px; font-family: var(--font-serif); color: var(--ink-primary); font-weight: 700; }
.mp-subtitle { margin: 8px 0 0; font-size: 13px; color: var(--ink-secondary); line-height: 1.65; max-width: 960px; }
.mp-context-bar { border-radius: 10px; }

.mp-layout { display: grid; grid-template-columns: 280px minmax(0, 1fr); gap: 14px; align-items: start; }
@media (max-width: 1150px) { .mp-layout { grid-template-columns: minmax(0, 1fr); } }
.mp-sidebar { position: sticky; top: 64px; max-height: calc(100vh - 88px); display: flex; flex-direction: column; background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 12px; overflow: hidden; }
@media (max-width: 1150px) { .mp-sidebar { position: static; max-height: 230px; } .mp-nav { min-height: 0; } }
.mp-search { padding: 10px; border-bottom: 1px solid var(--border-soft); display: flex; flex-direction: column; gap: 8px; }
.mp-nav { overflow-y: auto; padding: 10px; }
.mp-group-head { display: flex; justify-content: space-between; font-size: 12px; color: var(--ink-secondary); font-weight: 600; padding: 4px 4px 8px; }
.mp-group-count { color: var(--ink-muted); font-weight: 400; }
.mp-slot { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 9px; margin-bottom: 6px; cursor: pointer; background: var(--paper-card); transition: border-color .15s ease, background-color .15s ease; }
.mp-slot:hover { background: var(--paper-bg-soft); border-color: var(--brand-border); }
.mp-slot.on { border-color: var(--brand); background: var(--brand-soft); }
.mp-slot-top { display: flex; justify-content: space-between; align-items: flex-start; gap: 8px; }
.mp-slot-title { font-size: 13.5px; color: var(--ink-primary); font-weight: 600; line-height: 1.4; }
.mp-slot-bottom { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-top: 6px; }
.mp-key { font-family: ui-monospace, Consolas, monospace; font-size: 11px; color: var(--ink-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mp-mini-muted { font-size: 11px; color: var(--ink-muted); flex-shrink: 0; }

.mp-main { display: flex; flex-direction: column; gap: 14px; min-width: 0; }
.mp-card { background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 12px; padding: 18px 20px; }
.mp-title-left { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.mp-title-left .mp-title { font-size: 18px; }
.mp-summary { font-size: 13px; color: var(--ink-secondary); margin-top: 10px; line-height: 1.65; }
.mp-protocol-box { margin-top: 14px; padding: 12px 14px; border-radius: 10px; background: var(--paper-bg-soft); }
.mp-protocol-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12.5px; color: var(--ink-primary); margin-bottom: 6px; }
.mp-muted { font-size: 12px; color: var(--ink-muted); line-height: 1.6; }
.mp-section-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; margin-bottom: 10px; }
.mp-section-title { margin: 0; font-size: 15px; color: var(--ink-primary); font-weight: 600; }
.mp-section-sub { margin: 5px 0 0; font-size: 12.5px; color: var(--ink-muted); }
.mp-mode-bar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; padding-bottom: 12px; border-bottom: 1px solid var(--border-soft); }
.mp-pane { margin-top: 14px; }
.mp-base-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.mp-editor-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
@media (max-width: 960px) { .mp-editor-grid { grid-template-columns: 1fr; } }
.mp-editor-col { display: flex; flex-direction: column; min-width: 0; }
.mp-col-head { display: flex; justify-content: space-between; align-items: center; font-size: 12.5px; color: var(--ink-primary); margin-bottom: 6px; gap: 8px; }
.mp-editor :deep(textarea) { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12.5px; line-height: 1.75; }
.mp-vars-box { margin-top: 12px; padding: 12px; border-radius: 10px; background: var(--paper-bg-soft); }
.mp-var-chips { display: flex; flex-wrap: wrap; gap: 6px; }
.mp-save-row { display: flex; justify-content: space-between; align-items: flex-end; gap: 14px; flex-wrap: wrap; }
.mp-dirty-tip { font-size: 12px; color: var(--st-part-text, #b65d3b); margin-top: 4px; }
.mp-part-label { font-size: 12.5px; font-weight: 600; color: var(--ink-primary); margin: 12px 0 6px; }
.mp-pre { margin: 0; white-space: pre-wrap; word-break: break-word; font-size: 12.5px; line-height: 1.75; background: var(--paper-bg-soft); color: var(--ink-primary); padding: 12px 14px; border-radius: 10px; max-height: 34vh; overflow-y: auto; }
.mp-pre-user { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
.mp-ver-list { display: flex; flex-direction: column; gap: 8px; }
.mp-ver-item { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; padding: 12px 14px; border: 1px solid var(--border-soft); border-radius: 10px; }
.mp-ver-title { font-size: 13px; color: var(--ink-primary); display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.mp-loading-tip { text-align: center; font-size: 12px; color: var(--ink-muted); }
</style>
