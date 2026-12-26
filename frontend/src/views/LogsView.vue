<script setup lang="ts">
import { NCard } from 'naive-ui'
import OpsLogsPanel from '@/components/OpsLogsPanel.vue'
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">运行与审计日志</h1>
        <div class="page-subtitle">查看后端标准输出/错误日志文件，按操作类型与关键词检索安全审计记录（需系统治理权限）</div>
      </div>
    </div>
    <NCard class="paper-card" :bordered="false">
      <OpsLogsPanel initial-tab="logs" />
    </NCard>
  </div>
</template>
