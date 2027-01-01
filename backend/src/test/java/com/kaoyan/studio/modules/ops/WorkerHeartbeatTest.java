package com.kaoyan.studio.modules.ops;

import com.kaoyan.studio.modules.ai.run.AiRunService;
import com.kaoyan.studio.modules.ai.run.AiRunWorker;
import com.kaoyan.studio.modules.kb.v2.KbIndexWorker;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 切片 12：两个后台 Worker 每轮调度都上报真实结果（不伪报成功）。
 *
 * <p>锁定：AI 运行 Worker 上报 reclaimed/batchSize 与异常摘要；知识索引 Worker 上报
 * drained/claimed/activated/degraded/failed，degraded/failed &gt; 0 记为 PARTIAL；
 * 关闭开关记 DISABLED 且不执行业务；状态服务自身抛错绝不影响 Worker 继续调度。</p>
 */
class WorkerHeartbeatTest {

    @Test
    void aiRunWorkerReportsSuccessMetricsWithLeaseOwnerAsInstanceId() {
        WorkerStatusService status = mock(WorkerStatusService.class);
        AiRunService runs = mock(AiRunService.class);
        when(runs.workerId()).thenReturn("ai-run-abcd1234");
        when(runs.reclaimExpired(5)).thenReturn(3);
        AiRunWorker worker = new AiRunWorker(runs, true, 5);
        worker.setWorkerStatusService(status);

        worker.tick();

        verify(status).heartbeat(eq(WorkerStatusService.TYPE_AI_RUN), eq("ai-run-abcd1234"), eq(true),
                eq("SUCCESS"), anyLong(), argThat(m ->
                        ((Number) m.get("reclaimed")).intValue() == 3
                                && ((Number) m.get("batchSize")).intValue() == 5), isNull());
    }

    @Test
    void aiRunWorkerReportsErrorAndStillSwallowsFailure() {
        WorkerStatusService status = mock(WorkerStatusService.class);
        AiRunService runs = mock(AiRunService.class);
        when(runs.workerId()).thenReturn("ai-run-abcd1234");
        when(runs.reclaimExpired(5)).thenThrow(new RuntimeException("租约表锁等待超时"));
        AiRunWorker worker = new AiRunWorker(runs, true, 5);
        worker.setWorkerStatusService(status);

        assertDoesNotThrow(worker::tick);

        verify(status).heartbeat(eq(WorkerStatusService.TYPE_AI_RUN), eq("ai-run-abcd1234"), eq(true),
                eq("ERROR"), anyLong(), argThat(m -> ((Number) m.get("batchSize")).intValue() == 5),
                eq("租约表锁等待超时"));
        verify(runs).reclaimExpired(5);
    }

    @Test
    void aiRunWorkerDisabledReportsDisabledWithoutTouchingRecovery() {
        WorkerStatusService status = mock(WorkerStatusService.class);
        AiRunService runs = mock(AiRunService.class);
        when(runs.workerId()).thenReturn("ai-run-abcd1234");
        AiRunWorker worker = new AiRunWorker(runs, false, 5);
        worker.setWorkerStatusService(status);

        worker.tick();

        verify(status).heartbeat(eq(WorkerStatusService.TYPE_AI_RUN), eq("ai-run-abcd1234"), eq(false),
                eq("DISABLED"), anyLong(), argThat(Map::isEmpty), isNull());
        verify(runs, never()).reclaimExpired(anyInt());
    }

    @Test
    void aiRunWorkerSurvivesHeartbeatReporterFailure() {
        WorkerStatusService status = mock(WorkerStatusService.class);
        doThrow(new RuntimeException("status db down")).when(status)
                .heartbeat(anyString(), anyString(), anyBoolean(), anyString(), anyLong(), anyMap(), any());
        AiRunService runs = mock(AiRunService.class);
        when(runs.workerId()).thenReturn("ai-run-abcd1234");
        when(runs.reclaimExpired(5)).thenReturn(1);
        AiRunWorker worker = new AiRunWorker(runs, true, 5);
        worker.setWorkerStatusService(status);

        assertDoesNotThrow(worker::tick);
        assertDoesNotThrow(worker::tick);
        verify(runs, times(2)).reclaimExpired(5);
    }

    @Test
    void kbIndexWorkerReportsSuccessAndPartialReports() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        KbIndexWorker worker = new KbIndexWorker(null, null, null, null, null, null) {
            @Override
            public KbIndexWorker.Report tick() {
                calls.incrementAndGet();
                return new KbIndexWorker.Report(2, 1, 1, 0, 0);
            }
        };
        setScheduledEnabled(worker, true);
        WorkerStatusService status = mock(WorkerStatusService.class);
        worker.setWorkerStatusService(status);

        worker.scheduledTick();

        verify(status).heartbeat(eq(WorkerStatusService.TYPE_KB_INDEX), eq(worker.workerId()), eq(true),
                eq("SUCCESS"), anyLong(), argThat(m ->
                        ((Number) m.get("drained")).intValue() == 2
                                && ((Number) m.get("claimed")).intValue() == 1
                                && ((Number) m.get("activated")).intValue() == 1), isNull());
        assertEquals(1, calls.get());

        WorkerStatusService partialStatus = mock(WorkerStatusService.class);
        KbIndexWorker partial = new KbIndexWorker(null, null, null, null, null, null) {
            @Override
            public KbIndexWorker.Report tick() {
                return new KbIndexWorker.Report(0, 2, 1, 1, 1);
            }
        };
        setScheduledEnabled(partial, true);
        partial.setWorkerStatusService(partialStatus);
        partial.scheduledTick();
        verify(partialStatus).heartbeat(eq(WorkerStatusService.TYPE_KB_INDEX), eq(partial.workerId()), eq(true),
                eq("PARTIAL"), anyLong(), argThat(m ->
                        ((Number) m.get("degraded")).intValue() == 1
                                && ((Number) m.get("failed")).intValue() == 1), isNull());
    }

    @Test
    void kbIndexWorkerReportsErrorAndDisabledWithoutRunningTick() throws Exception {
        WorkerStatusService status = mock(WorkerStatusService.class);
        KbIndexWorker failing = new KbIndexWorker(null, null, null, null, null, null) {
            @Override
            public KbIndexWorker.Report tick() {
                throw new RuntimeException("模拟向量写入失败");
            }
        };
        setScheduledEnabled(failing, true);
        failing.setWorkerStatusService(status);

        assertDoesNotThrow(failing::scheduledTick);
        verify(status).heartbeat(eq(WorkerStatusService.TYPE_KB_INDEX), eq(failing.workerId()), eq(true),
                eq("ERROR"), anyLong(), argThat(Map::isEmpty), eq("模拟向量写入失败"));

        WorkerStatusService disabledStatus = mock(WorkerStatusService.class);
        AtomicInteger calls = new AtomicInteger();
        KbIndexWorker disabled = new KbIndexWorker(null, null, null, null, null, null) {
            @Override
            public KbIndexWorker.Report tick() {
                calls.incrementAndGet();
                return new KbIndexWorker.Report(0, 0, 0, 0, 0);
            }
        };
        setScheduledEnabled(disabled, false);
        disabled.setWorkerStatusService(disabledStatus);
        disabled.scheduledTick();
        assertEquals(0, calls.get());
        verify(disabledStatus).heartbeat(eq(WorkerStatusService.TYPE_KB_INDEX), eq(disabled.workerId()), eq(false),
                eq("DISABLED"), anyLong(), argThat(Map::isEmpty), isNull());
    }

    private static void setScheduledEnabled(KbIndexWorker worker, boolean value) throws Exception {
        Field f = KbIndexWorker.class.getDeclaredField("scheduledEnabled");
        f.setAccessible(true);
        ReflectionTestUtils.setField(worker, "scheduledEnabled", value);
        if (f.getBoolean(worker) != value) throw new AssertionError("scheduledEnabled 注入失败");
    }
}
