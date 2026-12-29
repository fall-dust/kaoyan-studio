package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 提示词对象治理唯一管理入口（仅系统管理员可访问）。
 * 业务运行时通过 PromptService.render(slotKey, vars) 读取数据库当前生效版本；此处负责对象与版本全生命周期管理。
 */
@RestController
@RequestMapping("/api/ai/prompts")
@PreAuthorize("hasAuthority('system:admin')")
public class PromptAdminController {
    private final PromptService promptService;
    private final AiService aiService;
    private final AiEngine aiEngine;

    public PromptAdminController(PromptService promptService, AiService aiService, AiEngine aiEngine) {
        this.promptService = promptService;
        this.aiService = aiService;
        this.aiEngine = aiEngine;
    }

    @GetMapping
    public ApiResult<List<Map<String, Object>>> list(@RequestParam(required = false) String keyword,
                                                    @RequestParam(required = false) String groupCode,
                                                    @RequestParam(required = false) String objectType) {
        return ApiResult.ok(promptService.listObjects(keyword, groupCode, objectType));
    }

    /** 分组聚合（不单独建表，由对象元数据去重得出，供筛选与分组下拉复用）。 */
    @GetMapping("/groups")
    public ApiResult<List<Map<String, Object>>> groups() {
        Map<String, Map<String, Object>> map = new LinkedHashMap<>();
        for (Map<String, Object> p : promptService.listObjects(null, null, null)) {
            String gc = String.valueOf(p.get("groupCode"));
            map.computeIfAbsent(gc, k -> {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("groupCode", gc);
                g.put("groupLabel", p.get("groupLabel"));
                g.put("groupSort", p.get("groupSort"));
                g.put("groupTagType", p.get("groupTagType"));
                g.put("count", 0);
                return g;
            });
            map.get(gc).put("count", ((Integer) map.get(gc).get("count")) + 1);
        }
        return ApiResult.ok(new ArrayList<>(map.values()));
    }

    @GetMapping("/{id}")
    public ApiResult<Map<String, Object>> detail(@PathVariable Long id) {
        return ApiResult.ok(promptService.getDetail(id));
    }

    @PostMapping
    public ApiResult<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(promptService.createObject(body));
    }

    @PutMapping("/{id}")
    public ApiResult<Map<String, Object>> updateMeta(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(promptService.updateMeta(id, body));
    }

    @PostMapping("/{id}/duplicate")
    public ApiResult<Map<String, Object>> duplicate(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return ApiResult.ok(promptService.duplicateObject(id,
                b.get("slotKey") == null ? null : String.valueOf(b.get("slotKey")),
                b.get("title") == null ? null : String.valueOf(b.get("title"))));
    }

    @DeleteMapping("/{id}")
    public ApiResult<Map<String, Object>> delete(@PathVariable Long id) {
        return ApiResult.ok(promptService.deleteObject(id));
    }

    @PostMapping("/{id}/versions")
    public ApiResult<Map<String, Object>> saveVersion(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        boolean activate = body.get("activate") != null && Boolean.parseBoolean(String.valueOf(body.get("activate")));
        return ApiResult.ok(promptService.saveVersion(id,
                body.get("content") == null ? null : String.valueOf(body.get("content")),
                body.get("userTemplate") == null ? null : String.valueOf(body.get("userTemplate")),
                body.get("variables"),
                body.get("note") == null ? null : String.valueOf(body.get("note")),
                activate));
    }

    @GetMapping("/versions/{versionId}")
    public ApiResult<Map<String, Object>> versionContent(@PathVariable Long versionId) {
        return ApiResult.ok(promptService.getVersionContent(versionId));
    }

    @PostMapping("/versions/{versionId}/activate")
    public ApiResult<Void> activateVersionNew(@PathVariable Long versionId) {
        promptService.activateVersion(versionId);
        return ApiResult.ok();
    }

    // 兼容旧前端深链地址
    @PostMapping("/version/{versionId}/activate")
    public ApiResult<Void> activateVersionLegacy(@PathVariable Long versionId) {
        promptService.activateVersion(versionId);
        return ApiResult.ok();
    }

    @PostMapping("/{id}/restore-default")
    public ApiResult<Map<String, Object>> restoreDefault(@PathVariable Long id) {
        return ApiResult.ok(promptService.restoreDefault(id));
    }

    /** 沙盒试运行：使用当前管理员本人私有 AI 密钥，返回渲染后 system/user 原文与模型逐字产出。 */
    @PostMapping("/test-run")
    public ApiResult<Map<String, Object>> testRun(@RequestBody Map<String, Object> body) {
        boolean useDraft = Boolean.TRUE.equals(body.get("useDraft")) || body.get("content") != null;
        String systemTemplate;
        String userTemplate;
        List<Map<String, Object>> variables;
        String displayKey = "sandbox";

        if (useDraft) {
            systemTemplate = body.get("content") == null ? "" : String.valueOf(body.get("content"));
            userTemplate = body.get("userTemplate") == null ? "" : String.valueOf(body.get("userTemplate"));
            variables = toVarList(body.get("variables"));
            if (body.get("slotKey") != null) displayKey = String.valueOf(body.get("slotKey")) + "（草稿）";
        } else if (body.get("id") != null) {
            Map<String, Object> detail = promptService.getDetail(((Number) body.get("id")).longValue());
            systemTemplate = String.valueOf(detail.get("content"));
            userTemplate = String.valueOf(detail.get("userTemplate"));
            variables = toVarList(detail.get("variables"));
            displayKey = String.valueOf(detail.get("slotKey")) + "（生效版 v" + detail.get("currentVersionNo") + "）";
        } else {
            throw new BizException("请指定要试运行的提示词对象或草稿内容");
        }

        Map<String, Object> vars = new LinkedHashMap<>();
        if (body.get("vars") instanceof Map<?, ?> vm) {
            for (Map.Entry<?, ?> e : vm.entrySet()) if (e.getKey() != null) vars.put(String.valueOf(e.getKey()), e.getValue());
        }
        boolean jsonMode = Boolean.TRUE.equals(body.get("jsonMode"));
        List<String> imageUrls = new ArrayList<>();
        if (body.get("imageUrls") instanceof List<?> il) {
            for (Object o : il) if (o != null && !String.valueOf(o).isBlank()) imageUrls.add(String.valueOf(o));
        }

        AiEngine.ProviderConfig cfg = aiService.activeProvider();
        if (cfg == null) {
            throw new BizException("尚未配置你自己的可用 AI 模型密钥，请先前往「AI 工坊」添加并激活你自己的 API Key 后再试运行");
        }
        PromptService.RenderedPrompt rp = promptService.renderDraftContent(displayKey, systemTemplate, userTemplate, variables, vars);
        long t0 = System.currentTimeMillis();
        AiEngine.RichChatResult res = aiEngine.callRich(cfg, rp.system(), rp.user(), imageUrls, jsonMode);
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
        return ApiResult.ok(out);
    }

    private static List<Map<String, Object>> toVarList(Object o) {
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
}
