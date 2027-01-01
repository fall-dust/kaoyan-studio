<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  NAlert, NButton, NCollapse, NCollapseItem, NDivider, NForm, NFormItem, NInput, NModal,
  NSelect, NSpace, useDialog, useMessage,
} from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import { sysApi } from '@/api'
import { SUBJECT_CODE_OPTIONS, normalizeSubjectCode } from '@/utils/subjectScope'
import { renderSubjectOption } from '@/utils/subjectRender'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import IconPicker from '@/components/IconPicker.vue'

const props = defineProps<{
  show: boolean
  space?: any | null
}>()
const emit = defineEmits<{
  (e: 'update:show', v: boolean): void
  (e: 'saved', payload: any): void
}>()

const message = useMessage()
const dialog = useDialog()
const app = useAppStore()
const auth = useAuthStore()

const isEdit = computed(() => !!props.space?.id)
const canWriteCurrent = computed(() => {
  if (!isEdit.value) return true
  // 与后端 canWriteSpace 同口径：公共空间仅管理员可写；私人空间只归 uid 本人（管理员也不例外）
  if (String(props.space?.visibility) === 'PUBLIC') return auth.hasPerm('system:admin')
  const uid = auth.user?.uid
  return !!uid && !!props.space?.uid && String(props.space.uid) === String(uid)
})
const isReadOnly = computed(() => isEdit.value && !canWriteCurrent.value)
const canDeleteSpace = computed(() => isEdit.value && !isReadOnly.value && props.space?.code !== 'global' && props.space?.deletable !== false)
const canPublic = computed(() => auth.hasPerm('system:admin'))
// 可见范围：公开共享需管理员权限，无权限时该段禁用
const visibilityItems = computed(() => [
  { value: 'PRIVATE', label: '仅自己可见' },
  { value: 'PUBLIC', label: '公开共享', disabled: !canPublic.value },
])
const saving = ref(false)
const form = ref<any>({ name: '', shortName: '', code: '', visibility: 'PRIVATE', icon: 'Folder', color: '' })

// 默认偏好只保留核心一项：科目范围 scope（决定同一功能视图在本空间呈现哪一科作用）
const scopeVal = ref<string | null>(null)
const customEnvRows = ref<{ key: string; value: string }[]>([])
let baseSettings: Record<string, any> = {}

// env.scope 是科目代码而非空间 code：选项来自科目管理（如 408 / 302 / db / 204）；历史非标准值保留可选以免静默丢失
const spaceOptions = computed<{ label: string; value: string; plain?: boolean; code?: string; name?: string }[]>(() => {
  const base: { label: string; value: string; plain?: boolean; code?: string; name?: string }[] = SUBJECT_CODE_OPTIONS.map(o => ({ label: String(o.label), value: String(o.value) }))
  const cur = normalizeSubjectCode(scopeVal.value)
  if (cur && !base.some(o => o.value === cur)) {
    base.push({ label: `历史范围值：${cur}`, value: cur, plain: true })
  }
  return base
})

function randomCode(): string {
  const chars = 'abcdefghijklmnopqrstuvwxyz0123456789'
  let s = ''
  for (let i = 0; i < 8; i++) s += chars[Math.floor(Math.random() * chars.length)]
  return 'sp_' + s
}

function parseSettings(v: any): Record<string, any> {
  if (!v) return {}
  if (typeof v === 'object') return { ...v }
  try { return JSON.parse(String(v)) || {} } catch { return {} }
}

watch(() => props.show, (v) => {
  if (!v) return
  const s = props.space
  baseSettings = s ? parseSettings(s.settingsJson ?? s.settings_json) : {}
  form.value = s
    ? {
        name: s.name || '',
        shortName: s.shortName || '',
        code: s.code || '',
        visibility: s.visibility === 'PUBLIC' ? 'PUBLIC' : 'PRIVATE',
        icon: s.icon || 'Folder',
        color: s.color || '',
      }
    : { name: '', shortName: '', code: randomCode(), visibility: 'PRIVATE', icon: 'Folder', color: '' }
  // 仅新建私人空间时收敛默认值；查看既有 PUBLIC 预设空间时保留真实可见范围，不篡改显示值
  if (!s && form.value.visibility === 'PUBLIC' && !canPublic.value) form.value.visibility = 'PRIVATE'

  const env = baseSettings.env && typeof baseSettings.env === 'object' && !Array.isArray(baseSettings.env) ? baseSettings.env : {}
  const rawScope = env.scope != null && String(env.scope).trim() !== '' ? normalizeSubjectCode(String(env.scope)) : null
  scopeVal.value = rawScope || null
  // 除 scope 外已保存的其他变量原样放入自定义变量列表：默认折叠不干扰，但不静默丢失历史配置
  customEnvRows.value = Object.entries(env)
    .filter(([k]) => k !== 'scope')
    .map(([key, val]) => ({ key, value: String(val ?? '') }))
})

async function onSave() {
  if (isReadOnly.value || saving.value) return
  if (!form.value.name?.trim()) { message.warning('请填写空间名称'); return }
  const code = String(form.value.code || '').trim() || randomCode()
  if (!/^[A-Za-z0-9_-]{2,32}$/.test(code)) {
    message.warning('空间编码需为 2-32 位字母、数字、下划线或短横线')
    return
  }
  const env: Record<string, string> = {}
  const sv = normalizeSubjectCode(scopeVal.value)
  if (sv) env.scope = sv
  for (const r of customEnvRows.value) {
    const k = r.key.trim()
    if (!k || k === 'scope') continue
    if (!/^[A-Za-z_][A-Za-z0-9_.-]{0,39}$/.test(k)) {
      message.warning(`自定义变量名「${k}」不合法：需以字母或下划线开头，仅含字母、数字、_.-`)
      return
    }
    const val = String(r.value ?? '').trim()
    if (val !== '') env[k] = val
  }
  const settingsJson = { ...baseSettings, env }
  saving.value = true
  try {
    const payload: any = {
      name: form.value.name.trim(),
      shortName: form.value.shortName?.trim() || null,
      code,
      visibility: canPublic.value ? form.value.visibility : 'PRIVATE',
      icon: form.value.icon || 'Folder',
      settingsJson,
    }
    let saved: any
    if (isEdit.value) {
      saved = await sysApi.updateSubsystem(Number(props.space.id), payload)
      message.success(`空间「${payload.name}」已保存`)
    } else {
      saved = await sysApi.createSubsystem(payload)
      message.success(`空间「${payload.name}」已创建`)
    }
    await app.loadNav(true)
    emit('saved', saved || { id: isEdit.value ? props.space.id : undefined })
    emit('update:show', false)
  } catch (e: any) {
    message.error(e?.message || (isEdit.value ? '保存空间失败' : '创建空间失败'))
  } finally {
    saving.value = false
  }
}

function onDelete() {
  const s = props.space
  if (!s?.id || !canDeleteSpace.value) return
  dialog.warning({
    title: `删除空间「${s.name}」？`,
    content: '将删除该空间及其下的菜单入口配置；题库、视图定义和题目数据不会被删除。此操作不可撤销，请确认。',
    positiveText: '确认删除',
    negativeText: '取消',
    positiveButtonProps: { type: 'error' },
    onPositiveClick: async () => {
      try {
        await sysApi.deleteSubsystem(Number(s.id))
        await app.loadNav(true)
        message.success(`空间「${s.name}」已删除`)
        emit('saved', { deleted: true, id: Number(s.id) })
        emit('update:show', false)
      } catch (e: any) {
        message.error(e?.message || '删除空间失败')
      }
    },
  })
}
</script>

<template>
  <NModal
    :show="show"
    preset="card"
    :title="isEdit ? `${isReadOnly ? '空间设置（只读）' : '空间设置'} · ${space?.name || ''}` : '新建空间'"
    style="width:min(540px,94vw)"
    :bordered="false"
    :mask-closable="false"
    @update:show="v => emit('update:show', v)"
  >
    <NAlert v-if="isReadOnly" type="info" :bordered="false" style="margin-bottom:12px">
      你正在查看此预设/公共空间的设置（只读），只有空间所有者或管理员可以修改。这里展示当前真实的科目范围等环境变量配置。
    </NAlert>
    <NForm label-placement="left" label-width="84px" size="small" :disabled="isReadOnly">
      <NFormItem label="空间名称" required>
        <NInput v-model:value="form.name" maxlength="50" placeholder="如：英语一、政治冲刺、考研复试" clearable />
      </NFormItem>
      <NFormItem label="简称">
        <NInput v-model:value="form.shortName" maxlength="3" placeholder="可选，1-3 个字；留空则显示空间名称" clearable />
      </NFormItem>
      <NFormItem label="空间图标">
        <IconPicker v-model:value="form.icon" :disabled="isReadOnly" placeholder="选择空间图标" />
      </NFormItem>
      <NFormItem label="空间编码">
        <div style="display:flex; gap:8px; width:100%">
          <NInput v-model:value="form.code" placeholder="系统自动生成，也可自定义" clearable />
          <NButton size="small" secondary :disabled="isReadOnly" @click="form.code = randomCode()">重新生成</NButton>
        </div>
      </NFormItem>
      <NFormItem label="可见范围">
        <NSpace vertical :size="4" style="width:100%">
          <SegmentedSlider v-model="form.visibility" :items="visibilityItems" :disabled="isReadOnly" />
          <span v-if="!canPublic && !isReadOnly" class="muted-sm">普通账号创建私人空间；公开共享需管理员权限。</span>
        </NSpace>
      </NFormItem>
    </NForm>

    <NDivider style="margin:12px 0 10px">环境变量</NDivider>
    <NForm label-placement="left" label-width="84px" size="small" :disabled="isReadOnly">
      <NFormItem label="科目范围">
        <div style="width:100%">
          <NSelect
            v-model:value="scopeVal"
            :options="spaceOptions"
            :render-label="renderSubjectOption"
            clearable
            placeholder="不设置（默认不限定科目）"
            :style="{ width: '100%' }"
          />
          <div class="env-hint">对应环境变量 scope（科目代码）：设置后，本空间挂载的错题复现、考点索引、统计等功能页面默认在该科目范围（如 408 / 302 数学（二）/ db / 204 英语（二），选项来自科目管理）下工作；不设置则不限制科目。</div>
        </div>
      </NFormItem>
    </NForm>

    <NCollapse style="margin-top:2px">
      <NCollapseItem :title="isReadOnly ? '自定义变量（只读查看）' : '自定义变量（高级，一般不用填）'" name="custom-env">
        <div class="muted-sm" style="font-size:12px; line-height:1.6; margin-bottom:10px">
          仅在菜单自定义路由需要 <b v-pre>{{变量名}}</b> 插值时使用；除默认空间外已保存的其他变量也会原样列在这里。
        </div>
        <div v-if="customEnvRows.length" style="display:flex; flex-direction:column; gap:8px; margin-bottom:8px">
          <div v-for="(row, idx) in customEnvRows" :key="idx" style="display:flex; gap:8px; align-items:center">
            <NInput v-model:value="row.key" placeholder="变量名（英文）" style="flex:1" :disabled="isReadOnly" />
            <NInput v-model:value="row.value" placeholder="变量值" style="flex:1" :disabled="isReadOnly" />
            <NButton v-if="!isReadOnly" quaternary size="small" type="error" @click="customEnvRows.splice(idx, 1)">删除</NButton>
          </div>
        </div>
        <div v-else class="muted-sm" style="font-size:12px; margin-bottom:8px">无其他自定义变量</div>
        <NButton v-if="!isReadOnly" size="small" dashed secondary @click="customEnvRows.push({ key: '', value: '' })">+ 添加变量</NButton>
      </NCollapseItem>
    </NCollapse>

    <template #footer>
      <div style="display:flex; justify-content:space-between; align-items:center; width:100%">
        <NButton v-if="canDeleteSpace" size="small" type="error" secondary @click="onDelete">删除空间</NButton>
        <span v-else-if="isReadOnly" class="muted-sm" style="font-size:12px">预设/公共空间 · 仅可查看（可在空间轨右键隐藏）</span>
        <span v-else-if="isEdit" class="muted-sm" style="font-size:12px">可在空间轨右键将其隐藏</span>
        <span v-else></span>
        <NSpace :size="8">
          <NButton v-if="!isReadOnly" size="small" quaternary @click="emit('update:show', false)">取消</NButton>
          <NButton v-else size="small" type="primary" secondary @click="emit('update:show', false)">关闭</NButton>
          <NButton v-if="!isReadOnly" size="small" type="primary" :loading="saving" :disabled="saving" @click="onSave">{{ isEdit ? '保存设置' : '创建空间' }}</NButton>
        </NSpace>
      </div>
    </template>
  </NModal>
</template>

<style scoped>
.env-hint {
  font-size: 12px;
  color: var(--ink-muted, rgba(120, 124, 134, 0.9));
  margin-top: 4px;
  line-height: 1.5;
}
</style>
