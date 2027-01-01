package com.kaoyan.studio.modules.daily;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.AiServiceProviderHolder;
import com.kaoyan.studio.modules.ai.PromptService;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.ai.v2.ContextAssembler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 每日一句生成 / 自动核对的持久化任务生命周期测试：取消完全回退、在途 AI 返回不覆盖、异常不吞、重启恢复。 */
class DailyTaskLifecycleTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PromptService promptService = mock(PromptService.class);
    private final AiEngine aiEngine = mock(AiEngine.class);
    private final AiServiceProviderHolder holder = mock(AiServiceProviderHolder.class);
    private final QuoteReferenceResolver resolver = mock(QuoteReferenceResolver.class);
    private final AiModelGateway gateway = new AiModelGateway(holder, aiEngine, jdbc, new ContextAssembler());
    private final DailyService dailyService = new DailyService(jdbc, new ObjectMapper(), promptService, gateway,
            holder, mock(PlatformTransactionManager.class), resolver);
    private final AiEngine.ProviderConfig cfg = new AiEngine.ProviderConfig(1L, "p", "https://example.com", "sk-test", "m");

    @AfterEach
    void clearContext() { SecurityContextHolder.clearContext(); }

    private void login(String uid) {
        com.kaoyan.studio.security.StudioPrincipal sp = new com.kaoyan.studio.security.StudioPrincipal(
                uid, "tester", uid, "", true, List.of("study:self", "ai:use"));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                sp, "test", List.of(new SimpleGrantedAuthority("study:self"), new SimpleGrantedAuthority("ai:use"))));
    }

    private static Object[] flatArgs(InvocationOnMock inv) {
        Object[] raw = inv.getArguments();
        List<Object> out = new ArrayList<>();
        for (int i = 1; i < raw.length; i++) {
            if (raw[i] instanceof Object[] arr) { for (Object o : arr) out.add(o); }
            else out.add(raw[i]);
        }
        return out.toArray();
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    @Test
    void cancelGenJobScopedByOwnerAndRunningGuard() {
        login("u1");
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("SELECT status FROM studio_daily_gen_job")), any(Object[].class)))
                .thenReturn(List.of(mapOf("status", "RUNNING")));
        // 主行 CAS 置 CANCELLED 需命中 1 行，否则会被「任务已结束」的并发保护拦下
        when(jdbc.update(argThat(s -> s != null && s.contains("SET status='CANCELLED'")), any(Object[].class)))
                .thenReturn(1);
        dailyService.cancelGenJob("jk-1");
        verify(jdbc).update(argThat(s -> s != null && s.contains("SET status='CANCELLED'")
                        && s.contains("WHERE uid=? AND job_key=? AND status='RUNNING'")),
                eq("u1"), eq("jk-1"));

        when(jdbc.queryForList(argThat(s -> s != null && s.contains("SELECT status FROM studio_daily_gen_job")), any(Object[].class)))
                .thenReturn(List.of());
        BizException e = assertThrows(BizException.class, () -> dailyService.cancelGenJob("other"));
        assertEquals(404, e.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void genJobCancelledDuringAiCallNeverWritesSuccessOrFailed() throws Exception {
        login("u1");
        Map<String, Object> cat = mapOf("id", 1L, "uid", "u1", "code", "genshin", "label", "原神", "allow_gen", 1);
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_daily_category WHERE uid=? AND code=?")), any(Object[].class)))
                .thenReturn(List.of(cat));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("categoryCode", "genshin");
        body.put("count", 1);
        body.put("theme", "");
        body.put("targetScope", "mine");
        DailyService.PreparedGen prep = dailyService.prepareGen("u1", body, "mine");

        AtomicReference<String> jobStatus = new AtomicReference<>("RUNNING");
        AtomicBoolean resultWritten = new AtomicBoolean(false);
        AtomicBoolean failedWritten = new AtomicBoolean(false);

        when(jdbc.queryForList(argThat(s -> s != null && s.contains("SELECT status FROM studio_daily_gen_job WHERE job_key=?")), any(Object[].class)))
                .thenAnswer(inv -> List.of(mapOf("status", jobStatus.get())));

        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (!sql.startsWith("UPDATE studio_daily_gen_job")) return 0;
            if (sql.contains("status='RUNNING'") && !"RUNNING".equals(jobStatus.get())) return 0;
            if (sql.contains("SET status='CANCELLED'")) jobStatus.set("CANCELLED");
            else if (sql.contains("SET status='SUCCESS'")) { jobStatus.set("SUCCESS"); resultWritten.set(true); }
            else if (sql.contains("SET status='FAILED'")) { jobStatus.set("FAILED"); failedWritten.set(true); }
            return 1;
        });

        when(promptService.renderForLearner(eq("daily_generate"), anyMap(), anyString(), anyBoolean()))
                .thenReturn(new PromptService.RenderedPrompt(1L, 1L, 1, "daily_generate", "sys", "usr"));
        when(aiEngine.callRich(any(), any(), any(), anyList(), anyBoolean(), any())).thenAnswer(inv -> {
            // 模拟 AI 调用期间用户点击了取消
            jobStatus.set("CANCELLED");
            return new AiEngine.RichChatResult("{\"items\":[]}", null, "stop", false, "m");
        });

        dailyService.runGenJob("jk-cancel", prep, cfg);

        assertEquals("CANCELLED", jobStatus.get(), "取消后状态必须保持 CANCELLED，不被在途 AI 结果回写成终态");
        assertFalse(resultWritten.get(), "取消后绝不写 result_json");
        assertFalse(failedWritten.get(), "主动取消不写 FAILED 记录");
    }

    @Test
    @SuppressWarnings("unchecked")
    void autoCheckCancelDiscardsInFlightAiBatchWithoutWritingVerdicts() throws Exception {
        List<Map<String, Object>> lines = new ArrayList<>();
        lines.add(new HashMap<>(mapOf("id", 101L, "uid", "u1", "verified", 0, "text", "原句甲", "character_name", "甲", "source", "作品", "category_code", "genshin")));
        lines.add(new HashMap<>(mapOf("id", 102L, "uid", "u1", "verified", 0, "text", "原句乙", "character_name", "乙", "source", "作品", "category_code", "genshin")));
        AtomicReference<String> jobStatus = new AtomicReference<>("RUNNING");
        AtomicReference<Integer> doneRef = new AtomicReference<>(0);
        AtomicReference<Integer> percentRef = new AtomicReference<>(0);
        AtomicReference<String> errRef = new AtomicReference<>(null);
        AtomicReference<String> detailRef = new AtomicReference<>("");
        int[] lineUpdates = {0};

        when(jdbc.queryForObject(argThat(s -> s != null && s.contains("COUNT(*) FROM studio_daily_line WHERE uid=?")), eq(Integer.class), any(Object[].class)))
                .thenAnswer(inv -> (int) lines.stream().filter(l -> ((Number) l.get("verified")).intValue() == 0).count());
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            Object[] args = flatArgs(inv);
            if (sql.contains("SELECT status FROM studio_daily_auto_check_job")) {
                return List.of(mapOf("status", jobStatus.get()));
            }
            if (sql.contains("WHERE l.verified=0")) {
                return lines.stream().filter(l -> ((Number) l.get("verified")).intValue() == 0).toList();
            }
            if (sql.contains("FROM studio_daily_line l LEFT JOIN studio_sys_user")) {
                long id = ((Number) args[args.length - 1]).longValue();
                return lines.stream().filter(l -> ((Number) l.get("id")).longValue() == id).toList();
            }
            return List.of();
        });
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            Object[] args = flatArgs(inv);
            if (sql.startsWith("UPDATE studio_daily_auto_check_job")) {
                if (sql.contains("AND status='RUNNING'") && !"RUNNING".equals(jobStatus.get())) return 0;
                if (sql.contains("SET status='CANCELLED'")) jobStatus.set("CANCELLED");
                else if (sql.contains("SET status='SUCCESS'")) {
                    jobStatus.set("SUCCESS");
                    doneRef.set(((Number) args[0]).intValue());
                    percentRef.set(100);
                    detailRef.set(String.valueOf(args[1]));
                } else if (sql.contains("SET status='FAILED'")) {
                    jobStatus.set("FAILED");
                    errRef.set(String.valueOf(args[0]));
                    percentRef.set(0);
                } else {
                    if (sql.contains("total=?, percent=15")) {
                        percentRef.set(15);
                        detailRef.set(String.valueOf(args[1]));
                    }
                }
                return 1;
            }
            if (sql.startsWith("UPDATE studio_daily_line SET verified=1")) {
                long id = ((Number) args[args.length - 1]).longValue();
                for (Map<String, Object> l : lines) {
                    if (((Number) l.get("id")).longValue() == id) l.put("verified", 1);
                }
                lineUpdates[0]++;
                return 1;
            }
            if (sql.startsWith("UPDATE studio_daily_line SET verified=0")) {
                lineUpdates[0]++;
                return 1;
            }
            return 0;
        });

        when(promptService.render(eq("daily_check"), anyMap()))
                .thenReturn(new PromptService.RenderedPrompt(2L, 1L, 1, "daily_check", "sys", "usr"));

        // 1) AI 在途时取消：AI 虽返回了「全部通过」，取消前检查拦截，一行 verified 都不落库
        when(aiEngine.callRich(any(), any(), any(), anyList(), anyBoolean(), any())).thenAnswer(inv -> {
            jobStatus.set("CANCELLED");
            return new AiEngine.RichChatResult("{\"items\":[{\"id\":101,\"verdict\":\"ok\",\"reason\":\"可考\"},{\"id\":102,\"verdict\":\"ok\",\"reason\":\"可考\"}]}", null, "stop", false, "m");
        });
        dailyService.runAutoCheckJob(7L, 5, cfg, "u1");
        assertEquals("CANCELLED", jobStatus.get());
        assertEquals(0, lineUpdates[0], "取消后整批 AI 核对结果必须丢弃，不得写入任何 verified 字段");

        // 2) 未取消正常跑完：真正回写核对结论并落 SUCCESS 与真实进度
        jobStatus.set("RUNNING");
        lineUpdates[0] = 0;
        doReturn(new AiEngine.RichChatResult("{\"items\":[{\"id\":101,\"verdict\":\"ok\",\"reason\":\"可考\"},{\"id\":102,\"verdict\":\"suspect\",\"reason\":\"出处存疑\"}]}", null, "stop", false, "m"))
                .when(aiEngine).callRich(any(), any(), any(), anyList(), anyBoolean(), any());
        dailyService.runAutoCheckJob(8L, 5, cfg, "u1");
        assertEquals("SUCCESS", jobStatus.get());
        assertEquals(2, lineUpdates[0]);
        assertEquals(2, doneRef.get());
        assertEquals(100, percentRef.get());
        assertTrue(detailRef.get().contains("通过 1") && detailRef.get().contains("存疑 1"));

        // 3) AI 抛异常：落 FAILED + error_message，不吞异常也不卡在 RUNNING
        jobStatus.set("RUNNING");
        doThrow(new RuntimeException("AI 网关 502 超时")).when(aiEngine).callRich(any(), any(), any(), anyList(), anyBoolean(), any());
        dailyService.runAutoCheckJob(9L, 5, cfg, "u1");
        assertEquals("FAILED", jobStatus.get());
        assertEquals("AI 网关 502 超时", errRef.get());
        verify(aiEngine, times(3)).callRich(any(), any(), any(), anyList(), anyBoolean(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void nextReturnsImmediatelyWhileHomeAiSupplementRunsInBackground() throws Exception {
        login("u1");
        when(holder.activeProvider()).thenReturn(cfg);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbc.queryForObject(argThat(s -> s != null && s.contains("SELECT cat_seeded")), eq(Integer.class), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.queryForObject(argThat(s -> s != null && s.contains("COALESCE(MAX(seq),0)")), eq(Integer.class), any(Object[].class)))
                .thenReturn(0);
        when(jdbc.queryForObject(argThat(s -> s != null && s.contains("SELECT LAST_INSERT_ID()")), eq(Long.class)))
                .thenReturn(77L);
        Map<String, Object> prefRow = mapOf("gen_every", 1, "comment_enabled", 0, "auto_check_daily", 0,
                "draw_scope", "mix", "cat_seeded", 1, "draw_tick", 0L, "gen_cursor", 0);
        when(jdbc.queryForMap(anyString(), any(Object[].class))).thenReturn(prefRow);

        Map<String, Object> drawRow = mapOf("draw_id", 77L, "draw_date", "2026-05-01", "seq", 1, "tick", 1L,
                "from_source", "library", "draw_comment", "", "comment_tried", 0,
                "id", 55L, "uid", "u1", "category_code", "x", "category_label", "X", "text", "已有原句",
                "verified", 1, "origin", "manual", "tags", "", "check_note", "", "recommend_status", "none");
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("FROM studio_daily_category")) {
                return List.of(mapOf("code", "x", "label", "X"));
            }
            if (sql.contains("FROM studio_daily_draw d JOIN studio_daily_line l")) {
                return sql.contains("AND d.draw_date=?") ? List.of() : List.of(drawRow);
            }
            if (sql.contains("FROM studio_daily_line WHERE category_code=? AND uid=?")) {
                return List.of(mapOf("id", 55L, "nh", "n1"));
            }
            return List.of();
        });

        AtomicBoolean aiStarted = new AtomicBoolean(false);
        java.util.concurrent.CountDownLatch releaseAi = new java.util.concurrent.CountDownLatch(1);
        when(promptService.renderForLearner(eq("daily_generate"), anyMap(), anyString(), anyBoolean()))
                .thenReturn(new PromptService.RenderedPrompt(1L, 1L, 1, "daily_generate", "sys", "usr"));
        when(aiEngine.callRich(any(), any(), any(), anyList(), anyBoolean(), any())).thenAnswer(inv -> {
            aiStarted.set(true);
            releaseAi.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return new AiEngine.RichChatResult("{\"items\":[]}", null, "stop", false, "m");
        });

        long started = System.currentTimeMillis();
        Map<String, Object> result = dailyService.next("u1", true);
        long elapsed = System.currentTimeMillis() - started;

        assertTrue(elapsed < 1500, "换一句不得等待后台 AI 现写，实际耗时 " + elapsed + "ms");
        assertEquals("library", ((Map<?, ?>) result.get("draw")).get("from"));
        assertEquals(Boolean.TRUE, result.get("genQueued"));
        for (int i = 0; i < 60 && !aiStarted.get(); i++) Thread.sleep(20);
        assertTrue(aiStarted.get(), "AI 现写应转到后台线程继续执行，而不是被丢弃");
        releaseAi.countDown();
    }

    @Test
    void recoverInterruptedAutoCheckJobsMarksRunningAsFailed() {
        when(jdbc.update(argThat(s -> s != null && s.contains("UPDATE studio_daily_auto_check_job") && s.contains("status='RUNNING'")), any(Object[].class)))
                .thenReturn(1);
        dailyService.recoverInterruptedAutoCheckJobs();
        verify(jdbc).update(org.mockito.ArgumentMatchers.<String>argThat(s -> s != null && s.startsWith("UPDATE studio_daily_auto_check_job SET status='FAILED'")
                && s.endsWith("WHERE status='RUNNING'")));
    }
}
