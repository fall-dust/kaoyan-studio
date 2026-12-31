package com.kaoyan.studio.modules.kb;

import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务知识抽取器：把系统内业务数据投影成「可检索文本」。
 * 抽取一律复用 OwnershipGuard.readableQuestionsCondition 等既有可见性口径，
 * 保证「索引什么」与「能看什么」完全一致，不会把他人私有数据编入知识层。
 */
@Service
public class KbSourceExtractor {

    public record SourceItem(String refType, String refId, String refName, String heading, String text, Map<String, Object> meta) {}

    private final JdbcTemplate jdbc;
    private final OwnershipGuard guard;

    public KbSourceExtractor(JdbcTemplate jdbc, OwnershipGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /** 题目：题干 + 解析（去 HTML/SVG，各取前 1200 字）。 */
    public List<SourceItem> collectQuestions() {
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");
        List<Object> args = new ArrayList<>(rc.args());
        args.add(2000);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT q.id, q.qid, q.chapter_name AS chapterName, q.subject_code AS subjectCode, q.q_type AS qType, " +
                        "q.stem_md AS stemMd, q.answer_md AS answerMd, q.analysis_md AS analysisMd " +
                        "FROM studio_question q WHERE " + rc.sql() + " ORDER BY q.id DESC LIMIT ?", args.toArray());
        List<SourceItem> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String qid = str(r.get("qid"));
            String chapter = str(r.get("chapterName"));
            String subject = str(r.get("subjectCode"));
            String stem = clip(clean(str(r.get("stemMd"))), 1200);
            String answer = clip(clean(str(r.get("answerMd"))), 600);
            String analysis = clip(clean(str(r.get("analysisMd"))), 1200);
            StringBuilder text = new StringBuilder();
            text.append("题目 ").append(qid).append("（").append(subject.isBlank() ? "未分科目" : subject)
                    .append(chapter.isBlank() ? "" : "/" + chapter).append("）\n题干：").append(stem);
            if (!answer.isBlank()) text.append("\n参考答案：").append(answer);
            if (!analysis.isBlank()) text.append("\n解析：").append(analysis);
            String heading = "题目 " + qid + (chapter.isBlank() ? "" : " · " + chapter);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("refType", "QUESTION");
            meta.put("refId", String.valueOf(r.get("id")));
            meta.put("refName", qid);
            meta.put("qid", qid);
            meta.put("subjectCode", subject);
            meta.put("chapter", chapter);
            meta.put("qType", str(r.get("qType")));
            out.add(new SourceItem("QUESTION", String.valueOf(r.get("id")), qid, heading, text.toString(), meta));
        }
        return out;
    }

    /** 笔记：标题 + 正文 + 关联题号（仅本人笔记）。 */
    public List<SourceItem> collectNotes(String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT n.id, n.title, n.content_md AS contentMd, " +
                        "(SELECT GROUP_CONCAT(q.qid ORDER BY nq.sort_order SEPARATOR ', ') FROM studio_note_question nq " +
                        " JOIN studio_question q ON q.id=nq.question_id WHERE nq.note_id=n.id) AS qids " +
                        "FROM studio_note n WHERE n.uid=? ORDER BY n.updated_at DESC LIMIT 1000", uid);
        List<SourceItem> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String title = str(r.get("title"));
            String qids = str(r.get("qids"));
            String text = "笔记《" + title + "》" + (qids.isBlank() ? "" : "（关联题目：" + qids + "）") + "\n"
                    + clip(clean(str(r.get("contentMd"))), 1800);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("refType", "NOTE");
            meta.put("refId", String.valueOf(r.get("id")));
            meta.put("refName", title);
            meta.put("qids", qids);
            out.add(new SourceItem("NOTE", String.valueOf(r.get("id")), title, "笔记 · " + title, text, meta));
        }
        return out;
    }

    /** 学习画像摘要：让 AI 回答「我最近弱在哪」时有据可依。 */
    public SourceItem collectStats(String uid) {
        int attempts = intOf(jdbc.queryForObject("SELECT COUNT(*) FROM studio_practice_attempt WHERE uid=?", Integer.class, uid));
        int wrong = intOf(jdbc.queryForObject("SELECT COUNT(*) FROM studio_practice_attempt WHERE uid=? AND verdict='WRONG'", Integer.class, uid));
        int pool = intOf(jdbc.queryForObject("SELECT COUNT(*) FROM studio_question_user_meta WHERE uid=? AND in_pool=1 AND pool_manual_out=0", Integer.class, uid));
        int notes = intOf(jdbc.queryForObject("SELECT COUNT(*) FROM studio_note WHERE uid=?", Integer.class, uid));
        List<Map<String, Object>> weak = jdbc.queryForList(
                "SELECT q.chapter_name AS chapter, q.subject_code AS subject, COUNT(*) AS wrongCnt " +
                        "FROM studio_practice_attempt a JOIN studio_question q ON q.id=a.question_id " +
                        "WHERE a.uid=? AND a.verdict='WRONG' GROUP BY q.chapter_name, q.subject_code " +
                        "ORDER BY wrongCnt DESC LIMIT 5", uid);
        StringBuilder sb = new StringBuilder();
        sb.append("学习画像摘要（实时统计）\n");
        sb.append("累计作答 ").append(attempts).append(" 次，其中判错 ").append(wrong).append(" 次");
        if (attempts > 0) {
            sb.append("，正确率约 ").append(Math.round((attempts - wrong) * 1000.0 / attempts) / 10.0).append("%");
        }
        sb.append("；当前错题池 ").append(pool).append(" 题，笔记 ").append(notes).append(" 篇。\n");
        if (weak.isEmpty()) {
            sb.append("暂无明显薄弱章节（尚无判错记录）。");
        } else {
            sb.append("薄弱章节 Top").append(weak.size()).append("（按判错次数）：\n");
            for (Map<String, Object> w : weak) {
                sb.append("- ").append(str(w.get("subject"))).append(" / ").append(str(w.get("chapter")))
                        .append("：判错 ").append(w.get("wrongCnt")).append(" 次\n");
            }
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("refType", "STATS");
        meta.put("refId", uid);
        meta.put("refName", "学习画像");
        return new SourceItem("STATS", uid, "学习画像", "学习画像摘要", sb.toString(), meta);
    }

    private static int intOf(Integer v) {
        return v == null ? 0 : v;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 去掉题干里内嵌的 SVG / HTML 标签，只保留可检索文本。 */
    static String clean(String md) {
        if (md == null || md.isEmpty()) return "";
        String s = md.replaceAll("(?is)<svg.*?</svg>", " ")
                .replaceAll("(?is)<(script|style).*?</\\1>", " ")
                .replaceAll("(?s)<[^>]+>", " ")
                .replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", " ")
                .replaceAll("[ \\t]+", " ")
                .replaceAll("\\n{3,}", "\n\n");
        return s.trim();
    }
}
