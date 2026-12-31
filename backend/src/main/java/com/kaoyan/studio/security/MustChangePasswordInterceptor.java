package com.kaoyan.studio.security;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Set;

/**
 * 被标记 mustChange 的账号在改密前禁止访问业务接口，避免临时密码长期有效。
 * 作为 Spring MVC HandlerInterceptor 运行，确保在 Spring Security 上下文加载之后执行。
 */
@Component
public class MustChangePasswordInterceptor implements HandlerInterceptor {
    private static final Set<String> ALLOWED_PATHS = Set.of(
            "/api/auth/me", "/api/auth/password", "/api/auth/logout", "/api/auth/csrf",
            "/api/health", "/api/ping"
    );

    @Override
    public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull Object handler) {
        StudioPrincipal p = CurrentUser.principalOrNull();
        if (p == null || !p.isMustChange()) return true;
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) uri = uri.substring(ctx.length());
        if (ALLOWED_PATHS.contains(uri)) return true;
        throw new BizException(403, "请先修改临时或初始密码后再使用系统功能");
    }
}
