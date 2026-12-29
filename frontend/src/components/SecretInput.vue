<script setup lang="ts">
import { computed, ref } from 'vue'
import { NButton, NInput } from 'naive-ui'
import AppIcon from './AppIcon.vue'

const props = withDefaults(defineProps<{
  value?: string | null
  placeholder?: string
  inputName?: string
}>(), {
  value: '',
  placeholder: '',
  inputName: 'secretCredentialInput',
})

const emit = defineEmits<{ (e: 'update:value', value: string): void }>()

const revealed = ref(false)
// 不使用 type="password"：Chrome/Edge 密码管理器只针对原生密码框提供「保存密码 / 自动填充账号密码」，
// 且经常忽略 autocomplete="new-password"。改用普通文本框 + 视觉脱敏，从根上避免被误判为登录密码。
const inputProps = computed(() => ({
  autocomplete: 'off',
  name: props.inputName,
  spellcheck: false,
  autocapitalize: 'off',
  autocorrect: 'off',
  'data-1p-ignore': 'true',
  'data-lpignore': 'true',
  'data-bwignore': 'true',
  'data-form-type': 'other',
}))
</script>

<template>
  <NInput
    class="secret-input"
    :class="{ 'is-masked': !revealed }"
    type="text"
    :value="value || ''"
    :placeholder="placeholder"
    :input-props="inputProps"
    @update:value="(v: string) => emit('update:value', v)"
  >
    <template #suffix>
      <NButton
        text
        size="small"
        class="secret-eye-btn"
        :title="revealed ? '隐藏明文' : '显示明文'"
        :aria-label="revealed ? '隐藏明文' : '显示明文'"
        @mousedown.prevent
        @click="revealed = !revealed"
      >
        <AppIcon :name="revealed ? 'EyeOff' : 'Eye'" :size="16" />
      </NButton>
    </template>
  </NInput>
</template>

<style scoped>
.secret-input.is-masked :deep(input) {
  -webkit-text-security: disc;
}
.secret-eye-btn {
  color: var(--ink-muted, #8a94a6);
}
.secret-eye-btn:hover {
  color: var(--brand);
}
</style>
