package com.kaoyan.studio.modules.kb.v2;

import com.kaoyan.studio.modules.kb.KbService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 知识库启动自愈（切片 20）：
 * ① 恢复上次退出时卡在 PARSING 的上传文档，并自动重试修复前因 OCR 缺失而失败的扫描 PDF；
 * ② 把历史上未物化正文或未进入 V2 向量索引的业务自动索引（题目/笔记/学习画像）重新渲染并入队重建。
 * 全部异常吞掉只记日志，不阻断应用启动。
 */
@Component
public class KbIndexStartupReconciler {
    private static final Logger log = LoggerFactory.getLogger(KbIndexStartupReconciler.class);

    private final KbService kbService;
    private final KbBusinessSourceService business;

    public KbIndexStartupReconciler(KbService kbService, KbBusinessSourceService business) {
        this.kbService = kbService;
        this.business = business;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            int resumed = kbService.recoverStaleParsingOnStartup();
            if (resumed > 0) log.info("知识库启动恢复：重新入队解析 {} 篇", resumed);
        } catch (Exception e) {
            log.warn("知识库解析任务启动恢复失败：{}", e.toString());
        }
        try {
            var events = business.reconcileMissingBusinessDocs();
            if (!events.isEmpty()) log.info("知识库启动对账：业务自动索引重建入队 {} 条事件", events.size());
        } catch (Exception e) {
            log.warn("知识库业务索引启动对账失败：{}", e.toString());
        }
    }
}
