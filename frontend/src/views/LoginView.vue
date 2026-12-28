<script setup lang="ts">
import { ref } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { useMessage, NForm, NFormItem, NInput, NButton } from 'naive-ui'
import { useAuthStore } from '@/stores/auth'
import { useThemeStore } from '@/stores/theme'
import AppIcon from '@/components/AppIcon.vue'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()
const theme = useThemeStore()
const message = useMessage()

const username = ref('')
const password = ref('')
const loading = ref(false)

async function doLogin() {
  if (!username.value.trim() || !password.value) {
    message.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  try {
    await auth.login(username.value.trim(), password.value)
    message.success(`欢迎回来，${auth.user?.displayName || username.value}`)
    router.push(String(route.query.redirect || '/'))
  } catch {
    // 错误信息已由拦截器提示
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page" :style="{ background: theme.dark ? 'var(--paper-bg)' : 'radial-gradient(circle at 20% 20%, #ebe5d8 0, #f5f2ea 45%, #ece6da 100%)' }">
    <div class="login-card paper-card">
      <div class="login-left">
        <div class="brand-row">
          <span class="brand-seal">研</span>
          <div>
            <div class="brand-name">考研书斋</div>
            <div class="brand-sub">Kaoyan Studio · 题库与视图解耦工作台</div>
          </div>
        </div>
        <p class="login-quote">「温故而知新，可以为师矣。」</p>
        <ul class="login-features">
          <li>题库纯净化 · 每卷同名题库与个人私有错题库</li>
          <li>视图自由挂载 · 跨库任选与全链路回撤</li>
          <li>Markdown 笔记式题干 · 多图与公式自由穿插</li>
        </ul>
      </div>
      <div class="login-right">
        <h2 class="login-title">登录书斋</h2>
        <p class="muted" style="margin-bottom:20px">使用你的书斋账号进入个人学习空间</p>
        <NForm @submit.prevent="doLogin">
          <NFormItem label="用户名">
            <NInput v-model:value="username" :input-props="{ autocomplete: 'username' }" placeholder="输入用户名" autofocus size="large" @keyup.enter="doLogin">
              <template #prefix><AppIcon name="Users" :size="16" /></template>
            </NInput>
          </NFormItem>
          <NFormItem label="密码">
            <NInput v-model:value="password" type="password" show-password-on="click" :input-props="{ autocomplete: 'current-password' }" placeholder="输入密码" size="large" @keyup.enter="doLogin">
              <template #prefix><AppIcon name="Lock" :size="16" /></template>
            </NInput>
          </NFormItem>
          <NButton type="primary" block size="large" :loading="loading" @click="doLogin" style="margin-top:8px">
            进入书斋
          </NButton>
        </NForm>
      </div>
    </div>
  </div>
</template>

<style scoped>
.login-page { min-height: 100vh; display: flex; align-items: center; justify-content: center; padding: 24px; }
.login-card { display: grid; grid-template-columns: 1.05fr 1fr; max-width: 880px; width: 100%; overflow: hidden; }
.login-left { background: var(--rail-bg); color: #f4efe5; padding: 44px 38px; }
.brand-row { display: flex; align-items: center; gap: 14px; }
.brand-seal { width: 48px; height: 48px; display: inline-flex; align-items: center; justify-content: center; background: #b54534; color: #fff; font-family: var(--font-serif); font-size: 26px; font-weight: 800; border-radius: 10px; }
.brand-name { font-family: var(--font-serif); font-size: 24px; font-weight: 700; letter-spacing: 2px; }
.brand-sub { font-size: 11.5px; opacity: .78; margin-top: 4px; }
.login-quote { font-family: var(--font-serif); font-size: 17px; margin: 40px 0 20px; opacity: .92; }
.login-features { list-style: none; padding: 0; margin: 0; font-size: 12.5px; line-height: 2.2; opacity: .8; }
.login-right { padding: 44px 40px; background: var(--paper-card); color: var(--ink-primary); }
.login-title { font-family: var(--font-serif); font-size: 26px; margin: 0 0 6px; }
@media (max-width: 720px) { .login-card { grid-template-columns: 1fr; } .login-left { display: none; } }
</style>
