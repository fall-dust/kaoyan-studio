<script setup lang="ts">
import { computed } from 'vue'
import { NAvatar } from 'naive-ui'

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
