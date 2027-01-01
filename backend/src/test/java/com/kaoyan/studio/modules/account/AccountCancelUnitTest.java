package com.kaoyan.studio.modules.account;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.rbac.RbacService;
import com.kaoyan.studio.modules.setting.SystemSettingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 注销冷静期口径与申请前置校验（不连库）。
 * 覆盖：冷静期天数默认值/脏数据夹取、状态判定（到期 vs 冷静期内）、密码校验、所有者账号保护。
 */
class AccountCancelUnitTest {

    private JdbcTemplate jdbc;
    private SystemSettingService settings;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    private AccountCancelService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        settings = mock(SystemSettingService.class);
        service = new AccountCancelService(jdbc, settings, encoder, mock(AuditService.class), mock(RbacService.class));
        lenient().when(settings.cancelCoolingDays()).thenReturn(3);
    }

    // ---------------- 冷静期天数 ----------------

    @Test
    void coolingDaysFallsBackToDefaultWhenMissingOrDirty() {
        SystemSettingService real = new SystemSettingService(jdbc);
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of());
        assertEquals(3, real.cancelCoolingDays(), "缺省应为 3 天");

        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of("abc"));
        assertEquals(3, real.cancelCoolingDays(), "脏值应回退默认 3 天");

        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of("-5"));
        assertEquals(0, real.cancelCoolingDays(), "负数应夹取为 0");

        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of("9999"));
        assertEquals(SystemSettingService.MAX_CANCEL_COOLING_DAYS, real.cancelCoolingDays(), "超过上限应夹取");
    }

    @Test
    void zeroCoolingDaysMeansImmediateCancellation() {
        SystemSettingService real = new SystemSettingService(jdbc);
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of("0"));
        assertEquals(0, real.cancelCoolingDays());
    }

    // ---------------- 注销状态 ----------------

    @Test
    void statusIsDueAfterEffectiveTime() {
        Timestamp effective = Timestamp.valueOf(LocalDateTime.now().minusMinutes(5));
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.<Map<String, Object>>of(row("u1", effective)));
        Map<String, Object> status = service.statusOf("u1");
        assertTrue((Boolean) status.get("requested"));
        assertTrue((Boolean) status.get("due"), "已过生效时间应判定到期");
        assertEquals(0L, ((Number) status.get("remainingSeconds")).longValue());
    }

    @Test
    void statusStaysInCoolingWindowBeforeEffectiveTime() {
        Timestamp effective = Timestamp.valueOf(LocalDateTime.now().plusDays(2));
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.<Map<String, Object>>of(row("u1", effective)));
        Map<String, Object> status = service.statusOf("u1");
        assertFalse((Boolean) status.get("due"));
        assertTrue(((Number) status.get("remainingSeconds")).longValue() > 0);
        assertTrue(String.valueOf(status.get("remainingText")).contains("天"));
    }

    @Test
    void statusWithoutRequestIsNotPending() {
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.<Map<String, Object>>of(row("u1", null)));
        Map<String, Object> status = service.statusOf("u1");
        assertFalse((Boolean) status.get("requested"));
        assertFalse((Boolean) status.get("due"));
    }

    // ---------------- 申请前置校验 ----------------

    @Test
    void requestRejectsWrongPassword() {
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.<Map<String, Object>>of(userRow("u1", "user_a", encoder.encode("real-pass1"), null)));
        BizException e = assertThrows(BizException.class, () -> service.requestCancel("u1", "bad-pass1"));
        assertEquals(400, e.getCode());
        assertTrue(e.getMessage().contains("密码"));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void requestRejectsOwnerAccount() {
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.<Map<String, Object>>of(userRow("u0", "owner", encoder.encode("real-pass1"), null)));
        BizException e = assertThrows(BizException.class, () -> service.requestCancel("u0", "real-pass1"));
        assertEquals(403, e.getCode());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void requestWritesCoolingWindow() {
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.<Map<String, Object>>of(userRow("u1", "user_a", encoder.encode("real-pass1"), null)));
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        Map<String, Object> out = service.requestCancel("u1", "real-pass1");
        assertEquals(3, ((Number) out.get("coolingDays")).intValue());
        verify(jdbc).update(argThat(sql -> sql != null && sql.contains("cancel_requested_at")), any(Object[].class));
    }

    @Test
    void purgeDeletesKnowledgeMemoryAndCapabilityDerivedData() {
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.<Map<String, Object>>of(userRow("u1", "user_a", encoder.encode("real-pass1"), null)));
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of());
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);

        service.purgeUser("u1", "test", "验证派生数据清理合同");

        List<String> tables = List.of(
                "studio_kb_source",
                "studio_kb_chunk",
                "studio_kb_document",
                "studio_kb_retrieval_item",
                "studio_kb_retrieval",
                "studio_kb_vector",
                "studio_kb_index_job",
                "studio_kb_outbox",
                "studio_kb_document_revision",
                "studio_kb_sync_job",
                "studio_kb_folder",
                "studio_ai_memory",
                "studio_ai_tool_log",
                "studio_ai_action_intent",
                "studio_ai_model_call_ledger",
                "studio_ai_run_event",
                "studio_ai_run_step",
                "studio_ai_run",
                "studio_ai_study_plan_item",
                "studio_ai_study_plan",
                "studio_ai_mastery_state",
                "studio_ai_grade_trace",
                "studio_ai_eval_run");
        for (String table : tables) {
            verify(jdbc, atLeastOnce()).update(
                    argThat(sql -> sql != null && sql.startsWith("DELETE FROM " + table + " ") && sql.contains("uid=?")),
                    any(Object[].class));
        }
    }

    // ---------------- 工具 ----------------

    private static Map<String, Object> row(String uid, Timestamp effective) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", uid);
        m.put("cancel_requested_at", effective == null ? null : Timestamp.valueOf(effective.toLocalDateTime().minusDays(3)));
        m.put("cancel_effective_at", effective);
        return m;
    }

    private static Map<String, Object> userRow(String uid, String username, String hash, Timestamp effective) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", uid);
        m.put("username", username);
        m.put("password_hash", hash);
        m.put("status", "ACTIVE");
        m.put("cancel_requested_at", effective);
        m.put("cancel_effective_at", effective);
        return m;
    }
}
