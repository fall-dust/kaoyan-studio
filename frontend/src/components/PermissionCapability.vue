<script setup lang="ts">
import { computed } from 'vue'
import { NPopover, NButton, NTag } from 'naive-ui'
import AppIcon from '@/components/AppIcon.vue'
import MarkdownView from '@/components/MarkdownView.vue'
import {
  SUPER_ADMIN_ONLY_PERMISSIONS,
  permissionLabel,
  type PermissionCatalogItem,
} from '@/utils/permissionCatalog'

const props = withDefaults(defineProps<{
  perm?: PermissionCatalogItem | null
  code?: string
  /** popover：仅渲染「能力详情」按钮+气泡（矩阵勾选行内）；block：完整展开（抽屉/个人中心） */
  mode?: 'popover' | 'block'
  showCode?: boolean
  /** block 模式下是否默认展示完整清单（默认 true；false 时用折叠） */
  defaultOpen?: boolean
}>(), {
  mode: 'popover',
  showCode: true,
  defaultOpen: true,
})

const item = computed<PermissionCatalogItem>(() => ({
  code: props.code || props.perm?.code || '',
  grp: props.perm?.grp,
  label: props.perm?.label,
  descr: props.perm?.descr,
  detail: props.perm?.detail,
}))
const label = computed(() => permissionLabel(item.value))
const isSuper = computed(() => SUPER_ADMIN_ONLY_PERMISSIONS.has(item.value.code))
const hasDetail = computed(() => !!item.value.detail && item.value.detail.trim().length > 0)
</script>

<template>
  <!-- 气泡模式：矩阵勾选项旁的轻量入口 -->
  <NPopover
    v-if="mode === 'popover' && hasDetail"
    trigger="click"
    placement="bottom-start"
    :width="392"
    :show-arrow="true"
    content-class="perm-cap-pop"
  >
    <template #trigger>
      <NButton size="tiny" quaternary type="primary" class="perm-cap-trigger" @click.stop>
        <AppIcon name="Info" :size="13" />
        <span>能力详情</span>
      </NButton>
    </template>
    <div class="perm-cap-pop-inner">
      <div class="perm-cap-head">
        <strong>{{ label }}</strong>
        <span class="perm-cap-code">{{ item.code }}</span>
        <NTag v-if="isSuper" size="tiny" type="warning" :bordered="false">超管</NTag>
      </div>
      <div v-if="item.descr" class="perm-cap-descr">{{ item.descr }}</div>
      <MarkdownView v-if="hasDetail" :text="item.detail" compact class="perm-cap-md" />
    </div>
  </NPopover>

  <!-- 块模式：抽屉 / 个人中心完整展示 -->
  <div v-else-if="mode === 'block'" class="perm-cap-block">
    <div class="perm-cap-head">
      <strong>{{ label }}</strong>
      <span v-if="showCode" class="perm-cap-code">{{ item.code }}</span>
      <NTag v-if="isSuper" size="tiny" type="warning" :bordered="false">仅系统管理员可授予</NTag>
    </div>
    <div v-if="item.descr" class="perm-cap-descr">{{ item.descr }}</div>
    <MarkdownView v-if="hasDetail" :text="item.detail" compact class="perm-cap-md" />
  </div>
</template>

<style scoped>
.perm-cap-trigger { flex-shrink: 0; padding: 0 4px; height: 22px; font-size: 11.5px; }
.perm-cap-trigger :deep(.n-button__content) { gap: 3px; }
.perm-cap-block { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-bg-soft); }
.perm-cap-head { display: flex; align-items: center; flex-wrap: wrap; gap: 7px; }
.perm-cap-head strong { font-size: 13.5px; color: var(--ink-primary); }
.perm-cap-code { font-size: 11px; color: var(--ink-secondary); font-family: Consolas, 'Courier New', monospace; background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 5px; padding: 0 6px; }
.perm-cap-descr { font-size: 12.5px; color: var(--ink-secondary); line-height: 1.6; margin-top: 5px; }
.perm-cap-md { margin-top: 6px; font-size: 12.5px; }
.perm-cap-md :deep(.q-md) { font-size: 12.5px; line-height: 1.65; }
.perm-cap-md :deep(.q-md ul), .perm-cap-md :deep(.q-md ol) { margin: 0.3em 0; }
.perm-cap-md :deep(.q-md li) { margin: 0.12em 0; }
</style>

<style>
/* NPopover 内容 teleport 到 body，需全局样式并适配明暗主题 */
.perm-cap-pop {
  border-radius: 12px !important;
  border: 1px solid var(--border-soft) !important;
  box-shadow: 0 12px 32px rgba(20, 32, 40, 0.18) !important;
}
.perm-cap-pop .perm-cap-pop-inner { max-height: 62vh; overflow-y: auto; padding: 2px 2px; }
.perm-cap-pop .perm-cap-head { display: flex; align-items: center; flex-wrap: wrap; gap: 7px; margin-bottom: 6px; }
.perm-cap-pop .perm-cap-head strong { font-size: 14px; color: var(--ink-primary); }
.perm-cap-pop .perm-cap-code { font-size: 11px; color: var(--ink-secondary); font-family: Consolas, 'Courier New', monospace; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: 5px; padding: 0 6px; }
.perm-cap-pop .perm-cap-descr { font-size: 12.5px; color: var(--ink-secondary); line-height: 1.6; margin-bottom: 6px; }
.perm-cap-pop .q-md { font-size: 12.5px; line-height: 1.65; }
.perm-cap-pop .q-md ul, .perm-cap-pop .q-md ol { margin: 0.3em 0; }
.perm-cap-pop .q-md li { margin: 0.12em 0; }
.perm-cap-pop .q-md strong { color: var(--ink-primary); }
</style>
