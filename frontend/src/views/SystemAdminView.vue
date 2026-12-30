<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { NTabs, NTabPane, NCard, NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSelect, NSwitch, NSpin, NCheckbox, NCheckboxGroup, NAlert, NEmpty, useMessage } from 'naive-ui'
import { opsApi, sysApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import { useAppStore } from '@/stores/app'
import { useDanger } from '@/composables/useDanger'
import { passwordPolicyError, PASSWORD_POLICY_PLACEHOLDER } from '@/utils/passwordPolicy'
import { PERMISSION_SHORT_LABELS, SUPER_ADMIN_ONLY_PERMISSIONS } from '@/utils/permissionCatalog'
import OpsLogsPanel from '@/components/OpsLogsPanel.vue'
import DragSortList from '@/components/DragSortList.vue'
import AppIcon from '@/components/AppIcon.vue'
import IconPicker from '@/components/IconPicker.vue'

const router = useRouter()
const message = useMessage()
const app = useAppStore()
const auth = useAuthStore()
const { plainConfirm } = useDanger()

const isSystemAdmin = computed(() => auth.hasPerm('system:admin'))
const canManageUsers = computed(() => auth.hasPerm('user:manage'))
const canManageRoles = computed(() => auth.hasPerm('role:manage'))
const canViewUsersTab = computed(() => canManageUsers.value || canManageRoles.value)
const canViewLogsTab = computed(() => auth.hasPerm('audit:read') || auth.hasPerm('ops:system') || isSystemAdmin.value)

const visibleTabs = computed(() => {
  const list: { name: string; label: string }[] = []
  if (canViewUsersTab.value) list.push({ name: 'users', label: '用户与角色' })
  if (canManageRoles.value) list.push({ name: 'roles', label: '角色权限矩阵' })
  if (isSystemAdmin.value) list.push({ name: 'structure', label: '子系统与菜单' })
  if (canViewLogsTab.value) list.push({ name: 'logs', label: '审计与运行日志' })
  return list
})

const activeTab = ref('')
const loading = ref(false)
const users = ref<any[]>([])
const roles = ref<any[]>([])
const permissions = ref<any[]>([])
const menuNodes = ref<any[]>([])
const subsystems = ref<any[]>([])
const loadedTabs = ref(new Set<string>())

const visibleRoles = computed(() => roles.value.filter(r => r.code !== 'GATE'))

async function loadUsers() {
  if (!canViewUsersTab.value) return
  users.value = (await opsApi.users()) || []
}
async function loadRbac() {
  const r: any = await opsApi.rbac()
  roles.value = r?.roles || []
  permissions.value = r?.permissions || []
}
async function loadStructure() {
  if (!isSystemAdmin.value) return
  const [subs, ms] = await Promise.all([
    sysApi.subsystems(true).catch(() => []),
    sysApi.menusFlat().catch(() => sysApi.menus()).catch(() => []),
  ])
  subsystems.value = subs || []
  menuNodes.value = ms || []
}

async function ensureTabLoaded(key: string, force = false) {
  if (!key) return
  if (!force && loadedTabs.value.has(key)) return
  loading.value = true
  try {
    if (key === 'users') await Promise.all([loadUsers(), loadRbac()])
    else if (key === 'roles') await loadRbac()
    else if (key === 'structure' && isSystemAdmin.value) await loadStructure()
    loadedTabs.value.add(key)
  } catch (e: any) {
    message.error(e?.message || '数据加载失败')
  } finally {
    loading.value = false
  }
}
function refreshCurrent() { ensureTabLoaded(activeTab.value, true) }
watch(activeTab, key => ensureTabLoaded(String(key)))
onMounted(() => {
  activeTab.value = visibleTabs.value[0]?.name || ''
  if (activeTab.value) ensureTabLoaded(activeTab.value)
})

// ================= 用户治理 =================
const showUserModal = ref(false)
const userSaving = ref(false)
const userForm = ref<any>({ uid: null, username: '', displayName: '', password: '', enabled: true, roleIds: [] as number[], protectedOwner: false })

function uidOf(u: any) { return u.id || u.uid }
function isUserEnabled(u: any) { return u.status ? u.status === 'ACTIVE' : u.enabled !== false }
function isProtectedOwner(u: any) { return u?.username === 'owner' || (Array.isArray(u?.roles) && u.roles.includes('OWNER')) }
function isLocked(u: any) { return u?.lockedUntil ? new Date(String(u.lockedUntil).replace(' ', 'T')).getTime() > Date.now() : false }
function fmtTime(v: any) { return v ? String(v).replace('T', ' ').slice(0, 16) : '—' }
function roleNameOf(code: string) { return roles.value.find(r => r.code === code)?.name || code }

function roleHasSuperOnly(r: any) {
  return Array.isArray(r?.permissionCodes) && r.permissionCodes.some((c: string) => SUPER_ADMIN_ONLY_PERMISSIONS.has(c))
}
const userRoleOptions = computed(() => {
  const currentIds = new Set<number>(userForm.value.roleIds || [])
  return roles.value
    .filter(r => r.code !== 'GATE' || currentIds.has(r.id))
    .map(r => {
      const special = r.code === 'OWNER' || r.code === 'GATE'
      const superOnly = roleHasSuperOnly(r)
      return {
        label: `${r.name}（${r.code}）${special ? ' · 受保护' : (superOnly && !isSystemAdmin.value ? ' · 仅超管可分配' : '')}`,
        value: r.id,
        disabled: special || (superOnly && !isSystemAdmin.value),
      }
    })
})

function openNewUser() {
  const learnerId = roles.value.find(r => r.code === 'LEARNER')?.id
  userForm.value = {
    uid: null, username: '', displayName: '', password: '', enabled: true,
    roleIds: learnerId ? [learnerId] : [], protectedOwner: false,
  }
  showUserModal.value = true
}
function openEditUser(u: any) {
  userForm.value = {
    uid: uidOf(u), username: u.username, displayName: u.displayName || u.display_name || u.username,
    password: '', enabled: isUserEnabled(u),
    roleIds: Array.isArray(u.roleIds) ? [...u.roleIds] : [], protectedOwner: isProtectedOwner(u),
  }
  showUserModal.value = true
}
async function saveUser() {
  if (userSaving.value) return
  if (!userForm.value.uid) {
    if (!userForm.value.username?.trim()) { message.warning('请填写登录账号'); return }
    const pwErr = passwordPolicyError(userForm.value.password)
    if (pwErr) { message.warning(pwErr); return }
  }
  userSaving.value = true
  try {
    if (userForm.value.uid) {
      const body: any = {}
      if (canManageUsers.value) {
        body.displayName = userForm.value.displayName
        if (!userForm.value.protectedOwner) body.status = userForm.value.enabled ? 'ACTIVE' : 'DISABLED'
      }
      if (canManageRoles.value && !userForm.value.protectedOwner) body.roleIds = userForm.value.roleIds
      await opsApi.updateUser(userForm.value.uid, body)
      message.success('用户信息已更新')
    } else {
      const payload: any = {
        username: userForm.value.username.trim(),
        displayName: userForm.value.displayName || userForm.value.username.trim(),
        password: userForm.value.password,
      }
      if (canManageRoles.value && userForm.value.roleIds.length) payload.roleIds = userForm.value.roleIds
      await opsApi.createUser(payload)
      message.success('新用户已创建')
    }
    showUserModal.value = false
    await loadUsers()
  } catch {} finally { userSaving.value = false }
}
async function toggleUserEnabled(u: any) {
  if (!canManageUsers.value || isProtectedOwner(u)) return
  const next = !isUserEnabled(u)
  await opsApi.updateUser(uidOf(u), { status: next ? 'ACTIVE' : 'DISABLED' })
  u.status = next ? 'ACTIVE' : 'DISABLED'
  message.success(next ? `已启用账号 ${u.username}` : `已停用账号 ${u.username}，其在线会话已失效`)
}
function unlockUser(u: any) {
  plainConfirm('解除账号锁定？', `确定解除账号「${u.username}」的登录失败锁定吗？（不会改变其账号启停状态）`, async () => {
    await opsApi.unlockUser(uidOf(u))
    u.lockedUntil = null
    message.success(`已解除账号 ${u.username} 的锁定`)
  }, '解除锁定')
}

const tempPwdModal = ref({ show: false, username: '', password: '' })
function resetPwd(u: any) {
  plainConfirm('重置用户密码？', `确定重置账号「${u.username}」的登录密码吗？重置后其所有在线会话立即失效，并使用后端生成的临时密码强制改密。`, async () => {
    const res: any = await opsApi.resetUserPassword(uidOf(u), '')
    const temp = String(res?.temporaryPassword || '')
    if (temp) {
      tempPwdModal.value = { show: true, username: u.username, password: temp }
    } else {
      message.success('密码已重置')
    }
  }, '重置密码')
}
async function copyTempPassword() {
  try {
    await navigator.clipboard.writeText(tempPwdModal.value.password)
    message.success('临时密码已复制到剪贴板')
  } catch {
    message.warning('复制失败，请手动选中密码文本复制')
  }
}
function kickUser(u: any) {
  plainConfirm('踢下线该用户？', `确定强制账号「${u.username}」的所有登录会话立即下线吗？对方后续请求将被拒绝（401），需重新登录。`, async () => {
    await opsApi.kickUser(uidOf(u))
    message.success(`已强制用户 ${u.username} 下线`)
  }, '强制下线')
}

// ================= 角色与权限矩阵 =================
const showRoleModal = ref(false)
const roleForm = ref<any>({ id: null, code: '', name: '', descr: '', builtin: false, permissionCodes: [] as string[] })
const permSaving = ref(false)

const roleModalReadonly = computed(() =>
  roleForm.value.code === 'OWNER'
  || !canManageRoles.value
  || (roleForm.value.id && roleForm.value.builtin && !isSystemAdmin.value)
)
const canEditFormSuperCodes = computed(() => isSystemAdmin.value && !roleModalReadonly.value)

const permGroups = computed(() => {
  const groups = new Map<string, any[]>()
  for (const p of permissions.value) {
    const g = String(p.grp || '其他')
    if (!groups.has(g)) groups.set(g, [])
    groups.get(g)!.push(p)
  }
  const order = ['管理', '内容面', '学习面', '智能', '报告', '其他']
  return [...groups.entries()]
    .sort((a, b) => (order.indexOf(a[0]) < 0 ? 99 : order.indexOf(a[0])) - (order.indexOf(b[0]) < 0 ? 99 : order.indexOf(b[0])))
    .map(([g, list]) => ({ group: g, list }))
})

function openRoleModal(r?: any) {
  if (r) {
    roleForm.value = {
      id: r.id, code: r.code, name: r.name, descr: r.descr || '', builtin: !!r.builtin,
      permissionCodes: r.code === 'OWNER' ? permissions.value.map(p => p.code) : [...(r.permissionCodes || [])],
    }
  } else {
    roleForm.value = { id: null, code: '', name: '', descr: '', builtin: false, permissionCodes: ['study:self'] }
  }
  showRoleModal.value = true
}
function selectAllEditable() {
  roleForm.value.permissionCodes = permissions.value
    .filter(p => !roleModalReadonly.value && (isSystemAdmin.value || !SUPER_ADMIN_ONLY_PERMISSIONS.has(p.code)))
    .map(p => p.code)
}
async function saveRole() {
  if (roleModalReadonly.value) { showRoleModal.value = false; return }
  if (!roleForm.value.name?.trim()) { message.warning('角色名称不能为空'); return }
  if (!roleForm.value.id) {
    const code = String(roleForm.value.code || '').trim().toUpperCase()
    if (!/^[A-Z][A-Z0-9_]{1,47}$/.test(code)) {
      message.warning('角色编码需以大写字母开头，仅含大写字母、数字或下划线（2–48位），如 REVIEWER')
      return
    }
    roleForm.value.code = code
  }
  permSaving.value = true
  try {
    if (roleForm.value.id) {
      await opsApi.updateRole(roleForm.value.id, {
        name: roleForm.value.name.trim(), descr: roleForm.value.descr,
        permissionCodes: roleForm.value.permissionCodes,
      })
    } else {
      await opsApi.createRole({
        code: roleForm.value.code, name: roleForm.value.name.trim(), descr: roleForm.value.descr,
        permissionCodes: roleForm.value.permissionCodes,
      })
    }
    showRoleModal.value = false
    message.success('角色与权限矩阵已保存，受影响用户的在线会话已同步失效')
    await loadRbac()
  } catch (e: any) {
    message.error(e?.response?.data?.message || e?.message || '角色保存失败')
  } finally { permSaving.value = false }
}
function deleteRole(r: any) {
  if (r.builtin || r.code === 'OWNER' || r.code === 'GATE') return
  plainConfirm('删除自定义角色？', `确定删除角色「${r.name}」（${r.code}）吗？已绑定该角色的用户将失去对应权限，在线会话将同步失效。`, async () => {
    await opsApi.deleteRole(r.id)
    message.success('角色已删除')
    await loadRbac()
  }, '删除角色')
}

// ================= 子系统与菜单（仅 system:admin 加载与操作） =================
const showSubModal = ref(false)
const subForm = ref<any>({})
const subSaving = ref(false)
const subTogglingId = ref<number | null>(null)
function isSubEnabled(s: any): boolean {
  if (!s) return true
  if (typeof s.enabled === 'boolean') return s.enabled
  const st = s.status
  return st == null || (st !== 'DISABLED' && st !== 'ARCHIVED')
}
function openSub(s?: any) {
  subForm.value = s
    ? { ...s, enabled: isSubEnabled(s) }
    : { code: '', name: '', icon: 'BookOpen', kind: 'CUSTOM', enabled: true, sortOrder: subsystems.value.length + 1 }
  showSubModal.value = true
}
async function saveSub() {
  if (subSaving.value || !isSystemAdmin.value) return
  if (!subForm.value.name?.trim()) { message.warning('子系统名称不能为空'); return }
  const enabled = !!subForm.value.enabled
  const payload = { ...subForm.value, enabled, status: enabled ? 'ACTIVE' : 'DISABLED' }
  subSaving.value = true
  try {
    if (payload.id) await sysApi.updateSubsystem(payload.id, payload)
    else await sysApi.createSubsystem(payload)
    showSubModal.value = false
    message.success(enabled ? `子系统「${payload.name}」已保存并启用` : `子系统「${payload.name}」已保存并停用`)
    await loadStructure()
    await app.loadNav(true)
  } catch (e: any) {
    message.error(e?.message || '子系统保存失败')
  } finally { subSaving.value = false }
}
async function toggleSubEnabled(s: any, next: boolean) {
  if (subTogglingId.value != null || !isSystemAdmin.value) return
  subTogglingId.value = s.id
  try {
    await sysApi.updateSubsystem(s.id, { enabled: next, status: next ? 'ACTIVE' : 'DISABLED' })
    s.enabled = next
    s.status = next ? 'ACTIVE' : 'DISABLED'
    message.success(next ? `已启用空间「${s.name}」` : `已停用空间「${s.name}」（数据与菜单保留，可随时恢复）`)
    await loadStructure()
    await app.loadNav(true)
  } catch {
    await loadStructure()
  } finally { subTogglingId.value = null }
}
async function onSubsystemsReorder(next: any[]) {
  subsystems.value = next
  try {
    await sysApi.reorderSubsystem(next.map(s => Number(s.id)))
    await loadStructure()
    await app.loadNav(true)
    message.success('子系统顺序已持久化保存')
  } catch (e: any) {
    message.error(e?.message || '子系统排序失败')
    await loadStructure()
  }
}
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">系统治理</h1>
        <div class="page-subtitle">按账号被授予的权限分区展示：账号与角色、权限矩阵、空间结构、安全审计与运行日志</div>
      </div>
      <NSpace>
        <NButton secondary quaternary @click="refreshCurrent">刷新当前页</NButton>
        <NButton v-if="activeTab === 'users' && canManageUsers" type="primary" @click="openNewUser">新建用户</NButton>
        <NButton v-if="activeTab === 'roles' && canManageRoles" type="primary" @click="openRoleModal()">新建角色</NButton>
      </NSpace>
    </div>

    <NAlert v-if="!visibleTabs.length" type="info" :bordered="false" style="margin-bottom:12px">
      当前账号没有可访问的治理分区，请返回书斋首页。
    </NAlert>

    <NSpin :show="loading">
      <NCard v-if="visibleTabs.length" class="paper-card" :bordered="false">
        <NTabs v-model:value="activeTab" type="line" animated>
          <NTabPane v-if="canViewUsersTab" key="users" name="users" tab="用户与角色">
            <NAlert v-if="!isSystemAdmin" type="info" :bordered="false" style="margin-bottom:12px">
              所有者账号受系统保护不可停用、重置密码或踢下线；OWNER 与 GATE 角色不可通过界面分配或移除。
            </NAlert>
            <div style="overflow-x:auto">
              <table class="sys-table">
                <thead><tr><th>用户</th><th>角色</th><th>账号启用</th><th>最近登录</th><th style="width:330px">操作</th></tr></thead>
                <tbody>
                  <tr v-for="u in users" :key="uidOf(u)">
                    <td>
                      <strong>{{ u.username }}</strong>
                      <NTag v-if="isProtectedOwner(u)" size="tiny" type="warning" :bordered="false" style="margin-left:6px">超管保护</NTag>
                      <NTag v-if="isLocked(u)" size="tiny" type="error" :bordered="false" style="margin-left:4px">登录锁定</NTag>
                      <div class="muted-sm">{{ u.displayName || u.display_name }}</div>
                    </td>
                    <td>
                      <NSpace :size="4">
                        <NTag v-for="rc in (u.roles || [])" :key="rc" size="tiny" :bordered="false" :type="String(rc) === 'OWNER' ? 'warning' : 'info'">{{ roleNameOf(String(rc)) }}</NTag>
                      </NSpace>
                    </td>
                    <td>
                      <NSwitch :value="isUserEnabled(u)" size="small" :disabled="!canManageUsers || isProtectedOwner(u)" @update:value="toggleUserEnabled(u)" />
                    </td>
                    <td><span class="muted-sm">{{ fmtTime(u.lastLoginAt) }}</span></td>
                    <td>
                      <NSpace :size="4">
                        <NButton size="tiny" secondary @click="openEditUser(u)">编辑</NButton>
                        <NButton v-if="isLocked(u) && canManageUsers" size="tiny" type="info" secondary @click="unlockUser(u)">解锁</NButton>
                        <NButton v-if="canManageUsers" size="tiny" :disabled="isProtectedOwner(u)" @click="resetPwd(u)">重置密码</NButton>
                        <NButton v-if="canManageUsers" size="tiny" type="warning" secondary :disabled="isProtectedOwner(u)" @click="kickUser(u)">踢下线</NButton>
                      </NSpace>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </NTabPane>

          <NTabPane v-if="canManageRoles" key="roles" name="roles" tab="角色权限矩阵">
            <NAlert type="info" :bordered="false" style="margin-bottom:14px">
              OWNER 恒隐式持有全部权限且矩阵只读；GATE 为内部构建测试角色不在此展示。内置业务角色与高管权限码仅超管可改，保存后受影响用户的在线会话会立即失效并需重新登录。
            </NAlert>
            <div class="role-grid">
              <div v-for="r in visibleRoles" :key="r.id" class="role-card">
                <div style="display:flex; justify-content:space-between; align-items:center; gap:6px">
                  <div>
                    <strong style="font-size:15px">{{ r.name }}</strong>
                    <NTag size="tiny" :bordered="false" style="margin-left:6px">{{ r.code }}</NTag>
                  </div>
                  <NTag v-if="r.builtin" size="tiny" type="warning" :bordered="false">内置角色</NTag>
                </div>
                <div class="muted-sm" style="margin:6px 0 8px">{{ r.descr || '—' }}</div>
                <div style="display:flex; flex-wrap:wrap; gap:5px; min-height:48px">
                  <NTag v-for="pc in (r.permissionCodes || []).slice(0, 10)" :key="pc" size="tiny" type="info" :bordered="false">{{ pc }}</NTag>
                  <NTag v-if="(r.permissionCodes || []).length > 10" size="tiny" :bordered="false">+{{ r.permissionCodes.length - 10 }} 项</NTag>
                </div>
                <div style="display:flex; justify-content:space-between; align-items:center; margin-top:10px; gap:8px; flex-wrap:wrap">
                  <span class="muted-sm">
                    {{ r.code === 'OWNER' ? `全部 ${permissions.length || (r.permissionCodes || []).length} 项权限（隐式）` : `共 ${(r.permissionCodes || []).length} 个权限` }} · {{ r.userCount || 0 }} 人
                  </span>
                  <NSpace size="small">
                    <NButton size="tiny" type="primary" secondary @click="openRoleModal(r)">{{ r.code === 'OWNER' || (r.builtin && !isSystemAdmin) ? '查看矩阵' : '编辑权限矩阵' }}</NButton>
                    <NButton v-if="!r.builtin && r.code !== 'OWNER'" size="tiny" type="error" quaternary @click="deleteRole(r)">删除</NButton>
                  </NSpace>
                </div>
              </div>
            </div>
          </NTabPane>

          <NTabPane v-if="isSystemAdmin" key="structure" name="structure" tab="子系统与菜单">
            <div class="structure-grid">
              <div>
                <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
                  <strong>子系统列表（按住左侧手柄拖拽排序）</strong>
                  <NButton size="tiny" type="primary" secondary @click="openSub()">新建子系统</NButton>
                </div>
                <DragSortList :items="subsystems" item-key="id" @change="onSubsystemsReorder">
                  <template #default="{ item: s }">
                    <div class="sub-row" :style="isSubEnabled(s) ? '' : 'opacity:0.72'">
                      <div>
                        <NSpace :size="6" align="center">
                          <strong>{{ s.name }}</strong>
                          <NTag size="tiny" :type="isSubEnabled(s) ? 'success' : 'default'" :bordered="false">{{ isSubEnabled(s) ? '已启用' : '已停用' }}</NTag>
                        </NSpace>
                        <div class="muted-sm">{{ s.code }} · 排序 {{ s.sortOrder || s.sort_order || 0 }}</div>
                      </div>
                      <NSpace :size="8" align="center">
                        <span style="display:inline-flex;align-items:center;gap:4px" title="启用后出现在左侧空间切换器；停用后暂时隐藏该空间（数据保留）">
                          <small class="muted-sm">启用</small>
                          <NSwitch size="small" :value="isSubEnabled(s)" :loading="subTogglingId === s.id" @update:value="(v: boolean) => toggleSubEnabled(s, v)" />
                        </span>
                        <NButton size="tiny" quaternary @click="openSub(s)">编辑</NButton>
                      </NSpace>
                    </div>
                  </template>
                </DragSortList>
              </div>

              <div class="paper-card structure-guide">
                <div style="display:flex; align-items:center; gap:10px; margin-bottom:10px; flex-wrap:wrap">
                  <AppIcon name="Menu" :size="22" style="color:var(--brand)" />
                  <strong style="font-size:16px">菜单项管理已统一升级至「菜单管理系统」</strong>
                  <NTag size="tiny" type="info" :bordered="false">当前共 {{ menuNodes.length }} 个菜单节点</NTag>
                </div>
                <div class="muted" style="line-height:1.8; margin-bottom:16px">
                  为避免两套菜单编辑入口规则不一致，菜单的新建、挂载任意视图、父级调整、删除与树形拖拽调序全部集中在独立菜单管理系统完成，保存后左侧图标轨与菜单浮层立即生效。此处仅负责子系统启停与空间顺序。
                </div>
                <NSpace wrap>
                  <NButton type="primary" @click="router.push('/menus')">
                    <template #icon><AppIcon name="Menu" :size="15" /></template>进入菜单管理系统
                  </NButton>
                  <NButton secondary @click="router.push('/views')">前往视图管理挂载视图</NButton>
                </NSpace>
              </div>
            </div>
          </NTabPane>

          <NTabPane v-if="canViewLogsTab" key="logs" name="logs" tab="审计与运行日志">
            <OpsLogsPanel v-if="activeTab === 'logs'" initial-tab="audit" />
          </NTabPane>
        </NTabs>
      </NCard>
      <NEmpty v-else-if="!loading" description="暂无可查看的治理内容" />
    </NSpin>

    <!-- 用户编辑弹窗 -->
    <NModal v-model:show="showUserModal" preset="card" :title="userForm.uid ? `编辑账号 — ${userForm.username}` : '新建用户'" style="width:min(500px,92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="登录账号" feedback="3–24 位中文、字母、数字、下划线或短横线">
          <NInput v-model:value="userForm.username" :input-props="{ autocomplete: 'off' }" :disabled="!!userForm.uid" placeholder="如 lin2027" />
        </NFormItem>
        <NFormItem v-if="canManageUsers" label="显示昵称">
          <NInput v-model:value="userForm.displayName" :input-props="{ autocomplete: 'off' }" />
        </NFormItem>
        <NFormItem v-if="!userForm.uid && canManageUsers" label="初始密码" :feedback="PASSWORD_POLICY_PLACEHOLDER">
          <NInput v-model:value="userForm.password" type="password" show-password-on="click" :input-props="{ autocomplete: 'new-password', name: 'newUserPassword' }" :placeholder="PASSWORD_POLICY_PLACEHOLDER" />
        </NFormItem>
        <NAlert v-if="userForm.uid" type="default" :bordered="false" style="margin-bottom:12px">
          修改密码请使用列表中的「重置密码」：后端生成一次性临时密码，并强制用户下次登录时改密。
        </NAlert>
        <NFormItem label="绑定角色" :feedback="userForm.protectedOwner ? '所有者角色受保护，不可通过界面调整' : (!canManageRoles ? '当前账号无角色分配权限，角色下拉只读' : 'OWNER 与 GATE 角色不可在此分配或移除')">
          <NSelect v-model:value="userForm.roleIds" multiple :options="userRoleOptions" :disabled="!canManageRoles || userForm.protectedOwner" placeholder="选择角色，可多选" />
        </NFormItem>
        <NFormItem v-if="canManageUsers" label="账号启用" feedback="停用账号将立即注销其全部在线会话">
          <NSwitch v-model:value="userForm.enabled" :disabled="userForm.protectedOwner" />
        </NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showUserModal = false">取消</NButton><NButton type="primary" :loading="userSaving" @click="saveUser">保存</NButton></NSpace></template>
    </NModal>

    <!-- 一次性临时密码展示弹窗 -->
    <NModal v-model:show="tempPwdModal.show" preset="card" :title="`已重置 @${tempPwdModal.username} 的密码`" style="width:min(460px,92vw)" :bordered="false" :mask-closable="false">
      <NAlert type="warning" :bordered="false" style="margin-bottom:14px">
        该临时密码仅在本次弹窗展示一次，请立即复制并妥善转交。用户下次登录后必须先修改密码才能继续使用系统。
      </NAlert>
      <NInput :value="tempPwdModal.password" readonly size="large" style="font-family:Consolas, monospace" />
      <template #footer>
        <NSpace justify="end">
          <NButton secondary @click="copyTempPassword">复制密码</NButton>
          <NButton type="primary" @click="tempPwdModal.show = false">我已保存，关闭</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 角色权限编辑弹窗 -->
    <NModal v-model:show="showRoleModal" preset="card" :title="roleForm.id ? `${roleModalReadonly ? '查看' : '编辑'}角色权限矩阵 — ${roleForm.name}` : '新建角色与权限矩阵'" style="width:min(820px,94vw)" :bordered="false">
      <NAlert v-if="roleModalReadonly" type="info" :bordered="false" style="margin-bottom:12px">
        该角色权限矩阵为只读：OWNER 隐式持有全部权限；内置角色仅超管可修改。
      </NAlert>
      <NForm label-placement="top">
        <div class="role-form-grid">
          <NFormItem label="角色编码（大写字母/数字/下划线，创建后不可改）">
            <NInput v-model:value="roleForm.code" :disabled="!!roleForm.id || roleModalReadonly" placeholder="如 REVIEWER" />
          </NFormItem>
          <NFormItem label="角色显示名称"><NInput v-model:value="roleForm.name" :disabled="roleModalReadonly" /></NFormItem>
        </div>
        <NFormItem label="角色说明"><NInput v-model:value="roleForm.descr" :disabled="roleModalReadonly" /></NFormItem>
        <NFormItem :label="`权限勾选（已选 ${roleForm.permissionCodes.length} / ${permissions.length}）`">
          <div style="width:100%">
            <NSpace v-if="!roleModalReadonly" size="small" style="margin-bottom:8px">
              <NButton size="tiny" secondary @click="selectAllEditable">全选可配置项</NButton>
              <NButton size="tiny" quaternary @click="roleForm.permissionCodes = []">清空</NButton>
            </NSpace>
            <NCheckboxGroup v-model:value="roleForm.permissionCodes" style="max-height:44vh; overflow-y:auto; display:block">
              <div v-for="g in permGroups" :key="g.group" class="perm-group">
                <div class="perm-group-title">{{ g.group }}</div>
                <div class="perm-items-grid">
                  <NCheckbox
                    v-for="p in g.list"
                    :key="p.code"
                    :value="p.code"
                    :disabled="roleModalReadonly || (!canEditFormSuperCodes && SUPER_ADMIN_ONLY_PERMISSIONS.has(p.code))"
                  >
                    <div class="perm-item-body">
                      <div class="perm-item-title">
                        {{ PERMISSION_SHORT_LABELS[p.code] || p.code }}
                        <span class="perm-code">{{ p.code }}</span>
                        <NTag v-if="SUPER_ADMIN_ONLY_PERMISSIONS.has(p.code)" size="tiny" type="warning" :bordered="false">超管</NTag>
                      </div>
                      <div class="perm-descr">{{ p.descr }}</div>
                    </div>
                  </NCheckbox>
                </div>
              </div>
            </NCheckboxGroup>
          </div>
        </NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showRoleModal = false">{{ roleModalReadonly ? '关闭' : '取消' }}</NButton>
          <NButton v-if="!roleModalReadonly" type="primary" :loading="permSaving" @click="saveRole">保存角色与权限</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 子系统弹窗 -->
    <NModal v-model:show="showSubModal" preset="card" :title="subForm.id ? '编辑子系统' : '新建子系统'" style="width:420px; max-width:92vw" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="编码 code"><NInput v-model:value="subForm.code" :disabled="!!subForm.id" placeholder="如 math2" /></NFormItem>
        <NFormItem label="名称"><NInput v-model:value="subForm.name" /></NFormItem>
        <NFormItem label="图标"><IconPicker v-model:value="subForm.icon" /></NFormItem>
        <NFormItem label="是否启用" feedback="停用后该空间从左侧空间切换器与总览分组中隐藏（菜单与题库数据保留）">
          <NSwitch v-model:value="subForm.enabled" />
        </NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showSubModal = false">取消</NButton><NButton type="primary" :loading="subSaving" @click="saveSub">保存</NButton></NSpace></template>
    </NModal>

  </div>
</template>

<style scoped>
.sys-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.sys-table th, .sys-table td { border-bottom: 1px solid var(--border-soft); padding: 9px 10px; text-align: left; vertical-align: middle; }
.sys-table th { background: var(--paper-bg-soft); color: var(--brand); font-weight: 600; white-space: nowrap; }
.role-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(340px, 100%), 1fr)); gap: 14px; }
.role-card { padding: 14px 16px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-card); }
.structure-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(320px, 100%), 1fr)); gap: 24px; }
.structure-guide { padding: 20px; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: 12px; }
.sub-row { display: flex; justify-content: space-between; align-items: center; padding: 9px 0; border-bottom: 1px solid var(--border-soft); font-size: 13px; gap: 8px; flex-wrap: wrap; }
.role-form-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 12px; }
.perm-group { margin-bottom: 10px; padding: 10px 12px; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: 8px; }
.perm-group-title { font-size: 12.5px; font-weight: 600; color: var(--ink-primary); margin-bottom: 8px; }
.perm-items-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(230px, 1fr)); gap: 8px 12px; }
.perm-item-body { padding: 2px 0; line-height: 1.4; }
.perm-item-title { font-size: 13px; color: var(--ink-primary); display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.perm-code { font-size: 11px; color: var(--ink-secondary); font-family: Consolas, monospace; }
.perm-descr { font-size: 11.5px; color: var(--ink-muted); margin-top: 2px; white-space: normal; }
</style>
