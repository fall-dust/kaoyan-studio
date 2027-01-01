/**
 * 判卷讲评合并核心的零依赖回归检查（Node 直接运行：node scripts/judge-note.check.cjs）。
 *
 * 背景：前端没有测试框架，这里用项目内已有的 esbuild 把 src/utils/judgeNote.ts 转成 CJS 后断言，
 * 覆盖用户反馈的「2009-47 四要素讲评重复两遍」「本批次作答左右重复」相关的讲评合并逻辑，
 * 以及事实零丢失 / 编辑短路 / 失分点去重等契约。HTML→GFM 的 DOMParser 路径依赖浏览器，
 * 由 Playwright 真实 UI 实测覆盖；本脚本只测纯字符串合并核心（HTML 先按转换后的 GFM 形态给入）。
 *
 * 可选：若本机存在 tmp/qa-card-height 的全库导出（开发期审计产物，不入库），
 * 会额外把 TS 实现与 analyze6 原型在全量 2647 行上做逐字等价比对。
 */
const fs = require('node:fs')
const path = require('node:path')
const Module = require('node:module')
const os = require('node:os')
const esbuild = require('esbuild')

const root = path.resolve(__dirname, '..')
const entry = path.join(root, 'src', 'utils', 'judgeNote.ts')

const built = esbuild.buildSync({
  entryPoints: [entry],
  bundle: true,
  format: 'cjs',
  platform: 'node',
  write: false,
  logLevel: 'silent',
})
const code = built.outputFiles[0].text
const tmpFile = path.join(os.tmpdir(), `judge-note-${process.pid}-${Date.now()}.cjs`)
fs.writeFileSync(tmpFile, code, 'utf8')
let J
try {
  J = require(tmpFile)
} finally {
  try { fs.unlinkSync(tmpFile) } catch { /* ignore */ }
}
const { mergeJudgeNote, composeJudgeNoteMarkdown } = J

let passed = 0
let failed = 0
function check(name, cond, extra) {
  if (cond) { passed++; console.log(`  ✓ ${name}`) }
  else { failed++; console.error(`  ✗ ${name}${extra ? `\n      ${String(extra).slice(0, 600)}` : ''}`) }
}
function count(hay, needle) {
  return hay.split(needle).length - 1
}

console.log('\n[A] 2009-47 型：精简 note 与详细 answer 是同一套四要素（应槽位归并、不重复、无 h3）')
{
  const note = [
    '① 作答与判定：7/9 · 主机路由掩码应 /32（你写 255.255.255.0）；互联网路由=默认路由 0.0.0.0/0（你掩码也错）。',
    '② 思路断点：掩码的角色=「匹配宽度」而不是「网络大小」——主机路由要全 1 精确锁定一台主机，默认路由全 0 通吃一切。',
    '③ 正确路径（只补断点相关）：R1 四条路由表与两条特殊路由的掩码语义见解题推演条件表。',
    '④ 易错提醒：路由表题逐条问「这条匹配谁」——精确一台用 /32，全部未知目的地用 0.0.0.0/0；掩码 255.255.255.0 是「网段」不是「主机」。',
  ].join('\n')
  // 模拟 htmlToMarkdown 已把 <br> 转为换行后的 GFM 形态
  const answer = [
    '① 作答与判定：7/9 · 主机路由掩码应 /32（你写 255.255.255.0）；互联网路由=默认路由 0.0.0.0/0（你掩码也错）。',
    '② 思路断点：掩码在这里是「匹配宽度」而不是「网络大小」——主机路由要全 1 精确锁定一台主机，默认路由全 0 通吃一切。写 255.255.255.0 等于把「一台主机」放宽成「一整个 C 类网段」，202.118.3.2 与 202.118.3.1 会被同一条目吞掉，主机路由就失去意义。',
    '③ 正确路径（只补断点相关）：R1 四条路由中，前两条直连用 /25（255.255.255.128），第三条主机路由用 /32（255.255.255.255），第四条默认路由用 /0（0.0.0.0）。',
    '④ 易错提醒：逐条问「这条要匹配谁」——精确一台用 /32，全部未知目的地用 0.0.0.0/0；255.255.255.0 是「网段」不是「主机」。',
  ].join('\n')
  const r = mergeJudgeNote(note, answer)
  const t = r.text
  check('模式为 circle-merge', r.mode === 'circle-merge', r.mode)
  check('不输出「详细判分解析」标题', !t.includes('详细判分解析'))
  for (const m of ['①', '②', '③', '④']) check(`圈号 ${m} 仅出现 1 次`, count(t, m) === 1, `实际 ${count(t, m)} 次`)
  for (const h of ['作答与判定', '思路断点', '正确路径', '易错提醒']) check(`四要素标题「${h}」仅 1 次`, count(t, h) === 1, `实际 ${count(t, h)} 次`)
  check('保留 note 原句（条件表引导）', t.includes('R1 四条路由表与两条特殊路由的掩码语义见解题推演条件表'))
  check('并入 answer 新增掩码事实 /25 与 255.255.255.128', t.includes('/25') && t.includes('255.255.255.128'))
  check('并入 /32 与 255.255.255.255', t.includes('/32') && t.includes('255.255.255.255'))
  check('并入 /0 与 0.0.0.0/0', t.includes('/0') && t.includes('0.0.0.0/0'))
  check('并入新增主机地址举例 202.118.3.2 / .1', t.includes('202.118.3.2') && t.includes('202.118.3.1'))
  check('复述句「精确锁定一台主机」不重复', count(t, '精确锁定一台主机') === 1, count(t, '精确锁定一台主机'))
  check('新增解释「C 类网段」保留', t.includes('C 类网段'))
}

console.log('\n[B] ④ 正文内子枚举 ①②③ 不得被误拆为顶层槽位（276 型）')
{
  const note = [
    '① 作答与判定：8/13 · (1) 3/3 ✓；(2) 2/2 ✓；(3) 3/8：初始化空指针解引用即崩。',
    '② 思路断点：递归框架对，但累加器写成野指针，且漏掉深度因子。',
    '③ 正确路径：最短正解见代码，主调 wpl(root,0)。',
    '④ 易错提醒：①「static 变量只在第一次调用时初始化」是推荐写法；②WPL 路径长度=深度，累加必须乘深度；③返回值版要把左右子树相加。',
  ].join('\n')
  const r = mergeJudgeNote(note, note)
  const t = r.text
  check('四要素标题各 1 次', ['作答与判定', '思路断点', '正确路径', '易错提醒'].every(h => count(t, h) === 1), t)
  check('④ 的三个子要点保留', t.includes('static 变量只在第一次调用时初始化') && t.includes('累加必须乘深度') && t.includes('左右子树相加'))
  check('④ 标题位于子枚举之前（未丢标题）', t.indexOf('易错提醒') < t.indexOf('static 变量'))
  check('不产生「详细判分解析」', !t.includes('详细判分解析'))
}

console.log('\n[C] 摘要 + 长详情（799 型）：保留「详细判分解析」标题与新事实')
{
  const note = '本题得分 9/9。全对。'
  const extra = [
    '9/9（满分）。判定：三个小问均正确，无扣分。',
    '我的作答：（1）单向传播时延 240ms；最大吞吐量 200kb/s；上传时间 400ms。',
    '标准答案：（1）240ms，200kb/s，最少总时间 0.40s。',
    '（2）一帧发送时延 60ms；由 N×60/(240×2+60)≥0.8 得 N≥7.2，取 N=8，序号字段需 4 位。',
    '（3）生活区 10.10.10.128/25；作业区 10.10.10.64/26；管理区 10.10.10.0/26。',
    '扣分理由：无。',
  ].join('\n\n')
  const r = mergeJudgeNote(note, extra)
  check('模式为 detail-title', r.mode === 'detail-title', r.mode)
  check('输出详细判分解析标题', t_has(r.text, '### 详细判分解析'))
  check('保留新事实 240ms / N=8 / 10.10.10.128/25', r.text.includes('240') && r.text.includes('N=8') && r.text.includes('10.10.10.128/25'))
  check('摘要句保留在标题之前', r.text.indexOf('本题得分 9/9') < r.text.indexOf('### 详细判分解析'))
}
function t_has(s, sub) { return s.includes(sub) }

console.log('\n[D] 矛盾数据（413 型）：note 与旧 answer 结论冲突时两边事实都保留，不擅自裁定')
{
  const note = '手写 D ✓，选择题 2/2。'
  const extra = [
    '我的作答：C（UDP,TCP,IP）',
    '本题真实得分：0/2，维持原判，不因解析调整。',
    '扣分理由：第一项 RIP 用 UDP 正确；第二项 OSPF 应封装在 IP 中，C 写成 TCP；第三项 BGP 应封装在 TCP 中，C 写成 IP。',
    '三项中后两项错误，故 0/2。',
  ].join('\n')
  const t = mergeJudgeNote(note, extra).text
  check('保留 note 的 D / 2/2', t.includes('D') && t.includes('2/2'))
  check('保留 answer 的 C / 0/2', t.includes('C') && t.includes('0/2'))
  check('保留扣分理由细节', t.includes('OSPF') && t.includes('BGP'))
}

console.log('\n[E] 具体失分点 lostPoints：未覆盖才追加，已覆盖不重复')
{
  const note = '① 作答与判定：手写 A ✗，主存单元宽度应为 8 位。'
  const lp = '第二处：变量 y 相对 R15 的字节偏移应为 2，答 0 会写错单元'
  const rev1 = { noteMd: note, review: { lostPoints: [lp] } }
  const t1 = composeJudgeNoteMarkdown(rev1)
  check('新增失分点带标题与序号', t1.includes('### 具体失分点') && t1.includes('1. 第二处'), t1)
  const rev2 = { noteMd: note + '\n' + lp + '。', review: { lostPoints: [lp] } }
  const t2 = composeJudgeNoteMarkdown(rev2)
  check('已在正文的失分点不重复追加', !t2.includes('### 具体失分点'), t2)
}

console.log('\n[F] 用户已编辑（noteEditedByUser）：短路返回 note，绝不拼接旧 answer')
{
  const rev = { noteMd: '我手动修订后的整块讲评', noteEditedByUser: true, answer: '① 作答与判定：很长的旧详情，不应出现。'.repeat(5) }
  const t = composeJudgeNoteMarkdown(rev)
  check('原样返回编辑稿', t === '我手动修订后的整块讲评', t)
}

console.log('\n[G] note 为空时直接采用旧 answer；note 与 answer 都为空时返回空串')
{
  const longAnswer = '这是一段足够长的旧判分详情。'.repeat(10)
  const t1 = composeJudgeNoteMarkdown({ noteMd: '', review: { answer: longAnswer } })
  check('note 空：采用 answer 且不加标题', t1.includes('旧判分详情') && !t1.includes('详细判分解析'))
  check('双空返回空串', composeJudgeNoteMarkdown({ noteMd: '', review: {} }) === '')
}

console.log('\n[H] 纯标点/标签悬空清理（229/750 型）：结尾孤立引导句与表题不残留')
{
  const note = '① 作答与判定：11/13。 ② 思路断点：用了 O(n) 空间计数法。 ③ 正确路径：候选法两阶段。 ④ 易错提醒：二次扫描确认。'
  const extra = '本题真实得分：11/13。\n\n小问得分扣分理由\n\n11/13 · 计数法全程流畅：'
  const t = mergeJudgeNote(note, extra).text
  check('悬空冒号引导句被清理', !/全程流畅：\s*$/.test(t), JSON.stringify(t.slice(-80)))
  check('孤立表题被清理', !/小问得分扣分理由\s*$/.test(t), JSON.stringify(t.slice(-80)))
  check('有事实的得分句保留', t.includes('11/13'))
}

console.log('\n[I] 全库导出等价性（可选，存在 tmp 审计产物时运行）')
{
  const dumpDir = path.resolve(__dirname, '..', '..', '..', '运行数据', 'kaoyan-studio', 'tmp', 'qa-card-height')
  const items = path.join(dumpDir, 'dump-items.jsonl')
  const records = path.join(dumpDir, 'dump-records.jsonl')
  const protoPath = path.join(dumpDir, 'analyze6.cjs')
  if (fs.existsSync(items) && fs.existsSync(records) && fs.existsSync(protoPath)) {
    const P = require(protoPath)
    const rows = P.rows
    let mismatch = 0
    let skippedLost = 0
    const samples = []
    for (const r of rows) {
      let rev = r.review
      if (typeof rev === 'string') { try { rev = JSON.parse(rev) } catch { rev = null } }
      // 与生产 compose 相同的提取门槛：仅对象 review.answer 且长度 >30 才作为 extra
      let extraMd = ''
      if (rev && typeof rev === 'object' && rev.answer && String(rev.answer).length > 30) {
        extraMd = P.htmlToText(String(rev.answer))
      }
      const tsText = mergeJudgeNote(String(r.note || ''), extraMd).text
      const protoText = P.compose(r).text
      if (protoText.includes('### 具体失分点')) { skippedLost++; continue }
      if (tsText !== protoText) {
        mismatch++
        if (samples.length < 5) {
          let k = 0
          const a = tsText, b = protoText
          while (k < a.length && k < b.length && a[k] === b[k]) k++
          samples.push({
            id: r.id || `${r.uid}/${r.qid}`,
            mode: P.compose(r).mode,
            len: [a.length, b.length],
            at: k,
            ts: a.slice(Math.max(0, k - 60), k + 120),
            proto: b.slice(Math.max(0, k - 60), k + 120),
          })
        }
      }
    }
    check(`全库 ${rows.length} 行 TS 核心与原型逐字一致（失分点分支跳过 ${skippedLost}）`, mismatch === 0, JSON.stringify(samples, null, 1))
  } else {
    console.log('  - 跳过（未找到 tmp 全库导出）')
  }
}

console.log(`\n结果：${passed} 通过，${failed} 失败\n`)
process.exit(failed ? 1 : 0)
