/**
 * 新系统题图闸门（fig-gate）
 * 规则：扫描 studio_question（stem_md/analysis_md/answer_md/modules_json）、studio_kb_doc.content_md、
 * 激活的 studio_ai_answer_version.blocks_json 中所有 /uploads/... 图片 URL，
 * 逐个 HTTP GET http://127.0.0.1:8788/uploads/... 验证 status === 200 且非空占位字节，任一失败以非零码退出。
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
  ['studio_question', "SELECT CONCAT_WS('\\n', COALESCE(stem_md,''), COALESCE(analysis_md,''), COALESCE(answer_md,''), COALESCE(modules_json,'')) FROM studio_question"],
  ['studio_kb_doc', "SELECT COALESCE(content_md,'') FROM studio_kb_doc"],
  ['studio_ai_answer_version(active)', "SELECT COALESCE(blocks_json,'') FROM studio_ai_answer_version WHERE is_active=1"],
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

;(async () => {
  const failures = []
  for (let i = 0; i < urls.length; i++) {
    const u = urls[i]
    const url = base + encodeURI(u)
    try {
      const res = await fetch(url)
      const buf = Buffer.from(await res.arrayBuffer())
      if (res.status !== 200 || buf.length === 0) failures.push({ url: u, status: res.status, bytes: buf.length })
    } catch (e) {
      failures.push({ url: u, error: String(e.message || e) })
    }
  }
  const reportDir = path.resolve(__dirname, '../runtime/tmp/audit')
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
