<script setup lang="ts">
import { NTooltip } from 'naive-ui'
import AppIcon from '@/components/AppIcon.vue'

/**
 * 侧栏多级菜单分支（递归组件，支持任意深度嵌套）
 * 铁律：分组永远是分组，绝不按子项数量拆平到外层轨道；名称完整展示，不截断为 4 字。
 */
defineOptions({ name: 'SideMenuBranch' })
const props = withDefaults(defineProps<{
  nodes: any[]
  depth?: number
  expandedKeys: (string | number)[]
  activeKeys: (string | number)[]
  menuNodeToUrl: (m: any) => string
  groupOverviewTo: (n: any) => string
}>(), { depth: 0 })

const emit = defineEmits<{
  (e: 'toggle', key: string | number): void
  (e: 'open', node: any): void
  (e: 'overview', to: string): void
}>()

function hasKids(n: any): boolean {
  // 只有显式 GROUP 分组才是目录；PAGE（视图/页面）是叶子，绝不因有子节点而被伪装成分组
  return Boolean(n.isGroupSpace || n.nodeType === 'GROUP')
}
function groupIcon(n: any, open: boolean): string {
  const ic = n.raw?.icon || n.icon
  if (!ic || ic === 'Menu') return open ? 'FolderOpen' : 'Folder'
  return ic
}
function leafIcon(n: any): string {
  return n.raw?.icon || n.icon || 'FileText'
}
function rowClick(n: any) {
  if (n.isGroupSpace) { emit('open', n); return }
  if (hasKids(n)) {
    const url = n.raw ? props.menuNodeToUrl(n.raw) : ''
    if (url) emit('open', n)
    else emit('toggle', n.key)
    return
  }
  emit('open', n)
}
</script>

<template>
  <div class="smb-root">
    <template v-for="n in nodes" :key="n.key">
      <div
        v-if="hasKids(n) || n.isGroupSpace"
        class="smb-node"
      >
        <div
          class="smb-row smb-group"
          :class="{ expanded: expandedKeys.includes(n.key) }"
          :style="{ paddingLeft: (10 + depth * 14) + 'px' }"
          :data-menu-key="n.key"
          @click="rowClick(n)"
        >
          <span class="smb-ico">
            <AppIcon :name="n.isGroupSpace ? 'Folder' : groupIcon(n, expandedKeys.includes(n.key))" :size="15" />
          </span>
          <NTooltip placement="right" :delay="320">
            <template #trigger>
              <span class="smb-label group-label">{{ n.label }}</span>
            </template>
            {{ n.label }}{{ n.children?.length ? `（${n.children.length} 个直接子项）` : '' }}
          </NTooltip>
          <button
            v-if="!n.isGroupSpace && groupOverviewTo(n)"
            type="button"
            class="smb-ov-btn"
            title="打开分组总览页"
            @click.stop="emit('overview', groupOverviewTo(n))"
          >总览</button>
          <span v-if="n.children?.length" class="smb-count">{{ n.children.length }}</span>
          <button
            type="button"
            class="smb-caret-btn"
            :aria-label="expandedKeys.includes(n.key) ? '收起分组' : '展开分组'"
            @click.stop="emit('toggle', n.key)"
          >
            <AppIcon :name="expandedKeys.includes(n.key) ? 'ChevronDown' : 'ChevronRight'" :size="13" />
          </button>
        </div>
        <div v-if="expandedKeys.includes(n.key) && n.children?.length" class="smb-children">
          <SideMenuBranch
            :nodes="n.children"
            :depth="depth + 1"
            :expanded-keys="expandedKeys"
            :active-keys="activeKeys"
            :menu-node-to-url="menuNodeToUrl"
            :group-overview-to="groupOverviewTo"
            @toggle="k => emit('toggle', k)"
            @open="node => emit('open', node)"
            @overview="to => emit('overview', to)"
          />
        </div>
      </div>

      <NTooltip v-else placement="right" :delay="400">
        <template #trigger>
          <div
            class="smb-row smb-leaf"
            :class="{ active: activeKeys.includes(n.key) }"
            :style="{ paddingLeft: (10 + depth * 14) + 'px' }"
            :data-menu-key="n.key"
            @click="emit('open', n)"
          >
            <span class="smb-ico"><AppIcon :name="leafIcon(n)" :size="15" /></span>
            <span class="smb-label">{{ n.label }}</span>
          </div>
        </template>
        {{ n.label }}
      </NTooltip>
    </template>
  </div>
</template>

<style scoped>
.smb-root { display: flex; flex-direction: column; gap: 1px; }
.smb-node { display: flex; flex-direction: column; }
.smb-children { position: relative; }
/* 多级参考竖线：让 3 级、4 级、5 级嵌套也能一眼看清父子关系 */
.smb-children::before {
  content: ""; position: absolute; left: 16px; top: 2px; bottom: 4px; width: 1px;
  background: var(--border-soft); opacity: 0.7; pointer-events: none;
}
.smb-row {
  display: flex; align-items: center; gap: 8px; height: 34px; padding-right: 8px; margin: 0 6px 0 0;
  border-radius: 8px; cursor: pointer; color: var(--ink-secondary); user-select: none; position: relative;
  transition: background .12s ease, color .12s ease;
}
.smb-row:hover { background: var(--paper-card-hover); color: var(--ink-primary); }
.smb-ico { display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; opacity: .88; }
.smb-label { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 13px; }
.group-label { font-weight: 550; color: var(--ink-primary); }
.smb-count {
  font-size: 11px; line-height: 17px; height: 17px; padding: 0 6px; border-radius: 9px;
  color: var(--ink-muted); background: var(--paper-bg-soft); flex-shrink: 0;
}
.smb-caret-btn {
  width: 20px; height: 24px; border-radius: 5px; display: inline-flex; align-items: center; justify-content: center;
  color: var(--ink-muted); flex-shrink: 0; background: transparent; cursor: pointer; padding: 0; border: none;
}
.smb-caret-btn:hover { background: var(--paper-bg-soft); color: var(--ink-primary); }
.smb-ov-btn {
  font-size: 11px; line-height: 18px; padding: 0 6px; border-radius: 5px; border: none; cursor: pointer;
  color: var(--nav-accent, #3fa796); background: var(--brand-soft); opacity: 0; transition: opacity .12s; flex-shrink: 0;
}
.smb-row:hover .smb-ov-btn, .smb-ov-btn:focus-visible { opacity: 1; }

.smb-leaf.active {
  background: var(--brand-soft); color: var(--nav-accent, #3fa796); font-weight: 600;
}
.smb-leaf.active .smb-label { color: var(--nav-accent, #3fa796); }
.smb-leaf.active .smb-ico { opacity: 1; color: var(--nav-accent, #3fa796); }
.smb-leaf.active::before {
  content: ""; position: absolute; left: 0; top: 8px; bottom: 8px; width: 2.5px;
  border-radius: 0 2px 2px 0; background: var(--nav-accent, #3fa796);
}
</style>
