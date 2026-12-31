<template>
  <div class="tpd-wrap" :class="{ 'is-steps': isStepMode, 'is-anim': !isStepMode && isAnimated }">
    <div class="tpd-cap">
      <span class="tpd-tag" :class="{ anim: !isStepMode && isAnimated, steps: isStepMode }">
        {{ isStepMode ? '分步演示图' : (isAnimated ? '动态原理演示' : '原理示意图') }}
      </span>
      <span class="tpd-note">
        AI 辅助绘制（非原题题图）<template v-if="isStepMode"> · {{ mode === 'progressive' ? '同一张图上逐步叠加' : '逐帧过渡' }}，可上一步/下一步</template>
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
      <div class="tpd-progress" aria-hidden="true">
        <i :style="{ width: progressPct + '%' }" />
      </div>
      <div class="tpd-controls">
        <NButton size="tiny" secondary :disabled="curIdx === 0" class="tpd-prev" @click="goStep(curIdx - 1)">← 上一步</NButton>
        <div class="tpd-dots">
          <button
            v-for="(k, i) in stepKeys"
            :key="k"
            type="button"
            class="tpd-dot"
            :class="{ active: i === curIdx, done: i < curIdx }"
            :title="`第 ${i + 1} 步${stepNotes[k] ? '：' + stepNotes[k] : ''}`"
            @click="goStep(i)"
          ><span>{{ i + 1 }}</span></button>
        </div>
        <NButton size="tiny" secondary :disabled="curIdx >= stepKeys.length - 1" class="tpd-next" @click="goStep(curIdx + 1)">下一步 →</NButton>
        <NButton size="tiny" quaternary :type="autoPlaying ? 'warning' : 'default'" class="tpd-auto" @click="toggleAuto">
          {{ autoPlaying ? '⏸ 停止自动' : '▶ 自动演示' }}
        </NButton>
      </div>
      <div class="tpd-note-box" aria-live="polite">
        <span class="tpd-note-no">第 {{ curIdx + 1 }} / {{ stepKeys.length }} 步</span>
        <Transition name="tpd-note" mode="out-in">
          <span :key="curIdx" class="tpd-note-text">{{ currentNote || '观察本步图形与指针/标注的变化' }}</span>
        </Transition>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { NButton } from 'naive-ui'

/**
 * 分步演示图渲染器（重写版）
 *
 * 数据约定：一张 <svg> 内用多个 <g data-step="N" data-note="本步要点"> 表示各步。
 * 两种渲染模式，按图本身的结构自动判定，互不混用：
 *
 * 1) progressive（累积叠加，默认）：第 1 帧画骨架，后续帧只画本步新增元素。
 *    显示第 N 步时把 1..N 帧全部铺在同一张画布上，只让新元素入场 —— 就是「动画片逐帧生长」。
 *    此模式下绝不做任何形状去重：两条等长的生命线、两个一样的箭头都是真实内容。
 *
 * 2) frames（整帧切换，兼容旧讲义）：每帧都是一张完整大图（同一 data-key 跨帧重复，
 *    或没有 data-key 但帧间元素大量重复）。一次只显示一帧，并对相同指纹的元素做位移过渡。
 */
const props = defineProps<{ svg: string }>()

const boxRef = ref<HTMLElement | null>(null)
const stepKeys = ref<number[]>([])
const stepNotes = ref<Record<number, string>>({})
const curIdx = ref(0)
const autoPlaying = ref(false)
const smilPaused = ref(false)
const reduceMotion = ref(false)
const mode = ref<'progressive' | 'frames'>('progressive')

const isStepMode = computed(() => stepKeys.value.length >= 2)
const isAnimated = computed(() => /<(?:animate|animateTransform|animateMotion)\b/i.test(props.svg || ''))
const currentNote = computed(() => stepNotes.value[stepKeys.value[curIdx.value]] || '')
const progressPct = computed(() => {
  const n = stepKeys.value.length
  if (n <= 1) return 100
  return Math.round((curIdx.value / (n - 1)) * 100)
})

let autoTimer: ReturnType<typeof setInterval> | null = null
let readyForAnim = false

/* ==================== DOM 基础操作 ==================== */

function svgRoot(): SVGSVGElement | null {
  return (boxRef.value?.querySelector('svg') as SVGSVGElement | null) || null
}

/** 收集 data-step 分组：同一步可由多个并列 <g> 组成 */
function stepGroupMap(root: SVGSVGElement): Map<string, SVGGElement[]> {
  const map = new Map<string, SVGGElement[]>()
  root.querySelectorAll<SVGGElement>('[data-step]').forEach(g => {
    const k = String(g.getAttribute('data-step') || '').trim()
    if (!k) return
    if (!map.has(k)) map.set(k, [])
    map.get(k)!.push(g)
  })
  return map
}

function showGroup(g: SVGGElement, visible: boolean) {
  if (visible) g.removeAttribute('display')
  else g.setAttribute('display', 'none')
}

function childrenOf(groups: SVGGElement[]): SVGGraphicsElement[] {
  const out: SVGGraphicsElement[] = []
  for (const g of groups) out.push(...(Array.from(g.children) as SVGGraphicsElement[]))
  return out
}

/** 元素指纹：优先 data-key/id，其次文本内容，用于整帧切换时的同元素匹配 */
function sigOf(el: Element): string {
  const key = el.getAttribute('data-key') || el.getAttribute('id')
  if (key) return 'k|' + key
  const tag = el.tagName.toLowerCase()
  const text = (el.textContent || '').replace(/\s+/g, '')
  return text ? `${tag}|t|${text.slice(0, 48)}` : `${tag}|g|`
}

/* ==================== 模式判定 ==================== */

/**
 * 判断是否为旧式「整帧重绘」：
 * 1) 同一 data-key 跨帧重复出现（模型在改同一元素的位置/数值）；
 * 2) 同一段文字标注出现在多帧（每帧都把标题、坐标轴、主机名重写一遍 = 每帧都是完整大图）。
 * 其余情况一律按 progressive 累积渲染（新规范：第 1 帧骨架，后续帧只追加新增元素）。
 * 不能再用「几何指纹重合率」判断：无文字的形状指纹会退化成同一个值，导致误判。
 */
function detectMode(root: SVGSVGElement, keys: number[]): 'progressive' | 'frames' {
  const map = stepGroupMap(root)
  const frames = keys.map(k => {
    const els = childrenOf(map.get(String(k)) || [])
    return {
      texts: els.map(e => (e.textContent || '').replace(/\s+/g, '')).filter(t => t.length >= 2),
      keys: els.map(e => e.getAttribute('data-key') || e.getAttribute('id')).filter(x => !!x) as string[],
    }
  })
  const seenKey = new Set<string>()
  for (const f of frames) {
    for (const key of f.keys) {
      if (seenKey.has(key)) return 'frames'
      seenKey.add(key)
    }
  }
  if (seenKey.size > 0) return 'progressive'
  const textHits = new Map<string, number>()
  for (const f of frames) {
    for (const t of new Set(f.texts)) textHits.set(t, (textHits.get(t) || 0) + 1)
  }
  for (const n of textHits.values()) {
    if (n >= 2) return 'frames'
  }
  return 'progressive'
}

/* ==================== 显隐 ==================== */

/** 立即同步显隐：累积模式显示 1..N 步，整帧模式只显示当前步 */
function applyVisibility() {
  const root = svgRoot()
  if (!root || !isStepMode.value) return
  const cur = Number(stepKeys.value[curIdx.value])
  stepGroupMap(root).forEach((groups, k) => {
    const visible = mode.value === 'progressive' ? Number(k) <= cur : Number(k) === cur
    groups.forEach(g => showGroup(g, visible))
  })
}

/* ==================== 入场动画 ==================== */

/**
 * 新出现元素入场：淡入 + 轻微上浮；开放路径补一段描边生长。
 * 只在「前进」时调用，元素此前未显示过，因此不会与已有画面冲突。
 */
function animateIn(groups: SVGGElement[]) {
  let order = 0
  for (const el of childrenOf(groups)) {
    if (!el.style || el.getBoundingClientRect().width <= 0) continue
    const delay = 40 + order * 30
    order++
    el.style.transition = 'none'
    el.style.opacity = '0'
    el.style.transform = 'translateY(6px)'
    window.setTimeout(() => {
      el.style.transition = 'opacity 300ms ease, transform 420ms cubic-bezier(.22,.61,.36,1)'
      el.style.opacity = '1'
      el.style.transform = 'none'
    }, delay)
    if (/^(path|line|polyline)$/.test(el.tagName.toLowerCase())) {
      try {
        const len = (el as SVGGeometryElement).getTotalLength?.()
        if (len && len > 16) {
          el.style.strokeDasharray = String(len)
          el.style.strokeDashoffset = String(len)
          window.setTimeout(() => {
            el.style.transition = (el.style.transition || '') + ', stroke-dashoffset 600ms ease'
            el.style.strokeDashoffset = '0'
          }, delay + 40)
        }
      } catch { /* 非几何元素忽略 */ }
    }
  }
}

/** 整帧模式下的位移过渡：与上一帧同指纹的元素从旧位置滑到新位置 */
function flipFrom(oldGroups: SVGGElement[], newGroups: SVGGElement[]) {
  const prev = new Map<string, DOMRect>()
  for (const el of childrenOf(oldGroups)) {
    if (typeof el.getBoundingClientRect !== 'function') continue
    const r = el.getBoundingClientRect()
    if (r.width <= 0 && r.height <= 0) continue
    const s = sigOf(el)
    if (!prev.has(s)) prev.set(s, r)
  }
  for (const el of childrenOf(newGroups)) {
    const old = prev.get(sigOf(el))
    if (!old || !el.style) continue
    const r = el.getBoundingClientRect()
    const dx = old.left - r.left
    const dy = old.top - r.top
    if (Math.abs(dx) < 1.5 && Math.abs(dy) < 1.5) continue
    el.style.transformBox = 'fill-box'
    el.style.transformOrigin = 'center'
    el.style.transition = 'none'
    el.style.transform = `translate(${dx}px, ${dy}px)`
    void el.getBoundingClientRect()
    requestAnimationFrame(() => {
      el.style.transition = 'transform 460ms cubic-bezier(.22,.61,.36,1)'
      el.style.transform = 'none'
    })
  }
}

/* ==================== 切步 ==================== */

function transitionTo(next: number) {
  const root = svgRoot()
  const prevIdx = curIdx.value
  curIdx.value = next
  if (!root) return
  const map = stepGroupMap(root)
  const nextGroups = map.get(String(stepKeys.value[next])) || []
  const animate = readyForAnim && !reduceMotion.value && next > prevIdx && !!nextGroups.length

  applyVisibility()
  if (!animate) return
  if (mode.value === 'progressive') {
    nextTick(() => requestAnimationFrame(() => animateIn(nextGroups)))
  } else {
    const oldGroups = map.get(String(stepKeys.value[prevIdx])) || []
    nextTick(() => requestAnimationFrame(() => flipFrom(oldGroups, nextGroups)))
  }
}

/** 解析 SVG 结构并重置到第 1 步（无动画） */
function refreshLayers() {
  stopAuto()
  curIdx.value = 0
  readyForAnim = false
  const root = svgRoot()
  if (!root) {
    stepKeys.value = []
    stepNotes.value = {}
    return
  }
  const found = new Map<number, string>()
  root.querySelectorAll('[data-step]').forEach(el => {
    const n = Number(el.getAttribute('data-step'))
    if (!Number.isInteger(n) || n <= 0) return
    const note = (el.getAttribute('data-note') || '').trim()
    if (!found.has(n) || (!found.get(n) && note)) found.set(n, note)
  })
  const keys = Array.from(found.keys()).sort((a, b) => a - b)
  stepKeys.value = keys
  stepNotes.value = Object.fromEntries(found)
  mode.value = keys.length >= 2 ? detectMode(root, keys) : 'progressive'
  smilPaused.value = false
  nextTick(() => {
    if (isStepMode.value) {
      applyVisibility()
      requestAnimationFrame(() => { readyForAnim = true })
    } else {
      try { root.setCurrentTime?.(0) } catch { /* 非动画 SVG 忽略 */ }
    }
  })
}

/* ==================== 导航 ==================== */

function goStep(i: number) {
  if (!isStepMode.value) return
  stopAuto()
  if (i < 0 || i >= stepKeys.value.length || i === curIdx.value) return
  transitionTo(i)
}

function prevStep() { goStep(curIdx.value - 1) }
function nextStep() { goStep(curIdx.value + 1) }

function stopAuto() {
  if (autoTimer) { clearInterval(autoTimer); autoTimer = null }
  autoPlaying.value = false
}

function toggleAuto() {
  if (autoPlaying.value) { stopAuto(); return }
  if (curIdx.value >= stepKeys.value.length - 1) transitionTo(0)
  autoPlaying.value = true
  autoTimer = setInterval(() => {
    if (curIdx.value >= stepKeys.value.length - 1) { stopAuto(); return }
    transitionTo(curIdx.value + 1)
  }, 2600)
}

/* ==================== SMIL 控制（单张动图） ==================== */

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

watch(() => props.svg, () => nextTick(refreshLayers), { flush: 'post' })
onMounted(() => {
  reduceMotion.value = typeof window !== 'undefined'
    && !!window.matchMedia
    && window.matchMedia('(prefers-reduced-motion: reduce)').matches
  nextTick(refreshLayers)
})
onBeforeUnmount(stopAuto)
</script>

<style scoped>
.tpd-wrap {
  margin: 14px 0;
  border: 1px solid var(--border-soft);
  border-radius: var(--radius-md);
  background: var(--paper-bg-soft);
  overflow: hidden;
  transition: box-shadow var(--dur-base) var(--ease-out), border-color var(--dur-base) ease;
}
.tpd-wrap:hover { box-shadow: var(--elev-1); border-color: var(--brand-border); }
.tpd-cap {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 7px 12px;
  border-bottom: 1px solid var(--border-soft);
  background: var(--brand-soft);
  font-size: 12px;
}
.tpd-tag {
  display: inline-flex;
  align-items: center;
  padding: 1px 8px;
  border-radius: var(--radius-pill);
  font-weight: 600;
  color: var(--brand);
  background: var(--paper-card);
  border: 1px solid var(--brand-border);
}
.tpd-tag.anim { color: var(--accent); border-color: color-mix(in srgb, var(--accent) 40%, transparent); }
.tpd-note { color: var(--ink-muted); flex: 1 1 auto; }
.tpd-ctrls { display: inline-flex; gap: 4px; }

.tpd-svg { padding: 14px 18px 10px; overflow-x: auto; outline: none; }
.tpd-svg:focus-visible { box-shadow: inset 0 0 0 2px var(--brand-border); border-radius: 8px; }
.tpd-svg :deep(svg) { display: block; width: 100%; max-width: 100%; height: auto; margin: 0 auto; }
.tpd-wrap.is-steps .tpd-svg { background: var(--paper-card); }

.tpd-bar { padding: 8px 12px 10px; border-top: 1px dashed var(--border-soft); background: var(--paper-card); }
.tpd-progress { height: 3px; border-radius: 2px; background: color-mix(in srgb, var(--ink-muted) 16%, transparent); overflow: hidden; margin-bottom: 9px; }
.tpd-progress i { display: block; height: 100%; border-radius: 2px; background: var(--grad-brand); transition: width 420ms var(--ease-out); }

.tpd-controls { display: flex; flex-wrap: wrap; align-items: center; justify-content: center; gap: 8px; }
.tpd-dots { display: inline-flex; align-items: center; gap: 6px; flex-wrap: wrap; justify-content: center; }
.tpd-dot {
  width: 24px; height: 24px; padding: 0; border-radius: 50%;
  border: 1px solid var(--border-soft); background: var(--paper-bg-soft);
  color: var(--ink-secondary); font-size: 11.5px; font-weight: 700; font-family: inherit;
  cursor: pointer; display: inline-flex; align-items: center; justify-content: center;
  transition: transform var(--dur-base) var(--ease-spring), background-color var(--dur-base) ease, color var(--dur-base) ease, border-color var(--dur-base) ease;
}
.tpd-dot:hover { transform: translateY(-1px); color: var(--ink-primary); }
.tpd-dot.done { background: var(--brand-soft); color: var(--brand); border-color: var(--brand-border); }
.tpd-dot.active { background: var(--brand); color: var(--on-brand); border-color: var(--brand); transform: scale(1.08); box-shadow: 0 0 0 3px var(--brand-soft); }

.tpd-note-box {
  margin-top: 10px; padding: 9px 12px; border-radius: var(--radius-sm);
  border-left: 3px solid var(--brand);
  background: var(--brand-soft); font-size: 13.5px; line-height: 1.6;
  min-height: 40px; box-sizing: border-box; display: flex; align-items: baseline; gap: 8px;
  color: var(--ink-primary);
}
.tpd-note-no { flex: none; font-weight: 600; color: var(--nav-accent); font-size: 12px; }
.tpd-note-text { flex: 1; min-width: 0; }
.tpd-note-enter-active, .tpd-note-leave-active { transition: opacity 200ms ease, transform 200ms var(--ease-out); }
.tpd-note-enter-from { opacity: 0; transform: translateY(5px); }
.tpd-note-leave-to { opacity: 0; transform: translateY(-5px); }
</style>
