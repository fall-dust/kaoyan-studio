<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NButton, NSpin, useDialog, useMessage } from 'naive-ui'
import { CircleAlert, CircleCheck, History, RefreshCw, Waypoints } from '@lucide/vue'
import { kbApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import AppEmpty from '@/components/AppEmpty.vue'
import KbHeader from './KbHeader.vue'
import { fmtNum, fmtTime } from './format'

/** 索引同步：业务数据的编入状态 + 知识层构成 + 任务流水，一眼判断「检索是否吃到了最新数据」 */
const message = useMessage()
const dialog = useDialog()
const auth = useAuthStore()

const loading = ref(true)
const busy = ref(false)
const stats = ref<any>({})
const overview = ref<any>({})
const jobs = ref<any[]>([])

const canSync = computed(() => auth.hasPerm('kb:sync'))

const rows = computed(() => [
  { key: 'QUESTION', name: '题目', hint: '题干 + 参考答案 + 解析，按可见性编入', accent: 'q' },
  { key: 'NOTE', name: '笔记', hint: '本人笔记全文与关联题号', accent: 'n' },
  { key: 'STATS', name: '学习画像', hint: '作答统计与薄弱章节 Top5', accent: 's' },
].map(r => {
  const s = stats.value?.[r.key] || {}
  return { ...r, indexed: Number(s.indexed || 0), lastAt: s.lastAt ? fmtTime(s.lastAt) : '未同步' }
}))

/** 资料文档的数量与分块走 overview 口径：排除题目/笔记/画像这些自动索引文档，否则会和来源数重复计数 */
const myDocs = computed(() => Number(overview.value?.myDocs || 0))
const myDocChunks = computed(() => Number(overview.value?.myChunks || 0))

const composition = computed(() => {
  const q = Number(stats.value?.QUESTION?.indexed || 0)
  const n = Number(stats.value?.NOTE?.indexed || 0)
  const s = Number(stats.value?.STATS?.indexed || 0)
  const d = myDocChunks.value
  const total = q + n + s + d
  const seg = (v: number) => (total ? Math.round((v / total) * 1000) / 10 : 0)
  return {
    total,
    items: [
      { key: 'q', name: '题目', value: q, pct: seg(q) },
      { key: 'n', name: '笔记', value: n, pct: seg(n) },
      { key: 's', name: '画像', value: s, pct: seg(s) },
      { key: 'd', name: '资料分块', value: d, pct: seg(d) },
    ],
  }
})

/** 占比低于 0.1% 时不要四舍五入成 0%，否则「有 1 条」和「没有」看起来一样 */
function pctLabel(value: number, pct: number) {
  if (!value) return '0%'
  return pct < 0.1 ? '<0.1%' : `${pct}%`
}

const lastJob = computed(() => jobs.value[0])

async function load() {
  loading.value = true
  try {
    const [s, j, ov] = await Promise.all([
      kbApi.sources(),
      kbApi.jobs().catch(() => []),
      kbApi.overview().catch(() => ({})),
    ])
    stats.value = s || {}
    jobs.value = Array.isArray(j) ? j : []
    overview.value = ov || {}
  } catch (e: any) {
    message.error(e?.message || '同步状态加载失败')
  } finally {
    loading.value = false
  }
}

async function run(kind: 'INCR' | 'FULL') {
  busy.value = true
  try {
    await kbApi.sync(kind)
    message.success(kind === 'FULL' ? '全量重建完成' : '增量同步完成')
    await load()
  } catch (e: any) {
    message.error(e?.message || '同步失败')
  } finally {
    busy.value = false
  }
}

function askFull() {
  dialog.warning({
    title: '全量重建索引',
    content: '会清空并按当前数据重新编入本账号的全部业务知识，耗时比增量长。日常更新用「增量同步」即可。',
    positiveText: '开始重建',
    negativeText: '取消',
    onPositiveClick: () => run('FULL'),
  })
}

function stateText(state: string) {
  return state === 'DONE' ? '完成' : state === 'FAILED' ? '失败' : state === 'RUNNING' ? '进行中' : state || '待处理'
}

function stateTone(state: string) {
  return state === 'DONE' ? 'ok' : state === 'FAILED' ? 'bad' : 'busy'
}

function progress(job: any) {
  const total = Number(job.total || 0)
  if (!total) return job.state === 'DONE' ? 100 : 6
  return Math.min(100, Math.round((Number(job.done || 0) / total) * 100))
}

onMounted(load)
</script>

<template>
  <KbHeader
    title="索引同步"
    description="把题目、笔记与学习画像编入知识层。同步严格按当前账号的可见性执行，不会把别人私有的内容编进来。"
  >
    <template #actions>
      <NButton secondary :disabled="!canSync" :loading="busy" @click="run('INCR')">
        <template #icon><RefreshCw :size="15" /></template>增量同步
      </NButton>
      <NButton type="primary" :disabled="!canSync" :loading="busy" @click="askFull">全量重建</NButton>
    </template>

    <p v-if="!canSync" class="lock-note">
      <CircleAlert :size="14" />
      当前账号没有「知识索引重建」权限（kb:sync），可以查看同步状态但不能触发同步。
    </p>

    <NSpin :show="loading">
      <div class="sync">
        <div class="grid">
          <!-- 来源编入 -->
          <section class="kbx-panel">
            <header class="kbx-panel-head">
              <h2 class="kbx-panel-title"><Waypoints :size="15" />来源编入</h2>
              <span class="kbx-panel-sub">
                上次同步 · {{ lastJob ? fmtTime(lastJob.finishedAt || lastJob.startedAt) : '尚未同步' }}
              </span>
            </header>
            <ul class="src-rows">
              <li v-for="r in rows" :key="r.key" class="src-row">
                <span class="src-mark" :class="r.accent" />
                <div class="src-main">
                  <strong>{{ r.name }}</strong>
                  <em>{{ r.hint }}</em>
                </div>
                <div class="src-count">
                  <b class="kbx-num">{{ fmtNum(r.indexed) }}</b><span>条</span>
                </div>
                <div class="src-time">
                  <span class="kbx-tone">
                    <i class="kbx-dot" :class="r.indexed ? 'ok' : 'idle'" />
                    {{ r.indexed ? r.lastAt : '未编入' }}
                  </span>
                </div>
              </li>
            </ul>
            <p class="src-foot">
              题目与笔记的编入受可见性约束：他人私有的题目不会为你的检索命中，也不会出现在 AI 引用中。
            </p>
          </section>

          <!-- 知识层构成 -->
          <section class="kbx-panel">
            <header class="kbx-panel-head">
              <h2 class="kbx-panel-title"><History :size="15" />知识层构成</h2>
              <span class="kbx-panel-sub">共 {{ fmtNum(composition.total) }} 个可检索单元</span>
            </header>
            <div class="comp">
              <div class="comp-bar">
                <span
                  v-for="it in composition.items" :key="it.key" class="comp-seg" :class="it.key"
                  :style="{ width: Math.max(it.value ? 3 : 0, it.pct) + '%' }" :title="`${it.name} ${it.value}`"
                />
                <span v-if="!composition.total" class="comp-seg empty" style="width: 100%" />
              </div>
              <ul class="comp-legend">
                <li v-for="it in composition.items" :key="it.key">
                  <span class="legend-dot" :class="it.key" />
                  <span class="legend-name">{{ it.name }}</span>
                  <span class="legend-value kbx-num">{{ fmtNum(it.value) }}</span>
                  <span class="legend-pct">{{ pctLabel(it.value, it.pct) }}</span>
                </li>
              </ul>
              <div class="comp-mine">
                <div><span class="kbx-label">我的资料文档</span><b class="kbx-num">{{ fmtNum(myDocs) }}</b></div>
                <div><span class="kbx-label">资料分块</span><b class="kbx-num">{{ fmtNum(myDocChunks) }}</b></div>
              </div>
            </div>
          </section>
        </div>

        <!-- 任务流水 -->
        <section class="kbx-panel">
          <header class="kbx-panel-head">
            <h2 class="kbx-panel-title"><History :size="15" />任务流水</h2>
            <NButton text size="tiny" @click="load">刷新</NButton>
          </header>
          <ol v-if="jobs.length" class="runs">
            <li v-for="j in jobs" :key="j.id" class="run">
              <span class="run-state" :class="stateTone(j.state)">
                <CircleCheck v-if="j.state === 'DONE'" :size="13" />
                <CircleAlert v-else :size="13" />
              </span>
              <div class="run-body">
                <div class="run-top">
                  <strong>{{ j.kind === 'FULL' ? '全量重建' : '增量同步' }}</strong>
                  <span class="run-badge" :class="stateTone(j.state)">{{ stateText(j.state) }}</span>
                  <span class="run-count">{{ j.done }}/{{ j.total }} 条<span v-if="j.failed"> · 失败 {{ j.failed }}</span></span>
                  <span class="run-when">{{ fmtTime(j.finishedAt || j.startedAt) }}</span>
                </div>
                <div class="run-bar"><i :class="stateTone(j.state)" :style="{ width: progress(j) + '%' }" /></div>
                <p class="run-note">{{ j.message || '—' }}</p>
              </div>
            </li>
          </ol>
          <div v-else class="runs-empty">
            <AppEmpty size="small" description="还没有同步记录" hint="点击右上角「增量同步」，把题目与笔记编入知识层" />
          </div>
        </section>
      </div>
    </NSpin>
  </KbHeader>
</template>

<style scoped>
.sync { display: flex; flex-direction: column; gap: 16px; }
.lock-note {
  display: flex; align-items: center; gap: 7px; margin: 0; padding: 9px 13px;
  font-size: 12px; color: var(--st-part-text);
  background: var(--st-part-bg); border: 1px solid var(--st-part-border); border-radius: var(--radius-sm);
}
.grid { display: grid; grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr); gap: 16px; align-items: start; }

/* ---- 来源行 ---- */
.src-rows { list-style: none; margin: 0; padding: 0; }
.src-row {
  display: grid; grid-template-columns: 3px minmax(0, 1fr) 84px 108px;
  align-items: center; gap: 13px; padding: 14px 16px; border-bottom: 1px solid var(--border-soft);
}
.src-row:last-child { border-bottom: 0; }
.src-mark { width: 3px; height: 26px; border-radius: 2px; background: var(--brand); opacity: .55; }
.src-mark.n { background: var(--st-part-text); }
.src-mark.s { background: var(--st-mine-text); }
.src-main { display: flex; flex-direction: column; gap: 3px; min-width: 0; }
.src-main strong { font-size: 13px; color: var(--ink-primary); }
.src-main em { font-style: normal; font-size: 11px; color: var(--ink-muted); line-height: 1.6; }
.src-count { display: flex; align-items: baseline; gap: 3px; justify-content: flex-end; }
.src-count b { font-family: var(--font-serif); font-size: 20px; color: var(--ink-primary); }
.src-count span { font-size: 10.5px; color: var(--ink-muted); }
.src-time { text-align: right; font-size: 11px; }
.src-foot {
  margin: 0; padding: 10px 16px; font-size: 11px; line-height: 1.7; color: var(--ink-muted);
  background: var(--paper-bg-soft); border-top: 1px solid var(--border-soft);
}

/* ---- 构成 ---- */
.comp { padding: 16px; display: flex; flex-direction: column; gap: 14px; }
.comp-bar { display: flex; height: 8px; border-radius: 4px; overflow: hidden; background: var(--paper-bg-soft); }
.comp-seg { height: 100%; transition: width var(--dur-slow) var(--ease-out); }
.comp-seg.q { background: var(--brand); opacity: .8; }
.comp-seg.n { background: var(--st-part-text); opacity: .85; }
.comp-seg.s { background: var(--st-mine-text); opacity: .85; }
.comp-seg.d { background: color-mix(in srgb, var(--ink-secondary) 55%, transparent); }
.comp-seg.empty { background: var(--border-soft); }
.comp-legend { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 7px; }
.comp-legend li { display: flex; align-items: center; gap: 7px; font-size: 11.5px; color: var(--ink-secondary); }
.legend-dot { width: 7px; height: 7px; border-radius: 2px; flex: none; }
.legend-dot.q { background: var(--brand); }
.legend-dot.n { background: var(--st-part-text); }
.legend-dot.s { background: var(--st-mine-text); }
.legend-dot.d { background: color-mix(in srgb, var(--ink-secondary) 55%, transparent); }
.legend-name { flex: 1; }
.legend-value { color: var(--ink-primary); }
.legend-pct { color: var(--ink-muted); font-size: 10.5px; min-width: 44px; text-align: right; }
.comp-mine { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; padding-top: 12px; border-top: 1px dashed var(--border-soft); }
.comp-mine div { display: flex; flex-direction: column; gap: 4px; }
.comp-mine b { font-family: var(--font-serif); font-size: 18px; color: var(--ink-primary); }

/* ---- 任务流水 ---- */
.runs { list-style: none; margin: 0; padding: 4px 0; }
.run { display: flex; gap: 11px; padding: 11px 16px; border-bottom: 1px solid var(--border-soft); }
.run:last-child { border-bottom: 0; }
.run-state {
  flex: none; width: 22px; height: 22px; border-radius: 50%; display: inline-flex;
  align-items: center; justify-content: center; margin-top: 1px;
}
.run-state.ok { color: var(--st-right-text); background: var(--st-right-bg); }
.run-state.busy { color: var(--st-part-text); background: var(--st-part-bg); }
.run-state.bad { color: var(--st-wrong-text); background: var(--st-wrong-bg); }
.run-body { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 6px; }
.run-top { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.run-top strong { font-size: 12.5px; color: var(--ink-primary); }
.run-badge { font-size: 10.5px; padding: 1px 6px; border-radius: var(--radius-xs); }
.run-badge.ok { color: var(--st-right-text); background: var(--st-right-bg); }
.run-badge.busy { color: var(--st-part-text); background: var(--st-part-bg); }
.run-badge.bad { color: var(--st-wrong-text); background: var(--st-wrong-bg); }
.run-count { font-size: 11px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }
.run-when { margin-left: auto; font-size: 11px; color: var(--ink-muted); }
.run-bar { height: 2px; border-radius: 2px; background: var(--paper-bg-soft); overflow: hidden; }
.run-bar i { display: block; height: 100%; border-radius: 2px; transition: width var(--dur-slow) var(--ease-out); }
.run-bar i.ok { background: var(--st-right-text); opacity: .6; }
.run-bar i.busy { background: var(--st-part-text); opacity: .6; }
.run-bar i.bad { background: var(--st-wrong-text); opacity: .6; }
.run-note { margin: 0; font-size: 11px; color: var(--ink-muted); line-height: 1.6; }
.runs-empty { padding: 22px 16px 26px; }

@media (max-width: 1000px) {
  .grid { grid-template-columns: 1fr; }
}
@media (max-width: 640px) {
  .src-row { grid-template-columns: 3px minmax(0, 1fr) auto; }
  .src-time { grid-column: 2 / -1; text-align: left; padding-top: 2px; }
}
</style>
