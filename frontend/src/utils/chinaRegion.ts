/**
 * 中国省市区行政区划数据（来源：element-china-area-data / 民政部行政区划，31 个省级单位）
 * 统一成 Naive UI NCascader 可用的 { value, label, children } 树，并提供「存储文本 <-> 区划代码」互转：
 *   - 存储文本格式与 Naive 展示一致：「山东省 / 济南市 / 历下区」
 *   - 兼容旧版自由文本（如「济南」「河南南阳」），能匹配到区划则自动回填，匹配不到由组件降级提示
 */
import { regionData } from 'element-china-area-data'

export type RegionDepth = 2 | 3

export interface RegionNode {
  value: string
  label: string
  children?: RegionNode[]
  // 兼容 Naive UI CascaderOption 的索引签名约束
  [key: string]: unknown
}

const MUNICIPALITIES = new Set(['北京市', '天津市', '上海市', '重庆市'])
// 数据里「省直辖县级行政区划 / 自治区直辖县级行政区划」只是一个分组壳，县级单位直接上提到省级
const DIRECT_COUNTY_WRAPPER = /直辖县级行政区划$/

interface RawItem {
  value: string
  label: string
  children?: RawItem[]
}

function normalizeTree(raw: RawItem[]): RegionNode[] {
  return raw.map(p => {
    const rawCities = Array.isArray(p.children) ? p.children : []
    let cities: RawItem[]
    if (MUNICIPALITIES.has(p.label)) {
      // 直辖市：去掉「市辖区 / 县」这一层空壳，区县直接挂到直辖市下
      cities = []
      for (const c of rawCities) {
        if (/^(市辖区|县)$/.test(c.label) && Array.isArray(c.children) && c.children.length) cities.push(...c.children)
        else cities.push(...(c.children && c.children.length ? c.children : [c]))
      }
    } else {
      // 省直辖县级单位：上提成省级直属节点（自身即叶子）
      cities = []
      for (const c of rawCities) {
        if (DIRECT_COUNTY_WRAPPER.test(c.label) && Array.isArray(c.children) && c.children.length) cities.push(...c.children)
        else cities.push(c)
      }
    }
    return {
      value: p.value,
      label: p.label,
      children: cities.map(c => ({
        value: c.value,
        label: c.label,
        children: c.children && c.children.length ? c.children.map(a => ({ value: a.value, label: a.label })) : undefined,
      })),
    }
  })
}

const FULL_TREE: RegionNode[] = normalizeTree(regionData as unknown as RawItem[])

// 两级树（省 -> 市）：直辖市本身就是「市」，作为叶子节点；其余省只保留到市级
const CITY_TREE: RegionNode[] = FULL_TREE.map(p => {
  if (MUNICIPALITIES.has(p.label)) return { value: p.value, label: p.label }
  return {
    value: p.value,
    label: p.label,
    children: (p.children || []).map(c => ({ value: c.value, label: c.label })),
  }
})

const TREES: Record<RegionDepth, RegionNode[]> = {
  2: CITY_TREE,
  3: FULL_TREE,
}

export function regionTreeOf(depth: RegionDepth): RegionNode[] {
  return TREES[depth] || FULL_TREE
}

/** 去掉行政区划通名后缀，用于兼容「河南南阳」这类旧版自由文本 */
function stripAdminSuffix(name: string): string {
  return name.replace(/(壮族自治区|回族自治区|维吾尔自治区|自治区|特别行政区|自治州|自治县|自治旗|地区|省|市|盟|区|县|旗)$/u, '')
}

function splitTokens(text: string): string[] {
  return text.split(/[\s/·,，、>\\|—\-]+/u).map(s => s.trim()).filter(Boolean)
}

function compactRaw(text: string): string {
  return splitTokens(text).join('')
}

function compactCore(text: string): string {
  return splitTokens(text).map(stripAdminSuffix).join('')
}

function joinCore(labels: string[]): string {
  return labels.map(stripAdminSuffix).join('')
}

interface RegionIndex {
  /** 叶子代码 -> 完整路径文本「山东省 / 济南市 / 历下区」 */
  labelByCode: Map<string, string>
  /** 叶子代码 -> 末级名称（供筛选/校验用） */
  leafNameByCode: Map<string, string>
  /** 全路径（原样）-> 代码 */
  codeByRawPath: Map<string, string>
  /** 全路径（去通名后缀）-> 代码 */
  codeByCorePath: Map<string, string>
  /** 末级名称（原样 / 去后缀）-> 代码（可能多义，仅取首个） */
  codeByLeafName: Map<string, string>
}

function buildIndex(tree: RegionNode[]): RegionIndex {
  const idx: RegionIndex = {
    labelByCode: new Map(),
    leafNameByCode: new Map(),
    codeByRawPath: new Map(),
    codeByCorePath: new Map(),
    codeByLeafName: new Map(),
  }
  const walk = (nodes: RegionNode[], trail: string[]) => {
    for (const n of nodes) {
      const path = [...trail, n.label]
      if (n.children && n.children.length) {
        walk(n.children, path)
      } else {
        idx.labelByCode.set(n.value, path.join(' / '))
        idx.leafNameByCode.set(n.value, n.label)
        idx.codeByRawPath.set(path.join(''), n.value)
        idx.codeByCorePath.set(joinCore(path), n.value)
        if (!idx.codeByLeafName.has(n.label)) idx.codeByLeafName.set(n.label, n.value)
        const core = stripAdminSuffix(n.label)
        if (core && !idx.codeByLeafName.has(core)) idx.codeByLeafName.set(core, n.value)
      }
    }
  }
  walk(tree, [])
  return idx
}

const INDEXES: Record<RegionDepth, RegionIndex> = {
  2: buildIndex(CITY_TREE),
  3: buildIndex(FULL_TREE),
}

/** 把已保存的文本（或区划代码）解析为该层级树的叶子代码；解析不到返回 null */
export function resolveRegionCode(text: string | null | undefined, depth: RegionDepth = 3): string | null {
  const raw = String(text ?? '').trim()
  if (!raw) return null
  const idx = INDEXES[depth] || INDEXES[3]
  // 已经是区划代码（2~6 位数字）
  if (/^\d{2,6}$/.test(raw)) return idx.labelByCode.has(raw) ? raw : null
  return (
    idx.codeByRawPath.get(compactRaw(raw)) ??
    idx.codeByCorePath.get(compactCore(raw)) ??
    idx.codeByLeafName.get(raw) ??
    idx.codeByLeafName.get(stripAdminSuffix(raw)) ??
    idx.codeByLeafName.get(compactCore(raw)) ??
    null
  )
}

/** 叶子代码 -> 完整路径文本「山东省 / 济南市 / 历下区」 */
export function regionLabelPath(code: string | number | null | undefined, depth: RegionDepth = 3): string | null {
  if (code == null || code === '') return null
  const idx = INDEXES[depth] || INDEXES[3]
  return idx.labelByCode.get(String(code)) ?? null
}

/** 全部叶子选项（扁平），如用于检索校验 */
export function regionLeaves(depth: RegionDepth = 3): { code: string; label: string }[] {
  const idx = INDEXES[depth] || INDEXES[3]
  return Array.from(idx.labelByCode.entries()).map(([code, label]) => ({ code, label }))
}