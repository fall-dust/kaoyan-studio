<script setup lang="ts">
import { NAlert, NButton, NModal, NPopconfirm, NProgress, NSelect, NSpin, NSwitch, NTag } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import MarkdownView from '@/components/MarkdownView.vue'
import { useTutorPanelCtx } from '@/composables/useTutorPanel'

/**
 * 生成链路实时观测台：逐步展示 facts → plan → 各定制块 → review 的思考与产出原文，
 * 生成中自动跟随当前 RUNNING 步并流式刷新，失败可单步重试，取消即完全回退。
 */
const tp = useTutorPanelCtx()
</script>

<template>
  <NModal
    v-model:show="tp.showStepsModal"
    preset="card"
    :title="tp.chainRun ? `生成链路（运行 #${tp.chainRun.id} · ${tp.chainRun.model || ''}）` : '生成链路'"
    style="width: min(1020px, 96vw)"
    :bordered="false"
    @update:show="tp.onChainShowChange"
  >
    <div v-if="tp.chainRun" class="tp-chain">
      <div class="tp-chain-bar">
        <div class="tp-chain-status">
          <NTag size="small" :type="tp.runStateTagType(tp.chainRun.state)" :bordered="false">{{ tp.stepStateText(tp.chainRun.state) }}</NTag>
          <span v-if="tp.chainRun.doc_version_id" class="muted-sm">已关联讲义版本 #{{ tp.chainRun.doc_version_id }}</span>
          <span v-else-if="tp.isChainRunning" class="muted-sm">正在生成本题新讲义，完成后自动生效并关联版本</span>
        </div>
        <NSpace size="small" align="center">
          <span class="muted-sm" style="font-size:12px">查看运行</span>
          <NSelect :value="tp.chainRun.id" size="small" style="width: 250px" :options="tp.chainRunOptions" @update:value="tp.selectChainRun" />
        </NSpace>
      </div>
      <div v-if="tp.isChainRunning || tp.chainProgress > 0" class="tp-chain-prog">
        <NProgress type="line" :percentage="tp.chainProgress" status="info" style="flex:1" />
        <NPopconfirm v-if="tp.isChainRunning" @positive-click="tp.onCancel(tp.chainRun.id)">
          <template #trigger>
            <NButton size="tiny" tertiary type="warning">取消任务</NButton>
          </template>
          确定取消本次生成？将立即终止任务并完全回退到生成前的版本与状态，本次生成内容不会生效。
        </NPopconfirm>
      </div>
      <div class="tp-chain-subbar">
        <span class="muted-sm">
          <template v-if="tp.viewRun && Number(tp.chainRun.id) === Number(tp.viewRun.id) && tp.currentDocRow">
            当前查看运行对应当前阅读讲义：个人精讲 v{{ tp.currentDocRow.version_no }}
          </template>
          <template v-else-if="tp.isRunning && Number(tp.chainRun.id) !== Number(tp.viewRun?.id)">
            正在展示本题最新运行 #{{ tp.chainRun.id }}（与当前讲义运行 #{{ tp.viewRun?.id || '—' }} 区分）
          </template>
          <span v-if="tp.isChainRunning"> · 模型思考与输出每 1 秒左右自动刷新</span>
        </span>
        <div class="tp-chain-follow">
          <span class="muted-sm">自动跟随当前步</span>
          <NSwitch v-model:value="tp.followRunningStep" size="small" @update:value="tp.onFollowSwitch" />
        </div>
      </div>
      <NAlert v-if="tp.chainRun.error_msg" type="error" :bordered="false" style="margin-bottom:10px">
        {{ tp.chainRun.error_msg }}
        <NButton v-if="!tp.isChainRunning" size="tiny" type="primary" secondary style="margin-left:10px" @click="tp.onRetry(tp.chainRun.id)">从断点继续重试</NButton>
      </NAlert>
      <div v-if="tp.hasQuestionImage && tp.chainRun.vision_used === 0 && !tp.isChainRunning" class="tp-err-msg warn">
        注意：当前激活模型未直接读取图片附件（已降级纯文本读题）。若精讲中涉及图上数值，请人工复核原图，或在「AI 工坊」切换支持视觉的模型后重编。
      </div>

      <div :ref="(el: any) => tp.setChainLiveBoxRef(el)" class="tp-chain-list">
        <div v-for="st in tp.chainRun.steps" :key="st.id" class="tp-chain-item" :class="'st-' + st.state">
          <div class="tp-chain-row" @click="tp.toggleChainStep(st)">
            <span class="tp-st-ic">{{ tp.stepIcon(st.state) }}</span>
            <div class="tp-chain-titles">
              <div class="tp-st-title">{{ st.title }}</div>
              <div class="tp-chain-sub muted-sm">
                <template v-if="Number(tp.chainStepDetail?.id) === Number(st.id)">
                  思考 {{ (tp.chainStepDetail.reasoning_text || '').length }} 字 · 产出原文 {{ (tp.chainStepDetail.raw_output_text || '').length }} 字
                </template>
                <template v-else-if="st.reason_len || st.out_len">思考 {{ st.reason_len || 0 }} 字 · 产出 {{ st.out_len || 0 }} 字</template>
                <template v-else-if="st.state === 'PENDING'">排队等待上一步完成</template>
                <span v-if="tp.stepElapsed(st)"> · 耗时 {{ tp.stepElapsed(st) }}</span>
              </div>
            </div>
            <NTag size="tiny" :bordered="false" :type="tp.stepTagType(st.state)">{{ tp.stepStateText(st.state) }}</NTag>
            <NButton size="tiny" quaternary>{{ tp.expandedChainStepId === Number(st.id) ? '收起' : '展开' }}</NButton>
          </div>

          <div v-if="tp.expandedChainStepId === Number(st.id)" class="tp-chain-detail" @click.stop>
            <div v-if="tp.loadingChainDetail && (!tp.chainStepDetail || Number(tp.chainStepDetail.id) !== Number(st.id))" class="tp-chain-loading">
              <NSpin size="small" /> <span class="muted-sm">加载步骤详情…</span>
            </div>
            <template v-else-if="tp.chainStepDetail && Number(tp.chainStepDetail.id) === Number(st.id)">
              <div class="tp-fact-bar">
                <span><b>step_key</b>{{ tp.chainStepDetail.step_key }}</span>
                <span><b>状态</b>{{ tp.stepStateText(tp.chainStepDetail.state) }}</span>
                <span v-if="tp.chainStepDetail.model"><b>模型</b>{{ tp.chainStepDetail.model }}</span>
                <span v-if="tp.chainStepDetail.finish_reason"><b>finish_reason</b>{{ tp.chainStepDetail.finish_reason }}</span>
                <span v-if="tp.stepElapsed(tp.chainStepDetail)"><b>耗时</b>{{ tp.stepElapsed(tp.chainStepDetail) }}</span>
                <span v-if="tp.chainStepDetail.retry_count"><b>重试</b>{{ tp.chainStepDetail.retry_count }} 次</span>
              </div>
              <NAlert v-if="tp.chainStepDetail.error_msg" type="error" :bordered="false" style="margin-bottom:8px">
                错误原文：{{ tp.chainStepDetail.error_msg }}
                <NButton v-if="tp.chainStepDetail.state === 'FAILED' && !tp.isRunning" size="tiny" type="primary" secondary style="margin-left:8px" @click="tp.onRetry(tp.chainRun.id, tp.chainStepDetail.step_key)">重试本步</NButton>
              </NAlert>
              <div class="tp-live-grid">
                <div class="tp-live-card">
                  <div class="tp-live-head">
                    <span>模型思考过程（reasoning_content 原文）</span>
                    <span v-if="tp.expandedStepIsRunning" class="tp-live-badge">● 实时更新中</span>
                  </div>
                  <pre v-if="tp.chainStepDetail.reasoning_text" class="tp-live-pre">{{ tp.chainStepDetail.reasoning_text }}</pre>
                  <div v-else class="tp-fact-none" style="margin:10px">{{ tp.expandedStepIsRunning ? '模型思考刚开始，思考内容生成后会实时显示在这里…' : '本次调用模型未返回 reasoning_content，无思考原文可展示（不补写、不改写）。' }}</div>
                </div>
                <div class="tp-live-card">
                  <div class="tp-live-head">
                    <span>模型输出原文（content 原文，未清洗）</span>
                    <span v-if="tp.expandedStepIsRunning" class="tp-live-badge">● 实时更新中</span>
                  </div>
                  <pre v-if="tp.chainStepDetail.raw_output_text" class="tp-live-pre tp-live-out">{{ tp.chainStepDetail.raw_output_text }}</pre>
                  <div v-else class="tp-fact-none" style="margin:10px">{{ tp.expandedStepIsRunning ? '尚未开始输出正文（模型仍在思考阶段）…' : '（暂无产出原文）' }}</div>
                </div>
              </div>
              <details v-if="tp.chainStepDetail.input_prompt" class="tp-live-extra">
                <summary>展开查看完整输入 Prompt（System + User 原文）</summary>
                <pre class="tp-reason-box" style="max-height:240px; margin-top:6px">{{ tp.chainStepDetail.input_prompt }}</pre>
              </details>
              <details v-if="tp.chainStepDetail.state === 'SUCCESS'" class="tp-live-extra">
                <summary>展开查看程序处理后的落库文本（SVG 抽为占位符、JSON 解析结果）</summary>
                <MarkdownView :text="tp.chainStepDetail.output_text || '（暂无落库文本）'" compact class="tp-step-out" style="margin-top:6px" />
              </details>
            </template>
          </div>
        </div>
      </div>
    </div>
    <AppEmpty v-else description="暂无可查看的生成运行记录" style="padding:30px 0" />
  </NModal>
</template>

<style scoped>
.tp-chain { display: flex; flex-direction: column; gap: 10px; }
.tp-chain-bar { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; }
.tp-chain-status { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12.5px; }
.tp-chain-prog { display: flex; align-items: center; gap: 12px; }
.tp-chain-subbar { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; font-size: 12px; }
.tp-chain-follow { display: flex; align-items: center; gap: 8px; font-size: 12px; }
.tp-chain-list { display: flex; flex-direction: column; gap: 6px; max-height: 64vh; overflow-y: auto; padding-right: 2px; }
.tp-chain-item { border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-bg); overflow: hidden; }
.tp-chain-item.st-RUNNING { border-color: color-mix(in srgb, var(--brand) 45%, transparent); }
.tp-chain-row { display: flex; align-items: center; gap: 10px; padding: 8px 11px; cursor: pointer; }
.tp-chain-row:hover { background: var(--paper-bg-soft); }
.tp-st-ic { width: 18px; text-align: center; font-weight: 700; flex-shrink: 0; }
.st-SUCCESS .tp-st-ic { color: #2e7d32; }
.st-FAILED .tp-st-ic { color: #c62828; }
.st-RUNNING .tp-st-ic { color: #1976d2; }
.tp-st-title { flex: 1; font-weight: 600; min-width: 0; }
.tp-chain-titles { flex: 1; min-width: 0; }
.tp-chain-sub { font-size: 11.5px; margin-top: 2px; }
.tp-chain-detail { border-top: 1px dashed var(--border-soft); padding: 10px 12px 12px; background: var(--paper-card); }
.tp-chain-loading { display: flex; align-items: center; gap: 8px; padding: 18px 4px; }
.tp-err-msg { color: var(--c-red, #c62828); font-size: 12px; margin-bottom: 8px; }
.tp-err-msg.warn { color: #b26a00; }
.tp-live-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 10px; }
.tp-live-card { border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-bg-soft); display: flex; flex-direction: column; min-width: 0; overflow: hidden; }
.tp-live-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 7px 10px; border-bottom: 1px solid var(--border-soft); font-size: 12px; font-weight: 600; color: var(--ink-primary); }
.tp-live-badge { font-size: 11px; color: #1976d2; font-weight: 600; white-space: nowrap; }
.tp-live-pre { margin: 0; padding: 10px 12px; height: 240px; overflow: auto; white-space: pre-wrap; word-break: break-word; font-size: 12px; line-height: 1.68; color: var(--ink-primary); font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, 'Microsoft YaHei', monospace; }
.tp-live-out { background: color-mix(in srgb, var(--paper-card) 65%, transparent); }
.tp-live-extra { margin-top: 8px; font-size: 12px; color: var(--ink-secondary); }
.tp-live-extra summary { cursor: pointer; user-select: none; }
.tp-step-out { max-height: 38vh; overflow-y: auto; border: 1px solid var(--border-soft); border-radius: 8px; padding: 10px 14px; }
.tp-reason-box { white-space: pre-wrap; word-break: break-word; background: var(--paper-bg-soft); border-radius: 8px; padding: 10px 12px; max-height: 28vh; overflow-y: auto; font-size: 12px; color: var(--ink-muted); }
.tp-fact-bar { display: flex; flex-wrap: wrap; gap: 4px 16px; font-size: 12px; color: var(--ink-muted); padding: 6px 10px; background: var(--paper-bg-soft); border-radius: 8px; margin-bottom: 10px; }
.tp-fact-bar b { color: var(--ink-primary); font-weight: 600; margin-right: 5px; }
.tp-fact-none { font-size: 12px; color: var(--ink-muted); padding: 8px 10px; border: 1px dashed var(--border-soft); border-radius: 8px; }
@media (max-width: 860px) {
  .tp-live-grid { grid-template-columns: minmax(0, 1fr); }
  .tp-live-pre { height: 200px; }
}
</style>
