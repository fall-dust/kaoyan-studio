package com.kaoyan.studio.modules.auth;

import com.kaoyan.studio.common.BizException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RegistrationRateLimiterTest {
    @Test
    void limitsPerClientAndWindowWithoutCrossBucketBlocking() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        RegistrationRateLimiter limiter = new RegistrationRateLimiter(clock::get);
        String ip = "127.0.0.1";

        for (int i = 0; i < 8; i++) limiter.checkRegister(ip);
        BizException limited = assertThrows(BizException.class, () -> limiter.checkRegister(ip));
        assertEquals(429, limited.getCode());
        // 其他客户端与可用性查询不受注册配额影响
        limiter.checkRegister("10.0.0.2");
        for (int i = 0; i < 40; i++) limiter.checkAvailability(ip);
        assertEquals(429, assertThrows(BizException.class, () -> limiter.checkAvailability(ip)).getCode());

        clock.addAndGet(10 * 60_000L + 1);
        assertDoesNotThrow(() -> limiter.checkRegister(ip));
    }
}
