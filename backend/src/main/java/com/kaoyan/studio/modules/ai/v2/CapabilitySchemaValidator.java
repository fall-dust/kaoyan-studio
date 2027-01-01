package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.capability.Capability;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 能力参数的版本化 JSON Schema 校验（切片 1）。
 *
 * <p>复用 CapabilityRegistry 现有 params 契约（name -&gt; "string!/number/bool/array/object"），
 * 补上类型、必填、未知字段（additionalProperties=false）、数组与字符串上限；
 * 并提供与参数顺序无关的规范化 JSON，供 argsHash 冻结意图使用。</p>
 */
@Component
public final class CapabilitySchemaValidator {

    public static final int MAX_ARRAY = 100;
    public static final int MAX_STRING = 2000;

    private final ObjectMapper objectMapper;

    public CapabilitySchemaValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 返回错误说明；null 表示通过。 */
    public String validate(Capability cap, Map<String, Object> args) {
        Map<String, Object> a = args == null ? Map.of() : args;
        Map<String, String> schema = cap.params() == null ? Map.of() : cap.params();
        for (String key : a.keySet()) {
            if (!schema.containsKey(key)) return "未声明参数：" + key + "（能力 " + cap.key() + " 不接受该字段）";
        }
        for (Map.Entry<String, String> e : schema.entrySet()) {
            String name = e.getKey();
            String decl = e.getValue() == null ? "string" : e.getValue();
            boolean required = decl.endsWith("!");
            String type = required ? decl.substring(0, decl.length() - 1) : decl;
            Object v = a.get(name);
            if (v == null) {
                if (required) return "缺少必填参数：" + name;
                continue;
            }
            String err = checkType(name, type, v);
            if (err != null) return err;
        }
        return null;
    }

    private String checkType(String name, String type, Object v) {
        switch (type) {
            case "string" -> {
                if (!(v instanceof String s)) return "参数 " + name + " 必须是字符串";
                if (s.length() > MAX_STRING) return "参数 " + name + " 超过长度上限 " + MAX_STRING;
            }
            case "number" -> {
                if (!(v instanceof Number)) return "参数 " + name + " 必须是数字";
            }
            case "bool", "boolean" -> {
                if (!(v instanceof Boolean)) return "参数 " + name + " 必须是布尔值";
            }
            case "array" -> {
                if (!(v instanceof Collection<?> c)) return "参数 " + name + " 必须是数组";
                if (c.size() > MAX_ARRAY) return "参数 " + name + " 超过数组上限 " + MAX_ARRAY;
            }
            case "object" -> {
                if (!(v instanceof Map<?, ?>)) return "参数 " + name + " 必须是对象";
            }
            default -> { /* 未知类型声明：只做必填与未知字段校验 */ }
        }
        return null;
    }

    /** 按声明顺序 + 键排序生成稳定 JSON：同一组参数无论前端顺序如何，哈希一致。 */
    public String canonicalJson(Capability cap, Map<String, Object> args) {
        Map<String, Object> canonical = new TreeMap<>();
        if (args != null) {
            for (Map.Entry<String, Object> e : args.entrySet()) canonical.put(e.getKey(), normalize(e.getValue()));
        }
        try {
            return objectMapper.writeValueAsString(canonical);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("参数无法序列化为规范 JSON", e);
        }
    }

    private Object normalize(Object v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new TreeMap<>();
            m.forEach((k, val) -> out.put(String.valueOf(k), normalize(val)));
            return out;
        }
        if (v instanceof Collection<?> c) {
            List<Object> out = new ArrayList<>(c.size());
            c.forEach(x -> out.add(normalize(x)));
            return out;
        }
        return v;
    }
}
