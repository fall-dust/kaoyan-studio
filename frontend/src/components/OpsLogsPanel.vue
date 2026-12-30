<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { NTabs, NTabPane, NInput, NButton, NSpace, NTag, NSelect, NSpin, NAlert, useMessage } from 'naive-ui'
import { opsApi } from '@/api'
import { useAuthStore } from '@/stores/auth'

const props = defineProps<{ initialTab?: 'logs' | 'audit' }>()
const message = useMessage()
const auth = useAuthStore()

const canOpsLogs = computed(() => auth.hasPerm('ops:system') || auth.hasPerm('system:admin'))
const canAudit = computed(() => auth.hasPerm('audit:read') || auth.hasPerm('system:admin'))

const activeTab = ref<'logs' | 'audit'>(
  props.initialTab === 'logs' && canOpsLogs.value ? 'logs'
    : props.initialTab === 'audit' && canAudit.value ? 'audit'
      : canOpsLogs.value ? 'logs' : 'audit'
)

// 运行日志（仅 ops:system / system:admin 可见并加载）
const logType = ref<'out' | 'err'>('out')
const logLines = ref(300)
const logsLoading = ref(false)
const logsInfo = ref<any>(null)
const logsText = ref('')
const logPreRef = ref<HTMLElement | null>(null)
let initialLogScrolled = false

function scrollLogsToBottomOnce() {
  if (initialLogScrolled) return
  nextTick(() => {
    requestAnimationFrame(() => {
      requestAnimationFrame(() => {
        const el = logPreRef.value
        if (el && el.clientHeight > 0) {
          el.scrollTop = el.scrollHeight
          initialLogScrolled = true
        }
      })
    })
  })
}

async function loadLogs() {
  if (!canOpsLogs.value) return
  logsLoading.value = true
  try {
    const r: any = await opsApi.opsLogs(logType.value, logLines.value)
    logsInfo.value = r
    logsText.value = Array.isArray(r?.lines) ? r.lines.join('\n') : String(r?.content || r?.text || r?.message || '')
    if (!r?.exists) message.warning('日志文件尚未生成：' + (r?.file || ''))
    scrollLogsToBottomOnce()
  } finally { logsLoading.value = false }
}

// 审计日志（仅 audit:read / system:admin 可见并加载）
const auditLoading = ref(false)
const auditRows = ref<any[]>([])
const auditTotal = ref(0)
const auditPage = ref(1)
const auditAction = ref('')
const auditKeyword = ref('')

async function loadAudit() {
  if (!canAudit.value) return
  auditLoading.value = true
  try {
    const r: any = await opsApi.audit({
      current: auditPage.value,
      size: 20,
      action: auditAction.value.trim() || undefined,
      keyword: auditKeyword.value.trim() || undefined,
    })
    auditRows.value = r?.records || []
    auditTotal.value = Number(r?.total || 0)
  } finally { auditLoading.value = false }
}
function resetAudit() {
  auditAction.value = ''
  auditKeyword.value = ''
  auditPage.value = 1
  loadAudit()
}
function fmtTime(v: any) { return v ? String(v).replace('T', ' ').slice(0, 19) : '—' }

onMounted(() => {
  if (activeTab.value === 'logs') loadLogs()
  else loadAudit()
})
watch(activeTab, (v) => {
  if (v === 'logs' && canOpsLogs.value) {
    if (!logsInfo.value && !logsLoading.value) loadLogs()
    else if (!initialLogScrolled) scrollLogsToBottomOnce()
  } else if (v === 'audit' && canAudit.value) {
    if (!auditRows.value.length && !auditLoading.value) loadAudit()
  }
})
</script>

<template>
  <NAlert v-if="!canOpsLogs && !canAudit" type="warning" :bordered="false">当前账号没有日志或审计查看权限。</NAlert>
  <NTabs v-else v-model:value="activeTab" type="line">
    <NTabPane v-if="canOpsLogs" key="logs" name="logs" tab="运行日志（后端实时日志文件）">
      <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:10px; flex-wrap:wrap; gap:8px">
        <NSpace size="small" align="center">
          <span class="muted-sm">日志通道：</span>
          <NSelect v-model:value="logType" size="small" style="width:180px" :options="[{label:'标准输出（out）',value:'out'},{label:'标准错误（err）',value:'err'}]" />
          <NSelect v-model:value="logLines" size="small" style="width:140px" :options="[100,300,500,1000].map(n => ({ label: `最近 ${n} 行`, value: n }))" />
          <NButton size="small" type="primary" secondary :loading="logsLoading" @click="loadLogs">刷新日志</NButton>
        </NSpace>
        <span class="muted-sm" v-if="logsInfo">文件：{{ logsInfo.file }} · 显示 {{ logsInfo.count ?? '—' }} 行</span>
      </div>
      <NSpin :show="logsLoading">
        <pre ref="logPreRef" class="log-pre">{{ logsText || '（日志内容为空）' }}</pre>
      </NSpin>
    </NTabPane>

    <NTabPane v-if="canAudit" key="audit" name="audit" tab="安全审计（支持类型与关键词筛选）">
      <div style="display:flex; gap:10px; margin-bottom:12px; flex-wrap:wrap; align-items:center">
        <NInput v-model:value="auditAction" size="small" placeholder="操作类型，如 login / role / grade / delete" style="width:260px" clearable @keyup.enter="auditPage = 1; loadAudit()" />
        <NInput v-model:value="auditKeyword" size="small" placeholder="详情或对象关键词" style="width:240px" clearable @keyup.enter="auditPage = 1; loadAudit()" />
        <NButton size="small" type="primary" :loading="auditLoading" @click="auditPage = 1; loadAudit()">查询筛选</NButton>
        <NButton size="small" quaternary @click="resetAudit">重置</NButton>
        <span class="muted-sm">共 {{ auditTotal }} 条记录</span>
      </div>
      <div style="max-height:52vh; overflow-y:auto">
        <div v-for="a in auditRows" :key="a.id" style="padding:8px 0; border-bottom:1px solid var(--border-soft); font-size:12.5px">
          <div style="display:flex; justify-content:space-between; flex-wrap:wrap; gap:6px">
            <span><NTag size="tiny" :bordered="false" type="info">{{ a.action }}</NTag> <strong style="margin-left:6px">{{ a.username || a.uid }}</strong> <span class="muted-sm">目标 {{ a.target_type || '' }} #{{ a.target_id || '' }}</span></span>
            <span class="muted-sm">{{ fmtTime(a.created_at || a.createdAt) }} · IP {{ a.ip || '—' }}</span>
          </div>
          <div class="muted-sm" style="margin-top:4px; word-break:break-all">{{ String(a.detail || a.detail_json || '').slice(0, 220) }}</div>
        </div>
        <div v-if="!auditRows.length" class="muted-sm" style="padding:20px; text-align:center">没有符合条件的审计记录</div>
      </div>
      <div style="display:flex; justify-content:flex-end; align-items:center; gap:10px; margin-top:10px">
        <NButton size="tiny" secondary :disabled="auditPage <= 1" @click="auditPage--; loadAudit()">上一页</NButton>
        <span class="muted-sm">第 {{ auditPage }} 页</span>
        <NButton size="tiny" secondary :disabled="auditPage * 20 >= auditTotal" @click="auditPage++; loadAudit()">下一页</NButton>
      </div>
    </NTabPane>
  </NTabs>
</template>

<style scoped>
.log-pre {
  max-height: 56vh;
  overflow: auto;
  background: var(--paper-bg-soft);
  color: var(--ink-primary);
  border: 1px solid var(--border-soft);
  padding: 14px 16px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-all;
  margin: 0;
  font-family: Consolas, "Courier New", monospace;
}
</style>
