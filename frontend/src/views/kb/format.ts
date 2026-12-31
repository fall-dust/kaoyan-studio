/** 知识库视图共用的展示口径：数字、字数、体积、时间与状态语义 */

export function fmtNum(v: unknown): string {
  const n = Number(v ?? 0)
  if (!Number.isFinite(n)) return '0'
  return n.toLocaleString('zh-CN')
}

/** 字数过大时折算为「万字」，避免长数字撑破卡片 */
export function fmtChars(v: unknown): string {
  const n = Number(v ?? 0)
  if (!Number.isFinite(n) || n <= 0) return '0 字'
  if (n >= 10000) return `${(n / 10000).toFixed(n >= 100000 ? 0 : 1)} 万字`
  return `${fmtNum(n)} 字`
}

export function fmtBytes(v: unknown): string {
  const n = Number(v ?? 0)
  if (!Number.isFinite(n) || n <= 0) return '—'
  if (n >= 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`
  if (n >= 1024) return `${Math.round(n / 1024)} KB`
  return `${n} B`
}

function toDate(v: unknown): Date | null {
  if (v == null || v === '') return null
  if (v instanceof Date) return Number.isNaN(v.getTime()) ? null : v
  if (typeof v === 'number') return new Date(v < 1e11 ? v * 1000 : v)
  const raw = String(v).trim()
  if (/^\d{10,13}$/.test(raw)) {
    const n = Number(raw)
    return new Date(n < 1e11 ? n * 1000 : n)
  }
  // 兼容 MySQL 「2026-12-31 12:00:00.0」与 ISO 两种形态
  const normalized = raw.replace(' ', 'T').replace(/\.\d+$/, '')
  const d = new Date(normalized)
  return Number.isNaN(d.getTime()) ? null : d
}

/** 相对时间：近期用「几分钟前」，久远才显示日期，让时间线的「新鲜度」一眼可见 */
export function fmtTime(v: unknown): string {
  const d = toDate(v)
  if (!d) return '尚未同步'
  const diff = Date.now() - d.getTime()
  if (diff < 0) return d.toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
  const min = Math.floor(diff / 60000)
  if (min < 1) return '刚刚'
  if (min < 60) return `${min} 分钟前`
  const hour = Math.floor(min / 60)
  if (hour < 24) return `${hour} 小时前`
  const day = Math.floor(hour / 24)
  if (day < 8) return `${day} 天前`
  return d.toLocaleDateString('zh-CN', { year: 'numeric', month: '2-digit', day: '2-digit' })
}

export function fmtDateTime(v: unknown): string {
  const d = toDate(v)
  if (!d) return '—'
  return d.toLocaleString('zh-CN', { year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
}

export type Tone = 'ok' | 'busy' | 'bad' | 'idle'

/** 文档状态 → 文案与色调，三处视图共用同一口径 */
export function docStatus(status: string | undefined): { text: string; tone: Tone } {
  switch (status) {
    case 'READY':
      return { text: '已就绪', tone: 'ok' }
    case 'PARSING':
      return { text: '解析中', tone: 'busy' }
    case 'FAILED':
      return { text: '解析失败', tone: 'bad' }
    default:
      return { text: status || '未知', tone: 'idle' }
  }
}

/**
 * 文档详情接口返回的是原始行（下划线字段），列表接口返回驼峰别名。
 * 统一在这里对齐，视图只认驼峰，避免「详情页正文空白」这类字段错位。
 */
export function normalizeDoc(d: any): any {
  if (!d) return d
  return {
    ...d,
    contentMd: d.contentMd ?? d.content_md ?? '',
    chunkCount: Number(d.chunkCount ?? d.chunk_count ?? 0),
    charCount: Number(d.charCount ?? d.char_count ?? 0),
    folderPath: d.folderPath ?? d.folder_path ?? '',
    folderId: d.folderId ?? d.folder_id ?? null,
    sourceType: d.sourceType ?? d.source_type ?? '',
    scopeType: d.scopeType ?? d.scope_type ?? 'USER',
    sizeBytes: d.sizeBytes ?? d.size_bytes ?? 0,
    errorMsg: d.errorMsg ?? d.error_msg ?? '',
    createdAt: d.createdAt ?? d.created_at ?? '',
    updatedAt: d.updatedAt ?? d.updated_at ?? '',
  }
}

/** 文件类型标签：列表左上角的小字，用文件后缀而不是 MIME，更好认 */
export function fileKind(title?: string, mime?: string): string {
  const name = String(title || '')
  const dot = name.lastIndexOf('.')
  const ext = dot > 0 ? name.slice(dot + 1).toUpperCase() : ''
  if (ext && ext.length <= 4) return ext
  const m = String(mime || '')
  if (m.includes('pdf')) return 'PDF'
  if (m.includes('word') || m.includes('officedocument')) return 'DOCX'
  if (m.includes('markdown') || m.includes('text')) return 'MD'
  return 'TXT'
}
