<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  NAlert, NButton, NCheckbox, NDrawer, NDrawerContent, NInput, NInputNumber, NPopconfirm, NSelect, NSpin, NTag, useMessage,
} from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { bankApi, viewApi } from '@/api'
import DragSortList from '@/components/DragSortList.vue'
import { groupBankOptions, bankOptionFilter } from '@/utils/bankOptions'
import CrossBankPickerModal from '@/components/CrossBankPickerModal.vue'
import { qTypeLabel } from '@/utils/questionOptions'

/**
 * 共享「管理题单」抽屉：视图自有有序快照题单。
 * - 跨题库增删与穿插拖拽；每题可改视图题号（itemNo）与本视图满分覆盖（maxScoreOverride）。
 * - 题库后续加题不自动联动，提供「同步题库新增题」显式同步。
 */
const props = defineProps<{ show: boolean; view: any | null }>()
const emit = defineEmits<{ (e: 'update:show', v: boolean): void; (e: 'changed'): void }>()

const message = useMessage()
const loading = ref(false)
const items = ref<any[]>([])
const banks = ref<any[]>([])
const bankGroups = ref<any[]>([])
const sourceBanks = ref<any[]>([])
const syncData = ref<{ totalNew: number; groups: any[] }>({ totalNew: 0, groups: [] })
const importBankIds = ref<number[]>([])
const importing = ref(false)
const showPicker = ref(false)
const savingRow = ref<number | null>(null)
const selectedIds = ref<number[]>([])
const batchRemoving = ref(false)
const allChecked = computed(() => items.value.length > 0 && selectedIds.value.length === items.value.length)
const partlyChecked = computed(() => selectedIds.value.length > 0 && selectedIds.value.length < items.value.length)

function toggleAll(checked: boolean) {
  selectedIds.value = checked ? items.value.map(it => Number(it.questionId)) : []
}
function invertSelection() {
  const cur = new Set(selectedIds.value)
  selectedIds.value = items.value.map(it => Number(it.questionId)).filter(id => !cur.has(id))
}
function toggleRow(id: number, checked: boolean) {
  const set = new Set(selectedIds.value)
  if (checked) set.add(id); else set.delete(id)
  selectedIds.value = Array.from(set)
}

const vid = computed(() => Number(props.view?.id || 0))
const bankOptions = computed(() => groupBankOptions(banks.value, bankGroups.value, {
  labelOf: b => `${b.name}${b.questionCount != null ? `（${b.questionCount}题）` : ''}`,
}))

watch(() => props.show, (v) => { if (v && props.view?.id) loadAll() })

async function loadAll() {
  if (!vid.value) return
  loading.value = true
  try {
    const [it, bs] = await Promise.all([viewApi.items(vid.value), bankApi.list()])
    items.value = it || []
    selectedIds.value = []
    banks.value = bs?.banks || []
    bankGroups.value = bs?.groups || []
    await Promise.all([refreshSourcesAndSync()])
  } catch (e: any) { message.error(e?.message || '加载视图题单失败') } finally { loading.value = false }
}

async function refreshSourcesAndSync() {
  if (!vid.value) return
  const [sb, sc] = await Promise.all([viewApi.sourceBanks(vid.value), viewApi.syncCandidates(vid.value)])
  sourceBanks.value = sb || []
  syncData.value = sc || { totalNew: 0, groups: [] }
}

async function onImportBanks() {
  if (!importBankIds.value.length) { message.warning('请先选择要导入的普通题库'); return }
  importing.value = true
  try {
    const r: any = await viewApi.importBanks(vid.value, importBankIds.value)
    message.success(`已从题库导入 ${r?.added ?? 0} 道题（已自动跳过题单中已有的题）`)
    importBankIds.value = []
    await loadAll()
    emit('changed')
  } catch {} finally { importing.value = false }
}

async function onPick(ids: number[], sourceBankId?: number) {
  if (!ids?.length) return
  try {
    const r: any = await viewApi.addItems(vid.value, ids, sourceBankId)
    message.success(`已追加 ${r?.added ?? 0} 道题到本视图题单末尾（跳过已存在 ${r?.skipped ?? 0} 道）`)
    await loadAll()
    emit('changed')
  } catch {}
}

async function syncNew(allGroups?: any[]) {
  const groups = allGroups || syncData.value.groups || []
  const ids: number[] = []
  const seen = new Set<number>()
  for (const g of groups) for (const qid of (g.questionIds || [])) {
    const n = Number(qid)
    if (!seen.has(n)) { seen.add(n); ids.push(n) }
  }
  if (!ids.length) { message.info('来源题库暂无新题需要同步'); return }
  importing.value = true
  try {
    const r: any = await viewApi.addItems(vid.value, ids)
    message.success(`已同步追加 ${r?.added ?? 0} 道新增题到本视图题单末尾`)
    await loadAll()
    emit('changed')
  } catch {} finally { importing.value = false }
}

async function onReorder(next: any[]) {
  items.value = next
  try {
    await viewApi.reorderItems(vid.value, next.map(i => Number(i.questionId)))
    emit('changed')
  } catch (e: any) {
    message.error(e?.message || '题单排序保存失败')
    await loadAll()
  }
}

function onItemNoChange(it: any, v: string | null) {
  it.itemNo = v || ''
  saveMeta(it)
}

function onMaxScoreChange(it: any, v: number | null) {
  it.maxScoreOverride = v != null ? Number(v) : null
  saveMeta(it)
}

async function saveMeta(it: any) {
  if (!vid.value || !it?.questionId) return
  savingRow.value = Number(it.questionId)
  try {
    await viewApi.updateItem(vid.value, Number(it.questionId), {
      itemNo: it.itemNo || null,
      maxScoreOverride: it.maxScoreOverride != null && it.maxScoreOverride !== ('' as any) ? Number(it.maxScoreOverride) : null,
    })
    const d: any = it.maxScoreOverride != null && it.maxScoreOverride !== ('' as any) ? Number(it.maxScoreOverride) : Number(it.defaultScore || 0)
    it.effectiveMaxScore = d
    it.maxScore = d
    emit('changed')
  } catch (e: any) {
    message.error(e?.message || '题单参数保存失败，请重试')
  } finally { savingRow.value = null }
}

async function removeItem(it: any) {
  try {
    await viewApi.removeItems(vid.value, [Number(it.questionId)])
    const id = Number(it.questionId)
    items.value = items.value.filter(x => Number(x.questionId) !== id)
    selectedIds.value = selectedIds.value.filter(sid => sid !== id)
    message.success('已从本视图题单移出（不影响原题库与历史作答快照）')
    await refreshSourcesAndSync()
    emit('changed')
  } catch {}
}

async function removeSelected() {
  const ids = selectedIds.value.slice()
  if (!ids.length || batchRemoving.value) return
  batchRemoving.value = true
  try {
    await viewApi.removeItems(vid.value, ids)
    const removed = new Set(ids)
    items.value = items.value.filter(x => !removed.has(Number(x.questionId)))
    selectedIds.value = []
    message.success(`已从本视图题单批量移出 ${ids.length} 道题（不影响原题库与历史作答快照）`)
    await refreshSourcesAndSync()
    emit('changed')
  } catch (e: any) {
    message.error(e?.message || '批量移出失败，请重试')
  } finally { batchRemoving.value = false }
}

function onClose(v: boolean) {
  emit('update:show', v)
  if (!v) emit('changed')
}
</script>

<template>
  <NDrawer :show="show" width="min(900px, calc(100vw - 70px))" placement="right" @update:show="onClose">
    <NDrawerContent closable>
      <template #header>管理题单 · {{ view?.name }}</template>
      <NAlert type="info" :bordered="false" style="margin-bottom:14px">
        视图拥有自己独立的<strong>有序快照题单</strong>：跨库增删、穿插拖拽、自定义题号与满分调整都只影响本视图，绝不修改任何题库；题库后续新增的题目也不会自动闯入本视图，可用下方「同步题库新增题」显式追加。
      </NAlert>

      <div class="vid-import-bar">
        <div style="flex:1; min-width:260px">
          <div class="muted-sm" style="margin-bottom:4px">从普通题库导入（可多选，名称含「试卷」的题库同样只是普通题库）</div>
          <NSelect
            v-model:value="importBankIds"
            multiple
            filterable
            :filter="bankOptionFilter"
            :max-tag-count="'responsive'"
            :options="bankOptions"
            placeholder="输入题库名或分组名搜索（空格可多关键词），可多选"
            size="small"
          />
        </div>
        <div style="display:flex; gap:6px; flex-wrap:wrap">
          <NButton size="small" type="primary" :loading="importing" :disabled="!importBankIds.length" @click="onImportBanks">导入所选库快照</NButton>
          <NButton size="small" secondary type="primary" @click="showPicker = true">跨库挑选单题</NButton>
        </div>
      </div>

      <div class="vid-sync-box">
        <div style="display:flex; justify-content:space-between; align-items:center; flex-wrap:wrap; gap:8px">
          <div>
            <b style="font-size:13px">同步题库新增题</b>
            <span class="muted-sm" style="margin-left:8px">来源库 {{ sourceBanks.length }} 个 · 待同步新题 <b :style="{ color: syncData.totalNew ? 'var(--brand)' : 'inherit' }">{{ syncData.totalNew }}</b> 道</span>
          </div>
          <NButton v-if="syncData.totalNew > 0" size="small" type="warning" secondary :loading="importing" @click="syncNew()">一键同步全部新增（{{ syncData.totalNew }}）</NButton>
        </div>
        <div v-if="syncData.groups?.length" style="margin-top:8px; display:flex; flex-direction:column; gap:6px">
          <div v-for="g in syncData.groups" :key="g.bankId" style="display:flex; justify-content:space-between; align-items:center; gap:8px; font-size:12.5px; padding:5px 8px; background:var(--paper-bg-soft); border-radius:6px">
            <span>{{ g.bankName }} · <b>{{ g.newCount }}</b> 道新题未在视图中</span>
            <NButton size="tiny" quaternary type="primary" @click="syncNew([g])">同步该库新增</NButton>
          </div>
        </div>
        <div v-else class="muted-sm" style="margin-top:6px">当前来源题库中的题目都已收录进本视图题单（或尚未从题库导入过）。</div>
      </div>

      <div style="display:flex; justify-content:space-between; align-items:center; margin:12px 0 8px; flex-wrap:wrap; gap:8px">
        <div style="display:flex; align-items:center; gap:10px; flex-wrap:wrap">
          <NCheckbox
            v-if="items.length"
            :checked="allChecked"
            :indeterminate="partlyChecked"
            @update:checked="toggleAll"
          >
            <b>全选</b>
          </NCheckbox>
          <b>本视图有序题单（{{ items.length }} 题 · 按住手柄拖拽穿插调序）</b>
        </div>
        <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap">
          <template v-if="selectedIds.length">
            <NButton size="tiny" quaternary @click="invertSelection">反选</NButton>
            <NButton size="tiny" quaternary @click="selectedIds = []">清空选择</NButton>
            <span class="muted-sm">已选 <b style="color:var(--brand)">{{ selectedIds.length }}</b> 题</span>
            <NPopconfirm positive-text="确认移出" negative-text="取消" @positive-click="removeSelected">
              <template #trigger>
                <NButton size="small" type="error" secondary :loading="batchRemoving">批量移出（{{ selectedIds.length }}）</NButton>
              </template>
              确定从本视图题单移出选中的 {{ selectedIds.length }} 道题？只影响本视图，不影响原题库与历史作答快照。
            </NPopconfirm>
          </template>
          <span v-else class="muted-sm">勾选题目可批量移出 · 题号/满分留空用默认</span>
        </div>
      </div>

      <NSpin :show="loading">
        <DragSortList v-if="items.length" :items="items" item-key="questionId" @change="onReorder">
          <template #default="{ item: it, index }">
            <div class="vid-row" style="margin-bottom:6px" :style="selectedIds.includes(Number(it.questionId)) ? 'border-color:var(--brand); background:var(--brand-soft, var(--paper-bg-soft))' : ''">
              <NCheckbox
                :checked="selectedIds.includes(Number(it.questionId))"
                style="margin-top:2px; flex-shrink:0"
                @update:checked="(v: boolean) => toggleRow(Number(it.questionId), v)"
              />
              <div style="flex:1; min-width:0">
                <div style="display:flex; align-items:center; gap:6px; flex-wrap:wrap">
                  <span class="muted-sm">#{{ index + 1 }}</span>
                  <NTag size="tiny" :bordered="false" type="info">{{ it.qid || it.questionId }}</NTag>
                  <NTag size="tiny" :bordered="false">{{ qTypeLabel(it.qType) }}</NTag>
                  <span v-if="it.subNo" class="muted-sm">题序 {{ it.subNo }}</span>
                  <span class="muted-sm">默认满分 {{ it.defaultScore }}</span>
                </div>
                <div class="vid-stem">{{ it.stemPreview || it.stem_preview }}</div>
              </div>
              <div class="vid-meta">
                <div style="display:flex; flex-direction:column; gap:2px">
                  <span class="muted-sm" style="font-size:11px">视图题号</span>
                  <NInput :value="it.itemNo || ''" size="tiny" placeholder="自动" style="width:82px" @update:value="(v: string) => { it.itemNo = v }" @change="(v: string) => onItemNoChange(it, v)" />
                </div>
                <div style="display:flex; flex-direction:column; gap:2px">
                  <span class="muted-sm" style="font-size:11px">满分覆盖</span>
                  <NInputNumber :value="it.maxScoreOverride" :min="0" :max="1000" :show-button="false" size="tiny" placeholder="默认" style="width:98px" @update:value="(v: number | null) => { it.maxScoreOverride = v }" @change="(v: number | null) => onMaxScoreChange(it, v)" />
                </div>
                <div style="display:flex; flex-direction:column; align-items:center; justify-content:flex-end; padding-bottom:2px; min-width:54px">
                  <span v-if="savingRow === Number(it.questionId)" class="muted-sm" style="font-size:11px">保存中</span>
                  <NPopconfirm positive-text="移出" negative-text="取消" @positive-click="removeItem(it)">
                    <template #trigger><NButton size="tiny" quaternary type="error">移出</NButton></template>
                    只从本视图题单移出这道题？不影响题库原题与历史作答批次快照。
                  </NPopconfirm>
                </div>
              </div>
            </div>
          </template>
        </DragSortList>
        <AppEmpty v-else-if="!loading" description="本视图题单还是空的。可在上方选择普通题库导入快照，或点击「跨库挑选单题」自由组合。" style="padding:36px 0" />
      </NSpin>
    </NDrawerContent>
    <CrossBankPickerModal v-model:show="showPicker" title="跨题库挑选题目进入本视图题单" @pick="onPick" />
  </NDrawer>
</template>

<style scoped>
.vid-import-bar { display: flex; align-items: flex-end; justify-content: space-between; gap: 10px; flex-wrap: wrap; margin-bottom: 12px; }
.vid-sync-box { padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-bg-soft); margin-bottom: 12px; }
.vid-row { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; padding: 9px 10px; border: 1px solid var(--border-soft); border-radius: 9px; background: var(--paper-bg, #fff); }
.vid-stem { margin-top: 4px; font-size: 12.5px; color: var(--ink-secondary); display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; line-height: 1.5; }
.vid-meta { display: flex; align-items: flex-end; gap: 8px; flex-shrink: 0; }
@media (max-width: 860px) { .vid-row { flex-direction: column; } }
</style>
