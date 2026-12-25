<script setup lang="ts">
import { computed, ref } from 'vue'
import {
  NButton, NTag, NTabs, NTabPane, NModal, NInputNumber, NInput, NSelect, NProgress, useMessage,
} from 'naive-ui'
import { questionApi, studyApi, aiApi, opsApi } from '@/api'
import MarkdownView from './MarkdownView.vue'
import AppIcon from './AppIcon.vue'
import { renderMarkdown } from '@/utils/markdown'

const props = defineProps<{
  item: any
  seq: number
  expanded: boolean
}>()
const emit = defineEmits<{
  (e: 'toggle'): void
  (e: 'refresh'): void
  (e: 'open-detail', id: number): void
  (e: 'practice-one', qid: number): void
}>()

const message = useMessage()
const activeTab = ref('judge')

const rec = computed(() => props.item.answerRecord || {})
const myMeta = computed(() => props.item.myMeta || {})

const statusKind = computed<'right' | 'part' | 'wrong' | 'blank'>(() => {
  const r = rec.value
  if (!r || (!r.graded && !r.noteMd)) return 'blank'
  const got = Number(r.score ?? 0)
  const max = Number(r.maxScore ?? props.item.maxScore ?? 0)
  if (r.isOk || (max > 0 && got >= max)) return 'right'
  if (got > 0) return 'part'
  return 'wrong'
})

const statusBadge = computed(() => {
  const max = Number(rec.value.maxScore ?? props.item.maxScore ?? 0)
  const got = rec.value.score !== undefined && rec.value.score !== null ? Number(rec.value.score) : 0
  if (statusKind.value === 'blank') return { text: '未判卷', type: 'default' as const }
  if (statusKind.value === 'right') return { text: `✓ 对 · ${got}/${max} 分`, type: 'success' as const }
  if (statusKind.value === 'part') return { text: `◐ 部分得分 ${got}/${max}`, type: 'warning' as const }
  return { text: `✗ 失分 · 得 ${got}/${max} 分`, type: 'error' as const }
})

const qTypeLabel = computed(() => props.item.qType === 'choice' ? '选择题' : props.item.qType === 'fill' ? '填空题' : '综合/解答题')
const bookLabel = computed(() => ({ ds: '数据结构', co: '组成原理', os: '操作系统', net: '计算机网络' } as any)[props.item.bookName] || props.item.bookName || '')

const stayText = computed(() => {
  const s = Number(props.item.staySeconds || 0)
  if (!s) return ''
  return s >= 60 ? `${Math.floor(s / 60)}分${s % 60 ? (s % 60) + '秒' : ''}` : `${s}秒`
})

function stripHtml(s: any) { return String(s || '').replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ').trim() }
const correctLetter = computed(() => {
  const t = stripHtml(props.item.answerMd).trim().toUpperCase()
  const m = t.match(/\b([A-D])\b/) || t.match(/^([A-D])/)
  return m ? m[1] : ''
})
const myLetter = computed(() => {
  const t = String(rec.value.userAnswer || '').trim().toUpperCase()
  const m = t.match(/^([A-D])\b/) || t.match(/\b([A-D])\b/)
  return m ? m[1] : ''
})

const opts = computed(() => {
  let raw: any = props.item.opts
  if (typeof raw === 'string') { try { raw = JSON.parse(raw) } catch { raw = null } }
  if (!Array.isArray(raw)) return []
  return raw.map((o: any, i: number) => {
    const label = typeof o === 'object' && o !== null ? String(o.label || o.key || String.fromCharCode(65 + i)) : String.fromCharCode(65 + i)
    const text = typeof o === 'string' ? o : String(o?.text ?? o?.content ?? JSON.stringify(o))
    const letter = label.replace(/[^A-D]/gi, '').charAt(0).toUpperCase() || String.fromCharCode(65 + i)
    return { label: letter, text, full: `${letter}. ${text.replace(/^[A-D][\.、．\s]*/i, '')}` }
  })
})

// 把 ① 作答与判定 ② 思路断点 ③ 正确路径 ④ 易错提醒 拆成结构化小块
const noteSections = computed(() => {
  const text = String(rec.value.noteMd || '').trim()
  if (!text) return []
  const re = /([①②③④⑤⑥])\s*([^：:\n]{1,14})[：:]\s*/g
  const matches = Array.from(text.matchAll(re))
  if (matches.length < 2) return []
  const out: { icon: string; title: string; body: string; kind: string }[] = []
  matches.forEach((m, i) => {
    const start = (m.index || 0) + m[0].length
    const end = i + 1 < matches.length ? matches[i + 1].index! : text.length
    const title = m[2].trim()
    let kind = 'plain'
    if (title.includes('断点') || title.includes('错因')) kind = 'loss'
    else if (title.includes('判定') || title.includes('作答')) kind = 'judge'
    else if (title.includes('提醒') || title.includes('易错')) kind = 'tip'
    else if (title.includes('路径') || title.includes('正解')) kind = 'path'
    out.push({ icon: m[1], title, body: text.slice(start, end).trim(), kind })
  })
  return out
})

const reviewHtml = computed(() => {
  const rev = rec.value.review
  if (!rev) return ''
  if (typeof rev === 'string') return renderMarkdown(rev)
  if (rev.answer && String(rev.answer).length > 20) return renderMarkdown(String(rev.answer))
  return ''
})

const moduleList = computed(() => {
  let m = props.item.modules
  if (typeof m === 'string') { try { m = JSON.parse(m) } catch { m = null } }
  return Array.isArray(m) ? m.filter((x: any) => x && (x.html || x.content || x.body)) : []
})
const aiBlockList = computed(() => Array.isArray(props.item.aiBlocks) ? props.item.aiBlocks : [])
function blockHtml(b: any) {
  if (!b) return ''
  return String(b.html || b.content || b.body || b.text || '')
}

async function toggleStar() {
  await questionApi.meta(props.item.id, { starred: !myMeta.value.starred })
  message.success(!myMeta.value.starred ? '已加入收藏' : '已取消收藏')
  emit('refresh')
}

const editingNote = ref(false)
const noteDraft = ref('')
const noteSaving = ref(false)
function startEditNote() {
  noteDraft.value = myMeta.value.personalNote || ''
  editingNote.value = true
  emit('toggle') // 确保展开（若已展开由父级控制展开态）
  if (!props.expanded) emit('toggle')
}
async function saveNote() {
  noteSaving.value = true
  try {
    await questionApi.meta(props.item.id, { personalNote: noteDraft.value })
    editingNote.value = false
    message.success('个人笔记已保存')
    emit('refresh')
  } finally { noteSaving.value = false }
}
const noteFileInput = ref<HTMLInputElement | null>(null)
async function uploadNoteImg(e: Event) {
  const file = (e.target as HTMLInputElement).files?.[0]
  if (!file) return
  try {
    const r = await opsApi.upload(file, 'notes')
    noteDraft.value += `\n\n![](${r.url})\n`
    message.success('笔记图片已上传并插入')
  } catch (err: any) { message.error(err?.message || '图片上传失败') }
  if (noteFileInput.value) noteFileInput.value.value = ''
}

const showScoreModal = ref(false)
const scoreVal = ref<number | null>(0)
const scoreSaving = ref(false)
function openScoreModal() {
  scoreVal.value = rec.value.score !== undefined && rec.value.score !== null ? Number(rec.value.score) : 0
  showScoreModal.value = true
}
async function saveManualScore() {
  scoreSaving.value = true
  try {
    await studyApi.manualScore({ questionId: props.item.id, manualScore: scoreVal.value ?? 0 })
    showScoreModal.value = false
    message.success('分数已核定更新（首刷作答记录同步刷新）')
    emit('refresh')
  } finally { scoreSaving.value = false }
}

const genLoading = ref(false)
async function generateAi() {
  genLoading.value = true
  try {
    await aiApi.createTask({ questionId: props.item.id })
    message.success('已提交 AI 解析生成任务，正在后台编排解析模块，稍后刷新即可看到新版本')
  } catch (e: any) { message.error(e?.message || '提交生成任务失败') } finally { genLoading.value = false }
}

const tagOptions = ref<any[]>([])
const selTags = ref<number[]>([])
async function loadTagsOnce() {
  if (tagOptions.value.length) return
  const r = await questionApi.tagList()
  tagOptions.value = (r.tags || []).map((t: any) => ({ label: t.name, value: t.id }))
}
async function saveTags() {
  await questionApi.tags(props.item.id, selTags.value)
  message.success('标签已保存')
  emit('refresh')
}
function onTabChange(tab: string) {
  activeTab.value = tab
  if (tab === 'extra') {
    loadTagsOnce()
    selTags.value = (props.item.tags || []).map((t: any) => t.id)
  }
}

function richHtml(raw: string) { return renderMarkdown(raw) }
</script>

<template>
  <article :id="'qcard-' + item.id" class="arc-card" :class="['st-' + statusKind, { collapsed: !expanded }]">
    <header class="arc-head" @click="emit('toggle')">
      <div class="arc-no" :class="'no-' + statusKind">{{ seq }}</div>
      <div class="arc-head-main">
        <div class="arc-head-row1">
          <span class="arc-qid">{{ item.subNo || item.qid }}</span>
          <NTag size="tiny" :bordered="false" type="info">{{ qTypeLabel }}</NTag>
          <NTag size="tiny" :bordered="false">{{ item.maxScore }} 分</NTag>
          <NTag v-if="chapterName || bookLabel" size="tiny" :bordered="false" type="default">{{ item.chapterName || bookLabel }}</NTag>
          <NTag size="small" round :bordered="false" :type="statusBadge.type">{{ statusBadge.text }}</NTag>
          <span v-if="item.drillStatus && item.drillStatus !== 'UNSEEN'" class="arc-drill-pill" :class="'d-' + item.drillStatus">
            复现：{{ { OK: '对', WRONG: '错', SKIP: '跳过' }[item.drillStatus as string] || item.drillStatus }}
          </span>
        </div>
        <div class="arc-head-row2">
          <span v-if="myMeta.personalNote" class="arc-flag note">📝 有笔记</span>
          <span v-if="stayText" class="arc-flag">⏱ 停留 {{ stayText }}</span>
          <span v-if="rec.gradedAt" class="arc-flag">判于 {{ String(rec.gradedAt).slice(0, 16).replace('T', ' ') }}</span>
        </div>
      </div>
      <div class="arc-head-actions" @click.stop>
        <NButton size="tiny" quaternary :type="myMeta.starred ? 'warning' : 'default'" title="加星收藏" @click="toggleStar">
          {{ myMeta.starred ? '★' : '☆' }}
        </NButton>
        <NButton size="tiny" quaternary title="查看/编辑个人笔记" @click="activeTab = 'note'; if (!expanded) emit('toggle')">📝</NButton>
        <NButton size="tiny" quaternary :title="expanded ? '收起' : '展开做题详情'" @click="emit('toggle')">
          <AppIcon :name="expanded ? 'ChevronUp' : 'ChevronDown'" :size="15" />
        </NButton>
      </div>
    </header>

    <div v-if="expanded" class="arc-body">
      <!-- 题干 -->
      <div class="arc-stem">
        <MarkdownView :text="item.stemMd" />
      </div>

      <!-- 选项高亮：我的选择 vs 正确答案 -->
      <div v-if="opts.length" class="arc-opts">
        <div
          v-for="o in opts" :key="o.label"
          class="arc-opt"
          :class="{
            'is-correct': correctLetter && o.label === correctLetter,
            'is-mine-wrong': myLetter && o.label === myLetter && o.label !== correctLetter,
            'is-mine-right': myLetter && o.label === myLetter && o.label === correctLetter,
          }"
        >
          <MarkdownView :text="o.full" compact />
          <span class="opt-badges">
            <em v-if="myLetter === o.label" class="opt-tag mine">我的选择</em>
            <em v-if="correctLetter === o.label" class="opt-tag right">正确答案</em>
          </span>
        </div>
      </div>

      <NTabs :value="activeTab" type="segment" size="small" animated @update:value="onTabChange">
        <!-- 判卷详情 -->
        <NTabPane name="judge" tab="判卷详情">
          <div class="judge-grid">
            <div class="judge-box mine-box">
              <div class="jb-title">我的作答</div>
              <div v-if="rec.userAnswer && rec.userAnswer.trim()" class="jb-content">
                <MarkdownView :text="rec.userAnswer" compact />
              </div>
              <div v-else class="jb-empty">未留文本作答（纸面作答或未填写文本，详见下方判卷讲评）</div>
            </div>
            <div class="judge-box right-box">
              <div class="jb-title">标准答案 / 结论</div>
              <div class="jb-content"><MarkdownView :text="item.answerMd || '（暂无标准答案）'" compact /></div>
            </div>
          </div>

          <div class="score-row">
            <div class="score-big">
              <span class="lbl">本题判分</span>
              <b :class="'sc-' + statusKind">{{ rec.score ?? '—' }}</b>
              <span class="max">/ {{ rec.maxScore ?? item.maxScore }} 分</span>
            </div>
            <NProgress
              v-if="statusKind !== 'blank'"
              type="line" :height="8" :show-indicator="false" style="width:180px"
              :percentage="rec.maxScore ? Math.min(100, Math.round((Number(rec.score || 0) / Number(rec.maxScore)) * 100)) : 0"
              :status="statusKind === 'right' ? 'success' : statusKind === 'part' ? 'warning' : 'error'"
            />
            <span style="flex:1" />
            <NButton size="small" secondary @click="openScoreModal">核定改分</NButton>
            <NButton size="small" secondary @click="emit('practice-one', item.id)">二刷重做本题</NButton>
          </div>

          <!-- 核心：判卷讲评四要素 -->
          <div v-if="rec.noteMd" class="judge-note-panel">
            <div class="jnp-head">判卷讲评与给分依据</div>
            <template v-if="noteSections.length">
              <div v-for="(s, i) in noteSections" :key="i" class="jnp-sec" :class="'k-' + s.kind">
                <div class="jnp-sec-title">{{ s.icon }} {{ s.title }}</div>
                <div class="jnp-sec-body"><MarkdownView :text="s.body" compact /></div>
              </div>
            </template>
            <div v-else class="jnp-plain"><MarkdownView :text="rec.noteMd" compact /></div>
          </div>

          <div v-if="reviewHtml" class="review-html-panel">
            <div class="jnp-head">深度解析参考</div>
            <div class="rich-body" v-html="reviewHtml" />
          </div>
        </NTabPane>

        <!-- 答案与解析 -->
        <NTabPane name="solution" tab="答案与解析">
          <div v-if="aiBlockList.length" class="mod-stack">
            <div class="mod-ai-banner">当前生效 AI 精编解析（共 {{ aiBlockList.length }} 个模块）</div>
            <div v-for="(b, i) in aiBlockList" :key="i" class="mod-card">
              <div class="mod-title">{{ b.title || b.slot || ('模块 ' + (i + 1)) }}</div>
              <div class="rich-body" v-html="richHtml(blockHtml(b))" />
            </div>
          </div>
          <template v-else>
            <div class="sol-block">
              <div class="jnp-head">题目解析</div>
              <MarkdownView :text="item.analysisMd || rec.solutionMd || '（暂无文字解析，可点击下方生成 AI 解析）'" />
            </div>
          </template>
          <div v-for="(m, i) in moduleList" :key="'m' + i" class="mod-card custom">
            <div class="mod-title">{{ m.title || '补充模块' }}</div>
            <div class="rich-body" v-html="richHtml(blockHtml(m))" />
          </div>
          <div style="margin-top:12px; display:flex; gap:8px; align-items:center">
            <NButton size="small" type="primary" secondary :loading="genLoading" @click="generateAi">
              {{ aiBlockList.length ? '重新编排生成 AI 解析' : '生成 AI 深度解析' }}
            </NButton>
            <span class="muted-sm">生成后可在「更多 · AI 版本」里切换或应用</span>
          </div>
        </NTabPane>

        <!-- 我的笔记 -->
        <NTabPane name="note" :tab="myMeta.personalNote ? '笔记 ✓' : '我的笔记'">
          <div v-if="!editingNote">
            <div v-if="myMeta.personalNote" class="my-note-view">
              <MarkdownView :text="myMeta.personalNote" />
            </div>
            <NEmpty v-else description="这道题还没有个人笔记，把易错点、口诀、手写图记在这里" size="small" style="padding:18px 0" />
            <NButton size="small" type="primary" secondary @click="startEditNote">{{ myMeta.personalNote ? '编辑笔记' : '写一条笔记' }}</NButton>
          </div>
          <div v-else class="note-editor-box">
            <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:8px">
              <span class="muted-sm">支持 Markdown 与公式，可直接插入截图</span>
              <NSpace size="small">
                <NButton size="tiny" @click="noteFileInput?.click()">插入图片</NButton>
                <input ref="noteFileInput" type="file" accept="image/*" style="display:none" @change="uploadNoteImg" />
                <NButton size="tiny" @click="editingNote = false">取消</NButton>
                <NButton size="tiny" type="primary" :loading="noteSaving" @click="saveNote">保存笔记</NButton>
              </NSpace>
            </div>
            <NInput v-model:value="noteDraft" type="textarea" :autosize="{ minRows: 5, maxRows: 16 }" placeholder="记录这道题的坑点、自己的总结、口诀……" />
          </div>
        </NTabPane>

        <!-- 更多 / 标签 / 版本 -->
        <NTabPane name="extra" tab="标签与版本" @click="loadTagsOnce">
          <div class="extra-row">
            <span class="muted-sm">题目标签：</span>
            <NSelect v-model:value="selTags" multiple size="small" :options="tagOptions" placeholder="选择标签" style="flex:1; min-width:220px" @update:value="saveTags" />
          </div>
          <div v-if="item.bankRefs?.length" class="extra-row">
            <span class="muted-sm">收录于题库：</span>
            <NTag v-for="b in item.bankRefs" :key="b.id" size="small" :bordered="false" style="margin-right:6px">{{ b.name }}</NTag>
          </div>
          <div class="extra-row">
            <span class="muted-sm">AI 解析版本：</span>
            <NButton size="tiny" tertiary @click="emit('open-detail', item.id)">查看全部版本与全字段详情 →</NButton>
          </div>
        </NTabPane>
      </NTabs>
    </div>

    <!-- 手动改分弹窗 -->
    <NModal v-model:show="showScoreModal" preset="card" title="核定本题首刷分数" style="width:380px" :bordered="false">
      <div style="margin-bottom:12px" class="muted-sm">题目：{{ item.qid }} ｜ 满分 {{ item.maxScore }} 分（手动核定会更新首刷判分记录）</div>
      <NInputNumber v-model:value="scoreVal" :min="0" :max="Number(item.maxScore)" :precision="2" style="width:100%" />
      <template #footer>
        <div style="display:flex; justify-content:flex-end; gap:8px">
          <NButton size="small" @click="showScoreModal = false">取消</NButton>
          <NButton size="small" type="primary" :loading="scoreSaving" @click="saveManualScore">确认改分</NButton>
        </div>
      </template>
    </NModal>
  </article>
</template>

<style scoped>
.arc-card {
  background: var(--paper-card); border: 1px solid var(--border-soft); border-radius: 12px;
  margin-bottom: 12px; box-shadow: var(--shadow-paper); overflow: hidden;
  border-left: 4px solid var(--ink-muted);
}
.arc-card.st-right { border-left-color: #3b9b76; }
.arc-card.st-part { border-left-color: #d49a2a; }
.arc-card.st-wrong { border-left-color: #d35445; }
.arc-card.st-blank { border-left-color: var(--ink-muted); }

.arc-head { display: flex; align-items: center; gap: 12px; padding: 12px 16px; cursor: pointer; background: var(--paper-card); }
.arc-head:hover { background: var(--paper-card-hover); }
.arc-no {
  width: 38px; height: 38px; border-radius: 9px; display: flex; align-items: center; justify-content: center;
  font-weight: 700; font-size: 14px; flex-shrink: 0; background: var(--paper-bg-soft); color: var(--ink-secondary);
}
.arc-no.no-right { background: rgba(59, 155, 118, 0.15); color: #2c7d5d; }
.arc-no.no-part { background: rgba(212, 154, 42, 0.16); color: #b07a15; }
.arc-no.no-wrong { background: rgba(211, 84, 69, 0.14); color: #c44334; }
.arc-head-main { flex: 1; min-width: 0; }
.arc-head-row1 { display: flex; align-items: center; gap: 7px; flex-wrap: wrap; }
.arc-qid { font-weight: 700; font-size: 15px; color: var(--ink-primary); font-family: var(--font-serif); }
.arc-head-row2 { display: flex; align-items: center; gap: 12px; margin-top: 5px; font-size: 11.5px; color: var(--ink-muted); }
.arc-flag.note { color: var(--brand); font-weight: 600; }
.arc-drill-pill { font-size: 11px; padding: 1px 7px; border-radius: 99px; background: var(--paper-bg-soft); color: var(--ink-secondary); }
.arc-drill-pill.d-OK { background: rgba(59,155,118,.14); color: #2c7d5d; }
.arc-drill-pill.d-WRONG { background: rgba(211,84,69,.14); color: #c44334; }
.arc-head-actions { display: flex; align-items: center; gap: 2px; }

.arc-body { padding: 0 18px 16px; border-top: 1px solid var(--border-soft); }
.arc-stem { padding: 14px 2px 10px; font-size: 14.5px; line-height: 1.8; color: var(--ink-primary); }

.arc-opts { display: flex; flex-direction: column; gap: 7px; margin: 4px 0 14px; }
.arc-opt {
  display: flex; justify-content: space-between; align-items: center; gap: 12px;
  padding: 8px 12px; border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-bg);
}
.arc-opt.is-correct { border-color: rgba(59, 155, 118, 0.55); background: rgba(59, 155, 118, 0.08); }
.arc-opt.is-mine-wrong { border-color: rgba(211, 84, 69, 0.6); background: rgba(211, 84, 69, 0.08); }
.arc-opt.is-mine-right { border-color: rgba(59, 155, 118, 0.55); background: rgba(59, 155, 118, 0.1); }
.opt-badges { display: flex; gap: 6px; flex-shrink: 0; }
.opt-tag { font-style: normal; font-size: 11px; padding: 2px 8px; border-radius: 99px; }
.opt-tag.mine { background: var(--brand); color: #fff; }
.arc-opt.is-mine-wrong .opt-tag.mine { background: #c44334; }
.opt-tag.right { background: rgba(59, 155, 118, 0.18); color: #2c7d5d; }

.judge-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-top: 6px; }
@media (max-width: 760px) { .judge-grid { grid-template-columns: 1fr; } }
.judge-box { border: 1px solid var(--border-soft); border-radius: 9px; padding: 10px 12px; background: var(--paper-bg); }
.jb-title { font-size: 12px; font-weight: 700; color: var(--ink-muted); margin-bottom: 6px; }
.jb-empty { font-size: 12.5px; color: var(--ink-muted); }

.score-row { display: flex; align-items: center; gap: 12px; margin: 14px 0; padding: 10px 14px; border-radius: 9px; background: var(--paper-bg-soft); flex-wrap: wrap; }
.score-big .lbl { font-size: 12px; color: var(--ink-muted); margin-right: 10px; }
.score-big b { font-size: 24px; font-family: var(--font-serif); }
.sc-right { color: #2c7d5d; } .sc-part { color: #b07a15; } .sc-wrong { color: #c44334; } .sc-blank { color: var(--ink-muted); }
.score-big .max { font-size: 13px; color: var(--ink-secondary); margin-left: 3px; }

.judge-note-panel { background: var(--paper-bg); border: 1px solid var(--border-soft); border-radius: 10px; padding: 12px 14px; margin-bottom: 12px; }
.jnp-head { font-weight: 700; font-size: 13px; color: var(--brand); margin-bottom: 10px; }
.jnp-sec { padding: 9px 11px; border-radius: 8px; margin-bottom: 8px; background: var(--paper-card); border-left: 3px solid var(--brand-border); }
.jnp-sec:last-child { margin-bottom: 0; }
.jnp-sec.k-loss { border-left-color: #d35445; }
.jnp-sec.k-tip { border-left-color: #d49a2a; }
.jnp-sec.k-path { border-left-color: #3b9b76; }
.jnp-sec-title { font-weight: 700; font-size: 13px; color: var(--ink-primary); margin-bottom: 3px; }

.review-html-panel, .sol-block { margin-top: 10px; }
.rich-body { font-size: 13.5px; line-height: 1.75; color: var(--ink-primary); overflow-x: auto; }
.mod-stack { margin-top: 6px; }
.mod-ai-banner { font-size: 12px; color: var(--brand); margin-bottom: 8px; }
.mod-card { border: 1px solid var(--border-soft); border-radius: 9px; padding: 12px 14px; margin-bottom: 10px; background: var(--paper-bg); }
.mod-title { font-weight: 700; color: var(--brand); font-size: 13.5px; margin-bottom: 6px; }

.my-note-view { background: var(--paper-bg); border: 1px dashed var(--brand-border); border-radius: 9px; padding: 10px 14px; margin-bottom: 10px; }
.note-editor-box { margin-top: 4px; }
.extra-row { display: flex; align-items: center; gap: 8px; margin: 10px 0; flex-wrap: wrap; }
</style>
