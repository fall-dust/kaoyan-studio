package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.capability.Capability;
import com.kaoyan.studio.modules.ai.capability.CapabilityMeta;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 切片 21：能力 Schema 版本灰度（v2 宽松兼容 / v3 严格）单测。 */
class CapabilitySchemaRolloutTest {

    private Capability capWithSchema(Map<String, Object> schema) {
        CapabilityMeta meta = new CapabilityMeta(CapabilityMeta.CURRENT_VERSION,
                schema, "NONE", "READ", "ARGS", 5000L, "METADATA", null, null, null);
        return new Capability("notes.search", "搜索笔记", "按标题检索", List.of(), 0, Map.of(), a -> null, null, meta);
    }

    private Map<String, Object> sampleSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("title", Map.of("type", "string"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", List.of("title"));
        return schema;
    }

    @Test
    void v2KeepsLegacyCompatibilityWhileV3RejectsUnknownEmptyAndDangerousKeys() {
        CapabilitySchemaValidator validator = new CapabilitySchemaValidator(new ObjectMapper());
        AiRolloutService rollout = mock(AiRolloutService.class);
        Map<String, Object> strict = new LinkedHashMap<>();
        strict.put("closedByDefault", true);
        strict.put("rejectEmptyRequired", true);
        strict.put("rejectDangerousKeys", true);
        strict.put("maxDepth", 8);
        when(rollout.versionConfig(eq(AiRolloutService.DIM_CAPABILITY_SCHEMA), eq("capability-schema-v2"))).thenReturn(Map.of());
        when(rollout.versionConfig(eq(AiRolloutService.DIM_CAPABILITY_SCHEMA), eq("capability-schema-v3"))).thenReturn(strict);
        validator.setRolloutService(rollout);

        Capability cap = capWithSchema(sampleSchema());
        Map<String, Object> unknown = Map.of("title", "x", "extraField", 1);
        assertNull(validator.validateByVersion(cap, unknown, "capability-schema-v2"), "v2 未声明 additionalProperties=false 时保持宽松兼容");
        assertNotNull(validator.validateByVersion(cap, unknown, "capability-schema-v3"), "v3 默认关闭并拒绝未声明字段");

        Map<String, Object> blankRequired = Map.of("title", "   ");
        assertNull(validator.validateByVersion(cap, blankRequired, "capability-schema-v2"));
        assertNotNull(validator.validateByVersion(cap, blankRequired, "capability-schema-v3"));

        Map<String, Object> dangerous = new LinkedHashMap<>();
        dangerous.put("title", "ok");
        dangerous.put("__proto__", Map.of("polluted", true));
        assertNotNull(validator.validateByVersion(cap, dangerous, "capability-schema-v3"));
        assertNull(validator.validateByVersion(cap, Map.of("title", "ok"), "capability-schema-v3"));
    }

    @Test
    void validateByVersionRejectsExcessiveNestingInV3() {
        CapabilitySchemaValidator validator = new CapabilitySchemaValidator(new ObjectMapper());
        AiRolloutService rollout = mock(AiRolloutService.class);
        Map<String, Object> strict = new LinkedHashMap<>();
        strict.put("closedByDefault", false);
        strict.put("rejectEmptyRequired", false);
        strict.put("rejectDangerousKeys", true);
        strict.put("maxDepth", 2);
        when(rollout.versionConfig(eq(AiRolloutService.DIM_CAPABILITY_SCHEMA), eq("deep-limit"))).thenReturn(strict);
        validator.setRolloutService(rollout);
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("payload", Map.of("type", "object"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        Capability cap = capWithSchema(schema);
        Map<String, Object> deep = new LinkedHashMap<>();
        deep.put("a", Map.of("b", Map.of("c", Map.of("d", 1))));
        String err = validator.validateByVersion(cap, Map.of("payload", deep), "deep-limit");
        assertNotNull(err);
        assertTrue(err.contains("嵌套过深"), err);
    }
}
