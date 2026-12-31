<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { NButton, NTag, NSpin, NProgress, useMessage } from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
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
/** 今日整体完成度：时长与题量目标各占一半，未设目标时以另一项为准 */
const overallPct = computed(() => {
  const vals = [hourPct.value, qsPct.value].filter(v => v !== null) as number[]
  if (!vals.length) return null
  const avg = vals.reduce((s, v) => s + v, 0) / vals.length
  return Math.max(0, Math.min(100, Math.round(avg)))
})
const ringStyle = computed(() => {
  const p = overallPct.value ?? 0
  return { background: `conic-gradient(var(--brand) ${p * 3.6}deg, color-mix(in srgb, var(--ink-muted) 16%, transparent) 0deg)` }
})

const kpiCards = computed(() => {
  const k = hub.value.kpi || {}
  return [
    { key: 'hours', icon: 'Clock', label: '累计学习时长', val: k.studyHours ?? 0, unit: 'h', sub: `${k.timedQ ?? 0} 道题有计时记录`, tone: 'brand' },
    { key: 'judge', icon: 'CheckCircle2', label: '已判题次', val: k.judgedCnt ?? 0, unit: '次', sub: `判对率 ${k.okRate ?? 0}%`, tone: 'ok' },
    { key: 'cover', icon: 'Target', label: '本范围覆盖度', val: k.coverageRate ?? 0, unit: '%', sub: `已判 ${k.gradedQ ?? 0} / 共 ${k.totalQ ?? 0} 题`, tone: 'brand' },
    { key: 'pool', icon: 'AlertTriangle', label: '错题池在池', val: k.inPool ?? 0, unit: '题', sub: `待巩固复现 ${hub.value.drill?.pending ?? 0} 题`, tone: 'warn', go: goDrill },
  ]
})

const drillSegments = computed(() => {
  const d = hub.value.drill || {}
  const total = Math.max(1, Number(d.unseen || 0) + Number(d.ok || 0) + Number(d.wrong || 0) + Number(d.skip || 0))
  return [
    { key: 'unseen', label: '未复现', val: Number(d.unseen || 0), color: 'var(--ink-muted)' },
    { key: 'ok', label: '复现对', val: Number(d.ok || 0), color: 'var(--st-right-text)' },
    { key: 'wrong', label: '复现错', val: Number(d.wrong || 0), color: 'var(--st-wrong-text)' },
    { key: 'skip', label: '跳过', val: Number(d.skip || 0), color: 'var(--st-part-text)' },
  ].map(s => ({ ...s, width: (s.val * 100 / total) + '%' }))
})

const rhythmMax = computed(() => {
  const list: any[] = hub.value.rhythm || []
  return Math.max(1, ...list.map(r => Number(r.count || 0)))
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
        <h1 class="page-title">学习中心</h1>
        <div class="page-subtitle">范围「{{ currentScopeLabel }}」的学习进度、错题复现任务与近期足迹；全局收藏与笔记在下方独立直达</div>
      </div>
      <div class="lc-head-right">
        <SegmentedSlider :model-value="scope" :items="scopeOptions" @update:model-value="onScopeChange" />
        <NButton size="small" secondary type="primary" @click="goStats">
          <template #icon><AppIcon name="TrendingUp" :size="14" /></template>学习数据
        </NButton>
      </div>
    </div>

    <NSpin :show="loading">
      <!-- 今日进度横幅 -->
      <section class="paper-card lc-today ks-rise ks-sheen">
        <div class="lc-ring" :style="ringStyle">
          <div class="lc-ring-inner">
            <b class="ks-num">{{ overallPct === null ? '—' : overallPct + '%' }}</b>
            <span>今日完成</span>
          </div>
        </div>
        <div class="lc-today-info">
          <div class="lc-today-title">
            今日进度
            <span class="ui-chip">{{ currentScopeLabel }}</span>
            <span v-if="hub.today.judgedCnt" class="ui-chip is-ok">今日判对率 {{ hub.today.okRate }}%</span>
          </div>
          <div class="lc-today-nums">
            已学 <b class="ks-num">{{ hub.today.hours ?? 0 }}h</b>
            <template v-if="hub.today.goalHours"><span class="lc-dim">/ 目标 {{ hub.today.goalHours }}h</span></template>
            <span class="lc-sep" />
            已判 <b class="ks-num">{{ hub.today.judgedCnt ?? 0 }}</b> 题
            <template v-if="hub.today.goalQs"><span class="lc-dim">/ 目标 {{ hub.today.goalQs }} 题</span></template>
          </div>
          <div v-if="hourPct !== null || qsPct !== null" class="lc-today-bars">
            <div v-if="hourPct !== null" class="lc-bar-row">
              <span class="lc-bar-lbl">时长目标</span>
              <NProgress type="line" :percentage="Math.min(100, hourPct)" :height="8" :border-radius="4" status="success" :show-indicator="false" style="flex:1" />
              <b class="ks-num">{{ hourPct }}%</b>
            </div>
            <div v-if="qsPct !== null" class="lc-bar-row">
              <span class="lc-bar-lbl">题量目标</span>
              <NProgress type="line" :percentage="Math.min(100, qsPct)" :height="8" :border-radius="4" status="warning" :show-indicator="false" style="flex:1" />
              <b class="ks-num">{{ qsPct }}%</b>
            </div>
          </div>
          <div v-else class="lc-today-nogoal">
            <span>尚未设置每日目标，设置后可看到时长与题量的完成进度</span>
            <NButton size="tiny" quaternary type="primary" @click="router.push('/profile')">去设置 →</NButton>
          </div>
        </div>
        <div class="lc-today-actions">
          <NButton type="primary" @click="goDrill">开始错题复现</NButton>
          <NButton secondary @click="goViews">研习视图</NButton>
        </div>
      </section>

      <!-- 核心指标 -->
      <div class="ui-kpi-grid lc-kpis ks-stagger">
        <component
          :is="c.go ? 'button' : 'div'"
          v-for="c in kpiCards"
          :key="c.key"
          class="paper-card lc-kpi ks-lift"
          :class="[{ clickable: !!c.go }, 'tone-' + c.tone]"
          :type="c.go ? 'button' : undefined"
          @click="c.go && c.go()"
        >
          <div class="lc-kpi-top">
            <span class="lc-kpi-icon"><AppIcon :name="c.icon" :size="16" /></span>
            <span class="lc-kpi-label">{{ c.label }}</span>
            <span v-if="c.go" class="lc-kpi-go"><AppIcon name="MoveRight" :size="14" /></span>
          </div>
          <div class="lc-kpi-val ks-num">{{ c.val }}<small>{{ c.unit }}</small></div>
          <div class="lc-kpi-sub">{{ c.sub }}</div>
        </component>
      </div>

      <div class="ui-split-2 lc-columns">
        <div class="ui-stack">
          <!-- 错题池四态 -->
          <section class="paper-card ui-card">
            <div class="ui-sec-head">
              <div>
                <h3 class="ui-sec-title"><i class="ui-sec-dot" />错题池与复现四态</h3>
                <p class="ui-sec-sub">按「未复现 / 复现对 / 复现错 / 跳过」严格统计 · 范围：{{ currentScopeLabel }}</p>
              </div>
              <div class="ui-sec-actions">
                <NButton size="small" secondary @click="goDrill">逐题清算</NButton>
              </div>
            </div>
            <div class="lc-drill-grid ks-stagger">
              <div v-for="s in drillSegments" :key="s.key" class="lc-drill-cell">
                <div class="lc-drill-num ks-num" :style="{ color: s.color }">{{ s.val }}</div>
                <div class="lc-drill-label">{{ s.label }}</div>
              </div>
            </div>
            <div class="lc-seg-bar">
              <div
                v-for="(s, i) in drillSegments"
                :key="s.key"
                :style="{ width: s.width, background: s.color, animationDelay: (i * 70) + 'ms' }"
                class="ks-bar-grow"
              />
            </div>
            <div class="lc-drill-foot">
              <span>待处理（未复现 + 复现错 + 跳过）共 <b class="ks-num">{{ hub.drill.pending ?? 0 }}</b> 题</span>
              <NButton size="tiny" text type="primary" @click="goDrill">开始复现 →</NButton>
            </div>
          </section>

          <!-- 研习卷 -->
          <section class="paper-card ui-card">
            <div class="ui-sec-head">
              <div>
                <h3 class="ui-sec-title"><i class="ui-sec-dot" />研习卷与首刷进度</h3>
                <p class="ui-sec-sub">归属「{{ hubSpaceLabel }}」的研习视图 · 共 {{ hub.views.totalViews ?? 0 }} 个</p>
              </div>
              <div class="ui-sec-actions">
                <NButton size="small" secondary @click="goViews">全部视图 →</NButton>
              </div>
            </div>
            <div v-if="hub.views.items?.length" class="lc-view-list ks-stagger">
              <div v-for="v in hub.views.items" :key="v.id" class="lc-view-row ks-lift" role="button" tabindex="0" @click="goView(v.id)" @keydown.enter.prevent="goView(v.id)">
                <div class="lc-vr-main">
                  <div class="lc-vr-title">{{ v.name }}</div>
                  <div class="lc-vr-bar">
                    <NProgress type="line" :percentage="Math.min(100, Number(v.progressRate || 0))" :height="6" :show-indicator="false" status="success" />
                    <span class="lc-vr-cnt">已判 {{ v.gradedCount }}/{{ v.totalCount }}</span>
                  </div>
                </div>
                <NTag v-if="v.hasScore" size="small" round :bordered="false" :type="Number(v.scoreRate) >= 60 ? 'success' : 'warning'">首刷 {{ v.earned }}/{{ v.fullScore }}</NTag>
                <NTag v-else size="small" round :bordered="false" type="default">未判分</NTag>
              </div>
            </div>
            <AppEmpty v-else description="当前范围下还没有可展示的研习卷视图" style="padding:24px 0" />
          </section>

          <!-- 近 14 天节奏 + 全局资产 -->
          <section class="paper-card ui-card">
            <div class="ui-sec-head">
              <div>
                <h3 class="ui-sec-title"><i class="ui-sec-dot" />近 14 天判题节奏</h3>
                <p class="ui-sec-sub">每日判题次数，悬停查看当日判对数</p>
              </div>
            </div>
            <div class="lc-rhythm">
              <div v-for="(r, i) in hub.rhythm" :key="i" class="lc-r-col" :title="`${r.date}：判题 ${r.count} 次，判对 ${r.ok} 次`">
                <span v-if="r.count > 0" class="lc-r-num ks-num">{{ r.count }}</span>
                <div class="lc-r-track">
                  <div
                    class="lc-r-bar"
                    :style="{ height: Math.max(6, Math.round(r.count * 100 / rhythmMax)) + '%', opacity: r.count ? 1 : 0.16, animationDelay: (i * 28) + 'ms' }"
                  />
                </div>
                <span class="lc-r-date">{{ r.date.slice(3) }}</span>
              </div>
            </div>
            <div class="lc-global-assets">
              <div class="lc-ga-head">全局个人资产 <span>跨科目共享，不随上方范围切换</span></div>
              <div class="lc-ga-row">
                <button type="button" class="lc-ga-item ks-lift" @click="router.push('/favorites')">
                  <AppIcon name="Bookmark" :size="16" />
                  <span>我的收藏</span><b class="ks-num">{{ hub.globalAssets.favCount ?? 0 }}</b>
                </button>
                <button type="button" class="lc-ga-item ks-lift" @click="router.push('/notes')">
                  <AppIcon name="NotebookPen" :size="16" />
                  <span>我的笔记</span><b class="ks-num">{{ hub.globalAssets.noteCount ?? 0 }}</b>
                </button>
              </div>
            </div>
          </section>
        </div>

        <div class="ui-stack">
          <!-- 最近足迹 -->
          <section class="paper-card ui-card">
            <div class="ui-sec-head">
              <div>
                <h3 class="ui-sec-title"><i class="ui-sec-dot" />最近判题足迹</h3>
                <p class="ui-sec-sub">点题目直接复盘 · 范围：{{ currentScopeLabel }}</p>
              </div>
              <div class="ui-sec-actions">
                <NButton size="small" quaternary @click="router.push({ path: '/judge-log', query: { scope } })">全部记录 →</NButton>
              </div>
            </div>
            <div v-if="hub.recentJudge?.length" class="lc-recent-list ks-stagger">
              <div v-for="(r, idx) in hub.recentJudge" :key="r.questionId + '-' + idx" class="lc-recent-row ks-lift" role="button" tabindex="0" @click="openQ(Number(r.questionId))" @keydown.enter.prevent="openQ(Number(r.questionId))">
                <span class="lc-ok-dot" :class="r.isOk ? 'ok' : 'bad'" aria-hidden="true" />
                <div class="lc-rq-body">
                  <div class="lc-rq-top"><b>{{ r.qid }}</b><span class="lc-rq-book">{{ bookName(r.bookName) }}</span></div>
                  <div class="lc-rq-time">{{ String(r.judgedAt || '').replace('T', ' ').slice(5, 16) }}</div>
                </div>
                <span class="lc-rq-score ks-num">{{ r.score }}/{{ r.maxScore }}</span>
              </div>
            </div>
            <AppEmpty v-else description="当前范围内暂无判题记录，去研习卷刷题后这里会出现足迹" style="padding:26px 0" />
          </section>

          <!-- 薄弱章节 -->
          <section class="paper-card ui-card">
            <div class="ui-sec-head">
              <div>
                <h3 class="ui-sec-title"><i class="ui-sec-dot" />薄弱章节 Top</h3>
                <p class="ui-sec-sub">按累计判错次数排序</p>
              </div>
              <div class="ui-sec-actions">
                <NButton size="small" quaternary type="primary" @click="goStats">失分归因 →</NButton>
              </div>
            </div>
            <div v-if="hub.weakChapters?.length" class="lc-weak-list ks-stagger">
              <div v-for="(w, i) in hub.weakChapters.slice(0, 6)" :key="i" class="lc-weak-item">
                <div class="lc-weak-top">
                  <span class="lc-weak-name"><i>{{ i + 1 }}</i>{{ cleanPlain(w.chapter) }}</span>
                  <span class="lc-weak-num">错 {{ w.wrongCnt }} / 判 {{ w.gradedCnt }}（{{ w.errorRate }}%）</span>
                </div>
                <div class="lc-weak-track">
                  <i :style="{ width: Math.min(100, Number(w.errorRate || 0)) + '%', animationDelay: (i * 60) + 'ms' }" />
                </div>
              </div>
            </div>
            <AppEmpty v-else description="当前范围还没有错题记录，继续保持" style="padding:22px 0" />
          </section>
        </div>
      </div>
    </NSpin>

    <QuestionDetailDrawer v-model:show="showDetail" :question-id="detailId" />
  </div>
</template>

<style scoped>
.lc-wrap { max-width: 1480px; }
.lc-head-right { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }

/* 今日进度 */
.lc-today { display: flex; align-items: center; gap: 22px; padding: 18px 22px; margin-bottom: 16px; border-color: var(--brand-border); flex-wrap: wrap; }
.lc-ring { width: 96px; height: 96px; border-radius: 50%; flex: none; display: grid; place-items: center; box-shadow: var(--elev-1); animation: ks-pop 460ms var(--ease-spring) both; }
.lc-ring-inner { width: 76px; height: 76px; border-radius: 50%; background: var(--paper-card); display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 1px; }
.lc-ring-inner b { font-size: 19px; color: var(--ink-primary); line-height: 1; }
.lc-ring-inner span { font-size: 10.5px; color: var(--ink-muted); }
.lc-today-info { flex: 1; min-width: 280px; display: flex; flex-direction: column; gap: 8px; }
.lc-today-title { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 14.5px; font-weight: 700; color: var(--ink-primary); }
.ui-chip.is-ok { background: var(--st-right-bg); color: var(--st-right-text); border-color: var(--st-right-border); }
.lc-today-nums { font-size: 13px; color: var(--ink-secondary); display: flex; align-items: baseline; gap: 6px; flex-wrap: wrap; }
.lc-today-nums b { font-size: 18px; color: var(--brand); }
.lc-dim { color: var(--ink-muted); font-size: 12.5px; }
.lc-sep { width: 1px; height: 14px; background: var(--border-soft); margin: 0 8px; align-self: center; }
.lc-today-bars { display: flex; flex-direction: column; gap: 7px; max-width: 520px; }
.lc-bar-row { display: flex; align-items: center; gap: 12px; font-size: 12px; color: var(--ink-secondary); }
.lc-bar-lbl { width: 56px; flex: none; }
.lc-bar-row > b { width: 46px; text-align: right; color: var(--ink-primary); }
.lc-today-nogoal { display: flex; align-items: center; gap: 8px; font-size: 12.5px; color: var(--ink-muted); flex-wrap: wrap; }
.lc-today-actions { display: flex; gap: 8px; flex-wrap: wrap; }

/* KPI */
.lc-kpis { margin-bottom: 16px; }
.lc-kpi { padding: 15px 18px; text-align: left; border: 1px solid var(--border-soft); background: var(--paper-card); font-family: inherit; }
.lc-kpi.clickable { cursor: pointer; }
.lc-kpi-top { display: flex; align-items: center; gap: 8px; }
.lc-kpi-icon { width: 26px; height: 26px; border-radius: 8px; display: inline-flex; align-items: center; justify-content: center; background: var(--brand-soft); color: var(--brand); flex: none; }
.lc-kpi.tone-ok .lc-kpi-icon { background: var(--st-right-bg); color: var(--st-right-text); }
.lc-kpi.tone-warn .lc-kpi-icon { background: var(--accent-soft); color: var(--accent); }
.lc-kpi-label { font-size: 12.5px; color: var(--ink-secondary); }
.lc-kpi-go { margin-left: auto; color: var(--ink-muted); opacity: .6; }
.lc-kpi-val { font-size: 27px; font-weight: 700; color: var(--ink-primary); margin: 8px 0 3px; }
.lc-kpi-val small { font-size: 13px; font-weight: 500; color: var(--ink-muted); margin-left: 4px; }
.lc-kpi.tone-warn .lc-kpi-val { color: var(--accent); }
.lc-kpi-sub { font-size: 12px; color: var(--ink-secondary); }

/* 错题四态 */
.lc-drill-grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 10px; }
.lc-drill-cell { background: color-mix(in srgb, var(--ink-primary) 4%, transparent); border-radius: var(--radius-sm); padding: 12px 8px; text-align: center; transition: background var(--dur-base) ease, transform var(--dur-base) var(--ease-out); }
.lc-drill-cell:hover { background: var(--brand-soft); transform: translateY(-2px); }
.lc-drill-num { font-size: 23px; font-weight: 700; }
.lc-drill-label { font-size: 12px; color: var(--ink-secondary); margin-top: 3px; }
.lc-seg-bar { display: flex; height: 8px; border-radius: 4px; overflow: hidden; margin-top: 14px; background: color-mix(in srgb, var(--ink-muted) 14%, transparent); }
.lc-seg-bar > div { transform-origin: left; }
.lc-drill-foot { display: flex; justify-content: space-between; align-items: center; margin-top: 10px; font-size: 12px; color: var(--ink-secondary); gap: 10px; flex-wrap: wrap; }

/* 研习视图 */
.lc-view-list { display: flex; flex-direction: column; gap: 8px; }
.lc-view-row { display: flex; align-items: center; justify-content: space-between; gap: 14px; padding: 10px 12px; border-radius: var(--radius-sm); background: color-mix(in srgb, var(--ink-primary) 3.5%, transparent); cursor: pointer; }
.lc-view-row:hover { background: var(--brand-soft); }
.lc-vr-main { flex: 1; min-width: 0; }
.lc-vr-title { font-size: 13.5px; font-weight: 600; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; margin-bottom: 6px; }
.lc-vr-bar { display: flex; align-items: center; gap: 10px; }
.lc-vr-cnt { font-size: 11.5px; color: var(--ink-muted); white-space: nowrap; flex: none; }

/* 节奏条 */
.lc-rhythm { display: flex; align-items: flex-end; gap: 5px; height: 108px; padding-top: 4px; }
.lc-r-col { flex: 1; display: flex; flex-direction: column; align-items: center; height: 100%; min-width: 0; }
.lc-r-num { font-size: 10px; color: var(--ink-muted); line-height: 14px; }
.lc-r-track { flex: 1; width: 100%; display: flex; align-items: flex-end; justify-content: center; }
.lc-r-bar { width: 68%; max-width: 22px; border-radius: 4px 4px 0 0; background: var(--grad-brand); transform-origin: bottom; animation: ks-grow-y 560ms var(--ease-out) both; transition: height .3s var(--ease-out); }
.lc-r-date { font-size: 10px; color: var(--ink-muted); margin-top: 4px; white-space: nowrap; }

/* 全局资产 */
.lc-global-assets { margin-top: 14px; padding-top: 14px; border-top: 1px dashed var(--border-soft); }
.lc-ga-head { font-size: 12.5px; font-weight: 600; color: var(--ink-secondary); margin-bottom: 8px; display: flex; justify-content: space-between; flex-wrap: wrap; gap: 6px; }
.lc-ga-head span { font-size: 11.5px; font-weight: 400; color: var(--ink-muted); }
.lc-ga-row { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
.lc-ga-item { display: flex; align-items: center; gap: 8px; padding: 11px 14px; border-radius: var(--radius-sm); border: 1px solid var(--border-soft); background: color-mix(in srgb, var(--ink-primary) 3%, transparent); cursor: pointer; color: var(--brand); font-family: inherit; text-align: left; }
.lc-ga-item span { font-size: 13px; color: var(--ink-primary); font-weight: 600; }
.lc-ga-item b { font-size: 17px; color: var(--brand); margin-left: auto; }

/* 最近足迹 */
.lc-recent-list { display: flex; flex-direction: column; gap: 6px; }
.lc-recent-row { display: flex; align-items: center; gap: 10px; padding: 9px 10px; border-radius: var(--radius-xs); background: color-mix(in srgb, var(--ink-primary) 3%, transparent); cursor: pointer; }
.lc-recent-row:hover { background: var(--brand-soft); }
.lc-ok-dot { width: 8px; height: 8px; border-radius: 50%; flex: none; }
.lc-ok-dot.ok { background: var(--st-right-text); box-shadow: 0 0 0 3px var(--st-right-bg); }
.lc-ok-dot.bad { background: var(--st-wrong-text); box-shadow: 0 0 0 3px var(--st-wrong-bg); }
.lc-rq-body { flex: 1; min-width: 0; }
.lc-rq-top { display: flex; align-items: center; gap: 8px; font-size: 12.5px; color: var(--ink-primary); }
.lc-rq-book { font-size: 11px; color: var(--ink-muted); }
.lc-rq-time { font-size: 11px; color: var(--ink-muted); margin-top: 2px; }
.lc-rq-score { font-size: 12px; font-weight: 600; color: var(--ink-secondary); flex: none; }

/* 薄弱章节 */
.lc-weak-list { display: flex; flex-direction: column; gap: 12px; }
.lc-weak-top { display: flex; justify-content: space-between; align-items: center; gap: 10px; margin-bottom: 5px; font-size: 12px; }
.lc-weak-name { color: var(--ink-primary); font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }
.lc-weak-name i { font-style: normal; display: inline-block; width: 18px; height: 18px; line-height: 18px; text-align: center; border-radius: 5px; background: var(--brand-soft); color: var(--brand); font-size: 11px; margin-right: 6px; }
.lc-weak-num { color: var(--ink-muted); font-size: 11.5px; flex: none; }
.lc-weak-track { height: 5px; border-radius: 3px; background: color-mix(in srgb, var(--ink-muted) 14%, transparent); overflow: hidden; }
.lc-weak-track i { display: block; height: 100%; border-radius: 3px; background: var(--st-wrong-text); transform-origin: left; animation: ks-grow-x 560ms var(--ease-out) both; }

@media (max-width: 640px) {
  .lc-drill-grid, .lc-ga-row { grid-template-columns: repeat(2, 1fr); }
  .lc-ring { width: 78px; height: 78px; }
  .lc-ring-inner { width: 62px; height: 62px; }
}
</style>
