package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.ai.entity.AiProvider;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai")
public class AiController {
    private final AiService aiService;
    private final PromptService promptService;
    private final AiEngine engine;

    public AiController(AiService aiService, PromptService promptService, AiEngine engine) {
        this.aiService = aiService;
        this.promptService = promptService;
        this.engine = engine;
    }

    @GetMapping("/providers")
    public ApiResult<List<AiProvider>> providers() {
        return ApiResult.ok(aiService.listProviders());
    }

    @PostMapping("/providers")
    public ApiResult<AiProvider> createProvider(@RequestBody AiProvider body) {
        body.setId(null);
        return ApiResult.ok(aiService.saveProvider(body));
    }

    @PutMapping("/providers/{id}")
    public ApiResult<AiProvider> updateProvider(@PathVariable Long id, @RequestBody AiProvider body) {
        body.setId(id);
        return ApiResult.ok(aiService.saveProvider(body));
    }

    @DeleteMapping("/providers/{id}")
    public ApiResult<Void> deleteProvider(@PathVariable Long id) {
        aiService.deleteProvider(id);
        return ApiResult.ok();
    }

    @PostMapping("/providers/{id}/activate")
    public ApiResult<Void> activateProvider(@PathVariable Long id) {
        aiService.activateProvider(id);
        return ApiResult.ok();
    }

    @PostMapping("/providers/{id}/toggle")
    public ApiResult<Void> toggleProvider(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        aiService.toggleProvider(id, Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
        return ApiResult.ok();
    }

    @PostMapping("/providers/test")
    public ApiResult<Map<String, Object>> testConnection(@RequestBody Map<String, Object> body) {
        String sys = "你是测试助手，只回复“连接正常”四个字。";
        if (body.get("providerId") != null) {
            // 若测试已保存项则临时按当前激活模型测；若传了 apiKey/baseUrl/model 也支持测草稿
        }
        String out = engine.callText(sys, String.valueOf(body.getOrDefault("prompt", "你好，请回复连接正常")), 100);
        return ApiResult.ok(Map.of("ok", true, "reply", out));
    }

    @GetMapping("/prompts")
    public ApiResult<List<Map<String, Object>>> prompts() {
        return ApiResult.ok(promptService.listPrompts());
    }

    @PostMapping("/prompts")
    public ApiResult<Void> savePrompt(@RequestBody Map<String, Object> body) {
        promptService.savePromptVersion(String.valueOf(body.get("slotKey")), (String) body.get("title"), (String) body.get("content"), (String) body.get("note"));
        return ApiResult.ok();
    }

    @PostMapping("/prompts/version/{id}/activate")
    public ApiResult<Void> activatePromptVersion(@PathVariable Long id) {
        promptService.activateVersion(id);
        return ApiResult.ok();
    }

    @GetMapping("/versions/{questionId}")
    public ApiResult<List<Map<String, Object>>> versions(@PathVariable Long questionId) {
        return ApiResult.ok(aiService.versionsOf(questionId));
    }

    @GetMapping("/version/detail/{versionId}")
    public ApiResult<Map<String, Object>> versionDetail(@PathVariable Long versionId) {
        return ApiResult.ok(aiService.versionDetail(versionId));
    }

    @PostMapping("/version/{questionId}/activate/{versionId}")
    public ApiResult<Void> activateVersion(@PathVariable Long questionId, @PathVariable Long versionId) {
        aiService.activateVersion(questionId, versionId);
        return ApiResult.ok();
    }

    @PostMapping("/version/{questionId}/apply/{versionId}")
    public ApiResult<Void> applyVersion(@PathVariable Long questionId, @PathVariable Long versionId) {
        aiService.applyVersionToQuestion(questionId, versionId);
        return ApiResult.ok();
    }

    @PostMapping("/version/{questionId}")
    public ApiResult<Void> saveManualVersion(@PathVariable Long questionId, @RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) body.get("blocks");
        aiService.saveVersion(questionId, (String) body.get("label"), blocks, true);
        return ApiResult.ok();
    }

    @PostMapping("/tasks")
    public ApiResult<Map<String, Object>> createTask(@RequestBody Map<String, Object> body) {
        long qid = Long.parseLong(String.valueOf(body.get("questionId")));
        @SuppressWarnings("unchecked")
        List<String> titles = body.get("modules") != null ? ((List<Object>) body.get("modules")).stream().map(String::valueOf).toList() : null;
        return ApiResult.ok(aiService.createTask(qid, titles));
    }

    @GetMapping("/tasks")
    public ApiResult<List<Map<String, Object>>> tasks(@RequestParam(defaultValue = "50") int limit) {
        return ApiResult.ok(aiService.listTasks(limit));
    }

    @GetMapping("/tasks/{id}")
    public ApiResult<Map<String, Object>> taskDetail(@PathVariable Long id) {
        return ApiResult.ok(aiService.taskDetail(id));
    }

    @PostMapping("/tasks/{id}/retry-step")
    public ApiResult<Map<String, Object>> retryStep(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        aiService.retryStep(id, String.valueOf(body.get("stepKey")));
        return ApiResult.ok(aiService.taskDetail(id));
    }
}
