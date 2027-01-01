package com.kaoyan.studio.modules.ai.v2;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 方案 5.3 Provider 级保护：provider+model 独立并发舱、连续失败熔断、半开单探针与中性结果不熔断。 */
class ProviderCallGuardTest {

    @Test
    void bulkheadRejectsWhenConcurrencyExhaustedAndRecoversAfterRelease() {
        ProviderCallGuard g = new ProviderCallGuard(1, 60, 5, 1000);
        ProviderCallGuard.Lease lease = g.acquire("1:m1");
        ProviderCallGuard.Rejected rej = assertThrows(ProviderCallGuard.Rejected.class, () -> g.acquire("1:m1"));
        assertEquals(ProviderCallGuard.BULKHEAD_FULL, rej.category);
        // 同一提供商的其他模型有独立并发舱，不被 m1 占满影响
        ProviderCallGuard.Lease otherModel = g.acquire("1:m2");
        g.onHealthy(otherModel);
        g.onHealthy(lease);
        g.onHealthy(g.acquire("1:m1"));
    }

    @Test
    void circuitOpensAfterConsecutiveFailuresAndHalfOpenAllowsSingleProbe() {
        AtomicLong now = new AtomicLong(0);
        ProviderCallGuard g = new ProviderCallGuard(4, 50, 3, 10_000, now::get);
        for (int i = 0; i < 3; i++) {
            g.onFailure(g.acquire("1:m1"));
        }
        assertTrue(g.isOpen("1:m1"));
        assertEquals(ProviderCallGuard.CIRCUIT_OPEN,
                assertThrows(ProviderCallGuard.Rejected.class, () -> g.acquire("1:m1")).category);
        // 冷却结束进入半开：仅放行一个探针，其余并发请求仍被快速拒绝
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(10_001));
        ProviderCallGuard.Lease probe = g.acquire("1:m1");
        assertEquals(ProviderCallGuard.CIRCUIT_OPEN,
                assertThrows(ProviderCallGuard.Rejected.class, () -> g.acquire("1:m1")).category);
        g.onHealthy(probe);
        assertFalse(g.isOpen("1:m1"));
        g.onHealthy(g.acquire("1:m1"));
        assertEquals(0, g.consecutiveFailures("1:m1"));
    }

    @Test
    void halfOpenProbeFailureReopensCircuitImmediately() {
        AtomicLong now = new AtomicLong(0);
        ProviderCallGuard g = new ProviderCallGuard(4, 50, 2, 5_000, now::get);
        g.onFailure(g.acquire("1:m1"));
        g.onFailure(g.acquire("1:m1"));
        assertTrue(g.isOpen("1:m1"));
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(5_001));
        ProviderCallGuard.Lease probe = g.acquire("1:m1");
        g.onFailure(probe);
        assertTrue(g.isOpen("1:m1"));
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(1_000));
        assertEquals(ProviderCallGuard.CIRCUIT_OPEN,
                assertThrows(ProviderCallGuard.Rejected.class, () -> g.acquire("1:m1")).category);
    }

    @Test
    void neutralResultBreaksConsecutiveFailuresAndDoesNotOpenCircuit() {
        ProviderCallGuard g = new ProviderCallGuard(4, 50, 2, 5_000);
        g.onFailure(g.acquire("1:m1"));
        g.onHealthy(g.acquire("1:m1")); // 4xx / 用户取消：供应商有响应，属中性结果
        assertEquals(0, g.consecutiveFailures("1:m1"));
        g.onFailure(g.acquire("1:m1"));
        assertFalse(g.isOpen("1:m1"), "连续计数被中性结果打断，未达阈值不得熔断");
    }
}
