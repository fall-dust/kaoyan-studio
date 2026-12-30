<script setup lang="ts">
import { NCard } from 'naive-ui'
import OpsLogsPanel from '@/components/OpsLogsPanel.vue'
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">运行与审计日志</h1>
        <div class="page-subtitle">按当前账号权限展示运行日志（ops:system）或安全审计记录（audit:read）</div>
      </div>
    </div>
    <NCard class="paper-card" :bordered="false">
      <OpsLogsPanel initial-tab="logs" />
    </NCard>
  </div>
</template>
