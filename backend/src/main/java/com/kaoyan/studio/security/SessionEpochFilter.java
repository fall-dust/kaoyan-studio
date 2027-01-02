package com.kaoyan.studio.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 会话纪元校验（切片 18，方案 13.2 第 6 条）：让「改密 / 踢下线 / 禁用账号」在**任意实例**上即时生效。
 *
 * <p>登录时 {@code AuthController} 把 {@code studio_sys_user.session_epoch} 写进 HttpSession；
 * 每个已认证请求都在共享 MySQL 里读一次当前 epoch（主键单行查询），与会话里绑定的值不一致时
 * 立即失效会话并返回 401。因此不依赖单机内存的 {@code SessionTracker} / {@code SessionRegistry}：
 * 节点 A 把某用户踢下线只需把数据库里的 epoch +1，节点 B 上的旧会话下一次请求即被拒。</p>
 *
 * <p>升级前已登录的旧会话没有绑定值：首次请求时按当前库值补绑（不强制全部掉线）。
 * 数据库瞬时不可用时放行并记 warn（可用性优先），不误杀全员会话。</p>
 */
public class SessionEpochFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(SessionEpochFilter.class);

    public static final String SESSION_EPOCH_ATTR = "KAOYAN_SESSION_EPOCH";

    private final JdbcTemplate jdbc;

    public SessionEpochFilter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof StudioPrincipal sp) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                Integer current = null;
                try {
                    current = jdbc.query("SELECT session_epoch FROM studio_sys_user WHERE id=?",
                            rs -> rs.next() ? rs.getInt(1) : null, sp.getUid());
                } catch (Exception e) {
                    log.warn("读取会话纪元失败（放行本次请求）：uid={} err={}", sp.getUid(), e.toString());
                }
                if (current != null) {
                    Object bound = session.getAttribute(SESSION_EPOCH_ATTR);
                    if (bound == null) {
                        session.setAttribute(SESSION_EPOCH_ATTR, current);
                    } else if (!(bound instanceof Number n) || n.intValue() != current) {
                        try {
                            session.invalidate();
                        } catch (IllegalStateException ignored) {
                            // 并发请求已失效，忽略
                        }
                        SecurityContextHolder.clearContext();
                        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                        response.setContentType("application/json;charset=UTF-8");
                        response.getWriter().write("{\"code\":401,\"message\":\"会话已失效，请重新登录\"}");
                        return;
                    }
                }
            }
        }
        chain.doFilter(request, response);
    }
}
