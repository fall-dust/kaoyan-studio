package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.common.BizException;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 意图路由：把「用户想做什么」映射到**已注册**的场景键。
 *
 * <p>路由结果只能来自注册表，模型或客户端都不能自造 kind；
 * 无法识别时明确拒绝并给出可选场景，不猜测、不降级为自由 ReAct。</p>
 */
@Component
public class IntentRouter {

    /** 用户可读意图别名 → 注册场景键。 */
    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("note_draft", "copilot_note_draft"),
            Map.entry("note", "copilot_note_draft"),
            Map.entry("草稿", "copilot_note_draft"),
            Map.entry("笔记草稿", "copilot_note_draft"),
            Map.entry("explain", "copilot_explain"),
            Map.entry("解释", "copilot_explain"),
            Map.entry("只解释", "copilot_explain"),
            Map.entry("讲解", "copilot_explain"),
            Map.entry("evidence", "copilot_evidence"),
            Map.entry("依据", "copilot_evidence"),
            Map.entry("检索依据", "copilot_evidence"),
            Map.entry("查依据", "copilot_evidence"),
            Map.entry("action", CopilotActionScenario.KIND),
            Map.entry("操作", CopilotActionScenario.KIND),
            Map.entry("执行操作", CopilotActionScenario.KIND),
            Map.entry("后台任务", CopilotBackgroundTaskScenario.KIND),
            Map.entry("发起后台任务", CopilotBackgroundTaskScenario.KIND),
            Map.entry("精讲任务", CopilotBackgroundTaskScenario.KIND));

    private final Map<String, AiRunScenario> scenarios;

    public IntentRouter(List<AiRunScenario> scenarios) {
        this.scenarios = scenarios.stream().collect(Collectors.toUnmodifiableMap(AiRunScenario::kind, Function.identity()));
    }

    public Map<String, AiRunScenario> scenarios() {
        return scenarios;
    }

    public AiRunScenario require(String kind) {
        AiRunScenario s = kind == null ? null : scenarios.get(kind);
        if (s == null) throw new BizException(400, "未注册的 AI 场景：" + kind + "；可选：" + String.join(" / ", scenarios.keySet()));
        return s;
    }

    /** 显式 kind 优先；否则按意图别名路由；都无法识别则拒绝。 */
    public AiRunScenario route(String kind, String intentHint) {
        if (kind != null && !kind.isBlank()) return require(kind);
        String hint = intentHint == null ? "" : intentHint.trim().toLowerCase(Locale.ROOT);
        String mapped = ALIASES.get(hint);
        if (mapped == null) {
            throw new BizException(400, "无法识别的意图，请显式选择场景：" + String.join(" / ", scenarios.keySet()));
        }
        return require(mapped);
    }
}
