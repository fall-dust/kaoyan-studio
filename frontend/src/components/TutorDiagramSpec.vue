<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { NButton } from 'naive-ui'

/**
 * 结构化配图渲染器（精讲配图首选协议）：
 * 模型只输出 diagram JSON（sequence / flow），坐标、配色、字号、箭头全部由这里确定性渲染，
 * 因此不会再出现模型手写 SVG 常见的文字压线、标签重叠、画布裁切问题。
 * - sequence：纵向分步推进，可逐步演示或全部展开；
 * - flow：按 from→to 自动分层排版并画箭头，节点只承载文字与语气。
 */
const props = defineProps<{ spec: any }>()

const steps = computed<any[]>(() => (Array.isArray(props.spec?.steps) ? props.spec.steps : []))
const isSeq = computed(() => props.spec?.type !== 'flow')
const nodes = computed<any[]>(() => (Array.isArray(props.spec?.nodes) ? props.spec.nodes : []))
const edges = computed<any[]>(() => (Array.isArray(props.spec?.edges) ? props.spec.edges : []))

/* ==================== sequence：逐步演示 ==================== */
const revealed = ref(Number.MAX_SAFE_INTEGER)
const playing = ref(false)
let timer: ReturnType<typeof setInterval> | null = null

function stopDemo() {
  if (timer) { clearInterval(timer); timer = null }
  playing.value = false
}

function showAll() {
  stopDemo()
  revealed.value = Math.max(steps.value.length, 1)
}

function demo() {
  if (playing.value) { stopDemo(); return }
  if (steps.value.length < 2) return
  revealed.value = 1
  playing.value = true
  timer = setInterval(() => {
    if (revealed.value >= steps.value.length) { stopDemo(); return }
    revealed.value += 1
  }, 1500)
}

/* ==================== flow：确定性分层布局 ==================== */
const NODE_W = 152
const NODE_H = 56
const GAP_X = 26
const GAP_Y = 62
const PAD = 18
const ROW_MAX = 4

const layout = computed(() => {
  const list = nodes.value
  const level = new Map<string, number>()
  list.forEach((n: any) => level.set(String(n.id), 0))
  for (let it = 0; it < list.length; it++) {
    let changed = false
    for (const e of edges.value) {
      const from = String(e.from)
      const to = String(e.to)
      if (!level.has(from) || !level.has(to)) continue
      if ((level.get(to) as number) < (level.get(from) as number) + 1) {
        level.set(to, (level.get(from) as number) + 1)
        changed = true
      }
    }
    if (!changed) break
  }
  // 行内最多 ROW_MAX 个节点，超出折到下一行，避免长图横向溢出
  const rows: string[][] = []
  const sorted = [...list].sort((a: any, b: any) => (level.get(String(a.id)) as number) - (level.get(String(b.id)) as number))
  let curLevel = -1
  let row: string[] = []
  for (const n of sorted) {
    const lv = level.get(String(n.id)) as number
    if (lv !== curLevel || row.length >= ROW_MAX) {
      if (row.length) rows.push(row)
      row = []
      curLevel = lv
    }
    row.push(String(n.id))
  }
  if (row.length) rows.push(row)

  const rowWidth = (c: number) => c * NODE_W + Math.max(0, c - 1) * GAP_X
  const w = Math.max(rowWidth(Math.min(list.length, ROW_MAX)), rowWidth(1)) + PAD * 2
  const h = Math.max(rows.length, 1) * NODE_H + Math.max(0, rows.length - 1) * GAP_Y + PAD * 2
  const pos = new Map<string, { x: number; y: number }>()
  rows.forEach((r, ri) => {
    const rw = rowWidth(r.length)
    const startX = (w - rw) / 2
    r.forEach((id, ci) => {
      pos.set(id, { x: startX + ci * (NODE_W + GAP_X), y: PAD + ri * (NODE_H + GAP_Y) })
    })
  })
  const lines = edges.value
    .filter((e: any) => pos.has(String(e.from)) && pos.has(String(e.to)))
    .map((e: any) => {
      const a = pos.get(String(e.from)) as { x: number; y: number }
      const b = pos.get(String(e.to)) as { x: number; y: number }
      const x1 = a.x + NODE_W / 2
      const y1 = a.y + NODE_H
      const x2 = b.x + NODE_W / 2
      const y2 = b.y
      const sameRow = Math.abs(y1 - y2) < 2
      const path = sameRow
        ? `M ${a.x + NODE_W} ${a.y + NODE_H / 2} L ${b.x} ${b.y + NODE_H / 2}`
        : `M ${x1} ${y1} C ${x1} ${y1 + (y2 - y1) / 2}, ${x2} ${y2 - (y2 - y1) / 2}, ${x2} ${y2 - 5}`
      return { path, label: String(e.label || ''), lx: (x1 + x2) / 2, ly: (y1 + y2) / 2, sameRow: false }
    })
  return { w, h, pos, lines, nodeMap: new Map(list.map((n: any) => [String(n.id), n])) }
})

function nodePos(id: string) {
  return (layout.value.pos as Map<string, { x: number; y: number }>).get(id) || { x: 0, y: 0 }
}

onBeforeUnmount(stopDemo)
</script>

<template>
  <div class="tds-wrap">
    <div class="tds-cap">
      <span class="tds-tag">{{ isSeq ? '分步解析图' : '结构关系图' }}</span>
      <span class="tds-title">
        {{ spec?.title || 'AI 辅助绘制（非原题题图）' }}
        <em v-if="spec?.caption">· {{ spec.caption }}</em>
      </span>
      <span v-if="isSeq && steps.length > 2" class="tds-ctrls">
        <NButton size="tiny" quaternary @click="demo">{{ playing ? '⏸ 暂停演示' : '▶ 逐步演示' }}</NButton>
        <NButton size="tiny" quaternary @click="showAll">全部展开</NButton>
      </span>
    </div>

    <!-- sequence：纵向分步推进 -->
    <div v-if="isSeq" class="tds-steps">
      <div
        v-for="(st, i) in steps"
        :key="i"
        class="tds-step"
        :class="{ 'is-hidden': i >= revealed, 'is-last': i === steps.length - 1 }"
      >
        <div class="tds-rail"><span class="tds-no">{{ i + 1 }}</span></div>
        <div class="tds-card">
          <div class="tds-label">{{ st.label }}</div>
          <div v-if="st.note" class="tds-note2">{{ st.note }}</div>
          <ul v-if="st.items && st.items.length" class="tds-items">
            <li v-for="(it, j) in st.items" :key="j">{{ it }}</li>
          </ul>
        </div>
      </div>
    </div>

    <!-- flow：自动分层 + 箭头连线 -->
    <div v-else class="tds-flow">
      <svg :viewBox="`0 0 ${layout.w} ${layout.h}`" role="img" :aria-label="spec?.title || '结构关系图'">
        <defs>
          <marker id="tds-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
            <path d="M 0 0 L 10 5 L 0 10 z" class="tds-arrow-head" />
          </marker>
        </defs>
        <g class="tds-edges">
          <path
            v-for="(ln, i) in layout.lines"
            :key="`e${i}`"
            :d="ln.path"
            class="tds-edge"
            marker-end="url(#tds-arrow)"
          />
          <text v-for="(ln, i) in layout.lines" :key="`t${i}`" v-show="ln.label"
                :x="ln.lx" :y="ln.ly - 6" class="tds-edge-label">{{ ln.label }}</text>
        </g>
        <g v-for="n in nodes" :key="n.id" class="tds-node" :class="`tone-${n.tone || 'main'}`"
           :transform="`translate(${nodePos(n.id).x}, ${nodePos(n.id).y})`">
          <rect :width="152" :height="56" rx="10" ry="10" />
          <text :x="76" :y="n.desc ? 24 : 33" text-anchor="middle" class="tds-node-label">{{ n.label }}</text>
          <text v-if="n.desc" :x="76" :y="43" text-anchor="middle" class="tds-node-desc">{{ n.desc }}</text>
        </g>
      </svg>
    </div>
  </div>
</template>

<style scoped>
.tds-wrap {
  margin: 14px 0;
  border: 1px solid var(--border-soft);
  border-radius: var(--radius-md);
  background: var(--paper-bg-soft);
  overflow: hidden;
  transition: box-shadow var(--dur-base) var(--ease-out), border-color var(--dur-base) ease;
}
.tds-wrap:hover { box-shadow: var(--elev-1); border-color: var(--brand-border); }
.tds-cap {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 7px 12px;
  border-bottom: 1px solid var(--border-soft);
  background: var(--brand-soft);
  font-size: 12px;
}
.tds-tag {
  display: inline-flex;
  align-items: center;
  padding: 1px 8px;
  border-radius: var(--radius-pill);
  font-weight: 600;
  color: var(--brand);
  background: var(--paper-card);
  border: 1px solid var(--brand-border);
}
.tds-title { flex: 1 1 auto; min-width: 0; color: var(--ink-secondary); font-weight: 600; }
.tds-title em { font-style: normal; font-weight: 400; color: var(--ink-muted); }
.tds-ctrls { display: inline-flex; gap: 4px; }

/* ---- sequence ---- */
.tds-steps { padding: 14px 16px 16px; background: var(--paper-card); }
.tds-step { display: flex; gap: 10px; animation: tds-in 300ms var(--ease-out) both; }
.tds-step.is-hidden { display: none; }
.tds-rail { position: relative; flex: none; width: 26px; display: flex; justify-content: center; }
.tds-rail::after {
  content: '';
  position: absolute;
  top: 26px;
  bottom: -2px;
  width: 2px;
  background: linear-gradient(var(--brand-border), color-mix(in srgb, var(--brand-border) 35%, transparent));
}
.tds-step.is-last .tds-rail::after { display: none; }
.tds-no {
  width: 24px; height: 24px; border-radius: 50%;
  display: inline-flex; align-items: center; justify-content: center;
  font-size: 12px; font-weight: 700;
  color: var(--on-brand); background: var(--brand);
  box-shadow: 0 0 0 3px var(--brand-soft);
  flex: none; margin-top: 2px;
}
.tds-card { flex: 1 1 auto; min-width: 0; padding-bottom: 14px; }
.tds-label { font-size: 14px; font-weight: 600; color: var(--ink-primary); line-height: 1.5; }
.tds-note2 { margin-top: 2px; font-size: 13px; color: var(--ink-secondary); line-height: 1.6; }
.tds-items {
  margin: 6px 0 0; padding: 0; list-style: none;
  display: flex; flex-wrap: wrap; gap: 6px;
}
.tds-items li {
  padding: 2px 9px; border-radius: var(--radius-pill);
  font-size: 12.5px; color: var(--brand);
  background: var(--brand-soft);
  border: 1px solid var(--brand-border);
}
@keyframes tds-in {
  from { opacity: 0; transform: translateY(6px); }
  to { opacity: 1; transform: none; }
}

/* ---- flow ---- */
.tds-flow { padding: 10px 12px 8px; background: var(--paper-card); }
.tds-flow svg { display: block; width: 100%; max-width: 100%; height: auto; margin: 0 auto; }
.tds-edge { fill: none; stroke: var(--brand-border); stroke-width: 1.6; }
.tds-arrow-head { fill: var(--brand); }
.tds-edge-label { font-size: 11.5px; fill: var(--ink-muted); text-anchor: middle; font-family: sans-serif; }
.tds-node rect { fill: var(--paper-bg-soft); stroke: var(--brand-border); stroke-width: 1.4; }
.tds-node.tone-main rect { fill: var(--brand-soft); }
.tds-node.tone-accent rect { fill: color-mix(in srgb, var(--accent) 12%, var(--paper-card)); stroke: color-mix(in srgb, var(--accent) 42%, transparent); }
.tds-node.tone-muted rect { fill: var(--paper-card); stroke: var(--border-soft); }
.tds-node.tone-ok rect { fill: color-mix(in srgb, var(--success, #2F5D50) 12%, var(--paper-card)); }
.tds-node-label { font-size: 13px; font-weight: 600; fill: var(--ink-primary); font-family: sans-serif; }
.tds-node-desc { font-size: 11.5px; fill: var(--ink-secondary); font-family: sans-serif; }
.tds-node.tone-muted .tds-node-label { fill: var(--ink-secondary); }
</style>
