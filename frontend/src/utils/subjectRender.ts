import { h, type VNodeChild } from 'vue'
import SubjectLabel from '@/components/SubjectLabel.vue'

/**
 * NSelect 科目选项统一渲染：主名称 + 灰色小字代码（同时作用于下拉选项与单选/多选选中态）。
 *
 * 兼容三类 option：
 * 1. 标准字典项 { label, value: code }：code 缺省取 value，名称走全局科目字典；
 * 2. 显式 { code, name }：如统计页管理接口选项、共享包科目 facet；
 * 3. 纯文本项：value 为 'all'（全部科目）、code 为空串（未匹配到代码的快照名）或 plain: true（历史值等），原样输出 label。
 *
 * 注意：option.label 仍保留「名称（代码）」纯文本，供 filterable 本地过滤与无 render-label 场景使用，不要改成 VNode。
 */
export function renderSubjectOption(option: any): VNodeChild {
  if (!option) return null
  if (option.plain === true || option.code === '' || option.value === 'all') {
    return option.label ?? ''
  }
  const code = option.code ?? option.subjectCode ?? option.value
  if (code === null || code === undefined || code === '') return option.label ?? ''
  return h(SubjectLabel, {
    code: String(code),
    name: option.name != null ? String(option.name) : undefined,
    size: 'small',
  })
}
