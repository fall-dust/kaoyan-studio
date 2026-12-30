package com.kaoyan.studio.modules.study;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 错题复现全局进度 API（V34 取消轮次）：
 * - 进度全局一题一份（studio_drill_state），错题池 / 指定题库 / 研习卷只是选题入口
 * - 提交即锁档、每次留档在 studio_practice_attempt；重新作答只开新草稿，不改旧档；跳过可回撤
 * - 旧轮次只保留 GET 只读快照接口供「历史批次」回看，写接口已全部移除
 */
@RestController
public class DrillRoundController {
    private final DrillRoundService drillRoundService;

    public DrillRoundController(DrillRoundService drillRoundService) {
        this.drillRoundService = drillRoundService;
    }

    @GetMapping("/api/drill/candidates")
    public ApiResult<Map<String, Object>> candidates(@RequestParam(required = false) String subject,
                                                    @RequestParam(required = false, defaultValue = "POOL") String sourceType,
                                                    @RequestParam(required = false) Long sourceId) {
        return ApiResult.ok(drillRoundService.candidates(subject, sourceType, sourceId));
    }

    @GetMapping("/api/drill/items")
    public ApiResult<Map<String, Object>> items(@RequestParam Map<String, String> params) {
        return ApiResult.ok(drillRoundService.items(params));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PutMapping("/api/drill/items/{questionId}/draft")
    public ApiResult<Map<String, Object>> saveDraft(@PathVariable Long questionId, @RequestBody Map<String, Object> body) {
        Long baseAttemptId = body.get("baseAttemptId") != null ? Long.parseLong(String.valueOf(body.get("baseAttemptId"))) : null;
        return ApiResult.ok(drillRoundService.saveDraft(questionId, body.get("userAnswer") != null ? String.valueOf(body.get("userAnswer")) : "", baseAttemptId));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/reanswer")
    public ApiResult<Map<String, Object>> openReanswer(@RequestBody Map<String, Object> body) {
        List<Long> ids = body.get("questionIds") instanceof List<?> l
                ? l.stream().filter(x -> x != null).map(x -> Long.parseLong(String.valueOf(x))).collect(Collectors.toList())
                : (body.get("questionId") != null ? List.of(Long.parseLong(String.valueOf(body.get("questionId")))) : List.of());
        return ApiResult.ok(drillRoundService.openReanswer(ids));
    }

    /** 重新作答（单题）：只暂时清空作答框进入重答草稿态，提交前不改四态 */
    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/reanswer/start")
    public ApiResult<Map<String, Object>> startReanswer(@RequestBody Map<String, Object> body) {
        if (body.get("questionId") == null) throw new BizException("缺少 questionId");
        return ApiResult.ok(drillRoundService.startReanswer(Long.parseLong(String.valueOf(body.get("questionId")))));
    }

    /** 取消重新作答：只丢弃未提交的重答草稿，不改四态 */
    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/reanswer/cancel")
    public ApiResult<Map<String, Object>> cancelReanswer(@RequestBody Map<String, Object> body) {
        if (body.get("questionId") == null) throw new BizException("缺少 questionId");
        return ApiResult.ok(drillRoundService.cancelReanswer(Long.parseLong(String.valueOf(body.get("questionId")))));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/submit-grade")
    public ApiResult<Map<String, Object>> grade(@RequestBody Map<String, Object> body) {
        if (body.get("questionId") == null) throw new BizException("缺少 questionId");
        Long qid = Long.parseLong(String.valueOf(body.get("questionId")));
        return ApiResult.ok(drillRoundService.gradeGlobal(qid, body));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/submit-skip")
    public ApiResult<Map<String, Object>> skip(@RequestBody Map<String, Object> body) {
        if (body.get("questionId") == null) throw new BizException("缺少 questionId");
        Long qid = Long.parseLong(String.valueOf(body.get("questionId")));
        return ApiResult.ok(drillRoundService.skipItem(qid, body.get("userAnswer") != null ? String.valueOf(body.get("userAnswer")) : null));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/unskip")
    public ApiResult<Map<String, Object>> unskip(@RequestBody Map<String, Object> body) {
        if (body.get("questionId") == null) throw new BizException("缺少 questionId");
        return ApiResult.ok(drillRoundService.unskip(Long.parseLong(String.valueOf(body.get("questionId")))));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/reset-item")
    public ApiResult<Map<String, Object>> resetItem(@RequestBody Map<String, Object> body) {
        if (body.get("questionId") == null) throw new BizException("缺少 questionId");
        return ApiResult.ok(drillRoundService.resetLatestProjection(Long.parseLong(String.valueOf(body.get("questionId")))));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/export-pdf")
    public ApiResult<Map<String, Object>> exportPdf(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(drillRoundService.exportGlobalPdf(body != null ? body : Map.of()));
    }

    // 批次/轮次接口已下线

}
