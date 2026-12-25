<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NInput, NSelect, NTag, NButton, NSpin, NEmpty, NCheckbox, NPagination } from 'naive-ui'
import { bankApi, questionApi } from '@/api'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import { useDanger } from '@/composables/useDanger'

const route = useRoute()
const router = useRouter()
const { plainConfirm } = useDanger()

const loading = ref(true)
const wrongBanks = ref<any[]>([])
const selectedBankId = ref<number | null>(null)
const allQ = ref<any[]>([])
const kw = ref('')
const chapter = ref<string | null>(null)
const bookFilter = ref<string | null>((route.query.scope as any) === '408' ? '408' : (route.query.scope as any) === 'math' ? 'math' : null)
const page = ref(1)
const pageSize = ref(24)

const detailId = ref<number | null>(null)
const showDetail = ref(false)

async function load() {
  loading.value = true
  try {
    const res = await bankApi.list()
    // 错题池即 kind='WRONG' 的错题库（普通题库，可被归类）；若用户有多个错题库可下拉切换
    wrongBanks.value = (res.banks || []).filter((b: any) => b.kind === 'WRONG')
    if (!selectedBankId.value && wrongBanks.value.length) selectedBankId.value = wrongBanks.value[0].id
    if (selectedBankId.value) {
      allQ.value = await bankApi.questions(selectedBankId.value)
    } else allQ.value = []
  } finally { loading.value = false }
}
function selectPool(id: number) { selectedBankId.value = id; page.value = 1; load() }
onMounted(load)
watch(() => route.query.scope, v => {
  bookFilter.value = v === '408' ? '408' : v === 'math' ? 'math' : null
  page.value = 1
})

const chapters = computed(() => {
  const s = new Set<string>()
  allQ.value.forEach(q => { if (q.chapterName) s.add(q.chapterName) })
  return Array.from(s).sort().map(c => ({ label: c, value: c }))
})
const filtered = computed(() => {
  const k = kw.value.trim().toLowerCase()
  return allQ.value.filter(q => {
    if (bookFilter.value === 'math' && q.bookName !== '数学') return false
    if (bookFilter.value === '408' && q.bookName === '数学') return false
    if (chapter.value && q.chapterName !== chapter.value) return false
    if (k && !(`${q.qid} ${q.stemMd || ''} ${q.chapterName || ''}`.toLowerCase().includes(k))) return false
    return true
  })
})
const paged = computed(() => filtered.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value))

function removeFromPool(q: any) {
  plainConfirm('移出错题库？', `确定把 ${q.qid} 从当前错题池移出吗？（题目本身不会删除，可随时通过加回错题或重新判错自动入池）`, async () => {
    await questionApi.pool(q.id, 'out')
    await load()
  }, '移出错题库')
}
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">错题池 · 浏览与管理</h1>
        <div class="page-subtitle">错题池管理错题本身（筛选、移出、查看详情）；「错题复现」是进入答题器按四态刷题，两者互不混同</div>
      </div>
      <NButton type="primary" @click="router.push({ path: '/drill', query: (bookFilter || route.query.scope) ? { scope: bookFilter || route.query.scope } : {} })">进入错题复现 →</NButton>
    </div>

    <div v-if="wrongBanks.length > 1" class="paper-card" style="padding:10px 14px; margin-bottom:12px; display:flex; gap:8px; flex-wrap:wrap">
      <span class="muted-sm" style="align-self:center">选择错题池：</span>
      <NTag
        v-for="b in wrongBanks" :key="b.id" size="medium"
        :type="selectedBankId === b.id ? 'primary' : 'default'"
        :bordered="selectedBankId !== b.id" checkable :checked="selectedBankId === b.id"
        style="cursor:pointer" @update:checked="selectPool(b.id)"
      >{{ b.name }}（{{ b.questionCount }}）</NTag>
    </div>

    <div class="paper-card" style="padding:14px 16px; margin-bottom:14px; display:flex; gap:10px; flex-wrap:wrap; align-items:center">
      <NSelect v-model:value="bookFilter" size="small" clearable placeholder="全部科目" style="width:130px" :options="[{label:'只看 408',value:'408'},{label:'只看数学',value:'math'}]" />
      <NSelect v-model:value="chapter" size="small" clearable filterable placeholder="按章节筛选" style="width:220px" :options="chapters" />
      <NInput v-model:value="kw" size="small" clearable placeholder="搜题号 / 题干" style="width:220px" />
      <span style="flex:1" />
      <span class="muted-sm">共 {{ filtered.length }} 道错题</span>
    </div>

    <NSpin :show="loading">
      <div class="pool-grid">
        <div v-for="q in paged" :key="q.id" class="paper-card pool-card" @click="detailId = q.id; showDetail = true">
          <div class="pc-head">
            <b class="pc-qid">{{ q.qid }}</b>
            <NTag size="tiny" :bordered="false" type="info">{{ q.qType === 'choice' ? '选择' : q.qType === 'fill' ? '填空' : '解答' }}</NTag>
            <span class="muted-sm" style="margin-left:auto">{{ q.maxScore }} 分</span>
          </div>
          <div class="pc-chap" v-if="q.chapterName">{{ q.chapterName }}</div>
          <div class="pc-stem">{{ String(q.stemMd || '').replace(/<[^>]+>|\$/g, '').slice(0, 130) }}</div>
          <div class="pc-foot" @click.stop>
            <NButton size="tiny" secondary type="primary" @click="detailId = q.id; showDetail = true">查看详情</NButton>
            <NButton size="tiny" quaternary type="error" @click="removeFromPool(q)">移出池</NButton>
          </div>
        </div>
      </div>
      <NEmpty v-if="!filtered.length && !loading" description="该筛选下错题池暂无题目" style="padding:40px 0" />
      <div style="display:flex; justify-content:center; margin-top:18px">
        <NPagination v-model:page="page" :page-size="pageSize" :item-count="filtered.length" />
      </div>
    </NSpin>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" @changed="load" />
  </div>
</template>

<style scoped>
.pool-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(290px, 1fr)); gap: 12px; }
.pool-card { padding: 14px 16px; cursor: pointer; display: flex; flex-direction: column; }
.pool-card:hover { border-color: var(--brand-border); background: var(--paper-card-hover); }
.pc-head { display: flex; align-items: center; gap: 8px; }
.pc-qid { font-size: 15px; color: var(--ink-primary); }
.pc-chap { font-size: 11.5px; color: var(--brand); margin-top: 5px; }
.pc-stem { font-size: 12.8px; color: var(--ink-secondary); margin: 8px 0 12px; line-height: 1.65; flex: 1; }
.pc-foot { display: flex; justify-content: space-between; align-items: center; border-top: 1px solid var(--border-soft); padding-top: 8px; }
</style>
