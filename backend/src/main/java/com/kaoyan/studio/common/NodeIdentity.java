package com.kaoyan.studio.common;

import java.util.UUID;

/**
 * 节点标识与租约令牌工具（方案 §13.2，切片 5）。
 *
 * <p>响应头 / 健康检查使用可读节点名（KAOYAN_NODE_ID，默认主机名）；
 * 数据库租约 owner 使用每次获取都不同的唯一令牌（节点前缀 + 随机 hex），
 * 保证同一节点重启或并发场景下，旧持有者永远无法清除或续期新持有者的租约。</p>
 */
public final class NodeIdentity {

    private static final String DEFAULT_HOST = resolveHost();

    private NodeIdentity() {}

    public static String resolve(String configured) {
        return configured != null && !configured.isBlank() ? configured.trim() : DEFAULT_HOST;
    }

    /** 生成不超过 60 字符的租约 owner 令牌（租约列 varchar(64) 留足余量）。 */
    public static String newOwnerToken(String nodeId) {
        String base = nodeId == null || nodeId.isBlank() ? DEFAULT_HOST : nodeId.trim();
        if (base.length() > 24) base = base.substring(0, 24);
        String rand = UUID.randomUUID().toString().replace("-", "");
        return base + "-" + rand; // 最多 24 + 1 + 32 = 57 字符
    }

    private static String resolveHost() {
        try {
            String h = java.net.InetAddress.getLocalHost().getHostName();
            return h == null || h.isBlank() ? "local-node" : h;
        } catch (Exception e) {
            return "local-node";
        }
    }
}
