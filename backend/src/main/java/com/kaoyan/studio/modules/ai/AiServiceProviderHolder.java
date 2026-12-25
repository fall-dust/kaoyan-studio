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
}
