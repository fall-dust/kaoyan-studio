<script setup lang="ts">
import { NAlert, NButton, NInput, NModal, NSpace } from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import { DIAGRAM_MODES, useTutorPanelCtx } from '@/composables/useTutorPanel'

/**
 * 精讲顶部生成控制条：一行收敛版本信息、阅读入口、生成链路与「重编 / 优化」，
 * 下方只保留必要的状态提示（预览中 / 生成中 / 上次失败），把首屏空间还给讲义正文。
 */
const tp = useTutorPanelCtx()
</script>

<template>
  <!-- 顶部工具行 -->
  <div class="tp-bar">
    <div class="tp-meta">
      <template v-if="tp.currentDocRow">
        <span class="tp-meta-src">{{ tp.previewVer ? '预览个人精讲' : '我的个人精讲' }}</span>
        <span class="tp-meta-sep">·</span>
        <span :title="tp.currentDocRow.created_at ? '生成于 ' + tp.fmtTime(tp.currentDocRow.created_at) : ''">v{{ tp.currentDocRow.version_no }}</span>
        <template v-if="tp.currentDocRow.model">
          <span class="tp-meta-sep">·</span>
          <span>{{ tp.currentDocRow.model }}</span>
        </template>
        <span v-if="tp.docMeta.officialMatch === true" class="tp-meta-ok" title="独立推导结论已与官方答案核对一致">✓ 已核对</span>
      </template>
      <span v-else class="tp-meta-empty">尚未生成新版 AI 精讲（原卷解析与官方答案保持原样）</span>
    </div>
    <div class="tp-ops">
      <NButton v-if="tp.userVersions.length" size="small" quaternary @click="tp.showVersions = true">版本({{ tp.userVersions.length }})</NButton>
      <NButton v-if="tp.blocks.length" size="small" quaternary @click="tp.openReaderModal">弹窗阅读</NButton>
      <NButton v-if="tp.blocks.length" size="small" quaternary @click="tp.copyMarkdown">复制讲义</NButton>
      <NButton size="small" :type="tp.isRunning ? 'info' : 'default'" :quaternary="!tp.isRunning" :secondary="tp.isRunning" :title="tp.isRunning ? '本题正在生成精讲，点击查看实时生成链路与思考/产出' : '查看当前这份讲义对应的生成步骤与思考过程'" @click="tp.openStepsModal()">
        {{ tp.isRunning ? '生成链路 · 实时' : '生成链路' }}
      </NButton>
      <NButton size="small" type="primary" :loading="tp.busy || tp.isRunning" :title="tp.isRunning ? 'AI 精讲正在生成中' : (tp.ov?.effective ? '重编或按反馈优化精讲' : '生成 AI 精讲')" @click="tp.openGenerate">
        {{ tp.isRunning ? '生成中…' : (tp.ov?.effective ? '重编 / 优化' : '生成 AI 精讲') }}
      </NButton>
    </div>
  </div>

  <!-- 版本预览提示条 -->
  <NAlert v-if="tp.previewVer" type="warning" :bordered="false" class="tp-alert">
    <div class="tp-row-between">
      <span>正在预览个人版本 v{{ tp.previewVer.version_no }}（{{ tp.previewVer.label }}），尚未改变生效版本。</span>
      <NSpace size="small">
        <NButton size="tiny" quaternary @click="tp.previewVer = null">回到当前版本</NButton>
        <NButton v-if="!tp.isVersionActive(tp.previewVer)" size="tiny" type="primary" secondary :loading="tp.busy" @click="tp.onActivate(tp.previewVer.id)">设为我的默认</NButton>
      </NSpace>
    </div>
  </NAlert>

  <!-- 生成进度已收敛进「生成链路」：运行中正文区不再铺进度大卡，仅给一条轻量提示；失败给精简重试条；取消则完全回退不留痕 -->
  <NAlert v-if="tp.isRunning && tp.latestRun" type="info" :bordered="false" class="tp-alert">
    <div class="tp-run-slim">
      <span>任务 #{{ tp.latestRun.id }} 正在生成（当前：{{ tp.latestRun.current_step || '准备中' }}），完整思考过程与产出实时更新在「生成链路」中。</span>
      <NButton size="tiny" type="info" secondary @click="tp.openStepsModal()">打开实时生成链路</NButton>
    </div>
  </NAlert>
  <NAlert v-else-if="tp.latestRun && tp.latestRun.state === 'FAILED'" type="error" :bordered="false" class="tp-alert">
    <div class="tp-run-slim">
      <span>上次生成任务 #{{ tp.latestRun.id }} 未完成：{{ tp.latestRun.error_msg || '部分步骤失败' }}</span>
      <NSpace size="small">
        <NButton size="tiny" secondary @click="tp.openStepsModal(tp.latestRun.id)">查看生成链路</NButton>
        <NButton size="tiny" type="primary" secondary :loading="tp.busy" @click="tp.onRetry(tp.latestRun.id)">从断点继续重试</NButton>
      </NSpace>
    </div>
  </NAlert>

  <!-- 生成参数弹窗 -->
  <NModal v-model:show="tp.showGenModal" preset="card" title="生成 / 重编 AI 精讲" style="width: min(560px, 94vw)" :bordered="false">
    <div class="tp-gen-form">
      <div class="muted-sm" style="margin-bottom:8px">
        模型将按 DAG 多步生成：审题与读图 → 独立推导与块规划（逐块判断是否需要配图）→ 逐块撰写（必要配图块若漏画会自动触发「必要配图补齐」步骤）→ 交叉核验与纠错。图片按需灵活配置、不设字数上限、全程保留思考过程。
      </div>
      <NAlert v-if="tp.genError" type="error" :bordered="false" style="margin-bottom:12px" closable @close="tp.genError = ''">
        启动生成失败：{{ tp.genError }}。本次还没有创建新任务；请检查后重新点击「开始生成」。
      </NAlert>
      <div class="tp-label">配图策略（决定本题生成哪一类图）：</div>
      <SegmentedSlider v-model="tp.diagramMode" :items="DIAGRAM_MODES.map(m => ({ value: m.value, label: m.label, title: m.hint }))" />
      <div class="tp-mode-hint">{{ tp.diagramModeHint }}</div>
      <div class="tp-label">你的特别要求（可选，如“重点讲第二问的放缩”“必须补一张受力分析示意图”）：</div>
      <NInput v-model:value="tp.genFeedback" type="textarea" :rows="4" placeholder="留空则由模型按本题特点自主设计讲义结构…" />
      <div class="muted-sm" style="margin-top:8px; font-size:12px">这里写的要求按硬要求处理：优先级高于默认写作风格与个人偏好，终审会逐项核查是否落实；要求配图却漏画时会自动补一张。生成结果只写入你的个人精讲（仅你本人可见，题目与精讲都不会共享给他人）。</div>
      <div class="tp-modal-ops">
        <NButton @click="tp.showGenModal = false">取消</NButton>
        <NButton type="primary" :loading="tp.busy" @click="tp.submitGenerate">开始生成</NButton>
      </div>
    </div>
  </NModal>
</template>

<style scoped>
.tp-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 6px 8px; padding: 0 2px; min-height: 32px; }
.tp-meta { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; font-size: 12px; color: var(--ink-muted); line-height: 1.5; min-width: 0; }
.tp-meta-src { font-weight: 600; color: var(--ink-secondary); }
.tp-meta-sep { opacity: .55; }
.tp-meta-ok { margin-left: 4px; color: var(--st-right-text, var(--brand)); font-size: 12px; }
.tp-meta-empty { font-size: 12.5px; color: var(--ink-muted); }
.tp-ops { display: flex; align-items: center; flex-wrap: wrap; gap: 0; margin-left: auto; }
.tp-ops :deep(.n-button) { padding-left: 7px; padding-right: 7px; }
.tp-ops .n-button--primary-type { margin-left: 8px; }
.tp-alert { border-radius: 8px; margin-bottom: 2px; }
.tp-row-between { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; width: 100%; }
.tp-run-slim { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; font-size: 12.5px; }
.tp-label { font-weight: 600; font-size: 13px; margin: 14px 0 6px; }
.tp-mode-hint { margin-top: 7px; font-size: 12px; line-height: 1.55; color: var(--ink-muted); padding: 7px 10px; border-radius: var(--radius-sm); background: var(--brand-soft); }
.tp-modal-ops { display: flex; justify-content: flex-end; gap: 10px; margin-top: 16px; }
</style>
