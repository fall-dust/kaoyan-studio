import { reactive, ref } from 'vue'
import { undoApi } from '@/api'
import { useAppStore } from '@/stores/app'

export interface DangerOptionSpec {
  key: string
  label: (impact: any) => string
  hint?: string
  defaultValue?: boolean
}

export const dangerState = reactive({
  option: null as DangerOptionSpec | null,
  optionValue: false,
  show: false,
  loading: false,
  executing: false,
  mode: 'undo' as 'undo' | 'plain',
  actionType: '',
  payload: null as any,
  preview: null as any,
  title: '危险操作确认',
  content: '',
  confirmText: '确认执行',
  batchCode: '',
  onDone: null as null | (() => void | Promise<void>),
})

export const refreshTick = ref(0)
export function notifyDataChanged() { refreshTick.value++ }

export function useDanger() {
  const appStore = useAppStore()

  /** 走 Undo 通道的危险操作（删除题库、移出成员、跨库移动、删题、取消挂载、删除分组、删视图） */
  async function dangerConfirm(actionType: string, payload: any, opts?: { title?: string; onDone?: () => void | Promise<void>; option?: DangerOptionSpec }) {
    dangerState.mode = 'undo'
    dangerState.actionType = actionType
    dangerState.payload = payload
    dangerState.option = opts?.option || null
    dangerState.optionValue = opts?.option?.defaultValue ?? false
    dangerState.title = opts?.title || '危险操作确认'
    dangerState.content = ''
    dangerState.confirmText = '确认执行（可在右上角撤回）'
    dangerState.onDone = opts?.onDone || null
    dangerState.preview = null
    dangerState.show = true
    dangerState.loading = true
    try {
      dangerState.preview = await undoApi.preview(actionType, optionPayload())
      dangerState.batchCode = dangerState.preview.batchCode
    } catch (e: any) {
      dangerState.show = false
    } finally {
      dangerState.loading = false
    }
  }

  /** 普通二次确认（不走 Undo 的后端接口，明确告知不可一键撤回） */
  function optionPayload() {
    return dangerState.option
      ? { ...dangerState.payload, [dangerState.option.key]: dangerState.optionValue }
      : dangerState.payload
  }

  /** 切换弹窗内附加勾选项：重新预演生成对应 payload 的新批次，执行时按新批次快照执行。 */
  async function changeDangerOption(val: boolean) {
    if (!dangerState.option || dangerState.loading) return
    const prev = dangerState.optionValue
    dangerState.optionValue = val
    dangerState.loading = true
    try {
      dangerState.preview = await undoApi.preview(dangerState.actionType, optionPayload())
      dangerState.batchCode = dangerState.preview.batchCode
    } catch {
      dangerState.optionValue = prev
    } finally {
      dangerState.loading = false
    }
  }

  async function plainConfirm(title: string, content: string, onDone: () => void | Promise<void>, confirmText = '确认执行') {
    dangerState.mode = 'plain'
    dangerState.title = title
    dangerState.content = content
    dangerState.confirmText = confirmText
    dangerState.onDone = onDone
    dangerState.preview = null
    dangerState.show = true
    dangerState.loading = false
  }

  async function executeConfirmed() {
    dangerState.executing = true
    try {
      if (dangerState.mode === 'undo') {
        await undoApi.execute(dangerState.batchCode)
        await appStore.refreshUndo()
      }
      const cb = dangerState.onDone
      dangerState.show = false
      notifyDataChanged()
      if (cb) await cb()
    } finally {
      dangerState.executing = false
    }
  }

  async function undoBatch(batchCode: string) {
    await undoApi.undo(batchCode)
    await appStore.refreshUndo()
    notifyDataChanged()
  }

  async function dismissBatch(batchCode: string) {
    await undoApi.dismiss(batchCode)
    await appStore.refreshUndo()
  }

  return { dangerConfirm, changeDangerOption, plainConfirm, executeConfirmed, undoBatch, dismissBatch }
}
