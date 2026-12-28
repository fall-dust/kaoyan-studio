<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { NButton, NTag, NSpin, NProgress, NRadioGroup, NRadioButton, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { studyApi } from '@/api'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import AppIcon from '@/components/AppIcon.vue'
import { useRouter, useRoute } from 'vue-router'
import { useSpaceParam, parseEnvFromSettings } from '@/utils/spaceEnv'
import { useAppStore } from '@/stores/app'

const router = useRouter()
const route = useRoute()
const app = useAppStore()
const message = useMessage()

const scopeParam = useSpaceParam('scope', 'all')
const scope = computed(() => scopeParam.value || 'all')

interface ScopeOpt { label: string; value: string; spaceId: number | null }
const scopeOptions = computed<ScopeOpt[]>(() => {
  const list: ScopeOpt[] = []
  for (const s of (app.subsystems || []) as any[]) {
    const env = parseEnvFromSettings(s.settingsJson ?? s.settings_json)
    const sc = env.scope
    if (!sc) continue
    const name = String(s.name || s.code || sc)
    const code = String(s.code || '')
    const short = name.length <= 8 ? name : (code.length <= 8 && code ? code : name.slice(0, 8))
    if (!list.some(o => o.value === sc)) list.push({ label: short, value: sc, spaceId: Number(s.id) })
  }
  list.push({ label: '全部汇总', value: 'all', spaceId: null })
  if (!list.some(o => o.value === scope.value)) {
    list.unshift({ label: scope.value, value: scope.value, spaceId: null })
  }
  return list
})

const currentScopeLabel = computed(() => scopeOptions.value.find(o => o.value === scope.value)?.label || scope.value)
const activeOptionSpaceId = computed<number | null>(() => {
  const hit = scopeOptions.value.find(o => o.value === scope.value)
  if (hit && hit.spaceId != null) return hit.spaceId
  if (scope.value === 'all' && app.activeSubsystemId != null) return Number(app.activeSubsystemId)
  return null
})
const hubSpaceLabel = computed(() => {
  if (activeOptionSpaceId.value != null) {
    const sp: any = (app.subsystems || []).find((s: any) => Number(s.id) === Number(activeOptionSpaceId.value))
    if (sp) return String(sp.name)
  }
  return '跨空间全部'
})

function onScopeChange(v: string | number | boolean) {
  const s = String(v || 'all')
  if (s === scope.value) return
  router.replace({ path: route.path, query: { ...route.query, scope: s } })
}

const loading = ref(false)
const hub = ref<any>({ kpi: {}, today: {}, drill: {}, views: { items: [] }, weakChapters: [], rhythm: [], recentJudge: [], globalAssets: {} })
const detailId = ref<number | null>(null)
const showDetail = ref(false)

let reqSeq = 0
async function load() {
  const mySeq = ++reqSeq
  loading.value = true
  try {
    const data = await studyApi.hub({ scope: scope.value, spaceId: activeOptionSpaceId.value })
    if (mySeq !== reqSeq) return
    hub.value = data || {}
  } catch (e: any) {
    if (mySeq === reqSeq) message.error(e?.message || '学习中心数据加载失败')
  } finally {
    if (mySeq === reqSeq) loading.value = false
  }
}
watch([scope, activeOptionSpaceId], load)
onMounted(load)

const bookName = (b?: string) => ({ ds: '数据结构', co: '组成原理', os: '操作系统', net: '计网', 数学: '数学二' } as Record<string, string>)[b || ''] || b || '其他'
const cleanPlain = (s: any) => String(s || '').replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ').trim()
function openQ(id: number) { detailId.value = id; showDetail.value = true }

const hourPct = computed(() => {
  const t = hub.value.today || {}
  if (!t.goalHours || Number(t.goalHours) <= 0) return null
  return Math.round(Number(t.hours || 0) * 1000 / Number(t.goalHours)) / 10
})
const qsPct = computed(() => {
  const t = hub.value.today || {}
  if (!t.goalQs || Number(t.goalQs) <= 0) return null
  return Math.round(Number(t.judgedCnt || 0) * 1000 / Number(t.goalQs)) / 10
})

const drillSegments = computed(() => {
  const d = hub.value.drill || {}
  const total = Math.max(1, Number(d.unseen || 0) + Number(d.ok || 0) + Number(d.wrong || 0) + Number(d.skip || 0))
  return [
    { key: 'unseen', label: '未复现', val: Number(d.unseen || 0), color: 'var(--ink-muted)' },
    { key: 'ok', label: '复现对', val: Number(d.ok || 0), color: '#4caf82' },
    { key: 'wrong', label: '复现错', val: Number(d.wrong || 0), color: '#e06c60' },
    { key: 'skip', label: '跳过', val: Number(d.skip || 0), color: '#e5b04c' },
  ].map(s => ({ ...s, width: (s.val * 100 / total) + '%' }))
})

function goDrill() { router.push({ path: '/drill', query: { scope: scope.value } }) }
function goStats() { router.push({ path: '/stats', query: { scope: scope.value } }) }
function goViews() { router.push('/views') }
function goView(id: number) { router.push(`/view/${id}`) }
</script>

<template>
  <div class="page-wrap lc-wrap">
    <div class="page-head">
      <div>
        <div class="lc-title-row">
          <h1 class="page-title">学习中心</h1>
          <span class="lc-scope-pill">当前范围：{{ currentScopeLabel }}</span>
        </div>
        <div class="page-subtitle">当前科目的学习进度、错题复现任务与近期足迹；全局收藏与笔记在下方独立直达</div>
      </div>
      <div class="lc-head-right">
        <NRadioGroup :value="scope" size="small" button-style="solid" @update:value="onScopeChange">
          <NRadioButton v-for="o in scopeOptions" :key="o.value" :value="o.value">{{ o.label }}</NRadioButton>
        </NRadioGroup>
        <NButton size="small" secondary type="primary" @click="goStats">学习数据 · 深度统计 →</NButton>
      </div>
    </div>

    <NSpin :show="loading">
      <!-- 今日目标进度横幅 -->
      <div class="paper-card lc-today">
        <div class="lc-today-info">
          <div class="lc-today-title">今日进度 <span class="lc-today-scope">{{ currentScopeLabel }}</span></div>
          <div class="lc-today-nums">
            已学 <b>{{ hub.today.hours ?? 0 }}h</b><template v-if="hub.today.goalHours"> / 目标 {{ hub.today.goalHours }}h</template>
            <span class="lc-sep">·</span>
            已判 <b>{{ hub.today.judgedCnt ?? 0 }}</b> 题<template v-if="hub.today.goalQs"> / 目标 {{ hub.today.goalQs }} 题</template>
            <span v-if="hub.today.judgedCnt" class="lc-today-ok">今日判对率 {{ hub.today.okRate }}%</span>
          </div>
        </div>
        <div v-if="hourPct !== null || qsPct !== null" class="lc-today-bars">
          <div v-if="hourPct !== null" class="lc-bar-row">
            <span>时长目标</span>
            <NProgress type="line" :percentage="Math.min(100, hourPct)" :height="8" :border-radius="4" status="success" style="flex:1" />
            <b>{{ hourPct }}%</b>
          </div>
          <div v-if="qsPct !== null" class="lc-bar-row">
            <span>题量目标</span>
            <NProgress type="line" :percentage="Math.min(100, qsPct)" :height="8" :border-radius="4" status="warning" style="flex:1" />
            <b>{{ qsPct }}%</b>
          </div>
        </div>
        <div v-else class="lc-today-nogoal">
          <span>尚未在档案中设置每日目标</span>
          <NButton size="tiny" quaternary type="primary" @click="router.push('/profile')">去设置每日目标 →</NButton>
        </div>
      </div>

      <!-- 4 个核心指标 -->
      <div class="lc-kpis">
        <div class="paper-card lc-kpi">
          <div class="lc-kpi-label">累计学习时长</div>
          <div class="lc-kpi-val">{{ hub.kpi.studyHours ?? 0 }}<small>h</small></div>
          <div class="lc-kpi-sub">{{ hub.kpi.timedQ ?? 0 }} 道题有计时</div>
        </div>
        <div class="paper-card lc-kpi">
          <div class="lc-kpi-label">已判题次</div>
          <div class="lc-kpi-val">{{ hub.kpi.judgedCnt ?? 0 }}<small>次</small></div>
          <div class="lc-kpi-sub">判对率 {{ hub.kpi.okRate ?? 0 }}%</div>
        </div>
        <div class="paper-card lc-kpi">
          <div class="lc-kpi-label">本范围题目覆盖度</div>
          <div class="lc-kpi-val">{{ hub.kpi.coverageRate ?? 0 }}<small>%</small></div>
          <div class="lc-kpi-sub">已判过 {{ hub.kpi.gradedQ ?? 0 }} / 共 {{ hub.kpi.totalQ ?? 0 }} 题</div>
        </div>
        <div class="paper-card lc-kpi clickable" @click="goDrill">
          <div class="lc-kpi-label">错题池在池 <span class="lc-go-mini">去复现 →</span></div>
          <div class="lc-kpi-val lc-kpi-warn">{{ hub.kpi.inPool ?? 0 }}<small>题</small></div>
          <div class="lc-kpi-sub">待巩固复现 {{ hub.drill.pending ?? 0 }} 题</div>
        </div>
      </div>

      <div class="lc-columns">
        <!-- 左栏 -->
        <div class="lc-col">
          <!-- 错题池与复现四态 -->
          <section class="paper-card lc-card">
            <div class="lc-card-head">
              <div>
                <h3 class="lc-card-title">错题池与复现四态</h3>
                <p class="lc-card-sub">状态严格按「未复现 / 对 / 错 / 跳过」统计，范围：{{ currentScopeLabel }}</p>
              </div>
              <NButton type="primary" size="small" @click="goDrill">开始错题复现 →</NButton>
            </div>
            <div class="lc-drill-grid">
              <div v-for="s in drillSegments" :key="s.key" class="lc-drill-cell">
                <div class="lc-drill-num" :style="{ color: s.color === 'var(--ink-muted)' ? 'var(--ink-secondary)' : s.color }">{{ s.val }}</div>
                <div class="lc-drill-label">{{ s.label }}</div>
              </div>
            </div>
            <div class="lc-seg-bar">
              <div v-for="s in drillSegments" :key="s.key" :style="{ width: s.width, background: s.color }" />
            </div>
            <div class="lc-drill-foot">
              <span>待处理（未复现 + 复现错 + 跳过）共 <b>{{ hub.drill.pending ?? 0 }}</b> 题</span>
              <NButton size="tiny" text type="primary" @click="goDrill">去逐题清算</NButton>
            </div>
          </section>

          <!-- 研习卷与首刷进度 -->
          <section class="paper-card lc-card">
            <div class="lc-card-head">
              <div>
                <h3 class="lc-card-title">研习卷与首刷进度</h3>
                <p class="lc-card-sub">展示归属「{{ hubSpaceLabel }}」的研习视图（共 {{ hub.views.totalViews ?? 0 }} 个）</p>
              </div>
              <NButton size="small" secondary @click="goViews">全部研习视图 →</NButton>
            </div>
            <div v-if="hub.views.items?.length" class="lc-view-list">
              <div v-for="v in hub.views.items" :key="v.id" class="lc-view-row" @click="goView(v.id)">
                <div class="lc-vr-main">
                  <div class="lc-vr-title">{{ v.name }}</div>
                  <div class="lc-vr-bar">
                    <NProgress type="line" :percentage="Math.min(100, Number(v.progressRate || 0))" :height="6" :show-indicator="false" status="success" />
                    <span class="lc-vr-cnt">已判 {{ v.gradedCount }}/{{ v.totalCount }}</span>
                  </div>
                </div>
                <div class="lc-vr-score">
                  <NTag v-if="v.hasScore" size="small" round :bordered="false" :type="Number(v.scoreRate) >= 60 ? 'success' : 'warning'">首刷 {{ v.earned }}/{{ v.fullScore }}</NTag>
                  <NTag v-else size="small" round :bordered="false" type="default">未判分</NTag>
                </div>
              </div>
            </div>
            <AppEmpty v-else description="当前范围下还没有可展示的研习卷视图" style="padding:26px 0" />
          </section>

          <!-- 近 14 天节奏 + 全局资产 -->
          <section class="paper-card lc-card">
            <div class="lc-card-head">
              <div>
                <h3 class="lc-card-title">近 14 天判题节奏</h3>
                <p class="lc-card-sub">当前范围「{{ currentScopeLabel }}」每日判题次数，悬停看判对数</p>
              </div>
            </div>
            <div class="lc-rhythm">
              <div v-for="(r, i) in hub.rhythm" :key="i" class="lc-r-col" :title="`${r.date}：判题 ${r.count} 次，判对 ${r.ok} 次`">
                <span class="lc-r-num" v-if="r.count > 0">{{ r.count }}</span>
                <div class="lc-r-track"><div class="lc-r-bar" :style="{ height: Math.max(6, Math.round(r.count * 100 / (r.maxCount || 1))) + '%', opacity: r.count ? 1 : 0.15 }" /></div>
                <span class="lc-r-date">{{ r.date.slice(3) }}日</span>
              </div>
            </div>
            <div class="lc-global-assets">
              <div class="lc-ga-head">全局个人资产 <span>跨科目共享，不随上方科目切换</span></div>
              <div class="lc-ga-row">
                <button type="button" class="lc-ga-item" @click="router.push('/favorites')">
                  <AppIcon name="Bookmark" :size="16" />
                  <span>我的收藏</span><b>{{ hub.globalAssets.favCount ?? 0 }}</b><small>进入收藏模块 →</small>
                </button>
                <button type="button" class="lc-ga-item" @click="router.push('/notes')">
                  <AppIcon name="NotebookPen" :size="16" />
                  <span>我的笔记</span><b>{{ hub.globalAssets.noteCount ?? 0 }}</b><small>进入笔记模块 →</small>
                </button>
              </div>
            </div>
          </section>
        </div>

        <!-- 右栏 -->
        <div class="lc-col">
          <!-- 最近判题足迹 -->
          <section class="paper-card lc-card">
            <div class="lc-card-head">
              <div>
                <h3 class="lc-card-title">最近判题足迹</h3>
                <p class="lc-card-sub">当前范围「{{ currentScopeLabel }}」· 点题目直接复盘</p>
              </div>
              <NButton size="small" quaternary @click="router.push({ path: '/judge-log', query: { scope } })">判分记录 →</NButton>
            </div>
            <div v-if="hub.recentJudge?.length" class="lc-recent-list">
              <div v-for="(r, idx) in hub.recentJudge" :key="r.questionId + '-' + idx" class="lc-recent-row" @click="openQ(Number(r.questionId))">
                <NTag size="small" round :bordered="false" :type="r.isOk ? 'success' : 'error'" class="lc-ok-tag">{{ r.isOk ? '对' : '错' }}</NTag>
                <div class="lc-rq-body">
                  <div class="lc-rq-top"><b>{{ r.qid }}</b><span class="lc-rq-book">{{ bookName(r.bookName) }}</span></div>
                  <div class="lc-rq-time">{{ String(r.judgedAt || '').replace('T', ' ').slice(5, 16) }}</div>
                </div>
                <span class="lc-rq-score">{{ r.score }}/{{ r.maxScore }}</span>
              </div>
            </div>
            <AppEmpty v-else description="当前范围内暂无判题记录，去研习卷刷题后这里会出现足迹" style="padding:30px 0" />
          </section>

          <!-- 薄弱章节 Top -->
          <section class="paper-card lc-card">
            <div class="lc-card-head">
              <div>
                <h3 class="lc-card-title">薄弱章节 Top</h3>
                <p class="lc-card-sub">按累计判错次数排序（当前范围）</p>
              </div>
              <NButton size="small" quaternary type="primary" @click="goStats">失分归因 →</NButton>
            </div>
            <div v-if="hub.weakChapters?.length" class="lc-weak-list">
              <div v-for="(w, i) in hub.weakChapters.slice(0, 6)" :key="i" class="lc-weak-item">
                <div class="lc-weak-top">
                  <span class="lc-weak-name"><i>{{ i + 1 }}</i>{{ cleanPlain(w.chapter) }}</span>
                  <span class="lc-weak-num">错 {{ w.wrongCnt }} / 判 {{ w.gradedCnt }}（{{ w.errorRate }}%）</span>
                </div>
                <NProgress type="line" :percentage="Math.min(100, Number(w.errorRate || 0))" :height="5" :show-indicator="false" status="error" />
              </div>
            </div>
            <AppEmpty v-else description="当前范围还没有错题记录，继续保持" style="padding:24px 0" />
          </section>
        </div>
      </div>
    </NSpin>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" />
  </div>
</template>

<style scoped>
.lc-wrap { max-width: 1480px; }
.lc-title-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.lc-scope-pill { font-size: 13px; font-weight: 600; color: var(--brand); background: var(--brand-soft); border: 1px solid var(--brand-border); padding: 4px 12px; border-radius: 999px; }
.lc-head-right { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }

.lc-today { display: flex; align-items: center; justify-content: space-between; gap: 28px; padding: 16px 22px; margin-bottom: 16px; border-color: var(--brand-border); flex-wrap: wrap; }
.lc-today-title { font-size: 14px; font-weight: 700; color: var(--ink-primary); margin-bottom: 6px; }
.lc-today-scope { font-weight: 500; font-size: 12px; color: var(--ink-muted); margin-left: 6px; }
.lc-today-nums { font-size: 13px; color: var(--ink-secondary); }
.lc-today-nums b { font-size: 17px; color: var(--brand); margin: 0 2px; }
.lc-sep { margin: 0 10px; color: var(--ink-muted); }
.lc-today-ok { margin-left: 14px; color: var(--st-right-text); font-size: 12px; }
.lc-today-bars { flex: 1; min-width: 280px; max-width: 520px; display: flex; flex-direction: column; gap: 8px; }
.lc-bar-row { display: flex; align-items: center; gap: 12px; font-size: 12px; color: var(--ink-secondary); }
.lc-bar-row > span { width: 56px; flex-shrink: 0; }
.lc-bar-row > b { width: 48px; text-align: right; font-size: 12px; color: var(--ink-primary); }
.lc-today-nogoal { display: flex; align-items: center; gap: 8px; font-size: 12.5px; color: var(--ink-muted); }

.lc-kpis { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 14px; margin-bottom: 16px; }
.lc-kpi { padding: 16px 20px; }
.lc-kpi.clickable { cursor: pointer; transition: border-color .15s, transform .15s; }
.lc-kpi.clickable:hover { border-color: var(--brand-border); transform: translateY(-1px); }
.lc-kpi-label { font-size: 12.5px; color: var(--ink-muted); display: flex; justify-content: space-between; align-items: center; }
.lc-go-mini { font-size: 11px; color: var(--brand); }
.lc-kpi-val { font-size: 28px; font-weight: 700; color: var(--ink-primary); margin: 6px 0 4px; font-variant-numeric: tabular-nums; }
.lc-kpi-val small { font-size: 14px; font-weight: 500; color: var(--ink-muted); margin-left: 4px; }
.lc-kpi-val.lc-kpi-warn { color: var(--accent); }
.lc-kpi-sub { font-size: 12px; color: var(--ink-secondary); }

.lc-columns { display: grid; grid-template-columns: minmax(0, 1.35fr) minmax(0, 1fr); gap: 18px; align-items: start; }
.lc-col { display: flex; flex-direction: column; gap: 18px; min-width: 0; }
.lc-card { padding: 18px 22px 18px; }
.lc-card-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; margin-bottom: 14px; flex-wrap: wrap; }
.lc-card-title { margin: 0; font-size: 15px; font-weight: 700; color: var(--ink-primary); }
.lc-card-sub { margin: 4px 0 0; font-size: 12px; color: var(--ink-muted); }

.lc-drill-grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 10px; }
.lc-drill-cell { background: var(--paper-bg-soft); border-radius: 10px; padding: 12px 8px; text-align: center; }
.lc-drill-num { font-size: 24px; font-weight: 700; font-variant-numeric: tabular-nums; }
.lc-drill-label { font-size: 12px; color: var(--ink-secondary); margin-top: 3px; }
.lc-seg-bar { display: flex; height: 8px; border-radius: 6px; overflow: hidden; margin-top: 14px; background: var(--paper-bg-soft); }
.lc-drill-foot { display: flex; justify-content: space-between; align-items: center; margin-top: 10px; font-size: 12px; color: var(--ink-secondary); }

.lc-view-list { display: flex; flex-direction: column; gap: 8px; }
.lc-view-row { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 10px 12px; border-radius: 10px; background: var(--paper-bg-soft); cursor: pointer; transition: background .15s; }
.lc-view-row:hover { background: var(--brand-soft); }
.lc-vr-main { flex: 1; min-width: 0; }
.lc-vr-title { font-size: 13.5px; font-weight: 600; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; margin-bottom: 6px; }
.lc-vr-bar { display: flex; align-items: center; gap: 10px; }
.lc-vr-cnt { font-size: 11.5px; color: var(--ink-muted); white-space: nowrap; flex-shrink: 0; }
.lc-vr-score { flex-shrink: 0; }

.lc-rhythm { display: flex; align-items: flex-end; gap: 6px; height: 110px; padding: 4px 2px 0; }
.lc-r-col { flex: 1; display: flex; flex-direction: column; align-items: center; height: 100%; min-width: 0; cursor: default; }
.lc-r-num { font-size: 10px; color: var(--ink-muted); line-height: 14px; }
.lc-r-track { flex: 1; width: 100%; display: flex; align-items: flex-end; justify-content: center; }
.lc-r-bar { width: 70%; max-width: 22px; border-radius: 4px 4px 0 0; background: var(--brand); transition: height .3s; }
.lc-r-date { font-size: 10px; color: var(--ink-muted); margin-top: 4px; white-space: nowrap; }

.lc-global-assets { margin-top: 14px; padding-top: 14px; border-top: 1px dashed var(--border-soft); }
.lc-ga-head { font-size: 12.5px; font-weight: 600; color: var(--ink-secondary); margin-bottom: 8px; display: flex; justify-content: space-between; flex-wrap: wrap; gap: 6px; }
.lc-ga-head span { font-size: 11.5px; font-weight: 400; color: var(--ink-muted); }
.lc-ga-row { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
.lc-ga-item { display: flex; align-items: center; gap: 8px; padding: 11px 14px; border-radius: 10px; border: 1px solid var(--border-soft); background: var(--paper-bg-soft); cursor: pointer; color: var(--brand); font-family: inherit; text-align: left; transition: border-color .15s, background .15s; }
.lc-ga-item:hover { border-color: var(--brand-border); background: var(--brand-soft); }
.lc-ga-item span { font-size: 13px; color: var(--ink-primary); font-weight: 600; }
.lc-ga-item b { font-size: 17px; color: var(--brand); }
.lc-ga-item small { margin-left: auto; font-size: 11px; color: var(--ink-muted); }

.lc-recent-list { display: flex; flex-direction: column; gap: 6px; }
.lc-recent-row { display: flex; align-items: center; gap: 10px; padding: 9px 10px; border-radius: 9px; background: var(--paper-bg-soft); cursor: pointer; transition: background .15s; }
.lc-recent-row:hover { background: var(--brand-soft); }
.lc-ok-tag { flex-shrink: 0; }
.lc-rq-body { flex: 1; min-width: 0; }
.lc-rq-top { display: flex; align-items: center; gap: 8px; font-size: 12.5px; color: var(--ink-primary); }
.lc-rq-book { font-size: 11px; color: var(--ink-muted); }
.lc-rq-time { font-size: 11px; color: var(--ink-muted); margin-top: 2px; }
.lc-rq-score { font-size: 12px; font-weight: 600; color: var(--ink-secondary); flex-shrink: 0; }

.lc-weak-list { display: flex; flex-direction: column; gap: 12px; }
.lc-weak-top { display: flex; justify-content: space-between; align-items: center; gap: 10px; margin-bottom: 4px; font-size: 12px; }
.lc-weak-name { color: var(--ink-primary); font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }
.lc-weak-name i { font-style: normal; display: inline-block; width: 18px; height: 18px; line-height: 18px; text-align: center; border-radius: 5px; background: var(--brand-soft); color: var(--brand); font-size: 11px; margin-right: 6px; }
.lc-weak-num { color: var(--ink-muted); font-size: 11.5px; flex-shrink: 0; }

@media (max-width: 1180px) {
  .lc-kpis { grid-template-columns: repeat(2, 1fr); }
  .lc-columns { grid-template-columns: 1fr; }
}
@media (max-width: 640px) {
  .lc-drill-grid, .lc-ga-row, .lc-kpis { grid-template-columns: 1fr; }
}
</style>
