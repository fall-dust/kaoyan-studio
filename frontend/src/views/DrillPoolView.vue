<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NCard, NEmpty, NSpin, NTag } from 'naive-ui'
import DrillRoundPanel from '@/components/DrillRoundPanel.vue'
import { poolApi } from '@/api'
import { useSpaceEnv } from '@/utils/spaceEnv'
import { SUBJECT_CODE_OPTIONS, isUserSubject, normalizeSubjectCode } from '@/utils/subjectScope'

/**
 * 空间环境变量 scope 是「展示口径」，恒定生效，不再要求该科目必须存在于用户的私有科目表。
 * 否则用户把「我的科目」删空后，管理员预设的空间会既锁不住科目、又没有可选卡片，直接变成空页。
 */
function normSubject(raw: unknown): string {
  const s = normalizeSubjectCode(String(raw || ''))
  return s && s !== 'all' ? s : ''
}

const route = useRoute()
const router = useRouter()
const { env } = useSpaceEnv()

const spaceLockedSubject = computed(() => normSubject(env.value.scope))
// 空间预设的科目可能还没进入「我的科目」（例如用户把科目删空了），此时给出补建入口而不是空页
const spaceSubjectNotLocal = computed(() => !!spaceLockedSubject.value && !isUserSubject(spaceLockedSubject.value))
const urlSubject = computed(() => normSubject(route.query.scope))
const effectiveSubject = computed(() => spaceLockedSubject.value || urlSubject.value)

// 兼容旧链接 /drill?source=view&viewId=xxx 或 ?viewId=xxx：直接进入该研习卷的错题复现（VIEW 来源）
const legacyViewId = computed(() => {
  const v = Number(route.query.viewId || 0)
  const st = String(route.query.source || '').toLowerCase()
  return v > 0 && (st === 'view' || !st) ? v : 0
})

const summary = ref<any | null>(null)
const loadingSummary = ref(false)

async function loadSummary() {
  loadingSummary.value = true
  try { summary.value = await poolApi.summary() } catch { summary.value = null } finally { loadingSummary.value = false }
}

function subjectInPoolCount(code: string): number {
  const arr = summary.value?.bySubject || []
  const row = arr.find((x: any) => x.subjectCode === code)
  return row ? Number(row.inPool || 0) : 0
}
function subjectManualOutCount(code: string): number {
  const arr = summary.value?.bySubject || []
  const row = arr.find((x: any) => x.subjectCode === code)
  return row ? Number(row.manualOut || 0) : 0
}

function pickSubject(code: string) {
  const q: Record<string, any> = { ...route.query }
  delete q.source
  delete q.viewId
  delete q.tab
  q.scope = code
  router.push({ path: '/drill', query: q })
}
function resetToSubjectPicker() {
  const q: Record<string, any> = { ...route.query }
  delete q.scope
  delete q.source
  delete q.viewId
  delete q.tab
  router.push({ path: '/drill', query: q })
}
function goPoolManage() {
  const q: Record<string, any> = { ...route.query, tab: 'manage' }
  delete q.viewId
  delete q.source
  if (effectiveSubject.value) q.scope = effectiveSubject.value
  router.push({ path: '/drill', query: q })
}

watch(() => route.fullPath, (to, from) => { if (to !== from) loadSummary() })
onMounted(loadSummary)
</script>

<template>
  <div class="dpv-page">
    <!-- 科目门：通用空间未指定科目时先选科目，绝不跨科混刷 -->
    <template v-if="!effectiveSubject && !legacyViewId">
      <NCard class="dpv-pick-card">
        <div class="dpv-pick-head">
          <div>
            <h2 class="dpv-h2">错题复现 · 请选择本科目</h2>
            <p class="dpv-sub">复现队列按科目独立进行，不跨科混刷。进入后科目即锁定，避免错题串科。</p>
          </div>
          <NButton secondary size="small" @click="goPoolManage">错题池管理 →</NButton>
        </div>
        <NSpin :show="loadingSummary">
          <div class="dpv-cards">
            <button
              v-for="opt in SUBJECT_CODE_OPTIONS" :key="opt.value" type="button" class="dpv-subj-card"
              @click="pickSubject(opt.value)"
            >
              <div class="dpv-subj-top">
                <span class="dpv-subj-name">{{ opt.label }}</span>
                <NTag size="tiny" :bordered="true" :color="{ color: 'var(--brand-soft)', textColor: 'var(--brand)', borderColor: 'var(--brand-border)' }">{{ opt.value }}</NTag>
              </div>
              <div class="dpv-subj-num">{{ subjectInPoolCount(opt.value) }}</div>
              <div class="dpv-subj-lbl">当前在池错题</div>
              <div v-if="subjectManualOutCount(opt.value)" class="dpv-subj-out">另有 {{ subjectManualOutCount(opt.value) }} 题被手动移出</div>
            </button>
          </div>
        </NSpin>
      </NCard>
    </template>

    <template v-else>
      <div class="dpv-lock-bar">
        <div class="dpv-lock-left">
          <NTag type="primary" size="small" :bordered="true" :color="{ color: 'var(--brand-soft)', textColor: 'var(--brand)', borderColor: 'var(--brand-border)' }">
            复现科目：{{ legacyViewId ? '本研习卷错题' : SUBJECT_CODE_OPTIONS.find(o => o.value === effectiveSubject)?.label }}
          </NTag>
          <span class="dpv-sub">不跨科混刷 · 四态：未复现 / 对 / 错 / 跳过</span>
          <NTag v-if="spaceLockedSubject" size="tiny" :bordered="true" :color="{ color: 'var(--brand-soft)', textColor: 'var(--brand)', borderColor: 'var(--brand-border)' }">科目由当前空间锁定</NTag>
          <NButton v-if="spaceSubjectNotLocal" size="tiny" quaternary type="primary" @click="router.push('/subject-type-admin')">
            该科目未加入我的科目，去创建
          </NButton>
        </div>
        <div class="dpv-lock-actions">
          <NButton v-if="!spaceLockedSubject && effectiveSubject && !legacyViewId" size="tiny" quaternary @click="resetToSubjectPicker">返回选择科目</NButton>
          <NButton size="small" secondary @click="goPoolManage">错题池管理</NButton>
        </div>
      </div>

      <DrillRoundPanel
        v-if="legacyViewId"
        :key="'view-' + legacyViewId"
        :subject="effectiveSubject"
        source-type="VIEW"
        :source-id="legacyViewId"
        :show-source-bar="false"
      />
      <DrillRoundPanel
        v-else
        :key="'subj-' + effectiveSubject"
        :subject="effectiveSubject"
        source-type="POOL"
        :show-source-bar="true"
      />
    </template>
  </div>
</template>

<style scoped>
.dpv-page { display: flex; flex-direction: column; gap: 12px; max-width: 1380px; margin: 0 auto; width: 100%; }
.dpv-pick-card { border-radius: 12px; }
.dpv-pick-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
.dpv-h2 { margin: 0 0 6px; font-size: 20px; }
.dpv-sub { font-size: 12.5px; color: var(--ink-secondary); margin: 0; }
.dpv-cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(190px, 1fr)); gap: 14px; }
.dpv-subj-card {
  border: 1px solid var(--border-soft); background: var(--paper-bg-soft); border-radius: 12px; padding: 18px; cursor: pointer;
  text-align: left; transition: all .18s; display: flex; flex-direction: column; gap: 4px;
}
.dpv-subj-card:hover { border-color: var(--brand); transform: translateY(-2px); box-shadow: var(--shadow-paper); }
.dpv-subj-top { display: flex; justify-content: space-between; align-items: center; width: 100%; }
.dpv-subj-name { font-size: 17px; font-weight: 700; color: var(--brand); }
.dpv-subj-num { font-size: 32px; font-weight: 800; margin-top: 8px; color: var(--ink-primary); line-height: 1.1; }
.dpv-subj-lbl { font-size: 12px; color: var(--ink-secondary); }
.dpv-subj-out { font-size: 12px; color: var(--st-part-text); margin-top: 4px; }
.dpv-lock-bar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; padding: 8px 12px; border-radius: 10px; background: var(--paper-card); border: 1px solid var(--border-soft); }
.dpv-lock-left, .dpv-lock-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
</style>
