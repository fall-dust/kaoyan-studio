<script setup lang="ts">
import { computed } from 'vue'
import { NConfigProvider, NMessageProvider, NDialogProvider, NNotificationProvider, NLoadingBarProvider, zhCN, dateZhCN } from 'naive-ui'
import { useThemeStore } from '@/stores/theme'
import DangerConfirmModal from '@/components/DangerConfirmModal.vue'
import GlobalTaskBridge from '@/components/GlobalTaskBridge.vue'

const themeStore = useThemeStore()
const themeOverrides = computed(() => themeStore.themeOverrides)
</script>

<template>
  <NConfigProvider :theme="themeStore.naiveTheme" :theme-overrides="themeOverrides" :locale="zhCN" :date-locale="dateZhCN">
    <NLoadingBarProvider>
      <NDialogProvider>
        <NNotificationProvider placement="top-right" :max="3">
          <NMessageProvider placement="top" :max="3" container-style="top: 64px">
            <router-view />
            <DangerConfirmModal />
            <GlobalTaskBridge />
          </NMessageProvider>
        </NNotificationProvider>
      </NDialogProvider>
    </NLoadingBarProvider>
  </NConfigProvider>
</template>
