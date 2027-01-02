package com.kaoyan.studio.modules.auth;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.rbac.RbacService;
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
    public record RegisterRequest(String username, String displayName, String password, String confirmPassword) {}

    private final AuthenticationManager authenticationManager;
    private final PasswordEncoder passwordEncoder;
    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final SysPermissionMapper permMapper;
    private final AuditService auditService;
    private final JdbcTemplate jdbc;
    private final RbacService rbacService;
    private final RegistrationRateLimiter registrationRateLimiter;
    private final com.kaoyan.studio.modules.account.AccountCancelService accountCancelService;
    private final SecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    @Value("${kaoyan.auth.max-failed:8}")
    private int maxFailed;
    @Value("${kaoyan.auth.lock-minutes:15}")
    private int lockMinutes;
    @Value("${kaoyan.auth.registration-enabled:true}")
    private boolean registrationEnabled;

    public AuthController(AuthenticationManager authenticationManager, PasswordEncoder passwordEncoder,
                          SysUserMapper userMapper, SysRoleMapper roleMapper, SysPermissionMapper permMapper,
                          AuditService auditService, JdbcTemplate jdbc,
                          RbacService rbacService, RegistrationRateLimiter registrationRateLimiter,
                          com.kaoyan.studio.modules.account.AccountCancelService accountCancelService) {
        this.authenticationManager = authenticationManager;
        this.passwordEncoder = passwordEncoder;
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.permMapper = permMapper;
        this.auditService = auditService;
        this.jdbc = jdbc;
        this.rbacService = rbacService;
        this.registrationRateLimiter = registrationRateLimiter;
        this.accountCancelService = accountCancelService;
    }

    @Value("${kaoyan.node.id:}")
    private String configuredNodeId;

    @GetMapping({"/api/health", "/api/ping"})
    public ApiResult<Map<String, Object>> health() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM studio_sys_user", Integer.class);
        return ApiResult.ok(Map.of("status", "UP", "app", "kaoyan-studio",
                "nodeId", com.kaoyan.studio.common.NodeIdentity.resolve(configuredNodeId),
                "users", count == null ? 0 : count));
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
        // 注销冷静期已过：先彻底清理数据，再拒绝登录（定时任务之外的第二道保险）
        if (existing != null && existing.getCancelEffectiveAt() != null
                && !existing.getCancelEffectiveAt().isAfter(LocalDateTime.now())) {
            accountCancelService.purgeIfDue(existing.getId());
            throw new BizException(401, "该账号的注销申请已生效，全部数据已清除，无法再登录");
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
            userMapper.clearLockById(existing.getId());
            existing.setFailedCount(0);
            existing.setLockedUntil(null);
            existing.setLastLoginAt(LocalDateTime.now());
            userMapper.updateById(existing);
        }

        establishSession(auth, request, response);
        auditService.record("auth.login", "user", body.username(), Map.of("result", "success"));

        StudioPrincipal p = (StudioPrincipal) auth.getPrincipal();
        return ApiResult.ok(buildMePayload(p));
    }

    @GetMapping("/api/auth/username-availability")
    public ApiResult<Map<String, Object>> usernameAvailability(@RequestParam(defaultValue = "") String username,
                                                               HttpServletRequest request) {
        registrationRateLimiter.checkAvailability(request.getRemoteAddr());
        String normalized = username == null ? "" : username.trim();
        Map<String, Object> out = new HashMap<>();
        out.put("username", normalized);
        try {
            RegistrationPolicy.validateUsername(normalized);
        } catch (BizException e) {
            out.put("available", false);
            out.put("message", e.getMessage());
            return ApiResult.ok(out);
        }
        boolean exists = rbacService.usernameExists(normalized);
        out.put("available", !exists);
        out.put("message", exists ? "该用户名已被使用" : "用户名可用");
        return ApiResult.ok(out);
    }

    @PostMapping("/api/auth/register")
    public ApiResult<Map<String, Object>> register(@RequestBody RegisterRequest body,
                                                   HttpServletRequest request, HttpServletResponse response) {
        if (!registrationEnabled) throw new BizException(403, "当前暂未开放自助注册，请联系管理员创建账号");
        RegistrationPolicy.ValidatedRegistration valid = RegistrationPolicy.validate(
                body == null ? null : body.username(),
                body == null ? null : body.displayName(),
                body == null ? null : body.password(),
                body == null ? null : body.confirmPassword());
        registrationRateLimiter.checkRegister(request.getRemoteAddr());

        SysUser created = rbacService.registerSelf(valid.username(), valid.password(), valid.displayName());
        Authentication auth = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(valid.username(), valid.password()));
        created.setFailedCount(0);
        created.setLockedUntil(null);
        created.setLastLoginAt(LocalDateTime.now());
        userMapper.updateById(created);

        establishSession(auth, request, response);
        auditService.record("auth.register", "user", created.getId(), Map.of("username", created.getUsername(), "result", "success"));

        StudioPrincipal p = (StudioPrincipal) auth.getPrincipal();
        return ApiResult.ok(buildMePayload(p));
    }

    private void establishSession(Authentication auth, HttpServletRequest request, HttpServletResponse response) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        jakarta.servlet.http.HttpSession session = request.getSession(true);
        request.changeSessionId();
        securityContextRepository.saveContext(context, request, response);
        // 切片 18：登录时把库里的 session_epoch 绑定进会话，之后每个请求由 SessionEpochFilter 跨实例校验
        Object p = auth.getPrincipal();
        if (p instanceof StudioPrincipal sp) {
            try {
                Integer epoch = jdbc.query("SELECT session_epoch FROM studio_sys_user WHERE id=?",
                        rs -> rs.next() ? rs.getInt(1) : null, sp.getUid());
                if (epoch != null) {
                    session.setAttribute(com.kaoyan.studio.security.SessionEpochFilter.SESSION_EPOCH_ATTR, epoch);
                }
            } catch (Exception ignored) {
                // 纪元绑定失败不阻断登录；该会话按「无绑定值」在首次受保护请求时补绑
            }
        }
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
        RegistrationPolicy.validatePassword(body.newPassword());
        u.setPasswordHash(passwordEncoder.encode(body.newPassword()));
        u.setMustChange(false);
        userMapper.updateById(u);
        auditService.record("auth.password.change", "user", u.getId(), null);
        // 改密成功后注销该用户全部在线会话，下次使用新密码登录
        rbacService.kickUser(u.getId());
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
        // 注销冷静期提示：非空表示已申请注销且尚未到期，前端据此展示截止时间与撤销入口
        out.put("cancelRequestedAt", u != null ? u.getCancelRequestedAt() : null);
        out.put("cancelEffectiveAt", u != null ? u.getCancelEffectiveAt() : null);
        return out;
    }

    }
