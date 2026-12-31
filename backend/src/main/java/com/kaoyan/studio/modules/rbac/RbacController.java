package com.kaoyan.studio.modules.rbac;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.rbac.entity.SysPermission;
import com.kaoyan.studio.modules.rbac.entity.SysRole;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysPermissionMapper;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class RbacController {
    private final RbacService rbacService;
    private final SysPermissionMapper permMapper;
    private final AuditService auditService;
    private final UserAdminQueryService userAdminQueryService;
    private final com.kaoyan.studio.modules.account.AccountCancelService accountCancelService;
    private final com.kaoyan.studio.modules.setting.SystemSettingService systemSettingService;

    public RbacController(RbacService rbacService, SysPermissionMapper permMapper, AuditService auditService,
                          UserAdminQueryService userAdminQueryService,
                          com.kaoyan.studio.modules.account.AccountCancelService accountCancelService,
                          com.kaoyan.studio.modules.setting.SystemSettingService systemSettingService) {
        this.rbacService = rbacService;
        this.permMapper = permMapper;
        this.auditService = auditService;
        this.userAdminQueryService = userAdminQueryService;
        this.accountCancelService = accountCancelService;
        this.systemSettingService = systemSettingService;
    }

    @GetMapping("/api/users")
    @PreAuthorize("hasAuthority('user:manage') or hasAuthority('role:manage') or hasAuthority('system:admin')")
    public ApiResult<List<Map<String, Object>>> users() {
        return ApiResult.ok(userAdminQueryService.listUsersWithOverview());
    }

    @PostMapping("/api/users")
    @PreAuthorize("hasAuthority('user:manage') or hasAuthority('system:admin')")
    public ApiResult<SysUser> createUser(@RequestBody Map<String, Object> body) {
        SysUser u = rbacService.createUser(body);
        auditService.record("user.create", "user", u.getId(), Map.of("username", u.getUsername()));
        return ApiResult.ok(u);
    }

    @PutMapping("/api/users/{id}")
    @PreAuthorize("hasAuthority('user:manage') or hasAuthority('role:manage') or hasAuthority('system:admin')")
    public ApiResult<SysUser> updateUser(@PathVariable String id, @RequestBody Map<String, Object> body) {
        SysUser u = rbacService.updateUser(id, body);
        auditService.record("user.update", "user", id, body.keySet());
        return ApiResult.ok(u);
    }

    @PostMapping("/api/users/{id}/reset-password")
    @PreAuthorize("hasAuthority('user:manage') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> resetPassword(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? Map.of() : body;
        Object raw = payload.containsKey("password") ? payload.get("password") : payload.get("newPassword");
        String password = raw == null ? "" : String.valueOf(raw);
        String temp = rbacService.resetPassword(id, password);
        auditService.record("user.reset-password", "user", id, null);
        return ApiResult.ok(temp == null ? Map.of() : Map.of("temporaryPassword", temp));
    }

    @PostMapping("/api/users/{id}/unlock")
    @PreAuthorize("hasAuthority('user:manage') or hasAuthority('system:admin')")
    public ApiResult<Void> unlock(@PathVariable String id) {
        rbacService.unlockUser(id);
        auditService.record("user.unlock", "user", id, null);
        return ApiResult.ok();
    }

    @PostMapping("/api/users/{id}/kick")
    @PreAuthorize("hasAuthority('user:manage') or hasAuthority('system:admin')")
    public ApiResult<Void> kick(@PathVariable String id) {
        rbacService.kickManagedUser(id);
        auditService.record("user.kick", "user", id, null);
        return ApiResult.ok();
    }

    @GetMapping("/api/rbac")
    @PreAuthorize("hasAuthority('role:manage') or hasAuthority('user:manage') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> rbac() {
        return ApiResult.ok(Map.of("roles", rbacService.listRoles(), "permissions", permMapper.selectList(null)));
    }

    /**
     * 登录即可读取的权限字典（短名 / 一句话说明 / Markdown 能力清单）。
     * 仅含权限码与说明，不含角色、用户或任何业务数据，供个人中心「我的权限」与矩阵说明复用。
     */
    @GetMapping("/api/permissions/catalog")
    @PreAuthorize("isAuthenticated()")
    public ApiResult<List<SysPermission>> permissionCatalog() {
        return ApiResult.ok(permMapper.selectList(new LambdaQueryWrapper<SysPermission>()
                .orderByAsc(SysPermission::getGrp)
                .orderByAsc(SysPermission::getCode)));
    }

    @PostMapping("/api/rbac/roles")
    @PreAuthorize("hasAuthority('role:manage') or hasAuthority('system:admin')")
    public ApiResult<SysRole> createRole(@RequestBody Map<String, Object> body) {
        SysRole r = rbacService.saveRole(null, body);
        auditService.record("role.create", "role", String.valueOf(r.getId()), body);
        return ApiResult.ok(r);
    }

    @PutMapping("/api/rbac/roles/{id}")
    @PreAuthorize("hasAuthority('role:manage') or hasAuthority('system:admin')")
    public ApiResult<SysRole> updateRole(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        SysRole r = rbacService.saveRole(id, body);
        auditService.record("role.update", "role", String.valueOf(id), body);
        return ApiResult.ok(r);
    }

    @DeleteMapping("/api/rbac/roles/{id}")
    @PreAuthorize("hasAuthority('role:manage') or hasAuthority('system:admin')")
    public ApiResult<Void> deleteRole(@PathVariable Long id) {
        rbacService.deleteRole(id);
        auditService.record("role.delete", "role", String.valueOf(id), null);
        return ApiResult.ok();
    }

    // ==================== 账号注销（管理员侧） ====================

    /** 冷静期天数配置：0 表示申请后立即注销。 */
    @GetMapping("/api/users/account-cancel-setting")
    @PreAuthorize("hasAuthority('user:manage') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> accountCancelSetting() {
        return ApiResult.ok(systemSettingService.accountCancelSetting());
    }

    @PutMapping("/api/users/account-cancel-setting")
    @PreAuthorize("hasAuthority('user:manage') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> updateAccountCancelSetting(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("coolingDays");
        Integer days = null;
        if (raw instanceof Number n) days = n.intValue();
        else if (raw != null && !String.valueOf(raw).isBlank()) {
            try {
                days = Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw new com.kaoyan.studio.common.BizException(400, "冷静期天数必须是整数");
            }
        }
        systemSettingService.updateCancelCoolingDays(days, com.kaoyan.studio.common.CurrentUser.uidOrNull());
        auditService.record("setting.account-cancel.update", "setting",
                com.kaoyan.studio.modules.setting.SystemSettingService.KEY_CANCEL_COOLING_DAYS,
                Map.of("coolingDays", String.valueOf(days)));
        return ApiResult.ok(systemSettingService.accountCancelSetting());
    }

    /**
     * 管理员立即注销：不等冷静期，直接彻底清理该账号的全部数据。
     * 所有者账号与当前登录账号自身受保护，不可通过该入口注销。
     */
    @PostMapping("/api/users/{id}/purge")
    @PreAuthorize("hasAuthority('user:manage') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> purgeUser(@PathVariable String id) {
        String me = com.kaoyan.studio.common.CurrentUser.uidOrNull();
        if (me != null && me.equals(id)) {
            throw new com.kaoyan.studio.common.BizException(400, "不能注销当前登录的账号，请改用个人中心的「申请注销」");
        }
        return ApiResult.ok(accountCancelService.purgeUser(id, "admin", "管理员立即注销"));
    }
}
