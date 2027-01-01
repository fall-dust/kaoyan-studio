package com.kaoyan.studio.modules.ops;

import com.kaoyan.studio.modules.ai.run.AiRunService;
import com.kaoyan.studio.modules.ai.run.AiRunWorker;
import com.kaoyan.studio.modules.kb.v2.KbIndexWorker;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 切片 8：后台 Worker 默认开启契约。
 *
 * <p>锁定三件事：① 两个 Worker 的 @Value 默认值与 application.yml 默认值都是 true
 * （可用环境变量 / 配置显式关闭）；② 关闭开关时不触达业务；③ 开启后调度行实际执行且异常不中断后续调度。</p>
 */
class WorkerDefaultsTest {

    @Test
    void codeDefaultsForBothWorkersAreEnabledTrue() throws Exception {
        Constructor<AiRunWorker> ctor = AiRunWorker.class.getConstructor(AiRunService.class, boolean.class, int.class);
        String aiValue = valueAnnotation(ctor.getParameterAnnotations()[1]);
        assertEquals("${kaoyan.ai.run.worker.enabled:true}", aiValue, "AI Run Worker 必须默认开启");

        Field f = KbIndexWorker.class.getDeclaredField("scheduledEnabled");
        String kbValue = f.getAnnotation(Value.class).value();
        assertEquals("${kaoyan.kb.worker.enabled:true}", kbValue, "知识索引 Worker 必须默认开启");
    }

    @Test
    @SuppressWarnings("unchecked")
    void applicationYmlEnablesBothWorkersByDefaultWithEnvOverride() throws Exception {
        Map<String, Object> root;
        try (InputStream in = new ClassPathResource("application.yml").getInputStream()) {
            root = new Yaml().load(in);
        }
        Map<String, Object> kaoyan = (Map<String, Object>) root.get("kaoyan");
        Map<String, Object> ai = (Map<String, Object>) kaoyan.get("ai");
        Map<String, Object> aiRunWorker = (Map<String, Object>) ((Map<String, Object>) ai.get("run")).get("worker");
        Map<String, Object> kbWorker = (Map<String, Object>) ((Map<String, Object>) kaoyan.get("kb")).get("worker");

        assertEquals("${KAOYAN_AI_RUN_WORKER_ENABLED:true}", aiRunWorker.get("enabled"));
        assertEquals("${KAOYAN_KB_WORKER_ENABLED:true}", kbWorker.get("enabled"));
        assertTrue(String.valueOf(aiRunWorker.get("interval-ms")).contains(":15000"));
        assertTrue(String.valueOf(kbWorker.get("interval-ms")).contains(":15000"));
        assertTrue(String.valueOf(aiRunWorker.get("batch-size")).contains(":5"));
    }

    @Test
    void aiRunWorkerSkipsWhenDisabledAndRunsWhenEnabled() {
        AiRunService runs = mock(AiRunService.class);
        new AiRunWorker(runs, false, 5).tick();
        verifyNoInteractions(runs);

        new AiRunWorker(runs, true, 5).tick();
        verify(runs).reclaimExpired(5);
    }

    @Test
    void aiRunWorkerSwallowsRecoveryFailureSoNextTickStillRuns() {
        AiRunService runs = mock(AiRunService.class);
        Mockito.when(runs.reclaimExpired(5)).thenThrow(new RuntimeException("数据库瞬时超时"));
        AiRunWorker worker = new AiRunWorker(runs, true, 5);
        assertDoesNotThrow(worker::tick);
        assertDoesNotThrow(worker::tick);
        Mockito.verify(runs, Mockito.times(2)).reclaimExpired(5);
    }

    @Test
    void kbIndexWorkerScheduledTickHonorsFlagAndSwallowsFailure() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        KbIndexWorker worker = new KbIndexWorker(null, null, null, null, null, null) {
            @Override
            public KbIndexWorker.Report tick() {
                if (calls.incrementAndGet() == 1) throw new RuntimeException("模拟向量写入失败");
                return new KbIndexWorker.Report(0, 0, 0, 0, 0);
            }
        };
        Field flag = KbIndexWorker.class.getDeclaredField("scheduledEnabled");
        flag.setAccessible(true);

        // 仅手工 new 且未注入配置时字段保持 Java 默认 false；Spring 注入默认值 true 由注解断言锁定
        worker.scheduledTick();
        assertEquals(0, calls.get(), "关闭开关时定时调度不得触发 tick");

        flag.setBoolean(worker, true);
        assertDoesNotThrow(worker::scheduledTick, "单次 tick 异常不得抛给调度器");
        assertEquals(1, calls.get());
        assertDoesNotThrow(worker::scheduledTick);
        assertEquals(2, calls.get(), "首次失败后后续调度仍继续执行");
    }

    private static String valueAnnotation(Annotation[] annotations) {
        for (Annotation a : annotations) {
            if (a instanceof Value v) return v.value();
        }
        throw new AssertionError("缺少 @Value 注解");
    }
}
