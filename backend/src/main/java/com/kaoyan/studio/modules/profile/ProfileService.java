package com.kaoyan.studio.modules.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.profile.entity.Profile;
import com.kaoyan.studio.modules.profile.mapper.ProfileMapper;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysUserMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.sql.Date;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;

@Service
public class ProfileService {
    private final ProfileMapper mapper;
    private final SysUserMapper userMapper;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;
    private final com.kaoyan.studio.modules.setting.SystemSettingService systemSettingService;

    @Value("${kaoyan.upload-dir:data/uploads}")
    private String uploadDir;

    /** 档案白名单：JSON 字段名 -> 数据库列名（字符长度上限另行校验） */
    private static final List<String> TEXT_FIELDS = List.of(
            "name", "gender", "phone", "email", "city", "hometown",
            "school", "major", "degree", "grade",
            "targetSchool", "targetMajor", "targetRegion", "targetType", "targetCode",
            "examName", "examRoom"
    );
    private static final Map<String, Integer> MAX_LEN = Map.ofEntries(
            Map.entry("name", 80), Map.entry("gender", 16), Map.entry("phone", 40), Map.entry("email", 120),
            Map.entry("city", 60), Map.entry("hometown", 60), Map.entry("school", 120), Map.entry("major", 120),
            Map.entry("degree", 40), Map.entry("grade", 40), Map.entry("targetSchool", 120), Map.entry("targetMajor", 120),
            Map.entry("targetRegion", 60), Map.entry("targetType", 40), Map.entry("targetCode", 40),
            Map.entry("examName", 120), Map.entry("examRoom", 120)
    );
    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("name", "姓名"), Map.entry("gender", "性别"), Map.entry("phone", "手机号"), Map.entry("email", "邮箱"),
            Map.entry("city", "所在城市"), Map.entry("hometown", "家乡籍贯"), Map.entry("school", "本科院校"), Map.entry("major", "本科专业"),
            Map.entry("degree", "学历学位"), Map.entry("grade", "年级"), Map.entry("targetSchool", "目标院校"), Map.entry("targetMajor", "目标专业"),
            Map.entry("targetRegion", "目标地区"), Map.entry("targetType", "学位类型"), Map.entry("targetCode", "专业代码"),
            Map.entry("examName", "考试名称"), Map.entry("examRoom", "考场考点")
    );

    public ProfileService(ProfileMapper mapper, SysUserMapper userMapper, JdbcTemplate jdbc,
                          ObjectMapper objectMapper, AuditService auditService,
                          com.kaoyan.studio.modules.setting.SystemSettingService systemSettingService) {
        this.mapper = mapper;
        this.userMapper = userMapper;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
        this.systemSettingService = systemSettingService;
    }

    public Profile getMine() {
        String uid = CurrentUser.uid();
        Profile p = mapper.selectById(uid);
        if (p == null) {
            p = new Profile();
            p.setUserId(uid);
            p.setName(CurrentUser.principalOrNull() == null ? "" : CurrentUser.principalOrNull().getDisplayName());
            mapper.insert(p);
        }
        return p;
    }

    /** 个人中心聚合视图：账号元信息（含中文角色名）+ 学习考研档案 */
    public Map<String, Object> getCenter() {
        String uid = CurrentUser.uid();
        SysUser u = userMapper.selectById(uid);
        Map<String, Object> account = new LinkedHashMap<>();
        account.put("uid", uid);
        account.put("username", u != null ? u.getUsername() : CurrentUser.username());
        String dn = u != null && u.getDisplayName() != null && !u.getDisplayName().isBlank()
                ? u.getDisplayName() : (u != null ? u.getUsername() : "");
        account.put("displayName", dn);
        account.put("avatarUrl", u != null ? u.getAvatarUrl() : null);
        account.put("status", u != null ? u.getStatus() : "ACTIVE");
        account.put("lastLoginAt", u != null ? u.getLastLoginAt() : null);
        account.put("createdAt", u != null ? u.getCreatedAt() : null);
        // 注销冷静期：requested=true 时个人中心展示截止时间与撤销入口
        account.put("cancelRequestedAt", u != null ? u.getCancelRequestedAt() : null);
        account.put("cancelEffectiveAt", u != null ? u.getCancelEffectiveAt() : null);
        account.put("cancelCoolingDays", systemSettingService.cancelCoolingDays());
        List<Map<String, Object>> roles = jdbc.queryForList(
                "SELECT r.code, r.name FROM studio_sys_role r JOIN studio_sys_user_role ur ON ur.role_id = r.id " +
                        "WHERE ur.user_id = ? ORDER BY r.sort_order, r.id", uid);
        account.put("roles", roles);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", account);
        out.put("profile", getMine());
        return out;
    }

    /**
     * 保存本人资料：白名单字段更新；显式传 null 或空串的字段会写入 NULL（修复旧 updateById 无法清空的问题）。
     * 若携带 displayName，同步更新账号昵称（仅限本人）。
     */
    @Transactional
    public Map<String, Object> saveMine(Map<String, Object> body) {
        getMine();
        String uid = CurrentUser.uid();
        List<String> sets = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        List<String> changed = new ArrayList<>();

        for (String field : TEXT_FIELDS) {
            if (!body.containsKey(field)) continue;
            String val = cleanText(body.get(field), MAX_LEN.get(field), LABELS.get(field));
            if ("phone".equals(field) && val != null && !val.matches("^[0-9+\\-\\s()]{5,25}$")) {
                throw new BizException("手机号格式不正确，请填写 5–25 位数字或联系电话字符");
            }
            if ("email".equals(field) && val != null && !val.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
                throw new BizException("邮箱格式不正确，请检查 @ 与域名部分");
            }
            sets.add(toColumn(field) + "=?");
            args.add(val);
            changed.add(field);
        }

        for (String field : List.of("birthday", "examDate", "prepStart")) {
            if (!body.containsKey(field)) continue;
            sets.add(toColumn(field) + "=?");
            args.add(parseDate(body.get(field), LABEL_DATE.get(field)));
            changed.add(field);
        }

        if (body.containsKey("dailyGoalHours")) {
            Object v = body.get("dailyGoalHours");
            BigDecimal bd = null;
            if (v != null && !String.valueOf(v).isBlank()) {
                try {
                    bd = new BigDecimal(String.valueOf(v)).setScale(1, RoundingMode.HALF_UP);
                } catch (NumberFormatException e) {
                    throw new BizException("每日目标学习时长格式不正确");
                }
                if (bd.compareTo(BigDecimal.ZERO) < 0 || bd.compareTo(new BigDecimal("24")) > 0) {
                    throw new BizException("每日目标学习时长需在 0–24 小时之间");
                }
            }
            sets.add("daily_goal_hours=?");
            args.add(bd);
            changed.add("dailyGoalHours");
        }

        if (body.containsKey("dailyGoalQs")) {
            Object v = body.get("dailyGoalQs");
            Integer qs = null;
            if (v != null && !String.valueOf(v).isBlank()) {
                try {
                    BigDecimal bd = new BigDecimal(String.valueOf(v));
                    qs = bd.intValueExact();
                } catch (ArithmeticException | NumberFormatException e) {
                    throw new BizException("每日目标题数需为整数");
                }
                if (qs < 0 || qs > 100000) throw new BizException("每日目标题数需在 0–100000 之间");
            }
            sets.add("daily_goal_qs=?");
            args.add(qs);
            changed.add("dailyGoalQs");
        }

        if (body.containsKey("subjects")) {
            Object v = body.get("subjects");
            String json = null;
            if (v != null) {
                if (!(v instanceof List<?> list)) throw new BizException("备考科目格式不正确");
                LinkedHashSet<String> cleaned = new LinkedHashSet<>();
                for (Object item : list) {
                    String s = item == null ? "" : String.valueOf(item).trim();
                    if (s.isEmpty()) continue;
                    if (s.length() > 32) throw new BizException("备考科目编码过长");
                    cleaned.add(s);
                }
                if (cleaned.size() > 20) throw new BizException("备考科目最多选择 20 项");
                json = writeJson(new ArrayList<>(cleaned));
            }
            sets.add("subjects_json=?");
            args.add(json);
            changed.add("subjects");
        }

        if (body.containsKey("extraJson")) {
            Object v = body.get("extraJson");
            String json = null;
            if (v != null) {
                if (v instanceof String s) {
                    String t = s.trim();
                    if (!t.isEmpty()) {
                        try { v = objectMapper.readTree(t); json = t; } catch (Exception e) { throw new BizException("扩展数据不是合法的 JSON"); }
                    } else {
                        json = null;
                    }
                }
                if (json == null && v != null && !(v instanceof String)) {
                    if (v instanceof Map<?, ?> map && map.get("examDays") != null) {
                        Object ed = map.get("examDays");
                        try {
                            int days = new BigDecimal(String.valueOf(ed)).intValueExact();
                            if (days < 1 || days > 30) throw new BizException("考试天数需在 1–30 天之间");
                        } catch (ArithmeticException | NumberFormatException ex) {
                            throw new BizException("考试天数需为 1–30 之间的整数");
                        }
                    }
                    json = writeJson(v);
                }
            }
            sets.add("extra_json=?");
            args.add(json);
            changed.add("extraJson");
        }

        if (!sets.isEmpty()) {
            sets.add("updated_at=NOW(3)");
            args.add(uid);
            jdbc.update("UPDATE studio_profile SET " + String.join(", ", sets) + " WHERE user_id=?", args.toArray());
        }

        if (body.containsKey("displayName")) {
            String dn = body.get("displayName") == null ? "" : String.valueOf(body.get("displayName")).trim();
            if (dn.isEmpty()) throw new BizException("用户昵称不能为空");
            if (dn.length() > 64) throw new BizException("用户昵称最多 64 个字");
            SysUser u = userMapper.selectById(uid);
            if (u != null) {
                u.setDisplayName(dn);
                userMapper.updateById(u);
            }
            changed.add("displayName");
        }

        if (!changed.isEmpty()) {
            auditService.record("profile.update", "user", uid, Map.of("fields", changed));
        }
        return getCenter();
    }

    /** 兼容旧的实体直传入口（内部不直接暴露），统一走 Map 白名单 */
    @Transactional
    public Map<String, Object> saveMine(Profile body) {
        Map<String, Object> map = objectMapper.convertValue(body, Map.class);
        map.remove("userId");
        map.remove("createdAt");
        map.remove("updatedAt");
        return saveMine(map);
    }

    private static final Map<String, String> LABEL_DATE = Map.of("birthday", "出生日期", "examDate", "初试日期", "prepStart", "备考开始日期");

    /**
     * 上传并立即生效本人头像（限 png/jpg/jpeg/webp/gif，≤5MB，禁止 SVG 防脚本注入）。
     */
    public String saveAvatar(MultipartFile file) {
        String uid = CurrentUser.uid();
        if (file == null || file.isEmpty()) throw new BizException("请选择要上传的头像图片");
        if (file.getSize() > 5L * 1024 * 1024) throw new BizException("头像图片不能超过 5MB");

        String orig = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String lowerName = orig.toLowerCase(Locale.ROOT);
        String ext;
        if (lowerName.endsWith(".png")) ext = ".png";
        else if (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) ext = ".jpg";
        else if (lowerName.endsWith(".webp")) ext = ".webp";
        else if (lowerName.endsWith(".gif")) ext = ".gif";
        else throw new BizException("头像仅支持 PNG、JPG、JPEG、WebP、GIF 格式（不支持 SVG）");

        String mime = String.valueOf(file.getContentType() == null ? "" : file.getContentType()).toLowerCase(Locale.ROOT);
        if (!mime.startsWith("image/") || mime.contains("svg")) {
            throw new BizException("上传的文件不是有效图片格式");
        }

        try {
            File dir = new File(new File(uploadDir).getAbsoluteFile(), "avatars");
            if (!dir.exists() && !dir.mkdirs()) throw new BizException("无法创建头像存储目录");
            String fname = "av_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + ext;
            File target = new File(dir, fname);
            file.transferTo(target);
            String relPath = "avatars/" + fname;
            String url = "/uploads/" + relPath;
            jdbc.update("INSERT INTO studio_sys_file(uid, original_name, rel_path, mime, size_bytes) VALUES(?,?,?,?,?)",
                    uid, orig.isEmpty() ? fname : orig, relPath, file.getContentType(), target.length());

            List<String> urls = jdbc.query("SELECT avatar_url FROM studio_sys_user WHERE id=?", (rs, i) -> rs.getString(1), uid);
            String oldUrl = urls.isEmpty() ? null : urls.get(0);
            jdbc.update("UPDATE studio_sys_user SET avatar_url=?, updated_at=NOW(3) WHERE id=?", url, uid);
            deleteOldAvatarFile(oldUrl);
            auditService.record("profile.avatar.update", "user", uid, null);
            return url;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("头像保存失败：" + e.getMessage());
        }
    }

    /** 恢复默认头像（置空 avatar_url，前端回退为昵称首字）。 */
    public void clearAvatar() {
        String uid = CurrentUser.uid();
        List<String> urls = jdbc.query("SELECT avatar_url FROM studio_sys_user WHERE id=?", (rs, i) -> rs.getString(1), uid);
        String oldUrl = urls.isEmpty() ? null : urls.get(0);
        jdbc.update("UPDATE studio_sys_user SET avatar_url=NULL, updated_at=NOW(3) WHERE id=?", uid);
        deleteOldAvatarFile(oldUrl);
        auditService.record("profile.avatar.clear", "user", uid, null);
    }

    private void deleteOldAvatarFile(String oldUrl) {
        try {
            if (oldUrl != null && oldUrl.startsWith("/uploads/avatars/")) {
                String rel = oldUrl.substring("/uploads/".length());
                if (!rel.contains("..") && !rel.contains("\\") && rel.startsWith("avatars/")) {
                    jdbc.update("DELETE FROM studio_sys_file WHERE rel_path = ?", rel);
                    File f = new File(new File(uploadDir).getAbsoluteFile(), rel);
                    Files.deleteIfExists(f.toPath());
                }
            }
        } catch (Exception ex) {
            org.slf4j.LoggerFactory.getLogger(ProfileService.class).warn("清理旧头像文件失败: {}", ex.getMessage());
        }
    }

    private static String cleanText(Object v, int maxLen, String label) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        if (s.length() > maxLen) throw new BizException(label + "过长（最多 " + maxLen + " 字）");
        return s;
    }

    private static Date parseDate(Object v, String label) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        if (!s.matches("^\\d{4}-\\d{2}-\\d{2}$")) throw new BizException(label + "格式不正确，应为 YYYY-MM-DD");
        try {
            LocalDate d = LocalDate.parse(s, DateTimeFormatter.ISO_LOCAL_DATE.withResolverStyle(ResolverStyle.STRICT));
            return Date.valueOf(d);
        } catch (Exception e) {
            throw new BizException(label + "不是有效的日期（如 2 月没有 30 号）");
        }
    }

    private String writeJson(Object v) {
        try { return objectMapper.writeValueAsString(v); } catch (Exception e) { throw new BizException("JSON 序列化失败"); }
    }

    private static String toColumn(String field) {
        StringBuilder sb = new StringBuilder();
        for (char c : field.toCharArray()) {
            if (Character.isUpperCase(c)) sb.append('_').append(Character.toLowerCase(c));
            else sb.append(c);
        }
        return sb.toString();
    }
}
