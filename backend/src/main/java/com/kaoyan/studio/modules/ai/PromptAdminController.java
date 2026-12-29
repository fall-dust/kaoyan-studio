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
    private final PromptSandboxRunner sandboxRunner;

    public PromptAdminController(PromptService promptService, PromptSandboxRunner sandboxRunner) {
        this.promptService = promptService;
        this.sandboxRunner = sandboxRunner;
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
        String realSlotKey = body.get("slotKey") == null ? "sandbox" : String.valueOf(body.get("slotKey")).replaceAll("（.*$", "").trim();

        if (useDraft) {
            systemTemplate = body.get("content") == null ? "" : String.valueOf(body.get("content"));
            userTemplate = body.get("userTemplate") == null ? "" : String.valueOf(body.get("userTemplate"));
            variables = PromptSandboxRunner.toVarList(body.get("variables"));
        } else if (body.get("id") != null) {
            Map<String, Object> detail = promptService.getDetail(((Number) body.get("id")).longValue());
            systemTemplate = String.valueOf(detail.get("content"));
            userTemplate = String.valueOf(detail.get("userTemplate"));
            variables = PromptSandboxRunner.toVarList(detail.get("variables"));
            realSlotKey = String.valueOf(detail.get("slotKey"));
        } else {
            throw new BizException("请指定要试运行的提示词对象或草稿内容");
        }
        Map<String, Object> vars = PromptSandboxRunner.toVarMap(body.get("vars"));
        PromptService.RenderedPrompt rp = promptService.renderDraftContent(realSlotKey, systemTemplate, userTemplate, variables, vars);
        return ApiResult.ok(sandboxRunner.run(rp, body));
    }
}
