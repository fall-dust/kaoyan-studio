<script setup lang="ts">
import { computed } from 'vue'
import { NCascader } from 'naive-ui'
import { regionTreeOf, resolveRegionCode, regionLabelPath, type RegionDepth } from '@/utils/chinaRegion'

/**
 * 中国省市区级联选择器（Naive UI NCascader）
 * - value 绑定的是「山东省 / 济南市 / 历下区」这样的完整路径文本（与后端 city/hometown 字符串字段一致）
 * - depth=2 选到市级（省 / 市，直辖市直接选北京市）；depth=3 选到区县级
 * - 兼容旧版自由文本：匹配不到行政区划时保留提示，重新选择即覆盖
 */
const props = withDefaults(
  defineProps<{
    value?: string | null
    depth?: RegionDepth
    placeholder?: string
    clearable?: boolean
  }>(),
  {
    depth: 3,
    placeholder: '请选择省 / 市 / 区县',
    clearable: true,
  },
)

const emit = defineEmits<{
  (e: 'update:value', v: string | null): void
}>()

const options = computed(() => regionTreeOf(props.depth))

const code = computed<string | null>({
  get: () => resolveRegionCode(props.value, props.depth),
  set: (v) => {
    if (v == null || v === '') {
      emit('update:value', null)
      return
    }
    emit('update:value', regionLabelPath(v, props.depth) ?? null)
  },
})

// 旧版自由文本（如「济南」「河南南阳」）能对上区划会自动回填，对不上才提示
const legacyText = computed(() => {
  const t = String(props.value ?? '').trim()
  return t && !code.value ? t : ''
})
</script>

<template>
  <div class="region-cascader">
    <NCascader
      v-model:value="code"
      :options="options"
      check-strategy="child"
      filterable
      :clearable="clearable"
      :placeholder="placeholder"
      separator=" / "
      :show-path="true"
      :filter-menu-props="{ style: 'max-height: 320px;' }"
      style="width: 100%"
    />
    <div v-if="legacyText" class="rc-legacy" :title="legacyText">
      原填写「{{ legacyText }}」未匹配到行政区划，请重新选择
    </div>
  </div>
</template>

<style scoped>
.region-cascader { width: 100%; }
.rc-legacy {
  margin-top: 4px;
  font-size: 11.5px;
  line-height: 1.4;
  color: var(--warning, #d97706);
  word-break: break-all;
}
</style>