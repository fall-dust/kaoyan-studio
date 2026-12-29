package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.ai.entity.AiProvider;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai")
public class AiController {
    private final AiService aiService;
    private final PromptService promptService;

    public AiController(AiService aiService, PromptService promptService) {
        this.aiService = aiService;
        this.promptService = promptService;
    }

    // ---------------- 我的模型提供商（严格按用户私有，不提供公共密钥） ----------------

    @PreAuthorize("hasAuthority('ai:use')")
    @GetMapping("/providers")
    public ApiResult<List<AiProvider>> providers() {
        return ApiResult.ok(aiService.listProviders());
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/providers")
    public ApiResult<AiProvider> createProvider(@RequestBody AiProvider body) {
        body.setId(null);
        body.setUid(null);
        return ApiResult.ok(aiService.saveProvider(body));
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PutMapping("/providers/{id}")
    public ApiResult<AiProvider> updateProvider(@PathVariable Long id, @RequestBody AiProvider body) {
        body.setId(id);
        body.setUid(null);
        return ApiResult.ok(aiService.saveProvider(body));
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @DeleteMapping("/providers/{id}")
    public ApiResult<Void> deleteProvider(@PathVariable Long id) {
        aiService.deleteProvider(id);
        return ApiResult.ok();
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/providers/{id}/activate")
    public ApiResult<Void> activateProvider(@PathVariable Long id) {
        aiService.activateProvider(id);
        return ApiResult.ok();
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/providers/{id}/toggle")
    public ApiResult<Void> toggleProvider(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        aiService.toggleProvider(id, Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
        return ApiResult.ok();
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/providers/{id}/reveal")
    public ApiResult<Map<String, String>> revealProviderKey(@PathVariable Long id) {
        return ApiResult.ok(Map.of("apiKey", aiService.revealProviderKey(id)));
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/providers/models")
    public ApiResult<List<Map<String, Object>>> listRemoteModels(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(aiService.listRemoteModels(body == null ? Map.of() : body));
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/providers/test")
    public ApiResult<Map<String, Object>> testProvider(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(aiService.testProvider(body == null ? Map.of() : body));
    }

    // ---------------- 提示词版本（判卷与 AI 聊天槽位） ----------------

    @PreAuthorize("hasAuthority('system:admin')")
    @GetMapping("/prompts")
    public ApiResult<List<Map<String, Object>>> prompts() {
        return ApiResult.ok(promptService.listPrompts());
    }

    @PreAuthorize("hasAuthority('system:admin')")
    @PostMapping("/prompts")
    public ApiResult<Map<String, Object>> savePrompt(@RequestBody Map<String, Object> body) {
        boolean activate = body.get("activate") == null || Boolean.parseBoolean(String.valueOf(body.get("activate")));
        return ApiResult.ok(promptService.savePromptVersion(
                body.get("slotKey") == null ? "" : String.valueOf(body.get("slotKey")),
                body.get("title") == null ? null : String.valueOf(body.get("title")),
                body.get("content") == null ? null : String.valueOf(body.get("content")),
                body.get("note") == null ? null : String.valueOf(body.get("note")),
                activate));
    }

    @PreAuthorize("hasAuthority('system:admin')")
    @PostMapping("/prompts/version/{id}/activate")
    public ApiResult<Void> activatePromptVersion(@PathVariable Long id) {
        promptService.activateVersion(id);
        return ApiResult.ok();
    }
}
