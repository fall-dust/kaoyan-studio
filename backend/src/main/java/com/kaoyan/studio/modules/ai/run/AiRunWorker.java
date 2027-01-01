package com.kaoyan.studio.modules.ai.run;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 通用 AI 运行 Worker：按数据库租约认领过期运行并恢复执行。
 *
 * <p>默认开启（{@code kaoyan.ai.run.worker.enabled=true}），确保实例崩溃后未完成 run 能自动被接管；
 * 需要停用时显式配置 {@code false} / 环境变量 {@code KAOYAN_AI_RUN_WORKER_ENABLED=false}。
 * 不依赖 runningIds 等单 JVM 集合做全站互斥，多实例靠租约与 schemaVersion 门禁协调。</p>
 */
@Component
public class AiRunWorker {

    private final AiRunService runs;
    private final boolean enabled;
    private final int batchSize;

    public AiRunWorker(AiRunService runs,
                       @Value("${kaoyan.ai.run.worker.enabled:true}") boolean enabled,
                       @Value("${kaoyan.ai.run.worker.batch-size:5}") int batchSize) {
        this.runs = runs;
        this.enabled = enabled;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${kaoyan.ai.run.worker.interval-ms:15000}", initialDelayString = "${kaoyan.ai.run.worker.initial-delay-ms:5000}")
    public void tick() {
        if (!enabled) return;
        try {
            runs.reclaimExpired(batchSize);
        } catch (Exception ignored) {
            // 单个恢复失败不应中断后续调度；失败运行保留在租约集合里等待下轮
        }
    }
}
