import { NInput, NInputNumber } from 'naive-ui'

/**
 * 全站输入框默认显示清空小叉（Naive UI clearable）。
 * - 覆盖文本、多行、密码、数字输入框，以及内部复用它们的自动完成类组件；
 * - 只读、禁用、空值状态由 Naive 原生逻辑自动隐藏小叉；
 * - 特定表单若确需禁止清空，仍可在组件上显式写 :clearable="false" 覆盖。
 */
function defaultClearableTrue(component: unknown) {
  const props = (component as { props?: Record<string, any> })?.props
  if (!props || !('clearable' in props)) return
  const current = props.clearable
  if (current && typeof current === 'object') {
    current.default = true
  } else {
    // Boolean 简写在 Vue 中的隐式默认是 false，需改为显式 default: true
    props.clearable = { type: Boolean, default: true }
  }
}

export function applyGlobalInputDefaults() {
  defaultClearableTrue(NInput)
  defaultClearableTrue(NInputNumber)
}
