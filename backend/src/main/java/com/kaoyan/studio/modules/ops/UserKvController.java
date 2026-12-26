package com.kaoyan.studio.modules.ops;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 按账号隔离的轻量界面状态持久化（待办勾选、每日一句自定义提示词等）。
 * 复用 state_entry(uid, state_key) 主键，加 kv: 前缀避免与旧状态键冲突，绝不跨用户读写。
 */
@RestController
@RequestMapping("/api/user-kv")
@PreAuthorize("hasAuthority('study:self')")
public class UserKvController {
    private final JdbcTemplate jdbc;
    private final ObjectMapper om = new ObjectMapper();

    public UserKvController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private String fullKey(String key) {
        String k = key == null ? "" : key.trim();
        if (!k.matches("[A-Za-z0-9_.:-]{1,90}")) throw new BizException("非法的键名");
        return "kv:" + k;
    }

    @GetMapping("/{key}")
    public ApiResult<Map<String, Object>> get(@PathVariable String key) {
        String uid = CurrentUser.uid();
        String sk = fullKey(key);
        List<String> rows = jdbc.queryForList("SELECT value_json FROM state_entry WHERE uid=? AND state_key=?", String.class, uid, sk);
        Object value = null;
        if (!rows.isEmpty() && rows.get(0) != null) {
            try { value = om.readValue(rows.get(0), new TypeReference<Object>() {}); }
            catch (Exception e) { value = rows.get(0); }
        }
        return ApiResult.ok(Map.of("key", key, "value", value == null ? "" : value));
    }

    @PutMapping("/{key}")
    public ApiResult<Void> put(@PathVariable String key, @RequestBody Map<String, Object> body) {
        String uid = CurrentUser.uid();
        String sk = fullKey(key);
        String json;
        try { json = om.writeValueAsString(body.get("value")); }
        catch (Exception e) { throw new BizException("值无法序列化为 JSON"); }
        long ts = System.currentTimeMillis();
        jdbc.update("INSERT INTO state_entry(uid, state_key, value_json, ts) VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE value_json=VALUES(value_json), ts=VALUES(ts)",
                uid, sk, json, ts);
        return ApiResult.ok();
    }
}
