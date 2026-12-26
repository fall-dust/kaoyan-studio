package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.paper.ViewService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 试卷/视图「做题详情」的 FCB 目录 + inode 内容体架构接口。
 *
 * 设计思想（借鉴现代文件系统把目录 FCB 拆分为 dentry 元数据 + inode 数据块）：
 * 1. /api/study/directory（目录 dentry）：只查询轻量元数据、得分状态、四色答题卡状态、停留时间与极短摘要，
 *    绝不 SELECT stem_md/opts_json/analysis_md/modules_json/note_md/review_json 等大文本字段，整卷目录几十 KB 毫秒返回。
 * 2. /api/study/inode/{id}（inode 内容体）：按 questionId（inode 号）在用户展开、跳转定位或进入视口时按需读取，
 *    返回完整题干、选项、解析、四要素讲评、笔记、AI 生效模块等全部信息；前端负责 inode 缓存与变更失效。
 */
@RestController
public class PaperArchiveController {
    private final JdbcTemplate jdbc;
    private final QuestionService questionService;
    private final ViewService viewService;
    private final ObjectMapper objectMapper;

    public PaperArchiveController(JdbcTemplate jdbc, QuestionService questionService,
                                  ViewService viewService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.questionService = questionService;
        this.viewService = viewService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/api/study/directory")
    public ApiResult<Map<String, Object>> directory(@RequestParam(required = false) String viewKey,
                                                   @RequestParam(required = false) Long viewId) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> vrows = com.kaoyan.studio.modules.paper.ViewService.resolveViewRows(jdbc, viewKey, viewId);
        if (viewKey == null && viewId == null) throw new BizException("请指定 viewKey 或 viewId");
        if (vrows.isEmpty()) throw new BizException(404, "视图不存在");
        Map<String, Object> v = vrows.get(0);
        Long vid = ((Number) v.get("id")).longValue();
        viewService.assertViewReadable(vid);

        List<Long> qids = viewService.resolveQuestionIds(vid);
        if (qids.isEmpty() && v.get("paper_id") != null) {
            qids = jdbc.queryForList(
                    "SELECT question_id FROM studio_view_question WHERE view_id=? ORDER BY sort_order, question_id",
                    Long.class, vid);
        }

        Map<String, Object> paperInfo = null;
        BigDecimal paperFullScore = null, paperEarned = null;
        Long paperId = v.get("paper_id") != null ? ((Number) v.get("paper_id")).longValue() : null;
        if (paperId != null) {
            List<Map<String, Object>> ps = jdbc.queryForList(
                    "SELECT p.*, s.earned AS paper_earned FROM studio_paper p LEFT JOIN studio_paper_score s ON s.paper_id=p.id AND s.uid=? WHERE p.id=?",
                    uid, paperId);
            if (!ps.isEmpty()) {
                Map<String, Object> p = ps.get(0);
                Map<String, Object> pi = new LinkedHashMap<>();
                pi.put("id", p.get("id")); pi.put("code", p.get("code")); pi.put("title", p.get("title"));
                pi.put("category", p.get("category"));
                pi.put("year", p.get("year")); pi.put("fullScore", p.get("full_score")); pi.put("qCount", p.get("q_count"));
                pi.put("headline", str(p.get("headline")));
                pi.put("extra", parseJson(str(p.get("extra_json"))));
                paperInfo = pi;
                paperFullScore = dec(p.get("full_score"));
                if (p.get("paper_earned") != null) paperEarned = dec(p.get("paper_earned"));
            }
        }

        // 目录查询：只 SELECT 轻量列；对 stem_md / user_answer 只取前缀片段，绝不拉取大字段正文
        Map<Long, Map<String, Object>> rowMap = new HashMap<>();
        Map<Long, List<Map<String, Object>>> tagMap = new HashMap<>();
        Map<Long, Long> stayMap = new HashMap<>();
        Map<Long, Boolean> hasAiMap = new HashMap<>();
        if (!qids.isEmpty()) {
            String in = "(" + String.join(",", Collections.nCopies(qids.size(), "?")) + ")";
            
            String sql = "SELECT q.id, q.qid, q.q_type, q.sub_no, q.part, q.book_name, q.chapter_name, q.max_score, " +
                    "LEFT(q.answer_md, 120) AS answer_brief, LEFT(q.stem_md, 1600) AS stem_prefix, " +
                    "m.starred, m.in_pool, CASE WHEN m.personal_note IS NOT NULL AND m.personal_note<>'' THEN 1 ELSE 0 END AS has_note, " +
                    "r.got_score, r.max_score AS rec_max, r.is_ok, LEFT(r.user_answer, 120) AS user_answer_brief, " +
                    "CASE WHEN r.note_md IS NOT NULL AND r.note_md<>'' THEN 1 ELSE 0 END AS has_note_md, " +
                    "CASE WHEN r.review_json IS NOT NULL AND r.review_json<>'' THEN 1 ELSE 0 END AS has_review, " +
                    "r.judged_at, d.state AS drill_state " +
                    "FROM studio_question q " +
                    "LEFT JOIN studio_question_user_meta m ON m.question_id=q.id AND m.uid=? " +
                    "LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=? " +
                    "LEFT JOIN studio_drill_state d ON d.question_id=q.id AND d.uid=? " +
                    "WHERE q.id IN " + in;
            // 修正参数顺序：m.uid 一个 ?、r.uid 一个 ?、d.uid 一个 ?、再 IN qids
            List<Object> uargs = new ArrayList<>(); uargs.add(uid); uargs.add(uid); uargs.add(uid); uargs.addAll(qids);
            for (Map<String, Object> r : jdbc.queryForList(sql, uargs.toArray())) {
                rowMap.put(num(r.get("id")), r);
            }

            Object[] idArgs = qids.toArray();
            for (Map<String, Object> t : jdbc.queryForList(
                    "SELECT qt.question_id AS qid, t.id AS id, t.name AS name, c.name AS category_name, c.color AS color " +
                            "FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id JOIN studio_tag_category c ON c.id=t.category_id " +
                            "WHERE qt.question_id IN " + in + " ORDER BY t.id", idArgs)) {
                Long qid = num(t.get("qid"));
                Map<String, Object> tag = new LinkedHashMap<>();
                tag.put("id", t.get("id")); tag.put("name", t.get("name")); tag.put("color", t.get("color"));
                tag.put("categoryName", t.get("category_name"));
                tagMap.computeIfAbsent(qid, k -> new ArrayList<>()).add(tag);
            }
            for (Map<String, Object> s : jdbc.queryForList(
                    "SELECT question_id, SUM(seconds) AS sec FROM studio_study_time_log WHERE question_id IN " + in + " GROUP BY question_id", idArgs)) {
                stayMap.put(num(s.get("question_id")), num(s.get("sec")));
            }
            for (Map<String, Object> a : jdbc.queryForList(
                    "SELECT DISTINCT question_id FROM studio_ai_answer_version WHERE is_active=1 AND question_id IN " + in, idArgs)) {
                hasAiMap.put(num(a.get("question_id")), true);
            }
        }

        List<Map<String, Object>> entries = new ArrayList<>();
        BigDecimal sumGot = BigDecimal.ZERO, sumMax = BigDecimal.ZERO;
        int right = 0, part = 0, wrong = 0, blank = 0, starred = 0, noted = 0, choice = 0, fill = 0, essay = 0, hasAiCount = 0;
        long totalStay = 0;

        for (Long qid : qids) {
            Map<String, Object> r = rowMap.get(qid);
            if (r == null) continue;
            Long id = num(r.get("id"));
            String qt = str(r.get("q_type"));
            if ("choice".equals(qt)) choice++; else if ("fill".equals(qt)) fill++; else essay++;
            BigDecimal m = dec(r.get("max_score"));
            sumMax = sumMax.add(m);

            BigDecimal got = r.get("got_score") != null ? dec(r.get("got_score")) : BigDecimal.ZERO;
            boolean graded = num(r.get("has_note_md")) == 1 || r.get("got_score") != null;
            boolean isOk = num(r.get("is_ok")) == 1 || (m.signum() > 0 && got.compareTo(m) >= 0);
            String state = "blank";
            if (graded) {
                sumGot = sumGot.add(got);
                if (isOk || (m.signum() > 0 && got.compareTo(m) >= 0)) { right++; state = "right"; }
                else if (got.signum() > 0) { part++; state = "part"; }
                else { wrong++; state = "wrong"; }
            } else blank++;

            boolean isStarred = num(r.get("starred")) == 1;
            boolean hasNote = num(r.get("has_note")) == 1;
            if (isStarred) starred++;
            if (hasNote) noted++;
            if (hasAiMap.getOrDefault(id, false)) hasAiCount++;

            String stemPlain = briefPlain(str(r.get("stem_prefix")));
            Map<String, Object> ar = new LinkedHashMap<>();
            ar.put("graded", graded);
            ar.put("score", r.get("got_score") != null ? got : null);
            ar.put("gotScore", r.get("got_score") != null ? got : null);
            ar.put("maxScore", r.get("rec_max") != null ? dec(r.get("rec_max")) : m);
            ar.put("isOk", isOk);
            ar.put("userAnswer", r.get("user_answer_brief"));
            ar.put("hasNoteMd", num(r.get("has_note_md")) == 1);
            ar.put("hasReview", num(r.get("has_review")) == 1);
            ar.put("gradedAt", str(r.get("judged_at")));

            Map<String, Object> myMeta = new LinkedHashMap<>();
            myMeta.put("starred", isStarred);
            myMeta.put("inPool", num(r.get("in_pool")) == 1);
            myMeta.put("hasNote", hasNote);

            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", id);                          // inode 号（questionId）
            e.put("qid", r.get("qid"));
            e.put("qType", qt);
            e.put("subNo", r.get("sub_no"));
            e.put("part", r.get("part"));
            e.put("bookName", r.get("book_name"));
            e.put("chapterName", r.get("chapter_name"));
            e.put("maxScore", m);
            e.put("answerBrief", plain(str(r.get("answer_brief"))).substring(0, Math.min(24, plain(str(r.get("answer_brief"))).length())));
            e.put("stemBrief", stemPlain.length() > 110 ? stemPlain.substring(0, 110) + "…" : stemPlain);
            e.put("searchText", (str(r.get("qid")) + " " + str(r.get("chapterName")) + " " + stemPlain).toLowerCase());
            e.put("answerRecord", ar);
            e.put("state", state);
            e.put("myMeta", myMeta);
            e.put("tags", tagMap.getOrDefault(id, List.of()));
            e.put("staySeconds", stayMap.getOrDefault(id, 0L));
            e.put("drillState", str(r.get("drill_state")));
            e.put("hasAi", hasAiMap.getOrDefault(id, false));
            entries.add(e);
            totalStay += stayMap.getOrDefault(id, 0L);
        }

        BigDecimal fullScore = (paperFullScore != null && paperFullScore.signum() > 0) ? paperFullScore : sumMax;
        BigDecimal earned = paperEarned != null ? paperEarned : sumGot;
        BigDecimal rateByRecorded = sumMax.signum() > 0 ? sumGot.multiply(BigDecimal.valueOf(100)).divide(sumMax, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        BigDecimal rate = fullScore.signum() > 0 ? earned.multiply(BigDecimal.valueOf(100)).divide(fullScore, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO;

        String headline = paperInfo != null ? str(paperInfo.get("headline")) : "";
        int overtimeMin = parseOvertime(headline);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("count", entries.size());
        summary.put("choiceCount", choice); summary.put("fillCount", fill); summary.put("essayCount", essay);
        summary.put("earned", earned); summary.put("earnedSum", sumGot);
        summary.put("recordedFull", sumMax);
        summary.put("fullScore", fullScore);
        summary.put("rate", rate); summary.put("rateByRecorded", rateByRecorded);
        summary.put("isPartial", sumMax.compareTo(fullScore) < 0);
        summary.put("rightCount", right); summary.put("partCount", part); summary.put("wrongCount", wrong); summary.put("blankCount", blank);
        summary.put("starredCount", starred); summary.put("noteCount", noted); summary.put("totalStaySeconds", totalStay);
        summary.put("wrongTotal", wrong + part); summary.put("hasAiCount", hasAiCount);
        summary.put("overtimeMinutes", overtimeMin);

        Map<String, Object> viewOut = new LinkedHashMap<>();
        viewOut.put("id", vid);
        viewOut.put("viewKey", v.get("view_key"));
        viewOut.put("name", v.get("name"));
        viewOut.put("kind", v.get("kind"));
        viewOut.put("renderer", v.get("renderer"));
        viewOut.put("paperId", paperId);
        viewOut.put("subsystemId", v.get("subsystem_id"));
        viewOut.put("config", parseJson(str(v.get("config_json"))));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("view", viewOut);
        res.put("paper", paperInfo);
        res.put("summary", summary);
        res.put("entries", entries);
        return ApiResult.ok(res);
    }

    @GetMapping("/api/study/inode/{id}")
    public ApiResult<Map<String, Object>> inode(@PathVariable long id) {
        Map<String, Object> d = new LinkedHashMap<>(questionService.detail(id));

        // 统一首刷档案字段为 camelCase，避免前端同时处理 snake_case/camelCase
        Map<String, Object> ar = new LinkedHashMap<>();
        Object rawRecObj = d.get("answerRecord");
        if (rawRecObj instanceof Map<?, ?> rawRec) {
            Map<String, Object> rm = new LinkedHashMap<>();
            for (Map.Entry<?, ?> en : rawRec.entrySet()) rm.put(String.valueOf(en.getKey()), en.getValue());
            Object gotObj = rm.get("got_score") != null ? rm.get("got_score") : rm.get("gotScore");
            String noteMd = str(rm.get("note_md") != null ? rm.get("note_md") : rm.get("noteMd"));
            BigDecimal got = gotObj != null ? dec(gotObj) : null;
            BigDecimal max = dec(rm.get("max_score") != null ? rm.get("max_score") : rm.get("maxScore"));
            if (got == null && !noteMd.isBlank()) got = BigDecimal.ZERO;
            Object isOkObj = rm.get("is_ok") != null ? rm.get("is_ok") : rm.get("isOk");
            boolean isOk = isTrue(isOkObj) || (max.signum() > 0 && got != null && got.compareTo(max) >= 0);
            ar.put("graded", got != null || !noteMd.isBlank());
            ar.put("score", got);
            ar.put("gotScore", got);
            ar.put("maxScore", max);
            ar.put("isOk", isOk);
            ar.put("userAnswer", str(rm.get("user_answer") != null ? rm.get("user_answer") : rm.get("userAnswer")));
            ar.put("userAnsHtml", str(rm.get("user_ans_html") != null ? rm.get("user_ans_html") : rm.get("userAnsHtml")));
            ar.put("noteMd", noteMd);
            ar.put("solutionMd", str(rm.get("solution_md") != null ? rm.get("solution_md") : rm.get("solutionMd")));
            Object revRaw = rm.get("review_json") != null ? rm.get("review_json") : rm.get("review");
            ar.put("review", revRaw instanceof String s ? parseJson(s) : revRaw);
            Object lossRaw = rm.get("loss_json") != null ? rm.get("loss_json") : rm.get("loss");
            ar.put("loss", lossRaw instanceof String s ? parseJson(s) : lossRaw);
            ar.put("gradedAt", str(rm.get("judged_at") != null ? rm.get("judged_at") : rm.get("gradedAt")));
        }
        if (ar.isEmpty()) ar.put("graded", false);
        d.put("answerRecord", ar);

        // AI 生效版本解析模块 + 兼容历史 aiBlocks 字段
        List<Map<String, Object>> aiBlocks = new ArrayList<>();
        Object activeObj = d.get("activeAiVersion");
        if (activeObj instanceof Map<?, ?> am) {
            Object bl = am.get("blocks");
            if (bl == null) bl = parseJson((String) am.get("blocks_json"));
            if (bl instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> mm) {
                        Map<String, Object> b = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> en : mm.entrySet()) b.put(String.valueOf(en.getKey()), en.getValue());
                        aiBlocks.add(b);
                    }
                }
            }
        }
        d.put("aiBlocks", aiBlocks);

        Long stay = jdbc.queryForObject("SELECT COALESCE(SUM(seconds),0) FROM studio_study_time_log WHERE question_id=?", Long.class, id);
        d.put("staySeconds", stay != null ? stay : 0L);
        return ApiResult.ok(d);
    }

    private int parseOvertime(String headline) {
        if (headline == null || headline.isBlank()) return 0;
        Matcher m = Pattern.compile("超时\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(小时|h|分钟|min)").matcher(headline);
        if (m.find()) {
            double v = Double.parseDouble(m.group(1));
            return m.group(2).startsWith("小时") || m.group(2).equals("h") ? (int) Math.round(v * 60) : (int) Math.round(v);
        }
        return 0;
    }

    private static boolean isTrue(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        return o != null && ("true".equalsIgnoreCase(String.valueOf(o)) || "1".equals(String.valueOf(o)));
    }

    private static String plain(String html) {
        if (html == null) return "";
        return html.replaceAll("<[^>]+>", " ").replaceAll("\\$+", " ").replaceAll("\\s+", " ").trim();
    }

    private static int matchBrace(String s, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) return i; }
        }
        return -1;
    }

    private static boolean simpleFracArg(String s) {
        return s.matches("[0-9a-zA-Z\\u0370-\\u03ff\\u0391-\\u03a9.+^]+");
    }

    /** 从最末一个 \frac 开始展开（最末者必为最内层，两个参数不含嵌套 \frac，循环必终止）。 */
    private static String expandFracs(String s) {
        int guard = 0;
        while (guard++ < 200) {
            int idx = s.lastIndexOf("\\frac");
            if (idx < 0) break;
            int p = idx + 5;
            while (p < s.length() && Character.isWhitespace(s.charAt(p))) p++;
            if (p >= s.length() || s.charAt(p) != '{') {
                s = s.substring(0, idx) + s.substring(idx + 5);
                continue;
            }
            int c1 = matchBrace(s, p);
            if (c1 < 0) break;
            int q = c1 + 1;
            while (q < s.length() && Character.isWhitespace(s.charAt(q))) q++;
            if (q >= s.length() || s.charAt(q) != '{') {
                s = s.substring(0, idx) + s.substring(idx + 5);
                continue;
            }
            int c2 = matchBrace(s, q);
            if (c2 < 0) break;
            String a = s.substring(p + 1, c1).trim();
            String b = s.substring(q + 1, c2).trim();
            if (a.contains("\\frac") || b.contains("\\frac")) {
                s = s.substring(0, idx) + s.substring(idx + 5);
                continue;
            }
            String aa = simpleFracArg(a) ? a : "(" + a + ")";
            String bb = simpleFracArg(b) ? b : "(" + b + ")";
            s = s.substring(0, idx) + aa + "/" + bb + s.substring(c2 + 1);
        }
        return s;
    }

    private static String expandSqrts(String s) {
        int guard = 0;
        String key = "\\sqrtCMD";
        while (guard++ < 200) {
            int idx = s.lastIndexOf(key);
            if (idx < 0) break;
            int p = idx + key.length();
            String opt = null;
            if (p < s.length() && s.charAt(p) == '[') {
                int cb = s.indexOf(']', p + 1);
                if (cb > 0) { opt = s.substring(p + 1, cb); p = cb + 1; }
            }
            while (p < s.length() && Character.isWhitespace(s.charAt(p))) p++;
            if (p >= s.length() || s.charAt(p) != '{') {
                s = s.substring(0, idx) + "√" + s.substring(idx + key.length());
                continue;
            }
            int c = matchBrace(s, p);
            if (c < 0) break;
            String inner = s.substring(p + 1, c).trim();
            String rep = opt != null ? "√" + opt + "(" + inner + ")" : (inner.length() == 1 ? "√" + inner : "√(" + inner + ")");
            s = s.substring(0, idx) + rep + s.substring(c + 1);
        }
        return s;
    }

    /** 折叠摘要/卡片内搜索专用：用花括号配对把题干 LaTeX 结构转为可读纯文本，避免折叠卡片露出 \dfrac、\begin 源码（不影响原 stem_md 与判卷）。 */
    private static String briefPlain(String md) {
        if (md == null) return "";
        String s = md.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", " [图] ").replaceAll("<[^>]+>", " ");
        s = s.replace("\\{", "\uE000").replace("\\}", "\uE001");
        s = s.replaceAll("\\\\\\\\\\s*", " ; ");
        s = s.replaceAll("\\\\[,;:!\\s]", " ");
        s = s.replace("\\left.", "").replace("\\right.", "").replace("\\left", "").replace("\\right", "");
        s = s.replaceAll("\\\\begin\\{(pmatrix|bmatrix)\\}", " \uE002 ")
             .replaceAll("\\\\end\\{(pmatrix|bmatrix)\\}", " \uE003 ")
             .replace("\\begin{cases}", " \uE000 ").replace("\\end{cases}", " \uE001 ");
        s = s.replaceAll("\\\\begin\\{[a-zA-Z]+\\*?\\}|\\\\end\\{[a-zA-Z]+\\*?\\}", " ");
        s = s.replace("&", " , ");
        s = s.replaceAll("\\\\underline\\s*\\{[^{}]*\\}", " ______ ")
             .replaceAll("\\\\(?:hspace|quad|qquad|hfill)(?:\\{[^{}]*\\})?", " ");
        s = s.replaceAll("\\\\[dt]frac", "\\\\frac");
        s = s.replaceAll("\\\\(?:mathrm|mathbf|boldsymbol|text|operatorname)\\s*\\{", "{");
        String[][] preMap = {
            {"\\arcsin", "arcsin "}, {"\\arctan", "arctan "}, {"\\arccos", "arccos "},
            {"\\ln", "ln "}, {"\\log", "log "}, {"\\sin", "sin "}, {"\\cos", "cos "}, {"\\tan", "tan "},
            {"\\lim", "lim "}, {"\\sqrt", "\\sqrtCMD"},
        };
        for (String[] kv : preMap) s = s.replace(kv[0], kv[1]);
        s = expandSqrts(s);
        s = expandFracs(s);
        s = s.replaceAll("\\^\\s*\\{([^{}]+)\\}", "^($1)").replaceAll("_\\s*\\{([^{}]+)\\}", "_($1)");
        s = s.replaceAll("\\^\\s*([0-9]+)", "^$1");
        s = s.replaceAll("\\^\\s*([a-zA-Z])", "^($1)");
        s = s.replaceAll("\\^\\(([^()]+)\\)(?=[a-zA-Z0-9])", "^($1) ");
        String[][] syms = {
            {"\\times", "×"}, {"\\div", "÷"}, {"\\neq", "≠"}, {"\\ne", "≠"}, {"\\le", "≤"}, {"\\ge", "≥"},
            {"\\infty", "∞"}, {"\\pm", "±"}, {"\\iint", "∬"}, {"\\int", "∫"}, {"\\sum", "Σ"}, {"\\pi", "π"},
            {"\\alpha", "α"}, {"\\beta", "β"}, {"\\lambda", "λ"}, {"\\theta", "θ"}, {"\\xi", "ξ"}, {"\\eta", "η"},
            {"\\Delta", "Δ"}, {"\\partial", "∂"}, {"\\rightarrow", "→"}, {"\\to", "→"}, {"\\cdot", "·"}, {"\\sim", "∼"},
        };
        for (String[] kv : syms) s = s.replace(kv[0], kv[1]);
        s = s.replaceAll("\\\\[a-zA-Z]+\\*?", "").replace("\\", "");
        s = s.replaceAll("\\{([^{}]*)\\}", "($1)");
        s = s.replace("\uE000", "{").replace("\uE001", "}").replace("\uE002", "(").replace("\uE003", ")");
        s = s.replace("$", "").replace("(d)", "d");
        s = s.replaceAll(",\\s*,+", ",").replaceAll(",\\s*}", " }");
        return s.replaceAll("\\s+([，。；、：）)\\]},])", "$1").replaceAll("([（(])\\s+", "$1")
                .replaceAll("（\\s+）", "（　）").replaceAll("\\s{2,}", " ").trim();
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static long num(Object o) { if (o == null) return 0L; if (o instanceof Boolean b) return b ? 1L : 0L; if (o instanceof Number n) return n.longValue(); try { return Long.parseLong(String.valueOf(o)); } catch (Exception e) { return 0L; } }
    private static BigDecimal dec(Object o) { return o == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(o)); }

    private Object parseJson(String json) {
        if (json == null || json.isBlank()) return null;
        try { return objectMapper.readValue(json, new TypeReference<Object>() {}); } catch (Exception e) { return null; }
    }
}



