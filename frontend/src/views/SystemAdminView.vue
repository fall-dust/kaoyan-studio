<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NTabs, NTabPane, NCard, NButton, NSpace, NTag, NModal, NForm, NFormItem, NInput, NInputNumber, NSelect, NSwitch, NSpin, NCheckbox, NCheckboxGroup, NAlert, NEmpty, NDrawer, NDrawerContent, NDropdown, NTooltip, useMessage } from 'naive-ui'
import { opsApi, sysApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import { useAppStore } from '@/stores/app'
import { useDanger } from '@/composables/useDanger'
import { passwordPolicyError, PASSWORD_POLICY_PLACEHOLDER } from '@/utils/passwordPolicy'
import { SUPER_ADMIN_ONLY_PERMISSIONS, groupPermissions, permissionLabel } from '@/utils/permissionCatalog'
import PermissionCapability from '@/components/PermissionCapability.vue'
import PermissionGuideDrawer from '@/components/PermissionGuideDrawer.vue'
import { auditActionLabel } from '@/constants/auditActions'
import OpsLogsPanel from '@/components/OpsLogsPanel.vue'
import DragSortList from '@/components/DragSortList.vue'
import AppIcon from '@/components/AppIcon.vue'
import UserAvatar from '@/components/UserAvatar.vue'
import IconPicker from '@/components/IconPicker.vue'

const router = useRouter()
const route = useRoute()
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
const logsRefreshKey = ref(0)

const visibleRoles = computed(() => roles.value.filter(r => r.code !== 'GATE'))

async function loadUsers() {
  if (!canViewUsersTab.value) return
  users.value = (await opsApi.users()) || []
  void loadCancelSetting()
  if (detailUser.value) {
    const fresh = users.value.find(x => String(uidOf(x)) === String(uidOf(detailUser.value)))
    if (fresh) detailUser.value = fresh
  }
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
    // 平铺列表用于统计节点数；树形接口只返回根节点，口径不同，不做兜底混用
    sysApi.menusFlat().catch(() => []),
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
function refreshCurrent() {
  // 审计与运行日志由独立面板自己拉取，用 key 递增触发它重新挂载刷新
  if (activeTab.value === 'logs') logsRefreshKey.value++
  else ensureTabLoaded(activeTab.value, true)
}
/** 支持 ?tab=logs 之类的深链（旧的 /logs 页面已重定向到这里）。 */
function applyRouteTab() {
  const want = String(route.query.tab || '')
  if (!want || !visibleTabs.value.some(t => t.name === want)) return false
  activeTab.value = want
  return true
}
watch(activeTab, key => ensureTabLoaded(String(key)))
watch(() => route.query.tab, () => { if (applyRouteTab()) ensureTabLoaded(activeTab.value) })
onMounted(() => {
  if (applyRouteTab()) { ensureTabLoaded(activeTab.value); return }
  activeTab.value = visibleTabs.value[0]?.name || ''
  if (activeTab.value) ensureTabLoaded(activeTab.value)
})

// ================= 用户治理 =================
const showUserModal = ref(false)
const userSaving = ref(false)
const userForm = ref<any>({ uid: null, username: '', displayName: '', email: '', password: '', enabled: true, mustChange: true, roleIds: [] as number[], protectedOwner: false })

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
    uid: null, username: '', displayName: '', email: '', password: '', enabled: true, mustChange: true,
    roleIds: learnerId ? [learnerId] : [], protectedOwner: false,
  }
  showUserModal.value = true
}
function openEditUser(u: any) {
  userForm.value = {
    uid: uidOf(u), username: u.username, displayName: u.displayName || u.display_name || u.username,
    email: u.email || '', password: '', enabled: isUserEnabled(u), mustChange: !!u.mustChange,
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
        body.email = userForm.value.email?.trim() || null
        if (!userForm.value.protectedOwner) body.status = userForm.value.enabled ? 'ACTIVE' : 'DISABLED'
        if (!userForm.value.protectedOwner && !(userForm.value.uid && userForm.value.uid === auth.user?.uid)) body.mustChange = !!userForm.value.mustChange
      }
      if (canManageRoles.value && !userForm.value.protectedOwner) body.roleIds = userForm.value.roleIds
      await opsApi.updateUser(userForm.value.uid, body)
      message.success('用户信息已更新')
    } else {
      const payload: any = {
        username: userForm.value.username.trim(),
        displayName: userForm.value.displayName || userForm.value.username.trim(),
        password: userForm.value.password,
        mustChange: !!userForm.value.mustChange,
      }
      if (userForm.value.email?.trim()) payload.email = userForm.value.email.trim()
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
  try {
    await opsApi.updateUser(uidOf(u), { status: next ? 'ACTIVE' : 'DISABLED' })
    u.status = next ? 'ACTIVE' : 'DISABLED'
    message.success(next ? `已启用账号 ${u.username}` : `已停用账号 ${u.username}，其在线会话已失效`)
    if (detailUser.value && uidOf(detailUser.value) === uidOf(u)) detailUser.value = { ...detailUser.value, status: u.status }
  } catch { /* 失败提示由请求层统一给出，保持开关停在原状态 */ }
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
    setTimeout(() => loadUsers(), 600)
  }, '强制下线')
}

// ---------------- 账号注销：冷静期配置 + 管理员立即注销 ----------------
const cancelSetting = ref({ coolingDays: 3, maxCoolingDays: 365 })
const cancelSettingDays = ref<number | null>(3)
const cancelSettingSaving = ref(false)

async function loadCancelSetting() {
  if (!canManageUsers.value) return
  try {
    const r: any = await opsApi.accountCancelSetting()
    cancelSetting.value = {
      coolingDays: Number(r?.coolingDays ?? 3),
      maxCoolingDays: Number(r?.maxCoolingDays ?? 365),
    }
    cancelSettingDays.value = cancelSetting.value.coolingDays
  } catch {}
}

async function saveCancelSetting() {
  const d = Number(cancelSettingDays.value)
  if (cancelSettingDays.value === null || !Number.isInteger(d) || d < 0) {
    message.warning('冷静期天数需为 0 或正整数（0 表示申请后立即注销）')
    return
  }
  cancelSettingSaving.value = true
  try {
    const r: any = await opsApi.updateAccountCancelSetting(d)
    cancelSetting.value = {
      coolingDays: Number(r?.coolingDays ?? d),
      maxCoolingDays: Number(r?.maxCoolingDays ?? 365),
    }
    cancelSettingDays.value = cancelSetting.value.coolingDays
    message.success(cancelSetting.value.coolingDays === 0
      ? '已保存：此后提交的注销申请将立即生效'
      : `已保存：注销冷静期为 ${cancelSetting.value.coolingDays} 天`)
  } finally { cancelSettingSaving.value = false }
}

function isCancelPending(u: any) { return !!u?.cancelEffectiveAt }

function cancelPendingText(u: any) {
  if (!u?.cancelEffectiveAt) return ''
  const left = new Date(String(u.cancelEffectiveAt)).getTime() - Date.now()
  if (!Number.isFinite(left)) return '注销中'
  if (left <= 0) return '已到期，待清理'
  const days = Math.floor(left / 86400000)
  const hours = Math.floor((left % 86400000) / 3600000)
  return days > 0 ? `剩 ${days} 天 ${hours} 小时` : `剩 ${Math.max(1, Math.floor(left / 60000))} 分钟`
}

function purgeUser(u: any) {
  if (!canManageUsers.value || isProtectedOwner(u)) return
  plainConfirm('立即注销该用户？',
    `将立刻彻底清除账号「${u.username}」的全部私有数据（私有题、自建题库、视图标签、笔记收藏、错题与答题记录、学习流水、导出报告、AI 会话与密钥、个人空间等），其已发布的共享包会被撤回并归档。此操作不可恢复！`,
    async () => {
      await opsApi.purgeUser(uidOf(u))
      message.success(`账号 ${u.username} 已注销，相关数据已清除`)
      showUserDetail.value = false
      await loadUsers()
    }, '立即注销')
}

// ---------------- 用户列表画像、筛选与详情抽屉 ----------------
const userKw = ref('')
const userStatusFilter = ref('all')
const userRoleFilter = ref<string | null>(null)
const userStatusOptions = [
  { label: '全部状态', value: 'all' },
  { label: '启用中', value: 'active' },
  { label: '已停用', value: 'disabled' },
  { label: '当前在线', value: 'online' },
  { label: '登录锁定', value: 'locked' },
  { label: '待强制改密', value: 'mustChange' },
  { label: '注销冷静期', value: 'cancel' },
]
const userRoleFilterOptions = computed(() => roles.value.filter(r => r.code !== 'GATE').map(r => ({ label: `${r.name}（${r.code}）`, value: r.code })))

function isUserOnline(u: any) { return Number(u?.onlineCount || 0) > 0 }
function fmtDuration(sec: any) {
  const s = Math.max(0, Number(sec || 0))
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  if (h > 0) return `${h} 小时 ${m} 分`
  return m > 0 ? `${m} 分 ${Math.floor(s % 60)} 秒` : `${Math.floor(s)} 秒`
}
function statOf(u: any) { return u?.stats || {} }

const filteredUsers = computed(() => {
  const kw = userKw.value.trim().toLowerCase()
  return users.value.filter(u => {
    if (kw) {
      const hay = `${u.username || ''} ${u.displayName || ''} ${u.email || ''}`.toLowerCase()
      if (!hay.includes(kw)) return false
    }
    if (userRoleFilter.value && !(u.roles || []).includes(userRoleFilter.value)) return false
    switch (userStatusFilter.value) {
      case 'active': return isUserEnabled(u)
      case 'disabled': return !isUserEnabled(u)
      case 'online': return isUserOnline(u)
      case 'locked': return isLocked(u)
      case 'mustChange': return !!u.mustChange
      case 'cancel': return isCancelPending(u)
      default: return true
    }
  })
})
const userListSummary = computed(() => {
  const all = users.value
  return {
    total: all.length,
    active: all.filter(isUserEnabled).length,
    online: all.filter(isUserOnline).length,
    disabled: all.filter(u => !isUserEnabled(u)).length,
    locked: all.filter(isLocked).length,
  }
})

function userMoreMenu(u: any) {
  const owner = isProtectedOwner(u)
  const opts: any[] = []
  if (canManageUsers.value) opts.push({ label: '重置密码', key: 'reset', disabled: owner })
  if (isLocked(u) && canManageUsers.value) opts.push({ label: '解除登录锁定', key: 'unlock' })
  if (canManageUsers.value) opts.push({ label: '踢下线（强制退出）', key: 'kick', disabled: owner })
  if (canManageUsers.value) opts.push({ label: '立即注销（清除全部数据）', key: 'purge', disabled: owner })
  return opts
}
function onUserMoreSelect(u: any, key: string) {
  if (key === 'reset') resetPwd(u)
  else if (key === 'unlock') unlockUser(u)
  else if (key === 'kick') kickUser(u)
  else if (key === 'purge') purgeUser(u)
}

const showUserDetail = ref(false)
const detailUser = ref<any | null>(null)
const showAllPermCodes = ref(false)
const mustChangeToggling = ref(false)
const canViewAudit = computed(() => auth.hasPerm('audit:read') || isSystemAdmin.value)
const userAuditLoading = ref(false)
const userAudits = ref<any[]>([])

async function loadUserAudits(u: any) {
  if (!canViewAudit.value) return
  userAuditLoading.value = true
  try {
    const r: any = await opsApi.audit({ current: 1, size: 10, userId: uidOf(u) })
    userAudits.value = r?.records || []
  } catch { userAudits.value = [] } finally { userAuditLoading.value = false }
}
function openUserDetail(u: any) {
  detailUser.value = u
  showAllPermCodes.value = false
  showUserDetail.value = true
  userAudits.value = []
  loadUserAudits(u)
}

async function toggleMustChangeDetail(v: boolean) {
  const u = detailUser.value
  if (!u || mustChangeToggling.value) return
  mustChangeToggling.value = true
  try {
    await opsApi.updateUser(uidOf(u), { mustChange: v })
    u.mustChange = v
    message.success(v ? `已开启强制改密：${u.username} 的在线会话已失效，下次登录须先修改密码` : `已关闭强制改密：${u.username} 下次登录不再强制改密`)
    loadUserAudits(u)
  } catch {} finally { mustChangeToggling.value = false }
}

function detailRolePerms(rid: number) {
  const r = roles.value.find(x => Number(x.id) === Number(rid))
  return r?.permissionCodes?.length || 0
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

const permGroups = computed(() => groupPermissions(permissions.value))

// 权限说明总览抽屉：复用 /api/rbac 已下发的权限字典与角色矩阵，不额外请求
const showPermGuide = ref(false)
const permMap = computed(() => new Map(permissions.value.map(p => [p.code, p])))
function permOf(code: string) { return permMap.value.get(code) }
function permLabelOf(code: string) { return permissionLabel(permMap.value.get(code) || code) }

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
        <NButton v-if="activeTab === 'roles' && canManageRoles" secondary @click="showPermGuide = true">
          <template #icon><AppIcon name="Info" :size="15" /></template>权限说明总览
        </NButton>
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
            <div class="user-overview-bar">
              <span>共 <b>{{ userListSummary.total }}</b> 个账号</span>
              <span>启用 <b>{{ userListSummary.active }}</b></span>
              <span class="u-sum-online">在线 <b>{{ userListSummary.online }}</b></span>
              <span>停用 <b>{{ userListSummary.disabled }}</b></span>
              <span :class="{ 'u-sum-warn': userListSummary.locked > 0 }">锁定 <b>{{ userListSummary.locked }}</b></span>
            </div>
            <div class="user-toolbar">
              <NInput v-model:value="userKw" size="small" clearable placeholder="搜索账号 / 昵称 / 邮箱" style="width:230px" />
              <NSelect v-model:value="userStatusFilter" size="small" :options="userStatusOptions" style="width:140px" />
              <NSelect v-model:value="userRoleFilter" size="small" clearable placeholder="按角色筛选" :options="userRoleFilterOptions" style="width:200px" />
              <span class="muted-sm" style="margin-left:auto">显示 {{ filteredUsers.length }} / {{ users.length }} 个账号 · 点击「详情」查看完整画像</span>
            </div>
            <div v-if="canManageUsers" class="cancel-setting-bar">
              <AppIcon name="AlertTriangle" :size="15" />
              <span class="cancel-setting-label">注销冷静期</span>
              <NInputNumber v-model:value="cancelSettingDays" size="small" :min="0" :max="cancelSetting.maxCoolingDays" :precision="0" style="width:110px">
                <template #suffix>天</template>
              </NInputNumber>
              <NButton size="small" secondary type="primary" :loading="cancelSettingSaving" @click="saveCancelSetting">保存</NButton>
              <span class="muted-sm">
                当前生效 {{ cancelSetting.coolingDays }} 天（0 = 申请后立即注销；管理员可随时在「更多」中立即注销任意账号）
              </span>
            </div>
            <div style="overflow-x:auto">
              <table class="sys-table user-table">
                <thead><tr><th style="min-width:210px">用户</th><th style="min-width:160px">角色与权限</th><th style="min-width:155px">账号状态</th><th style="min-width:195px">学习与内容数据</th><th style="min-width:165px">最近活跃</th><th style="width:220px">操作</th></tr></thead>
                <tbody>
                  <tr v-for="u in filteredUsers" :key="uidOf(u)" :class="{ 'u-row-disabled': !isUserEnabled(u) }">
                    <td>
                      <div style="display:flex; align-items:center; gap:10px">
                        <UserAvatar :src="u.avatarUrl" :name="u.displayName || u.username" :size="38" />
                        <div style="min-width:0">
                          <div style="display:flex; align-items:center; gap:5px; flex-wrap:wrap">
                            <strong>{{ u.displayName || u.display_name || u.username }}</strong>
                            <NTag v-if="isProtectedOwner(u)" size="tiny" type="warning" :bordered="false">超管保护</NTag>
                          </div>
                          <div class="muted-sm">@{{ u.username }}</div>
                          <div v-if="u.email" class="muted-sm u-email-line">{{ u.email }}</div>
                        </div>
                      </div>
                    </td>
                    <td>
                      <NSpace :size="4" style="margin-bottom:4px">
                        <NTag v-for="rc in (u.roles || [])" :key="rc" size="tiny" :bordered="false" :type="String(rc) === 'OWNER' ? 'warning' : 'info'">{{ roleNameOf(String(rc)) }}</NTag>
                        <span v-if="!(u.roles || []).length" class="muted-sm">无角色</span>
                      </NSpace>
                      <div class="muted-sm" :title="(u.permCodes || []).join(', ')">合并业务权限 {{ u.permCount ?? '—' }} 项</div>
                    </td>
                    <td>
                      <div style="display:flex; align-items:center; gap:6px; margin-bottom:5px">
                        <NSwitch :value="isUserEnabled(u)" size="small" :disabled="!canManageUsers || isProtectedOwner(u)" @update:value="toggleUserEnabled(u)" />
                        <span class="muted-sm">{{ isUserEnabled(u) ? '启用中' : '已停用' }}</span>
                      </div>
                      <NSpace :size="4">
                        <NTag v-if="isUserOnline(u)" size="tiny" type="success" :bordered="false">在线{{ u.onlineCount > 1 ? '×' + u.onlineCount : '' }}</NTag>
                        <NTag v-if="isLocked(u)" size="tiny" type="error" :bordered="false">登录锁定</NTag>
                        <NTag v-if="u.mustChange" size="tiny" type="warning" :bordered="false">待改密</NTag>
                        <NTooltip v-if="isCancelPending(u)">
                          <template #trigger>
                            <NTag size="tiny" type="error" :bordered="false">注销中</NTag>
                          </template>
                          本人已申请注销，到期后自动清除数据 · {{ cancelPendingText(u) }}
                        </NTooltip>
                        <span v-if="!isUserOnline(u) && !isLocked(u) && !u.mustChange && !isCancelPending(u)" class="muted-sm">正常</span>
                      </NSpace>
                    </td>
                    <td :title="`AI 会话 ${statOf(u).aiChatCount || 0} 次 · 自建题库 ${statOf(u).customBankCount || 0} 个 · 累计学习 ${fmtDuration(statOf(u).studySeconds)}`">
                      <div class="u-study-primary">学习 {{ fmtDuration(statOf(u).studySeconds) }}</div>
                      <div class="muted-sm">批次 {{ statOf(u).sessionCount || 0 }} · 私有题 {{ statOf(u).questionCount || 0 }}</div>
                      <div class="muted-sm">笔记 {{ statOf(u).noteCount || 0 }} · 自建库 {{ statOf(u).customBankCount || 0 }}</div>
                    </td>
                    <td>
                      <div style="font-size:12.5px">{{ fmtTime(u.lastActiveAt || u.lastLoginAt) }}</div>
                      <div class="muted-sm">登录 {{ fmtTime(u.lastLoginAt) }}</div>
                      <div class="muted-sm">注册 {{ fmtTime(u.createdAt) }}</div>
                    </td>
                    <td>
                      <NSpace :size="4" :wrap="false">
                        <NButton size="tiny" type="primary" secondary @click="openUserDetail(u)">详情</NButton>
                        <NButton size="tiny" @click="openEditUser(u)">编辑</NButton>
                        <NDropdown v-if="userMoreMenu(u).length" trigger="click" placement="bottom-end" :options="userMoreMenu(u)" @select="(k: string) => onUserMoreSelect(u, k)">
                          <NButton size="tiny" quaternary>更多 <AppIcon name="ChevronDown" :size="12" /></NButton>
                        </NDropdown>
                      </NSpace>
                    </td>
                  </tr>
                </tbody>
              </table>
              <NEmpty v-if="!filteredUsers.length && !loading" description="没有符合当前筛选条件的用户" style="padding:28px 0" />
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
                <div class="role-perm-tags">
                  <NTooltip v-for="pc in (r.permissionCodes || []).slice(0, 10)" :key="pc" trigger="hover" placement="top">
                    <template #trigger>
                      <NTag size="tiny" type="info" :bordered="false" class="role-perm-tag">{{ permLabelOf(pc) }}</NTag>
                    </template>
                    <div style="max-width:300px">
                      <b>{{ permLabelOf(pc) }}</b>
                      <span style="opacity:.75">（{{ pc }}）</span>
                      <div v-if="permOf(pc)?.descr" style="margin-top:3px;line-height:1.5">{{ permOf(pc).descr }}</div>
                    </div>
                  </NTooltip>
                  <NTooltip v-if="(r.permissionCodes || []).length > 10" trigger="hover" placement="top">
                    <template #trigger>
                      <NTag size="tiny" :bordered="false">+{{ r.permissionCodes.length - 10 }} 项</NTag>
                    </template>
                    <div style="max-width:300px">
                      <div v-for="pc in (r.permissionCodes || []).slice(10)" :key="pc" style="line-height:1.7">
                        {{ permLabelOf(pc) }}<span style="opacity:.7">（{{ pc }}）</span>
                      </div>
                    </div>
                  </NTooltip>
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
            <OpsLogsPanel v-if="activeTab === 'logs'" :key="logsRefreshKey" initial-tab="audit" />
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
        <NFormItem v-if="canManageUsers" label="邮箱（选填）">
          <NInput v-model:value="userForm.email" clearable placeholder="user@example.com" :input-props="{ autocomplete: 'off' }" />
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
        <NFormItem
          v-if="canManageUsers"
          :label="userForm.uid ? '强制下次改密' : '首次登录强制改密'"
          :feedback="userForm.protectedOwner ? '所有者账号受保护，不可设置强制改密' : (userForm.uid && userForm.uid === auth.user?.uid ? '不能对当前登录的本人账号开启强制改密' : '变更该标记会使目标账号在线会话失效，重新登录后生效')"
        >
          <NSwitch v-model:value="userForm.mustChange" :disabled="userForm.protectedOwner || (!!userForm.uid && userForm.uid === auth.user?.uid)" />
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
                  <div v-for="p in g.list" :key="p.code" class="perm-item-row">
                    <NCheckbox
                      :value="p.code"
                      :disabled="roleModalReadonly || (!canEditFormSuperCodes && SUPER_ADMIN_ONLY_PERMISSIONS.has(p.code))"
                    >
                      <div class="perm-item-body">
                        <div class="perm-item-title">
                          {{ permissionLabel(p) }}
                          <span class="perm-code">{{ p.code }}</span>
                          <NTag v-if="SUPER_ADMIN_ONLY_PERMISSIONS.has(p.code)" size="tiny" type="warning" :bordered="false">超管</NTag>
                        </div>
                        <div class="perm-descr">{{ p.descr }}</div>
                      </div>
                    </NCheckbox>
                    <PermissionCapability :perm="p" mode="popover" />
                  </div>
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

    <!-- 用户详情与画像抽屉 -->
    <NDrawer :show="showUserDetail" :width="660" placement="right" @update:show="showUserDetail = $event">
      <NDrawerContent v-if="detailUser" :title="`用户详情 — ${detailUser.displayName || detailUser.username}`" closable body-content-style="padding:18px 20px">
        <div class="ud-hero paper-card">
          <UserAvatar :src="detailUser.avatarUrl" :name="detailUser.displayName || detailUser.username" :size="56" />
          <div style="flex:1; min-width:0">
            <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap">
              <strong style="font-size:18px">{{ detailUser.displayName || detailUser.username }}</strong>
              <NTag v-if="isProtectedOwner(detailUser)" size="tiny" type="warning" :bordered="false">超管保护</NTag>
              <NTag size="tiny" :type="isUserEnabled(detailUser) ? 'success' : 'default'" :bordered="false">{{ isUserEnabled(detailUser) ? '启用中' : '已停用' }}</NTag>
              <NTag v-if="isUserOnline(detailUser)" size="tiny" type="success" :bordered="false">在线会话 {{ detailUser.onlineCount }}</NTag>
              <NTag v-if="isLocked(detailUser)" size="tiny" type="error" :bordered="false">登录锁定</NTag>
              <NTag v-if="detailUser.mustChange" size="tiny" type="warning" :bordered="false">待改密</NTag>
              <NTooltip v-if="isCancelPending(detailUser)">
                <template #trigger>
                  <NTag size="tiny" type="error" :bordered="false">注销中</NTag>
                </template>
                本人已申请注销，到期后自动清除数据 · {{ cancelPendingText(detailUser) }}
              </NTooltip>
            </div>
            <div class="muted-sm" style="margin-top:4px">@{{ detailUser.username }}<template v-if="detailUser.email"> · {{ detailUser.email }}</template></div>
            <NSpace :size="4" style="margin-top:6px">
              <NTag v-for="rc in (detailUser.roles || [])" :key="rc" size="small" :bordered="false" :type="String(rc) === 'OWNER' ? 'warning' : 'info'">{{ roleNameOf(String(rc)) }}</NTag>
            </NSpace>
          </div>
        </div>

        <NSpace wrap style="margin:12px 0 18px" size="small">
          <NButton size="small" secondary @click="openEditUser(detailUser)">编辑资料与角色</NButton>
          <NButton v-if="canManageUsers" size="small" :disabled="isProtectedOwner(detailUser)" @click="resetPwd(detailUser)">重置密码</NButton>
          <NButton v-if="isLocked(detailUser) && canManageUsers" size="small" type="info" secondary @click="unlockUser(detailUser)">解除锁定</NButton>
          <NButton v-if="canManageUsers" size="small" type="warning" secondary :disabled="isProtectedOwner(detailUser) || !isUserOnline(detailUser)" @click="kickUser(detailUser)">踢下线</NButton>
          <NButton v-if="canManageUsers" size="small" type="error" :disabled="isProtectedOwner(detailUser)" @click="purgeUser(detailUser)">立即注销</NButton>
        </NSpace>

        <div class="ud-sec-title">学习与内容画像</div>
        <div class="ud-stat-grid">
          <div class="ud-stat" title="来自学习时长日志累计"><b>{{ fmtDuration(statOf(detailUser).studySeconds) }}</b><span>累计学习时长</span></div>
          <div class="ud-stat" title="首刷与研习批次数合计"><b>{{ statOf(detailUser).sessionCount || 0 }}</b><span>研习批次</span></div>
          <div class="ud-stat" title="归属该用户的个人私有题目"><b>{{ statOf(detailUser).questionCount || 0 }}</b><span>个人私有题</span></div>
          <div class="ud-stat" title="不含系统自动初始化的错题本"><b>{{ statOf(detailUser).customBankCount || 0 }}</b><span>自建题库</span></div>
          <div class="ud-stat"><b>{{ statOf(detailUser).noteCount || 0 }}</b><span>个人笔记</span></div>
          <div class="ud-stat"><b>{{ statOf(detailUser).aiChatCount || 0 }}</b><span>AI 会话</span></div>
        </div>

        <div class="ud-sec-title">备考目标档案</div>
        <div v-if="detailUser.profile" class="ud-profile-box">
          <div><span class="muted-sm">目标院校</span><b>{{ detailUser.profile.targetSchool || '—' }}</b></div>
          <div><span class="muted-sm">目标专业</span><b>{{ detailUser.profile.targetMajor || '—' }}</b></div>
          <div><span class="muted-sm">考试科目</span><b>{{ detailUser.profile.examName || '—' }}</b></div>
          <div><span class="muted-sm">考试日期</span><b>{{ fmtTime(detailUser.profile.examDate).slice(0, 10) }}</b></div>
          <div><span class="muted-sm">每日目标</span><b><template v-if="detailUser.profile.dailyGoalHours">{{ detailUser.profile.dailyGoalHours }} 小时</template><template v-if="detailUser.profile.dailyGoalQs"> · {{ detailUser.profile.dailyGoalQs }} 题</template><template v-if="!detailUser.profile.dailyGoalHours && !detailUser.profile.dailyGoalQs">—</template></b></div>
        </div>
        <div v-else class="muted-sm" style="padding:4px 0 6px">该用户暂未填写备考目标档案</div>

        <div class="ud-sec-title">账号资料与活跃时间</div>
        <div class="ud-kv-grid">
          <div><span class="muted-sm">用户 UID</span><code class="ud-mono">{{ uidOf(detailUser) }}</code></div>
          <div><span class="muted-sm">登录账号</span><b>{{ detailUser.username }}</b></div>
          <div><span class="muted-sm">注册时间</span><b>{{ fmtTime(detailUser.createdAt) }}</b></div>
          <div><span class="muted-sm">最近登录</span><b>{{ fmtTime(detailUser.lastLoginAt) }}</b></div>
          <div><span class="muted-sm">最近活跃（含在线请求与学习记录）</span><b>{{ fmtTime(detailUser.lastActiveAt) }}</b></div>
          <div><span class="muted-sm">资料最后更新</span><b>{{ fmtTime(detailUser.updatedAt) }}</b></div>
          <template v-if="isCancelPending(detailUser)">
            <div><span class="muted-sm">注销申请时间</span><b>{{ fmtTime(detailUser.cancelRequestedAt) }}</b></div>
            <div><span class="muted-sm">预计彻底注销时间</span><b>{{ fmtTime(detailUser.cancelEffectiveAt) }}</b></div>
          </template>
        </div>

        <template v-if="canManageUsers">
          <div class="ud-sec-title">账号安全治理</div>
          <div class="ud-sec-box">
            <div class="ud-gov-row">
              <div><b>强制下次改密</b><div class="muted-sm">开启后该用户在线会话立即失效，重新登录必须先修改密码（所有者与本人受保护）</div></div>
              <NSwitch :value="!!detailUser.mustChange" :loading="mustChangeToggling" :disabled="isProtectedOwner(detailUser) || uidOf(detailUser) === auth.user?.uid" @update:value="toggleMustChangeDetail" />
            </div>
            <div class="ud-gov-row">
              <div><b>连续登录失败</b><div class="muted-sm">{{ detailUser.failedCount ?? 0 }} 次<template v-if="isLocked(detailUser)"> · 锁定至 {{ fmtTime(detailUser.lockedUntil) }}</template></div></div>
              <NButton v-if="isLocked(detailUser)" size="tiny" type="info" secondary @click="unlockUser(detailUser)">解除锁定</NButton>
              <span v-else class="muted-sm">未锁定</span>
            </div>
          </div>
        </template>

        <div class="ud-sec-title">角色与权限来源（合并 {{ detailUser.permCount ?? 0 }} 项业务权限）</div>
        <div class="ud-role-list">
          <div v-for="rid in (detailUser.roleIds || [])" :key="rid" class="ud-role-item">
            <div>
              <b>{{ roles.find(r => Number(r.id) === Number(rid))?.name || ('角色 #' + rid) }}</b>
              <span class="muted-sm" style="margin-left:6px">{{ roles.find(r => Number(r.id) === Number(rid))?.code }}</span>
            </div>
            <span class="muted-sm">{{ roles.find(r => Number(r.id) === Number(rid))?.code === 'OWNER' ? '隐式全量' : detailRolePerms(rid) + ' 个权限' }}</span>
          </div>
        </div>
        <div style="margin:8px 0 6px; display:flex; align-items:center; justify-content:space-between">
          <span class="muted-sm">合并去重后的业务权限码</span>
          <NButton size="tiny" quaternary type="primary" @click="showAllPermCodes = !showAllPermCodes">{{ showAllPermCodes ? '收起' : `展开全部（${(detailUser.permCodes || []).length}）` }}</NButton>
        </div>
        <NSpace size="small">
          <NTag
            v-for="pc in (showAllPermCodes ? (detailUser.permCodes || []) : (detailUser.permCodes || []).slice(0, 16))"
            :key="pc" size="small" :bordered="false" :title="`${permissionLabel(permOf(pc) || pc)}（${pc}）`"
          >{{ permissionLabel(permOf(pc) || pc) }}</NTag>
          <span v-if="!(detailUser.permCodes || []).length" class="muted-sm">无业务权限</span>
        </NSpace>

        <template v-if="canViewAudit">
          <div class="ud-sec-title">最近相关审计记录（最多 10 条）</div>
          <NSpin :show="userAuditLoading">
            <div v-if="userAudits.length" class="ud-audit-list">
              <div v-for="a in userAudits" :key="a.id" class="ud-audit-item">
                <span class="ud-audit-time muted-sm">{{ fmtTime(a.createdAt) }}</span>
                <b>{{ auditActionLabel(a.action) }}</b>
                <span class="muted-sm">操作者 @{{ a.username || '系统' }}</span>
              </div>
            </div>
            <div v-else class="muted-sm" style="padding:6px 0">暂无相关审计记录</div>
          </NSpin>
        </template>
      </NDrawerContent>
    </NDrawer>

    <!-- 权限说明总览：11 项能力清单 + 各角色默认权限 -->
    <PermissionGuideDrawer v-model:show="showPermGuide" :permissions="permissions" :roles="visibleRoles" />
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
.perm-items-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(248px, 1fr)); gap: 8px 12px; }
.perm-item-row { display: flex; align-items: flex-start; gap: 2px; min-width: 0; }
.perm-item-row :deep(.n-checkbox) { flex: 1; min-width: 0; align-items: flex-start; }
.perm-item-row :deep(.n-checkbox-box) { margin-top: 3px; }
.perm-item-row :deep(.n-checkbox__label) { min-width: 0; }
.perm-item-body { padding: 2px 0; line-height: 1.4; min-width: 0; }
.perm-item-title { font-size: 13px; color: var(--ink-primary); display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.perm-code { font-size: 11px; color: var(--ink-secondary); font-family: Consolas, monospace; }
.perm-descr { font-size: 11.5px; color: var(--ink-muted); margin-top: 2px; white-space: normal; }
.role-perm-tags { display: flex; flex-wrap: wrap; gap: 5px; min-height: 48px; }
.role-perm-tag { cursor: default; }
.user-overview-bar { display: flex; align-items: center; gap: 20px; flex-wrap: wrap; font-size: 13px; color: var(--ink-secondary); margin-bottom: 10px; }
.user-overview-bar b { color: var(--ink-primary); }
.u-sum-online b { color: var(--success, #2f7d32); }
.u-sum-warn b { color: var(--n-warning-color, #b45309); }
.user-toolbar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.cancel-setting-bar {
  display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
  padding: 8px 12px; margin-bottom: 12px; border-radius: 10px;
  background: rgba(208, 48, 80, .06); border: 1px solid rgba(208, 48, 80, .22); color: #d03050;
}
.cancel-setting-label { font-size: 12.5px; font-weight: 700; }
.cancel-setting-bar .muted-sm { color: var(--ink-secondary); }
.user-table td { font-size: 12.5px; }
.u-row-disabled td { opacity: 0.82; }
.u-email-line { font-size: 11.5px; max-width: 210px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.u-study-primary { font-weight: 600; color: var(--ink-primary); margin-bottom: 2px; }
.ud-hero { display: flex; gap: 14px; align-items: center; padding: 16px; }
.ud-sec-title { font-size: 13.5px; font-weight: 600; color: var(--ink-primary); margin: 20px 0 8px; }
.ud-stat-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; }
.ud-stat { display: flex; flex-direction: column; gap: 4px; padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-bg-soft); }
.ud-stat b { font-size: 16px; color: var(--brand); }
.ud-stat span { font-size: 11.5px; color: var(--ink-secondary); }
.ud-profile-box, .ud-kv-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px 16px; padding: 12px 14px; background: var(--paper-bg-soft); border-radius: 8px; font-size: 12.5px; }
.ud-profile-box > div, .ud-kv-grid > div { display: flex; flex-direction: column; gap: 2px; }
.ud-kv-grid b { font-weight: 500; color: var(--ink-primary); word-break: break-all; }
.ud-mono { font-family: Consolas, monospace; font-size: 11.5px; color: var(--ink-secondary); word-break: break-all; }
.ud-sec-box { padding: 4px 12px; background: var(--paper-bg-soft); border-radius: 8px; }
.ud-gov-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 9px 0; font-size: 13px; border-bottom: 1px solid var(--border-soft); }
.ud-gov-row:last-child { border-bottom: none; }
.ud-role-list { display: flex; flex-direction: column; gap: 6px; }
.ud-role-item { display: flex; justify-content: space-between; align-items: center; padding: 7px 12px; border: 1px solid var(--border-soft); border-radius: 7px; font-size: 12.5px; }
.ud-audit-list { display: flex; flex-direction: column; gap: 6px; font-size: 12.5px; }
.ud-audit-item { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; padding: 6px 10px; border-radius: 6px; background: var(--paper-bg-soft); }
.ud-audit-time { font-variant-numeric: tabular-nums; }
</style>
