package com.kaoyan.studio.security;

import com.kaoyan.studio.common.NodeIdentity;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 在每个响应上写入 {@code X-Studio-Node}（当前处理实例标识），便于多节点负载均衡下
 * 核对请求实际落点、排查会话/租约路由问题。匿名健康探针同样携带该头。
 */
@Component
public class NodeIdentityHeaderFilter extends OncePerRequestFilter {

    @Value("${kaoyan.node.id:}")
    private String configuredNodeId;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        response.setHeader("X-Studio-Node", NodeIdentity.resolve(configuredNodeId));
        filterChain.doFilter(request, response);
    }
}
