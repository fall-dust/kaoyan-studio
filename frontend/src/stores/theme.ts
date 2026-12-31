import { defineStore } from 'pinia'
import { darkTheme } from 'naive-ui'
import type { GlobalTheme, GlobalThemeOverrides } from 'naive-ui'

export interface SkinPreset {
  key: string
  name: string
  desc: string
  /** 纸面底色 */
  bg: string
  /** 次级底色（输入框、表头、代码块等内嵌区域） */
  bgSoft?: string
  /** 卡片底色 */
  card: string
  /** 卡片悬停底色 */
  cardHover?: string
  /** 品牌主色 */
  primary: string
  /** 点缀色（印章 / 重点标记） */
  accent: string
  /** 暗夜主题标记，明暗统一由主题决定 */
  dark?: boolean
  /** 空间轨道底色 */
  railBg: string
  /** 空间轨文字色 */
  railInk?: string
  /** 空间轨强调色（Logo 外环、轨道指示点） */
  railActive?: string
  /** 当前空间激活项填充底色 */
  railActiveBg?: string
  /** 当前空间激活项文字色 */
  railActiveInk?: string
  /** 侧边菜单激活文字色（落在纸面卡片上） */
  navAccent?: string
  inkPrimary?: string
  inkSecondary?: string
  inkMuted?: string
  border?: string
  shadow?: string
  imgPaper?: string
  tableHead?: string
}

export const PRESETS: SkinPreset[] = [
  // ---------- 明色主题 ----------
  {
    key: 'shuzhai', name: '纸墨书斋', desc: '暖白纸感 · 墨青 · 朱砂印',
    bg: '#f5f2ea', bgSoft: '#efebe2', card: '#fdfbf6', cardHover: '#f8f5ee',
    primary: '#224d48', accent: '#b54534', navAccent: '#237a67', railBg: '#1d3f3b',
    railActive: '#f6efe2', railActiveBg: '#49b5a3', railActiveInk: '#0b211d',
    inkPrimary: '#242c2b', inkSecondary: '#5f6865', inkMuted: '#8f9793',
    border: 'rgba(34,60,56,0.13)',
    shadow: '0 2px 10px rgba(34,50,45,0.05), 0 10px 28px rgba(34,50,45,0.05)',
  },
  {
    key: 'celadon', name: '青瓷雨前', desc: '雨过天青 · 瓷青釉色 · 赭石',
    bg: '#edf3f1', bgSoft: '#e2eeeb', card: '#fbfdfc', cardHover: '#f1f8f6',
    primary: '#1d5c63', accent: '#b86e35', navAccent: '#1f7a82', railBg: '#1b4b51',
    railActive: '#e9f5f2', railActiveBg: '#77c4c8', railActiveInk: '#082326',
    inkPrimary: '#213234', inkSecondary: '#54696b', inkMuted: '#829698',
    border: 'rgba(23,92,99,0.14)',
    shadow: '0 2px 10px rgba(22,78,82,0.05), 0 10px 28px rgba(22,78,82,0.05)',
  },
  {
    key: 'xuan', name: '宣纸朱砂', desc: '古宣米白 · 绛红印章 · 黛蓝',
    bg: '#f7f2e6', bgSoft: '#efe7d6', card: '#fffdf8', cardHover: '#faf4e9',
    primary: '#8e2c24', accent: '#2b3a55', navAccent: '#a83a30', railBg: '#5f221d',
    railActive: '#f7e6c4', railActiveBg: '#d0a25a', railActiveInk: '#2b1a0c',
    inkPrimary: '#2e2a24', inkSecondary: '#6a5e50', inkMuted: '#9b8d7b',
    border: 'rgba(120,62,44,0.14)',
    shadow: '0 2px 10px rgba(96,52,32,0.05), 0 10px 28px rgba(96,52,32,0.05)',
  },
  {
    key: 'pine', name: '松烟入墨', desc: '冷素灰纸 · 黛蓝松烟 · 赭金',
    bg: '#f0f2f5', bgSoft: '#e6eaef', card: '#fcfdfe', cardHover: '#f4f7fa',
    primary: '#253b56', accent: '#a87827', navAccent: '#2f5683', railBg: '#1e3046',
    railActive: '#e7eef6', railActiveBg: '#73a1d1', railActiveInk: '#0c1724',
    inkPrimary: '#222b36', inkSecondary: '#566372', inkMuted: '#8591a0',
    border: 'rgba(37,59,86,0.14)',
    shadow: '0 2px 10px rgba(28,48,72,0.05), 0 10px 28px rgba(28,48,72,0.05)',
  },
  {
    key: 'haitang', name: '海棠春晓', desc: '海棠粉笺 · 胭脂红 · 青黛',
    bg: '#f8f0ee', bgSoft: '#f2e4e1', card: '#fffbfa', cardHover: '#fcf4f2',
    primary: '#9c4056', accent: '#417a86', navAccent: '#a24159', railBg: '#572432',
    railActive: '#f8e8df', railActiveBg: '#d58796', railActiveInk: '#2a1018',
    inkPrimary: '#35272b', inkSecondary: '#6d5a60', inkMuted: '#9d8a90',
    border: 'rgba(120,64,76,0.14)',
    shadow: '0 2px 10px rgba(96,48,58,0.05), 0 10px 28px rgba(96,48,58,0.05)',
  },
  {
    key: 'autumn', name: '琥珀秋笺', desc: '蜂蜜米笺 · 栗棕 · 松石青',
    bg: '#faf3e1', bgSoft: '#f2e8cc', card: '#fffcf3', cardHover: '#fbf5e5',
    primary: '#7a4a1f', accent: '#2f7d6c', navAccent: '#855222', railBg: '#452813',
    railActive: '#fbeed4', railActiveBg: '#dda94a', railActiveInk: '#2a1a08',
    inkPrimary: '#352b1e', inkSecondary: '#6f604c', inkMuted: '#9b8c75',
    border: 'rgba(122,74,31,0.15)',
    shadow: '0 2px 10px rgba(94,62,22,0.05), 0 10px 28px rgba(94,62,22,0.05)',
  },
  // ---------- 暗夜主题 ----------
  {
    key: 'night', name: '墨夜灯窗', desc: '墨夜底 · 青玉灯 · 朱霞点缀',
    bg: '#13161b', bgSoft: '#181c23', card: '#1c2129', cardHover: '#232935',
    primary: '#3fa796', accent: '#e06752', dark: true,
    railBg: '#0f1217', railActive: '#6fd3ab', railActiveBg: '#3fa796', railActiveInk: '#0b211d',
    navAccent: '#4cc4ad', border: 'rgba(255,255,255,0.1)',
    inkPrimary: '#e9edeb', inkSecondary: '#b3bdc0', inkMuted: '#869196',
    shadow: '0 6px 22px rgba(0,4,3,0.42)',
  },
  {
    key: 'night-indigo', name: '靛蓝夜读', desc: '深海靛蓝 · 月白蓝光 · 琥珀台灯',
    bg: '#0d1424', bgSoft: '#121b2e', card: '#17223a', cardHover: '#1e2b47',
    primary: '#6ea8ff', accent: '#f0b069', dark: true,
    railBg: '#080d18', railActive: '#8fc0ff', railActiveBg: '#6ea8ff', railActiveInk: '#0a1322',
    navAccent: '#8fc0ff', border: 'rgba(150,185,255,0.14)',
    inkPrimary: '#e7edf9', inkSecondary: '#b4c2da', inkMuted: '#7f8faa',
    shadow: '0 6px 22px rgba(1,4,12,0.45)',
  },
  {
    key: 'night-plum', name: '绛紫夜阑', desc: '绛紫夜幕 · 兰紫微光 · 杏黄暖灯',
    bg: '#17111d', bgSoft: '#1f1728', card: '#261d31', cardHover: '#30253d',
    primary: '#bd8de8', accent: '#e8a26b', dark: true,
    railBg: '#100b15', railActive: '#d2aaf5', railActiveBg: '#bd8de8', railActiveInk: '#1a1024',
    navAccent: '#d2aaf5', border: 'rgba(214,180,255,0.14)',
    inkPrimary: '#f0e9f6', inkSecondary: '#c7b9d4', inkMuted: '#9586a5',
    shadow: '0 6px 22px rgba(8,2,14,0.45)',
  },
  {
    key: 'night-forest', name: '松风夜雨', desc: '松绿夜雨 · 青玉映光 · 暖灯橘黄',
    bg: '#0e1814', bgSoft: '#13211b', card: '#182a22', cardHover: '#1f352b',
    primary: '#5fc39c', accent: '#e3aa5e', dark: true,
    railBg: '#08110d', railActive: '#7ed8b6', railActiveBg: '#5fc39c', railActiveInk: '#061611',
    navAccent: '#7ed8b6', border: 'rgba(150,230,195,0.13)',
    inkPrimary: '#e9f2ed', inkSecondary: '#b6cbc0', inkMuted: '#81998c',
    shadow: '0 6px 22px rgba(0,8,5,0.45)',
  },
  {
    key: 'night-ember', name: '炉火暖夜', desc: '暖褐夜读 · 炭火琥珀 · 低蓝柔光',
    bg: '#1a1410', bgSoft: '#221a14', card: '#291f18', cardHover: '#33271e',
    primary: '#d99a5b', accent: '#cc6f58', dark: true,
    railBg: '#110d09', railActive: '#e8b176', railActiveBg: '#d99a5b', railActiveInk: '#1c1108',
    navAccent: '#e8b176', border: 'rgba(255,210,165,0.13)',
    inkPrimary: '#f3eadf', inkSecondary: '#d0bda8', inkMuted: '#9e8b79',
    shadow: '0 6px 22px rgba(8,3,0,0.45)',
  },
  {
    key: 'night-graphite', name: '玄墨流金', desc: '玄黑石墨 · 流金墨线 · 朱砂点印',
    bg: '#101013', bgSoft: '#17171b', card: '#1d1d22', cardHover: '#26262c',
    primary: '#d4af6a', accent: '#d06f5c', dark: true,
    railBg: '#0a0a0c', railActive: '#e2c184', railActiveBg: '#d4af6a', railActiveInk: '#181208',
    navAccent: '#e0c184', border: 'rgba(255,238,205,0.12)',
    inkPrimary: '#efeae0', inkSecondary: '#c0b9ac', inkMuted: '#8e887c',
    shadow: '0 6px 22px rgba(0,0,0,0.5)',
  },
]

export const LIGHT_PRESETS = PRESETS.filter(p => !p.dark)
export const DARK_PRESETS = PRESETS.filter(p => p.dark)

type RGB = [number, number, number]

function parseColor(color: string): RGB | null {
  const c = String(color || '').trim()
  if (!c) return null
  if (c.startsWith('#')) {
    const clean = c.slice(1)
    const full = clean.length === 3 ? clean.split('').map(ch => ch + ch).join('') : clean
    if (!/^[0-9a-fA-F]{6}$/.test(full)) return null
    const num = parseInt(full, 16)
    return [(num >> 16) & 255, (num >> 8) & 255, num & 255]
  }
  const m = c.match(/rgba?\(\s*(\d+)[,\s]+(\d+)[,\s]+(\d+)/i)
  if (!m) return null
  return [Number(m[1]), Number(m[2]), Number(m[3])]
}

function rgbString([r, g, b]: RGB): string {
  return `rgb(${Math.round(r)}, ${Math.round(g)}, ${Math.round(b)})`
}

function shade(hex: string, factor: number): string {
  const c = parseColor(hex)
  if (!c) return hex
  let [r, g, b] = c
  if (factor < 0) { r *= 1 + factor; g *= 1 + factor; b *= 1 + factor }
  else { r = r + (255 - r) * factor; g = g + (255 - g) * factor; b = b + (255 - b) * factor }
  return rgbString([r, g, b])
}

function rgba(hex: string, a: number): string {
  const c = parseColor(hex)
  if (!c) return hex
  return `rgba(${c[0]}, ${c[1]}, ${c[2]}, ${a})`
}

/** 取 "r, g, b" 片段，供层级阴影按主题色着色使用 */
function tintOf(hex: string): string {
  const c = parseColor(hex)
  if (!c) return '34, 50, 45'
  return `${c[0]}, ${c[1]}, ${c[2]}`
}

// 两个颜色按比例混合（t=0 取 a，t=1 取 b），支持 #hex 与 rgb(...)
function mixColor(a: string, b: string, t: number): string {
  const ca = parseColor(a)
  const cb = parseColor(b)
  if (!ca || !cb) return a
  const mix = (i: number) => ca[i] + (cb[i] - ca[i]) * t
  return rgbString([mix(0), mix(1), mix(2)])
}

function srgbChannel(v: number): number {
  const s = v / 255
  return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4)
}

function luminance(color: string): number {
  const c = parseColor(color)
  if (!c) return 0
  return 0.2126 * srgbChannel(c[0]) + 0.7152 * srgbChannel(c[1]) + 0.0722 * srgbChannel(c[2])
}

function contrast(a: string, b: string): number {
  const la = luminance(a)
  const lb = luminance(b)
  return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05)
}

// 按真实对比度选择前景色，避免暗夜主题的亮主色按钮上出现低对比白字
export function readableOn(bg: string): string {
  return contrast(bg, '#ffffff') >= contrast(bg, '#14171c') ? '#ffffff' : '#14171c'
}

// 感知亮度判断（支持 #hex / rgb(...)），确保任何自定义底色下文字色与 Naive UI 明暗模式不会撕裂
function isDarkColor(color: string): boolean {
  const c = parseColor(color)
  if (!c) return false
  return (0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2]) / 255 < 0.45
}

export interface ResolvedPalette {
  dark: boolean
  bg: string
  bgSoft: string
  card: string
  cardHover: string
  inkPrimary: string
  inkSecondary: string
  inkMuted: string
  primary: string
  primaryHover: string
  primaryPressed: string
  onPrimary: string
  navAccent: string
  accent: string
  accentInk: string
  brandSoft: string
  brandBorder: string
  accentSoft: string
  border: string
  shadow: string
  railBg: string
  railInk: string
  railActive: string
  railActiveBg: string
  railActiveInk: string
  imgPaper: string
  tableHead: string
  tableHover: string
  /** 主题专属光影与品牌渐变（主题卡预览、强调卡复用） */
  elev1: string
  elev2: string
  elev3: string
  gradBrand: string
  glowBrand: string
  /** 可直接写入 :root 的 CSS 变量表 */
  vars: Record<string, string>
}

export interface ThemeStateInput {
  primary?: string
  accent?: string
  customBg?: string
  customCard?: string
}

const DARK_STATUS: Record<string, string> = {
  '--st-right-text': '#6fd3ab',
  '--st-right-bg': 'rgba(59, 155, 118, 0.2)',
  '--st-right-border': 'rgba(111, 211, 171, 0.45)',
  '--st-part-text': '#f0c060',
  '--st-part-bg': 'rgba(212, 154, 42, 0.2)',
  '--st-part-border': 'rgba(240, 192, 96, 0.45)',
  '--st-wrong-text': '#f28576',
  '--st-wrong-bg': 'rgba(211, 84, 69, 0.2)',
  '--st-wrong-border': 'rgba(242, 133, 118, 0.45)',
  '--st-mine-text': '#78b7ec',
  '--st-mine-bg': 'rgba(64, 126, 176, 0.22)',
  '--st-mine-border': 'rgba(120, 183, 236, 0.45)',
}

const LIGHT_STATUS: Record<string, string> = {
  '--st-right-text': '#267455',
  '--st-right-bg': 'rgba(59, 155, 118, 0.14)',
  '--st-right-border': 'rgba(59, 155, 118, 0.5)',
  '--st-part-text': '#9c6b10',
  '--st-part-bg': 'rgba(212, 154, 42, 0.18)',
  '--st-part-border': 'rgba(212, 154, 42, 0.5)',
  '--st-wrong-text': '#c44334',
  '--st-wrong-bg': 'rgba(211, 84, 69, 0.13)',
  '--st-wrong-border': 'rgba(211, 84, 69, 0.5)',
  '--st-mine-text': '#2f6690',
  '--st-mine-bg': 'rgba(64, 126, 176, 0.13)',
  '--st-mine-border': 'rgba(64, 126, 176, 0.5)',
}

/** 把预设 + 用户微调解析为完整调色板与 CSS 令牌；纯函数，主题中心预览也复用同一份结果 */
export function resolvePalette(preset: SkinPreset, input: ThemeStateInput = {}): ResolvedPalette {
  const primary = input.primary || preset.primary
  const accent = input.accent || preset.accent
  const customBg = input.customBg || ''
  const customCard = input.customCard || ''
  const dark = customBg ? isDarkColor(customBg) : !!preset.dark

  const bg = customBg || preset.bg
  const card = customCard || preset.card
  const bgSoft = customBg
    ? mixColor(bg, dark ? '#ffffff' : '#000000', dark ? 0.03 : 0.025)
    : (preset.bgSoft || (dark ? mixColor(bg, card, 0.45) : mixColor(bg, '#000000', 0.025)))
  const cardHover = customCard
    ? mixColor(card, dark ? '#ffffff' : '#000000', dark ? 0.055 : 0.03)
    : (preset.cardHover || (dark ? mixColor(card, '#ffffff', 0.06) : mixColor(card, '#000000', 0.03)))

  const inkPrimary = preset.inkPrimary || (dark ? '#eceae3' : '#222b2d')
  const inkSecondary = preset.inkSecondary || (dark ? '#b4bcc2' : '#5d686b')
  const inkMuted = preset.inkMuted || (dark ? '#848e96' : '#8c9597')
  const border = preset.border || (dark ? 'rgba(255,255,255,0.1)' : 'rgba(34,60,56,0.12)')
  const shadow = preset.shadow || (dark
    ? '0 4px 16px rgba(0, 0, 0, 0.28)'
    : '0 2px 10px rgba(34, 50, 45, 0.05), 0 10px 28px rgba(34, 50, 45, 0.04)')

  const primaryHover = dark ? mixColor(primary, '#ffffff', 0.16) : shade(primary, 0.18)
  const primaryPressed = dark ? mixColor(primary, '#000000', 0.14) : shade(primary, -0.15)
  const onPrimary = readableOn(primary)
  const accentInk = readableOn(accent)
  const primaryChanged = primary.toLowerCase() !== preset.primary.toLowerCase()
  const navAccent = !primaryChanged && !(dark && !preset.dark) && preset.navAccent
    ? preset.navAccent
    : (dark ? mixColor(primary, '#ffffff', 0.24) : shade(primary, 0.15))
  const brandSoft = rgba(primary, dark ? 0.2 : 0.09)
  const brandBorder = rgba(primary, dark ? 0.4 : 0.22)
  const accentSoft = rgba(accent, dark ? 0.22 : 0.1)

  // 明色主题改写主色时，轨道底色跟随新主色压暗；暗夜主题保留各自定制的深轨
  let railBg = preset.railBg
  if (!railBg) railBg = dark ? '#0f1217' : shade(primary, -0.28)
  else if (!preset.dark && primaryChanged) railBg = shade(primary, -0.28)
  const railInk = preset.railInk || (dark ? 'rgba(236, 234, 227, 0.72)' : 'rgba(248, 244, 234, 0.78)')
  const railActiveFollows = primaryChanged || (dark && !preset.dark)
  const railActive = !railActiveFollows && preset.railActive ? preset.railActive : (dark ? primary : '#f6efe2')
  const railActiveBg = !railActiveFollows && preset.railActiveBg
    ? preset.railActiveBg
    : (dark || primaryChanged ? primary : '#3fa796')
  const railActiveInk = !railActiveFollows && preset.railActiveInk ? preset.railActiveInk : readableOn(railActiveBg)
  const imgPaper = preset.imgPaper || (dark ? '#faf8f3' : '#ffffff')
  const tableHead = preset.tableHead || (dark ? cardHover : bgSoft)
  const tableHover = mixColor(cardHover, dark ? '#ffffff' : '#000000', dark ? 0.025 : 0.02)

  // ---- 层级阴影 / 光泽 / 品牌渐变：让不同主题拥有各自的光影气质，而不是共用一套灰影 ----
  const shadowInk = dark ? '0, 0, 0' : tintOf(primary)
  const elev1 = dark
    ? `0 1px 2px rgba(0,0,0,.34), 0 3px 10px rgba(0,0,0,.26)`
    : `0 1px 2px rgba(${shadowInk},.055), 0 3px 9px rgba(${shadowInk},.05)`
  const elev2 = dark
    ? `0 2px 8px rgba(0,0,0,.36), 0 14px 30px rgba(0,0,0,.34)`
    : `0 2px 6px rgba(${shadowInk},.06), 0 14px 30px rgba(${shadowInk},.09)`
  const elev3 = dark
    ? `0 8px 22px rgba(0,0,0,.42), 0 28px 60px rgba(0,0,0,.46)`
    : `0 8px 18px rgba(${shadowInk},.09), 0 28px 58px rgba(${shadowInk},.13)`
  const sheen = dark
    ? `linear-gradient(135deg, ${rgba(primary, 0.16)}, transparent 52%)`
    : `linear-gradient(135deg, rgba(255,255,255,.85), rgba(255,255,255,0) 48%)`
  const sheenSoft = `linear-gradient(180deg, ${mixColor(card, primary, dark ? 0.06 : 0.035)}, ${card})`
  const gradBrand = `linear-gradient(135deg, ${primary}, ${mixColor(primary, accent, dark ? 0.35 : 0.28)})`
  const glowBrand = rgba(primary, dark ? 0.42 : 0.24)

  const vars: Record<string, string> = {
    '--paper-bg': bg,
    '--paper-bg-soft': bgSoft,
    '--paper-card': card,
    '--paper-card-hover': cardHover,
    '--brand': primary,
    '--on-brand': onPrimary,
    '--nav-accent': navAccent,
    '--accent': accent,
    '--accent-ink': accentInk,
    '--brand-soft': brandSoft,
    '--brand-border': brandBorder,
    '--accent-soft': accentSoft,
    '--rail-bg': railBg,
    '--rail-ink': railInk,
    '--rail-active': railActive,
    '--rail-active-bg': railActiveBg,
    '--rail-active-ink': railActiveInk,
    '--ink-primary': inkPrimary,
    '--ink-secondary': inkSecondary,
    '--ink-muted': inkMuted,
    '--border-soft': border,
    '--shadow-paper': shadow,
    '--shadow-hover': elev3,
    '--elev-1': elev1,
    '--elev-2': elev2,
    '--elev-3': elev3,
    '--sheen': sheen,
    '--sheen-soft': sheenSoft,
    '--grad-brand': gradBrand,
    '--glow-brand': glowBrand,
    '--img-paper': imgPaper,
    ...(dark ? DARK_STATUS : LIGHT_STATUS),
  }

  return {
    dark, bg, bgSoft, card, cardHover,
    inkPrimary, inkSecondary, inkMuted,
    primary, primaryHover, primaryPressed, onPrimary,
    navAccent, accent, accentInk,
    brandSoft, brandBorder, accentSoft,
    border, shadow,
    railBg, railInk, railActive, railActiveBg, railActiveInk,
    imgPaper, tableHead, tableHover,
    elev1, elev2, elev3, gradBrand, glowBrand,
    vars,
  }
}

/** 主题卡片预览用：解析预设自身的完整调色板（不叠加用户微调） */
export function presetPalette(preset: SkinPreset): ResolvedPalette {
  return resolvePalette(preset)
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
    palette(): ResolvedPalette {
      return resolvePalette(this.preset, {
        primary: this.primary,
        accent: this.accent,
        customBg: this.customBg,
        customCard: this.customCard,
      })
    },
    naiveTheme(): GlobalTheme | null {
      return this.palette.dark ? darkTheme : null
    },
    themeOverrides(): GlobalThemeOverrides {
      const p = this.palette
      const success = p.dark ? '#3fb98f' : '#2c8a6b'
      const warning = p.dark ? '#d9a441' : '#c98a2b'
      const error = p.dark ? '#e06a58' : '#c44332'
      return {
        common: {
          primaryColor: p.primary,
          primaryColorHover: p.primaryHover,
          primaryColorPressed: p.primaryPressed,
          primaryColorSuppl: p.primaryHover,
          infoColor: p.primary,
          infoColorHover: p.primaryHover,
          infoColorPressed: p.primaryPressed,
          infoColorSuppl: p.primaryHover,
          successColor: success,
          warningColor: warning,
          errorColor: error,
          bodyColor: p.bg,
          cardColor: p.card,
          modalColor: p.card,
          popoverColor: p.card,
          tableColor: p.card,
          tableHeaderColor: p.tableHead,
          tableColorHover: p.tableHover,
          inputColor: p.dark ? p.bgSoft : mixColor(p.card, '#ffffff', 0.72),
          hoverColor: p.cardHover,
          pressedColor: p.bgSoft,
          actionColor: p.bgSoft,
          codeColor: p.bgSoft,
          textColorBase: p.inkPrimary,
          textColor1: p.inkPrimary,
          textColor2: p.inkPrimary,
          textColor3: p.inkSecondary,
          borderColor: p.border,
          dividerColor: p.border,
          borderRadius: '8px',
          fontSize: '14px',
        },
        Button: {
          textColorPrimary: p.onPrimary,
          textColorHoverPrimary: p.onPrimary,
          textColorPressedPrimary: p.onPrimary,
          textColorFocusPrimary: p.onPrimary,
        },
        Card: {
          color: p.card,
          colorModal: p.card,
          colorPopover: p.card,
          colorEmbedded: p.bgSoft,
          borderColor: p.border,
          titleTextColor: p.inkPrimary,
        },
        Select: {
          peers: {
            InternalSelection: {
              // 占位符/箭头用次级墨色，避免空选择器看起来像禁用态
              placeholderColor: p.inkSecondary,
              arrowColor: p.inkSecondary,
              textColor: p.inkPrimary,
            },
          },
        },
        Tag: {
          colorPrimary: p.brandSoft,
          textColorPrimary: p.primary,
          borderPrimary: `1px solid ${p.brandBorder}`,
          colorInfo: p.brandSoft,
          textColorInfo: p.primary,
          borderInfo: `1px solid ${p.brandBorder}`,
        },
        Tabs: {
          // 分段切换（登录/注册、页签组）：轨道比卡片略沉，选中滑块用主色轻混并抬高文字对比
          colorSegment: p.bgSoft,
          tabColorSegment: p.dark ? mixColor(p.cardHover, p.primary, 0.16) : p.card,
          tabTextColorSegment: p.inkSecondary,
          tabTextColorHoverSegment: p.inkPrimary,
          tabTextColorActiveSegment: p.primary,
          tabTextColorDisabledSegment: p.inkMuted,
          barColor: p.primary,
        },
        DataTable: {
          thColor: p.tableHead,
          thColorHover: p.tableHover,
          tdColor: p.card,
          tdColorHover: p.tableHover,
        },
      }
    },
  },
  actions: {
    apply() {
      const p = this.palette
      // 自愈：dark 始终跟解析后的实际明暗一致（自动修复旧版日间/夜间按钮遗留的脏 localStorage）
      this.dark = p.dark
      const root = document.documentElement
      root.dataset.theme = p.dark ? 'dark' : 'light'
      root.dataset.skin = this.presetKey
      root.style.colorScheme = p.dark ? 'dark' : 'light'
      for (const [k, v] of Object.entries(p.vars as Record<string, string>)) root.style.setProperty(k, v)
      localStorage.setItem('ks-theme', JSON.stringify({
        presetKey: this.presetKey,
        primary: this.primary,
        accent: this.accent,
        dark: this.dark,
        customBg: this.customBg,
        customCard: this.customCard,
      }))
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