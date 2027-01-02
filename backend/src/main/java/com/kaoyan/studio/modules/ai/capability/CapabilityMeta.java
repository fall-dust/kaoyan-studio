package com.kaoyan.studio.modules.ai.capability;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 能力描述 V2（方案 §8.1）：一条能力除了「参数名 → 类型」之外，还必须自带版本、完整 JSON Schema、
 * 归属规则、副作用、幂等作用域、超时预算、后置校验 / 补偿器与结果 Schema、审计策略。
 *
 * <p>未显式声明 V2 元数据的能力由 {@link #derived(Map, int)} 按参数契约与风险等级推导出等价默认值，
 * 因此「所有能力都受 V2 合同约束」是默认事实，只有需要更严格约束（枚举 / 长度 / 范围 / 结果结构 /
 * 后置校验 / 补偿）的能力才逐条显式声明。</p>
 */
public record CapabilityMeta(
        String version,
        Map<String, Object> jsonSchema,
        String ownership,
        String sideEffect,
        String idempotencyScope,
        long timeoutMs,
        String auditPolicy,
        Map<String, Object> resultSchema,
        Postcondition postcondition,
        Compensator compensator) {

    /** 后置校验：返回 null 表示真实状态符合预期，返回文案表示偏差（本次执行记为 PARTIAL）。 */
    public interface Postcondition {
        String check(Map<String, Object> result);
    }

    /** 补偿器：后置校验不通过或业务需要撤回时，按执行结果做可逆补偿并返回补偿回执。 */
    public interface Compensator {
        Map<String, Object> compensate(Map<String, Object> args, Map<String, Object> result);
    }

    /** 当前能力描述版本；任何改变参数/结果/副作用的改动都必须升版本，旧意图随即 STALE。 */
    public static final String CURRENT_VERSION = "2";

    /** 单条能力默认超时预算（软预算：超时只标记并留痕，不中断业务线程）。 */
    public static final long DEFAULT_TIMEOUT_MS = 15_000L;
    public static final long WRITE_TIMEOUT_MS = 60_000L;

    public static CapabilityMeta derived(Map<String, String> params, int risk) {
        boolean write = risk >= 1;
        return new CapabilityMeta(CURRENT_VERSION, deriveSchema(params),
                write ? "SELF" : "NONE",
                write ? "WRITE" : "NONE",
                "ARGS",
                write ? WRITE_TIMEOUT_MS : DEFAULT_TIMEOUT_MS,
                write ? "FULL" : "METADATA",
                null, null, null);
    }

    /** 显式声明 V2 元数据；未给出的项回落推导默认值。 */
    public static CapabilityMeta v2(SideEffect sideEffect, String idempotencyScope, long timeoutMs,
                                    String auditPolicy, Map<String, Object> jsonSchema,
                                    Map<String, Object> resultSchema,
                                    Postcondition postcondition, Compensator compensator) {
        return new CapabilityMeta(CURRENT_VERSION,
                jsonSchema == null ? null : jsonSchema,
                "SELF",
                sideEffect == null ? "WRITE" : sideEffect.name(),
                idempotencyScope == null ? "ARGS" : idempotencyScope,
                timeoutMs <= 0 ? WRITE_TIMEOUT_MS : timeoutMs,
                auditPolicy == null ? "FULL" : auditPolicy,
                resultSchema, postcondition, compensator);
    }

    public enum SideEffect {
        /** 无外部可观察变化。 */
        NONE,
        /** 只写本系统事实源（含 outbox / 索引重建）。 */
        WRITE,
        /** 对外可见或对外调用（共享发布、模型 / 外部服务调用）。 */
        EXTERNAL
    }

    /** 由参数契约推导 JSON Schema：类型、必填、additionalProperties=false 与全局上限。 */
    public static Map<String, Object> deriveSchema(Map<String, String> params) {
        Map<String, Object> props = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        if (params != null) {
            for (Map.Entry<String, String> e : params.entrySet()) {
                String decl = e.getValue() == null ? "string" : e.getValue();
                boolean req = decl.endsWith("!");
                String type = req ? decl.substring(0, decl.length() - 1) : decl;
                props.put(e.getKey(), propertySchema(type));
                if (req) required.add(e.getKey());
            }
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        schema.put("properties", props);
        if (!required.isEmpty()) schema.put("required", required);
        return schema;
    }

    /** 单一参数的类型 Schema；上限与 {@code CapabilitySchemaValidator} 的全局护栏保持一致。 */
    public static Map<String, Object> propertySchema(String type) {
        Map<String, Object> s = new LinkedHashMap<>();
        switch (type == null ? "string" : type) {
            case "string" -> {
                s.put("type", "string");
                s.put("maxLength", 2000);
            }
            case "number" -> s.put("type", "number");
            case "integer" -> s.put("type", "integer");
            case "bool", "boolean" -> s.put("type", "boolean");
            case "array" -> {
                s.put("type", "array");
                s.put("maxItems", 100);
            }
            case "object" -> s.put("type", "object");
            default -> {
                // 未识别的历史声明：只保留「必填与未知字段」校验
            }
        }
        return s;
    }
}
