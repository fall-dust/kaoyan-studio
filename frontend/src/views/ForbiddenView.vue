<script setup lang="ts">
import { useRouter, useRoute } from 'vue-router'
import { NButton, NSpace, NResult } from 'naive-ui'

const router = useRouter()
const route = useRoute()
</script>

<template>
  <div class="page-wrap">
    <NResult status="403" title="无权访问该功能" description="当前账号未被授予访问此页面所需的权限，如有需要请联系站点所有者调整角色权限。">
      <template #footer>
        <NSpace justify="center">
          <NButton quaternary @click="router.back()">返回上一页</NButton>
          <NButton type="primary" secondary @click="router.push('/')">返回书斋首页</NButton>
          <NButton text type="info" @click="router.push({ path: '/profile', query: { from: route.query.from } })">前往个人中心</NButton>
        </NSpace>
      </template>
    </NResult>
  </div>
</template>
