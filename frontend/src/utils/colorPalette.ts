/**
 * 全站统一颜色色板与色值工具：所有颜色选择器（AppColorPicker）共用这一套预设色板，
 * 除快捷色板外始终支持自由调色与 Hex 输入，禁止各模块再写死零散色点下拉。
 */
export const COLOR_SWATCHES: string[] = [
  '#224d48', '#3fa796', '#2c8a6b', '#4a90d9', '#5b7c99', '#2563eb',
  '#7c3aed', '#b45309', '#d49a2a', '#dc2626', '#c45040', '#db2777',
  '#0f766e', '#9a6b2f', '#64748b', '#334155',
]

/** 旧「标签颜色」四个语义枚举与 Hex 的互操作映射（用于把旧数据在取色器中回显为真实颜色） */
export const SEMANTIC_TAG_HEX: Record<string, string> = {
  info: '#4a90d9',
  success: '#2c8a6b',
  warning: '#d49a2a',
  error: '#dc2626',
}

export function isHexColor(v?: string | null): boolean {
  return /^#[0-9a-fA-F]{6}$/.test(String(v || '').trim())
}

/** 归一化为小写 6 位 hex；兼容 3 位 hex 与旧语义枚举 */
export function normalizeHexColor(v?: string | null, fallback = COLOR_SWATCHES[0]): string {
  const s = String(v || '').trim()
  if (isHexColor(s)) return s.toLowerCase()
  if (/^#[0-9a-fA-F]{3}$/.test(s)) {
    return ('#' + s.slice(1).split('').map(c => c + c).join('')).toLowerCase()
  }
  if (SEMANTIC_TAG_HEX[s]) return SEMANTIC_TAG_HEX[s]
  return fallback
}

/** 实色标签芯片配色：按背景亮度自动配深/浅文字，保证浅色与暗色主题下都清晰可读 */
export function solidTagChipColors(hexInput: string) {
  const hex = normalizeHexColor(hexInput)
  const r = parseInt(hex.slice(1, 3), 16)
  const g = parseInt(hex.slice(3, 5), 16)
  const b = parseInt(hex.slice(5, 7), 16)
  const lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255
  return { color: hex, borderColor: hex, textColor: lum > 0.62 ? '#1f2428' : '#ffffff' }
}
