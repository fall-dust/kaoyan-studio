package com.kaoyan.studio.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 校验可读题目条件完全参数化：uid 绝不进入 SQL 文本、占位符与参数一一对应、表别名白名单、权限口径不变。 */
class OwnershipGuardSqlConditionTest {
    private final OwnershipGuard guard = new OwnershipGuard(mock(JdbcTemplate.class));

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private void loginAs(String uid, List<String> perms) {
        StudioPrincipal p = new StudioPrincipal(uid, "u_" + uid, "测试用户", "pwd", true, perms);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    @Test
    void normalUserConditionBindsUidAsParametersNeverInline() {
        // 故意构造带单引号和注入片段的 uid，验证它只会进入绑定参数列表
        String maliciousUid = "u1' OR '1'='1";
        loginAs(maliciousUid, List.of("library:own"));

        OwnershipGuard.SqlCondition cond = guard.readableQuestionsCondition("q");

        assertFalse(cond.sql().contains(maliciousUid), "uid 不允许拼入 SQL 字符串");
        assertFalse(cond.sql().contains("OR '1'='1'"), "注入载荷不得出现在 SQL 文本中");
        assertEquals(4, cond.sql().chars().filter(c -> c == '?').count(), "必须有 4 个 ? 占位符");
        assertEquals(List.of(maliciousUid, maliciousUid, maliciousUid, maliciousUid), cond.args());

        // 权限铁律不变：本人题可读；SYSTEM 题需满足可读库 / 错题池在池 / 可读视图之一；他人 USER 题不因挂载扩散
        assertTrue(cond.sql().startsWith("(q.uid=? OR (q.scope_type='SYSTEM' AND ("));
        assertTrue(cond.sql().contains("studio_wrong_pool_item pi WHERE pi.uid=? AND pi.status='IN'"));
        assertFalse(cond.sql().contains("OR q.scope_type='SYSTEM')"), "不能裸认 scope_type='SYSTEM' 全表开放");
    }

    @Test
    void contentAdminAndAnonymousHaveNoPlaceholderBranches() {
        loginAs("admin01", List.of("content:write"));
        OwnershipGuard.SqlCondition adminCond = guard.readableQuestionsCondition("q");
        assertEquals("1=1", adminCond.sql());
        assertTrue(adminCond.args().isEmpty());

        SecurityContextHolder.clearContext();
        OwnershipGuard.SqlCondition anonCond = guard.readableQuestionsCondition("q");
        assertEquals("1=0", anonCond.sql());
        assertTrue(anonCond.args().isEmpty());
    }

    @Test
    void aliasIsStrictlyWhitelistedAgainstIdentifierInjection() {
        loginAs("u_normal", List.of("library:own"));
        assertTrue(guard.readableQuestionsCondition("studio_question").sql().contains("studio_question.uid=?"));
        assertTrue(guard.readableQuestionsCondition("_t1").sql().contains("_t1.uid=?"));

        assertThrows(IllegalArgumentException.class, () -> guard.readableQuestionsCondition("q OR 1=1"));
        assertThrows(IllegalArgumentException.class, () -> guard.readableQuestionsCondition("q;DROP TABLE studio_question"));
        assertThrows(IllegalArgumentException.class, () -> guard.readableQuestionsCondition("s.q"));
        assertThrows(IllegalArgumentException.class, () -> guard.readableQuestionsCondition(""));
        assertThrows(IllegalArgumentException.class, () -> guard.readableQuestionsCondition(null));
    }

    @Test
    void subjectCodesConditionRejectsInjectionAndUnsafeAlias() {
        assertEquals("", com.kaoyan.studio.modules.bank.SubjectCodes.sqlCondition("302' OR '1'='1", "q"));
        assertEquals(" AND q.subject_code = '302'", com.kaoyan.studio.modules.bank.SubjectCodes.sqlCondition("math", "q"));
        assertEquals(" AND subject_code = '302'", com.kaoyan.studio.modules.bank.SubjectCodes.sqlCondition("math", ""));
        assertThrows(IllegalArgumentException.class,
                () -> com.kaoyan.studio.modules.bank.SubjectCodes.sqlCondition("302", "q; DROP TABLE studio_question"));
        assertThrows(IllegalArgumentException.class,
                () -> com.kaoyan.studio.modules.bank.SubjectCodes.sqlCondition("302", "q OR 1=1"));
    }

    @Test
    void toMpApplyProducesValidMybatisPlusApplySegment() {
        loginAs("user2_uid", List.of("library:own"));
        OwnershipGuard.SqlCondition cond = guard.readableQuestionsCondition("studio_question");
        OwnershipGuard.MpApply mp = cond.toMpApply();

        assertEquals(0, mp.sql().chars().filter(c -> c == '?').count(), "MP 片段不能残留 ? 占位符");
        for (int i = 0; i < 4; i++) assertTrue(mp.sql().contains("{" + i + "}"), "缺少索引占位符 {" + i + "}");
        assertEquals(4, mp.args().length);

        // 直接走线上报错的 AbstractWrapper.getSqlSegment() 路径，验证 MP 不再抛 sql not contains: "{0}"
        com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<com.kaoyan.studio.modules.bank.entity.Question> qw =
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<>();
        qw.apply("studio_question.id IN (SELECT id FROM studio_question WHERE " + mp.sql() + ")", mp.args());
        String segment = qw.getSqlSegment();
        assertTrue(segment.contains("studio_question.id IN"), "生成的 SQL 片段应包含权限子查询");
        assertEquals(4, qw.getParamNameValuePairs().size(), "4 个 uid 参数应全部进入 MP 参数绑定表");
    }

    @Test
    void matchesNothingShortCircuitsAlwaysFalseCondition() {
        // 未登录/会话失效：可读条件退化为恒假 1=0，片段里没有任何 {0} 索引占位符
        OwnershipGuard.SqlCondition nothing = new OwnershipGuard.SqlCondition("1=0", List.of());
        assertTrue(nothing.matchesNothing());
        assertFalse(nothing.toMpApply().sql().contains("{"));

        // 根因锁定：这种无占位符片段直接进 Wrapper.apply 会被 MP 校验拒绝（线上 GET /api/questions 变 500 的来源）
        assertThrows(com.baomidou.mybatisplus.core.exceptions.MybatisPlusException.class, () -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<com.kaoyan.studio.modules.bank.entity.Question> qw =
                    new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<>();
            qw.apply("studio_question.id IN (SELECT id FROM studio_question WHERE " + nothing.sql() + ")");
            qw.getSqlSegment();
        });

        // 管理员的 1=1 与带参数的真实条件都不能被误判成恒假
        assertFalse(new OwnershipGuard.SqlCondition("1=1", List.of()).matchesNothing());
        loginAs("user2_uid", List.of("library:own"));
        assertFalse(guard.readableQuestionsCondition("studio_question").matchesNothing());
    }

    @Test
    void sqlConditionCopiesArgsImmutably() {
        List<Object> mutable = new java.util.ArrayList<>(List.of("a"));
        OwnershipGuard.SqlCondition c = new OwnershipGuard.SqlCondition("x=?", mutable);
        mutable.add("b");
        assertEquals(List.of("a"), c.args());
        assertThrows(UnsupportedOperationException.class, () -> c.args().add("c"));
    }
}
