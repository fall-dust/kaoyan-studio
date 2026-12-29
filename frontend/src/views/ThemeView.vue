<script setup lang="ts">
import { NButton, NCard, NSpace, NTag, NDivider } from 'naive-ui'
import AppColorPicker from '@/components/AppColorPicker.vue'
import { DARK_PRESETS, LIGHT_PRESETS, presetPalette, useThemeStore } from '@/stores/theme'
import type { SkinPreset } from '@/stores/theme'

const theme = useThemeStore()

const PREVIEW_PALETTES = new Map<string, ReturnType<typeof presetPalette>>()
for (const p of [...LIGHT_PRESETS, ...DARK_PRESETS]) PREVIEW_PALETTES.set(p.key, presetPalette(p))
function palOf(p: SkinPreset) {
  return PREVIEW_PALETTES.get(p.key) || presetPalette(p)
}

const sections = [
  { key: 'light', title: '明色主题', hint: '清雅纸感，适合日间与明亮环境；每套拥有独立的纸面、墨色、边框与空间轨高光', items: LIGHT_PRESETS },
  { key: 'dark', title: '暗夜主题', hint: '低眩光深底与高可读前景，适合夜间长时刷题；每套暗夜主题拥有独立的底色、卡片层次、点缀色与轨道色', items: DARK_PRESETS },
]

function resetCurrent() {
  theme.usePreset(theme.presetKey)
}
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">主题中心</h1>
        <div class="page-subtitle">选择主题卡片即可切换整套纸墨配色与明暗，全局组件、编辑器与图表统一跟随当前主题</div>
      </div>
      <NTag size="small" type="primary" :bordered="false">
        当前主题：{{ theme.preset.name }} · {{ theme.palette.dark ? '暗夜' : '明色' }}
      </NTag>
    </div>

    <section v-for="sec in sections" :key="sec.key" class="preset-section">
      <div class="section-head">
        <div class="section-title">
          <h2>{{ sec.title }}</h2>
          <span class="section-count">{{ sec.items.length }} 套</span>
        </div>
        <div class="muted-sm">{{ sec.hint }}</div>
      </div>

      <div class="preset-grid">
        <div
          v-for="p in sec.items"
          :key="p.key"
          class="paper-card preset-card"
          :class="{ active: theme.presetKey === p.key, 'is-dark': p.dark }"
          @click="theme.usePreset(p.key)"
        >
          <div class="preset-preview" :style="{ background: palOf(p).bg, borderColor: palOf(p).border }">
            <div class="prev-rail" :style="{ background: palOf(p).railBg }">
              <span class="prev-seal" :style="{ background: palOf(p).accent, color: palOf(p).accentInk }">书</span>
              <span class="prev-rail-dot" :style="{ background: palOf(p).railActiveBg }" />
              <span class="prev-rail-line" :style="{ background: palOf(p).railInk }" />
              <span class="prev-rail-line short" :style="{ background: palOf(p).railInk }" />
            </div>
            <div class="prev-body">
              <div class="prev-top" :style="{ background: palOf(p).card, borderColor: palOf(p).border }">
                <span class="prev-title" :style="{ background: palOf(p).inkPrimary }" />
                <span class="prev-pill" :style="{ background: palOf(p).brandSoft, borderColor: palOf(p).brandBorder }" />
              </div>
              <div class="prev-main">
                <div
                  class="prev-card"
                  :style="{
                    background: palOf(p).card,
                    borderColor: palOf(p).border,
                    boxShadow: p.dark ? '0 4px 12px rgba(0,0,0,.28)' : '0 2px 8px rgba(0,0,0,.06)',
                  }"
                >
                  <span class="prev-line" :style="{ background: palOf(p).inkPrimary }" />
                  <span class="prev-line mid" :style="{ background: palOf(p).inkSecondary }" />
                  <span class="prev-line short" :style="{ background: palOf(p).inkMuted }" />
                  <div class="prev-chips">
                    <span :style="{ background: palOf(p).primary, color: palOf(p).onPrimary }">主</span>
                    <span :style="{ background: palOf(p).accentSoft, color: palOf(p).accent }">点</span>
                  </div>
                </div>
                <div class="prev-side">
                  <span class="prev-tile" :style="{ background: palOf(p).primary, color: palOf(p).onPrimary }" />
                  <span class="prev-tile" :style="{ background: palOf(p).accent, color: palOf(p).accentInk }" />
                  <span class="prev-tile soft" :style="{ background: palOf(p).bgSoft, borderColor: palOf(p).border }" />
                </div>
              </div>
            </div>
          </div>
          <div class="preset-meta">
            <div class="preset-name-row">
              <strong>{{ p.name }}</strong>
              <div class="preset-badges">
                <NTag size="tiny" :type="p.dark ? 'info' : 'default'" :bordered="false">{{ p.dark ? '暗夜' : '明色' }}</NTag>
                <NTag v-if="theme.presetKey === p.key" size="tiny" type="primary" :bordered="false">使用中</NTag>
              </div>
            </div>
            <div class="muted-sm" style="margin-top:4px">{{ p.desc }}</div>
            <div class="preset-swatches">
              <span
                v-for="(c, i) in [palOf(p).bg, palOf(p).card, palOf(p).primary, palOf(p).accent]"
                :key="i"
                :style="{ background: c }"
                :title="c"
              />
            </div>
          </div>
        </div>
      </div>
    </section>

    <NCard class="paper-card" title="精细令牌微调" :bordered="false" style="margin-top:22px">
      <div class="token-grid">
        <div>
          <div class="tok-label">主色（品牌色 / 按钮与选中态）</div>
          <AppColorPicker v-model:value="theme.primary" @update:value="theme.apply" />
        </div>
        <div>
          <div class="tok-label">点缀色（印章 / 重点标记）</div>
          <AppColorPicker v-model:value="theme.accent" @update:value="theme.apply" />
        </div>
        <div>
          <div class="tok-label">自定义纸面底色（可选）</div>
          <AppColorPicker :value="theme.customBg || theme.palette.bg" @update:value="(v) => { theme.customBg = v; theme.apply() }" />
        </div>
        <div>
          <div class="tok-label">自定义卡片底色（可选）</div>
          <AppColorPicker :value="theme.customCard || theme.palette.card" @update:value="(v) => { theme.customCard = v; theme.apply() }" />
        </div>
      </div>
      <NDivider />
      <NSpace justify="space-between" align="center">
        <span class="muted-sm">所有主题配置即时保存在浏览器本地并作用于全局 CSS 变量与 Naive UI themeOverrides，明暗由所选主题统一控制，原卷 SVG 图统一配白底衬卡保证夜间可读。</span>
        <NButton size="small" @click="resetCurrent">还原当前主题</NButton>
      </NSpace>
    </NCard>
  </div>
</template>

<style scoped>
.preset-section + .preset-section { margin-top: 26px; }
.section-head { display: flex; align-items: baseline; justify-content: space-between; gap: 14px; flex-wrap: wrap; margin-bottom: 12px; }
.section-title { display: flex; align-items: center; gap: 8px; }
.section-title h2 { margin: 0; font-family: var(--font-serif); font-size: 17px; letter-spacing: .5px; color: var(--ink-primary); }
.section-count { font-size: 11.5px; line-height: 18px; padding: 0 8px; border-radius: 999px; background: var(--brand-soft); color: var(--nav-accent); font-weight: 600; }
.preset-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(260px, 1fr)); gap: 16px; }
.preset-card { overflow: hidden; cursor: pointer; transition: transform .18s, box-shadow .18s, border-color .18s; }
.preset-card:hover { transform: translateY(-3px); }
.preset-card.active { outline: 2px solid var(--brand); outline-offset: -1px; }
.preset-preview { height: 128px; display: flex; border-bottom: 1px solid transparent; }
.prev-rail { width: 34px; height: 100%; padding: 10px 0; display: flex; flex-direction: column; align-items: center; gap: 8px; }
.prev-seal { width: 20px; height: 20px; border-radius: 6px; display: inline-flex; align-items: center; justify-content: center; font-family: var(--font-serif); font-size: 12px; font-weight: 800; flex-shrink: 0; }
.prev-rail-dot { width: 14px; height: 14px; border-radius: 5px; flex-shrink: 0; }
.prev-rail-line { width: 16px; height: 4px; border-radius: 2px; opacity: .55; }
.prev-rail-line.short { width: 10px; opacity: .35; }
.prev-body { flex: 1; min-width: 0; display: flex; flex-direction: column; }
.prev-top { height: 26px; display: flex; align-items: center; justify-content: space-between; padding: 0 10px; border-bottom: 1px solid transparent; }
.prev-title { width: 42%; height: 6px; border-radius: 3px; opacity: .82; }
.prev-pill { width: 28px; height: 12px; border-radius: 999px; border: 1px solid transparent; }
.prev-main { flex: 1; padding: 10px; display: flex; gap: 8px; min-height: 0; }
.prev-card { flex: 1; border-radius: 7px; padding: 9px 10px; border: 1px solid transparent; display: flex; flex-direction: column; gap: 6px; min-width: 0; }
.prev-line { height: 5px; border-radius: 3px; width: 82%; opacity: .78; }
.prev-line.mid { width: 68%; opacity: .5; }
.prev-line.short { width: 42%; opacity: .36; }
.prev-chips { display: flex; gap: 5px; margin-top: auto; }
.prev-chips span { font-size: 9px; line-height: 15px; padding: 0 6px; border-radius: 999px; font-weight: 700; }
.prev-side { width: 34px; display: flex; flex-direction: column; gap: 6px; }
.prev-tile { flex: 1; border-radius: 6px; display: inline-flex; align-items: center; justify-content: center; font-size: 9px; font-weight: 700; }
.prev-tile.soft { border: 1px solid transparent; }
.preset-meta { padding: 12px 14px; }
.preset-name-row { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.preset-badges { display: inline-flex; align-items: center; gap: 4px; flex-shrink: 0; }
.preset-swatches { display: flex; gap: 5px; margin-top: 9px; }
.preset-swatches span { width: 16px; height: 16px; border-radius: 5px; box-shadow: inset 0 0 0 1px var(--border-soft); }
.token-grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 20px; }
.tok-label { font-size: 12.5px; font-weight: 600; color: var(--ink-secondary); margin-bottom: 8px; }
@media (max-width: 900px) {
  .token-grid { grid-template-columns: repeat(2, 1fr); }
}
</style>