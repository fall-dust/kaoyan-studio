import { defineStore } from 'pinia'
import { darkTheme } from 'naive-ui'
import type { GlobalThemeOverrides } from 'naive-ui'

export interface SkinPreset {
  key: string
  name: string
  desc: string
  bg: string
  card: string
  primary: string
  accent: string
  dark?: boolean
  railBg: string
}

export const PRESETS: SkinPreset[] = [
  { key: 'shuzhai', name: '纸墨书斋', desc: '暖白纸感 · 墨青 · 朱砂印', bg: '#f5f2ea', card: '#fdfbf6', primary: '#224d48', accent: '#b54534', railBg: '#1d3f3b' },
  { key: 'celadon', name: '青瓷雨前', desc: '雨过天青 · 瓷青釉色 · 赭石', bg: '#edf3f1', card: '#fbfdfc', primary: '#1d5c63', accent: '#b86e35', railBg: '#1b4b51' },
  { key: 'xuan', name: '宣纸朱砂', desc: '古宣米白 · 绛红印章 · 黛蓝', bg: '#f7f2e6', card: '#fffdf8', primary: '#8e2c24', accent: '#2b3a55', railBg: '#5f221d' },
  { key: 'pine', name: '松烟入墨', desc: '冷素灰纸 · 黛蓝松烟 · 赭金', bg: '#f0f2f5', card: '#fcfdfe', primary: '#253b56', accent: '#a87827', railBg: '#1e3046' },
  { key: 'night', name: '墨夜灯窗', desc: '墨夜底 · 青玉灯 · 朱霞点缀', bg: '#13161b', card: '#1c2129', primary: '#3fa796', accent: '#e06752', dark: true, railBg: '#0f1217' },
]

function shade(hex: string, factor: number): string {
  const clean = hex.replace('#', '')
  const full = clean.length === 3 ? clean.split('').map(c => c + c).join('') : clean
  const num = parseInt(full, 16)
  let r = (num >> 16) & 255, g = (num >> 8) & 255, b = num & 255
  if (factor < 0) { r *= 1 + factor; g *= 1 + factor; b *= 1 + factor }
  else { r = r + (255 - r) * factor; g = g + (255 - g) * factor; b = b + (255 - b) * factor }
  return `rgb(${Math.round(r)}, ${Math.round(g)}, ${Math.round(b)})`
}

function rgba(hex: string, a: number): string {
  const clean = hex.replace('#', '')
  const full = clean.length === 3 ? clean.split('').map(c => c + c).join('') : clean
  const num = parseInt(full, 16)
  return `rgba(${(num >> 16) & 255}, ${(num >> 8) & 255}, ${num & 255}, ${a})`
}

// 两个 #hex 颜色按比例混合（t=0 取 a，t=1 取 b），用于自定义底色/卡片色时派生悬停与次层底色
function mixHex(a: string, b: string, t: number): string {
  const parse = (hex: string): [number, number, number] | null => {
    const clean = String(hex || '').trim().replace('#', '')
    if (!/^[0-9a-fA-F]{3,6}$/.test(clean)) return null
    const full = clean.length === 3 ? clean.split('').map(c => c + c).join('') : clean
    if (full.length !== 6) return null
    const num = parseInt(full, 16)
    return [(num >> 16) & 255, (num >> 8) & 255, num & 255]
  }
  const ca = parse(a)
  const cb = parse(b)
  if (!ca || !cb) return a
  const mix = (i: number) => Math.round(ca[i] + (cb[i] - ca[i]) * t)
  return `rgb(${mix(0)}, ${mix(1)}, ${mix(2)})`
}

// 感知亮度判断（支持 #hex / rgb(...)），确保任何自定义底色下文字色与 Naive UI 明暗模式不会撕裂
function isDarkColor(color: string): boolean {
  const c = String(color || '').trim()
  let r = 0, g = 0, b = 0
  if (c.startsWith('#')) {
    const clean = c.slice(1)
    const full = clean.length === 3 ? clean.split('').map(ch => ch + ch).join('') : clean
    const num = parseInt(full, 16)
    if (isNaN(num)) return false
    r = (num >> 16) & 255; g = (num >> 8) & 255; b = num & 255
  } else {
    const m = c.match(/(\d+)[,\s]+(\d+)[,\s]+(\d+)/)
    if (!m) return false
    r = Number(m[1]); g = Number(m[2]); b = Number(m[3])
  }
  return (0.299 * r + 0.587 * g + 0.114 * b) / 255 < 0.45
}

export const useThemeStore = defineStore('theme', {
  state: () => {
    let saved: any = {}
    try { saved = JSON.parse(localStorage.getItem('ks-theme') || '{}') } catch {}
    return {
      presetKey: saved.presetKey || 'shuzhai',
      primary: saved.primary || '#224d48',
      accent: saved.accent || '#b54534',
      dark: saved.dark ?? false,
      customBg: saved.customBg || '',
      customCard: saved.customCard || '',
    }
  },
  getters: {
    preset: (s) => PRESETS.find(p => p.key === s.presetKey) || PRESETS[0],
    naiveTheme: (s) => (s.dark ? darkTheme : null),
    themeOverrides(): GlobalThemeOverrides {
      return {
        common: {
          primaryColor: this.primary,
          primaryColorHover: shade(this.primary, 0.18),
          primaryColorPressed: shade(this.primary, -0.15),
          primaryColorSuppl: shade(this.primary, 0.18),
          infoColor: this.primary,
          infoColorHover: shade(this.primary, 0.18),
          infoColorPressed: shade(this.primary, -0.15),
          successColor: '#2c8a6b',
          errorColor: '#c44332',
          warningColor: '#c98a2b',
          borderRadius: '8px',
          fontSize: '14px',
        },
        Button: {
          textColorPrimary: '#ffffff',
        },
        Card: {
          color: this.customCard || (this.dark ? '#1c2129' : this.preset.card),
          borderColor: this.dark ? 'rgba(255,255,255,0.1)' : 'rgba(34,60,56,0.12)',
        },
        DataTable: {
          thColor: this.dark ? '#232935' : '#f2efe7',
          tdColorHover: this.dark ? '#252c38' : '#f6f3ec',
        },
      }
    },
  },
  actions: {
    apply() {
      // 自愈：自定义底色按亮度校准 dark；未设自定义底色时 dark 必须与预设明暗一致（自动修复旧版日间/夜间按钮遗留的脏 localStorage）
      if (this.customBg) this.dark = isDarkColor(this.customBg)
      else if (!!this.preset.dark !== this.dark) this.dark = !!this.preset.dark
      const root = document.documentElement
      root.dataset.theme = this.dark ? 'dark' : 'light'
      const dark = this.dark
      const bg = this.customBg || (dark ? '#13161b' : this.preset.bg)
      const card = this.customCard || (dark ? '#1c2129' : this.preset.card)
      // 悬停底色跟随卡片色派生：暗色只能是比卡片略亮的深色，绝不能回落到 :root 的浅色值
      const cardHover = this.customCard
        ? mixHex(card, dark ? '#ffffff' : '#000000', dark ? 0.055 : 0.03)
        : (dark ? '#232935' : '#f8f5ee')
      const bgSoft = this.customBg
        ? mixHex(bg, dark ? '#ffffff' : '#000000', dark ? 0.035 : 0.025)
        : (dark ? '#181c23' : '#efebe2')
      const tokens: Record<string, string> = {
        '--paper-bg': bg,
        '--paper-bg-soft': bgSoft,
        '--paper-card': card,
        '--paper-card-hover': cardHover,
        '--brand': this.primary,
        '--accent': this.accent,
        '--brand-soft': rgba(this.primary, dark ? 0.2 : 0.09),
        '--brand-border': rgba(this.primary, dark ? 0.4 : 0.22),
        '--accent-soft': rgba(this.accent, dark ? 0.22 : 0.1),
        '--rail-bg': dark ? '#0f1217' : (this.presetKey === 'shuzhai' && this.primary === '#224d48' ? '#1d3f3b' : shade(this.primary, -0.28)),
        '--rail-ink': dark ? 'rgba(236, 234, 227, 0.72)' : 'rgba(248, 244, 234, 0.78)',
        '--rail-active': dark ? '#3fa796' : '#f6efe2',
        '--ink-primary': dark ? '#eceae3' : '#222b2d',
        '--ink-secondary': dark ? '#b4bcc2' : '#5d686b',
        '--ink-muted': dark ? '#848e96' : '#8c9597',
        '--border-soft': dark ? 'rgba(255,255,255,0.1)' : 'rgba(34,60,56,0.12)',
        '--shadow-paper': dark
          ? '0 4px 16px rgba(0, 0, 0, 0.28)'
          : '0 2px 10px rgba(34, 50, 45, 0.05), 0 10px 28px rgba(34, 50, 45, 0.04)',
        '--img-paper': dark ? '#faf8f3' : '#ffffff',
        '--st-right-text': dark ? '#6fd3ab' : '#267455',
        '--st-right-bg': dark ? 'rgba(59, 155, 118, 0.2)' : 'rgba(59, 155, 118, 0.14)',
        '--st-right-border': dark ? 'rgba(111, 211, 171, 0.45)' : 'rgba(59, 155, 118, 0.5)',
        '--st-part-text': dark ? '#f0c060' : '#9c6b10',
        '--st-part-bg': dark ? 'rgba(212, 154, 42, 0.2)' : 'rgba(212, 154, 42, 0.18)',
        '--st-part-border': dark ? 'rgba(240, 192, 96, 0.45)' : 'rgba(212, 154, 42, 0.5)',
        '--st-wrong-text': dark ? '#f28576' : '#c44334',
        '--st-wrong-bg': dark ? 'rgba(211, 84, 69, 0.2)' : 'rgba(211, 84, 69, 0.13)',
        '--st-wrong-border': dark ? 'rgba(242, 133, 118, 0.45)' : 'rgba(211, 84, 69, 0.5)',
        '--st-mine-text': dark ? '#78b7ec' : '#2f6690',
        '--st-mine-bg': dark ? 'rgba(64, 126, 176, 0.22)' : 'rgba(64, 126, 176, 0.13)',
        '--st-mine-border': dark ? 'rgba(120, 183, 236, 0.45)' : 'rgba(64, 126, 176, 0.5)',
      }
      for (const [k, v] of Object.entries(tokens)) root.style.setProperty(k, v)
      localStorage.setItem('ks-theme', JSON.stringify({ presetKey: this.presetKey, primary: this.primary, accent: this.accent, dark: this.dark, customBg: this.customBg, customCard: this.customCard }))
    },
    usePreset(key: string) {
      const p = PRESETS.find(x => x.key === key)
      if (!p) return
      this.presetKey = p.key
      this.primary = p.primary
      this.accent = p.accent
      this.dark = !!p.dark
      this.customBg = ''
      this.customCard = ''
      this.apply()
    },
  },
})
