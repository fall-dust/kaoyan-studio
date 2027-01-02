package com.kaoyan.studio.modules.ai.v2;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 成本换算合同（方案 14.1）：有定价且有用量才算得岀钱，缺价格记 UNPRICED、缺用量记 NO_USAGE，
 * 一律不估数；价格配置改动在缓存 TTL 内不重复查库。
 */
class AiCostServiceTest {

    private static final String PRICED_JSON = "{\"default\":{\"promptPer1k\":0.002,\"completionPer1k\":0.008},"
            + "\"models\":{\"deepseek-chat\":{\"promptPer1k\":0.001,\"completionPer1k\":0.002}}}";

    private AiCostService serviceWith(String settingValue) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object.class)))
                .thenReturn(settingValue == null ? List.of() : List.of(Map.of("setting_value", settingValue)));
        return new AiCostService(jdbc);
    }

    @Test
    void pricesByDefaultRateAndConvertsYuanPerThousandToMicrounits() {
        AiCostService svc = serviceWith(PRICED_JSON);
        AiCostService.Cost cost = svc.cost("unknown-model", 1000, 500);
        assertEquals("PRICED", cost.status());
        // 1000 输入 × 0.002 元/千 + 500 输出 × 0.008 元/千 = 0.006 元 = 6000 微元
        assertEquals(6000L, cost.costMicros());
    }

    @Test
    void modelSpecificRateWinsOverDefault() {
        AiCostService svc = serviceWith(PRICED_JSON);
        AiCostService.Cost cost = svc.cost("DeepSeek-Chat", 1000, 1000);
        // 1000×0.001 + 1000×0.002 = 0.003 元 = 3000 微元（模型名大小写不敏感）
        assertEquals(3000L, cost.costMicros());
        assertEquals("PRICED", cost.status());
    }

    @Test
    void noUsageIsNoUsageAndNeverFabricatesZeroCost() {
        AiCostService svc = serviceWith(PRICED_JSON);
        assertEquals("NO_USAGE", svc.cost("unknown-model", null, null).status());
        assertNull(svc.cost("unknown-model", null, null).costMicros());
        // 提供商回报 0/0 与「没回报」同义：没有可计费用量
        assertEquals("NO_USAGE", svc.cost("unknown-model", 0, 0).status());
    }

    @Test
    void missingPricingIsUnpricedAndKeepsCostEmpty() {
        AiCostService svc = serviceWith(null);
        AiCostService.Cost cost = svc.cost("any", 100, 100);
        assertEquals("UNPRICED", cost.status());
        assertNull(cost.costMicros());
    }

    @Test
    void brokenPricingJsonDegradesToUnpricedInsteadOfFailingCall() {
        AiCostService svc = serviceWith("not-a-json");
        assertEquals("UNPRICED", svc.cost("any", 100, 100).status());
        // 负 token 视为 0，不产生负成本
        AiCostService svc2 = serviceWith(PRICED_JSON);
        assertEquals("NO_USAGE", svc2.cost("any", -5, -5).status());
    }

    @Test
    void pricingIsReadAtMostOncePerCacheWindow() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object.class)))
                .thenReturn(List.of(Map.of("setting_value", PRICED_JSON)));
        AiCostService svc = new AiCostService(jdbc);
        svc.cost("m", 10, 10);
        svc.cost("m", 10, 10);
        verify(jdbc, times(1)).queryForList(anyString(), any(Object.class));
    }
}
