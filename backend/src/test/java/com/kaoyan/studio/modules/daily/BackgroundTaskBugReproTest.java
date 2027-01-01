package com.kaoyan.studio.modules.daily;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.ai.AiService;
import com.kaoyan.studio.modules.ai.AiServiceProviderHolder;
import com.kaoyan.studio.modules.ai.PromptService;
import com.kaoyan.studio.modules.ai.TutorService;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.security.OwnershipGuard;
import com.kaoyan.studio.security.StudioPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 后台任务中心既有缺陷的红→绿复现测试：防串任务 409、按心跳超时收割、CANCELLED 不进历史列表。 */
class BackgroundTaskBugReproTest {
    private JdbcTemplate jdbc;
    private AiServiceProviderHolder providerHolder;
    private DailyService dailyService;
    private TutorService tutorService;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        providerHolder = mock(AiServiceProviderHolder.class);
        when(providerHolder.activeProvider()).thenReturn(new AiEngine.ProviderConfig(1L, "test", "http://localhost", "sk-test", "m"));
        QuoteReferenceResolver resolver = mock(QuoteReferenceResolver.class);
        PromptService promptService = mock(PromptService.class);
        PlatformTransactionManager ptm = mock(PlatformTransactionManager.class);
        AiModelGateway gateway = new AiModelGateway(providerHolder, mock(AiEngine.class), jdbc,
                new com.kaoyan.studio.modules.ai.v2.ContextAssembler());
        dailyService = new DailyService(jdbc, new ObjectMapper(), promptService, gateway, providerHolder, ptm, resolver);

        AiService aiService = mock(AiService.class);
        tutorService = new TutorService(jdbc, mock(QuestionMapper.class), gateway, aiService,
                mock(OwnershipGuard.class), new ObjectMapper(), ptm, promptService,
                new com.kaoyan.studio.modules.ai.KbContextService(mock(com.kaoyan.studio.modules.kb.KbSearchService.class)));

        StudioPrincipal sp = new StudioPrincipal("u1", "tester", "测试用户", "", true, List.of("study:self", "ai:use"));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(sp, null, sp.getAuthorities()));

        // 分类解析（myCategoryByCode）与抽取旧 RUNNING 任务的通用桩
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(inv -> answerQuery(inv));
    }

    private List<Map<String, Object>> answerQuery(InvocationOnMock inv) {
        String sql = inv.getArgument(0);
        Object[] args = inv.getArguments().length > 1 && inv.getArgument(1) instanceof Object[] arr ? arr : new Object[0];
        if (sql.contains("studio_daily_category")) {
            String code = "genshin";
            for (Object a : args) if (a != null && !a.toString().equals("u1") && !a.toString().isEmpty()) code = String.valueOf(a);
            Map<String, Object> cat = new HashMap<>();
            cat.put("id", 1L);
            cat.put("code", code);
            cat.put("label", "原神");
            cat.put("allow_gen", 1);
            cat.put("color", "#224D48");
            return List.of(cat);
        }
        if (sql.contains("FROM studio_daily_gen_job WHERE uid=? AND status='RUNNING'")) {
            Map<String, Object> run = new HashMap<>();
            run.put("id", 100L);
            run.put("job_key", "runningjob1");
            run.put("uid", "u1");
            run.put("owner_uid", "u1");
            run.put("target_scope", "mine");
            run.put("category_code", "genshin");
            run.put("category_label", "原神");
            run.put("effective_category_code", "genshin");
            run.put("effective_category_label", "原神");
            run.put("want_count", 2);
            run.put("theme_input", "哥伦比娅");
            run.put("theme_clean", "哥伦比娅");
            run.put("status", "RUNNING");
            run.put("percent", 45);
            run.put("detail", "生成中");
            return List.of(run);
        }
        if (sql.contains("SELECT * FROM studio_daily_gen_job WHERE uid=? ORDER BY id DESC LIMIT")) {
            Map<String, Object> row = new HashMap<>();
            row.put("id", 1L);
            row.put("job_key", "latest");
            row.put("uid", "u1");
            row.put("status", "SUCCESS");
            row.put("percent", 100);
            row.put("seen", 1);
            row.put("want_count", 1);
            return List.of(row);
        }
        return List.of();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void differentThemeWhileRunningRejectedWith409InsteadOfHijackingOldJob() {
        Map<String, Object> body = new HashMap<>();
        body.put("categoryCode", "genshin");
        body.put("theme", "流浪者");
        body.put("count", 2);
        body.put("targetScope", "mine");

        BizException ex = assertThrows(BizException.class, () -> dailyService.startGenJob(body, "mine"));
        assertEquals(409, ex.getCode(), "已有不同参数任务在跑必须返回 409 而非复用旧任务");
        verify(jdbc, never()).update(contains("INSERT INTO studio_daily_gen_job"), any(Object[].class));
    }

    @Test
    void sameThemeWhileRunningIsIdempotentAndReusesJob() {
        Map<String, Object> body = new HashMap<>();
        body.put("categoryCode", "genshin");
        body.put("theme", "**哥伦比娅**");
        body.put("count", 2);
        body.put("targetScope", "mine");

        Map<String, Object> out = dailyService.startGenJob(body, "mine");
        assertEquals(Boolean.TRUE, out.get("reused"));
        assertEquals("runningjob1", String.valueOf(out.get("jobId")));
        verify(jdbc, never()).update(contains("INSERT INTO studio_daily_gen_job"), any(Object[].class));
    }

    @Test
    void staleReaperUsesUpdatedAtHeartbeatNotCreatedAt() {
        dailyService.listGenJobs(5);
        verify(jdbc, atLeastOnce()).update(
                argThat(sql -> sql != null && sql.contains("UPDATE studio_daily_gen_job") && sql.contains("updated_at < DATE_SUB")),
                any(Object[].class));
        verify(jdbc, never()).update(
                argThat(sql -> sql != null && sql.contains("UPDATE studio_daily_gen_job") && sql.contains("created_at < DATE_SUB")),
                any(Object[].class));
    }

    @Test
    void latestAndListGenJobsExcludeCancelledRowsBeforeLimit() {
        dailyService.latestGenJob();
        dailyService.listGenJobs(5);
        verify(jdbc, atLeastOnce()).queryForList(contains("WHERE uid=? AND status<>'CANCELLED' ORDER BY id DESC LIMIT"), eq("u1"));
    }

    @Test
    void tutorRunAndBatchListsExcludeCancelledBeforeLimit() {
        tutorService.listRuns(10);
        tutorService.listBatches(10);
        verify(jdbc, atLeastOnce()).queryForList(
                argThat(sql -> sql != null && sql.startsWith("SELECT id, question_id, batch_id") && sql.contains("state<>'CANCELLED'")), any(Object[].class));
        verify(jdbc, atLeastOnce()).queryForList(
                argThat(sql -> sql != null && sql.contains("FROM studio_tutor_batch WHERE uid=? AND state<>'CANCELLED'")), any(Object[].class));
    }
}
