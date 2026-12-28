import { ref, watch, type Ref } from 'vue'

/** 记住用户在某处选择的排序方式（localStorage 持久化，刷新后保持） */
export function useSortMode(storageKey: string, defaultMode = 'manual'): Ref<string> {
  const storageFullKey = `kaoyan.sortMode.${storageKey}`
  let initial = defaultMode
  try {
    const saved = localStorage.getItem(storageFullKey)
    if (saved) initial = saved
  } catch { /* 忽略隐私模式读取异常 */ }
  const mode = ref<string>(initial)
  watch(mode, v => {
    try { localStorage.setItem(storageFullKey, String(v || defaultMode)) } catch { /* ignore */ }
  })
  return mode
}
