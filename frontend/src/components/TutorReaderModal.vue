<script setup lang="ts">
import { NAlert, NButton, NModal, NTag } from 'naive-ui'
import TutorBlockBody from './TutorBlockBody.vue'
import { useTutorPanelCtx } from '@/composables/useTutorPanel'

/**
 * 居中沉浸阅读弹窗：左侧固定讲义目录（可横跳并同步高亮），右侧全文连读，
 * 彻底脱离题卡高度限制；打开时恢复到上次读到的块与块内位置。
 */
const tp = useTutorPanelCtx()
</script>

<template>
  <NModal v-model:show="tp.showReaderModal" preset="card" class="tp-reader-modal" :bordered="false">
    <template #header>
      <div class="tp-rm-head">
        <b>AI 精讲讲义</b>
        <NTag size="tiny" :type="tp.previewVer ? 'warning' : 'primary'" :bordered="false">
          {{ tp.previewVer ? '预览 ' : '' }}个人精讲 v{{ tp.currentDocRow?.version_no || '' }}
        </NTag>
        <span class="tp-rm-sub">{{ tp.currentDocRow?.model || '' }}<template v-if="tp.docMeta.officialMatch === true"> · ✓ 与官方答案核对一致</template></span>
      </div>
    </template>
    <div class="tp-rm-body">
      <aside class="tp-rm-toc">
        <div class="tp-rm-toc-title">讲义目录</div>
        <button v-for="(b, i) in tp.blocks" :key="b.key || i" type="button" class="tp-rm-toc-item" :class="{ on: tp.rmCurrentIdx === i }" @click="tp.jumpReaderBlock(i)">
          <span class="tp-rm-toc-num">{{ i + 1 }}</span>
          <span class="tp-rm-toc-text">{{ b.title }}</span>
        </button>
        <div class="tp-rm-toc-foot">
          <NButton size="tiny" secondary block @click="tp.copyMarkdown">复制讲义</NButton>
          <NButton size="tiny" type="primary" secondary block :loading="tp.busy || tp.isRunning" @click="tp.openGenerate">{{ tp.isRunning ? '生成中…' : '✨ 重编 / 优化' }}</NButton>
        </div>
      </aside>
      <div
        :ref="(el: any) => tp.setRmScrollRef(el)"
        class="tp-rm-scroll"
        @scroll.passive="tp.onReaderScroll"
        @wheel.passive="tp.cancelReaderRestore"
        @touchstart.passive="tp.cancelReaderRestore"
        @mousedown="tp.cancelReaderRestore"
      >
        <NAlert v-if="tp.previewVer" type="warning" :bordered="false" style="margin-bottom:12px">
          正在预览历史版本 v{{ tp.previewVer.version_no }}（当前尚未改变生效版本）
          <NButton v-if="!tp.isVersionActive(tp.previewVer)" size="tiny" type="primary" secondary style="margin-left:10px" @click="tp.onActivate(tp.previewVer.id)">设为我的默认</NButton>
        </NAlert>
        <article class="tp-doc">
          <section v-for="(b, i) in tp.blocks" :key="'rm' + (b.key || i)" :data-rm-idx="i" class="tp-block">
            <h3 class="tp-b-title"><span class="tp-b-idx">{{ i + 1 }}</span>{{ b.title }}</h3>
            <TutorBlockBody :block="b" />
          </section>
        </article>
      </div>
    </div>
  </NModal>
</template>

<style>
.tp-reader-modal { width: min(1100px, 94vw) !important; height: min(86vh, 920px) !important; max-height: 86vh !important; display: flex; flex-direction: column; overflow: hidden !important; }
.tp-reader-modal .n-card-header { flex-shrink: 0; padding: 14px 22px !important; }
.tp-reader-modal .n-card-content, .tp-reader-modal .n-card__content { flex: 1; min-height: 0; padding: 0 !important; overflow: hidden; }
.tp-reader-modal .tp-rm-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.tp-reader-modal .tp-rm-sub { font-size: 12px; color: var(--ink-muted); font-weight: 400; }
.tp-reader-modal .tp-rm-body { display: grid; grid-template-columns: 236px minmax(0, 1fr); height: 100%; min-height: 0; }
.tp-reader-modal .tp-rm-toc { background: var(--paper-bg-soft); border-right: 1px solid var(--border-soft); padding: 16px 12px; overflow-y: auto; display: flex; flex-direction: column; gap: 6px; }
.tp-reader-modal .tp-rm-toc-title { font-size: 12px; font-weight: 700; color: var(--ink-muted); padding: 0 6px 6px; letter-spacing: 1px; }
.tp-reader-modal .tp-rm-toc-item { display: flex; align-items: flex-start; gap: 8px; text-align: left; padding: 9px 10px; border-radius: 8px; border: 1px solid transparent; background: transparent; color: var(--ink-secondary); cursor: pointer; font-size: 13px; line-height: 1.5; font-family: inherit; }
.tp-reader-modal .tp-rm-toc-item:hover { background: var(--paper-card); color: var(--brand); }
.tp-reader-modal .tp-rm-toc-item.on { background: var(--paper-card); border-color: var(--brand); color: var(--brand); font-weight: 600; }
.tp-reader-modal .tp-rm-toc-num { display: inline-flex; align-items: center; justify-content: center; min-width: 20px; height: 20px; border-radius: 50%; background: rgba(46, 120, 102, .12); font-size: 11px; flex-shrink: 0; margin-top: 1px; }
.tp-reader-modal .tp-rm-toc-text { min-width: 0; word-break: break-word; }
.tp-reader-modal .tp-rm-toc-foot { margin-top: auto; padding-top: 16px; display: flex; flex-direction: column; gap: 8px; }
.tp-reader-modal .tp-rm-scroll { height: 100%; overflow-y: auto; padding: 20px 28px 44px; min-width: 0; }
@media (max-width: 720px) {
  .tp-reader-modal .tp-rm-body { grid-template-columns: 156px minmax(0, 1fr); }
  .tp-reader-modal .tp-rm-scroll { padding: 14px 14px 32px; }
}
</style>
