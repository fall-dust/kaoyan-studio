<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NSpin, NButton, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { viewApi } from '@/api'
import { useSpaceParam } from '@/utils/spaceEnv'
import QuestionSetView from './renderers/QuestionSetView.vue'

/**
 * 视图研习入口：所有普通视图统一渲染同一个研习卷（QuestionSetView），
 * 不再按 renderer/kind/purpose 分流到其它类型的视图；差异由视图 config 与题单数据自适应驱动。
 */
const route = useRoute()
const router = useRouter()
const message = useMessage()

const loading = ref(true)
const views = ref<any[]>([])
const resolvedView = ref<any | null>(null)
let loadSeq = 0

const viewKeyParam = computed(() => decodeURIComponent(String(route.params.viewKey || '')))
/** 空间环境变量或 URL 显式 viewId 覆盖目标视图（同一视图入口在不同空间指向不同视图） */
const viewIdParam = useSpaceParam('viewId', '')

async function resolveView(forceRefresh = false) {
  const seq = ++loadSeq
  const needFetch = forceRefresh || !views.value.length
  if (needFetch) loading.value = true
  try {
    if (needFetch) views.value = await viewApi.list() || []
    if (seq !== loadSeq) return
    const overrideId = viewIdParam.value.trim()
    const key = overrideId || viewKeyParam.value
    let found = views.value.find(v => String(v.id) === key) || views.value.find(v => String(v.viewKey) === key) || null
    if (!found && overrideId) {
      // 环境变量指向的视图不在当前用户可见列表时回退原路径视图（不越权读取）
      const fallbackKey = viewKeyParam.value
      found = views.value.find(v => String(v.id) === fallbackKey) || views.value.find(v => String(v.viewKey) === fallbackKey) || null
    }
    resolvedView.value = found
  } catch (e: any) {
    message.error(e?.message || '加载视图定义失败')
    resolvedView.value = null
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

watch(viewKeyParam, () => { resolveView(true) })
watch(viewIdParam, () => { resolveView(false) })
onMounted(resolveView)
</script>

<template>
  <div class="page-wrap view-dispatch-shell">
    <NSpin :show="loading">
      <template v-if="resolvedView">
        <QuestionSetView :key="resolvedView.id" :view-summary="resolvedView" />
      </template>
      <div v-else-if="!loading" class="paper-card" style="padding:32px">
        <AppEmpty :description="`未找到 viewKey / ID 为「${viewKeyParam}」的视图定义`">
          <template #extra><NButton type="primary" @click="router.push('/views')">前往视图管理</NButton></template>
        </AppEmpty>
      </div>
    </NSpin>
  </div>
</template>
