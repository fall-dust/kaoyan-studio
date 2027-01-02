package com.kaoyan.studio.modules.ai.v2;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * trace 用量汇总（方案 14.1）：合计只累加真实存在的 token 与已计价成本，
 * 未计价 / 无用量调用单独计数，成本折算成元并标注统计边界。
 */
class AiTraceUsageTest {

    private Map<String, Object> call(Integer prompt, Integer completion, Integer total, Long micros, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("prompt_tokens", prompt);
        m.put("completion_tokens", completion);
        m.put("total_tokens", total);
        m.put("cost_micros", micros);
        m.put("cost_status", status);
        return m;
    }

    @Test
    void sumsTokensAndOnlyPricedCost() {
        List<Map<String, Object>> calls = new ArrayList<>();
        calls.add(call(1000, 500, 1500, 6000L, "PRICED"));
        calls.add(call(200, 100, 300, 1200L, "PRICED"));
        calls.add(call(50, 20, 70, null, "UNPRICED"));
        calls.add(call(null, null, null, null, "NO_USAGE"));

        Map<String, Object> usage = AiTraceService.usageOf(calls);
        assertEquals(1250L, usage.get("promptTokens"));
        assertEquals(620L, usage.get("completionTokens"));
        assertEquals(1870L, usage.get("totalTokens"));
        assertEquals(7200L, usage.get("costMicros"));
        assertEquals("0.0072", usage.get("costYuan"));
        assertEquals(2, usage.get("pricedCalls"));
        assertEquals(1, usage.get("unpricedCalls"));
        assertEquals(1, usage.get("noUsageCalls"));
        assertNotNull(usage.get("boundaryNote"));
    }

    @Test
    void emptyOrNullCallListYieldsZeroUsageWithoutError() {
        for (List<Map<String, Object>> input : new List[]{List.of(), null}) {
            Map<String, Object> usage = AiTraceService.usageOf(input);
            assertEquals(0L, usage.get("promptTokens"));
            assertEquals(0L, usage.get("costMicros"));
            assertEquals(0.0, Double.parseDouble(String.valueOf(usage.get("costYuan"))), 1e-9);
            assertEquals(0, usage.get("pricedCalls"));
        }
    }
}
