package com.kaoyan.studio.modules.setting;

import com.kaoyan.studio.common.BizException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统级可配置参数（studio_sys_setting 键值表）。
 * 参数面向「管理员在系统治理里改、全站行为随之变化」的场景，读取方每次取最新值，不做进程内缓存。
 */
@Service
public class SystemSettingService {

    /** 注销冷静期天数（0 = 申请后立即注销）。 */
    public static final String KEY_CANCEL_COOLING_DAYS = "account.cancel.cooling-days";
    public static final int DEFAULT_CANCEL_COOLING_DAYS = 3;
    /** 上限防止误填成几万天导致账号「永远挂着注销中」。 */
    public static final int MAX_CANCEL_COOLING_DAYS = 365;

    private final JdbcTemplate jdbc;

    public SystemSettingService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public String get(String key, String defaultValue) {
        if (key == null || key.isBlank()) return defaultValue;
        List<String> values = jdbc.queryForList(
                "SELECT setting_value FROM studio_sys_setting WHERE setting_key=?", String.class, key.trim());
        return values.isEmpty() || values.get(0) == null ? defaultValue : values.get(0);
    }

    public int getInt(String key, int defaultValue) {
        String raw = get(key, null);
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** 写入（不存在则插入），记录最后修改人。 */
    public void put(String key, String value, String updatedBy) {
        jdbc.update("INSERT INTO studio_sys_setting(setting_key, setting_value, updated_by) VALUES(?,?,?) "
                        + "ON DUPLICATE KEY UPDATE setting_value=VALUES(setting_value), updated_by=VALUES(updated_by)",
                key, value, updatedBy);
    }

    /** 注销冷静期天数：读库 + 夹在 0..MAX 之间，脏数据不影响业务判断。 */
    public int cancelCoolingDays() {
        int days = getInt(KEY_CANCEL_COOLING_DAYS, DEFAULT_CANCEL_COOLING_DAYS);
        if (days < 0) return 0;
        return Math.min(days, MAX_CANCEL_COOLING_DAYS);
    }

    public Map<String, Object> accountCancelSetting() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("coolingDays", cancelCoolingDays());
        out.put("maxCoolingDays", MAX_CANCEL_COOLING_DAYS);
        return out;
    }

    public void updateCancelCoolingDays(Integer days, String updatedBy) {
        if (days == null) throw new BizException(400, "请填写注销冷静期天数");
        if (days < 0 || days > MAX_CANCEL_COOLING_DAYS) {
            throw new BizException(400, "注销冷静期需在 0–" + MAX_CANCEL_COOLING_DAYS + " 天之间（0 表示申请后立即注销）");
        }
        put(KEY_CANCEL_COOLING_DAYS, String.valueOf(days), updatedBy);
    }
}
