package com.kaoyan.studio.security;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 平台权限码单一事实来源（与 studio_sys_permission 字典及 V63 迁移保持一致）。
 * 字典有而代码不用 = 死码；代码用而字典没有 = 幽灵码，由 PermissionCatalogContractTest 拦截。
 */
public final class PermissionCatalog {
    private PermissionCatalog() {}

    public static final String SYSTEM_ADMIN = "system:admin";
    public static final String ROLE_MANAGE = "role:manage";
    public static final String USER_MANAGE = "user:manage";
    public static final String AI_USE = "ai:use";
    public static final String AUDIT_READ = "audit:read";
    public static final String OPS_SYSTEM = "ops:system";
    public static final String REPORT_ANY = "report:any";

    /** 全部有效权限码（11 个，不可变集合） */
    public static final Set<String> ALL_CODES = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(
            "ai:use", "audit:read", "content:read", "content:write",
            "library:own", "ops:system", "report:any", "role:manage",
            "study:self", "system:admin", "user:manage"
    )));

    /** 仅 system:admin 可授予或修改的治理权限码，防止权限管理员自我提权 */
    public static final Set<String> SUPER_ADMIN_ONLY_CODES = Set.of(SYSTEM_ADMIN, ROLE_MANAGE, USER_MANAGE);

    public static boolean isKnown(String code) {
        return code != null && ALL_CODES.contains(code);
    }
}
