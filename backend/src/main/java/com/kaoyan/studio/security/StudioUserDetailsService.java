package com.kaoyan.studio.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class StudioUserDetailsService implements UserDetailsService {
    private final JdbcTemplate jdbc;

    public StudioUserDetailsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username, password_hash, display_name, status, locked_until, must_change, NOW(3) AS now_ts FROM studio_sys_user WHERE username = ?",
                username);
        if (rows.isEmpty()) throw new UsernameNotFoundException("用户不存在");
        Map<String, Object> u = rows.get(0);
        String uid = String.valueOf(u.get("id"));
        boolean active = "ACTIVE".equals(String.valueOf(u.get("status")));
        boolean locked = u.get("locked_until") != null
                && ((java.sql.Timestamp) u.get("locked_until")).compareTo((java.sql.Timestamp) u.get("now_ts")) > 0;

        List<String> perms = jdbc.queryForList("""
                SELECT DISTINCT rp.permission_code
                  FROM studio_sys_user_role ur
                  JOIN studio_sys_role r ON r.id = ur.role_id
                  JOIN studio_sys_role_permission rp ON rp.role_id = r.id
                 WHERE ur.user_id = ?
                """, String.class, uid);
        List<String> roles = jdbc.queryForList(
                "SELECT r.code FROM studio_sys_user_role ur JOIN studio_sys_role r ON r.id = ur.role_id WHERE ur.user_id = ?",
                String.class, uid);
        java.util.Set<String> granted = new java.util.LinkedHashSet<>(perms);
        for (String r : roles) granted.add("ROLE_" + r);
        if (roles.contains("OWNER")) {
            granted.addAll(jdbc.queryForList("SELECT code FROM studio_sys_permission", String.class));
            granted.add("system:admin");
        }
        perms = new java.util.ArrayList<>(granted);
        boolean mustChange = u.get("must_change") instanceof Boolean b ? b
                : u.get("must_change") != null && ((Number) u.get("must_change")).intValue() != 0;
        StudioPrincipal p = new StudioPrincipal(uid, (String) u.get("username"),
                (String) u.get("display_name"), (String) u.get("password_hash"),
                active && !locked, mustChange, perms);
        return p;
    }
}
