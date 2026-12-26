package com.kaoyan.studio.modules.ops;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.ai.AiVersionRepairService;
import com.kaoyan.studio.modules.study.LearningDataRepairService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 旧数据恢复与补迁接口：仅系统运维权限可调用，支持 dryRun 预演，重复执行幂等 */
@RestController
@RequestMapping("/api/ops/repair")
public class LegacyDataRepairController {
    private final AiVersionRepairService aiVersionRepairService;
    private final LearningDataRepairService learningDataRepairService;

    public LegacyDataRepairController(AiVersionRepairService aiVersionRepairService, LearningDataRepairService learningDataRepairService) {
        this.aiVersionRepairService = aiVersionRepairService;
        this.learningDataRepairService = learningDataRepairService;
    }

    private boolean resolveDryRun(Boolean queryDryRun, Map<String, Object> body) {
        if (body != null && body.containsKey("dryRun")) return Boolean.parseBoolean(String.valueOf(body.get("dryRun")));
        if (queryDryRun != null) return queryDryRun;
        return true; // 默认预演，显式传 dryRun=false 才真实写入
    }

    @PostMapping("/ai-versions")
    @PreAuthorize("hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> repairAiVersions(@RequestParam(required = false) Boolean dryRun,
                                                           @RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(aiVersionRepairService.repair(resolveDryRun(dryRun, body)));
    }

    @PostMapping("/learning")
    @PreAuthorize("hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> repairLearning(@RequestParam(required = false) Boolean dryRun,
                                                         @RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(learningDataRepairService.repair(resolveDryRun(dryRun, body)));
    }
}
