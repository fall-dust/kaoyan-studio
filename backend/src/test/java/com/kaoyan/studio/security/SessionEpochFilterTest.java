package com.kaoyan.studio.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.session.SessionRegistryImpl;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 切片 18：会话纪元过滤器（跨实例即时踢下线）单测。 */
class SessionEpochFilterTest {

    /** 只响应「查会话纪元」这一句 SQL 的假 JdbcTemplate。 */
    static class FakeJdbc extends JdbcTemplate {
        int epoch = 0;
        boolean down = false;

        @Override
        @SuppressWarnings("unchecked")
        public <T> T query(String sql, ResultSetExtractor<T> rse, Object... args) {
            if (down) throw new DataAccessResourceFailureException("db down");
            return (T) Integer.valueOf(epoch);
        }
    }

    private void loginInto(MockHttpSession session) {
        StudioPrincipal p = new StudioPrincipal("u1", "alice", "Alice", "", true, List.of("LEARNER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void matchingEpochPassesRequest() throws Exception {
        FakeJdbc jdbc = new FakeJdbc();
        jdbc.epoch = 2;
        MockHttpServletRequest req = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(SessionEpochFilter.SESSION_EPOCH_ATTR, 2);
        req.setSession(session);
        loginInto(session);
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        new SessionEpochFilter(jdbc).doFilter(req, res, (r, s) -> passed.set(true));
        assertTrue(passed.get());
        assertEquals(200, res.getStatus());
    }

    @Test
    void kickedEpochRejectsNextRequestImmediatelyEvenWithoutLocalInvalidation() throws Exception {
        FakeJdbc jdbc = new FakeJdbc();
        jdbc.epoch = 2;
        MockHttpServletRequest req = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(SessionEpochFilter.SESSION_EPOCH_ATTR, 2);
        req.setSession(session);
        loginInto(session);

        // 模拟另一个实例执行 kickUser：本实例没有任何内存通知，只是数据库 epoch +1
        jdbc.epoch = 3;

        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        new SessionEpochFilter(jdbc).doFilter(req, res, (r, s) -> passed.set(true));
        assertFalse(passed.get(), "epoch 不一致必须拦截，不得进入业务链");
        assertEquals(401, res.getStatus());
        assertTrue(res.getContentAsString().contains("会话已失效"));
        assertNull(SecurityContextHolder.getContext().getAuthentication(), "认证上下文必须清空");
        assertThrows(IllegalStateException.class, () -> session.getAttribute("any"), "旧会话必须被失效");
    }

    @Test
    void legacySessionWithoutBoundEpochIsUpgradedNotKilled() throws Exception {
        FakeJdbc jdbc = new FakeJdbc();
        jdbc.epoch = 5;
        MockHttpServletRequest req = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        req.setSession(session);
        loginInto(session);
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        new SessionEpochFilter(jdbc).doFilter(req, res, (r, s) -> passed.set(true));
        assertTrue(passed.get(), "升级前旧会话首次请求应补绑而不是掉线");
        assertEquals(5, session.getAttribute(SessionEpochFilter.SESSION_EPOCH_ATTR));
    }

    @Test
    void databaseFailureFailsOpenWithWarning() throws Exception {
        FakeJdbc jdbc = new FakeJdbc();
        jdbc.down = true;
        MockHttpServletRequest req = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(SessionEpochFilter.SESSION_EPOCH_ATTR, 1);
        req.setSession(session);
        loginInto(session);
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        new SessionEpochFilter(jdbc).doFilter(req, res, (r, s) -> passed.set(true));
        assertTrue(passed.get(), "数据库瞬时不可用时放行，不误杀全员");
    }

    @Test
    void unauthenticatedRequestIsUntouched() throws Exception {
        FakeJdbc jdbc = new FakeJdbc();
        jdbc.down = true; // 未认证请求根本不应查库，否则会走 warn
        MockHttpServletRequest req = new MockHttpServletRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        new SessionEpochFilter(jdbc).doFilter(req, res, (r, s) -> passed.set(true));
        assertTrue(passed.get());
    }

    @Test
    void kickUserIncrementsEpochInDatabase() {
        com.kaoyan.studio.modules.rbac.mapper.SysUserMapper userMapper =
                mock(com.kaoyan.studio.modules.rbac.mapper.SysUserMapper.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        var rbac = new com.kaoyan.studio.modules.rbac.RbacService(
                userMapper,
                mock(com.kaoyan.studio.modules.rbac.mapper.SysRoleMapper.class),
                mock(com.kaoyan.studio.modules.rbac.mapper.SysPermissionMapper.class),
                mock(PasswordEncoder.class),
                new SessionRegistryImpl(),
                mock(com.kaoyan.studio.security.SessionTracker.class),
                mock(com.kaoyan.studio.modules.bank.BankService.class, RETURNS_DEEP_STUBS),
                mock(com.kaoyan.studio.modules.bank.SubjectDictService.class));
        rbac.setJdbc(jdbc);
        rbac.kickUser("u1");
        verify(jdbc).update(contains("session_epoch = session_epoch + 1"), eq("u1"));
    }
}
