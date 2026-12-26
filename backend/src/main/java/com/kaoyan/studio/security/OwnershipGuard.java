package com.kaoyan.studio.security;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 多用户资产归属守卫（Phase 1）：
 * - scope_type = SYSTEM：平台公共资源，所有登录用户可读，仅具备 content:write / system:admin 的账号可写；
 * - scope_type = USER：用户私有资源，仅归属人 uid 可读，归属人（需 library:own 或 content:write）可写。
 */
@Component
public class OwnershipGuard {
    public static final String SYSTEM = "SYSTEM";
    public static final String USER = "USER";

    private final JdbcTemplate jdbc;

    public OwnershipGuard(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean hasAuthority(String code) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> code.equals(a.getAuthority()));
    }

    public boolean isAdmin() {
        return hasAuthority("system:admin");
    }

    /** 是否可管理公共 SYSTEM 内容 */
    public boolean canManageSystem() {
        return hasAuthority("content:write") || isAdmin();
    }

    /** 是否具备管理本人私有容器的资格 */
    public boolean canUseLibrary() {
        return hasAuthority("library:own") || canManageSystem();
    }

    public String uidOrNull() {
        return CurrentUser.uidOrNull();
    }

    private String requireUid() {
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        return uid;
    }

    private static boolean isSystem(Map<String, Object> row) {
        return SYSTEM.equals(String.valueOf(row.get("scope_type")));
    }


    // ==================== 题库 ====================

    public List<Map<String, Object>> bankRows(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        String in = "(" + String.join(",", ids.stream().map(x -> "?").toList()) + ")";
        return jdbc.queryForList("SELECT id, name, kind, scope_type, uid, paper_id FROM studio_bank WHERE id IN " + in, ids.toArray());
    }

    public Map<String, Object> bankRow(long bankId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name, kind, scope_type, uid, paper_id FROM studio_bank WHERE id=?", bankId);
        if (rows.isEmpty()) throw new BizException(404, "题库不存在：" + bankId);
        return rows.get(0);
    }

    public void assertBankReadable(long bankId) {
        Map<String, Object> r = bankRow(bankId);
        if (isSystem(r)) return;
        String uid = requireUid();
        if (Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "无权访问其他用户的私有题库");
    }

    public void assertBankWritable(long bankId) {
        Map<String, Object> r = bankRow(bankId);
        assertBankRowWritable(r);
    }

    public void assertBankRowWritable(Map<String, Object> r) {
        if (isSystem(r)) {
            if (!canManageSystem()) throw new BizException(403, "公共题库仅平台管理员可修改");
            return;
        }
        String uid = requireUid();
        if (canUseLibrary() && Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "只能修改本人的私有题库");
    }

    // ==================== 分组 ====================

    public Map<String, Object> groupRow(long groupId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name, scope_type, uid FROM studio_bank_group WHERE id=?", groupId);
        if (rows.isEmpty()) throw new BizException(404, "题库分组不存在：" + groupId);
        return rows.get(0);
    }

    public void assertGroupReadable(Long groupId) {
        if (groupId == null) return;
        Map<String, Object> r = groupRow(groupId);
        if (isSystem(r)) return;
        String uid = requireUid();
        if (Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "无权访问其他用户的私有分组");
    }

    public void assertGroupWritable(long groupId) {
        Map<String, Object> r = groupRow(groupId);
        if (isSystem(r)) {
            if (!canManageSystem()) throw new BizException(403, "公共分组仅平台管理员可修改");
            return;
        }
        String uid = requireUid();
        if (canUseLibrary() && Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "只能修改本人的私有分组");
    }

    // ==================== 试卷 ====================

    public Map<String, Object> paperRow(long paperId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, title, scope_type, uid FROM studio_paper WHERE id=?", paperId);
        if (rows.isEmpty()) throw new BizException(404, "试卷不存在：" + paperId);
        return rows.get(0);
    }

    public void assertPaperReadable(long paperId) {
        Map<String, Object> r = paperRow(paperId);
        if (isSystem(r)) return;
        String uid = requireUid();
        if (Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "无权访问其他用户的私有试卷");
    }

    public void assertPaperWritable(long paperId) {
        Map<String, Object> r = paperRow(paperId);
        if (isSystem(r)) {
            if (!canManageSystem()) throw new BizException(403, "公共试卷仅平台管理员可修改");
            return;
        }
        String uid = requireUid();
        if (canUseLibrary() && Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "只能修改本人的私有试卷");
    }

    // ==================== 题目（私有题归属隔离） ====================

    /** 题目可读：内容管理员可读全部；否则为本人私有题，或位于当前用户可读的题库（本人 USER 库 / 公共 SYSTEM 库）中。 */
    public void assertQuestionReadable(long questionId) {
        if (canManageContent()) return;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, uid FROM studio_question WHERE id=?", questionId);
        if (rows.isEmpty()) throw new BizException(404, "题目不存在：" + questionId);
        String uid = requireUid();
        if (Objects.equals(String.valueOf(rows.get(0).get("uid")), uid)) return;
        Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id " +
                        "WHERE bi.question_id=? AND (b.scope_type='SYSTEM' OR (b.scope_type='USER' AND b.uid=?))",
                Integer.class, questionId, uid);
        if (cnt != null && cnt > 0) return;
        throw new BizException(403, "无权访问该私有题目");
    }

    public void assertQuestionsReadable(java.util.Collection<Long> questionIds) {
        if (questionIds == null || questionIds.isEmpty() || canManageContent()) return;
        for (Long qid : new java.util.LinkedHashSet<>(questionIds)) {
            if (qid != null) assertQuestionReadable(qid);
        }
    }

    /** 批量过滤不可读题目 id（内容管理员原样返回） */
    public java.util.Set<Long> filterReadableIds(java.util.List<Long> ids) {
        if (ids == null || ids.isEmpty()) return java.util.Set.of();
        if (canManageContent()) return new java.util.LinkedHashSet<>(ids);
        String uid = requireUid();
        String in = "(" + String.join(",", ids.stream().map(x -> "?").toList()) + ")";
        List<Object> args = new java.util.ArrayList<>(ids);
        args.add(uid);
        args.add(uid);
        return new java.util.HashSet<>(jdbc.queryForList(
                "SELECT id FROM studio_question WHERE id IN " + in + " AND (uid=? OR id IN (" +
                        "SELECT bi.question_id FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id " +
                        "WHERE b.scope_type='SYSTEM' OR (b.scope_type='USER' AND b.uid=?)))",
                args.toArray()).stream().map(r -> ((Number) r.get("id")).longValue()).toList());
    }

    /** 题目可写：SYSTEM 题仅内容管理员；USER 私有题仅归属本人（需 library:own 或 content:write）。 */
    public void assertQuestionWritable(long questionId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, scope_type, uid FROM studio_question WHERE id=?", questionId);
        if (rows.isEmpty()) throw new BizException(404, "题目不存在：" + questionId);
        Map<String, Object> r = rows.get(0);
        if (isSystem(r)) {
            if (!canManageSystem()) throw new BizException(403, "公共题目仅内容管理员可修改");
            return;
        }
        String uid = requireUid();
        if (canUseLibrary() && Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "只能修改本人的私有题目");
    }

    /** 内容管理员可管理全局公共题（content:write 或 system:admin） */
    public boolean canManageContent() {
        return canManageSystem();
    }

    // ==================== 视图 ====================

    public Map<String, Object> viewRow(long viewId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name, view_key, scope_type, uid FROM studio_view_def WHERE id=?", viewId);
        if (rows.isEmpty()) throw new BizException(404, "视图不存在：" + viewId);
        return rows.get(0);
    }

    public void assertViewReadable(long viewId) {
        Map<String, Object> r = viewRow(viewId);
        if (isSystem(r)) return;
        String uid = requireUid();
        if (Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "无权访问其他用户的私有视图");
    }

    public void assertViewWritable(long viewId) {
        Map<String, Object> r = viewRow(viewId);
        if (isSystem(r)) {
            if (!canManageSystem()) throw new BizException(403, "公共视图仅平台管理员可修改");
            return;
        }
        String uid = requireUid();
        if (canUseLibrary() && Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "只能修改本人的私有视图");
    }

}
