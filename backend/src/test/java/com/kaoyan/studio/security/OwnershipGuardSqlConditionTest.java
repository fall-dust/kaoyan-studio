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
    void sqlConditionCopiesArgsImmutably() {
        List<Object> mutable = new java.util.ArrayList<>(List.of("a"));
        OwnershipGuard.SqlCondition c = new OwnershipGuard.SqlCondition("x=?", mutable);
        mutable.add("b");
        assertEquals(List.of("a"), c.args());
        assertThrows(UnsupportedOperationException.class, () -> c.args().add("c"));
    }
}
