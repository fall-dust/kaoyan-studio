package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 统一追踪查询接口：traceId / sessionId（判卷批次）/ tutorRunId（精讲）/ runId（通用 AI 运行）四选一。
 */
@RestController
@RequestMapping("/api/ai/v2/traces")
@PreAuthorize("hasAnyAuthority('ai:use','study:self')")
public class AiTraceController {

    private final AiTraceService traces;

    public AiTraceController(AiTraceService traces) {
        this.traces = traces;
    }

    @GetMapping
    public ApiResult<?> query(@RequestParam(required = false) String traceId,
                              @RequestParam(required = false) Long sessionId,
                              @RequestParam(required = false) Long tutorRunId,
                              @RequestParam(required = false) Long runId) {
        int count = (traceId != null && !traceId.isBlank() ? 1 : 0) + (sessionId != null ? 1 : 0)
                + (tutorRunId != null ? 1 : 0) + (runId != null ? 1 : 0);
        if (count != 1) throw new BizException(400, "请且仅传入 traceId / sessionId / tutorRunId / runId 其中一个查询参数");
        String uid = CurrentUser.uid();
        if (traceId != null && !traceId.isBlank()) return ApiResult.ok(traces.byTraceId(uid, traceId.trim()));
        if (sessionId != null) return ApiResult.ok(traces.bySession(uid, sessionId));
        if (tutorRunId != null) return ApiResult.ok(traces.byTutorRun(uid, tutorRunId));
        return ApiResult.ok(traces.byAiRun(uid, runId));
    }
}
