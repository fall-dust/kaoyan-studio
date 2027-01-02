<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { NButton, NInput, NSpin, useMessage, useDialog } from 'naive-ui'
import { RefreshCw, ShieldCheck, Trash2, DatabaseBackup, Check, X } from '@lucide/vue'
import { kbApi, kbV2Api } from '@/api'
import { useAuthStore } from '@/stores/auth'
import AppEmpty from '@/components/AppEmpty.vue'
import KbHeader from './KbHeader.vue'
import { docStatus, fmtChars, fmtNum, fmtTime, normalizeDoc } from './format'

/**
 * 公共知识治理（仅内容管理员）：收录全站可见的知识文档、重建分块、下架。
 * 权限口径与后端一致：读 kb:read，写 content:write；只读账号照常浏览但看不到写操作。
 */
const router = useRouter()
const message = useMessage()
const dialog = useDialog()
const auth = useAuthStore()

const perms = computed(() => auth.user?.permissions || [])
const canWrite = computed(() => perms.value.includes('content:write') || perms.value.includes('system:admin'))
const canSync = computed(() => perms.value.includes('kb:sync') || perms.value.includes('system:admin'))
const docs = ref<any[]>([])
const total = ref(0)
const loading = ref(false)
const keyword = ref('')
const stats = ref<any>({})
// 切片 20：AI 索引/解析健康状态 + 公开申请审核
const v2Status = ref<any>(null)
const statusLoading = ref(false)
const reindexing = ref(false)
const requests = ref<any[]>([])
const requestsLoading = ref(false)

async function loadStatus() {
  statusLoading.value = true
  try { v2Status.value = await kbV2Api.status() } catch { /* 状态卡失败不影响治理清单 */ }
  finally { statusLoading.value = false }
}

async function loadRequests() {
  if (!canWrite.value) { requests.value = []; return }
  requestsLoading.value = true
  try { requests.value = (await kbApi.publishRequests('PENDING'))?.items || [] }
  catch { requests.value = [] } finally { requestsLoading.value = false }
}

async function reindexAll() {
  reindexing.value = true
  try {
    const r = await kbV2Api.reindex(true)
    message.success(`已排队全量重建：知识文档 ${r?.queued ?? 0} 篇，业务自动索引 ${r?.businessQueued ?? 0} 项；后台 Worker 处理中（向量模型 ${r?.embeddingModel || '—'}）`)
    await loadStatus()
  } catch (e: any) {
    message.error(e?.message || '全量重建失败')
  } finally { reindexing.value = false }
}

async function review(r: any, approve: boolean) {
  try {
    await kbApi.reviewPublish(Number(r.id), approve)
    message.success(approve ? `已通过《${r.docTitle || r.docId}》，将重建为全站公共知识` : `已驳回《${r.docTitle || r.docId}》`)
    await Promise.all([loadRequests(), loadStatus()])
  } catch (e: any) {
    message.error(e?.message || '审核失败')
  }
}

async function load() {
  loading.value = true
  try {
    const [res, ov] = await Promise.all([
      kbApi.docs({ scope: 'system', keyword: keyword.value, page: 1, size: 50 }),
      kbApi.overview(),
    ])
    docs.value = res?.items || []
    total.value = res?.total || 0
    stats.value = ov || {}
    await Promise.all([loadStatus(), loadRequests()])
  } catch (e: any) {
    message.error(e?.message || '公共知识加载失败')
  } finally {
    loading.value = false
  }
}

async function reparse(d: any) {
  try {
    const r = normalizeDoc(await kbApi.reparse(d.id))
    if (r?.status === 'PARSING') message.success(`《${r?.title || d.title}》已重新提交后台解析（读取原文件，扫描版走 OCR）`)
    else message.success(`《${r?.title || d.title}》已重新解析 ${r?.chunkCount ?? 0} 个分块`)
    await load()
  } catch (e: any) {
    message.error(e?.message || '重新解析失败')
  }
}

function takeDown(d: any) {
  if (!canWrite.value) {
    message.warning('下架公共知识需要内容管理员权限（content:write）')
    return
  }
  dialog.warning({
    title: '下架公共知识',
    content: `确定下架《${d.title}》？下架后全站用户与 AI 都不再检索到该文档的片段。`,
    positiveText: '下架',
    negativeText: '取消',
    onPositiveClick: async () => {
      try {
        await kbApi.deleteDoc(d.id)
        message.success('已下架')
        await load()
      } catch (e: any) {
        message.error(e?.message || '下架失败')
      }
    },
  })
}

onMounted(load)
</script>

<template>
  <KbHeader
    title="公共知识治理"
    description="全站可见的知识资产都在这里。下架只影响公共检索与 AI 引用，不会动到任何人私有的文档。"
  >
    <template #actions>
      <NInput
        v-model:value="keyword" size="small" placeholder="搜索标题或正文" clearable
        style="width: 190px" @keyup.enter="load"
      />
      <NButton v-if="canSync" size="small" secondary :loading="reindexing" @click="reindexAll">
        <template #icon><DatabaseBackup :size="14" /></template>全量重建索引
      </NButton>
      <NButton size="small" secondary :loading="loading" @click="load">
        <template #icon><RefreshCw :size="14" /></template>刷新
      </NButton>
      <NButton size="small" type="primary" @click="router.push('/kb/docs')">上传 / 新建</NButton>
    </template>

    <section class="summary ks-rise">
      <div class="sum-item">
        <span class="kbx-label">公共文档</span>
        <b class="kbx-num kbx-serif">{{ fmtNum(stats.publicDocs ?? total) }}</b>
        <em>篇</em>
      </div>
      <div class="sum-item">
        <span class="kbx-label">公共分块</span>
        <b class="kbx-num kbx-serif">{{ fmtNum(stats.publicChunks) }}</b>
        <em>块</em>
      </div>
      <div class="sum-note">
        <ShieldCheck :size="14" />
        <span v-if="canWrite">你是内容管理员，可以下架或重建任意公共知识文档。</span>
        <span v-else>当前账号只读：可以浏览与重建，但下架需要内容管理员权限（content:write）。</span>
      </div>
    </section>

    <!-- AI 索引与解析健康状态（切片 20）：embedding / 向量网关 / OCR / 文档与队列计数 -->
    <section class="health ks-rise">
      <header class="health-head">
        <h2 class="kbx-panel-title"><DatabaseBackup :size="15" />AI 索引与解析状态</h2>
        <NButton text size="tiny" :loading="statusLoading" @click="loadStatus">刷新状态</NButton>
      </header>
      <NSpin :show="statusLoading">
        <div v-if="v2Status" class="health-grid">
          <div class="h-item"><span>向量模型</span><b>{{ v2Status.embeddingModel || '—' }}</b></div>
          <div class="h-item">
            <span>向量网关</span>
            <b>{{ v2Status.vectorGateway || '—' }}<em :class="v2Status.vectorAvailable ? 'ok' : 'bad'">{{ v2Status.vectorAvailable ? '可用' : '不可用' }}</em></b>
          </div>
          <div class="h-item">
            <span>扫描件 OCR</span>
            <b><em :class="v2Status.ocrEnabled ? 'ok' : 'bad'">{{ v2Status.ocrEnabled ? '已启用' : '未启用' }}</em></b>
          </div>
          <div class="h-item"><span>激活索引</span><b>{{ fmtNum(v2Status.docsActive) }}<em>篇</em></b></div>
          <div class="h-item"><span>就绪</span><b>{{ fmtNum(v2Status.docsReady) }}<em>篇</em></b></div>
          <div class="h-item"><span>解析中</span><b>{{ fmtNum(v2Status.docsParsing) }}<em>篇</em></b></div>
          <div class="h-item"><span>解析失败</span><b :class="{ bad: Number(v2Status.docsFailed) > 0 }">{{ fmtNum(v2Status.docsFailed) }}<em>篇</em></b></div>
          <div class="h-item"><span>索引任务</span><b>{{ fmtNum(v2Status.jobsPending) }}<em>待处理</em> · {{ fmtNum(v2Status.jobsDegraded) }}<em>降级</em></b></div>
        </div>
        <p v-else class="health-empty">暂无状态数据（需要 kb:read 权限与后端 /api/kb/v2/status 接口）</p>
      </NSpin>
    </section>

    <!-- 公开申请审核：普通用户提交，内容管理员通过/驳回 -->
    <section v-if="canWrite && (requests.length || requestsLoading)" class="kbx-panel reqs">
      <header class="kbx-panel-head">
        <h2 class="kbx-panel-title"><ShieldCheck :size="15" />公开申请审核</h2>
        <span class="kbx-panel-sub">共 {{ requests.length }} 条待审核</span>
      </header>
      <div class="rows">
        <article v-for="r in requests" :key="r.id" class="req-row">
          <div class="req-main">
            <strong>{{ r.docTitle || `文档 #${r.docId}` }}</strong>
            <em>申请人 {{ r.requestedBy || '—' }} · {{ fmtTime(r.createdAt) }}<template v-if="r.note"> · 说明：{{ r.note }}</template></em>
          </div>
          <NButton size="tiny" type="primary" secondary @click="review(r, true)">
            <template #icon><Check :size="12" /></template>通过
          </NButton>
          <NButton size="tiny" secondary @click="review(r, false)">
            <template #icon><X :size="12" /></template>驳回
          </NButton>
        </article>
      </div>
    </section>

    <NSpin :show="loading">
      <section v-if="docs.length" class="kbx-panel list">
        <header class="kbx-panel-head">
          <h2 class="kbx-panel-title"><ShieldCheck :size="15" />公共知识清单</h2>
          <span class="kbx-panel-sub">按更新时间排序 · 共 {{ fmtNum(total) }} 篇</span>
        </header>
        <div class="rows">
          <article v-for="(d, i) in docs" :key="d.id" class="row">
            <span class="row-no kbx-serif">{{ String(i + 1).padStart(2, '0') }}</span>
            <button class="row-main" @click="router.push(`/kb/docs/${d.id}`)">
              <strong>{{ d.title }}</strong>
              <em>{{ d.folderPath || '根目录' }} · {{ fmtChars(d.charCount) }}</em>
            </button>
            <span class="row-chunks kbx-num">{{ d.chunkCount }}<em>块</em></span>
            <span class="row-state">
              <i class="kbx-dot" :class="docStatus(d.status).tone" />{{ docStatus(d.status).text }}
            </span>
            <span class="row-time">{{ fmtTime(d.updatedAt) }}</span>
            <span class="row-ops">
              <button class="op" @click="reparse(d)">重建分块</button>
              <button v-if="canWrite" class="op danger" @click="takeDown(d)">
                <Trash2 :size="12" />下架
              </button>
            </span>
          </article>
        </div>
      </section>
      <div v-else class="empty-wrap">
        <AppEmpty
          description="还没有公共知识文档"
          hint="在「文档库」上传或新建时打开「作为公共知识发布」，即可把资料收录进全站知识层"
        />
      </div>
    </NSpin>
  </KbHeader>
</template>

<style scoped>
.summary {
  display: flex; align-items: center; gap: 26px; flex-wrap: wrap;
  padding: 14px 18px; background: var(--paper-card); border: 1px solid var(--border-soft);
  border-radius: var(--radius-md); box-shadow: var(--elev-1);
}
.sum-item { display: flex; align-items: baseline; gap: 5px; }
.sum-item b { font-size: 22px; font-weight: 600; color: var(--ink-primary); }
.sum-item em { font-style: normal; font-size: 10.5px; color: var(--ink-muted); }
.sum-note {
  display: flex; align-items: center; gap: 7px; margin-left: auto;
  font-size: 11.5px; color: var(--ink-muted); line-height: 1.7;
}
.sum-note svg { flex: none; color: var(--nav-accent); opacity: .8; }

.list { overflow: hidden; }
.health {
  margin-top: 12px; padding: 12px 16px 14px; background: var(--paper-card);
  border: 1px solid var(--border-soft); border-radius: var(--radius-md); box-shadow: var(--elev-1);
}
.health-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 8px; }
.health-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(150px, 1fr)); gap: 8px 14px; }
.h-item { display: flex; flex-direction: column; gap: 2px; padding: 7px 10px; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: var(--radius-xs); min-width: 0; }
.h-item span { font-size: 10.5px; color: var(--ink-muted); }
.h-item b { font-size: 13px; font-weight: 600; color: var(--ink-primary); display: flex; align-items: baseline; gap: 4px; flex-wrap: wrap; word-break: break-all; }
.h-item b em { font-style: normal; font-size: 10.5px; font-weight: 500; color: var(--ink-muted); }
.h-item b em.ok { color: var(--brand); }
.h-item b em.bad, .h-item b.bad { color: var(--st-wrong-text); }
.health-empty { margin: 4px 0 0; font-size: 11.5px; color: var(--ink-muted); }
.reqs { margin-top: 12px; }
.req-row { display: flex; align-items: center; gap: 10px; padding: 10px 16px; border-bottom: 1px solid var(--border-soft); }
.req-row:last-child { border-bottom: 0; }
.req-main { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 3px; }
.req-main strong { font-size: 13px; font-weight: 500; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.req-main em { font-style: normal; font-size: 11px; color: var(--ink-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rows { display: flex; flex-direction: column; }
.row {
  display: grid; grid-template-columns: 34px minmax(0, 1fr) 66px 92px 88px auto;
  align-items: center; gap: 12px; padding: 12px 16px; border-bottom: 1px solid var(--border-soft);
  transition: background var(--dur-fast) var(--ease-out);
}
.row:last-child { border-bottom: 0; }
.row:hover { background: var(--paper-card-hover); }
.row-no { font-size: 12px; color: var(--ink-muted); opacity: .7; }
.row-main {
  border: 0; background: transparent; text-align: left; cursor: pointer; min-width: 0;
  display: flex; flex-direction: column; gap: 3px; padding: 0;
}
.row-main strong { font-size: 13px; font-weight: 500; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.row-main em { font-style: normal; font-size: 11px; color: var(--ink-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.row-chunks { font-size: 13px; color: var(--ink-secondary); }
.row-chunks em { font-style: normal; font-size: 10px; color: var(--ink-muted); margin-left: 2px; }
.row-state { display: inline-flex; align-items: center; gap: 6px; font-size: 11.5px; color: var(--ink-secondary); }
.row-time { font-size: 11px; color: var(--ink-muted); text-align: right; }
.row-ops { display: inline-flex; gap: 4px; justify-content: flex-end; opacity: .35; transition: opacity var(--dur-fast) var(--ease-out); }
.row:hover .row-ops { opacity: 1; }
.op {
  display: inline-flex; align-items: center; gap: 4px; border: 1px solid var(--border-soft); background: transparent;
  cursor: pointer; font-size: 11px; color: var(--ink-secondary); padding: 3px 8px; border-radius: var(--radius-xs);
  transition: all var(--dur-fast) var(--ease-out);
}
.op:hover { color: var(--brand); border-color: var(--brand-border); background: var(--brand-soft); }
.op.danger:hover { color: var(--st-wrong-text); border-color: var(--st-wrong-border); background: var(--st-wrong-bg); }
.empty-wrap {
  padding: 44px 16px; background: var(--paper-card); border: 1px solid var(--border-soft);
  border-radius: var(--radius-md); box-shadow: var(--elev-1);
}

@media (max-width: 900px) {
  .row { grid-template-columns: 28px minmax(0, 1fr) auto; gap: 8px; }
  .row-chunks, .row-state, .row-time { display: none; }
}
</style>
