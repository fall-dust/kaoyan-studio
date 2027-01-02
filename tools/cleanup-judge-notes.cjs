/**
 * 一次性数据清洗（2027-01-02，已执行）：判卷讲评「原卷转录回声」剥离 + 四要素合并结果固化。
 *
 * 背景：
 *  - 旧判卷报告把考生作答原文以「我的作答（原卷转录）：…」开头写进 note_md / review_json.answer，
 *    与题卡左列「本批次作答」框重复；部分旧 note_md 还存在四要素双份。
 *  - 前端已在唯一收口 frontend/src/utils/judgeNote.ts 的 composeJudgeNoteMarkdown 内完成
 *    「转录回声剥离 + 四要素槽位归并/增量去重」。本脚本用同一实现（esbuild 打包后在本机
 *    headless Chromium 的 DOMParser 中执行，保证 HTML→GFM 与页面逐字一致）批量固化到数据库。
 *
 * 清洗对象（可写投影，两表同批处理）：
 *  - studio_study_session_item（PK id；同步 updated_at=NOW(3)，与 updateItemNote 一致）
 *  - studio_answer_record（复合 PK uid+question_id；后端镜像该表时不更新 updated_at，本脚本照做）
 * 镜像语义严格对齐 StudySessionService.updateItemNote / mirrorReviewNote：
 *  - review_json 为 JSON 对象：复制全部原键，仅覆盖 noteMd/comment=清洗稿，并置 noteEditedByUser=true
 *    （等价于「用户逐题打开编辑弹窗并保存」，此后前端短路、不再重复合并，幂等）；
 *  - review_json 为字符串标量 / NULL：review_json 原样保留，只更新 note_md（后端 mirrorReviewNote 返回 null）。
 *  - review_json.answer/raw/lostPoints 等原始判卷字段一律保留作审计留档，不删除。
 *
 * 明确不改：
 *  - studio_practice_attempt.ai_review_json（append-only 判分流水；转录在 ai.transcript/process，
 *    历史页签 attemptComment 不读取该字段，页面不展示，保持流水不可变）。
 *  - 共享包表（不含 note/review 字段）。
 *
 * 安全：
 *  - 默认 dry-run：只读导出 + 转换 + 写报告/预镜像/回滚 SQL 到
 *    运行数据/kaoyan-studio/tmp/cleanup-notes/，绝不写库；
 *  - --apply 才在单事务内执行 apply-*.sql（hex 编码防转义），执行后自动重导校验 0 变更；
 *  - 执行前请先运行 tools/backup-mysql.ps1 做全库 mysqldump，并保留本脚本生成的 preimage-*.jsonl
 *    与 rollback-*.sql（行级回滚）。
 *
 * 依赖：esbuild（frontend/node_modules）、playwright-core（可用 PLAYWRIGHT_CORE_PATH 指定）、
 * 本机 Chromium（可用 CHROMIUM_EXE 指定）。
 */
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const ROOT = path.resolve(__dirname, '..') // kaoyan-studio
const WS = path.resolve(ROOT, '..') // 智能体工作空间
const FRONTEND = path.join(ROOT, 'frontend')
const MYSQL = 'C:\\Program Files\\MySQL\\MySQL Server 8.0\\bin\\mysql.exe'
const DB = 'kaoyan'
const APPLY = process.argv.includes('--apply')
const OUT_DIR = path.join(WS, '运行数据', 'kaoyan-studio', 'tmp', 'cleanup-notes')
fs.mkdirSync(OUT_DIR, { recursive: true })
const TS = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14)
const REPORT = path.join(OUT_DIR, `cleanup-report-${TS}.json`)
const PREIMAGE = path.join(OUT_DIR, `preimage-${TS}.jsonl`)
const ROLLBACK_SQL = path.join(OUT_DIR, `rollback-${TS}.sql`)
const APPLY_SQL = path.join(OUT_DIR, `apply-${TS}.sql`)
const RESIDUAL = path.join(OUT_DIR, `residual-${TS}.json`)

const DB_PWD = process.env.KAOYAN_DB_PASSWORD || ''
if (!DB_PWD) {
  console.error('[cleanup] 缺少 KAOYAN_DB_PASSWORD 环境变量')
  process.exit(2)
}

const cnf = path.join(os.tmpdir(), `knclean_${process.pid}_${Date.now()}.cnf`)
fs.writeFileSync(
  cnf,
  `[client]\nhost=127.0.0.1\nport=3306\nuser=kaoyan\npassword=${DB_PWD}\ndefault-character-set=utf8mb4\n`,
  'ascii',
)

function mysqlRows(sql) {
  const out = execFileSync(
    MYSQL,
    [`--defaults-file=${cnf}`, '-D', DB, '--batch', '--raw', '--skip-column-names', '-e', sql],
    { encoding: 'utf8', maxBuffer: 1024 * 1024 * 1024 },
  )
  return out.split(/\r?\n/).filter((l) => l.length).map((l) => JSON.parse(l))
}
function mysqlExecStdin(sql) {
  return execFileSync(
    MYSQL,
    [`--defaults-file=${cnf}`, '-D', DB, '--default-character-set=utf8mb4', '--max_allowed_packet=512M'],
    { input: sql, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 },
  )
}
const hex = (s) => Buffer.from(String(s ?? ''), 'utf8').toString('hex')
const lit = (s) => (s == null ? 'NULL' : `CONVERT(0x${hex(s)} USING utf8mb4)`)
const isPlainObject = (v) => !!v && typeof v === 'object' && !Array.isArray(v)

// 库内业务列多为 utf8mb4_unicode_ci，而 CONVERT(... USING utf8mb4) 的字面量默认取连接/服务器
// 排序规则（MySQL 8 常为 utf8mb4_0900_ai_ci），直接与 uid 列做 `=` 会报 ERROR 1267。
// 运行时探测 uid 列排序规则，在会话 SET NAMES 与 uid 比较表达式上显式对齐，apply/rollback 同口径。
function detectUidCollation() {
  try {
    const rows = mysqlRows(
      "SELECT JSON_OBJECT('c', COLLATION_NAME) AS j FROM information_schema.COLUMNS " +
        "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='studio_answer_record' AND COLUMN_NAME='uid'",
    )
    return (rows[0] && rows[0].c) || 'utf8mb4_unicode_ci'
  } catch {
    return 'utf8mb4_unicode_ci'
  }
}
const UID_COLLATION = detectUidCollation()
const SET_NAMES_SQL = `SET NAMES utf8mb4 COLLATE ${UID_COLLATION};`
const uidLit = (v) => `CONVERT(0x${hex(String(v ?? ''))} USING utf8mb4) COLLATE ${UID_COLLATION}`

function loadPlaywright() {
  const candidates = [
    process.env.PLAYWRIGHT_CORE_PATH,
    path.join(WS, '运行数据', 'kaoyan-studio', 'tmp', 'qa-readpos', 'node_modules', 'playwright-core'),
    path.join(FRONTEND, 'node_modules', 'playwright-core'),
  ].filter(Boolean)
  for (const c of candidates) {
    try {
      return require(c)
    } catch {
      /* try next */
    }
  }
  try {
    return require('playwright-core')
  } catch {
    /* ignore */
  }
  throw new Error('未找到 playwright-core，请设置 PLAYWRIGHT_CORE_PATH')
}

async function buildBrowserComposer() {
  const esbuild = require(path.join(FRONTEND, 'node_modules', 'esbuild'))
  const built = esbuild.buildSync({
    entryPoints: [path.join(FRONTEND, 'src', 'utils', 'judgeNote.ts')],
    bundle: true,
    format: 'iife',
    globalName: '__judge',
    platform: 'browser',
    write: false,
    logLevel: 'silent',
  })
  const { chromium } = loadPlaywright()
  const exeCandidates = [
    process.env.CHROMIUM_EXE,
    'C:/Users/21762/AppData/Local/ms-playwright/chromium-1243/chrome-win64/chrome.exe',
  ].filter(Boolean)
  const launchOpts = { headless: true }
  for (const exe of exeCandidates) {
    if (fs.existsSync(exe)) {
      launchOpts.executablePath = exe
      break
    }
  }
  const browser = await chromium.launch(launchOpts)
  const page = await browser.newPage()
  await page.goto('about:blank')
  await page.addScriptTag({ content: built.outputFiles[0].text })
  const has = await page.evaluate(() => typeof window.__judge?.composeJudgeNoteMarkdown === 'function')
  if (!has) throw new Error('judgeNote 打包产物未暴露 composeJudgeNoteMarkdown')
  return { browser, page }
}

/** 在浏览器里批量执行与前端逐字一致的 compose，并模拟清洗后的二次 compose 做幂等校验。 */
async function transformAll(page, rows) {
  const out = new Map()
  const BATCH = 250
  for (let i = 0; i < rows.length; i += BATCH) {
    const slice = rows.slice(i, i + BATCH).map((r) => ({
      key: r._key,
      note: r.note || '',
      review: r.review == null ? null : r.review,
    }))
    const res = await page.evaluate((batch) => {
      return batch.map((r) => {
        const out = window.__judge.composeJudgeNoteMarkdown({ noteMd: r.note, review: r.review })
        let postReview = r.review
        if (r.review && typeof r.review === 'object' && !Array.isArray(r.review)) {
          postReview = { ...r.review, noteMd: out, comment: out, noteEditedByUser: true }
        }
        const out2 = window.__judge.composeJudgeNoteMarkdown({ noteMd: out, review: postReview })
        const echoLeft = typeof window.__judge.hasTranscriptionEcho === 'function'
          ? window.__judge.hasTranscriptionEcho(out)
          : false
        const contexts = []
        let idx = 0
        while ((idx = out.indexOf('原卷转录', idx)) >= 0) {
          contexts.push(out.slice(Math.max(0, idx - 60), idx + 40).replace(/\s+/g, ' ').trim())
          idx += 4
        }
        return { key: r.key, out, idempotent: out2 === out, out2, echoLeft, contexts }
      })
    }, slice)
    for (const r of res) out.set(r.key, r)
  }
  return out
}

function exportRows() {
  const items = mysqlRows(
    "SELECT JSON_OBJECT('table','item','id',id,'sessionId',session_id,'questionId',question_id,'note',note_md,'review',review_json) " +
      'FROM studio_study_session_item ORDER BY id',
  ).map((r) => ({ ...r, _key: `item:${r.id}` }))
  const records = mysqlRows(
    "SELECT JSON_OBJECT('table','record','uid',uid,'questionId',question_id,'note',note_md,'review',review_json) " +
      'FROM studio_answer_record ORDER BY uid, question_id',
  ).map((r) => ({ ...r, _key: `record:${r.uid}/${r.questionId}` }))
  return { items, records, all: [...items, ...records] }
}

function reviewHasMarker(review) {
  if (review == null) return false
  if (typeof review === 'string') return review.includes('原卷转录')
  if (isPlainObject(review) && typeof review.answer === 'string') return review.answer.includes('原卷转录')
  return JSON.stringify(review).includes('原卷转录')
}

async function main() {
  const { browser, page } = await buildBrowserComposer()
  try {
    const { items, records, all } = exportRows()
    console.log(`[cleanup] 导出 item=${items.length} record=${records.length}，开始浏览器内转换…`)
    const transformed = await transformAll(page, all)

    const changed = []
    const stats = {
      scanned: { item: items.length, record: records.length },
      changed: { item: 0, record: 0 },
      markerNoteBefore: { item: 0, record: 0 },
      markerReviewBefore: { item: 0, record: 0 },
      markerOutResidual: 0,
      echoResidual: [],
      metaMentionRows: [],
      idempotencyFail: [],
      reviewObject: { item: 0, record: 0 },
      reviewString: { item: 0, record: 0 },
      reviewNull: { item: 0, record: 0 },
      lengthBefore: 0,
      lengthAfter: 0,
    }
    const samples = []

    for (const r of all) {
      const t = transformed.get(r._key)
      const origNote = r.note == null ? '' : String(r.note)
      const out = t.out
      const table = r.table
      if (origNote.includes('原卷转录')) stats.markerNoteBefore[table]++
      if (reviewHasMarker(r.review)) stats.markerReviewBefore[table]++
      if (isPlainObject(r.review)) stats.reviewObject[table]++
      else if (typeof r.review === 'string') stats.reviewString[table]++
      else stats.reviewNull[table]++

      const isChanged = out !== origNote.trim()
      if (!t.idempotent) {
        stats.idempotencyFail.push({ key: r._key, table, id: r.id, uid: r.uid, qid: r.questionId })
      }
      if (/原卷转录/.test(out)) {
        stats.markerOutResidual++
        // 仍含「原卷转录」字样：区分「真回声（必须为 0，硬闸门）」与「无答案值的过程说明（刻意保留）」
        if (t.echoLeft) {
          stats.echoResidual.push({ key: r._key, contexts: t.contexts, outHead: out.slice(0, 400) })
        } else {
          stats.metaMentionRows.push({ key: r._key, contexts: t.contexts })
        }
      }
      if (!isChanged) continue

      stats.changed[table]++
      stats.lengthBefore += origNote.length
      stats.lengthAfter += out.length
      const newReview = isPlainObject(r.review)
        ? { ...r.review, noteMd: out, comment: out, noteEditedByUser: true }
        : r.review
      changed.push({ row: r, out, newReview })
      if (samples.filter((s) => s.kind === 'changed').length < 10) {
        samples.push({
          kind: 'changed',
          key: r._key,
          table,
          id: r.id,
          uid: r.uid,
          qid: r.questionId,
          beforeHead: origNote.slice(0, 220),
          afterHead: out.slice(0, 220),
          reviewShape: isPlainObject(r.review) ? 'object' : typeof r.review === 'string' ? 'string' : 'null',
        })
      }
    }

    // 预镜像（所有变更行的原始 note/review），JSONL
    const preLines = changed.map(({ row }) =>
      JSON.stringify({
        table: row.table, id: row.id ?? null, uid: row.uid ?? null, questionId: row.questionId,
        note_md: row.note, review_json: row.review,
      }),
    )
    fs.writeFileSync(PREIMAGE, preLines.join('\n') + '\n', 'utf8')

    // 回滚 SQL（行级恢复 note_md + review_json）
    const rb = [SET_NAMES_SQL, 'START TRANSACTION;']
    for (const { row } of changed) {
      const noteLit = lit(row.note == null ? null : String(row.note))
      const reviewLit = row.review == null ? 'NULL' : `CAST(${lit(JSON.stringify(row.review))} AS JSON)`
      if (row.table === 'item') {
        rb.push(
          `UPDATE studio_study_session_item SET note_md=${noteLit}, review_json=${reviewLit} WHERE id=${Number(row.id)};`,
        )
      } else {
        rb.push(
          `UPDATE studio_answer_record SET note_md=${noteLit}, review_json=${reviewLit} ` +
            `WHERE uid=${uidLit(row.uid)} AND question_id=${Number(row.questionId)};`,
        )
      }
    }
    rb.push('COMMIT;')
    fs.writeFileSync(ROLLBACK_SQL, rb.join('\n') + '\n', 'utf8')

    // 应用 SQL（仅 --apply 执行；dry-run 也落盘供审阅）
    const ap = [SET_NAMES_SQL, 'START TRANSACTION;']
    for (const { row, out, newReview } of changed) {
      const noteLit = lit(out)
      if (row.table === 'item') {
        if (isPlainObject(row.review)) {
          ap.push(
            `UPDATE studio_study_session_item SET note_md=${noteLit}, ` +
              `review_json=CAST(${lit(JSON.stringify(newReview))} AS JSON), updated_at=NOW(3) WHERE id=${Number(row.id)};`,
          )
        } else {
          ap.push(
            `UPDATE studio_study_session_item SET note_md=${noteLit}, updated_at=NOW(3) WHERE id=${Number(row.id)};`,
          )
        }
      } else {
        // 对齐后端：record 镜像更新不写 updated_at
        if (isPlainObject(row.review)) {
          ap.push(
            `UPDATE studio_answer_record SET note_md=${noteLit}, ` +
              `review_json=CAST(${lit(JSON.stringify(newReview))} AS JSON) ` +
              `WHERE uid=${uidLit(row.uid)} AND question_id=${Number(row.questionId)};`,
          )
        } else {
          ap.push(
            `UPDATE studio_answer_record SET note_md=${noteLit} ` +
              `WHERE uid=${uidLit(row.uid)} AND question_id=${Number(row.questionId)};`,
          )
        }
      }
    }
    ap.push('COMMIT;')
    fs.writeFileSync(APPLY_SQL, ap.join('\n') + '\n', 'utf8')

    const residual = {
      echoResidual: stats.echoResidual,
      metaMentionRows: stats.metaMentionRows,
      note: 'echoResidual=仍把作答作为值复述的真回声（必须为 0）；metaMentionRows=仅在过程说明中提及「原卷转录」、无答案值，刻意保留。',
    }
    fs.writeFileSync(RESIDUAL, JSON.stringify(residual, null, 2), 'utf8')

    const report = {
      ts: TS,
      apply: APPLY,
      stats,
      changedTotal: changed.length,
      artifacts: { report: REPORT, preimage: PREIMAGE, rollback: ROLLBACK_SQL, applySql: APPLY_SQL, residual: RESIDUAL },
      samples,
    }
    fs.writeFileSync(REPORT, JSON.stringify(report, null, 2), 'utf8')

    console.log('\n================ 清洗影响清单（dry-run 预览） ================')
    console.log(JSON.stringify({ ...stats, echoResidual: `[${stats.echoResidual.length} 行，详见 residual 文件]`, metaMentionRows: `[${stats.metaMentionRows.length} 行，刻意保留]` }, null, 2))
    console.log(`变更行合计：${changed.length}（item ${stats.changed.item} / record ${stats.changed.record}）`)
    console.log(`note 字符总量：${stats.lengthBefore} -> ${stats.lengthAfter}（${stats.lengthAfter - stats.lengthBefore}）`)
    console.log(`幂等失败：${stats.idempotencyFail.length}`)
    console.log(`真回声残留（硬闸门，须为 0）：${stats.echoResidual.length}；仅过程说明提及「原卷转录」（保留）：${stats.metaMentionRows.length}；字样命中行合计：${stats.markerOutResidual}`)
    console.log(`产物目录：${OUT_DIR}`)
    console.log(`  报告：${REPORT}`)
    console.log(`  残留分类：${RESIDUAL}`)
    console.log(`  预镜像：${PREIMAGE}`)
    console.log(`  回滚SQL：${ROLLBACK_SQL}`)
    console.log(`  应用SQL：${APPLY_SQL}`)

    if (!APPLY) {
      console.log('\n[dry-run] 未写库。确认备份与报告后，加 --apply 执行。')
      return
    }

    if (stats.idempotencyFail.length) {
      throw new Error(`存在 ${stats.idempotencyFail.length} 行二次转换不幂等，已中止写库；请先检查报告。`)
    }
    if (stats.echoResidual.length) {
      throw new Error(`存在 ${stats.echoResidual.length} 行仍有真回声，已中止写库；请先增强剥离规则。`)
    }
    console.log('\n[apply] 执行事务写库…')
    mysqlExecStdin(fs.readFileSync(APPLY_SQL, 'utf8'))
    console.log('[apply] 事务已提交，开始重导校验…')

    const verify = exportRows()
    const vTrans = await transformAll(page, verify.all)
    let remainChanged = 0
    let remainEcho = 0
    let remainMetaPhrase = 0
    for (const r of verify.all) {
      const t = vTrans.get(r._key)
      const orig = r.note == null ? '' : String(r.note)
      if (t.out !== orig.trim()) remainChanged++
      if (t.echoLeft) remainEcho++
      if (orig.includes('原卷转录')) remainMetaPhrase++
    }
    const sqlCounts = mysqlRows(
      "SELECT JSON_OBJECT('itemNotePhrase', (SELECT COUNT(*) FROM studio_study_session_item WHERE note_md LIKE '%原卷转录%'), " +
        "'recNotePhrase', (SELECT COUNT(*) FROM studio_answer_record WHERE note_md LIKE '%原卷转录%'), " +
        "'itemReviewAnswerMarkerRaw', (SELECT COUNT(*) FROM studio_study_session_item WHERE JSON_UNQUOTE(JSON_EXTRACT(review_json,'$.answer')) LIKE '%原卷转录%'), " +
        "'recReviewAnswerMarkerRaw', (SELECT COUNT(*) FROM studio_answer_record WHERE JSON_UNQUOTE(JSON_EXTRACT(review_json,'$.answer')) LIKE '%原卷转录%'), " +
        "'itemFlag', (SELECT COUNT(*) FROM studio_study_session_item WHERE JSON_EXTRACT(review_json,'$.noteEditedByUser')=true), " +
        "'recFlag', (SELECT COUNT(*) FROM studio_answer_record WHERE JSON_EXTRACT(review_json,'$.noteEditedByUser')=true))",
    )[0]
    console.log('[verify] 重导后仍变更行：', remainChanged, '；真回声残留：', remainEcho, '；note_md 仍含「原卷转录」字样（应为刻意保留的过程说明）：', remainMetaPhrase)
    console.log('[verify] SQL 计数：', JSON.stringify(sqlCounts))
    fs.writeFileSync(
      path.join(OUT_DIR, `verify-${TS}.json`),
      JSON.stringify({ remainChanged, remainEcho, remainMetaPhrase, sqlCounts }, null, 2),
      'utf8',
    )
    if (remainChanged !== 0 || remainEcho !== 0) {
      throw new Error('校验未通过：二次转换仍有变更或真回声残留，请用 rollback SQL 回滚并排查。')
    }
    console.log('[apply] 校验通过：真回声清零，二次转换 0 变更；review.answer 原始留档保留（不渲染）。')
  } finally {
    await browser.close().catch(() => {})
    try {
      fs.unlinkSync(cnf)
    } catch {
      /* ignore */
    }
  }
}

main().catch((e) => {
  console.error('[cleanup] FATAL', e)
  process.exit(1)
})
