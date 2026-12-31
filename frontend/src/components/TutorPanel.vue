<script setup lang="ts">
import { provide } from 'vue'
import { NAlert, NButton, NSpin, NTab, NTabs } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import TutorBlockBody from './TutorBlockBody.vue'
import TutorGenBar from './TutorGenBar.vue'
import TutorVersionModal from './TutorVersionModal.vue'
import TutorChainPanel from './TutorChainPanel.vue'
import TutorReaderModal from './TutorReaderModal.vue'
import { TUTOR_PANEL_KEY, useTutorPanel } from '@/composables/useTutorPanel'

/**
 * 全新 AI 精讲阅读与生成面板（只做编排，状态与流程都在 useTutorPanel）：
 * - 讲义式连续阅读：按本题定制的 3~5 个内容块顺序排列，标题只出现一次；
 * - 过程全透明：facts → plan → 各定制块 → review 每步可查看产出与思考过程，失败可单步重试；
 * - 版本自动生效 + 可一键回滚，原卷官方答案与参考解析不受影响。
 */
const props = defineProps<{ questionId: number; hasQuestionImage?: boolean }>()
const emit = defineEmits<{ (e: 'settled'): void; (e: 'busy-change'): void }>()

const tp = useTutorPanel(props, emit)
provide(TUTOR_PANEL_KEY, tp)
</script>

<template>
  <div :ref="(el: any) => tp.setWrapEl(el)" class="tp-wrap" @scroll.capture.passive="tp.onWrapScroll">
    <NSpin :show="tp.loading">
      <TutorGenBar />

      <!-- 讲义正文 -->
      <template v-if="tp.blocks.length">
        <NAlert v-if="tp.docMeta.officialMatch === false || (tp.docMeta.officialMatch !== true && tp.docMeta.verifyNote)" :type="tp.docMeta.officialMatch === false ? 'warning' : 'info'" :bordered="false" class="tp-alert">
          <b>答案独立核对说明：</b>{{ tp.docMeta.verifyNote || `模型推导结论：${tp.docMeta.derivedAnswer || '—'}，请结合官方答案核对。` }}
        </NAlert>
        <div class="tp-outline">
          <NTabs :value="tp.currentBlockIdx" type="line" size="small" :animated="false" class="tp-sec-tabs" @update:value="tp.onTabChange">
            <NTab v-for="(b, i) in tp.blocks" :key="b.key || i" :name="i" :label="`${i + 1}. ${b.title}`" />
          </NTabs>
          <NButton size="small" text :type="tp.fullTextMode ? 'primary' : 'default'" class="tp-full-btn" @click="tp.onToggleFullText">
            {{ tp.fullTextMode ? '单块阅读' : '全文连读' }}
          </NButton>
        </div>

        <article class="tp-doc">
          <section v-for="ent in tp.visibleEntries" :key="ent.b.key || ent.i" :id="'tutor-blk-' + tp.questionId + '-' + (ent.b.key || ent.i)" :data-blk-idx="ent.i" class="tp-block">
            <h3 class="tp-b-title"><span class="tp-b-idx">{{ ent.i + 1 }}</span>{{ ent.b.title }}</h3>
            <TutorBlockBody :block="ent.b" />
          </section>
        </article>

        <div v-if="!tp.fullTextMode && tp.blocks.length > 1" class="tp-block-nav">
          <NButton size="small" secondary :disabled="tp.currentBlockIdx === 0" @click="tp.prevBlock">← 上一块</NButton>
          <span class="muted-sm">第 {{ tp.currentBlockIdx + 1 }} / {{ tp.blocks.length }} 块 · 点上方目录直达</span>
          <NButton size="small" type="primary" secondary :disabled="tp.currentBlockIdx >= tp.blocks.length - 1" @click="tp.nextBlock">下一块 →</NButton>
        </div>
      </template>

      <!-- 空态 -->
      <div v-else-if="!tp.isRunning" class="tp-empty">
        <AppEmpty description="这道题还没有新版 AI 精讲">
          <template #default>
            <div class="tp-empty-desc">
              从零设计的全新精讲：先读题与读图锚定条件，再独立推导核对官方答案，按本题定制 3~5 个讲义块连续成篇，全程思考可见、可随时回滚。原卷解析与首刷档案绝不改动。
            </div>
          </template>
          <template #extra>
            <NButton type="primary" size="large" :loading="tp.busy || tp.isRunning" @click="tp.openGenerate">{{ tp.isRunning ? '生成中…' : '✨ 立即生成本题 AI 精讲' }}</NButton>
          </template>
        </AppEmpty>
      </div>
    </NSpin>

    <TutorVersionModal />
    <TutorChainPanel />
    <TutorReaderModal />
  </div>
</template>

<style scoped>
.tp-wrap { display: flex; flex-direction: column; gap: 10px; }
.tp-alert { border-radius: 8px; margin-bottom: 2px; }
.tp-outline { position: sticky; top: -10px; z-index: 4; display: flex; align-items: stretch; gap: 10px; background: var(--paper-card); margin: 0 -4px; padding: 2px 4px 0; border-bottom: 1px solid var(--border-soft); }
.tp-full-btn { flex-shrink: 0; align-self: center; height: 28px !important; white-space: nowrap; font-size: 12.5px !important; }
/* 目录条：标题多时横向可滚动，保证靠后的小节标题也能点到（原来被裁掉点不了） */
.tp-sec-tabs { flex: 1 1 auto; min-width: 0; }
.tp-sec-tabs :deep(.n-tabs-nav) { min-width: 0; }
/* naive-ui 的滚动容器是 .n-tabs-nav-scroll-wrapper（默认 overflow:hidden，会裁掉靠后的标题） */
.tp-sec-tabs :deep(.n-tabs-nav-scroll-wrapper) { overflow-x: auto; overflow-y: hidden; scrollbar-width: thin; -webkit-overflow-scrolling: touch; }
.tp-sec-tabs :deep(.n-tabs-nav-scroll-wrapper)::-webkit-scrollbar { height: 5px; }
.tp-sec-tabs :deep(.n-tabs-nav-scroll-wrapper)::-webkit-scrollbar-thumb { background: color-mix(in srgb, var(--ink-muted) 32%, transparent); border-radius: 3px; }
.tp-sec-tabs :deep(.n-tabs-nav-scroll-wrapper)::-webkit-scrollbar-track { background: transparent; }
.tp-sec-tabs :deep(.n-tabs-tab) { flex: 0 0 auto; white-space: nowrap; }
.tp-block-nav { display: flex; justify-content: space-between; align-items: center; gap: 10px; padding: 8px 2px 2px; flex-wrap: wrap; }
.tp-empty { padding: 26px 10px 20px; }
.tp-empty-desc { max-width: 560px; margin: 0 auto 8px; font-size: 13px; color: var(--ink-muted); line-height: 1.75; }
</style>

<style>
/* 讲义排版（题卡与沉浸阅读弹窗共用的正文块样式） */
.tp-doc { display: flex; flex-direction: column; gap: 4px; margin-top: 2px; }
.tp-block { scroll-margin-top: 54px; padding: 14px 2px 18px; border-top: 1px solid var(--border-soft); background: transparent; }
.tp-doc > .tp-block:first-child { border-top: none; padding-top: 10px; }
.tp-b-title { display: flex; align-items: center; gap: 9px; font-family: var(--font-serif, 'Noto Serif SC', serif); font-size: 16px; font-weight: 700; color: var(--ink-primary); margin: 0 0 8px; padding-bottom: 0; border-bottom: none; line-height: 1.4; }
.tp-b-idx { display: inline-flex; align-items: center; justify-content: center; width: 21px; height: 21px; border-radius: 6px; background: color-mix(in srgb, var(--brand) 13%, transparent); color: var(--brand); font-size: 12px; font-weight: 700; font-family: Georgia, serif; flex-shrink: 0; }

.tp-wrap .tp-sec-tabs { flex: 1; min-width: 0; }
.tp-wrap .tp-sec-tabs .n-tabs-nav { background: transparent; }
.tp-wrap .tp-sec-tabs .n-tabs-nav-scroll-content { border-bottom: none !important; }
.tp-wrap .tp-sec-tabs .n-tabs-tab { font-size: 12.5px !important; white-space: nowrap; }
.tp-wrap .tp-sec-tabs .n-tabs-tab-pad { width: 14px !important; }
</style>
