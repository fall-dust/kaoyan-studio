package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.capability.Capability;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 能力参数的版本化 JSON Schema 校验（切片 1 建立，切片 14 升级为完整 Schema）。
 *
 * <p>校验对象是能力自带的 JSON Schema（{@link Capability#jsonSchema()}）：type、required、
 * enum、minLength / maxLength、minimum / maximum、minItems / maxItems、items 类型与
 * additionalProperties=false；另有全局护栏（字符串 2000、数组 100）防止漏声明导致失控。</p>
 *
 * <p>同时提供与参数顺序无关的规范化 JSON，供 argsHash 冻结意图使用。</p>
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
        return validateSchema(cap.jsonSchema(), cap.key(), args);
    }

    /** 直接按一份 JSON Schema 校验（结果 Schema、补偿参数等复用同一套语义）。 */
    public String validateSchema(Map<String, Object> schema, String owner, Map<String, Object> args) {
        Map<String, Object> a = args == null ? Map.of() : args;
        Map<String, Object> s = schema == null ? Map.of() : schema;
        Map<String, Object> props = asMap(s.get("properties"));

        // 1) 未声明字段 + additionalProperties=false
        boolean closed = Boolean.FALSE.equals(s.get("additionalProperties"));
        for (String key : a.keySet()) {
            if (!props.containsKey(key)) {
                if (closed) return "未声明参数：" + key + "（能力 " + owner + " 不接受该字段）";
            }
        }

        // 2) 必填
        for (Object req : asList(s.get("required"))) {
            String name = String.valueOf(req);
            if (a.get(name) == null) return "缺少必填参数：" + name;
        }

        // 3) 逐字段约束
        for (Map.Entry<String, Object> e : props.entrySet()) {
            String name = e.getKey();
            Object v = a.get(name);
            if (v == null) continue;
            String err = checkValue(name, asMap(e.getValue()), v);
            if (err != null) return err;
        }
        return null;
    }

    private String checkValue(String name, Map<String, Object> rule, Object v) {
        String type = rule.get("type") == null ? null : String.valueOf(rule.get("type"));
        if (type != null) {
            String err = checkType(name, type, v);
            if (err != null) return err;
        }
        // 枚举白名单
        if (rule.get("enum") instanceof Collection<?> allowed && !allowed.isEmpty()) {
            boolean hit = allowed.stream().anyMatch(x -> Objects.equals(String.valueOf(x), String.valueOf(v)));
            if (!hit) return "参数 " + name + " 只能是：" + allowed;
        }
        if (v instanceof String str) {
            Integer minLen = intOf(rule.get("minLength"));
            Integer maxLen = intOf(rule.get("maxLength"));
            if (minLen != null && str.length() < minLen) return "参数 " + name + " 至少 " + minLen + " 个字符";
            if (maxLen != null && str.length() > maxLen) return "参数 " + name + " 超过长度上限 " + maxLen;
            // 未显式声明 maxLength 时用全局护栏（已声明的以声明为准，文档类能力可放宽）
            if (maxLen == null && str.length() > MAX_STRING) return "参数 " + name + " 超过长度上限 " + MAX_STRING;
            if (rule.get("pattern") instanceof String pattern && !str.matches(pattern))
                return "参数 " + name + " 格式不符合要求";
        }
        if (v instanceof Number n) {
            Double min = dblOf(rule.get("minimum"));
            Double max = dblOf(rule.get("maximum"));
            if (min != null && n.doubleValue() < min) return "参数 " + name + " 小于下限 " + fmt(min);
            if (max != null && n.doubleValue() > max) return "参数 " + name + " 超过上限 " + fmt(max);
        }
        if (v instanceof Collection<?> c) {
            Integer maxItems = intOf(rule.get("maxItems"));
            Integer minItems = intOf(rule.get("minItems"));
            if (maxItems == null && c.size() > MAX_ARRAY) return "参数 " + name + " 超过数组上限 " + MAX_ARRAY;
            if (maxItems != null && c.size() > maxItems) return "参数 " + name + " 超过数组上限 " + maxItems;
            if (minItems != null && c.size() < minItems) return "参数 " + name + " 至少 " + minItems + " 项";
            Map<String, Object> itemRule = asMap(rule.get("items"));
            if (!itemRule.isEmpty()) {
                int idx = 0;
                for (Object x : c) {
                    String err = checkValue(name + "[" + idx++ + "]", itemRule, x);
                    if (err != null) return err;
                }
            }
        }
        return null;
    }

    private static String fmt(Double d) {
        return d == Math.rint(d) ? String.valueOf(d.longValue()) : String.valueOf(d);
    }

    private String checkType(String name, String type, Object v) {
        switch (type) {
            case "string" -> {
                if (!(v instanceof String)) return "参数 " + name + " 必须是字符串";
            }
            case "number" -> {
                if (!(v instanceof Number)) return "参数 " + name + " 必须是数字";
            }
            case "integer" -> {
                if (!(v instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue()))
                    return "参数 " + name + " 必须是整数";
            }
            case "bool", "boolean" -> {
                if (!(v instanceof Boolean)) return "参数 " + name + " 必须是布尔值";
            }
            case "array" -> {
                if (!(v instanceof Collection<?>)) return "参数 " + name + " 必须是数组";
            }
            case "object" -> {
                if (!(v instanceof Map<?, ?>)) return "参数 " + name + " 必须是对象";
            }
            default -> { /* 未识别的历史类型：只做必填与未知字段校验 */ }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static Collection<?> asList(Object o) {
        return o instanceof Collection<?> c ? c : List.of();
    }

    private static Number num(Object o) {
        return o instanceof Number n ? n : (o instanceof String s && s.matches("-?\\d+(\\.\\d+)?") ? Double.valueOf(s) : null);
    }

    private static Integer intOf(Object o) {
        Number n = num(o);
        return n == null ? null : n.intValue();
    }

    private static Double dblOf(Object o) {
        Number n = num(o);
        return n == null ? null : n.doubleValue();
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
