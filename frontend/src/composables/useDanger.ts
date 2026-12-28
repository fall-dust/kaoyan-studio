import { reactive, ref } from 'vue'
import { undoApi } from '@/api'
import { useAppStore } from '@/stores/app'

export const dangerState = reactive({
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
  async function dangerConfirm(actionType: string, payload: any, opts?: { title?: string; onDone?: () => void | Promise<void> }) {
    dangerState.mode = 'undo'
    dangerState.actionType = actionType
    dangerState.payload = payload
    dangerState.title = opts?.title || '危险操作确认'
    dangerState.content = ''
    dangerState.confirmText = '确认执行（可在右上角撤回）'
    dangerState.onDone = opts?.onDone || null
    dangerState.preview = null
    dangerState.show = true
    dangerState.loading = true
    try {
      dangerState.preview = await undoApi.preview(actionType, payload)
      dangerState.batchCode = dangerState.preview.batchCode
    } catch (e: any) {
      dangerState.show = false
    } finally {
      dangerState.loading = false
    }
  }

  /** 普通二次确认（不走 Undo 的后端接口，明确告知不可一键撤回） */
  function plainConfirm(title: string, content: string, onDone: () => void | Promise<void>, confirmText = '确认执行') {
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

  return { dangerConfirm, plainConfirm, executeConfirmed, undoBatch, dismissBatch }
}
