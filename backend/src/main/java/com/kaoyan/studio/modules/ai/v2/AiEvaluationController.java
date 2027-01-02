package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 离线评测接口（方案 14.2）：客观判分一致性与能力执行安全评测。
 */
@RestController
@RequestMapping("/api/ai/v2/evaluations")
@PreAuthorize("hasAnyAuthority('ai:use','study:self')")
public class AiEvaluationController {

    private final AiEvaluationService evals;
    private final AiOfflineSuiteService suite;

    public AiEvaluationController(AiEvaluationService evals, AiOfflineSuiteService suite) {
        this.evals = evals;
        this.suite = suite;
    }

    @PostMapping
    public ApiResult<?> run(@RequestBody(required = false) Map<String, Object> body) {
        String kind = body == null || body.get("kind") == null ? "OBJECTIVE_GRADING" : String.valueOf(body.get("kind")).trim();
        if ("OFFLINE_SUITE".equals(kind)) return ApiResult.ok(suite.runAll(CurrentUser.uid()));
        if ("CAPABILITY_SAFETY".equals(kind)) return ApiResult.ok(evals.runCapabilitySafety(CurrentUser.uid()));
        if ("OBJECTIVE_GRADING".equals(kind)) {
            List<Map<String, Object>> cases = new ArrayList<>();
            if (body != null && body.get("cases") instanceof List<?> list) {
                for (Object o : list) if (o instanceof Map<?, ?> m) {
                    Map<String, Object> cm = new java.util.LinkedHashMap<>();
                    m.forEach((k, v) -> cm.put(String.valueOf(k), v));
                    cases.add(cm);
                }
            }
            return ApiResult.ok(evals.runObjectiveGrading(CurrentUser.uid(), cases));
        }
        throw new BizException(400, "未支持的评测类型：" + kind + "（支持 OBJECTIVE_GRADING / CAPABILITY_SAFETY / OFFLINE_SUITE）");
    }

    @GetMapping
    public ApiResult<?> list() {
        return ApiResult.ok(Map.of("items", evals.list(CurrentUser.uid())));
    }

    @GetMapping("/{id}")
    public ApiResult<?> detail(@PathVariable long id) {
        return ApiResult.ok(evals.detail(CurrentUser.uid(), id));
    }
}
