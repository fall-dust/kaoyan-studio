package com.kaoyan.studio.security;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.intellij.lang.annotations.Language;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import javax.annotation.Untainted;

import java.util.ArrayList;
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
        return jdbc.queryForList("SELECT id, name, kind, scope_type, uid FROM studio_bank WHERE id IN " + in, ids.toArray());
    }

    public Map<String, Object> bankRow(long bankId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name, kind, scope_type, uid FROM studio_bank WHERE id=?", bankId);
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
            if (!canManageSystem()) throw new BizException(403, "公共题库仅内容管理员可修改（需「公共内容维护」权限；系统管理员亦可）");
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
            if (!canManageSystem()) throw new BizException(403, "公共分组仅内容管理员可修改（需「公共内容维护」权限；系统管理员亦可）");
            return;
        }
        String uid = requireUid();
        if (canUseLibrary() && Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "只能修改本人的私有分组");
    }

    // ==================== 题目（私有题归属隔离） ====================

    /** 题目可读：内容管理员全量；本人题目始终可读；公共 SYSTEM 题需位于本人可访问的库/视图或错题池中；他人 USER 私有题不因挂载而扩散。 */
    public void assertQuestionReadable(long questionId) {
        if (canManageContent()) return;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, uid, scope_type FROM studio_question WHERE id=?", questionId);
        if (rows.isEmpty()) throw new BizException(404, "题目不存在：" + questionId);
        SqlCondition cond = readableQuestionsCondition("studio_question");
        List<Object> args = new ArrayList<>();
        args.add(questionId);
        args.addAll(cond.args());
        Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_question WHERE id=? AND " + cond.sql(),
                Integer.class, args.toArray());
        if (cnt != null && cnt > 0) return;
        throw new BizException(403, "无权访问该私有题目");
    }

    /** 参数化 SQL 条件片段：sql 中 ? 占位符与 args 严格按顺序一一对应；@Language("SQL") 供 IDE 识别语法，@Untainted 声明文本无外部污点字面量供污点分析放行。 */
    public record SqlCondition(String sql, List<Object> args) {
        public SqlCondition {
            args = List.copyOf(args);
        }

        @Override
        @Untainted
        @Language("SQL")
        public String sql() { return sql; }

        /** 转换为 MyBatis-Plus Wrapper.apply 片段：把 JDBC ? 按序替换为 {0}、{1}...，参数顺序保持不变。 */
        public MpApply toMpApply() {
            StringBuilder sb = new StringBuilder(sql.length() + 16);
            int idx = 0;
            for (int i = 0; i < sql.length(); i++) {
                char c = sql.charAt(i);
                if (c == '?') sb.append('{').append(idx++).append('}');
                else sb.append(c);
            }
            return new MpApply(sb.toString(), args.toArray());
        }

        /**
         * 是否为恒假条件（未登录、会话失效或无权时 {@code readableQuestionsCondition} 退化为 {@code 1=0}）。
         *
         * <p>恒假片段没有任何 {@code {0}} 索引占位符，直接交给 MyBatis-Plus {@code Wrapper.apply} 会在
         * {@code getSqlSegment()} 里抛 {@code sql not contains: "{0}"}，把「无权查看」变成 500。
         * 调用方应先判断本方法并直接返回空结果。</p>
         */
        public boolean matchesNothing() {
            return "1=0".equals(sql.trim());
        }
    }

    /** MyBatis-Plus Wrapper.apply 专用片段（{index} 占位符 + 参数数组）。 */
    public record MpApply(String sql, Object[] args) {}

    /**
     * 统一题目可读 SQL 条件（uid 全部走 ? 绑定参数，绝不拼入 SQL 文本；表别名仅允许字母数字下划线标识符）：
     * 内容管理员全量；普通用户为「本人题目 + 位于可读题库/视图或本人错题池中的 SYSTEM 公共题」，不裸认 q.scope_type='SYSTEM'。
     * 铁律：他人 USER 私有题绝不能因为被挂入 SYSTEM 库、他人 USER 库或公共视图而绕过发布白名单向陌生人开放。
     */
    @Untainted
    @Language("SQL")
    public SqlCondition readableQuestionsCondition(String alias) {
        if (alias == null || !alias.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("非法表别名：" + alias);
        }
        if (canManageContent()) return new SqlCondition("1=1", List.of());
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) return new SqlCondition("1=0", List.of());
        String sql = "(" + alias + ".uid=?"
                + " OR (" + alias + ".scope_type='SYSTEM' AND ("
                + alias + ".id IN (SELECT bi.question_id FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id "
                + "WHERE b.scope_type='SYSTEM' OR (b.scope_type='USER' AND b.uid=?))"
                + " OR " + alias + ".id IN (SELECT pi.question_id FROM studio_wrong_pool_item pi WHERE pi.uid=? AND pi.status='IN')"
                + " OR " + alias + ".id IN (SELECT vi.question_id FROM studio_view_item vi JOIN studio_view_def v ON v.id=vi.view_id "
                + "WHERE v.scope_type='SYSTEM' OR (v.scope_type='USER' AND v.uid=?))"
                + ")))";
        return new SqlCondition(sql, List.of(uid, uid, uid, uid));
    }

    /**
     * 题目加入题库的归属一致性兜底（对内容管理员同样生效，防管理操作误把私有题塞进公共容器）：
     * 1) 任何 USER 私有题不能挂入 SYSTEM 公共库（否则绕过发布投影与白名单）；
     * 2) 在跨用户共享未开放前，他人 USER 私有题不能挂入本人 USER 库。
     */
    public void assertQuestionsBankCompatible(long bankId, java.util.Collection<Long> questionIds) {
        if (questionIds == null || questionIds.isEmpty()) return;
        Map<String, Object> bank = bankRow(bankId);
        boolean sysBank = isSystem(bank);
        String bankUid = bank.get("uid") == null ? null : String.valueOf(bank.get("uid"));
        List<Long> ids = questionIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return;
        String in = "(" + String.join(",", ids.stream().map(x -> "?").toList()) + ")";
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, uid, scope_type FROM studio_question WHERE id IN " + in, ids.toArray());
        if (rows.size() < ids.size()) throw new BizException(404, "部分题目不存在或已被删除");
        for (Map<String, Object> q : rows) {
            if (!USER.equals(String.valueOf(q.get("scope_type")))) continue;
            String qUid = q.get("uid") == null ? null : String.valueOf(q.get("uid"));
            if (sysBank) {
                throw new BizException(403, "用户私有题不能挂入公共题库（会绕开发布白名单向公共库读者扩散），请先将题目转为平台公共题或等待正式发布共享功能");
            }
            if (bankUid == null || !bankUid.equals(qUid)) {
                throw new BizException(403, "不能直接挂载其他用户的私有题；请通过共享发布包引入为本人本地副本");
            }
        }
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
        String in = "(" + String.join(",", ids.stream().map(x -> "?").toList()) + ")";
        SqlCondition cond = readableQuestionsCondition("studio_question");
        List<Object> args = new ArrayList<>(ids);
        args.addAll(cond.args());
        return new java.util.HashSet<>(jdbc.queryForList(
                "SELECT id FROM studio_question WHERE id IN " + in + " AND " + cond.sql(),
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
            if (!canManageSystem()) throw new BizException(403, "公共视图仅内容管理员可修改（需「公共内容维护」权限；系统管理员亦可）");
            return;
        }
        String uid = requireUid();
        if (canUseLibrary() && Objects.equals(String.valueOf(r.get("uid")), uid)) return;
        throw new BizException(403, "只能修改本人的私有视图");
    }

}
