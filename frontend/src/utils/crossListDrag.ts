import { reactive } from 'vue'

/** 同一 transferScope 下多个 DragSortList 实例之间共享的拖拽上下文（仅运行时状态，不落库） */
export const crossListDrag = reactive({
  scope: '',
  fromListId: null as string | number | null,
  item: null as any,
  movedAt: 0,
})

export function clearCrossListDrag() {
  crossListDrag.scope = ''
  crossListDrag.fromListId = null
  crossListDrag.item = null
}

if (typeof window !== 'undefined') {
  // 跨列表拖拽结束时统一清理共享上下文（drop 处理已先取走值）
  window.addEventListener('dragend', () => clearCrossListDrag(), true)
  window.addEventListener('drop', () => {
    window.setTimeout(() => {
      if (crossListDrag.scope) clearCrossListDrag()
    }, 0)
  }, true)
}
