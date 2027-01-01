package com.kaoyan.studio.modules.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.security.PermissionCatalog;
import com.kaoyan.studio.modules.ai.TutorService;
import com.kaoyan.studio.modules.daily.DailyService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackgroundTaskServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final DailyService dailyService = mock(DailyService.class);
    private final TutorService tutorService = mock(TutorService.class);
    private final com.kaoyan.studio.modules.ai.run.AiRunService aiRunService = mock(com.kaoyan.studio.modules.ai.run.AiRunService.class);
    private final BackgroundTaskService service = new BackgroundTaskService(jdbc, new ObjectMapper(), dailyService, tutorService, aiRunService);

    @AfterEach
    void clearContext() { SecurityContextHolder.clearContext(); }

    private void login(String uid, String... authorities) {
        List<SimpleGrantedAuthority> auths = new ArrayList<>();
        for (String a : authorities) auths.add(new SimpleGrantedAuthority(a));
        com.kaoyan.studio.security.StudioPrincipal sp = new com.kaoyan.studio.security.StudioPrincipal(
                uid, "tester", "测试用户", "", true, List.of(authorities));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(sp, "test", auths));
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    @Test
    void activeMergesFourKindsWithoutNumericIdCollision() {
        login("u1", "study:self");
        when(dailyService.activeBackgroundTasks()).thenReturn(List.of(
                mapOf("key", "daily-gen-jk1", "kind", "daily_gen_preview", "taskId", "jk1", "percent", 20, "startedAt", "2026-12-30 10:00:00", "title", "每日一句 AI 生成候选"),
                mapOf("key", "daily-check-7", "kind", "daily_auto_check", "taskId", "7", "percent", 15, "startedAt", "2026-12-30 10:01:00", "title", "每日一句 · 自动核对")
        ));
        when(tutorService.activeBackgroundTasks()).thenReturn(List.of(
                mapOf("key", "tutor-batch-12", "kind", "tutor_batch", "taskId", 12L, "progress", 45, "done", 4, "total", 9, "startedAt", "2026-12-30 10:02:00", "title", "批量 AI 精讲"),
                mapOf("key", "tutor-run-12", "kind", "tutor_run", "taskId", 12L, "percent", 60, "startedAt", "2026-12-30 10:03:00", "title", "AI 精讲", "questionId", 99L)
        ));

        List<Map<String, Object>> active = service.active();
        assertEquals(4, active.size());
        assertEquals(List.of("tutor-run-12", "tutor-batch-12", "daily-check-7", "daily-gen-jk1"),
                active.stream().map(t -> t.get("key")).toList());
        for (Map<String, Object> t : active) {
            assertInstanceOf(String.class, t.get("taskId"), "taskId 必须统一为字符串");
            assertEquals("RUNNING", t.get("status"));
            assertEquals(Boolean.TRUE, t.get("canCancel"));
        }
        assertEquals(45, active.get(1).get("percent"), "tutor_batch 的 progress 字段须归一化到 percent");
        assertEquals(99L, active.get(0).get("questionId"));
    }

    @Test
    void recentMergesAllKindsWithFilterBeforeLimitAndStateOverrides() {
        login("u1", "study:self");
        when(dailyService.recentGenTasks(anyInt(), anyString())).thenReturn(List.of(
                mapOf("key", "daily-gen-jk1", "kind", "daily_gen_preview", "taskId", "jk1", "status", "SUCCESS",
                        "partial", false, "seen", false, "title", "生成", "finishedAt", "2026-12-30 11:00:00")
        ));
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_tutor_run WHERE uid=? AND batch_id IS NULL")), any(Object[].class)))
                .thenReturn(List.of(mapOf("id", 101L, "uid", "u1", "state", "SUCCESS", "question_id", 77L,
                        "scope", "USER", "started_at", "2026-12-30 10:30:00", "finished_at", "2026-12-30 10:40:00")));
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_tutor_batch WHERE uid=?")), any(Object[].class)))
                .thenReturn(List.of(mapOf("id", 12L, "uid", "u1", "scope", "USER", "state", "PARTIAL",
                        "total_count", 5, "done_count", 5, "success_count", 3, "failed_count", 2, "skipped_count", 0,
                        "detail_json", "[{\"status\":\"FAILED\",\"questionId\":2,\"message\":\"AI超时\"},{\"status\":\"FAILED\",\"questionId\":3,\"message\":\"解析异常\"}]",
                        "started_at", "2026-12-30 09:50:00", "finished_at", "2026-12-30 10:00:00")));
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_daily_auto_check_job WHERE uid=?")), any(Object[].class)))
                .thenReturn(List.of(mapOf("id", 7L, "uid", "u1", "status", "FAILED", "total", 5, "done", 0, "percent", 15,
                        "detail", "自动核对未完成", "error_message", "模型连接超时",
                        "started_at", "2026-12-30 09:00:00", "finished_at", "2026-12-30 09:05:00")));
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_bg_task_state WHERE uid=?")), any(Object[].class)))
                .thenReturn(List.of(mapOf("task_key", "tutor-run-101", "seen", 1, "hidden", 0)));

        try (MockedStatic<TutorService> ms = mockStatic(TutorService.class)) {
            ms.when(() -> TutorService.loadQuestionSummaries(any(), anyList()))
                    .thenReturn(Map.of(77L, mapOf("qid", "Q-77", "stemBrief", "下列说法正确的是")));

            List<Map<String, Object>> all = service.recent(10, null, null);
            assertEquals(4, all.size());
            assertEquals(List.of("daily-gen-jk1", "tutor-run-101", "tutor-batch-12", "daily-check-7"),
                    all.stream().map(t -> t.get("key")).toList(), "按完成时间倒序排列");
            assertEquals("tutor-batch-12", all.get(2).get("key"));
            assertEquals("FAILED", all.get(2).get("status"));
            assertEquals(Boolean.TRUE, all.get(2).get("partial"));
            assertTrue(String.valueOf(all.get(2).get("detail")).contains("AI超时"));
            assertEquals("tutor-run-101", all.get(1).get("key"));
            assertEquals(Boolean.TRUE, all.get(1).get("seen"), "state 表已有行时以 state.seen 为准");
            assertEquals(Boolean.FALSE, all.get(3).get("seen"));
            assertEquals("模型连接超时", all.get(3).get("error"));

            List<Map<String, Object>> onlyFailedBatch = service.recent(1, "FAILED", "tutor_batch");
            assertEquals(1, onlyFailedBatch.size());
            assertEquals("tutor_batch", onlyFailedBatch.get(0).get("kind"));
            assertThrows(BizException.class, () -> service.recent(10, "CANCELLED", null));
            assertThrows(BizException.class, () -> service.recent(10, null, "unknown_kind"));
        }
    }

    @Test
    void hideAndClearOnlyWriteTaskStateNeverDeleteBusinessRows() {
        login("u1", "study:self");
        service.hideRecent("tutor_run", "101");
        service.clearRecent();

        ArgumentCaptor<String> sqlCap = ArgumentCaptor.forClass(String.class);
        verify(jdbc, atLeastOnce()).update(sqlCap.capture(), any(Object[].class));
        for (String sql : sqlCap.getAllValues()) {
            assertFalse(sql.toUpperCase().contains("DELETE"), "任务中心移除/清空绝不允许 DELETE 源表: " + sql);
            assertTrue(sql.contains("studio_bg_task_state"), "只写投影状态表: " + sql);
        }
        verify(dailyService, never()).deleteGenJob(anyString());
    }

    @Test
    void cancelTutorRunChecksOwnerEvenForAdminAndIsIdempotent() {
        login("admin1", "system:admin");
        Map<String, Object> otherRow = mapOf("id", 88L, "uid", "u_other", "state", "RUNNING");
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_tutor_run WHERE id=?")), any(Object[].class)))
                .thenReturn(List.of(otherRow));

        BizException e = assertThrows(BizException.class, () -> service.cancel("tutor_run", "88"));
        assertEquals(404, e.getCode());
        verify(tutorService, never()).cancelRun(anyLong());

        // 本人已取消的再取消：幂等成功、不重复调用业务取消
        login("u1", "study:self");
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_tutor_run WHERE id=?")), any(Object[].class)))
                .thenReturn(List.of(mapOf("id", 89L, "uid", "u1", "state", "CANCELLED")));
        Map<String, Object> again = service.cancel("tutor_run", "89");
        assertEquals(Boolean.TRUE, again.get("idempotent"));
        verify(tutorService, never()).cancelRun(anyLong());

        // 本人运行中：调用业务取消；并发第二次读到已 CANCELLED 幂等成功
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_tutor_run WHERE id=?")), any(Object[].class)))
                .thenReturn(List.of(mapOf("id", 90L, "uid", "u1", "state", "RUNNING")))
                .thenReturn(List.of(mapOf("id", 90L, "uid", "u1", "state", "CANCELLED")));
        service.cancel("tutor_run", "90");
        service.cancel("tutor_run", "90");
        verify(tutorService, times(1)).cancelRun(90L);

        // 已结束（非取消）状态取消给友好提示
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_tutor_run WHERE id=?")), any(Object[].class)))
                .thenReturn(List.of(mapOf("id", 91L, "uid", "u1", "state", "SUCCESS")));
        BizException ended = assertThrows(BizException.class, () -> service.cancel("tutor_run", "91"));
        assertTrue(ended.getMessage().contains("已结束"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void retryBatchOnlyRetriesFailedItemsViaStartBatch() {
        login("u1", "study:self", "ai:use");
        String detailJson = "[{\"questionId\":11,\"status\":\"SUCCESS\"},{\"questionId\":12,\"status\":\"FAILED\"},{\"questionId\":13,\"status\":\"FAILED\"}]";
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_tutor_batch WHERE id=?")), any(Object[].class)))
                .thenReturn(List.of(mapOf("id", 44L, "uid", "u1", "state", "PARTIAL", "scope", "USER", "feedback", "重点写", "detail_json", detailJson)))
                .thenReturn(List.of(mapOf("id", 45L, "uid", "u1", "state", "CANCELLED", "scope", "USER", "feedback", "", "detail_json", detailJson)));
        when(tutorService.startBatch(anyMap())).thenReturn(mapOf("batchId", 999L, "state", "RUNNING"));

        Map<String, Object> out = service.retry("tutor_batch", "44");
        assertEquals(2, out.get("retriedCount"));
        ArgumentCaptor<Map<String, Object>> bodyCap = ArgumentCaptor.forClass(Map.class);
        verify(tutorService, times(1)).startBatch(bodyCap.capture());
        assertEquals(List.of(12L, 13L), bodyCap.getValue().get("questionIds"));
        assertEquals(Boolean.FALSE, bodyCap.getValue().get("share"));
        assertEquals("重点写", bodyCap.getValue().get("feedback"));

        assertThrows(BizException.class, () -> service.retry("tutor_batch", "45"));
        verify(tutorService, times(1)).startBatch(anyMap());
    }

    @Test
    void retryTutorRunChecksOwnerBeforeDelegating() {
        login("u1", "study:self", "ai:use");
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("FROM studio_tutor_run WHERE id=?")), any(Object[].class)))
                .thenReturn(List.of(mapOf("id", 50L, "uid", "u_other", "state", "FAILED")));
        BizException e = assertThrows(BizException.class, () -> service.retry("tutor_run", "50"));
        assertEquals(404, e.getCode());
        verify(tutorService, never()).retryRun(anyLong(), anyMap());
    }

    @Test
    void controllerRetryRequiresAiUseAuthorityWithinPermissionCatalog() throws Exception {
        Method retry = BackgroundTaskController.class.getMethod("retry", Map.class);
        PreAuthorize pa = retry.getAnnotation(PreAuthorize.class);
        assertNotNull(pa, "任务中心 retry 必须声明 @PreAuthorize");
        Pattern p = Pattern.compile("'([^']+)'");
        Matcher m = p.matcher(pa.value());
        boolean found = false;
        while (m.find()) {
            found = true;
            assertTrue(PermissionCatalog.ALL_CODES.contains(m.group(1)), "引用了不存在的权限码：" + m.group(1));
        }
        assertTrue(found && pa.value().contains("ai:use"), "重试需要 ai:use 权限");

        // 取消、隐藏、标记已读不要求 ai:use（撤销 AI 权限的用户仍须能取消/清理任务卡片）
        assertNull(BackgroundTaskController.class.getMethod("cancel", Map.class).getAnnotation(PreAuthorize.class));
        assertNull(BackgroundTaskController.class.getMethod("hide", Map.class).getAnnotation(PreAuthorize.class));
        assertNull(BackgroundTaskController.class.getMethod("clearRecent").getAnnotation(PreAuthorize.class));
    }
}
