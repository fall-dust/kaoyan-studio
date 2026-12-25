<script setup lang="ts">
import { NButton, NCard, NSpace, NColorPicker, NSwitch, NTag, NDivider } from 'naive-ui'
import { PRESETS, useThemeStore } from '@/stores/theme'

const theme = useThemeStore()

function resetCustomBg() {
  theme.customBg = ''
  theme.customCard = ''
  theme.apply()
}
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">主题中心</h1>
        <div class="page-subtitle">多皮肤预设 · 自定义墨青主色与印章朱砂 · 明暗自适应（图标、组件与编辑器同步跟随）</div>
      </div>
      <NSpace align="center">
        <span class="muted" style="font-size:13px">暗夜模式</span>
        <NSwitch :value="theme.dark" @update:value="() => theme.toggleDark()" />
      </NSpace>
    </div>

    <div class="preset-grid">
      <div v-for="p in PRESETS" :key="p.key" class="paper-card preset-card" :class="{ active: theme.presetKey === p.key }" @click="theme.usePreset(p.key)">
        <div class="preset-preview" :style="{ background: p.bg, borderColor: p.bg === '#13161b' ? 'rgba(255,255,255,.15)' : 'rgba(0,0,0,.08)' }">
          <div class="prev-rail" :style="{ background: p.railBg }" />
          <div class="prev-body">
            <div class="prev-bar" :style="{ background: p.primary }" />
            <div class="prev-card" :style="{ background: p.card }">
              <div class="prev-line" :style="{ background: p.primary }" />
              <div class="prev-line short" :style="{ background: p.accent }" />
            </div>
          </div>
        </div>
        <div style="padding:12px 14px">
          <div style="display:flex; justify-content:space-between; align-items:center">
            <strong>{{ p.name }}</strong>
            <NTag v-if="theme.presetKey === p.key" size="tiny" type="primary" :bordered="false">使用中</NTag>
          </div>
          <div class="muted-sm" style="margin-top:4px">{{ p.desc }}</div>
        </div>
      </div>
    </div>

    <NCard class="paper-card" title="精细令牌微调" :bordered="false" style="margin-top:20px">
      <div class="token-grid">
        <div>
          <div class="tok-label">主色（墨青 / 自定义品牌色）</div>
          <NColorPicker v-model:value="theme.primary" :show-alpha="false" @update:value="theme.apply" />
        </div>
        <div>
          <div class="tok-label">点缀色（朱砂 / 印章色）</div>
          <NColorPicker v-model:value="theme.accent" :show-alpha="false" @update:value="theme.apply" />
        </div>
        <div>
          <div class="tok-label">自定义纸面底色（可选）</div>
          <NColorPicker :value="theme.customBg || (theme.dark ? '#13161b' : theme.preset.bg)" :show-alpha="false" @update:value="(v) => { theme.customBg = v; theme.apply() }" />
        </div>
        <div>
          <div class="tok-label">自定义卡片底色（可选）</div>
          <NColorPicker :value="theme.customCard || (theme.dark ? '#1c2129' : theme.preset.card)" :show-alpha="false" @update:value="(v) => { theme.customCard = v; theme.apply() }" />
        </div>
      </div>
      <NDivider />
      <NSpace justify="space-between">
        <span class="muted-sm">所有主题配置即时保存在浏览器本地并作用于全局 CSS 变量与 Naive UI themeOverrides，原卷 SVG 图统一配白底衬卡保证夜间可读。</span>
        <NButton size="small" @click="resetCustomBg">还原当前皮肤底色</NButton>
      </NSpace>
    </NCard>
  </div>
</template>

<style scoped>
.preset-grid { display:grid; grid-template-columns:repeat(auto-fill, minmax(260px, 1fr)); gap:16px; }
.preset-card { overflow:hidden; cursor:pointer; transition:transform .18s, box-shadow .18s; }
.preset-card:hover { transform:translateY(-3px); }
.preset-card.active { outline:2px solid var(--brand); }
.preset-preview { height:120px; display:flex; border-bottom:1px solid rgba(0,0,0,.06); }
.prev-rail { width:28px; height:100%; }
.prev-body { flex:1; padding:12px; display:flex; flex-direction:column; gap:8px; }
.prev-bar { width:60%; height:10px; border-radius:5px; opacity:.85; }
.prev-card { flex:1; border-radius:6px; padding:8px; box-shadow:0 2px 6px rgba(0,0,0,.08); display:flex; flex-direction:column; gap:6px; }
.prev-line { height:6px; border-radius:3px; width:85%; opacity:.7; }
.prev-line.short { width:45%; }
.token-grid { display:grid; grid-template-columns:repeat(4, 1fr); gap:20px; }
.tok-label { font-size:12.5px; font-weight:600; color:var(--ink-secondary); margin-bottom:8px; }
</style>
