<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { NDrawer, NDrawerContent, NTag, NButton, NSpace, NTabs, NTabPane, NDescriptions, NDescriptionsItem, NSpin, NSelect, NInput, NCard, NAlert, NPopconfirm, NModal, useMessage } from 'naive-ui'
import { questionApi, noteApi } from '@/api'
import TagManagePanel from './TagManagePanel.vue'
import type { QuestionItem, TagItem } from '@/types'
import MarkdownView from './MarkdownView.vue'
import OptionContent from './OptionContent.vue'
import QuestionFigures from './QuestionFigures.vue'
import { attemptSourceTagType } from '@/utils/attemptSource'
import { normalizeOptions, standardLettersFallback } from '@/utils/questionOptions'
import QuestionEditModal from './QuestionEditModal.vue'
import MoveQuestionToBankModal from './MoveQuestionToBankModal.vue'
import FavoriteButton from './FavoriteButton.vue'
import { useDanger, refreshTick } from '@/composables/useDanger'
import { useAuthStore } from '@/stores/auth'
import { useRouter } from 'vue-router'

const props = defineProps<{ show: boolean; questionId?: number | null }>()
const emit = defineEmits<{ (e: 'update:show', v: boolean): void; (e: 'changed'): void }>()

const router = useRouter()
const message = useMessage()
const auth = useAuthStore()
const canWriteContent = computed(() => auth.hasPerm('content:write'))
const { dangerConfirm } = useDanger()

const loading = ref(false)
const detail = ref<QuestionItem | null>(null)
const activeTab = ref('body')
const showEdit = ref(false)
const showMoveBank = ref(false)

const allTags = ref<TagItem[]>([])
const tagCategories = ref<any[]>([])
const showTagManage = ref(false)

let detailLoadSeq = 0
const selectedTagIds = ref<number[]>([])
const savingTags = ref(false)
const qNotes = ref<any[]>([])

watch(() => [props.show, props.questionId] as const, async ([show, id]) => {
  if (show && id) {
    await loadDetail()
  }
}, { immediate: true })

async function loadDetail() {
  const qid = props.questionId
  if (!qid) return
  const seq = ++detailLoadSeq
  loading.value = true
  try {
    const [d, t, notes] = await Promise.all([
      questionApi.detail(qid),
      questionApi.tagList().catch(() => ({ categories: [], tags: [] })),
      noteApi.byQuestion(qid).catch(() => []),
    ])
    // 抽屉快速切题时，旧请求不得覆盖当前题目的详情与标签选择
    if (seq !== detailLoadSeq || props.questionId !== qid) return
    detail.value = d
    allTags.value = t.tags || []
    tagCategories.value = t.categories || []
    selectedTagIds.value = (d.tags || []).map(x => x.id)
    qNotes.value = notes || []
  } finally {
    if (seq === detailLoadSeq) loading.value = false
  }
}

watch(refreshTick, () => {
  if (props.show && props.questionId && !detail.value) loadDetail()
})

const tagOptions = computed(() => {
  const groups = tagCategories.value.map((c: any) => ({
    label: c.name, type: 'group', key: 'g' + c.id,
    children: allTags.value.filter(t => Number(t.categoryId) === Number(c.id)).map(t => ({ label: t.name, value: t.id })),
  })).filter((g: any) => g.children.length)
  return groups.length ? groups as any[] : allTags.value.map(t => ({ label: t.name, value: t.id }))
})
async function onTagManageChanged() {
  const t = await questionApi.tagList().catch(() => ({ categories: [], tags: [] }))
  tagCategories.value = t.categories || []
  allTags.value = t.tags || []
  if (detail.value) {
    const fresh = await questionApi.detail(detail.value.id).catch(() => null)
    if (fresh) detail.value = fresh
  }
  emit('changed')
}

const normalizedOpts = computed(() => normalizeOptions(detail.value?.opts || []))
const correctSet = computed(() => new Set(standardLettersFallback(detail.value?.answerMd, detail.value?.analysisMd, detail.value?.correctLetters).split('')))

function fmtJson(v: any) {
  if (v === null || v === undefined) return '—'
  if (typeof v === 'string') {
    try { return JSON.stringify(JSON.parse(v), null, 2) } catch { return v }
  }
  return JSON.stringify(v, null, 2)
}

function qTypeLabel(t?: string) {
  return t === 'choice' ? '选择题' : t === 'fill' ? '填空题' : '主观/综合题'
}
function drillTag(s?: string) {
  if (s === 'OK') return { text: '复现对', type: 'success' }
  if (s === 'WRONG') return { text: '复现错', type: 'error' }
  if (s === 'SKIP') return { text: '本轮跳过', type: 'warning' }
  return { text: '未复现', type: 'default' }
}

async function saveTags() {
  if (!detail.value || savingTags.value) return
  savingTags.value = true
  try {
    await questionApi.tags(detail.value.id, selectedTagIds.value)
    message.success('标签已更新')
    await loadDetail()
    emit('changed')
  } finally { savingTags.value = false }
}

async function onFavChanged() {
  await loadDetail()
  emit('changed')
}

async function togglePool() {
  if (!detail.value) return
  const inPool = !!detail.value.myMeta?.inPool
  await questionApi.pool(detail.value.id, inPool ? 'out' : 'in')
  message.success(inPool ? '已手动移出错题池（可回撤或恢复）' : '已加入错题池')
  await loadDetail()
  emit('changed')
}

function deleteThis() {
  if (!detail.value) return
  dangerConfirm('QUESTION_DELETE', { questionIds: [detail.value.id] }, {
    title: '彻底删除这道题？',
    onDone: () => {
      emit('update:show', false)
      emit('changed')
    },
  })
}

const allRawEntries = computed(() => {
  if (!detail.value) return []
  return Object.entries(detail.value)
})

function parseImgs(im: any): string[] {
  if (!im) return []
  if (Array.isArray(im)) return im.map(String)
  try { return JSON.parse(im) } catch { return [] }
}
</script>

<template>
  <NDrawer :show="show" width="min(880px, calc(100vw - 88px))" placement="right" @update:show="(v: boolean) => emit('update:show', v)">
    <NDrawerContent closable :body-content-style="{ padding: '18px 22px' }">
      <template #header>
        <div v-if="detail" style="display:flex; align-items:center; gap:8px; flex-wrap:wrap">
          <span style="font-family:var(--font-serif); font-weight:700; font-size:17px">题目详情 · {{ detail.qid }}</span>
          <NTag size="small" type="info" :bordered="false">{{ qTypeLabel(detail.qType) }}</NTag>
          <NTag size="small" :bordered="false">{{ detail.maxScore }} 分</NTag>
          <NTag size="tiny" :bordered="false" :type="(drillTag(detail.drillStatus).type as any)">{{ drillTag(detail.drillStatus).text }}</NTag>
        </div>
        <span v-else>题目详情</span>
      </template>

      <NSpin :show="loading">
        <div v-if="detail" style="padding-bottom: 60px">
          <!-- 顶部操作栏 -->
          <NSpace style="margin-bottom: 14px" align="center" :wrap="true">
            <NButton v-if="canWriteContent || (detail.scopeType === 'USER' && detail.uid === auth.user?.uid)" size="small" type="primary" @click="showEdit = true">
              <template #icon><span>✎</span></template>编辑题目
            </NButton>
            <FavoriteButton :question-id="Number(detail.id)" :starred="!!detail.myMeta?.starred" variant="button" @changed="onFavChanged" />
            <NButton size="small" secondary type="success" @click="showMoveBank = true">移至题库</NButton>
            <NButton v-if="canWriteContent" size="small" type="error" ghost @click="deleteThis">删除题目</NButton>
          </NSpace>

          <div style="display:flex; align-items:center; gap:8px; margin-bottom:14px; flex-wrap:wrap">
            <span class="muted-sm">标签（我的标签）：</span>
            <NSelect v-model:value="selectedTagIds" multiple filterable clearable size="small" :options="tagOptions" placeholder="选择我的标签（同类标签同色，不影响科目）" style="flex:1; min-width:220px" />
            <NButton size="small" tertiary type="primary" :loading="savingTags" :disabled="savingTags" @click="saveTags">保存标签</NButton>
            <NButton size="small" quaternary @click="showTagManage = true">管理标签</NButton>
          </div>

          <NModal v-model:show="showTagManage" preset="card" title="标签管理（我的标签）" style="width:min(920px,94vw)" :bordered="false">
            <TagManagePanel @changed="onTagManageChanged" />
          </NModal>

          <NTabs v-model:value="activeTab" type="line" animated>
            <NTabPane key="body" name="body" tab="题目与答案">
              <div class="sec-block">
                <div class="sec-h">题干</div>
                <MarkdownView :text="detail.stemMd" />
                <QuestionFigures :figures="detail.figures" />
              </div>

              <div v-if="normalizedOpts.length" class="sec-block">
                <div class="sec-h">选项</div>
                <div class="opt-list">
                  <div v-for="o in normalizedOpts" :key="o.label" class="opt-item" :class="{ correct: correctSet.has(o.label) }">
                    <span class="opt-badge">{{ o.label }}</span>
                    <OptionContent :text="o.text" :html="o.html" :img="o.img" compact />
                  </div>
                </div>
              </div>

              <div class="sec-block">
                <div class="sec-h">参考答案</div>
                <MarkdownView :text="detail.answerMd" />
              </div>

              <div class="sec-block">
                <div class="sec-h">文字解析</div>
                <MarkdownView :text="detail.analysisMd" />
              </div>

              <div class="sec-block">
                <div class="sec-h">章节与本题笔记</div>
                <div class="muted" style="font-size:13px">章节：{{ detail.chapterName || '—' }} · 板块：{{ detail.section || '—' }} · 满分：{{ detail.maxScore }}</div>
                <div style="margin-top:10px">
                  <div v-if="qNotes.length" style="display:flex; flex-direction:column; gap:8px">
                    <div v-for="n in qNotes" :key="n.id" style="border:1px solid var(--border-soft); border-radius:8px; padding:8px 10px; background:var(--paper-bg-soft)">
                      <div style="display:flex; align-items:center; gap:8px; flex-wrap:wrap; margin-bottom:4px">
                        <b style="font-size:13px; color:var(--brand)">{{ n.title }}</b>
                        <span v-if="(n.questionCount || 1) > 1" class="muted-sm">关联 {{ n.questionCount }} 题</span>
                        <NButton size="tiny" quaternary style="margin-left:auto" @click="emit('update:show', false); router.push({ path: '/notes', query: { open: String(n.id) } })">在笔记模块中编辑 →</NButton>
                      </div>
                      <MarkdownView :text="n.contentMd" compact />
                    </div>
                  </div>
                  <div v-else class="muted" style="font-size:13px; background:var(--paper-bg-soft); padding:8px 10px; border-radius:8px">这道题还没有笔记（笔记与题目绑定，可不限篇数，一篇也可关联多题）</div>
                  <NButton size="tiny" type="primary" secondary style="margin-top:8px" @click="emit('update:show', false); router.push({ path: '/notes', query: { newFor: String(detail.id), qid: detail.qid } })">+ 写一篇绑定本题的笔记</NButton>
                </div>
              </div>
            </NTabPane>

            <NTabPane key="records" name="records" tab="首刷与复现档案">
              <div class="sec-block">
                <div class="sec-h">首刷判卷档案（只读，二刷绝不覆盖）</div>
                <template v-if="detail.first?.graded || detail.answerRecord">
                  <NDescriptions label-placement="left" :column="2" bordered size="small">
                    <NDescriptionsItem label="得分">{{ detail.answerRecord?.got_score ?? detail.first?.score }} / {{ detail.answerRecord?.max_score ?? detail.maxScore }}</NDescriptionsItem>
                    <NDescriptionsItem label="是否正确">{{ (detail.answerRecord ? (detail.answerRecord.is_ok === 1 || detail.answerRecord.is_ok === true) : detail.first?.isOk) ? '正确' : '错误' }}</NDescriptionsItem>
                    <NDescriptionsItem label="首刷作答" :span="2">
                      <MarkdownView :text="String(detail.answerRecord?.user_answer ?? detail.first?.userAnswer ?? '')" compact />
                    </NDescriptionsItem>
                    <NDescriptionsItem label="判分时间" :span="2">{{ detail.answerRecord?.judged_at || detail.first?.gradedAt }}</NDescriptionsItem>
                  </NDescriptions>
                </template>
                <div v-else class="muted">尚未首刷判卷</div>
              </div>

              <div class="sec-block">
                <div class="sec-h">作答历史（首刷 / 研习 / 重刷 / 复现，逐次留档、不回写首刷档案）</div>
                <div v-if="detail.recentAttempts?.length" style="display:flex; flex-direction:column; gap:10px">
                  <NCard v-for="att in detail.recentAttempts" :key="att.id" size="small" :bordered="true">
                    <template #header>
                      <NSpace align="center" size="small">
                        <NTag size="tiny" :type="(drillTag(att.verdict).type as any)" :bordered="false">{{ drillTag(att.verdict).text }}</NTag>
                        <NTag size="tiny" :type="attemptSourceTagType(att.sourceLabel)" :bordered="false">{{ att.sourceLabel || '复现' }}</NTag>
                        <span class="muted-sm">{{ att.created_at }}</span>
                      </NSpace>
                    </template>
                    <MarkdownView v-if="att.content_md" :text="att.content_md" compact />
                    <div v-if="parseImgs(att.images_json).length" style="display:flex; flex-wrap:wrap; gap:8px; margin-top:8px">
                      <img v-for="(u, i) in parseImgs(att.images_json)" :key="i" :src="u" style="max-width:160px; max-height:120px; background:var(--img-paper); border-radius:6px; border:1px solid var(--border-soft)" />
                    </div>
                    <div v-if="att.ai_review_json" style="margin-top:8px">
                      <div class="muted-sm" style="margin-bottom:4px">AI 复核详情</div>
                      <pre style="font-size:12px; white-space:pre-wrap; margin:0; background:var(--paper-bg-soft); padding:8px; border-radius:6px">{{ fmtJson(att.ai_review_json) }}</pre>
                    </div>
                  </NCard>
                </div>
                <div v-else class="muted">暂无作答记录</div>
              </div>
            </NTabPane>

            <NTabPane key="mount" name="mount" tab="所属题库与挂载视图">
              <div class="sec-block">
                <div class="sec-h" style="display:flex; align-items:center; justify-content:space-between; gap:8px">
                <span>所属题库（题目是独立对象，不固定归属单一题库）</span>
                <NButton size="tiny" secondary :type="detail.myMeta?.inPool ? 'warning' : 'default'" @click="togglePool">
                  {{ detail.myMeta?.inPool ? '移出错题池' : '加入错题池' }}
                </NButton>
              </div>
                <div style="display:flex; flex-wrap:wrap; gap:8px">
                  <NTag v-for="b in detail.bankRefs" :key="b.id" type="info" :bordered="false" style="cursor:pointer" @click="emit('update:show', false); router.push({ path: '/bank-admin', query: { bankId: b.id } })">
                    {{ b.name }}
                  </NTag>
                  <span v-if="!detail.bankRefs?.length" class="muted">未直接归入题库成员表</span>
                </div>
              </div>

              <div class="sec-block">
                <div class="sec-h">覆盖该题的研习/复现视图</div>
                <div v-if="detail.mountedViews?.length" style="display:flex; flex-direction:column; gap:8px">
                  <div v-for="v in detail.mountedViews" :key="v.id" class="ver-row" style="cursor:pointer" @click="emit('update:show', false); router.push(`/view/${v.id}`)">
                    <span>{{ v.name }}</span>
                    <NTag size="tiny" :bordered="false" :type="v.directMount ? 'warning' : 'info'">{{ Number(v.directMount) ? '单题直挂' : '通过题库挂载' }}</NTag>
                  </div>
                </div>
                <div v-else class="muted">暂未挂载到任何视图</div>
              </div>

              <div class="sec-block">
                <div class="sec-h">出处小字备注</div>
                <div class="muted" style="font-size:13px">{{ detail.sourceNote || '—' }}</div>
              </div>
            </NTabPane>

            <NTabPane key="raw" name="raw" tab="全部原始字段">
              <div class="muted-sm" style="margin-bottom:8px">以下展示后端返回的全部字段与值（完整 JSON 结构，一字不漏）。</div>
              <div class="raw-table">
                <div v-for="[k, v] in allRawEntries" :key="k" class="raw-row">
                  <div class="raw-key">{{ k }}</div>
                  <pre class="raw-val">{{ fmtJson(v) }}</pre>
                </div>
              </div>
            </NTabPane>
          </NTabs>
        </div>
      </NSpin>

      <QuestionEditModal v-model:show="showEdit" :question="detail" @saved="loadDetail(); emit('changed')" />
      <MoveQuestionToBankModal
        v-model:show="showMoveBank"
        :question-ids="detail?.id ? [Number(detail.id)] : []"
        :question-banks="(detail?.bankRefs || []).map((b: any) => ({ id: b.id, name: b.name }))"
        @saved="loadDetail(); emit('changed')"
      />
    </NDrawerContent>
  </NDrawer>
</template>

<style scoped>
.sec-block { margin-bottom: 18px; padding: 14px 16px; border: 1px solid var(--border-soft); border-radius: 10px; background: var(--paper-card); }
.sec-h { font-weight: 600; font-size: 13.5px; color: var(--brand); margin-bottom: 10px; }
.opt-list { display: flex; flex-direction: column; gap: 8px; }
.opt-item { display: flex; gap: 10px; align-items: flex-start; padding: 8px 10px; border-radius: 8px; background: var(--paper-bg-soft); }
.opt-item.correct { background: rgba(44, 138, 107, 0.12); border: 1px solid rgba(44, 138, 107, 0.35); }
.opt-badge { width: 24px; height: 24px; border-radius: 50%; background: var(--paper-card); border: 1px solid var(--border-soft); display: inline-flex; align-items: center; justify-content: center; font-size: 12px; font-weight: 700; flex-shrink: 0; }
.ver-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 10px 12px; border: 1px solid var(--border-soft); border-radius: 8px; background: var(--paper-card); }
.raw-table { border: 1px solid var(--border-soft); border-radius: 8px; overflow: hidden; }
.raw-row { display: grid; grid-template-columns: 160px 1fr; border-bottom: 1px solid var(--border-soft); }
.raw-row:last-child { border-bottom: none; }
.raw-key { padding: 8px 10px; background: var(--paper-bg-soft); font-weight: 600; font-size: 12px; color: var(--brand); word-break: break-all; }
.raw-val { margin: 0; padding: 8px 10px; font-size: 12px; white-space: pre-wrap; word-break: break-all; max-height: 260px; overflow-y: auto; }
</style>

