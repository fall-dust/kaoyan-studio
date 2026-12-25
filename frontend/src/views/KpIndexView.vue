<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { NRadioGroup, NRadioButton, NSpin, NModal, NTag, NEmpty, NInput } from 'naive-ui'
import { studyApi } from '@/api'
import MarkdownView from '@/components/MarkdownView.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'

const book = ref('ds')
const loading = ref(false)
const data = ref<any>({ years: [], rows: [] })
const kw = ref('')
const cellModal = ref(false)
const cellInfo = ref<{ chapter: string; year: string; list: any[] } | null>(null)
const detailId = ref<number | null>(null)
const showDetail = ref(false)

const filteredRows = computed(() => {
  const k = kw.value.trim().toLowerCase()
  if (!k) return data.value.rows || []
  return (data.value.rows || []).filter((r: any) => String(r.chapter).toLowerCase().includes(k))
})

async function load() {
  loading.value = true
  try { data.value = await studyApi.kpIndex(book.value) } finally { loading.value = false }
}
watch(book, load)
onMounted(load)

function openCell(chapter: string, year: string, list: any[]) {
  cellInfo.value = { chapter, year, list }
  cellModal.value = true
}
function openDetail(id: number) { detailId.value = id; showDetail.value = true }
function cellClass(list: any[]) {
  const items = list || []
  if (items.some(q => q.isOk === 0)) return 'c-bad'
  if (items.length && items.every(q => q.isOk === 1)) return 'c-ok'
  return 'c-part'
}
function cellShort(q: any) {
  return q.isOk === 1 ? '对' : q.isOk === 0 ? '错' : '—'
}
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">真题知识点年份双向索引</h1>
        <div class="page-subtitle">横轴为真题年份，纵轴为章节/考点归属；绿=判对、橙=部分得分、红=失分、灰=未判，点击格子直接查看该考点历年真题与判卷详情</div>
      </div>
      <NInput v-model:value="kw" size="small" clearable placeholder="筛选章节名…" style="width:200px" />
    </div>

    <div class="paper-card" style="padding:12px 16px; margin-bottom:14px">
      <NRadioGroup v-model:value="book">
        <NRadioButton value="ds">数据结构</NRadioButton>
        <NRadioButton value="co">计算机组成原理</NRadioButton>
        <NRadioButton value="os">操作系统</NRadioButton>
        <NRadioButton value="net">计算机网络</NRadioButton>
        <NRadioButton value="math">考研数学（二）</NRadioButton>
      </NRadioGroup>
    </div>

    <NSpin :show="loading">
      <div class="paper-card kp-table-wrap">
        <table class="kp-table">
          <thead>
            <tr>
              <th class="kp-th-chap">章节 / 知识点</th>
              <th v-for="y in data.years" :key="y">{{ y }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in filteredRows" :key="row.chapter">
              <td class="kp-td-chap">
                <b>{{ row.chapter }}</b>
                <span class="kp-cnt">{{ row.total }} 题</span>
              </td>
              <td v-for="y in data.years" :key="y" class="kp-td-cell">
                <template v-if="row.cells[y]?.length">
                  <button class="kp-chip" :class="cellClass(row.cells[y])" @click="openCell(row.chapter, y, row.cells[y])">
                    {{ row.cells[y].length > 1 ? row.cells[y].length : cellShort(row.cells[y][0]) }}
                  </button>
                </template>
                <span v-else class="kp-none">·</span>
              </td>
            </tr>
          </tbody>
        </table>
        <NEmpty v-if="!filteredRows.length && !loading" description="该科目暂无章节数据" style="padding:30px 0" />
      </div>
    </NSpin>

    <NModal v-model:show="cellModal" preset="card" :title="cellInfo ? `${cellInfo.year} 年 · ${cellInfo.chapter}` : ''" style="width:480px" :bordered="false">
      <template v-if="cellInfo">
        <div v-for="q in cellInfo.list" :key="q.id" class="cell-q-row" @click="cellModal = false; openDetail(q.id)">
          <NTag size="small" round :bordered="false" :type="q.isOk === 1 ? 'success' : q.isOk === 0 ? 'error' : 'default'">
            {{ q.isOk === 1 ? '对' : q.isOk === 0 ? '错' : '未判' }}
          </NTag>
          <b>{{ q.qid }}</b>
          <span style="flex:1" />
          <span class="muted-sm">{{ q.score }} / {{ q.maxScore }} 分</span>
        </div>
      </template>
    </NModal>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" />
  </div>
</template>

<style scoped>
.kp-table-wrap { overflow-x: auto; padding: 14px; }
.kp-table { border-collapse: collapse; width: 100%; font-size: 12.5px; }
.kp-table th { padding: 9px 8px; font-size: 12px; color: var(--ink-muted); border-bottom: 1px solid var(--border-soft); position: sticky; top: 0; background: var(--paper-card); }
.kp-th-chap { text-align: left !important; min-width: 190px; }
.kp-td-chap { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--border-soft); color: var(--ink-primary); }
.kp-cnt { font-size: 11px; color: var(--ink-muted); margin-left: 8px; font-weight: 400; }
.kp-td-cell { text-align: center; padding: 6px 4px; border-bottom: 1px solid var(--border-soft); }
.kp-chip { min-width: 28px; height: 28px; padding: 0 6px; border-radius: 6px; border: none; font-weight: 700; cursor: pointer; font-size: 12px; }
.kp-chip.c-ok { background: rgba(59,155,118,.2); color: #2c7d5d; }
.kp-chip.c-part { background: rgba(212,154,42,.24); color: #a06d10; }
.kp-chip.c-bad { background: rgba(211,84,69,.2); color: #c44334; }
.kp-chip.c-none { background: var(--paper-bg-soft); color: var(--ink-muted); }
.kp-none { color: var(--ink-muted); opacity: .35; }
.cell-q-row { display: flex; align-items: center; gap: 10px; padding: 10px; border-radius: 8px; cursor: pointer; }
.cell-q-row:hover { background: var(--paper-bg-soft); }
</style>
