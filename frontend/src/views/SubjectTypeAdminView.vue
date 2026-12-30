<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  NAlert, NButton, NCard, NForm, NFormItem, NInput, NInputNumber, NModal, NSpace, NTable, useMessage,
} from 'naive-ui'
import AppColorPicker from '@/components/AppColorPicker.vue'
import SubjectTag from '@/components/SubjectTag.vue'
import { normalizeHexColor, SEMANTIC_TAG_HEX } from '@/utils/colorPalette'
import { dictApi } from '@/api'
import { refreshDictCatalog } from '@/utils/subjectScope'
const message = useMessage()


const loading = ref(false)
let loadSeq = 0
const subjects = ref<any[]>([])
const subjectKw = ref('')

const showSubjectModal = ref(false)
const editingSubject = ref(false)
const subjectSaving = ref(false)
const subjectForm = ref<{ code: string; name: string; tagType: string; sortOrder: number }>({
  code: '', name: '', tagType: SEMANTIC_TAG_HEX.info, sortOrder: 100,
})

const deleteReasonTarget = ref<any | null>(null)
const pendingDelete = ref<any | null>(null)
const deleting = ref(false)


const filteredSubjects = computed(() => {
  const kw = subjectKw.value.trim().toLowerCase()
  if (!kw) return subjects.value
  return subjects.value.filter(r => String(r.name || '').toLowerCase().includes(kw) || String(r.code || '').toLowerCase().includes(kw))
})


async function loadSubjects() {
  const seq = ++loadSeq
  loading.value = true
  try {
    const rows = await dictApi.subjectsManage()
    if (seq !== loadSeq) return
    subjects.value = Array.isArray(rows) ? rows : []
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function openCreateSubject() {
  editingSubject.value = false
  const maxSort = subjects.value.reduce((m, r) => Math.max(m, Number(r.sortOrder || 0)), 100)
  subjectForm.value = { code: '', name: '', tagType: SEMANTIC_TAG_HEX.info, sortOrder: maxSort + 10 }
  showSubjectModal.value = true
}

function openEditSubject(row: any) {
  editingSubject.value = true
  subjectForm.value = {
    code: String(row.code || ''),
    name: String(row.name || ''),
    tagType: normalizeHexColor(row.tagType),
    sortOrder: Number(row.sortOrder || 100),
  }
  showSubjectModal.value = true
}

async function saveSubject() {
  if (subjectSaving.value) return
  const name = subjectForm.value.name.trim()
  if (!name) { message.warning('请填写科目名称'); return }
  subjectSaving.value = true
  try {
    const payload = {
      name,
      tagType: subjectForm.value.tagType,
      sortOrder: subjectForm.value.sortOrder,
    }
    if (editingSubject.value) await dictApi.updateSubject(subjectForm.value.code, payload)
    else await dictApi.createSubject(payload)
    message.success(editingSubject.value ? '科目已更新' : '已新建我的科目')
    showSubjectModal.value = false
    await Promise.all([loadSubjects(), refreshDictCatalog(true)])
  } catch {
    // 错误提示由 API 客户端统一弹出
  } finally {
    subjectSaving.value = false
  }
}

function clickDelete(row: any) {
  if (!row.canDelete || (Array.isArray(row.deleteBlockReasons) && row.deleteBlockReasons.length)) {
    deleteReasonTarget.value = { ...row, title: '该科目暂不能删除' }
    return
  }
  pendingDelete.value = row
}

function confirmDeleteSubject() {
  if (!pendingDelete.value || deleting.value) return
  doDelete(pendingDelete.value)
}

async function doDelete(row: any) {
  if (deleting.value) return
  deleting.value = true
  try {
    await dictApi.deleteSubject(String(row.code))
    pendingDelete.value = null
    message.success(`科目「${row.name}」已删除`)
    await Promise.all([loadSubjects(), refreshDictCatalog(true)])
  } catch (err: any) {
    pendingDelete.value = null
    await loadSubjects()
    const msg = String(err?.message || '删除失败')
    const fresh = subjects.value.find(r => String(r.code) === String(row.code))
    if (fresh && Array.isArray(fresh.deleteBlockReasons) && fresh.deleteBlockReasons.length) {
      deleteReasonTarget.value = { ...fresh, title: '该科目不能删除' }
    } else {
      deleteReasonTarget.value = { name: row.name, title: '删除失败', deleteBlockReasons: [msg] }
    }
  } finally {
    deleting.value = false
  }
}

onMounted(() => { loadSubjects() })
</script>

<template>
  <div class="subj-page">
    <div class="tab-body">
      <NCard>
        <div class="toolbar">
          <div>
            <h2 class="title">我的科目</h2>
            <div class="sub">每个账号拥有独立科目命名空间；初始科目只是本地模板，无内置不可删特权。共享引入时按科目名称匹配已有科目，找不到则自动新建本地科目。</div>
          </div>
          <NSpace :size="8">
            <NInput v-model:value="subjectKw" size="small" clearable placeholder="搜索科目名称 / 代码" style="width: 210px" />
            <NButton size="small" secondary :loading="loading" @click="loadSubjects">刷新</NButton>
            <NButton size="small" type="primary" @click="openCreateSubject">新建我的科目</NButton>
          </NSpace>
        </div>

        <NAlert type="info" :bordered="false" style="margin: 12px 0">
          题型固定为四种：选择题（choice）、多选题（multi）、填空题（fill）、解答/综合题（essay），不开放自定义代码。内置 204 或科目名称含「英语」时，英语主观题自动按官方档次判分（无需手动设置）。引入共享包时按科目名称匹配本地科目，本地没有则自动新建。
        </NAlert>

        <NTable size="small" :bordered="false" striped :loading="loading">
          <thead>
            <tr>
              <th style="width: 240px">科目</th>
              <th>科目代码</th>

              <th style="width: 150px">引用计数</th>
              <th style="width: 80px">排序</th>
              <th style="width: 150px">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in filteredSubjects" :key="row.code">
              <td>
                <NSpace align="center" :size="8">
                  <SubjectTag :tag-type="row.tagType" size="small">{{ row.name }}</SubjectTag>
                </NSpace>
              </td>
              <td><code class="code-text">{{ row.code }}</code></td>

              <td :title="`当前账号可见的该科目题目数；空间引用含公共空间。其中本人本地题 ${row.localQuestionCount || 0} 道、本人空间 ${row.mySpaceCount || 0} 个`">
                <span>{{ row.questionCount || 0 }} 题</span>
                <span v-if="row.spaceCount" class="muted" style="margin-left:6px">· {{ row.spaceCount }} 空间</span>
              </td>
              <td>{{ row.sortOrder }}</td>
              <td>
                <NSpace :size="6">
                  <NButton size="tiny" secondary @click="openEditSubject(row)">编辑</NButton>
                  <NButton size="tiny" secondary type="error" @click="clickDelete(row)">删除</NButton>
                </NSpace>
              </td>
            </tr>
            <tr v-if="!filteredSubjects.length && !loading">
              <td colspan="5" class="empty-cell">暂无科目，点击右上角「新建我的科目」创建。</td>
            </tr>
          </tbody>
        </NTable>
      </NCard>
    </div>


    <!-- 新建 / 编辑我的科目 -->
    <NModal v-model:show="showSubjectModal" preset="card" :style="{ width: '520px' }" :title="editingSubject ? '编辑我的科目' : '新建我的科目'" :mask-closable="false">
      <NForm label-placement="left" label-width="92">
        <NFormItem label="科目名称" required>
          <NInput v-model:value="subjectForm.name" maxlength="60" show-count placeholder="例如：英语（二）、操作系统专题" />
        </NFormItem>
        <NFormItem label="标签颜色">
          <NSpace align="center" :size="12">
            <AppColorPicker v-model:value="subjectForm.tagType" />
            <SubjectTag :tag-type="subjectForm.tagType" size="small">{{ subjectForm.name.trim() || '标签预览' }}</SubjectTag>
          </NSpace>
        </NFormItem>

        <NFormItem label="排序号">
          <NInputNumber v-model:value="subjectForm.sortOrder" :min="0" :max="99999" style="width: 100%" />
        </NFormItem>
        <NFormItem v-if="editingSubject" label="科目代码">
          <NInput :value="subjectForm.code" disabled />
        </NFormItem>
      </NForm>
      <div class="muted" style="font-size:12px; line-height:1.6">说明：代码由系统自动生成且创建后不可改，用于题目与空间范围引用；引入共享包时按「科目名称」匹配本地已有科目。</div>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="subjectSaving" @click="showSubjectModal = false">取消</NButton>
          <NButton type="primary" :loading="subjectSaving" :disabled="subjectSaving" @click="saveSubject">保存</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 删除二次确认弹窗（取消绝不发请求） -->
    <NModal :show="!!pendingDelete" preset="card" :style="{ width: '460px' }" title="确认删除我的科目" :mask-closable="false" @update:show="(v: boolean) => { if (!v) pendingDelete = null }">
      <p style="margin:0 0 8px">确定删除科目 <b>「{{ pendingDelete?.name }}」</b>（{{ pendingDelete?.code }}）吗？</p>
      <p class="muted" style="font-size:12px; margin:0">该科目当前没有你的本地题目或本人空间引用。删除后不可恢复，需要你手动重新创建。</p>
      <p v-if="pendingDelete?.otherSpaceRefs?.length" class="muted" style="font-size:12px; margin:8px 0 0; line-height:1.6">
        注：以下公共/共享空间也引用了此科目代码（{{ pendingDelete.otherSpaceRefs.join('、') }}），删除你的科目不会影响这些空间与已挂号题目。
      </p>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="deleting" @click="pendingDelete = null">取消</NButton>
          <NButton type="error" :loading="deleting" :disabled="deleting" @click="confirmDeleteSubject">确认删除</NButton>
        </NSpace>
      </template>
    </NModal>

    <!-- 不可删理由弹窗（按需弹出，不占用表格列宽） -->
    <NModal :show="!!deleteReasonTarget" preset="card" :style="{ width: '540px' }" :title="deleteReasonTarget?.title || '不能删除该科目'" @update:show="(v: boolean) => { if (!v) deleteReasonTarget = null }">
      <div style="margin-bottom: 8px">科目：<b>{{ deleteReasonTarget?.name }}</b> <code class="code-text">{{ deleteReasonTarget?.code }}</code></div>
      <NAlert type="warning" :bordered="false" title="存在以下占用，请先处理后再删除：">
        <ul style="margin: 6px 0 0; padding-left: 20px; line-height: 1.8">
          <li v-for="(r, i) in (deleteReasonTarget?.deleteBlockReasons || [])" :key="i">{{ r }}</li>
        </ul>
      </NAlert>
      <div class="muted" style="font-size:12px; margin-top:10px">如需快速处理绑定题目，可前往「题库管理」筛选科目后批量改科目；空间范围请到对应空间的设置中修改。</div>
      <template #footer>
        <NSpace justify="end">
          <NButton @click="deleteReasonTarget = null">知道了</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.subj-page { padding: 4px 0 20px; }
.tab-body { margin-top: 12px; }
.toolbar { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; flex-wrap: wrap; }
.title { margin: 0 0 6px; font-size: 18px; }
.sub { font-size: 12px; color: var(--n-text-color-disabled, #888); max-width: 760px; line-height: 1.6; }
.muted { color: var(--n-text-color-disabled, #888); font-size: 12px; }
.code-text { font-size: 12px; opacity: 0.85; }
.empty-cell { text-align: center; padding: 28px 0; color: #999; }
</style>

