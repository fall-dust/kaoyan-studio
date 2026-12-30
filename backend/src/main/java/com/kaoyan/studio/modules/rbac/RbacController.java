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

    public RbacController(RbacService rbacService, SysPermissionMapper permMapper, AuditService auditService,
                          UserAdminQueryService userAdminQueryService) {
        this.rbacService = rbacService;
        this.permMapper = permMapper;
        this.auditService = auditService;
        this.userAdminQueryService = userAdminQueryService;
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
        auditService.record("user.reset_password", "user", id, null);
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

    @GetMapping("/api/rbac/permissions")
    @PreAuthorize("hasAuthority('role:manage') or hasAuthority('user:manage') or hasAuthority('system:admin')")
    public ApiResult<List<SysPermission>> permissions() {
        return ApiResult.ok(permMapper.selectList(null));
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
}
