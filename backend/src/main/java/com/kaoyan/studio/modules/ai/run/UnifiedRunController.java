package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 统一运行契约接口（方案 7.1 RunHandle）：
 * 同一组查询/取消/重试入口覆盖通用 AI 运行、单题/批量精讲与每日一句后台任务。
 * 业务事实源仍归各自表，取消/重试动作转发原 Service / 任务中心。
 */
@RestController
@RequestMapping("/api/ai/v2/run-handles")
@PreAuthorize("hasAnyAuthority('ai:use','study:self')")
public class UnifiedRunController {

    private final UnifiedRunService runs;

    public UnifiedRunController(UnifiedRunService runs) {
        this.runs = runs;
    }

    @GetMapping("/{kind}/{id}")
    public ApiResult<?> get(@PathVariable String kind, @PathVariable String id) {
        return ApiResult.ok(runs.get(CurrentUser.uid(), kind, id, authorities()));
    }

    @PostMapping("/{kind}/{id}/cancel")
    public ApiResult<?> cancel(@PathVariable String kind, @PathVariable String id) {
        return ApiResult.ok(runs.cancel(CurrentUser.uid(), kind, id, authorities()));
    }

    @PostMapping("/{kind}/{id}/retry")
    public ApiResult<?> retry(@PathVariable String kind, @PathVariable String id,
                              @RequestBody(required = false) Map<String, Object> body) {
        boolean allowUnknown = body != null && Boolean.TRUE.equals(body.get("allowUnknownRetry"));
        return ApiResult.ok(runs.retry(CurrentUser.uid(), kind, id, authorities(), allowUnknown));
    }

    private List<String> authorities() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return List.of();
        return auth.getAuthorities().stream().map(a -> a.getAuthority()).toList();
    }
}
