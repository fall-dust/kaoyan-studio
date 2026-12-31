<script setup lang="ts">
import { NButton, NModal, NSpace, NTag } from 'naive-ui'
import { useTutorPanelCtx } from '@/composables/useTutorPanel'

/**
 * 我的精讲版本：全部为本人的私人版本，可预览、设为默认或回滚，历史版本永不丢失。
 */
const tp = useTutorPanelCtx()
</script>

<template>
  <NModal v-model:show="tp.showVersions" preset="card" title="我的精讲版本" style="width: min(760px, 95vw)" :bordered="false">
    <div class="tp-ver-wrap">
      <div class="tp-ver-sec-title">我的个人精讲（仅自己可见）</div>
      <div v-if="tp.userVersions.length" class="tp-ver-list">
        <div v-for="v in tp.userVersions" :key="v.id" class="tp-ver-item">
          <div class="tp-ver-main">
            <div>
              <b>v{{ v.version_no }}</b>
              <NTag v-if="tp.ov?.userActive?.id === v.id" size="tiny" type="success" :bordered="false" style="margin-left:6px">我的默认</NTag>
            </div>
            <div class="muted-sm" style="margin-top:4px">{{ v.label }} · {{ tp.fmtTime(v.created_at) }}</div>
          </div>
          <NSpace size="small" align="center">
            <NButton size="tiny" secondary @click="tp.previewVersion(v)">{{ tp.isViewingVersion(v) ? '回到默认' : '预览' }}</NButton>
            <NButton v-if="tp.ov?.userActive?.id !== v.id" size="tiny" secondary :loading="tp.busy" @click="tp.onActivate(v.id)">设为我的默认</NButton>
          </NSpace>
        </div>
      </div>
      <div v-else class="muted-sm" style="padding:6px 0 10px">还没有个人精讲版本，可点击「生成 AI 精讲」创建。</div>
    </div>
  </NModal>
</template>

<style scoped>
.tp-ver-list { display: flex; flex-direction: column; gap: 8px; max-height: 64vh; overflow-y: auto; }
.tp-ver-sec-title { font-size: 13px; font-weight: 700; color: var(--ink-primary); margin-bottom: 8px; }
.tp-ver-item { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px 10px; padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 8px; }
.tp-ver-main { min-width: 0; }
</style>
