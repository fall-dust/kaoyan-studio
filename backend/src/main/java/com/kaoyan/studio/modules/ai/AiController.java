package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.ai.entity.AiProvider;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai")
public class AiController {
    private final AiService aiService;
    private final PromptService promptService;

    public AiController(AiService aiService, PromptService promptService, AiEngine engine) {
        this.aiService = aiService;
        this.promptService = promptService;
    }

    @GetMapping("/providers")
    public ApiResult<List<AiProvider>> providers() {
        return ApiResult.ok(aiService.listProviders());
    }

    @PostMapping("/providers")
    @PreAuthorize("hasAuthority('ai:admin')")
    public ApiResult<AiProvider> createProvider(@RequestBody AiProvider body) {
        body.setId(null);
        return ApiResult.ok(aiService.saveProvider(body));
    }

    @PutMapping("/providers/{id}")
    @PreAuthorize("hasAuthority('ai:admin')")
    public ApiResult<AiProvider> updateProvider(@PathVariable Long id, @RequestBody AiProvider body) {
        body.setId(id);
        return ApiResult.ok(aiService.saveProvider(body));
    }

    @DeleteMapping("/providers/{id}")
    @PreAuthorize("hasAuthority('ai:admin')")
    public ApiResult<Void> deleteProvider(@PathVariable Long id) {
        aiService.deleteProvider(id);
        return ApiResult.ok();
    }

    @PostMapping("/providers/{id}/activate")
    @PreAuthorize("hasAuthority('ai:admin')")
    public ApiResult<Void> activateProvider(@PathVariable Long id) {
        aiService.activateProvider(id);
        return ApiResult.ok();
    }

    @PostMapping("/providers/{id}/toggle")
    @PreAuthorize("hasAuthority('ai:admin')")
    public ApiResult<Void> toggleProvider(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        aiService.toggleProvider(id, Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
        return ApiResult.ok();
    }

    @PostMapping("/providers/test")
    @PreAuthorize("hasAuthority('ai:admin')")
    public ApiResult<Map<String, Object>> testConnection(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(aiService.testProvider(body == null ? Map.of() : body));
    }

    @GetMapping("/prompts")
    public ApiResult<List<Map<String, Object>>> prompts() {
        return ApiResult.ok(promptService.listPrompts());
    }

    @PostMapping("/prompts")
    @PreAuthorize("hasAuthority('ai:admin')")
    public ApiResult<Void> savePrompt(@RequestBody Map<String, Object> body) {
        promptService.savePromptVersion(String.valueOf(body.get("slotKey")), (String) body.get("title"), (String) body.get("content"), (String) body.get("note"));
        return ApiResult.ok();
    }

    @PostMapping("/prompts/version/{id}/activate")
    @PreAuthorize("hasAuthority('ai:admin')")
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
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Void> activateVersion(@PathVariable Long questionId, @PathVariable Long versionId) {
        aiService.activateVersion(questionId, versionId);
        return ApiResult.ok();
    }

    @PostMapping("/version/{questionId}/apply/{versionId}")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> applyVersion(@PathVariable Long questionId, @PathVariable Long versionId,
                                                       @RequestBody(required = false) Map<String, Object> body) {
        List<Integer> indices = null;
        if (body != null && body.get("indices") instanceof List<?> rawList) {
            indices = new ArrayList<>();
            for (Object o : rawList) if (o != null) indices.add(Integer.valueOf(String.valueOf(o)));
        }
        boolean syncAnalysis = body == null || body.get("syncAnalysis") == null
                ? (indices == null) : Boolean.parseBoolean(String.valueOf(body.get("syncAnalysis")));
        boolean setActive = body == null || body.get("setActive") == null || Boolean.parseBoolean(String.valueOf(body.get("setActive")));
        return ApiResult.ok(aiService.applyVersionToQuestion(questionId, versionId, indices, syncAnalysis, setActive));
    }

    @PostMapping("/version/{questionId}")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Void> saveManualVersion(@PathVariable Long questionId, @RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) body.get("blocks");
        aiService.saveVersion(questionId, (String) body.get("label"), blocks, true);
        return ApiResult.ok();
    }

    @DeleteMapping("/version/detail/{versionId}")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> deleteVersion(@PathVariable Long versionId) {
        return ApiResult.ok(aiService.deleteVersion(versionId));
    }

    @PostMapping("/tasks")
    @PreAuthorize("hasAuthority('content:write')")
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
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> retryStep(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        aiService.retryStep(id, String.valueOf(body.get("stepKey")));
        return ApiResult.ok(aiService.taskDetail(id));
    }

    @PostMapping("/tasks/{id}/cancel")
    @PreAuthorize("hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> cancelTask(@PathVariable Long id) {
        return ApiResult.ok(aiService.cancelTask(id));
    }

    @DeleteMapping("/tasks/{id}")
    @PreAuthorize("hasAuthority('ai:use')")
    public ApiResult<Void> deleteTask(@PathVariable Long id) {
        aiService.deleteTask(id);
        return ApiResult.ok();
    }
}
