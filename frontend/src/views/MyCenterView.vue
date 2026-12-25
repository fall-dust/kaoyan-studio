<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { NTabs, NTabPane, NSpin, NEmpty, NTag, NButton, NStatistic, NModal, NInput, useMessage } from 'naive-ui'
import { opsApi, studyApi, questionApi } from '@/api'
import MarkdownView from '@/components/MarkdownView.vue'
import MdEditor from '@/components/MdEditor.vue'
import QuestionDetailDrawer from '@/components/QuestionDetailDrawer.vue'
import AppIcon from '@/components/AppIcon.vue'

const route = useRoute()
const message = useMessage()
const scope = computed(() => {
  const s = String(route.query.scope || '')
  return ['408', 'math'].includes(s) ? s : 'all'
})

const loading = ref(false)
const stats = ref<any>({})
const center = ref<{ favorites: any[]; notes: any[] }>({ favorites: [], notes: [] })
const detailId = ref<number | null>(null)
const showDetail = ref(false)
const noteKw = ref('')

// 完整笔记阅读弹窗（与题目详情抽屉互斥，绝不同时叠放）
const activeNote = ref<any | null>(null)
const showNoteModal = ref(false)
const editingNote = ref(false)
const noteDraft = ref('')
const noteSaving = ref(false)

const filteredNotes = computed(() => {
  const k = noteKw.value.trim().toLowerCase()
  if (!k) return center.value.notes
  return center.value.notes.filter(n =>
    String(n.personalNote || '').toLowerCase().includes(k) ||
    String(n.qid || '').toLowerCase().includes(k) ||
    String(n.preview || '').toLowerCase().includes(k)
  )
})

const bookName = (b?: string) => ({ ds: '数据结构', co: '组成原理', os: '操作系统', net: '计网', 数学: '数学二' } as any)[b || ''] || b || ''
const cleanPlain = (s: any) => String(s || '').replace(/<[^>]+>/g, ' ').replace(/[{}#*>]/g, '').replace(/\s+/g, ' ').trim()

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
function openNote(n: any) {
  activeNote.value = n
  editingNote.value = false
  noteDraft.value = n.personalNote || ''
  showNoteModal.value = true
}
function openLinkedQuestion() {
  if (!activeNote.value) return
  const id = activeNote.value.id
  showNoteModal.value = false
  editingNote.value = false
  nextTick(() => openQ(id))
}
async function saveNote() {
  if (!activeNote.value) return
  noteSaving.value = true
  try {
    await questionApi.meta(activeNote.value.id, { personalNote: noteDraft.value })
    activeNote.value.personalNote = noteDraft.value
    const row = center.value.notes.find((x: any) => x.id === activeNote.value.id)
    if (row) row.personalNote = noteDraft.value
    editingNote.value = false
    message.success('笔记已保存到关联题目')
  } catch (e: any) {
    message.error(e?.message || '保存笔记失败')
  } finally { noteSaving.value = false }
}
</script>

<template>
  <div class="page-wrap">
    <div class="page-head">
      <div>
        <h1 class="page-title">学习中心 · 我的个人册</h1>
        <div class="page-subtitle">
          {{ scope === '408' ? '当前只展示 408 科目收藏、笔记与学习指标' : scope === 'math' ? '当前只展示数学（二）收藏、笔记与学习指标' : '跨科目汇总我的收藏、个人笔记与学习档案指标' }}
        </div>
      </div>
      <NButton size="small" @click="$router.push('/profile')">个人档案资料 →</NButton>
    </div>

    <NSpin :show="loading">
      <div class="mc-stats">
        <div class="paper-card mc-st"><NStatistic label="累计学习时长 (小时)" :value="stats.studyHours ?? 0" /><div class="muted-sm">{{ stats.timedQ ?? 0 }} 道题有计时</div></div>
        <div class="paper-card mc-st"><NStatistic label="首刷已判题" :value="stats.gradedQ ?? 0" /><div class="muted-sm">判对率 {{ stats.okRate ?? 0 }}%</div></div>
        <div class="paper-card mc-st"><NStatistic label="我的收藏" :value="center.favorites.length" /><div class="muted-sm">加星重点题</div></div>
        <div class="paper-card mc-st"><NStatistic label="我的题内笔记" :value="center.notes.length" /><div class="muted-sm">点击卡片阅读完整笔记</div></div>
      </div>

      <div class="paper-card" style="padding:16px 20px">
        <NTabs type="line" size="medium">
          <NTabPane name="fav" :tab="`收藏 (${center.favorites.length})`">
            <div v-if="center.favorites.length" class="mc-list">
              <div v-for="f in center.favorites" :key="f.id" class="mc-row" @click="openQ(f.id)">
                <NTag size="small" round :bordered="false" :type="f.isOk ? 'success' : 'error'">{{ bookName(f.bookName) }} · {{ f.isOk ? '对' : '错' }}</NTag>
                <b style="flex-shrink:0">{{ f.qid }}</b>
                <span class="mc-prev">{{ cleanPlain(f.preview).slice(0, 110) }}</span>
                <span class="muted-sm" style="flex-shrink:0">{{ f.score }}/{{ f.maxScore }}</span>
              </div>
            </div>
            <NEmpty v-else description="还没有加星收藏的题。在做题详情题卡右上角点 ☆ 即可加入收藏" style="padding:40px 0" />
          </NTabPane>
          <NTabPane name="note" :tab="`笔记 (${center.notes.length})`">
            <div v-if="center.notes.length" class="mc-note-toolbar">
              <NInput v-model:value="noteKw" size="small" clearable placeholder="搜索笔记内容 / 题号 / 关联题干…" style="max-width:340px">
                <template #prefix><AppIcon name="Search" :size="13" /></template>
              </NInput>
              <span class="muted-sm">共 {{ filteredNotes.length }} 篇 · 点卡片阅读全文与公式，点图片单独放大</span>
            </div>
            <div v-if="filteredNotes.length" class="mc-notes">
              <div v-for="n in filteredNotes" :key="n.id" class="paper-card mc-note-card" @click="openNote(n)">
                <div class="mcn-head">
                  <b>{{ n.qid }}</b>
                  <NTag size="tiny" :bordered="false" :type="n.bookName === '数学' ? 'warning' : 'info'">{{ bookName(n.bookName) }}</NTag>
                  <span class="mcn-read">阅读全文 →</span>
                </div>
                <div class="mcn-body"><MarkdownView :text="n.personalNote" compact /></div>
                <div class="mcn-foot">
                  <div class="mcn-prev" :title="cleanPlain(n.preview)">关联题：{{ cleanPlain(n.preview).slice(0, 42) || '—' }}</div>
                  <NButton size="tiny" quaternary type="primary" @click.stop="openQ(n.id)">看题目</NButton>
                </div>
              </div>
            </div>
            <NEmpty v-else :description="noteKw ? '没有匹配的笔记' : '当前科目还没有个人笔记，可在任意题卡「笔记」标签页记录'" style="padding:40px 0" />
          </NTabPane>
          <NTabPane name="data" tab="数据概览">
            <p class="muted-sm">查看完整得分走势、错题闭环漏斗与失分归因，请前往「统计大盘」。</p>
            <NButton type="primary" size="small" @click="$router.push({ path: '/stats', query: { scope } })">进入统计大盘 →</NButton>
          </NTabPane>
        </NTabs>
      </div>
    </NSpin>

    <!-- 完整笔记阅读弹窗 -->
    <NModal v-model:show="showNoteModal" preset="card" :z-index="3000" style="width: min(920px, 94vw)" :bordered="false" :segmented="true">
      <template #header>
        <div style="display:flex; align-items:center; gap:10px">
          <b>{{ activeNote?.qid }} · 我的个人笔记</b>
          <NTag size="tiny" :bordered="false" :type="activeNote?.bookName === '数学' ? 'warning' : 'info'">{{ bookName(activeNote?.bookName) }}</NTag>
        </div>
      </template>
      <template v-if="activeNote">
        <div v-if="!editingNote" class="note-reader">
          <MarkdownView :text="activeNote.personalNote" />
        </div>
        <div v-else>
          <MdEditor v-model="noteDraft" height="440px" />
        </div>
        <div class="note-modal-foot">
          <span class="muted-sm">关联题目题干：{{ cleanPlain(activeNote.preview).slice(0, 90) }}</span>
          <div style="display:flex; gap:8px">
            <NButton v-if="!editingNote" size="small" secondary @click="noteDraft = activeNote.personalNote || ''; editingNote = true">编辑笔记</NButton>
            <template v-else>
              <NButton size="small" @click="editingNote = false">取消编辑</NButton>
              <NButton size="small" type="primary" :loading="noteSaving" @click="saveNote">保存笔记</NButton>
            </template>
            <NButton size="small" type="primary" @click="openLinkedQuestion">查看关联题目 →</NButton>
          </div>
        </div>
      </template>
    </NModal>

    <!-- 题目详情抽屉（始终只在笔记弹窗关闭后才打开） -->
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

.mc-note-toolbar { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 14px; }
.mc-notes { display: grid; grid-template-columns: repeat(auto-fill, minmax(340px, 1fr)); gap: 14px; }
.mc-note-card { padding: 14px 16px 10px; cursor: pointer; display: flex; flex-direction: column; transition: box-shadow .18s, transform .18s; overflow: hidden; }
.mc-note-card:hover { transform: translateY(-2px); box-shadow: 0 8px 24px rgba(20, 50, 42, .1); }
.mcn-head { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; flex-shrink: 0; }
.mcn-head b { font-size: 14.5px; color: var(--brand); }
.mcn-read { margin-left: auto; font-size: 11.5px; color: var(--ink-muted); }
.mc-note-card:hover .mcn-read { color: var(--brand); font-weight: 600; }
.mcn-body {
  max-height: 220px; overflow: hidden; font-size: 13px; position: relative; flex: 1;
  mask-image: linear-gradient(to bottom, #000 88%, transparent 100%);
  -webkit-mask-image: linear-gradient(to bottom, #000 88%, transparent 100%);
  pointer-events: auto;
}
.mcn-foot { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-top: 10px; padding-top: 8px; border-top: 1px dashed var(--border-soft); flex-shrink: 0; }
.mcn-prev { font-size: 11.5px; color: var(--ink-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; flex: 1; }

.note-reader { max-height: 66vh; overflow-y: auto; padding: 4px 8px 8px 2px; }
.note-modal-foot { display: flex; justify-content: space-between; align-items: center; gap: 14px; flex-wrap: wrap; padding-top: 12px; margin-top: 12px; border-top: 1px solid var(--border-soft); }
.note-modal-foot .muted-sm { max-width: 420px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
</style>
