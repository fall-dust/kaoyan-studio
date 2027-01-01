package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.capability.Capability;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 参数 JSON Schema：类型、必填、additionalProperties、上限与规范化哈希。 */
class CapabilitySchemaValidatorTest {

    private final CapabilitySchemaValidator v = new CapabilitySchemaValidator(new ObjectMapper());

    private final Capability cap = new Capability("demo.write", "演示写入", "说明",
            List.of("study:self"), 1,
            new LinkedHashMap<>(Map.of("title", "string!", "count", "number",
                    "tags", "array", "opts", "object", "flag", "bool")),
            null, null);

    @Test
    void rejectsUndeclaredArgs() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("title", "ok");
        args.put("admin", true);
        assertTrue(v.validate(cap, args).contains("未声明参数：admin"));
    }

    @Test
    void enforcesRequiredAndTypes() {
        assertNotNull(v.validate(cap, Map.of()));
        assertNotNull(v.validate(cap, Map.of("title", 123)));
        assertNotNull(v.validate(cap, Map.of("title", "ok", "count", "3")));
        assertNotNull(v.validate(cap, Map.of("title", "ok", "flag", "yes")));
        assertNotNull(v.validate(cap, Map.of("title", "ok", "tags", "a,b")));
        assertNull(v.validate(cap, Map.of("title", "ok", "count", 3, "flag", true, "opts", Map.of("a", 1))));
    }

    @Test
    void boundsArrayAndString() {
        List<Object> tooMany = new ArrayList<>();
        for (int i = 0; i <= CapabilitySchemaValidator.MAX_ARRAY; i++) tooMany.add(i);
        assertTrue(v.validate(cap, Map.of("title", "ok", "tags", tooMany)).contains("数组上限"));
        String tooLong = "x".repeat(CapabilitySchemaValidator.MAX_STRING + 1);
        assertTrue(v.validate(cap, Map.of("title", tooLong)).contains("长度上限"));
    }

    @Test
    void canonicalJsonIsOrderIndependentButValueSensitive() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("title", "A");
        a.put("count", 2);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("count", 2);
        b.put("title", "A");
        assertEquals(v.canonicalJson(cap, a), v.canonicalJson(cap, b));
        assertEquals(AuditRedactor.sha256(v.canonicalJson(cap, a)), AuditRedactor.sha256(v.canonicalJson(cap, b)));

        Map<String, Object> c = new LinkedHashMap<>(a);
        c.put("count", 3);
        assertNotEquals(AuditRedactor.sha256(v.canonicalJson(cap, a)), AuditRedactor.sha256(v.canonicalJson(cap, c)));
    }

    /** 回归：ActionIntentService 通过构造注入本类，若未注册为 Spring 组件，后端会启动失败（真实启动事故）。 */
    @Test
    void isRegisteredAsSpringComponentForActionIntentService() {
        assertTrue(CapabilitySchemaValidator.class.isAnnotationPresent(org.springframework.stereotype.Component.class),
                "CapabilitySchemaValidator 必须注册为 Spring 组件，才能注入 ActionIntentService");
    }
}
