<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NInput, NModal, NSelect, NSpin, NSwitch, useMessage, useDialog } from 'naive-ui'
import {
  ChevronRight, FileText, FolderInput, FolderPlus, ListTree, Pencil, Plus, RefreshCw, Search, Share2, Trash2, Upload,
} from '@lucide/vue'
import { kbApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import AppEmpty from '@/components/AppEmpty.vue'
import MarkdownView from '@/components/MarkdownView.vue'
import MdEditor from '@/components/MdEditor.vue'
import KbHeader from './KbHeader.vue'
import { docStatus, fileKind, fmtBytes, fmtChars, fmtTime, normalizeDoc } from './format'

/**
 * 文档库：按 Windows 资源管理器的使用习惯组织——命令栏 + 地址面包屑 + 详细信息列表 + 右键菜单 + 拖拽。
 * 左树只负责定位文件夹，内容区同时显示「子文件夹 + 当前目录的文档」，双击进入/打开。
 */
const route = useRoute()
const router = useRouter()
const message = useMessage()
const dialog = useDialog()
const auth = useAuthStore()

const canPublic = computed(() => (auth.user?.permissions || []).includes('content:write'))
const asPublic = ref(false)

const loading = ref(false)
const docs = ref<any[]>([])
const total = ref(0)
const scope = ref<'all' | 'mine' | 'system' | 'shared'>('all')
const keyword = ref('')
const searching = computed(() => !!keyword.value.trim())

const current = ref<any>(null)
const chunks = ref<any[]>([])
const tab = ref<'read' | 'chunks' | 'edit'>('read')
const editTitle = ref('')
const editContent = ref('')
const saving = ref(false)

const showCreate = ref(false)
const newTitle = ref('')
const newContent = ref('')
const uploading = ref(false)
const fileInput = ref<HTMLInputElement | null>(null)
const folderInput = ref<HTMLInputElement | null>(null)
const uploadProgress = ref({ done: 0, total: 0 })
const uploadPercent = ref(0)
let pollTimer: number | null = null

/* ================= 文件夹树 ================= */
const folders = ref<any[]>([])
const selectedFolderId = ref<number | null>(null)
const expandedFolders = ref<Set<number>>(new Set())

const folderRows = computed(() => {
  const byParent = new Map<number, any[]>()
  for (const f of folders.value) {
    const p = Number(f.parentId || 0)
    if (!byParent.has(p)) byParent.set(p, [])
    byParent.get(p)!.push(f)
  }
  const rows: any[] = []
  const walk = (pid: number, depth: number) => {
    for (const f of byParent.get(pid) || []) {
      rows.push({ ...f, depth, hasChild: (byParent.get(f.id) || []).length > 0 })
      if (expandedFolders.value.has(Number(f.id))) walk(Number(f.id), depth + 1)
    }
  }
  walk(0, 0)
  return rows
})

const currentFolder = computed(() => folders.value.find(f => Number(f.id) === Number(selectedFolderId.value)) || null)

/** 地址栏面包屑：全部文档 › 一级 › 二级 */
const crumbs = computed(() => {
  const f = currentFolder.value
  if (!f) return []
  const parts = String(f.path || f.name || '').split('/').filter(Boolean)
  const out: Array<{ name: string; id: number }> = []
  let acc = ''
  for (const p of parts) {
    acc = acc ? `${acc}/${p}` : p
    const hit = folders.value.find(x => String(x.path) === acc)
    out.push({ name: p, id: hit ? Number(hit.id) : 0 })
  }
  return out
})

/* ================= 内容区（子文件夹 + 文档） ================= */
type Row = { kind: 'folder' | 'doc'; id: number; name: string; type: string; chunks: number; size: number; updated: any; raw: any }

const sortKey = ref<'name' | 'type' | 'chunks' | 'size' | 'updated'>('name')
const sortAsc = ref(true)

const focus = ref<{ kind: 'folder' | 'doc'; id: number } | null>(null)
const selectedDocIds = ref<Set<number>>(new Set())
let lastDocIndex = -1
const dropTarget = ref<number | 'root' | null>(null)

/** 后端按「本目录 + 全部子目录」返回，这里只保留直属文档，子文件夹单独成行，和资源管理器一致 */
const directDocs = computed(() => {
  // 共享给我 / 搜索结果不分文件夹归属，整批展示，避免文档落在别人的目录树里被过滤掉
  if (searching.value || scope.value === 'shared') return docs.value
  const cur = Number(selectedFolderId.value || 0)
  return docs.value.filter(d => Number(d.folderId || 0) === cur)
})

const childFolders = computed(() => {
  if (searching.value || scope.value === 'shared') return []
  const cur = Number(selectedFolderId.value || 0)
  return folders.value.filter(f => Number(f.parentId || 0) === cur)
})

const rows = computed<Row[]>(() => {
  const dir = sortAsc.value ? 1 : -1
  const cmp = (a: Row, b: Row) => {
    if (sortKey.value === 'name') return a.name.localeCompare(b.name, 'zh-CN') * dir
    if (sortKey.value === 'type') return a.type.localeCompare(b.type) * dir
    const num = (r: Row) => {
      if (sortKey.value === 'chunks') return r.chunks
      if (sortKey.value === 'size') return r.size
      if (sortKey.value === 'updated') {
        const t = r.updated ? new Date(String(r.updated).replace(' ', 'T')).getTime() : 0
        return Number.isNaN(t) ? 0 : t
      }
      return 0
    }
    return (num(a) - num(b)) * dir
  }
  const folderRowsOut: Row[] = childFolders.value.map(f => ({
    kind: 'folder', id: Number(f.id), name: f.name, type: '文件夹',
    chunks: Number(f.docCount || 0), size: 0, updated: null, raw: f,
  }))
  const docRowsOut: Row[] = directDocs.value.map(d => ({
    kind: 'doc', id: Number(d.id), name: d.title, type: fileKind(d.title, d.mime),
    chunks: Number(d.chunkCount || 0), size: Number(d.sizeBytes || 0), updated: d.updatedAt, raw: d,
  }))
  folderRowsOut.sort(cmp)
  docRowsOut.sort(cmp)
  return [...folderRowsOut, ...docRowsOut]
})

const docRowIds = computed(() => rows.value.filter(r => r.kind === 'doc').map(r => r.id))
const selectedCount = computed(() => selectedDocIds.value.size)

/** 当前单焦点：命令栏的重命名/删除按它判断作用对象（文件夹或单个文档） */
const focusFolder = computed(() => (focus.value?.kind === 'folder'
  ? folders.value.find(f => Number(f.id) === Number(focus.value?.id)) || null
  : null))
const focusDoc = computed(() => (focus.value?.kind === 'doc'
  ? docs.value.find(d => Number(d.id) === Number(focus.value?.id)) || null
  : null))

/* ================= 载入 ================= */
async function loadFolders() {
  try {
    folders.value = (await kbApi.folders()) || []
  } catch (e: any) {
    message.error(e?.message || '文件夹加载失败')
  }
}

async function loadList() {
  loading.value = true
  try {
    const res = await kbApi.docs({
      scope: scope.value,
      keyword: keyword.value,
      folderId: searching.value ? undefined : (selectedFolderId.value || undefined),
      page: 1,
      size: 100,
    })
    docs.value = res?.items || []
    total.value = res?.total || 0
  } catch (e: any) {
    message.error(e?.message || '文档列表加载失败')
  } finally {
    loading.value = false
  }
}

/* ================= 选择与打开 ================= */
function clearSelection() {
  focus.value = null
  selectedDocIds.value = new Set()
  lastDocIndex = -1
}

function selectRow(row: Row, e?: MouseEvent) {
  const ctrl = !!(e?.ctrlKey || e?.metaKey)
  const shift = !!e?.shiftKey
  if (row.kind === 'folder') {
    focus.value = { kind: 'folder', id: row.id }
    selectedDocIds.value = new Set()
    lastDocIndex = -1
    return
  }
  const set = new Set(ctrl ? selectedDocIds.value : new Set<number>())
  if (shift && lastDocIndex >= 0) {
    const idx = docRowIds.value.indexOf(row.id)
    if (idx >= 0) {
      const [from, to] = idx > lastDocIndex ? [lastDocIndex, idx] : [idx, lastDocIndex]
      docRowIds.value.slice(from, to + 1).forEach(id => set.add(id))
    }
  } else if (ctrl && set.has(row.id)) {
    set.delete(row.id)
  } else {
    set.add(row.id)
  }
  selectedDocIds.value = set
  focus.value = { kind: 'doc', id: row.id }
  lastDocIndex = docRowIds.value.indexOf(row.id)
  const hit = docs.value.find(d => Number(d.id) === row.id)
  if (hit) openDoc(hit.id, false)
}

/** 双击：文件夹进入下层；文档打开并写入地址（可分享/刷新） */
function openRow(row: Row) {
  if (row.kind === 'folder') {
    enterFolder(row.id)
    return
  }
  const hit = docs.value.find(d => Number(d.id) === row.id)
  if (hit) openDoc(hit.id, true)
}

async function enterFolder(id: number) {
  selectedFolderId.value = Number(id)
  keyword.value = ''
  const next = new Set(expandedFolders.value)
  let cur = folders.value.find(f => Number(f.id) === Number(id))
  while (cur && cur.parentId) {
    next.add(Number(cur.parentId))
    cur = folders.value.find(f => Number(f.id) === Number(cur!.parentId))
  }
  next.add(Number(id))
  expandedFolders.value = next
  clearSelection()
  await loadList()
}

async function goRoot() {
  selectedFolderId.value = null
  keyword.value = ''
  clearSelection()
  await loadList()
}

async function goUp() {
  const f = currentFolder.value
  if (!f) return
  if (f.parentId) await enterFolder(Number(f.parentId))
  else await goRoot()
}

function toggleFolder(f: any) {
  const id = Number(f.id)
  const next = new Set(expandedFolders.value)
  if (next.has(id)) next.delete(id)
  else next.add(id)
  expandedFolders.value = next
}

async function openDoc(id: number, pushUrl = true) {
  try {
    const [raw, cs] = await Promise.all([kbApi.doc(id), kbApi.chunks(id).catch(() => [])])
    const d = normalizeDoc(raw)
    current.value = d
    chunks.value = Array.isArray(cs) ? cs : []
    editTitle.value = d?.title || ''
    editContent.value = d?.contentMd || ''
    tab.value = 'read'
    if (pushUrl) router.replace(`/kb/docs/${id}`)
    if (d?.status === 'PARSING') startPoll()
  } catch (e: any) {
    message.error(e?.message || '文档读取失败')
  }
}

/* ================= 文件夹操作 ================= */
const folderModal = ref(false)
const folderModalMode = ref<'create' | 'rename'>('create')
const folderNameInput = ref('')
const folderTarget = ref<any>(null)

function newFolder(parentId?: number | null) {
  folderModalMode.value = 'create'
  folderTarget.value = parentId != null
    ? folders.value.find(f => Number(f.id) === Number(parentId))
    : currentFolder.value
  folderNameInput.value = ''
  folderModal.value = true
}

function renameFolder(f: any) {
  folderModalMode.value = 'rename'
  folderTarget.value = f
  folderNameInput.value = f.name
  folderModal.value = true
}

async function submitFolder() {
  const name = folderNameInput.value.trim()
  if (!name) {
    message.warning('请输入文件夹名')
    return
  }
  try {
    if (folderModalMode.value === 'create') {
      const parentId = folderTarget.value ? Number(folderTarget.value.id) : null
      const created = await kbApi.createFolder(parentId, name)
      if (parentId) {
        const next = new Set(expandedFolders.value)
        next.add(parentId)
        expandedFolders.value = next
      }
      await loadFolders()
      if (created?.id) selectedFolderId.value = Number(created.id)
      folderModal.value = false
      await loadList()
      message.success('文件夹已创建')
    } else {
      await kbApi.renameFolder(Number(folderTarget.value.id), name)
      await loadFolders()
      folderModal.value = false
      message.success('已重命名')
    }
  } catch (e: any) {
    message.error(e?.message || '操作失败')
  }
}

function removeFolder(f: any) {
  dialog.warning({
    title: '删除文件夹',
    content: `删除「${f.name}」会把它的子文件夹和里面所有文档一并删除，分块与 AI 引用同时失效，且不可恢复。`,
    positiveText: '全部删除',
    negativeText: '取消',
    onPositiveClick: async () => {
      try {
        const res = await kbApi.deleteFolder(Number(f.id))
        const deleted = Number(res?.deletedDocs || 0)
        const cur = currentFolder.value
        // 当前所在目录若在被删子树内，退回根目录
        if (cur && (String(cur.path) === String(f.path) || String(cur.path).startsWith(String(f.path) + '/'))) {
          selectedFolderId.value = null
        }
        if (Number(selectedFolderId.value) === Number(f.id)) selectedFolderId.value = null
        focus.value = null
        selectedDocIds.value = new Set()
        if (current.value) {
          const p = String(current.value.folderPath || '')
          if (p === String(f.path) || p.startsWith(String(f.path) + '/')) {
            current.value = null
            chunks.value = []
          }
        }
        await loadFolders()
        await loadList()
        message.success(deleted ? `已删除文件夹及其中的 ${deleted} 个文档` : '文件夹已删除')
      } catch (e: any) {
        message.error(e?.message || '删除失败')
      }
    },
  })
}

/* ================= 文档操作 ================= */
const moveModal = ref(false)
const moveTargetFolder = ref<number | null>(null)
const renameDocModal = ref(false)
const renameDocValue = ref('')
const renameDocTarget = ref<any>(null)

const folderOptions = computed(() => {
  const rows = folderRows.value
  return [{ label: '全部文档（根目录）', value: 0 }, ...rows.map(f => ({ label: `${'　'.repeat(f.depth)}${f.name}`, value: Number(f.id) }))]
})

function openMove() {
  if (!selectedDocIds.value.size) return
  moveTargetFolder.value = 0
  moveModal.value = true
}

async function submitMove() {
  const ids = Array.from(selectedDocIds.value)
  if (!ids.length) return
  try {
    for (const id of ids) {
      await kbApi.moveDoc(id, moveTargetFolder.value ? Number(moveTargetFolder.value) : null)
    }
    moveModal.value = false
    await loadFolders()
    await loadList()
    message.success(`已移动 ${ids.length} 个文档`)
  } catch (e: any) {
    message.error(e?.message || '移动失败')
  }
}

function openRenameDoc(d: any) {
  renameDocTarget.value = d
  renameDocValue.value = d.title
  renameDocModal.value = true
}

async function submitRenameDoc() {
  const name = renameDocValue.value.trim()
  if (!name) {
    message.warning('请输入名称')
    return
  }
  try {
    await kbApi.updateDoc(Number(renameDocTarget.value.id), { title: name })
    renameDocModal.value = false
    await loadList()
    if (Number(current.value?.id) === Number(renameDocTarget.value.id)) {
      current.value = normalizeDoc(await kbApi.doc(Number(renameDocTarget.value.id)))
    }
    message.success('已重命名')
  } catch (e: any) {
    message.error(e?.message || '重命名失败')
  }
}

async function reparseDoc(d: any) {
  try {
    const r = normalizeDoc(await kbApi.reparse(Number(d.id)))
    if (Number(current.value?.id) === Number(d.id)) {
      current.value = r
      chunks.value = await kbApi.chunks(Number(d.id)).catch(() => [])
    }
    await loadList()
    if (r?.status === 'PARSING') {
      message.success('已重新提交解析：将读取服务器保存的原文件（扫描版 PDF/图片会走 OCR），稍候自动刷新')
      startPoll()
    } else {
      message.success(`已重新解析，生成 ${r?.chunkCount ?? 0} 个分块`)
    }
  } catch (e: any) {
    message.error(e?.message || '重新解析失败')
  }
}

/* ================= 多用户协同：共享给我 / 共享授权 / 申请公开（切片 20） ================= */
const currentShared = computed(() => !!current.value && !current.value.mine && current.value.scopeType !== 'SYSTEM')
const partialImport = computed(() => String(current.value?.contentMd || '').startsWith('> 部分导入'))

const shareModal = ref(false)
const shareTarget = ref<any>(null)
const shareList = ref<any[]>([])
const shareOptions = ref<{ roles: any[]; users: any[] }>({ roles: [], users: [] })
const shareLoading = ref(false)
const shareSaving = ref(false)
const shareForm = ref<{ granteeType: 'USER' | 'ROLE'; granteeId: string; permission: 'READ' | 'WRITE' }>({
  granteeType: 'USER', granteeId: '', permission: 'READ',
})

const shareUserOptions = computed(() => (shareOptions.value.users || []).map((u: any) => ({
  label: `${u.displayName || u.username}（${u.username}）`, value: String(u.uid),
})))
const shareRoleOptions = computed(() => (shareOptions.value.roles || []).map((r: any) => ({
  label: `${r.name || r.code}（${r.code}）`, value: String(r.code),
})))

async function openShare(d: any) {
  shareTarget.value = d
  shareForm.value = { granteeType: 'USER', granteeId: '', permission: 'READ' }
  shareModal.value = true
  shareLoading.value = true
  try {
    const [opts, res] = await Promise.all([kbApi.shareOptions(), kbApi.shares(Number(d.id))])
    shareOptions.value = opts || { roles: [], users: [] }
    shareList.value = res?.items || []
  } catch (e: any) {
    message.error(e?.message || '共享信息加载失败')
  } finally {
    shareLoading.value = false
  }
}

async function addShare() {
  if (!shareTarget.value) return
  if (!shareForm.value.granteeId) {
    message.warning(shareForm.value.granteeType === 'USER' ? '请选择要共享的用户' : '请选择要共享的角色')
    return
  }
  shareSaving.value = true
  try {
    const res = await kbApi.addShare(Number(shareTarget.value.id), {
      granteeType: shareForm.value.granteeType,
      granteeId: shareForm.value.granteeId,
      permission: shareForm.value.permission,
    })
    shareList.value = res?.items || []
    shareForm.value.granteeId = ''
    message.success('已保存共享授权：对方刷新文档库即可看到这篇文档')
  } catch (e: any) {
    message.error(e?.message || '共享失败')
  } finally {
    shareSaving.value = false
  }
}

async function removeShare(s: any) {
  if (!shareTarget.value) return
  try {
    const res = await kbApi.removeShare(Number(shareTarget.value.id), Number(s.id))
    shareList.value = res?.items || []
    message.success('已撤销该共享')
  } catch (e: any) {
    message.error(e?.message || '撤销失败')
  }
}

const publishModal = ref(false)
const publishTarget = ref<any>(null)
const publishNote = ref('')
const publishSaving = ref(false)

function openPublishRequest(d: any) {
  publishTarget.value = d
  publishNote.value = ''
  publishModal.value = true
}

async function submitPublishRequest() {
  if (!publishTarget.value) return
  publishSaving.value = true
  try {
    await kbApi.requestPublish(Number(publishTarget.value.id), publishNote.value.trim() || undefined)
    publishModal.value = false
    message.success('已提交公开申请，内容管理员审核通过后会进入全站公共知识库')
  } catch (e: any) {
    message.error(e?.message || '申请失败')
  } finally {
    publishSaving.value = false
  }
}

function removeDocs(ids: number[]) {
  if (!ids.length) return
  dialog.warning({
    title: ids.length > 1 ? `删除 ${ids.length} 个文档` : '删除文档',
    content: '删除后其全部分块一并移除，AI 将不再引用。此操作不可撤销。',
    positiveText: '删除',
    negativeText: '取消',
    onPositiveClick: async () => {
      try {
        for (const id of ids) await kbApi.deleteDoc(id)
        if (ids.includes(Number(current.value?.id))) {
          current.value = null
          chunks.value = []
        }
        clearSelection()
        await loadList()
        message.success(`已删除 ${ids.length} 个文档`)
      } catch (e: any) {
        message.error(e?.message || '删除失败')
      }
    },
  })
}

/* ================= 右键菜单 ================= */
const ctx = ref<{ show: boolean; x: number; y: number; kind: 'blank' | 'folder' | 'doc'; target?: any }>({
  show: false, x: 0, y: 0, kind: 'blank',
})

function openCtx(e: MouseEvent, kind: 'blank' | 'folder' | 'doc', target?: Row) {
  e.preventDefault()
  if (kind !== 'blank') selectRow(target!, e)
  const box = (e.currentTarget as HTMLElement).closest('.content')?.getBoundingClientRect()
  ctx.value = {
    show: true,
    x: Math.min(e.clientX, (box?.right || window.innerWidth) - 190),
    y: Math.min(e.clientY, (box?.bottom || window.innerHeight) - 230),
    kind,
    target,
  }
}
function closeCtx() { ctx.value.show = false }

function ctxAction(action: string) {
  const t = ctx.value.target
  ctx.value.show = false
  if (action === 'new-folder') newFolder(ctx.value.kind === 'folder' ? t!.id : null)
  else if (action === 'upload') fileInput.value?.click()
  else if (action === 'import') folderInput.value?.click()
  else if (action === 'paste') showCreate.value = true
  else if (action === 'refresh') { loadFolders(); loadList() }
  else if (action === 'open-folder') enterFolder(t!.id)
  else if (action === 'rename-folder') renameFolder(t!.raw)
  else if (action === 'delete-folder') removeFolder(t!.raw)
  else if (action === 'open-doc') openRow(t!)
  else if (action === 'rename-doc') openRenameDoc(t!.raw)
  else if (action === 'move') openMove()
  else if (action === 'reparse') reparseDoc(t!.raw)
  else if (action === 'delete-doc') removeDocs(t!.kind === 'doc' ? Array.from(new Set([...selectedDocIds.value, t!.id])) : [])
}

/* ================= 键盘 ================= */
function onKeydown(e: KeyboardEvent) {
  const el = e.target as HTMLElement | null
  if (!el || el.closest('input, textarea, [contenteditable="true"], .n-modal, .n-drawer')) return
  if (ctx.value.show) {
    if (e.key === 'Escape') closeCtx()
    return
  }
  if (!focus.value && e.key !== 'Escape') return
  if (e.key === 'F2') {
    e.preventDefault()
    if (focus.value?.kind === 'folder') {
      const f = folders.value.find(x => Number(x.id) === focus.value!.id)
      if (f) renameFolder(f)
    } else if (focus.value?.kind === 'doc') {
      const d = docs.value.find(x => Number(x.id) === focus.value!.id)
      if (d) openRenameDoc(d)
    }
  } else if (e.key === 'Delete') {
    if (selectedDocIds.value.size) removeDocs(Array.from(selectedDocIds.value))
    else if (focus.value?.kind === 'folder') {
      const f = folders.value.find(x => Number(x.id) === focus.value!.id)
      if (f) removeFolder(f)
    }
  } else if (e.key === 'Enter') {
    const row = rows.value.find(r => r.kind === focus.value?.kind && r.id === focus.value?.id)
    if (row) openRow(row)
  } else if (e.key === 'Backspace') {
    e.preventDefault()
    goUp()
  } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'a') {
    e.preventDefault()
    selectedDocIds.value = new Set(docRowIds.value)
  }
}

/* ================= 上传 / 新建 ================= */
function relDir(file: File): string {
  const rel = (file as any).webkitRelativePath as string | undefined
  if (!rel) return ''
  const idx = rel.lastIndexOf('/')
  return idx > 0 ? rel.slice(0, idx) : ''
}

async function upload(files: FileList | null, keepFolder = false) {
  if (!files || !files.length) return
  const list = Array.from(files)
  uploading.value = true
  uploadProgress.value = { done: 0, total: list.length }
  let ok = 0
  let fail = 0
  try {
    for (const f of list) {
      uploadPercent.value = 0
      if (f.size > 500 * 1024 * 1024) {
        fail++
        message.error(`${f.name}：单个文件不能超过 500MB`)
        uploadProgress.value = { done: ok + fail, total: list.length }
        continue
      }
      try {
        await kbApi.uploadDoc(f, canPublic.value && asPublic.value ? 'SYSTEM' : 'USER', keepFolder ? relDir(f) : '', selectedFolderId.value,
          (p) => { uploadPercent.value = p })
        ok++
      } catch (e: any) {
        fail++
        message.error(`${f.name}：${e?.message || '上传失败'}`)
      }
      uploadProgress.value = { done: ok + fail, total: list.length }
    }
    await loadFolders()
    await loadList()
    if (fail) message.warning(`成功 ${ok} 个，失败 ${fail} 个`)
    else message.success(`已提交 ${ok} 个文件，后台正在解析分块`)
    startPoll()
  } finally {
    uploading.value = false
    uploadProgress.value = { done: 0, total: 0 }
    uploadPercent.value = 0
    if (fileInput.value) fileInput.value.value = ''
    if (folderInput.value) folderInput.value.value = ''
  }
}

function startPoll() {
  if (pollTimer) window.clearInterval(pollTimer)
  let ticks = 0
  pollTimer = window.setInterval(async () => {
    ticks++
    await loadList()
    if (current.value?.status === 'PARSING') {
      try {
        const d = normalizeDoc(await kbApi.doc(current.value.id))
        current.value = d
        editTitle.value = d.title
        if (d.status === 'READY') chunks.value = await kbApi.chunks(d.id)
      } catch { /* 解析中读取失败忽略 */ }
    }
    const parsing = docs.value.some(d => d.status === 'PARSING') || current.value?.status === 'PARSING'
    if (!parsing || ticks > 40) {
      if (pollTimer) window.clearInterval(pollTimer)
      pollTimer = null
    }
  }, 3000)
}

async function createDoc() {
  if (!newTitle.value.trim() || !newContent.value.trim()) {
    message.warning('请填写标题与正文')
    return
  }
  saving.value = true
  try {
    const d = normalizeDoc(await kbApi.createDoc({
      title: newTitle.value.trim(),
      contentMd: newContent.value,
      scope: canPublic.value && asPublic.value ? 'SYSTEM' : 'USER',
    }))
    showCreate.value = false
    newTitle.value = ''
    newContent.value = ''
    await loadList()
    await openDoc(d.id)
    message.success('文档已创建并完成分块')
  } catch (e: any) {
    message.error(e?.message || '创建失败')
  } finally {
    saving.value = false
  }
}

async function saveEdit() {
  if (!current.value) return
  saving.value = true
  try {
    const d = normalizeDoc(await kbApi.updateDoc(current.value.id, { title: editTitle.value.trim(), contentMd: editContent.value }))
    current.value = d
    chunks.value = await kbApi.chunks(d.id)
    tab.value = 'read'
    await loadList()
    message.success('已保存并重建分块')
  } catch (e: any) {
    message.error(e?.message || '保存失败')
  } finally {
    saving.value = false
  }
}

/* ================= 拖动移动（指针事件；文档与文件夹都支持） ================= */
const dragging = ref<{ kind: 'doc' | 'folder'; ids: number[]; name: string; x: number; y: number } | null>(null)
let suppressNavClick = false

/** 拖动浮标上的提示语，跟着投放目标变化 */
const dropHint = computed(() => {
  if (dropTarget.value === null) return '拖到文件夹上松开即可移动'
  if (dropTarget.value === 'root') return '移动到「全部文档」'
  const f = folders.value.find(x => Number(x.id) === Number(dropTarget.value))
  return `移动到「${f?.name || '文件夹'}」`
})

function onRowPointerDown(row: Row, e: PointerEvent) {
  if (e.button !== 0) return
  const ids = row.kind === 'doc'
    ? (selectedDocIds.value.has(row.id) ? Array.from(selectedDocIds.value) : [row.id])
    : [row.id]
  beginDrag(row.kind, ids, e, ids.length > 1 ? `${row.name} 等 ${ids.length} 项` : row.name)
}

/** 左树节点也可作为拖动源（拖动文件夹调整层级） */
function onNavPointerDown(f: any, e: PointerEvent) {
  if (e.button !== 0) return
  beginDrag('folder', [Number(f.id)], e, f.name)
}

function beginDrag(kind: 'doc' | 'folder', ids: number[], e: PointerEvent, name: string) {
  const start = { x: e.clientX, y: e.clientY }
  let moved = false

  const onMove = (ev: PointerEvent) => {
    if (!moved && Math.hypot(ev.clientX - start.x, ev.clientY - start.y) < 4) return
    if (!moved) {
      moved = true
      document.body.style.userSelect = 'none'
      document.body.classList.add('kb-dragging')
    }
    dragging.value = { kind, ids, name, x: ev.clientX, y: ev.clientY }
    // 命中测试：指针下的元素是否落在某个可投放的文件夹上
    const el = document.elementFromPoint(ev.clientX, ev.clientY) as HTMLElement | null
    const zone = el?.closest('[data-drop-folder]') as HTMLElement | null
    const raw = zone?.getAttribute('data-drop-folder')
    dropTarget.value = raw == null ? null : (raw === 'root' ? 'root' : Number(raw))
  }

  const onUp = async () => {
    window.removeEventListener('pointermove', onMove)
    window.removeEventListener('pointerup', onUp)
    document.body.style.userSelect = ''
    document.body.classList.remove('kb-dragging')
    const target = dropTarget.value
    const wasDrag = moved
    if (wasDrag) suppressNavClick = true
    dragging.value = null
    dropTarget.value = null
    if (wasDrag && target !== null && target !== undefined) await moveItems(kind, ids, target)
  }

  window.addEventListener('pointermove', onMove)
  window.addEventListener('pointerup', onUp)
}

async function moveItems(kind: 'doc' | 'folder', ids: number[], folderId: number | 'root') {
  const targetId = folderId === 'root' ? null : Number(folderId)
  const targetName = folderId === 'root'
    ? '全部文档'
    : (folders.value.find(f => Number(f.id) === targetId)?.name || '文件夹')
  if (kind === 'folder') {
    const self = folders.value.find(f => Number(f.id) === ids[0])
    if (self && targetId === Number(self.id)) return
    if (self && targetId !== null) {
      const t = folders.value.find(f => Number(f.id) === targetId)
      if (t && (String(t.path) === String(self.path) || String(t.path).startsWith(String(self.path) + '/'))) {
        message.warning('不能把文件夹移动到它自己的子文件夹里')
        return
      }
    }
  }
  try {
    for (const id of ids) {
      if (kind === 'folder') await kbApi.moveFolder(id, targetId)
      else await kbApi.moveDoc(id, targetId)
    }
    await loadFolders()
    await loadList()
    message.success(kind === 'folder'
      ? `已把文件夹移动到「${targetName}」`
      : `已移动 ${ids.length} 个文档到「${targetName}」`)
  } catch (e: any) {
    message.error(e?.message || '移动失败')
  }
}

async function moveDocs(ids: number[], folderId: number | 'root') {
  await moveItems('doc', ids, folderId)
}

/** 左树点击：点当前文件夹=收起/展开，点其它=进入并展开 */
async function onNavClick(f: any) {
  // 刚完成一次拖动时，浏览器仍会补一个 click，忽略它，避免拖完又跳进目标目录
  if (suppressNavClick) {
    suppressNavClick = false
    return
  }
  const id = Number(f.id)
  if (Number(selectedFolderId.value) === id && !searching.value) {
    toggleFolder(f)
    return
  }
  await enterFolder(id)
  if (f.hasChild) {
    const next = new Set(expandedFolders.value)
    next.add(id)
    expandedFolders.value = next
  }
}

const currentId = computed(() => (route.params.id ? Number(route.params.id) : null))

function sortBy(key: typeof sortKey.value) {
  if (sortKey.value === key) sortAsc.value = !sortAsc.value
  else {
    sortKey.value = key
    sortAsc.value = true
  }
}

watch(scope, loadList)
let searchTimer: number | null = null
watch(keyword, () => {
  if (searchTimer) window.clearTimeout(searchTimer)
  searchTimer = window.setTimeout(() => { loadList() }, 260)
})
onUnmounted(() => {
  if (pollTimer) window.clearInterval(pollTimer)
  if (searchTimer) window.clearTimeout(searchTimer)
  window.removeEventListener('click', closeCtx)
  window.removeEventListener('keydown', onKeydown)
})
onMounted(async () => {
  window.addEventListener('click', closeCtx)
  window.addEventListener('keydown', onKeydown)
  await loadFolders()
  await loadList()
  if (currentId.value && currentId.value > 0) {
    focus.value = { kind: 'doc', id: currentId.value }
    selectedDocIds.value = new Set([currentId.value])
    await openDoc(currentId.value, false)
  }
})
</script>

<template>
  <KbHeader title="文档库" description="像整理本地文件夹一样管理资料：新建文件夹、拖拽移动、双击打开；解析后按标题层级切块。">
    <template #actions>
      <NButton secondary @click="newFolder(null)">
        <template #icon><FolderPlus :size="15" /></template>新建文件夹
      </NButton>
      <NButton secondary @click="showCreate = true">
        <template #icon><Plus :size="15" /></template>粘贴新建
      </NButton>
      <NButton type="primary" :loading="uploading" @click="fileInput?.click()">
        <template #icon><Upload :size="15" /></template>上传文件
      </NButton>
    </template>

    <input ref="fileInput" type="file" hidden accept=".md,.markdown,.txt,.csv,.json,.html,.htm,.pdf,.docx,.png,.jpg,.jpeg,.webp,.bmp" multiple @change="upload(($event.target as HTMLInputElement).files)">
    <input ref="folderInput" type="file" hidden multiple webkitdirectory directory @change="upload(($event.target as HTMLInputElement).files, true)">

    <div class="explorer">
      <!-- 命令栏 -->
      <div class="cmdbar">
        <button class="cmd primary" @click="newFolder(null)"><FolderPlus :size="14" /><span>新建文件夹</span></button>
        <button class="cmd" @click="fileInput?.click()"><Upload :size="14" /><span>上传文件</span></button>
        <button class="cmd" @click="folderInput?.click()"><FolderInput :size="14" /><span>导入文件夹</span></button>
        <span class="cmd-sep" />
        <button class="cmd" :disabled="!selectedDocIds.size" @click="openMove()"><FolderInput :size="14" /><span>移动到</span></button>
        <button
          class="cmd" :disabled="!focus"
          @click="focusFolder ? renameFolder(focusFolder) : (focusDoc && openRenameDoc(focusDoc))"
        ><Pencil :size="14" /><span>重命名</span></button>
        <button class="cmd danger" :disabled="!selectedDocIds.size && !focusFolder" @click="selectedDocIds.size ? removeDocs(Array.from(selectedDocIds)) : (focusFolder && removeFolder(focusFolder))"><Trash2 :size="14" /><span>删除</span></button>
        <span class="cmd-sep" />
        <button class="cmd" :disabled="!currentFolder" @click="goUp"><ChevronRight :size="14" class="up" /><span>上一级</span></button>
        <button class="cmd" @click="loadFolders(); loadList()"><RefreshCw :size="14" :class="{ spin: loading }" /><span>刷新</span></button>
        <span class="cmd-grow" />
        <div class="seg">
          <button :class="{ on: scope === 'all' }" @click="scope = 'all'">全部</button>
          <button :class="{ on: scope === 'mine' }" @click="scope = 'mine'">我的</button>
          <button :class="{ on: scope === 'shared' }" @click="scope = 'shared'">共享给我</button>
          <button :class="{ on: scope === 'system' }" @click="scope = 'system'">公共</button>
        </div>
      </div>

      <!-- 地址栏 -->
      <div class="addrbar">
        <button class="crumb" :class="{ on: !selectedFolderId && !searching }" @click="goRoot">全部文档</button>
        <template v-for="c in crumbs" :key="c.id">
          <ChevronRight class="crumb-sep" :size="13" />
          <button class="crumb" :class="{ on: Number(selectedFolderId) === Number(c.id) }" @click="enterFolder(c.id)">{{ c.name }}</button>
        </template>
        <div class="addr-search">
          <Search :size="13" />
          <input v-model="keyword" placeholder="在当前范围搜索" />
        </div>
      </div>

      <!-- 主体 -->
      <div class="body">
        <!-- 导航窗格 -->
        <aside class="nav">
          <div
            class="nav-row root" :class="{ on: !selectedFolderId && !searching, drop: dropTarget === 'root' }"
            data-drop-folder="root"
            @click="goRoot"
            @contextmenu.prevent="openCtx($event, 'blank')"
          >
            <ListTree :size="13" /><span>全部文档</span>
          </div>
          <div
            v-for="f in folderRows" :key="f.id" class="nav-row"
            :class="{ on: !searching && Number(selectedFolderId) === Number(f.id), drop: dropTarget === Number(f.id), candidate: dragging && !dragging.ids.includes(Number(f.id)) }"
            :style="{ paddingLeft: 4 + f.depth * 14 + 'px' }"
            :data-drop-folder="f.id"
            @click="onNavClick(f)"
            @pointerdown="onNavPointerDown(f, $event)"
            @contextmenu.stop.prevent="openCtx($event, 'folder', { kind: 'folder', id: Number(f.id), name: f.name, type: '文件夹', chunks: f.docCount, size: 0, updated: null, raw: f })"
          >
            <button v-if="f.hasChild" class="nav-arrow" :class="{ open: expandedFolders.has(Number(f.id)) }" @click.stop="toggleFolder(f)">
              <ChevronRight :size="11" />
            </button>
            <span v-else class="nav-arrow" />
            <span class="nav-name">{{ f.name }}</span>
            <span class="nav-count">{{ f.docCount }}</span>
            <span class="nav-ops">
              <button title="在此新建子文件夹" @click.stop="newFolder(Number(f.id))"><FolderPlus :size="11" /></button>
              <button title="重命名" @click.stop="renameFolder(f)"><Pencil :size="11" /></button>
              <button title="删除" @click.stop="removeFolder(f)"><Trash2 :size="11" /></button>
            </span>
          </div>
          <p v-if="!folderRows.length" class="nav-hint">还没有文件夹。点上方「新建文件夹」，或导入整个文件夹自动补齐层级。</p>
        </aside>

        <!-- 内容区 -->
        <section class="content" tabindex="0" @keydown="onKeydown" @contextmenu.prevent="openCtx($event, 'blank')" @click.self="clearSelection">
          <div class="thead">
            <span class="th" :class="{ on: sortKey === 'name' }" @click="sortBy('name')">名称{{ sortKey === 'name' ? (sortAsc ? ' ↑' : ' ↓') : '' }}</span>
            <span class="th" :class="{ on: sortKey === 'type' }" @click="sortBy('type')">类型</span>
            <span class="th num" :class="{ on: sortKey === 'chunks' }" @click="sortBy('chunks')">分块</span>
            <span class="th num" :class="{ on: sortKey === 'size' }" @click="sortBy('size')">大小</span>
            <span class="th num" :class="{ on: sortKey === 'updated' }" @click="sortBy('updated')">修改时间</span>
          </div>

          <div v-if="searching" class="search-note">在「{{ currentFolder ? currentFolder.name : '全部文档' }}」范围内搜索「{{ keyword }}」，共 {{ rows.length }} 个结果</div>

          <NSpin :show="loading">
            <div class="tbody">
              <div
                v-for="row in rows" :key="`${row.kind}-${row.id}`"
                class="row" :class="[
                  { folder: row.kind === 'folder' },
                  { focus: focus?.kind === row.kind && focus?.id === row.id },
                  { sel: row.kind === 'doc' && selectedDocIds.has(row.id) },
                  { lifting: dragging && dragging.ids.includes(row.id) },
                  { candidate: dragging && row.kind === 'folder' && !dragging.ids.includes(row.id) },
                  { drop: row.kind === 'folder' && dropTarget === row.id },
                ]"
                :data-drop-folder="row.kind === 'folder' ? row.id : null"
                @click="selectRow(row, $event)"
                @dblclick="openRow(row)"
                @pointerdown="onRowPointerDown(row, $event)"
                @contextmenu.stop.prevent="openCtx($event, row.kind === 'folder' ? 'folder' : 'doc', row)"
              >
                <span class="cell name">
                  <span class="ico" :class="row.kind">{{ row.type }}</span>
                  <span class="txt">{{ row.name }}</span>
                  <i v-if="row.kind === 'doc' && Number(row.raw.mine) === 0 && row.raw.scopeType !== 'SYSTEM'" class="row-tag shared" title="别人共享给你的文档，可检索、可引用">共享</i>
                  <i v-if="row.kind === 'doc' && Number(row.raw.mine) === 0 && row.raw.scopeType === 'SYSTEM'" class="row-tag">公共</i>
                  <i v-if="row.kind === 'doc' && docStatus(row.raw.status).tone !== 'ok'" class="kbx-dot" :class="docStatus(row.raw.status).tone" :title="docStatus(row.raw.status).text" />
                </span>
                <span class="cell type">{{ row.type }}</span>
                <span class="cell num">{{ row.chunks }}</span>
                <span class="cell num">{{ row.kind === 'folder' ? '—' : fmtBytes(row.size) }}</span>
                <span class="cell num">{{ row.kind === 'folder' ? '—' : fmtTime(row.updated) }}</span>
              </div>

              <div v-if="!rows.length && !loading" class="content-empty">
                <AppEmpty
                  :description="searching ? '没有匹配的文档' : '这个文件夹是空的'"
                  :hint="searching ? '换个关键词，或清空搜索框回到所在文件夹' : '把文件拖进来、点「上传文件」，或在空白处右键新建文件夹'"
                />
              </div>
            </div>
          </NSpin>

          <!-- 右键菜单 -->
          <div v-if="ctx.show" class="ctx" :style="{ left: ctx.x + 'px', top: ctx.y + 'px' }" @click.stop>
            <template v-if="ctx.kind === 'blank'">
              <button @click="ctxAction('new-folder')"><FolderPlus :size="13" />新建文件夹</button>
              <button @click="ctxAction('upload')"><Upload :size="13" />上传文件</button>
              <button @click="ctxAction('import')"><FolderInput :size="13" />导入文件夹</button>
              <button @click="ctxAction('paste')"><Plus :size="13" />粘贴新建</button>
              <span class="ctx-sep" />
              <button @click="ctxAction('refresh')"><RefreshCw :size="13" />刷新</button>
            </template>
            <template v-else-if="ctx.kind === 'folder'">
              <button @click="ctxAction('open-folder')"><ChevronRight :size="13" />打开</button>
              <button @click="ctxAction('new-folder')"><FolderPlus :size="13" />在此新建子文件夹</button>
              <span class="ctx-sep" />
              <button @click="ctxAction('rename-folder')"><Pencil :size="13" />重命名</button>
              <button class="danger" @click="ctxAction('delete-folder')"><Trash2 :size="13" />删除</button>
            </template>
            <template v-else>
              <button @click="ctxAction('open-doc')"><FileText :size="13" />打开</button>
              <button @click="ctxAction('rename-doc')"><Pencil :size="13" />重命名</button>
              <button @click="ctxAction('move')"><FolderInput :size="13" />移动到…</button>
              <button @click="ctxAction('reparse')"><RefreshCw :size="13" />重新解析</button>
              <span class="ctx-sep" />
              <button class="danger" @click="ctxAction('delete-doc')"><Trash2 :size="13" />删除</button>
            </template>
          </div>
        </section>

        <!-- 预览 -->
        <aside class="preview">
          <template v-if="current">
            <header class="pv-head">
              <div class="pv-title">
                <h2>{{ current.title }}</h2>
                <span v-if="current.scopeType === 'SYSTEM'" class="badge">公共</span>
                <span v-else-if="currentShared" class="badge shared">共享给我</span>
              </div>
              <p class="pv-meta">
                <span>{{ current.folderPath || '根目录' }}</span>
                <span>{{ current.chunkCount }} 块</span>
                <span>{{ fmtChars(current.charCount) }}</span>
                <span>{{ fmtBytes(current.sizeBytes) }}</span>
              </p>
            </header>
            <div class="pv-bar">
              <div class="seg">
                <button :class="{ on: tab === 'read' }" @click="tab = 'read'">原文</button>
                <button :class="{ on: tab === 'chunks' }" @click="tab = 'chunks'">分块 {{ chunks.length }}</button>
                <button v-if="current.mine" :class="{ on: tab === 'edit' }" @click="tab = 'edit'">编辑</button>
              </div>
              <div class="pv-ops">
                <button v-if="current.mine && current.scopeType !== 'SYSTEM' && current.sourceType !== 'BUSINESS'" class="op" title="把这篇文章共享给指定用户或角色，共享后对方可在检索与 AI 引用中看到它" @click="openShare(current)">
                  <Share2 :size="12" />共享
                </button>
                <button v-if="current.mine && current.scopeType !== 'SYSTEM' && !canPublic && current.sourceType !== 'BUSINESS'" class="op" title="申请收录为全站公共知识，由内容管理员审核" @click="openPublishRequest(current)">申请公开</button>
                <button class="op" title="重新读取原文件解析（扫描版 PDF / 图片走 OCR，失败文档也会自动重试）" :disabled="current.status === 'PARSING'" @click="reparseDoc(current)">重新解析</button>
              </div>
            </div>
            <div class="pv-body">
              <template v-if="tab === 'read'">
                <div v-if="current.status === 'FAILED'" class="fail-note">
                  <strong>解析失败</strong>
                  <p>{{ current.errorMsg || '原文件无法解析，可重新上传或改用 Markdown 粘贴。' }}</p>
                  <button class="fail-retry" @click="reparseDoc(current)">
                    <RefreshCw :size="12" />重新解析原文件
                  </button>
                </div>
                <div v-if="partialImport" class="partial-note">
                  <strong>部分导入</strong>
                  <p>原文超过单文档上限，仅导入前一段内容；缺失范围已写在正文开头。可拆分为多篇文档上传以完整入库。</p>
                </div>
                <MarkdownView v-if="current.contentMd" :text="current.contentMd" />
                <AppEmpty v-else size="small" description="这篇文档还没有正文" hint="重新上传或粘贴正文后再试" />
              </template>
              <div v-else-if="tab === 'chunks'" class="chunks">
                <article v-for="c in chunks" :key="c.id" class="chunk">
                  <header>
                    <span class="chunk-ord kbx-serif">{{ String(c.ord + 1).padStart(2, '0') }}</span>
                    <strong>{{ c.heading || '（无标题段）' }}</strong>
                    <span class="chunk-len">{{ c.charLen }} 字</span>
                  </header>
                  <p>{{ c.text }}</p>
                </article>
                <AppEmpty v-if="!chunks.length" size="small" description="没有分块" hint="点「重新解析」重新读取原文件生成分块" />
              </div>
              <div v-else class="edit">
                <NInput v-model:value="editTitle" placeholder="文档标题" />
                <MdEditor v-model="editContent" height="calc(100vh - 470px)" placeholder="支持 Markdown；标题层级会被用作分块边界" />
                <div class="edit-ops">
                  <NButton size="small" @click="tab = 'read'">取消</NButton>
                  <NButton size="small" type="primary" :loading="saving" @click="saveEdit">保存并重建分块</NButton>
                </div>
              </div>
            </div>
          </template>
          <div v-else class="pv-empty">
            <AppEmpty size="small" description="没有选中文档" hint="单击预览，双击打开；文件夹双击进入" />
          </div>
        </aside>
      </div>

      <!-- 状态栏 -->
      <footer class="statusbar">
        <span>{{ rows.length }} 个项目<template v-if="selectedCount"> · 已选中 {{ selectedCount }} 个</template></span>
        <span v-if="uploadProgress.total" class="uploading">正在上传 {{ uploadProgress.done }}/{{ uploadProgress.total }}<template v-if="uploadPercent > 0"> · {{ uploadPercent }}%</template></span>
        <span v-else class="status-hint">{{ currentFolder ? currentFolder.name : '全部文档' }} · 共 {{ searching ? rows.length : total }} 篇可检索文档</span>
      </footer>
    </div>

    <div
      v-if="dragging" class="drag-ghost"
      :class="{ over: dropTarget !== null }"
      :style="{ left: dragging.x + 16 + 'px', top: dragging.y + 16 + 'px' }"
    >
      <span class="ghost-ico">{{ dragging.kind === 'folder' ? '文件夹' : '文档' }}</span>
      <span class="ghost-txt">
        <strong>{{ dragging.name }}</strong>
        <em>{{ dropHint }}</em>
      </span>
    </div>

    <!-- 弹窗 -->
    <NModal v-model:show="showCreate" preset="card" style="width: 760px" title="粘贴 Markdown 新建文档">
      <div class="create">
        <NInput v-model:value="newTitle" placeholder="文档标题" />
        <MdEditor v-model="newContent" height="360px" placeholder="支持 Markdown；标题层级会被用作分块边界" />
        <div v-if="canPublic" class="public-row">
          <NSwitch v-model:value="asPublic" size="small" />
          <span>作为公共知识发布（全站可检索；普通账号只能建本人私有文档）</span>
        </div>
      </div>
      <template #footer>
        <div class="modal-ops">
          <NButton size="small" @click="showCreate = false">取消</NButton>
          <NButton size="small" type="primary" :loading="saving" @click="createDoc">创建并分块</NButton>
        </div>
      </template>
    </NModal>

    <NModal
      v-model:show="folderModal" preset="card" style="width: 420px"
      :title="folderModalMode === 'create' ? (folderTarget ? `在「${folderTarget.name}」中新建文件夹` : '新建文件夹') : '重命名文件夹'"
    >
      <NInput v-model:value="folderNameInput" placeholder="文件夹名，例如：计算机网络" maxlength="60" @keyup.enter="submitFolder" />
      <template #footer>
        <div class="modal-ops">
          <NButton size="small" @click="folderModal = false">取消</NButton>
          <NButton size="small" type="primary" @click="submitFolder">确定</NButton>
        </div>
      </template>
    </NModal>

    <NModal v-model:show="renameDocModal" preset="card" style="width: 420px" title="重命名文档">
      <NInput v-model:value="renameDocValue" placeholder="文档名称" maxlength="180" @keyup.enter="submitRenameDoc" />
      <template #footer>
        <div class="modal-ops">
          <NButton size="small" @click="renameDocModal = false">取消</NButton>
          <NButton size="small" type="primary" @click="submitRenameDoc">确定</NButton>
        </div>
      </template>
    </NModal>

    <NModal v-model:show="moveModal" preset="card" style="width: 420px" :title="`移动 ${selectedCount} 个文档`">
      <NSelect v-model:value="moveTargetFolder" :options="folderOptions" placeholder="选择目标文件夹" />
      <template #footer>
        <div class="modal-ops">
          <NButton size="small" @click="moveModal = false">取消</NButton>
          <NButton size="small" type="primary" @click="submitMove">移动</NButton>
        </div>
      </template>
    </NModal>

    <!-- 共享给别人：按用户或角色授权，可读/可写，可随时撤销 -->
    <NModal v-model:show="shareModal" preset="card" style="width: 560px" :title="`共享「${shareTarget?.title || ''}」`">
      <div class="share-box">
        <p class="share-tip">被共享的用户会在「文档库 → 共享给我」里看到这篇文档，并能通过检索与 AI 引用访问；角色共享对该角色下所有账号生效。</p>
        <div class="share-form">
          <NSelect
            v-model:value="shareForm.granteeType" :options="[{ label: '用户', value: 'USER' }, { label: '角色', value: 'ROLE' }]"
            size="small" style="width: 92px" @update:value="shareForm.granteeId = ''"
          />
          <NSelect
            v-if="shareForm.granteeType === 'USER'"
            v-model:value="shareForm.granteeId" :options="shareUserOptions" filterable placeholder="选择用户" size="small" style="flex: 1; min-width: 0"
          />
          <NSelect
            v-else
            v-model:value="shareForm.granteeId" :options="shareRoleOptions" filterable placeholder="选择角色" size="small" style="flex: 1; min-width: 0"
          />
          <NSelect
            v-model:value="shareForm.permission"
            :options="[{ label: '只读', value: 'READ' }, { label: '可写', value: 'WRITE' }]"
            size="small" style="width: 88px"
          />
          <NButton size="small" type="primary" :loading="shareSaving" @click="addShare">授权</NButton>
        </div>
        <NSpin :show="shareLoading">
          <ul v-if="shareList.length" class="share-list">
            <li v-for="s in shareList" :key="s.id">
              <span class="share-kind">{{ s.granteeType === 'ROLE' ? '角色' : '用户' }}</span>
              <strong>{{ s.granteeName || s.granteeLabel || s.granteeId }}</strong>
              <span class="share-id">{{ s.granteeId }}</span>
              <span class="share-perm" :class="{ write: s.permission === 'WRITE' }">{{ s.permission === 'WRITE' ? '可写' : '只读' }}</span>
              <span class="share-by">{{ s.createdBy || '' }}</span>
              <button class="op danger" @click="removeShare(s)">撤销</button>
            </li>
          </ul>
          <p v-else-if="!shareLoading" class="share-empty">还没有共享给任何人或角色。选择用户或角色后点「授权」即可。</p>
        </NSpin>
      </div>
    </NModal>

    <!-- 普通用户申请把私有文档公开到全站公共知识 -->
    <NModal v-model:show="publishModal" preset="card" style="width: 460px" :title="`申请公开「${publishTarget?.title || ''}」`">
      <div class="publish-box">
        <p class="share-tip">提交后由内容管理员（content:write）在「公共知识治理 → 公开申请」中审核；审核通过后会重建为全站公共知识，所有用户与 AI 都能检索引用。</p>
        <NInput v-model:value="publishNote" type="textarea" :rows="3" maxlength="200" show-count placeholder="给审核人的说明（可选）：文档来源、适用科目等" />
      </div>
      <template #footer>
        <div class="modal-ops">
          <NButton size="small" @click="publishModal = false">取消</NButton>
          <NButton size="small" type="primary" :loading="publishSaving" @click="submitPublishRequest">提交申请</NButton>
        </div>
      </template>
    </NModal>
  </KbHeader>
</template>

<style scoped>
.explorer {
  display: flex; flex-direction: column; height: calc(100vh - 244px); min-height: 520px;
  background: var(--paper-card); border: 1px solid var(--border-soft);
  border-radius: var(--radius-md); box-shadow: var(--elev-1); overflow: hidden;
}

/* ---- 命令栏 ---- */
.cmdbar {
  display: flex; align-items: center; gap: 2px; padding: 6px 8px;
  border-bottom: 1px solid var(--border-soft); background: var(--paper-bg-soft); flex: none;
}
.cmd {
  display: inline-flex; align-items: center; gap: 5px; padding: 5px 9px; border: 0; border-radius: var(--radius-xs);
  background: transparent; color: var(--ink-secondary); font-size: 12px; cursor: pointer;
  transition: all var(--dur-fast) var(--ease-out);
}
.cmd:hover:not(:disabled) { background: var(--paper-card); color: var(--ink-primary); box-shadow: var(--elev-1); }
.cmd:disabled { opacity: .38; cursor: not-allowed; }
.cmd.primary { color: var(--brand); font-weight: 600; }
.cmd.danger:hover:not(:disabled) { color: var(--st-wrong-text); }
.cmd .up { transform: rotate(180deg); }
.cmd-sep { width: 1px; height: 16px; background: var(--border-soft); margin: 0 5px; }
.cmd-grow { flex: 1; }
.spin { animation: kbSpin 900ms linear infinite; }
@keyframes kbSpin { to { transform: rotate(360deg); } }

.seg { display: inline-flex; background: var(--paper-card); border-radius: var(--radius-pill); padding: 2px; box-shadow: var(--elev-1); }
.seg button {
  border: 0; background: transparent; cursor: pointer; font-size: 11.5px; color: var(--ink-secondary);
  padding: 3px 10px; border-radius: var(--radius-pill); transition: all var(--dur-fast) var(--ease-out);
}
.seg button.on { background: var(--brand-soft); color: var(--brand); font-weight: 600; }

/* ---- 地址栏 ---- */
.addrbar {
  display: flex; align-items: center; gap: 2px; padding: 6px 10px; flex: none;
  border-bottom: 1px solid var(--border-soft); min-height: 36px; overflow: hidden;
}
.crumb {
  border: 0; background: transparent; cursor: pointer; font-size: 12px; color: var(--ink-secondary);
  padding: 3px 7px; border-radius: var(--radius-xs); white-space: nowrap;
  transition: all var(--dur-fast) var(--ease-out);
}
.crumb:hover { background: var(--paper-bg-soft); color: var(--ink-primary); }
.crumb.on { color: var(--ink-primary); font-weight: 600; }
.crumb-sep { color: var(--ink-muted); opacity: .6; flex: none; }
.addr-search {
  display: flex; align-items: center; gap: 6px; margin-left: auto; padding: 3px 9px;
  border: 1px solid var(--border-soft); border-radius: var(--radius-pill); background: var(--paper-bg-soft);
  color: var(--ink-muted); min-width: 190px;
}
.addr-search input {
  border: 0; outline: none; background: transparent; font-size: 12px; width: 100%;
  color: var(--ink-primary); font-family: var(--font-sans);
}

/* ---- 主体三栏 ---- */
.body { flex: 1; display: grid; grid-template-columns: 206px minmax(0, 1fr) 360px; overflow: hidden; }
.nav { border-right: 1px solid var(--border-soft); padding: 6px; overflow: auto; background: var(--paper-card); }
.nav-row {
  display: flex; align-items: center; gap: 5px; padding: 5px 7px; border-radius: var(--radius-xs);
  font-size: 12.5px; color: var(--ink-secondary); cursor: pointer;
  transition: background var(--dur-fast) var(--ease-out), color var(--dur-fast) var(--ease-out),
    box-shadow var(--dur-fast) var(--ease-out), transform var(--dur-fast) var(--ease-out);
}
.nav-row:hover { background: var(--paper-card-hover); color: var(--ink-primary); }
.nav-row.on { background: var(--brand-soft); color: var(--brand); font-weight: 600; }
.nav-row.drop {
  background: var(--brand-soft);
  box-shadow: inset 0 0 0 2px var(--brand);
  transform: translateX(2px);
}
.nav-row.candidate { box-shadow: inset 0 0 0 1px var(--brand-border); border-radius: var(--radius-xs); }
.nav-row.root { margin-bottom: 4px; }
.nav-arrow {
  width: 14px; height: 14px; flex: none; display: inline-flex; align-items: center; justify-content: center;
  border: 0; background: transparent; padding: 0; color: var(--ink-muted); cursor: pointer;
  border-radius: 3px; transition: background var(--dur-fast) var(--ease-out);
}
.nav-arrow:hover { background: var(--border-soft); color: var(--ink-primary); }
.nav-arrow svg { transition: transform var(--dur-fast) var(--ease-out); }
.nav-arrow.open svg { transform: rotate(90deg); }
.row.lifting { opacity: .34; filter: saturate(.5); }
.row.candidate { box-shadow: inset 0 0 0 1px var(--brand-border); border-radius: var(--radius-xs); }
.row.drop {
  background: var(--brand-soft);
  box-shadow: inset 0 0 0 2px var(--brand), 0 0 0 3px color-mix(in srgb, var(--brand) 16%, transparent);
  transform: translateX(2px);
}
.drag-ghost {
  position: fixed; z-index: 4000; pointer-events: none;
  display: flex; align-items: center; gap: 8px;
  padding: 6px 12px 6px 7px; min-width: 150px; max-width: 260px;
  background: var(--paper-card); border: 1px solid var(--border-soft); border-left: 3px solid var(--brand);
  border-radius: var(--radius-sm); box-shadow: var(--elev-3);
  transform: rotate(-1.6deg) scale(1.02);
  transition: border-color var(--dur-fast) var(--ease-out), box-shadow var(--dur-fast) var(--ease-out), transform var(--dur-fast) var(--ease-out);
}
.drag-ghost.over {
  border-color: var(--brand);
  box-shadow: var(--elev-3), 0 0 0 3px color-mix(in srgb, var(--brand) 18%, transparent);
  transform: rotate(0) scale(1.05);
}
.ghost-ico {
  flex: none; font-size: 9.5px; letter-spacing: .04em; color: var(--brand);
  background: var(--brand-soft); border-radius: var(--radius-xs); padding: 2px 5px;
}
.ghost-txt { display: flex; flex-direction: column; min-width: 0; }
.ghost-txt strong {
  font-size: 12px; font-weight: 600; color: var(--ink-primary);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.ghost-txt em { font-style: normal; font-size: 10px; color: var(--ink-muted); margin-top: 1px; }
.nav-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.nav-count { font-size: 10px; color: var(--ink-muted); }
.nav-ops { display: none; gap: 1px; }
.nav-row:hover .nav-ops { display: inline-flex; }
.nav-ops button { border: 0; background: transparent; color: var(--ink-muted); cursor: pointer; padding: 1px; border-radius: 3px; display: inline-flex; }
.nav-ops button:hover { color: var(--brand); }
.nav-hint { margin: 8px 6px; font-size: 11px; line-height: 1.7; color: var(--ink-muted); }

/* ---- 内容区 ---- */
.content { position: relative; overflow: auto; outline: none; }
.thead {
  display: grid; grid-template-columns: minmax(0, 1fr) 66px 56px 76px 96px; gap: 8px;
  padding: 6px 12px; border-bottom: 1px solid var(--border-soft);
  font-size: 11px; color: var(--ink-muted); position: sticky; top: 0; z-index: 2;
  background: var(--paper-card);
}
.th { cursor: pointer; user-select: none; }
.th:hover { color: var(--ink-primary); }
.th.on { color: var(--brand); }
.th.num { text-align: right; }
.search-note {
  padding: 6px 12px; font-size: 11px; color: var(--ink-muted);
  background: var(--paper-bg-soft); border-bottom: 1px solid var(--border-soft);
}
.tbody { padding-bottom: 8px; }
.row {
  display: grid; grid-template-columns: minmax(0, 1fr) 66px 56px 76px 96px; gap: 8px; align-items: center;
  padding: 7px 12px; font-size: 12.5px; color: var(--ink-secondary); cursor: default;
  border-bottom: 1px solid color-mix(in srgb, var(--border-soft) 55%, transparent);
  transition: background var(--dur-fast) var(--ease-out);
}
.row:hover { background: var(--paper-card-hover); }
.row.sel { background: var(--brand-soft); }
.row.focus { box-shadow: inset 0 0 0 1px var(--brand-border); }
.cell { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cell.name { display: flex; align-items: center; gap: 8px; color: var(--ink-primary); }
.ico {
  flex: none; width: 30px; text-align: center; font-size: 9.5px; letter-spacing: .03em;
  color: var(--ink-muted); border: 1px solid var(--border-soft); border-radius: var(--radius-xs); padding: 1px 0;
}
.ico.folder { color: var(--brand); border-color: var(--brand-border); background: var(--brand-soft); }
.cell.name .txt { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cell.type { color: var(--ink-muted); font-size: 11.5px; }
.cell.num { text-align: right; font-variant-numeric: tabular-nums; font-size: 11.5px; color: var(--ink-muted); }
.content-empty { padding: 40px 20px; }

/* ---- 右键菜单 ---- */
.ctx {
  position: fixed; z-index: 3000; min-width: 176px; padding: 5px;
  background: var(--paper-card); border: 1px solid var(--border-soft);
  border-radius: var(--radius-sm); box-shadow: var(--elev-3);
}
.ctx button {
  display: flex; align-items: center; gap: 8px; width: 100%; text-align: left;
  border: 0; background: transparent; cursor: pointer; padding: 6px 9px; border-radius: var(--radius-xs);
  font-size: 12.5px; color: var(--ink-secondary);
}
.ctx button:hover { background: var(--brand-soft); color: var(--brand); }
.ctx button.danger:hover { background: var(--st-wrong-bg); color: var(--st-wrong-text); }
.ctx-sep { display: block; height: 1px; margin: 4px 6px; background: var(--border-soft); }

/* ---- 预览 ---- */
.preview { border-left: 1px solid var(--border-soft); display: flex; flex-direction: column; overflow: hidden; }
.pv-head { padding: 12px 14px 9px; border-bottom: 1px solid var(--border-soft); flex: none; }
.pv-title { display: flex; align-items: center; gap: 7px; }
.badge.shared { color: var(--brand); border-color: var(--brand-border); background: var(--brand-soft); }
.pv-ops { display: inline-flex; align-items: center; gap: 5px; flex-wrap: wrap; justify-content: flex-end; }
.row-tag {
  flex: none; font-style: normal; font-size: 9.5px; line-height: 1; padding: 2px 5px;
  border-radius: var(--radius-xs); border: 1px solid var(--border-soft); color: var(--ink-muted); background: var(--paper-bg-soft);
}
.row-tag.shared { color: var(--brand); border-color: var(--brand-border); background: var(--brand-soft); }
.op:disabled { opacity: .45; cursor: not-allowed; }
.op.danger:hover { color: var(--st-wrong-text); border-color: var(--st-wrong-border); background: var(--st-wrong-bg); }
.partial-note {
  margin-bottom: 12px; padding: 9px 12px; border-radius: var(--radius-sm);
  background: color-mix(in srgb, var(--st-busy-bg, #fdf3dc) 82%, transparent);
  border: 1px solid var(--border-soft); color: var(--ink-secondary);
}
.partial-note strong { font-size: 12px; color: var(--ink-primary); }
.partial-note p { margin: 3px 0 0; font-size: 11px; line-height: 1.7; }
.fail-retry {
  display: inline-flex; align-items: center; gap: 4px; margin-top: 8px;
  border: 1px solid var(--st-wrong-border); background: transparent; color: var(--st-wrong-text);
  cursor: pointer; font-size: 11px; padding: 3px 9px; border-radius: var(--radius-xs);
}
.fail-retry:hover { background: var(--paper-card); }
.share-box, .publish-box { display: flex; flex-direction: column; gap: 10px; }
.share-tip { margin: 0; font-size: 12px; line-height: 1.7; color: var(--ink-muted); }
.share-form { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.share-list { list-style: none; margin: 4px 0 0; padding: 0; display: flex; flex-direction: column; gap: 6px; }
.share-list li {
  display: flex; align-items: center; gap: 8px; padding: 7px 10px; font-size: 12px;
  background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: var(--radius-xs);
}
.share-kind { font-size: 10px; color: var(--ink-muted); border: 1px solid var(--border-soft); border-radius: 3px; padding: 1px 4px; flex: none; }
.share-list strong { color: var(--ink-primary); font-weight: 500; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.share-id { color: var(--ink-muted); font-size: 11px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.share-perm { margin-left: auto; font-size: 10.5px; color: var(--ink-muted); flex: none; }
.share-perm.write { color: var(--brand); font-weight: 600; }
.share-by { font-size: 10.5px; color: var(--ink-muted); flex: none; }
.share-empty { margin: 6px 0 0; font-size: 12px; color: var(--ink-muted); }
.pv-title h2 {
  margin: 0; font-family: var(--font-serif); font-size: 15px; font-weight: 600; color: var(--ink-primary);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.badge { font-size: 10px; color: var(--ink-muted); border: 1px solid var(--border-soft); border-radius: var(--radius-xs); padding: 0 5px; }
.pv-meta { display: flex; gap: 8px; flex-wrap: wrap; margin: 6px 0 0; font-size: 10.5px; color: var(--ink-muted); }
.pv-bar {
  display: flex; align-items: center; justify-content: space-between; gap: 8px;
  padding: 7px 12px; border-bottom: 1px solid var(--border-soft); flex: none;
}
.pv-bar .seg { background: var(--paper-bg-soft); box-shadow: none; }
.op {
  border: 1px solid var(--border-soft); background: transparent; cursor: pointer;
  font-size: 11px; color: var(--ink-secondary); padding: 2px 8px; border-radius: var(--radius-xs);
}
.op:hover { color: var(--brand); border-color: var(--brand-border); background: var(--brand-soft); }
.pv-body { flex: 1; overflow: auto; padding: 14px 16px 28px; }
.pv-empty { flex: 1; display: flex; align-items: center; justify-content: center; padding: 20px; }

.fail-note {
  margin-bottom: 12px; padding: 9px 12px; border-radius: var(--radius-sm);
  background: var(--st-wrong-bg); border: 1px solid var(--st-wrong-border); color: var(--st-wrong-text);
}
.fail-note strong { font-size: 12px; }
.fail-note p { margin: 3px 0 0; font-size: 11px; line-height: 1.7; }

.chunks { display: flex; flex-direction: column; gap: 9px; }
.chunk { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: var(--radius-sm); background: var(--paper-bg-soft); }
.chunk header { display: flex; align-items: center; gap: 7px; margin-bottom: 5px; }
.chunk-ord { font-size: 10.5px; color: var(--brand); opacity: .7; }
.chunk header strong { font-size: 12px; color: var(--ink-primary); }
.chunk-len { margin-left: auto; font-size: 10px; color: var(--ink-muted); }
.chunk p { margin: 0; font-size: 12px; line-height: 1.75; color: var(--ink-secondary); white-space: pre-wrap; }

.edit { display: flex; flex-direction: column; gap: 9px; }
.edit-ops { display: flex; justify-content: flex-end; gap: 8px; }

/* ---- 状态栏 ---- */
.statusbar {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  padding: 5px 12px; border-top: 1px solid var(--border-soft); background: var(--paper-bg-soft);
  font-size: 10.5px; color: var(--ink-muted); flex: none;
}
.uploading { color: var(--brand); font-weight: 600; }

.create { display: flex; flex-direction: column; gap: 10px; }
.public-row { display: flex; align-items: center; gap: 8px; font-size: 11.5px; color: var(--ink-muted); }
.modal-ops { display: flex; justify-content: flex-end; gap: 8px; }

@media (max-width: 1240px) {
  .body { grid-template-columns: 190px minmax(0, 1fr); }
  .preview { display: none; }
}
@media (max-width: 860px) {
  .explorer { height: auto; min-height: 0; }
  .body { grid-template-columns: 1fr; }
  .nav { max-height: 180px; border-right: 0; border-bottom: 1px solid var(--border-soft); }
  .content { min-height: 320px; }
  .cmd span { display: none; }
}
</style>

<style>
/* 拖动进行中统一抓取光标：body 不在组件作用域内，需要非 scoped 规则 */
body.kb-dragging,
body.kb-dragging * { cursor: grabbing !important; }
body.kb-dragging .explorer .nav-row[data-drop-folder],
body.kb-dragging .explorer .row.folder { cursor: copy !important; }
</style>
