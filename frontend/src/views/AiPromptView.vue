<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NButton, NSpace, NTag, NModal, NInput, NSpin, NResult, NRadioGroup, NRadioButton,
  NSelect, NCheckbox, NForm, NFormItem, NCard, useMessage,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { aiApi } from '@/api'
import { useDanger } from '@/composables/useDanger'
import { useAuthStore } from '@/stores/auth'

const message = useMessage()
const { plainConfirm } = useDanger()
const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

// 与后端 @PreAuthorize("hasAuthority('system:admin')") 严格对齐（不受前端 isAdmin 放宽影响）
const canManage = computed(() => (auth.user?.permissions || []).includes('system:admin'))

type Mode = 'view' | 'edit' | 'compare'
type TagKind = 'default' | 'primary' | 'success' | 'warning' | 'error' | 'info'
type DiffRow = { type: 'same' | 'add' | 'del' | 'sep'; text: string }

const prompts = ref<any[]>([])
const loading = ref(false)
const selectedSlot = ref('')
const mode = ref<Mode>('view')
const keyword = ref('')

// 编辑态
const draftContent = ref('')
const draftTitle = ref('')
const draftNote = ref('')
const editBase = ref({ content: '', title: '', note: '' })
const saving = ref(false)

// 对比态
const compareBaseKey = ref<string | number>('default')
const compareTargetKey = ref<string | number>('')
const compactSame = ref(true)

// 历史版本
const showAllVersions = ref(false)
const versionModalShow = ref(false)
const viewVersion = ref<any>(null)

const current = computed(() => prompts.value.find(p => p.slotKey === selectedSlot.value) || null)

const groups = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  const map = new Map<string, { code: string; label: string; tagType: TagKind; items: any[] }>()
  for (const p of prompts.value) {
    if (kw) {
      const hay = [p.title, p.slotKey, p.summary, p.groupLabel, p.content].join(' ').toLowerCase()
      if (!hay.includes(kw)) continue
    }
    if (!map.has(p.groupCode)) {
      map.set(p.groupCode, { code: p.groupCode, label: p.groupLabel, tagType: (p.groupTagType || 'default') as TagKind, items: [] })
    }
    map.get(p.groupCode)!.items.push(p)
  }
  return Array.from(map.values())
})

const isDirty = computed(() => {
  if (mode.value !== 'edit') return false
  return draftContent.value !== editBase.value.content
    || draftTitle.value.trim() !== editBase.value.title.trim()
    || draftNote.value.trim() !== editBase.value.note.trim()
})

const draftCharsDelta = computed(() => draftContent.value.length - (current.value?.content?.length || 0))

const versionOptions = computed(() => {
  if (!current.value) return []
  const opts: { label: string; value: string | number }[] = [{ label: '内置默认提示词（出厂基准）', value: 'default' }]
  for (const v of current.value.versions || []) {
    const shortNote = v.note ? ` · ${v.note.length > 22 ? v.note.slice(0, 22) + '…' : v.note}` : ''
    opts.push({ label: `v${v.versionNo}${v.isCurrent ? '（当前生效）' : ''}${shortNote}`, value: v.id })
  }
  return opts
})

function versionText(key: string | number): string {
  if (!current.value) return ''
  if (key === 'default') return current.value.defaultContent || ''
  const hit = (current.value.versions || []).find((v: any) => v.id === key)
  return hit ? hit.content : ''
}

function diffLines(aText: string, bText: string): DiffRow[] {
  const a = aText.split('\n')
  const b = bText.split('\n')
  if (a.length * b.length > 160000) {
    let s = 0
    while (s < a.length && s < b.length && a[s] === b[s]) s++
    let ea = a.length, eb = b.length
    while (ea > s && eb > s && a[ea - 1] === b[eb - 1]) { ea--; eb-- }
    return [
      ...a.slice(0, s).map(t => ({ type: 'same' as const, text: t })),
      ...a.slice(s, ea).map(t => ({ type: 'del' as const, text: t })),
      ...b.slice(s, eb).map(t => ({ type: 'add' as const, text: t })),
      ...a.slice(ea).map(t => ({ type: 'same' as const, text: t })),
    ]
  }
  const m = a.length, n = b.length
  const dp: number[][] = Array.from({ length: m + 1 }, () => new Array(n + 1).fill(0))
  for (let i = m - 1; i >= 0; i--) {
    for (let j = n - 1; j >= 0; j--) {
      dp[i][j] = a[i] === b[j] ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1])
    }
  }
  const out: DiffRow[] = []
  let i = 0, j = 0
  while (i < m && j < n) {
    if (a[i] === b[j]) { out.push({ type: 'same', text: a[i] }); i++; j++ }
    else if (dp[i + 1][j] >= dp[i][j + 1]) { out.push({ type: 'del', text: a[i] }); i++ }
    else { out.push({ type: 'add', text: b[j] }); j++ }
  }
  while (i < m) { out.push({ type: 'del', text: a[i] }); i++ }
  while (j < n) { out.push({ type: 'add', text: b[j] }); j++ }
  return out
}

const diffResult = computed(() => {
  if (mode.value !== 'compare' || !current.value) return { rows: [] as DiffRow[], add: 0, del: 0 }
  const raw = diffLines(versionText(compareBaseKey.value), versionText(compareTargetKey.value))
  let add = 0, del = 0
  for (const r of raw) { if (r.type === 'add') add++; else if (r.type === 'del') del++ }
  if (!compactSame.value) return { rows: raw, add, del }
  const out: DiffRow[] = []
  let i = 0
  while (i < raw.length) {
    if (raw[i].type !== 'same') { out.push(raw[i]); i++; continue }
    let j = i
    while (j < raw.length && raw[j].type === 'same') j++
    const run = j - i
    if (run <= 5) out.push(...raw.slice(i, j))
    else out.push(...raw.slice(i, i + 2), { type: 'sep', text: `中间 ${run - 3} 行无变化已折叠` }, ...raw.slice(j - 1, j))
    i = j
  }
  return { rows: out, add, del }
})

const visibleVersions = computed(() => {
  const vs = current.value?.versions || []
  return showAllVersions.value ? vs : vs.slice(0, 5)
})

function fmtT(s: any) { return s ? String(s).replace('T', ' ').slice(0, 19) : '' }

function tagKind(t: string): TagKind { return (t || 'default') as TagKind }

async function loadPrompts() {
  if (!canManage.value) return
  loading.value = true
  try {
    prompts.value = await aiApi.prompts()
    const qSlot = typeof route.query.slot === 'string' ? route.query.slot : ''
    const candidates = [selectedSlot.value, qSlot].filter(Boolean)
    const hit = candidates.find(k => prompts.value.some(p => p.slotKey === k))
    selectedSlot.value = hit || (prompts.value[0]?.slotKey || '')
    if (selectedSlot.value && route.query.slot !== selectedSlot.value) {
      router.replace({ query: { ...route.query, slot: selectedSlot.value } }).catch(() => {})
    }
  } catch {
    prompts.value = []
  } finally {
    loading.value = false
  }
}

function applySlot(key: string, updateQuery = true) {
  selectedSlot.value = key
  mode.value = 'view'
  showAllVersions.value = false
  const vs = current.value?.versions || []
  compareBaseKey.value = current.value?.modifiedFromDefault ? 'default' : (vs[1]?.id ?? current.value?.currentVersionId ?? 'default')
  compareTargetKey.value = current.value?.currentVersionId ?? vs[0]?.id ?? ''
  if (updateQuery) {
    router.replace({ query: { ...route.query, slot: key } }).catch(() => {})
  }
}

function selectSlot(key: string) {
  if (key === selectedSlot.value) return
  if (isDirty.value) {
    plainConfirm('放弃未保存的编辑？', `「${current.value?.title}」的编辑框里还有未保存的改动，切换槽位会丢弃这些改动（不影响线上正在生效的提示词）。`, () => {
      applySlot(key)
    }, '放弃修改并切换')
    return
  }
  applySlot(key)
}

function requestMode(next: Mode) {
  if (next === mode.value) return
  if (mode.value === 'edit' && next !== 'edit' && isDirty.value) {
    plainConfirm('放弃当前编辑内容？', '编辑框中的改动尚未保存为新版本，切换视图后会丢失这些未保存内容。', () => {
      mode.value = next
      prepareCompareDefaults()
    }, '放弃并切换')
    return
  }
  mode.value = next
  prepareCompareDefaults()
}

const modeModel = computed({
  get: () => mode.value,
  set: (v: Mode) => requestMode(v),
})

function prepareCompareDefaults() {
  if (mode.value !== 'compare' || !current.value) return
  const opts = versionOptions.value.map(o => o.value)
  if (!opts.includes(compareBaseKey.value)) compareBaseKey.value = 'default'
  if (!opts.includes(compareTargetKey.value)) compareTargetKey.value = current.value.currentVersionId
}

function startEdit(baseContent?: string, baseVersionNo?: number) {
  if (!current.value) return
  const content = baseContent !== undefined ? baseContent : current.value.content
  draftContent.value = content
  draftTitle.value = current.value.title
  draftNote.value = baseVersionNo !== undefined ? `基于 v${baseVersionNo} 调整：` : ''
  editBase.value = { content: draftContent.value, title: draftTitle.value, note: draftNote.value }
  mode.value = 'edit'
}

function cancelEdit() {
  const leave = () => {
    draftContent.value = editBase.value.content
    draftTitle.value = editBase.value.title
    draftNote.value = editBase.value.note
    mode.value = 'view'
  }
  if (isDirty.value) {
    plainConfirm('放弃未保存的修改？', '确定退出编辑吗？未保存的内容不会生成新版本。', leave, '放弃并退出')
  } else leave()
}

function quickNote(text: string) {
  draftNote.value = text
}

async function doSave(activate: boolean) {
  if (!current.value || saving.value) return
  if (!draftContent.value.trim()) { message.warning('提示词正文不能为空'); return }
  if (!draftTitle.value.trim()) { message.warning('请填写槽位显示名称'); return }
  const dup = (current.value.versions || []).find((v: any) => v.content === draftContent.value)
  if (dup) {
    message.warning(`正文与已有版本 v${dup.versionNo} 完全相同，可直接在历史版本中激活 v${dup.versionNo}，无需重复新增版本`)
    return
  }
  saving.value = true
  try {
    const res: any = await aiApi.savePrompt({
      slotKey: current.value.slotKey,
      title: draftTitle.value.trim(),
      content: draftContent.value,
      note: draftNote.value.trim(),
      activate,
    })
    if (activate) message.success(`已保存并启用 v${res.versionNo}，全站对应 AI 功能立即生效`)
    else message.success(`已保存为未启用草稿 v${res.versionNo}，线上仍使用 v${current.value?.currentVersionNo}`)
    const prevSlot = current.value.slotKey
    await loadPrompts()
    applySlot(prevSlot)
  } catch { /* 拦截器统一提示 */ } finally {
    saving.value = false
  }
}

function confirmSaveActive() {
  if (!current.value) return
  const delta = draftCharsDelta.value >= 0 ? `+${draftCharsDelta.value}` : String(draftCharsDelta.value)
  plainConfirm(
    `保存并立即启用新版本？`,
    `将为「${current.value.title}」生成新版本（正文 ${draftContent.value.length} 字，较当前生效版 ${delta} 字），保存后立即替换线上正在使用的 system 提示词。历史版本保留可随时切回。`,
    () => doSave(true),
    '保存并立即启用',
  )
}

async function confirmActivate(p: any, v: any) {
  if (v.isCurrent || v.id === p.currentVersionId) return
  plainConfirm(
    `切换生效版本到 v${v.versionNo}？`,
    `确定将「${p.title}」从当前 v${p.currentVersionNo} 切换为 v${v.versionNo} 吗？切换后全站对应 AI 功能立即使用该版本提示词。`,
    async () => {
      await aiApi.activatePromptVersion(v.id)
      message.success(`已切换「${p.title}」到 v${v.versionNo}`)
      versionModalShow.value = false
      await loadPrompts()
      applySlot(selectedSlot.value)
    },
    '确认切换',
  )
}

function openVersionView(v: any) {
  viewVersion.value = v
  versionModalShow.value = true
}

function compareVersion(v: any) {
  if (!current.value) return
  compareBaseKey.value = v.id
  compareTargetKey.value = current.value.currentVersionId
  versionModalShow.value = false
  mode.value = 'compare'
  prepareCompareDefaults()
}

async function copyText(text: string) {
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    message.success('已复制正文')
  } catch {
    try {
      const ta = document.createElement('textarea')
      ta.value = text
      ta.style.position = 'fixed'
      ta.style.opacity = '0'
      document.body.appendChild(ta)
      ta.select()
      const ok = document.execCommand('copy')
      document.body.removeChild(ta)
      if (ok) message.success('已复制正文')
      else message.warning('复制失败，请手动全选复制')
    } catch { message.warning('复制失败，请手动全选复制') }
  }
}

watch(() => route.query.slot, (val) => {
  const s = typeof val === 'string' ? val : ''
  if (!s || s === selectedSlot.value || !prompts.value.some(p => p.slotKey === s)) return
  selectSlot(s)
})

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
          <div class="page-subtitle">统一管理全站运行时真实调用的系统提示词 · 版本历史完整留存，支持草稿试编与随时回滚</div>
        </div>
        <NSpace>
          <NButton secondary size="small" :loading="loading" @click="loadPrompts">刷新数据</NButton>
          <NButton secondary size="small" @click="router.push('/ai/studio')">去 AI 工坊配置模型密钥</NButton>
        </NSpace>
      </div>

      <NSpin :show="loading">
        <div class="pg-layout">
          <!-- 左栏：按业务域分组的槽位导航 -->
          <aside class="pg-sidebar">
            <div class="pg-search">
              <NInput v-model:value="keyword" size="small" clearable placeholder="搜索名称 / Key / 正文关键词…" />
            </div>
            <div class="pg-nav">
              <div v-for="g in groups" :key="g.code" class="pg-group">
                <div class="pg-group-head">
                  <NTag size="small" :type="g.tagType" :bordered="false">{{ g.label }}</NTag>
                  <span class="pg-muted">{{ g.items.length }} 个槽位</span>
                </div>
                <div
                  v-for="p in g.items"
                  :key="p.slotKey"
                  class="pg-slot"
                  :class="{ on: selectedSlot === p.slotKey }"
                  @click="selectSlot(p.slotKey)"
                >
                  <div class="pg-slot-top">
                    <strong class="pg-slot-title">{{ p.title }}</strong>
                    <span class="pg-ver">v{{ p.currentVersionNo }}</span>
                  </div>
                  <div class="pg-slot-bottom">
                    <span class="pg-key">{{ p.slotKey }}</span>
                    <span v-if="p.modifiedFromDefault" class="pg-mod-dot" title="与内置默认提示词不同">已改</span>
                  </div>
                </div>
              </div>
              <AppEmpty v-if="!groups.length && !loading" description="没有匹配的提示词槽位" size="small" />
            </div>
          </aside>

          <!-- 右栏：当前槽位工作区 -->
          <section v-if="current" class="pg-main">
            <div class="pg-card pg-head-card">
              <div class="pg-title-row">
                <div class="pg-title-left">
                  <h2 class="pg-title">{{ current.title }}</h2>
                  <NTag size="small" type="success" :bordered="false">生效中 v{{ current.currentVersionNo }}</NTag>
                  <NTag size="small" :type="tagKind(current.groupTagType)" :bordered="false">{{ current.groupLabel }}</NTag>
                  <NTag v-if="current.modifiedFromDefault" size="small" type="info" :bordered="false">已自定义</NTag>
                  <NTag v-else size="small" :bordered="false">同内置默认</NTag>
                </div>
                <NSpace size="small">
                  <NButton size="small" secondary @click="copyText(current.content)">复制正文</NButton>
                  <NButton v-if="current.modifiedFromDefault" size="small" secondary @click="startEdit(current.defaultContent)">按内置默认另存新版本</NButton>
                  <NButton size="small" type="primary" @click="startEdit()">编辑提示词</NButton>
                </NSpace>
              </div>

              <div class="pg-meta-grid">
                <div class="pg-meta-k">功能定位</div>
                <div class="pg-meta-v">{{ current.summary }}</div>
                <div class="pg-meta-k">真实消费方</div>
                <div class="pg-meta-v">
                  <div v-for="c in current.consumers" :key="c" class="pg-consumer-line">{{ c }}</div>
                </div>
                <div class="pg-meta-k">System 传入方式</div>
                <div class="pg-meta-v">
                  <NTag v-if="current.assemblyMode === 'verbatim'" size="tiny" type="success" :bordered="false">原样传入 · 无隐藏拼接</NTag>
                  <NTag v-else size="tiny" type="warning" :bordered="false">原样开头 + 程序拼接上下文</NTag>
                  <div class="pg-sub-text" style="margin-top:4px">{{ current.assemblyDesc }}</div>
                </div>
                <div class="pg-meta-k">User 消息构成</div>
                <div class="pg-meta-v">{{ current.userSpec }}</div>
              </div>

              <div class="pg-mode-bar">
                <NRadioGroup v-model:value="modeModel" size="small" type="button">
                  <NRadioButton value="view">查看当前生效正文</NRadioButton>
                  <NRadioButton value="edit">在线编辑（另存新版本）</NRadioButton>
                  <NRadioButton value="compare">版本差异对比</NRadioButton>
                </NRadioGroup>
                <span v-if="isDirty" class="pg-dirty-tip">● 有未保存的修改</span>
              </div>

              <!-- 查看 -->
              <div v-if="mode === 'view'" class="pg-pane">
                <pre class="pg-pre">{{ current.content }}</pre>
                <div class="pg-foot-meta">
                  共 {{ current.charCount }} 字 · 槽位 Key：<code>{{ current.slotKey }}</code>
                  <span v-if="current.updatedAt"> · 最近更新：{{ fmtT(current.updatedAt) }}<template v-if="current.updatedByName">（{{ current.updatedByName }}）</template></span>
                </div>
              </div>

              <!-- 编辑 -->
              <div v-else-if="mode === 'edit'" class="pg-pane">
                <NForm label-placement="top" size="small">
                  <div class="pg-edit-topgrid">
                    <NFormItem label="槽位显示名称（Key 不变）">
                      <NInput v-model:value="draftTitle" maxlength="120" show-count placeholder="输入易懂的槽位中文名" />
                    </NFormItem>
                    <NFormItem label="版本说明（记录本次改动原因，便于以后回溯）">
                      <NInput v-model:value="draftNote" maxlength="200" show-count placeholder="如：收紧禁止编造出处约束 / 优化 JSON 字段" />
                    </NFormItem>
                  </div>
                </NForm>
                <div class="pg-note-chips">
                  <span class="pg-muted">快捷说明：</span>
                  <NButton v-for="t in ['强化事实与防编造约束', '收紧 JSON 输出格式', '调整语气与详略', '恢复内置默认']" :key="t" size="tiny" quaternary secondary @click="t === '恢复内置默认' ? draftContent = current.defaultContent : quickNote(t)">
                    {{ t === '恢复内置默认' ? '将正文填为内置默认' : t }}
                  </NButton>
                </div>

                <div class="pg-editor-grid">
                  <div class="pg-editor-col">
                    <div class="pg-col-head">
                      <span>新正文编辑框（保存后该正文将作为此槽位的 system 提示词）</span>
                      <span class="pg-muted">{{ draftContent.length }} 字（较生效版 {{ draftCharsDelta >= 0 ? '+' : '' }}{{ draftCharsDelta }}）</span>
                    </div>
                    <NInput
                      v-model:value="draftContent"
                      type="textarea"
                      class="pg-editor"
                      :autosize="{ minRows: 16, maxRows: 32 }"
                      placeholder="输入完整提示词正文…"
                    />
                  </div>
                  <div class="pg-editor-col">
                    <div class="pg-col-head">
                      <span>对照：当前生效 v{{ current.currentVersionNo }}（只读）</span>
                      <span class="pg-muted">{{ current.charCount }} 字</span>
                    </div>
                    <pre class="pg-pre pg-pre-ref">{{ current.content }}</pre>
                  </div>
                </div>

                <div class="pg-save-bar">
                  <span class="pg-muted">提示：「仅保存草稿」只新增未启用版本，线上不变；「保存并立即启用」才会替换线上提示词。</span>
                  <NSpace size="small" wrap>
                    <NButton size="small" :disabled="saving" @click="cancelEdit">取消编辑</NButton>
                    <NButton size="small" secondary :loading="saving" @click="doSave(false)">仅保存草稿（不启用）</NButton>
                    <NButton size="small" type="primary" :loading="saving" @click="confirmSaveActive">保存并立即启用</NButton>
                  </NSpace>
                </div>
              </div>

              <!-- 对比 -->
              <div v-else-if="mode === 'compare'" class="pg-pane">
                <div class="pg-compare-bar">
                  <NSelect v-model:value="compareBaseKey" size="small" :options="versionOptions" style="min-width: 240px; flex: 1" />
                  <span class="pg-muted">对比</span>
                  <NSelect v-model:value="compareTargetKey" size="small" :options="versionOptions" style="min-width: 240px; flex: 1" />
                  <NCheckbox :checked="compactSame" @update:checked="(v: boolean) => compactSame = v">折叠相同行</NCheckbox>
                </div>
                <div class="pg-diff-stat">
                  <template v-if="diffResult.add || diffResult.del">
                    <span class="pg-stat-add">+{{ diffResult.add }} 行新增</span>
                    <span class="pg-stat-del">-{{ diffResult.del }} 行删除</span>
                  </template>
                  <span v-if="!diffResult.add && !diffResult.del" class="pg-muted">两份正文完全一致</span>
                  <span class="pg-muted">（左侧为基准版，绿色为对比版新增行、红色为对比版缺少/删除行）</span>
                </div>
                <div class="pg-diff-box">
                  <div v-for="(r, idx) in diffResult.rows" :key="idx" class="pg-diff-line" :class="'pg-diff-' + r.type">
                    <span class="pg-diff-sign">{{ r.type === 'add' ? '+' : r.type === 'del' ? '-' : r.type === 'sep' ? '···' : ' ' }}</span>
                    <span class="pg-diff-txt">{{ r.text }}</span>
                  </div>
                </div>
              </div>
            </div>

            <!-- 历史版本 -->
            <div class="pg-card pg-history-card">
              <div class="pg-hist-head">
                <div>
                  <strong style="font-size: 14.5px">历史版本（{{ current.versions.length }} 个）</strong>
                  <span class="pg-muted" style="margin-left: 10px">历史版本即回滚保障：先「正文」查看或「对比」，确认后再切回生效</span>
                </div>
                <NButton v-if="current.versions.length > 5" size="tiny" text type="primary" @click="showAllVersions = !showAllVersions">
                  {{ showAllVersions ? '收起部分' : `展开全部 ${current.versions.length} 个` }}
                </NButton>
              </div>
              <div class="pg-ver-list">
                <div v-for="v in visibleVersions" :key="v.id" class="pg-ver-row" :class="{ cur: v.isCurrent }">
                  <div class="pg-ver-main">
                    <div class="pg-ver-line1">
                      <strong class="pg-ver-no">v{{ v.versionNo }}</strong>
                      <NTag v-if="v.isCurrent" size="tiny" type="success" :bordered="false">生效中</NTag>
                      <span v-if="!v.note" class="pg-muted">（未填写版本说明）</span>
                      <span v-else class="pg-ver-note">{{ v.note }}</span>
                    </div>
                    <div class="pg-muted pg-ver-sub">
                      {{ v.charCount }} 字 · {{ v.createdByName }} · {{ fmtT(v.createdAt) }}
                    </div>
                  </div>
                  <NSpace size="small" align="center" class="pg-ver-ops">
                    <NButton size="tiny" quaternary @click="openVersionView(v)">正文</NButton>
                    <NButton size="tiny" quaternary @click="compareVersion(v)">对比</NButton>
                    <NButton v-if="!v.isCurrent" size="tiny" secondary type="primary" @click="confirmActivate(current, v)">设为生效</NButton>
                  </NSpace>
                </div>
              </div>
            </div>
          </section>

          <NCard v-else-if="!loading" class="pg-card" :bordered="false">
            <AppEmpty description="未找到槽位数据" size="small" />
          </NCard>
        </div>
      </NSpin>

      <!-- 历史版本正文预览弹窗 -->
      <NModal v-model:show="versionModalShow" preset="card" :title="viewVersion ? `提示词版本 v${viewVersion.versionNo}` : '版本正文'" style="width:min(900px,94vw)" :bordered="false">
        <template v-if="viewVersion && current">
          <NSpace size="small" align="center" style="margin-bottom: 10px" wrap>
            <NTag v-if="viewVersion.isCurrent" size="small" type="success" :bordered="false">当前生效版本</NTag>
            <NTag v-else size="small" :bordered="false">未在线上生效</NTag>
            <span class="pg-muted">{{ viewVersion.charCount }} 字 · {{ viewVersion.createdByName }} · {{ fmtT(viewVersion.createdAt) }}</span>
          </NSpace>
          <div class="pg-sub-text" style="margin-bottom:10px">版本说明：{{ viewVersion.note || '（无）' }}</div>
          <pre class="pg-pre pg-pre-modal">{{ viewVersion.content }}</pre>
          <div class="pg-modal-foot">
            <NButton size="small" secondary @click="copyText(viewVersion.content)">复制本版正文</NButton>
            <NSpace size="small">
              <NButton size="small" @click="compareVersion(viewVersion)">与当前生效对比</NButton>
              <NButton size="small" secondary @click="versionModalShow = false; startEdit(viewVersion.content, viewVersion.versionNo)">以此版本为底稿编辑</NButton>
              <NButton v-if="!viewVersion.isCurrent" size="small" type="primary" @click="confirmActivate(current, viewVersion)">设为生效版本</NButton>
            </NSpace>
          </div>
        </template>
      </NModal>
    </template>
  </div>
</template>

<style scoped>
.pg-layout { display: grid; grid-template-columns: 290px minmax(0, 1fr); gap: 16px; align-items: start; }
.pg-sidebar { position: sticky; top: 64px; max-height: calc(100vh - 88px); display: flex; flex-direction: column; background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 12px; box-shadow: var(--shadow-paper); overflow: hidden; }
.pg-search { padding: 10px; border-bottom: 1px solid var(--border-soft); flex-shrink: 0; }
.pg-nav { overflow-y: auto; padding: 10px; display: flex; flex-direction: column; gap: 12px; }
.pg-group-head { display: flex; align-items: center; justify-content: space-between; padding: 2px 2px 8px; }
.pg-slot { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 9px; margin-bottom: 6px; cursor: pointer; background: var(--paper-card); transition: border-color .15s ease, background-color .15s ease; }
.pg-slot:hover { background: var(--paper-bg-soft); border-color: var(--brand-border); }
.pg-slot.on { border-color: var(--brand); background: var(--brand-soft); }
.pg-slot-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.pg-slot-title { font-size: 13.5px; color: var(--ink-primary); font-weight: 600; line-height: 1.45; }
.pg-ver { font-size: 12px; color: var(--ink-muted); flex-shrink: 0; }
.pg-slot-bottom { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-top: 5px; }
.pg-key { font-family: ui-monospace, Consolas, monospace; font-size: 11.5px; color: var(--ink-muted); }
.pg-mod-dot { font-size: 11px; color: var(--brand); }

.pg-card { background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 12px; box-shadow: var(--shadow-paper); }
.pg-head-card { padding: 20px 22px; }
.pg-title-row { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.pg-title-left { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.pg-title { font-size: 18px; margin: 0; color: var(--ink-primary); font-family: var(--font-serif); }

.pg-meta-grid { display: grid; grid-template-columns: 106px minmax(0, 1fr); gap: 8px 14px; margin-top: 16px; padding: 14px 16px; border-radius: 10px; background: var(--paper-bg-soft); font-size: 12.5px; line-height: 1.7; }
.pg-meta-k { color: var(--ink-muted); font-weight: 600; white-space: nowrap; }
.pg-meta-v { color: var(--ink-primary); word-break: break-word; }
.pg-consumer-line { position: relative; padding-left: 12px; }
.pg-consumer-line::before { content: ''; position: absolute; left: 0; top: .72em; width: 4px; height: 4px; border-radius: 50%; background: var(--brand); }

.pg-mode-bar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: 18px; padding-bottom: 12px; border-bottom: 1px solid var(--border-soft); }
.pg-dirty-tip { font-size: 12.5px; color: var(--st-part-text); }
.pg-pane { margin-top: 14px; }
.pg-pre { margin: 0; white-space: pre-wrap; word-break: break-word; font-family: inherit; font-size: 13.5px; line-height: 1.8; background: var(--paper-bg-soft); color: var(--ink-primary); padding: 16px 18px; border-radius: 10px; max-height: 52vh; overflow-y: auto; }
.pg-pre-ref { height: 100%; max-height: 60vh; min-height: 320px; box-sizing: border-box; font-size: 12.5px; line-height: 1.75; }
.pg-pre-modal { max-height: 56vh; }
.pg-foot-meta { margin-top: 10px; font-size: 12px; color: var(--ink-muted); }
.pg-foot-meta code { font-family: ui-monospace, Consolas, monospace; }

.pg-edit-topgrid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.6fr); gap: 12px; }
.pg-note-chips { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; margin: -4px 0 12px; }
.pg-editor-grid { display: grid; grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr); gap: 14px; align-items: stretch; }
.pg-editor-col { display: flex; flex-direction: column; min-width: 0; }
.pg-col-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; font-size: 12px; color: var(--ink-secondary); margin-bottom: 6px; flex-wrap: wrap; }
.pg-editor :deep(textarea) { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 13px; line-height: 1.75; }
.pg-save-bar { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; margin-top: 16px; padding-top: 14px; border-top: 1px solid var(--border-soft); font-size: 12px; }

.pg-compare-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.pg-diff-stat { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; font-size: 12px; margin: 10px 0 8px; }
.pg-stat-add { color: var(--st-right-text); font-weight: 600; }
.pg-stat-del { color: var(--st-wrong-text); font-weight: 600; }
.pg-diff-box { border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-bg-soft); max-height: 56vh; overflow: auto; padding: 6px 0; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12.5px; line-height: 1.7; }
.pg-diff-line { display: flex; align-items: flex-start; padding: 1px 12px; gap: 10px; white-space: pre-wrap; word-break: break-word; }
.pg-diff-sign { width: 16px; flex-shrink: 0; text-align: center; user-select: none; font-weight: 700; }
.pg-diff-txt { flex: 1; min-width: 0; font-family: inherit; color: var(--ink-primary); }
.pg-diff-add { background: var(--st-right-bg); }
.pg-diff-add .pg-diff-sign { color: var(--st-right-text); }
.pg-diff-del { background: var(--st-wrong-bg); }
.pg-diff-del .pg-diff-sign { color: var(--st-wrong-text); }
.pg-diff-sep { background: var(--paper-card); color: var(--ink-muted); font-size: 11.5px; justify-content: center; padding: 4px 12px; }
.pg-diff-sep .pg-diff-txt { color: var(--ink-muted); text-align: center; }

.pg-history-card { margin-top: 16px; padding: 16px 20px; }
.pg-hist-head { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 10px; }
.pg-ver-list { display: flex; flex-direction: column; gap: 8px; }
.pg-ver-row { display: flex; justify-content: space-between; align-items: center; gap: 12px; padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 9px; background: var(--paper-card); flex-wrap: wrap; }
.pg-ver-row.cur { border-color: var(--brand-border); background: var(--paper-bg-soft); }
.pg-ver-main { flex: 1; min-width: 220px; }
.pg-ver-line1 { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.pg-ver-no { color: var(--ink-primary); font-size: 14px; }
.pg-ver-note { font-size: 12.5px; color: var(--ink-secondary); word-break: break-word; }
.pg-ver-sub { font-size: 11.5px; margin-top: 3px; }

.pg-muted { color: var(--ink-muted); font-size: 12px; }
.pg-sub-text { color: var(--ink-secondary); font-size: 12px; line-height: 1.65; }
.pg-modal-foot { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: 14px; }

@media (max-width: 1080px) {
  .pg-editor-grid { grid-template-columns: 1fr; }
}
@media (max-width: 860px) {
  .pg-layout { grid-template-columns: 1fr; }
  .pg-sidebar { position: static; max-height: none; }
  .pg-nav { max-height: 300px; }
  .pg-edit-topgrid, .pg-meta-grid { grid-template-columns: 1fr; }
  .pg-meta-k { margin-top: 4px; }
}
</style>
