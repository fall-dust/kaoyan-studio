package com.kaoyan.studio.modules.ai.capability;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * AI 能力描述：一条能力 = 一个「用户本来就能在界面上完成的操作」。
 * 铁律：能力不是特权通道——perms 与 HTTP 接口同款权限码，executor 内部调用既有 Service，
 * 复用同一套 @PreAuthorize 语义、OwnershipGuard 归属校验与撤回批次。
 *
 * <p>V2（方案 §8.1）：能力还带 {@link CapabilityMeta}——版本、完整 JSON Schema、归属规则、
 * 副作用、幂等作用域、超时预算、结果 Schema、审计策略与后置校验 / 补偿器。
 * 只给出 8 个基础字段的旧写法仍然可用，元数据按参数契约与风险等级推导，因此默认就在 V2 合同内。</p>
 *
 * @param key      能力键（如 menu.reorder）
 * @param title    中文短名（给用户看）
 * @param desc     一句话说明（给模型看）
 * @param perms    任一满足即可（空列表 = 仅需登录，如本人数据只读）
 * @param risk     0=只读 1=本人小改 2=破坏性/影响面大 3=管理级
 * @param params   参数契约：name -> 类型（string/number/bool/array/object，后缀 ! 表示必填）
 * @param executor 实际执行
 * @param reviewer 可选：预览 reviewer（返回影响面摘要，用于 L2 确认卡）
 * @param meta     可选：V2 元数据（版本 / JSON Schema / 副作用 / 幂等作用域 / 结果 Schema / 后置校验与补偿）
 */
public record Capability(
        String key,
        String title,
        String desc,
        List<String> perms,
        int risk,
        Map<String, String> params,
        Executor executor,
        Reviewer reviewer,
        CapabilityMeta meta) {

    public interface Executor {
        Object execute(Map<String, Object> args);
    }

    public interface Reviewer {
        Map<String, Object> review(Map<String, Object> args);
    }

    /** 兼容旧写法：元数据按参数契约与风险等级推导（等价于显式声明默认 V2 元数据）。 */
    public Capability(String key, String title, String desc, List<String> perms, int risk,
                      Map<String, String> params, Executor executor, Reviewer reviewer) {
        this(key, title, desc, perms, risk, params, executor, reviewer,
                CapabilityMeta.derived(params == null ? Map.of() : params, risk));
    }

    public boolean needConfirm() {
        return risk >= 2;
    }

    /** 风险等级标签：L0 只读 / L1 本人小改 / L2 破坏性 / L3 对外公开或管理级。 */
    public String riskLevel() {
        return "L" + Math.min(3, Math.max(0, risk));
    }

    public String version() {
        return meta == null ? CapabilityMeta.CURRENT_VERSION : meta.version();
    }

    /** 完整 JSON Schema；元数据缺失时按参数契约推导，保证对外暴露的 schema 永不为 null。 */
    public Map<String, Object> jsonSchema() {
        if (meta != null && meta.jsonSchema() != null) return meta.jsonSchema();
        return CapabilityMeta.deriveSchema(params == null ? Map.of() : params);
    }

    public String ownership() {
        return meta == null ? (risk >= 1 ? "SELF" : "NONE") : meta.ownership();
    }

    public String sideEffect() {
        return meta == null ? (risk >= 1 ? "WRITE" : "NONE") : meta.sideEffect();
    }

    public String idempotencyScope() {
        return meta == null ? "ARGS" : meta.idempotencyScope();
    }

    public long timeoutMs() {
        if (meta != null) return meta.timeoutMs();
        return risk >= 1 ? CapabilityMeta.WRITE_TIMEOUT_MS : CapabilityMeta.DEFAULT_TIMEOUT_MS;
    }

    public String auditPolicy() {
        return meta == null ? (risk >= 1 ? "FULL" : "METADATA") : meta.auditPolicy();
    }

    public Map<String, Object> resultSchema() {
        return meta == null ? null : meta.resultSchema();
    }

    public CapabilityMeta.Postcondition postcondition() {
        return meta == null ? null : meta.postcondition();
    }

    public CapabilityMeta.Compensator compensator() {
        return meta == null ? null : meta.compensator();
    }

    /** 只替换元数据，执行器与契约保持不变（用于在注册表尾部统一升级 V2 声明）。 */
    public Capability withMeta(CapabilityMeta newMeta) {
        return new Capability(key, title, desc, perms, risk, params, executor, reviewer, newMeta);
    }

    /** 参数契约的人类可读摘要，供提示词清单使用。 */
    public String paramsBrief() {
        if (params == null || params.isEmpty()) return "无参数";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(e.getKey()).append(':').append(e.getValue().replace("!", "")).append(e.getValue().endsWith("!") ? "(必填)" : "");
        }
        return sb.toString();
    }

    /** V2 取值约束摘要（枚举 / 范围 / 长度 / 条数），供提示词让模型一次给出合法参数。 */
    @SuppressWarnings("unchecked")
    public String constraintBrief() {
        Object raw = jsonSchema().get("properties");
        if (!(raw instanceof Map<?, ?> props) || props.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<?, ?> e : props.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> rule)) continue;
            List<String> parts = new ArrayList<>();
            if (rule.get("enum") instanceof List<?> en && !en.isEmpty()) parts.add("其一:" + en);
            if (rule.get("minimum") != null || rule.get("maximum") != null) {
                parts.add("范围 " + (rule.get("minimum") == null ? "-∞" : rule.get("minimum"))
                        + "~" + (rule.get("maximum") == null ? "+∞" : rule.get("maximum")));
            }
            if (rule.get("minLength") != null || rule.get("maxLength") != null) {
                parts.add("长度 " + (rule.get("minLength") == null ? 0 : rule.get("minLength"))
                        + "~" + (rule.get("maxLength") == null ? "不限" : rule.get("maxLength")));
            }
            if (rule.get("minItems") != null || rule.get("maxItems") != null) {
                parts.add("条数 " + (rule.get("minItems") == null ? 0 : rule.get("minItems"))
                        + "~" + (rule.get("maxItems") == null ? "不限" : rule.get("maxItems")));
            }
            if (parts.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append("；");
            sb.append(String.valueOf(e.getKey())).append(" ").append(String.join("，", parts));
        }
        return sb.toString();
    }
}
