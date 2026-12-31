<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NSpin, useMessage } from 'naive-ui'
import { CornerDownLeft, ScanSearch } from '@lucide/vue'
import { kbApi } from '@/api'
import AppEmpty from '@/components/AppEmpty.vue'
import KbHeader from './KbHeader.vue'
import { fmtNum } from './format'

/** 知识检索：以检索框为主角的结果流，命中片段带 K 编号与相关度，可直接跳到出处 */
const route = useRoute()
const router = useRouter()
const message = useMessage()

const q = ref(String(route.query.q || ''))
const scope = ref<'all' | 'doc' | 'question' | 'note'>(
  (['doc', 'question', 'note'].includes(String(route.query.scope)) ? route.query.scope : 'all') as any,
)
const loading = ref(false)
const searched = ref(false)
const hits = ref<any[]>([])
const elapsed = ref(0)
const overview = ref<any>({})

const scopes = computed(() => [
  { key: 'all' as const, label: '全部', count: null as number | null },
  { key: 'doc' as const, label: '文档', count: Number(overview.value?.myDocs || 0) },
  { key: 'question' as const, label: '题目', count: Number(overview.value?.sources?.QUESTION || 0) },
  { key: 'note' as const, label: '笔记', count: Number(overview.value?.sources?.NOTE || 0) },
])

const suggestions = ['红黑树 旋转', '进程调度', 'TCP 三次握手', '动态规划 状态转移']

const maxScore = computed(() => Math.max(...hits.value.map(h => Number(h.score) || 0), 0.0001))

function esc(s: string) {
  return s.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c] as string))
}

/** 命中高亮：先转义再按词包 <mark>，避免片段里的尖括号被当成 HTML */
function highlight(text: string) {
  const safe = esc(String(text || ''))
  const terms = q.value.trim().split(/\s+/).filter(Boolean).map(esc).map(t => t.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'))
  if (!terms.length) return safe
  return safe.replace(new RegExp(`(${terms.join('|')})`, 'gi'), '<mark>$1</mark>')
}

function typeLabel(t: string) {
  return t === 'QUESTION' ? '题目' : t === 'NOTE' ? '笔记' : t === 'STATS' ? '学习画像' : '文档'
}

function hitTitle(hit: any) {
  // 题目/笔记的自动索引标题就是题号，直接展示很吵；优先取标题段里的章节名
  if (hit.refType === 'QUESTION') {
    const heading = String(hit.heading || '')
    const cut = heading.indexOf('·')
    if (cut > 0) return heading.slice(cut + 1).trim()
    return hit.refName || '题目'
  }
  if (hit.refType === 'NOTE') return hit.refName || '笔记'
  return hit.docTitle || '未命名文档'
}

function hitFooter(hit: any) {
  if (hit.refType === 'QUESTION') return `题号 ${hit.refName || '—'} · 题目索引`
  if (hit.refType === 'NOTE') return `笔记 · ${hit.docTitle || '本人笔记'}`
  return hit.heading ? `段落 · ${hit.heading}` : '片段 · 未归属标题段'
}

async function doSearch() {
  const kw = q.value.trim()
  if (!kw) {
    message.warning('请输入检索词')
    return
  }
  loading.value = true
  searched.value = true
  const started = performance.now()
  try {
    const res = await kbApi.search({ q: kw, scope: scope.value, limit: 30 })
    hits.value = res?.items || []
    elapsed.value = Math.max(1, Math.round(performance.now() - started))
    router.replace({ path: '/kb/search', query: { q: kw, ...(scope.value !== 'all' ? { scope: scope.value } : {}) } })
  } catch (e: any) {
    hits.value = []
    message.error(e?.message || '检索失败')
  } finally {
    loading.value = false
  }
}

function useScope(key: typeof scope.value) {
  scope.value = key
  if (searched.value && q.value.trim()) doSearch()
}

function useSuggestion(s: string) {
  q.value = s
  doSearch()
}

function openHit(hit: any) {
  if (hit.refType === 'QUESTION' && hit.refId) router.push({ path: '/bank-admin', query: { qid: hit.refId } })
  else if (hit.refType === 'NOTE') router.push('/notes')
  else router.push(`/kb/docs/${hit.docId}`)
}

watch(() => route.query.q, (v) => {
  const next = String(v || '')
  if (next && next !== q.value) {
    q.value = next
    doSearch()
  }
})

onMounted(async () => {
  kbApi.overview().then(v => { overview.value = v || {} }).catch(() => {})
  if (q.value.trim()) await doSearch()
})
</script>

<template>
  <KbHeader
    title="知识检索"
    description="检索范围覆盖本人文档、本人可读的题目与笔记；他人私有内容不会进入结果，AI 回答里的引用编号与这里一一对应。"
  >
    <div class="search-page">
      <!-- 检索台 -->
      <section class="deck ks-rise">
        <div class="deck-bar">
          <ScanSearch class="deck-icon" :size="18" />
          <input
            v-model="q" class="deck-input" type="text" placeholder="输入关键词，例如：红黑树 旋转"
            @keyup.enter="doSearch"
          />
          <span class="deck-hint"><CornerDownLeft :size="12" />Enter</span>
          <NButton type="primary" :loading="loading" @click="doSearch">检索</NButton>
        </div>
        <div class="deck-foot">
          <div class="scopes">
            <button v-for="s in scopes" :key="s.key" class="scope" :class="{ on: scope === s.key }" @click="useScope(s.key)">
              {{ s.label }}
              <em v-if="s.count !== null">{{ fmtNum(s.count) }}</em>
            </button>
          </div>
          <div class="chips">
            <span class="chips-label">试试</span>
            <button v-for="s in suggestions" :key="s" class="chip" @click="useSuggestion(s)">{{ s }}</button>
          </div>
        </div>
      </section>

      <!-- 结果区 -->
      <section v-if="searched" class="results">
        <header class="res-head">
          <p>
            <span v-if="loading">正在检索…</span>
            <template v-else>
              命中 <b class="kbx-num">{{ hits.length }}</b> 条片段
              <span class="res-dim">· 用时 {{ elapsed }} ms · 范围 {{ scopes.find(s => s.key === scope)?.label }}</span>
            </template>
          </p>
          <NButton v-if="hits.length && !loading" text size="tiny" @click="q = ''; searched = false; hits = []">清空结果</NButton>
        </header>

        <NSpin :show="loading">
          <div v-if="hits.length" class="hit-list ks-stagger">
            <article v-for="(hit, i) in hits" :key="hit.chunkId" class="hit ks-lift" @click="openHit(hit)">
              <div class="hit-rank kbx-serif">K{{ i + 1 }}</div>
              <div class="hit-body">
                <div class="hit-top">
                  <strong>{{ hitTitle(hit) }}</strong>
                  <span class="hit-type" :class="String(hit.refType || 'DOC').toLowerCase()">{{ typeLabel(hit.refType) }}</span>
                  <span class="hit-score">相关度 {{ hit.score }}</span>
                </div>
                <p class="hit-snippet" v-html="highlight(hit.snippet)" />
                <footer class="hit-foot">{{ hitFooter(hit) }}</footer>
                <span class="hit-gauge"><i :style="{ width: Math.max(4, Math.round((Number(hit.score) || 0) / maxScore * 100)) + '%' }" /></span>
              </div>
            </article>
          </div>
          <AppEmpty
            v-else-if="!loading"
            description="没有命中任何知识片段"
            hint="换个说法，或先在「文档库」上传资料、在「索引同步」把题目与笔记编入知识层"
          />
        </NSpin>
      </section>

      <!-- 未检索：说明检索范围，避免空白 -->
      <section v-else class="scope-panel ks-rise">
        <header class="kbx-panel-head">
          <h2 class="kbx-panel-title"><ScanSearch :size="15" />可检索的范围</h2>
          <span class="kbx-panel-sub">三路来源统一切块，命中后按相关度排序</span>
        </header>
        <ul class="scope-rows">
          <li>
            <span class="scope-name">知识文档</span>
            <span class="scope-desc">本人上传的 PDF / Word / Markdown，以及全站公开资料</span>
            <span class="scope-count kbx-num">{{ fmtNum(overview.myDocs) }}<em>篇</em></span>
          </li>
          <li>
            <span class="scope-name">题目</span>
            <span class="scope-desc">题干、答案解析按可见性编入，命中后可跳回题库</span>
            <span class="scope-count kbx-num">{{ fmtNum(overview.sources?.QUESTION) }}<em>条</em></span>
          </li>
          <li>
            <span class="scope-name">笔记与画像</span>
            <span class="scope-desc">本人笔记全文，以及作答统计形成的薄弱章节画像</span>
            <span class="scope-count kbx-num">{{ fmtNum(overview.sources?.NOTE) }}<em>条</em></span>
          </li>
        </ul>
        <p class="scope-note">
          每条结果都会带一个 <b>K</b> 编号；AI 在回答里用同一个编号标注出处，方便你回查原文。
        </p>
      </section>
    </div>
  </KbHeader>
</template>

<style scoped>
.search-page { display: flex; flex-direction: column; gap: 18px; }

/* ---- 检索台 ---- */
.deck {
  background: var(--paper-card); border: 1px solid var(--border-soft);
  border-radius: var(--radius-lg); box-shadow: var(--elev-1); overflow: hidden;
}
.deck-bar { display: flex; align-items: center; gap: 10px; padding: 12px 14px; }
.deck-icon { color: var(--ink-muted); flex: none; }
.deck-input {
  flex: 1; min-width: 0; border: 0; outline: none; background: transparent;
  font-size: 15px; color: var(--ink-primary); font-family: var(--font-sans); padding: 6px 0;
}
.deck-input::placeholder { color: var(--ink-muted); }
.deck-hint {
  display: inline-flex; align-items: center; gap: 3px; flex: none;
  font-size: 10.5px; color: var(--ink-muted); border: 1px solid var(--border-soft);
  border-radius: var(--radius-xs); padding: 2px 6px;
}
.deck-foot {
  display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
  padding: 10px 14px; border-top: 1px solid var(--border-soft); background: var(--paper-bg-soft);
}
.scopes { display: inline-flex; gap: 3px; }
.scope {
  display: inline-flex; align-items: center; gap: 5px; border: 0; cursor: pointer; background: transparent;
  font-size: 12px; color: var(--ink-secondary); padding: 4px 11px; border-radius: var(--radius-pill);
  transition: all var(--dur-fast) var(--ease-out);
}
.scope em { font-style: normal; font-size: 10.5px; color: var(--ink-muted); }
.scope:hover { color: var(--ink-primary); background: var(--paper-card); }
.scope.on { background: var(--paper-card); color: var(--brand); box-shadow: var(--elev-1); font-weight: 600; }
.scope.on em { color: var(--brand); opacity: .7; }
.chips { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.chips-label { font-size: 10.5px; color: var(--ink-muted); letter-spacing: .1em; }
.chip {
  border: 1px dashed var(--border-soft); background: transparent; cursor: pointer;
  font-size: 11.5px; color: var(--ink-secondary); padding: 3px 9px; border-radius: var(--radius-pill);
  transition: all var(--dur-fast) var(--ease-out);
}
.chip:hover { border-style: solid; color: var(--brand); border-color: var(--brand-border); background: var(--brand-soft); }

/* ---- 结果 ---- */
.results { display: flex; flex-direction: column; gap: 10px; }
.res-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.res-head p { margin: 0; font-size: 12.5px; color: var(--ink-secondary); }
.res-head b { color: var(--ink-primary); font-family: var(--font-serif); font-size: 15px; }
.res-dim { color: var(--ink-muted); }

.hit-list { display: flex; flex-direction: column; gap: 10px; }
.hit {
  display: flex; gap: 14px; padding: 13px 16px 14px; cursor: pointer;
  background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: var(--radius-md);
  box-shadow: var(--elev-1);
}
.hit-rank {
  flex: none; font-size: 15px; color: var(--brand); opacity: .55; padding-top: 1px;
  min-width: 30px; letter-spacing: .02em;
}
.hit-body { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 7px; }
.hit-top { display: flex; align-items: center; gap: 8px; min-width: 0; }
.hit-top strong {
  font-size: 13.5px; font-weight: 600; color: var(--ink-primary);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.hit-type {
  flex: none; font-size: 10.5px; padding: 1px 6px; border-radius: var(--radius-xs);
  color: var(--st-mine-text); background: var(--st-mine-bg); border: 1px solid var(--st-mine-border);
}
.hit-type.question { color: var(--st-right-text); background: var(--st-right-bg); border-color: var(--st-right-border); }
.hit-type.note { color: var(--st-part-text); background: var(--st-part-bg); border-color: var(--st-part-border); }
.hit-score { margin-left: auto; flex: none; font-size: 11px; color: var(--ink-muted); font-variant-numeric: tabular-nums; }
.hit-snippet { margin: 0; font-size: 12.5px; line-height: 1.8; color: var(--ink-secondary); }
.hit-snippet :deep(mark) { background: var(--brand-soft); color: var(--brand); border-radius: 3px; padding: 0 2px; }
.hit-foot { font-size: 11px; color: var(--ink-muted); }
.hit-gauge { display: block; height: 2px; border-radius: 2px; background: var(--paper-bg-soft); overflow: hidden; }
.hit-gauge i { display: block; height: 100%; background: var(--brand); opacity: .45; border-radius: 2px; transition: width var(--dur-slow) var(--ease-out); }

/* ---- 范围说明 ---- */
.scope-panel {
  background: var(--paper-card); border: 1px solid var(--border-soft);
  border-radius: var(--radius-md); box-shadow: var(--elev-1); overflow: hidden;
}
.scope-rows { list-style: none; margin: 0; padding: 0; }
.scope-rows li {
  display: grid; grid-template-columns: 92px minmax(0, 1fr) auto; align-items: center; gap: 14px;
  padding: 13px 16px; border-bottom: 1px solid var(--border-soft);
}
.scope-rows li:last-child { border-bottom: 0; }
.scope-name { font-size: 12.5px; color: var(--ink-primary); font-weight: 600; }
.scope-desc { font-size: 11.5px; color: var(--ink-muted); line-height: 1.7; }
.scope-count { font-family: var(--font-serif); font-size: 19px; color: var(--ink-primary); }
.scope-count em { font-style: normal; font-size: 10.5px; color: var(--ink-muted); margin-left: 3px; font-family: var(--font-sans); }
.scope-note {
  margin: 0; padding: 11px 16px; font-size: 11.5px; line-height: 1.7; color: var(--ink-muted);
  background: var(--paper-bg-soft); border-top: 1px solid var(--border-soft);
}
.scope-note b { color: var(--brand); font-family: var(--font-serif); }

@media (max-width: 720px) {
  .deck-foot { align-items: flex-start; flex-direction: column; }
  .scope-rows li { grid-template-columns: 1fr auto; }
  .scope-desc { grid-column: 1 / -1; }
}
</style>
