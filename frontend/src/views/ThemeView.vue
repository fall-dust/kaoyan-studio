<script setup lang="ts">
import { computed, ref } from 'vue'
import { NButton, NCard, NDivider, NTag, useMessage } from 'naive-ui'
import AppColorPicker from '@/components/AppColorPicker.vue'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import { DARK_PRESETS, LIGHT_PRESETS, presetPalette, useThemeStore } from '@/stores/theme'
import type { SkinPreset } from '@/stores/theme'

const theme = useThemeStore()
const message = useMessage()

const PREVIEW_PALETTES = new Map<string, ReturnType<typeof presetPalette>>()
for (const p of [...LIGHT_PRESETS, ...DARK_PRESETS]) PREVIEW_PALETTES.set(p.key, presetPalette(p))
function palOf(p: SkinPreset) {
  return PREVIEW_PALETTES.get(p.key) || presetPalette(p)
}

const mode = ref<'light' | 'dark'>(theme.palette.dark ? 'dark' : 'light')
const modeItems = computed(() => [
  { value: 'light' as const, label: `明色 · ${LIGHT_PRESETS.length}` },
  { value: 'dark' as const, label: `暗夜 · ${DARK_PRESETS.length}` },
])
const visiblePresets = computed(() => (mode.value === 'dark' ? DARK_PRESETS : LIGHT_PRESETS))

const current = computed(() => theme.palette)
const currentPreset = computed(() => theme.preset)

function pick(p: SkinPreset) {
  if (theme.presetKey === p.key) return
  theme.usePreset(p.key)
  mode.value = p.dark ? 'dark' : 'light'
  message.success(`已切换到「${p.name}」`)
}

function resetCurrent() {
  theme.usePreset(theme.presetKey)
  message.info('已还原为当前主题的默认配色')
}
</script>

<template>
  <div class="page-wrap tt-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">主题中心</h1>
        <div class="page-subtitle">整套纸墨配色、层级光影与动效曲线随主题联动；全局组件、编辑器与图表统一跟随</div>
      </div>
      <SegmentedSlider v-model="mode" :items="modeItems" />
    </div>

    <!-- 当前主题实况预览 -->
    <section class="paper-card tt-hero ks-sheen ks-rise">
      <div class="tt-hero-main">
        <div class="tt-hero-title">
          <span class="tt-hero-seal" :style="{ background: current.accent, color: current.accentInk }">墨</span>
          <div>
            <h2>{{ currentPreset.name }}</h2>
            <p>{{ currentPreset.desc }}</p>
          </div>
        </div>
        <div class="tt-hero-tags">
          <NTag size="small" round :bordered="false" type="primary">{{ current.dark ? '暗夜主题' : '明色主题' }}</NTag>
          <span class="ui-chip">{{ currentPreset.dark ? '低眩光长时阅读' : '纸感高亮日间' }}</span>
        </div>
        <div class="tt-hero-swatches">
          <button
            v-for="s in [
              { k: '纸面', c: current.bg },
              { k: '卡片', c: current.card },
              { k: '主色', c: current.primary },
              { k: '点缀', c: current.accent },
              { k: '轨道', c: current.railBg },
            ]"
            :key="s.k"
            type="button"
            class="tt-swatch"
            :title="`${s.k}：${s.c}`"
            :style="{ background: s.c }"
          ><span>{{ s.k }}</span></button>
        </div>
      </div>
      <div class="tt-hero-side" :style="{ background: current.gradBrand }">
        <div class="tt-hero-sample">
          <div class="tt-sample-row">
            <span class="tt-sample-btn">主按钮</span>
            <span class="tt-sample-btn ghost">次按钮</span>
          </div>
          <div class="tt-sample-bar"><i /></div>
          <div class="tt-sample-row">
            <span class="tt-sample-chip ok">判对</span>
            <span class="tt-sample-chip part">部分得分</span>
            <span class="tt-sample-chip bad">失分</span>
          </div>
        </div>
        <NButton size="small" secondary class="tt-reset" @click="resetCurrent">还原当前主题</NButton>
      </div>
    </section>

    <!-- 主题卡片 -->
    <div class="tt-grid ks-stagger">
      <div
        v-for="p in visiblePresets"
        :key="p.key"
        class="paper-card tt-card ks-lift"
        :class="{ active: theme.presetKey === p.key }"
        role="button"
        tabindex="0"
        @click="pick(p)"
        @keydown.enter.prevent="pick(p)"
        @keydown.space.prevent="pick(p)"
      >
        <div class="tt-preview" :style="{ background: palOf(p).bg }">
          <div class="tt-prev-rail" :style="{ background: palOf(p).railBg }">
            <span class="tt-prev-seal" :style="{ background: palOf(p).accent, color: palOf(p).accentInk }">书</span>
            <span class="tt-prev-dot" :style="{ background: palOf(p).railActiveBg }" />
            <span class="tt-prev-line" :style="{ background: palOf(p).railInk }" />
            <span class="tt-prev-line short" :style="{ background: palOf(p).railInk }" />
          </div>
          <div class="tt-prev-body">
            <div class="tt-prev-top" :style="{ background: palOf(p).card, borderColor: palOf(p).border }">
              <span class="tt-prev-title" :style="{ background: palOf(p).inkPrimary }" />
              <span class="tt-prev-pill" :style="{ background: palOf(p).brandSoft, borderColor: palOf(p).brandBorder }" />
            </div>
            <div class="tt-prev-main">
              <div class="tt-prev-card" :style="{ background: palOf(p).card, borderColor: palOf(p).border, boxShadow: palOf(p).vars['--elev-1'] }">
                <span class="tt-prev-text" :style="{ background: palOf(p).inkPrimary }" />
                <span class="tt-prev-text mid" :style="{ background: palOf(p).inkSecondary }" />
                <span class="tt-prev-text short" :style="{ background: palOf(p).inkMuted }" />
                <div class="tt-prev-chips">
                  <span :style="{ background: palOf(p).primary, color: palOf(p).onPrimary }">主</span>
                  <span :style="{ background: palOf(p).accentSoft, color: palOf(p).accent }">点</span>
                </div>
              </div>
              <div class="tt-prev-side">
                <span class="tt-prev-tile" :style="{ background: palOf(p).gradBrand }" />
                <span class="tt-prev-tile soft" :style="{ background: palOf(p).bgSoft, borderColor: palOf(p).border }" />
              </div>
            </div>
          </div>
          <transition name="fade">
            <span v-if="theme.presetKey === p.key" class="tt-active-badge">使用中</span>
          </transition>
        </div>
        <div class="tt-meta">
          <div class="tt-meta-row">
            <strong>{{ p.name }}</strong>
            <NTag size="tiny" :bordered="false" :type="p.dark ? 'info' : 'default'">{{ p.dark ? '暗夜' : '明色' }}</NTag>
          </div>
          <div class="muted-sm">{{ p.desc }}</div>
          <div class="tt-swatches-mini">
            <span v-for="(c, i) in [palOf(p).bg, palOf(p).card, palOf(p).primary, palOf(p).accent]" :key="i" :style="{ background: c }" :title="c" />
          </div>
        </div>
      </div>
    </div>

    <NCard class="paper-card tt-fine" title="精细令牌微调" :bordered="false">
      <div class="tt-token-grid">
        <div>
          <div class="tok-label">主色 · 品牌与选中态</div>
          <AppColorPicker v-model:value="theme.primary" @update:value="theme.apply" />
        </div>
        <div>
          <div class="tok-label">点缀色 · 印章与重点标记</div>
          <AppColorPicker v-model:value="theme.accent" @update:value="theme.apply" />
        </div>
        <div>
          <div class="tok-label">纸面底色（可选）</div>
          <AppColorPicker :value="theme.customBg || theme.palette.bg" @update:value="(v) => { theme.customBg = v; theme.apply() }" />
        </div>
        <div>
          <div class="tok-label">卡片底色（可选）</div>
          <AppColorPicker :value="theme.customCard || theme.palette.card" @update:value="(v) => { theme.customCard = v; theme.apply() }" />
        </div>
      </div>
      <NDivider />
      <div class="tt-fine-foot">
        <span class="muted-sm">配置即时保存在本地并作用于全局 CSS 令牌与 Naive UI themeOverrides；明暗由所选主题统一控制，原卷 SVG 图统一配白底衬卡保证夜间可读。</span>
        <NButton size="small" @click="resetCurrent">还原当前主题</NButton>
      </div>
    </NCard>
  </div>
</template>

<style scoped>
.tt-wrap { max-width: 1440px; }

/* ---- 当前主题实况 ---- */
.tt-hero { display: grid; grid-template-columns: minmax(0, 1fr) minmax(300px, 380px); gap: 0; margin-bottom: 22px; overflow: hidden; }
.tt-hero-main { padding: 20px 22px; display: flex; flex-direction: column; gap: 14px; }
.tt-hero-title { display: flex; align-items: center; gap: 12px; }
.tt-hero-title h2 { margin: 0; font-family: var(--font-serif); font-size: 19px; letter-spacing: .6px; color: var(--ink-primary); }
.tt-hero-title p { margin: 4px 0 0; font-size: 12.5px; color: var(--ink-secondary); }
.tt-hero-seal { width: 38px; height: 38px; border-radius: 11px; display: inline-flex; align-items: center; justify-content: center; font-family: var(--font-serif); font-size: 19px; font-weight: 800; flex: none; box-shadow: var(--elev-1); }
.tt-hero-tags { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.tt-hero-swatches { display: flex; gap: 10px; flex-wrap: wrap; }
.tt-swatch {
  position: relative; width: 92px; height: 52px; border-radius: var(--radius-sm);
  border: 1px solid var(--border-soft); cursor: pointer; padding: 0;
  box-shadow: var(--elev-1); transition: transform var(--dur-base) var(--ease-spring);
}
.tt-swatch:hover { transform: translateY(-3px) scale(1.02); }
.tt-swatch span {
  position: absolute; left: 0; right: 0; bottom: 0; font-size: 10.5px; line-height: 17px;
  color: var(--ink-secondary); background: color-mix(in srgb, var(--paper-card) 82%, transparent);
  border-top: 1px solid var(--border-soft); border-radius: 0 0 9px 9px;
}
.tt-hero-side { padding: 20px 22px; display: flex; flex-direction: column; justify-content: space-between; gap: 14px; border-left: 1px solid var(--border-soft); }
.tt-hero-sample { display: flex; flex-direction: column; gap: 10px; background: color-mix(in srgb, var(--paper-card) 78%, transparent); border-radius: var(--radius-md); padding: 14px; box-shadow: var(--elev-1); }
.tt-sample-row { display: flex; gap: 8px; flex-wrap: wrap; }
.tt-sample-btn { font-size: 12px; padding: 4px 14px; border-radius: var(--radius-pill); background: var(--brand); color: var(--on-brand); font-weight: 600; }
.tt-sample-btn.ghost { background: transparent; color: var(--brand); border: 1px solid var(--brand-border); }
.tt-sample-bar { height: 7px; border-radius: 4px; background: color-mix(in srgb, var(--ink-muted) 18%, transparent); overflow: hidden; }
.tt-sample-bar i { display: block; height: 100%; width: 68%; border-radius: 4px; background: var(--brand); animation: ks-grow-x 700ms var(--ease-out) both; transform-origin: left; }
.tt-sample-chip { font-size: 11px; padding: 1px 9px; border-radius: var(--radius-pill); border: 1px solid; }
.tt-sample-chip.ok { color: var(--st-right-text); background: var(--st-right-bg); border-color: var(--st-right-border); }
.tt-sample-chip.part { color: var(--st-part-text); background: var(--st-part-bg); border-color: var(--st-part-border); }
.tt-sample-chip.bad { color: var(--st-wrong-text); background: var(--st-wrong-bg); border-color: var(--st-wrong-border); }
.tt-reset { align-self: flex-start; }

/* ---- 主题卡片 ---- */
.tt-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(258px, 1fr)); gap: 16px; }
.tt-card { overflow: hidden; cursor: pointer; outline: none; }
.tt-card.active { border-color: var(--brand); box-shadow: 0 0 0 1px var(--brand), var(--elev-2); }
.tt-card:focus-visible { box-shadow: 0 0 0 2px var(--brand-border), var(--elev-2); }
.tt-preview { position: relative; height: 132px; display: flex; }
.tt-prev-rail { width: 34px; height: 100%; padding: 10px 0; display: flex; flex-direction: column; align-items: center; gap: 8px; }
.tt-prev-seal { width: 20px; height: 20px; border-radius: 6px; display: inline-flex; align-items: center; justify-content: center; font-family: var(--font-serif); font-size: 12px; font-weight: 800; flex: none; }
.tt-prev-dot { width: 14px; height: 14px; border-radius: 5px; flex: none; }
.tt-prev-line { width: 16px; height: 4px; border-radius: 2px; opacity: .55; }
.tt-prev-line.short { width: 10px; opacity: .35; }
.tt-prev-body { flex: 1; min-width: 0; display: flex; flex-direction: column; }
.tt-prev-top { height: 26px; display: flex; align-items: center; justify-content: space-between; padding: 0 10px; border-bottom: 1px solid transparent; }
.tt-prev-title { width: 42%; height: 6px; border-radius: 3px; opacity: .82; }
.tt-prev-pill { width: 28px; height: 12px; border-radius: 999px; border: 1px solid transparent; }
.tt-prev-main { flex: 1; padding: 10px; display: flex; gap: 8px; min-height: 0; }
.tt-prev-card { flex: 1; border-radius: 7px; padding: 9px 10px; border: 1px solid transparent; display: flex; flex-direction: column; gap: 6px; min-width: 0; }
.tt-prev-text { height: 5px; border-radius: 3px; width: 82%; opacity: .78; }
.tt-prev-text.mid { width: 68%; opacity: .5; }
.tt-prev-text.short { width: 42%; opacity: .36; }
.tt-prev-chips { display: flex; gap: 5px; margin-top: auto; }
.tt-prev-chips span { font-size: 9px; line-height: 15px; padding: 0 6px; border-radius: 999px; font-weight: 700; }
.tt-prev-side { width: 34px; display: flex; flex-direction: column; gap: 6px; }
.tt-prev-tile { flex: 1; border-radius: 6px; }
.tt-prev-tile.soft { border: 1px solid transparent; }
.tt-active-badge {
  position: absolute; top: 8px; right: 8px; font-size: 11px; font-weight: 700; line-height: 18px;
  padding: 0 9px; border-radius: var(--radius-pill);
  background: var(--brand); color: var(--on-brand); box-shadow: var(--elev-1);
}
.tt-meta { padding: 12px 14px; }
.tt-meta-row { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.tt-meta-row strong { font-size: 13.5px; color: var(--ink-primary); }
.tt-swatches-mini { display: flex; gap: 5px; margin-top: 9px; }
.tt-swatches-mini span { width: 16px; height: 16px; border-radius: 5px; box-shadow: inset 0 0 0 1px var(--border-soft); }

.tt-fine { margin-top: 24px; }
.tt-token-grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 20px; }
.tok-label { font-size: 12.5px; font-weight: 600; color: var(--ink-secondary); margin-bottom: 8px; }
.tt-fine-foot { display: flex; align-items: center; justify-content: space-between; gap: 14px; flex-wrap: wrap; }

@media (max-width: 1024px) {
  .tt-hero { grid-template-columns: 1fr; }
  .tt-hero-side { border-left: 0; border-top: 1px solid var(--border-soft); }
  .tt-token-grid { grid-template-columns: repeat(2, 1fr); }
}
</style>
