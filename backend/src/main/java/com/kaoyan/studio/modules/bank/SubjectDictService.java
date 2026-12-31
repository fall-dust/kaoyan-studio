package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 我的科目（uid 个人命名空间）与固定题型。
 * - 科目不再属于全局平台字典：每个用户拥有自己的科目行，初始模板可改名、可删除，无内置不可删特权。
 * - 题型只支持固定四种（choice/multi/fill/essay），决定录入与判分协议，不开放动态字典 CRUD。
 */
@Service
public class SubjectDictService {
    private static final Pattern TAG_TYPES = Pattern.compile("^(info|success|warning|error|#[0-9A-Fa-f]{6})$");
    private static final Set<String> FIXED_QTYPE_CODES = Set.of("choice", "multi", "fill", "essay");

    /** 新用户初始科目模板；同时作为「公共空间绑定科目」自动补齐时的名称与配色来源。 */
    private static final List<Map<String, Object>> DEFAULT_SUBJECTS = List.of(
            seedRow("408", "计算机学科专业基础", "info", 10),
            seedRow("302", "数学（二）", "success", 20),
            seedRow("db", "数据库", "warning", 30),
            seedRow("204", "英语（二）", "info", 40)
    );

    private final JdbcTemplate jdbc;
    private final AuditService auditService;
    private final OwnershipGuard guard;

    public SubjectDictService(JdbcTemplate jdbc, AuditService auditService, OwnershipGuard guard) {
        this.jdbc = jdbc;
        this.auditService = auditService;
        this.guard = guard;
    }

    public static List<Map<String, Object>> fixedQtypes() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(qtypeRow("choice", "选择题", 10));
        list.add(qtypeRow("multi", "多选题", 20));
        list.add(qtypeRow("fill", "填空题", 30));
        list.add(qtypeRow("essay", "解答/综合题", 40));
        return list;
    }

    private static Map<String, Object> qtypeRow(String code, String name, int sort) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("name", name);
        m.put("sortOrder", sort);
        m.put("builtin", true);
        m.put("fixed", true);
        return m;
    }

    public Map<String, Object> catalog() {
        String uid = CurrentUser.uidOrNull();
        if (uid != null) ensureBoundSubjects(uid);
        List<Map<String, Object>> subjects = uid == null ? List.of() : subjectsOf(uid);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subjects", subjects);
        out.put("qtypes", fixedQtypes());
        out.put("canManage", uid != null); // 任何登录用户都能管理自己的科目；题型只读
        return out;
    }

    /** 新用户初始科目模板；由用户创建流程显式调用一次，不会在用户主动删除后复活。 */
    @Transactional
    public void seedDefaultsForUser(String uid) {
        if (uid == null || uid.isBlank()) return;
        for (Map<String, Object> d : DEFAULT_SUBJECTS) {
            jdbc.update("INSERT IGNORE INTO studio_user_subject(uid, code, name, tag_type, sort_order) VALUES(?,?,?,?,?)",
                    uid, d.get("code"), d.get("name"), d.get("tagType"), d.get("sortOrder"));
        }
    }

    /**
     * 公共空间的环境变量 scope 是对全体用户生效的科目口径：一旦某个 ACTIVE 的公共空间绑定了科目，
     * 该科目必须出现在每个用户的「我的科目」里（缺失即按内置模板补齐），否则用户在自己的空间里无科目可选。
     * 只有该空间改为私有（或删除）后，科目才从公共绑定中释放，用户才能自行删除。
     *
     * @return 本次为新补齐的科目数量
     */
    public int ensureBoundSubjects(String uid) {
        if (uid == null || uid.isBlank()) return 0;
        int created = 0;
        for (String code : publicBoundCodes()) {
            if (ownsCode(uid, code)) continue;
            if (insertBoundSubject(uid, code)) created++;
        }
        return created;
    }

    /** 公共空间（visibility=PUBLIC 且 ACTIVE）已绑定的科目代码集合，已归一化并去重。 */
    public List<String> publicBoundCodes() {
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        for (Map<String, Object> r : publicScopeRefs()) {
            String sc = r.get("sc") == null ? null : String.valueOf(r.get("sc"));
            String code = SubjectCodes.normalizeScopeFilter(sc);
            if (code != null && SubjectCodes.isValidCode(code)) codes.add(code);
        }
        return new ArrayList<>(codes);
    }

    /** 绑定了指定科目的公共空间名称（用于删除阻断与前端提示）。 */
    private List<String> publicSpacesBinding(String code) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> r : publicScopeRefs()) {
            String sc = SubjectCodes.normalizeScopeFilter(r.get("sc") == null ? null : String.valueOf(r.get("sc")));
            if (code.equals(sc)) names.add(String.valueOf(r.get("name")));
        }
        return names;
    }

    private List<Map<String, Object>> publicScopeRefs() {
        return jdbc.queryForList("SELECT name, JSON_UNQUOTE(JSON_EXTRACT(settings_json, '$.env.scope')) AS sc "
                + "FROM studio_subsystem WHERE status='ACTIVE' AND visibility='PUBLIC'");
    }

    /** 按内置模板补齐一条用户科目；同名科目已被本人占用时换一个可辨识的名称，保证代码一定落地。 */
    private boolean insertBoundSubject(String uid, String code) {
        Map<String, Object> tpl = DEFAULT_SUBJECTS.stream()
                .filter(d -> code.equals(String.valueOf(d.get("code")))).findFirst().orElse(null);
        String name = tpl == null ? code : String.valueOf(tpl.get("name"));
        String tag = tpl == null ? "info" : String.valueOf(tpl.get("tagType"));
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 100) FROM studio_user_subject WHERE uid=?", Integer.class, uid);
        int sortOrder = (max == null ? 100 : max) + 10;
        for (int attempt = 0; attempt < 2; attempt++) {
            String candidate = attempt == 0 ? name : fitName(name, "（" + code + "）");
            try {
                jdbc.update("INSERT INTO studio_user_subject(uid, code, name, tag_type, sort_order) VALUES(?,?,?,?,?)",
                        uid, code, candidate, tag, sortOrder);
                return true;
            } catch (DuplicateKeyException e) {
                if (ownsCode(uid, code)) return false; // 并发补齐或已存在，无需再插
            }
        }
        return false;
    }

    private static String fitName(String base, String suffix) {
        int max = 60;
        if (suffix.length() >= max) return suffix.substring(0, max);
        if (base.length() + suffix.length() <= max) return base + suffix;
        return base.substring(0, max - suffix.length()) + suffix;
    }

    private static Map<String, Object> seedRow(String code, String name, String tag, int sort) {
        Map<String, Object> m = new HashMap<>();
        m.put("code", code); m.put("name", name); m.put("tagType", tag); m.put("sortOrder", sort);
        return m;
    }

    public List<Map<String, Object>> subjectsOf(String uid) {
        if (uid == null) return List.of();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, code, name, tag_type, sort_order FROM studio_user_subject WHERE uid=? ORDER BY sort_order, id", uid);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(viewRow(uid, r));
        return out;
    }

    /**
     * 管理列表：
     * - questionCount / spaceCount 展示「当前账号可见/可访问」的题目与空间引用计数（与左侧空间轨可见口径一致）。
     * - canDelete / deleteBlockReasons 阻断三类占用：本人本地题、本人私有空间、公共空间绑定的科目。
     *   其中公共空间绑定由管理员设置，用户无权单方面解除；只有空间被改为私有后，该科目才可由用户删除。
     */
    public List<Map<String, Object>> manageList() {
        String uid = CurrentUser.uid();
        ensureBoundSubjects(uid);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, code, name, tag_type, sort_order FROM studio_user_subject WHERE uid=? ORDER BY sort_order, id", uid);
        List<Map<String, Object>> spaceRefs = jdbc.queryForList(
                "SELECT name, uid, visibility, JSON_UNQUOTE(JSON_EXTRACT(settings_json, '$.env.scope')) AS sc FROM studio_subsystem WHERE status='ACTIVE' AND (visibility='PUBLIC' OR uid=?)", uid);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = viewRow(uid, r);
            String code = String.valueOf(r.get("code"));
            int localQCount = ((Number) m.get("localQuestionCount")).intValue();
            List<String> sampleQids = jdbc.queryForList(
                    "SELECT qid FROM studio_question WHERE scope_type='USER' AND uid=? AND subject_code=? ORDER BY id LIMIT 5", String.class, uid, code);
            List<String> spaces = new ArrayList<>();
            List<String> mySpaces = new ArrayList<>();
            List<String> publicSpaces = new ArrayList<>();
            for (Map<String, Object> s : spaceRefs) {
                String sc = SubjectCodes.normalizeScopeFilter(s.get("sc") == null ? null : String.valueOf(s.get("sc")));
                if (code.equals(sc)) {
                    String sName = String.valueOf(s.get("name"));
                    spaces.add(sName);
                    boolean isPublic = "PUBLIC".equals(String.valueOf(s.get("visibility")));
                    if (isPublic) publicSpaces.add(sName);
                    // 只有本人的私有空间才构成个人侧删除阻断；公共空间由管理员治理，另行阻断
                    else if (uid.equals(s.get("uid"))) mySpaces.add(sName);
                }
            }
            List<String> reasons = blockReasons(localQCount, sampleQids, mySpaces, publicSpaces);
            m.put("sampleQids", sampleQids);
            m.put("spaceCount", spaces.size());
            m.put("spaceRefs", spaces);
            m.put("mySpaceCount", mySpaces.size());
            m.put("publicSpaceRefs", publicSpaces);
            m.put("boundByPublicSpace", !publicSpaces.isEmpty());
            m.put("canDelete", reasons.isEmpty());
            m.put("deleteBlockReasons", reasons);
            out.add(m);
        }
        return out;
    }

    private List<String> blockReasons(int qCount, List<String> sampleQids, List<String> mySpaces, List<String> publicSpaces) {
        List<String> reasons = new ArrayList<>();
        if (qCount > 0) reasons.add("有 " + qCount + " 道我的本地题目正在使用此科目"
                + (sampleQids.isEmpty() ? "" : "（样例题号：" + String.join("、", sampleQids) + "）") + "，请先批量改到其他科目。");
        if (!mySpaces.isEmpty()) reasons.add("有 " + mySpaces.size() + " 个我的空间把此科目设为范围（" + String.join("、", mySpaces.stream().limit(3).toList()) + "），请先调整这些空间的 env.scope。");
        if (!publicSpaces.isEmpty()) reasons.add("该科目已被 " + publicSpaces.size() + " 个公共空间设为范围（" + String.join("、", publicSpaces.stream().limit(3).toList())
                + "）。公共空间由管理员维护，需管理员把空间改为私有（或取消 scope）后，你才能删除该科目。");
        return reasons;
    }

    private Map<String, Object> viewRow(String uid, Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        String code = String.valueOf(r.get("code"));
        m.put("id", r.get("id"));
        m.put("code", code);
        m.put("name", r.get("name"));
        m.put("tagType", r.get("tag_type"));
        m.put("sortOrder", r.get("sort_order"));
        m.put("builtin", false);
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");
        List<Object> qcArgs = new ArrayList<>();
        qcArgs.add(code);
        qcArgs.addAll(rc.args());
        Integer qc = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question q WHERE q.subject_code=? AND ("
                + rc.sql() + ")", Integer.class, qcArgs.toArray());
        Integer lqc = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question WHERE scope_type='USER' AND uid=? AND subject_code=?",
                Integer.class, uid, code);
        m.put("questionCount", qc == null ? 0 : qc);
        m.put("localQuestionCount", lqc == null ? 0 : lqc);
        return m;
    }

    @Transactional
    public Map<String, Object> createSubject(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        String name = validName(body.get("name"));
        String tagType = validTagType(body.get("tagType"));
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 100) FROM studio_user_subject WHERE uid=?", Integer.class, uid);
        int sortOrder = body.get("sortOrder") == null ? (max == null ? 100 : max + 10) : toInt(body.get("sortOrder"), 100);
        String code = nextLocalCode(uid);
        try {
            jdbc.update("INSERT INTO studio_user_subject(uid, code, name, tag_type, sort_order) VALUES(?,?,?,?,?)",
                    uid, code, name, tagType, sortOrder);
        } catch (DuplicateKeyException e) {
            throw new BizException(409, "我的科目中已存在同名科目「" + name + "」");
        }
        auditService.record("my-subject.create", "user_subject", code, Map.of("name", name));
        return singleView(uid, code);
    }

    @Transactional
    public Map<String, Object> updateSubject(String rawCode, Map<String, Object> body) {
        String uid = CurrentUser.uid();
        String code = SubjectCodes.normalizeScopeFilter(rawCode);
        List<Map<String, Object>> locked = jdbc.queryForList(
                "SELECT code, name, tag_type, sort_order FROM studio_user_subject WHERE uid=? AND code=? FOR UPDATE",
                uid, code);
        if (locked.isEmpty()) throw new BizException(404, "科目不存在或不属于我：" + rawCode);
        Map<String, Object> old = locked.get(0);
        String name = body.containsKey("name") ? validName(body.get("name")) : String.valueOf(old.get("name"));
        String tagType = body.containsKey("tagType") ? validTagType(body.get("tagType")) : String.valueOf(old.get("tag_type"));
        int sortOrder = body.containsKey("sortOrder") ? toInt(body.get("sortOrder"), ((Number) old.get("sort_order")).intValue())
                : ((Number) old.get("sort_order")).intValue();
        try {
            jdbc.update("UPDATE studio_user_subject SET name=?, tag_type=?, sort_order=? WHERE uid=? AND code=?",
                    name, tagType, sortOrder, uid, code);
        } catch (DuplicateKeyException e) {
            throw new BizException(409, "我的科目中已存在同名科目「" + name + "」");
        }
        auditService.record("my-subject.update", "user_subject", code, Map.of("name", name));
        return singleView(uid, code);
    }

    @Transactional
    public Map<String, Object> deleteSubject(String rawCode) {
        String uid = CurrentUser.uid();
        String code = SubjectCodes.normalizeScopeFilter(rawCode);
        List<Map<String, Object>> locked = jdbc.queryForList(
                "SELECT name FROM studio_user_subject WHERE uid=? AND code=? FOR UPDATE", uid, code);
        if (locked.isEmpty()) throw new BizException(404, "科目不存在或不属于我：" + rawCode);
        String name = String.valueOf(locked.get(0).get("name"));
        // 事务内实时复核本人引用，前端列表过期也不会误删
        Integer qCount = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question WHERE scope_type='USER' AND uid=? AND subject_code=?",
                Integer.class, uid, code);
        List<String> sampleQids = jdbc.queryForList(
                "SELECT qid FROM studio_question WHERE scope_type='USER' AND uid=? AND subject_code=? ORDER BY id LIMIT 5", String.class, uid, code);
        List<Map<String, Object>> spaceRows = jdbc.queryForList(
                "SELECT name, JSON_UNQUOTE(JSON_EXTRACT(settings_json, '$.env.scope')) AS sc FROM studio_subsystem WHERE uid=? AND status='ACTIVE'", uid);
        List<String> spaces = new ArrayList<>();
        for (Map<String, Object> s : spaceRows) {
            String sc = SubjectCodes.normalizeScopeFilter(s.get("sc") == null ? null : String.valueOf(s.get("sc")));
            if (code.equals(sc)) spaces.add(String.valueOf(s.get("name")));
        }
        // 公共空间绑定了该科目时，科目对全体用户是必备项，用户无权单方面删除
        List<String> publicSpaces = publicSpacesBinding(code);
        List<String> reasons = blockReasons(qCount == null ? 0 : qCount, sampleQids, spaces, publicSpaces);
        if (!reasons.isEmpty()) {
            throw new BizException(409, "科目「" + name + "」不能删除：" + String.join(" ", reasons));
        }
        jdbc.update("DELETE FROM studio_user_subject WHERE uid=? AND code=?", uid, code);
        auditService.record("my-subject.delete", "user_subject", code, Map.of("name", name));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true); out.put("code", code);
        return out;
    }

    public String normalizeAndRequireRegistered(String raw) {
        String uid = CurrentUser.uid();
        String code = SubjectCodes.normalizeForWrite(raw);
        if (code == null) throw new BizException(400, "科目代码不合法：" + raw);
        if (!ownsCode(uid, code)) {
            throw new BizException(400, "科目不在「我的科目」中：" + raw + "，请先新建我的科目");
        }
        return code;
    }

    /** 题目未显式指定科目时：优先用推断代码对应的已有科目，否则用我的第一个科目，不再写未登记代码。 */
    public String resolveDefaultSubjectForInsert(String uid, String bookName, String qid, Map<String, Object> meta) {
        String inferred = SubjectCodes.infer(bookName, qid, meta);
        if (ownsCode(uid, inferred)) return inferred;
        List<String> codes = jdbc.queryForList("SELECT code FROM studio_user_subject WHERE uid=? ORDER BY sort_order, id LIMIT 1", String.class, uid);
        if (!codes.isEmpty()) return codes.get(0);
        seedDefaultsForUser(uid);
        return ownsCode(uid, inferred) ? inferred : jdbc.queryForObject("SELECT code FROM studio_user_subject WHERE uid=? ORDER BY sort_order, id LIMIT 1", String.class, uid);
    }

    public String normalizeAndRequireScopeFilter(String raw) {
        String code = SubjectCodes.normalizeScopeFilter(raw);
        if (code == null) return null;
        if (!SubjectCodes.isValidCode(code)) throw new BizException(400, "科目筛选代码不合法：" + raw);
        return code;
    }

    public boolean ownsCode(String uid, String code) {
        if (uid == null || code == null) return false;
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_user_subject WHERE uid=? AND code=?", Integer.class, uid, code);
        return n != null && n > 0;
    }

    public List<String> codesOf(String uid) {
        if (uid == null) return List.of();
        return jdbc.queryForList("SELECT code FROM studio_user_subject WHERE uid=? ORDER BY sort_order, id", String.class, uid);
    }

    public String labelOf(String uid, String rawCode) {
        if (rawCode == null) return "未分类";
        String code = SubjectCodes.normalizeScopeFilter(rawCode);
        if (uid != null) {
            List<String> names = jdbc.queryForList("SELECT name FROM studio_user_subject WHERE uid=? AND code=?", String.class, uid, code);
            if (!names.isEmpty()) return names.get(0);
        }
        return defaultLabel(code);
    }

    /** 英语科目自动识别（无需用户配置判分规则）：内置 204 或我的该科目名称含「英语」即按英语官方档位判分。 */
    public boolean isEnglishSubject(String uid, String rawCode) {
        if (rawCode == null) return false;
        String code = SubjectCodes.normalizeScopeFilter(rawCode);
        if (SubjectCodes.ENGLISH.equals(code)) return true;
        if (uid != null) {
            List<String> names = jdbc.queryForList("SELECT name FROM studio_user_subject WHERE uid=? AND code=?", String.class, uid, code);
            if (!names.isEmpty()) {
                String n = names.get(0) == null ? "" : names.get(0);
                return n.contains("英语") || n.toLowerCase(Locale.ROOT).contains("english");
            }
        }
        return false;
    }

    /** 共享引入专用：按名称匹配我的科目，找不到就按作者科目名称/颜色快照新建一个本地科目。 */
    @Transactional
    public String mapOrCreateMySubject(String uid, String rawName, String rawTagType) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) name = "未命名科目";
        if (name.length() > 60) name = name.substring(0, 60);
        List<String> existing = jdbc.queryForList("SELECT code FROM studio_user_subject WHERE uid=? AND name=? ORDER BY sort_order, id LIMIT 1", String.class, uid, name);
        if (!existing.isEmpty()) return existing.get(0);
        String tagType;
        try { tagType = validTagType(rawTagType); } catch (Exception e) { tagType = "info"; }
        String code = nextLocalCode(uid);
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 100) FROM studio_user_subject WHERE uid=?", Integer.class, uid);
        try {
            jdbc.update("INSERT INTO studio_user_subject(uid, code, name, tag_type, sort_order) VALUES(?,?,?,?,?)",
                    uid, code, name, tagType, (max == null ? 100 : max) + 10);
        } catch (DuplicateKeyException e) {
            // 并发同名引入：复用先提交的一行
            existing = jdbc.queryForList("SELECT code FROM studio_user_subject WHERE uid=? AND name=? LIMIT 1", String.class, uid, name);
            if (!existing.isEmpty()) return existing.get(0);
            throw new BizException(409, "并发创建科目冲突，请重试引入");
        }
        return code;
    }

    public Map<String, Object> subjectSnapshot(String uid, String rawCode) {
        String code = rawCode == null ? "" : rawCode;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", labelOf(uid, code));
        String tag = "info";
        if (uid != null) {
            List<String> tags = jdbc.queryForList("SELECT tag_type FROM studio_user_subject WHERE uid=? AND code=?", String.class, uid, code);
            if (!tags.isEmpty()) tag = tags.get(0);
        }
        out.put("tagType", tag);
        return out;
    }

    public String normalizeAndRequireRegisteredQtype(String raw) {
        String code = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!FIXED_QTYPE_CODES.contains(code)) {
            throw new BizException(400, "题型仅支持固定四种：choice（选择）、multi（多选）、fill（填空）、essay（解答/综合），不支持自定义题型代码：" + raw);
        }
        return code;
    }

    private Map<String, Object> singleView(String uid, String code) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, code, name, tag_type, sort_order FROM studio_user_subject WHERE uid=? AND code=?", uid, code);
        return viewRow(uid, rows.get(0));
    }

    private String nextLocalCode(String uid) {
        for (int i = 0; i < 10; i++) {
            String candidate = "s_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            if (!ownsCode(uid, candidate)) return candidate;
        }
        throw new IllegalStateException("无法分配本地科目代码");
    }

    private static String defaultLabel(String code) {
        return switch (code) {
            case SubjectCodes.CS408 -> "408";
            case SubjectCodes.MATH -> "数学（二）";
            case SubjectCodes.DB -> "数据库";
            case SubjectCodes.ENGLISH -> "英语（二）";
            default -> code;
        };
    }

    private static String validName(Object o) {
        String s = o == null ? "" : String.valueOf(o).trim();
        if (s.isEmpty() || s.length() > 60) throw new BizException(400, "科目名称须为 1–60 个字符");
        return s;
    }

    private static String validTagType(Object o) {
        String s = o == null ? "info" : String.valueOf(o).trim();
        if (!TAG_TYPES.matcher(s).matches()) throw new BizException(400, "科目标签颜色仅支持 info / success / warning / error 或 #RRGGBB 色值");
        return s.startsWith("#") ? s.toLowerCase(Locale.ROOT) : s;
    }

    private static int toInt(Object o, int d) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return d; }
    }
}

