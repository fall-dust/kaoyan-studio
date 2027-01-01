<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import {
  NInput, NSelect, NDatePicker, NInputNumber, NButton, NTag, NAvatar, NEmpty,
  NForm, NFormItem, NCollapse, NCollapseItem, NSpin, NUpload, NAlert, NModal, NCheckbox, useMessage,
} from 'naive-ui'
import { authApi, opsApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import { useAppStore } from '@/stores/app'
import { parseEnvFromSettings } from '@/utils/spaceEnv'
import { passwordPolicyError } from '@/utils/passwordPolicy'
import { SUBJECT_CODE_OPTIONS, normalizeSubjectCode, refreshDictCatalog, subjectLabel } from '@/utils/subjectScope'
import { renderSubjectOption } from '@/utils/subjectRender'
import { groupPermissions, permissionLabel, PERMISSION_SHORT_LABELS, type PermissionCatalogItem } from '@/utils/permissionCatalog'
import { useRoute, useRouter } from 'vue-router'
import AppIcon from '@/components/AppIcon.vue'
import RegionCascader from '@/components/RegionCascader.vue'
import PermissionCapability from '@/components/PermissionCapability.vue'

const message = useMessage()
const router = useRouter()
const route = useRoute()
const auth = useAuthStore()
const appStore = useAppStore()
const mustChangeMode = computed(() => !!auth.user?.mustChange || route.query.mustChange === '1')

const loading = ref(false)
const saving = ref(false)
const account = ref<Record<string, any>>({ roles: [] })
const savedSnapshot = ref('')

const textFields = [
  'name', 'gender', 'birthday', 'phone', 'email', 'city', 'hometown',
  'school', 'major', 'degree', 'grade',
  'targetSchool', 'targetMajor', 'targetRegion', 'targetType', 'targetCode',
  'examName', 'examDate', 'prepStart', 'examRoom',
] as const

const form = reactive<Record<string, any>>({
  displayName: '',
  ...Object.fromEntries(textFields.map(k => [k, null])),
  dailyGoalHours: null,
  dailyGoalQs: null,
  subjects: [] as string[],
  examDays: 1,
})
const extraText = ref('')
const extraError = ref('')
const pwd = reactive({ oldPwd: '', newPwd: '', confirmPwd: '' })
const savingPwd = ref(false)
const pwdSubmitAttempted = ref(false)
const pwdNewFeedback = computed(() => {
  if (!pwdSubmitAttempted.value && !pwd.newPwd) return ''
  return passwordPolicyError(pwd.newPwd)
})
const passwordCardRef = ref<HTMLElement | null>(null)
const pwdInputRef = ref<InstanceType<typeof NInput> | null>(null)
const targetSchoolInputRef = ref<InstanceType<typeof NInput> | null>(null)

const genderOptions = [
  { label: '男', value: '男' },
  { label: '女', value: '女' },
  { label: '不便透露', value: '不便透露' },
]
const degreeOptions = [
  { label: '专科', value: '专科' },
  { label: '本科', value: '本科' },
  { label: '硕士在读', value: '硕士在读' },
  { label: '硕士', value: '硕士' },
  { label: '博士', value: '博士' },
]
const gradeOptions = ['大一', '大二', '大三', '大四', '专升本一年级', '专升本二年级', '已毕业'].map(v => ({ label: v, value: v }))
const targetTypeOptions = [
  { label: '学术学位（学硕）', value: '学术学位' },
  { label: '专业学位（专硕）', value: '专业学位' },
]
const targetRegionOptions = [
  { label: 'A 区（一区）', value: 'A区' },
  { label: 'B 区（二区）', value: 'B区' },
]

// 备考科目选项统一来自「科目管理」（studio_subject_dict，由 refreshDictCatalog 刷新 SUBJECT_CODE_OPTIONS）；
// 已选值若在科目管理里已不存在，补一项保底显示，避免静默丢值
const subjectOptions = computed(() => {
  const list: { label: string; value: string; plain?: boolean; code?: string; name?: string }[] =
    SUBJECT_CODE_OPTIONS.map(o => ({ label: o.label, value: o.value }))
  const known = new Set(list.map(o => o.value))
  for (const raw of (Array.isArray(form.subjects) ? form.subjects : [])) {
    const code = normalizeSubjectCode(raw)
    if (code && !known.has(code)) list.push({ label: `${subjectLabel(code)}（科目管理中已不存在）`, value: code, plain: true })
  }
  return list
})

function snapshotOf() {
  return JSON.stringify({
    ...Object.fromEntries(textFields.map(k => [k, form[k] || null])),
    displayName: (form.displayName || '').trim(),
    dailyGoalHours: form.dailyGoalHours ?? null,
    dailyGoalQs: form.dailyGoalQs ?? null,
    subjects: [...(Array.isArray(form.subjects) ? form.subjects : [])].sort(),
    examDays: Number(form.examDays) || 1,
    extraText: extraText.value.trim(),
  })
}
const isDirty = computed(() => !!savedSnapshot.value && snapshotOf() !== savedSnapshot.value)

function normalizeSubjects(raw: any): string[] {
  let arr: any[] = []
  if (Array.isArray(raw)) arr = raw
  else if (typeof raw === 'string' && raw.trim().startsWith('[')) {
    try { const a = JSON.parse(raw); if (Array.isArray(a)) arr = a } catch {}
  }
  return arr.map(x => normalizeSubjectCode(String(x))).filter(Boolean)
}

function applyData(data: any) {
  const p = data?.profile || {}
  account.value = data?.account || { roles: [] }
  cancelInfo.requested = !!account.value.cancelEffectiveAt
  cancelInfo.effectiveAt = account.value.cancelEffectiveAt || null
  cancelInfo.requestedAt = account.value.cancelRequestedAt || null
  cancelInfo.coolingDays = Number(account.value.cancelCoolingDays ?? 3)
  form.displayName = account.value.displayName || ''
  for (const k of textFields) form[k] = p[k] ?? null
  form.dailyGoalHours = p.dailyGoalHours != null && p.dailyGoalHours !== '' ? Number(p.dailyGoalHours) : null
  form.dailyGoalQs = p.dailyGoalQs != null && p.dailyGoalQs !== '' ? Number(p.dailyGoalQs) : null
  form.subjects = normalizeSubjects(p.subjects)
  // 考试天数单独作为明面字段维护，从 extraJson 中拆出展示，其余扩展键留在高级 JSON 中
  let extraRaw: any = p.extraJson
  if (typeof extraRaw === 'string') {
    try { extraRaw = extraRaw.trim() ? JSON.parse(extraRaw) : {} } catch { extraRaw = p.extraJson }
  }
  if (extraRaw && typeof extraRaw === 'object' && !Array.isArray(extraRaw)) {
    const { examDays, ...rest } = extraRaw
    const d = Number(examDays)
    form.examDays = Number.isInteger(d) && d >= 1 && d <= 30 ? d : 1
    extraText.value = Object.keys(rest).length ? JSON.stringify(rest, null, 2) : ''
  } else {
    form.examDays = 1
    extraText.value = p.extraJson == null ? '' : String(p.extraJson)
  }
  extraError.value = ''
  savedSnapshot.value = snapshotOf()
}

async function load() {
  if (mustChangeMode.value) {
    account.value = { username: auth.user?.username, displayName: auth.user?.displayName }
    nextTick(() => {
      passwordCardRef.value?.scrollIntoView({ behavior: 'smooth', block: 'start' })
      pwdInputRef.value?.focus()
    })
    return
  }
  loading.value = true
  try {
    // 每次进页都强制刷新一次科目管理字典，确保科目管理里改名/增删后这里立即同步
    const [data, , catalog] = await Promise.all([
      opsApi.profileCenter(),
      refreshDictCatalog(true).catch(() => {}),
      // 权限说明字典登录即可读；失败时静默降级为前端兜底短名，不阻塞个人中心
      opsApi.permCatalog().catch(() => [] as PermissionCatalogItem[]),
    ])
    permCatalog.value = Array.isArray(catalog) ? catalog : []
    applyData(data)
  } catch {} finally { loading.value = false }
}
onMounted(load)

const initials = computed(() => String(form.displayName || account.value.username || '研').trim().slice(0, 1))
const roleTags = computed(() => (account.value.roles || []).map((r: any) => r.name || r.code))

// 我的权限：以登录态 permissions 为准，与权限字典（含 label/detail）求交集；字典缺失时用前端兜底短名。
// 注意：/api/auth/me 的 permissions 混有 ROLE_* 角色授权标记（角色另有 roles 字段），这里只保留 11 个权限码。
const permCatalog = ref<PermissionCatalogItem[]>([])
const myPermItems = computed<PermissionCatalogItem[]>(() => {
  const map = new Map(permCatalog.value.map(p => [p.code, p]))
  const known = new Set<string>([...map.keys(), ...Object.keys(PERMISSION_SHORT_LABELS)])
  const codes = (auth.user?.permissions || []).filter(c => known.has(c))
  return codes.map(code =>
    map.get(code) || { code, label: permissionLabel(code), descr: '', detail: '', grp: '' },
  )
})
const myPermCount = computed(() => myPermItems.value.length)
const myPermGroups = computed(() => groupPermissions(myPermItems.value))

const avatarUploading = ref(false)
function beforeAvatarUpload(data: { file: any }) {
  const f: File | undefined = data?.file?.file
  if (!f) return false
  const okExt = /\.(png|jpe?g|webp|gif)$/i.test(f.name || '')
  if (!okExt || (f.type && f.type.toLowerCase().includes('svg'))) {
    message.warning('头像仅支持 PNG、JPG、WebP、GIF 图片（不支持 SVG）')
    return false
  }
  if (f.size > 5 * 1024 * 1024) { message.warning('头像图片不能超过 5MB'); return false }
  return true
}
async function handleAvatarUpload(opts: any) {
  const f: File | undefined = opts?.file?.file
  if (!f) return
  avatarUploading.value = true
  try {
    const res = await opsApi.uploadAvatar(f)
    account.value = { ...account.value, avatarUrl: res.avatarUrl }
    await auth.fetchMe()
    opts?.onFinish?.()
    message.success('头像已更新，右上角同步生效')
  } catch {} finally { avatarUploading.value = false }
}
async function removeAvatar() {
  avatarUploading.value = true
  try {
    await opsApi.clearAvatar()
    account.value = { ...account.value, avatarUrl: null }
    await auth.fetchMe()
    message.success('已恢复为昵称首字默认头像')
  } catch {} finally { avatarUploading.value = false }
}

function fmtTime(s?: string | null) {
  if (!s) return '—'
  return String(s).replace('T', ' ').slice(0, 16)
}

const examDaysSafe = computed(() => {
  const d = Number(form.examDays)
  return Number.isInteger(d) && d >= 1 && d <= 30 ? d : 1
})
const examEndText = computed(() => {
  const ds = form.examDate as string | null
  if (!ds || !/^\d{4}-\d{2}-\d{2}$/.test(ds)) return ''
  const [y, m, d] = ds.split('-').map(Number)
  const dt = new Date(y, m - 1, d + (examDaysSafe.value - 1))
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${dt.getFullYear()}-${pad(dt.getMonth() + 1)}-${pad(dt.getDate())}`
})
const examRangeText = computed(() => {
  const ds = form.examDate as string | null
  if (!ds || !examEndText.value) return '若考试持续多天（如初试连续 2 天），在日期右侧填入考试天数即可'
  if (examDaysSafe.value === 1) return `考试日期：${ds}（单日考试）`
  return `考试时间：${ds} 至 ${examEndText.value}（共 ${examDaysSafe.value} 天）`
})

const examStatus = computed(() => {
  const ds = form.examDate as string | null
  if (!ds || !/^\d{4}-\d{2}-\d{2}$/.test(ds)) {
    return { kind: 'empty', headline: '未设置考试日期', sub: '填写考试名称与开始日期、考试天数后，这里会自动显示倒计时或考期状态', tag: '', tagType: 'default' as const }
  }
  const days = examDaysSafe.value
  const endStr = examEndText.value || ds
  const [y, m, d] = ds.split('-').map(Number)
  const [ey, em, ed] = endStr.split('-').map(Number)
  const startTs = new Date(y, m - 1, d).getTime()
  const endTs = new Date(ey, em - 1, ed).getTime()
  const now = new Date()
  const today = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime()
  const diffStart = Math.round((startTs - today) / 86400000)
  const diffEnd = Math.round((endTs - today) / 86400000)
  const name = form.examName || '考试'
  const rangeSub = days > 1 ? `${name} · ${ds} 至 ${endStr}（共 ${days} 天）` : `${name} · ${ds}`
  if (diffStart > 0) return { kind: 'future', headline: `倒计时 ${diffStart} 天`, sub: rangeSub, tag: '备考进行中', tagType: 'success' as const }
  if (diffEnd >= 0) {
    if (days === 1) return { kind: 'today', headline: '今天开考，加油！', sub: rangeSub, tag: '考试日', tagType: 'success' as const }
    const dayNo = -diffStart + 1
    return { kind: 'today', headline: `考试进行中 · 第 ${dayNo}/${days} 天`, sub: `${rangeSub}，稳住心态！`, tag: '考试期间', tagType: 'success' as const }
  }
  const pastDays = -diffEnd
  return { kind: 'past', headline: `已过去 ${pastDays} 天`, sub: `${name}（${ds}${days > 1 ? ' 至 ' + endStr : ''}）考期已结束，可在下方更新新考期`, tag: '考后阶段', tagType: 'warning' as const }
})

const prepDaysText = computed(() => {
  const ds = form.prepStart as string | null
  if (!ds || !/^\d{4}-\d{2}-\d{2}$/.test(ds)) return ''
  const [y, m, d] = ds.split('-').map(Number)
  const now = new Date()
  const today = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime()
  const diff = Math.round((today - new Date(y, m - 1, d).getTime()) / 86400000)
  if (diff < 0) return `备考将于 ${ds} 开始`
  return `已坚持备考 ${diff + 1} 天（始于 ${ds}）`
})

const emailInvalid = computed(() => !!form.email && !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(String(form.email).trim()))
const phoneInvalid = computed(() => !!form.phone && !/^[0-9+\-\s()]{5,25}$/.test(String(form.phone).trim()))
const extraLiveError = computed(() => {
  const t = extraText.value.trim()
  if (!t) return ''
  try { JSON.parse(t); return '' } catch { return '不是合法的 JSON，请检查引号、逗号与括号是否闭合' }
})

function resetForm() {
  if (!savedSnapshot.value) return
  const s = JSON.parse(savedSnapshot.value)
  form.displayName = s.displayName
  for (const k of textFields) form[k] = s[k]
  form.dailyGoalHours = s.dailyGoalHours
  form.dailyGoalQs = s.dailyGoalQs
  form.subjects = [...s.subjects]
  form.examDays = s.examDays || 1
  extraText.value = s.extraText
  extraError.value = ''
  message.info('已恢复为上次保存的内容')
}

async function saveProfile() {
  if (!form.displayName || !String(form.displayName).trim()) { message.warning('请填写用户昵称'); return }
  if (emailInvalid.value) { message.warning('邮箱格式不正确'); return }
  if (phoneInvalid.value) { message.warning('手机号格式不正确'); return }
  const days = Number(form.examDays)
  if (!Number.isInteger(days) || days < 1 || days > 30) { message.warning('考试天数需为 1–30 之间的整数'); return }
  let extraVal: Record<string, any> = {}
  const t = extraText.value.trim()
  if (t) {
    try {
      const parsed = JSON.parse(t)
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('not-obj')
      extraVal = parsed
    } catch { extraError.value = 'JSON 格式有误或不是对象 {}，请修正后再保存'; message.warning('高级扩展数据需为合法的 JSON 对象 {}'); return }
  }
  extraVal.examDays = days
  extraError.value = ''
  saving.value = true
  try {
    const body: Record<string, any> = { displayName: String(form.displayName).trim() }
    for (const k of textFields) body[k] = form[k] ? String(form[k]).trim() : null
    for (const dk of ['birthday', 'examDate', 'prepStart']) {
      const v = form[dk]
      if (v == null || v === '') body[dk] = null
      else if (typeof v === 'number') {
        const dt = new Date(v)
        const pad = (n: number) => String(n).padStart(2, '0')
        body[dk] = `${dt.getFullYear()}-${pad(dt.getMonth() + 1)}-${pad(dt.getDate())}`
      } else body[dk] = String(v).trim().slice(0, 10)
    }
    body.dailyGoalHours = form.dailyGoalHours ?? null
    body.dailyGoalQs = form.dailyGoalQs ?? null
    body.subjects = Array.isArray(form.subjects) ? form.subjects : []
    body.extraJson = extraVal
    const data = await opsApi.saveProfile(body)
    applyData(data)
    await auth.fetchMe()
    message.success('个人中心资料已保存')
  } catch {} finally { saving.value = false }
}

async function changePassword() {
  pwdSubmitAttempted.value = true
  const err = passwordPolicyError(pwd.newPwd)
  if (!pwd.oldPwd) { message.warning('请输入当前登录密码'); return }
  if (err) { message.warning(err); return }
  if (pwd.newPwd !== pwd.confirmPwd) { message.warning('两次输入的新密码不一致'); return }
  savingPwd.value = true
  try {
    await authApi.changePassword(pwd.oldPwd, pwd.newPwd)
    pwd.oldPwd = ''; pwd.newPwd = ''; pwd.confirmPwd = ''
    pwdSubmitAttempted.value = false
    auth.user = null
    router.replace({ path: '/login', query: { passwordChanged: '1' } })
  } catch {} finally { savingPwd.value = false }
}

function scrollToPassword() {
  passwordCardRef.value?.scrollIntoView({ behavior: 'smooth', block: 'center' })
  setTimeout(() => pwdInputRef.value?.focus(), 350)
}
function scrollToTarget() {
  document.getElementById('pc-target-card')?.scrollIntoView({ behavior: 'smooth', block: 'center' })
  setTimeout(() => targetSchoolInputRef.value?.focus(), 350)
}
const myCenterRoute = computed(() => {
  const sub: any = (appStore.subsystems || []).find((s: any) => Number(s.id) === Number(appStore.activeSubsystemId))
  const env = sub ? parseEnvFromSettings(sub.settingsJson ?? sub.settings_json) : {}
  return env.scope ? { path: '/my', query: { scope: String(env.scope) } } : { path: '/my' }
})

const quickLinks = computed(() => {
  const items: { title: string; desc: string; icon: string; to: string | { path: string; query?: Record<string, string> } }[] = [
    { title: '主题中心', desc: '外观配色、明暗预设与界面主题', icon: 'Palette', to: '/theme' },
  ]
  if (auth.hasPerm('ai:use')) items.push({ title: 'AI 工坊', desc: '个人 AI 密钥、模型与连接测试', icon: 'KeyRound', to: '/ai/studio' })
  items.push(
    { title: '我的收藏', desc: '全局收藏夹与加星题目管理', icon: 'Bookmark', to: '/favorites' },
    { title: '我的笔记', desc: '跨科目题目笔记阅读与整理', icon: 'NotebookPen', to: '/notes' },
    { title: '我的 AI 提示词', desc: '个人风格偏好与私有提示词副本定制', icon: 'Wand2', to: '/my/prompts' },
    { title: '学习中心', desc: '本空间学习进度、错题复现与近期足迹', icon: 'LayoutDashboard', to: myCenterRoute.value },
  )
  return items
})

// ---------------- 账号注销（冷静期内可撤销） ----------------
const cancelInfo = reactive({ requested: false, requestedAt: null as any, effectiveAt: null as any, coolingDays: 3 })
const showCancelModal = ref(false)
const cancelPwd = ref('')
const cancelAck = ref(false)
const cancelSubmitting = ref(false)
const cancelEffectiveText = computed(() => fmtTime(cancelInfo.effectiveAt))
const cancelRemainText = computed(() => {
  if (!cancelInfo.effectiveAt) return ''
  const left = new Date(String(cancelInfo.effectiveAt)).getTime() - Date.now()
  if (!Number.isFinite(left) || left <= 0) return '已到期'
  const days = Math.floor(left / 86400000)
  const hours = Math.floor((left % 86400000) / 3600000)
  if (days > 0) return `${days} 天 ${hours} 小时`
  return `${Math.max(1, Math.floor(left / 60000))} 分钟`
})

function openCancelModal() {
  cancelPwd.value = ''
  cancelAck.value = false
  showCancelModal.value = true
}

async function submitCancel() {
  if (!cancelPwd.value) { message.warning('请输入当前登录密码以确认身份'); return }
  if (!cancelAck.value) { message.warning('请先勾选确认：已知悉注销后数据不可恢复'); return }
  cancelSubmitting.value = true
  try {
    const res: any = await authApi.requestAccountCancel(cancelPwd.value)
    showCancelModal.value = false
    if (res?.purged) {
      message.success('账号已注销，相关数据已清除')
      await auth.logout()
      router.replace('/login')
      return
    }
    if (res?.coolingDays === 0) {
      message.success('注销申请已生效')
    } else {
      message.success(`注销申请已提交，${res?.coolingDays ?? cancelInfo.coolingDays} 天冷静期后可撤销`)
    }
    await load()
  } finally { cancelSubmitting.value = false }
}

const revokeSubmitting = ref(false)
async function revokeCancel() {
  revokeSubmitting.value = true
  try {
    await authApi.revokeAccountCancel()
    message.success('已撤销注销申请，账号已恢复正常')
    await load()
  } finally { revokeSubmitting.value = false }
}
</script>

<template>
  <div class="page-wrap pc-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">个人中心</h1>
        <div class="page-subtitle">管理你的账号身份、考研档案与每日目标；学习统计请前往「学习中心」</div>
      </div>
      <div v-if="!mustChangeMode" class="pc-head-actions">
        <NButton v-if="isDirty" quaternary @click="resetForm">放弃未保存修改</NButton>
        <NButton type="primary" :loading="saving" @click="saveProfile">
          {{ isDirty ? '保存修改' : '保存资料' }}
        </NButton>
      </div>
    </div>

    <NSpin :show="loading">
      <NAlert v-if="mustChangeMode" type="warning" :bordered="false" style="margin-bottom:16px" title="请先设置新的登录密码">
        当前账号使用的是临时密码或初始密码。为保障账号安全，必须修改密码并重新登录后才能访问题库与学习功能。
      </NAlert>
      <!-- 名片横幅 -->
      <div v-if="!mustChangeMode" class="paper-card pc-banner">
        <div class="pc-banner-left">
          <NUpload :show-file-list="false" accept=".png,.jpg,.jpeg,.webp,.gif" :before-upload="beforeAvatarUpload" :custom-request="handleAvatarUpload" class="pc-avatar-uploader">
            <div class="pc-avatar-col" title="点击更换头像（PNG / JPG / WebP / GIF，≤5MB）">
              <div class="pc-avatar-wrap">
                <NAvatar v-if="account.avatarUrl" round :size="76" :src="account.avatarUrl" :key="'pc-img-' + account.avatarUrl" class="pc-avatar" />
                <NAvatar v-else round :size="76" color="var(--brand)" class="pc-avatar">{{ initials }}</NAvatar>
                <div class="pc-avatar-mask">{{ avatarUploading ? '上传中…' : '更换头像' }}</div>
              </div>
              <div class="pc-avatar-ops">
                <span class="pc-avatar-change">{{ avatarUploading ? '上传中…' : '换头像' }}</span>
                <span v-if="account.avatarUrl" class="pc-avatar-reset" @click.stop="removeAvatar">恢复默认</span>
              </div>
            </div>
          </NUpload>
          <div class="pc-id-block">
            <div class="pc-name-row">
              <span class="pc-nickname">{{ form.displayName || account.username || '未设置昵称' }}</span>
              <NTag v-if="isDirty" size="small" type="warning" round :bordered="false">有未保存修改</NTag>
              <NTag v-for="r in roleTags" :key="r" size="small" type="primary" round :bordered="false">{{ r }}</NTag>
            </div>
            <div class="pc-id-meta">
              <span>登录账号 @{{ account.username || '—' }}</span>
              <span v-if="form.name">姓名：{{ form.name }}</span>
              <span v-if="form.school">{{ form.school }}<template v-if="form.major"> · {{ form.major }}</template></span>
              <span v-if="prepDaysText" class="pc-prep">{{ prepDaysText }}</span>
            </div>
            <div v-if="form.targetSchool || form.targetMajor" class="pc-target-line" @click="scrollToTarget">
              <AppIcon name="Target" :size="14" />
              <span>{{ form.targetSchool || '目标院校未填' }}<template v-if="form.targetMajor"> · {{ form.targetMajor }}</template><template v-if="form.targetCode">（{{ form.targetCode }}）</template></span>
            </div>
          </div>
        </div>

        <div class="pc-banner-right">
          <div class="pc-exam-box" :class="'is-' + examStatus.kind">
            <div class="pc-exam-top">
              <span class="pc-exam-label">考期状态</span>
              <NTag size="small" :type="examStatus.tagType" round :bordered="false">{{ examStatus.tag }}</NTag>
            </div>
            <div class="pc-exam-headline">{{ examStatus.headline }}</div>
            <div class="pc-exam-sub">{{ examStatus.sub }}</div>
          </div>
          <div class="pc-banner-btns">
            <NButton size="small" secondary @click="router.push(myCenterRoute)">去学习中心</NButton>
            <NButton size="small" quaternary type="primary" @click="scrollToPassword">修改密码</NButton>
          </div>
        </div>
      </div>

      <!-- 分组档案卡 3x2 -->
      <div class="pc-grid">
        <!-- 1 基本身份 -->
        <section v-if="!mustChangeMode" class="paper-card pc-card">
          <div class="pc-card-head">
            <AppIcon name="Users" :size="17" />
            <div><div class="pc-card-title">基本身份资料</div><div class="pc-card-sub">昵称会同步显示在右上角与全站署名处</div></div>
          </div>
          <NForm label-placement="top" class="pc-form">
            <div class="pc-field-grid">
              <NFormItem label="用户昵称" required>
                <NInput v-model:value="form.displayName" clearable placeholder="全站显示的昵称" :input-props="{ autocomplete: 'off', name: 'profileNickname' }" />
              </NFormItem>
              <NFormItem label="真实姓名">
                <NInput v-model:value="form.name" clearable placeholder="仅本人档案使用，可不填" :input-props="{ autocomplete: 'off', name: 'profileRealName' }" />
              </NFormItem>
              <NFormItem label="性别">
                <NSelect v-model:value="form.gender" :options="genderOptions" clearable placeholder="未选择" />
              </NFormItem>
              <NFormItem label="出生日期">
                <NDatePicker v-model:formatted-value="form.birthday" type="date" value-format="yyyy-MM-dd" clearable style="width:100%" placeholder="选择出生日期" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
              <NFormItem label="手机号" :validation-status="phoneInvalid ? 'error' : undefined" :feedback="phoneInvalid ? '请输入 5–25 位有效电话字符' : undefined">
                <NInput v-model:value="form.phone" clearable placeholder="联系电话" :input-props="{ autocomplete: 'off', name: 'profilePhone' }" />
              </NFormItem>
              <NFormItem label="邮箱" :validation-status="emailInvalid ? 'error' : undefined" :feedback="emailInvalid ? '邮箱格式不正确' : undefined">
                <NInput v-model:value="form.email" clearable placeholder="常用邮箱" :input-props="{ autocomplete: 'off', name: 'profileEmail' }" />
              </NFormItem>
              <NFormItem label="所在城市">
                <RegionCascader v-model:value="form.city" :depth="2" placeholder="选择省 / 市" />
              </NFormItem>
              <NFormItem label="家乡 / 籍贯">
                <RegionCascader v-model:value="form.hometown" :depth="3" placeholder="选择省 / 市 / 区县" />
              </NFormItem>
            </div>
          </NForm>
        </section>

        <!-- 2 本科背景 + 账号信息 -->
        <section v-if="!mustChangeMode" class="paper-card pc-card">
          <div class="pc-card-head">
            <AppIcon name="GraduationCap" :size="17" />
            <div><div class="pc-card-title">本科与教育背景</div><div class="pc-card-sub">你的当前学籍与本科专业信息</div></div>
          </div>
          <NForm label-placement="top" class="pc-form">
            <div class="pc-field-grid">
              <NFormItem label="本科院校" class="pc-span2">
                <NInput v-model:value="form.school" clearable placeholder="就读或毕业于哪所学校" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
              <NFormItem label="本科专业">
                <NInput v-model:value="form.major" clearable placeholder="如：计算机科学与技术" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
              <NFormItem label="年级 / 学制阶段">
                <NSelect v-model:value="form.grade" :options="gradeOptions" filterable tag clearable placeholder="选择或输入当前年级" />
              </NFormItem>
              <NFormItem label="学历 / 学位" class="pc-span2">
                <NSelect v-model:value="form.degree" :options="degreeOptions" filterable tag clearable placeholder="选择或输入学历学位" />
              </NFormItem>
            </div>
          </NForm>

          <div class="pc-acct-meta">
            <div class="pc-am-item"><span class="pc-am-k">登录账号</span><span class="pc-am-v">{{ account.username || '—' }}</span></div>
            <div class="pc-am-item"><span class="pc-am-k">账号状态</span><span class="pc-am-v">{{ account.status === 'ACTIVE' ? '正常' : (account.status || '—') }}</span></div>
            <div class="pc-am-item"><span class="pc-am-k">注册时间</span><span class="pc-am-v">{{ fmtTime(account.createdAt) }}</span></div>
            <div class="pc-am-item"><span class="pc-am-k">最近登录</span><span class="pc-am-v">{{ fmtTime(account.lastLoginAt) }}</span></div>
          </div>
        </section>

        <!-- 3 考研目标院校 -->
        <section v-if="!mustChangeMode" id="pc-target-card" class="paper-card pc-card">
          <div class="pc-card-head">
            <AppIcon name="Target" :size="17" />
            <div><div class="pc-card-title">考研目标院校</div><div class="pc-card-sub">目标确定后写在这里，名片横幅会同步展示</div></div>
          </div>
          <NForm label-placement="top" class="pc-form">
            <div class="pc-field-grid">
              <NFormItem label="目标院校">
                <NInput ref="targetSchoolInputRef" v-model:value="form.targetSchool" clearable placeholder="如：目标大学全称" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
              <NFormItem label="目标专业">
                <NInput v-model:value="form.targetMajor" clearable placeholder="如：计算机技术" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
              <NFormItem label="专业代码">
                <NInput v-model:value="form.targetCode" clearable placeholder="如：085404" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
              <NFormItem label="学位类型">
                <NSelect v-model:value="form.targetType" :options="targetTypeOptions" filterable tag clearable placeholder="学硕 / 专硕" />
              </NFormItem>
              <NFormItem label="目标地区（水旱区 / 分区）">
                <NSelect v-model:value="form.targetRegion" :options="targetRegionOptions" filterable tag clearable placeholder="如：A区 或具体省份" />
              </NFormItem>
              <NFormItem label="考场 / 考点">
                <NInput v-model:value="form.examRoom" clearable placeholder="准考证下发后可记录考点位置" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
            </div>
          </NForm>
        </section>

        <!-- 4 考期与备考目标 -->
        <section v-if="!mustChangeMode" class="paper-card pc-card">
          <div class="pc-card-head">
            <AppIcon name="Flag" :size="17" />
            <div><div class="pc-card-title">考期与每日备考目标</div><div class="pc-card-sub">备考科目选项实时读取「科目管理」，不写死科目</div></div>
          </div>
          <NForm label-placement="top" class="pc-form">
            <div class="pc-field-grid">
              <NFormItem label="考试名称">
                <NInput v-model:value="form.examName" clearable placeholder="如：2027 考研 / 2027 考研复试" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
              <NFormItem label="考试开始日期">
                <NDatePicker v-model:formatted-value="form.examDate" type="date" value-format="yyyy-MM-dd" clearable class="pc-full-ctrl" placeholder="选择考试开始日期" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
              <NFormItem label="考试天数（支持多日）">
                <NInputNumber v-model:value="form.examDays" :min="1" :max="30" :precision="0" class="pc-full-ctrl" placeholder="考试持续天数">
                  <template #suffix>天</template>
                </NInputNumber>
              </NFormItem>
              <NFormItem label="备考开始日期">
                <NDatePicker v-model:formatted-value="form.prepStart" type="date" value-format="yyyy-MM-dd" clearable class="pc-full-ctrl" placeholder="选择备考起点" :input-props="{ autocomplete: 'off' }" />
              </NFormItem>
              <div class="pc-exam-range pc-span2" role="status">{{ examRangeText }}</div>
              <NFormItem label="每日目标学习时长（小时）">
                <NInputNumber v-model:value="form.dailyGoalHours" :min="0" :max="24" :step="0.5" :precision="1" clearable placeholder="如：8.0" class="pc-full-ctrl" />
              </NFormItem>
              <NFormItem label="每日目标刷题量（题）">
                <NInputNumber v-model:value="form.dailyGoalQs" :min="0" :max="100000" :step="5" :precision="0" clearable placeholder="如：60" class="pc-full-ctrl" />
              </NFormItem>
              <NFormItem label="备考科目（来自科目管理）" class="pc-span2">
                <NSelect v-model:value="form.subjects" :options="subjectOptions" :render-label="renderSubjectOption" multiple filterable clearable placeholder="选择当前备考科目（可多选）" />
              </NFormItem>
            </div>
          </NForm>
        </section>

        <!-- 5 账号安全 -->
        <section ref="passwordCardRef" class="paper-card pc-card" :style="mustChangeMode ? 'grid-column: 1 / -1; max-width: 620px; margin: 0 auto; width: 100%' : ''">
          <div class="pc-card-head">
            <AppIcon name="Lock" :size="17" />
            <div><div class="pc-card-title">账号安全 · 修改登录密码</div><div class="pc-card-sub">新密码需 8–64 位且含字母和数字；改密成功后需重新登录</div></div>
          </div>
          <NForm label-placement="top" class="pc-form" @submit.prevent>
            <div class="pc-field-grid">
              <NFormItem label="当前登录密码" class="pc-span2">
                <NInput ref="pwdInputRef" v-model:value="pwd.oldPwd" type="password" show-password-on="click" placeholder="输入当前正在使用的密码" :input-props="{ autocomplete: 'current-password', name: 'profileCurrentPassword' }" />
              </NFormItem>
              <NFormItem label="新密码" :validation-status="pwdNewFeedback ? 'error' : undefined" :feedback="pwdNewFeedback || '8–64 位，需同时包含字母和数字'">
                <NInput v-model:value="pwd.newPwd" type="password" show-password-on="click" placeholder="8–64 位，含字母和数字" :input-props="{ autocomplete: 'new-password', name: 'profileNewPassword' }" />
              </NFormItem>
              <NFormItem label="确认新密码" :validation-status="pwd.confirmPwd && pwd.confirmPwd !== pwd.newPwd ? 'error' : undefined" :feedback="pwd.confirmPwd && pwd.confirmPwd !== pwd.newPwd ? '两次输入的新密码不一致' : undefined">
                <NInput v-model:value="pwd.confirmPwd" type="password" show-password-on="click" placeholder="再次输入新密码" @keydown.enter="changePassword" :input-props="{ autocomplete: 'new-password', name: 'profileConfirmPassword' }" />
              </NFormItem>
            </div>
            <div class="pc-pwd-foot">
              <span class="muted-sm">浏览器可能会将密码框识别为登录表单，属正常浏览器行为，不会自动提交。</span>
              <NButton type="primary" secondary :loading="savingPwd" @click="changePassword">确认改密</NButton>
            </div>
          </NForm>
        </section>

        <!-- 5.1 账号注销 -->
        <section v-if="!mustChangeMode" class="paper-card pc-card pc-danger-card">
          <div class="pc-card-head pc-danger-head">
            <AppIcon name="AlertTriangle" :size="17" />
            <div>
              <div class="pc-card-title">注销账号</div>
              <div class="pc-card-sub">注销将彻底清除你的全部私有数据，且无法恢复</div>
            </div>
          </div>

          <NAlert v-if="cancelInfo.requested" type="warning" :bordered="false" class="pc-cancel-alert">
            <template #header>注销申请已提交，冷静期内可随时撤销</template>
            生效时间 <b>{{ cancelEffectiveText }}</b>（约剩 {{ cancelRemainText }}）。到期后账号与全部私有数据将被自动清除；
            你已发布的共享题库包会被撤回并归档，其他同学已引入的副本不受影响。
          </NAlert>

          <ul class="pc-cancel-list">
            <li>私有题目、自建题库、视图与标签、笔记、收藏、错题与答题记录、学习流水、导出报告、AI 会话与密钥等将被逐表删除。</li>
            <li>已发布的共享题库包：撤回并归档，包内容与资产保留给已引入者，作者署名置为「已注销用户」。</li>
            <li>冷静期由管理员配置（当前 <b>{{ cancelInfo.coolingDays }}</b> 天，0 表示提交后立即注销）。</li>
          </ul>

          <div class="pc-cancel-actions">
            <template v-if="cancelInfo.requested">
              <NButton type="primary" :loading="revokeSubmitting" @click="revokeCancel">撤销注销申请</NButton>
              <span class="muted-sm">撤销后账号立即恢复正常，数据保持原样。</span>
            </template>
            <template v-else>
              <NButton type="error" secondary @click="openCancelModal">申请注销账号</NButton>
              <span class="muted-sm">需再次输入登录密码确认。</span>
            </template>
          </div>
        </section>

        <!-- 6 偏好与快捷入口 + 高级扩展 -->
        <section v-if="!mustChangeMode" class="paper-card pc-card">
          <div class="pc-card-head">
            <AppIcon name="Compass" :size="17" />
            <div><div class="pc-card-title">偏好与常用入口</div><div class="pc-card-sub">主题外观、AI 密钥与个人资产一键直达</div></div>
          </div>
          <div class="pc-quick-grid">
            <button v-for="q in quickLinks" :key="q.title" type="button" class="pc-quick-item" @click="router.push(q.to)">
              <span class="pc-q-icon"><AppIcon :name="q.icon" :size="17" /></span>
              <span class="pc-q-text"><b>{{ q.title }}</b><small>{{ q.desc }}</small></span>
              <AppIcon name="ChevronRight" :size="14" class="pc-q-arrow" />
            </button>
          </div>

          <NCollapse class="pc-extra-collapse" :default-expanded-names="[]">
            <NCollapseItem title="高级扩展配置（JSON，一般无需修改）" name="extra">
              <p class="muted-sm" style="margin:0 0 8px">保留档案中的其它自定义键值（对象格式 JSON；考试天数已在上方单独设置），留空即清空。</p>
              <NInput v-model:value="extraText" type="textarea" :autosize="{ minRows: 2, maxRows: 6 }" placeholder='例如 {"跨考": true}' :input-props="{ autocomplete: 'off' }" />
              <div v-if="extraLiveError || extraError" class="pc-extra-err">{{ extraError || extraLiveError }}</div>
            </NCollapseItem>
          </NCollapse>
        </section>

        <!-- 7 我的权限：当前账号实际持有的能力清单（登录即可读，只读） -->
        <section v-if="!mustChangeMode" class="paper-card pc-card pc-span2">
          <div class="pc-card-head">
            <AppIcon name="ShieldCheck" :size="17" />
            <div>
              <div class="pc-card-title">我的权限</div>
              <div class="pc-card-sub">当前账号实际持有的权限；点击右侧「能力详情」查看可以做什么、不包含什么</div>
            </div>
            <NTag size="small" type="info" :bordered="false" class="mp-count-tag">{{ myPermCount }} 项</NTag>
          </div>

          <NAlert v-if="auth.isAdmin" type="warning" :bordered="false" style="margin-bottom:12px">
            系统管理员（所有者）账号隐式持有全部权限，下方为完整能力清单；权限变更请由管理员在「系统治理 → 角色权限矩阵」中调整。
          </NAlert>

          <div v-if="myPermGroups.length" class="mp-groups">
            <div v-for="g in myPermGroups" :key="g.group" class="mp-group">
              <div class="mp-group-title">{{ g.group }}<span>{{ g.list.length }}</span></div>
              <div class="mp-list">
                <div v-for="p in g.list" :key="p.code" class="mp-item">
                  <div class="mp-item-main">
                    <span class="mp-label">{{ p.label || permissionLabel(p.code) }}</span>
                    <span class="mp-code">{{ p.code }}</span>
                    <span v-if="p.descr" class="mp-descr">{{ p.descr }}</span>
                  </div>
                  <PermissionCapability :perm="p" mode="popover" />
                </div>
              </div>
            </div>
          </div>
          <NEmpty v-else description="暂未获取到权限清单，可稍后刷新页面" style="padding:18px 0" />
        </section>
      </div>
    </NSpin>

    <!-- 注销申请确认：二次输入登录密码 + 明确知悉不可恢复 -->
    <NModal v-model:show="showCancelModal" preset="card" title="确认申请注销账号" style="max-width:520px"
            :mask-closable="!cancelSubmitting" :closable="!cancelSubmitting">
      <NAlert type="error" :bordered="false" style="margin-bottom:14px">
        注销 {{ cancelInfo.coolingDays > 0 ? `将在 ${cancelInfo.coolingDays} 天冷静期后生效` : '将立即生效' }}，
        届时你的私有题目、题库、笔记、收藏、学习记录等数据会被彻底清除且无法恢复。
      </NAlert>
      <NForm label-placement="top">
        <NFormItem label="登录密码">
          <NInput v-model:value="cancelPwd" type="password" show-password-on="click" placeholder="输入当前登录密码以确认身份"
                  :input-props="{ autocomplete: 'current-password' }" @keydown.enter="submitCancel" />
        </NFormItem>
        <NFormItem :show-label="false">
          <NCheckbox v-model:checked="cancelAck">我已了解注销后数据不可恢复，并确认继续</NCheckbox>
        </NFormItem>
      </NForm>
      <template #footer>
        <div style="display:flex; justify-content:flex-end; gap:8px">
          <NButton secondary :disabled="cancelSubmitting" @click="showCancelModal = false">再想想</NButton>
          <NButton type="error" :loading="cancelSubmitting" @click="submitCancel">确认申请注销</NButton>
        </div>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.pc-wrap { max-width: 1440px; }
.pc-head-actions { display: flex; align-items: center; gap: 8px; }

.pc-danger-card { border-color: rgba(208, 48, 80, .28); }
.pc-danger-head { color: #d03050; }
.pc-cancel-alert { margin-bottom: 12px; }
.pc-cancel-list { margin: 0 0 12px; padding-left: 18px; font-size: 12.5px; line-height: 1.9; color: var(--ink-secondary); }
.pc-cancel-actions { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-top: auto; }

.pc-banner {
  display: flex; justify-content: space-between; align-items: stretch; gap: 24px;
  padding: 24px 26px; margin-bottom: 18px; position: relative; overflow: hidden;
  background: linear-gradient(120deg, var(--brand-soft) 0%, var(--paper-card) 46%, var(--paper-card) 100%);
  border-color: var(--brand-border);
}
.pc-banner-left { display: flex; align-items: center; gap: 18px; min-width: 0; flex: 1; }
.pc-avatar-uploader { flex-shrink: 0; width: auto; }
.pc-avatar-uploader :deep(.n-upload-trigger) { display: inline-block; }
.pc-avatar-col { display: flex; flex-direction: column; align-items: center; gap: 7px; flex-shrink: 0; }
.pc-avatar-wrap { position: relative; width: 76px; height: 76px; border-radius: 50%; overflow: hidden; cursor: pointer; }
.pc-avatar { flex-shrink: 0; font-size: 28px; box-shadow: 0 6px 18px rgba(20, 50, 45, .15); width: 100%; height: 100%; }
.pc-avatar-mask { position: absolute; inset: 0; display: flex; align-items: center; justify-content: center; background: rgba(15, 30, 28, .45); color: #fff; font-size: 12px; font-weight: 600; opacity: 0; transition: opacity .18s; }
.pc-avatar-wrap:hover .pc-avatar-mask { opacity: 1; }
.pc-avatar-ops { display: flex; gap: 6px; font-size: 11px; line-height: 1; align-items: center; white-space: nowrap; }
.pc-avatar-change { color: var(--brand); font-weight: 600; cursor: pointer; }
.pc-avatar-reset { color: var(--ink-muted); cursor: pointer; padding-left: 6px; border-left: 1px solid var(--border-soft); }
.pc-avatar-reset:hover { color: #d03050; }
.pc-id-block { min-width: 0; display: flex; flex-direction: column; gap: 8px; }
.pc-name-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.pc-nickname { font-size: 23px; font-weight: 700; color: var(--ink-primary); letter-spacing: .5px; font-family: var(--font-serif); }
.pc-id-meta { display: flex; flex-wrap: wrap; gap: 6px 18px; font-size: 13px; color: var(--ink-secondary); }
.pc-prep { color: var(--brand); font-weight: 600; }
.pc-target-line { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; color: var(--brand); font-weight: 600; cursor: pointer; width: fit-content; padding: 3px 10px; border-radius: 8px; background: var(--brand-soft); }
.pc-target-line:hover { filter: brightness(1.1); }

.pc-banner-right { display: flex; flex-direction: column; align-items: stretch; justify-content: space-between; gap: 12px; width: min(340px, 100%); flex-shrink: 0; }
.pc-exam-box { background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 12px; padding: 12px 16px; box-shadow: var(--shadow-paper); }
.pc-exam-top { display: flex; align-items: center; justify-content: space-between; margin-bottom: 4px; }
.pc-exam-label { font-size: 12px; color: var(--ink-muted); }
.pc-exam-headline { font-size: 21px; font-weight: 700; color: var(--ink-primary); line-height: 1.35; }
.pc-exam-box.is-future .pc-exam-headline, .pc-exam-box.is-today .pc-exam-headline { color: var(--brand); }
.pc-exam-box.is-past .pc-exam-headline { color: var(--ink-secondary); }
.pc-exam-sub { font-size: 12px; color: var(--ink-muted); margin-top: 4px; line-height: 1.5; }
.pc-banner-btns { display: flex; justify-content: flex-end; gap: 8px; }

.pc-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 480px), 1fr)); gap: 18px; }
.pc-card { padding: 20px 22px 18px; display: flex; flex-direction: column; scroll-margin-top: 80px; min-width: 0; }
.pc-card-head { display: flex; align-items: flex-start; gap: 10px; margin-bottom: 14px; color: var(--brand); }
.pc-card-title { font-size: 15.5px; font-weight: 700; color: var(--ink-primary); }
.pc-card-sub { font-size: 12px; color: var(--ink-muted); margin-top: 3px; }
.pc-form { flex: 1; }
.pc-field-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 230px), 1fr)); column-gap: 16px; row-gap: 2px; }
.pc-span2 { grid-column: 1 / -1; }
.pc-full-ctrl { width: 100%; min-width: 0; }
.pc-exam-range {
  margin: 0 0 14px; padding: 8px 12px; border-radius: 8px;
  background: var(--paper-bg-soft); border: 1px solid var(--border-soft);
  color: var(--ink-secondary); font-size: 12.5px; line-height: 1.5;
}

.pc-acct-meta { margin-top: 10px; padding-top: 12px; border-top: 1px dashed var(--border-soft); display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 220px), 1fr)); gap: 8px 16px; }
.pc-am-item { display: flex; align-items: center; justify-content: space-between; font-size: 12px; background: var(--paper-bg-soft); padding: 7px 10px; border-radius: 8px; gap: 8px; }
.pc-am-k { color: var(--ink-muted); flex-shrink: 0; }
.pc-am-v { color: var(--ink-secondary); font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.pc-pwd-foot { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; margin-top: 4px; }
.pc-pwd-foot .muted-sm { font-size: 11.5px; }

.pc-quick-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 200px), 1fr)); gap: 10px; flex: 1; }
.pc-quick-item {
  display: flex; align-items: center; gap: 10px; text-align: left; padding: 11px 12px;
  border-radius: 10px; border: 1px solid var(--border-soft); background: var(--paper-bg-soft);
  cursor: pointer; transition: border-color .16s, background .16s, transform .16s; color: var(--ink-primary); font-family: inherit;
}
.pc-quick-item:hover { border-color: var(--brand-border); background: var(--brand-soft); transform: translateY(-1px); }
.pc-q-icon { width: 32px; height: 32px; border-radius: 8px; display: flex; align-items: center; justify-content: center; background: var(--paper-card); color: var(--brand); flex-shrink: 0; }
.pc-q-text { display: flex; flex-direction: column; gap: 2px; min-width: 0; flex: 1; }
.pc-q-text b { font-size: 13px; font-weight: 600; }
.pc-q-text small { font-size: 11px; color: var(--ink-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pc-q-arrow { color: var(--ink-muted); flex-shrink: 0; }

.pc-extra-collapse { margin-top: 12px; }
.pc-extra-err { color: var(--st-wrong-text); font-size: 12px; margin-top: 6px; }

@media (max-width: 1100px) {
  .pc-banner { flex-direction: column; }
  .pc-banner-right { width: 100%; }
  .pc-grid { grid-template-columns: 1fr; }
}
@media (max-width: 640px) {
  .pc-field-grid, .pc-quick-grid, .pc-acct-meta { grid-template-columns: 1fr; }
  .pc-span2 { grid-column: 1 / -1; }
}

.mp-count-tag { margin-left: auto; flex-shrink: 0; }
.mp-groups { display: flex; flex-direction: column; gap: 14px; }
.mp-group-title {
  display: flex; align-items: center; gap: 8px;
  font-size: 13px; font-weight: 700; color: var(--ink-primary);
  margin-bottom: 8px; padding-left: 9px; border-left: 3px solid var(--brand);
}
.mp-group-title span { font-size: 11px; font-weight: 500; color: var(--ink-muted); }
.mp-list { display: flex; flex-direction: column; gap: 7px; }
.mp-item {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 10px;
  padding: 9px 12px; border: 1px solid var(--border-soft); border-radius: 9px;
  background: var(--paper-bg-soft);
}
.mp-item-main { display: flex; align-items: baseline; flex-wrap: wrap; gap: 4px 8px; min-width: 0; flex: 1; }
.mp-label { font-size: 13px; font-weight: 600; color: var(--ink-primary); }
.mp-code { font-size: 10.5px; color: var(--ink-secondary); font-family: Consolas, 'Courier New', monospace; }
.mp-descr { flex-basis: 100%; font-size: 12px; color: var(--ink-muted); line-height: 1.55; }
.mp-item :deep(.perm-cap-trigger) { margin-top: 1px; }
@media (max-width: 640px) {
  .mp-item { flex-direction: column; gap: 6px; }
}
</style>
