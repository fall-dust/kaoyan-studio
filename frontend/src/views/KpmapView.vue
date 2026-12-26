<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NButton, NInput, NSpace, NTag, NCard, NCheckbox, NInputNumber, NAlert, NEmpty, useMessage } from 'naive-ui'
import { opsApi } from '@/api'
import AppIcon from '@/components/AppIcon.vue'
import { useDanger } from '@/composables/useDanger'
import { useAppStore } from '@/stores/app'

const message = useMessage()
const { dangerConfirm } = useDanger()
const appStore = useAppStore()

const modules = ref<any[]>([])
const loading = ref(false)
const editing = ref<any>(null)

onMounted(load)

async function load() {
  loading.value = true
  try {
    const list = await opsApi.cardModules()
    modules.value = (list || []).map(m => ({
      ...m,
      fields: (m.fields || []).map((f: any) => ({
        fieldKey: f.fieldKey || f.field_key || '',
        label: f.label || '',
        required: !!(f.required === true || f.required === 1),
        fallback: !!(f.fallback === true || f.fallback === 1),
        rowsCount: f.rowsCount || f.rows_count || 3,
        placeholder: f.placeholder || '',
      })),
    }))
  } finally { loading.value = false }
}

function editModule(m?: any) {
  if (!m) {
    editing.value = { code: '', title: '', slot: 'slot_custom', descr: '', isFixed: false, fields: [{ fieldKey: 'main', label: '', required: true, fallback: true, rowsCount: 3, placeholder: '' }] }
  } else {
    editing.value = JSON.parse(JSON.stringify(m))
  }
}

function addField() {
  editing.value.fields.push({ fieldKey: 'f_' + Date.now().toString(36), label: '可选标签', required: false, fallback: false, rowsCount: 3, placeholder: '' })
}

function setOnlyFallback(idx: number) {
  editing.value.fields.forEach((f: any, i: number) => { f.fallback = i === idx; if (i === idx) f.label = '' })
}

async function saveModule() {
  const m = editing.value
  if (!m.title.trim()) { message.warning('模块标题不能为空'); return }
  const fbCount = m.fields.filter((f: any) => f.fallback).length
  if (!m.fields.length || fbCount !== 1) { message.warning(`字段铁律：每个内置槽必须至少有一个字段且恰好 1 个兜底字段，当前字段 ${m.fields.length} 个、兜底 ${fbCount} 个`); return }
  try {
    const res: any = await opsApi.saveCardModule({
      id: m.id,
      code: m.code || undefined,
      title: m.title,
      descr: m.descr,
      slot: m.slot,
      isFixed: m.is_fixed || m.isFixed || false,
      fields: m.fields,
    })
    if (res?.linkHint) message.info(res.linkHint, { duration: 6000 })
    message.success('模块已保存（含字段与兜底槽校验）')
    editing.value = null
    await load()
  } catch {}
}

function deleteModule(m: any) {
  if (m.is_fixed || m.isFixed) { message.warning('固定模块不可删除，只可修改标题、位置或写法'); return }
  dangerConfirm('OPS_DELETE', { kind: 'card-module', id: m.id }, {
    title: `删除自定义题卡模块「${m.title}」？`,
    onDone: async () => {
      await appStore.refreshUndo()
      await load()
    },
  })
}
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">题卡模块与字段槽位</h1>
        <div class="page-subtitle">固定模块不可删除 · 每个内置槽恰好一个可无名兜底字段（fallback）· 模块改动联动提醒</div>
      </div>
      <NButton type="primary" @click="editModule()">
        <template #icon><AppIcon name="Plus" :size="15" /></template>新增自定义模块
      </NButton>
    </div>

    <NAlert v-if="editing" type="info" :bordered="false" style="margin-bottom:14px">
      正在编辑「{{ editing.title }}」：兜底字段用于无专属命名时的通用渲染槽，必须保持恰好 1 个。
    </NAlert>

    <div v-if="editing" class="paper-card" style="padding:20px; margin-bottom:20px">
      <div style="display:grid; grid-template-columns: 1.2fr 1fr 1fr; gap:14px; margin-bottom:12px">
        <div>
          <label class="fld-label">模块标题</label>
          <NInput v-model:value="editing.title" placeholder="如 易错点诊断" />
        </div>
        <div>
          <label class="fld-label">槽位 slot</label>
          <NInput v-model:value="editing.slot" placeholder="slot_xxx" />
        </div>
        <div>
          <label class="fld-label">字段键 code</label>
          <NInput v-model:value="editing.code" :disabled="!!editing.is_fixed" placeholder="英文标识" />
        </div>
      </div>
      <div style="margin-bottom:14px">
        <label class="fld-label">模块说明</label>
        <NInput v-model:value="editing.descr" />
      </div>

      <div style="font-weight:600; font-size:13px; margin-bottom:8px">字段清单（必填 / 可选 / 兜底唯一）</div>
      <div style="display:flex; flex-direction:column; gap:8px">
        <div v-for="(f, idx) in editing.fields" :key="idx" style="display:flex; gap:10px; align-items:center; flex-wrap:wrap; padding:8px 10px; border:1px solid var(--border-soft); border-radius:8px">
          <NInput v-model:value="f.fieldKey" size="small" style="width:150px" placeholder="字段 fieldKey" />
          <NInput v-model:value="f.label" size="small" style="width:170px" :disabled="f.fallback" :placeholder="f.fallback ? '兜底字段无需命名' : '显示名称（必填）'" />
          <NCheckbox v-model:checked="f.required">必填</NCheckbox>
          <NCheckbox :checked="f.fallback" @update:checked="setOnlyFallback(idx)">设为唯一兜底</NCheckbox>
          <span class="muted-sm">行数</span>
          <NInputNumber v-model:value="f.rowsCount" size="small" :min="1" :max="20" style="width:80px" />
          <NButton size="tiny" quaternary type="error" @click="editing.fields.splice(idx, 1)">移除</NButton>
        </div>
      </div>
      <div style="display:flex; justify-content:space-between; margin-top:14px">
        <NButton size="small" dashed @click="addField">+ 增加字段</NButton>
        <NSpace>
          <NButton @click="editing = null">取消</NButton>
          <NButton type="primary" @click="saveModule">保存模块</NButton>
        </NSpace>
      </div>
    </div>

    <div class="mod-grid">
      <div v-for="m in modules" :key="m.id" class="paper-card" style="padding:16px">
        <div style="display:flex; justify-content:space-between; align-items:flex-start; gap:8px">
          <div>
            <strong style="font-size:15px">{{ m.title }}</strong>
            <NTag v-if="m.is_fixed" size="tiny" type="warning" :bordered="false" style="margin-left:6px">固定模块</NTag>
          </div>
          <NSpace size="small">
            <NButton size="tiny" secondary @click="editModule(m)">编辑</NButton>
            <NButton size="tiny" quaternary type="error" @click="deleteModule(m)">{{ m.is_fixed ? '不可删' : '删除' }}</NButton>
          </NSpace>
        </div>
        <div class="muted-sm" style="margin:6px 0 10px">槽位 {{ m.slot }} · {{ m.descr }}</div>
        <div style="display:flex; flex-direction:column; gap:4px; font-size:12px">
          <div v-for="(f, i) in m.fields" :key="i" class="muted" style="display:flex; justify-content:space-between">
            <span>{{ f.fallback ? '（兜底槽）' : (f.label || f.fieldKey) }}</span>
            <span class="muted-sm">{{ f.required ? '必填' : '可选' }}{{ f.fallback ? ' · fallback' : '' }}</span>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.mod-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(320px, 1fr)); gap: 14px; }
.fld-label { display: block; font-size: 12px; color: var(--ink-secondary); margin-bottom: 4px; }
</style>
