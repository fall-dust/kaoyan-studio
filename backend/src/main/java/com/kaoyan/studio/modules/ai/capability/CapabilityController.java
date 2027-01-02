package com.kaoyan.studio.modules.ai.capability;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.ai.MemoryService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 能力与记忆接口：
 * - GET  /api/ai/capabilities  当前账号可调用的能力清单（无权能力不出现）
 * - POST /api/ai/actions/preview   只算影响面（确认卡）
 * - POST /api/ai/actions/execute   真正执行（L2/L3 必须带 confirmed=true）
 * - GET  /api/ai/actions/logs      本人 AI 操作审计
 * - 记忆管理：/api/ai/memory*
 * 与界面操作同构：能力执行器内部仍走业务 Service 的权限与归属校验。
 */
@RestController
@RequestMapping("/api/ai")
@PreAuthorize("hasAuthority('ai:use')")
public class CapabilityController {

    private final CapabilityRegistry registry;
    private final CapabilityExecutor executor;
    private final MemoryService memoryService;

    public CapabilityController(CapabilityRegistry registry, CapabilityExecutor executor, MemoryService memoryService) {
        this.registry = registry;
        this.executor = executor;
        this.memoryService = memoryService;
    }

    @GetMapping("/capabilities")
    public ApiResult<?> capabilities() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        List<String> codes = auth == null ? List.of()
                : auth.getAuthorities().stream().map(a -> a.getAuthority()).toList();
        List<Map<String, Object>> items = registry.listFor(codes).stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", c.key());
            m.put("version", c.version());
            m.put("title", c.title());
            m.put("desc", c.desc());
            m.put("risk", c.risk());
            m.put("riskLevel", c.riskLevel());
            m.put("perms", c.perms());
            m.put("ownership", c.ownership());
            m.put("sideEffect", c.sideEffect());
            m.put("idempotencyScope", c.idempotencyScope());
            m.put("timeoutMs", c.timeoutMs());
            m.put("auditPolicy", c.auditPolicy());
            m.put("params", c.params());
            m.put("jsonSchema", c.jsonSchema());
            if (c.resultSchema() != null) m.put("resultSchema", c.resultSchema());
            m.put("hasPostcondition", c.postcondition() != null);
            m.put("hasCompensator", c.compensator() != null);
            m.put("needConfirm", c.needConfirm());
            return m;
        }).toList();
        return ApiResult.ok(items);
    }

    @PostMapping("/actions/preview")
    public ApiResult<?> preview(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(executor.preview(String.valueOf(body.get("key")), argsOf(body)));
    }

    @PostMapping("/actions/execute")
    public ApiResult<?> execute(@RequestBody Map<String, Object> body) {
        boolean confirmed = Boolean.TRUE.equals(body.get("confirmed"))
                || "true".equalsIgnoreCase(String.valueOf(body.get("confirmed")));
        Long sessionId = body.get("sessionId") == null ? null : Long.valueOf(String.valueOf(body.get("sessionId")));
        return ApiResult.ok(executor.execute(String.valueOf(body.get("key")), argsOf(body), sessionId, confirmed).toMap());
    }

    @GetMapping("/actions/logs")
    public ApiResult<?> logs(@RequestParam(defaultValue = "50") int limit) {
        return ApiResult.ok(executor.logs(limit));
    }

    // ==================== 个人 AI 记忆 ====================

    @GetMapping("/memory")
    @PreAuthorize("hasAuthority('ai:memory')")
    public ApiResult<?> memoryList(@RequestParam(defaultValue = "false") boolean includeInvalid) {
        return ApiResult.ok(memoryService.list(includeInvalid));
    }

    @PostMapping("/memory")
    @PreAuthorize("hasAuthority('ai:memory')")
    public ApiResult<?> memoryCreate(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(memoryService.remember(body));
    }

    @PutMapping("/memory/{id}")
    @PreAuthorize("hasAuthority('ai:memory')")
    public ApiResult<?> memoryUpdate(@PathVariable long id, @RequestBody Map<String, Object> body) {
        memoryService.update(id, body);
        return ApiResult.ok();
    }

    @DeleteMapping("/memory/{id}")
    @PreAuthorize("hasAuthority('ai:memory')")
    public ApiResult<?> memoryDelete(@PathVariable long id) {
        memoryService.forget(id);
        return ApiResult.ok();
    }

    @PostMapping("/memory/{id}/pause")
    @PreAuthorize("hasAuthority('ai:memory')")
    public ApiResult<?> memoryPause(@PathVariable long id, @RequestBody Map<String, Object> body) {
        memoryService.pause(id, Boolean.TRUE.equals(body.get("paused")) || "true".equalsIgnoreCase(String.valueOf(body.get("paused"))));
        return ApiResult.ok();
    }

    /** 确认候选记忆：AI 受控提取的记忆必须本人确认后才进入模型上下文。 */
    @PostMapping("/memory/{id}/confirm")
    @PreAuthorize("hasAuthority('ai:memory')")
    public ApiResult<?> memoryConfirm(@PathVariable long id) {
        return ApiResult.ok(memoryService.confirm(id));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> argsOf(Map<String, Object> body) {
        return body.get("args") instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }
}
