<script setup lang="ts">
import { ref, watch, nextTick } from 'vue'
import { NButton, NCheckbox, NColorPicker, NInput, NPopover, NSpin, useMessage } from 'naive-ui'
import { favApi } from '@/api'

/**
 * 全站统一收藏按钮：只有一个入口，收藏时必须选择收藏夹（可多选）；
 * 已收藏时可调整所在收藏夹或取消收藏。初始默认有一个「默认收藏夹」。
 */
const props = withDefaults(defineProps<{
  questionId: number
  starred?: boolean
  variant?: 'star' | 'button' | 'tiny'
}>(), {
  starred: false,
  variant: 'star',
})

const emit = defineEmits<{
  (e: 'changed', payload: { starred: boolean; folderIds: number[] }): void
}>()

const message = useMessage()
const show = ref(false)
const loading = ref(false)
const saving = ref(false)
const unstarSaving = ref(false)
const folders = ref<any[]>([])
const selectedIds = ref<number[]>([])
const starredState = ref(!!props.starred)

const creatingFolder = ref(false)
const creatingSaving = ref(false)
const newFolderName = ref('')
const newFolderColor = ref('#224D48')
const newFolderInputRef = ref<InstanceType<typeof NInput> | null>(null)
const folderColorOptions = ['#224D48', '#3b82f6', '#d49a2a', '#dc2626', '#7c3aed']

function openCreateFolder() {
  creatingFolder.value = true
  newFolderName.value = ''
  newFolderColor.value = '#224D48'
  nextTick(() => { newFolderInputRef.value?.focus() })
}

async function submitCreateFolder() {
  const name = newFolderName.value.trim()
  if (!name) {
    message.warning('请输入收藏夹名称')
    return
  }
  if (creatingSaving.value) return
  creatingSaving.value = true
  try {
    const created: any = await favApi.createFolder({ name, color: newFolderColor.value })
    if (created?.id) {
      const item = { ...created, itemCount: created.itemCount ?? 0 }
      folders.value = [...folders.value, item]
      const cid = Number(created.id)
      if (starredState.value) {
        if (!selectedIds.value.includes(cid)) selectedIds.value = [...selectedIds.value, cid]
      } else {
        selectedIds.value = [cid]
      }
    }
    creatingFolder.value = false
    newFolderName.value = ''
  } catch (e: any) {
    message.error(e?.message || '新建收藏夹失败')
  } finally { creatingSaving.value = false }
}

watch(() => props.starred, (v) => { starredState.value = !!v })
watch(() => props.questionId, () => {
  starredState.value = !!props.starred
  folders.value = []
  selectedIds.value = []
  creatingFolder.value = false
  show.value = false
})

function toggle(id: number) {
  if (selectedIds.value.includes(id)) selectedIds.value = selectedIds.value.filter(x => x !== id)
  else selectedIds.value = [...selectedIds.value, id]
}
function setChecked(id: number, v: boolean) {
  if (v) { if (!selectedIds.value.includes(id)) selectedIds.value = [...selectedIds.value, id] }
  else selectedIds.value = selectedIds.value.filter(x => x !== id)
}

async function onShowChange(v: boolean) {
  show.value = v
  if (!v) { creatingFolder.value = false; return }
  loading.value = true
  try {
    const r: any = await favApi.questionFolders(Number(props.questionId))
    folders.value = r?.folders || []
    const ids = (r?.folderIds || []).map(Number)
    starredState.value = !!r?.starred
    // 未收藏且只有一个收藏夹（初始默认夹）时直接选中；多个收藏夹时要求用户自己选
    if (!r?.starred) selectedIds.value = folders.value.length === 1 ? [Number(folders.value[0].id)] : []
    else selectedIds.value = ids
  } catch (e: any) {
    message.error(e?.message || '读取收藏夹失败')
  } finally { loading.value = false }
}

async function confirm() {
  if (!selectedIds.value.length) {
    message.warning('请选择至少一个收藏夹')
    return
  }
  saving.value = true
  try {
    const r: any = await favApi.setQuestionFolders(Number(props.questionId), selectedIds.value)
    folders.value = r?.folders || folders.value
    selectedIds.value = (r?.folderIds || selectedIds.value).map(Number)
    starredState.value = true
    show.value = false
    message.success(selectedIds.value.length > 1 ? `已收藏到 ${selectedIds.value.length} 个收藏夹` : `已收藏到「${folderName(selectedIds.value[0])}」`)
    emit('changed', { starred: true, folderIds: [...selectedIds.value] })
  } catch (e: any) {
    message.error(e?.message || '收藏失败')
  } finally { saving.value = false }
}

async function unstar() {
  unstarSaving.value = true
  try {
    await favApi.unstar([Number(props.questionId)])
    starredState.value = false
    selectedIds.value = []
    show.value = false
    message.success('已取消收藏（可在右上角撤回恢复）')
    emit('changed', { starred: false, folderIds: [] })
  } catch (e: any) {
    message.error(e?.message || '取消收藏失败')
  } finally { unstarSaving.value = false }
}

function folderName(id: number) {
  return folders.value.find((f: any) => Number(f.id) === Number(id))?.name || '收藏夹'
}
function folderCountText(n: any) {
  return `${n?.itemCount ?? 0} 题`
}
</script>

<template>
  <NPopover v-model:show="show" trigger="click" placement="bottom-end" :show-arrow="false" raw :style="{ padding: 0 }" @update:show="onShowChange">
    <template #trigger>
      <button
        v-if="variant === 'star'"
        type="button"
        class="fb-star"
        :class="{ on: starredState }"
        :title="starredState ? '已收藏：点击调整收藏夹或取消收藏' : '收藏（选择收藏夹）'"
        @click.stop
      >{{ starredState ? '★' : '☆' }}</button>
      <NButton
        v-else-if="variant === 'tiny'"
        size="tiny"
        quaternary
        :type="starredState ? 'warning' : 'default'"
        :title="starredState ? '已收藏：点击调整收藏夹或取消收藏' : '收藏（选择收藏夹）'"
        @click.stop
      >{{ starredState ? '★' : '☆' }}</NButton>
      <NButton
        v-else
        size="small"
        secondary
        :type="starredState ? 'warning' : 'default'"
        @click.stop
      >{{ starredState ? '★ 已收藏' : '☆ 收藏' }}</NButton>
    </template>

    <div class="fb-pop" @click.stop>
      <div class="fb-title">{{ starredState ? '调整收藏夹' : '收藏到收藏夹' }}</div>
      <div class="fb-hint">可多选，一道题可同时放进多个收藏夹</div>
      <NSpin :show="loading" size="small">
        <div v-if="folders.length" class="fb-list">
          <div v-for="f in folders" :key="f.id" class="fb-item" :class="{ on: selectedIds.includes(Number(f.id)) }" @click="toggle(Number(f.id))">
            <NCheckbox :checked="selectedIds.includes(Number(f.id))" @update:checked="(v: boolean) => setChecked(Number(f.id), v)" @click.stop />
            <i class="fb-dot" :style="{ background: f.color || '#224D48' }" />
            <span class="fb-name">{{ f.name }}</span>
            <span class="fb-count">{{ folderCountText(f) }}</span>
          </div>
        </div>
        <div v-else-if="!loading" class="fb-empty">暂无收藏夹，点击下方新建</div>
      </NSpin>

      <div class="fb-create-wrap">
        <button v-if="!creatingFolder" type="button" class="fb-new-btn" @click="openCreateFolder">＋ 新建收藏夹</button>
        <div v-else class="fb-create-form" @click.stop>
          <NInput
            ref="newFolderInputRef"
            v-model:value="newFolderName"
            size="small"
            placeholder="输入收藏夹名称，回车确认"
            maxlength="80"
            :disabled="creatingSaving"
            @keyup.enter="submitCreateFolder"
          />
          <div class="fb-color-row">
            <span class="fb-color-label">颜色</span>
            <NColorPicker
              v-model:value="newFolderColor"
              size="small"
              :show-alpha="false"
              :swatches="folderColorOptions"
              style="width: 112px"
              :disabled="creatingSaving"
            />
            <div class="fb-create-btns">
              <NButton size="tiny" quaternary :disabled="creatingSaving" @click="creatingFolder = false">取消</NButton>
              <NButton size="tiny" type="primary" :loading="creatingSaving" @click="submitCreateFolder">确定</NButton>
            </div>
          </div>
        </div>
      </div>
      <div class="fb-foot">
        <NButton v-if="starredState" size="tiny" quaternary type="error" :loading="unstarSaving" @click="unstar">取消收藏</NButton>
        <span v-else />
        <div class="fb-btns">
          <NButton size="tiny" @click="show = false">取消</NButton>
          <NButton size="tiny" type="primary" :loading="saving" :disabled="!selectedIds.length" @click="confirm">{{ starredState ? '保存' : '收藏' }}</NButton>
        </div>
      </div>
    </div>
  </NPopover>
</template>

<style scoped>
.fb-star { border: none; background: transparent; font-size: 20px; color: var(--ink-muted); cursor: pointer; line-height: 1; padding: 4px; border-radius: 6px; }
.fb-star.on, .fb-star:hover { color: #d49a2a; }
.fb-pop { width: 270px; padding: 12px 12px 10px; background: var(--paper-card, #fff); border: 1px solid var(--border-soft, #dfe6e3); border-radius: 10px; box-shadow: 0 10px 28px rgba(20, 45, 40, .16); }
.fb-title { font-size: 13px; font-weight: 700; color: var(--ink-primary, #22322d); margin-bottom: 4px; }
.fb-hint { font-size: 11.5px; color: var(--ink-muted, #7b8a86); line-height: 1.5; margin-bottom: 8px; }
.fb-list { display: flex; flex-direction: column; gap: 2px; max-height: 220px; overflow-y: auto; }
.fb-item { display: flex; align-items: center; gap: 7px; padding: 7px 8px; border-radius: 7px; cursor: pointer; font-size: 12.5px; border: 1px solid transparent; }
.fb-item:hover { background: var(--paper-bg-soft, #f4f7f6); }
.fb-item.on { background: color-mix(in srgb, var(--brand, #224D48) 8%, transparent); border-color: color-mix(in srgb, var(--brand, #224D48) 22%, transparent); }
.fb-dot { width: 8px; height: 8px; border-radius: 50%; flex-shrink: 0; }
.fb-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--ink-primary, #22322d); }
.fb-count { font-size: 11px; color: var(--ink-muted, #7b8a86); flex-shrink: 0; }
.fb-empty { font-size: 12px; color: var(--ink-muted, #7b8a86); padding: 14px 0 4px; text-align: center; }
.fb-create-wrap { margin-top: 6px; }
.fb-new-btn { width: 100%; text-align: left; border: 1px dashed var(--border-soft, #dfe6e3); background: transparent; color: var(--brand, #224D48); font-size: 12px; padding: 6px 8px; border-radius: 7px; cursor: pointer; }
.fb-new-btn:hover { background: color-mix(in srgb, var(--brand, #224D48) 6%, transparent); }
.fb-create-form { display: flex; flex-direction: column; gap: 7px; padding: 8px; border: 1px solid var(--border-soft, #dfe6e3); border-radius: 8px; background: var(--paper-bg-soft, #f8faf9); }
.fb-color-label { font-size: 12px; color: var(--ink-muted, #7b8a86); }
.fb-color-row { display: flex; align-items: center; gap: 8px; }
.fb-color-row .fb-create-btns { margin-left: auto; }
.fb-create-btns { display: flex; align-items: center; gap: 4px; }
.fb-foot { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-top: 10px; padding-top: 8px; border-top: 1px dashed var(--border-soft, #dfe6e3); }
.fb-btns { display: flex; gap: 6px; }
</style>