<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { NModal, NForm, NFormItem, NInput, NSelect, NButton, NSpace, NAlert, NTag, useMessage } from 'naive-ui'
import { viewApi, sysApi } from '@/api'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import { SYSTEM_PAGE_OPTIONS } from '@/utils/viewScope'
import { envFromSubsystem } from '@/utils/spaceEnv'

const FN_PREFIX = 'fn:'
const FN_ICON_MAP: Record<string, string> = {
  'bank-admin': 'Database', 'subject-type-admin': 'Tag', drill: 'RotateCcw', stats: 'ChartColumn',
  my: 'Home', kpmap: 'Compass', knowledge: 'BookOpen', 'judge-log': 'ListChecks', views: 'Layers',
}
const FN_DEFAULT_KEYS = ['drill', 'judge-log', 'kpmap', 'my', 'stats', 'bank-admin', 'knowledge', 'views']

const props = defineProps<{
  show: boolean
  presetView?: any | null
  presetSubId?: number | null
  presetParentId?: number | null
}>()
const emit = defineEmits<{
  (e: 'update:show', val: boolean): void
  (e: 'saved', menu: any): void
}>()

const message = useMessage()
const app = useAppStore()
const auth = useAuthStore()

const views = ref<any[]>([])
const saving = ref(false)
const form = ref<any>({ viewId: null, subsystemId: null, parentId: null, title: '', icon: 'LayoutGrid' })

function canWriteSpace(sid?: number | null): boolean {
  if (auth.hasPerm('system:admin')) return true
  if (!sid) return false
  const s = (app.subsystems || []).find((x: any) => Number(x.id) === Number(sid))
  const uid = auth.user?.uid
  return !!uid && !!s && !!s.uid && String(s.uid) === String(uid)
}
const hasMenuPerm = computed(() => canWriteSpace(form.value.subsystemId))

/** 需要/支持空间 scope 环境变量的核心功能视图，在挂载弹窗中置顶成组展示 */
const fnItems = computed(() => {
  const byVal = new Map(SYSTEM_PAGE_OPTIONS.map(o => [o.value, o.label]))
  const keys = [...FN_DEFAULT_KEYS]
  const preferred = keys.map(k => ({ label: byVal.get(k) || k, value: FN_PREFIX + k, key: k })).filter(x => x.label)
  const rest = SYSTEM_PAGE_OPTIONS.filter(o => !keys.includes(o.value)).map(o => ({ label: o.label, value: FN_PREFIX + o.value, key: o.value }))
  return [...preferred, ...rest]
})

const viewOptions = computed<any[]>(() => {
  const groups: any[] = []
  groups.push({
    type: 'group', key: '__grp_sys_fn',
    label: '系统功能视图（吃空间环境变量 scope 等，同一视图在不同空间不同作用）',
    children: fnItems.value.map(o => ({ label: `${o.label} · 功能页`, value: o.value })),
  })
  if (views.value.length) {
    groups.push({
      type: 'group', key: '__grp_paper_views',
      label: '研习卷视图（固定题单）',
      children: views.value.map(v => ({ label: `${v.name} · 研习卷 (#${v.id})`, value: Number(v.id) })),
    })
  }
  return groups
})

const selectedFnKey = computed<string>(() => {
  const val = String(form.value.viewId || '')
  return val.startsWith(FN_PREFIX) ? val.slice(FN_PREFIX.length) : ''
})

const subsystemOptions = computed(() => app.subsystems.filter((s: any) => canWriteSpace(Number(s.id))).map(s => ({ label: s.name, value: Number(s.id) })))

/** 当前所选视图已经挂在哪些菜单下（菜单只是快捷方式，同一视图允许多处挂载）。 */
const existingMounts = computed<string[]>(() => {
  const fnKey = selectedFnKey.value
  const v = fnKey ? null : views.value.find(x => Number(x.id) === Number(form.value.viewId))
  if (!fnKey && !v) return []
  const out: string[] = []
  for (const m of app.flatMenus || []) {
    if (m.nodeType === 'GROUP') continue
    const cfg = m.config && typeof m.config === 'object' ? m.config : (m.configJson && typeof m.configJson === 'object' ? m.configJson : {})
    const match = fnKey
      ? m.viewKey === fnKey
      : (m.viewKey && v && (m.viewKey === v.viewKey || String(m.viewKey) === String(v.id))) || Number(cfg?.viewId || 0) === Number(v.id)
    if (!match) continue
    const sname = (app.subsystems || []).find((s: any) => Number(s.id) === Number(m.subsystemId))?.name || `空间#${m.subsystemId}`
    out.push(`${sname} / ${m.title}${m.hidden ? '（隐藏）' : ''}`)
  }
  return out
})

const parentOptions = computed(() => {
  const sid = form.value.subsystemId
  if (!sid) return [{ label: '请先选择菜单目标空间', value: -1, disabled: true }]
  const inSpace = (app.flatMenus || []).filter((m: any) => Number(m.subsystemId) === Number(sid) && m.nodeType === 'GROUP')
  const byId = new Map<number, any>(inSpace.map((m: any) => [Number(m.id), m]))
  const depthOf = (m: any) => {
    let d = 0; let p = m.parentId != null ? byId.get(Number(m.parentId)) : null
    while (p && d < 20) { d++; p = p.parentId != null ? byId.get(Number(p.parentId)) : null }
    return d
  }
  const sorted = [...inSpace].sort((a: any, b: any) => depthOf(a) - depthOf(b) || Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id))
  return [
    { label: '（空间根级：直接挂在该空间下）', value: null },
    ...sorted.map((m: any) => ({ label: `${depthOf(m) ? '　'.repeat(depthOf(m)) + '└ ' : ''}${m.title}`, value: Number(m.id) })),
  ]
})

watch(() => props.show, async (v) => {
  if (!v) return
  await app.loadNav(true)
  try { views.value = await viewApi.list() || [] } catch { views.value = [] }
  const pv = props.presetView
  const defSub = props.presetSubId != null
    ? Number(props.presetSubId)
    : (pv?.subsystemId != null ? Number(pv.subsystemId) : (app.activeSubsystemId || app.subsystems[0]?.id || null))
  const defaultPid = props.presetParentId != null ? Number(props.presetParentId) : null
  form.value = {
    viewId: pv ? Number(pv.id) : (views.value[0]?.id != null ? Number(views.value[0].id) : null),
    subsystemId: defSub,
    parentId: defaultPid,
    title: pv?.name || '',
    icon: pv?.icon || 'LayoutGrid',
  }
  if (defSub && !canWriteSpace(defSub)) form.value.subsystemId = subsystemOptions.value[0]?.value ?? null
  if (!form.value.title && form.value.viewId) fillFromView(form.value.viewId)
})

function fillFromView(val: number | string) {
  const sval = String(val || '')
  if (sval.startsWith(FN_PREFIX)) {
    const k = sval.slice(FN_PREFIX.length)
    const item = fnItems.value.find(x => x.key === k)
    form.value.title = item?.label || k
    form.value.icon = FN_ICON_MAP[k] || 'LayoutGrid'
    return
  }
  const v = views.value.find(x => Number(x.id) === Number(val))
  if (!v) return
  form.value.title = v.name
  form.value.icon = v.icon || 'LayoutGrid'
  if (!form.value.subsystemId && v.subsystemId) form.value.subsystemId = Number(v.subsystemId)
}

async function save() {
  const fnKey = selectedFnKey.value
  const v = fnKey ? null : views.value.find(x => Number(x.id) === Number(form.value.viewId))
  if (!fnKey && !v) { message.warning('请选择一个要挂载的视图'); return }
  if (!form.value.subsystemId) { message.warning('请选择菜单挂到哪个空间'); return }
  if (!form.value.title?.trim()) { message.warning('菜单标题不能为空'); return }
  if (!hasMenuPerm.value) { message.warning('你只有权限在自己可管理的空间中添加菜单，请切换目标空间'); return }
  saving.value = true
  try {
    const sibs = (app.flatMenus || []).filter((m: any) =>
      Number(m.subsystemId) === Number(form.value.subsystemId)
      && (m.parentId == null ? null : Number(m.parentId)) === form.value.parentId,
    )
    const maxOrd = sibs.reduce((acc: number, m: any) => Math.max(acc, Number(m.sortOrder || 0)), 0)
    const body: any = {
      subsystemId: Number(form.value.subsystemId),
      parentId: form.value.parentId,
      title: form.value.title.trim(),
      icon: form.value.icon || 'LayoutGrid',
      viewKey: fnKey || v!.viewKey,
      nodeType: 'PAGE',
      hidden: false,
      sortOrder: maxOrd + 10,
      configJson: fnKey
        ? { source: 'view-mount-menu', systemPage: true }
        : { source: 'view-mount-menu', viewId: Number(v!.id) },
    }
    await sysApi.createMenu(body)
    await app.loadNav(true)
    if (fnKey) {
      const targetSub = app.subsystems.find((s: any) => Number(s.id) === Number(form.value.subsystemId))
      const env = envFromSubsystem(targetSub)
      const needsScope = ['drill', 'judge-log', 'math-log', 'kpmap', 'my', 'stats'].includes(fnKey)
      message.success(
        `已把功能视图「${form.value.title.trim()}」挂到菜单` +
        (needsScope ? (env.scope ? `，将按本空间环境变量 scope=${env.scope} 生效` : '（当前空间未配置 scope 变量，默认显示全部科目；可在空间设置里添加 scope=302/408）') : ''),
        { duration: needsScope && !env.scope ? 5500 : 3000 },
      )
    } else {
      message.success(`已把「${v!.name}」挂到菜单，左侧导航已实时生效`)
    }
    emit('saved', body)
    emit('update:show', false)
  } catch (e: any) {
    message.error(e?.message || '挂载到菜单失败')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <NModal :show="show" preset="card" title="挂载视图到菜单" style="width:min(520px, 92vw)" :bordered="false" @update:show="v => emit('update:show', v)">
    <NAlert v-if="!hasMenuPerm" type="warning" :bordered="false" style="margin-bottom:12px">当前所选空间不可由你写入：请选择你自己的私人空间（公共空间仅管理员可改）。</NAlert>
    <NForm label-placement="top">
      <NFormItem label="挂载的视图（系统功能视图 / 研习卷视图）">
        <NSelect
          :value="form.viewId"
          :options="viewOptions"
          filterable
          :disabled="!!presetView"
          placeholder="搜索并选择功能视图或研习卷视图"
          @update:value="(id: number | string) => { form.viewId = id; fillFromView(id) }"
        />
      </NFormItem>
      <div style="display:grid; grid-template-columns:1fr 1fr; gap:12px">
        <NFormItem label="菜单挂到哪个空间（目标空间）" :feedback="'菜单入口将出现在该空间的左侧菜单里；只是快捷方式指向，不改变视图本身的归属'">
          <NSelect v-model:value="form.subsystemId" :options="subsystemOptions" />
        </NFormItem>
        <NFormItem label="父级分组（仅分组目录可作为父级，默认挂空间根级）">
          <NSelect v-model:value="form.parentId" :options="parentOptions" filterable />
        </NFormItem>
      </div>
      <div style="display:grid; grid-template-columns:1fr 160px; gap:12px">
        <NFormItem label="菜单显示标题">
          <NInput v-model:value="form.title" maxlength="60" />
        </NFormItem>
        <NFormItem label="图标名">
          <NInput v-model:value="form.icon" placeholder="LayoutGrid" />
        </NFormItem>
      </div>
      <NAlert type="info" :bordered="false" style="margin-bottom:12px">
        <div v-if="selectedFnKey" style="line-height:1.65; font-size:12.5px">
          你选的是<b>系统功能视图</b>：它本身不写死科目范围，进入哪个空间就读哪个空间的<b>环境变量</b>（如 <b>scope=302</b> 数学（二）或 <b>scope=408</b>，URL 显式参数优先）。把同一个功能视图挂进不同空间，就会自动呈现不同科目作用。删除菜单只撤掉入口。
        </div>
        <div v-else style="line-height:1.65; font-size:12.5px">
          菜单只是指向研习卷的<b>快捷方式</b>：可以挂到任意空间、同一视图也可以挂多个入口。若当前空间配置了环境变量 <b>viewId</b> 或 <b>mode</b>，还会按空间变量覆盖目标视图或默认标签页。删除菜单只会撤掉入口，不会删除视图或题目。
        </div>
        <div v-if="existingMounts.length" style="margin-top:8px">
          <div style="font-size:12px; color:var(--ink-secondary); margin-bottom:4px">该视图当前已有 {{ existingMounts.length }} 个菜单入口：</div>
          <NSpace size="small" wrap>
            <NTag v-for="(t, i) in existingMounts" :key="i" size="tiny" type="info" :bordered="false">{{ t }}</NTag>
          </NSpace>
        </div>
      </NAlert>
    </NForm>
    <template #footer>
      <NSpace justify="end">
        <NButton @click="emit('update:show', false)">取消</NButton>
        <NButton type="primary" :loading="saving" :disabled="!hasMenuPerm" @click="save">确认挂到菜单</NButton>
      </NSpace>
    </template>
  </NModal>
</template>
