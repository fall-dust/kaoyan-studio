package com.kaoyan.studio.modules.ai;

import org.springframework.stereotype.Component;

/** 解耦引用：由 AiService 提供当前激活提供商配置（Spring 单例注入） */
@Component
public class AiServiceProviderHolder {
    private AiService aiService;

    public void setAiService(AiService aiService) {
        this.aiService = aiService;
    }

    public AiEngine.ProviderConfig activeProvider() {
        return aiService.activeProvider();
    }

    /** 后台线程（无 SecurityContext）按用户显式取激活模型，避免后台任务拿不到请求线程的登录态。 */
    public AiEngine.ProviderConfig activeProviderForUid(String uid) {
        return uid == null || uid.isBlank() ? aiService.activeProvider() : aiService.activeProviderForUid(uid);
    }

    /** 按用户与提供商名称取启用的私有配置（模型灰度切换用；找不到返回 null）。 */
    public AiEngine.ProviderConfig providerForUidByName(String uid, String providerName) {
        return aiService.providerForUidByName(uid, providerName);
    }
}
