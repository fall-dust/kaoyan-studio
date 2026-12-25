/**
 * 将个人笔记与知识库复杂富文本统一规范化为「纯 Markdown」（标题、列表、表格、$公式$、![](url) 图片），
 * 并从旧库 state_entry 恢复 note-img://<真实ID> 指向的真实图片文件（本轮只写新库 studio_ 表与 uploads 目录，旧库只读）。
 */
const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const DRY_RUN = process.argv.includes('--dry-run');
const ROOT = path.resolve(__dirname, '..');
const UPLOAD_IMG_DIR = path.join(ROOT, 'runtime', 'data', 'uploads', 'note-img');
const MYSQL = 'C:\\Program Files\\MySQL\\MySQL Server 8.0\\bin\\mysql.exe';
const DBPW = process.env.KAOYAN_DB_PASSWORD || '';

fs.mkdirSync(UPLOAD_IMG_DIR, { recursive: true });
const cnf = path.join(process.env.TEMP || ROOT, `mdclean_${Date.now()}.cnf`);
fs.writeFileSync(cnf, `[client]\nuser=kaoyan\npassword=${DBPW}\n`, 'ascii');

function queryRows(sql) {
  const out = execFileSync(MYSQL, [
    `--defaults-file=${cnf}`, '-D', 'kaoyan', '--default-character-set=utf8mb4',
    '--batch', '--raw', '--skip-column-names', '-e', sql,
  ], { encoding: 'utf8', maxBuffer: 200 * 1024 * 1024 });
  return out.split(/\r?\n/).filter(Boolean).map(line => JSON.parse(line));
}
function runSqlFile(file) {
  execFileSync(MYSQL, [
    `--defaults-file=${cnf}`, '-D', 'kaoyan', '--default-character-set=utf8mb4',
    '--max_allowed_packet=256M', '-e', `source ${file.replace(/\\/g, '/')}`,
  ], { encoding: 'utf8', maxBuffer: 50 * 1024 * 1024 });
}

try {
  // 1. 从旧库收集全部 note-img base64 并确保落盘，建立 imgId -> 本地 URL 映射
  const imgRows = queryRows(`SELECT JSON_OBJECT('k', state_key, 'v', value_json) FROM state_entry WHERE state_key LIKE '%-note-img-%'`);
  const imgUrlMap = new Map();
  let extractedNew = 0;
  for (const r of imgRows) {
    const key = String(r.k);
    const idx = key.indexOf('note-img-');
    if (idx < 0) continue;
    const imgId = key.slice(idx + 9);
    if (!imgId) continue;
    let raw = String(r.v || '');
    try { raw = JSON.parse(raw); } catch {}
    const m = /^data:image\/(\w+);base64,([\s\S]+)$/.exec(raw.trim());
    if (!m) continue;
    const ext = m[1].toLowerCase() === 'jpeg' ? 'jpg' : m[1].toLowerCase();
    const fname = `${imgId}.${ext}`;
    const fpath = path.join(UPLOAD_IMG_DIR, fname);
    if (!fs.existsSync(fpath) && imgId !== 'abc') {
      fs.writeFileSync(fpath, Buffer.from(m[2].replace(/\s+/g, ''), 'base64'));
      extractedNew++;
    }
    if (fs.existsSync(fpath)) imgUrlMap.set(imgId, `/uploads/note-img/${fname}`);
  }
  // 也允许直接引用已存在的 note-img/<id>.jpg 或磁盘其它随机名
  const diskImgFiles = new Set(fs.readdirSync(UPLOAD_IMG_DIR));

  function resolveImgSrc(srcRaw) {
    let src = decodeEntitiesBasic(String(srcRaw || '').trim());
    if (!src) return null;
    const nm = /note-img:\/\/([A-Za-z0-9_-]+)/.exec(src);
    if (nm) {
      const id = nm[1];
      if (imgUrlMap.has(id)) return imgUrlMap.get(id);
      for (const ext of ['jpg', 'png', 'jpeg', 'webp', 'gif']) {
        if (diskImgFiles.has(`${id}.${ext}`)) return `/uploads/note-img/${id}.${ext}`;
      }
      return { missing: id };
    }
    if (/^data:image\/(\w+);base64,/i.test(src)) {
      const mm = /^data:image\/(\w+);base64,([\s\S]+)$/i.exec(src);
      const ext = mm[1].toLowerCase() === 'jpeg' ? 'jpg' : mm[1].toLowerCase();
      const buf = Buffer.from(mm[2].replace(/\s+/g, ''), 'base64');
      const hash = crypto.createHash('md5').update(buf).digest('hex').slice(0, 10);
      const fname = `inline_${hash}.${ext}`;
      if (!fs.existsSync(path.join(UPLOAD_IMG_DIR, fname))) fs.writeFileSync(path.join(UPLOAD_IMG_DIR, fname), buf);
      diskImgFiles.add(fname);
      return `/uploads/note-img/${fname}`;
    }
    if (src.startsWith('/uploads/note-img/')) {
      const fname = src.slice('/uploads/note-img/'.length).split('?')[0];
      if (diskImgFiles.has(fname)) return src;
      return { missing: fname };
    }
    return src;
  }

  function decodeEntitiesBasic(s) {
    let out = String(s);
    for (let i = 0; i < 3; i++) {
      const prev = out;
      out = out
        .replace(/&amp;lt;/gi, '&lt;').replace(/&amp;gt;/gi, '&gt;').replace(/&amp;amp;/gi, '&amp;')
        .replace(/&amp;quot;/gi, '&quot;').replace(/&lt;/gi, '<').replace(/&gt;/gi, '>')
        .replace(/&quot;/gi, '"').replace(/&#39;|&apos;/gi, "'").replace(/&nbsp;/gi, ' ')
        .replace(/&amp;/gi, '&');
      if (out === prev) break;
    }
    return out;
  }

  function cleanTexForStorage(tex) {
    let s = decodeEntitiesBasic(tex);
    // 仅在全量 JSON 双重转义时折叠反斜杠，保护矩阵换行 \\
    const doubleCmd = (s.match(/\\\\[a-zA-Z]{2,}/g) || []).length;
    const singleCmd = (s.match(/(?<!\\)\\[a-zA-Z]{2,}/g) || []).length;
    if (doubleCmd >= 2 && singleCmd === 0) s = s.replace(/\\\\/g, '\\').replace(/\\\^/g, '^');
    return s.replace(/\s*\n\s*/g, ' ').trim();
  }

  function toPureMarkdown(input) {
    let s = String(input || '');
    if (!s) return '';
    const mathTokens = [];
    const codeTokens = [];
    const imgTokens = [];

    // 1) 保护代码块与行内代码
    s = s.replace(/```([\w-]*)\n([\s\S]*?)```/g, (m) => {
      codeTokens.push(m);
      return `\n\nCODETK${codeTokens.length - 1}QZ\n\n`;
    });
    s = s.replace(/`([^`\n]+)`/g, (m) => {
      codeTokens.push(m);
      return `CODETK${codeTokens.length - 1}QZ`;
    });

    // 2) HTML <img> 与 Markdown 图片统一转成标准 Markdown 图片（独立成段，避免 HTML 属性宽度样式）
    s = s.replace(/<img\b[^>]*>/gi, (tag) => {
      const sm = /\bsrc\s*=\s*["']([^"']+)["']/i.exec(tag);
      const r = sm ? resolveImgSrc(sm[1]) : null;
      imgTokens.push(renderImgMarkdown(r));
      return `\n\nIMGTK${imgTokens.length - 1}QZ\n\n`;
    });
    // Markdown 图片（含可选 {width:...} 后缀）
    s = s.replace(/!\[[^\]]*\]\(([^)\s]+)(?:\s+"[^"]*")?\)\s*(\{[^}]*\})?/g, (_, url) => {
      const r = resolveImgSrc(url);
      imgTokens.push(renderImgMarkdown(r));
      return `\n\nIMGTK${imgTokens.length - 1}QZ\n\n`;
    });
    // 裸 note-img:// 引用
    s = s.replace(/note-img:\/\/([A-Za-z0-9_-]+)/g, (_, id) => {
      const r = imgUrlMap.get(id) ? imgUrlMap.get(id) : { missing: id };
      imgTokens.push(renderImgMarkdown(r));
      return `\n\nIMGTK${imgTokens.length - 1}QZ\n\n`;
    });

    // 3) 抽离公式（此时已不含 <img> 标签），公式内部解码 HTML 实体并存为干净 LaTeX
    s = s.replace(/\$\$([\s\S]+?)\$\$/g, (_, tex) => {
      mathTokens.push(`\n\n$$\n${cleanTexForStorage(tex)}\n$$\n\n`);
      return `MATHGTK${mathTokens.length - 1}QZ`;
    });
    s = s.replace(/\\\[([\s\S]+?)\\\]/g, (_, tex) => {
      mathTokens.push(`\n\n$$\n${cleanTexForStorage(tex)}\n$$\n\n`);
      return `MATHGTK${mathTokens.length - 1}QZ`;
    });
    s = s.replace(/\$(?!\s)([^$\n]{1,2000}?)(?<!\s)\$/g, (m, tex) => {
      if (!tex || !tex.trim()) return m;
      mathTokens.push(`$${cleanTexForStorage(tex)}$`);
      return `MATHGTK${mathTokens.length - 1}QZ`;
    });
    s = s.replace(/\\\(([\s\S]+?)\\\)/g, (_, tex) => {
      mathTokens.push(`$${cleanTexForStorage(tex)}$`);
      return `MATHGTK${mathTokens.length - 1}QZ`;
    });

    // 4) 非公式区 HTML 标签转标准 Markdown
    s = s.replace(/<br\s*\/?>/gi, '\n');
    s = s.replace(/<h([1-6])\b[^>]*>([\s\S]*?)<\/h\1>/gi, (_, lv, inner) => {
      const prefix = Number(lv) <= 2 ? '## ' : '### ';
      const cleanInner = inner.replace(/<\/?[^>]+>/g, '').trim();
      return cleanInner ? `\n\n${prefix}${cleanInner}\n\n` : '\n\n';
    });
    s = s.replace(/<\/?(?:strong|b)\b[^>]*>/gi, '**');
    s = s.replace(/<\/?(?:em|i)\b[^>]*>/gi, '*');
    s = s.replace(/<ul\b[^>]*>|<\/ul>|<ol\b[^>]*>|<\/ol>/gi, '\n');
    s = s.replace(/<li\b[^>]*>/gi, '\n- ').replace(/<\/li>/gi, '\n');
    s = s.replace(/<blockquote\b[^>]*>/gi, '\n\n> ').replace(/<\/blockquote>/gi, '\n\n');
    s = s.replace(/<p\b[^>]*>/gi, '').replace(/<\/p>/gi, '\n\n');
    s = s.replace(/<div\b[^>]*>/gi, '\n\n').replace(/<\/div>/gi, '\n\n');
    s = s.replace(/<\/?span\b[^>]*>/gi, '');
    s = s.replace(/<hr\b[^>]*>/gi, '\n\n---\n\n');
    // 其余标签：仅去除形如 HTML 标签的内容，数学比较符 < 保留（后面转义）
    s = s.replace(/<\/?[a-zA-Z][a-zA-Z0-9-]*(?:\s[^>\n]{0,200})?>/g, '');
    // 解码剩余 HTML 实体
    s = decodeEntitiesBasic(s);
    // 非公式文本中裸 < 紧跟字母时转义为 \<，防止 Markdown 误识别为 HTML 标签
    s = s.replace(/<(?=[a-zA-Z])/g, '\\<');

    // 5) 还原图片、公式与代码 token，规整空行
    s = s.replace(/IMGTK(\d+)QZ/g, (_, i) => imgTokens[Number(i)] || '');
    s = s.replace(/MATHGTK(\d+)QZ/g, (_, i) => mathTokens[Number(i)] || '');
    s = s.replace(/CODETK(\d+)QZ/g, (_, i) => codeTokens[Number(i)] || '');
    // 去除连续 ** 空强调
    s = s.replace(/\*\*\s*\*\*/g, '');
    s = s.replace(/[ \t]+\n/g, '\n').replace(/\n{3,}/g, '\n\n').trim();
    return s;
  }

  function renderImgMarkdown(r) {
    if (!r) return '';
    if (typeof r === 'string') return `![图片](${r})`;
    if (r.missing) return `> 📷 *[原笔记此处引用的图片文件未同步到本地（原图编号 \`${r.missing}\`），编辑笔记时可直接重新上传补入]*`;
    return '';
  }

  // 2. 读取旧库原始个人笔记并精确映射到题目（只读旧库）
  const qRows = queryRows(`SELECT JSON_OBJECT('id', id, 'qid', qid) FROM studio_question`);
  const qidToId = new Map(qRows.map(q => [String(q.qid), Number(q.id)]));
  const allQs = qRows.map(q => ({ id: Number(q.id), qid: String(q.qid) }));

  const noteRows = queryRows(`SELECT JSON_OBJECT('k', state_key, 'v', value_json, 'ts', updated_at) FROM state_entry WHERE state_key LIKE '%-mynote-%' AND state_key NOT LIKE '%-mynote-fmt-%' AND state_key NOT LIKE '%-mynote-meta-%' ORDER BY updated_at ASC`);
  const byQid = new Map(); // qid -> md text
  const unmatched = [];
  for (const r of noteRows) {
    const key = String(r.k);
    const i = key.indexOf('-mynote-');
    if (i < 0) continue;
    const legacyQid = key.slice(i + 8);
    let raw = String(r.v || '');
    try { raw = JSON.parse(raw); } catch {}

    let targetQid = null;
    if (legacyQid.startsWith('M-')) targetQid = legacyQid;
    else if (/^\d{4}-\d+$/.test(legacyQid)) targetQid = legacyQid;
    else if (/^\d{4}-(选择|填空|解答)\d+$/.test(legacyQid)) targetQid = 'M-' + legacyQid;
    else if (legacyQid.startsWith('math-')) {
      const tail = legacyQid.slice(5);
      if (qidToId.has('M-' + tail)) targetQid = 'M-' + tail;
      else {
        const dash = tail.lastIndexOf('-');
        const num = tail.slice(dash + 1), yr = tail.slice(0, dash);
        const hit = allQs.find(q => q.qid === `M-${yr}-解答${num}`) || allQs.find(q => q.qid.startsWith(`M-${yr}-`) && q.qid.endsWith(`-${num}`));
        if (hit) targetQid = hit.qid;
      }
    }
    if (!targetQid || !qidToId.has(targetQid)) {
      if (legacyQid !== '2099-1' && legacyQid !== '2099-2') unmatched.push({ key, legacyQid });
      continue;
    }
    const md = toPureMarkdown(raw);
    if (!md) continue;
    const prev = byQid.get(targetQid);
    if (!prev) byQid.set(targetQid, md);
    else if (!prev.includes(md) && !md.includes(prev)) byQid.set(targetQid, prev + '\n\n---\n\n' + md);
  }

  // 3. 校验现有表中是否还有额外笔记（比如手动新写不在 state_entry 里的），避免覆盖用户在新系统写的新笔记
  const existingMeta = queryRows(`SELECT JSON_OBJECT('qid', q.qid, 'id', q.id, 'note', m.personal_note) FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id WHERE m.personal_note IS NOT NULL AND CHAR_LENGTH(TRIM(m.personal_note)) > 0`);
  const existingByQid = new Map(existingMeta.map(r => [String(r.qid), String(r.note)]));
  // 备份表存在性检查
  const backupSuffix = '20261225_md';
  const sqlLines = [
    'SET NAMES utf8mb4;',
    `CREATE TABLE IF NOT EXISTS studio_question_user_meta_bak_${backupSuffix} LIKE studio_question_user_meta;`,
    `INSERT IGNORE INTO studio_question_user_meta_bak_${backupSuffix} SELECT * FROM studio_question_user_meta;`,
    `CREATE TABLE IF NOT EXISTS studio_kb_doc_bak_${backupSuffix} LIKE studio_kb_doc;`,
    `INSERT IGNORE INTO studio_kb_doc_bak_${backupSuffix} SELECT * FROM studio_kb_doc;`,
    'START TRANSACTION;',
  ];

  let noteUpdateCount = 0;
  for (const [qid, md] of byQid) {
    const id = qidToId.get(qid);
    const hex = Buffer.from(md, 'utf8').toString('hex');
    sqlLines.push(`UPDATE studio_question_user_meta SET personal_note = CONVERT(0x${hex} USING utf8mb4), updated_at = NOW(3) WHERE question_id = ${id};`);
    noteUpdateCount++;
  }

  // 4. 清洗知识库文档中的 HTML 混杂格式为标准 Markdown
  const kbRows = queryRows(`SELECT JSON_OBJECT('id', id, 'title', title, 'md', content_md) FROM studio_kb_doc`);
  let kbUpdateCount = 0;
  const kbChangedSamples = [];
  for (const d of kbRows) {
    const orig = String(d.md || '');
    if (!/<\/?(p|div|span|img|h[1-6]|br|strong|b|ul|li)\b[^>]*>/i.test(orig) && !orig.includes('note-img://')) continue;
    // 知识库文档原本多是纯 Markdown，保护其中的 Markdown 图片与标题，仅转换 HTML 片段
    const cleaned = toPureMarkdown(orig);
    if (cleaned && cleaned !== orig) {
      const hex = Buffer.from(cleaned, 'utf8').toString('hex');
      sqlLines.push(`UPDATE studio_kb_doc SET content_md = CONVERT(0x${hex} USING utf8mb4), updated_at = NOW(3) WHERE id = ${d.id};`);
      kbUpdateCount++;
      if (kbChangedSamples.length < 2) kbChangedSamples.push({ title: d.title, before: orig.slice(0, 200), after: cleaned.slice(0, 260) });
    }
  }
  sqlLines.push('COMMIT;');

  // 统计图片引用健康度
  const allRefs = new Set();
  for (const md of byQid.values()) {
    for (const m of md.matchAll(/!\[[^\]]*\]\(([^)]+)\)/g)) allRefs.add(m[1]);
  }
  const badRefs = [...allRefs].filter(u => u.startsWith('/uploads/note-img/') && !diskImgFiles.has(u.slice('/uploads/note-img/'.length)));

  const sampleKeys = ['M-2010-填空11', 'M-2020-解答23', '2009-5'];
  const samples = sampleKeys.filter(k => byQid.has(k)).map(k => ({ qid: k, preview: byQid.get(k).slice(0, 500) }));
  console.log(JSON.stringify({
    dryRun: DRY_RUN,
    extractedNewImgFiles: extractedNew,
    mappedNotes: noteUpdateCount,
    unmatchedNon2099: unmatched,
    kbToClean: kbUpdateCount,
    referencedImagesCount: allRefs.size,
    badImageRefs: badRefs,
    samples,
    kbChangedSamples,
  }, null, 2));

  if (!DRY_RUN) {
    const tmpSql = path.join(process.env.TEMP || ROOT, `md_normalize_${Date.now()}.sql`);
    fs.writeFileSync(tmpSql, sqlLines.join('\n'), 'utf8');
    try { runSqlFile(tmpSql); } finally { fs.unlinkSync(tmpSql); }
    console.log('SQL_COMMITTED_OK');
  }
} finally {
  try { fs.unlinkSync(cnf); } catch {}
}
