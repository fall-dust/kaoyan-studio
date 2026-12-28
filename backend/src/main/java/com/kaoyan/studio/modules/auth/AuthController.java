package com.kaoyan.studio.modules.auth;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysPermissionMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysRoleMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysUserMapper;
import com.kaoyan.studio.security.StudioPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
public class AuthController {

    public record LoginRequest(@NotBlank(message = "不能为空") String username,
                               @NotBlank(message = "不能为空") String password) {}
    public record PasswordRequest(@NotBlank String oldPassword, @NotBlank String newPassword) {}

    private final AuthenticationManager authenticationManager;
    private final PasswordEncoder passwordEncoder;
    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final SysPermissionMapper permMapper;
    private final AuditService auditService;
    private final JdbcTemplate jdbc;
    private final SecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    @Value("${kaoyan.auth.max-failed:8}")
    private int maxFailed;
    @Value("${kaoyan.auth.lock-minutes:15}")
    private int lockMinutes;

    public AuthController(AuthenticationManager authenticationManager, PasswordEncoder passwordEncoder,
                          SysUserMapper userMapper, SysRoleMapper roleMapper, SysPermissionMapper permMapper,
                          AuditService auditService, JdbcTemplate jdbc) {
        this.authenticationManager = authenticationManager;
        this.passwordEncoder = passwordEncoder;
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.permMapper = permMapper;
        this.auditService = auditService;
        this.jdbc = jdbc;
    }

    @GetMapping({"/api/health", "/api/ping"})
    public ApiResult<Map<String, Object>> health() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM studio_sys_user", Integer.class);
        return ApiResult.ok(Map.of("status", "UP", "app", "kaoyan-studio", "users", count == null ? 0 : count));
    }

    @GetMapping("/api/auth/csrf")
    public ApiResult<Map<String, String>> csrf(HttpServletRequest request, CsrfToken token) {
        CsrfToken t = token != null ? token : (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        return ApiResult.ok(Map.of(
                "token", t == null ? "" : t.getToken(),
                "headerName", t == null ? "X-XSRF-TOKEN" : t.getHeaderName(),
                "parameterName", t == null ? "_csrf" : t.getParameterName()
        ));
    }

    @PostMapping("/api/auth/login")
    public ApiResult<Map<String, Object>> login(@Valid @RequestBody LoginRequest body,
                                                HttpServletRequest request, HttpServletResponse response) {
        SysUser existing = userMapper.selectOne(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, body.username()));
        if (existing != null && existing.getLockedUntil() != null && existing.getLockedUntil().isAfter(LocalDateTime.now())) {
            throw new BizException(401, "账号处于锁定中，请稍后再试或联系管理员解锁");
        }
        Authentication auth;
        try {
            auth = authenticationManager.authenticate(new UsernamePasswordAuthenticationToken(body.username(), body.password()));
        } catch (LockedException e) {
            throw new BizException(401, "账号已锁定，请稍后再试");
        } catch (BadCredentialsException e) {
            if (existing != null) {
                int fails = (existing.getFailedCount() == null ? 0 : existing.getFailedCount()) + 1;
                existing.setFailedCount(fails);
                if (fails >= maxFailed) {
                    existing.setLockedUntil(LocalDateTime.now().plusMinutes(lockMinutes));
                    existing.setFailedCount(0);
                }
                userMapper.updateById(existing);
            }
            throw new BizException(401, "用户名或密码不正确");
        }

        if (existing != null) {
            existing.setFailedCount(0);
            existing.setLockedUntil(null);
            existing.setLastLoginAt(LocalDateTime.now());
            userMapper.updateById(existing);
        }

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        request.getSession(true);
        request.changeSessionId();
        securityContextRepository.saveContext(context, request, response);
        auditService.record("auth.login", "user", body.username(), Map.of("result", "success"));

        StudioPrincipal p = (StudioPrincipal) auth.getPrincipal();
        return ApiResult.ok(buildMePayload(p));
    }

    @PostMapping("/api/auth/logout")
    public ApiResult<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        new SecurityContextLogoutHandler().logout(request, response, SecurityContextHolder.getContext().getAuthentication());
        return ApiResult.ok();
    }

    @GetMapping("/api/auth/me")
    public ApiResult<Object> me() {
        StudioPrincipal p = CurrentUser.principalOrNull();
        if (p == null) return ApiResult.ok(null);
        return ApiResult.ok(buildMePayload(p));
    }

    @PostMapping("/api/auth/password")
    public ApiResult<Void> changePassword(@Valid @RequestBody PasswordRequest body) {
        SysUser u = userMapper.selectById(CurrentUser.uid());
        if (u == null || !passwordEncoder.matches(body.oldPassword(), u.getPasswordHash())) {
            throw new BizException(400, "原密码不正确");
        }
        u.setPasswordHash(passwordEncoder.encode(body.newPassword()));
        u.setMustChange(false);
        userMapper.updateById(u);
        auditService.record("auth.password.change", "user", u.getId(), null);
        return ApiResult.ok();
    }

    private Map<String, Object> buildMePayload(StudioPrincipal p) {
        Map<String, Object> out = new HashMap<>();
        out.put("uid", p.getUid());
        out.put("username", p.getUsername());
        SysUser u = userMapper.selectById(p.getUid());
        String dn = u != null && u.getDisplayName() != null && !u.getDisplayName().isBlank() ? u.getDisplayName() : p.getDisplayName();
        out.put("displayName", dn);
        out.put("avatarUrl", u != null ? u.getAvatarUrl() : null);
        out.put("permissions", p.getAuthorities().stream().map(a -> a.getAuthority()).toList());
        out.put("roles", roleMapper.findRoleCodesByUserId(p.getUid()));
        out.put("mustChange", u != null && Boolean.TRUE.equals(u.getMustChange()));
        out.put("display", dn == null || dn.isBlank() ? p.getUsername() : dn);
        return out;
    }

    private String displayNameOf(StudioPrincipal p) {
        return p.getDisplayName() == null || p.getDisplayName().isBlank() ? p.getUsername() : p.getDisplayName();
    }
}
