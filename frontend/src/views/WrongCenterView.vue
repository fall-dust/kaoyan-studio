<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NCard, NTabPane, NTabs } from 'naive-ui'
import DrillPoolView from './DrillPoolView.vue'
import PoolManageView from './PoolManageView.vue'

/**
 * 「错题」一级入口：错题是「用户 × 题目」的学习状态池（studio_wrong_pool_item），不是普通题库容器。
 * 同一页面内整合「错题复现」与「错题池管理」两个 Tab，通过 ?tab=manage 同步状态并兼容旧 /pool 链接。
 */
const route = useRoute()
const router = useRouter()

const activeTab = computed<'drill' | 'manage'>({
  get: () => (route.query.tab === 'manage' ? 'manage' : 'drill'),
  set: (val) => {
    const q: Record<string, any> = { ...route.query }
    if (val === 'manage') q.tab = 'manage'
    else delete q.tab
    void router.replace({ path: '/drill', query: q })
  },
})
</script>

<template>
  <div class="wc-page">
    <NCard class="wc-card" :bordered="true">
      <div class="wc-head">
        <h2 class="wc-title">错题</h2>
        <p class="wc-sub">错题是作答状态，独立于普通题库归属：删库、从题库移出都不会把错题从池里抹掉；错题池管理只管池状态与科目，不修改题库挂载。</p>
      </div>
      <NTabs v-model:value="activeTab" type="segment" class="wc-tabs">
        <NTabPane name="drill" tab="错题复现" display-directive="show:lazy">
          <div class="wc-pane"><DrillPoolView /></div>
        </NTabPane>
        <NTabPane name="manage" tab="错题池管理" display-directive="show:lazy">
          <div class="wc-pane"><PoolManageView /></div>
        </NTabPane>
      </NTabs>
    </NCard>
  </div>
</template>

<style scoped>
.wc-page {
  max-width: 1380px;
  margin: 0 auto;
  width: 100%;
}
.wc-card { border-radius: 12px; }
.wc-title { margin: 0 0 6px; font-size: 20px; }
.wc-sub { margin: 0; font-size: 12.5px; color: var(--ink-secondary); line-height: 1.6; }
.wc-tabs { margin-top: 12px; }
.wc-tabs :deep(.n-tabs-nav) { width: fit-content; max-width: 100%; margin-bottom: 4px; }
/* 分段滑块：轨道底色比卡片沉一档 + 内缩留白，选中项白底带阴影，避免浅色主题下看着像两个独立胶囊 */
.wc-tabs :deep(.n-tabs-rail) {
  padding: 3px;
  border-radius: 10px;
  background: var(--paper-bg-soft);
  box-shadow: inset 0 0 0 1px var(--border-soft);
}
.wc-tabs :deep(.n-tabs-tab) { padding: 3px 14px; border-radius: 7px; font-size: 13px; }
.wc-tabs :deep(.n-tabs-tab.n-tabs-tab--active) {
  background: var(--paper-card);
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.1);
}
.wc-pane { padding-top: 12px; }
</style>
