package com.kaoyan.studio.modules.study.v2;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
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
 * 学习闭环 V2 接口（方案 10.2，切片 4）：
 * 学习状态的查看/重算/AI 诊断解释/周期复评，以及已生效计划的查询。
 * 新计划的创建与确认统一走 /api/ai/v2/runs（kind=study_plan）与 /runs/{id}/confirm，
 * 不在这里另开绕过确认的写入入口。
 */
@RestController
@RequestMapping("/api/ai/v2")
@PreAuthorize("hasAuthority('study:self')")
public class LearningLoopController {

    private final MasteryService masteryService;
    private final StudyPlanService studyPlanService;
    private final AiModelGateway gateway;

    public LearningLoopController(MasteryService masteryService, StudyPlanService studyPlanService,
                                  AiModelGateway gateway) {
        this.masteryService = masteryService;
        this.studyPlanService = studyPlanService;
        this.gateway = gateway;
    }

    @GetMapping("/mastery")
    public ApiResult<?> mastery() {
        return ApiResult.ok(Map.of("items", masteryService.listStates(CurrentUser.uid()),
                "uncertaintyNote", "证据不足的知识点 masteryScore 为 null，不作精确掌握度断言"));
    }

    @PostMapping("/mastery/recompute")
    public ApiResult<?> recompute() {
        return ApiResult.ok(Map.of("items", masteryService.recomputeAndSave(CurrentUser.uid())));
    }

    @PostMapping("/mastery/diagnose")
    public ApiResult<?> diagnose(@RequestBody(required = false) Map<String, Object> body) {
        List<String> kpKeys = new ArrayList<>();
        if (body != null && body.get("kpKeys") instanceof List<?> list) {
            for (Object o : list) kpKeys.add(String.valueOf(o));
        }
        boolean useAi = body == null || !Boolean.FALSE.equals(body.get("useAi"));
        return ApiResult.ok(masteryService.diagnoseWithAi(CurrentUser.uid(), kpKeys, useAi ? gateway : null));
    }

    @PostMapping("/mastery/review")
    public ApiResult<?> review() {
        return ApiResult.ok(masteryService.review(CurrentUser.uid()));
    }

    @GetMapping("/plans")
    public ApiResult<?> plans() {
        return ApiResult.ok(Map.of("items", studyPlanService.list(CurrentUser.uid())));
    }

    @GetMapping("/plans/{id}")
    public ApiResult<?> planDetail(@PathVariable long id) {
        return ApiResult.ok(studyPlanService.detail(CurrentUser.uid(), id));
    }

    @PostMapping("/plans/{planId}/items/{itemId}/status")
    public ApiResult<?> markItem(@PathVariable long planId, @PathVariable long itemId,
                                 @RequestBody Map<String, Object> body) {
        studyPlanService.markItem(CurrentUser.uid(), planId, itemId, String.valueOf(body.get("status")));
        return ApiResult.ok(studyPlanService.detail(CurrentUser.uid(), planId));
    }
}
