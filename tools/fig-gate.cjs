/**
 * 新系统题图闸门（fig-gate）
 * 规则：扫描 studio_question（题干/答案/解析 Markdown、figures/modules/meta JSON）
 * 登录后（默认 owner，可用 FIG_GATE_USERNAME/FIG_GATE_PASSWORD 或 KAOYAN_OWNER_PASSWORD 覆盖）
 * 逐个 HTTP GET http://127.0.0.1:8788/uploads/... 验证 status === 200 且非空，任一失败以非零码退出。
 * 说明：AssetAccessFilter 对私有 USER 题及共享包资产做了登录/归属保护（防匿名泄露私有题图），
 * 因此门禁使用有权限的登录会话检查文件真实存在且可读，而不是要求私有题图匿名公开。
 * 用法：node tools/fig-gate.cjs   （可选环境变量 BASE_URL 覆盖默认 http://127.0.0.1:8788）
 */
const { execFileSync } = require('node:child_process')
const path = require('node:path')
const fs = require('node:fs')

const MYSQL = 'C:\\Program Files\\MySQL\\MySQL Server 8.0\\bin\\mysql.exe'
const DB_PWD = process.env.KAOYAN_DB_PASSWORD || (() => {
  try { return execFileSync('powershell', ['-NoProfile', '-Command', "[Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD','User')"], { encoding: 'utf8' }).trim() } catch { return '' }
})()
if (!DB_PWD) { console.error('[fig-gate] 缺少 KAOYAN_DB_PASSWORD 环境变量'); process.exit(2) }

function sql(query) {
  const buf = execFileSync(MYSQL, ['-h', '127.0.0.1', '-u', 'kaoyan', '-p' + DB_PWD, 'kaoyan', '--batch', '--raw', '-N', '-e', query], { maxBuffer: 64 * 1024 * 1024 })
  return buf.toString('utf8')
}

const sources = [
  ['studio_question', "SELECT CONCAT_WS('\\n', COALESCE(stem_md,''), COALESCE(analysis_md,''), COALESCE(answer_md,''), COALESCE(figures_json,''), COALESCE(modules_json,''), COALESCE(meta_json,'')) FROM studio_question"],
]

const urlSet = new Set()
for (const [name, q] of sources) {
  const text = sql(q)
  const re = /\/uploads\/[A-Za-z0-9_\-./%\u4e00-\u9fa5]+\.(?:png|jpe?g|gif|webp|svg|bmp)/gi
  let m
  let count = 0
  while ((m = re.exec(text))) { urlSet.add(m[0]); count++ }
  console.log(`[fig-gate] 扫描 ${name}: 命中引用 ${count} 处`)
}

const urls = [...urlSet].sort()
console.log(`[fig-gate] 去重后共 ${urls.length} 个 /uploads/ 图片 URL，开始 HTTP 可达性检查…`)
const base = process.env.BASE_URL || 'http://127.0.0.1:8788'

function readEnvOrUser(name) {
  if (process.env[name]) return process.env[name]
  try {
    return execFileSync('powershell', ['-NoProfile', '-Command', `[Environment]::GetEnvironmentVariable('${name}','User')`], { encoding: 'utf8' }).trim()
  } catch { return '' }
}

function collectCookies(jar, res) {
  const raw = typeof res.headers.getSetCookie === 'function' ? res.headers.getSetCookie() : []
  const list = raw.length ? raw : (res.headers.get('set-cookie') ? [res.headers.get('set-cookie')] : [])
  for (const line of list) {
    const pair = String(line).split(';')[0]
    const idx = pair.indexOf('=')
    if (idx > 0) jar[pair.slice(0, idx).trim()] = pair.slice(idx + 1).trim()
  }
}

function cookieHeader(jar) {
  return Object.entries(jar).map(([k, v]) => `${k}=${v}`).join('; ')
}

async function loginSession() {
  const username = process.env.FIG_GATE_USERNAME || 'owner'
  const password = process.env.FIG_GATE_PASSWORD || readEnvOrUser('KAOYAN_OWNER_PASSWORD')
  if (!password) { console.error('[fig-gate] 缺少 KAOYAN_OWNER_PASSWORD（或 FIG_GATE_PASSWORD）环境变量'); process.exit(2) }
  const jar = {}
  const csrfRes = await fetch(base + '/api/auth/csrf', { headers: { Cookie: cookieHeader(jar) } })
  collectCookies(jar, csrfRes)
  const csrfJson = await csrfRes.json()
  const token = csrfJson?.data?.token
  const loginRes = await fetch(base + '/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': token, Cookie: cookieHeader(jar) },
    body: JSON.stringify({ username, password }),
  })
  collectCookies(jar, loginRes)
  const loginJson = await loginRes.json().catch(() => null)
  if (!loginRes.ok || (loginJson && loginJson.code !== 0)) {
    console.error(`[fig-gate] 登录检查账号 ${username} 失败：HTTP ${loginRes.status} ${JSON.stringify(loginJson)}`)
    process.exit(2)
  }
  return cookieHeader(jar)
}

;(async () => {
  const cookie = await loginSession()
  const failures = []
  for (let i = 0; i < urls.length; i++) {
    const u = urls[i]
    const url = base + encodeURI(u)
    try {
      const res = await fetch(url, { headers: { Cookie: cookie } })
      const buf = Buffer.from(await res.arrayBuffer())
      if (res.status !== 200 || buf.length === 0) failures.push({ url: u, status: res.status, bytes: buf.length })
    } catch (e) {
      failures.push({ url: u, error: String(e.message || e) })
    }
  }
  const reportDir = path.resolve(__dirname, '../../运行数据/kaoyan-studio/tmp/audit')
  fs.mkdirSync(reportDir, { recursive: true })
  const report = { checkedAt: new Date().toISOString(), total: urls.length, ok: urls.length - failures.length, failed: failures.length, failures }
  fs.writeFileSync(path.join(reportDir, 'fig-gate-latest.json'), JSON.stringify(report, null, 2))
  console.log(`[fig-gate] 结果：通过 ${report.ok} / ${report.total}，失败 ${report.failed}`)
  if (failures.length) {
    console.error('[fig-gate] 失败明细：', JSON.stringify(failures.slice(0, 20), null, 2))
    process.exit(1)
  }
  console.log('[fig-gate] PASS：全部引用题图 HTTP 200 且非空。')
  process.exit(0)
})()
