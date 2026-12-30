package com.kaoyan.studio.modules.rbac;

import com.kaoyan.studio.security.SessionTracker;
import com.kaoyan.studio.security.StudioPrincipal;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 用户列表画像聚合：原字段保留、头像/失败次数补齐、在线会话统计、权限码汇总、学习统计与脱敏备考摘要。 */
class UserAdminQueryServiceTest {
    @Test
    @SuppressWarnings("unchecked")
    void aggregatesOnlineSessionsPermsAndStudyStatsWithoutSensitiveProfileFields() {
        RbacService rbacService = mock(RbacService.class);
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("id", "u1"); base.put("username", "student1"); base.put("displayName", "小明");
        base.put("status", "ACTIVE"); base.put("roles", List.of("OWNER")); base.put("roleIds", List.of(1L));
        base.put("lastLoginAt", LocalDateTime.of(2026, 12, 30, 8, 0));
        when(rbacService.listUsers()).thenReturn(List.of(base));

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            if (sql.contains("FROM studio_sys_permission")) return List.of(Map.of("code", "p1"), Map.of("code", "p2"), Map.of("code", "system:admin"));
            if (sql.contains("avatar_url")) return List.of(Map.of("id", "u1", "avatar_url", "/uploads/a.jpg", "failed_count", 2, "updated_at", Timestamp.valueOf("2026-12-29 10:00:00")));
            if (sql.contains("studio_sys_user_role")) return List.of(Map.of("user_id", "u1", "permission_code", "p1"), Map.of("user_id", "u1", "permission_code", "p2"));
            if (sql.contains("studio_study_time_log") && sql.contains("SUM")) return List.of(Map.of("uid", "u1", "total_sec", 3661L, "last_study_at", Timestamp.valueOf("2026-12-30 11:00:00")));
            if (sql.contains("studio_study_session")) return List.of(Map.of("uid", "u1", "cnt", 5L));
            if (sql.contains("studio_question")) return List.of(Map.of("uid", "u1", "cnt", 9L));
            if (sql.contains("studio_bank")) return List.of(Map.of("uid", "u1", "cnt", 3L));
            if (sql.contains("studio_note")) return List.of(Map.of("uid", "u1", "cnt", 7L));
            if (sql.contains("studio_ai_chat_session")) return List.of(Map.of("uid", "u1", "cnt", 4L));
            if (sql.contains("studio_profile")) return List.of(Map.of("user_id", "u1", "target_school", "河北农业大学", "target_major", "人工智能", "exam_name", "计算机专硕", "daily_goal_hours", 8.0, "phone", "13800000000"));
            return List.of();
        });

        HttpSession s1 = mock(HttpSession.class);
        StudioPrincipal principal = new StudioPrincipal("u1", "student1", "小明", "", true, List.of("p1"));
        SecurityContext ctx = new SecurityContextImpl(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        when(s1.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)).thenReturn(ctx);
        when(s1.getLastAccessedTime()).thenReturn(Timestamp.valueOf("2026-12-30 12:30:00").getTime());
        SessionTracker tracker = mock(SessionTracker.class);
        when(tracker.getActiveSessions()).thenReturn(Set.of(s1));

        UserAdminQueryService service = new UserAdminQueryService(rbacService, jdbc, tracker);
        List<Map<String, Object>> out = service.listUsersWithOverview();

        assertEquals(1, out.size());
        Map<String, Object> u = out.get(0);
        assertEquals("小明", u.get("displayName"));
        assertEquals("/uploads/a.jpg", u.get("avatarUrl"));
        assertEquals(2, u.get("failedCount"));
        assertEquals(1, u.get("onlineCount"));
        assertEquals(3, u.get("permCount")); // OWNER 隐式全量 3 个权限码
        assertEquals(LocalDateTime.of(2026, 12, 30, 12, 30), u.get("lastActiveAt"));
        Map<String, Object> stats = (Map<String, Object>) u.get("stats");
        assertEquals(3661L, stats.get("studySeconds"));
        assertEquals(5L, stats.get("sessionCount"));
        assertEquals(9L, stats.get("questionCount"));
        assertEquals(3L, stats.get("customBankCount"));
        assertEquals(7L, stats.get("noteCount"));
        assertEquals(4L, stats.get("aiChatCount"));
        Map<String, Object> profile = (Map<String, Object>) u.get("profile");
        assertEquals("河北农业大学", profile.get("targetSchool"));
        assertFalse(profile.containsKey("phone"));
        assertFalse(profile.containsKey("examRoom"));
    }
}
