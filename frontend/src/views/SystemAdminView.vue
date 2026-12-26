<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NTabs, NTabPane, NCard, NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NSelect, NSwitch, NSpin, NCheckbox, NCheckboxGroup, NAlert, useMessage } from 'naive-ui'
import { opsApi, sysApi } from '@/api'
import { useAppStore } from '@/stores/app'
import { useDanger } from '@/composables/useDanger'
import OpsLogsPanel from '@/components/OpsLogsPanel.vue'

const message = useMessage()
const app = useAppStore()
const { plainConfirm } = useDanger()

const activeTab = ref('users')
const loading = ref(false)
const users = ref<any[]>([])
const roles = ref<any[]>([])
const permissions = ref<any[]>([])
const menuNodes = ref<any[]>([])
const subsystems = ref<any[]>([])

async function loadUsers() { users.value = (await opsApi.users()) || [] }
async function loadRbac() {
  try {
    const r: any = await opsApi.rbac()
    roles.value = r?.roles || []
    permissions.value = r?.permissions || []
  } catch {}
}
async function loadStructure() {
  const [subs, ms] = await Promise.all([sysApi.subsystems(true).catch(() => []), sysApi.menusFlat().catch(() => sysApi.menus())])
  subsystems.value = subs || []
  menuNodes.value = ms || []
}

async function loadAll() {
  loading.value = true
  try { await Promise.all([loadUsers(), loadRbac(), loadStructure()]) }
  finally { loading.value = false }
}
onMounted(loadAll)

// ================= 用户治理 =================
const showUserModal = ref(false)
const userForm = ref<any>({ uid: null, username: '', displayName: '', password: '', enabled: true, roleIds: [] as number[] })

const roleOptions = computed(() => roles.value.map(r => ({ label: `${r.name}（${r.code}）`, value: r.id })))
function roleNameOf(code: string) { return roles.value.find(r => r.code === code)?.name || code }

function openNewUser() {
  const learnerId = roles.value.find(r => r.code === 'LEARNER')?.id
  userForm.value = { uid: null, username: '', displayName: '', password: '', enabled: true, roleIds: learnerId ? [learnerId] : [] }
  showUserModal.value = true
}
function uidOf(u: any) { return u.id || u.uid }
function isUserEnabled(u: any) { return u.status ? u.status === 'ACTIVE' : u.enabled !== false }
function openEditUser(u: any) {
  userForm.value = {
    uid: uidOf(u), username: u.username, displayName: u.displayName || u.display_name || u.username,
    password: '', enabled: isUserEnabled(u), roleIds: Array.isArray(u.roleIds) ? u.roleIds : [],
  }
  showUserModal.value = true
}
async function saveUser() {
  if (!userForm.value.username?.trim()) { message.warning('请填写登录账号'); return }
  if (!userForm.value.uid && (userForm.value.password || '').length < 6) { message.warning('新建用户密码至少 6 位'); return }
  if (userForm.value.uid) {
    const body: any = { displayName: userForm.value.displayName, status: userForm.value.enabled ? 'ACTIVE' : 'DISABLED', roleIds: userForm.value.roleIds }
    if (userForm.value.password) {
      if (userForm.value.password.length < 6) { message.warning('新密码至少 6 位'); return }
    }
    await opsApi.updateUser(userForm.value.uid, body)
    if (userForm.value.password) await opsApi.resetUserPassword(userForm.value.uid, userForm.value.password)
    message.success('用户信息与角色绑定已更新')
  } else {
    await opsApi.createUser({
      username: userForm.value.username.trim(),
      displayName: userForm.value.displayName || userForm.value.username.trim(),
      password: userForm.value.password,
      roleIds: userForm.value.roleIds,
    })
    message.success('新用户已创建并绑定角色')
  }
  showUserModal.value = false
  await loadUsers()
}
async function toggleUserEnabled(u: any) {
  const next = !isUserEnabled(u)
  await opsApi.updateUser(uidOf(u), { status: next ? 'ACTIVE' : 'DISABLED' })
  u.status = next ? 'ACTIVE' : 'DISABLED'
  message.success(next ? `已启用账号 ${u.username}` : `已停用账号 ${u.username}`)
}
function resetPwd(u: any) {
  plainConfirm('重置用户密码？', `确定将账号「${u.username}」的密码重置为系统随机生成的临时密码吗？`, async () => {
    const tempPwd = 'Ky@' + Math.random().toString(36).slice(2, 8) + 'A1'
    await opsApi.resetUserPassword(uidOf(u), tempPwd)
    message.success(`临时密码已重置为：${tempPwd}（请立即转告用户）`, { duration: 12000 })
  }, '重置密码')
}
function kickUser(u: any) {
  plainConfirm('踢下线该用户？', `确定强制账号「${u.username}」的所有登录会话立即下线吗？对方后续请求将被拒绝（401），需重新登录。`, async () => {
    await opsApi.kickUser(uidOf(u))
    message.success(`已强制用户 ${u.username} 下线`)
  }, '强制下线')
}

// ================= 角色与权限矩阵 =================
const showRoleModal = ref(false)
const roleForm = ref<any>({ id: null, code: '', name: '', descr: '', permissionCodes: [] as string[] })
const permSaving = ref(false)

const permGroups = computed(() => {
  const groups = new Map<string, any[]>()
  for (const p of permissions.value) {
    const g = String(p.code || '').includes(':') ? String(p.code).split(':')[0] : '其他'
    if (!groups.has(g)) groups.set(g, [])
    groups.get(g)!.push(p)
  }
  return [...groups.entries()].map(([g, list]) => ({ group: g, list }))
})

function openRoleModal(r?: any) {
  if (r) {
    roleForm.value = { id: r.id, code: r.code, name: r.name, descr: r.descr || '', permissionCodes: [...(r.permissionCodes || [])] }
  } else {
    roleForm.value = { id: null, code: '', name: '', descr: '', permissionCodes: ['study:self'] }
  }
  showRoleModal.value = true
}
async function saveRole() {
  if (!roleForm.value.name?.trim()) { message.warning('角色名称不能为空'); return }
  permSaving.value = true
  try {
    if (roleForm.value.id) {
      await opsApi.updateRole(roleForm.value.id, { name: roleForm.value.name.trim(), descr: roleForm.value.descr, permissionCodes: roleForm.value.permissionCodes })
    } else {
      if (!roleForm.value.code?.trim()) { message.warning('角色编码不能为空，如 REVIEWER'); permSaving.value = false; return }
      await opsApi.createRole({ code: roleForm.value.code.trim().toUpperCase(), name: roleForm.value.name.trim(), descr: roleForm.value.descr, permissionCodes: roleForm.value.permissionCodes })
    }
    showRoleModal.value = false
    message.success('角色与权限矩阵已保存（用户下次鉴权或刷新后生效）')
    await loadRbac()
  } catch (e: any) { message.error(e?.message || '角色保存失败') } finally { permSaving.value = false }
}
function deleteRole(r: any) {
  if (r.builtin || r.code === 'OWNER') { message.warning('内置核心角色受保护，不建议直接删除'); return }
  plainConfirm('删除自定义角色？', `确定删除角色「${r.name}」（${r.code}）吗？已绑定该角色的用户将失去对应权限。`, async () => {
    await opsApi.deleteRole(r.id)
    message.success('角色已删除')
    await loadRbac()
  }, '删除角色')
}

// ================= 子系统与菜单（含上移下移） =================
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
  if (subSaving.value) return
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
  } finally {
    subSaving.value = false
  }
}
async function toggleSubEnabled(s: any, next: boolean) {
  if (subTogglingId.value != null) return
  subTogglingId.value = s.id
  try {
    await sysApi.updateSubsystem(s.id, { enabled: next, status: next ? 'ACTIVE' : 'DISABLED' })
    s.enabled = next
    s.status = next ? 'ACTIVE' : 'DISABLED'
    message.success(next ? `已启用空间「${s.name}」` : `已停用空间「${s.name}」（数据与菜单保留，可随时恢复）`)
    await loadStructure()
    await app.loadNav(true)
  } catch (e: any) {
    message.error(e?.message || '切换启用状态失败')
    await loadStructure()
  } finally {
    subTogglingId.value = null
  }
}

const showMenuModal = ref(false)
const menuForm = ref<any>({})
function openMenu(m?: any) {
  menuForm.value = m ? { ...m } : { subsystemId: app.subsystems[0]?.id || 1, parentId: null, title: '', shortLabel: '', icon: 'BookOpen', viewKey: '', nodeType: 'PAGE', hidden: false, sortOrder: 0 }
  showMenuModal.value = true
}
async function saveMenu() {
  if (!menuForm.value.title?.trim()) { message.warning('菜单标题不能为空'); return }
  const body = { ...menuForm.value, sortOrder: Number(menuForm.value.sortOrder || 0), hidden: !!menuForm.value.hidden }
  if (body.id) await sysApi.updateMenu(body.id, body)
  else await sysApi.createMenu(body)
  showMenuModal.value = false
  message.success('菜单节点已保存')
  await loadStructure()
  await app.loadNav(true)
}
function deleteMenu(m: any) {
  plainConfirm('删除菜单节点？', `确定删除菜单「${m.title}」吗？（危险操作：若有子菜单请先处理子节点，删除后可通过底部撤回恢复）`, async () => {
    await sysApi.deleteMenu(m.id)
    message.success('菜单节点已删除')
    await appStoreRefreshAndReload()
  }, '删除菜单')
}
async function appStoreRefreshAndReload() {
  await app.loadNav(true)
  await loadStructure()
}

async function moveSubsystem(idx: number, delta: number) {
  const target = idx + delta
  if (target < 0 || target >= subsystems.value.length) return
  const arr = [...subsystems.value]
  const tmp = arr[idx]; arr[idx] = arr[target]; arr[target] = tmp
  subsystems.value = arr
  await sysApi.reorderSubsystem(arr.map(s => s.id))
  await loadStructure()
  await app.loadNav(true)
  message.success('子系统顺序已持久化保存')
}

function siblingMenusOf(m: any): any[] {
  const pid = m.parentId ?? m.parent_id ?? null
  return menuNodes.value
    .filter(x => (x.parentId ?? x.parent_id ?? null) === pid)
    .sort((a, b) => (Number(a.sortOrder ?? a.sort_order ?? 0) - Number(b.sortOrder ?? b.sort_order ?? 0)) || a.id - b.id)
}
async function moveMenu(m: any, delta: number) {
  const sibs = siblingMenusOf(m)
  const idx = sibs.findIndex(s => s.id === m.id)
  const target = idx + delta
  if (idx < 0 || target < 0 || target >= sibs.length) return
  const ordered = [...sibs]
  const tmp = ordered[idx]; ordered[idx] = ordered[target]; ordered[target] = tmp
  await sysApi.reorderMenu({ subsystemId: m.subsystemId ?? m.subsystem_id, ids: ordered.map(s => s.id) })
  await loadStructure()
  await app.loadNav(true)
  message.success('菜单顺序已持久化保存')
}
function menuSortInfo(m: any) {
  const sibs = siblingMenusOf(m)
  return { index: sibs.findIndex(s => s.id === m.id), count: sibs.length }
}
const menuTreeForTable = computed(() => {
  const map = new Map<number, any>()
  const roots: any[] = []
  for (const m of menuNodes.value) map.set(m.id, { ...m, children: [] })
  for (const m of menuNodes.value) {
    const node = map.get(m.id)
    const pid = m.parentId ?? m.parent_id
    if (pid && map.has(pid)) map.get(pid).children.push(node)
    else roots.push(node)
  }
  return roots
})
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">系统治理</h1>
        <div class="page-subtitle">用户账号与踢下线 · RBAC 角色权限矩阵 · 子系统与菜单排序持久化 · 审计筛选与运行日志</div>
      </div>
      <NSpace>
        <NButton secondary quaternary @click="loadAll">刷新全部</NButton>
        <NButton v-if="activeTab === 'users'" type="primary" @click="openNewUser">新建用户</NButton>
        <NButton v-if="activeTab === 'roles'" type="primary" @click="openRoleModal()">新建角色</NButton>
      </NSpace>
    </div>

    <NSpin :show="loading">
      <NCard class="paper-card" :bordered="false">
        <NTabs v-model:value="activeTab" type="line" animated>
          <NTabPane name="users" tab="用户与角色">
            <div style="overflow-x:auto">
              <table class="sys-table">
                <thead><tr><th>用户</th><th>角色</th><th>启用状态</th><th>子系统权限</th><th style="width:320px">操作</th></tr></thead>
                <tbody>
                  <tr v-for="u in users" :key="uidOf(u)">
                    <td><strong>{{ u.username }}</strong><div class="muted-sm">{{ u.displayName || u.display_name }}</div></td>
                    <td>
                      <NSpace :size="4">
                        <NTag v-for="rc in (u.roles || [])" :key="rc" size="tiny" :bordered="false" :type="(rc.code || rc) === 'OWNER' ? 'warning' : 'info'">{{ roleNameOf(String(rc.code || rc)) }}</NTag>
                      </NSpace>
                    </td>
                    <td><NSwitch :value="isUserEnabled(u)" size="small" @update:value="toggleUserEnabled(u)" /></td>
                    <td><NTag size="tiny" :bordered="false" type="info">{{ Array.isArray(u.allowedSubsystemIds) ? u.allowedSubsystemIds.length + ' 个子系统' : '全部' }}</NTag></td>
                    <td>
                      <NSpace :size="4">
                        <NButton size="tiny" secondary @click="openEditUser(u)">编辑角色</NButton>
                        <NButton size="tiny" @click="resetPwd(u)">重置密码</NButton>
                        <NButton size="tiny" type="warning" secondary :disabled="u.username === 'owner'" @click="kickUser(u)">踢下线</NButton>
                      </NSpace>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </NTabPane>

          <!-- 角色权限矩阵 -->
          <NTabPane name="roles" tab="角色权限矩阵">
            <NAlert type="info" :bordered="false" style="margin-bottom:14px">
              权限矩阵按角色维护权限码（permissionCodes），保存后立即清除旧绑定并按新列表写入。内置核心角色（OWNER 等）建议只读核对，新增自定义角色可用于精细岗位分工。
            </NAlert>
            <div style="display:grid; grid-template-columns: repeat(auto-fill, minmax(360px, 1fr)); gap:14px">
              <div v-for="r in roles" :key="r.id" class="role-card">
                <div style="display:flex; justify-content:space-between; align-items:center">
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
                <div style="display:flex; justify-content:space-between; align-items:center; margin-top:10px">
                  <span class="muted-sm">共 {{ (r.permissionCodes || []).length }} 个权限码</span>
                  <NSpace size="small">
                    <NButton size="tiny" type="primary" secondary @click="openRoleModal(r)">编辑权限矩阵</NButton>
                    <NButton size="tiny" type="error" quaternary :disabled="!!r.builtin || r.code === 'OWNER'" @click="deleteRole(r)">删除</NButton>
                  </NSpace>
                </div>
              </div>
            </div>
          </NTabPane>

          <!-- 子系统与菜单 -->
          <NTabPane name="structure" tab="子系统与菜单">
            <div style="display:grid; grid-template-columns: 1fr 1.8fr; gap:20px">
              <div>
                <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
                  <strong>子系统列表（可上移下移排序）</strong>
                  <NButton size="tiny" type="primary" secondary @click="openSub()">新建子系统</NButton>
                </div>
                <div v-for="(s, idx) in subsystems" :key="s.id" class="sub-row" :style="isSubEnabled(s) ? '' : 'opacity:0.72'">
                  <div>
                    <NSpace :size="6" align="center">
                      <strong>{{ s.name }}</strong>
                      <NTag size="tiny" :type="isSubEnabled(s) ? 'success' : 'default'" :bordered="false">{{ isSubEnabled(s) ? '已启用' : '已停用' }}</NTag>
                    </NSpace>
                    <div class="muted-sm">{{ s.code }} · 排序 {{ s.sortOrder || s.sort_order || 0 }}</div>
                  </div>
                  <NSpace :size="8" align="center">
                    <span style="display:inline-flex;align-items:center;gap:4px" :title="'启用后出现在左侧空间切换器；停用后暂时隐藏该空间（数据保留）'">
                      <small class="muted-sm">启用</small>
                      <NSwitch size="small" :value="isSubEnabled(s)" :loading="subTogglingId === s.id" @update:value="(v: boolean) => toggleSubEnabled(s, v)" />
                    </span>
                    <NButton size="tiny" quaternary :disabled="idx === 0" @click="moveSubsystem(idx, -1)">上移</NButton>
                    <NButton size="tiny" quaternary :disabled="idx === subsystems.length - 1" @click="moveSubsystem(idx, 1)">下移</NButton>
                    <NButton size="tiny" quaternary @click="openSub(s)">编辑</NButton>
                  </NSpace>
                </div>
              </div>

              <div>
                <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
                  <strong>菜单节点树（同级可上移下移）</strong>
                  <NButton size="tiny" type="primary" secondary @click="openMenu()">新建菜单节点</NButton>
                </div>
                <div style="max-height:56vh; overflow-y:auto">
                  <div v-for="root in menuTreeForTable" :key="root.id" style="padding:7px 0; border-bottom:1px solid var(--border-soft)">
                    <div style="display:flex; justify-content:space-between; align-items:center; font-size:13px">
                      <span><strong>{{ root.title }}</strong> <span class="muted-sm">{{ root.viewKey || root.view_key || 'GROUP' }} · sort={{ root.sortOrder ?? root.sort_order }}</span></span>
                      <NSpace :size="4">
                        <NButton size="tiny" quaternary :disabled="menuSortInfo(root).index <= 0" @click="moveMenu(root, -1)">上移</NButton>
                        <NButton size="tiny" quaternary :disabled="menuSortInfo(root).index >= menuSortInfo(root).count - 1" @click="moveMenu(root, 1)">下移</NButton>
                        <NButton size="tiny" quaternary @click="openMenu(root)">编辑</NButton>
                        <NButton size="tiny" quaternary type="error" @click="deleteMenu(root)">删除</NButton>
                      </NSpace>
                    </div>
                    <div v-for="ch in root.children || []" :key="ch.id" style="display:flex; justify-content:space-between; align-items:center; font-size:12.5px; padding-left:22px; margin-top:6px">
                      <span class="muted">└ {{ ch.title }} <span class="muted-sm">({{ ch.viewKey || ch.view_key || '' }})</span></span>
                      <NSpace :size="4">
                        <NButton size="tiny" quaternary :disabled="menuSortInfo(ch).index <= 0" @click="moveMenu(ch, -1)">上移</NButton>
                        <NButton size="tiny" quaternary :disabled="menuSortInfo(ch).index >= menuSortInfo(ch).count - 1" @click="moveMenu(ch, 1)">下移</NButton>
                        <NButton size="tiny" quaternary @click="openMenu(ch)">编辑</NButton>
                        <NButton size="tiny" quaternary type="error" @click="deleteMenu(ch)">删除</NButton>
                      </NSpace>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </NTabPane>

          <!-- 审计与运行日志（与 /logs 独立页复用同一组件） -->
          <NTabPane name="logs" tab="审计与运行日志">
            <OpsLogsPanel initial-tab="audit" />
          </NTabPane>
        </NTabs>
      </NCard>
    </NSpin>

    <!-- 用户编辑弹窗 -->
    <NModal v-model:show="showUserModal" preset="card" :title="userForm.uid ? '编辑用户与角色' : '新建用户'" style="width:min(500px,92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="登录账号"><NInput v-model:value="userForm.username" :disabled="!!userForm.uid" placeholder="字母数字下划线" /></NFormItem>
        <NFormItem label="显示昵称"><NInput v-model:value="userForm.displayName" /></NFormItem>
        <NFormItem :label="userForm.uid ? '重置密码（留空不改，至少 6 位）' : '初始密码（至少 6 位）'"><NInput v-model:value="userForm.password" type="password" show-password-on="click" placeholder="不少于 6 位" /></NFormItem>
        <NFormItem label="绑定角色（保存后立即写入用户角色关系表）"><NSelect v-model:value="userForm.roleIds" multiple :options="roleOptions" placeholder="选择角色，可多选" /></NFormItem>
        <NFormItem label="账号启用"><NSwitch v-model:value="userForm.enabled" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showUserModal = false">取消</NButton><NButton type="primary" @click="saveUser">保存</NButton></NSpace></template>
    </NModal>

    <!-- 角色权限编辑弹窗 -->
    <NModal v-model:show="showRoleModal" preset="card" :title="roleForm.id ? `编辑角色权限矩阵 — ${roleForm.name}` : '新建角色与权限矩阵'" style="width:min(760px,94vw)" :bordered="false">
      <NForm label-placement="top">
        <div style="display:grid; grid-template-columns: 1fr 1fr; gap:12px">
          <NFormItem label="角色编码（英文大写）"><NInput v-model:value="roleForm.code" :disabled="!!roleForm.id" placeholder="如 CONTENT_EDITOR" /></NFormItem>
          <NFormItem label="角色显示名称"><NInput v-model:value="roleForm.name" /></NFormItem>
        </div>
        <NFormItem label="角色说明"><NInput v-model:value="roleForm.descr" /></NFormItem>
        <NFormItem :label="`权限勾选（已选 ${roleForm.permissionCodes.length} / ${permissions.length}）`">
          <div style="width:100%">
            <NSpace size="small" style="margin-bottom:8px">
              <NButton size="tiny" secondary @click="roleForm.permissionCodes = permissions.map(p => p.code)">全选</NButton>
              <NButton size="tiny" quaternary @click="roleForm.permissionCodes = []">清空</NButton>
            </NSpace>
            <NCheckboxGroup v-model:value="roleForm.permissionCodes" style="max-height:44vh; overflow-y:auto">
              <div v-for="g in permGroups" :key="g.group" style="margin-bottom:10px; padding:8px 10px; background:var(--paper-bg-soft); border-radius:8px">
                <div class="muted-sm" style="font-weight:600; margin-bottom:6px">{{ g.group }} 域</div>
                <div style="display:grid; grid-template-columns: repeat(auto-fill, minmax(210px, 1fr)); gap:4px">
                  <NCheckbox v-for="p in g.list" :key="p.code" :value="p.code">
                    <span style="font-size:12.5px">{{ p.code }}<span v-if="p.name" class="muted-sm"> · {{ p.name }}</span></span>
                  </NCheckbox>
                </div>
              </div>
            </NCheckboxGroup>
          </div>
        </NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showRoleModal = false">取消</NButton><NButton type="primary" :loading="permSaving" @click="saveRole">保存角色与权限</NButton></NSpace></template>
    </NModal>

    <!-- 子系统弹窗 -->
    <NModal v-model:show="showSubModal" preset="card" :title="subForm.id ? '编辑子系统' : '新建子系统'" style="width:420px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="编码 code"><NInput v-model:value="subForm.code" :disabled="!!subForm.id" placeholder="如 math2" /></NFormItem>
        <NFormItem label="名称"><NInput v-model:value="subForm.name" /></NFormItem>
        <NFormItem label="图标名"><NInput v-model:value="subForm.icon" /></NFormItem>
        <NFormItem label="是否启用">
          <div style="display:flex;flex-direction:column;gap:4px">
            <NSwitch v-model:value="subForm.enabled" />
            <span class="muted-sm">停用后该空间从左侧空间切换器与总览分组中隐藏（菜单与题库数据保留，重新启用即恢复显示）。</span>
          </div>
        </NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showSubModal = false">取消</NButton><NButton type="primary" :loading="subSaving" @click="saveSub">保存</NButton></NSpace></template>
    </NModal>

    <!-- 菜单弹窗 -->
    <NModal v-model:show="showMenuModal" preset="card" :title="menuForm.id ? '编辑菜单节点' : '新建菜单节点'" style="width:500px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="所属子系统"><NSelect v-model:value="menuForm.subsystemId" :options="subsystems.map(s => ({ label: s.name, value: s.id }))" /></NFormItem>
        <NFormItem label="菜单标题"><NInput v-model:value="menuForm.title" /></NFormItem>
        <NFormItem label="viewKey（内置页如 card-modules / logs / bank-admin，或视图 viewKey）"><NInput v-model:value="menuForm.viewKey" placeholder="如 card-modules" /></NFormItem>
        <div style="display:grid; grid-template-columns: 1fr 1fr; gap:12px">
          <NFormItem label="节点类型"><NSelect v-model:value="menuForm.nodeType" :options="[{label:'页面 PAGE',value:'PAGE'},{label:'分组 GROUP',value:'GROUP'}]" /></NFormItem>
          <NFormItem label="排序值 sortOrder"><NInput v-model:value="menuForm.sortOrder" /></NFormItem>
        </div>
        <NFormItem label="在侧边栏隐藏"><NSwitch v-model:value="menuForm.hidden" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showMenuModal = false">取消</NButton><NButton type="primary" @click="saveMenu">保存菜单</NButton></NSpace></template>
    </NModal>
  </div>
</template>

<style scoped>
.sys-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.sys-table th, .sys-table td { border-bottom: 1px solid var(--border-soft); padding: 9px 10px; text-align: left; }
.sys-table th { background: var(--paper-bg-soft); color: var(--brand); font-weight: 600; }
.role-card { padding: 14px 16px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-card); }
.sub-row { display: flex; justify-content: space-between; align-items: center; padding: 9px 0; border-bottom: 1px solid var(--border-soft); font-size: 13px; }
</style>
