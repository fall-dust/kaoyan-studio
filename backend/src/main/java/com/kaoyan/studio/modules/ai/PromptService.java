package com.kaoyan.studio.modules.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * 提示词对象服务：数据库对象为唯一运行时数据源。
 * 对象元数据（分组/用途/说明等）存 DB；系统内置对象的代码绑定事实（消费者、拼装方式、默认快照）启动幂等同步；
 * 每个版本是一份完整快照：System 正文 + User 模板 + 变量契约，支持草稿、激活、回滚与对比。
 */
@Service
public class PromptService implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public record RenderedPrompt(long promptId, Long versionId, Integer versionNo, String slotKey, String system, String user) {}

    public PromptService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    /* ==================== 启动种子与元数据同步（DB 为准，不覆盖用户正文） ==================== */

    @Override
    public void run(ApplicationArguments args) {
        seedDefaults();
    }

    @Transactional
    public void seedDefaults() {
        String uid = CurrentUser.uidOrNull();
        String updater = uid == null || uid.isBlank() ? "system" : uid;
        for (PromptDefaults.Def def : PromptDefaults.ALL) {
            String varsJson = toJson(def.variables);
            String consumersText = joinLines(def.consumers);
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt WHERE slot_key=?", def.key);
            if (rows.isEmpty()) {
                jdbc.update("INSERT INTO studio_ai_prompt(slot_key, object_type, group_code, group_label, group_sort, summary, consumers, " +
                                "assembly_mode, assembly_desc, user_spec, sort_order, enabled, is_builtin, builtin_content, builtin_user_template, builtin_variables_json, title, updated_by) " +
                                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        def.key, def.objectType, def.groupCode, def.groupLabel, def.groupSort, def.summary, consumersText,
                        def.assemblyMode, def.assemblyDesc, def.userSpec, def.sortOrder, 1, 1, def.defaultContent, def.defaultUserTemplate, varsJson, def.defaultTitle, updater);
                Long pid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("INSERT INTO studio_ai_prompt_version(prompt_id, version_no, content, user_template, variables_json, note, created_by) VALUES(?,1,?,?,?,?,?)",
                        pid, def.defaultContent, def.defaultUserTemplate, varsJson, "内置默认提示词", updater);
                Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("UPDATE studio_ai_prompt SET current_version_id=? WHERE id=?", vid, pid);
                continue;
            }

            Map<String, Object> row = rows.get(0);
            Long pid = lnum(row.get("id"));
            boolean alreadyInitialized = toBool(row.get("is_builtin")) && !str(row.get("object_type")).isBlank()
                    && row.get("builtin_content") != null;

            if (!alreadyInitialized) {
                // 首次迁移或首次补种：把默认分组/排序/说明/快照落到对象上，保留原有标题与用户已改过的当前版本正文
                jdbc.update("UPDATE studio_ai_prompt SET object_type=?, group_code=?, group_label=?, group_sort=?, summary=?, consumers=?, " +
                                "assembly_mode=?, assembly_desc=?, user_spec=?, sort_order=?, is_builtin=1, builtin_content=?, builtin_user_template=?, builtin_variables_json=? WHERE id=?",
                        def.objectType, def.groupCode, def.groupLabel, def.groupSort, def.summary, consumersText,
                        def.assemblyMode, def.assemblyDesc, def.userSpec, def.sortOrder, def.defaultContent, def.defaultUserTemplate, varsJson, pid);
            } else {
                // 后续启动仅同步代码客观事实字段（消费者清单/拼装机制/内置默认快照），管理员改过的标题、分组、用途说明保留
                jdbc.update("UPDATE studio_ai_prompt SET object_type=?, consumers=?, assembly_mode=?, assembly_desc=?, user_spec=?, " +
                                "builtin_content=?, builtin_user_template=?, builtin_variables_json=? WHERE id=?",
                        def.objectType, consumersText, def.assemblyMode, def.assemblyDesc, def.userSpec,
                        def.defaultContent, def.defaultUserTemplate, varsJson, pid);
            }

            // 当前生效版本若是迁移前旧版本（无独立 user_template），回填默认模板快照，使行为确定且模板可见可编辑
            List<Map<String, Object>> curV = jdbc.queryForList(
                    "SELECT v.id FROM studio_ai_prompt p JOIN studio_ai_prompt_version v ON v.id=p.current_version_id " +
                            "WHERE p.id=? AND v.user_template IS NULL", pid);
            for (Map<String, Object> v : curV) {
                jdbc.update("UPDATE studio_ai_prompt_version SET user_template=?, variables_json=? WHERE id=?",
                        def.defaultUserTemplate, varsJson, v.get("id"));
            }
        }
    }

    /* ==================== 统一运行时渲染（所有 AI 调用规范入口） ==================== */

    /** 片段原始当前生效正文（不预渲染，交由 PromptTemplate 统一递归解析变量与嵌套引用）。 */
    private String loadRawFragmentContent(String fragmentKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.enabled, v.content FROM studio_ai_prompt p JOIN studio_ai_prompt_version v ON v.id=p.current_version_id WHERE p.slot_key=?",
                fragmentKey);
        if (rows.isEmpty()) throw new BizException("模板引用的共享片段「" + fragmentKey + "」不存在或已被删除");
        if (!toBool(rows.get(0).get("enabled"))) throw new BizException("模板引用的共享片段「" + fragmentKey + "」已停用");
        String c = str(rows.get(0).get("content"));
        if (c.isBlank()) throw new BizException("模板引用的共享片段「" + fragmentKey + "」内容为空");
        return c;
    }

    /** 按 slotKey 渲染当前生效版本（校验启用状态、非空正文与必填变量）。 */
    public RenderedPrompt render(String slotKey, Map<String, Object> vars) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.id AS pid, p.slot_key, p.title, p.enabled, p.builtin_user_template, p.builtin_variables_json, " +
                        "v.id AS vid, v.version_no, v.content, v.user_template, v.variables_json " +
                        "FROM studio_ai_prompt p LEFT JOIN studio_ai_prompt_version v ON v.id=p.current_version_id WHERE p.slot_key=?",
                slotKey);
        if (rows.isEmpty()) {
            if (PromptDefaults.BY_KEY.containsKey(slotKey)) {
                seedDefaults();
                return render(slotKey, vars);
            }
            throw new BizException("未找到提示词对象「" + slotKey + "」，请到提示词治理配置");
        }
        Map<String, Object> r = rows.get(0);
        if (!toBool(r.get("enabled"))) {
            throw new BizException("提示词对象「" + str(r.get("title")) + "」（" + slotKey + "）已停用，请到提示词治理启用");
        }
        String ut = r.get("user_template") != null ? str(r.get("user_template")) : str(r.get("builtin_user_template"));
        String varJson = r.get("variables_json") != null ? str(r.get("variables_json")) : str(r.get("builtin_variables_json"));
        return renderDraft(r.get("vid") == null ? 0L : lnum(r.get("vid")),
                r.get("version_no") == null ? null : ((Number) r.get("version_no")).intValue(),
                lnum(r.get("pid")), slotKey, str(r.get("content")), ut, parseVariables(varJson), vars);
    }

    private RenderedPrompt renderDraft(Long versionId, Integer versionNo, long promptId, String slotKey,
                                       String systemTemplate, String userTemplate,
                                       List<Map<String, Object>> variableDefs, Map<String, Object> vars) {
        Map<String, Object> safeVars = vars == null ? Map.of() : vars;
        if (systemTemplate == null || systemTemplate.isBlank()) {
            throw new BizException("提示词「" + slotKey + "」System 正文不能为空");
        }
        List<String> missing = new ArrayList<>();
        for (Map<String, Object> def : variableDefs) {
            String name = str(def.get("name"));
            if (name.isEmpty()) continue;
            boolean required = !def.containsKey("required") || toBool(def.get("required"));
            if (required && (!safeVars.containsKey(name) || safeVars.get(name) == null)) {
                missing.add(name);
            }
        }
        if (!missing.isEmpty()) {
            throw new BizException("提示词「" + slotKey + "」缺少必填变量：" + String.join("、", missing) + "，请传入对应数据后再调用");
        }
        String system = PromptTemplate.render(systemTemplate, safeVars, this::loadRawFragmentContent);
        String user = PromptTemplate.render(userTemplate == null ? "" : userTemplate, safeVars, this::loadRawFragmentContent);
        return new RenderedPrompt(promptId, versionId, versionNo, slotKey, system, user);
    }

    /** 沙盒试运行 / 草稿预览共用：直接按给定双模板与变量定义渲染，不要求先落库。 */
    public RenderedPrompt renderDraftContent(String slotKey, String systemTemplate, String userTemplate,
                                             List<Map<String, Object>> variableDefs, Map<String, Object> vars) {
        return renderDraft(null, null, 0L, slotKey, systemTemplate, userTemplate, variableDefs, vars);
    }

    /* ==================== 查询（列表、详情、版本全文） ==================== */

    private static String groupTagTypeOf(String groupCode) {
        return switch (groupCode) {
            case "grading" -> "warning";
            case "tutor" -> "primary";
            case "daily" -> "success";
            case "chat" -> "info";
            case "fragment" -> "default";
            case "system" -> "default";
            default -> "info";
        };
    }

    /** 计算所有对象对共享片段的引用关系（同时考虑当前版本模板与内置默认模板，防止清空引用后误删默认模板依赖的片段）。 */
    private Map<String, List<String>> buildFragmentReferencers() {
        Map<String, LinkedHashSet<String>> refs = new HashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.id, p.title, p.slot_key, p.builtin_user_template, v.content, v.user_template " +
                        "FROM studio_ai_prompt p LEFT JOIN studio_ai_prompt_version v ON v.id=p.current_version_id");
        for (Map<String, Object> r : rows) {
            String ownKey = str(r.get("slot_key"));
            String label = str(r.get("title")) + "（" + ownKey + "）";
            Set<String> used = new HashSet<>();
            used.addAll(PromptTemplate.extractFragmentRefs(str(r.get("user_template")), str(r.get("builtin_user_template")), str(r.get("content"))));
            for (String fk : used) {
                if (fk.equals(ownKey)) continue;
                refs.computeIfAbsent(fk, k -> new LinkedHashSet<>()).add(label);
            }
        }
        Map<String, List<String>> out = new HashMap<>();
        for (Map.Entry<String, LinkedHashSet<String>> e : refs.entrySet()) out.put(e.getKey(), new ArrayList<>(e.getValue()));
        return out;
    }

    private Map<String, Object> summaryOf(Map<String, Object> row, Map<String, List<String>> refMap) {
        Long pid = lnum(row.get("id"));
        Long curId = row.get("current_version_id") == null ? null : lnum(row.get("current_version_id"));
        String content = row.get("active_content") == null ? "" : str(row.get("active_content"));
        String userTemplate = row.get("active_ut") != null ? str(row.get("active_ut"))
                : (row.get("builtin_user_template") != null ? str(row.get("builtin_user_template")) : "");
        String varJson = row.get("active_vars") != null ? str(row.get("active_vars"))
                : (row.get("builtin_vars") != null ? str(row.get("builtin_vars")) : "");
        String slotKey = str(row.get("slot_key"));
        String objectType = str(row.get("object_type"));
        boolean isBuiltin = toBool(row.get("is_builtin"));

        List<String> referencers = refMap.getOrDefault(slotKey, List.of());
        boolean deletable;
        String deleteReason;
        if (isBuiltin || "RUNTIME".equals(objectType)) {
            deletable = false;
            if ("RUNTIME".equals(objectType)) {
                String firstConsumer = firstLine(str(row.get("consumers")));
                deleteReason = "业务代码通过 slotKey「" + slotKey + "」运行时调用" + (firstConsumer.isEmpty() ? "" : "（" + firstConsumer + "）") + "，删除会导致线上功能报错，受运行协议保护不可删除";
            } else {
                deleteReason = "系统内置共享规则片段" + (referencers.isEmpty() ? "，属于内置标准资产，受保护不可删除" : "，被以下提示词引用：" + String.join("、", referencers)) + "，不可删除";
            }
        } else if (!referencers.isEmpty()) {
            deletable = false;
            deleteReason = "仍被以下提示词引用：" + String.join("、", referencers) + "。请先移除这些模板中的 {{frag:" + slotKey + "}} 引用后再删除";
        } else {
            deletable = true;
            deleteReason = "";
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", pid);
        m.put("slotKey", slotKey);
        m.put("objectType", objectType);
        m.put("isBuiltin", isBuiltin);
        m.put("enabled", toBool(row.get("enabled")));
        m.put("title", row.get("title") == null || str(row.get("title")).isBlank() ? slotKey : str(row.get("title")));
        String groupCode = str(row.get("group_code")).isEmpty() ? "custom" : str(row.get("group_code"));
        m.put("groupCode", groupCode);
        m.put("groupLabel", str(row.get("group_label")).isEmpty() ? groupCode : str(row.get("group_label")));
        m.put("groupSort", inum(row.get("group_sort"), 100));
        m.put("groupTagType", groupTagTypeOf(groupCode));
        m.put("sortOrder", inum(row.get("sort_order"), 100));
        m.put("summary", str(row.get("summary")));
        m.put("consumers", toLines(str(row.get("consumers"))));
        m.put("assemblyMode", str(row.get("assembly_mode")).isEmpty() ? "template" : str(row.get("assembly_mode")));
        m.put("assemblyDesc", str(row.get("assembly_desc")));
        m.put("userSpec", str(row.get("user_spec")));
        m.put("currentVersionId", curId);
        m.put("currentVersionNo", row.get("current_vno") == null ? null : ((Number) row.get("current_vno")).intValue());
        m.put("versionCount", inum(row.get("version_count"), 0));
        m.put("content", content);
        m.put("userTemplate", userTemplate);
        m.put("variables", parseVariables(varJson));
        m.put("charCount", content.length() + userTemplate.length());
        boolean userTplDiff = objectType.equals("FRAGMENT")
                ? false
                : !Objects.equals(userTemplate, str(row.get("builtin_user_template")));
        String normCurVars = toJson(normalizeVariables(parseVariables(varJson)));
        String normBuiltinVars = toJson(normalizeVariables(parseVariables(row.get("builtin_vars") == null ? null : str(row.get("builtin_vars")))));
        boolean varsDiff = !Objects.equals(normCurVars, normBuiltinVars);
        m.put("modifiedFromDefault", isBuiltin && (!Objects.equals(content, str(row.get("builtin_content"))) || userTplDiff || varsDiff));
        m.put("deletable", deletable);
        m.put("deleteReason", deleteReason);
        m.put("updatedByName", row.get("updater_name") != null ? str(row.get("updater_name")) : "");
        m.put("updatedAt", fmtDateTime(row.get("updated_at")));
        m.put("createdAt", fmtDateTime(row.get("created_at")));
        return m;
    }

    private static final String SUMMARY_SELECT =
            "SELECT p.*, v.id AS cur_vid, v.version_no AS current_vno, v.content AS active_content, v.user_template AS active_ut, " +
                    "v.variables_json AS active_vars, p.builtin_variables_json AS builtin_vars, u.display_name AS updater_name, " +
                    "(SELECT COUNT(*) FROM studio_ai_prompt_version vc WHERE vc.prompt_id=p.id) AS version_count " +
                    "FROM studio_ai_prompt p LEFT JOIN studio_ai_prompt_version v ON v.id=p.current_version_id " +
                    "LEFT JOIN studio_sys_user u ON u.id=p.updated_by ";

    public List<Map<String, Object>> listObjects(String keyword, String groupCode, String objectType) {
        seedDefaultsIfMissing();
        String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        List<Map<String, Object>> result = new ArrayList<>();
        Map<String, List<String>> refMap = buildFragmentReferencers();
        for (Map<String, Object> row : jdbc.queryForList(SUMMARY_SELECT)) {
            Map<String, Object> s = summaryOf(row, refMap);
            if (groupCode != null && !groupCode.isBlank() && !groupCode.equals(s.get("groupCode"))) continue;
            if (objectType != null && !objectType.isBlank()) {
                if ("CUSTOM".equals(objectType) && !"CUSTOM".equals(s.get("objectType"))) continue;
                if ("FRAGMENT".equals(objectType) && !"FRAGMENT".equals(s.get("objectType"))) continue;
                if ("RUNTIME".equals(objectType) && !"RUNTIME".equals(s.get("objectType"))) continue;
            }
            if (!kw.isEmpty()) {
                String hay = (s.get("title") + " " + s.get("slotKey") + " " + s.get("summary") + " " + s.get("groupLabel") + " " + s.get("content")).toLowerCase();
                if (!hay.contains(kw)) continue;
            }
            result.add(s);
        }
        result.sort((a, b) -> {
            int g = Integer.compare(inum(a.get("groupSort"), 100), inum(b.get("groupSort"), 100));
            if (g != 0) return g;
            int s = Integer.compare(inum(a.get("sortOrder"), 100), inum(b.get("sortOrder"), 100));
            return s != 0 ? s : Long.compare(lnum(a.get("id")), lnum(b.get("id")));
        });
        return result;
    }

    private void seedDefaultsIfMissing() {
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_prompt WHERE is_builtin=1", Integer.class);
        int expected = PromptDefaults.ALL.size();
        if (cnt == null || cnt < expected) seedDefaults();
    }

    public Map<String, Object> getDetail(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(SUMMARY_SELECT + " WHERE p.id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "提示词对象不存在或已被删除");
        Map<String, Object> m = summaryOf(rows.get(0), buildFragmentReferencers());
        List<Map<String, Object>> versions = new ArrayList<>();
        Long curId = (Long) m.get("currentVersionId");
        for (Map<String, Object> v : jdbc.queryForList(
                "SELECT v.id, v.version_no, v.note, v.created_by, v.created_at, u.display_name AS creator_name, " +
                        "CHAR_LENGTH(v.content) AS clen, CHAR_LENGTH(COALESCE(v.user_template,'')) AS ulen, (v.user_template IS NOT NULL) AS has_ut " +
                        "FROM studio_ai_prompt_version v LEFT JOIN studio_sys_user u ON u.id=v.created_by " +
                        "WHERE v.prompt_id=? ORDER BY v.version_no DESC", id)) {
            Long vid = lnum(v.get("id"));
            Map<String, Object> vm = new LinkedHashMap<>();
            vm.put("id", vid);
            vm.put("versionNo", inum(v.get("version_no"), 0));
            vm.put("note", str(v.get("note")));
            vm.put("createdBy", v.get("created_by"));
            vm.put("createdByName", displayPerson(v.get("created_by"), v.get("creator_name")));
            vm.put("createdAt", fmtDateTime(v.get("created_at")));
            vm.put("isCurrent", curId != null && curId.equals(vid));
            vm.put("charCount", inum(v.get("clen"), 0));
            vm.put("userCharCount", inum(v.get("ulen"), 0));
            vm.put("hasUserTemplate", toBool(v.get("has_ut")));
            versions.add(vm);
        }
        m.put("versions", versions);
        m.put("defaultContent", str(rows.get(0).get("builtin_content")));
        m.put("defaultUserTemplate", str(rows.get(0).get("builtin_user_template")));
        m.put("defaultVariables", parseVariables(str(rows.get(0).get("builtin_variables_json"))));
        return m;
    }

    public Map<String, Object> getVersionContent(long versionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT v.*, u.display_name AS creator_name FROM studio_ai_prompt_version v " +
                        "LEFT JOIN studio_sys_user u ON u.id=v.created_by WHERE v.id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "提示词版本不存在");
        Map<String, Object> v = rows.get(0);
        List<Map<String, Object>> prow = jdbc.queryForList("SELECT slot_key, builtin_user_template, builtin_variables_json FROM studio_ai_prompt WHERE id=?", v.get("prompt_id"));
        Map<String, Object> p = prow.isEmpty() ? Map.of() : prow.get(0);
        boolean utInherited = v.get("user_template") == null;
        String ut = utInherited ? str(p.get("builtin_user_template")) : str(v.get("user_template"));
        String varJson = v.get("variables_json") != null ? str(v.get("variables_json")) : str(p.get("builtin_variables_json"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", lnum(v.get("id")));
        m.put("promptId", lnum(v.get("prompt_id")));
        m.put("versionNo", inum(v.get("version_no"), 0));
        m.put("content", str(v.get("content")));
        m.put("userTemplate", ut);
        m.put("userTemplateInherited", utInherited);
        m.put("variables", parseVariables(varJson));
        m.put("note", str(v.get("note")));
        m.put("createdBy", v.get("created_by"));
        m.put("createdByName", displayPerson(v.get("created_by"), v.get("creator_name")));
        m.put("createdAt", fmtDateTime(v.get("created_at")));
        return m;
    }

    /** 每日一句抽屉只读提示词卡：直接复用对象元数据，消除前端写死说明。 */
    public Map<String, Object> publicPromptCard(String slotKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(SUMMARY_SELECT + " WHERE p.slot_key=?", slotKey);
        if (rows.isEmpty()) throw new BizException("未找到提示词对象「" + slotKey + "」");
        Map<String, Object> s = summaryOf(rows.get(0), Map.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slotKey", s.get("slotKey"));
        out.put("title", s.get("title"));
        out.put("content", s.get("content"));
        out.put("userTemplate", s.get("userTemplate"));
        out.put("assemblyMode", s.get("assemblyMode"));
        out.put("assemblyDesc", s.get("assemblyDesc"));
        out.put("userSpec", s.get("userSpec"));
        return out;
    }

    /* ==================== 完整 CRUD ==================== */

    @Transactional
    public Map<String, Object> createObject(Map<String, Object> body) {
        String slotKey = str(body.get("slotKey")).trim();
        if (!slotKey.matches("^[a-z][a-z0-9_]{2,63}$")) {
            throw new BizException("标识 slotKey 只能由小写字母开头、含小写字母/数字/下划线组成（3–64 位），例如 my_writing_prompt");
        }
        Integer dup = jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_prompt WHERE slot_key=?", Integer.class, slotKey);
        if (dup != null && dup > 0) throw new BizException("标识 slotKey「" + slotKey + "」已存在，请换一个唯一标识");

        String objectType = str(body.get("objectType")).trim();
        if (!"FRAGMENT".equals(objectType)) objectType = "CUSTOM";
        // UI 新建不开放 RUNTIME：RUNTIME 必须有真实 Java 调用代码绑定，伪造 RUNTIME 不会自动生效
        String title = str(body.get("title")).trim();
        if (title.isEmpty()) throw new BizException("提示词名称不能为空");
        if (title.length() > 120) throw new BizException("提示词名称请控制在 120 字以内");
        String content = str(body.get("content"));
        if (content.isBlank()) throw new BizException("提示词正文不能为空");
        if (content.length() > 50000) throw new BizException("单个提示词正文请控制在 50000 字以内");
        String userTemplate = "FRAGMENT".equals(objectType) ? "" : str(body.get("userTemplate"));
        if (userTemplate.length() > 50000) throw new BizException("User 模板请控制在 50000 字以内");

        String groupLabel = str(body.get("groupLabel")).trim();
        if (groupLabel.isEmpty()) groupLabel = "自定义";
        String groupCode = str(body.get("groupCode")).trim();
        if (groupCode.isEmpty()) groupCode = "custom_" + Long.toHexString(System.currentTimeMillis() % 0xFFFFFFL);
        int groupSort = inum(body.get("groupSort"), 90);
        int sortOrder = inum(body.get("sortOrder"), 50);
        String summary = cut(str(body.get("summary")).trim(), 500);
        String consumers = body.get("consumers") instanceof List<?> list ? joinLines(list.stream().map(String::valueOf).toList()) : str(body.get("consumers"));
        String note = str(body.get("note")).trim();
        if (note.length() > 200) note = note.substring(0, 200);
        if (note.isEmpty()) note = "初始创建版本";
        boolean activate = body.get("activate") == null || toBool(body.get("activate"));
        String uid = CurrentUser.uidOrNull();

        jdbc.update("INSERT INTO studio_ai_prompt(slot_key, object_type, group_code, group_label, group_sort, summary, consumers, " +
                        "assembly_mode, assembly_desc, user_spec, sort_order, enabled, is_builtin, title, updated_by) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,0,?,?)",
                slotKey, objectType, groupCode, groupLabel, groupSort, summary, consumers,
                "template", str(body.getOrDefault("assemblyDesc", "按本对象的 System 正文 + User 模板渲染调用，支持 {{变量}} 与 {{frag:片段key}}。")),
                str(body.getOrDefault("userSpec", "按变量契约传入占位变量值。")), sortOrder, 1, title, uid);
        Long pid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("INSERT INTO studio_ai_prompt_version(prompt_id, version_no, content, user_template, variables_json, note, created_by) VALUES(?,1,?,?,?,?,?)",
                pid, content, userTemplate, toJson(normalizeVariables(body.get("variables"))), note, uid);
        Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (activate) jdbc.update("UPDATE studio_ai_prompt SET current_version_id=? WHERE id=?", vid, pid);
        return getDetail(pid);
    }

    @Transactional
    public Map<String, Object> updateMeta(long id, Map<String, Object> body) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "提示词对象不存在");
        Map<String, Object> cur = rows.get(0);
        boolean isBuiltin = toBool(cur.get("is_builtin"));

        String title = body.get("title") == null ? str(cur.get("title")) : str(body.get("title")).trim();
        if (title.isEmpty()) throw new BizException("提示词名称不能为空");
        if (title.length() > 120) throw new BizException("提示词名称请控制在 120 字以内");

        String groupCode = body.get("groupCode") == null || str(body.get("groupCode")).isBlank()
                ? str(cur.get("group_code")) : str(body.get("groupCode")).trim();
        String groupLabel = body.get("groupLabel") == null || str(body.get("groupLabel")).isBlank()
                ? str(cur.get("group_label")) : str(body.get("groupLabel")).trim();
        int groupSort = body.get("groupSort") == null ? inum(cur.get("group_sort"), 100) : inum(body.get("groupSort"), 100);
        int sortOrder = body.get("sortOrder") == null ? inum(cur.get("sort_order"), 100) : inum(body.get("sortOrder"), 100);
        String summary = body.get("summary") == null ? str(cur.get("summary")) : cut(str(body.get("summary")).trim(), 500);
        boolean enabled = body.get("enabled") == null ? toBool(cur.get("enabled")) : toBool(body.get("enabled"));
        if (isBuiltin && !enabled) {
            throw new BizException("内置提示词与共享片段被系统运行时直接引用，不可停用（避免线上业务报错）；如需调整请编辑其正文模板");
        }
        String uid = CurrentUser.uidOrNull();
        if (isBuiltin) {
            jdbc.update("UPDATE studio_ai_prompt SET title=?, group_code=?, group_label=?, group_sort=?, summary=?, sort_order=?, enabled=1, updated_by=? WHERE id=?",
                    title, groupCode, groupLabel, groupSort, summary, sortOrder, uid, id);
        } else {
            String consumers = body.get("consumers") == null ? str(cur.get("consumers"))
                    : (body.get("consumers") instanceof List<?> l ? joinLines(l.stream().map(String::valueOf).toList()) : str(body.get("consumers")));
            jdbc.update("UPDATE studio_ai_prompt SET title=?, group_code=?, group_label=?, group_sort=?, summary=?, sort_order=?, enabled=?, consumers=?, assembly_desc=?, user_spec=?, updated_by=? WHERE id=?",
                    title, groupCode, groupLabel, groupSort, summary, sortOrder, enabled ? 1 : 0, consumers,
                    body.get("assemblyDesc") == null ? str(cur.get("assembly_desc")) : cut(str(body.get("assemblyDesc")), 1000),
                    body.get("userSpec") == null ? str(cur.get("user_spec")) : cut(str(body.get("userSpec")), 1000), uid, id);
        }
        return getDetail(id);
    }

    @Transactional
    public Map<String, Object> duplicateObject(long id, String requestedSlotKey, String requestedTitle) {
        Map<String, Object> src = getDetail(id);
        String base = src.get("slotKey") + "_copy";
        String newKey = requestedSlotKey == null || requestedSlotKey.isBlank() ? base : requestedSlotKey.trim();
        if (requestedSlotKey == null || requestedSlotKey.isBlank()) {
            String root = newKey.length() > 50 ? newKey.substring(0, 50) : newKey;
            newKey = root;
            int suffix = 2;
            while (Boolean.TRUE.equals(jdbc.queryForObject("SELECT COUNT(*)>0 FROM studio_ai_prompt WHERE slot_key=?", Boolean.class, newKey))) {
                newKey = root + "_" + (suffix++);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("slotKey", newKey);
        body.put("objectType", "FRAGMENT".equals(src.get("objectType")) ? "FRAGMENT" : "CUSTOM");
        body.put("title", requestedTitle == null || requestedTitle.isBlank() ? src.get("title") + "（副本）" : requestedTitle.trim());
        body.put("groupCode", src.get("groupCode"));
        body.put("groupLabel", src.get("groupLabel"));
        body.put("groupSort", src.get("groupSort"));
        body.put("summary", src.get("summary"));
        body.put("consumers", src.get("consumers"));
        body.put("content", src.get("content"));
        body.put("userTemplate", src.get("userTemplate"));
        body.put("variables", src.get("variables"));
        body.put("note", "复制自「" + src.get("title") + "」v" + src.get("currentVersionNo"));
        body.put("activate", true);
        return createObject(body);
    }

    @Transactional
    public Map<String, Object> saveVersion(long id, String content, String userTemplate, Object variablesObj, String note, boolean activate) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "提示词对象不存在");
        Map<String, Object> obj = rows.get(0);
        if (content == null || content.isBlank()) throw new BizException("提示词正文/片段内容不能为空");
        if (content.length() > 50000) throw new BizException("提示词正文请控制在 50000 字以内");
        String curUt = null;
        String curVarJson = null;
        if (obj.get("current_version_id") != null) {
            List<Map<String, Object>> cur = jdbc.queryForList("SELECT user_template, variables_json FROM studio_ai_prompt_version WHERE id=?", obj.get("current_version_id"));
            if (!cur.isEmpty()) {
                curUt = cur.get(0).get("user_template") == null ? null : str(cur.get(0).get("user_template"));
                curVarJson = cur.get(0).get("variables_json") == null ? null : str(cur.get(0).get("variables_json"));
            }
        }
        String ut = "FRAGMENT".equals(obj.get("object_type")) ? "" : (userTemplate != null ? userTemplate : (curUt != null ? curUt : str(obj.get("builtin_user_template"))));
        if (ut.length() > 50000) throw new BizException("User 模板请控制在 50000 字以内");
        String cleanNote = note == null ? "" : note.trim();
        if (cleanNote.length() > 200) throw new BizException("版本说明请控制在 200 字以内");

        String varsJson = variablesObj != null ? toJson(normalizeVariables(variablesObj))
                : (curVarJson != null ? curVarJson : toJson(parseVariables(str(obj.get("builtin_variables_json")))));
        Integer maxV = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM studio_ai_prompt_version WHERE prompt_id=?", Integer.class, id);
        int nextV = (maxV == null ? 0 : maxV) + 1;
        String uid = CurrentUser.uidOrNull();
        jdbc.update("INSERT INTO studio_ai_prompt_version(prompt_id, version_no, content, user_template, variables_json, note, created_by) VALUES(?,?,?,?,?,?,?)",
                id, nextV, content, ut, varsJson, cleanNote, uid);
        Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (activate) jdbc.update("UPDATE studio_ai_prompt SET current_version_id=?, updated_by=? WHERE id=?", vid, uid, id);
        else jdbc.update("UPDATE studio_ai_prompt SET updated_by=? WHERE id=?", uid, id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("versionId", vid);
        out.put("versionNo", nextV);
        out.put("activated", activate);
        return out;
    }

    /** 兼容按 slotKey 保存版本（未知 key 若为合法新 key 可显式创建自定义对象；不再悄悄塞内置表）。 */
    @Transactional
    public Map<String, Object> savePromptVersion(String slotKey, String title, String content, String note, boolean activate) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id FROM studio_ai_prompt WHERE slot_key=?", slotKey);
        Long id;
        if (rows.isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("slotKey", slotKey);
            body.put("title", title == null || title.isBlank() ? slotKey : title);
            body.put("content", content);
            body.put("note", note);
            body.put("activate", activate);
            Map<String, Object> created = createObject(body);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("promptId", created.get("id"));
            res.put("versionId", created.get("currentVersionId"));
            res.put("activated", activate);
            return res;
        }
        id = lnum(rows.get(0).get("id"));
        if (title != null && !title.isBlank()) {
            jdbc.update("UPDATE studio_ai_prompt SET title=?, updated_by=? WHERE id=?", title.trim(), CurrentUser.uidOrNull(), id);
        }
        return saveVersion(id, content, null, null, note, activate);
    }

    private Long currentVersionIdOf(long id) {
        Object o = jdbc.queryForObject("SELECT current_version_id FROM studio_ai_prompt WHERE id=?", Object.class, id);
        return o == null ? null : ((Number) o).longValue();
    }

    @Transactional
    public void activateVersion(long versionId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt_version WHERE id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "提示词版本不存在");
        Map<String, Object> v = rows.get(0);
        long pid = lnum(v.get("prompt_id"));
        List<Map<String, Object>> prow = jdbc.queryForList("SELECT builtin_user_template, builtin_variables_json FROM studio_ai_prompt WHERE id=?", pid);
        Map<String, Object> p = prow.get(0);
        if (v.get("user_template") == null) {
            jdbc.update("UPDATE studio_ai_prompt_version SET user_template=?, variables_json=? WHERE id=?",
                    str(p.get("builtin_user_template")), str(p.get("builtin_variables_json")), versionId);
        }
        String uid = CurrentUser.uidOrNull();
        jdbc.update("UPDATE studio_ai_prompt SET current_version_id=?, updated_by=? WHERE id=?", versionId, uid, pid);
    }

    @Transactional
    public Map<String, Object> restoreDefault(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "提示词对象不存在");
        Map<String, Object> p = rows.get(0);
        if (!toBool(p.get("is_builtin")) || p.get("builtin_content") == null) {
            throw new BizException("只有内置提示词/共享片段才支持恢复内置默认模板");
        }
        return saveVersion(id, str(p.get("builtin_content")), str(p.get("builtin_user_template")),
                parseVariables(str(p.get("builtin_variables_json"))), "恢复内置默认模板", true);
    }

    @Transactional
    public Map<String, Object> deleteObject(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT slot_key FROM studio_ai_prompt WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "提示词对象不存在或已被删除");
        Map<String, Object> detail = getDetail(id); // 内含实时计算的 deletable / deleteReason（含引用方名称）
        if (!toBool(detail.get("deletable"))) {
            throw new BizException(400, str(detail.get("deleteReason")));
        }
        Integer vcnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_prompt_version WHERE prompt_id=?", Integer.class, id);
        jdbc.update("UPDATE studio_ai_prompt SET current_version_id=NULL WHERE id=?", id);
        jdbc.update("DELETE FROM studio_ai_prompt_version WHERE prompt_id=?", id);
        jdbc.update("DELETE FROM studio_ai_prompt WHERE id=?", id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("deletedVersions", vcnt == null ? 0 : vcnt);
        return out;
    }

    /* ==================== 工具与兼容方法 ==================== */

    public List<Map<String, Object>> listPrompts() {
        return listObjects(null, null, null);
    }

    private List<Map<String, Object>> normalizeVariables(Object variablesObj) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(variablesObj instanceof List<?> list)) return out;
        Set<String> seen = new LinkedHashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            String name = str(m.get("name")).trim();
            if (name.isEmpty()) continue;
            if (!PromptTemplate.isValidVariableName(name)) {
                throw new BizException("变量名「" + name + "」不合法：请以字母或下划线开头，仅含字母、数字、下划线（最长 64 位）");
            }
            if (!seen.add(name)) throw new BizException("变量名重复：「" + name + "」，每个变量名应唯一");
            if (out.size() >= 50) throw new BizException("单个提示词的变量定义请控制在 50 个以内");
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("name", name);
            v.put("label", cut(str(m.get("label")), 120));
            v.put("required", m.get("required") == null || toBool(m.get("required")));
            v.put("sample", cut(str(m.get("sample")), 5000));
            out.add(v);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseVariables(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            List<Map<String, Object>> list = objectMapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private String toJson(Object o) {
        try { return objectMapper.writeValueAsString(o == null ? List.of() : o); }
        catch (Exception e) { throw new BizException("变量契约序列化失败"); }
    }

    private static String firstLine(String text) {
        List<String> lines = toLines(text);
        return lines.isEmpty() ? "" : lines.get(0);
    }

    private static List<String> toLines(String text) {
        if (text == null || text.isBlank()) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\r?\\n")) if (!line.trim().isEmpty()) out.add(line.trim());
        return out;
    }

    private static String joinLines(List<String> lines) {
        if (lines == null) return "";
        return String.join("\n", lines.stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).toList());
    }

    private String displayPerson(Object uidObj, Object nameObj) {
        if (nameObj != null && !str(nameObj).isBlank()) return str(nameObj);
        String uid = uidObj == null ? "" : str(uidObj);
        if (uid.isEmpty() || uid.equals("system")) return "系统内置";
        if (uid.equals("legacy-recovery")) return "旧项目备份找回";
        return uid;
    }

    private static String fmtDateTime(Object o) {
        if (o == null) return "";
        String s = String.valueOf(o).replace('T', ' ');
        return s.length() >= 19 ? s.substring(0, 19) : s;
    }

    private static String cut(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }
    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static long lnum(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null || str(o).isBlank()) return 0L;
        try { return Long.parseLong(str(o).replaceAll("\\.0$", "")); } catch (Exception e) { return 0L; }
    }
    private static int inum(Object o, int def) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(str(o)); } catch (Exception e) { return def; }
    }
    private static boolean toBool(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        return o != null && ("true".equalsIgnoreCase(str(o)) || "1".equals(str(o)));
    }
}
