package com.kaoyan.studio.modules.auth;

import com.kaoyan.studio.common.BizException;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** 单实例内存滑动窗口限流：防止公开注册与可用性查询被批量滥用。 */
@Component
public class RegistrationRateLimiter {
    private static final long MINUTE_MS = 60_000L;
    private static final int AVAILABILITY_LIMIT = 40;
    private static final int REGISTER_LIMIT = 8;
    private static final long REGISTER_WINDOW_MS = 10 * MINUTE_MS;
    private static final int MAX_TRACKED_KEYS = 20_000;

    private final Map<String, Deque<Long>> buckets = new ConcurrentHashMap<>();
    private final LongSupplier nowMs;

    public RegistrationRateLimiter() {
        this(System::currentTimeMillis);
    }

    RegistrationRateLimiter(LongSupplier nowMs) {
        this.nowMs = nowMs;
    }

    public void checkAvailability(String clientIp) {
        acquire("avail:" + safeIp(clientIp), AVAILABILITY_LIMIT, MINUTE_MS, "查询太频繁，请稍后再试");
    }

    public void checkRegister(String clientIp) {
        acquire("register:" + safeIp(clientIp), REGISTER_LIMIT, REGISTER_WINDOW_MS, "注册尝试次数较多，请 10 分钟后再试");
    }

    private void acquire(String key, int limit, long windowMs, String message) {
        long now = nowMs.getAsLong();
        if (buckets.size() > MAX_TRACKED_KEYS) cleanupExpired(now);
        Deque<Long> queue = buckets.computeIfAbsent(key, k -> new ArrayDeque<>());
        long retryAfterSec;
        synchronized (queue) {
            while (!queue.isEmpty() && now - queue.peekFirst() >= windowMs) queue.pollFirst();
            if (queue.size() >= limit) {
                retryAfterSec = Math.max(1, (windowMs - (now - queue.peekFirst()) + 999) / 1000);
            } else {
                queue.addLast(now);
                return;
            }
        }
        long seconds = retryAfterSec;
        throw new BizException(429, message + "（约 " + Math.max(1, (seconds + 59) / 60) + " 分钟后可重试）");
    }

    private void cleanupExpired(long now) {
        buckets.entrySet().removeIf(entry -> {
            Deque<Long> q = entry.getValue();
            synchronized (q) {
                while (!q.isEmpty() && now - q.peekFirst() >= REGISTER_WINDOW_MS) q.pollFirst();
                return q.isEmpty();
            }
        });
    }

    private String safeIp(String ip) {
        return ip == null || ip.isBlank() ? "unknown" : ip;
    }
}
