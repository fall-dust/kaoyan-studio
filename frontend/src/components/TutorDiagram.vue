<template>
  <div class="tpd-wrap" :class="{ 'is-steps': isStepMode, 'is-anim': !isStepMode && isAnimated }">
    <div class="tpd-cap">
      <span class="tpd-tag" :class="{ anim: !isStepMode && isAnimated, steps: isStepMode }">
        {{ isStepMode ? '分步演示图' : (isAnimated ? '动态原理演示' : '原理示意图') }}
      </span>
      <span class="tpd-note">
        AI 辅助绘制（非原题题图）<template v-if="isStepMode"> · 可上一步/下一步逐步查看</template>
      </span>
      <span v-if="!isStepMode && isAnimated" class="tpd-ctrls">
        <NButton size="tiny" quaternary class="tpd-smil-toggle" @click="toggleSmilPause">
          {{ smilPaused ? '▶ 播放' : '⏸ 暂停' }}
        </NButton>
        <NButton size="tiny" quaternary class="tpd-smil-replay" @click="replaySmil">↻ 重播</NButton>
      </span>
    </div>

    <!-- tabindex=0 让分步图聚焦后支持 ← / → 方向键切步，不劫持页面全局按键 -->
    <div ref="boxRef" class="tpd-svg" :tabindex="isStepMode ? 0 : -1" v-html="svg"
         @keydown.left.prevent="prevStep" @keydown.right.prevent="nextStep"></div>

    <div v-if="isStepMode" class="tpd-bar">
      <div class="tpd-controls">
        <NButton size="tiny" secondary :disabled="curIdx === 0" class="tpd-prev" @click="goStep(curIdx - 1)">← 上一步</NButton>
        <div class="tpd-dots">
          <NButton v-for="(k, i) in stepKeys" :key="k" size="tiny" circle
                   :type="i === curIdx ? 'primary' : 'default'" :secondary="i === curIdx"
                   class="tpd-dot" :title="stepNotes[k] || ('第 ' + (i + 1) + ' 步')"
                   @click="goStep(i)">{{ i + 1 }}</NButton>
        </div>
        <NButton size="tiny" secondary :disabled="curIdx >= stepKeys.length - 1" class="tpd-next" @click="goStep(curIdx + 1)">下一步 →</NButton>
        <NButton size="tiny" quaternary :type="autoPlaying ? 'warning' : 'default'" class="tpd-auto" @click="toggleAuto">
          {{ autoPlaying ? '⏸ 停止自动' : '▶ 自动演示' }}
        </NButton>
      </div>
      <div class="tpd-note-box" aria-live="polite">
        <span class="tpd-note-no">第 {{ curIdx + 1 }} / {{ stepKeys.length }} 步</span>
        <span class="tpd-note-text">{{ currentNote || '观察本步图形与指针/标注的变化' }}</span>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { NButton } from 'naive-ui'

const props = defineProps<{ svg: string }>()

const boxRef = ref<HTMLElement | null>(null)
const stepKeys = ref<number[]>([])
const stepNotes = ref<Record<number, string>>({})
const curIdx = ref(0)
const autoPlaying = ref(false)
const smilPaused = ref(false)

const isStepMode = computed(() => stepKeys.value.length >= 2)
const isAnimated = computed(() => /<(?:animate|animateTransform|animateMotion)\b/i.test(props.svg || ''))
const currentNote = computed(() => stepNotes.value[stepKeys.value[curIdx.value]] || '')

let autoTimer: ReturnType<typeof setInterval> | null = null

function svgRoot(): SVGSVGElement | null {
  return (boxRef.value?.querySelector('svg') as SVGSVGElement | null) || null
}

/** 只切换 data-step 分组的显隐，不动普通骨架层；纯 DOM 属性操作，SVG 内零脚本 */
function applyStepVisibility() {
  const root = svgRoot()
  if (!root || !isStepMode.value) return
  const activeKey = String(stepKeys.value[curIdx.value])
  root.querySelectorAll<SVGGElement>('[data-step]').forEach(g => {
    if (g.getAttribute('data-step') === activeKey) g.setAttribute('display', 'inline')
    else g.setAttribute('display', 'none')
  })
}

function refreshLayers() {
  stopAuto()
  curIdx.value = 0
  const root = svgRoot()
  if (!root) {
    stepKeys.value = []
    stepNotes.value = {}
    return
  }
  const found = new Map<number, string>()
  root.querySelectorAll('[data-step]').forEach(el => {
    const n = Number(el.getAttribute('data-step'))
    if (Number.isInteger(n) && n > 0) {
      const note = (el.getAttribute('data-note') || '').trim()
      if (!found.has(n) || (!found.get(n) && note)) found.set(n, note)
    }
  })
  const keys = Array.from(found.keys()).sort((a, b) => a - b)
  stepKeys.value = keys
  stepNotes.value = Object.fromEntries(found)
  smilPaused.value = false
  nextTick(() => {
    if (isStepMode.value) applyStepVisibility()
    else {
      try { svgRoot()?.setCurrentTime?.(0) } catch { /* 非动画 SVG 忽略 */ }
    }
  })
}

watch(() => props.svg, () => nextTick(refreshLayers), { flush: 'post' })
onMounted(() => nextTick(refreshLayers))

function goStep(i: number) {
  if (!isStepMode.value) return
  stopAuto()
  if (i < 0 || i >= stepKeys.value.length) return
  curIdx.value = i
  applyStepVisibility()
}

function prevStep() { goStep(curIdx.value - 1) }
function nextStep() { goStep(curIdx.value + 1) }

function stopAuto() {
  if (autoTimer) { clearInterval(autoTimer); autoTimer = null }
  autoPlaying.value = false
}

function toggleAuto() {
  if (autoPlaying.value) { stopAuto(); return }
  if (curIdx.value >= stepKeys.value.length - 1) curIdx.value = 0
  applyStepVisibility()
  autoPlaying.value = true
  autoTimer = setInterval(() => {
    if (curIdx.value >= stepKeys.value.length - 1) { stopAuto(); return }
    curIdx.value += 1
    applyStepVisibility()
  }, 2200)
}

function toggleSmilPause() {
  const s = svgRoot()
  if (!s) return
  try {
    if (smilPaused.value) { s.unpauseAnimations(); smilPaused.value = false }
    else { s.pauseAnimations(); smilPaused.value = true }
  } catch { /* 浏览器不支持 SMIL 时忽略 */ }
}

function replaySmil() {
  const s = svgRoot()
  if (!s) return
  try { s.setCurrentTime(0); s.unpauseAnimations(); smilPaused.value = false } catch { /* ignore */ }
}

onBeforeUnmount(stopAuto)
</script>

<style scoped>
.tpd-wrap {
  margin: 14px 0;
  border: 1px solid var(--n-border-color, rgba(34, 77, 72, 0.16));
  border-radius: 10px;
  background: rgba(250, 248, 242, 0.45);
  overflow: hidden;
}
.tpd-cap {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 7px 12px;
  border-bottom: 1px solid rgba(34, 77, 72, 0.1);
  background: rgba(34, 77, 72, 0.04);
  font-size: 12px;
}
.tpd-tag {
  display: inline-flex;
  align-items: center;
  padding: 1px 8px;
  border-radius: 999px;
  font-weight: 600;
  color: #224d48;
  background: rgba(34, 77, 72, 0.1);
}
.tpd-tag.anim { color: #8f3324; background: rgba(181, 71, 54, 0.12); }
.tpd-tag.steps { color: #224d48; background: rgba(34, 77, 72, 0.14); }
.tpd-note { color: var(--n-text-color-3, #7a7a72); flex: 1 1 auto; }
.tpd-ctrls { display: inline-flex; gap: 4px; }

.tpd-svg {
  padding: 8px 10px 4px;
  overflow-x: auto;
  outline: none;
}
.tpd-svg:focus-visible { box-shadow: inset 0 0 0 2px rgba(34, 77, 72, 0.28); border-radius: 8px; }
.tpd-svg :deep(svg) {
  display: block;
  width: 100%;
  max-width: 720px;
  height: auto;
  margin: 0 auto;
}

.tpd-bar {
  padding: 8px 12px 10px;
  border-top: 1px dashed rgba(34, 77, 72, 0.16);
  background: rgba(255, 255, 255, 0.5);
}
.tpd-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 8px;
}
.tpd-dots { display: inline-flex; align-items: center; gap: 5px; flex-wrap: wrap; justify-content: center; }
.tpd-note-box {
  margin-top: 8px;
  padding: 7px 11px;
  border-radius: 7px;
  background: rgba(34, 77, 72, 0.06);
  font-size: 13px;
  line-height: 1.55;
  min-height: 38px;
  box-sizing: border-box;
  display: flex;
  align-items: baseline;
  gap: 8px;
  color: var(--n-text-color-1, #1f2d3d);
}
.tpd-note-no { flex: none; font-weight: 600; color: #224d48; font-size: 12px; }
</style>
