<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { NPopover, NInput, NButton } from 'naive-ui'
import AppIcon from '@/components/AppIcon.vue'
import AppEmpty from '@/components/AppEmpty.vue'
import { findIconMeta, ICON_CATEGORIES, ICON_ITEMS, type IconCategory } from '@/utils/iconCatalog'

const props = withDefaults(defineProps<{
  value?: string | null
  placeholder?: string
  size?: 'tiny' | 'small' | 'medium' | 'large'
  disabled?: boolean
  clearable?: boolean
  placement?: 'bottom-start' | 'bottom-end' | 'top-start' | 'top-end'
}>(), {
  value: '',
  placeholder: '选择图标',
  size: 'medium',
  disabled: false,
  clearable: false,
  placement: 'bottom-start',
})

const emit = defineEmits<{
  (e: 'update:value', v: string): void
  (e: 'change', v: string): void
}>()

const show = ref(false)
const keyword = ref('')
const activeCategory = ref<IconCategory | 'all'>('all')
const searchRef = ref<any>(null)

const selectedMeta = computed(() => findIconMeta(props.value))
const triggerLabel = computed(() => {
  if (!props.value) return props.placeholder
  return selectedMeta.value ? `${selectedMeta.value.label}` : String(props.value)
})
const triggerHeight = computed(() => ({ tiny: '26px', small: '28px', medium: '34px', large: '40px' }[props.size] || '34px'))

const filteredItems = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return ICON_ITEMS.filter(item => {
    if (activeCategory.value !== 'all' && item.category !== activeCategory.value) return false
    if (!kw) return true
    const hay = `${item.name} ${item.label} ${item.keywords || ''}`.toLowerCase()
    return hay.includes(kw)
  })
})

watch(show, (open) => {
  if (open) {
    keyword.value = ''
    nextTick(() => {
      try { searchRef.value?.focus?.() } catch { /* 忽略自动聚焦异常 */ }
    })
  }
})

function choose(name: string) {
  emit('update:value', name)
  emit('change', name)
  show.value = false
}

function clearValue(e: MouseEvent) {
  e.stopPropagation()
  emit('update:value', '')
  emit('change', '')
}
</script>

<template>
  <NPopover
    :show="show"
    trigger="click"
    :placement="placement"
    :show-arrow="false"
    raw
    :style="{ padding: 0 }"
    :disabled="disabled"
    @update:show="(v: boolean) => { if (!props.disabled) show = v }"
  >
    <template #trigger>
      <button
        type="button"
        class="icon-picker-trigger"
        :class="{ 'is-open': show, 'is-placeholder': !props.value, 'is-disabled': disabled }"
        :style="{ minHeight: triggerHeight, height: triggerHeight }"
        :disabled="disabled"
        :aria-label="`${placeholder}：当前为 ${selectedMeta?.label || props.value || '未选择'}`"
        :aria-expanded="show"
        :title="`${selectedMeta?.label || ''}${props.value ? '（' + props.value + '）' : ''} · 点击选择图标`"
      >
        <span class="icon-picker-preview"><AppIcon :name="props.value || 'Bookmark'" :size="props.size === 'tiny' ? 13 : 16" /></span>
        <span class="icon-picker-trigger-label">{{ triggerLabel }}</span>
        <AppIcon name="ChevronDown" :size="13" class="icon-picker-caret" />
      </button>
    </template>

    <div class="icon-picker-panel" @click.stop @keydown.esc.stop="show = false">
      <div class="icon-picker-head">
        <NInput
          ref="searchRef"
          v-model:value="keyword"
          size="small"
          clearable
          placeholder="搜索中文名 / 英文名，如：书、错题、星"
        >
          <template #prefix><AppIcon name="Search" :size="13" /></template>
        </NInput>
      </div>

      <div class="icon-picker-cats" role="tablist" aria-label="图标分类">
        <button
          v-for="c in ICON_CATEGORIES"
          :key="c.key"
          type="button"
          role="tab"
          :aria-selected="activeCategory === c.key"
          class="icon-picker-cat"
          :class="{ on: activeCategory === c.key }"
          @click="activeCategory = c.key"
        >{{ c.label }}</button>
      </div>

      <div v-if="filteredItems.length" class="icon-picker-grid" role="listbox" aria-label="可选图标">
        <button
          v-for="item in filteredItems"
          :key="item.name"
          type="button"
          role="option"
          :aria-selected="String(props.value || '').toLowerCase() === item.name.toLowerCase()"
          class="icon-picker-tile"
          :class="{ on: String(props.value || '').toLowerCase() === item.name.toLowerCase() }"
          :title="`${item.label}（${item.name}）`"
          @click="choose(item.name)"
        >
          <AppIcon :name="item.name" :size="20" />
          <span class="icon-picker-tile-label">{{ item.label }}</span>
        </button>
      </div>
      <AppEmpty v-else size="small" description="没有匹配的图标，换个关键词试试" style="padding:18px 0" />

      <div class="icon-picker-foot">
        <span class="icon-picker-current">
          当前：<b>{{ selectedMeta?.label || props.value || '未选择' }}</b>
          <span v-if="props.value && selectedMeta" class="icon-picker-en">{{ props.value }}</span>
        </span>
        <div class="icon-picker-foot-btns">
          <NButton v-if="clearable && props.value" size="tiny" quaternary type="error" :disabled="disabled" @click="clearValue">清除</NButton>
          <NButton size="tiny" quaternary @click="show = false">关闭</NButton>
        </div>
      </div>
    </div>
  </NPopover>
</template>

<style scoped>
.icon-picker-trigger {
  width: 100%;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 0 9px;
  border-radius: 6px;
  border: 1px solid var(--border-soft, rgba(128, 128, 128, 0.28));
  background: var(--paper-card);
  color: var(--ink-primary);
  cursor: pointer;
  font-size: 13px;
  font-family: inherit;
  text-align: left;
  min-width: 0;
  transition: border-color 0.15s ease, background-color 0.15s ease;
}
.icon-picker-trigger:hover:not(.is-disabled) {
  border-color: var(--brand-border);
  background: var(--paper-card-hover);
}
.icon-picker-trigger.is-open,
.icon-picker-trigger:focus-visible {
  outline: none;
  border-color: var(--brand);
  box-shadow: 0 0 0 2px var(--brand-soft);
}
.icon-picker-trigger.is-placeholder { color: var(--ink-muted); }
.icon-picker-trigger.is-disabled { cursor: not-allowed; opacity: 0.6; }
.icon-picker-preview {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  color: var(--brand);
}
.icon-picker-trigger-label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.icon-picker-caret { flex-shrink: 0; color: var(--ink-muted); }

.icon-picker-panel {
  width: min(412px, calc(100vw - 44px));
  padding: 12px 12px 8px;
  background: var(--paper-card);
  border: 1px solid var(--border-soft);
  border-radius: 10px;
  box-shadow: 0 10px 28px rgba(20, 45, 40, 0.16);
}
.icon-picker-head { margin-bottom: 8px; }
.icon-picker-cats {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  margin-bottom: 10px;
}
.icon-picker-cat {
  padding: 3px 9px;
  font-size: 11.5px;
  line-height: 1.5;
  border-radius: 999px;
  border: 1px solid var(--border-soft);
  background: var(--paper-bg-soft);
  color: var(--ink-secondary);
  cursor: pointer;
  font-family: inherit;
  transition: background-color 0.12s ease, color 0.12s ease;
}
.icon-picker-cat:hover { color: var(--brand); border-color: var(--brand-border); }
.icon-picker-cat.on {
  background: var(--brand-soft);
  border-color: var(--brand-border);
  color: var(--brand);
  font-weight: 600;
}
.icon-picker-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(62px, 1fr));
  gap: 6px;
  max-height: 252px;
  overflow-y: auto;
  padding: 2px;
  scrollbar-width: thin;
}
.icon-picker-tile {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 5px;
  padding: 9px 3px 7px;
  border-radius: 8px;
  border: 1px solid transparent;
  background: var(--paper-bg-soft);
  color: var(--ink-primary);
  cursor: pointer;
  font-family: inherit;
  min-height: 56px;
  transition: background-color 0.12s ease, border-color 0.12s ease, color 0.12s ease;
}
.icon-picker-tile:hover {
  background: var(--paper-card-hover);
  border-color: var(--brand-border);
  color: var(--brand);
}
.icon-picker-tile:focus-visible {
  outline: none;
  border-color: var(--brand);
  box-shadow: 0 0 0 2px var(--brand-soft);
}
.icon-picker-tile.on {
  background: var(--brand-soft);
  border-color: var(--brand);
  color: var(--brand);
}
.icon-picker-tile-label {
  font-size: 11px;
  line-height: 1.25;
  color: var(--ink-secondary);
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.icon-picker-tile.on .icon-picker-tile-label { color: var(--brand); font-weight: 600; }

.icon-picker-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--border-soft);
  font-size: 12px;
  color: var(--ink-secondary);
}
.icon-picker-current { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.icon-picker-current b { color: var(--ink-primary); font-weight: 600; }
.icon-picker-en { color: var(--ink-muted); font-size: 11px; margin-left: 4px; }
.icon-picker-foot-btns { display: flex; align-items: center; flex-shrink: 0; }

@media (prefers-reduced-motion: reduce) {
  .icon-picker-trigger,
  .icon-picker-cat,
  .icon-picker-tile { transition: none; }
}
</style>
