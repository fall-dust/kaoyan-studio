package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 切片 1 的 V2 行动接口（方案 11.1）。
 *
 * <p>旧 /api/ai/actions/* 由 V1 适配器原样保留一个迁移窗口；V2 不再接受 confirmed 布尔量，
 * 一律走 intentId + confirmationToken + argsHash + idempotencyKey。</p>
 */
@RestController
@RequestMapping("/api/ai/v2/actions")
@PreAuthorize("hasAuthority('ai:use')")
public class AiActionV2Controller {

    private final ActionIntentService intents;

    public AiActionV2Controller(ActionIntentService intents) {
        this.intents = intents;
    }

    /** 预演并冻结意图：L0/L1 直接返回服务端签发的令牌，L2/L3 需先调 /confirm。 */
    @PostMapping("/preview")
    public ApiResult<?> preview(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(intents.preview(CurrentUser.uid(), authorities(), str(body.get("key")),
                argsOf(body), longOrNull(body.get("sessionId")), str(body.get("idempotencyKey"))).toMap());
    }

    /** 用户确认动作换取短期一次性令牌；模型不能调用此端点设置 confirmed。 */
    @PostMapping("/confirm")
    public ApiResult<?> confirm(@RequestBody Map<String, Object> body) {
        Long id = longOrNull(body.get("intentId"));
        if (id == null) throw new com.kaoyan.studio.common.BizException(400, "缺少 intentId");
        return ApiResult.ok(intents.confirm(CurrentUser.uid(), authorities(), id, str(body.get("argsHash"))).toMap());
    }

    /** 执行：重检权限/令牌/参数哈希/过期/幂等键，返回统一结果枚举。 */
    @PostMapping("/execute")
    public ApiResult<?> execute(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(intents.execute(CurrentUser.uid(), authorities(),
                longOrNull(body.get("intentId")), str(body.get("confirmationToken")), argsOf(body),
                str(body.get("idempotencyKey")), longOrNull(body.get("sessionId"))).toMap());
    }

    /** 响应丢失后查询真实状态，不重复提交。 */
    @GetMapping("/intents/{id}")
    public ApiResult<?> inspect(@PathVariable long id) {
        return ApiResult.ok(intents.inspect(CurrentUser.uid(), id));
    }

    private Collection<String> authorities() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return List.of();
        return auth.getAuthorities().stream().map(a -> a.getAuthority()).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> argsOf(Map<String, Object> body) {
        return body.get("args") instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }

    private static Long longOrNull(Object o) {
        if (o == null) return null;
        try {
            return Long.valueOf(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
