<script setup lang="ts">
import { computed, nextTick, onUnmounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NForm, NFormItem, NInput, NButton, NAlert, NTabs, NTab, NPopover, NSpin, useMessage } from 'naive-ui'
import { useAuthStore } from '@/stores/auth'
import { useThemeStore, LIGHT_PRESETS, DARK_PRESETS } from '@/stores/theme'
import { authApi } from '@/api'
import AppIcon from '@/components/AppIcon.vue'

type AuthMode = 'login' | 'register'
type AvailabilityState = 'idle' | 'invalid' | 'checking' | 'available' | 'unavailable' | 'unknown'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()
const theme = useThemeStore()
const message = useMessage()

const mode = computed<AuthMode>(() => route.name === 'register' ? 'register' : 'login')
const loading = ref(false)
const formError = ref('')
const submitAttempted = ref(false)
const capsLock = ref(false)
const passwordFocused = ref(false)
const skinPopoverOpen = ref(false)
const skinGroups = [
  { key: 'light', title: '明色主题', items: LIGHT_PRESETS },
  { key: 'dark', title: '暗夜主题', items: DARK_PRESETS },
]

const loginForm = reactive({ username: '', password: '' })
const regForm = reactive({ username: '', displayName: '', password: '', confirmPassword: '' })
const touched = reactive({ username: false, displayName: false, password: false, confirmPassword: false })
const serverUsernameError = ref('')

const usernameInputRef = ref<any>(null)
const displayNameInputRef = ref<any>(null)
const passwordInputRef = ref<any>(null)
const confirmPasswordInputRef = ref<any>(null)
const loginPasswordRef = ref<any>(null)

function chooseTheme(key: string) {
  theme.usePreset(key)
  skinPopoverOpen.value = false
}

function safeRedirect(raw: unknown): string {
  if (typeof raw !== 'string' || !raw.startsWith('/') || raw.startsWith('//')) return '/'
  return raw
}

function switchMode(target: AuthMode) {
  if (target === mode.value || loading.value) return
  const query = route.query.redirect ? { redirect: String(route.query.redirect) } : {}
  router.push({ path: target === 'register' ? '/register' : '/login', query })
}

watch(mode, (next, prev) => {
  if (next === prev) return
  cancelAvailability()
  if (next !== 'register') {
    availabilityState.value = 'idle'
    availabilityMessage.value = ''
  }
  formError.value = ''
  submitAttempted.value = false
  capsLock.value = false
  if (next === 'register') {
    if (!regForm.username) regForm.username = loginForm.username.trim()
  } else {
    loginForm.username = regForm.username.trim()
    regForm.password = ''
    regForm.confirmPassword = ''
  }
  nextTick(() => usernameInputRef.value?.focus?.())
})

function localUsernameError(raw: string): string {
  const value = raw.trim()
  if (!value) return '请输入用户名'
  if (!/^[\u4e00-\u9fa5A-Za-z0-9_-]{3,24}$/.test(value)) {
    return '用户名需为 3–24 位中文、字母、数字、下划线或短横线'
  }
  return ''
}

function localDisplayNameError(raw: string): string {
  if (!raw.trim()) return ''
  if ([...raw.trim()].length > 24) return '昵称最多 24 个字符'
  if (/[\u0000-\u001f\u007f]/.test(raw)) return '昵称不能包含换行或控制字符'
  return ''
}

const COMMON_WEAK = new Set(['12345678', '123456789', '1234567890', 'password', 'password1', 'qwertyui', 'qwerty123', '11111111', '88888888', '00000000', 'iloveyou', 'admin123', 'abc12345', '1q2w3e4r', '1qaz2wsx'])
function localPasswordError(pw: string): string {
  if (!pw) return '请设置登录密码'
  const len = [...pw].length
  if (len < 8 || len > 64 || new TextEncoder().encode(pw).length > 72) return '密码需为 8–64 位（字符总字节不超过 72）'
  if (/^\s|\s$/.test(pw)) return '密码首尾不能包含空格'
  if (!/[a-zA-Z\p{L}]/u.test(pw) || !/\p{N}/u.test(pw)) return '密码需同时包含字母和数字'
  if (COMMON_WEAK.has(pw.toLowerCase())) return '密码过于常见，请换一组更不容易猜到的组合'
  return ''
}

const passwordError = computed(() => {
  if (!submitAttempted.value && !touched.password) return ''
  return localPasswordError(regForm.password)
})
const displayNameError = computed(() => {
  if (!submitAttempted.value && !touched.displayName) return ''
  return localDisplayNameError(regForm.displayName)
})
const confirmPasswordError = computed(() => {
  if (!submitAttempted.value && !touched.confirmPassword) return ''
  if (!regForm.confirmPassword) return '请再次输入密码确认'
  return regForm.password === regForm.confirmPassword ? '' : '两次输入的密码不一致'
})
const usernameError = computed(() => {
  if (mode.value !== 'register') return ''
  if (serverUsernameError.value) return serverUsernameError.value
  if (availabilityState.value === 'unavailable') return availabilityMessage.value || '该用户名已被使用'
  if (submitAttempted.value || touched.username) return localUsernameError(regForm.username)
  return ''
})

const availabilityState = ref<AvailabilityState>('idle')
const availabilityMessage = ref('')
const checkedUsername = ref('')
let availabilityTimer: ReturnType<typeof setTimeout> | null = null
let availabilityAbort: AbortController | null = null
let availabilitySeq = 0

function cancelAvailability() {
  if (availabilityTimer) clearTimeout(availabilityTimer)
  availabilityTimer = null
  availabilityAbort?.abort()
  availabilityAbort = null
  availabilitySeq += 1
}

async function runUsernameCheck(target: string) {
  const seq = availabilitySeq
  availabilityAbort?.abort()
  const controller = new AbortController()
  availabilityAbort = controller
  availabilityState.value = 'checking'
  availabilityMessage.value = '正在核对用户名是否可用…'
  try {
    const res = await authApi.usernameAvailability(target, controller.signal)
    if (seq !== availabilitySeq || target !== regForm.username.trim()) return
    checkedUsername.value = target
    availabilityState.value = res.available ? 'available' : 'unavailable'
    availabilityMessage.value = res.message
  } catch (e: any) {
    if (controller.signal.aborted || seq !== availabilitySeq) return
    availabilityState.value = 'unknown'
    availabilityMessage.value = '暂时无法在线校验，提交时会再次为你确认'
  }
}

watch(() => regForm.username, (raw) => {
  serverUsernameError.value = ''
  formError.value = ''
  cancelAvailability()
  checkedUsername.value = ''
  const value = raw.trim()
  if (!value) {
    availabilityState.value = 'idle'
    availabilityMessage.value = ''
    return
  }
  const localErr = localUsernameError(value)
  if (localErr) {
    availabilityState.value = 'invalid'
    availabilityMessage.value = localErr
    return
  }
  availabilityState.value = 'checking'
  availabilityMessage.value = '输入停顿后自动检查是否可用…'
  availabilityTimer = setTimeout(() => {
    availabilityTimer = null
    runUsernameCheck(value)
  }, 360)
})

onUnmounted(cancelAvailability)

const usernameFeedback = computed(() => {
  if (usernameError.value) return usernameError.value
  if (availabilityState.value === 'checking') return availabilityMessage.value || '正在检查…'
  if (availabilityState.value === 'available' && checkedUsername.value === regForm.username.trim()) return '用户名可用，可以创建'
  if (availabilityState.value === 'unknown') return availabilityMessage.value
  return '3–24 位中文、字母、数字、下划线或短横线'
})
const usernameStatus = computed<'error' | 'success' | undefined>(() => {
  if (usernameError.value) return 'error'
  if (availabilityState.value === 'available' && checkedUsername.value === regForm.username.trim()) return 'success'
  return undefined
})

const passwordChecks = computed(() => {
  const pw = regForm.password
  const classes = [/[a-z]/.test(pw), /[A-Z]/.test(pw), /\d/.test(pw), /[^a-zA-Z0-9]/.test(pw)].filter(Boolean).length
  return [
    { label: '8–64 位', ok: pw.length >= 8 && pw.length <= 64 },
    { label: '含字母', ok: /[a-zA-Z\p{L}]/u.test(pw) },
    { label: '含数字', ok: /\p{N}/u.test(pw) },
    { label: '更丰富组合', ok: [...pw].length >= 12 || classes >= 3 },
  ]
})
const passwordStrength = computed(() => {
  const pw = regForm.password
  if (!pw) return { score: 0, label: '' }
  if (COMMON_WEAK.has(pw.toLowerCase())) return { score: 1, label: '偏弱' }
  const classes = [/[a-z]/.test(pw), /[A-Z]/.test(pw), /\d/.test(pw), /[^a-zA-Z0-9]/.test(pw)].filter(Boolean).length
  let score = pw.length >= 8 && /[a-zA-Z]/.test(pw) && /\d/.test(pw) ? 2 : 1
  if (pw.length >= 12 || classes >= 3) score = 3
  if (pw.length >= 12 && classes >= 3 && localPasswordError(pw) === '') score = 4
  return { score, label: ['', '偏弱', '适中', '牢固', '极佳'][score] }
})

const leftFeatures = computed(() => mode.value === 'register' ? [
  { icon: 'BookOpen', title: '真题与题库自由研习', desc: '查看开放真题与共享题库，按自己的节奏组卷复习' },
  { icon: 'Target', title: '专属错题与复现档案', desc: '自动创建个人错题库，首刷与复现记录彼此独立' },
  { icon: 'Sparkles', title: '独立学习空间即刻就绪', desc: '预置科目、个人笔记与默认收藏夹，数据按账号隔离' },
] : [
  { icon: 'BookOpen', title: '题库纯净 · 归属清晰', desc: '公共研习与个人私有题库分层管理，互不干扰' },
  { icon: 'Target', title: '首刷复现 · 精准复盘', desc: '错题池四态流转与历史档案完整保留' },
  { icon: 'Sparkles', title: '纸墨视图 · 自在书写', desc: 'Markdown 题干支持公式、多图与手绘解析' },
])

function errorText(err: unknown, fallback: string): string {
  const anyErr = err as any
  return anyErr?.response?.data?.message || anyErr?.message || fallback
}

async function doLogin() {
  if (loading.value) return
  formError.value = ''
  const username = loginForm.username.trim()
  const password = loginForm.password
  if (!username || !password) {
    formError.value = '请输入用户名和密码'
    nextTick(() => (username ? loginPasswordRef : usernameInputRef).value?.focus?.())
    return
  }
  loading.value = true
  try {
    await auth.login(username, password)
    message.success(`欢迎回来，${auth.user?.displayName || username}`)
    await router.push(safeRedirect(route.query.redirect))
  } catch (err) {
    formError.value = errorText(err, '登录失败，请稍后再试')
  } finally {
    loading.value = false
  }
}

function focusRegisterFirstError() {
  nextTick(() => {
    if (usernameError.value || localUsernameError(regForm.username)) usernameInputRef.value?.focus?.()
    else if (displayNameError.value) displayNameInputRef.value?.focus?.()
    else if (passwordError.value || localPasswordError(regForm.password)) passwordInputRef.value?.focus?.()
    else confirmPasswordInputRef.value?.focus?.()
  })
}

async function doRegister() {
  if (loading.value) return
  formError.value = ''
  serverUsernameError.value = ''
  submitAttempted.value = true
  touched.username = true
  touched.displayName = true
  touched.password = true
  touched.confirmPassword = true

  const username = regForm.username.trim()
  const password = regForm.password
  if (localUsernameError(username) || localDisplayNameError(regForm.displayName) ||
      localPasswordError(password) || !regForm.confirmPassword || password !== regForm.confirmPassword) {
    focusRegisterFirstError()
    return
  }
  if (availabilityState.value === 'unavailable' && checkedUsername.value === username) {
    focusRegisterFirstError()
    return
  }

  loading.value = true
  try {
    const displayName = regForm.displayName.trim() || username
    await auth.register({ username, displayName, password, confirmPassword: regForm.confirmPassword })
    message.success(`书斋已就绪，欢迎你，${displayName}`)
    await router.push(safeRedirect(route.query.redirect))
  } catch (err) {
    const msg = errorText(err, '注册暂时未完成，请稍后再试')
    formError.value = msg
    if (msg.includes('用户名')) {
      cancelAvailability()
      serverUsernameError.value = msg
      availabilityState.value = 'unavailable'
      availabilityMessage.value = msg
    }
    focusRegisterFirstError()
  } finally {
    loading.value = false
  }
}

function onPasswordKey(e: KeyboardEvent) {
  if (typeof e.getModifierState === 'function') capsLock.value = e.getModifierState('CapsLock')
}
</script>

<template>
  <div class="login-page">
    <div class="paper-orb paper-orb-a" aria-hidden="true"></div>
    <div class="paper-orb paper-orb-b" aria-hidden="true"></div>

    <main class="login-card paper-card" :class="{ 'is-register': mode === 'register' }">
      <section class="login-left">
        <div>
          <div class="brand-row">
            <span class="brand-seal">研</span>
            <div>
              <div class="brand-name">考研书斋</div>
              <div class="brand-sub">KAOYAN STUDIO · 纸墨题解研习所</div>
            </div>
          </div>
          <Transition name="quote-fade" mode="out-in">
            <div :key="mode" class="quote-block">
              <p class="login-quote">{{ mode === 'login' ? '「温故而知新，可以为师矣。」' : '「不积跬步，无以至千里。」' }}</p>
              <p class="quote-sub">{{ mode === 'login' ? '把每一道错题，磨成下一次的笃定。' : '从今天起，为自己留一方安静的备考书桌。' }}</p>
            </div>
          </Transition>
          <ul class="login-features">
            <li v-for="item in leftFeatures" :key="item.title">
              <span class="feature-icon"><AppIcon :name="item.icon" :size="17" /></span>
              <div>
                <strong>{{ item.title }}</strong>
                <span>{{ item.desc }}</span>
              </div>
            </li>
          </ul>
        </div>
        <div class="rail-foot">
          <AppIcon name="Shield" :size="14" />
          <span>账号数据彼此独立 · 个人档案安全归属</span>
        </div>
        <span class="rail-watermark" aria-hidden="true">书</span>
      </section>

      <section class="login-right">
        <div class="right-toolbar">
          <span class="toolbar-caption">{{ mode === 'login' ? '登录你的学习档案' : '新账号默认开通考生权限' }}</span>
          <div class="toolbar-actions">
            <NPopover v-model:show="skinPopoverOpen" trigger="click" placement="bottom-end" :width="248">
              <template #trigger>
                <NButton quaternary size="small" class="theme-entry" title="选择书斋主题（明暗与配色随主题统一切换）" aria-label="选择书斋主题">
                  <template #icon><AppIcon name="Palette" :size="16" /></template>
                  {{ theme.preset.name }}
                </NButton>
              </template>
              <div class="skin-popover">
                <div class="skin-popover-title">书斋主题</div>
                <div class="skin-popover-sub">配色与明暗随主题统一设定 · 共 {{ LIGHT_PRESETS.length + DARK_PRESETS.length }} 套</div>
                <div class="skin-scroll">
                  <template v-for="g in skinGroups" :key="g.key">
                    <div class="skin-group-title">{{ g.title }} · {{ g.items.length }} 套</div>
                    <button
                      v-for="p in g.items"
                      :key="p.key"
                      type="button"
                      class="skin-option"
                      :class="{ active: theme.presetKey === p.key }"
                      @click="chooseTheme(p.key)"
                    >
                      <span class="skin-dot" :style="{ background: p.railBg, boxShadow: `inset 0 0 0 4px ${p.card}` }"></span>
                      <span class="skin-name">{{ p.name }}</span>
                      <span class="skin-desc">{{ p.dark ? '暗夜' : '明色' }}</span>
                      <AppIcon v-if="theme.presetKey === p.key" name="Check" :size="14" />
                    </button>
                  </template>
                </div>
              </div>
            </NPopover>
          </div>
        </div>

        <NTabs :value="mode" type="segment" class="auth-mode-tabs" :tabs-padding="0" @update:value="(v: string | number) => switchMode(v as AuthMode)">
          <NTab name="login">登录书斋</NTab>
          <NTab name="register">注册账号</NTab>
        </NTabs>

        <Transition name="pane-fade" mode="out-in">
          <div :key="mode" class="form-pane">
            <div class="heading-block">
              <h2 class="login-title">{{ mode === 'login' ? '欢迎回来' : '开辟你的书斋' }}</h2>
              <p class="login-subtitle">{{ mode === 'login' ? '继续你的刷题、复盘与错题复现之旅' : '一分钟创建账号，专属学习空间立即生效' }}</p>
            </div>

            <NAlert v-if="formError" type="error" :bordered="true" class="auth-alert" closable @close="formError = ''">
              {{ formError }}
            </NAlert>

            <NForm v-if="mode === 'login'" class="login-form" label-placement="top" size="large" @submit.prevent="doLogin">
              <NFormItem label="用户名">
                <NInput
                  ref="usernameInputRef"
                  v-model:value="loginForm.username"
                  :input-props="{ autocomplete: 'username', name: 'username', maxlength: 48 }"
                  placeholder="输入用户名"
                  size="large"
                  autofocus
                  @input="formError = ''"
                  @keyup.enter="doLogin"
                >
                  <template #prefix><AppIcon name="Users" :size="16" /></template>
                </NInput>
              </NFormItem>
              <NFormItem label="密码">
                <NInput
                  ref="loginPasswordRef"
                  v-model:value="loginForm.password"
                  type="password"
                  show-password-on="click"
                  :input-props="{ autocomplete: 'current-password', name: 'password', maxlength: 72 }"
                  placeholder="输入密码"
                  size="large"
                  @input="formError = ''"
                  @keyup.enter="doLogin"
                >
                  <template #prefix><AppIcon name="Lock" :size="16" /></template>
                </NInput>
              </NFormItem>
              <NButton type="primary" block size="large" :loading="loading" class="submit-btn" attr-type="submit" @click="doLogin">
                进入书斋
                <template #icon><AppIcon name="ChevronRight" :size="17" /></template>
              </NButton>
              <div class="switch-hint">
                还没有书斋账号？
                <NButton text type="primary" size="small" :disabled="loading" @click="switchMode('register')">立即注册<template #icon><AppIcon name="ChevronRight" :size="14" /></template></NButton>
              </div>
            </NForm>

            <NForm v-else class="register-form" label-placement="top" size="large" @submit.prevent="doRegister">
              <NFormItem label="用户名" :feedback="usernameFeedback" :validation-status="usernameStatus">
                <NInput
                  ref="usernameInputRef"
                  v-model:value="regForm.username"
                  :input-props="{ autocomplete: 'username', name: 'new-username', maxlength: 24 }"
                  placeholder="给自己取一个书斋用户名"
                  size="large"
                  :disabled="loading"
                  @blur="touched.username = true"
                  @keyup.enter="doRegister"
                >
                  <template #prefix><AppIcon name="Users" :size="16" /></template>
                  <template #suffix>
                    <NSpin v-if="availabilityState === 'checking'" :size="15" />
                    <span v-else-if="usernameStatus === 'success'" class="status-icon is-ok"><AppIcon name="CircleCheck" :size="16" /></span>
                    <span v-else-if="usernameStatus === 'error'" class="status-icon is-error"><AppIcon name="CircleX" :size="16" /></span>
                  </template>
                </NInput>
              </NFormItem>

              <NFormItem label="昵称（可选）" :feedback="displayNameError || undefined" :validation-status="displayNameError ? 'error' : undefined">
                <NInput
                  ref="displayNameInputRef"
                  v-model:value="regForm.displayName"
                  :input-props="{ autocomplete: 'nickname', name: 'displayName', maxlength: 24 }"
                  placeholder="默认使用用户名，可在个人中心修改"
                  size="large"
                  :disabled="loading"
                  @blur="touched.displayName = true"
                  @input="formError = ''"
                  @keyup.enter="doRegister"
                >
                  <template #prefix><AppIcon name="SquarePen" :size="16" /></template>
                  <template #suffix>
                    <span v-if="regForm.displayName" class="char-count">{{ [...regForm.displayName.trim()].length }}/24</span>
                  </template>
                </NInput>
              </NFormItem>

              <div class="password-group">
                <NFormItem label="登录密码" :feedback="passwordError || undefined" :validation-status="passwordError ? 'error' : undefined">
                  <NInput
                    ref="passwordInputRef"
                    v-model:value="regForm.password"
                    type="password"
                    show-password-on="click"
                    :input-props="{ autocomplete: 'new-password', name: 'new-password', maxlength: 64 }"
                    placeholder="设置 8–64 位密码，建议字母与数字组合"
                    size="large"
                    :disabled="loading"
                    @focus="passwordFocused = true"
                    @blur="passwordFocused = false; touched.password = true"
                    @keydown="onPasswordKey"
                    @keyup="onPasswordKey"
                    @input="formError = ''"
                    @keyup.enter="doRegister"
                  >
                    <template #prefix><AppIcon name="Lock" :size="16" /></template>
                  </NInput>
                </NFormItem>
                <div v-show="passwordFocused || regForm.password" class="password-meter">
                  <div class="meter-top">
                    <div class="meter-bars" aria-hidden="true">
                      <span v-for="n in 4" :key="n" class="meter-bar" :class="{ on: passwordStrength.score >= n, [`strength-${passwordStrength.score}`]: passwordStrength.score >= n }"></span>
                    </div>
                    <span class="meter-label">密码强度：{{ passwordStrength.label || '待输入' }}</span>
                  </div>
                  <div class="meter-checks">
                    <span v-for="c in passwordChecks" :key="c.label" class="meter-chip" :class="{ ok: c.ok }">
                      <AppIcon v-if="c.ok" name="Check" :size="11" /><span v-else class="chip-dot" aria-hidden="true"></span>{{ c.label }}
                    </span>
                  </div>
                  <div v-if="capsLock" class="caps-hint"><AppIcon name="Info" :size="12" /> 大写锁定（Caps Lock）已开启</div>
                </div>
              </div>

              <NFormItem label="确认密码" :feedback="confirmPasswordError || undefined" :validation-status="confirmPasswordError ? 'error' : undefined">
                <NInput
                  ref="confirmPasswordInputRef"
                  v-model:value="regForm.confirmPassword"
                  type="password"
                  show-password-on="click"
                  :input-props="{ autocomplete: 'new-password', name: 'confirmPassword', maxlength: 64 }"
                  placeholder="再次输入相同密码"
                  size="large"
                  :disabled="loading"
                  @blur="touched.confirmPassword = true"
                  @input="formError = ''"
                  @keyup.enter="doRegister"
                >
                  <template #prefix><AppIcon name="Shield" :size="16" /></template>
                </NInput>
              </NFormItem>

              <NButton type="primary" block size="large" :loading="loading" class="submit-btn register-submit" attr-type="submit" @click="doRegister">
                {{ loading ? '正在准备你的书斋…' : '创建账号并进入书斋' }}
                <template v-if="!loading" #icon><AppIcon name="ChevronRight" :size="17" /></template>
              </NButton>
              <div class="privacy-note">
                <AppIcon name="Shield" :size="12" />
                <span>注册即开通考生角色，自动创建个人错题库与初始科目，无需额外配置</span>
              </div>
              <div class="switch-hint compact">
                已有账号？
                <NButton text type="primary" size="small" :disabled="loading" @click="switchMode('login')">直接登录</NButton>
              </div>
            </NForm>
          </div>
        </Transition>
      </section>
    </main>
    <footer class="page-footnote">温故知新 · 日拱一卒</footer>
  </div>
</template>

<style scoped>
.login-page {
  position: relative;
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 14px;
  padding: 32px 24px 20px;
  overflow-x: hidden;
  background:
    radial-gradient(circle at 12% 12%, var(--brand-soft), transparent 38%),
    radial-gradient(circle at 88% 88%, var(--accent-soft), transparent 36%),
    var(--paper-bg);
}
.paper-orb { position: absolute; border-radius: 50%; filter: blur(2px); pointer-events: none; opacity: .55; }
.paper-orb-a { width: 260px; height: 260px; top: -120px; right: 8%; background: radial-gradient(circle, var(--brand-soft), transparent 70%); }
.paper-orb-b { width: 320px; height: 320px; bottom: -170px; left: 5%; background: radial-gradient(circle, var(--accent-soft), transparent 70%); }

.login-card {
  position: relative;
  z-index: 1;
  display: grid;
  grid-template-columns: .88fr 1.12fr;
  max-width: 980px;
  width: 100%;
  overflow: hidden;
  border-radius: 20px;
  box-shadow: 0 24px 64px rgba(20, 36, 33, .10), 0 4px 16px rgba(20, 36, 33, .05);
  transition: max-width .25s ease;
}
:root[data-theme='dark'] .login-card { box-shadow: 0 28px 72px rgba(0, 0, 0, .38); }

.login-left {
  position: relative;
  overflow: hidden;
  background:
    radial-gradient(circle at 85% 15%, rgba(255,255,255,.08), transparent 34%),
    linear-gradient(160deg, var(--rail-bg) 0%, color-mix(in srgb, var(--rail-bg) 88%, #000) 100%);
  color: #f4efe5;
  padding: 44px 36px 30px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  min-height: 610px;
}
.brand-row { position: relative; z-index: 1; display: flex; align-items: center; gap: 14px; }
.brand-seal {
  width: 50px; height: 50px; display: inline-flex; align-items: center; justify-content: center;
  background: var(--accent); color: var(--accent-ink); font-family: var(--font-serif); font-size: 27px; font-weight: 800;
  border-radius: 12px; box-shadow: 0 0 0 4px rgba(255,255,255,.06); flex-shrink: 0;
}
.brand-name { font-family: var(--font-serif); font-size: 25px; font-weight: 700; letter-spacing: 3px; }
.brand-sub { font-size: 10.5px; letter-spacing: .8px; opacity: .68; margin-top: 5px; }
.quote-block { position: relative; z-index: 1; margin-top: 46px; }
.login-quote { font-family: var(--font-serif); font-size: 19px; margin: 0 0 10px; letter-spacing: .5px; opacity: .96; }
.quote-sub { font-size: 12.5px; margin: 0; color: rgba(244, 239, 229, .66); letter-spacing: .5px; }

.login-features { position: relative; z-index: 1; list-style: none; padding: 0; margin: 36px 0 0; display: grid; gap: 20px; }
.login-features li { display: flex; align-items: flex-start; gap: 12px; }
.feature-icon {
  width: 32px; height: 32px; border-radius: 9px; flex-shrink: 0; display: inline-flex; align-items: center; justify-content: center;
  background: rgba(255,255,255,.09); color: #f4efe5; border: 1px solid rgba(255,255,255,.08);
}
.login-features strong { display: block; font-size: 13px; font-weight: 600; letter-spacing: .4px; }
.login-features li span:not(.feature-icon) { display: block; font-size: 11.5px; line-height: 1.6; color: rgba(244, 239, 229, .64); margin-top: 3px; }

.rail-foot { position: relative; z-index: 1; display: flex; align-items: center; gap: 7px; margin-top: 36px; font-size: 11.5px; color: rgba(244,239,229,.62); }
.rail-watermark { position: absolute; right: -18px; bottom: -56px; font-family: var(--font-serif); font-size: 220px; font-weight: 900; line-height: 1; color: rgba(255,255,255,.035); pointer-events: none; user-select: none; }

.login-right { padding: 24px 42px 30px; background: var(--paper-card); color: var(--ink-primary); min-width: 0; }
.right-toolbar { display: flex; align-items: center; justify-content: space-between; margin-bottom: 16px; min-height: 28px; }
.toolbar-caption { font-size: 12px; color: var(--ink-muted); letter-spacing: .3px; }
.toolbar-actions { display: flex; align-items: center; gap: 2px; }

.auth-mode-tabs { margin-bottom: 22px; }
.auth-mode-tabs :deep(.n-tabs-tab) { justify-content: center; font-weight: 500; letter-spacing: .5px; }
.auth-mode-tabs :deep(.n-tabs-pane-wrapper) { display: none; }

.heading-block { margin-bottom: 18px; }
.login-title { font-family: var(--font-serif); font-size: 27px; margin: 0 0 6px; letter-spacing: 1px; color: var(--ink-primary); }
.login-subtitle { margin: 0; font-size: 13px; color: var(--ink-secondary); }
.auth-alert { margin-bottom: 14px; border-radius: 10px; }

.login-form :deep(.n-form-item) { margin-bottom: 10px; }
.submit-btn { margin-top: 8px; height: 42px; font-weight: 600; letter-spacing: 1px; border-radius: 10px; }
.switch-hint { margin-top: 18px; display: flex; align-items: center; justify-content: center; gap: 4px; font-size: 12.5px; color: var(--ink-secondary); }
.switch-hint.compact { margin-top: 10px; }

.register-form :deep(.n-form-item) { margin-bottom: 4px; }
.login-right :deep(.n-input) {
  --n-color: var(--paper-card) !important;
  --n-color-focus: var(--paper-card) !important;
  --n-color-hover: var(--paper-card-hover) !important;
}
.auth-mode-tabs :deep(.n-tabs-tab--active .n-tabs-tab__label) { font-weight: 600; }
.register-form :deep(.n-form-item-label__text) { font-size: 13px; font-weight: 500; color: var(--ink-primary); }
.register-form :deep(.n-form-item-feedback) { font-size: 11.5px; line-height: 1.45; min-height: 18px; padding-top: 3px; }
.register-form :deep(.n-input .n-input__prefix) { margin-right: 8px; color: var(--ink-muted); }
.status-icon { display: inline-flex; align-items: center; }
.status-icon.is-ok { color: var(--st-right-text); }
.status-icon.is-error { color: var(--st-wrong-text); }
.char-count { font-size: 11px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }

.password-group { position: relative; }
.password-meter {
  margin: 2px 0 10px;
  padding: 9px 11px;
  border-radius: 10px;
  background: var(--paper-bg-soft);
  border: 1px solid var(--border-soft);
}
.meter-top { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.meter-bars { display: grid; grid-template-columns: repeat(4, 1fr); gap: 5px; flex: 1; }
.meter-bar { height: 4px; border-radius: 99px; background: var(--border-soft); transition: background-color .2s ease; }
.meter-bar.on.strength-1 { background: var(--st-wrong-text); }
.meter-bar.on.strength-2 { background: var(--st-part-text); }
.meter-bar.on.strength-3 { background: var(--brand); }
.meter-bar.on.strength-4 { background: var(--st-right-text); }
.meter-label { font-size: 11px; color: var(--ink-secondary); flex-shrink: 0; }
.meter-checks { display: flex; flex-wrap: wrap; gap: 5px 12px; margin-top: 8px; }
.meter-chip { display: inline-flex; align-items: center; gap: 3px; font-size: 11px; color: var(--ink-muted); }
.meter-chip.ok { color: var(--st-right-text); }
.chip-dot { width: 4px; height: 4px; border-radius: 50%; background: currentColor; opacity: .65; margin: 0 3px; }
.caps-hint { display: flex; align-items: center; gap: 4px; margin-top: 6px; font-size: 11px; color: var(--st-part-text); }
.register-submit { margin-top: 6px; }
.privacy-note { display: flex; align-items: flex-start; justify-content: center; gap: 5px; margin-top: 12px; font-size: 11px; line-height: 1.5; color: var(--ink-muted); text-align: center; }
.privacy-note svg { flex-shrink: 0; margin-top: 1px; }

.page-footnote { position: relative; z-index: 1; font-family: var(--font-serif); font-size: 12px; letter-spacing: 3px; color: var(--ink-muted); }

.skin-popover { padding: 2px 0; }
.skin-popover-title { font-size: 12.5px; font-weight: 600; color: var(--ink-primary); padding: 2px 8px 3px; }
.skin-popover-sub { font-size: 11px; color: var(--ink-muted); padding: 0 8px 8px; border-bottom: 1px solid var(--border-soft); margin-bottom: 2px; }
.skin-scroll { max-height: 424px; overflow-y: auto; padding-right: 2px; }
.skin-group-title { font-size: 11px; font-weight: 600; color: var(--ink-muted); letter-spacing: .4px; padding: 7px 8px 4px; }
.skin-scroll .skin-group-title:not(:first-child) { margin-top: 4px; border-top: 1px dashed var(--border-soft); padding-top: 9px; }
.skin-desc { font-size: 10.5px; color: var(--ink-muted); flex-shrink: 0; }
.theme-entry { font-size: 12px; color: var(--ink-secondary); }
.skin-option {
  width: 100%; display: flex; align-items: center; gap: 9px; padding: 8px; border: 0; border-radius: 8px;
  background: transparent; color: var(--ink-primary); cursor: pointer; font-size: 12.5px; text-align: left;
}
.skin-option:hover, .skin-option.active { background: var(--brand-soft); }
.skin-option .skin-name { flex: 1; }
.skin-dot { width: 18px; height: 18px; border-radius: 50%; flex-shrink: 0; }

.pane-fade-enter-active, .pane-fade-leave-active, .quote-fade-enter-active, .quote-fade-leave-active { transition: opacity .18s ease, transform .18s ease; }
.pane-fade-enter-from, .pane-fade-leave-to { opacity: 0; transform: translateY(4px); }
.quote-fade-enter-from, .quote-fade-leave-to { opacity: 0; transform: translateY(3px); }

@media (max-width: 840px) {
  .login-card { grid-template-columns: 1fr; max-width: 540px; }
  .login-left { min-height: 0; padding: 24px 28px 22px; }
  .login-left .quote-block { margin-top: 18px; }
  .login-quote { font-size: 16px; margin-bottom: 4px; }
  .login-features, .rail-foot { display: none; }
  .login-right { padding: 22px 28px 26px; }
}
@media (max-width: 480px) {
  .login-page { padding: 12px 12px 16px; justify-content: flex-start; }
  .login-card { border-radius: 16px; }
  .login-left { padding: 20px 20px 18px; }
  .brand-seal { width: 42px; height: 42px; font-size: 23px; border-radius: 10px; }
  .brand-name { font-size: 22px; }
  .quote-block { display: none; }
  .login-right { padding: 18px 18px 22px; }
  .toolbar-caption { font-size: 11px; }
  .login-title { font-size: 24px; }
  .meter-checks { gap: 5px 8px; }
}
@media (prefers-reduced-motion: reduce) {
  .login-card, .pane-fade-enter-active, .pane-fade-leave-active, .quote-fade-enter-active, .quote-fade-leave-active { transition: none; }
}
</style>
