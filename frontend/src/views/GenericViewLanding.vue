<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NSpace, NAlert, NTag, NSelect } from 'naive-ui'
import { sysApi, viewApi } from '@/api'
import { buildViewGroupOptions } from '@/utils/viewScope'

const route = useRoute()
const router = useRouter()

const targetKey = computed(() => {
  if (route.params.viewKey) return decodeURIComponent(String(route.params.viewKey))
  return ''
})

const matchedMenu = ref<any>(null)
const views = ref<any[]>([])
const selectedViewId = ref<number | null>(null)

onMounted(async () => {
  const [flat, vs] = await Promise.all([sysApi.menusFlat().catch(() => []), viewApi.list().catch(() => [])])
  views.value = vs || []
  const menus = flat || []
  const key = targetKey.value || decodeURIComponent(String(route.fullPath || ''))
  matchedMenu.value = (menus as any[]).find(m => m.viewKey === key || m.title === key) || null
  const vByKey = views.value.find(v => v.viewKey === key)
  if (vByKey) router.replace(`/view/${vByKey.id}`)
})
const viewOptions = computed(() => buildViewGroupOptions(views.value, v => v.name))
function openChosenView() {
  const v = views.value.find(x => x.id === selectedViewId.value)
  if (v) router.push(`/view/${v.id}`)
}
</script>

<template>
  <div class="page-wrap" style="max-width:860px; margin-top:30px">
    <div class="paper-card" style="padding:32px">
      <NAlert type="info" title="该菜单指向的功能视图说明" :bordered="false">
        URL 已按菜单真实指向定位（未静默跳回首页）。
      </NAlert>
      <div style="margin:20px 0; line-height:1.8; color:var(--ink-primary)">
        <p>当前访问的标识：<NTag type="info" :bordered="false">{{ targetKey || route.fullPath }}</NTag></p>
        <p v-if="matchedMenu">对应后端菜单节点：<strong>{{ matchedMenu.title }}</strong>（节点类型 {{ matchedMenu.nodeType }}）</p>
        <p class="muted">题库与视图解耦后，若旧菜单指向的 `viewKey` 尚未绑定到具体的挂载视图，可通过下方任一方式直达该功能：</p>
      </div>
      <div style="display:flex; gap:10px; flex-wrap:wrap; margin-bottom:20px">
        <NButton type="primary" @click="router.push('/bank-admin')">进入题库管理工作台</NButton>
        <NButton secondary type="primary" @click="router.push('/views')">前往视图与挂载管理</NButton>
        <NButton secondary @click="router.push('/drill')">进入错题复现</NButton>
      </div>
      <div style="display:flex; gap:10px; align-items:center">
        <NSelect v-model:value="selectedViewId" :options="viewOptions" placeholder="或选择一个已存在的视图直接打开研习" style="width:320px" filterable />
        <NButton type="success" :disabled="!selectedViewId" @click="openChosenView">打开视图</NButton>
      </div>
    </div>
  </div>
</template>
