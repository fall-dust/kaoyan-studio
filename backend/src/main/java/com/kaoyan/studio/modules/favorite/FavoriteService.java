package com.kaoyan.studio.modules.favorite;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.bank.SubjectCodes;
import com.kaoyan.studio.modules.paper.entity.ViewDef;
import com.kaoyan.studio.modules.paper.ViewService;
import com.kaoyan.studio.modules.undo.UndoService;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 收藏模块（从零重设）：
 * - 不属于任何空间：所有接口都不接收、不消费 scope / space，也不挂题库展示分组；
 * - 与题目绑定：唯一收藏对象是题目。题目星标存于 studio_question_user_meta.starred / starred_at，
 *   个人收藏夹 studio_fav_folder 只装题目（studio_fav_item，一道题可进多个夹）。
 */
@Service
public class FavoriteService {
    private static final Pattern COLOR_RE = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final String DEFAULT_COLOR = "#224D48";

    private final JdbcTemplate jdbc;
    private final OwnershipGuard guard;
    private final BankService bankService;
    private final QuestionService questionService;
    private final ViewService viewService;
    private final UndoService undoService;

    public FavoriteService(JdbcTemplate jdbc, OwnershipGuard guard, BankService bankService,
                           QuestionService questionService, ViewService viewService, UndoService undoService) {
        this.jdbc = jdbc;
        this.guard = guard;
        this.bankService = bankService;
        this.questionService = questionService;
        this.viewService = viewService;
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
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return out;
        for (String part : s.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            Long id = toLong(p);
            if (id != null) out.add(id);
        }
        return out;
    }

    private String requireUid() {
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        return uid;
    }

    private Map<String, Object> requireOwnFolder(long folderId) {
        String uid = requireUid();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_fav_folder WHERE id=?", folderId);
        if (rows.isEmpty()) throw new BizException(404, "收藏夹不存在或已被删除");
        Map<String, Object> r = rows.get(0);
        if (!Objects.equals(String.valueOf(r.get("uid")), uid)) throw new BizException(403, "只能操作本人的收藏夹");
        return r;
    }

    private String normalizeColor(Object raw) {
        String c = raw == null ? "" : String.valueOf(raw).trim();
        return COLOR_RE.matcher(c).matches() ? c.toLowerCase() : DEFAULT_COLOR;
    }

    private Long toLong(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return null;
        try { return Long.valueOf(s); } catch (NumberFormatException e) { throw new BizException(400, "参数不是有效的数字：" + s); }
    }

    /** 用户初始至少有一个「默认收藏夹」：首次访问时自动创建，并把本人已加星但未归夹的题目归入其中。 */
    private void ensureDefaultFolder(String uid) {
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_fav_folder WHERE uid=?", Integer.class, uid);
        if (cnt != null && cnt > 0) return;
        jdbc.update("INSERT INTO studio_fav_folder(uid, name, color, sort_order) VALUES(?,?,?,?)", uid, "默认收藏夹", DEFAULT_COLOR, 10);
        Long fid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (fid != null) {
            List<Long> ungrouped = jdbc.queryForList(
                    "SELECT m.question_id FROM studio_question_user_meta m WHERE m.uid=? AND m.starred=1 " +
                            "AND NOT EXISTS (SELECT 1 FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id WHERE f.uid=? AND fi.question_id=m.question_id) " +
                            "ORDER BY COALESCE(m.starred_at, m.updated_at) DESC, m.question_id ASC", Long.class, uid, uid);
            int order = 0;
            for (Long qid : ungrouped) {
                order += 10;
                jdbc.update("INSERT INTO studio_fav_item(folder_id, question_id, sort_order) VALUES(?,?,?)", fid, qid, order);
            }
        }
    }

    private List<Map<String, Object>> listFolders(String uid) {
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");
        // SELECT 子句中的计数子查询先出现，其 ? 参数在前，外层 f.uid=? 在后
        List<Object> args = new ArrayList<>(rc.args());
        args.add(uid);
        return jdbc.queryForList(
                "SELECT f.id, f.name, f.color, f.sort_order AS sortOrder, f.created_at AS createdAt, " +
                        "(SELECT COUNT(*) FROM studio_fav_item fi JOIN studio_question q ON q.id=fi.question_id " +
                        " WHERE fi.folder_id=f.id AND " + rc.sql() + ") AS itemCount " +
                        "FROM studio_fav_folder f WHERE f.uid=? ORDER BY f.sort_order ASC, f.id ASC", args.toArray());
    }

    /** 收藏总览：个人收藏夹（附夹内可读题数）+ 全部星标题数 + 未归夹题数 + 筛选候选项。无空间维度。 */
    public Map<String, Object> overview() {
        return overview(null);
    }

    /** 收藏总览支持可选 subject 参数：仅收敛章节候选项并额外给出各科星标计数，不改变收藏夹本身归属。 */
    public Map<String, Object> overview(String subject) {
        String uid = requireUid();
        ensureDefaultFolder(uid);
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");

        List<Map<String, Object>> folders = listFolders(uid);

        String baseJoin = " FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id WHERE m.uid=? AND m.starred=1 AND " + rc.sql();
        List<Object> baseArgList = new ArrayList<>();
        baseArgList.add(uid);
        baseArgList.addAll(rc.args());
        Object[] baseArgs = baseArgList.toArray();
        Long allCount = jdbc.queryForObject("SELECT COUNT(*)" + baseJoin, Long.class, baseArgs);
        Long ungroupedCount = jdbc.queryForObject("SELECT COUNT(*)" + baseJoin +
                " AND NOT EXISTS (SELECT 1 FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id WHERE f.uid=m.uid AND fi.question_id=q.id)", Long.class, baseArgs);

        List<String> chapters = jdbc.queryForList("SELECT DISTINCT q.chapter_name FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id " +
                "WHERE m.uid=? AND m.starred=1 AND q.chapter_name IS NOT NULL AND q.chapter_name<>''" + SubjectCodes.sqlCondition(subject, "q") + " ORDER BY q.chapter_name", String.class, uid);
        List<String> qTypes = jdbc.queryForList("SELECT DISTINCT q.q_type FROM studio_question_user_meta m JOIN studio_question q ON q.id=m.question_id " +
                "WHERE m.uid=? AND m.starred=1 AND q.q_type IS NOT NULL AND q.q_type<>'' ORDER BY q.q_type", String.class, uid);

        Map<String, Long> subjectCounts = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT q.subject_code AS sc, COUNT(*) AS cnt" + baseJoin + " AND q.subject_code IS NOT NULL GROUP BY q.subject_code", baseArgs)) {
            if (row.get("sc") != null) subjectCounts.put(String.valueOf(row.get("sc")), ((Number) row.get("cnt")).longValue());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("folders", folders);
        out.put("allCount", allCount == null ? 0 : allCount);
        out.put("ungroupedCount", ungroupedCount == null ? 0 : ungroupedCount);
        out.put("chapters", chapters);
        out.put("qTypes", qTypes);
        out.put("subjectCounts", subjectCounts);
        return out;
    }

    /** 收藏题目分页查询：只看本人星标题；可按收藏夹 / 未归夹 / 关键词 / 题型 / 章节 / 标签筛选。无空间维度。 */
    public Map<String, Object> queryItems(Map<String, Object> q) {
        String uid = requireUid();
        ensureDefaultFolder(uid);
        Map<String, Object> params = q == null ? Map.of() : q;
        Long folderId = toLong(params.get("folderId"));
        if (folderId != null) requireOwnFolder(folderId);
        boolean ungroupedOnly = Boolean.parseBoolean(String.valueOf(params.getOrDefault("ungroupedOnly", false)));
        String keyword = params.get("keyword") == null ? "" : String.valueOf(params.get("keyword")).trim();
        String qType = params.get("qType") == null || String.valueOf(params.get("qType")).isBlank() ? null : String.valueOf(params.get("qType"));
        String chapter = params.get("chapter") == null || String.valueOf(params.get("chapter")).isBlank() ? null : String.valueOf(params.get("chapter"));
        Long tagId = toLong(params.get("tagId"));
        String sort = params.get("sort") == null ? "starred_desc" : String.valueOf(params.get("sort"));
        int page = Math.max(1, params.get("page") == null ? 1 : Integer.parseInt(String.valueOf(params.get("page"))));
        int size = Math.min(200, Math.max(1, params.get("size") == null ? 30 : Integer.parseInt(String.valueOf(params.get("size")))));

        // 题库筛选：多选时取交集（题目须同时在所有所选题库中）；逐库校验可读权限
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

        List<Object> fromArgs = new ArrayList<>();
        fromArgs.add(uid);
        StringBuilder from = new StringBuilder(" FROM studio_question q JOIN studio_question_user_meta m ON m.question_id=q.id AND m.uid=? ");
        if (folderId != null) {
            from.append(" JOIN studio_fav_item fi ON fi.question_id=q.id AND fi.folder_id=? ");
            fromArgs.add(folderId);
        }
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");
        List<Object> whereArgs = new ArrayList<>(rc.args());
        StringBuilder where = new StringBuilder(" WHERE m.starred=1 AND " + rc.sql());
        if (ungroupedOnly) {
            where.append(" AND NOT EXISTS (SELECT 1 FROM studio_fav_item fi2 JOIN studio_fav_folder f2 ON f2.id=fi2.folder_id WHERE f2.uid=m.uid AND fi2.question_id=q.id)");
        }
        if (!keyword.isEmpty()) {
            where.append(" AND (q.qid LIKE ? OR q.stem_md LIKE ? OR q.chapter_name LIKE ?)");
            String like = "%" + keyword + "%";
            whereArgs.add(like); whereArgs.add(like); whereArgs.add(like);
        }
        if (qType != null) { where.append(" AND q.q_type=?"); whereArgs.add(qType); }
        if (chapter != null) { where.append(" AND q.chapter_name=?"); whereArgs.add(chapter); }
        where.append(SubjectCodes.sqlCondition(params.get("subject") == null ? null : String.valueOf(params.get("subject")), "q"));
        if (tagId != null) { where.append(" AND EXISTS (SELECT 1 FROM studio_question_tag qt WHERE qt.question_id=q.id AND qt.tag_id=? AND qt.uid=?)"); whereArgs.add(tagId); whereArgs.add(uid == null ? "" : uid); }
        if (bankMembers != null) {
            where.append(" AND q.id IN (" + String.join(",", Collections.nCopies(bankMembers.size(), "?")) + ")");
            whereArgs.addAll(bankMembers);
        }

        List<Object> countArgs = new ArrayList<>(fromArgs);
        countArgs.addAll(whereArgs);
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + from + where, Long.class, countArgs.toArray());

        String orderBy = switch (sort) {
            case "starred_asc" -> " ORDER BY COALESCE(m.starred_at, m.updated_at) ASC, q.id ASC ";
            case "qid_asc" -> " ORDER BY q.qid ASC, q.id ASC ";
            case "manual" -> folderId != null ? " ORDER BY fi.sort_order ASC, fi.id ASC " : " ORDER BY COALESCE(m.starred_at, m.updated_at) DESC, q.id DESC ";
            default -> " ORDER BY COALESCE(m.starred_at, m.updated_at) DESC, q.id DESC ";
        };
        List<Object> pageArgs = new ArrayList<>(fromArgs);
        pageArgs.add(uid);
        pageArgs.addAll(whereArgs);
        pageArgs.add(size);
        pageArgs.add((page - 1) * size);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT q.id, COALESCE(m.starred_at, m.updated_at) AS starredAt, r.got_score AS score, r.max_score AS maxScore, r.is_ok AS isOk" +
                        from + " LEFT JOIN studio_answer_record r ON r.question_id=q.id AND r.uid=?" +
                        where + orderBy + " LIMIT ? OFFSET ?", pageArgs.toArray());

        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, Map<String, Object>> extraById = new HashMap<>();
        for (Map<String, Object> r : rows) extraById.put(((Number) r.get("id")).longValue(), r);

        // 当前页题目所属的本人收藏夹
        Map<Long, List<Map<String, Object>>> folderMap = new HashMap<>();
        if (!ids.isEmpty()) {
            String in = "(" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
            List<Object> fArgs = new ArrayList<>();
            fArgs.add(uid);
            fArgs.addAll(ids);
            for (Map<String, Object> r : jdbc.queryForList(
                    "SELECT fi.question_id, f.id, f.name, f.color FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id " +
                            "WHERE f.uid=? AND fi.question_id IN " + in + " ORDER BY f.sort_order, f.id", fArgs.toArray())) {
                Long qid = ((Number) r.get("question_id")).longValue();
                Map<String, Object> fObj = new LinkedHashMap<>();
                fObj.put("id", r.get("id")); fObj.put("name", r.get("name")); fObj.put("color", r.get("color"));
                folderMap.computeIfAbsent(qid, k -> new ArrayList<>()).add(fObj);
            }
        }

        List<Map<String, Object>> enriched = ids.isEmpty() ? new ArrayList<>() : questionService.listByIdsInOrder(ids, false);
        for (Map<String, Object> item : enriched) {
            Long id = ((Number) item.get("id")).longValue();
            Map<String, Object> ex = extraById.get(id);
            item.put("starredAt", ex != null ? ex.get("starredAt") : null);
            item.put("score", ex != null ? ex.get("score") : null);
            item.put("maxScore", ex != null ? ex.get("maxScore") : null);
            Object okObj = ex != null ? ex.get("isOk") : null;
            boolean isOk = okObj instanceof Boolean b ? b : (okObj instanceof Number n && n.intValue() == 1);
            item.put("isOk", isOk);
            item.put("folders", folderMap.getOrDefault(id, List.of()));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total == null ? 0 : total);
        out.put("page", page);
        out.put("size", size);
        out.put("items", enriched);
        return out;
    }

    /** 单题的收藏状态：全部收藏夹 + 当前所在收藏夹 + 是否已收藏（供题卡统一收藏按钮选择收藏夹）。 */
    public Map<String, Object> questionFolderState(long questionId) {
        String uid = requireUid();
        guard.assertQuestionReadable(questionId);
        ensureDefaultFolder(uid);
        List<Long> folderIds = jdbc.queryForList(
                "SELECT fi.folder_id FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id WHERE f.uid=? AND fi.question_id=? ORDER BY f.sort_order, f.id",
                Long.class, uid, questionId);
        List<Map<String, Object>> starredRows = jdbc.queryForList(
                "SELECT starred FROM studio_question_user_meta WHERE uid=? AND question_id=?", uid, questionId);
        boolean starred = !starredRows.isEmpty() && Boolean.TRUE.equals(toBoolValue(starredRows.get(0).get("starred")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("starred", starred || !folderIds.isEmpty());
        out.put("folderIds", folderIds);
        out.put("folders", listFolders(uid));
        return out;
    }

    /** 设置单题所在收藏夹（整体覆盖）：必须至少选择 1 个收藏夹，并点亮收藏星标。 */
    @Transactional
    public Map<String, Object> setQuestionFolders(long questionId, List<Long> folderIds) {
        String uid = requireUid();
        guard.assertQuestionReadable(questionId);
        ensureDefaultFolder(uid);
        LinkedHashSet<Long> target = new LinkedHashSet<>();
        if (folderIds != null) for (Long fid : folderIds) if (fid != null) target.add(fid);
        if (target.isEmpty()) throw new BizException("请至少选择一个收藏夹；不想收藏请点「取消收藏」");
        for (Long fid : target) requireOwnFolder(fid);

        List<Long> existing = jdbc.queryForList(
                "SELECT fi.folder_id FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id WHERE f.uid=? AND fi.question_id=?",
                Long.class, uid, questionId);
        for (Long old : existing) {
            if (!target.contains(old)) jdbc.update("DELETE FROM studio_fav_item WHERE folder_id=? AND question_id=?", old, questionId);
        }
        for (Long fid : target) {
            if (existing.contains(fid)) continue;
            Integer maxOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_fav_item WHERE folder_id=?", Integer.class, fid);
            jdbc.update("INSERT INTO studio_fav_item(folder_id, question_id, sort_order) VALUES(?,?,?)", fid, questionId, (maxOrder == null ? 0 : maxOrder) + 10);
        }
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("INSERT INTO studio_question_user_meta(uid, question_id, starred, starred_at, in_pool, pool_manual_out) VALUES(?,?,1,?,0,0) " +
                "ON DUPLICATE KEY UPDATE starred=1, starred_at=COALESCE(starred_at, ?)", uid, questionId, now, now);
        return questionFolderState(questionId);
    }

    private Boolean toBoolValue(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean b) return b;
        return "1".equals(String.valueOf(o)) || "true".equalsIgnoreCase(String.valueOf(o));
    }

    /** 删除收藏夹前校验：至少保留一个收藏夹。 */
    public void assertCanDeleteFolder(long folderId) {
        String uid = requireUid();
        requireOwnFolder(folderId);
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_fav_folder WHERE uid=?", Integer.class, uid);
        if (cnt == null || cnt <= 1) throw new BizException("至少保留一个收藏夹：当前只剩这一个收藏夹，不能删除。请先新建一个收藏夹，再删除它");
    }

    @Transactional
    public Map<String, Object> saveFolder(Map<String, Object> body) {
        String uid = requireUid();
        String name = body.get("name") == null ? "" : String.valueOf(body.get("name")).trim();
        if (name.isEmpty()) throw new BizException("收藏夹名称不能为空");
        if (name.length() > 80) name = name.substring(0, 80);
        String color = normalizeColor(body.get("color"));

        Long id = toLong(body.get("id"));
        Long dup;
        if (id == null) {
            dup = jdbc.queryForObject("SELECT COUNT(*) FROM studio_fav_folder WHERE uid=? AND name=?", Long.class, uid, name);
            if (dup != null && dup > 0) throw new BizException("已有同名收藏夹「" + name + "」");
            Integer maxSo = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_fav_folder WHERE uid=?", Integer.class, uid);
            jdbc.update("INSERT INTO studio_fav_folder(uid, name, color, sort_order) VALUES(?,?,?,?)",
                    uid, name, color, (maxSo == null ? 0 : maxSo) + 10);
            id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        } else {
            requireOwnFolder(id);
            dup = jdbc.queryForObject("SELECT COUNT(*) FROM studio_fav_folder WHERE uid=? AND name=? AND id<>?", Long.class, uid, name, id);
            if (dup != null && dup > 0) throw new BizException("已有同名收藏夹「" + name + "」");
            jdbc.update("UPDATE studio_fav_folder SET name=?, color=? WHERE id=? AND uid=?", name, color, id, uid);
        }
        return jdbc.queryForMap("SELECT id, uid, name, color, sort_order AS sortOrder, created_at AS createdAt FROM studio_fav_folder WHERE id=?", id);
    }

    @Transactional
    public void reorderFolders(List<Map<String, Object>> items) {
        String uid = requireUid();
        if (items == null) return;
        int i = 0;
        for (Map<String, Object> it : items) {
            if (it == null) continue;
            Long fid = toLong(it.get("id"));
            if (fid == null) continue;
            requireOwnFolder(fid);
            int so = it.get("sortOrder") == null ? (i + 1) * 10 : Integer.parseInt(String.valueOf(it.get("sortOrder")));
            jdbc.update("UPDATE studio_fav_folder SET sort_order=? WHERE id=? AND uid=?", so, fid, uid);
            i++;
        }
    }

    /** 把题目归入一个或多个收藏夹，同时点亮题目星标（已加星保留首次加星时间）。 */
    @Transactional
    public Map<String, Object> addItemsToFolders(List<Long> folderIds, List<Long> questionIds) {
        String uid = requireUid();
        if (folderIds == null || folderIds.isEmpty()) throw new BizException("请选择要加入的收藏夹");
        if (questionIds == null || questionIds.isEmpty()) throw new BizException("请选择题目");
        LinkedHashSet<Long> folders = new LinkedHashSet<>(folderIds);
        for (Long fid : folders) requireOwnFolder(fid);
        List<Long> dedupQids = questionIds.stream().filter(Objects::nonNull).distinct().toList();
        if (dedupQids.isEmpty()) throw new BizException("请选择题目");
        guard.assertQuestionsReadable(dedupQids);

        int addedLinks = 0;
        for (Long fid : folders) {
            Integer maxOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_fav_item WHERE folder_id=?", Integer.class, fid);
            int order = maxOrder == null ? 0 : maxOrder;
            for (Long qid : dedupQids) {
                Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM studio_fav_item WHERE folder_id=? AND question_id=?", Integer.class, fid, qid);
                if (exists != null && exists > 0) continue;
                order += 10;
                jdbc.update("INSERT INTO studio_fav_item(folder_id, question_id, sort_order) VALUES(?,?,?)", fid, qid, order);
                addedLinks++;
            }
        }
        LocalDateTime now = LocalDateTime.now();
        for (Long qid : dedupQids) {
            jdbc.update("INSERT INTO studio_question_user_meta(uid, question_id, starred, starred_at, in_pool, pool_manual_out) VALUES(?,?,1,?,0,0) " +
                    "ON DUPLICATE KEY UPDATE starred=1, starred_at=COALESCE(starred_at, ?)", uid, qid, now, now);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("addedLinks", addedLinks);
        out.put("questionCount", dedupQids.size());
        return out;
    }

    @Transactional
    public Map<String, Object> removeItemsDirect(long folderId, List<Long> questionIds) {
        requireOwnFolder(folderId);
        if (questionIds == null || questionIds.isEmpty()) throw new BizException("请先选择要移出的题目");
        Map<String, Object> out = new LinkedHashMap<>();
        out.putAll(undoService.executeDirect("FAV_ITEM_REMOVE", Map.of("folderId", folderId, "questionIds", questionIds)));
        return out;
    }

    @Transactional
    public Map<String, Object> unstarBatch(List<Long> questionIds) {
        if (questionIds == null || questionIds.isEmpty()) throw new BizException("请先选择题目");
        guard.assertQuestionsReadable(questionIds);
        return undoService.executeDirect("FAV_UNSTAR", Map.of("questionIds", questionIds));
    }

    @Transactional
    public void reorderItems(long folderId, List<Long> orderedIds) {
        requireOwnFolder(folderId);
        if (orderedIds == null) return;
        int i = 0;
        for (Long qid : orderedIds) {
            if (qid == null) continue;
            jdbc.update("UPDATE studio_fav_item SET sort_order=? WHERE folder_id=? AND question_id=?", (i + 1) * 10, folderId, qid);
            i++;
        }
    }

    /** 用收藏题目生成一份研习视图（导出动作；目标空间由调用方显式选择，收藏模块本身不归属任何空间）。 */
    @Transactional
    public Map<String, Object> createStudyView(Map<String, Object> body) {
        String title = body.get("title") == null ? "" : String.valueOf(body.get("title")).trim();
        if (title.isEmpty()) title = "收藏研习-" + java.time.LocalDate.now().toString().substring(5);
        List<Long> qids = new ArrayList<>();
        Object rawIds = body.get("questionIds");
        if (rawIds instanceof List<?> raw) {
            raw.stream().filter(Objects::nonNull).map(o -> Long.valueOf(String.valueOf(o))).distinct().forEach(qids::add);
        }
        if (qids.isEmpty() && body.get("filters") instanceof Map<?, ?> fm) {
            Map<String, Object> fmap = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : fm.entrySet()) fmap.put(String.valueOf(e.getKey()), e.getValue());
            fmap.put("page", 1);
            fmap.put("size", 500);
            Map<String, Object> res = queryItems(fmap);
            if (res.get("items") instanceof List<?> list) {
                for (Object o : list) if (o instanceof Map<?, ?> m && m.get("id") != null) qids.add(Long.valueOf(String.valueOf(m.get("id"))));
            }
        }
        if (qids.isEmpty()) throw new BizException("当前收藏筛选下没有可生成研习视图的题目");
        Set<Long> readableSet = guard.filterReadableIds(qids);
        qids = qids.stream().filter(readableSet::contains).toList();
        if (qids.isEmpty()) throw new BizException("所选题目当前均不可读，无法生成研习视图");

        ViewDef vd = new ViewDef();
        vd.setName(title.length() > 120 ? title.substring(0, 120) : title);
        vd.setIcon("Star");
        if (body.get("subsystemId") != null && !String.valueOf(body.get("subsystemId")).isBlank()) {
            vd.setSubsystemId(toLong(body.get("subsystemId")));
        }
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("fromFavorites", true);
        vd.setConfigJson(cfg);
        ViewDef saved = viewService.saveView(vd);
        Map<String, Object> addRes = viewService.addItems(saved.getId(), qids, null);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", saved.getId());
        out.put("viewKey", saved.getViewKey());
        out.put("name", saved.getName());
        out.put("count", addRes.get("added"));
        return out;
    }
}
