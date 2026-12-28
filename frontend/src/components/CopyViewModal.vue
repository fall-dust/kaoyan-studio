<script setup lang="ts">
import { ref, watch } from 'vue'
import { NModal, NForm, NFormItem, NInput, NButton, NSpace, NAlert, useMessage } from 'naive-ui'
import { useRouter } from 'vue-router'
import { viewApi } from '@/api'

const props = defineProps<{
  show: boolean
  sourceView: any | null
}>()
const emit = defineEmits<{
  (e: 'update:show', val: boolean): void
  (e: 'copied', payload: { view: any; opened: boolean }): void
}>()

const router = useRouter()
const message = useMessage()
const name = ref('')
const saving = ref(false)
const mode = ref<'stay' | 'open'>('stay')

watch(() => props.show, v => {
  if (!v) return
  name.value = `${props.sourceView?.name || '研习卷'}（副本）`
  mode.value = 'stay'
})

async function doCopy(which: 'stay' | 'open') {
  const src = props.sourceView
  if (!src?.id || saving.value) return
  const nm = name.value.trim()
  if (!nm) { message.warning('请填写新研习卷名称'); return }
  saving.value = true
  mode.value = which
  try {
    const created: any = await viewApi.copy(Number(src.id), nm)
    message.success(`已复制为独立研习卷「${created?.name || nm}」（未自动挂菜单，作答从零开始）`)
    emit('copied', { view: created, opened: which === 'open' })
    emit('update:show', false)
    if (which === 'open' && created?.id) router.push(`/view/${created.id}`)
  } catch (e: any) {
    message.error(e?.message || '复制研习卷失败')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <NModal
    :show="show"
    preset="card"
    title="复制为新研习卷"
    style="width:min(500px, 92vw)"
    :bordered="false"
    @update:show="v => emit('update:show', v)"
  >
    <NForm label-placement="top">
      <NFormItem label="新研习卷名称">
        <NInput v-model:value="name" maxlength="80" placeholder="输入新研习卷名称" @keyup.enter="doCopy('open')" />
      </NFormItem>
    </NForm>
    <NAlert type="info" :bordered="false">
      <div style="font-size:12.5px; line-height:1.7">
        复制的是<b>视图定义与题单编排</b>（题单引用、顺序、自定义题号、满分覆盖、展示配置）：
        <ul style="margin:4px 0 0; padding-left:18px">
          <li>新视图拥有独立 id，之后增删/拖拽调序不影响原视图题单；题目本体仍共享底层题目 inode。</li>
          <li><b>不复制</b>作答批次与成绩：新卷默认未作答，首次点选答案自动开启它自己的首刷。</li>
          <li><b>不自动挂菜单</b>：新卷先在视图管理中可见，想放哪个空间哪个菜单由你之后决定。</li>
        </ul>
      </div>
    </NAlert>
    <template #footer>
      <NSpace justify="end">
        <NButton :disabled="saving" @click="emit('update:show', false)">取消</NButton>
        <NButton secondary type="primary" :loading="saving && mode === 'stay'" @click="doCopy('stay')">仅复制</NButton>
        <NButton type="primary" :loading="saving && mode === 'open'" @click="doCopy('open')">复制并打开</NButton>
      </NSpace>
    </template>
  </NModal>
</template>
