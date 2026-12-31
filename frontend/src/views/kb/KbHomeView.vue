<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { NButton, NSpin, useMessage } from 'naive-ui'
import {
  ArrowRight, ArrowUpRight, Boxes, Library, RefreshCw, ScanSearch, ShieldCheck, Sparkles, Upload,
} from '@lucide/vue'
import { kbApi } from '@/api'
import { useAuthStore } from '@/stores/auth'
import AppEmpty from '@/components/AppEmpty.vue'
import KbHeader from './KbHeader.vue'
import { fmtChars, fmtNum, fmtTime } from './format'

/** 知识总览：把「采集 → 分层 → 调用」三层管线摊开，一眼看清知识层的规模、出处与新鲜度 */
const router = useRouter()
const message = useMessage()
const auth = useAuthStore()
const canGovern = computed(() => (auth.user?.permissions || []).includes('content:write'))

const loading = ref(true)
const overview = ref<any>({})
const recent = ref<any[]>([])

const sources = computed(() => ({
  QUESTION: Number(overview.value?.sources?.QUESTION || 0),
  NOTE: Number(overview.value?.sources?.NOTE || 0),
  STATS: Number(overview.value?.sources?.STATS || 0),
}))
const bizTotal = computed(() => sources.value.QUESTION + sources.value.NOTE + sources.value.STATS)
const myDocs = computed(() => Number(overview.value?.myDocs || 0))
const publicDocs = computed(() => Number(overview.value?.publicDocs || 0))
const myChunks = computed(() => Number(overview.value?.myChunks || 0))
const failedDocs = computed(() => Number(overview.value?.failedDocs || 0))
const bizChunks = computed(() => Number(overview.value?.bizChunks || 0))
const maxDocs = computed(() => Number(overview.value?.maxDocs || 2000))
const quotaPct = computed(() => Math.min(100, Math.round((myDocs.value / Math.max(1, maxDocs.value)) * 100)))
const avgChunks = computed(() => {
  const ready = Math.max(0, myDocs.value - failedDocs.value)
  return ready ? Math.round(myChunks.value / ready) : 0
})
const fresh = computed(() => fmtTime(overview.value?.lastSyncAt))

/** 三层管线：数字取自同一份概览，避免三个页面各说各话 */
const stages = computed(() => [
  {
    no: '01', key: 'collect', name: '采集', value: fmtNum(myDocs.value + publicDocs.value), unit: '篇',
    note: 'PDF / Word / Markdown 或直接粘贴正文，按文件夹归档',
  },
  {
    no: '02', key: 'chunk', name: '分层', value: fmtNum(myChunks.value), unit: '块',
    note: avgChunks.value ? `按标题层级切块，平均每篇 ${avgChunks.value} 块` : '文档解析后按标题层级切成可检索的片段',
  },
  {
    no: '03', key: 'recall', name: '调用', value: fmtNum(bizTotal.value), unit: '条',
    note: '题目 / 笔记 / 学习画像编入后，检索与 AI 回答会带上 K1、K2 引用编号',
  },
])

async function load() {
  loading.value = true
  try {
    const [ov, docs] = await Promise.all([
      kbApi.overview(),
      kbApi.docs({ scope: 'all', page: 1, size: 6 }),
    ])
    overview.value = ov || {}
    recent.value = docs?.items || []
  } catch (e: any) {
    message.error(e?.message || '知识库数据加载失败')
  } finally {
    loading.value = false
  }
}

async function syncNow() {
  try {
    await kbApi.sync('INCR')
    message.success('增量同步完成')
    await load()
  } catch (e: any) {
    message.error(e?.message || '索引同步失败')
  }
}

function openDoc(d: any) {
  router.push(`/kb/docs/${d.id}`)
}

onMounted(load)
</script>

<template>
  <KbHeader
    title="知识总览"
    description="外部资料与系统业务数据被统一编入的知识层：AI 回答前先来这里检索，并把引用来源标在你面前。"
  >
    <template #actions>
      <NButton secondary @click="router.push('/kb/docs')">
        <template #icon><Upload :size="15" /></template>上传资料
      </NButton>
      <NButton type="primary" @click="router.push('/kb/search')">
        <template #icon><ScanSearch :size="15" /></template>知识检索
      </NButton>
    </template>

    <NSpin :show="loading">
      <div class="home">
        <!-- 数字账本：用细线分栏，代替四张互不相干的小卡片 -->
        <section class="ledger ks-rise">
          <div class="ledger-cell">
            <span class="kbx-label">我的文档</span>
            <strong class="ledger-value kbx-num">{{ fmtNum(myDocs) }}</strong>
            <div class="ledger-foot">
              <span class="meter"><i :style="{ width: Math.max(2, quotaPct) + '%' }" /></span>
              <span>上限 {{ fmtNum(maxDocs) }} 篇</span>
            </div>
          </div>
          <div class="ledger-cell">
            <span class="kbx-label">公共文档</span>
            <strong class="ledger-value kbx-num">{{ fmtNum(publicDocs) }}</strong>
            <div class="ledger-foot"><span>全站可检索的公共知识</span></div>
          </div>
          <div class="ledger-cell">
            <span class="kbx-label">我的分块</span>
            <strong class="ledger-value kbx-num">{{ fmtNum(myChunks) }}</strong>
            <div class="ledger-foot">
              <span v-if="failedDocs">另有 {{ fmtNum(failedDocs) }} 篇解析失败</span>
              <span v-else>外部资料切块；业务索引另计 {{ fmtNum(bizChunks) }} 块</span>
            </div>
          </div>
          <div class="ledger-cell">
            <span class="kbx-label">索引新鲜度</span>
            <strong class="ledger-value ledger-time">{{ fresh }}</strong>
            <div class="ledger-foot">
              <span class="kbx-tone">
                <i class="kbx-dot" :class="bizTotal ? 'ok' : 'idle'" />
                业务数据已编入 {{ fmtNum(bizTotal) }} 条
              </span>
            </div>
          </div>
        </section>

        <!-- 三层管线 -->
        <section class="flow-wrap ks-stagger">
          <div class="flow-head">
            <h2 class="flow-title"><Boxes :size="15" />知识流水线</h2>
            <span class="kbx-panel-sub">资料进入后先切块，再被检索与 AI 调用</span>
          </div>
          <div class="flow">
            <template v-for="(s, i) in stages" :key="s.key">
              <article class="flow-node ks-lift">
                <header>
                  <span class="flow-no">{{ s.no }}</span>
                  <span class="flow-name">{{ s.name }}</span>
                </header>
                <p class="flow-value">
                  <b class="kbx-num">{{ s.value }}</b><span>{{ s.unit }}</span>
                </p>
                <p class="flow-note">{{ s.note }}</p>
              </article>
              <div v-if="i < stages.length - 1" class="flow-link" aria-hidden="true">
                <span class="flow-line" />
                <ArrowRight :size="14" />
              </div>
            </template>
          </div>
        </section>

        <div class="cols">
          <!-- 最近改动 -->
          <section class="kbx-panel">
            <header class="kbx-panel-head">
              <h2 class="kbx-panel-title"><Library :size="15" />最近改动</h2>
              <NButton text size="tiny" @click="router.push('/kb/docs')">全部文档</NButton>
            </header>
            <div v-if="recent.length" class="rec-list">
              <button v-for="d in recent" :key="d.id" class="rec" @click="openDoc(d)">
                <span class="rec-kind">{{ d.mine ? '我的' : '公共' }}</span>
                <span class="rec-main">
                  <strong>{{ d.title }}</strong>
                  <em>{{ d.folderPath || '根目录' }} · {{ d.chunkCount }} 块 · {{ fmtChars(d.charCount) }}</em>
                </span>
                <span class="rec-time">{{ fmtTime(d.updatedAt) }}</span>
              </button>
            </div>
            <div v-else class="rec-empty">
              <AppEmpty size="small" description="知识库还是空的" hint="上传一份 PDF / Word / Markdown，或粘贴正文新建一篇；解析完成后即刻可被检索" />
            </div>
          </section>

          <!-- 快捷入口 -->
          <section class="side">
            <div class="tiles">
              <RouterLink class="tile ks-lift" to="/kb/docs">
                <span class="tile-icon"><Library :size="16" /></span>
                <span class="tile-text"><strong>文档库</strong><em>多级目录、上传、编辑正文</em></span>
                <ArrowUpRight class="tile-go" :size="14" />
              </RouterLink>
              <RouterLink class="tile ks-lift" to="/kb/search">
                <span class="tile-icon"><ScanSearch :size="16" /></span>
                <span class="tile-text"><strong>知识检索</strong><em>按片段命中，带来源编号</em></span>
                <ArrowUpRight class="tile-go" :size="14" />
              </RouterLink>
              <RouterLink class="tile ks-lift" to="/kb/sync">
                <span class="tile-icon"><RefreshCw :size="16" /></span>
                <span class="tile-text"><strong>索引同步</strong><em>把题目与笔记编入知识层</em></span>
                <ArrowUpRight class="tile-go" :size="14" />
              </RouterLink>
              <RouterLink v-if="canGovern" class="tile ks-lift" to="/kb/system">
                <span class="tile-icon"><ShieldCheck :size="16" /></span>
                <span class="tile-text"><strong>公共治理</strong><em>全站知识的收录与下架</em></span>
                <ArrowUpRight class="tile-go" :size="14" />
              </RouterLink>
            </div>

            <div class="quick-sync">
              <div>
                <span class="kbx-label">增量同步</span>
                <p>题目、笔记或画像有更新时，跑一次增量即可让检索立刻吃到新内容。</p>
              </div>
              <NButton size="small" secondary :disabled="!auth.hasPerm('kb:sync')" @click="syncNow">
                <template #icon><RefreshCw :size="14" /></template>立即同步
              </NButton>
            </div>

            <p class="privacy">
              <Sparkles :size="13" />
              知识库只编入你有权查看的数据：他人私有的题目与笔记既不会被检索到，也不会出现在 AI 的引用里。
            </p>
          </section>
        </div>
      </div>
    </NSpin>
  </KbHeader>
</template>

<style scoped>
.home { display: flex; flex-direction: column; gap: 18px; }

/* ---- 数字账本 ---- */
.ledger {
  display: grid; grid-template-columns: repeat(4, minmax(0, 1fr));
  background: var(--paper-card); border: 1px solid var(--border-soft);
  border-radius: var(--radius-md); box-shadow: var(--elev-1); overflow: hidden;
}
.ledger-cell { display: flex; flex-direction: column; gap: 7px; padding: 16px 18px 15px; border-left: 1px solid var(--border-soft); }
.ledger-cell:first-child { border-left: 0; }
.ledger-value { font-size: 30px; line-height: 1.1; font-weight: 600; color: var(--ink-primary); font-family: var(--font-serif); }
.ledger-time { font-size: 19px; line-height: 1.5; }
.ledger-foot { display: flex; align-items: center; gap: 8px; font-size: 11px; color: var(--ink-muted); min-height: 14px; }
.meter { width: 46px; height: 3px; border-radius: 2px; background: var(--paper-bg-soft); overflow: hidden; flex: none; }
.meter i { display: block; height: 100%; border-radius: 2px; background: var(--brand); opacity: .7; }

/* ---- 流水线 ---- */
.flow-wrap { display: flex; flex-direction: column; gap: 10px; }
.flow-head { display: flex; align-items: baseline; gap: 10px; flex-wrap: wrap; }
.flow-title { margin: 0; display: inline-flex; align-items: center; gap: 7px; font-size: 13.5px; font-weight: 600; color: var(--ink-primary); }
.flow { display: grid; grid-template-columns: minmax(0, 1fr) 46px minmax(0, 1fr) 46px minmax(0, 1fr); align-items: stretch; }
.flow-node {
  display: flex; flex-direction: column; gap: 8px; padding: 15px 17px 16px;
  background: var(--paper-card); border: 1px solid var(--border-soft);
  border-radius: var(--radius-md); box-shadow: var(--elev-1); min-width: 0;
}
.flow-node header { display: flex; align-items: center; gap: 8px; }
.flow-no { font-family: var(--font-serif); font-size: 11px; letter-spacing: .1em; color: var(--brand); opacity: .8; }
.flow-name { font-size: 12.5px; color: var(--ink-secondary); letter-spacing: .06em; }
.flow-value { margin: 0; display: flex; align-items: baseline; gap: 5px; }
.flow-value b { font-family: var(--font-serif); font-size: 26px; font-weight: 600; color: var(--ink-primary); line-height: 1.15; }
.flow-value span { font-size: 11.5px; color: var(--ink-muted); }
.flow-note { margin: 0; font-size: 11.5px; line-height: 1.7; color: var(--ink-muted); }
.flow-link { display: flex; align-items: center; justify-content: center; gap: 1px; color: var(--ink-muted); opacity: .55; }
.flow-line { width: 16px; height: 1px; background: repeating-linear-gradient(90deg, var(--border-soft) 0 3px, transparent 3px 6px); }

/* ---- 两栏 ---- */
.cols { display: grid; grid-template-columns: minmax(0, 1.15fr) minmax(0, 1fr); gap: 16px; align-items: start; }
.rec-list { display: flex; flex-direction: column; }
.rec {
  display: flex; align-items: center; gap: 11px; width: 100%; text-align: left; cursor: pointer;
  padding: 11px 16px; border: 0; border-bottom: 1px solid var(--border-soft); background: transparent;
  transition: background var(--dur-fast) var(--ease-out);
}
.rec:last-child { border-bottom: 0; }
.rec:hover { background: var(--paper-card-hover); }
.rec-kind {
  flex: none; font-size: 10.5px; color: var(--ink-muted); border: 1px solid var(--border-soft);
  border-radius: var(--radius-xs); padding: 1px 5px; letter-spacing: .04em;
}
.rec-main { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 3px; }
.rec-main strong { font-size: 13px; font-weight: 500; color: var(--ink-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rec-main em { font-style: normal; font-size: 11px; color: var(--ink-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rec-time { flex: none; font-size: 11px; color: var(--ink-muted); }
.rec-empty { padding: 22px 16px 26px; }

.side { display: flex; flex-direction: column; gap: 12px; }
.tiles { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
/* 无治理权限时只剩三个入口，让最后一块横跨整行，避免留个空洞 */
.tiles > .tile:last-child:nth-child(odd) { grid-column: 1 / -1; flex-direction: row; align-items: center; gap: 12px; }
.tile {
  position: relative; display: flex; flex-direction: column; gap: 9px; padding: 13px 14px;
  background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: var(--radius-md);
  box-shadow: var(--elev-1); text-decoration: none;
}
.tile-icon { color: var(--nav-accent); display: inline-flex; }
.tile-text { display: flex; flex-direction: column; gap: 3px; }
.tile-text strong { font-size: 12.5px; font-weight: 600; color: var(--ink-primary); }
.tile-text em { font-style: normal; font-size: 11px; line-height: 1.6; color: var(--ink-muted); }
.tile-go { position: absolute; top: 12px; right: 12px; color: var(--ink-muted); opacity: 0; transition: opacity var(--dur-fast) var(--ease-out); }
.tile:hover .tile-go { opacity: 1; }

.quick-sync {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  padding: 13px 15px; background: var(--paper-bg-soft); border: 1px solid var(--border-soft); border-radius: var(--radius-md);
}
.quick-sync p { margin: 5px 0 0; font-size: 11.5px; line-height: 1.65; color: var(--ink-secondary); max-width: 320px; }
.privacy {
  display: flex; gap: 7px; margin: 0; padding: 0 2px;
  font-size: 11px; line-height: 1.75; color: var(--ink-muted);
}
.privacy svg { flex: none; margin-top: 3px; }

@media (max-width: 1080px) {
  .ledger { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .ledger-cell:nth-child(3) { border-left: 0; }
  .ledger-cell:nth-child(n + 3) { border-top: 1px solid var(--border-soft); }
  .cols { grid-template-columns: 1fr; }
}
@media (max-width: 860px) {
  .flow { grid-template-columns: 1fr; }
  .flow-link { height: 26px; }
  .flow-link .flow-line { width: 1px; height: 14px; background: repeating-linear-gradient(180deg, var(--border-soft) 0 3px, transparent 3px 6px); }
  .flow-link svg { transform: rotate(90deg); }
  .tiles { grid-template-columns: 1fr; }
}
@media (max-width: 560px) {
  .ledger { grid-template-columns: 1fr; }
  .ledger-cell { border-left: 0; }
  .ledger-cell + .ledger-cell { border-top: 1px solid var(--border-soft); }
}
</style>
