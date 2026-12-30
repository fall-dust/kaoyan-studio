package com.kaoyan.studio.modules.rbac;

import com.kaoyan.studio.security.SessionTracker;
import com.kaoyan.studio.security.StudioPrincipal;
import jakarta.servlet.http.HttpSession;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * 系统治理「用户与角色」只读聚合查询：在 RbacService.listUsers() 原有契约之上，
 * 批量补齐头像/失败次数、在线会话与最近活跃时间、业务权限码集合、学习画像统计与脱敏备考目标摘要。
 * 所有统计均按 uid 一次 GROUP BY 聚合，避免逐用户 N+1 查询。
 */
@Service
public class UserAdminQueryService {
    private final RbacService rbacService;
    private final JdbcTemplate jdbc;
    private final SessionTracker sessionTracker;

    public UserAdminQueryService(RbacService rbacService, JdbcTemplate jdbc, SessionTracker sessionTracker) {
        this.rbacService = rbacService;
        this.jdbc = jdbc;
        this.sessionTracker = sessionTracker;
    }

    public List<Map<String, Object>> listUsersWithOverview() {
        List<Map<String, Object>> baseList = rbacService.listUsers();
        if (baseList.isEmpty()) return baseList;

        Map<String, Map<String, Object>> userById = new LinkedHashMap<>();
        Map<String, String> usernameToUid = new HashMap<>();
        for (Map<String, Object> m : baseList) {
            String id = String.valueOf(m.get("id"));
            userById.put(id, m);
            if (m.get("username") != null) usernameToUid.put(String.valueOf(m.get("username")), id);
        }

        // 1. 头像、失败次数、资料更新时间（listUsers 原契约未返回的列）
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT id, avatar_url, failed_count, updated_at FROM studio_sys_user")) {
            Map<String, Object> m = userById.get(String.valueOf(row.get("id")));
            if (m != null) {
                m.put("avatarUrl", row.get("avatar_url"));
                m.put("failedCount", row.get("failed_count") == null ? 0 : ((Number) row.get("failed_count")).intValue());
                m.put("updatedAt", toLocalDateTime(row.get("updated_at")));
            }
        }

        // 2. 业务权限码集合与数量（口径与 StudioUserDetailsService 一致：角色业务码去重，OWNER 隐式全量）
        Map<String, Set<String>> permByUid = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("""
                SELECT DISTINCT ur.user_id, rp.permission_code
                  FROM studio_sys_user_role ur
                  JOIN studio_sys_role_permission rp ON rp.role_id = ur.role_id
                """)) {
            permByUid.computeIfAbsent(String.valueOf(row.get("user_id")), k -> new TreeSet<>())
                    .add(String.valueOf(row.get("permission_code")));
        }
        List<String> allPermCodes = jdbc.queryForList("SELECT code FROM studio_sys_permission", String.class);
        for (Map<String, Object> m : baseList) {
            String uid = String.valueOf(m.get("id"));
            Set<String> codes = new TreeSet<>(permByUid.getOrDefault(uid, Set.of()));
            @SuppressWarnings("unchecked")
            List<String> roleCodes = m.get("roles") instanceof List<?> list ? (List<String>) list : List.of();
            if (roleCodes.contains("OWNER")) {
                codes.addAll(allPermCodes);
                codes.add("system:admin");
            }
            m.put("permCodes", new ArrayList<>(codes));
            m.put("permCount", codes.size());
        }

        // 3. 在线会话数与该用户在线会话最近一次请求时间（仅统计已认证登录会话，匿名会话不计）
        Map<String, Integer> onlineCount = new HashMap<>();
        Map<String, LocalDateTime> onlineLastAccess = new HashMap<>();
        for (HttpSession s : new ArrayList<>(sessionTracker.getActiveSessions())) {
            try {
                Object attr = s.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
                if (!(attr instanceof SecurityContext ctx)) continue;
                Authentication auth = ctx.getAuthentication();
                if (auth == null || !auth.isAuthenticated()) continue;
                String uid = null;
                if (auth.getPrincipal() instanceof StudioPrincipal sp) uid = sp.getUid();
                if (uid == null || !userById.containsKey(uid)) uid = usernameToUid.get(auth.getName());
                if (uid == null) continue;
                onlineCount.merge(uid, 1, Integer::sum);
                LocalDateTime accessAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(s.getLastAccessedTime()), ZoneId.systemDefault());
                onlineLastAccess.merge(uid, accessAt, (a, b) -> a.isAfter(b) ? a : b);
            } catch (IllegalStateException ignored) {
                // 并发下已失效的会话忽略
            }
        }

        // 4. 学习时长与最近学习时间、批次/私有题/自建题库/笔记/AI 会话计数（GROUP BY uid 聚合）
        Map<String, Long> studySec = new HashMap<>();
        Map<String, LocalDateTime> lastStudyAt = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT uid, COALESCE(SUM(seconds), 0) AS total_sec, MAX(created_at) AS last_study_at FROM studio_study_time_log GROUP BY uid")) {
            String uid = String.valueOf(row.get("uid"));
            studySec.put(uid, row.get("total_sec") == null ? 0L : ((Number) row.get("total_sec")).longValue());
            lastStudyAt.put(uid, toLocalDateTime(row.get("last_study_at")));
        }
        Map<String, Long> sessionCount = countByUid("SELECT uid, COUNT(*) AS cnt FROM studio_study_session GROUP BY uid");
        Map<String, Long> questionCount = countByUid("SELECT uid, COUNT(*) AS cnt FROM studio_question WHERE uid IS NOT NULL AND scope_type = 'USER' GROUP BY uid");
        Map<String, Long> customBankCount = countByUid("SELECT uid, COUNT(*) AS cnt FROM studio_bank WHERE uid IS NOT NULL AND kind = 'CUSTOM' GROUP BY uid");
        Map<String, Long> noteCount = countByUid("SELECT uid, COUNT(*) AS cnt FROM studio_note GROUP BY uid");
        Map<String, Long> aiChatCount = countByUid("SELECT uid, COUNT(*) AS cnt FROM studio_ai_chat_session GROUP BY uid");

        // 5. 备考目标摘要（显式字段白名单，绝不透传手机号/住址/生日/考场等敏感列）
        Map<String, Map<String, Object>> profileByUid = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT user_id, target_school, target_major, exam_name, exam_date, daily_goal_hours, daily_goal_qs FROM studio_profile")) {
            Map<String, Object> p = new LinkedHashMap<>();
            putIfNotNull(p, "targetSchool", row.get("target_school"));
            putIfNotNull(p, "targetMajor", row.get("target_major"));
            putIfNotNull(p, "examName", row.get("exam_name"));
            putIfNotNull(p, "examDate", row.get("exam_date"));
            putIfNotNull(p, "dailyGoalHours", row.get("daily_goal_hours"));
            putIfNotNull(p, "dailyGoalQs", row.get("daily_goal_qs"));
            if (!p.isEmpty()) profileByUid.put(String.valueOf(row.get("user_id")), p);
        }

        for (Map<String, Object> m : baseList) {
            String uid = String.valueOf(m.get("id"));
            int oc = onlineCount.getOrDefault(uid, 0);
            m.put("onlineCount", oc);
            m.put("isOnline", oc > 0);

            LocalDateTime lastActive = toLocalDateTime(m.get("lastLoginAt"));
            lastActive = later(lastActive, onlineLastAccess.get(uid));
            lastActive = later(lastActive, lastStudyAt.get(uid));
            m.put("lastActiveAt", lastActive);

            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("studySeconds", studySec.getOrDefault(uid, 0L));
            stats.put("sessionCount", sessionCount.getOrDefault(uid, 0L));
            stats.put("questionCount", questionCount.getOrDefault(uid, 0L));
            stats.put("customBankCount", customBankCount.getOrDefault(uid, 0L));
            stats.put("noteCount", noteCount.getOrDefault(uid, 0L));
            stats.put("aiChatCount", aiChatCount.getOrDefault(uid, 0L));
            m.put("stats", stats);
            m.put("profile", profileByUid.get(uid));
        }
        return baseList;
    }

    private Map<String, Long> countByUid(String sql) {
        Map<String, Long> map = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(sql)) {
            Object v = row.get("cnt");
            map.put(String.valueOf(row.get("uid")), v == null ? 0L : ((Number) v).longValue());
        }
        return map;
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null && !(value instanceof String s && s.isBlank())) map.put(key, value);
    }

    private static LocalDateTime toLocalDateTime(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime ldt) return ldt;
        if (v instanceof Timestamp ts) return ts.toLocalDateTime();
        return null;
    }

    private static LocalDateTime later(LocalDateTime a, LocalDateTime b) {
        if (a == null) return b;
        if (b == null) return a;
        return b.isAfter(a) ? b : a;
    }
}
