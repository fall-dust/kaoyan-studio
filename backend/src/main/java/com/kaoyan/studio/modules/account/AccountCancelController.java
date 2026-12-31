package com.kaoyan.studio.modules.account;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 本人账号注销入口（登录后可用）：查看注销进度、提交申请、冷静期内撤销。
 * 管理员侧的「立即注销」与冷静期配置在 RbacController（/api/users/...）中。
 */
@RestController
@RequestMapping("/api/account/cancel")
public class AccountCancelController {
    private final AccountCancelService accountCancelService;

    public AccountCancelController(AccountCancelService accountCancelService) {
        this.accountCancelService = accountCancelService;
    }

    @GetMapping
    public ApiResult<Map<String, Object>> status() {
        return ApiResult.ok(accountCancelService.statusOf(CurrentUser.uid()));
    }

    /** 提交注销申请：需再次输入登录密码确认；冷静期为 0 时当场彻底清理并返回 purged=true。 */
    @PostMapping
    public ApiResult<Map<String, Object>> request(@RequestBody(required = false) Map<String, Object> body) {
        Object pwd = body == null ? null : body.get("password");
        return ApiResult.ok(accountCancelService.requestCancel(CurrentUser.uid(), pwd == null ? null : String.valueOf(pwd)));
    }

    /** 冷静期内撤销注销申请（幂等）。 */
    @PostMapping("/revoke")
    public ApiResult<Map<String, Object>> revoke() {
        return ApiResult.ok(accountCancelService.revokeCancel(CurrentUser.uid()));
    }
}
