<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NButton, NInput, NSpace, NEmpty, NSpin, NTag, NSwitch, useMessage } from 'naive-ui'
import { opsApi } from '@/api'
import MarkdownView from '@/components/MarkdownView.vue'
import MdEditor from '@/components/MdEditor.vue'
import AppIcon from '@/components/AppIcon.vue'
import { useDanger } from '@/composables/useDanger'

const message = useMessage()
const { plainConfirm } = useDanger()

const list = ref<any[]>([])
const loading = ref(false)
const selected = ref<any>(null)
const editing = ref(false)
const kw = ref('')

const form = ref<any>({ id: undefined, title: '', category: '默认分类', contentMd: '', pinned: false })

onMounted(loadList)

async function loadList() {
  loading.value = true
  try {
    list.value = await opsApi.kb()
    if (list.value.length && !selected.value) selectDoc(list.value[0])
  } finally { loading.value = false }
}

function selectDoc(d: any) {
  selected.value = d
  editing.value = false
  form.value = { id: d.id, title: d.title, category: d.category || '默认分类', contentMd: d.content_md || d.contentMd || '', pinned: !!d.pinned }
}

function newDoc() {
  selected.value = null
  editing.value = true
  form.value = { id: undefined, title: '', category: '默认分类', contentMd: '', pinned: false }
}

async function saveDoc() {
  if (!form.value.title.trim()) { message.warning('笔记标题不能为空'); return }
  const saved = await opsApi.saveKb({ ...form.value, content_md: form.value.contentMd })
  message.success('笔记已保存')
  await loadList()
  selectDoc(saved || list.value.find(x => x.id === form.value.id) || list.value[0])
}

function deleteDoc(d: any) {
  plainConfirm('删除这篇笔记？', `确定删除笔记「${d.title}」吗？删除后不可恢复。`, async () => {
    await opsApi.deleteKb(d.id)
    selected.value = null
    await loadList()
  }, '删除笔记')
}
</script>

<template>
  <div class="page-wrap" style="height: calc(100vh - 58px); display:flex; flex-direction:column; padding-bottom:20px">
    <div class="page-head" style="margin-bottom:14px">
      <div>
        <h1 class="page-title">知识库与笔记</h1>
        <div class="page-subtitle">笔记式 Markdown 写作 · 公式与图片穿插 · 分类整理</div>
      </div>
      <NButton type="primary" @click="newDoc">
        <template #icon><AppIcon name="Plus" :size="15" /></template>新建笔记
      </NButton>
    </div>

    <div class="paper-card kb-wrap">
      <aside class="kb-side">
        <div style="padding:10px; border-bottom:1px solid var(--border-soft)">
          <NInput v-model:value="kw" size="small" placeholder="搜索标题或正文…" clearable />
        </div>
        <div class="kb-list">
          <div v-for="d in list.filter(x => !kw || x.title.includes(kw) || (x.content_md || '').includes(kw))" :key="d.id" class="kb-item" :class="{ active: selected?.id === d.id }" @click="selectDoc(d)">
            <div style="font-weight:600; font-size:13px; color:var(--ink-primary)">
              <span v-if="d.pinned" style="color:var(--accent); margin-right:4px">📌</span>{{ d.title }}
            </div>
            <div class="muted-sm" style="margin-top:4px">{{ d.category }} · {{ String(d.updated_at || '').slice(0, 10) }}</div>
          </div>
        </div>
      </aside>

      <section class="kb-main">
        <template v-if="selected || editing">
          <div class="kb-toolbar">
            <NSpace align="center">
              <NTag v-if="form.category" size="small" :bordered="false" type="info">{{ form.category }}</NTag>
              <span class="muted-sm" v-if="!editing">更新于 {{ selected?.updated_at }}</span>
            </NSpace>
            <NSpace size="small">
              <NButton v-if="!editing" size="small" type="primary" secondary @click="editing = true">编辑笔记</NButton>
              <NButton v-if="editing && selected" size="small" @click="editing = false">取消编辑</NButton>
              <NButton v-if="selected" size="small" type="error" quaternary @click="deleteDoc(selected)">删除</NButton>
            </NSpace>
          </div>

          <div v-if="!editing" class="kb-preview">
            <h2 style="font-family:var(--font-serif); margin-top:0">{{ selected?.title }}</h2>
            <MarkdownView :text="selected?.content_md || ''" />
          </div>

          <div v-else style="padding: 16px; overflow-y:auto; height: calc(100% - 50px)">
            <div style="display:grid; grid-template-columns: 2fr 1fr auto; gap:10px; margin-bottom:12px; align-items:center">
              <NInput v-model:value="form.title" placeholder="笔记标题" />
              <NInput v-model:value="form.category" placeholder="分类（如 操作系统 / 英语作文）" />
              <label style="display:flex; align-items:center; gap:6px; font-size:12.5px"><NSwitch v-model:value="form.pinned" size="small" />置顶</label>
            </div>
            <MdEditor v-model="form.contentMd" height="430px" />
            <div style="margin-top:12px; display:flex; justify-content:flex-end; gap:8px">
              <NButton @click="editing = false">取消</NButton>
              <NButton type="primary" @click="saveDoc">保存笔记</NButton>
            </div>
          </div>
        </template>
        <NEmpty v-else description="选择左侧笔记阅读，或点击右上角「新建笔记」开始记录" style="margin-top:80px" />
      </section>
    </div>
  </div>
</template>

<style scoped>
.kb-wrap { flex: 1; min-height: 0; display: grid; grid-template-columns: 280px 1fr; overflow: hidden; }
.kb-side { border-right: 1px solid var(--border-soft); display: flex; flex-direction: column; min-height: 0; }
.kb-list { flex: 1; overflow-y: auto; padding: 8px; }
.kb-item { padding: 10px 12px; border-radius: 8px; cursor: pointer; margin-bottom: 4px; }
.kb-item:hover { background: var(--paper-bg-soft); }
.kb-item.active { background: var(--brand-soft); border: 1px solid var(--brand-border); }
.kb-main { display: flex; flex-direction: column; min-height: 0; }
.kb-toolbar { display: flex; justify-content: space-between; align-items: center; padding: 10px 18px; border-bottom: 1px solid var(--border-soft); }
.kb-preview { padding: 20px 28px; overflow-y: auto; height: calc(100% - 50px); }
</style>
