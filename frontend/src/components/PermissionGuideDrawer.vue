<script setup lang="ts">
import { computed } from 'vue'
import { NDrawer, NDrawerContent, NAlert, NTag } from 'naive-ui'
import PermissionCapability from '@/components/PermissionCapability.vue'
import { groupPermissions, permissionLabel } from '@/utils/permissionCatalog'

const props = defineProps<{
  show: boolean
  permissions: any[]
  roles: any[]
}>()
const emit = defineEmits<{ 'update:show': [value: boolean] }>()

const groups = computed(() => groupPermissions(props.permissions || []))
</script>

<template>
  <NDrawer
    :show="show"
    width="min(720px, 94vw)"
    placement="right"
    @update:show="emit('update:show', $event)"
  >
    <NDrawerContent title="权限说明总览" closable>
      <NAlert type="info" :bordered="false" style="margin-bottom:14px">
        系统共 {{ permissions.length }} 个权限码，按 {{ groups.length }} 组展示；每项包含一句话说明与「可以做 / 边界」能力清单。角色勾选权限后即获得对应能力；OWNER 隐式持有全部权限，无需逐项勾选。
      </NAlert>

      <div v-for="g in groups" :key="g.group" class="pg-group">
        <div class="pg-group-title">
          {{ g.group }}
          <span class="pg-group-count">{{ g.list.length }} 项</span>
        </div>
        <div class="pg-items">
          <PermissionCapability v-for="p in g.list" :key="p.code" :perm="p" mode="block" />
        </div>
      </div>

      <div class="pg-roles-section">
        <div class="pg-group-title">各角色默认权限（GATE 为内部构建测试角色，不在此展示）</div>
        <div class="pg-roles">
          <div v-for="r in roles" :key="r.id" class="pg-role">
            <div class="pg-role-head">
              <strong>{{ r.name }}</strong>
              <span class="pg-code">{{ r.code }}</span>
              <NTag v-if="r.builtin" size="tiny" type="warning" :bordered="false">内置角色</NTag>
              <span class="pg-role-count">{{ r.userCount || 0 }} 人</span>
            </div>
            <div class="pg-role-descr">{{ r.descr || '—' }}</div>
            <div class="pg-role-tags">
              <NTag v-for="pc in (r.permissionCodes || [])" :key="pc" size="tiny" type="info" :bordered="false">
                {{ permissionLabel(pc) }}
              </NTag>
              <span v-if="!(r.permissionCodes || []).length" class="pg-muted">无显式权限（受保护角色由后端隐式兜底）</span>
            </div>
          </div>
        </div>
      </div>
    </NDrawerContent>
  </NDrawer>
</template>

<style scoped>
.pg-group { margin-bottom: 22px; }
.pg-roles-section { margin-bottom: 8px; }
.pg-group-title {
  display: flex; align-items: center; gap: 8px;
  font-size: 14px; font-weight: 700; color: var(--ink-primary);
  margin-bottom: 10px; padding-left: 9px; border-left: 3px solid var(--brand);
}
.pg-group-count { font-size: 11.5px; font-weight: 500; color: var(--ink-muted); }
.pg-items { display: flex; flex-direction: column; gap: 9px; }
.pg-roles { display: flex; flex-direction: column; gap: 10px; }
.pg-role { border: 1px solid var(--border-soft); border-radius: 10px; padding: 11px 13px; background: var(--paper-card); }
.pg-role-head { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.pg-role-head strong { font-size: 13.5px; color: var(--ink-primary); }
.pg-code { font-size: 11px; color: var(--ink-secondary); font-family: Consolas, 'Courier New', monospace; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: 5px; padding: 0 6px; }
.pg-role-count { margin-left: auto; font-size: 11.5px; color: var(--ink-muted); }
.pg-role-descr { font-size: 12.5px; color: var(--ink-secondary); line-height: 1.6; margin: 5px 0 8px; }
.pg-role-tags { display: flex; flex-wrap: wrap; gap: 5px; }
.pg-muted { font-size: 12px; color: var(--ink-muted); }
</style>
