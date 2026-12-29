<script setup lang="ts">
import { computed } from 'vue'
import { resolveIconComponent } from '@/utils/iconCatalog'

const props = withDefaults(defineProps<{ name?: string | null; size?: number | string }>(), { size: 18 })
const comp = computed(() => resolveIconComponent(props.name))
</script>

<template>
  <component :is="comp" :size="Number(size)" :stroke-width="1.85" />
</template>
