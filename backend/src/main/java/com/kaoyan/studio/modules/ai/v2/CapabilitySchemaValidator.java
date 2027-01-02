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
    private volatile AiRolloutService rolloutService;

    public CapabilitySchemaValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 请求级能力 Schema 版本灰度（可选 setter 注入，单测缺省走 v2 默认规则）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRolloutService(AiRolloutService rolloutService) {
        this.rolloutService = rolloutService;
    }

    /** 能力 Schema 严格度配置（由 CAPABILITY_SCHEMA 灰度版本 config_json 决定）。 */
    public record StrictOptions(boolean closedByDefault, boolean rejectEmptyRequired,
                                boolean rejectDangerousKeys, int maxDepth) {
        public static StrictOptions v2() {
            return new StrictOptions(false, false, false, 32);
        }
    }

    /** 返回错误说明；null 表示通过。按当前请求 uid 的 CAPABILITY_SCHEMA 灰度版本选择校验严格度。 */
    public String validate(Capability cap, Map<String, Object> args) {
        return validateWithOptions(cap, args, currentOptions());
    }

    /** 显式指定选项校验（测试或内部需要固定版本时使用）。 */
    public String validateWithOptions(Capability cap, Map<String, Object> args, StrictOptions opts) {
        return validateSchema(cap.jsonSchema(), cap.key(), args, opts == null ? StrictOptions.v2() : opts);
    }

    /** 显式按版本 key 校验（不依赖当前登录态；服务端/评测用）。 */
    public String validateByVersion(Capability cap, Map<String, Object> args, String versionKey) {
        return validateWithOptions(cap, args, optionsForVersion(versionKey));
    }

    private StrictOptions currentOptions() {
        AiRolloutService rs = rolloutService;
        if (rs == null) return StrictOptions.v2();
        try {
            AiRolloutService.Decision d = rs.choose(AiRolloutService.DIM_CAPABILITY_SCHEMA,
                    com.kaoyan.studio.common.CurrentUser.uidOrNull());
            return optionsFromConfig(d.config());
        } catch (Exception e) {
            return StrictOptions.v2();
        }
    }

    private StrictOptions optionsForVersion(String versionKey) {
        AiRolloutService rs = rolloutService;
        if (rs == null || versionKey == null || versionKey.isBlank()) return StrictOptions.v2();
        try {
            return optionsFromConfig(rs.versionConfig(AiRolloutService.DIM_CAPABILITY_SCHEMA, versionKey));
        } catch (Exception e) {
            return StrictOptions.v2();
        }
    }

    private static StrictOptions optionsFromConfig(Map<String, Object> cfg) {
        if (cfg == null || cfg.isEmpty()) return StrictOptions.v2();
        return new StrictOptions(
                boolCfg(cfg.get("closedByDefault"), false),
                boolCfg(cfg.get("rejectEmptyRequired"), false),
                boolCfg(cfg.get("rejectDangerousKeys"), false),
                Math.max(1, Math.min(64, intCfg(cfg.get("maxDepth"), 32))));
    }

    private static boolean boolCfg(Object v, boolean def) {
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return "true".equalsIgnoreCase(s.trim());
        return def;
    }

    private static int intCfg(Object v, int def) {
        return v instanceof Number n ? n.intValue() : def;
    }

    /** 直接按一份 JSON Schema 校验（结果 Schema、补偿参数等复用同一套语义）。 */
    public String validateSchema(Map<String, Object> schema, String owner, Map<String, Object> args) {
        return validateSchema(schema, owner, args, StrictOptions.v2());
    }

    public String validateSchema(Map<String, Object> schema, String owner, Map<String, Object> args, StrictOptions opts) {
        StrictOptions opt = opts == null ? StrictOptions.v2() : opts;
        Map<String, Object> a = args == null ? Map.of() : args;
        Map<String, Object> s = schema == null ? Map.of() : schema;
        if (opt.rejectDangerousKeys()) {
            String danger = dangerousCheck(a, "__args", 0, opt.maxDepth());
            if (danger != null) return danger;
        }
        Map<String, Object> props = asMap(s.get("properties"));

        // 1) 未声明字段：v2 仅 additionalProperties=false 拒绝；v3 默认关闭并显式拒绝
        boolean closed = opt.closedByDefault()
                ? !Boolean.TRUE.equals(s.get("additionalProperties"))
                : Boolean.FALSE.equals(s.get("additionalProperties"));
        for (String key : a.keySet()) {
            if (!props.containsKey(key)) {
                if (closed) return "未声明参数：" + key + "（能力 " + owner + " 不接受该字段）";
            }
        }

        // 2) 必填（v3 同时拒绝空字符串/纯空白）
        for (Object req : asList(s.get("required"))) {
            String name = String.valueOf(req);
            Object val = a.get(name);
            if (val == null || (opt.rejectEmptyRequired() && val instanceof String str && str.isBlank())) {
                return "缺少必填参数：" + name;
            }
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

    private static final Set<String> DANGEROUS_KEYS = Set.of("__proto__", "constructor", "prototype");

    private String dangerousCheck(Object v, String path, int depth, int maxDepth) {
        if (depth > maxDepth) return "参数嵌套过深（" + path + "）";
        if (v instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                if (DANGEROUS_KEYS.contains(k)) return "参数包含危险键：" + path + "." + k;
                String err = dangerousCheck(e.getValue(), path + "." + k, depth + 1, maxDepth);
                if (err != null) return err;
            }
        } else if (v instanceof Collection<?> c) {
            int i = 0;
            for (Object x : c) {
                String err = dangerousCheck(x, path + "[" + (i++) + "]", depth + 1, maxDepth);
                if (err != null) return err;
            }
        } else if (v instanceof Double d && (!Double.isFinite(d) || d.isNaN())) {
            return "参数包含非法数值：" + path;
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
