<script setup lang="ts">
import { computed } from 'vue'
import { NAvatar } from 'naive-ui'

/**
 * 用户头像统一组件：有 avatar_url 时显示真实头像图片，未设置头像才回退为昵称首字。
 * 注意：Naive UI 的 NAvatar 只要传了默认插槽就只渲染文字、不渲染 src 图片，所以有头像/无头像必须拆成 v-if / v-else 两个 NAvatar。
 */
const props = withDefaults(defineProps<{
  src?: string | null
  name?: string | null
  size?: number
}>(), { size: 28 })

const initial = computed(() => {
  const s = (props.name || '友').trim()
  return (s[0] || '友')
})
</script>

<template>
  <NAvatar v-if="src" round :size="size" :src="src" :key="'ua-' + src" class="ua-avatar" />
  <NAvatar v-else round :size="size" color="var(--brand)" class="ua-avatar">{{ initial }}</NAvatar>
</template>

<style scoped>
.ua-avatar { flex-shrink: 0; display: inline-flex; vertical-align: middle; }
</style>
