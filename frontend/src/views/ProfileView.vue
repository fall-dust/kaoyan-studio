<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NCard, NButton, NInput, NSpace, NForm, NFormItem, useMessage } from 'naive-ui'
import { authApi, opsApi } from '@/api'
import { useAuthStore } from '@/stores/auth'

const message = useMessage()
const auth = useAuthStore()

const profile = ref<Record<string, any>>({})
const editableEntries = ref<{ key: string; val: string }[]>([])
const oldPwd = ref('')
const newPwd = ref('')
const savingPwd = ref(false)

onMounted(async () => {
  try {
    const p = await opsApi.profile()
    profile.value = p || {}
    const skip = new Set(['id', 'uid', 'createdAt', 'updatedAt'])
    editableEntries.value = Object.entries(p || {}).filter(([k]) => !skip.has(k)).map(([key, v]) => ({ key, val: v === null || v === undefined ? '' : typeof v === 'object' ? JSON.stringify(v) : String(v) }))
  } catch {}
})

async function saveProfile() {
  const body: any = { ...profile.value }
  for (const e of editableEntries.value) {
    const orig = profile.value[e.key]
    if (orig !== null && typeof orig === 'object') { try { body[e.key] = JSON.parse(e.val) } catch { body[e.key] = e.val } }
    else if (typeof orig === 'number') body[e.key] = Number(e.val)
    else body[e.key] = e.val
  }
  await opsApi.saveProfile(body)
  message.success('个人资料已保存')
}

async function changePassword() {
  if (!oldPwd.value || newPwd.value.length < 4) { message.warning('请填写原密码及至少 4 位的新密码'); return }
  savingPwd.value = true
  try {
    await authApi.changePassword(oldPwd.value, newPwd.value)
    message.success('密码修改成功，下次登录请使用新密码')
    oldPwd.value = ''; newPwd.value = ''
  } catch {} finally { savingPwd.value = false }
}
</script>

<template>
  <div class="page-wrap" style="max-width:1000px">
    <div class="page-head">
      <div>
        <h1 class="page-title">个人中心</h1>
        <div class="page-subtitle">当前账号：{{ auth.user?.username }}（{{ auth.user?.displayName }}）· 角色：{{ (auth.user?.roles || []).join(', ') }}</div>
      </div>
    </div>

    <div style="display:grid; grid-template-columns:1.3fr 1fr; gap:16px">
      <NCard class="paper-card" title="个人学习档案资料" :bordered="false">
        <NForm label-placement="top">
          <NFormItem v-for="item in editableEntries" :key="item.key" :label="item.key">
            <NInput v-model:value="item.val" />
          </NFormItem>
        </NForm>
        <NButton type="primary" @click="saveProfile">保存资料</NButton>
      </NCard>

      <NCard class="paper-card" title="修改登录密码" :bordered="false">
        <NForm label-placement="top">
          <NFormItem label="当前密码"><NInput v-model:value="oldPwd" type="password" show-password-on="click" /></NFormItem>
          <NFormItem label="新密码"><NInput v-model:value="newPwd" type="password" show-password-on="click" /></NFormItem>
        </NForm>
        <NButton type="primary" :loading="savingPwd" @click="changePassword">确认改密</NButton>
      </NCard>
    </div>
  </div>
</template>
