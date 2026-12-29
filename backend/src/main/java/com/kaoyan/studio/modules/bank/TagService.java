package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.bank.entity.Tag;
import com.kaoyan.studio.modules.bank.entity.TagCategory;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * 我的标签（uid 个人命名空间），与「我的科目」同范式：
 * - 标签分类与标签都按 uid 隔离，所有登录用户都可自由管理自己的标签，互不影响。
 * - 同一用户下分类名唯一、同一分类下标签名唯一；标签颜色始终取所属分类色（同类标签同色）。
 * - 题目标签关系 studio_question_tag 按 (uid, question_id, tag_id) 隔离：给可读题打自己的标签只写自己的映射。
 * - 共享引入时按 (类别名, 标签名) 匹配本地标签，缺类别/缺标签自动在我的标签里新建，不带作者本地 id。
 */
@Service
public class TagService {
    private static final String DEFAULT_COLOR = "#224D48";
    private final JdbcTemplate jdbc;
    private final OwnershipGuard guard;
    private final AuditService auditService;

    public TagService(JdbcTemplate jdbc, OwnershipGuard guard, AuditService auditService) {
        this.jdbc = jdbc;
        this.guard = guard;
        this.auditService = auditService;
    }

    public Map<String, Object> catalog() {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> categories = jdbc.queryForList(
                "SELECT id, name, color, sort_order AS sortOrder FROM studio_tag_category WHERE uid=? ORDER BY sort_order, id", uid);
        List<Map<String, Object>> tags = jdbc.queryForList(
                "SELECT t.id, t.name, t.category_id AS categoryId, c.name AS categoryName, c.color AS color, t.sort_order AS sortOrder, " +
                        "(SELECT COUNT(*) FROM studio_question_tag qt WHERE qt.tag_id=t.id AND qt.uid=t.uid) AS questionCount " +
                        "FROM studio_tag t JOIN studio_tag_category c ON c.id=t.category_id " +
                        "WHERE t.uid=? ORDER BY c.sort_order, c.id, t.sort_order, t.id", uid);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("categories", categories);
        out.put("tags", tags);
        return out;
    }

    @Transactional
    public Map<String, Object> saveCategory(TagCategory body) {
        String uid = CurrentUser.uid();
        String name = validName(body.getName(), "标签分类名称");
        String color = validColor(body.getColor());
        int sortOrder = body.getSortOrder() == null ? 100 : body.getSortOrder();
        Long id = body.getId();
        if (id == null) {
            checkDupCategory(uid, name, null);
            jdbc.update("INSERT INTO studio_tag_category(uid, name, color, sort_order) VALUES(?,?,?,?)", uid, name, color, sortOrder);
            id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            auditService.record("my-tag-category.create", "tag_category", String.valueOf(id), Map.of("name", name));
        } else {
            assertOwnCategory(id, uid);
            checkDupCategory(uid, name, id);
            jdbc.update("UPDATE studio_tag_category SET name=?, color=?, sort_order=? WHERE id=? AND uid=?", name, color, sortOrder, id, uid);
            auditService.record("my-tag-category.update", "tag_category", String.valueOf(id), Map.of("name", name));
        }
        return categoryView(id);
    }

    private void checkDupCategory(String uid, String name, Long excludeId) {
        Integer n = excludeId == null
                ? jdbc.queryForObject("SELECT COUNT(*) FROM studio_tag_category WHERE uid=? AND name=?", Integer.class, uid, name)
                : jdbc.queryForObject("SELECT COUNT(*) FROM studio_tag_category WHERE uid=? AND name=? AND id<>?", Integer.class, uid, name, excludeId);
        if (n != null && n > 0) throw new BizException(409, "你的标签分类里已存在「" + name + "」");
    }

    private void assertOwnCategory(long id, String uid) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tag_category WHERE id=? AND uid=?", Integer.class, id, uid);
        if (n == null || n == 0) throw new BizException(403, "该标签分类不存在或不属于你，不能修改");
    }

    @Transactional
    public Map<String, Object> saveTag(Tag body) {
        String uid = CurrentUser.uid();
        String name = validName(body.getName(), "标签名称");
        long categoryId = resolveOwnCategoryId(uid, body.getCategoryId());
        int sortOrder = body.getSortOrder() == null ? 100 : body.getSortOrder();
        Long id = body.getId();
        if (id == null) {
            checkDupTag(categoryId, name, null);
            try {
                jdbc.update("INSERT INTO studio_tag(uid, category_id, name, sort_order) VALUES(?,?,?,?)", uid, categoryId, name, sortOrder);
            } catch (DuplicateKeyException e) {
                throw new BizException(409, "该标签分类下已存在「" + name + "」");
            }
            id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            auditService.record("my-tag.create", "tag", String.valueOf(id), Map.of("name", name, "categoryId", categoryId));
        } else {
            assertOwnTag(id, uid);
            checkDupTag(categoryId, name, id);
            try {
                jdbc.update("UPDATE studio_tag SET name=?, category_id=?, sort_order=? WHERE id=? AND uid=?", name, categoryId, sortOrder, id, uid);
            } catch (DuplicateKeyException e) {
                throw new BizException(409, "该标签分类下已存在「" + name + "」");
            }
            auditService.record("my-tag.update", "tag", String.valueOf(id), Map.of("name", name, "categoryId", categoryId));
        }
        return tagView(id);
    }

    private void checkDupTag(long categoryId, String name, Long excludeId) {
        Integer n = excludeId == null
                ? jdbc.queryForObject("SELECT COUNT(*) FROM studio_tag WHERE category_id=? AND name=?", Integer.class, categoryId, name)
                : jdbc.queryForObject("SELECT COUNT(*) FROM studio_tag WHERE category_id=? AND name=? AND id<>?", Integer.class, categoryId, name, excludeId);
        if (n != null && n > 0) throw new BizException(409, "该标签分类下已存在「" + name + "」");
    }

    private void assertOwnTag(long id, String uid) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tag WHERE id=? AND uid=?", Integer.class, id, uid);
        if (n == null || n == 0) throw new BizException(403, "该标签不存在或不属于你，不能修改");
    }

    private long resolveOwnCategoryId(String uid, Long categoryId) {
        if (categoryId != null) {
            assertOwnCategory(categoryId, uid);
            return categoryId;
        }
        List<Long> first = jdbc.queryForList("SELECT id FROM studio_tag_category WHERE uid=? ORDER BY sort_order, id LIMIT 1", Long.class, uid);
        if (!first.isEmpty()) return first.get(0);
        // 首次建标签且还没有分类时，自动建一个「默认标签」分类
        jdbc.update("INSERT INTO studio_tag_category(uid, name, color, sort_order) VALUES(?,?,?,?)", uid, "默认标签", DEFAULT_COLOR, 100);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    /** 给题目挂当前用户自己的标签：只允许写本人命名空间下的标签，题目只需本人可读。 */
    @Transactional
    public void replaceForQuestion(long questionId, List<Long> tagIds) {
        String uid = CurrentUser.uid();
        guard.assertQuestionReadable(questionId);
        LinkedHashSet<Long> next = new LinkedHashSet<>();
        if (tagIds != null) for (Long t : tagIds) if (t != null) next.add(t);
        if (next.size() > 200) throw new BizException(400, "单题标签数量不能超过 200 个");
        if (!next.isEmpty()) {
            String in = "(" + String.join(",", Collections.nCopies(next.size(), "?")) + ")";
            List<Object> args = new ArrayList<>();
            args.add(uid);
            args.addAll(next);
            Integer ownCount = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tag WHERE uid=? AND id IN " + in, Integer.class, args.toArray());
            if (ownCount == null || ownCount != next.size()) {
                throw new BizException(403, "包含不属于你的标签，已拒绝保存（请到「标签管理」新建你自己的标签）");
            }
        }
        Set<Long> cur = new HashSet<>(jdbc.queryForList("SELECT tag_id FROM studio_question_tag WHERE uid=? AND question_id=?", Long.class, uid, questionId));
        for (Long tid : cur) {
            if (!next.contains(tid)) jdbc.update("DELETE FROM studio_question_tag WHERE uid=? AND question_id=? AND tag_id=?", uid, questionId, tid);
        }
        for (Long tid : next) {
            if (!cur.contains(tid)) jdbc.update("INSERT IGNORE INTO studio_question_tag(uid, question_id, tag_id) VALUES(?,?,?)", uid, questionId, tid);
        }
    }

    /**
     * 共享引入同步标签：按 (类别名, 标签名) 在接收方本地标签库中匹配，缺类别或缺标签自动新建。
     * 返回本地 tag_id；标签名为空返回 null。
     */
    public MapOrCreateTagResult mapOrCreateMyTag(String uid, String rawTagName, String rawCategoryName, String rawCategoryColor) {
        String tagName = rawTagName == null ? "" : rawTagName.trim();
        if (tagName.isEmpty()) return new MapOrCreateTagResult(null, false, false);
        if (tagName.length() > 60) tagName = tagName.substring(0, 60);
        String catName = rawCategoryName == null ? "" : rawCategoryName.trim();
        if (catName.isEmpty()) catName = "默认标签";
        if (catName.length() > 60) catName = catName.substring(0, 60);
        String color = validColorOrDefault(rawCategoryColor, DEFAULT_COLOR);

        boolean categoryCreated = false;
        List<Long> cats = jdbc.queryForList("SELECT id FROM studio_tag_category WHERE uid=? AND name=? ORDER BY sort_order, id LIMIT 1", Long.class, uid, catName);
        long catId;
        if (!cats.isEmpty()) {
            catId = cats.get(0);
        } else {
            Integer maxOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),100) FROM studio_tag_category WHERE uid=?", Integer.class, uid);
            jdbc.update("INSERT INTO studio_tag_category(uid, name, color, sort_order) VALUES(?,?,?,?)", uid, catName, color, (maxOrder == null ? 100 : maxOrder) + 10);
            catId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            categoryCreated = true;
        }
        List<Long> tags = jdbc.queryForList("SELECT id FROM studio_tag WHERE uid=? AND category_id=? AND name=? LIMIT 1", Long.class, uid, catId, tagName);
        if (!tags.isEmpty()) return new MapOrCreateTagResult(tags.get(0), false, categoryCreated);
        Integer maxTagOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),100) FROM studio_tag WHERE category_id=?", Integer.class, catId);
        boolean inserted = false;
        try {
            jdbc.update("INSERT INTO studio_tag(uid, category_id, name, sort_order) VALUES(?,?,?,?)", uid, catId, tagName, (maxTagOrder == null ? 100 : maxTagOrder) + 10);
            inserted = true;
        } catch (DuplicateKeyException ignore) {
            // 并发同名由唯一键兜底
        }
        List<Long> saved = jdbc.queryForList("SELECT id FROM studio_tag WHERE uid=? AND category_id=? AND name=? LIMIT 1", Long.class, uid, catId, tagName);
        Long tid = saved.isEmpty() ? null : saved.get(0);
        return new MapOrCreateTagResult(tid, inserted && tid != null, categoryCreated);
    }

    public record MapOrCreateTagResult(Long tagId, boolean tagCreated, boolean categoryCreated) {}

    /** 读取某用户在指定题目上的标签（用于题目富化与作者发布快照）。 */
    public List<Map<String, Object>> tagsOfQuestion(String uid, long questionId) {
        if (uid == null) return List.of();
        return jdbc.queryForList(
                "SELECT t.id, t.name, t.category_id AS categoryId, c.name AS categoryName, c.color AS color " +
                        "FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id AND t.uid=qt.uid " +
                        "JOIN studio_tag_category c ON c.id=t.category_id " +
                        "WHERE qt.uid=? AND qt.question_id=? ORDER BY c.sort_order, t.id", uid, questionId);
    }

    /** 用于共享包展示的轻量标签快照：[{name, categoryName, categoryColor}] */
    public List<Map<String, Object>> tagSnapshotOfQuestion(String uid, long questionId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : tagsOfQuestion(uid, questionId)) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("name", t.get("name"));
            s.put("categoryName", t.get("categoryName"));
            s.put("categoryColor", t.get("color"));
            out.add(s);
        }
        return out;
    }

    /** 挂接个人标签到题目（按 uid 隔离，已挂则忽略）；返回本次是否新增挂接关系。 */
    public boolean attachTagLink(String uid, long questionId, long tagId) {
        return jdbc.update("INSERT IGNORE INTO studio_question_tag(uid, question_id, tag_id) VALUES(?,?,?)", uid, questionId, tagId) > 0;
    }

    private Map<String, Object> categoryView(long id) {
        return jdbc.queryForMap("SELECT id, name, color, sort_order AS sortOrder FROM studio_tag_category WHERE id=?", id);
    }

    private Map<String, Object> tagView(long id) {
        return jdbc.queryForMap(
                "SELECT t.id, t.name, t.category_id AS categoryId, c.name AS categoryName, c.color AS color, t.sort_order AS sortOrder " +
                        "FROM studio_tag t JOIN studio_tag_category c ON c.id=t.category_id WHERE t.id=?", id);
    }

    private static String validName(Object o, String label) {
        String s = o == null ? "" : String.valueOf(o).trim();
        if (s.isEmpty() || s.length() > 60) throw new BizException(400, label + "须为 1–60 个字符");
        return s;
    }

    private static String validColor(Object o) {
        return validColorOrDefault(o == null ? null : String.valueOf(o), DEFAULT_COLOR);
    }

    private static String validColorOrDefault(String s, String fallback) {
        if (s != null && s.matches("^#[0-9a-fA-F]{6}$")) return s;
        return fallback;
    }
}
