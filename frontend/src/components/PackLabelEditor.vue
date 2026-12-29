<script setup lang="ts">
import { ref } from 'vue'
import { NButton, NInput, NSpace, NTag, useMessage } from 'naive-ui'
import AppColorPicker from '@/components/AppColorPicker.vue'

/** 共享包「包级标签」编辑器：发布表单与「编辑基本信息」弹窗共用同一套交互与校验。 */
const props = defineProps<{ modelValue: { name: string; color: string }[] }>()
const emit = defineEmits<{
  (e: 'update:modelValue', v: { name: string; color: string }[]): void
}>()

const message = useMessage()
const input = ref('')
const color = ref('#224D48')

function add() {
  const n = input.value.trim()
  if (!n) return
  if (props.modelValue.some(l => l.name === n)) { message.warning('标签名重复'); return }
  if (props.modelValue.length >= 12) { message.warning('包标签最多 12 个'); return }
  emit('update:modelValue', [...props.modelValue, { name: n, color: color.value }])
  input.value = ''
}

function remove(i: number) {
  emit('update:modelValue', props.modelValue.filter((_, idx) => idx !== i))
}
</script>

<template>
  <NSpace align="center" wrap :size="8">
    <NTag
      v-for="(l, i) in modelValue" :key="l.name" closable size="small"
      :color="{ borderColor: l.color, color: l.color + '18', textColor: l.color }"
      @close="remove(i)"
    >{{ l.name }}</NTag>
    <NInput v-model:value="input" size="small" maxlength="30" placeholder="标签名" style="width: 130px" @keyup.enter="add" />
    <AppColorPicker v-model:value="color" size="small" />
    <NButton size="small" secondary @click="add">添加</NButton>
  </NSpace>
</template>
