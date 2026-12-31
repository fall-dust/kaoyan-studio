package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** SECRET 不进入审计参数、异常正文与 trace。 */
class AuditRedactorTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void sensitiveKeysAreMaskedRecursively() throws Exception {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("apiKey", "sk-abcdefghijklmnopqrst");
        args.put("q", "普通查询");
        args.put("nested", Map.of("password", "123456", "count", 3));
        args.put("list", List.of(Map.of("token", "tk-987654321"), "ok"));

        Map<String, Object> redacted = AuditRedactor.redact(args);
        String json = om.writeValueAsString(redacted);

        assertEquals(AuditRedactor.MASK, redacted.get("apiKey"));
        assertEquals("普通查询", redacted.get("q"));
        assertFalse(json.contains("sk-abcdefghijklmnopqrst"));
        assertFalse(json.contains("123456"));
        assertFalse(json.contains("tk-987654321"));
        assertTrue(json.contains("普通查询"), "非敏感业务参数必须保留");
    }

    @Test
    void secretLikeTextIsStrippedFromErrorsAndTraces() {
        String raw = "调用失败 api_key=sk-live-ABCDEFGHIJKLMNOP，Authorization: Bearer abcdefgh12345678";
        String out = AuditRedactor.redactText(raw);
        assertFalse(out.contains("sk-live-ABCDEFGHIJKLMNOP"));
        assertFalse(out.contains("Bearer abcdefgh12345678"));
        assertTrue(out.contains(AuditRedactor.MASK));
    }

    @Test
    void sha256IsStableAndDifferentForChangedArgs() {
        assertEquals(AuditRedactor.sha256("a"), AuditRedactor.sha256("a"));
        assertNotEquals(AuditRedactor.sha256("{\"ids\":[1]}"), AuditRedactor.sha256("{\"ids\":[2]}"));
        assertEquals(64, AuditRedactor.sha256("x").length());
    }

    @Test
    void longTextAndLargeArraysAreBounded() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 2000; i++) sb.append('x');
        assertEquals(500, AuditRedactor.redactText(sb.toString()).length());
        List<Object> big = new ArrayList<>();
        for (int i = 0; i < 200; i++) big.add("v" + i);
        Map<String, Object> r = AuditRedactor.redact(Map.of("items", big));
        assertEquals(100, ((List<?>) r.get("items")).size());
    }
}
