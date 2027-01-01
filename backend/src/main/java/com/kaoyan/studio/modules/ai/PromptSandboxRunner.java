package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 提示词沙盒试运行执行器：统一供管理端全局沙盒与个人中心个人沙盒复用。
 * 只负责模型调用与原文结果打包；模板渲染由调用方先经 PromptService 完成（保证协议片段与上下文注入规则一致）。
 * 切片 6 起模型调用统一走 {@link AiModelGateway}（purpose=SANDBOX），不再直接持有 AiEngine。
 */
@Service
public class PromptSandboxRunner {
    private final AiService aiService;
    private final AiModelGateway gateway;

    public PromptSandboxRunner(AiService aiService, AiModelGateway gateway) {
        this.aiService = aiService;
        this.gateway = gateway;
    }

    public Map<String, Object> run(PromptService.RenderedPrompt rp, Map<String, Object> body) {
        AiEngine.ProviderConfig cfg = aiService.activeProvider();
        if (cfg == null) {
            throw new BizException("尚未配置你自己的可用 AI 模型密钥，请先前往「AI 工坊」添加并激活你自己的 API Key 后再试运行");
        }
        Map<String, Object> b = body == null ? Map.of() : body;
        boolean jsonMode = Boolean.TRUE.equals(b.get("jsonMode")) || "true".equalsIgnoreCase(String.valueOf(b.get("jsonMode")));
        List<String> imageUrls = new ArrayList<>();
        if (b.get("imageUrls") instanceof List<?> il) {
            for (Object o : il) if (o != null && !String.valueOf(o).isBlank()) imageUrls.add(String.valueOf(o).trim());
        }
        long t0 = System.currentTimeMillis();
        AiModelGateway.ModelCallRequest req = AiModelGateway.legacyRequest(
                CurrentUser.uidOrNull(), "SANDBOX", cfg, rp.system(), rp.user(), imageUrls, jsonMode);
        AiModelGateway.ModelCallResult res = gateway.callRich(req, AiEngine.RichCallOptions.defaults(), cfg);
        long elapsed = System.currentTimeMillis() - t0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("renderedSystem", rp.system());
        out.put("renderedUser", rp.user());
        out.put("output", res.content() == null ? "" : res.content());
        out.put("reasoning", res.reasoning() == null ? "" : res.reasoning());
        out.put("finishReason", res.finishReason());
        out.put("visionUsed", res.visionUsed());
        out.put("model", res.model() != null && !res.model().isBlank() ? res.model() : cfg.model());
        out.put("providerName", cfg.name());
        out.put("elapsedMs", elapsed);
        return out;
    }

    public static List<Map<String, Object>> toVarList(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object item : l) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> mm = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : m.entrySet()) if (e.getKey() != null) mm.put(String.valueOf(e.getKey()), e.getValue());
                    out.add(mm);
                }
            }
        }
        return out;
    }

    public static Map<String, Object> toVarMap(Object o) {
        Map<String, Object> vars = new LinkedHashMap<>();
        if (o instanceof Map<?, ?> vm) {
            for (Map.Entry<?, ?> e : vm.entrySet()) if (e.getKey() != null) vars.put(String.valueOf(e.getKey()), e.getValue());
        }
        return vars;
    }
}
