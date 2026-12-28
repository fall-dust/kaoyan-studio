/**
 * 空间环境变量（环境参数）统一解析与消费工具。
 *
 * 契约原则：
 * 1. 环境变量来自空间 settingsJson.env 的显式键值对，绝不根据空间 code 静默猜测业务参数。
 * 2. 视图/页面读取参数的有效值优先级：URL 显式 query 参数 > 当前空间环境变量 env > 调用方给定默认值。
 * 3. 所有返回值均为响应式 Ref：URL 参数变化、切换空间、或实时修改当前空间 env 保存后，视图立即响应。
 */
import { computed, type ComputedRef } from 'vue'
import { useRoute } from 'vue-router'
import { useAppStore } from '@/stores/app'

const KEY_RE = /^[A-Za-z_][A-Za-z0-9_.-]{0,39}$/

export function firstQueryStr(v: unknown): string {
  if (Array.isArray(v)) return v.length ? String(v[0] ?? '').trim() : ''
  return v == null ? '' : String(v).trim()
}

export function parseEnvFromSettings(settingsRaw: unknown): Record<string, string> {
  let settings: any = {}
  if (settingsRaw && typeof settingsRaw === 'object') settings = settingsRaw
  else if (typeof settingsRaw === 'string') {
    try { settings = JSON.parse(settingsRaw || '{}') } catch { settings = {} }
  }
  const env = settings?.env
  if (!env || typeof env !== 'object' || Array.isArray(env)) return {}
  const out: Record<string, string> = {}
  for (const [k, v] of Object.entries(env)) {
    if (!KEY_RE.test(k)) continue
    if (v == null || v === '') continue
    if (typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean') out[k] = String(v)
  }
  return out
}

export function envFromSubsystem(sub: any): Record<string, string> {
  if (!sub) return {}
  return parseEnvFromSettings(sub.settingsJson ?? sub.settings_json)
}

export function useSpaceEnv() {
  const route = useRoute()
  const app = useAppStore()

  /** 当前生效环境所属空间：优先匹配 URL space=code，其次全局激活空间 */
  const envSubsystem = computed<any>(() => {
    const list: any[] = app.subsystems || []
    const spaceCode = firstQueryStr(route.query.space)
    if (spaceCode) {
      const byCode = list.find(s => String(s.code) === spaceCode)
      if (byCode) return byCode
    }
    return list.find(s => Number(s.id) === Number(app.activeSubsystemId)) || null
  })

  const env = computed<Record<string, string>>(() => envFromSubsystem(envSubsystem.value))

  function param(key: string, fallback = ''): ComputedRef<string> {
    return computed<string>(() => {
      const q = firstQueryStr((route.query as any)[key])
      if (q !== '') return q
      const e = env.value[key]
      if (e !== undefined && String(e).trim() !== '') return String(e).trim()
      return fallback
    })
  }

  function numParam(key: string, fallback = 0): ComputedRef<number> {
    return computed<number>(() => {
      const raw = param(key, '').value
      const n = Number(raw)
      return Number.isFinite(n) && raw !== '' ? n : fallback
    })
  }

  return { env, envSubsystem, param, numParam }
}

export function useSpaceParam(key: string, fallback = ''): ComputedRef<string> {
  return useSpaceEnv().param(key, fallback)
}
