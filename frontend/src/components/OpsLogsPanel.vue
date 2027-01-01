<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { NTabs, NTabPane, NInput, NButton, NSpace, NTag, NSelect, NSpin, NAlert, NSwitch, useMessage } from 'naive-ui'
import AppEmpty from '@/components/AppEmpty.vue'
import { auditActionLabel, auditActionTagType, auditTargetLabel } from '@/constants/auditActions'
import { opsApi } from '@/api'
import { useAuthStore } from '@/stores/auth'

const props = defineProps<{ initialTab?: 'logs' | 'audit' }>()
const message = useMessage()
const auth = useAuthStore()

const canOpsLogs = computed(() => auth.hasPerm('ops:system') || auth.hasPerm('system:admin'))
const canAudit = computed(() => auth.hasPerm('audit:read') || auth.hasPerm('system:admin'))

const activeTab = ref<'logs' | 'audit' | 'workers'>(
  props.initialTab === 'logs' && canOpsLogs.value ? 'logs'
    : props.initialTab === 'audit' && canAudit.value ? 'audit'
      : canOpsLogs.value ? 'logs' : 'audit'
)

// ==================== 运行日志（仅 ops:system / system:admin） ====================
const logType = ref<'app' | 'out' | 'err'>('app')
const logLines = ref(300)
const logFilter = ref('')
const wrapLines = ref(false)
const autoRefresh = ref(false)
const stickToBottom = ref(true)
const logsLoading = ref(false)
const logsInfo = ref<any>(null)
const logsText = ref('')
const logFiles = ref<any[]>([])
const logFile = ref('')
const logPreRef = ref<HTMLElement | null>(null)
let refreshTimer: ReturnType<typeof setInterval> | null = null

const logFileOptions = computed(() => [
  { label: '自动跟随最新文件', value: '' },
  ...logFiles.value.map((x: any) => ({
    label: `${x.name}（${fmtSize(Number(x.sizeBytes || 0))}${x.active ? ' · 当前写入' : ''}）`,
    value: String(x.name),
  })),
])

const rawLogList = computed(() => {
  if (!logsText.value) return []
  return logsText.value.split('\n')
})
const renderedLogList = computed(() => {
  const kw = logFilter.value.trim().toLowerCase()
  if (!kw) return rawLogList.value
  return rawLogList.value.filter(l => l.toLowerCase().includes(kw))
})
const logMetaText = computed(() => {
  const r = logsInfo.value
  if (!r) return ''
  const parts = [`文件：${r.file}`]
  if (r.sizeBytes != null) parts.push(`大小 ${fmtSize(r.sizeBytes)}`)
  if (r.modifiedAt) parts.push(`更新于 ${r.modifiedAt}`)
  const archived = Array.isArray(r.files) ? r.files.length - 1 : 0
  if (archived > 0) parts.push(`另有 ${archived} 个滚动归档`)
  return parts.join(' · ')
})
const logCountText = computed(() => {
  const total = logsInfo.value?.count ?? rawLogList.value.length
  const kw = logFilter.value.trim()
  return kw ? `匹配 ${renderedLogList.value.length} / ${total} 行` : `显示 ${total} 行`
})

function logLineClass(line: string) {
  if (/\bERROR\b/.test(line)) return 'log-error'
  if (/\bWARN\b/.test(line)) return 'log-warn'
  return ''
}
function fmtSize(bytes: number) {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}
function scrollLogsToBottom() {
  nextTick(() => {
    requestAnimationFrame(() => {
      const el = logPreRef.value
      if (el && el.clientHeight > 0) el.scrollTop = el.scrollHeight
    })
  })
}
function onLogScroll() {
  const el = logPreRef.value
  if (!el) return
  stickToBottom.value = el.scrollHeight - el.scrollTop - el.clientHeight < 60
}
async function fetchLogs(manual: boolean) {
  if (!canOpsLogs.value) return
  if (manual) { logsLoading.value = true; stickToBottom.value = true }
  try {
    const r: any = await opsApi.opsLogs(logType.value, logLines.value, logFile.value || undefined)
    logsInfo.value = r
    logFiles.value = Array.isArray(r?.files) ? r.files : []
    logsText.value = Array.isArray(r?.lines) ? r.lines.join('\n') : String(r?.content || r?.text || '')
    // 所选文件已被轮转/清理掉时回退到自动跟随，避免面板停在失效文件上
    if (logFile.value && r?.file && r.file !== logFile.value) {
      logFile.value = ''
      if (manual) message.info('所选日志文件已不在目录中，已切回自动跟随最新文件')
    }
    if (!r?.exists && manual) message.warning('日志文件尚未生成：' + (r?.file || ''))
    if (stickToBottom.value) scrollLogsToBottom()
  } catch (e: any) {
    if (manual) message.error('读取日志失败：' + (e?.message || e))
  } finally {
    if (manual) logsLoading.value = false
  }
}

// ==================== 后台 Worker 状态（仅 ops:system / system:admin） ====================
const workersLoading = ref(false)
const workersData = ref<any>(null)
const workersError = ref('')
const workersAutoRefresh = ref(false)
let workersTimer: ReturnType<typeof setInterval> | null = null
const workerList = computed<any[]>(() => Array.isArray(workersData.value?.workers) ? workersData.value.workers : [])
const workersSummary = computed(() => {
  const s = workersData.value?.summary || {}
  return {
    total: Number(s.total || 0),
    online: Number(s.online || 0),
    stale: Number(s.stale || 0),
    disabled: Number(s.disabled || 0),
  }
})
const workersStaleAfterMs = computed(() => Number(workersData.value?.staleAfterMs || 60000))

async function fetchWorkers(manual: boolean) {
  if (!canOpsLogs.value) return
  if (manual) workersLoading.value = true
  try {
    workersData.value = await opsApi.opsWorkers()
    workersError.value = ''
  } catch (e: any) {
    workersError.value = String(e?.message || e || '未知错误')
    if (manual) message.error('读取 Worker 状态失败：' + workersError.value)
  } finally {
    if (manual) workersLoading.value = false
  }
}
function workerStatusType(s: string): 'success' | 'warning' | 'default' {
  if (s === 'ONLINE') return 'success'
  if (s === 'STALE') return 'warning'
  return 'default'
}
function workerStatusLabel(s: string) {
  if (s === 'ONLINE') return '在线'
  if (s === 'STALE') return '心跳过期'
  if (s === 'DISABLED') return '已停用'
  return s || '未知'
}
function workerOutcomeType(s: string): 'success' | 'warning' | 'error' | 'default' {
  if (s === 'SUCCESS') return 'success'
  if (s === 'PARTIAL') return 'warning'
  if (s === 'ERROR') return 'error'
  return 'default'
}
function workerOutcomeLabel(s: string) {
  const map: Record<string, string> = {
    SUCCESS: '本轮成功', PARTIAL: '本轮部分失败', ERROR: '本轮失败', DISABLED: '已停用', UNKNOWN: '暂无结果',
  }
  return map[s] || s || '暂无结果'
}
function fmtHeartbeatAge(ms: any) {
  const n = Number(ms)
  if (!Number.isFinite(n) || n < 0) return '—'
  if (n < 1000) return `${Math.round(n)} 毫秒`
  if (n < 60000) return `${(n / 1000).toFixed(1)} 秒`
  const m = Math.floor(n / 60000)
  const s = Math.round((n % 60000) / 1000)
  return `${m} 分 ${s} 秒`
}
const WORKER_METRIC_LABELS: Record<string, string> = {
  reclaimed: '回收运行',
  batchSize: '批量上限',
  drained: '排空事件',
  claimed: '认领任务',
  activated: '激活版本',
  degraded: '降级',
  failed: '失败',
}
function workerMetricEntries(w: any) {
  const m = w?.metrics && typeof w.metrics === 'object' ? w.metrics : {}
  return Object.entries(m)
    .filter(([, v]) => v !== null && v !== undefined && v !== '')
    .map(([key, value]) => ({ key, label: WORKER_METRIC_LABELS[key] || key, value: String(value) }))
}

// ==================== 审计日志（仅 audit:read / system:admin） ====================
const auditLoading = ref(false)
const auditRows = ref<any[]>([])
const auditTotal = ref(0)
const auditPage = ref(1)
const auditSize = ref(20)
const auditAction = ref<string | null>(null)
const auditKeyword = ref('')
const auditActionOptions = ref<{ label: string, value: string }[]>([])
const expandedAudit = ref<Record<number, boolean>>({})

const auditTotalPages = computed(() => Math.max(1, Math.ceil(auditTotal.value / auditSize.value)))

async function loadAuditOptions() {
  if (!canAudit.value) return
  try {
    const list = await opsApi.auditActions()
    auditActionOptions.value = (Array.isArray(list) ? list : []).map((it: any) => {
      const a = String(it?.action ?? '')
      const c = it?.cnt ?? ''
      const label = auditActionLabel(a)
      // 选项同时带上中文名与原始动作码：既能按中文搜，也能按 share-pack 这类码搜
      const shown = label === a ? a : `${label}（${a}）`
      return { label: c !== '' ? `${shown}（${c}）` : shown, value: a }
    }).filter(x => x.value)
  } catch { /* 下拉选项失败不阻塞审计主查询 */ }
}

async function loadAudit() {
  if (!canAudit.value) return
  auditLoading.value = true
  try {
    const r: any = await opsApi.audit({
      current: auditPage.value,
      size: auditSize.value,
      action: (auditAction.value || '').trim() || undefined,
      keyword: auditKeyword.value.trim() || undefined,
    })
    auditRows.value = r?.records || []
    auditTotal.value = Number(r?.total || 0)
  } finally { auditLoading.value = false }
}
function searchAudit() {
  auditPage.value = 1
  loadAudit()
}
function resetAudit() {
  auditAction.value = null
  auditKeyword.value = ''
  auditPage.value = 1
  loadAudit()
}
function fmtTime(v: any) { return v ? String(v).replace('T', ' ').slice(0, 19) : '—' }
/** 后端统一以 detailJson 下发审计明细，这里只认这一个字段，避免出现两套读取口径。 */
function auditDetailOf(a: any) { return a?.detailJson ?? null }
function hasAuditDetail(a: any) {
  const d = auditDetailOf(a)
  return d !== null && d !== ''
}
function shortValue(v: any) {
  const s = v !== null && typeof v === 'object' ? JSON.stringify(v) : String(v)
  return s.length > 120 ? `${s.slice(0, 120)}…` : s
}
function detailSummary(a: any) {
  const d = auditDetailOf(a)
  if (d == null || d === '') return '—'
  if (typeof d !== 'object') return String(d)
  const summary = (d as any).summary
  if (typeof summary === 'string' && summary) return summary
  const parts = Object.entries(d as Record<string, any>).map(([k, v]) => `${k}: ${shortValue(v)}`)
  return parts.length ? parts.join(' · ') : '—'
}
function prettyDetail(a: any) {
  const d = auditDetailOf(a)
  if (d == null) return ''
  return typeof d === 'string' ? d : JSON.stringify(d, null, 2)
}
function toggleAuditDetail(id: number) {
  expandedAudit.value[id] = !expandedAudit.value[id]
}

onMounted(() => {
  if (activeTab.value === 'logs') fetchLogs(true)
  else if (activeTab.value === 'workers') fetchWorkers(true)
  else { loadAudit(); loadAuditOptions() }
})
watch(activeTab, (v) => {
  if (v === 'logs' && canOpsLogs.value) {
    if (!logsInfo.value && !logsLoading.value) fetchLogs(true)
    else if (stickToBottom.value) scrollLogsToBottom()
  } else if (v === 'workers' && canOpsLogs.value) {
    if (!workersData.value && !workersLoading.value) fetchWorkers(true)
    else fetchWorkers(false)
  } else if (v === 'audit' && canAudit.value) {
    if (!auditRows.value.length && !auditLoading.value) loadAudit()
  }
})
// 切换通道后清空文件级选择，自动跟随该通道的最新文件
watch(logType, () => {
  logFile.value = ''
  logFiles.value = []
  fetchLogs(true)
})
watch(logLines, () => fetchLogs(true))
watch(auditSize, () => { auditPage.value = 1; loadAudit() })
watch(autoRefresh, (v) => {
  if (refreshTimer) { clearInterval(refreshTimer); refreshTimer = null }
  if (v) refreshTimer = setInterval(() => {
    if (activeTab.value === 'logs' && canOpsLogs.value) fetchLogs(false)
  }, 5000)
})
watch(workersAutoRefresh, (v) => {
  if (workersTimer) { clearInterval(workersTimer); workersTimer = null }
  if (v) workersTimer = setInterval(() => {
    if (activeTab.value === 'workers' && canOpsLogs.value) fetchWorkers(false)
  }, 5000)
})
onBeforeUnmount(() => {
  if (refreshTimer) clearInterval(refreshTimer)
  if (workersTimer) clearInterval(workersTimer)
})
</script>

<template>
  <NAlert v-if="!canOpsLogs && !canAudit" type="warning" :bordered="false">当前账号没有日志或审计查看权限。</NAlert>
  <NTabs v-else v-model:value="activeTab" type="line">
    <NTabPane v-if="canOpsLogs" key="logs" name="logs" tab="运行日志（后端实时日志文件）">
      <div class="ops-toolbar">
        <NSpace size="small" align="center" :wrap="true">
          <span class="muted-sm">日志通道：</span>
          <NSelect
            v-model:value="logType" size="small" style="width:280px"
            :consistent-menu-width="false"
            :options="[{label:'应用运行日志（主文件）',value:'app'},{label:'标准输出 out（兜底）',value:'out'},{label:'标准错误 err（兜底）',value:'err'}]"
          />
          <NSelect
            v-if="logFiles.length > 1"
            :value="logFile" size="small" style="width:320px"
            :consistent-menu-width="false"
            :options="logFileOptions"
            :title="'活动文件始终写入最新的同族文件；滚轮转出的历史文件可在此回看'"
            @update:value="(v: string) => { logFile = v; fetchLogs(true) }"
          />
          <NSelect v-model:value="logLines" size="small" style="width:130px" :options="[100,300,500,1000,2000].map(n => ({ label: `最近 ${n} 行`, value: n }))" />
          <NInput v-model:value="logFilter" size="small" clearable placeholder="过滤关键词，如 ERROR / 异常类名" style="width:210px" />
          <NButton size="small" type="primary" secondary :loading="logsLoading" @click="fetchLogs(true)">刷新日志</NButton>
          <label class="ops-switch-label"><NSwitch v-model:value="wrapLines" size="small" /> 自动换行</label>
          <label class="ops-switch-label"><NSwitch v-model:value="autoRefresh" size="small" /> 5 秒自动刷新</label>
        </NSpace>
        <div class="ops-log-meta muted-sm">
          <div v-if="logMetaText">{{ logMetaText }}</div>
          <div class="ops-log-meta-right">{{ logCountText }}<span v-if="!stickToBottom && renderedLogList.length"> · 已向上翻页（跟随暂停）</span></div>
        </div>
      </div>
      <NSpin :show="logsLoading">
        <pre
          v-if="renderedLogList.length"
          ref="logPreRef"
          class="log-pre"
          :class="{ 'log-pre-wrap': wrapLines }"
          @scroll.passive="onLogScroll"
        ><div v-for="(line, i) in renderedLogList" :key="i" class="log-line" :class="logLineClass(line)">{{ line || ' ' }}</div></pre>
        <AppEmpty v-else size="small" style="padding: 36px 0" :description="logFilter.trim() ? '没有匹配该关键词的日志行，换个关键词试试' : '当前日志文件为空（新启动后会由 Logback 直接写入，可稍后刷新）'" />
      </NSpin>
    </NTabPane>

    <NTabPane v-if="canOpsLogs" key="workers" name="workers" tab="后台 Worker 状态">
      <div class="ops-toolbar">
        <NSpace size="small" align="center" :wrap="true">
          <NButton size="small" type="primary" secondary :loading="workersLoading" @click="fetchWorkers(true)">刷新状态</NButton>
          <label class="ops-switch-label"><NSwitch v-model:value="workersAutoRefresh" size="small" /> 5 秒自动刷新</label>
          <span class="muted-sm">心跳超过 {{ Math.round(workersStaleAfterMs / 1000) }} 秒未更新视为心跳过期；过期与异常实例会置顶显示</span>
        </NSpace>
        <div class="ops-worker-summary">
          <NTag size="small" :bordered="false">实例总数 {{ workersSummary.total }}</NTag>
          <NTag size="small" :bordered="false" type="success">在线 {{ workersSummary.online }}</NTag>
          <NTag size="small" :bordered="false" :type="workersSummary.stale > 0 ? 'warning' : 'default'">心跳过期 {{ workersSummary.stale }}</NTag>
          <NTag size="small" :bordered="false">已停用 {{ workersSummary.disabled }}</NTag>
        </div>
      </div>
      <NAlert v-if="workersError" type="error" :bordered="false" style="margin-bottom:10px">
        读取 Worker 状态失败：{{ workersError }}。请检查后端日志或点击“刷新状态”重试，当前结果不作为“无 Worker”结论。
      </NAlert>
      <NSpin :show="workersLoading">
        <div v-if="workerList.length" class="ops-worker-list">
          <div v-for="w in workerList" :key="w.workerKey" class="ops-worker-card">
            <div class="ops-worker-head">
              <span class="ops-worker-title">
                <strong>{{ w.label || w.type || 'Worker' }}</strong>
                <NTag size="tiny" :bordered="false" :type="workerStatusType(w.status)">{{ workerStatusLabel(w.status) }}</NTag>
                <NTag size="tiny" :bordered="false" :type="workerOutcomeType(w.lastOutcome)">{{ workerOutcomeLabel(w.lastOutcome) }}</NTag>
              </span>
              <span class="muted-sm">节点 {{ w.nodeId || '—' }} · 实例 {{ w.instanceId || w.workerKey || '—' }}</span>
            </div>
            <div class="ops-worker-meta">
              <span>最近心跳：{{ fmtTime(w.lastTickAt) }}（{{ fmtHeartbeatAge(w.heartbeatAgeMs) }}前）</span>
              <span>最近成功：{{ fmtTime(w.lastSuccessAt) }}</span>
              <span>本轮耗时：{{ Number(w.durationMs || 0) }} ms</span>
              <span v-if="Number(w.consecutiveFailures || 0) > 0" class="ops-worker-fail-count">连续失败 {{ Number(w.consecutiveFailures) }} 轮</span>
            </div>
            <div v-if="workerMetricEntries(w).length" class="ops-worker-metrics">
              <NTag v-for="m in workerMetricEntries(w)" :key="m.key" size="small" :bordered="false">{{ m.label }}：{{ m.value }}</NTag>
            </div>
            <div v-if="w.lastError" class="ops-worker-error">最近错误：{{ w.lastError }}</div>
          </div>
        </div>
        <AppEmpty
          v-else-if="!workersError"
          size="small"
          style="padding: 36px 0"
          description="暂无 Worker 心跳记录。后台 Worker 会在首个调度周期（5–30 秒）内上报，稍后点击“刷新状态”查看"
        />
      </NSpin>
    </NTabPane>

    <NTabPane v-if="canAudit" key="audit" name="audit" tab="安全审计（支持类型与关键词筛选）">
      <div style="display:flex; gap:10px; margin-bottom:12px; flex-wrap:wrap; align-items:center">
        <NSelect
          v-model:value="auditAction" size="small" style="width:320px" clearable filterable
          :consistent-menu-width="false"
          :options="auditActionOptions"
          placeholder="全部操作类型（可下拉选择或用中文/动作码搜索）"
          @update:value="searchAudit"
        />
        <NInput v-model:value="auditKeyword" size="small" placeholder="搜索用户名、目标对象或详情内容" style="width:250px" clearable @keyup.enter="searchAudit" @clear="searchAudit" />
        <NButton size="small" type="primary" :loading="auditLoading" @click="searchAudit">查询筛选</NButton>
        <NButton size="small" quaternary @click="resetAudit">重置</NButton>
        <NButton size="small" secondary @click="loadAuditOptions(); loadAudit()">刷新</NButton>
        <span class="muted-sm">共 {{ auditTotal }} 条记录</span>
      </div>
      <div style="max-height:52vh; overflow-y:auto">
        <div v-for="a in auditRows" :key="a.id" style="padding:10px 0; border-bottom:1px solid var(--border-soft); font-size:12.5px">
          <div style="display:flex; justify-content:space-between; flex-wrap:wrap; gap:6px; align-items:center">
            <span style="display:inline-flex; align-items:center; gap:6px; flex-wrap:wrap">
              <NTag size="tiny" :bordered="false" :type="auditActionTagType(a.action)" :title="a.action">{{ auditActionLabel(a.action) }}</NTag>
              <strong>{{ a.username || a.uid }}</strong>
              <span class="muted-sm" v-if="a.targetType || a.targetId">目标 {{ auditTargetLabel(a.targetType) || '—' }}{{ a.targetId ? ' #' + a.targetId : '' }}</span>
            </span>
            <span class="muted-sm">{{ fmtTime(a.createdAt) }} · IP {{ a.ip || '—' }}</span>
          </div>
          <div class="audit-summary" style="margin-top:5px">
            <span>{{ detailSummary(a) }}</span>
            <NButton
              v-if="hasAuditDetail(a)"
              size="tiny" quaternary type="primary" style="margin-left:6px"
              @click="toggleAuditDetail(a.id)"
            >{{ expandedAudit[a.id] ? '收起 JSON' : '完整 JSON' }}</NButton>
          </div>
          <pre v-if="expandedAudit[a.id]" class="audit-json-pre">{{ prettyDetail(a) }}</pre>
        </div>
        <AppEmpty v-if="!auditRows.length" size="small" description="没有符合条件的审计记录" style="padding: 28px 0" />
      </div>
      <div style="display:flex; justify-content:flex-end; align-items:center; gap:10px; margin-top:12px; flex-wrap:wrap">
        <NSelect v-model:value="auditSize" size="small" style="width:110px" :options="[20,50,100].map(n => ({ label: `${n} 条/页`, value: n }))" />
        <NButton size="tiny" secondary :disabled="auditPage <= 1" @click="auditPage--; loadAudit()">上一页</NButton>
        <span class="muted-sm">第 {{ auditPage }} / {{ auditTotalPages }} 页</span>
        <NButton size="tiny" secondary :disabled="auditPage >= auditTotalPages" @click="auditPage++; loadAudit()">下一页</NButton>
      </div>
    </NTabPane>
  </NTabs>
</template>

<style scoped>
.ops-toolbar { display: flex; flex-direction: column; gap: 8px; margin-bottom: 10px; }
.ops-switch-label { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; color: var(--ink-secondary); cursor: pointer; user-select: none; }
.ops-log-meta { display: flex; justify-content: space-between; flex-wrap: wrap; gap: 6px 14px; }
.ops-log-meta-right { flex-shrink: 0; }
.log-pre {
  max-height: 56vh; overflow: auto; background: var(--paper-bg-soft); color: var(--ink-primary);
  border: 1px solid var(--border-soft); padding: 12px 14px; border-radius: 8px;
  font-size: 12px; line-height: 1.6; white-space: pre; word-break: normal; margin: 0;
  font-family: Consolas, "JetBrains Mono", monospace; tab-size: 2;
}
.log-pre-wrap { white-space: pre-wrap; overflow-wrap: anywhere; }
.log-line { min-height: 19px; }
.log-warn { color: #d48806; font-weight: 600; }
.log-error { color: #dc2626; font-weight: 600; }
:global(html[data-theme='dark']) .log-warn { color: #f0b44d; }
:global(html[data-theme='dark']) .log-error { color: #ff6b6b; }
.audit-summary { color: var(--ink-primary); line-height: 1.6; overflow-wrap: anywhere; display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.audit-json-pre {
  margin: 6px 0 0; padding: 8px 12px; border-radius: 6px; background: var(--paper-bg-soft);
  border: 1px solid var(--border-soft); font-size: 12px; max-height: 240px; overflow: auto;
  white-space: pre-wrap; word-break: break-word; font-family: Consolas, monospace;
}
.ops-worker-summary { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.ops-worker-list { display: flex; flex-direction: column; gap: 10px; }
.ops-worker-card {
  border: 1px solid var(--border-soft); background: var(--paper-bg-soft);
  border-radius: 8px; padding: 12px 14px; display: flex; flex-direction: column; gap: 8px;
}
.ops-worker-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 6px 12px; }
.ops-worker-title { display: inline-flex; align-items: center; flex-wrap: wrap; gap: 8px; font-size: 13.5px; }
.ops-worker-meta { display: flex; flex-wrap: wrap; gap: 6px 16px; color: var(--ink-secondary); font-size: 12px; line-height: 1.5; }
.ops-worker-fail-count { color: #d48806; font-weight: 600; }
.ops-worker-metrics { display: flex; flex-wrap: wrap; gap: 6px; }
.ops-worker-error {
  color: #dc2626; font-size: 12px; line-height: 1.5; overflow-wrap: anywhere;
  padding: 6px 10px; border-radius: 6px; border: 1px solid rgba(220, 38, 38, 0.25);
}
:global(html[data-theme='dark']) .ops-worker-fail-count { color: #f0b44d; }
:global(html[data-theme='dark']) .ops-worker-error { color: #ff6b6b; border-color: rgba(255, 107, 107, 0.35); }
</style>
