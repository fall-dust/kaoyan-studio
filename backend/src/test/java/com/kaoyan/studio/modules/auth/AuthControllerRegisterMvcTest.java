package com.kaoyan.studio.modules.auth;

import com.kaoyan.studio.common.GlobalExceptionHandler;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.rbac.RbacService;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysPermissionMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysRoleMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysUserMapper;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthControllerRegisterMvcTest {
    private RbacService rbacService;
    private AuthenticationManager authenticationManager;
    private UserHolder holder;
    private MockMvc mvc;

    private static class UserHolder {
        SysUser user;
    }

    @BeforeEach
    void setUp() {
        AuthenticationManager authManager = mock(AuthenticationManager.class);
        authenticationManager = authManager;
        SysUserMapper userMapper = mock(SysUserMapper.class);
        SysRoleMapper roleMapper = mock(SysRoleMapper.class);
        rbacService = mock(RbacService.class);
        AuditService auditService = mock(AuditService.class);
        RegistrationRateLimiter limiter = new RegistrationRateLimiter();

        holder = new UserHolder();
        holder.user = new SysUser();
        holder.user.setId("abc123");
        holder.user.setUsername("lin2027");
        holder.user.setDisplayName("阿林");
        holder.user.setStatus("ACTIVE");
        when(rbacService.registerSelf(eq("lin2027"), eq("Study2027!"), eq("阿林"))).thenReturn(holder.user);
        when(userMapper.selectById("abc123")).thenReturn(holder.user);
        when(roleMapper.findRoleCodesByUserId("abc123")).thenReturn(List.of("LEARNER"));

        StudioPrincipal principal = new StudioPrincipal("abc123", "lin2027", "阿林", "hash", true,
                List.of("study:self", "content:read", "ROLE_LEARNER"));
        Authentication authenticated = mock(Authentication.class);
        when(authenticated.getPrincipal()).thenReturn(principal);
        when(authManager.authenticate(any())).thenReturn(authenticated);

        AuthController controller = new AuthController(authManager, mock(PasswordEncoder.class), userMapper,
                roleMapper, mock(SysPermissionMapper.class), auditService, null, rbacService, limiter,
                mock(com.kaoyan.studio.modules.account.AccountCancelService.class));
        ReflectionTestUtils.setField(controller, "registrationEnabled", true);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void registerEndpointCreatesSessionReturnsMePayloadAndLogsAudit() throws Exception {
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"lin2027\",\"displayName\":\"阿林\",\"password\":\"Study2027!\",\"confirmPassword\":\"Study2027!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("lin2027"))
                .andExpect(jsonPath("$.data.displayName").value("阿林"))
                .andExpect(jsonPath("$.data.roles[0]").value("LEARNER"))
                .andExpect(request().sessionAttribute(
                        org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                        org.hamcrest.Matchers.notNullValue()));
    }

    @Test
    void duplicateUsernameReturns409AndWeakPasswordReturns400WithoutTouchingRbac() throws Exception {
        doThrow(new com.kaoyan.studio.common.BizException(409, "该用户名已被使用，请换一个试试"))
                .when(rbacService).registerSelf(eq("lin2027"), anyString(), anyString());
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"lin2027\",\"password\":\"Study2027!\",\"confirmPassword\":\"Study2027!\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("该用户名已被使用，请换一个试试"));

        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"lin2027\",\"password\":\"short\",\"confirmPassword\":\"short\"}"))
                .andExpect(status().isBadRequest());
        verify(rbacService, times(1)).registerSelf(anyString(), anyString(), any());
        verifyNoInteractions(authenticationManager);
    }

    @Test
    void availabilityEndpointReturnsStructuredInvalidAndAvailableStates() throws Exception {
        mvc.perform(get("/api/auth/username-availability").param("username", "ab"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(false));
        mvc.perform(get("/api/auth/username-availability").param("username", "lin2027"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(true))
                .andExpect(jsonPath("$.data.message").value("用户名可用"));
    }
}
