<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { NModal, NForm, NFormItem, NInput, NSelect, NButton, NSpace, NAlert, NTag, useMessage } from 'naive-ui'
import SegmentedSlider from '@/components/SegmentedSlider.vue'
import { viewApi, sysApi } from '@/api'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import { SYSTEM_PAGE_OPTIONS } from '@/utils/viewScope'
import { envFromSubsystem } from '@/utils/spaceEnv'
import IconPicker from '@/components/IconPicker.vue'

const FN_PREFIX = 'fn:'
const FN_ICON_MAP: Record<string, string> = {
  'bank-admin': 'Database', 'subject-type-admin': 'Tag', drill: 'RotateCcw', stats: 'ChartColumn',
  my: 'Home', kpmap: 'Compass', 'judge-log': 'ListChecks', views: 'Layers',
}
const FN_DEFAULT_KEYS = ['drill', 'judge-log', 'kpmap', 'my', 'stats', 'bank-admin', 'views']

type MountScope = 'SYSTEM' | 'USER'
const props = defineProps<{
  show: boolean
  presetView?: any | null
  presetSubId?: number | null
  presetParentId?: number | null
  presetScopeType?: MountScope | null
}>()
const emit = defineEmits<{
  (e: 'update:show', val: boolean): void
  (e: 'saved', menu: any): void
}>()

const message = useMessage()
const app = useAppStore()
const auth = useAuthStore()

function makeMountRequestId(): string {
  let id = ''
  try { id = (globalThis as any).crypto?.randomUUID?.() || '' } catch { id = '' }
  return id || `mr-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
}
function scopeOfMenu(m: any): MountScope {
  return m?.scopeType === 'USER' ? 'USER' : 'SYSTEM'
}

const views = ref<any[]>([])
const saving = ref(false)
const form = ref<any>({ viewId: null, subsystemId: null, parentId: null, scopeType: 'USER', title: '', icon: 'LayoutGrid', mountRequestId: '' })

function canWriteSpace(sid?: number | null): boolean {
  if (!sid) return false
  const s = (app.subsystems || []).find((x: any) => Number(x.id) === Number(sid))
  if (!s) return false
  // 与后端 canWriteSpace 同口径：公共空间仅管理员可写；私人空间只归 uid 本人（管理员也不例外）
  if (String(s.visibility) === 'PUBLIC') return auth.hasPerm('system:admin')
  const uid = auth.user?.uid
  return !!uid && !!s.uid && String(s.uid) === String(uid)
}
const canUseLibrary = computed(() => auth.hasPerm('library:own') || auth.hasPerm('content:write') || auth.hasPerm('system:admin'))
const hasMenuPerm = computed(() => {
  if (!form.value.subsystemId) return false
  return form.value.scopeType === 'USER' ? canUseLibrary.value : canWriteSpace(form.value.subsystemId)
})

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

// 所有可见空间都能选；不可写空间的公共骨架不可改，但个人菜单层可挂
const subsystemOptions = computed(() => (app.subsystems || []).map(s => ({
  label: canWriteSpace(Number(s.id)) ? s.name : `${s.name}（公共 · 可挂我的菜单）`,
  value: Number(s.id),
})))

const scopeLayerOptions = computed(() => {
  const list = [{ label: '个人菜单（仅我自己可见）', value: 'USER' as MountScope }]
  if (canWriteSpace(form.value.subsystemId)) list.unshift({ label: '公共空间骨架（对空间可见者公开）', value: 'SYSTEM' as MountScope })
  return list
})
// 滑块里用短文案（完整说明在下方提示区）
const scopeLayerItems = computed(() => scopeLayerOptions.value.map(o => ({
  value: o.value,
  label: o.value === 'USER' ? '我的个人菜单' : '公共骨架',
})))

/** 当前所选视图已经挂在哪些菜单下（只含调用方可见菜单；菜单只是快捷方式，同一视图允许多处挂载）。 */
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
    const mineTag = scopeOfMenu(m) === 'USER' ? ' · 我的' : ''
    out.push(`${sname} / ${m.title}${mineTag}${m.hidden ? '（隐藏）' : ''}`)
  }
  return out
})

const parentOptions = computed(() => {
  const sid = form.value.subsystemId
  const isUser = form.value.scopeType === 'USER'
  const rootLabel = isUser ? '（空间根级：排在公共菜单之后）' : '（空间根级：公共菜单区）'
  if (!sid) return [{ label: '请先选择菜单目标空间', value: -1, disabled: true }]
  const inSpace = (app.flatMenus || []).filter((m: any) =>
    Number(m.subsystemId) === Number(sid)
    && m.nodeType === 'GROUP'
    && (isUser ? (scopeOfMenu(m) === 'USER' && String(m.uid || '') === String(auth.user?.uid || '')) : scopeOfMenu(m) === 'SYSTEM'),
  )
  const byId = new Map<number, any>(inSpace.map((m: any) => [Number(m.id), m]))
  const depthOf = (m: any) => {
    let d = 0; let p = m.parentId != null ? byId.get(Number(m.parentId)) : null
    while (p && d < 20) { d++; p = p.parentId != null ? byId.get(Number(p.parentId)) : null }
    return d
  }
  const sorted = [...inSpace].sort((a: any, b: any) => depthOf(a) - depthOf(b) || Number(a.sortOrder || 0) - Number(b.sortOrder || 0) || Number(a.id) - Number(b.id))
  return [
    { label: rootLabel, value: null },
    ...sorted.map((m: any) => ({ label: `${depthOf(m) ? '　'.repeat(depthOf(m)) + '└ ' : ''}${m.title}`, value: Number(m.id) })),
  ]
})

function normalizeParentForLayer() {
  const ok = parentOptions.value.some(o => (o.value ?? null) === (form.value.parentId == null ? null : Number(form.value.parentId)))
  if (!ok) form.value.parentId = null
}

watch(() => form.value.subsystemId, (sid) => {
  if (sid && !canWriteSpace(Number(sid))) form.value.scopeType = 'USER'
  normalizeParentForLayer()
})
watch(() => form.value.scopeType, () => normalizeParentForLayer())

watch(() => props.show, async (v) => {
  if (!v) return
  await app.loadNav(true)
  try { views.value = await viewApi.list() || [] } catch { views.value = [] }
  const pv = props.presetView
  const defSub = props.presetSubId != null
    ? Number(props.presetSubId)
    : (pv?.subsystemId != null ? Number(pv.subsystemId) : (app.activeSubsystemId || app.subsystems[0]?.id || null))
  const defaultPid = props.presetParentId != null ? Number(props.presetParentId) : null
  let scopeType: MountScope = canWriteSpace(defSub) ? 'SYSTEM' : 'USER'
  if (props.presetScopeType) scopeType = props.presetScopeType
  else if (defaultPid != null) {
    const p = (app.flatMenus || []).find((m: any) => Number(m.id) === defaultPid)
    if (p && scopeOfMenu(p) === 'USER') scopeType = 'USER'
  }
  if (!canWriteSpace(defSub)) scopeType = 'USER'
  form.value = {
    viewId: pv ? Number(pv.id) : (views.value[0]?.id != null ? Number(views.value[0].id) : null),
    subsystemId: defSub,
    parentId: defaultPid,
    scopeType,
    title: pv?.name || '',
    icon: pv?.icon || 'LayoutGrid',
    mountRequestId: makeMountRequestId(),
  }
  normalizeParentForLayer()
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
}

async function save() {
  if (saving.value) return // 同步准入门闩：防止双击/重入并发重复提交，外部幂等键双保险
  const fnKey = selectedFnKey.value
  const v = fnKey ? null : views.value.find(x => Number(x.id) === Number(form.value.viewId))
  if (!fnKey && !v) { message.warning('请选择一个要挂载的视图'); return }
  if (!form.value.subsystemId) { message.warning('请选择菜单挂到哪个空间'); return }
  if (!form.value.title?.trim()) { message.warning('菜单标题不能为空'); return }
  if (!hasMenuPerm.value) {
    message.warning(form.value.scopeType === 'SYSTEM' ? '只有空间所有者或管理员可以改公共菜单骨架，可切换为「个人菜单」' : '当前账号没有个人菜单管理权限')
    return
  }
  saving.value = true
  try {
    const layer = form.value.scopeType as MountScope
    const sibs = (app.flatMenus || []).filter((m: any) =>
      Number(m.subsystemId) === Number(form.value.subsystemId)
      && scopeOfMenu(m) === layer
      && (m.parentId == null ? null : Number(m.parentId)) === form.value.parentId,
    )
    const maxOrd = sibs.reduce((acc: number, m: any) => Math.max(acc, Number(m.sortOrder || 0)), 0)
    const cfgJson: any = layer === 'USER'
      ? { source: 'view-mount-menu', mountRequestId: form.value.mountRequestId || makeMountRequestId() }
      : { source: 'view-mount-menu' }
    if (fnKey) { if (layer === 'SYSTEM') cfgJson.systemPage = true }
    else cfgJson.viewId = Number(v!.id)

    const body: any = {
      subsystemId: Number(form.value.subsystemId),
      scopeType: layer,
      parentId: form.value.parentId == null ? null : Number(form.value.parentId),
      title: form.value.title.trim(),
      icon: form.value.icon || 'LayoutGrid',
      viewKey: fnKey || v!.viewKey,
      nodeType: 'PAGE',
      hidden: false,
      configJson: cfgJson,
    }
    // 个人层 sortOrder 由后端按本人个人层 MAX+10 生成，不取公共节点最大值
    if (layer === 'SYSTEM') body.sortOrder = maxOrd + 10

    const created = await sysApi.createMenu(body)
    await app.loadNav(true)
    const layerSuffix = layer === 'USER' ? '（个人菜单，仅你自己可见）' : ''
    if (fnKey) {
      const targetSub = app.subsystems.find((s: any) => Number(s.id) === Number(form.value.subsystemId))
      const env = envFromSubsystem(targetSub)
      const needsScope = ['drill', 'judge-log', 'math-log', 'kpmap', 'my', 'stats'].includes(fnKey)
      message.success(
        `已把功能视图「${form.value.title.trim()}」挂到菜单${layerSuffix}` +
        (needsScope ? (env.scope ? `，将按本空间环境变量 scope=${env.scope} 生效` : '（当前空间未配置 scope 变量，默认显示全部科目；可在空间设置里添加 scope=302/408）') : ''),
        { duration: needsScope && !env.scope ? 5500 : 3000 },
      )
    } else {
      message.success(`已把「${v!.name}」挂到菜单${layerSuffix}，左侧导航已实时生效`)
    }
    emit('saved', created || body)
    emit('update:show', false)
  } catch (e: any) {
    message.error(e?.message || '挂载到菜单失败')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <NModal :show="show" preset="card" title="挂载视图到菜单" style="width:min(540px, 94vw)" :bordered="false" @update:show="v => emit('update:show', v)">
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
        <NFormItem label="菜单挂到哪个空间（目标空间）" feedback="菜单入口只是快捷方式，不改变视图或题库的私有归属与访问权限">
          <NSelect v-model:value="form.subsystemId" :options="subsystemOptions" />
        </NFormItem>
        <NFormItem label="归属层（公共骨架 vs 我的个人菜单）">
          <SegmentedSlider v-model="form.scopeType" :items="scopeLayerItems" block />
        </NFormItem>
      </div>
      <div style="margin:-4px 0 10px;font-size:12px;color:var(--ink-muted);line-height:1.6">
        <template v-if="form.scopeType === 'USER'">个人菜单只出现在你的 408/数学等空间里，排在公共菜单之后，其他人和管理员都看不到，也不受公共菜单调整影响。</template>
        <template v-else>公共骨架菜单对该空间的所有可见用户公开；个人菜单可在公共菜单下方并列挂载，仅本人可见。</template>
      </div>
      <NFormItem label="父级位置（个人菜单只挂空间根级或本人的个人分组下，不进入公共分组）">
        <NSelect v-model:value="form.parentId" :options="parentOptions" filterable />
      </NFormItem>
      <div style="display:grid; grid-template-columns:1fr 160px; gap:12px">
        <NFormItem label="菜单显示标题">
          <NInput v-model:value="form.title" maxlength="60" />
        </NFormItem>
        <NFormItem label="图标">
          <IconPicker v-model:value="form.icon" />
        </NFormItem>
      </div>
      <NAlert type="info" :bordered="false" style="margin-bottom:12px">
        <div v-if="selectedFnKey" style="line-height:1.65; font-size:12.5px">
          你选的是<b>系统功能视图</b>：它本身不写死科目范围，进入哪个空间就读哪个空间的<b>环境变量</b>（如 <b>scope=302</b> 数学（二）或 <b>scope=408</b>，URL 显式参数优先）。把同一个功能视图挂进不同空间，就会自动呈现不同科目作用。删除菜单只撤掉入口。
        </div>
        <div v-else style="line-height:1.65; font-size:12.5px">
          菜单只是指向研习卷的<b>快捷方式</b>：固定研习卷入口直达目标卷（不会被空间 env 的 <b>viewId</b> 覆盖），研习卷仍是你的<b>私有视图</b>，挂载不会公开它。删除菜单只会撤掉入口，不会删除视图或题目。
        </div>
        <div v-if="existingMounts.length" style="margin-top:8px">
          <div style="font-size:12px; color:var(--ink-muted); margin-bottom:4px">该视图当前已有 {{ existingMounts.length }} 个可见菜单入口：</div>
          <NSpace size="small" wrap>
            <NTag v-for="(t, i) in existingMounts" :key="i" size="tiny" type="success" :bordered="false">{{ t }}</NTag>
          </NSpace>
        </div>
      </NAlert>
    </NForm>
    <template #footer>
      <NSpace justify="end">
        <NButton @click="emit('update:show', false)">取消</NButton>
        <NButton type="primary" :loading="saving" :disabled="!hasMenuPerm" @click="save">
          {{ form.scopeType === 'USER' ? '挂到我的菜单' : '挂到公共菜单' }}
        </NButton>
      </NSpace>
    </template>
  </NModal>
</template>
