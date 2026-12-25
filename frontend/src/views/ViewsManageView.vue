<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { NButton, NInput, NSelect, NSpace, NTag, NModal, NForm, NFormItem, NSpin, NEmpty, NDrawer, NDrawerContent, NTabs, NTabPane, NCheckbox, useMessage, NCard } from 'naive-ui'
import { viewApi, bankApi, sysApi } from '@/api'
import type { Bank } from '@/types'
import MarkdownView from '@/components/MarkdownView.vue'
import CrossBankPickerModal from '@/components/CrossBankPickerModal.vue'
import AppIcon from '@/components/AppIcon.vue'
import { useDanger } from '@/composables/useDanger'

const router = useRouter()
const message = useMessage()
const { dangerConfirm } = useDanger()

const loading = ref(false)
const views = ref<any[]>([])
const banks = ref<Bank[]>([])
const subsystems = ref<any[]>([])
const kw = ref('')

const showModal = ref(false)
const form = ref<any>({ id: undefined, name: '', viewKey: '', subsystemId: null, icon: 'LayoutGrid', renderer: 'mounted', kind: 'MOUNT', enabled: true, configText: '{}' })

const mountDrawerShow = ref(false)
const currentView = ref<any>(null)
const mountsInfo = ref<any>({ banks: [], questions: [] })
const selectedMountBankIds = ref<number[]>([])
const showCrossPick = ref(false)

onMounted(loadAll)

async function loadAll() {
  loading.value = true
  try {
    const [vs, bs, ss] = await Promise.all([viewApi.list(), bankApi.list(), sysApi.subsystems(true).catch(() => [])])
    views.value = vs || []
    banks.value = bs.banks || []
    subsystems.value = ss || []
  } finally { loading.value = false }
}

const filtered = computed(() => views.value.filter(v => !kw.value || v.name.toLowerCase().includes(kw.value.toLowerCase()) || v.viewKey.toLowerCase().includes(kw.value.toLowerCase())))

function openCreate() {
  form.value = { id: undefined, name: '', viewKey: 'view-' + Math.random().toString(36).slice(2, 10), subsystemId: null, icon: 'LayoutGrid', renderer: 'mounted', kind: 'MOUNT', enabled: true, configText: '{}' }
  showModal.value = true
}
function openEdit(v: any) {
  form.value = { id: v.id, name: v.name, viewKey: v.viewKey, subsystemId: v.subsystemId, icon: v.icon || 'LayoutGrid', renderer: v.renderer || 'mounted', kind: v.kind || 'MOUNT', enabled: v.enabled !== false, configText: JSON.stringify(v.config || {}, null, 2) }
  showModal.value = true
}

async function saveView() {
  if (!form.value.name.trim() || !form.value.viewKey.trim()) { message.warning('视图名称与 viewKey 不能为空'); return }
  let config = {}
  try { config = JSON.parse(form.value.configText || '{}') } catch { message.error('config 不是合法 JSON'); return }
  const payload = { ...form.value, config }
  delete (payload as any).configText
  if (form.value.id) await viewApi.update(form.value.id, payload)
  else await viewApi.create(payload)
  message.success('视图已保存')
  showModal.value = false
  await loadAll()
}

function deleteView(v: any) {
  dangerConfirm('VIEW_DELETE', { ids: [v.id] }, { title: `删除视图「${v.name}」？` })
}

async function openMounts(v: any) {
  currentView.value = v
  mountDrawerShow.value = true
  await loadMounts()
}

async function loadMounts() {
  if (!currentView.value) return
  mountsInfo.value = await viewApi.mounts(currentView.value.id)
}

function toggleBankMountChecked(bankId: number, checked: boolean) {
  if (checked) selectedMountBankIds.value.push(bankId)
  else selectedMountBankIds.value = selectedMountBankIds.value.filter(x => x !== bankId)
}

async function saveBankMounts() {
  if (!currentView.value) return
  await viewApi.mount(currentView.value.id, { bankIds: selectedMountBankIds.value })
  message.success('整库挂载已更新（增量追加挂载，不影响已有直挂题目）')
  selectedMountBankIds.value = []
  await loadMounts()
  await loadAll()
}

function removeMountBanks(ids: number[]) {
  if (!currentView.value) return
  dangerConfirm('MOUNT_REMOVE', { viewId: currentView.value.id, bankIds: ids, questionIds: [] }, { title: '取消挂载这些题库？', onDone: loadMounts })
}

function removeMountQuestions(ids: number[]) {
  if (!currentView.value) return
  dangerConfirm('MOUNT_REMOVE', { viewId: currentView.value.id, bankIds: [], questionIds: ids }, { title: '取消挂载这些直挂题目？', onDone: loadMounts })
}

async function onCrossPick(ids: number[]) {
  if (!currentView.value) return
  await viewApi.mount(currentView.value.id, { questionIds: ids })
  message.success(`已把 ${ids.length} 道题挂载到视图`)
  await loadMounts()
  await loadAll()
}

const subsystemOptions = computed(() => subsystems.value.map(s => ({ label: s.name, value: s.id })))
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">视图与挂载管理</h1>
        <div class="page-subtitle">视图与题库解耦：一个视图可挂载多个题库 + 任意直挂单题；取消挂载/删除视图均可回撤</div>
      </div>
      <NButton type="primary" @click="openCreate">
        <template #icon><AppIcon name="Plus" :size="16" /></template>新建视图
      </NButton>
    </div>

    <div class="paper-card" style="padding: 12px 16px; margin-bottom: 16px; display:flex; gap:10px">
      <NInput v-model:value="kw" placeholder="搜索视图名称或 viewKey…" clearable style="width:300px" />
    </div>

    <NSpin :show="loading">
      <div class="views-grid">
        <div v-for="v in filtered" :key="v.id" class="paper-card view-card">
          <div style="display:flex; justify-content:space-between; align-items:flex-start; gap:10px">
            <div style="display:flex; gap:10px; align-items:center">
              <div class="view-icon-box"><AppIcon :name="v.icon || 'LayoutGrid'" :size="20" /></div>
              <div>
                <div class="view-title">{{ v.name }}</div>
                <div class="muted-sm">{{ v.viewKey }}</div>
              </div>
            </div>
            <NTag size="tiny" :bordered="false" :type="v.enabled !== false ? 'success' : 'default'">{{ v.enabled !== false ? '启用' : '停用' }}</NTag>
          </div>
          <div style="display:flex; gap:6px; margin:10px 0; flex-wrap:wrap">
            <NTag size="tiny" :bordered="false" type="info">题量 {{ v.questionCount ?? 0 }}</NTag>
            <NTag size="tiny" :bordered="false">整库挂载 {{ v.mountedBanks?.length ?? 0 }} 个</NTag>
          </div>
          <div style="display:flex; justify-content:flex-end; gap:6px; flex-wrap:wrap">
            <NButton size="tiny" quaternary @click="openEdit(v)">编辑</NButton>
            <NButton size="tiny" type="error" quaternary @click="deleteView(v)">删除</NButton>
            <NButton size="tiny" secondary @click="openMounts(v)">挂载配置</NButton>
            <NButton size="tiny" type="primary" @click="router.push(`/view/${encodeURIComponent(v.viewKey)}`)">打开研习</NButton>
          </div>
        </div>
      </div>
      <NEmpty v-if="!filtered.length && !loading" description="暂无视图" style="padding:40px 0" />
    </NSpin>

    <!-- 新建/编辑视图 -->
    <NModal v-model:show="showModal" preset="card" :title="form.id ? '编辑视图' : '新建视图'" style="width: min(560px, 92vw)" :bordered="false">
      <NForm label-placement="top">
        <NFormItem label="视图名称">
          <NInput v-model:value="form.name" placeholder="如 考前 20 天冲刺 / 操作系统综合专题" />
        </NFormItem>
        <NFormItem label="viewKey（唯一标识，不随名称变化）">
          <NInput v-model:value="form.viewKey" :disabled="!!form.id" />
        </NFormItem>
        <div style="display:grid; grid-template-columns:1fr 1fr; gap:12px">
          <NFormItem label="所属子系统（可选，仅决定导航归属）">
            <NSelect v-model:value="form.subsystemId" :options="subsystemOptions" clearable />
          </NFormItem>
          <NFormItem label="图标">
            <NInput v-model:value="form.icon" placeholder="LayoutGrid" />
          </NFormItem>
        </div>
        <NFormItem label="扩展配置 config JSON">
          <NInput v-model:value="form.configText" type="textarea" rows="3" style="font-family:monospace" />
        </NFormItem>
      </NForm>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="showModal = false">取消</NButton>
          <NButton type="primary" @click="saveView">保存</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 挂载配置抽屉 -->
    <NDrawer v-model:show="mountDrawerShow" width="min(820px, calc(100vw - 88px))" placement="right">
      <NDrawerContent closable>
        <template #header>挂载配置 · {{ currentView?.name }}</template>
        <NTabs type="line">
          <NTabPane name="banks" :tab="`挂载题库（${mountsInfo.banks?.length || 0}）`">
            <div style="margin-bottom:14px">
              <div class="muted" style="font-size:12.5px; margin-bottom:8px">从下方勾选题库后点「挂载选中的题库」，即把整库动态挂载到当前视图；取消已挂载项请点击卡片上的「取消挂载」按钮。</div>
              <NSpace>
                <NButton size="small" type="primary" :disabled="!selectedMountBankIds.length" @click="saveBankMounts">挂载选中题库（{{ selectedMountBankIds.length }}）</NButton>
              </NSpace>
              <div class="bank-check-grid">
                <label v-for="b in banks" :key="b.id" class="bank-check-item" :class="{ mounted: mountsInfo.banks?.some((mb: any) => mb.id === b.id) }">
                  <NCheckbox :checked="selectedMountBankIds.includes(b.id) || mountsInfo.banks?.some((mb: any) => mb.id === b.id)" :disabled="mountsInfo.banks?.some((mb: any) => mb.id === b.id)" @update:checked="(c: boolean) => toggleBankMountChecked(b.id, c)" />
                  <span style="flex:1">{{ b.name }}</span>
                  <span class="muted-sm">{{ b.kind === 'WRONG' ? '错题' : b.kind === 'PAPER' ? '试卷' : '自建' }}</span>
                </label>
              </div>
            </div>
            <div class="sec-h">当前已挂载的题库</div>
            <div v-for="b in mountsInfo.banks" :key="b.id" class="mount-row">
              <div style="display:flex; align-items:center; gap:8px">
                <span class="group-dot" :style="{ background: b.color || 'var(--brand)' }" />
                <strong>{{ b.name }}</strong>
                <span class="muted-sm">题库 ID: {{ b.id }}</span>
              </div>
              <NButton size="tiny" quaternary type="error" @click="removeMountBanks([b.id])">取消挂载（可回撤）</NButton>
            </div>
            <div v-if="!mountsInfo.banks?.length" class="muted-sm" style="padding:8px 0">尚未挂载任何题库</div>
          </NTabPane>

          <NTabPane name="questions" :tab="`单题直挂（${mountsInfo.questions?.length || 0}）`">
            <NButton size="small" type="primary" secondary style="margin-bottom:12px" @click="showCrossPick = true">跨题库任选单题挂载</NButton>
            <div v-for="q in mountsInfo.questions || []" :key="q.id" class="mount-q-card">
              <div style="flex:1; min-width:0">
                <NTag size="tiny" type="info" :bordered="false" style="margin-bottom:4px">{{ q.qid }}</NTag>
                <MarkdownView :text="q.stemMd || q.stem_md" compact />
              </div>
              <NButton size="tiny" quaternary type="error" @click="removeMountQuestions([q.id])">取消挂载</NButton>
            </div>
            <div v-if="!mountsInfo.questions?.length" class="muted-sm">暂无单题直挂</div>
          </NTabPane>
        </NTabs>
      </NDrawerContent>
    </NDrawer>

    <CrossBankPickerModal v-model:show="showCrossPick" title="跨题库任选题目挂载到当前视图" @pick="onCrossPick" />
  </div>
</template>

<style scoped>
.views-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(330px, 1fr)); gap: 14px; }
.view-card { padding: 16px; }
.view-icon-box { width: 40px; height: 40px; border-radius: 10px; background: var(--brand-soft); color: var(--brand); display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.view-title { font-weight: 600; font-size: 15px; color: var(--ink-primary); }
.sec-h { font-weight: 600; font-size: 13px; color: var(--brand); margin-bottom: 8px; }
.bank-check-grid { display: grid; grid-template-columns: repeat(2, 1fr); gap: 6px; margin-top: 10px; max-height: 220px; overflow-y: auto; }
.bank-check-item { display: flex; align-items: center; gap: 8px; padding: 6px 8px; border: 1px solid var(--border-soft); border-radius: 6px; font-size: 12.5px; cursor: pointer; }
.bank-check-item.mounted { background: var(--brand-soft); }
.mount-row { display: flex; align-items: center; justify-content: space-between; padding: 8px 10px; border: 1px solid var(--border-soft); border-radius: 8px; margin-bottom: 6px; font-size: 13px; }
.mount-q-card { display: flex; align-items: flex-start; gap: 10px; padding: 10px; border: 1px solid var(--border-soft); border-radius: 8px; margin-bottom: 8px; }
.group-dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; }
</style>
