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
const { mergeJudgeNote, composeJudgeNoteMarkdown, stripAnswerTranscription, balanceBoldMarkers } = J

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

console.log('\n[F] 用户已编辑（review.noteEditedByUser）：短路返回 note，绝不拼接旧 answer')
{
  const rev = {
    noteMd: '我手动修订后的整块讲评',
    review: { noteEditedByUser: true, answer: '① 作答与判定：很长的旧详情，不应出现。'.repeat(5) },
  }
  const t = composeJudgeNoteMarkdown(rev)
  check('原样返回编辑稿', t === '我手动修订后的整块讲评', t)
  check('不拼接旧 answer', !t.includes('不应出现'), t)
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

console.log('\n[J] 开头「我的作答（原卷转录）」回声剥离：只删作答回声，保留同段得分/标准答案/扣分理由')
{
  const strip = stripAnswerTranscription
  // J1 选择题 note_md：回声与得分/理由挤在同一段（真实样本 565）
  const j1 = '我的作答（原卷转录）：D。本题真实得分：2/2（满分，无扣分）。判分理由：手写 D ✓。四步齐全，尾指针特判是关键。'
  const o1 = strip(j1)
  check('J1 删去转录标签与回声字母', !o1.includes('原卷转录') && !/我的作答/.test(o1) && !/^D[。，]/.test(o1), o1)
  check('J1 保留得分与判分理由', o1.includes('本题真实得分：2/2') && o1.includes('判分理由') && o1.includes('手写 D'), o1)
  check('J1 以得分为开头', o1.startsWith('本题真实得分'), o1)

  // J2 回声与标准答案/得分同段，多个边界标签（真实样本 A；标准答案：A；本题真实得分…）
  const j2 = '你的作答：A；标准答案：A；本题真实得分：2/2。'
  const o2 = strip(j2)
  check('J2 删去「你的作答：A；」回声', !/你的作答/.test(o2) && !o2.startsWith('A'), o2)
  check('J2 保留标准答案与得分', o2.includes('标准答案：A') && o2.includes('本题真实得分：2/2'), o2)

  // J3 加粗标签 + 转录标记在答案之后（真实变体：你的作答：B（原卷转录，未改写）。）
  const j3 = '**你的作答：**B（原卷转录，未改写）。本题真实得分：0/2。扣分理由：第一项错误。'
  const o3 = strip(j3)
  check('J3 删去加粗回声与后置转录标记', !o3.includes('你的作答') && !o3.includes('原卷转录') && !o3.includes('未改写'), o3)
  check('J3 保留得分与扣分理由', o3.startsWith('本题真实得分') && o3.includes('扣分理由：第一项错误'), o3)
  check('J3 加粗标记配平（无孤立 **）', (o3.match(/\*\*/g) || []).length % 2 === 0, o3)

  // J4 主观题：转录独占一个块，其后是得分块与扣分块（真实样本 417 形态，GFM 化后）
  const j4 = [
    '**我的作答（原卷转录）：**(1)中序遍历二叉树，输出左括号并递归。(2) `void f(BTree &cur){ if(!cur) return; }`',
    '',
    '**真实得分：**11/15，禁止改动。',
    '',
    '**扣分理由：**设计思想 3/5；实现 8/10，递归参数不符。合计 11。',
  ].join('\n')
  const o4 = strip(j4)
  check('J4 独占转录块整体删除（含代码）', !o4.includes('原卷转录') && !o4.includes('expressionTree') && !o4.includes('中序遍历二叉树'), o4)
  check('J4 保留独立得分块与扣分块', o4.includes('11/15') && o4.includes('禁止改动') && o4.includes('扣分理由') && o4.includes('递归参数不符'), o4)

  // J5 回声跨多行（<br> 转换为单换行），边界标签在后续行
  const j5 = [
    '**我的作答（原卷转录）：**(1) 步骤一：取高 10 位。',
    '(2) 步骤二：左补两个 0 后分组。',
    '**真实得分：**5/7。',
  ].join('\n')
  const o5 = strip(j5)
  check('J5 多行回声全部删除', !o5.includes('步骤一') && !o5.includes('步骤二') && !o5.includes('原卷转录'), o5)
  check('J5 保留后续真实得分', o5.includes('真实得分：**5/7'), o5)

  // J6 无冒号的正文提及不得误删
  const j6 = '你的作答与标准答案一致，继续保持当前的书写规范。'
  check('J6 「你的作答与…」无冒号正文原样保留', strip(j6) === j6, strip(j6))

  // J7 正常四要素讲评不含回声：幂等且原样
  const j7 = '① 作答与判定：7/9。\n\n② 思路断点：掩码是匹配宽度。\n\n③ 正确路径：见条件表。\n\n④ 易错提醒：/32 锁定一台主机。'
  check('J7 正常讲评原样返回', strip(j7) === j7, strip(j7))

  // J8 幂等：对所有样例再剥一次结果不变
  for (const [i, x] of [j1, j2, j3, j4, j5].entries()) {
    const once = strip(x)
    check(`J8-${i + 1} 幂等`, strip(once) === once, strip(once))
  }

  // J9 compose 收口：note 与 review.answer 两路回声都被剥离，且评分信息保留
  const rec = {
    noteMd: '我的作答（原卷转录）：D。本题真实得分：2/2。判分理由：手写 D ✓。',
    review: { answer: '**我的作答（原卷转录）：**D\n\n**真实得分：**2/2。\n\n**扣分理由：**无。' },
  }
  const c9 = composeJudgeNoteMarkdown(rec)
  check('J9 compose 无转录标签/回声', !c9.includes('原卷转录') && !/我的作答/.test(c9), c9)
  check('J9 compose 保留得分与理由', c9.includes('2/2') && c9.includes('判分理由'), c9)

  // J10 已编辑短路分支同样剥离开头回声（clean 编辑稿保持逐字不变，见 [F]）
  const c10 = composeJudgeNoteMarkdown({
    noteMd: '我的作答（原卷转录）：A。本题真实得分：1/2。',
    review: { noteEditedByUser: true, answer: '应被短路忽略的旧详情'.repeat(8) },
  })
  check('J10 编辑短路稿也剥回声且不拼 answer', !c10.includes('原卷转录') && !c10.includes('应被短路忽略'), c10)
}

console.log('\n[K] 全库清洗新增变体：原作答/按原卷转录/判卷结论同段从句/作答列表格列/引导句')
{
  const strip = stripAnswerTranscription

  // K1 真实 item421：「你的原作答（原卷转录）：」独占块，其后是独立得分块
  const k1 = [
    '**你的原作答（原卷转录）：占1页。',
    '即000000100000000000000001，需要访问页目录号表项',
    '（3）执行 scanf()时，P进入阻塞态。',
    '',
    '**本题真实得分：**6/7（已判定，不改分）。',
  ].join('\n')
  const o1 = strip(k1)
  check('K1 「你的原作答」回声块整体删除', !o1.includes('原卷转录') && !o1.includes('页目录号表项') && !o1.includes('scanf'), o1)
  check('K1 保留独立得分块', o1.includes('本题真实得分') && o1.includes('6/7'), o1)

  // K2 真实 item833：「你的作答（按原卷转录）：D。」块首 + 同段得分
  const k2 = '你的作答（按原卷转录）：D。本题真实得分：2/2，即满分2分，无扣分。'
  const o2 = strip(k2)
  check('K2 「按原卷转录」变体删除回声', !o2.includes('原卷转录') && !/你的作答/.test(o2), o2)
  check('K2 保留得分', o2.startsWith('本题真实得分') && o2.includes('2/2'), o2)

  // K3 真实 item838：前面有正常导语，回声在句中，括号含「不作改写」
  const k3 = '本题为单选题，满分2分。我的作答（原卷转录，不作改写）：C。标准答案：C。判定：正确。本题真实得分：2/2，得满分2分。'
  const o3 = strip(k3)
  check('K3 删除句中回声（含不作改写括号）', !o3.includes('我的作答') && !o3.includes('不作改写') && !o3.includes('原卷转录'), o3)
  check('K3 保留导语/标准答案/判定/得分', o3.startsWith('本题为单选题') && o3.includes('标准答案：C') && o3.includes('判定：正确') && o3.includes('2/2'), o3)

  // K4 真实 item550：判卷结论标签与回声同一行，分号后是得分
  const k4 = '**判卷结论：**你的作答按原卷转录为 **C**；本题真实得分为 **2/2**，满分2分，扣0分。\n已有判卷记录为“手写 C ✓”。'
  const o4 = strip(k4)
  check('K4 删除「按原卷转录为 C」回声从句', !o4.includes('原卷转录') && !/转录为/.test(o4), o4)
  check('K4 保留判卷结论标签与得分', o4.includes('判卷结论') && o4.includes('本题真实得分') && o4.includes('2/2'), o4)

  // K5 真实 item650（answer 段）：判卷结果 + 「我的作答（原卷转录）为 D」
  const k5 = '**判卷结果：**我的作答（原卷转录）为 D；本题真实得分 $2/2$，满分，无扣分。判分理由：手写 D ✓。'
  const o5 = strip(k5)
  check('K5 删除「为 D」回声从句', !o5.includes('原卷转录') && !/我的作答/.test(o5), o5)
  check('K5 保留标签/得分/理由', o5.includes('判卷结果') && o5.includes('2/2') && o5.includes('判分理由'), o5)

  // K6 真实 item813：回声是逗号从句，前缀是判卷结论标签，后面紧跟标准答案
  const k6 = '**判卷结论：**我的作答记录为 B（原卷转录），标准答案为 B，二者选项字母一致。按本题2分分值，本题真实得分为2/2。'
  const o6 = strip(k6)
  check('K6 删除「记录为 B（原卷转录）」逗号从句', !o6.includes('原卷转录') && !/我的作答记录/.test(o6), o6)
  check('K6 保留标签前缀与标准答案/得分', o6.includes('判卷结论') && o6.includes('标准答案为 B') && o6.includes('2/2'), o6)

  // K7 真实 item831：导语后回声从句，分号串联标准答案/得分，其后是大段选项分析
  const k7 = '**判卷结果：**本题为2026年第32题，考查鼠标中断处理程序完成的操作。你的作答（原卷转录）：D；标准答案：D；本题真实得分：2/2，判定正确，不扣分。扣分理由：无。评阅只看原卷作答：选项D表示将数据传送到内核数据区。'
  const o7 = strip(k7)
  check('K7 删除回声从句', !o7.includes('你的作答（原卷转录）'), o7)
  check('K7 保留导语/标准答案/得分/扣分/分析', o7.includes('鼠标中断处理程序') && o7.includes('标准答案：D') && o7.includes('2/2') && o7.includes('扣分理由：无') && o7.includes('选项D表示'), o7)

  // K8 真实 item423：纯引导句「你的作答按原卷转录，扣分理由如下。」
  const k8 = '**本题真实得分：6/9（已判定，不改分）。**你的作答按原卷转录，扣分理由如下。'
  const o8 = strip(k8)
  check('K8 删除转录引导句', !o8.includes('按原卷转录') && !o8.includes('扣分理由如下'), o8)
  check('K8 保留得分句', o8.includes('6/9'), o8)

  // K9 真实 item467/423 型 GFM 表格：删除「我的/你的作答（原卷转录/原卷）」列，保留其余列与行
  const k9 = [
    '| 小题 | 我的作答（原卷转录） | 得分 | 扣分理由 |',
    '| --- | --- | --- | --- |',
    '| (1) | 物理地址28位。 | 2/2 | 28位正确。 |',
    '| (2) | 全相联映射；TLB采用 DRAM。 | 1/3 | TLB写 DRAM错。 |',
  ].join('\n')
  const o9 = strip(k9)
  check('K9 表头作答列被删', !/我的作答/.test(o9) && o9.includes('| 小题 | 得分 | 扣分理由 |'), o9)
  check('K9 分隔行同步为 3 列', /^\| --- \| --- \| --- \|$/m.test(o9), o9)
  check('K9 作答单元格文本删除', !o9.includes('物理地址28位') && !o9.includes('TLB采用 DRAM'), o9)
  check('K9 得分与扣分理由保留', o9.includes('2/2') && o9.includes('28位正确') && o9.includes('1/3') && o9.includes('TLB写 DRAM错'), o9)

  // K10 纯过程说明句（无得分/标准答案值/技术分析）整句清理，避免展示层残留「原卷转录」字样
  const k10a = '判卷只核对选项字母，不改变原卷转录，也不把解析文字当成作答。'
  check('K10a 纯元说明句整句删除', strip(k10a) === '', JSON.stringify(strip(k10a)))
  const k10b = '原卷转录只记录我的选择 A，不改写、不替换为其他答案；已判定分数保持2/2，不另设扣分。'
  const o10b = strip(k10b)
  check('K10b 元说明分号段删除', !o10b.includes('原卷转录') && !o10b.includes('我的选择'), o10b)
  check('K10b 保留同句得分事实', o10b.includes('已判定分数保持2/2'), o10b)

  // K14 全库 6 道真实元说明题：纯元说明删除，评分/标准答案/技术分析保留
  const k14 = [
    ['该记录只校准表述，不改分，也不把原卷转录改写成标准答案。', '', 'K14-644 整句删除'],
    ['判卷只核对选项字母，不改变原卷转录，也不把解析文字当成作答。', '', 'K14-759 整句删除'],
    ['原卷转录只记录我的选择 A，不改写、不替换为其他答案；已判定分数保持2/2，不另设扣分。', '已判定分数保持2/2', 'K14-771 删段留分'],
    ['说明：本题按原卷转录，作答与得分均未改动；判卷结论与官方答案、推演结论保持一致。', '判卷结论与官方答案', 'K14-801 删段留结论'],
    ['说明：本题为单选题，选对即得2分；作答记录按原卷转录，未作改写。', '选对即得2分', 'K14-804 删段留评分规则'],
    ['阅卷以原卷转录的作答 A为准，不因解析写法改变结果；判卷结论与官方答案、推演结论一致：基准地址与 A的低3位相同。', '基准地址', 'K14-814 删段留技术分析'],
  ]
  for (const [input, keep, name] of k14) {
    const o = strip(input)
    check(`${name}：无「原卷转录」`, !o.includes('原卷转录'), o)
    if (keep) check(`${name}：保留「${keep}」`, o.includes(keep), o)
  }
  // 含真实技术分析/得分的句子不得被元说明规则误删
  const k14safe = '本题真实得分：2/2。标准答案：C。扣分理由：无。复核时，设块长为 $s$，块数 $b=\\frac{400}{s}$。'
  check('K14 评分+技术分析句原样保留', strip(k14safe) === k14safe, strip(k14safe))

  // K11 幂等
  for (const [i, x] of [k1, k2, k3, k4, k5, k6, k7, k8, k9].entries()) {
    const once = strip(x)
    check(`K11-${i + 1} 幂等`, strip(once) === once, strip(once))
  }

  // K12 compose 收口字符串型 review 中的 MD 表格作答列
  const c12 = composeJudgeNoteMarkdown({
    noteMd: '',
    review: '| 小问 | 你的作答（原卷） | 得分 |\n| --- | --- | --- |\n| (1) | 可断定3个帧。 | 2/2 |',
  })
  check('K12 compose 删除表格作答列且保留得分', !c12.includes('可断定3个帧') && c12.includes('| 小问 | 得分 |') && c12.includes('2/2'), c12)

  // K13 合并器不得把结构化表格切碎：表格经合并后仍保持 GFM 行结构与竖线
  const c13 = composeJudgeNoteMarkdown({
    noteMd: '本题得分 7/15。',
    review: {
      answer: [
        '**本题真实得分：7/15。**',
        '',
        '| 小题 | 得分 | 扣分理由 |',
        '| --- | --- | --- |',
        '| (1) | 2/2 | 28位正确。 |',
        '| (2) | 1/3 | TLB写 DRAM错。 |',
      ].join('\n'),
    },
  })
  check('K13 表格表头与两行完整保留', c13.includes('| 小题 | 得分 | 扣分理由 |') && c13.includes('| (1) | 2/2 | 28位正确。 |') && c13.includes('| (2) | 1/3 | TLB写 DRAM错。 |'), c13)
  check('K13 表格分隔行保留', /\| --- \| --- \| --- \|/.test(c13), c13)

  // L 加粗配平：句子切分甩落闭合 ** 后，逐行补全，且不破坏正常行/代码/围栏
  const l1 = balanceBoldMarkers('**本题真实得分：6/9（已判定，不改分）。')
  check('L1 孤立开标记行尾补闭合', l1 === '**本题真实得分：6/9（已判定，不改分）。**', l1)
  const l2 = balanceBoldMarkers('**正常加粗**与普通文本。')
  check('L2 已配平行不改动', l2 === '**正常加粗**与普通文本。', l2)
  const l3 = balanceBoldMarkers('| (1) | **2/2** | 正确。 |\n| (2) | 1/3 | 错。 |')
  check('L3 表格行不被误补', l3 === '| (1) | **2/2** | 正确。 |\n| (2) | 1/3 | 错。 |', l3)
  const l4 = balanceBoldMarkers('```\n** 代码里的星号不计数\n```\n正文 **未闭合')
  check('L4 围栏代码内跳过、正文仍配平', l4 === '```\n** 代码里的星号不计数\n```\n正文 **未闭合**', l4)
  check('L5 幂等', balanceBoldMarkers(l1) === l1, balanceBoldMarkers(l1))

  // L6 compose 出口保证每行 ** 成对（423 型：加粗句被句号切分后孤立），且表格作答列仍删除
  const c16 = composeJudgeNoteMarkdown({
    noteMd: '6/9。(1) 2/2 ✓。',
    review: {
      answer: [
        '**本题真实得分：6/9（已判定，不改分）。**你的作答按原卷转录，扣分理由如下。',
        '',
        '| 小问 | 你的作答（原卷） | 得分 | 扣分理由 |',
        '| --- | --- | --- | --- |',
        '| (1) | 可断定3个帧。 | 2/2 | 正确。 |',
      ].join('\n'),
    },
  })
  const oddLines = c16.split('\n').filter(l => (l.replace(/`[^`]*`/g, '').match(/\*\*/g) || []).length % 2 === 1)
  check('L6 compose 无奇数 ** 行', oddLines.length === 0, JSON.stringify(oddLines))
  check('L6 作答列仍删除且表格保留', !c16.includes('可断定3个帧') && c16.includes('| 小问 | 得分 | 扣分理由 |'), c16)
}

console.log(`\n结果：${passed} 通过，${failed} 失败\n`)
process.exit(failed ? 1 : 0)
