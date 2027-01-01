package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.security.OwnershipGuard;
import com.kaoyan.studio.security.StudioPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 取消 AI 精讲生成即完全回退：面板最近运行排除 CANCELLED、取消标记终态、禁止断点续跑已取消任务。 */
class TutorCancelRollbackTest {
    private JdbcTemplate jdbc;
    private OwnershipGuard guard;
    private TutorService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        guard = mock(OwnershipGuard.class);
        QuestionMapper questionMapper = mock(QuestionMapper.class);
        PlatformTransactionManager ptm = mock(PlatformTransactionManager.class);
        service = new TutorService(jdbc, questionMapper, new com.kaoyan.studio.modules.ai.v2.AiModelGateway(mock(com.kaoyan.studio.modules.ai.AiServiceProviderHolder.class), mock(AiEngine.class), jdbc, new com.kaoyan.studio.modules.ai.v2.ContextAssembler()), mock(AiService.class), guard, new ObjectMapper(), ptm, mock(PromptService.class),
                new KbContextService(mock(com.kaoyan.studio.modules.kb.KbSearchService.class)));
        StudioPrincipal sp = new StudioPrincipal("u1", "tester", "测试用户", "", true, List.of());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(sp, null, sp.getAuthorities()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void overviewExcludesCancelledRunsSoLatestRunRollsBackToPreviousRun() {
        when(jdbc.queryForList(contains("FROM studio_tutor_doc d"), eq(48L), eq("u1"))).thenReturn(List.of());
        Map<String, Object> prevRun = new HashMap<>();
        prevRun.put("id", 50L);
        prevRun.put("state", "SUCCESS");
        prevRun.put("question_id", 48L);
        when(jdbc.queryForList(contains("FROM studio_tutor_run WHERE question_id=? AND uid=? AND state<>'CANCELLED'"), eq(48L), eq("u1")))
                .thenReturn(List.of(prevRun));
        when(jdbc.queryForList(contains("FROM studio_tutor_step WHERE run_id=?"), eq(50L))).thenReturn(List.of());

        Map<String, Object> ov = service.overview(48L);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) ov.get("recentRuns");
        assertEquals(1, recent.size());
        assertEquals(50L, recent.get(0).get("id"));
        verify(jdbc, never()).queryForList(argThat(sql -> sql != null && sql.contains("FROM studio_tutor_run WHERE question_id=? AND uid=? ORDER BY")), eq(48L), eq("u1"));
    }

    @Test
    void cancelRunMarksRunAndUnfinishedStepsCancelled() {
        Map<String, Object> row = new HashMap<>();
        row.put("id", 54L);
        row.put("uid", "u1");
        row.put("state", "RUNNING");
        when(jdbc.queryForList("SELECT * FROM studio_tutor_run WHERE id=?", 54L)).thenReturn(List.of(row));

        service.cancelRun(54L);

        verify(jdbc).update(contains("SET cancel_requested=1, state='CANCELLED'"), eq(54L));
        verify(jdbc).update(contains("SET state='CANCELLED', finished_at=NOW(3) WHERE run_id=? AND state IN ('PENDING','RUNNING')"), eq(54L));
    }

    @Test
    void retryCancelledRunIsRejectedAndNeverRequeued() {
        Map<String, Object> row = new HashMap<>();
        row.put("id", 54L);
        row.put("uid", "u1");
        row.put("state", "CANCELLED");
        when(jdbc.queryForList("SELECT * FROM studio_tutor_run WHERE id=?", 54L)).thenReturn(new ArrayList<>(List.of(row)));

        BizException ex = assertThrows(BizException.class, () -> service.retryRun(54L, Map.of()));
        assertTrue(ex.getMessage().contains("已取消"));
        verify(jdbc, never()).update(contains("UPDATE studio_tutor_run SET state='RUNNING'"), any(Object[].class));
        verify(jdbc, never()).update(contains("UPDATE studio_tutor_step SET state='PENDING'"), any(Object[].class));
    }
}
