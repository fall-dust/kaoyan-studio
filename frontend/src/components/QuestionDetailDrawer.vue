<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { NDrawer, NDrawerContent, NTag, NButton, NSpace, NTabs, NTabPane, NDescriptions, NDescriptionsItem, NSpin, NEmpty, NSelect, NInput, NCard, NAlert, NPopconfirm, NCheckboxGroup, NCheckbox, useMessage } from 'naive-ui'
import { questionApi, aiApi, studyApi } from '@/api'
import type { QuestionItem, TagItem } from '@/types'
import MarkdownView from './MarkdownView.vue'
import QuestionEditModal from './QuestionEditModal.vue'
import { useDanger, refreshTick } from '@/composables/useDanger'
import { useAppStore } from '@/stores/app'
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

const allTags = ref<TagItem[]>([])
const tagCategories = ref<any[]>([])
const selectedTagIds = ref<number[]>([])
const savingTags = ref(false)
const editingPersonalNote = ref(false)
const personalNote = ref('')

watch(() => [props.show, props.questionId] as const, async ([show, id]) => {
  if (show && id) {
    await loadDetail()
  }
}, { immediate: true })

async function loadDetail() {
  if (!props.questionId) return
  loading.value = true
  try {
    const [d, t] = await Promise.all([questionApi.detail(props.questionId), questionApi.tagList().catch(() => ({ categories: [], tags: [] }))])
    detail.value = d
    allTags.value = t.tags || []
    tagCategories.value = t.categories || []
    selectedTagIds.value = (d.tags || []).map(x => x.id)
    personalNote.value = d.myMeta?.personalNote || ''
  } finally {
    loading.value = false
  }
}

watch(refreshTick, () => {
  if (props.show && props.questionId && !detail.value) loadDetail()
})

const tagOptions = computed(() => allTags.value.map(t => ({ label: t.name, value: t.id, color: t.color })))

const normalizedOpts = computed(() => {
  const opts = detail.value?.opts || []
  return opts.map((o: any, i: number) => ({
    label: String.fromCharCode(65 + i),
    text: typeof o === 'string' ? o : (o?.text ?? o?.label ?? JSON.stringify(o)),
  }))
})

const correctLetter = computed(() => {
  const a = (detail.value?.answerMd || '').trim().replace(/^[A-Z]?[:：\s]*/i, '').toUpperCase()
  const m = a.match(/^[A-Z]/)
  return m ? m[0] : ''
})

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
  if (!detail.value) return
  savingTags.value = true
  try {
    await questionApi.tags(detail.value.id, selectedTagIds.value)
    message.success('标签已更新')
    await loadDetail()
    emit('changed')
  } finally { savingTags.value = false }
}

async function toggleStar() {
  if (!detail.value) return
  await questionApi.meta(detail.value.id, { starred: !detail.value.myMeta?.starred })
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

async function saveNote() {
  if (!detail.value) return
  await questionApi.meta(detail.value.id, { personalNote: personalNote.value })
  editingPersonalNote.value = false
  message.success('个人备注已保存')
  await loadDetail()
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

async function activateAiVersion(vid: number) {
  if (!detail.value) return
  await aiApi.activateVersion(detail.value.id, vid)
  message.success('已切换生效 AI 解析版本')
  await loadDetail()
}

const appStore = useAppStore()

async function applyAiVersion(vid: number, selectedOnly = false) {
  if (!detail.value) return
  let body: any = { setActive: true }
  if (selectedOnly && selectedAiVersion.value) {
    const indices = selectedBlockIndices.value
    if (!indices.length) { message.warning('请先勾选要回填的模块'); return }
    body = { indices, syncAnalysis: true, setActive: true }
  }
  const r: any = await aiApi.applyVersion(detail.value.id, vid, body)
  message.success(`已将 ${r?.appliedModules || ''} 个 AI 模块回填到题目字段（不动题干，qrev 已更新）`)
  await loadDetail()
  emit('changed')
}

const selectedAiVersion = ref<any>(null)
const selectedBlockIndices = ref<number[]>([])
function blockText(b: any) {
  return String(b?.content ?? b?.html ?? b?.markdown ?? b?.text ?? '').trim()
}
async function viewAiVersionDetail(v: any) {
  const d = await aiApi.versionDetail(v.id)
  selectedAiVersion.value = { ...d, _vid: v.id }
  selectedBlockIndices.value = (d?.blocks || []).map((_: any, i: number) => i)
}
function deleteAiVersion(v: any) {
  dangerConfirm('AI_VERSION_DELETE', { versionId: v.id }, {
    title: `删除 AI 版本 #${v.id}（${v.label || v.version_code || ''}）？`,
    onDone: async () => {
      if (selectedAiVersion.value?._vid === v.id) selectedAiVersion.value = null
      await loadDetail()
      emit('changed')
      await appStore.refreshUndo()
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
            <NButton size="small" secondary :type="detail.myMeta?.starred ? 'warning' : 'default'" @click="toggleStar">
              {{ detail.myMeta?.starred ? '★ 已加星' : '☆ 加星收藏' }}
            </NButton>
            <NButton size="small" secondary :type="detail.myMeta?.inPool ? 'error' : 'success'" @click="togglePool">
              {{ detail.myMeta?.inPool ? '移出错题池' : '加入错题池' }}
            </NButton>
            <NButton v-if="canWriteContent" size="small" type="error" ghost @click="deleteThis">删除题目</NButton>
          </NSpace>

          <div style="display:flex; align-items:center; gap:8px; margin-bottom:14px; flex-wrap:wrap">
            <span class="muted-sm">标签：</span>
            <NSelect v-if="canWriteContent" v-model:value="selectedTagIds" multiple size="small" :options="tagOptions" placeholder="给题目打标签（同类同色）" style="flex:1; min-width:220px" />
            <NButton v-if="canWriteContent" size="small" tertiary :loading="savingTags" @click="saveTags">保存标签</NButton>
            <span v-for="t in detail.tags" :key="t.id" class="tag-chip" :style="{ background: (t.color || '#224d48') + '20', color: t.color || 'var(--brand)' }">{{ t.name }}</span>
          </div>

          <NTabs v-model:value="activeTab" type="line" animated>
            <NTabPane name="body" tab="题目与答案">
              <div class="sec-block">
                <div class="sec-h">题干</div>
                <MarkdownView :text="detail.stemMd" />
              </div>

              <div v-if="normalizedOpts.length" class="sec-block">
                <div class="sec-h">选项</div>
                <div class="opt-list">
                  <div v-for="o in normalizedOpts" :key="o.label" class="opt-item" :class="{ correct: o.label === correctLetter }">
                    <span class="opt-badge">{{ o.label }}</span>
                    <MarkdownView :text="o.text" compact style="flex:1" />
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
                <div class="sec-h">章节与个人备注</div>
                <div class="muted" style="font-size:13px">章节：{{ detail.chapterName || '—' }} · 板块：{{ detail.section || '—' }} · 满分：{{ detail.maxScore }}</div>
                <div style="margin-top:8px">
                  <template v-if="!editingPersonalNote">
                    <div style="font-size:13px; background:var(--paper-bg-soft); padding:8px 10px; border-radius:8px">{{ personalNote || '（暂无个人备注，点击右侧编辑添加）' }}</div>
                    <NButton size="tiny" quaternary style="margin-top:4px" @click="editingPersonalNote = true">编辑备注</NButton>
                  </template>
                  <template v-else>
                    <NInput v-model:value="personalNote" type="textarea" rows="2" placeholder="写下这道题的易错点或个人心得" />
                    <NSpace style="margin-top:6px">
                      <NButton size="tiny" type="primary" @click="saveNote">保存</NButton>
                      <NButton size="tiny" @click="editingPersonalNote = false">取消</NButton>
                    </NSpace>
                  </template>
                </div>
              </div>
            </NTabPane>

            <NTabPane name="ai" tab="AI 解析版本">
              <div v-if="detail.activeAiVersion" class="sec-block">
                <div class="sec-h">
                  当前生效 AI 解析 · {{ detail.activeAiVersion.version_code || detail.activeAiVersion.label }}
                  <span class="muted-sm" style="font-weight:400; margin-left:8px">{{ detail.activeAiVersion.model }}</span>
                </div>
                <div v-for="(b, idx) in (detail.activeAiVersion.blocks || [])" :key="idx" style="margin-bottom:12px">
                  <div v-if="b.title" style="font-weight:600; font-size:13.5px; color:var(--brand); margin-bottom:4px">{{ b.title }}</div>
                  <MarkdownView :text="b.content || b.markdown || b.text || ''" />
                </div>
              </div>
              <NEmpty v-else description="该题暂无生效 AI 解析版本" size="small" style="margin:14px 0" />

              <div class="sec-h">历史版本（{{ detail.aiVersions?.length || 0 }} 个）</div>
              <div v-if="detail.aiVersions?.length" style="display:flex; flex-direction:column; gap:8px">
                <div v-for="v in detail.aiVersions" :key="v.id" class="ver-row">
                  <div style="flex:1">
                    <div style="font-size:13px; font-weight:600">
                      {{ v.label || v.version_code }}
                      <NTag v-if="v.is_active === 1 || v.is_active === true" size="tiny" type="success" :bordered="false" style="margin-left:6px">生效中</NTag>
                    </div>
                    <div class="muted-sm">{{ v.model }} · {{ v.created_at }}</div>
                  </div>
                  <NSpace size="small">
                    <NButton size="tiny" quaternary @click="viewAiVersionDetail(v)">{{ canWriteContent ? '预览并勾选模块' : '预览模块' }}</NButton>
                    <template v-if="canWriteContent">
                      <NButton v-if="!(v.is_active === 1 || v.is_active === true)" size="tiny" secondary @click="activateAiVersion(v.id)">设为生效</NButton>
                      <NButton size="tiny" tertiary type="primary" @click="applyAiVersion(v.id)">全量回填</NButton>
                      <NButton size="tiny" quaternary type="error" @click="deleteAiVersion(v)">删除</NButton>
                    </template>
                  </NSpace>
                </div>
              </div>
              <div v-if="selectedAiVersion" style="margin-top:12px; padding:12px; background:var(--paper-bg-soft); border-radius:8px">
                <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom:10px; flex-wrap:wrap; gap:8px">
                  <strong>版本 #{{ selectedAiVersion.id || selectedAiVersion._vid }} {{ canWriteContent ? '模块预览（勾选后部分回填）' : '模块预览（只读）' }}</strong>
                  <NSpace size="small">
                    <NButton v-if="canWriteContent" size="tiny" type="primary" :disabled="!selectedBlockIndices.length" @click="applyAiVersion(selectedAiVersion.id || selectedAiVersion._vid, true)">回填勾选模块（{{ selectedBlockIndices.length }}）</NButton>
                    <NButton size="tiny" quaternary @click="selectedAiVersion = null">关闭</NButton>
                  </NSpace>
                </div>
                <NCheckboxGroup v-if="canWriteContent" v-model:value="selectedBlockIndices">
                  <div v-for="(b, idx) in (selectedAiVersion.blocks || [])" :key="idx" style="margin-bottom:12px; padding:8px 10px; background:var(--paper-card); border-radius:6px; border:1px solid var(--border-soft)">
                    <NCheckbox :value="idx">
                      <span style="font-weight:600; font-size:13px; color:var(--brand)">{{ b.title || ('模块 ' + (idx + 1)) }}</span>
                    </NCheckbox>
                    <MarkdownView :text="blockText(b)" compact />
                  </div>
                </NCheckboxGroup>
                <template v-else>
                  <div v-for="(b, idx) in (selectedAiVersion.blocks || [])" :key="idx" style="margin-bottom:12px; padding:8px 10px; background:var(--paper-card); border-radius:6px; border:1px solid var(--border-soft)">
                    <div style="font-weight:600; font-size:13px; color:var(--brand); margin-bottom:4px">{{ b.title || ('模块 ' + (idx + 1)) }}</div>
                    <MarkdownView :text="blockText(b)" compact />
                  </div>
                </template>
              </div>
            </NTabPane>

            <NTabPane name="records" tab="首刷与复现档案">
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
                <div class="sec-h">复现历史与复核结论（仅保留在复现池历史，不回写首刷）</div>
                <div v-if="detail.recentAttempts?.length" style="display:flex; flex-direction:column; gap:10px">
                  <NCard v-for="att in detail.recentAttempts" :key="att.id" size="small" :bordered="true">
                    <template #header>
                      <NSpace align="center" size="small">
                        <NTag size="tiny" :type="(drillTag(att.verdict).type as any)" :bordered="false">{{ drillTag(att.verdict).text }}</NTag>
                        <span class="muted-sm">{{ att.created_at }}</span>
                      </NSpace>
                    </template>
                    <MarkdownView v-if="att.content_md" :text="att.content_md" compact />
                    <div v-if="parseImgs(att.images_json).length" style="display:flex; flex-wrap:wrap; gap:8px; margin-top:8px">
                      <img v-for="(u, i) in parseImgs(att.images_json)" :key="i" :src="u" style="max-width:160px; max-height:120px; background:#fff; border-radius:6px; border:1px solid var(--border-soft)" />
                    </div>
                    <div v-if="att.ai_review_json" style="margin-top:8px">
                      <div class="muted-sm" style="margin-bottom:4px">AI 复核详情</div>
                      <pre style="font-size:12px; white-space:pre-wrap; margin:0; background:var(--paper-bg-soft); padding:8px; border-radius:6px">{{ fmtJson(att.ai_review_json) }}</pre>
                    </div>
                  </NCard>
                </div>
                <div v-else class="muted">暂无复现作答记录</div>
              </div>
            </NTabPane>

            <NTabPane name="mount" tab="所属题库与挂载视图">
              <div class="sec-block">
                <div class="sec-h">所属题库（题目是独立对象，不固定归属单一题库）</div>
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

            <NTabPane name="raw" tab="全部原始字段">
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
