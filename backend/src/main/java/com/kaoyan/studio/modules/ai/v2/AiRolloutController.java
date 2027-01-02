package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 灰度发布与回滚管理接口（切片 17，方案 14.3）：仅系统管理员。
 * - GET  /api/ai/v2/rollout                       全部维度版本盘点
 * - POST /api/ai/v2/rollout/prompt/{slotKey}/canary    开启/调整提示词金丝雀 {versionId, percent, canaryUids}
 * - POST /api/ai/v2/rollout/prompt/{slotKey}/stop      停止金丝雀
 * - POST /api/ai/v2/rollout/prompt/{slotKey}/switch    切换激活指针 {versionId, action: PROMOTE|ROLLBACK}
 */
@RestController
@RequestMapping("/api/ai/v2/rollout")
@PreAuthorize("hasAuthority('system:admin')")
public class AiRolloutController {

    private final AiRolloutService rollout;
    private final JdbcTemplate jdbc;

    public AiRolloutController(AiRolloutService rollout, JdbcTemplate jdbc) {
        this.rollout = rollout;
        this.jdbc = jdbc;
    }

    @GetMapping
    public ApiResult<?> overview() {
        return ApiResult.ok(rollout.overview());
    }

    @PostMapping("/prompt/{slotKey}/canary")
    public ApiResult<?> canary(@PathVariable String slotKey, @RequestBody Map<String, Object> body) {
        Long versionId = body.get("versionId") instanceof Number n ? n.longValue()
                : body.get("versionId") == null ? null : Long.parseLong(String.valueOf(body.get("versionId")));
        Integer percent = body.get("percent") instanceof Number n ? n.intValue()
                : body.get("percent") == null ? null : Integer.parseInt(String.valueOf(body.get("percent")));
        List<String> uids = body.get("canaryUids") instanceof List<?> l
                ? l.stream().map(String::valueOf).toList() : List.of();
        return ApiResult.ok(rollout.startPromptCanary(slotKey, versionId, percent, uids, operatorUid()));
    }

    @PostMapping("/prompt/{slotKey}/stop")
    public ApiResult<?> stop(@PathVariable String slotKey) {
        return ApiResult.ok(rollout.stopPromptCanary(slotKey));
    }

    @PostMapping("/prompt/{slotKey}/switch")
    public ApiResult<?> switchPointer(@PathVariable String slotKey, @RequestBody Map<String, Object> body) {
        Long versionId = body.get("versionId") instanceof Number n ? n.longValue()
                : body.get("versionId") == null ? null : Long.parseLong(String.valueOf(body.get("versionId")));
        String action = body.get("action") == null ? "SWITCH" : String.valueOf(body.get("action")).trim().toUpperCase();
        return ApiResult.ok(rollout.switchPromptPointer(slotKey, versionId, action, operatorUid()));
    }

    private String operatorUid() {
        var p = com.kaoyan.studio.common.CurrentUser.principalOrNull();
        return p == null ? null : p.getUid();
    }
}
