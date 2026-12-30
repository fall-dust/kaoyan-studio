package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/tutor")
public class TutorController {
    private final TutorService tutorService;

    public TutorController(TutorService tutorService) {
        this.tutorService = tutorService;
    }

    @GetMapping("/question/{questionId}")
    public ApiResult<Map<String, Object>> overview(@PathVariable long questionId) {
        return ApiResult.ok(tutorService.overview(questionId));
    }

    @GetMapping("/versions/{versionId}")
    public ApiResult<Map<String, Object>> versionDetail(@PathVariable long versionId) {
        return ApiResult.ok(tutorService.versionDetail(versionId));
    }

    @GetMapping("/steps/{stepId}")
    public ApiResult<Map<String, Object>> stepDetail(@PathVariable long stepId) {
        return ApiResult.ok(tutorService.stepDetail(stepId));
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/question/{questionId}/generate")
    public ApiResult<Map<String, Object>> start(@PathVariable long questionId, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(tutorService.startRun(questionId, body == null ? Map.of() : body));
    }

    @PostMapping("/versions/{versionId}/activate")
    public ApiResult<Void> activate(@PathVariable long versionId) {
        tutorService.activateVersion(versionId);
        return ApiResult.ok();
    }

    @PostMapping("/versions/{versionId}/publish")
    public ApiResult<Map<String, Object>> publish(@PathVariable long versionId) {
        return ApiResult.ok(tutorService.publishToSystem(versionId));
    }

    @PostMapping("/versions/{versionId}/unpublish")
    public ApiResult<Void> unpublish(@PathVariable long versionId) {
        tutorService.unpublishSystemVersion(versionId);
        return ApiResult.ok();
    }

    @PostMapping("/runs/{runId}/cancel")
    public ApiResult<Void> cancel(@PathVariable long runId) {
        tutorService.cancelRun(runId);
        return ApiResult.ok();
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/runs/{runId}/retry")
    public ApiResult<Map<String, Object>> retry(@PathVariable long runId, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(tutorService.retryRun(runId, body == null ? Map.of() : body));
    }

    @GetMapping("/runs")
    public ApiResult<List<Map<String, Object>>> runs(@RequestParam(defaultValue = "80") int limit) {
        return ApiResult.ok(tutorService.listRuns(limit));
    }

    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/batch")
    public ApiResult<Map<String, Object>> startBatch(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(tutorService.startBatch(body == null ? Map.of() : body));
    }

    @GetMapping("/batch/{batchId}")
    public ApiResult<Map<String, Object>> batchDetail(@PathVariable long batchId) {
        return ApiResult.ok(tutorService.getBatch(batchId));
    }

    @GetMapping("/batches")
    public ApiResult<List<Map<String, Object>>> batches(@RequestParam(defaultValue = "10") int limit) {
        return ApiResult.ok(tutorService.listBatches(limit));
    }

    @PostMapping("/batch/{batchId}/cancel")
    public ApiResult<Map<String, Object>> cancelBatch(@PathVariable long batchId) {
        return ApiResult.ok(tutorService.cancelBatch(batchId));
    }
}
