package com.kaoyan.studio.modules.ai.v2;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 模型网关的 Provider 级保护（方案 5.3）：按 {@code provider + model} 维度提供
 * ① 独立并发舱（每键独立信号量，单提供商故障/变慢不能耗尽全站线程）；
 * ② 熔断器（连续失败达到阈值后开启，开启期间快速失败；冷却后仅放行一个半开探针，
 *    探针成功即闭合、失败立即重新开启）。
 *
 * <p>只有可能属于提供商故障的类别（限流 429、5xx、超时/断连 OUTCOME_UNKNOWN）才计入熔断失败；
 * 4xx 参数错误、用户取消等属于供应商“有响应”的中性结果，只释放并发舱并让探针闭合。</p>
 */
final class ProviderCallGuard {

    static final String CIRCUIT_OPEN = "CIRCUIT_OPEN";
    static final String BULKHEAD_FULL = "BULKHEAD_FULL";

    /** 被并发舱或熔断器快速拒绝；网关捕获后记台账并转为用户可读错误，不触达上游。 */
    static final class Rejected extends RuntimeException {
        final String category;
        Rejected(String category) {
            super(category);
            this.category = category;
        }
    }

    static final class Lease {
        final KeyState state;
        final boolean probe;
        Lease(KeyState state, boolean probe) {
            this.state = state;
            this.probe = probe;
        }
    }

    private static final class KeyState {
        final Semaphore permits;
        final Object mutex = new Object();
        int consecutiveFailures;
        long openUntilNanos;
        int halfOpenInFlight;
        KeyState(int permits) {
            this.permits = new Semaphore(permits, true);
        }
    }

    private final int maxConcurrency;
    private final long acquireTimeoutMs;
    private final int failureThreshold;
    private final long openNanos;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, KeyState> states = new ConcurrentHashMap<>();

    ProviderCallGuard(int maxConcurrency, long acquireTimeoutMs, int failureThreshold, long openMs) {
        this(maxConcurrency, acquireTimeoutMs, failureThreshold, openMs, System::nanoTime);
    }

    ProviderCallGuard(int maxConcurrency, long acquireTimeoutMs, int failureThreshold, long openMs, LongSupplier nanoClock) {
        this.maxConcurrency = Math.max(1, maxConcurrency);
        this.acquireTimeoutMs = Math.max(0, acquireTimeoutMs);
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, openMs));
        this.nanoClock = nanoClock == null ? System::nanoTime : nanoClock;
    }

    /** 获取一次调用的并发许可；熔断开启或并发舱等待超时抛 {@link Rejected}。 */
    Lease acquire(String key) {
        KeyState st = states.computeIfAbsent(key, k -> new KeyState(maxConcurrency));
        boolean probe = false;
        synchronized (st.mutex) {
            long now = nanoClock.getAsLong();
            if (st.openUntilNanos > 0) {
                if (now < st.openUntilNanos) throw new Rejected(CIRCUIT_OPEN);
                if (st.halfOpenInFlight >= 1) throw new Rejected(CIRCUIT_OPEN);
                st.halfOpenInFlight++;
                probe = true;
            }
        }
        boolean acquired;
        try {
            acquired = st.permits.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            if (probe) {
                synchronized (st.mutex) {
                    st.halfOpenInFlight = Math.max(0, st.halfOpenInFlight - 1);
                    // 探针没抢到并发舱不算探测失败：保留半开可探测态（下一次重新竞争探针）
                    if (st.openUntilNanos > 0) st.openUntilNanos = nanoClock.getAsLong();
                }
            }
            throw new Rejected(BULKHEAD_FULL);
        }
        return new Lease(st, probe);
    }

    /** 调用成功（或 4xx/取消等中性结果）：释放许可，清零失败计数并闭合熔断。 */
    void onHealthy(Lease lease) {
        KeyState st = lease.state;
        try {
            synchronized (st.mutex) {
                if (lease.probe) st.halfOpenInFlight = Math.max(0, st.halfOpenInFlight - 1);
                st.consecutiveFailures = 0;
                st.openUntilNanos = 0;
            }
        } finally {
            st.permits.release();
        }
    }

    /** 可归因于提供商故障的失败：释放许可并累计失败；达到阈值或半开探针失败即开启熔断。 */
    void onFailure(Lease lease) {
        KeyState st = lease.state;
        try {
            synchronized (st.mutex) {
                long now = nanoClock.getAsLong();
                if (lease.probe) {
                    st.halfOpenInFlight = Math.max(0, st.halfOpenInFlight - 1);
                    st.openUntilNanos = now + openNanos;
                    st.consecutiveFailures = failureThreshold;
                    return;
                }
                st.consecutiveFailures++;
                if (st.consecutiveFailures >= failureThreshold) {
                    st.openUntilNanos = now + openNanos;
                }
            }
        } finally {
            st.permits.release();
        }
    }

    /** 仅供契约测试观察当前键状态。 */
    int consecutiveFailures(String key) {
        KeyState st = states.get(key);
        if (st == null) return 0;
        synchronized (st.mutex) {
            return st.consecutiveFailures;
        }
    }

    boolean isOpen(String key) {
        KeyState st = states.get(key);
        if (st == null) return false;
        synchronized (st.mutex) {
            return st.openUntilNanos > 0 && nanoClock.getAsLong() < st.openUntilNanos;
        }
    }
}
