package com.kaoyan.studio.modules.ai.run;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 注册场景契约：模型只能提出「在哪个注册场景里运行」，不能自造 kind、步骤或能力。
 *
 * <p>场景只负责只读步骤（含模型调用）与写步骤的参数构造；
 * 一切写操作的预演 / 冻结 / 确认 / 幂等执行统一由 {@link AiRunService} 走 ActionIntent，
 * 场景内不得直接调用业务 Service 产生副作用，避免平行业务逻辑。</p>
 */
public interface AiRunScenario {

    /** 注册场景键，如 copilot_note_draft。 */
    String kind();

    /** 本场景认识的 schemaVersion；Worker 对不认识的版本不执行。 */
    int schemaVersion();

    /** 受控 DAG：有限步骤、禁止无限 ReAct 循环。 */
    List<StepDef> steps();

    /** 只读步骤（检索 / 模型生成等），不得产生业务副作用。 */
    StepResult executeReadStep(RunContext ctx, StepDef step);

    /** 写步骤参数构造：从上游输出与页面上下文得到能力入参。 */
    Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step);

    /**
     * 动态写步骤允许解析出的能力键白名单（切片 11：Copilot「执行操作」按模型解析结果选择受限操作）。
     * 返回空集合表示本场景所有写步骤必须在 {@link #steps()} 中静态声明 capabilityKey。
     */
    default Set<String> allowedDynamicCapabilities() {
        return Set.of();
    }

    /**
     * 解析写步骤最终执行的能力键：默认取静态声明；动态场景（capabilityKey 为 null 的写步骤）
     * 可据此从上游只读输出中解析能力键，运行时仍必须通过 {@link PlanValidator#validateDynamicWrite} 白名单/权限校验。
     */
    default String resolveWriteCapability(RunContext ctx, StepDef step) {
        return step.capabilityKey();
    }

    /**
     * @param key          步骤键（evidence/draft/save）
     * @param capabilityKey 写步骤对应的能力键；只读步骤为 null
     * @param write        是否写操作（L2/L3 到达确认点时暂停）
     */
    record StepDef(String key, String capabilityKey, boolean write) {
        public static StepDef read(String key) {
            return new StepDef(key, null, false);
        }

        public static StepDef write(String key, String capabilityKey) {
            return new StepDef(key, capabilityKey, true);
        }
    }

    /** @param status SUCCESS/FAILED；写步骤的 NEED_CONFIRM 由 AiRunService 统一产生。 */
    record StepResult(String status, Map<String, Object> output, String error) {
        public static StepResult ok(Map<String, Object> output) {
            return new StepResult("SUCCESS", output, null);
        }

        public static StepResult fail(String error) {
            return new StepResult("FAILED", null, error);
        }
    }

    /**
     * 步骤执行上下文：只暴露运行事实与上游输出，不暴露可写的业务 Service。
     *
     * @param runId   运行 id
     * @param uid     归属者
     * @param auth    当前权限（Worker 恢复时由 StudioUserDetailsService 重建）
     * @param context 页面上下文（已脱敏）
     * @param outputs 上游步骤输出（stepKey -> output）
     */
    record RunContext(long runId, String uid, Collection<String> auth,
                      Map<String, Object> context, Map<String, Map<String, Object>> outputs) {
    }
}
