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
          color: this.dark ? '#1c2129' : (this.customCard || this.preset.card),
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
      const root = document.documentElement
      root.dataset.theme = this.dark ? 'dark' : 'light'
      const bg = this.customBg || (this.dark ? '#13161b' : this.preset.bg)
      const card = this.customCard || (this.dark ? '#1c2129' : this.preset.card)
      root.style.setProperty('--paper-bg', bg)
      root.style.setProperty('--paper-card', card)
      root.style.setProperty('--brand', this.primary)
      root.style.setProperty('--accent', this.accent)
      root.style.setProperty('--brand-soft', rgba(this.primary, this.dark ? 0.2 : 0.09))
      root.style.setProperty('--brand-border', rgba(this.primary, this.dark ? 0.4 : 0.22))
      root.style.setProperty('--accent-soft', rgba(this.accent, this.dark ? 0.22 : 0.1))
      root.style.setProperty('--rail-bg', this.dark ? '#0f1217' : (this.presetKey === 'shuzhai' && this.primary === '#224d48' ? '#1d3f3b' : shade(this.primary, -0.28)))
      root.style.setProperty('--ink-primary', this.dark ? '#eceae3' : '#222b2d')
      root.style.setProperty('--ink-secondary', this.dark ? '#b4bcc2' : '#5d686b')
      root.style.setProperty('--border-soft', this.dark ? 'rgba(255,255,255,0.1)' : 'rgba(34,60,56,0.12)')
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
    toggleDark() {
      this.dark = !this.dark
      if (this.dark) {
        this.primary = '#3fa796'
      } else {
        this.primary = this.preset.primary
      }
      this.apply()
    },
  },
})
