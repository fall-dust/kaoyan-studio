package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.modules.ops.WorkerStatusService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通用 AI 运行 Worker：按数据库租约认领过期运行并恢复执行。
 *
 * <p>默认开启（{@code kaoyan.ai.run.worker.enabled=true}），确保实例崩溃后未完成 run 能自动被接管；
 * 需要停用时显式配置 {@code false} / 环境变量 {@code KAOYAN_AI_RUN_WORKER_ENABLED=false}。
 * 不依赖 runningIds 等单 JVM 集合做全站互斥，多实例靠租约与 schemaVersion 门禁协调。</p>
 *
 * <p>每轮调度向 {@link WorkerStatusService} 上报心跳与结果（异常仍被吞掉不影响下轮调度）；
 * 状态服务缺省注入，手工构造的单元测试无需改动构造器。</p>
 */
@Component
public class AiRunWorker {

    private final AiRunService runs;
    private final boolean enabled;
    private final int batchSize;
    private WorkerStatusService workerStatus;

    public AiRunWorker(AiRunService runs,
                       @Value("${kaoyan.ai.run.worker.enabled:true}") boolean enabled,
                       @Value("${kaoyan.ai.run.worker.batch-size:5}") int batchSize) {
        this.runs = runs;
        this.enabled = enabled;
        this.batchSize = batchSize;
    }

    @Autowired(required = false)
    public void setWorkerStatusService(WorkerStatusService workerStatus) {
        this.workerStatus = workerStatus;
    }

    @Scheduled(fixedDelayString = "${kaoyan.ai.run.worker.interval-ms:15000}", initialDelayString = "${kaoyan.ai.run.worker.initial-delay-ms:5000}")
    public void tick() {
        long startedAt = System.nanoTime();
        if (!enabled) {
            reportHeartbeat("DISABLED", startedAt, Map.of(), null);
            return;
        }
        try {
            int reclaimed = runs.reclaimExpired(batchSize);
            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("reclaimed", reclaimed);
            metrics.put("batchSize", batchSize);
            reportHeartbeat("SUCCESS", startedAt, metrics, null);
        } catch (Exception e) {
            // 单个恢复失败不应中断后续调度；失败运行保留在租约集合里等待下轮
            String err = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            reportHeartbeat("ERROR", startedAt, Map.of("batchSize", batchSize), err);
        }
    }

    private void reportHeartbeat(String outcome, long startedAt, Map<String, Object> metrics, String error) {
        if (workerStatus == null) return;
        try {
            String instanceId = runs.workerId();
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
            workerStatus.heartbeat(WorkerStatusService.TYPE_AI_RUN,
                    instanceId == null || instanceId.isBlank() ? "ai-run" : instanceId,
                    enabled, outcome, elapsedMs, metrics, error);
        } catch (Exception ignored) {
            // 观测失败绝不能影响 Worker 调度
        }
    }
}
