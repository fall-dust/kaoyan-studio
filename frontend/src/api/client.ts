import axios, { AxiosError, AxiosRequestConfig } from 'axios'
import { createDiscreteApi } from 'naive-ui'

const { message } = createDiscreteApi(['message'])

export const http = axios.create({
  baseURL: '',
  timeout: 180000,
  withCredentials: true,
})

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
      const msg = body.message || '操作失败'
      message.error(msg.length > 260 ? msg.slice(0, 260) + '…' : msg)
      return Promise.reject(new Error(msg))
    }
    return body?.data !== undefined ? body.data : body
  },
  async (err: AxiosError) => {
    const status = err.response?.status
    const data: any = err.response?.data
    const reqUrl = String(err.config?.url || '')
    if (status === 401 || (status === 403 && reqUrl.includes('/auth/me'))) {
      if (!reqUrl.includes('/auth/login')) {
        onUnauthorized?.()
      }
    }
    const rawMsg = data?.message || err.message || '网络请求失败'
    if (status === 403 && data?.message?.includes('CSRF')) {
      await ensureCsrf(true).catch(() => '')
    }
    const msg = rawMsg.length > 260 ? rawMsg.slice(0, 260) + '…' : rawMsg
    message.error(msg)
    return Promise.reject(err)
  },
)

export const apiGet = <T = any>(url: string, params?: any) => http.get(url, { params }) as unknown as Promise<T>
export const apiPost = <T = any>(url: string, data?: any, cfg?: AxiosRequestConfig) => http.post(url, data, cfg) as unknown as Promise<T>
export const apiPut = <T = any>(url: string, data?: any) => http.put(url, data) as unknown as Promise<T>
export const apiDelete = <T = any>(url: string) => http.delete(url) as unknown as Promise<T>
