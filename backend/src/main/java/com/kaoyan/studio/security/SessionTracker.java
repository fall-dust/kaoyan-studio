package com.kaoyan.studio.security;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 实时跟踪容器内所有活动 HttpSession。
 * 自定义 REST 登录直接从 Session 恢复 SecurityContext，不会触发 SessionRegistry 的 registerNewSession，
 * 因此踢下线必须基于实际活动的 HttpSession 进行 invalidate，确保立即生效。
 */
@Component
public class SessionTracker implements HttpSessionListener {
    private final Set<HttpSession> activeSessions = Collections.newSetFromMap(new ConcurrentHashMap<>());

    @Override
    public void sessionCreated(HttpSessionEvent se) {
        activeSessions.add(se.getSession());
    }

    @Override
    public void sessionDestroyed(HttpSessionEvent se) {
        activeSessions.remove(se.getSession());
    }

    public Set<HttpSession> getActiveSessions() {
        return activeSessions;
    }
}
