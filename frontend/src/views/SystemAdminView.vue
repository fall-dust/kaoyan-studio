<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NTabs, NTabPane, NCard, NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NInputNumber, NSelect, NSwitch, NEmpty, NTree, useMessage } from 'naive-ui'
import { sysApi, opsApi } from '@/api'
import AppIcon from '@/components/AppIcon.vue'
import { useDanger } from '@/composables/useDanger'

const message = useMessage()
const { plainConfirm } = useDanger()
const activeTab = ref('sub')

// 子系统
const subsystems = ref<any[]>([])
const showSubModal = ref(false)
const subForm = ref<any>({})

async function loadSubs() { subsystems.value = await sysApi.subsystems(true) }

function openNewSub() { subForm.value = { name: '', code: '', icon: 'Folder', color: '#224d48', descr: '', enabled: true, sortOrder: 10 }; showSubModal.value = true }
function openEditSub(s: any) { subForm.value = { ...s, sortOrder: s.sortOrder || 0 }; showSubModal.value = true }
async function saveSub() {
  if (!subForm.value.name?.trim() || !subForm.value.code?.trim()) { message.warning('名称与编码不能为空'); return }
  if (subForm.value.id) await sysApi.updateSubsystem(subForm.value.id, subForm.value)
  else await sysApi.createSubsystem(subForm.value)
  message.success('子系统已保存')
  showSubModal.value = false
  await loadSubs()
}
function deleteSub(s: any) {
  plainConfirm('删除子系统空间？', `确定删除「${s.name}」吗？删除前请确认其子系统下菜单和挂载关系已妥善迁移，此操作不走题库回撤批次。`, async () => {
    await sysApi.deleteSubsystem(s.id)
    await loadSubs()
  }, '删除子系统')
}

// 菜单
const flatMenus = ref<any[]>([])
const showMenuModal = ref(false)
const menuForm = ref<any>({})
const selectedSubForMenu = ref<number | null>(null)

async function loadMenus() {
  flatMenus.value = await sysApi.menusFlat()
  if (!selectedSubForMenu.value && subsystems.value.length) selectedSubForMenu.value = subsystems.value[0].id
}

const menuTreeForTable = computed(() => {
  const filtered = flatMenus.value.filter(m => !selectedSubForMenu.value || m.subsystemId === selectedSubForMenu.value)
  const map = new Map<number, any>()
  const roots: any[] = []
  filtered.forEach(m => map.set(m.id, { ...m, children: [] }))
  filtered.forEach(m => {
    const node = map.get(m.id)
    if (m.parentId && map.has(m.parentId)) map.get(m.parentId).children.push(node)
    else roots.push(node)
  })
  const clean = (ns: any[]): any[] => ns.map(n => { const c = { ...n }; if (c.children?.length) c.children = clean(c.children); else delete c.children; return c })
  return clean(roots)
})

function openNewMenu(parent?: any) {
  menuForm.value = { title: '', shortLabel: '', icon: 'Menu', viewKey: '', nodeType: parent ? 'MENU' : 'GROUP', subsystemId: selectedSubForMenu.value, parentId: parent?.id || null, sortOrder: (parent?.children?.length || 0) + 1, hidden: false }
  showMenuModal.value = true
}
function openEditMenu(m: any) {
  menuForm.value = { id: m.id, title: m.title, shortLabel: m.shortLabel || '', icon: m.icon || 'Menu', viewKey: m.viewKey || '', nodeType: m.nodeType || 'MENU', subsystemId: m.subsystemId, parentId: m.parentId, sortOrder: m.sortOrder || 0, hidden: !!m.hidden }
  showMenuModal.value = true
}
async function saveMenu() {
  if (!menuForm.value.title?.trim()) { message.warning('菜单标题不能为空'); return }
  await sysApi.createMenu({ ...menuForm.value, viewKey: menuForm.value.viewKey || null, shortLabel: menuForm.value.shortLabel || null })
  message.success('菜单已保存')
  showMenuModal.value = false
  await loadMenus()
}
function deleteMenu(m: any) {
  plainConfirm('删除菜单节点？', `确定删除菜单「${m.title}」及其子节点吗？`, async () => {
    await sysApi.deleteMenu(m.id)
    await loadMenus()
  }, '删除菜单')
}

// 用户与角色
const users = ref<any[]>([])
const rbacData = ref<any>({ roles: [], permissions: [] })
const showUserModal = ref(false)
const userForm = ref<any>({ username: '', password: '', displayName: '', roleIds: [] })
const showResetPwdModal = ref(false)
const resetPwdVal = ref('')
const resetTargetUid = ref('')

async function loadUsers() {
  users.value = await opsApi.users().catch(() => [])
  rbacData.value = await opsApi.rbac().catch(() => ({ roles: [], permissions: [] }))
}

function openNewUser() {
  userForm.value = { username: '', password: '', displayName: '', roleIds: [], status: 'ACTIVE' }
  showUserModal.value = true
}
function openEditUser(u: any) {
  userForm.value = { username: u.username, displayName: u.displayName || '', status: u.status || 'ACTIVE', roleIds: u.roleIds || (u.roles || []).map((r: any) => r.id) }
  showUserModal.value = true
  editingUserUid.value = u.id || u.uid
}
const editingUserUid = ref<string | null>(null)

async function saveUser() {
  if (editingUserUid.value) {
    await opsApi.updateUser(editingUserUid.value, { displayName: userForm.value.displayName, status: userForm.value.status, roleIds: userForm.value.roleIds })
    message.success('用户资料与角色已更新')
  } else {
    if (!userForm.value.username || !userForm.value.password) { message.warning('请填写用户名和初始密码'); return }
    await opsApi.createUser(userForm.value)
    message.success('新用户已创建')
  }
  showUserModal.value = false
  editingUserUid.value = null
  await loadUsers()
}
function openResetPwd(u: any) {
  resetTargetUid.value = u.id || u.uid
  resetPwdVal.value = ''
  showResetPwdModal.value = true
}
async function doResetPwd() {
  if (resetPwdVal.value.length < 4) { message.warning('新密码长度至少 4 位'); return }
  await opsApi.resetUserPassword(resetTargetUid.value, resetPwdVal.value)
  showResetPwdModal.value = false
  message.success('密码已重置')
}

// 审计
const auditRecords = ref<any[]>([])
const auditTotal = ref(0)
const auditPage = ref(1)
async function loadAudit() {
  const r = await opsApi.audit({ current: auditPage.value, size: 25 })
  auditRecords.value = r?.records || []
  auditTotal.value = r?.total || 0
}

onMounted(async () => {
  await Promise.all([loadSubs(), loadUsers(), loadAudit()])
  await loadMenus()
})
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">系统治理与权限</h1>
        <div class="page-subtitle">子系统容器治理 · 菜单树配置 · 用户与 RBAC 角色 · 审计追踪</div>
      </div>
    </div>

    <NCard class="paper-card" :bordered="false">
      <NTabs v-model:value="activeTab" type="line" animated>
        <NTabPane name="sub" tab="子系统空间">
          <NSpace style="margin-bottom:12px">
            <NButton size="small" type="primary" @click="openNewSub">新建子系统</NButton>
          </NSpace>
          <div class="sub-grid">
            <div v-for="s in subsystems" :key="s.id" class="paper-card" style="padding:14px">
              <div style="display:flex; justify-content:space-between; align-items:center">
                <strong>{{ s.name }}</strong>
                <NTag size="tiny" :bordered="false" type="info">{{ s.code }}</NTag>
              </div>
              <div class="muted-sm" style="margin:8px 0">{{ s.descr || '无描述' }}</div>
              <NSpace size="small">
                <NButton size="tiny" secondary @click="openEditSub(s)">编辑</NButton>
                <NButton size="tiny" quaternary type="error" @click="deleteSub(s)">删除</NButton>
              </NSpace>
            </div>
          </div>
        </NTabPane>

        <NTabPane name="menu" tab="菜单树管理">
          <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:12px; flex-wrap:wrap; gap:8px">
            <NSelect v-model:value="selectedSubForMenu" style="width:240px" placeholder="选择子系统筛选菜单" clearable :options="subsystems.map(s => ({ label: s.name, value: s.id }))" />
            <NButton size="small" type="primary" @click="openNewMenu()">新建顶级菜单</NButton>
          </div>

          <NTree
            :data="menuTreeForTable"
            :key="'mt-' + selectedSubForMenu"
            block-line
            selectable
            :default-expand-all="true"
            :render-label="({ option }: any) => ''"
          />
          <div class="menu-list">
            <div v-for="m in menuTreeForTable" :key="m.id" class="menu-group-box">
              <div class="menu-row">
                <strong>{{ m.title }}</strong>
                <NTag size="tiny" :bordered="false">{{ m.nodeType }}</NTag>
                <span class="muted-sm">{{ m.viewKey || '目录' }}</span>
                <div style="flex:1" />
                <NButton size="tiny" quaternary @click="openNewMenu(m)">+ 子菜单</NButton>
                <NButton size="tiny" quaternary @click="openEditMenu(m)">编辑</NButton>
                <NButton size="tiny" quaternary type="error" @click="deleteMenu(m)">删除</NButton>
              </div>
              <div v-for="c in m.children || []" :key="c.id" class="menu-row sub-row">
                <span>└ {{ c.title }}</span>
                <NTag size="tiny" :bordered="false" type="info">{{ c.nodeType }}</NTag>
                <span class="muted-sm">{{ c.viewKey || '目录' }}</span>
                <div style="flex:1" />
                <NButton size="tiny" quaternary @click="openEditMenu(c)">编辑</NButton>
                <NButton size="tiny" quaternary type="error" @click="deleteMenu(c)">删除</NButton>
              </div>
            </div>
            <NEmpty v-if="!menuTreeForTable.length" description="暂无菜单节点" size="small" />
          </div>
        </NTabPane>

        <NTabPane name="users" tab="用户与角色">
          <NSpace style="margin-bottom:12px">
            <NButton size="small" type="primary" @click="openNewUser">新建用户</NButton>
          </NSpace>
          <table class="sys-table">
            <thead><tr><th>用户名</th><th>显示名</th><th>状态</th><th>角色</th><th style="width:240px">操作</th></tr></thead>
            <tbody>
              <tr v-for="u in users" :key="u.id || u.uid">
                <td>{{ u.username }}</td>
                <td>{{ u.displayName }}</td>
                <td><NTag size="tiny" :type="u.status === 'ACTIVE' ? 'success' : 'warning'" :bordered="false">{{ u.status }}</NTag></td>
                <td><span class="muted-sm">{{ (u.roles || []).map((r: any) => r.name || r.code || r).join(', ') || '—' }}</span></td>
                <td>
                  <NButton size="tiny" quaternary @click="openEditUser(u)">编辑角色/资料</NButton>
                  <NButton size="tiny" quaternary type="warning" @click="openResetPwd(u)">重置密码</NButton>
                  <NButton size="tiny" quaternary @click="opsApi.unlockUser(u.id || u.uid).then(() => message.success('已解锁'))">解锁</NButton>
                </td>
              </tr>
            </tbody>
          </table>
          <div style="margin-top:18px">
            <strong style="font-size:13px">系统角色（{{ rbacData.roles?.length || 0 }} 个）</strong>
            <div style="display:flex; gap:8px; flex-wrap:wrap; margin-top:8px">
              <NTag v-for="r in rbacData.roles || []" :key="r.id" size="small" :bordered="false">{{ r.name || r.code }}（{{ r.code }}）</NTag>
            </div>
          </div>
        </NTabPane>

        <NTabPane name="audit" tab="审计日志">
          <div style="display:flex; justify-content:space-between; margin-bottom:10px">
            <span class="muted-sm">共 {{ auditTotal }} 条审计记录（第 {{ auditPage }} 页）</span>
            <NSpace size="small">
              <NButton size="tiny" :disabled="auditPage <= 1" @click="auditPage--; loadAudit()">上一页</NButton>
              <NButton size="tiny" :disabled="auditRecords.length < 25" @click="auditPage++; loadAudit()">下一页</NButton>
            </NSpace>
          </div>
          <div style="max-height:60vh; overflow-y:auto">
            <div v-for="a in auditRecords" :key="a.id" style="padding:8px 10px; border-bottom:1px solid var(--border-soft); font-size:12px; display:flex; justify-content:space-between; gap:10px">
              <div>
                <NTag size="tiny" :bordered="false" type="info">{{ a.action }}</NTag>
                <span class="muted-sm" style="margin-left:8px">{{ a.targetType }} / {{ a.targetId }}</span>
              </div>
              <span class="muted-sm">{{ a.createdAt || a.created_at }}</span>
            </div>
          </div>
        </NTabPane>
      </NTabs>
    </NCard>

    <NModal v-model:show="showSubModal" preset="card" :title="subForm.id ? '编辑子系统' : '新建子系统'" style="width:480px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="子系统名称"><NInput v-model:value="subForm.name" /></NFormItem>
        <NFormItem label="唯一编码 code"><NInput v-model:value="subForm.code" :disabled="!!subForm.id" placeholder="如 ops / ai-lab" /></NFormItem>
        <NFormItem label="图标"><NInput v-model:value="subForm.icon" /></NFormItem>
        <NFormItem label="排序号"><NInputNumber v-model:value="subForm.sortOrder" style="width:100%" /></NFormItem>
        <NFormItem label="描述"><NInput v-model:value="subForm.descr" type="textarea" rows="2" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showSubModal = false">取消</NButton><NButton type="primary" @click="saveSub">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showMenuModal" preset="card" :title="menuForm.id ? '编辑菜单节点' : '新建菜单节点'" style="width:500px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="菜单标题"><NInput v-model:value="menuForm.title" /></NFormItem>
        <NFormItem label="节点类型"><NSelect v-model:value="menuForm.nodeType" :options="[{label:'目录分组（GROUP）',value:'GROUP'},{label:'功能/视图项（MENU）',value:'MENU'}]" /></NFormItem>
        <NFormItem label="viewKey（映射题库/视图/内置页）"><NInput v-model:value="menuForm.viewKey" placeholder="如 bank-admin 或 view-xxx" /></NFormItem>
        <NFormItem label="图标名称"><NInput v-model:value="menuForm.icon" /></NFormItem>
        <NFormItem label="排序号"><NInputNumber v-model:value="menuForm.sortOrder" style="width:100%" /></NFormItem>
        <NFormItem label="是否隐藏"><NSwitch v-model:value="menuForm.hidden" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showMenuModal = false">取消</NButton><NButton type="primary" @click="saveMenu">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showUserModal" preset="card" :title="editingUserUid ? '编辑用户' : '新建用户'" style="width:460px" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="用户名"><NInput v-model:value="userForm.username" :disabled="!!editingUserUid" /></NFormItem>
        <NFormItem v-if="!editingUserUid" label="初始密码"><NInput v-model:value="userForm.password" type="password" show-password-on="click" /></NFormItem>
        <NFormItem label="显示名称"><NInput v-model:value="userForm.displayName" /></NFormItem>
        <NFormItem label="分配角色"><NSelect v-model:value="userForm.roleIds" multiple :options="(rbacData.roles || []).map((r: any) => ({ label: r.name || r.code, value: r.id }))" /></NFormItem>
      </NForm>
      <template #footer><NSpace justify="end"><NButton @click="showUserModal = false">取消</NButton><NButton type="primary" @click="saveUser">保存</NButton></NSpace></template>
    </NModal>

    <NModal v-model:show="showResetPwdModal" preset="card" title="重置用户密码" style="width:380px" :bordered="false">
      <NInput v-model:value="resetPwdVal" type="password" show-password-on="click" placeholder="输入新密码（至少 4 位）" />
      <template #footer><NSpace justify="end"><NButton @click="showResetPwdModal = false">取消</NButton><NButton type="primary" @click="doResetPwd">重置密码</NButton></NSpace></template>
    </NModal>
  </div>
</template>

<style scoped>
.sub-grid { display:grid; grid-template-columns:repeat(auto-fill, minmax(260px, 1fr)); gap:12px; }
.sys-table { width:100%; border-collapse:collapse; font-size:13px; }
.sys-table th, .sys-table td { border:1px solid var(--border-soft); padding:8px 10px; text-align:left; }
.sys-table th { background:var(--paper-bg-soft); color:var(--brand); }
.menu-list { display:flex; flex-direction:column; gap:10px; margin-top:10px; }
.menu-group-box { border:1px solid var(--border-soft); border-radius:8px; overflow:hidden; }
.menu-row { display:flex; align-items:center; gap:10px; padding:8px 12px; font-size:13px; }
.sub-row { background:var(--paper-bg-soft); border-top:1px solid var(--border-soft); font-size:12.5px; }
</style>
