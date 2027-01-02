package com.kaoyan.studio.modules.note;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.SubjectCodes;
import com.kaoyan.studio.modules.undo.UndoService;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 笔记模块（从零重设）：
 * - 不属于任何空间：不接收、不消费 scope / space / 文件夹 / 空间分组；
 * - 与题目绑定：一篇笔记（标题 + Markdown 正文）通过 studio_note_question 关联题目，
 *   至少关联 1 道题，可同时关联多道题；不提供不挂题的独立笔记。
 * 历史题目上的 personal_note 已在 V24 迁为关联该题的笔记，服务不再读写 personal_note 列。
 */
@Service
public class NoteService {
    private static final Pattern MD_IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\(\\s*<?([^)\\s>]+)>?(?:\\s+\"[^\"]*\")?\\s*\\)");
    private static final Pattern HTML_IMAGE = Pattern.compile("<img[^>]+src\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);

    private final JdbcTemplate jdbc;
    private final OwnershipGuard guard;
    private final BankService bankService;
    private final UndoService undoService;

    /** 业务来源进 outbox（切片 16）：setter 注入保持构造器兼容；未注入（非 Spring 单测）时跳过。 */
    private com.kaoyan.studio.modules.kb.v2.KbBusinessSourceService kbBusinessSources;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setKbBusinessSources(com.kaoyan.studio.modules.kb.v2.KbBusinessSourceService kbBusinessSources) {
        this.kbBusinessSources = kbBusinessSources;
    }

    public NoteService(JdbcTemplate jdbc, OwnershipGuard guard, BankService bankService, UndoService undoService) {
        this.jdbc = jdbc;
        this.guard = guard;
        this.bankService = bankService;
        this.undoService = undoService;
    }

    /** 解析逗号分隔或重复传入的 id 列表（如 bankIds=1,2）。 */
    private List<Long> parseIdList(Object raw) {
        List<Long> out = new ArrayList<>();
        if (raw == null) return out;
        if (raw instanceof Collection<?> c) {
            for (Object o : c) out.addAll(parseIdList(o));
            return out;
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return out;
        for (String part : s.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            try { out.add(Long.valueOf(p)); } catch (NumberFormatException e) { throw new BizException(400, "题库编号不合法：" + p); }
        }
        return out;
    }

    private String requireUid() {
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        return uid;
    }

    private Map<String, Object> requireOwnNote(long id) {
        String uid = requireUid();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_note WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "笔记不存在或已被删除");
        if (!Objects.equals(String.valueOf(rows.get(0).get("uid")), uid)) throw new BizException(403, "只能操作本人的笔记");
        return rows.get(0);
    }

    private String normalizeSubject(String raw) {
        String s = SubjectCodes.normalizeScopeFilter(raw);
        return s != null && SubjectCodes.isValidCode(s) ? s : null;
    }

    private List<Map<String, Object>> linkedQuestions(List<Long> noteIds) {
        if (noteIds == null || noteIds.isEmpty()) return new ArrayList<>();
        String in = "(" + String.join(",", Collections.nCopies(noteIds.size(), "?")) + ")";
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");
        List<Object> args = new ArrayList<>(noteIds);
        args.addAll(rc.args());
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT nq.note_id AS noteId, q.id, q.qid, q.sub_no AS subNo, q.q_type AS qType, q.subject_code AS subjectCode, q.chapter_name AS chapterName, " +
                        "q.book_name AS bookName, LEFT(REPLACE(REPLACE(q.stem_md, '\\n', ' '), '\\r', ' '), 90) AS stemBrief " +
                        "FROM studio_note_question nq JOIN studio_question q ON q.id=nq.question_id " +
                        "WHERE nq.note_id IN " + in + " AND " + rc.sql() +
                        " ORDER BY nq.note_id ASC, nq.sort_order ASC, nq.id ASC", args.toArray());
        for (Map<String, Object> r : rows) {
            // 防前端直接拿到内部 uid 等字段；只给展示所需
            r.remove("uid");
        }
        return rows;
    }

    private Map<Long, List<Map<String, Object>>> groupQuestionsByNote(List<Long> noteIds) {
        Map<Long, List<Map<String, Object>>> map = new LinkedHashMap<>();
        for (Map<String, Object> r : linkedQuestions(noteIds)) {
            Long nid = ((Number) r.get("noteId")).longValue();
            Map<String, Object> q = new LinkedHashMap<>(r);
            q.remove("noteId");
            map.computeIfAbsent(nid, k -> new ArrayList<>()).add(q);
        }
        return map;
    }

    /** 提取笔记正文中的全部图片地址（Markdown 图片优先，兼容内嵌 HTML img）。 */
    private List<String> extractImages(String md) {
        List<String> out = new ArrayList<>();
        if (md == null || md.isEmpty()) return out;
        Matcher m = MD_IMAGE.matcher(md);
        while (m.find()) {
            String url = m.group(1) == null ? "" : m.group(1).trim();
            if (!url.isEmpty()) out.add(url);
        }
        Matcher h = HTML_IMAGE.matcher(md);
        while (h.find()) {
            String url = h.group(1) == null ? "" : h.group(1).trim();
            if (!url.isEmpty()) out.add(url);
        }
        return out;
    }

    /** 去掉 Markdown 标记后取首行作为无标题笔记的兜底标题 */
    private String deriveTitle(String contentMd) {
        if (contentMd == null) return "";
        for (String line : contentMd.split("\\r?\\n")) {
            String s = line.replaceAll("^[#>*\\-+`~\\s]+", "").replaceAll("[*_`~]+", "").trim();
            if (!s.isEmpty()) return s.length() > 40 ? s.substring(0, 40) : s;
        }
        return "";
    }

    private List<Long> longList(Object raw) {
        LinkedHashSet<Long> out = new LinkedHashSet<>();
        if (raw instanceof Collection<?> c) {
            for (Object o : c) {
                if (o == null) continue;
                try { out.add(Long.valueOf(String.valueOf(o))); } catch (NumberFormatException e) { throw new BizException(400, "题目编号不合法：" + o); }
            }
        }
        return new ArrayList<>(out);
    }

    /** 笔记总览：本人笔记总数 + 已挂笔记的可读题目数。无空间维度。 */
    public Map<String, Object> overview() {
        String uid = requireUid();
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM studio_note WHERE uid=?", Long.class, uid);
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");
        List<Object> qcArgs = new ArrayList<>();
        qcArgs.add(uid);
        qcArgs.addAll(rc.args());
        Long questionCount = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT nq.question_id) FROM studio_note n JOIN studio_note_question nq ON nq.note_id=n.id " +
                        "JOIN studio_question q ON q.id=nq.question_id WHERE n.uid=? AND " + rc.sql(), Long.class, qcArgs.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total == null ? 0 : total);
        out.put("questionCount", questionCount == null ? 0 : questionCount);
        return out;
    }

    /** 笔记分页列表：返回正文摘要与关联题目；可按关键词 / 关联题目筛选。无空间维度。 */
    public Map<String, Object> list(Map<String, Object> q) {
        String uid = requireUid();
        Map<String, Object> params = q == null ? Map.of() : q;
        String keyword = params.get("keyword") == null ? "" : String.valueOf(params.get("keyword")).trim();
        Long questionId = null;
        if (params.get("questionId") != null && !String.valueOf(params.get("questionId")).isBlank()) {
            try { questionId = Long.valueOf(String.valueOf(params.get("questionId"))); } catch (NumberFormatException ignored) {}
        }
        String sort = params.get("sort") == null ? "updated_desc" : String.valueOf(params.get("sort"));
        int page = Math.max(1, params.get("page") == null ? 1 : Integer.parseInt(String.valueOf(params.get("page"))));
        int size = Math.min(100, Math.max(1, params.get("size") == null ? 20 : Integer.parseInt(String.valueOf(params.get("size")))));

        // 题库筛选：多选取交集，要求笔记至少关联一道同时属于所有所选题库的可读题目
        List<Long> bankIds = parseIdList(params.get("bankIds"));
        Set<Long> bankMembers = bankService.resolveIntersectionMemberIds(bankIds, uid);
        if (bankMembers != null && bankMembers.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("total", 0);
            empty.put("page", page);
            empty.put("size", size);
            empty.put("items", new ArrayList<>());
            return empty;
        }

        StringBuilder where = new StringBuilder(" WHERE n.uid=?");
        List<Object> args = new ArrayList<>();
        args.add(uid);
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");
        if (questionId != null) {
            where.append(" AND EXISTS (SELECT 1 FROM studio_note_question nq JOIN studio_question q ON q.id=nq.question_id WHERE nq.note_id=n.id AND nq.question_id=? AND ").append(rc.sql()).append(")");
            args.add(questionId);
            args.addAll(rc.args());
        }
        if (!keyword.isEmpty()) {
            String like = "%" + keyword + "%";
            where.append(" AND (n.title LIKE ? OR n.content_md LIKE ? OR EXISTS (SELECT 1 FROM studio_note_question nq JOIN studio_question q ON q.id=nq.question_id " +
                    "WHERE nq.note_id=n.id AND (q.qid LIKE ? OR q.stem_md LIKE ?) AND ").append(rc.sql()).append("))");
            args.add(like); args.add(like); args.add(like); args.add(like);
            args.addAll(rc.args());
        }
        if (bankMembers != null) {
            OwnershipGuard.SqlCondition rcB = guard.readableQuestionsCondition("qb");
            where.append(" AND EXISTS (SELECT 1 FROM studio_note_question nqb JOIN studio_question qb ON qb.id=nqb.question_id " +
                    "WHERE nqb.note_id=n.id AND qb.id IN (" + String.join(",", Collections.nCopies(bankMembers.size(), "?")) + ") AND " + rcB.sql() + ")");
            args.addAll(bankMembers);
            args.addAll(rcB.args());
        }
        String subjectFilter = normalizeSubject(params.get("subject") == null ? null : String.valueOf(params.get("subject")));
        if (subjectFilter != null) {
            String cond = SubjectCodes.sqlCondition(subjectFilter, "qs");
            OwnershipGuard.SqlCondition rcS = guard.readableQuestionsCondition("qs");
            where.append(" AND EXISTS (SELECT 1 FROM studio_note_question nqs JOIN studio_question qs ON qs.id=nqs.question_id " +
                    "WHERE nqs.note_id=n.id AND " + rcS.sql() + cond + ")");
            args.addAll(rcS.args());
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM studio_note n" + where, Long.class, args.toArray());

        String orderBy = switch (sort) {
            case "created_desc" -> " ORDER BY n.created_at DESC, n.id DESC ";
            case "title_asc" -> " ORDER BY n.title ASC, n.id DESC ";
            default -> " ORDER BY n.updated_at DESC, n.id DESC ";
        };
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add((page - 1) * size);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT n.id, n.title, LEFT(n.content_md, 360) AS preview, CHAR_LENGTH(n.content_md) AS contentLength, " +
                        "n.content_md AS _fullMd, n.created_at AS createdAt, n.updated_at AS updatedAt FROM studio_note n" + where + orderBy + " LIMIT ? OFFSET ?",
                pageArgs.toArray());
        for (Map<String, Object> r : rows) {
            r.put("mine", true);
            Object fullMd = r.remove("_fullMd");
            List<String> images = extractImages(fullMd == null ? null : String.valueOf(fullMd));
            r.put("coverImage", images.isEmpty() ? null : images.get(0));
            r.put("imageCount", images.size());
        }

        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> qMap = groupQuestionsByNote(ids);
        for (Map<String, Object> r : rows) {
            Long id = ((Number) r.get("id")).longValue();
            List<Map<String, Object>> qs = qMap.getOrDefault(id, new ArrayList<>());
            if (subjectFilter != null) qs = qs.stream().filter(qq -> subjectFilter.equals(String.valueOf(qq.get("subjectCode")))).toList();
            r.put("linkedQuestions", qs);
            r.put("questionCount", qs.size());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total == null ? 0 : total);
        out.put("page", page);
        out.put("size", size);
        out.put("items", rows);
        return out;
    }

    /** 单篇笔记详情：仅本人可读（笔记已全面改为私人笔记，不再支持公开）。 */
    public Map<String, Object> detail(long id) {
        String uid = requireUid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT n.*, COALESCE(NULLIF(u.display_name,''), u.username, '用户') AS author_name, u.avatar_url AS author_avatar " +
                        "FROM studio_note n LEFT JOIN studio_sys_user u ON u.id=n.uid WHERE n.id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "笔记不存在或已被删除");
        Map<String, Object> n = rows.get(0);
        boolean mine = uid.equals(String.valueOf(n.get("uid")));
        if (!mine) throw new BizException(403, "只能查看本人的笔记");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", n.get("id"));
        out.put("title", n.get("title"));
        out.put("contentMd", n.get("content_md"));
        out.put("createdAt", n.get("created_at"));
        out.put("updatedAt", n.get("updated_at"));
        out.put("mine", mine);
        out.put("authorName", n.get("author_name"));
        out.put("authorAvatarUrl", n.get("author_avatar"));
        List<Map<String, Object>> qs = groupQuestionsByNote(List.of(id)).getOrDefault(id, new ArrayList<>());
        out.put("linkedQuestions", qs);
        out.put("questionIds", qs.stream().map(x -> ((Number) x.get("id")).longValue()).toList());
        return out;
    }

    /** 新建 / 更新笔记：必须有标题或正文，且必须至少关联一道可读题目；标题留空时取正文首行。 */
    @Transactional
    public Map<String, Object> save(Map<String, Object> body) {
        String uid = requireUid();
        Long id = null;
        if (body.get("id") != null && !String.valueOf(body.get("id")).isBlank()) {
            try { id = Long.valueOf(String.valueOf(body.get("id"))); } catch (NumberFormatException e) { throw new BizException(400, "笔记编号不合法"); }
        }
        String contentMd = body.get("contentMd") == null ? "" : String.valueOf(body.get("contentMd"));
        String title = body.get("title") == null ? "" : String.valueOf(body.get("title")).trim();
        List<Long> questionIds = longList(body.get("questionIds"));
        if (questionIds.isEmpty()) throw new BizException("笔记必须至少关联一道题目");
        guard.assertQuestionsReadable(questionIds);

        if (title.isEmpty()) title = deriveTitle(contentMd);
        if (title.isEmpty() && contentMd.trim().isEmpty()) throw new BizException("请填写笔记标题或正文");
        if (title.isEmpty()) title = "题目笔记";
        if (title.length() > 200) title = title.substring(0, 200);

        if (id == null) {
            jdbc.update("INSERT INTO studio_note(uid, title, content_md) VALUES(?,?,?)", uid, title, contentMd);
            id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        } else {
            requireOwnNote(id);
            jdbc.update("UPDATE studio_note SET title=?, content_md=?, updated_at=NOW(3) WHERE id=? AND uid=?", title, contentMd, id, uid);
            jdbc.update("DELETE FROM studio_note_question WHERE note_id=?", id);
        }
        int order = 0;
        for (Long qid : questionIds) {
            order += 10;
            jdbc.update("INSERT INTO studio_note_question(note_id, question_id, sort_order) VALUES(?,?,?)", id, qid, order);
        }
        // 同一事务内把笔记来源变更排进 outbox，由知识 Worker 版本化重建笔记索引
        if (kbBusinessSources != null) {
            kbBusinessSources.enqueueCurrentUser(uid, com.kaoyan.studio.modules.kb.v2.KbBusinessSourceService.TYPE_NOTE);
        }
        return detail(id);
    }

    /** 删除笔记（走撤回中心，可恢复笔记与全部题目关联）。 */
    @Transactional
    public Map<String, Object> delete(long id) {
        requireOwnNote(id);
        return undoService.executeDirect("NOTE_DELETE", Map.of("id", id));
    }

    /** 某道题上的全部本人笔记（题卡 / 题目详情内嵌展示与编辑用）。 */
    public List<Map<String, Object>> byQuestion(long questionId) {
        String uid = requireUid();
        guard.assertQuestionReadable(questionId);
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");
        // SELECT 子句中的计数子查询排在最前，其 ? 参数先于外层 n.uid 与 nq.question_id
        List<Object> mainArgs = new ArrayList<>(rc.args());
        mainArgs.add(uid);
        mainArgs.add(questionId);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT n.id, n.title, n.content_md AS contentMd, n.created_at AS createdAt, n.updated_at AS updatedAt, " +
                        "(SELECT COUNT(*) FROM studio_note_question nq2 JOIN studio_question q ON q.id=nq2.question_id WHERE nq2.note_id=n.id AND " + rc.sql() + ") AS questionCount " +
                        "FROM studio_note n JOIN studio_note_question nq ON nq.note_id=n.id " +
                        "WHERE n.uid=? AND nq.question_id=? ORDER BY n.updated_at DESC, n.id DESC", mainArgs.toArray());
        for (Map<String, Object> r : rows) {
            r.put("mine", true);
            Long nid = ((Number) r.get("id")).longValue();
            // 带上该笔记的全部可读关联题目 id，题卡内编辑保存时不会丢掉它关联的其他题目
            List<Object> innerArgs = new ArrayList<>(List.of(nid));
            innerArgs.addAll(rc.args());
            r.put("questionIds", jdbc.queryForList(
                    "SELECT nq.question_id FROM studio_note_question nq JOIN studio_question q ON q.id=nq.question_id WHERE nq.note_id=? AND " + rc.sql() + " ORDER BY nq.sort_order, nq.id",
                    Long.class, innerArgs.toArray()));
        }
        return rows;
    }
}