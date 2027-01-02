package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.capability.Capability;
import com.kaoyan.studio.modules.ai.capability.CapabilityMeta;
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

    // ==================== 切片 14：完整 JSON Schema（枚举 / 长度 / 范围 / 数组项 / 结果 Schema） ====================

    private final Capability typed = new Capability("demo.v2", "V2 演示", "说明", List.of("study:self"), 2,
            new LinkedHashMap<>(Map.of("type", "string!", "score", "number", "ids", "array")),
            null, null,
            new CapabilityMeta("2", v2Schema(), "SELF", "WRITE", "ARGS", 60000, "FULL", null, null, null));

    private static Map<String, Object> v2Schema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("type", Map.of("type", "string", "enum", List.of("PREF", "PROFILE")));
        props.put("score", Map.of("type", "number", "minimum", 0, "maximum", 100));
        props.put("ids", Map.of("type", "array", "maxItems", 3, "items", Map.of("type", "integer")));
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("additionalProperties", false);
        s.put("properties", props);
        s.put("required", List.of("type"));
        return s;
    }

    @Test
    void enforcesEnumRangeAndArrayItemTypes() {
        assertNull(v.validate(typed, Map.of("type", "PREF", "score", 88, "ids", List.of(1, 2))));
        assertTrue(v.validate(typed, Map.of("type", "OTHER")).contains("只能是"));
        assertTrue(v.validate(typed, Map.of("type", "PREF", "score", 101)).contains("超过上限 100"));
        assertTrue(v.validate(typed, Map.of("type", "PREF", "score", -1)).contains("小于下限 0"));
        assertTrue(v.validate(typed, Map.of("type", "PREF", "ids", List.of(1, 2, 3, 4))).contains("数组上限 3"));
        assertTrue(v.validate(typed, Map.of("type", "PREF", "ids", List.of(1, 2.5))).contains("必须是整数"));
        assertTrue(v.validate(typed, Map.of("type", "PREF", "extra", 1)).contains("未声明参数：extra"));
    }

    @Test
    void explicitMaxLengthOverridesGlobalGuardButKeepsLimits() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("contentMd", Map.of("type", "string", "maxLength", 5000));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        assertNull(v.validateSchema(schema, "doc", Map.of("contentMd", "x".repeat(3000))),
                "显式声明的上限优先，文档类能力可超过全局 2000 护栏");
        assertTrue(v.validateSchema(schema, "doc", Map.of("contentMd", "x".repeat(5001))).contains("长度上限 5000"));
    }

    @Test
    void validatesResultSchemaAgainstSameSemantics() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", Map.of("type", "number", "minimum", 1));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", List.of("id"));
        assertNull(v.validateSchema(schema, "demo.result", Map.of("id", 7)));
        assertTrue(v.validateSchema(schema, "demo.result", Map.of()).contains("缺少必填参数：id"));
        assertTrue(v.validateSchema(schema, "demo.result", Map.of("id", 0)).contains("小于下限 1"));
    }

    @Test
    void derivedMetaKeepsLegacyCapabilitiesInsideV2Contract() {
        assertEquals("2", cap.version());
        assertEquals("L1", cap.riskLevel());
        assertEquals("WRITE", cap.sideEffect());
        assertEquals("ARGS", cap.idempotencyScope());
        assertEquals("FULL", cap.auditPolicy());
        assertNotNull(cap.jsonSchema());
        assertEquals("object", cap.jsonSchema().get("type"));
        assertEquals(false, cap.jsonSchema().get("additionalProperties"));
        assertTrue(((Collection<?>) cap.jsonSchema().get("required")).contains("title"));
        // 只读能力：无副作用、审计只留元数据
        Capability readOnly = new Capability("demo.read", "只读", "说明", List.of(), 0, Map.of(), null, null);
        assertEquals("L0", readOnly.riskLevel());
        assertEquals("NONE", readOnly.sideEffect());
        assertEquals("METADATA", readOnly.auditPolicy());
    }
}
