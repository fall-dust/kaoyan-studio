<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  NButton, NSpace, NTag, NModal, NInput, NSpin, NResult, NRadioGroup, NRadioButton,
  NSelect, NSwitch, NCheckbox, NForm, NFormItem, NCard, NDrawer, NDrawerContent, NAlert, NInputNumber, useMessage,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { aiApi } from '@/api'
import { useDanger } from '@/composables/useDanger'
import { useAuthStore } from '@/stores/auth'

const fragSyntaxHint = '{{frag:你的key}}'
const message = useMessage()
const { plainConfirm } = useDanger()
const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const canManage = computed(() => (auth.user?.permissions || []).includes('system:admin'))

type Mode = 'view' | 'edit' | 'compare'
type TagKind = 'default' | 'primary' | 'success' | 'warning' | 'error' | 'info'
type DiffRow = { type: 'same' | 'add' | 'del' | 'sep'; text: string }
type VarRow = { name: string; label: string; required: boolean; sample: string }

const prompts = ref<any[]>([])
const loading = ref(false)
const selectedSlot = ref('')
const mode = ref<Mode>('view')
const keyword = ref('')
const objectTypeFilter = ref<string>('all')
const groupFilter = ref<string>('all')

// 对象详情（含完整 versions / defaultContent / defaultUserTemplate）
const detail = ref<any>(null)
const detailLoading = ref(false)

// 编辑态
const draftContent = ref('')
const draftUserTemplate = ref('')
const draftVars = ref<VarRow[]>([])
const draftNote = ref('')
const editSnapshot = ref('')
const saving = ref(false)
const activeEditor = ref<'system' | 'user'>('system')
const sysWrapRef = ref<HTMLElement | null>(null)
const userWrapRef = ref<HTMLElement | null>(null)

// 对比态
const compareBaseKey = ref<string | number>('default')
const compareTargetKey = ref<string | number>('')
const compareField = ref<'system' | 'user'>('system')
const compactSame = ref(true)
const versionCache = ref<Record<number, any>>({})
const compareA = ref<{ content: string; userTemplate: string }>({ content: '', userTemplate: '' })
const compareB = ref<{ content: string; userTemplate: string }>({ content: '', userTemplate: '' })
let compareReqToken = 0

// 历史版本查看
const showAllVersions = ref(false)
const versionModalShow = ref(false)
const viewVersion = ref<any>(null)

// 新建对象弹窗
const createModalShow = ref(false)
const createSaving = ref(false)
const createForm = ref<any>({ objectType: 'CUSTOM', title: '', slotKey: '', groupSel: '', content: '', userTemplate: '', note: '' })

// 档案编辑弹窗
const metaModalShow = ref(false)
const metaSaving = ref(false)
const metaForm = ref<any>({})

// 复制弹窗
const dupModalShow = ref(false)
const dupSaving = ref(false)
const dupForm = ref({ slotKey: '', title: '' })

// 沙盒试运行抽屉
const sandboxShow = ref(false)
const sandboxUseDraft = ref(false)
const sandboxJsonMode = ref(false)
const sandboxVars = ref<Record<string, string>>({})
const sandboxImageUrls = ref('')
const sandboxRunning = ref(false)
const sandboxResult = ref<any>(null)
const sandboxTab = ref<'output' | 'system' | 'user' | 'reasoning'>('output')

const current = computed(() => prompts.value.find(p => p.slotKey === selectedSlot.value) || null)

const allGroups = computed(() => {
  const m = new Map<string, { groupCode: string; groupLabel: string; groupSort: number; groupTagType: TagKind; count: number }>()
  for (const p of prompts.value) {
    if (!m.has(p.groupCode)) {
      m.set(p.groupCode, { groupCode: p.groupCode, groupLabel: p.groupLabel, groupSort: p.groupSort, groupTagType: (p.groupTagType || 'default') as TagKind, count: 0 })
    }
    m.get(p.groupCode)!.count++
  }
  return Array.from(m.values()).sort((a, b) => a.groupSort - b.groupSort)
})

const groupOptions = computed(() =>
  allGroups.value.map(g => ({ label: g.groupLabel, value: g.groupCode }))
)

const groups = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return allGroups.value
    .filter(g => groupFilter.value === 'all' || g.groupCode === groupFilter.value)
    .map(g => ({
      ...g,
      items: prompts.value.filter(p => {
        if (p.groupCode !== g.groupCode) return false
        if (objectTypeFilter.value !== 'all' && p.objectType !== objectTypeFilter.value) return false
        if (kw) {
          const hay = [p.title, p.slotKey, p.summary, p.groupLabel, p.content, p.userTemplate].join(' ').toLowerCase()
          if (!hay.includes(kw)) return false
        }
        return true
      }),
    }))
    .filter(g => g.items.length > 0)
})

function tagKind(t: string): TagKind { return (['default', 'primary', 'success', 'warning', 'error', 'info'].includes(t) ? t : 'default') as TagKind }

function objectTypeLabel(p: any) {
  if (p.objectType === 'FRAGMENT') return p.isBuiltin ? '内置共享片段' : '自定义片段'
  if (p.objectType === 'RUNTIME') return '业务运行时对象'
  return '自定义提示词'
}

function snapshotOf() {
  return JSON.stringify({
    c: draftContent.value,
    u: draftUserTemplate.value,
    v: draftVars.value,
    n: draftNote.value,
  })
}

const isDirty = computed(() => mode.value === 'edit' && snapshotOf() !== editSnapshot.value)

const versionOptions = computed(() => {
  if (!current.value) return []
  const opts: { label: string; value: string | number }[] = [{ label: '内置默认模板（出厂基准）', value: 'default' }]
  const vs = detail.value?.versions || []
  for (const v of vs) {
    const shortNote = v.note ? ` · ${v.note.length > 20 ? v.note.slice(0, 20) + '…' : v.note}` : ''
    opts.push({ label: `v${v.versionNo}${v.isCurrent ? '（当前生效）' : ''}${shortNote}`, value: v.id })
  }
  return opts
})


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
  if (mode.value !== 'compare') return { rows: [] as DiffRow[], add: 0, del: 0 }
  const aText = compareField.value === 'system' ? compareA.value.content : compareA.value.userTemplate
  const bText = compareField.value === 'system' ? compareB.value.content : compareB.value.userTemplate
  const raw = diffLines(aText, bText)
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
  const vs = detail.value?.versions || []
  return showAllVersions.value ? vs : vs.slice(0, 6)
})

function extractTemplateVars(content: string, userTemplate: string): string[] {
  const re = /\{\{\s*([a-zA-Z_][a-zA-Z0-9_.:-]*)\s*\}\}/g
  const seen = new Set<string>()
  for (const text of [content || '', userTemplate || '']) {
    let m: RegExpExecArray | null
    while ((m = re.exec(text)) !== null) {
      if (!m[1].startsWith('frag:')) seen.add(m[1])
    }
  }
  return Array.from(seen)
}

const editConsistency = computed(() => {
  if (!current.value || current.value.objectType === 'FRAGMENT') return null
  const tplVars = extractTemplateVars(draftContent.value, draftUserTemplate.value)
  const defNames = new Set(draftVars.value.map(v => v.name.trim()).filter(Boolean))
  const missingInContract = tplVars.filter(n => !defNames.has(n))
  const unusedInTpl = draftVars.value.map(v => v.name.trim()).filter(n => n && !tplVars.includes(n))
  return { missingInContract, unusedInTpl }
})

function fmtT(s: any) { return s ? String(s).replace('T', ' ').slice(0, 19) : '' }

async function loadDetailById(id: number, fallback?: any) {
  detailLoading.value = true
  try {
    const d: any = await aiApi.promptDetail(id)
    detail.value = d
    const idx = prompts.value.findIndex(p => p.id === id)
    if (idx >= 0) prompts.value[idx] = { ...prompts.value[idx], ...d }
    return d
  } catch {
    if (fallback) detail.value = { ...fallback, versions: [] }
    return null
  } finally {
    detailLoading.value = false
  }
}

async function loadPrompts(keepSlot?: string) {
  if (!canManage.value) return
  loading.value = true
  try {
    prompts.value = await aiApi.prompts()
    const qSlot = keepSlot || (typeof route.query.slot === 'string' ? route.query.slot : '')
    const candidates = [selectedSlot.value, qSlot].filter(Boolean)
    const hit = candidates.find(k => prompts.value.some(p => p.slotKey === k))
    selectedSlot.value = hit || (prompts.value[0]?.slotKey || '')
    if (selectedSlot.value && route.query.slot !== selectedSlot.value) {
      router.replace({ query: { ...route.query, slot: selectedSlot.value } }).catch(() => {})
    }
    if (current.value) {
      await loadDetailById(current.value.id, current.value)
      initCompareDefaults()
    } else {
      detail.value = null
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
  if (updateQuery) router.replace({ query: { ...route.query, slot: key } }).catch(() => {})
  if (current.value) {
    loadDetailById(current.value.id, current.value).then(() => initCompareDefaults())
  }
}

function selectSlot(key: string) {
  if (key === selectedSlot.value) return
  if (isDirty.value) {
    plainConfirm('放弃未保存的编辑？', `「${current.value?.title}」有未保存为新版本的改动，切换对象会丢弃这些改动（不影响线上正在生效的版本）。`, () => applySlot(key), '放弃修改并切换')
    return
  }
  applySlot(key)
}

function initCompareDefaults() {
  if (!current.value) return
  compareBaseKey.value = current.value.modifiedFromDefault ? 'default' : (detail.value?.versions?.[1]?.id ?? 'default')
  compareTargetKey.value = current.value.currentVersionId ?? detail.value?.versions?.[0]?.id ?? 'default'
}

async function fetchVersionPair(key: string | number) {
  if (key === 'default') {
    return {
      content: current.value?.defaultContent ?? detail.value?.defaultContent ?? '',
      userTemplate: current.value?.objectType === 'FRAGMENT' ? '' : (detail.value?.defaultUserTemplate ?? current.value?.userTemplate ?? ''),
    }
  }
  const vid = Number(key)
  if (!versionCache.value[vid]) {
    const res: any = await aiApi.promptVersion(vid)
    versionCache.value = { ...versionCache.value, [vid]: res }
  }
  const v = versionCache.value[vid]
  return { content: v?.content || '', userTemplate: current.value?.objectType === 'FRAGMENT' ? '' : (v?.userTemplate || '') }
}

async function loadComparePair() {
  if (mode.value !== 'compare') return
  const myToken = ++compareReqToken
  try {
    const [a, b] = await Promise.all([fetchVersionPair(compareBaseKey.value), fetchVersionPair(compareTargetKey.value)])
    if (myToken !== compareReqToken) return
    compareA.value = a
    compareB.value = b
  } catch { /* 拦截器提示 */ }
}

function requestMode(next: Mode) {
  if (next === mode.value) return
  if (mode.value === 'edit' && next !== 'edit' && isDirty.value) {
    plainConfirm('放弃当前编辑内容？', '编辑框中的改动尚未保存为新版本，切换视图后会丢失这些未保存内容。', () => {
      mode.value = next
      if (next === 'compare') { initCompareDefaults(); loadComparePair() }
    }, '放弃并切换')
    return
  }
  if (next === 'edit' && current.value) {
    startEdit(current.value)
    return
  }
  mode.value = next
  if (next === 'compare') { initCompareDefaults(); loadComparePair() }
}

const modeModel = computed({
  get: () => mode.value,
  set: (v: Mode) => requestMode(v),
})

watch([compareBaseKey, compareTargetKey, compareField], () => { if (mode.value === 'compare') loadComparePair() })

function initDraftFrom(data: any, noteText = '') {
  draftContent.value = data.content || ''
  draftUserTemplate.value = current.value?.objectType === 'FRAGMENT' ? '' : (data.userTemplate || '')
  draftVars.value = (data.variables || []).map((v: any) => ({
    name: String(v.name || ''), label: String(v.label || ''), required: v.required !== false, sample: String(v.sample ?? ''),
  }))
  draftNote.value = noteText
  editSnapshot.value = snapshotOf()
}

function startEdit(base?: any, baseVersionNo?: number) {
  if (!current.value) return
  const src = base || current.value
  initDraftFrom(src, baseVersionNo !== undefined ? `基于 v${baseVersionNo} 调整：` : '')
  mode.value = 'edit'
}

function cancelEdit() {
  const leave = () => { mode.value = 'view' }
  if (isDirty.value) plainConfirm('放弃未保存的修改？', '确定退出编辑吗？未保存的内容不会生成新版本。', leave, '放弃并退出')
  else leave()
}

function addVarRow() {
  draftVars.value.push({ name: '', label: '', required: true, sample: '' })
}

function removeVarRow(idx: number) {
  draftVars.value.splice(idx, 1)
}

function syncVarsFromTemplate() {
  const names = extractTemplateVars(draftContent.value, current.value?.objectType === 'FRAGMENT' ? '' : draftUserTemplate.value)
  const exist = new Set(draftVars.value.map(v => v.name.trim()))
  let added = 0
  for (const n of names) {
    if (!exist.has(n)) {
      draftVars.value.push({ name: n, label: n, required: true, sample: '' })
      exist.add(n)
      added++
    }
  }
  message[added ? 'success' : 'info'](added ? `已从模板补充 ${added} 个未声明变量` : '模板中的占位变量均已在变量契约中声明')
}

function insertToken(where: 'system' | 'user', token: string) {
  activeEditor.value = where
  nextTick(() => {
    const wrap = where === 'user' ? userWrapRef.value : sysWrapRef.value
    const el = wrap?.querySelector('textarea') as HTMLTextAreaElement | null
    const field = where === 'user' ? draftUserTemplate : draftContent
    if (!el) { field.value += token; return }
    const s = el.selectionStart ?? field.value.length
    const e = el.selectionEnd ?? field.value.length
    field.value = field.value.slice(0, s) + token + field.value.slice(e)
    nextTick(() => {
      el.focus()
      el.setSelectionRange(s + token.length, s + token.length)
    })
  })
}

async function doSave(activate: boolean) {
  if (!current.value || saving.value) return
  if (!draftContent.value.trim()) { message.warning('提示词正文不能为空'); return }
  const cleanedVars = draftVars.value
    .map(v => ({ name: v.name.trim(), label: v.label.trim() || v.name.trim(), required: v.required, sample: v.sample }))
    .filter(v => v.name)
  for (const v of cleanedVars) {
    if (!/^[a-zA-Z_][a-zA-Z0-9_]{0,63}$/.test(v.name)) {
      message.warning(`变量名「${v.name}」不合法：需以字母或下划线开头，仅含字母数字下划线`)
      return
    }
  }
  saving.value = true
  try {
    const res: any = await aiApi.savePromptVersion(current.value.id, {
      content: draftContent.value,
      userTemplate: current.value.objectType === 'FRAGMENT' ? '' : draftUserTemplate.value,
      variables: cleanedVars,
      note: draftNote.value.trim() || (activate ? '手动保存并启用' : '手动保存草稿'),
      activate,
    })
    if (activate) message.success(`已保存并启用 v${res.versionNo}，全站对应调用立即生效`)
    else message.success(`已保存为草稿 v${res.versionNo}，线上仍使用 v${current.value.currentVersionNo}，可在历史版本中启用`)
    mode.value = 'view'
    await loadPrompts(current.value.slotKey)
  } catch { /* 拦截器统一提示 */ } finally {
    saving.value = false
  }
}

function confirmSaveActive() {
  if (!current.value) return
  plainConfirm(
    '保存并立即启用新版本？',
    `将为「${current.value.title}」生成新版本（System ${draftContent.value.length} 字${current.value.objectType !== 'FRAGMENT' ? `，User 模板 ${draftUserTemplate.value.length} 字` : ''}），保存后立即替换线上正在使用的提示词。历史版本保留可随时回滚。`,
    () => doSave(true),
    '保存并立即启用',
  )
}

function confirmActivate(p: any, v: any) {
  if (v.isCurrent || v.id === p.currentVersionId) return
  plainConfirm(
    `切换生效版本到 v${v.versionNo}？`,
    `确定将「${p.title}」从当前 v${p.currentVersionNo} 切换为 v${v.versionNo} 吗？切换后全站对应 AI 功能立即使用该版本（System + User 模板 + 变量契约）。`,
    async () => {
      await aiApi.activatePromptVersion(v.id)
      message.success(`已切换「${p.title}」到 v${v.versionNo}`)
      versionModalShow.value = false
      await loadPrompts(p.slotKey)
    },
    '确认切换',
  )
}

async function openVersionView(v: any) {
  viewVersion.value = { ...v, content: '加载中…', userTemplate: '' }
  versionModalShow.value = true
  try {
    const full: any = await aiApi.promptVersion(v.id)
    versionCache.value = { ...versionCache.value, [full.id]: full }
    if (viewVersion.value?.id === v.id) viewVersion.value = { ...v, ...full }
  } catch { viewVersion.value = v }
}

function compareVersion(v: any) {
  if (!current.value) return
  compareBaseKey.value = v.id
  compareTargetKey.value = current.value.currentVersionId
  versionModalShow.value = false
  mode.value = 'compare'
  loadComparePair()
}

function hashStr(s: string): number {
  let h = 0
  for (let i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0
  return Math.abs(h)
}

function resolveGroup(groupSel: string) {
  const hit = allGroups.value.find(g => g.groupCode === groupSel || g.groupLabel === groupSel)
  if (hit) return { groupCode: hit.groupCode, groupLabel: hit.groupLabel, groupSort: hit.groupSort }
  const label = groupSel.trim() || '自定义'
  return { groupCode: `grp_${hashStr(label).toString(36)}`, groupLabel: label, groupSort: 90 }
}

function openCreate() {
  const firstCustom = allGroups.value.find(g => g.groupCode.startsWith('custom') || g.groupCode.startsWith('grp_')) || allGroups.value[0]
  createForm.value = { objectType: 'CUSTOM', title: '', slotKey: '', groupSel: firstCustom ? firstCustom.groupCode : '自定义', content: '', userTemplate: '', note: '' }
  createModalShow.value = true
}

async function submitCreate() {
  const f = createForm.value
  if (!f.title.trim()) { message.warning('请填写提示词名称'); return }
  if (!/^[a-z][a-z0-9_]{2,63}$/.test(f.slotKey.trim())) { message.warning('slotKey 需小写字母开头，含小写字母/数字/下划线（3–64 位）'); return }
  if (!f.content.trim()) { message.warning('正文不能为空'); return }
  createSaving.value = true
  try {
    const g = resolveGroup(f.groupSel)
    const created: any = await aiApi.createPromptObject({
      slotKey: f.slotKey.trim(), objectType: f.objectType, title: f.title.trim(), ...g,
      content: f.content, userTemplate: f.userTemplate || '', note: f.note.trim() || '初始创建版本', activate: true,
    })
    createModalShow.value = false
    message.success(`已创建提示词对象「${created.title}」并设为生效`)
    await loadPrompts(created.slotKey)
  } catch { /* 拦截器提示 */ } finally {
    createSaving.value = false
  }
}

function openMeta() {
  if (!current.value) return
  metaForm.value = {
    title: current.value.title,
    groupSel: current.value.groupCode,
    summary: current.value.summary,
    sortOrder: current.value.sortOrder,
    groupSort: current.value.groupSort,
    enabled: current.value.enabled,
    consumersText: (current.value.consumers || []).join('\n'),
    userSpec: current.value.userSpec || '',
    assemblyDesc: current.value.assemblyDesc || '',
  }
  metaModalShow.value = true
}

async function submitMeta() {
  const f = metaForm.value
  if (!f.title.trim()) { message.warning('名称不能为空'); return }
  metaSaving.value = true
  try {
    const g = resolveGroup(f.groupSel)
    const body: any = {
      title: f.title.trim(), ...g, summary: f.summary, sortOrder: f.sortOrder, enabled: f.enabled,
    }
    if (!current.value?.isBuiltin) {
      body.consumers = String(f.consumersText || '').split('\n').map((s: string) => s.trim()).filter(Boolean)
      body.userSpec = f.userSpec
      body.assemblyDesc = f.assemblyDesc
    }
    await aiApi.updatePromptMeta(current.value!.id, body)
    metaModalShow.value = false
    message.success('对象档案已更新')
    await loadPrompts(current.value!.slotKey)
  } catch { /* 拦截器提示 */ } finally {
    metaSaving.value = false
  }
}

async function toggleEnabled(enabled: boolean) {
  if (!current.value) return
  try {
    await aiApi.updatePromptMeta(current.value.id, { enabled })
    message.success(enabled ? '已启用该自定义提示词对象' : '已停用该自定义对象（业务运行时不再加载它）')
    await loadPrompts(current.value.slotKey)
  } catch { /* 拦截器提示 */ }
}

function openDup() {
  if (!current.value) return
  dupForm.value = { slotKey: `${current.value.slotKey}_copy`.slice(0, 50), title: `${current.value.title}（副本）` }
  dupModalShow.value = true
}

async function submitDup() {
  if (!dupForm.value.slotKey.trim() || !dupForm.value.title.trim()) { message.warning('请填写新标识与名称'); return }
  dupSaving.value = true
  try {
    const created: any = await aiApi.duplicatePromptObject(current.value!.id, dupForm.value)
    dupModalShow.value = false
    message.success(`已复制为自定义对象「${created.title}」`)
    await loadPrompts(created.slotKey)
  } catch { /* 拦截器提示 */ } finally {
    dupSaving.value = false
  }
}

function confirmRestoreDefault() {
  if (!current.value) return
  plainConfirm(
    '恢复内置默认模板？',
    `将以「${current.value.title}」的内置默认 System 正文与 User 模板新建一个版本并立即设为生效（不会删除历史版本，仍可随时切回）。`,
    async () => {
      const res: any = await aiApi.restorePromptDefault(current.value!.id)
      message.success(`已恢复内置默认并生效（v${res.versionNo}）`)
      mode.value = 'view'
      await loadPrompts(current.value!.slotKey)
    },
    '恢复并启用默认',
  )
}

function confirmDelete() {
  if (!current.value || !current.value.deletable) return
  plainConfirm(
    `永久删除「${current.value.title}」？`,
    `将同时删除该自定义对象的全部 ${current.value.versionCount} 个版本，操作不可撤销。线上其它模板均未引用它，可安全删除。`,
    async () => {
      const prevKey = current.value!.slotKey
      await aiApi.deletePromptObject(current.value!.id)
      message.success('已删除自定义提示词对象')
      selectedSlot.value = ''
      if (route.query.slot === prevKey) router.replace({ query: { ...route.query, slot: undefined } }).catch(() => {})
      await loadPrompts()
    },
    '确认永久删除',
  )
}

/* ---------------- 沙盒试运行 ---------------- */
function fillSampleVars(varDefs: VarRow[]) {
  const next: Record<string, string> = {}
  for (const v of varDefs) {
    next[v.name] = sandboxVars.value[v.name] !== undefined && sandboxVars.value[v.name] !== '' ? sandboxVars.value[v.name] : (v.sample || '')
  }
  sandboxVars.value = next
}

const activeSandboxVars = computed<VarRow[]>(() => {
  if (sandboxUseDraft.value) return draftVars.value
  return (current.value?.variables || []).map((v: any) => ({ name: v.name, label: v.label, required: v.required !== false, sample: v.sample || '' }))
})

function openSandbox() {
  if (!current.value) return
  if (mode.value !== 'edit') {
    initDraftFrom(current.value)
  }
  sandboxUseDraft.value = mode.value === 'edit'
  sandboxResult.value = null
  sandboxTab.value = 'output'
  fillSampleVars(activeSandboxVars.value)
  sandboxShow.value = true
}

function fillAllSamples() {
  const next: Record<string, string> = {}
  for (const v of activeSandboxVars.value) next[v.name] = v.sample || ''
  sandboxVars.value = next
  message.success('已按变量契约填入示例值')
}

async function runSandbox() {
  if (!current.value || sandboxRunning.value) return
  sandboxRunning.value = true
  sandboxResult.value = null
  try {
    const vars: Record<string, any> = {}
    for (const [k, v] of Object.entries(sandboxVars.value)) {
      if (k) vars[k] = v
    }
    const payload: any = {
      vars,
      jsonMode: sandboxJsonMode.value,
      imageUrls: sandboxImageUrls.value.split(/[\n,]/).map(s => s.trim()).filter(Boolean),
    }
    if (sandboxUseDraft.value) {
      payload.useDraft = true
      payload.slotKey = current.value.slotKey
      payload.content = draftContent.value
      payload.userTemplate = current.value.objectType === 'FRAGMENT' ? '' : draftUserTemplate.value
      payload.variables = draftVars.value.filter(v => v.name.trim()).map(v => ({ name: v.name.trim(), required: v.required }))
    } else {
      payload.id = current.value.id
    }
    const res: any = await aiApi.testRunPrompt(payload)
    sandboxResult.value = res
    sandboxTab.value = 'output'
    message.success(`试运行完成，耗时 ${res.elapsedMs} ms`)
  } catch { /* 拦截器提示 */ } finally {
    sandboxRunning.value = false
  }
}

async function copyText(text: string, label = '内容') {
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    message.success(`已复制${label}`)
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
      if (ok) message.success(`已复制${label}`)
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
          <div class="page-subtitle">提示词对象化治理 · System 正文 + User 模板 + 变量契约统一管理 · 支持共享片段复用、版本草稿/回滚、差异对比与沙盒试运行</div>
        </div>
        <NSpace>
          <NButton size="small" type="primary" @click="openCreate">+ 新建提示词对象</NButton>
          <NButton size="small" secondary :loading="loading" @click="loadPrompts(selectedSlot)">刷新</NButton>
          <NButton size="small" secondary @click="router.push('/ai/studio')">AI 工坊密钥</NButton>
        </NSpace>
      </div>

      <NSpin :show="loading">
        <div class="pg-layout">
          <!-- 左栏：对象导航 -->
          <aside class="pg-sidebar">
            <div class="pg-search">
              <NInput v-model:value="keyword" size="small" clearable placeholder="搜索名称 / Key / 正文…" />
              <div class="pg-filter-row">
                <NSelect v-model:value="objectTypeFilter" size="small" :options="[
                  { label: '全部类型', value: 'all' },
                  { label: '业务运行时对象', value: 'RUNTIME' },
                  { label: '共享片段', value: 'FRAGMENT' },
                  { label: '自定义提示词', value: 'CUSTOM' },
                ]" />
                <NSelect v-model:value="groupFilter" size="small" :options="[{ label: '全部分组', value: 'all' }, ...groupOptions.map(o => ({ label: o.label, value: o.value }))]" />
              </div>
            </div>
            <div class="pg-nav">
              <div v-for="g in groups" :key="g.groupCode" class="pg-group">
                <div class="pg-group-head">
                  <NTag size="small" :type="g.groupTagType" :bordered="false">{{ g.groupLabel }}</NTag>
                  <span class="pg-muted">{{ g.items.length }} 个</span>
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
                    <span class="pg-ver">{{ p.currentVersionNo ? 'v' + p.currentVersionNo : '未发布' }}</span>
                  </div>
                  <div class="pg-slot-bottom">
                    <span class="pg-key">{{ p.slotKey }}</span>
                    <span class="pg-badges">
                      <em v-if="!p.enabled" class="pg-badge warn">停用</em>
                      <em v-else-if="p.objectType === 'FRAGMENT'" class="pg-badge">片段</em>
                      <em v-else-if="p.objectType === 'CUSTOM'" class="pg-badge">自定义</em>
                      <em v-if="p.modifiedFromDefault" class="pg-badge brand">已改</em>
                    </span>
                  </div>
                </div>
              </div>
              <AppEmpty v-if="!groups.length && !loading" description="没有匹配的提示词对象" size="small" />
            </div>
          </aside>

          <!-- 右栏：对象工作区 -->
          <section v-if="current" class="pg-main">
            <div class="pg-card pg-head-card">
              <div class="pg-title-row">
                <div class="pg-title-left">
                  <h2 class="pg-title">{{ current.title }}</h2>
                  <NTag size="small" :type="tagKind(current.groupTagType)" :bordered="false">{{ current.groupLabel }}</NTag>
                  <NTag size="small" :bordered="false">{{ objectTypeLabel(current) }}</NTag>
                  <NTag v-if="current.enabled" size="small" type="success" :bordered="false">生效中 v{{ current.currentVersionNo }}</NTag>
                  <NTag v-else size="small" type="warning" :bordered="false">已停用</NTag>
                  <NTag v-if="current.isBuiltin" size="small" :type="current.modifiedFromDefault ? 'info' : 'default'" :bordered="false">
                    {{ current.modifiedFromDefault ? '已偏离内置默认' : '同内置默认' }}
                  </NTag>
                </div>
                <NSpace size="small" wrap>
                  <NButton size="small" secondary @click="openSandbox">沙盒试运行</NButton>
                  <NButton size="small" secondary @click="openMeta">编辑档案</NButton>
                  <NButton size="small" secondary @click="openDup">复制为自定义</NButton>
                  <NButton size="small" type="primary" @click="startEdit()">编辑模板 / 新建版本</NButton>
                </NSpace>
              </div>

              <div class="pg-slot-bar">
                <code class="pg-slot-code">{{ current.slotKey }}</code>
                <NButton size="tiny" text type="primary" @click="copyText(current.slotKey, '标识')">复制标识</NButton>
                <span class="pg-muted" v-if="current.updatedAt">更新于 {{ fmtT(current.updatedAt) }}<template v-if="current.updatedByName">（{{ current.updatedByName }}）</template></span>
                <span v-else />
              </div>

              <div class="pg-meta-grid">
                <div class="pg-meta-k">用途与定位</div>
                <div class="pg-meta-v">{{ current.summary || '（暂未填写用途说明，可点「编辑档案」补充）' }}</div>
                <div class="pg-meta-k">真实消费方 / 引用</div>
                <div class="pg-meta-v">
                  <div v-for="c in current.consumers" :key="c" class="pg-consumer-line">{{ c }}</div>
                  <div v-if="!(current.consumers || []).length" class="pg-muted">独立自定义对象，当前由管理员手工维护与试验</div>
                </div>
                <div class="pg-meta-k">AI 接口调用规范</div>
                <div class="pg-meta-v">
                  <NTag size="tiny" :type="current.assemblyMode === 'concat' ? 'warning' : current.assemblyMode === 'fragment' ? 'default' : 'success'" :bordered="false">
                    {{ current.assemblyMode === 'concat' ? '正文 + 程序上下文拼接' : current.assemblyMode === 'fragment' ? '片段原位展开' : '统一模板变量渲染' }}
                  </NTag>
                  <div class="pg-sub-text" style="margin-top:4px">{{ current.assemblyDesc }}</div>
                  <div v-if="current.userSpec" class="pg-sub-text" style="margin-top:2px">变量传入：{{ current.userSpec }}</div>
                </div>
              </div>

              <NAlert v-if="!current.deletable" type="info" :bordered="false" class="pg-del-reason" title="不可删除原因（由系统实时检查）">
                <div>{{ current.deleteReason }}</div>
              </NAlert>
              <NAlert v-else type="default" :bordered="false" class="pg-del-reason">
                <div class="pg-del-ok-row">
                  <span>这是未被其他模板引用的自定义对象，可安全删除（删除会连带清除其全部历史版本）。</span>
                  <NButton size="tiny" type="error" secondary @click="confirmDelete">删除此对象</NButton>
                </div>
              </NAlert>

              <div class="pg-mode-bar">
                <NRadioGroup v-model:value="modeModel" size="small" type="button">
                  <NRadioButton value="view">模板与变量</NRadioButton>
                  <NRadioButton value="edit">在线编辑新版本</NRadioButton>
                  <NRadioButton value="compare">版本对比</NRadioButton>
                </NRadioGroup>
                <div class="pg-sub-actions">
                  <NSpace v-if="!current.isBuiltin" size="small" align="center">
                    <span class="pg-muted">对象启用状态</span>
                    <NSwitch size="small" :value="current.enabled" @update:value="toggleEnabled" />
                  </NSpace>
                  <NButton v-if="current.isBuiltin && current.modifiedFromDefault" size="tiny" secondary @click="confirmRestoreDefault">恢复内置默认</NButton>
                  <span v-if="isDirty" class="pg-dirty-tip">● 有未保存的修改</span>
                </div>
              </div>

              <!-- 查看：System + User 模板 + 变量契约 -->
              <div v-if="mode === 'view'" class="pg-pane">
                <div class="pg-view-head">
                  <strong>{{ current.objectType === 'FRAGMENT' ? '片段正文（被引用时原位展开）' : 'System 提示词模板' }}</strong>
                  <NButton size="tiny" secondary @click="copyText(current.content, 'System 模板')">复制</NButton>
                </div>
                <pre class="pg-pre">{{ current.content }}</pre>

                <template v-if="current.objectType !== 'FRAGMENT'">
                  <div class="pg-view-head" style="margin-top:16px">
                    <strong>User 消息模板（规则与输出格式在这里统一治理，支持 &#123;&#123;变量&#125;&#125; 与 &#123;&#123;frag:片段key&#125;&#125;）</strong>
                    <NButton size="tiny" secondary @click="copyText(current.userTemplate, 'User 模板')">复制</NButton>
                  </div>
                  <pre class="pg-pre pg-pre-user">{{ current.userTemplate || '（空）' }}</pre>

                  <div class="pg-view-head" style="margin-top:16px">
                    <strong>变量契约（{{ (current.variables || []).length }} 项）</strong>
                    <span class="pg-muted">业务代码只传这些纯数据变量；声明 required 的变量缺失时系统会明确报错，绝不静默漏传</span>
                  </div>
                  <div class="pg-var-table">
                    <div class="pg-var-th">
                      <span>变量名</span><span>中文说明</span><span>必填</span><span>示例值</span>
                    </div>
                    <div v-for="v in current.variables || []" :key="v.name" class="pg-var-tr">
                      <code class="pg-code">{{ v.name }}</code>
                      <span>{{ v.label || '—' }}</span>
                      <NTag size="tiny" :type="v.required !== false ? 'warning' : 'default'" :bordered="false">{{ v.required !== false ? '必填' : '可选' }}</NTag>
                      <span class="pg-muted pg-ellipsis" :title="v.sample">{{ v.sample || '—' }}</span>
                    </div>
                    <div v-if="!(current.variables || []).length" class="pg-var-empty pg-muted">本对象当前版本无变量定义</div>
                  </div>
                </template>
              </div>

              <!-- 编辑新版本 -->
              <div v-else-if="mode === 'edit'" class="pg-pane">
                <NForm label-placement="top" size="small">
                  <NFormItem label="版本说明（记录本次改动原因，便于回溯）">
                    <NInput v-model:value="draftNote" maxlength="200" show-count placeholder="如：收紧 JSON 字段要求 / 调整通俗写作规范" />
                  </NFormItem>
                </NForm>

                <div class="pg-editor-stack">
                  <div class="pg-editor-col" ref="sysWrapRef">
                    <div class="pg-col-head">
                      <span><b>{{ current.objectType === 'FRAGMENT' ? '片段正文' : 'System 提示词模板' }}</b>（支持点击右侧变量胶囊插入占位符）</span>
                      <span class="pg-muted">{{ draftContent.length }} 字</span>
                    </div>
                    <NInput v-model:value="draftContent" type="textarea" class="pg-editor" :autosize="{ minRows: 8, maxRows: 24 }" @focus="activeEditor = 'system'" />
                    <div v-if="draftVars.length" class="pg-chip-row">
                      <span class="pg-muted">插入变量到光标处：</span>
                      <NButton v-for="v in draftVars.filter(x => x.name)" :key="'s' + v.name" size="tiny" quaternary secondary @click="insertToken('system', '{{' + v.name + '}}')">
                        {{ v.name }}
                      </NButton>
                    </div>
                  </div>

                  <div v-if="current.objectType !== 'FRAGMENT'" class="pg-editor-col" ref="userWrapRef">
                    <div class="pg-col-head">
                      <span><b>User 消息模板</b>（把输出格式、业务规则与片段引用集中在这里维护；纯数据填占位符）</span>
                      <span class="pg-muted">{{ draftUserTemplate.length }} 字</span>
                    </div>
                    <NInput v-model:value="draftUserTemplate" type="textarea" class="pg-editor" :autosize="{ minRows: 12, maxRows: 30 }" @focus="activeEditor = 'user'" />
                    <div class="pg-chip-row">
                      <span class="pg-muted">插入变量 / 共享片段：</span>
                      <NButton v-for="v in draftVars.filter(x => x.name)" :key="'u' + v.name" size="tiny" quaternary secondary @click="insertToken('user', '{{' + v.name + '}}')">
                        {{ v.name }}
                      </NButton>
                      <NButton v-for="p in prompts.filter(x => x.objectType === 'FRAGMENT')" :key="'frag' + p.slotKey" size="tiny" quaternary type="info" @click="insertToken(activeEditor, '{{frag:' + p.slotKey + '}}')">
                        片段:{{ p.title.replace(/^共享片段 · /, '') }}
                      </NButton>
                    </div>
                  </div>
                </div>

                <div v-if="current.objectType !== 'FRAGMENT'" class="pg-var-editor-box">
                  <div class="pg-view-head" style="margin-top:0">
                    <strong>变量契约编辑（{{ draftVars.length }} 项）</strong>
                    <NSpace size="small">
                      <NButton size="tiny" secondary @click="syncVarsFromTemplate">从模板提取变量</NButton>
                      <NButton size="tiny" type="primary" secondary @click="addVarRow">+ 添加变量</NButton>
                    </NSpace>
                  </div>
                  <NAlert v-if="editConsistency?.missingInContract.length" type="warning" :bordered="false" style="margin-bottom:8px">
                    模板中使用了尚未声明到契约的变量：<b>{{ editConsistency.missingInContract.join('、') }}</b>。点击「从模板提取变量」一键补齐（契约声明 required 后可在漏传时自动拦截）。
                  </NAlert>
                  <div v-if="editConsistency?.unusedInTpl.length" class="pg-muted" style="margin-bottom:8px">
                    提示：变量 {{ editConsistency.unusedInTpl.join('、') }} 暂未出现在上方模板正文中（若仅作为备注说明可保留）。
                  </div>
                  <div class="pg-var-edit-grid">
                    <div v-for="(v, idx) in draftVars" :key="idx" class="pg-var-edit-row">
                      <NInput v-model:value="v.name" size="small" placeholder="变量名 如 stem" />
                      <NInput v-model:value="v.label" size="small" placeholder="中文说明（必填校验报错与表单标签展示）" />
                      <NInput v-model:value="v.sample" size="small" placeholder="示例值（沙盒一键填入）" />
                      <NSwitch v-model:value="v.required" size="small" />
                      <NButton size="tiny" quaternary type="error" @click="removeVarRow(idx)">移除</NButton>
                    </div>
                    <div class="pg-var-edit-head pg-muted">
                      <span>变量名（英文标识）</span><span>用途说明</span><span>沙盒示例值</span><span style="text-align:center">必填</span><span />
                    </div>
                  </div>
                </div>

                <div class="pg-save-bar">
                  <span class="pg-muted">「保存草稿」只新增版本不影响线上；「保存并立即启用」立即替换运行时当前生效版本。</span>
                  <NSpace size="small" wrap>
                    <NButton size="small" :disabled="saving" @click="cancelEdit">取消编辑</NButton>
                    <NButton size="small" secondary :loading="saving" @click="doSave(false)">保存草稿（不启用）</NButton>
                    <NButton size="small" type="primary" :loading="saving" @click="confirmSaveActive">保存并立即启用</NButton>
                  </NSpace>
                </div>
              </div>

              <!-- 对比 -->
              <div v-else-if="mode === 'compare'" class="pg-pane">
                <div class="pg-compare-bar">
                  <NSelect v-model:value="compareBaseKey" size="small" :options="versionOptions" style="min-width: 230px; flex: 1" />
                  <span class="pg-muted">对比</span>
                  <NSelect v-model:value="compareTargetKey" size="small" :options="versionOptions" style="min-width: 230px; flex: 1" />
                </div>
                <div class="pg-compare-sub">
                  <NRadioGroup v-if="current.objectType !== 'FRAGMENT'" v-model:value="compareField" size="small" type="button">
                    <NRadioButton value="system">对比 System 模板</NRadioButton>
                    <NRadioButton value="user">对比 User 模板</NRadioButton>
                  </NRadioGroup>
                  <NCheckbox :checked="compactSame" @update:checked="(v: boolean) => compactSame = v">折叠相同行</NCheckbox>
                  <span class="pg-stat-add">+{{ diffResult.add }} 行</span>
                  <span class="pg-stat-del">-{{ diffResult.del }} 行</span>
                  <span v-if="!diffResult.add && !diffResult.del" class="pg-muted">（两份内容完全一致）</span>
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
                  <strong style="font-size: 14.5px">历史版本（{{ detail?.versions?.length || 0 }} 个）</strong>
                  <span class="pg-muted" style="margin-left: 10px">每个版本完整保存 System 正文、User 模板与变量契约，回滚即整套恢复</span>
                </div>
                <NButton v-if="(detail?.versions?.length || 0) > 6" size="tiny" text type="primary" @click="showAllVersions = !showAllVersions">
                  {{ showAllVersions ? '收起部分' : `展开全部 ${detail.versions.length} 个` }}
                </NButton>
              </div>
              <div class="pg-ver-list">
                <div v-for="v in visibleVersions" :key="v.id" class="pg-ver-row" :class="{ cur: v.isCurrent }">
                  <div class="pg-ver-main">
                    <div class="pg-ver-line1">
                      <strong class="pg-ver-no">v{{ v.versionNo }}</strong>
                      <NTag v-if="v.isCurrent" size="tiny" type="success" :bordered="false">生效中</NTag>
                      <NTag v-else size="tiny" :bordered="false">未在线上</NTag>
                      <span class="pg-ver-note">{{ v.note || '（未填写版本说明）' }}</span>
                    </div>
                    <div class="pg-muted pg-ver-sub">
                      System {{ v.charCount }} 字 · User {{ v.userCharCount }} 字 · {{ v.createdByName }} · {{ fmtT(v.createdAt) }}
                    </div>
                  </div>
                  <NSpace size="small" align="center" class="pg-ver-ops">
                    <NButton size="tiny" quaternary @click="openVersionView(v)">查看全文</NButton>
                    <NButton size="tiny" quaternary @click="compareVersion(v)">对比</NButton>
                    <NButton v-if="!v.isCurrent" size="tiny" secondary type="primary" @click="confirmActivate(current, v)">设为生效</NButton>
                  </NSpace>
                </div>
              </div>
            </div>
          </section>

          <NCard v-else-if="!loading" class="pg-card" :bordered="false">
            <AppEmpty description="请从左侧选择一个提示词对象，或点击右上角「新建提示词对象」" size="small" />
          </NCard>
        </div>
      </NSpin>

      <!-- 新建提示词对象 -->
      <NModal v-model:show="createModalShow" preset="card" title="新建提示词对象" style="width:min(760px,94vw)" :bordered="false">
        <NForm label-placement="top" size="small">
          <NFormItem label="对象类型">
            <NRadioGroup v-model:value="createForm.objectType" type="button">
              <NRadioButton value="CUSTOM">自定义提示词</NRadioButton>
              <NRadioButton value="FRAGMENT">共享规则片段</NRadioButton>
            </NRadioGroup>
            <div class="pg-muted" style="margin-top:6px; width:100%" v-text="createForm.objectType === 'FRAGMENT' ? ('片段可被其他模板的 ' + fragSyntaxHint + ' 原位引用；被引用期间系统会自动保护禁止删除并列出引用方。') : '自定义提示词可启停、可复制、未被引用时可删除；用于手工试验、沙盒调用或另存对比底稿。业务 RUNTIME 槽位必须与后端代码绑定，不支持凭空新建。'" />
          <div style="display:none"></div>
          </NFormItem>
          <div class="pg-grid-2">
            <NFormItem label="对象名称"><NInput v-model:value="createForm.title" maxlength="120" placeholder="例如：作文润色助手提示词" /></NFormItem>
            <NFormItem label="唯一标识 slotKey（不可与现有重复）">
              <NInput v-model:value="createForm.slotKey" placeholder="例如：essay_polish_prompt" />
            </NFormItem>
          </div>
          <NFormItem label="所属分组（可选已有分组，也可直接输入新分组名后回车）">
            <NSelect v-model:value="createForm.groupSel" filterable tag :options="groupOptions" placeholder="选择或输入分组名称" />
          </NFormItem>
          <NFormItem :label="createForm.objectType === 'FRAGMENT' ? '片段正文（被引用时原位展开的内容）' : 'System 提示词正文（角色设定与核心约束）'">
            <NInput v-model:value="createForm.content" type="textarea" :autosize="{ minRows: 5, maxRows: 12 }" />
          </NFormItem>
          <NFormItem v-if="createForm.objectType !== 'FRAGMENT'" label="User 消息模板（支持 {{变量}} 占位）">
            <NInput v-model:value="createForm.userTemplate" type="textarea" :autosize="{ minRows: 3, maxRows: 8 }" placeholder="例如：请处理以下文本：\n{{inputText}}" />
          </NFormItem>
          <NFormItem label="初始版本说明"><NInput v-model:value="createForm.note" maxlength="200" placeholder="初始创建版本" /></NFormItem>
        </NForm>
        <template #footer>
          <div style="display:flex; justify-content:flex-end; gap:8px">
            <NButton @click="createModalShow = false">取消</NButton>
            <NButton type="primary" :loading="createSaving" @click="submitCreate">创建并设为生效</NButton>
          </div>
        </template>
      </NModal>

      <!-- 编辑对象档案 -->
      <NModal v-model:show="metaModalShow" preset="card" :title="`编辑对象档案 · ${current?.title || ''}`" style="width:min(680px,94vw)" :bordered="false">
        <NForm label-placement="top" size="small">
          <div class="pg-grid-2">
            <NFormItem label="显示名称"><NInput v-model:value="metaForm.title" maxlength="120" /></NFormItem>
            <NFormItem label="所属分组（可选或输入新分组）">
              <NSelect v-model:value="metaForm.groupSel" filterable tag :options="groupOptions" />
            </NFormItem>
          </div>
          <div class="pg-grid-2">
            <NFormItem label="组内排序号（数字小排前）"><NInputNumber v-model:value="metaForm.sortOrder" :min="0" style="width:100%" /></NFormItem>
            <NFormItem label="分组排序号"><NInputNumber v-model:value="metaForm.groupSort" :min="0" style="width:100%" /></NFormItem>
          </div>
          <NFormItem label="用途与功能定位说明"><NInput v-model:value="metaForm.summary" type="textarea" :autosize="{ minRows: 2, maxRows: 4 }" /></NFormItem>
          <template v-if="!current?.isBuiltin">
            <NFormItem label="消费方 / 用途备注（每行一条，展示在档案卡中）"><NInput v-model:value="metaForm.consumersText" type="textarea" :autosize="{ minRows: 2, maxRows: 5 }" /></NFormItem>
            <NFormItem label="AI 调用拼装说明"><NInput v-model:value="metaForm.assemblyDesc" type="textarea" :autosize="{ minRows: 2, maxRows: 4 }" /></NFormItem>
            <NFormItem label="变量传入说明"><NInput v-model:value="metaForm.userSpec" type="textarea" :autosize="{ minRows: 1, maxRows: 3 }" /></NFormItem>
          </template>
        </NForm>
        <template #footer>
          <div style="display:flex; justify-content:flex-end; gap:8px">
            <NButton @click="metaModalShow = false">取消</NButton>
            <NButton type="primary" :loading="metaSaving" @click="submitMeta">保存档案</NButton>
          </div>
        </template>
      </NModal>

      <!-- 复制对象 -->
      <NModal v-model:show="dupModalShow" preset="card" title="复制为独立自定义对象" style="width:min(520px,94vw)" :bordered="false">
        <div class="pg-muted" style="margin-bottom:10px">将复制当前生效版本的 System 正文、User 模板与变量契约；新对象为独立自定义对象，修改它不会影响原对象。</div>
        <NForm label-placement="top" size="small">
          <NFormItem label="新对象名称"><NInput v-model:value="dupForm.title" maxlength="120" /></NFormItem>
          <NFormItem label="新唯一标识 slotKey"><NInput v-model:value="dupForm.slotKey" /></NFormItem>
        </NForm>
        <template #footer>
          <div style="display:flex; justify-content:flex-end; gap:8px">
            <NButton @click="dupModalShow = false">取消</NButton>
            <NButton type="primary" :loading="dupSaving" @click="submitDup">确认复制</NButton>
          </div>
        </template>
      </NModal>

      <!-- 历史版本全文弹窗 -->
      <NModal v-model:show="versionModalShow" preset="card" :title="viewVersion ? `提示词版本 v${viewVersion.versionNo}` : '版本全文'" style="width:min(920px,94vw)" :bordered="false">
        <template v-if="viewVersion && current">
          <NSpace size="small" align="center" style="margin-bottom: 10px" wrap>
            <NTag v-if="viewVersion.isCurrent" size="small" type="success" :bordered="false">当前生效版本</NTag>
            <NTag v-else size="small" :bordered="false">未在线上生效</NTag>
            <span class="pg-muted">{{ viewVersion.createdByName }} · {{ fmtT(viewVersion.createdAt) }}</span>
          </NSpace>
          <div class="pg-sub-text" style="margin-bottom:10px">版本说明：{{ viewVersion.note || '（无）' }}</div>
          <div class="pg-view-head"><strong>{{ current.objectType === 'FRAGMENT' ? '片段正文' : 'System 正文' }}</strong></div>
          <pre class="pg-pre pg-pre-modal">{{ viewVersion.content }}</pre>
          <template v-if="current.objectType !== 'FRAGMENT'">
            <div class="pg-view-head" style="margin-top:12px">
              <strong>User 模板</strong>
              <NTag v-if="viewVersion.userTemplateInherited" size="tiny" :bordered="false">历史老版本未单存模板，此处继承内置默认模板</NTag>
            </div>
            <pre class="pg-pre pg-pre-modal">{{ viewVersion.userTemplate }}</pre>
          </template>
          <div class="pg-modal-foot">
            <NButton size="small" secondary @click="copyText(viewVersion.content, '版本正文')">复制正文</NButton>
            <NSpace size="small" wrap>
              <NButton size="small" @click="compareVersion(viewVersion)">与当前生效对比</NButton>
              <NButton size="small" secondary @click="versionModalShow = false; startEdit({ content: viewVersion.content, userTemplate: viewVersion.userTemplate, variables: viewVersion.variables }, viewVersion.versionNo)">以此版本为底稿编辑</NButton>
              <NButton v-if="!viewVersion.isCurrent" size="small" type="primary" @click="confirmActivate(current, viewVersion)">设为生效版本</NButton>
            </NSpace>
          </div>
        </template>
      </NModal>

      <!-- 沙盒试运行抽屉 -->
      <NDrawer v-model:show="sandboxShow" :width="'min(960px, 96vw)'" placement="right" :native-scrollbar="false">
        <NDrawerContent :title="`沙盒试运行 · ${current?.title || ''}`" closable body-content-style="padding: 16px 20px;">
          <div class="sb-box">
            <div class="sb-toolbar">
              <NRadioGroup v-model:value="sandboxUseDraft" size="small" type="button" @update:value="fillSampleVars(activeSandboxVars)">
                <NRadioButton :value="false">当前生效版 v{{ current?.currentVersionNo }}</NRadioButton>
                <NRadioButton :value="true">使用草稿模板</NRadioButton>
              </NRadioGroup>
              <NSpace size="small" align="center">
                <NCheckbox v-model:checked="sandboxJsonMode">JSON 输出模式</NCheckbox>
                <NButton size="tiny" secondary @click="fillAllSamples">一键填示例值</NButton>
                <NButton size="tiny" type="primary" :loading="sandboxRunning" @click="runSandbox">运行模型测试</NButton>
              </NSpace>
            </div>
            <div class="pg-muted" style="margin-bottom:10px">试运行使用你在「AI 工坊」自己的私有激活密钥；左侧修改的是纯数据变量值，点击运行后先由后端统一渲染双模板与共享片段，再把真实结果展示在下方。</div>

            <div v-if="sandboxUseDraft" class="sb-draft-edit">
              <NForm label-placement="top" size="small">
                <div class="pg-grid-2">
                  <NFormItem label="草稿 System 模板（此处临时调整仅用于本次试运行，不落库）">
                    <NInput v-model:value="draftContent" type="textarea" :autosize="{ minRows: 4, maxRows: 10 }" class="pg-editor" />
                  </NFormItem>
                  <NFormItem v-if="current?.objectType !== 'FRAGMENT'" label="草稿 User 模板（临时调整，不落库）">
                    <NInput v-model:value="draftUserTemplate" type="textarea" :autosize="{ minRows: 4, maxRows: 10 }" class="pg-editor" />
                  </NFormItem>
                </div>
              </NForm>
            </div>

            <div class="pg-sub-text" style="font-weight:600; margin: 10px 0 8px">传入变量值（{{ activeSandboxVars.length }} 项）</div>
            <div class="sb-vars-grid">
              <NFormItem v-for="v in activeSandboxVars" :key="v.name" size="small" label-placement="left" :label="`${v.name} ${v.required ? '*' : ''}`" label-style="width: 140px; flex-shrink:0">
                <NInput v-model:value="sandboxVars[v.name]" type="textarea" :autosize="{ minRows: 1, maxRows: 4 }" :placeholder="v.label || '填入变量值'" />
              </NFormItem>
              <div v-if="!activeSandboxVars.length" class="pg-muted">本对象无占位变量，可直接运行。</div>
            </div>
            <NFormItem size="small" label-placement="left" label="可选图片 URL（逗号分隔）" label-style="width: 140px">
              <NInput v-model:value="sandboxImageUrls" size="tiny" placeholder="可选：需要视觉识别时填图片 URL，多个用逗号分隔" />
            </NFormItem>

            <template v-if="sandboxResult">
              <div class="pg-meta-grid" style="margin-top: 14px">
                <div class="pg-meta-k">调用结果</div>
                <div class="pg-meta-v">
                  模型 <code>{{ sandboxResult.model }}</code>（{{ sandboxResult.providerName }}） · 耗时 {{ sandboxResult.elapsedMs }} ms · finishReason={{ sandboxResult.finishReason }}
                </div>
              </div>
              <div class="pg-mode-bar" style="margin-top: 10px">
                <NRadioGroup v-model:value="sandboxTab" size="small" type="button">
                  <NRadioButton value="output">模型逐字产出</NRadioButton>
                  <NRadioButton value="system">实际发送 System 原文</NRadioButton>
                  <NRadioButton value="user">实际发送 User 原文</NRadioButton>
                  <NRadioButton value="reasoning">思考过程 reasoning</NRadioButton>
                </NRadioGroup>
                <NButton size="tiny" secondary @click="copyText(sandboxTab === 'output' ? sandboxResult.output : sandboxTab === 'system' ? sandboxResult.renderedSystem : sandboxTab === 'user' ? sandboxResult.renderedUser : sandboxResult.reasoning, '文本')">复制当前展示</NButton>
              </div>
              <pre class="pg-pre sb-result-pre">{{ sandboxTab === 'output' ? sandboxResult.output : sandboxTab === 'system' ? sandboxResult.renderedSystem : sandboxTab === 'user' ? sandboxResult.renderedUser : (sandboxResult.reasoning || '（模型未返回思考过程）') }}</pre>
            </template>
          </div>
        </NDrawerContent>
      </NDrawer>
    </template>
  </div>
</template>

<style scoped>
.pg-layout { display: grid; grid-template-columns: 300px minmax(0, 1fr); gap: 16px; align-items: start; }
.pg-sidebar { position: sticky; top: 64px; max-height: calc(100vh - 88px); display: flex; flex-direction: column; background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 12px; box-shadow: var(--shadow-paper); overflow: hidden; }
.pg-search { padding: 10px; border-bottom: 1px solid var(--border-soft); flex-shrink: 0; display: flex; flex-direction: column; gap: 8px; }
.pg-filter-row { display: grid; grid-template-columns: 1fr 1fr; gap: 6px; }
.pg-nav { overflow-y: auto; padding: 10px; display: flex; flex-direction: column; gap: 12px; }
.pg-group-head { display: flex; align-items: center; justify-content: space-between; padding: 2px 2px 8px; }
.pg-slot { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 9px; margin-bottom: 6px; cursor: pointer; background: var(--paper-card); transition: border-color .15s ease, background-color .15s ease; }
.pg-slot:hover { background: var(--paper-bg-soft); border-color: var(--brand-border); }
.pg-slot.on { border-color: var(--brand); background: var(--brand-soft); }
.pg-slot-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.pg-slot-title { font-size: 13.5px; color: var(--ink-primary); font-weight: 600; line-height: 1.45; }
.pg-ver { font-size: 12px; color: var(--ink-muted); flex-shrink: 0; }
.pg-slot-bottom { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-top: 5px; }
.pg-key { font-family: ui-monospace, Consolas, monospace; font-size: 11.5px; color: var(--ink-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pg-badges { display: inline-flex; gap: 4px; flex-shrink: 0; }
.pg-badge { font-style: normal; font-size: 10.5px; padding: 1px 5px; border-radius: 4px; background: var(--paper-bg-soft); color: var(--ink-muted); }
.pg-badge.brand { background: var(--brand-soft); color: var(--brand); }
.pg-badge.warn { background: var(--st-part-bg); color: var(--st-part-text); }

.pg-card { background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 12px; box-shadow: var(--shadow-paper); }
.pg-head-card { padding: 20px 22px; }
.pg-title-row { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.pg-title-left { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.pg-title { font-size: 18px; margin: 0; color: var(--ink-primary); font-family: var(--font-serif); }
.pg-slot-bar { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-top: 10px; flex-wrap: wrap; }
.pg-slot-code { font-family: ui-monospace, Consolas, monospace; font-size: 12px; background: var(--paper-bg-soft); color: var(--ink-secondary); padding: 2px 8px; border-radius: 6px; }

.pg-meta-grid { display: grid; grid-template-columns: 112px minmax(0, 1fr); gap: 8px 14px; margin-top: 12px; padding: 14px 16px; border-radius: 10px; background: var(--paper-bg-soft); font-size: 12.5px; line-height: 1.7; }
.pg-meta-k { color: var(--ink-muted); font-weight: 600; white-space: nowrap; }
.pg-meta-v { color: var(--ink-primary); word-break: break-word; min-width: 0; }
.pg-consumer-line { position: relative; padding-left: 12px; }
.pg-consumer-line::before { content: ''; position: absolute; left: 0; top: .72em; width: 4px; height: 4px; border-radius: 50%; background: var(--brand); }
.pg-del-reason { margin-top: 12px; }

.pg-mode-bar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: 18px; padding-bottom: 12px; border-bottom: 1px solid var(--border-soft); }
.pg-sub-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.pg-dirty-tip { font-size: 12.5px; color: var(--st-part-text); }
.pg-pane { margin-top: 14px; }
.pg-view-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; margin-bottom: 6px; font-size: 13px; color: var(--ink-primary); }
.pg-pre { margin: 0; white-space: pre-wrap; word-break: break-word; font-family: inherit; font-size: 13.5px; line-height: 1.8; background: var(--paper-bg-soft); color: var(--ink-primary); padding: 14px 16px; border-radius: 10px; max-height: 42vh; overflow-y: auto; }
.pg-pre-user { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12.5px; line-height: 1.7; }
.pg-pre-modal { max-height: 34vh; }
.pg-code { font-family: ui-monospace, Consolas, monospace; font-size: 12px; background: var(--paper-card); color: var(--brand); padding: 2px 6px; border-radius: 4px; border: 1px solid var(--border-soft); }

.pg-var-table { border: 1px solid var(--border-soft); border-radius: 9px; overflow: hidden; font-size: 12.5px; color: var(--ink-primary); }
.pg-var-th, .pg-var-tr { display: grid; grid-template-columns: 150px minmax(0, 1.4fr) 60px minmax(0, 1.6fr); gap: 10px; padding: 8px 12px; align-items: center; }
.pg-var-th { background: var(--paper-bg-soft); color: var(--ink-muted); font-weight: 600; font-size: 12px; }
.pg-var-tr { border-top: 1px solid var(--border-soft); }
.pg-ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pg-var-empty { padding: 14px; }

.pg-editor-stack { display: flex; flex-direction: column; gap: 14px; margin-top: 4px; }
.pg-editor-col { display: flex; flex-direction: column; min-width: 0; }
.pg-col-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; font-size: 12.5px; color: var(--ink-secondary); margin-bottom: 6px; flex-wrap: wrap; }
.pg-editor :deep(textarea) { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 13px; line-height: 1.75; }
.pg-chip-row { display: flex; flex-wrap: wrap; align-items: center; gap: 4px; margin-top: 6px; }

.pg-var-editor-box { margin-top: 16px; padding: 12px 14px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-bg-soft); }
.pg-var-edit-grid { display: flex; flex-direction: column; gap: 6px; }
.pg-var-edit-row, .pg-var-edit-head { display: grid; grid-template-columns: 150px minmax(0, 1.3fr) minmax(0, 1.2fr) 52px 46px; gap: 8px; align-items: center; }
.pg-var-edit-head { font-size: 11.5px; padding: 0 2px; order: -1; }
.pg-var-edit-head span:nth-child(4) { text-align: center; }
.pg-var-edit-row :deep(.n-switch) { justify-self: center; }

.pg-save-bar { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; margin-top: 16px; padding-top: 14px; border-top: 1px solid var(--border-soft); font-size: 12px; }
.pg-compare-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.pg-compare-sub { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; margin: 10px 0; font-size: 12px; }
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
.pg-diff-sep { background: var(--paper-card); font-size: 11.5px; justify-content: center; padding: 4px 12px; }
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

.pg-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.pg-del-ok-row { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; color: var(--ink-secondary); font-size: 12px; }
.pg-muted { color: var(--ink-muted); font-size: 12px; }
.pg-sub-text { color: var(--ink-secondary); font-size: 12px; line-height: 1.65; }
.pg-modal-foot { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: 14px; }

.sb-toolbar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 8px; }
.sb-draft-edit { background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: 10px; padding: 10px 12px 0; margin: 8px 0; }
.sb-vars-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(380px, 1fr)); gap: 4px 16px; }
.sb-vars-grid :deep(.n-form-item-label) { font-family: ui-monospace, Consolas, monospace; font-size: 12px; color: var(--ink-secondary); }
.sb-result-pre { max-height: 44vh; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12.5px; }

@media (max-width: 1180px) {
  .pg-var-th, .pg-var-tr { grid-template-columns: 120px minmax(0, 1fr) 52px minmax(0, 1fr); }
}
@media (max-width: 900px) {
  .pg-layout { grid-template-columns: 1fr; }
  .pg-sidebar { position: static; max-height: none; }
  .pg-nav { max-height: 300px; }
  .pg-meta-grid, .pg-grid-2 { grid-template-columns: 1fr; }
  .pg-var-edit-row { grid-template-columns: 1fr 1fr; }
  .pg-var-edit-head { display: none; }
}
</style>
