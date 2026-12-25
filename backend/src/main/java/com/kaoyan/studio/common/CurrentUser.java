package com.kaoyan.studio.common;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import com.kaoyan.studio.security.StudioPrincipal;

public final class CurrentUser {
    private CurrentUser() {}

    public static StudioPrincipal principalOrNull() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof StudioPrincipal sp) return sp;
        return null;
    }

    public static String uidOrNull() {
        StudioPrincipal p = principalOrNull();
        return p == null ? null : p.getUid();
    }

    public static String uid() {
        String uid = uidOrNull();
        if (uid == null) throw new BizException(401, "请先登录");
        return uid;
    }

    public static String username() {
        StudioPrincipal p = principalOrNull();
        return p == null ? "anonymous" : p.getUsername();
    }
}
