package com.kaoyan.studio.security;

import com.kaoyan.studio.common.GlobalExceptionHandler;
import com.kaoyan.studio.modules.auth.AuthController;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.rbac.RbacService;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysPermissionMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysRoleMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysUserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MustChangePasswordAndChangePasswordTest {
    @RestController
    static class DummyBizController {
        @GetMapping("/api/study/demo")
        public String demo() { return "ok"; }
    }

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    private MockMvc buildBizMvc(StudioPrincipal principal) {
        SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        return MockMvcBuilders.standaloneSetup(new DummyBizController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(new MustChangePasswordInterceptor())
                .build();
    }

    @Test
    void mustChangePrincipalBlockedFromBusinessApisButAllowedForAuthEndpoints() throws Exception {
        StudioPrincipal p = new StudioPrincipal("u1", "resetuser", "u1", "h", true, true, List.of("study:self"));
        MockMvc mvc = buildBizMvc(p);
        mvc.perform(get("/api/study/demo")).andExpect(status().isForbidden());
        // 无状态拦截器放行 auth 路径：构造直接 preHandle 断言为 true
        MustChangePasswordInterceptor interceptor = new MustChangePasswordInterceptor();
        for (String path : new String[]{"/api/auth/me", "/api/auth/password", "/api/auth/logout", "/api/auth/csrf"}) {
            var req = new org.springframework.mock.web.MockHttpServletRequest("POST", path);
            assertTrue(interceptor.preHandle(req, new org.springframework.mock.web.MockHttpServletResponse(), new Object()));
        }
    }

    @Test
    void normalPrincipalPassesBusinessApi() throws Exception {
        StudioPrincipal p = new StudioPrincipal("u2", "normaluser", "u2", "h", true, false, List.of("study:self"));
        buildBizMvc(p).perform(get("/api/study/demo")).andExpect(status().isOk());
    }

    @Test
    void changePasswordValidatesStrengthResetsMustChangeAndKicksSessions() throws Exception {
        SysUserMapper um = mock(SysUserMapper.class);
        SysRoleMapper rm = mock(SysRoleMapper.class);
        PasswordEncoder enc = new BCryptPasswordEncoder();
        SysUser u = new SysUser();
        u.setId("u3"); u.setUsername("u3name"); u.setStatus("ACTIVE");
        u.setPasswordHash(enc.encode("TempPass123"));
        u.setMustChange(true);
        when(um.selectById("u3")).thenReturn(u);
        RbacService rbac = mock(RbacService.class);
        AuditService audit = mock(AuditService.class);

        AuthController c = new AuthController(mock(org.springframework.security.authentication.AuthenticationManager.class), enc, um,
                rm, mock(SysPermissionMapper.class), audit, null, rbac,
                new com.kaoyan.studio.modules.auth.RegistrationRateLimiter(),
                mock(com.kaoyan.studio.modules.account.AccountCancelService.class));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(c)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        StudioPrincipal principal = new StudioPrincipal("u3", "u3name", "u3name", u.getPasswordHash(), true, true, List.of());
        SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));

        mvc.perform(post("/api/auth/password").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"TempPass123\",\"newPassword\":\"12345678\"}"))
                .andExpect(status().isBadRequest());
        verify(um, never()).updateById(any(SysUser.class));

        mvc.perform(post("/api/auth/password").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"TempPass123\",\"newPassword\":\"NewStudy2027\"}"))
                .andExpect(status().isOk());
        verify(um).updateById(argThat((SysUser saved) -> !Boolean.TRUE.equals(saved.getMustChange()) && enc.matches("NewStudy2027", saved.getPasswordHash())));
        verify(rbac).kickUser("u3");
    }
}
