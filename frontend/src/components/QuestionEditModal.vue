<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { NModal, NForm, NFormItem, NInput, NInputNumber, NSelect, NSwitch, NTabs, NTabPane, NButton, NSpace, NTag, NCard, NGrid, NGridItem, NCheckboxGroup, NCheckbox, useMessage } from 'naive-ui'
import { questionApi, bankApi, opsApi } from '@/api'
import type { Bank, BankGroup, QuestionItem, TagCategory, TagItem } from '@/types'
import { groupBankOptions, bankOptionFilter } from '@/utils/bankOptions'
import MdEditor from './MdEditor.vue'
import MarkdownView from './MarkdownView.vue'
import { optionLetter } from '@/utils/questionOptions'
import { SUBJECT_CODE_OPTIONS, refreshDictCatalog } from '@/utils/subjectScope'
import { renderSubjectOption } from '@/utils/subjectRender'
import { QTYPE_OPTIONS } from '@/utils/questionOptions'


const props = defineProps<{ show: boolean; question?: QuestionItem | null; defaultBankId?: number | null }>()
const emit = defineEmits<{ (e: 'update:show', v: boolean): void; (e: 'saved'): void }>()
const message = useMessage()

const saving = ref(false)
const loadingTags = ref(false)
const banks = ref<Bank[]>([])
const bankGroups = ref<BankGroup[]>([])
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
    subjectCode: '',
    maxScore: 2,
    stemMd: '',
    optsText: ['', '', '', ''] as string[],
    optsMeta: [null, null, null, null] as any[],
    answerMd: '',
    analysisMd: '',
    sourceNote: '',
    tagIds: [] as number[],
    bankId: null as number | null,
    metaText: '{}',
    modulesText: '{}',
    figuresText: '[]',
    figuresShow: false,
  }
}

watch(() => props.show, async (v) => {
  if (!v) return
  await Promise.all([refreshDictCatalog(true), refreshDictCatalog(true), loadBanksAndTags(), initForm()])
})

onMounted(() => { refreshDictCatalog(true); refreshDictCatalog(true) })

async function loadBanksAndTags() {
  loadingTags.value = true
  try {
    const [bRes, tRes] = await Promise.all([bankApi.list(), questionApi.tagList()])
    banks.value = bRes.banks || []
    bankGroups.value = bRes.groups || []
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
    f.subjectCode = q.subjectCode || ''
    f.maxScore = q.maxScore ?? 2
    f.stemMd = q.stemMd || ''
    const rawOpts = Array.isArray(q.opts) ? q.opts : []
    f.optsText = rawOpts.map(o => (typeof o === 'string' ? o : (o?.text ?? o?.t ?? '')))
    f.optsMeta = rawOpts.map(o => (o && typeof o === 'object') ? { orig: { ...o }, html: String(o.h ?? o.html ?? ''), img: String(o.img ?? o.image ?? ''), showRich: false } : { orig: null, html: '', img: '', showRich: false })
    if (!f.optsText.length) { f.optsText = ['', '', '', '']; f.optsMeta = [null, null, null, null].map(() => ({ orig: null, html: '', img: '', showRich: false })) }
    f.answerMd = q.answerMd || ''
    f.analysisMd = q.analysisMd || ''
    f.sourceNote = q.sourceNote || ''
    f.tagIds = (q.tags || []).map(t => t.id)
    f.bankId = q.bankRefs && q.bankRefs.length ? q.bankRefs[0].id : null
    f.metaText = JSON.stringify(q.meta ?? {}, null, 2)
    f.modulesText = JSON.stringify(q.modules ?? {}, null, 2)
    f.figuresText = JSON.stringify(q.figures ?? [], null, 2)
  } else if (props.defaultBankId) {
    f.bankId = props.defaultBankId
  }
  form.value = f
}

const qTypeOptions = computed(() => QTYPE_OPTIONS.map(o => ({ label: o.value === 'choice' ? '选择题（单选）' : o.label, value: o.value })))

function newOptMeta() { return { orig: null, html: '', img: '', showRich: false } }
function addOpt() { form.value.optsText.push(''); form.value.optsMeta.push(newOptMeta()) }
function removeOpt(idx: number) { form.value.optsText.splice(idx, 1); form.value.optsMeta.splice(idx, 1) }
async function uploadOptImg(idx: number) {
  const input = document.createElement('input')
  input.type = 'file'
  input.accept = 'image/*,.svg'
  input.onchange = async () => {
    const f = input.files?.[0]
    if (!f) return
    try {
      const r: any = await opsApi.upload(f, 'option')
      if (r?.url) { form.value.optsMeta[idx].img = r.url; form.value.optsMeta[idx].showRich = true }
    } catch {}
  }
  input.click()
}

function buildOptionPayload(): any[] {
  const out: any[] = []
  form.value.optsText.forEach((s: string, idx: number) => {
    const meta = form.value.optsMeta[idx] || newOptMeta()
    const text = (s || '').trim()
    const html = (meta.html || '').trim()
    const img = (meta.img || '').trim()
    if (!text && !html && !img) return
    if (!html && !img && (!meta.orig || typeof meta.orig === 'string')) { out.push(text); return }
    const orig = (meta.orig && typeof meta.orig === 'object') ? meta.orig : {}
    const obj: any = { ...orig }
    const useTStyle = ('t' in orig || 'h' in orig) && !('text' in orig)
    if (useTStyle) {
      obj.t = text
      delete obj.text
      if (html) obj.h = html; else if ('h' in obj) delete obj.h
    } else {
      obj.text = text
      delete obj.t
      if (html) obj.h = html; else if ('h' in obj) delete obj.h
    }
    if (img) obj.img = img; else if ('img' in obj) delete obj.img
    if (!obj.label || !/^[A-Za-z]$/.test(String(obj.label))) delete obj.label
    out.push(obj)
  })
  return out
}
const bankOptions = computed(() => groupBankOptions(
  banks.value.filter((b: any) => b.scopeType === 'USER' && b.kind !== 'WRONG'),
  bankGroups.value,
))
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
      subjectCode: form.value.subjectCode || null,
      maxScore: form.value.maxScore,
      stemMd: form.value.stemMd,
      opts: buildOptionPayload(),
      answerMd: form.value.answerMd,
      analysisMd: form.value.analysisMd,
      sourceNote: form.value.sourceNote || null,
      meta,
      modules,
      figures,
      tagIds: form.value.tagIds,
      bankIds: form.value.bankId ? [form.value.bankId] : [],
    }
    if (props.question?.id) {
      await questionApi.update(props.question.id, payload)
      message.success('题目已保存，版本号已递增')
    } else {
      const created: any = await questionApi.create(payload)
      message.success(form.value.bankId ? '新题目已创建并加入所选题库' : '新题目已创建，暂归「未分库」')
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
        <NTabPane key="base" name="base" tab="基本信息与选项">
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
            <NFormItem label="所属科目（subjectCode，与空间环境变量 scope 同一口径）" style="max-width: 420px">
              <NSelect
                v-model:value="form.subjectCode"
                :options="SUBJECT_CODE_OPTIONS as any"
                :render-label="renderSubjectOption"
                clearable
                placeholder="留空则按参考教材 / 题号自动识别"
              />
            </NFormItem>

            <NFormItem label="选择题 / 多选题选项（按顺序自动标号 A–Z；支持保留与编辑富选项 HTML/SVG、配图，不会丢失原对象字段）">
              <div style="width:100%; display:flex; flex-direction:column; gap:8px">
                <div v-for="(_, idx) in form.optsText" :key="idx" style="padding:8px; border:1px solid var(--border-soft); border-radius:8px; display:flex; flex-direction:column; gap:6px">
                  <div style="display:flex; gap:8px; align-items:center">
                    <NTag size="small" :bordered="false" style="min-width:26px; justify-content:center">{{ optionLetter(idx) }}</NTag>
                    <NInput v-model:value="form.optsText[idx]" :placeholder="`选项 ${optionLetter(idx)} 内容（支持公式如 $O(n)$）`" />
                    <NButton size="tiny" quaternary :type="(form.optsMeta[idx]?.html || form.optsMeta[idx]?.img) ? 'primary' : 'default'" @click="form.optsMeta[idx].showRich = !form.optsMeta[idx].showRich">富选项/图</NButton>
                    <NButton quaternary circle type="error" size="small" title="移除选项" @click="removeOpt(idx)">
                      <span style="font-size:16px">×</span>
                    </NButton>
                  </div>
                  <div v-if="form.optsMeta[idx]?.showRich || form.optsMeta[idx]?.html || form.optsMeta[idx]?.img" style="display:grid; grid-template-columns:1fr 1fr auto; gap:6px; align-items:center; padding-left:34px">
                    <NInput v-model:value="form.optsMeta[idx].html" size="small" placeholder="可选 HTML/SVG（存为 h 字段，如图形选项）" />
                    <NInput v-model:value="form.optsMeta[idx].img" size="small" placeholder="可选配图 URL（img 字段）" />
                    <NButton size="tiny" secondary @click="uploadOptImg(idx)">上传配图</NButton>
                  </div>
                </div>
                <NButton size="small" dashed style="width:180px" @click="addOpt">+ 增加选项</NButton>
              </div>
            </NFormItem>

            <NFormItem label="标签（我的标签，同类标签同色）">
              <NSelect v-model:value="form.tagIds" multiple filterable clearable :options="groupedTagOptions" placeholder="选择我的标签（在「标签管理」中新建自己的标签）" />
            </NFormItem>
            <NFormItem label="所属普通题库（单选；不选则归「未分库」）">
              <NSelect
                v-model:value="form.bankId"
                clearable
                filterable
                :filter="bankOptionFilter"
                :options="bankOptions"
                placeholder="搜索并选择一个所属普通题库；错题状态由作答/错题池决定，不在此处勾选"
              />
            </NFormItem>
            <NFormItem label="原卷出处备注（仅作次级小字备注，不作为分类）">
              <NInput v-model:value="form.sourceNote" placeholder="可选，例如：2009 年统考第 1 题" />
            </NFormItem>
          </NForm>
        </NTabPane>

        <NTabPane key="stem" name="stem" tab="题干 Markdown">
          <div class="md-hint muted">支持图片按钮上传、直接 Ctrl+V 粘贴截图、拖拽图片/SVG 到任意光标位置，实现多图与多 SVG 任意位置穿插。</div>
          <MdEditor v-model="form.stemMd" height="440px" placeholder="输入题干 Markdown…" />
        </NTabPane>

        <NTabPane key="answer" name="answer" tab="参考答案 Markdown">
          <MdEditor v-model="form.answerMd" height="360px" placeholder="输入标准答案 Markdown（选择题填选项字母如 B）…" />
        </NTabPane>

        <NTabPane key="analysis" name="analysis" tab="解析 Markdown">
          <MdEditor v-model="form.analysisMd" height="440px" placeholder="输入详细解析 Markdown…" />
        </NTabPane>

        <NTabPane key="meta" name="meta" tab="扩展字段 JSON">
          <NForm label-placement="top">
            <NFormItem label="个人/元数据 meta（JSON 对象；exam 为真题来源白名单键）">
              <NInput v-model:value="form.metaText" type="textarea" rows="4" style="font-family:monospace"
                      placeholder='例如 {"exam":{"year":2013,"kind":"PAST"}}（kind 取 PAST 真题 / PREDICT 预测卷 / MOCK 模拟卷；真题走势只认 exam 键，其余键不外传）' />
            </NFormItem>
            <NFormItem label="自定义模块 modules（JSON 对象或数组）">
              <NInput v-model:value="form.modulesText" type="textarea" rows="5" style="font-family:monospace" />
            </NFormItem>
            <NFormItem label="独立附图 figures（JSON 数组 [{url 或 svg/html, caption}]，保存后将在题干下方结构化渲染）">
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

