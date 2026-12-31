import axios, { AxiosError, AxiosRequestConfig } from 'axios'
import { createDiscreteApi } from 'naive-ui'

declare module 'axios' {
  interface AxiosRequestConfig {
    silent?: boolean
  }
}

// 统一放在顶部居中：右下角被后台任务条、上传进度等浮层占用，提示会被遮住；同屏最多 3 条
const { message } = createDiscreteApi(['message'], {
  messageProviderProps: { placement: 'top', max: 3, duration: 4000, containerStyle: 'top: 64px' },
})

export const http = axios.create({
  baseURL: '',
  timeout: 180000,
  withCredentials: true,
})

// 同一条错误消息在 2.5s 窗口内只弹一次，避免并行请求或定时轮询刷屏
const lastErrorToastAt = new Map<string, number>()
function notifyError(raw: unknown) {
  const s = String(raw || '操作失败')
  const msg = s.length > 260 ? s.slice(0, 260) + '…' : s
  const now = Date.now()
  const prev = lastErrorToastAt.get(msg) || 0
  if (now - prev < 2500) return
  lastErrorToastAt.set(msg, now)
  if (lastErrorToastAt.size > 120) {
    for (const [k, t] of lastErrorToastAt) {
      if (now - t > 10000) lastErrorToastAt.delete(k)
    }
  }
  message.error(msg)
}

let csrfToken = ''
let csrfPromise: Promise<string> | null = null

export async function ensureCsrf(force = false): Promise<string> {
  if (csrfToken && !force) return csrfToken
  if (!csrfPromise || force) {
    csrfPromise = (async () => {
      // 后端 CsrfController/Security 生成 XSRF-TOKEN cookie
      await axios.get('/api/auth/csrf', { withCredentials: true })
      const m = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/)
      csrfToken = m ? decodeURIComponent(m[1]) : ''
      return csrfToken
    })().finally(() => { csrfPromise = null })
  }
  return csrfPromise
}

http.interceptors.request.use(async (cfg) => {
  const method = (cfg.method || 'get').toUpperCase()
  if (['POST', 'PUT', 'DELETE', 'PATCH'].includes(method)) {
    const token = await ensureCsrf()
    if (token) cfg.headers['X-XSRF-TOKEN'] = token
    if (!(cfg.data instanceof FormData)) {
      cfg.headers['Content-Type'] = cfg.headers['Content-Type'] || 'application/json'
    }
  }
  return cfg
})

let onUnauthorized: (() => void) | null = null
export function setUnauthorizedHandler(fn: () => void) { onUnauthorized = fn }

http.interceptors.response.use(
  (res) => {
    const body = res.data
    if (body && typeof body === 'object' && 'code' in body && body.code !== 0) {
      if (!res.config.silent) notifyError(body.message || '操作失败')
      return Promise.reject(new Error(body.message || '操作失败'))
    }
    return body?.data !== undefined ? body.data : body
  },
  async (err: AxiosError) => {
    const status = err.response?.status
    const data: any = err.response?.data
    const reqUrl = String(err.config?.url || '')
    const silent = !!err.config?.silent
    if (status === 401 || (status === 403 && reqUrl.includes('/auth/me'))) {
      if (!['/auth/login', '/auth/register', '/auth/username-availability'].some(path => reqUrl.includes(path))) {
        onUnauthorized?.()
      }
    }
    const rawMsg = data?.message
      || (typeof data === 'string' && data.trim() ? data.trim().slice(0, 200) : '')
      || (status ? `操作未完成（HTTP ${status}），请刷新页面后重试` : (err.code === 'ECONNABORTED' ? '请求超时，请稍后重试' : '网络连接失败，请检查后端服务是否已启动'))
    if (status === 403 && data?.message?.includes('CSRF')) {
      await ensureCsrf(true).catch(() => '')
    }
    if (!silent) notifyError(rawMsg)
    // 让调用方 catch 到的 message 也是同一句友好文案，避免各处直接把 "Network Error" 弹给用户
    try { (err as any).message = rawMsg } catch { /* 只读错误对象时忽略 */ }
    return Promise.reject(err)
  },
)

export const apiGet = <T = any>(url: string, params?: any, cfg?: AxiosRequestConfig) => http.get(url, { ...cfg, params }) as unknown as Promise<T>
export const apiPost = <T = any>(url: string, data?: any, cfg?: AxiosRequestConfig) => http.post(url, data, cfg) as unknown as Promise<T>
export const apiPut = <T = any>(url: string, data?: any) => http.put(url, data) as unknown as Promise<T>
export const apiDelete = <T = any>(url: string, cfg?: AxiosRequestConfig) => http.delete(url, cfg) as unknown as Promise<T>
