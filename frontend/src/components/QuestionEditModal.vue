<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { NModal, NForm, NFormItem, NInput, NInputNumber, NSelect, NSwitch, NTabs, NTabPane, NButton, NSpace, NTag, NCard, NGrid, NGridItem, NCheckboxGroup, NCheckbox, useMessage } from 'naive-ui'
import { questionApi, bankApi } from '@/api'
import type { Bank, QuestionItem, TagCategory, TagItem } from '@/types'
import MdEditor from './MdEditor.vue'
import MarkdownView from './MarkdownView.vue'

const props = defineProps<{ show: boolean; question?: QuestionItem | null; defaultBankId?: number | null }>()
const emit = defineEmits<{ (e: 'update:show', v: boolean): void; (e: 'saved'): void }>()
const message = useMessage()

const saving = ref(false)
const loadingTags = ref(false)
const banks = ref<Bank[]>([])
const categories = ref<TagCategory[]>([])
const allTags = ref<TagItem[]>([])

const form = ref<any>(emptyForm())

function emptyForm() {
  return {
    qid: '',
    qType: 'choice',
    section: '',
    part: '',
    subNo: '',
    chapterName: '',
    bookName: '',
    maxScore: 2,
    stemMd: '',
    optsText: ['', '', '', ''] as string[],
    answerMd: '',
    analysisMd: '',
    sourceNote: '',
    tagIds: [] as number[],
    bankIds: [] as number[],
    metaText: '{}',
    modulesText: '{}',
    figuresText: '[]',
    figuresShow: false,
  }
}

watch(() => props.show, async (v) => {
  if (!v) return
  await Promise.all([loadBanksAndTags(), initForm()])
})

async function loadBanksAndTags() {
  loadingTags.value = true
  try {
    const [bRes, tRes] = await Promise.all([bankApi.list(), questionApi.tagList()])
    banks.value = bRes.banks || []
    categories.value = tRes.categories || []
    allTags.value = tRes.tags || []
  } finally { loadingTags.value = false }
}

async function initForm() {
  const q = props.question
  const f = emptyForm()
  if (q) {
    f.qid = q.qid || ''
    f.qType = q.qType || 'choice'
    f.section = q.section || ''
    f.part = q.part || ''
    f.subNo = q.subNo || ''
    f.chapterName = q.chapterName || ''
    f.bookName = q.bookName || ''
    f.maxScore = q.maxScore ?? 2
    f.stemMd = q.stemMd || ''
    f.optsText = (q.opts || []).map(o => (typeof o === 'string' ? o : (o?.text ?? o?.label ?? JSON.stringify(o))))
    if (!f.optsText.length) f.optsText = ['', '', '', '']
    f.answerMd = q.answerMd || ''
    f.analysisMd = q.analysisMd || ''
    f.sourceNote = q.sourceNote || ''
    f.tagIds = (q.tags || []).map(t => t.id)
    f.bankIds = (q.bankRefs || []).map(b => b.id)
    f.metaText = JSON.stringify(q.meta ?? {}, null, 2)
    f.modulesText = JSON.stringify(q.modules ?? {}, null, 2)
    f.figuresText = JSON.stringify(q.figures ?? [], null, 2)
  } else if (props.defaultBankId) {
    f.bankIds = [props.defaultBankId]
  }
  form.value = f
}

const qTypeOptions = [
  { label: '选择题', value: 'choice' },
  { label: '填空题', value: 'fill' },
  { label: '主观/综合题', value: 'essay' },
]
const bankOptions = computed(() => banks.value.map(b => ({ label: `${b.name}${b.kind === 'WRONG' ? '（错题库）' : b.kind === 'PAPER' ? '（试卷）' : ''}`, value: b.id })))
const groupedTagOptions = computed(() => {
  const map: Record<string, { label: string; options: any[] }> = {}
  for (const cat of categories.value) map[cat.id] = { label: cat.name, options: [] }
  for (const t of allTags.value) {
    const g = map[t.categoryId] || (map[0] = { label: '其它标签', options: [] })
    g.options.push({ label: t.name, value: t.id })
  }
  return Object.values(map).filter(g => g.options.length)
})

function normalizeOpt(o: any) {
  return typeof o === 'string' ? o : (o?.text ?? o?.label ?? String(o ?? ''))
}

async function save() {
  if (!form.value.stemMd.trim()) {
    message.warning('题干不能为空，请填写 Markdown 题干内容')
    return
  }
  let meta: any = {}, modules: any = {}, figures: any = []
  try {
    meta = JSON.parse(form.value.metaText || '{}')
    modules = JSON.parse(form.value.modulesText || '[]')
    figures = JSON.parse(form.value.figuresText || '[]')
  } catch (e: any) {
    message.error('JSON 字段格式有误，请检查 meta / modules / figures 是否是合法 JSON')
    return
  }
  saving.value = true
  try {
    const payload: any = {
      qid: form.value.qid || undefined,
      qType: form.value.qType,
      section: form.value.section || null,
      part: form.value.part || null,
      subNo: form.value.subNo || null,
      chapterName: form.value.chapterName || null,
      bookName: form.value.bookName || null,
      maxScore: form.value.maxScore,
      stemMd: form.value.stemMd,
      opts: form.value.optsText.map((s: string) => s.trim()).filter(Boolean),
      answerMd: form.value.answerMd,
      analysisMd: form.value.analysisMd,
      sourceNote: form.value.sourceNote || null,
      meta,
      modules,
      figures,
      tagIds: form.value.tagIds,
      bankIds: form.value.bankIds,
    }
    if (props.question?.id) {
      await questionApi.update(props.question.id, payload)
      message.success('题目已保存，版本号已递增')
    } else {
      const created: any = await questionApi.create(payload)
      message.success('新题目已创建并加入所选题库')
    }
    emit('update:show', false)
    emit('saved')
  } catch {
    // 拦截器已提示
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <NModal :show="show" preset="card" :title="question ? `编辑题目 · ${question.qid}` : '新建题目'" style="width: min(1220px, 96vw)" :bordered="false" @update:show="(v: boolean) => emit('update:show', v)">
    <div class="edit-modal-body">
      <NTabs type="line" animated>
        <NTabPane name="base" tab="基本信息与选项">
          <NForm label-placement="top">
            <NGrid :cols="4" :x-gap="14">
              <NGridItem>
                <NFormItem label="题目编号 qid（留空自动生成）">
                  <NInput v-model:value="form.qid" placeholder="如 2009-1 或自定义编码" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem label="题型">
                  <NSelect v-model:value="form.qType" :options="qTypeOptions" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem label="满分">
                  <NInputNumber v-model:value="form.maxScore" :min="0.5" :step="1" style="width:100%" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem label="所属章节">
                  <NInput v-model:value="form.chapterName" placeholder="如 数据结构-栈与队列" />
                </NFormItem>
              </NGridItem>
            </NGrid>
            <NGrid :cols="4" :x-gap="14">
              <NGridItem>
                <NFormItem label="大题板块 section">
                  <NInput v-model:value="form.section" placeholder="如 单项选择题 / 综合题" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem label="分部 part">
                  <NInput v-model:value="form.part" placeholder="可选" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem label="小题号 subNo">
                  <NInput v-model:value="form.subNo" placeholder="可选" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem label="参考教材 bookName">
                  <NInput v-model:value="form.bookName" placeholder="可选" />
                </NFormItem>
              </NGridItem>
            </NGrid>

            <NFormItem label="选择题选项（每行一个选项文本，无需手写 A/B/C/D 前缀，系统按顺序自动标号）">
              <div style="width:100%; display:flex; flex-direction:column; gap:8px">
                <div v-for="(_, idx) in form.optsText" :key="idx" style="display:flex; gap:8px; align-items:center">
                  <NTag size="small" :bordered="false" style="width:26px; justify-content:center">{{ String.fromCharCode(65 + idx) }}</NTag>
                  <NInput v-model:value="form.optsText[idx]" :placeholder="`选项 ${String.fromCharCode(65 + idx)} 内容（支持公式如 $O(n)$）`" />
                  <NButton quaternary circle type="error" size="small" title="移除选项" @click="form.optsText.splice(idx, 1)">
                    <template #icon><span style="font-size:16px">×</span></template>
                  </NButton>
                </div>
                <NButton size="small" dashed style="width:160px" @click="form.optsText.push('')">+ 增加选项</NButton>
              </div>
            </NFormItem>

            <NFormItem label="所属标签（同类标签同色）">
              <NSelect v-model:value="form.tagIds" multiple filterable :options="groupedTagOptions" placeholder="选择题目标签" />
            </NFormItem>
            <NFormItem label="加入哪些题库（跨题库自由选择）">
              <NSelect v-model:value="form.bankIds" multiple filterable :options="bankOptions" placeholder="选择一个或多个子题库" />
            </NFormItem>
            <NFormItem label="原卷出处备注（仅作次级小字备注，不作为分类）">
              <NInput v-model:value="form.sourceNote" placeholder="可选，例如：2009 年统考第 1 题" />
            </NFormItem>
          </NForm>
        </NTabPane>

        <NTabPane name="stem" tab="题干 Markdown">
          <div class="md-hint muted">支持图片按钮上传、直接 Ctrl+V 粘贴截图、拖拽图片/SVG 到任意光标位置，实现多图与多 SVG 任意位置穿插。</div>
          <MdEditor v-model="form.stemMd" height="440px" placeholder="输入题干 Markdown…" />
        </NTabPane>

        <NTabPane name="answer" tab="参考答案 Markdown">
          <MdEditor v-model="form.answerMd" height="360px" placeholder="输入标准答案 Markdown（选择题填选项字母如 B）…" />
        </NTabPane>

        <NTabPane name="analysis" tab="解析 Markdown">
          <MdEditor v-model="form.analysisMd" height="440px" placeholder="输入详细解析 Markdown…" />
        </NTabPane>

        <NTabPane name="meta" tab="扩展字段 JSON">
          <NForm label-placement="top">
            <NFormItem label="个人/元数据 meta（JSON 对象）">
              <NInput v-model:value="form.metaText" type="textarea" rows="4" style="font-family:monospace" />
            </NFormItem>
            <NFormItem label="自定义模块 modules（JSON 对象或数组）">
              <NInput v-model:value="form.modulesText" type="textarea" rows="5" style="font-family:monospace" />
            </NFormItem>
            <NFormItem label="独立附图 figures（JSON 数组，用于附加结构化图示记录）">
              <NInput v-model:value="form.figuresText" type="textarea" rows="4" style="font-family:monospace" />
            </NFormItem>
          </NForm>
        </NTabPane>
      </NTabs>
    </div>
    <template #footer>
      <NSpace justify="space-between" align="center">
        <span class="muted-sm">提示：编辑保存后 qrev 版本号自动 +1，首刷档案与复现历史不受影响。</span>
        <NSpace>
          <NButton @click="emit('update:show', false)">取消</NButton>
          <NButton type="primary" :loading="saving" @click="save">保存题目</NButton>
        </NSpace>
      </NSpace>
    </template>
  </NModal>
</template>

<style scoped>
.edit-modal-body { max-height: 74vh; overflow-y: auto; padding-right: 6px; }
.md-hint { font-size: 12px; margin-bottom: 8px; }
</style>
