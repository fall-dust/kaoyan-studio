<script setup lang="ts">
/**
 * 知识层统一页头：眉标 + 标题 + 说明 + 操作区。
 * 知识库各页是彼此独立的功能页（各有自己的路由与注册项），
 * 页头只统一版式，不承担子容器切换，导航交给左侧菜单。
 */
withDefaults(defineProps<{
  title: string
  description?: string
  eyebrow?: string
}>(), { eyebrow: '知识层 · Knowledge Layer' })
</script>

<template>
  <section class="kbx-page">
    <header class="kbx-mast">
      <div class="kbx-mast-top">
        <div class="kbx-mast-main">
          <p class="kbx-eyebrow">{{ eyebrow }}</p>
          <h1 class="kbx-title">{{ title }}</h1>
          <p v-if="description" class="kbx-desc">{{ description }}</p>
        </div>
        <div v-if="$slots.actions" class="kbx-acts">
          <slot name="actions" />
        </div>
      </div>
    </header>
    <slot />
  </section>
</template>

<style scoped>
.kbx-mast { display: flex; flex-direction: column; gap: 14px; }
.kbx-mast-top { display: flex; align-items: flex-start; justify-content: space-between; gap: 18px; flex-wrap: wrap; }
.kbx-mast-main { min-width: 0; }
.kbx-eyebrow {
  display: inline-flex; align-items: center; gap: 8px; margin: 0 0 9px;
  font-size: 10.5px; letter-spacing: .2em; text-transform: uppercase; color: var(--ink-muted);
}
.kbx-eyebrow::before { content: ''; width: 16px; height: 1px; background: var(--brand); opacity: .5; }
.kbx-title {
  margin: 0; font-family: var(--font-serif); font-size: 27px; font-weight: 600;
  letter-spacing: .8px; color: var(--ink-primary); line-height: 1.25;
}
.kbx-desc { margin: 9px 0 0; max-width: 620px; font-size: 12.5px; line-height: 1.85; color: var(--ink-secondary); }
.kbx-acts { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; padding-top: 6px; }
</style>

<!-- 知识层共用版式基元（.kbx- 前缀，随页头一起注入；仅此空间使用，不污染全局） -->
<style>
.kbx-page {
  max-width: 1380px; margin: 0 auto; padding: 22px 26px 80px;
  display: flex; flex-direction: column; gap: 20px;
}
.kbx-panel {
  background: var(--paper-card); border: 1px solid var(--border-soft);
  border-radius: var(--radius-md); box-shadow: var(--elev-1);
}
.kbx-panel-head {
  display: flex; align-items: center; justify-content: space-between; gap: 10px;
  padding: 13px 16px; border-bottom: 1px solid var(--border-soft);
}
.kbx-panel-title {
  margin: 0; display: inline-flex; align-items: center; gap: 7px;
  font-size: 13px; font-weight: 600; color: var(--ink-primary);
}
.kbx-panel-sub { font-size: 11.5px; color: var(--ink-muted); }

/* 小号字段标签：档案表格里那种加宽字距的大写感，但用中文 */
.kbx-label { font-size: 11px; letter-spacing: .12em; color: var(--ink-muted); }
.kbx-num { font-variant-numeric: tabular-nums; letter-spacing: -.01em; }
.kbx-serif { font-family: var(--font-serif); }

.kbx-tone { display: inline-flex; align-items: center; gap: 5px; font-size: 11.5px; color: var(--ink-secondary); }
.kbx-dot { width: 6px; height: 6px; border-radius: 50%; background: var(--ink-muted); flex: none; }
.kbx-dot.ok { background: var(--st-right-text); box-shadow: 0 0 0 3px var(--st-right-bg); }
.kbx-dot.busy { background: var(--st-part-text); box-shadow: 0 0 0 3px var(--st-part-bg); animation: kbxPulse 1.6s var(--ease-out) infinite; }
.kbx-dot.bad { background: var(--st-wrong-text); box-shadow: 0 0 0 3px var(--st-wrong-bg); }
.kbx-dot.idle { background: var(--ink-muted); }

@keyframes kbxPulse {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: .45; transform: scale(.82); }
}
@media (prefers-reduced-motion: reduce) {
  .kbx-dot.busy { animation: none; }
}
</style>
