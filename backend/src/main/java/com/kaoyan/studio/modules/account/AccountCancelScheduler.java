package com.kaoyan.studio.modules.account;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 注销冷静期到期的兜底清理：每小时扫一次 studio_sys_user.cancel_effective_at 已过期的账号并彻底清理。
 * 登录时另有即时判定（到期账号登录会被直接清理并拒绝），本任务负责「注销后不再登录」的那部分账号。
 */
@Component
public class AccountCancelScheduler {
    private static final Logger log = LoggerFactory.getLogger(AccountCancelScheduler.class);

    private final AccountCancelService accountCancelService;

    @Value("${kaoyan.account.cancel.purge-enabled:true}")
    private boolean enabled;

    public AccountCancelScheduler(AccountCancelService accountCancelService) {
        this.accountCancelService = accountCancelService;
    }

    @Scheduled(initialDelayString = "PT2M", fixedDelayString = "PT1H")
    public void purgeExpiredAccounts() {
        if (!enabled) return;
        try {
            int done = accountCancelService.purgeDueUsers(50);
            if (done > 0) log.info("注销冷静期到期清理完成，共清理 {} 个账号", done);
        } catch (Exception e) {
            // 定时任务异常不得影响服务运行
            log.warn("注销冷静期到期清理失败: {}", e.toString());
        }
    }
}
