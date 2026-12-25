<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { NTabs, NTabPane, NSpin, NEmpty, NTag, NButton, NStatistic } from 'naive-ui'
import { opsApi, studyApi } from '@/api'
import MarkdownView from '@/components/MarkdownView.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'

const route = useRoute()
const scope = computed(() => {
  const s = String(route.query.scope || '')
  return ['408', 'math'].includes(s) ? s : 'all'
})

const loading = ref(false)
const stats = ref<any>({})
const center = ref<{ favorites: any[]; notes: any[] }>({ favorites: [], notes: [] })
const detailId = ref<number | null>(null)
const showDetail = ref(false)

const bookName = (b?: string) => ({ ds: '数据结构', co: '组成原理', os: '操作系统', net: '计网', 数学: '数学二' } as any)[b || ''] || b || ''

async function load() {
  loading.value = true
  try {
    const [d, c] = await Promise.all([opsApi.statsDashboard(scope.value), studyApi.center(scope.value)])
    stats.value = d?.kpi || {}
    center.value = c || { favorites: [], notes: [] }
  } finally { loading.value = false }
}
watch(scope, load)
onMounted(load)

function openQ(id: number) { detailId.value = id; showDetail.value = true }
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">学习中心 · 我的个人册</h1>
        <div class="page-subtitle">
          {{ scope === '408' ? '当前只展示 408 科目收藏、笔记与学习指标' : scope === 'math' ? '当前只展示数学（二）收藏与学习指标' : '跨科目汇总我的收藏、个人笔记与学习档案指标' }}
        </div>
      </div>
      <NButton size="small" @click="$router.push('/profile')">个人档案资料 →</NButton>
    </div>

    <NSpin :show="loading">
      <div class="mc-stats">
        <div class="paper-card mc-st"><NStatistic label="累计学习时长 (小时)" :value="stats.studyHours ?? 0" /><div class="muted-sm">{{ stats.timedQ ?? 0 }} 道题有计时</div></div>
        <div class="paper-card mc-st"><NStatistic label="首刷已判题" :value="stats.gradedQ ?? 0" /><div class="muted-sm">判对率 {{ stats.okRate ?? 0 }}%</div></div>
        <div class="paper-card mc-st"><NStatistic label="我的收藏" :value="center.favorites.length" /><div class="muted-sm">加星重点题</div></div>
        <div class="paper-card mc-st"><NStatistic label="我的题内笔记" :value="center.notes.length" /><div class="muted-sm">已全部找回</div></div>
      </div>

      <div class="paper-card" style="padding:16px 20px">
        <NTabs type="line" size="medium">
          <NTabPane name="fav" :tab="`收藏 (${center.favorites.length})`">
            <div v-if="center.favorites.length" class="mc-list">
              <div v-for="f in center.favorites" :key="f.id" class="mc-row" @click="openQ(f.id)">
                <NTag size="small" round :bordered="false" :type="f.isOk ? 'success' : 'error'">{{ bookName(f.bookName) }} · {{ f.isOk ? '对' : '错' }}</NTag>
                <b>{{ f.qid }}</b>
                <span class="mc-prev">{{ String(f.preview || '').replace(/<[^>]+>|\$/g, '').slice(0, 90) }}</span>
                <span class="muted-sm">{{ f.score }}/{{ f.maxScore }}</span>
              </div>
            </div>
            <NEmpty v-else description="还没有加星收藏的题。在做题详情题卡右上角点 ☆ 即可加入收藏" style="padding:40px 0" />
          </NTabPane>
          <NTabPane name="note" :tab="`笔记 (${center.notes.length})`">
            <div v-if="center.notes.length" class="mc-notes">
              <div v-for="n in center.notes" :key="n.id" class="paper-card mc-note-card" @click="openQ(n.id)">
                <div class="mcn-head"><b>{{ n.qid }}</b><NTag size="tiny" :bordered="false">{{ bookName(n.bookName) }}</NTag></div>
                <div class="mcn-body"><MarkdownView :text="n.personalNote" compact /></div>
                <div class="muted-sm mcn-prev">关联题：{{ String(n.preview || '').replace(/<[^>]+>/g, '').slice(0, 60) }}</div>
              </div>
            </div>
            <NEmpty v-else description="还没有个人笔记，可在任意题卡「我的笔记」标签页记录" style="padding:40px 0" />
          </NTabPane>
          <NTabPane name="data" tab="数据概览">
            <p class="muted-sm">查看完整得分走势、错题闭环漏斗与失分归因，请前往「统计大盘」。</p>
            <NButton type="primary" size="small" @click="$router.push({ path: '/stats', query: { scope } })">进入统计大盘 →</NButton>
          </NTabPane>
        </NTabs>
      </div>
    </NSpin>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" />
  </div>
</template>

<style scoped>
.mc-stats { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 12px; margin-bottom: 14px; }
.mc-st { padding: 14px 18px; }
.mc-list { display: flex; flex-direction: column; gap: 8px; }
.mc-row { display: flex; align-items: center; gap: 10px; padding: 10px 12px; border-radius: 8px; background: var(--paper-bg); cursor: pointer; }
.mc-row:hover { background: var(--paper-card-hover); }
.mc-prev { flex: 1; min-width: 0; font-size: 12.5px; color: var(--ink-secondary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mc-notes { display: grid; grid-template-columns: repeat(auto-fill, minmax(320px, 1fr)); gap: 12px; }
.mc-note-card { padding: 12px 14px; cursor: pointer; }
.mcn-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.mcn-body { max-height: 130px; overflow: hidden; font-size: 13px; }
.mcn-prev { margin-top: 8px; font-size: 11px; }
</style>
