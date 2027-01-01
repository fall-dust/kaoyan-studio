package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.capability.Capability;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import com.kaoyan.studio.modules.ai.v2.CapabilitySchemaValidator;
import com.kaoyan.studio.security.PermissionCatalog;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 受控计划校验（方案 7.3）：模型可以提出计划，但落地前必须过这一关。
 *
 * <p>校验项：场景已注册、schemaVersion 匹配、步骤数上限、步骤键唯一（线性 DAG 无环）、
 * 写步骤能力已注册且当前权限可见、写步骤参数过 JSON Schema、资源范围受限。
 * 任何一项不通过都直接拒绝，不做「尽量执行」。</p>
 */
@Component
public class PlanValidator {

    /** 单场景最大步骤数，防止模型生成无限计划。 */
    public static final int MAX_STEPS = 8;
    /** 单次运行允许携带的题目资源上限，防止越权批量与上下文膨胀。 */
    public static final int MAX_RESOURCE_IDS = 50;

    private final CapabilityRegistry registry;
    private final CapabilitySchemaValidator schemaValidator;

    public PlanValidator(CapabilityRegistry registry, CapabilitySchemaValidator schemaValidator) {
        this.registry = registry;
        this.schemaValidator = schemaValidator;
    }

    /** 校验场景与页面上下文，返回规范化后的步骤定义。 */
    public List<AiRunScenario.StepDef> validate(AiRunScenario scenario, Collection<String> auth,
                                                Map<String, Object> context) {
        if (scenario == null) throw new BizException(400, "未注册的 AI 场景");
        List<AiRunScenario.StepDef> steps = scenario.steps();
        if (steps == null || steps.isEmpty()) throw new BizException(400, "场景未定义任何步骤");
        if (steps.size() > MAX_STEPS) throw new BizException(400, "计划步骤数超过上限 " + MAX_STEPS);

        Set<String> seen = new HashSet<>();
        for (AiRunScenario.StepDef s : steps) {
            if (s.key() == null || s.key().isBlank()) throw new BizException(400, "存在未命名步骤");
            if (!seen.add(s.key())) throw new BizException(400, "步骤键重复：" + s.key());
            if (!s.write()) continue;
            if (s.capabilityKey() == null || s.capabilityKey().isBlank()) {
                if (scenario.allowedDynamicCapabilities().isEmpty()) {
                    throw new BizException(400, "写步骤缺少能力键：" + s.key());
                }
                for (String dynamicKey : scenario.allowedDynamicCapabilities()) {
                    if (registry.find(dynamicKey) == null) {
                        throw new BizException(400, "场景声明的动态能力未注册：" + dynamicKey);
                    }
                }
                continue;
            }
            Capability cap = s.capabilityKey() == null ? null : registry.find(s.capabilityKey());
            if (cap == null) {
                throw new BizException(400, "计划包含未注册能力：" + s.capabilityKey());
            }
            if (!allowed(cap, auth)) {
                throw new BizException(403, "当前账号缺少该计划所需权限（" + String.join(" / ", cap.perms()) + "）");
            }
        }
        validateResources(context);
        return steps;
    }

    /** 动态写步骤解析出能力键后再次校验：必须在场景声明的白名单内、已注册、当前账号有权限。 */
    public void validateDynamicWrite(AiRunScenario scenario, String capabilityKey, Collection<String> auth) {
        if (scenario == null || capabilityKey == null || !scenario.allowedDynamicCapabilities().contains(capabilityKey)) {
            throw new BizException(400, "该场景不允许执行能力：" + capabilityKey);
        }
        Capability cap = registry.find(capabilityKey);
        if (cap == null) throw new BizException(400, "计划包含未注册能力：" + capabilityKey);
        if (!allowed(cap, auth)) {
            throw new BizException(403, "当前账号缺少该计划所需权限（" + String.join(" / ", cap.perms()) + "）");
        }
    }

    /** 写步骤执行前再次校验参数 Schema（模型生成的草稿也可能不合法）。 */
    public void validateWriteArgs(AiRunScenario.StepDef step, Map<String, Object> args) {
        Capability cap = registry.find(step.capabilityKey());
        if (cap == null) throw new BizException(400, "能力已下线：" + step.capabilityKey());
        String invalid = schemaValidator.validate(cap, args == null ? Map.of() : args);
        if (invalid != null) throw new BizException(400, invalid);
    }

    private void validateResources(Map<String, Object> context) {
        if (context == null) return;
        Object ids = context.get("questionIds");
        if (ids instanceof List<?> list) {
            if (list.size() > MAX_RESOURCE_IDS) {
                throw new BizException(400, "单次运行携带题目数超过上限 " + MAX_RESOURCE_IDS);
            }
            for (Object o : list) {
                if (o == null) throw new BizException(400, "题目资源包含空引用");
                try {
                    Long.parseLong(String.valueOf(o).trim());
                } catch (NumberFormatException e) {
                    throw new BizException(400, "题目资源引用必须是数字 id");
                }
            }
        }
    }

    private boolean allowed(Capability cap, Collection<String> auth) {
        Collection<String> a = auth == null ? List.of() : auth;
        return cap.perms().isEmpty() || a.contains(PermissionCatalog.SYSTEM_ADMIN)
                || cap.perms().stream().anyMatch(a::contains);
    }
}
