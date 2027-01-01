package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用 AI 运行 V2 接口（方案 11.1）。
 *
 * <p>浏览器拿不到通用「任意模型代理」：只能创建注册场景的运行，
 * 模型调用绑定用途 COPILOT 与归属者权限。写操作的确认也必须回到本运行，
 * 避免前端绕过运行直接执行造成事实分叉。</p>
 */
@RestController
@RequestMapping("/api/ai/v2/runs")
@PreAuthorize("hasAuthority('ai:use')")
public class AiRunController {

    private final AiRunService runs;

    public AiRunController(AiRunService runs) {
        this.runs = runs;
    }

    /** 创建 AI 运行：202 + runId 与当前状态。 */
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResult<?> create(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(runs.create(CurrentUser.uid(), authorities(),
                str(body.get("kind")), str(body.get("intent")), str(body.get("title")),
                contextOf(body), str(body.get("idempotencyKey")), true).toMap());
    }

    @GetMapping("/{id}")
    public ApiResult<?> detail(@PathVariable long id) {
        return ApiResult.ok(runs.detail(CurrentUser.uid(), id));
    }

    /** 增量事件订阅与断线恢复：since 为上一批最后一条事件 id。 */
    @GetMapping("/{id}/events")
    public ApiResult<?> events(@PathVariable long id, @RequestParam(defaultValue = "0") long since) {
        return ApiResult.ok(runs.events(CurrentUser.uid(), id, since));
    }

    /** 用户对待确认写步骤确认：换令牌并继续推进（模型不能代替用户调用）。 */
    @PostMapping("/{id}/confirm")
    public ApiResult<?> confirm(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        String argsHash = body == null ? null : str(body.get("argsHash"));
        return ApiResult.ok(runs.confirm(CurrentUser.uid(), authorities(), id, argsHash, true));
    }

    @PostMapping("/{id}/cancel")
    public ApiResult<?> cancel(@PathVariable long id) {
        return ApiResult.ok(runs.cancel(CurrentUser.uid(), id).toMap());
    }

    @PostMapping("/{id}/retry")
    public ApiResult<?> retry(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        boolean allowUnknown = body != null && Boolean.parseBoolean(String.valueOf(body.get("allowUnknownRetry")));
        return ApiResult.ok(runs.retry(CurrentUser.uid(), authorities(), id, true, allowUnknown).toMap());
    }

    private Collection<String> authorities() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return List.of();
        return auth.getAuthorities().stream().map(a -> a.getAuthority()).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> contextOf(Map<String, Object> body) {
        return body.get("context") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
