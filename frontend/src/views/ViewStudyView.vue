<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NSpin, NEmpty, NButton } from 'naive-ui'
import { viewApi } from '@/api'
import PracticeWorkspace from '@/components/PracticeWorkspace.vue'

const route = useRoute()
const router = useRouter()
const viewKey = computed(() => decodeURIComponent(String(route.params.viewKey || '')))
const view = ref<any>(null)
const loading = ref(true)

async function load() {
  loading.value = true
  try {
    const list = await viewApi.list()
    view.value = (list || []).find(v => v.viewKey === viewKey.value) || null
  } finally {
    loading.value = false
  }
}

onMounted(load)
watch(viewKey, load)
</script>

<template>
  <div class="page-wrap">
    <NSpin :show="loading">
      <PracticeWorkspace v-if="view" :view="view" :heading="view.name" />
      <div v-else-if="!loading" class="paper-card" style="padding:32px">
        <NEmpty :description="`未找到 viewKey 为「${viewKey}」的视图定义`">
          <template #extra>
            <NButton type="primary" @click="router.push('/views')">前往视图管理创建或检查视图</NButton>
          </template>
        </NEmpty>
      </div>
    </NSpin>
  </div>
</template>
