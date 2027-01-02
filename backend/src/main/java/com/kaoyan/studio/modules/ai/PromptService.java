package com.kaoyan.studio.modules.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.SubjectCodes;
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

    /** 灰度发布（切片 17）：setter 注入保持构造器兼容；未注入（纯单测）时始终使用当前激活版本。 */
    private com.kaoyan.studio.modules.ai.v2.AiRolloutService rolloutService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRolloutService(com.kaoyan.studio.modules.ai.v2.AiRolloutService rolloutService) {
        this.rolloutService = rolloutService;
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
            String varsJson = toJson(def.variables());
            String consumersText = joinLines(def.consumers());
            String targetUt = "FRAGMENT".equals(def.objectType()) ? "" : def.defaultUserTemplate();
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt WHERE slot_key=?", def.key());
            if (rows.isEmpty()) {
                jdbc.update("INSERT INTO studio_ai_prompt(slot_key, object_type, group_code, group_label, group_sort, summary, consumers, " +
                                "assembly_mode, assembly_desc, user_spec, sort_order, enabled, is_builtin, allow_personal, protocol_fragment_key, builtin_content, builtin_user_template, builtin_variables_json, title, updated_by) " +
                                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        def.key(), def.objectType(), def.groupCode(), def.groupLabel(), def.groupSort(), def.summary(), consumersText,
                        def.assemblyMode(), def.assemblyDesc(), def.userSpec(), def.sortOrder(), 1, 1,
                        PromptDefaults.PERSONAL_DEFAULT_SLOTS.contains(def.key()) ? 1 : 0,
                        PromptDefaults.PROTOCOL_BY_SLOT.get(def.key()),
                        def.defaultContent(), targetUt, varsJson, def.defaultTitle(), updater);
                Long pid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("INSERT INTO studio_ai_prompt_version(prompt_id, version_no, content, user_template, variables_json, note, created_by) VALUES(?,1,?,?,?,?,?)",
                        pid, def.defaultContent(), targetUt, varsJson, "内置默认提示词", updater);
                Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("UPDATE studio_ai_prompt SET current_version_id=? WHERE id=?", vid, pid);
                continue;
            }

            Map<String, Object> row = rows.get(0);
            Long pid = lnum(row.get("id"));
            String oldBuiltinContent = row.get("builtin_content") == null ? null : str(row.get("builtin_content"));
            String oldBuiltinUt = row.get("builtin_user_template") == null ? null : str(row.get("builtin_user_template"));
            boolean alreadyInitialized = toBool(row.get("is_builtin")) && !str(row.get("object_type")).isBlank()
                    && row.get("builtin_content") != null;

            if (!alreadyInitialized) {
                jdbc.update("UPDATE studio_ai_prompt SET object_type=?, group_code=?, group_label=?, group_sort=?, summary=?, consumers=?, " +
                                "assembly_mode=?, assembly_desc=?, user_spec=?, sort_order=?, is_builtin=1, allow_personal=?, protocol_fragment_key=?, builtin_content=?, builtin_user_template=?, builtin_variables_json=? WHERE id=?",
                        def.objectType(), def.groupCode(), def.groupLabel(), def.groupSort(), def.summary(), consumersText,
                        def.assemblyMode(), def.assemblyDesc(), def.userSpec(), def.sortOrder(),
                        PromptDefaults.PERSONAL_DEFAULT_SLOTS.contains(def.key()) ? 1 : 0,
                        PromptDefaults.PROTOCOL_BY_SLOT.get(def.key()),
                        def.defaultContent(), targetUt, varsJson, pid);
            } else {
                // 同步代码客观事实与内置快照；保留管理员维护的标题、分组、启停、allow_personal 与自定义 protocol_fragment_key
                jdbc.update("UPDATE studio_ai_prompt SET object_type=?, consumers=?, assembly_mode=?, assembly_desc=?, user_spec=?, " +
                                "protocol_fragment_key=COALESCE(protocol_fragment_key, ?), builtin_content=?, builtin_user_template=?, builtin_variables_json=? WHERE id=?",
                        def.objectType(), consumersText, def.assemblyMode(), def.assemblyDesc(), def.userSpec(),
                        PromptDefaults.PROTOCOL_BY_SLOT.get(def.key()),
                        def.defaultContent(), targetUt, varsJson, pid);
            }

            List<Map<String, Object>> curList = jdbc.queryForList(
                    "SELECT v.id, v.content, v.user_template FROM studio_ai_prompt p JOIN studio_ai_prompt_version v ON v.id=p.current_version_id WHERE p.id=?", pid);
            if (curList.isEmpty()) {
                jdbc.update("INSERT INTO studio_ai_prompt_version(prompt_id, version_no, content, user_template, variables_json, note, created_by) VALUES(?,1,?,?,?,?,?)",
                        pid, def.defaultContent(), targetUt, varsJson, "内置默认提示词", updater);
                Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("UPDATE studio_ai_prompt SET current_version_id=? WHERE id=?", vid, pid);
                continue;
            }
            Map<String, Object> cur = curList.get(0);
            if (cur.get("user_template") == null) {
                jdbc.update("UPDATE studio_ai_prompt_version SET user_template=?, variables_json=? WHERE id=?",
                        targetUt, varsJson, cur.get("id"));
            } else {
                // 未被用户/管理员改动过的旧内置默认模板：若代码内置默认已升级，则新建版本激活升级（保留历史、幂等，不动自定义版本）
                String curContent = cur.get("content") == null ? "" : str(cur.get("content"));
                String curUt = str(cur.get("user_template"));
                boolean onOldBuiltin = Objects.equals(curContent, oldBuiltinContent)
                        && Objects.equals(curUt, oldBuiltinUt == null ? "" : oldBuiltinUt);
                boolean defaultChanged = !Objects.equals(def.defaultContent(), curContent) || !Objects.equals(targetUt, curUt);
                if (onOldBuiltin && defaultChanged) {
                    saveVersion(pid, def.defaultContent(), targetUt, def.variables(),
                            "内置默认升级：对齐服务调用变量契约与输出协议片段（保留历史版本，不动用户自定义模板）", true);
                }
            }
        }
    }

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

    /** 按 slotKey 渲染当前生效版本（默认合并当前登录人的个人定制）。 */
    public RenderedPrompt render(String slotKey, Map<String, Object> vars) {
        return render(slotKey, vars, CurrentUser.uidOrNull(), true);
    }

    /**
     * 显式指定学习者上下文与是否合并个人定制：
     * - 个人业务调用传目标学习者 uid 且 applyPersonal=true；
     * - 需要「不合并任何个人定制」的公共渲染传 learnerUid=null、applyPersonal=false。
     */
    public RenderedPrompt renderForLearner(String slotKey, Map<String, Object> vars, String learnerUid, boolean applyPersonal) {
        return render(slotKey, vars, learnerUid, applyPersonal);
    }

    public RenderedPrompt render(String slotKey, Map<String, Object> vars, String learnerUid, boolean applyPersonal) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.id AS pid, p.slot_key, p.title, p.enabled, p.allow_personal, p.protocol_fragment_key, p.builtin_user_template, p.builtin_variables_json, " +
                        "v.id AS vid, v.version_no, v.content, v.user_template, v.variables_json " +
                        "FROM studio_ai_prompt p LEFT JOIN studio_ai_prompt_version v ON v.id=p.current_version_id WHERE p.slot_key=?",
                slotKey);
        if (rows.isEmpty()) {
            if (PromptDefaults.BY_KEY.containsKey(slotKey)) {
                seedDefaults();
                return render(slotKey, vars, learnerUid, applyPersonal);
            }
            throw new BizException("未找到提示词对象「" + slotKey + "」，请到提示词治理配置");
        }
        Map<String, Object> r = rows.get(0);
        if (!toBool(r.get("enabled"))) {
            throw new BizException("提示词对象「" + str(r.get("title")) + "」（" + slotKey + "）已停用，请到提示词治理启用");
        }
        String content = str(r.get("content"));
        String ut = r.get("user_template") != null ? str(r.get("user_template")) : str(r.get("builtin_user_template"));
        String varJson = r.get("variables_json") != null ? str(r.get("variables_json")) : str(r.get("builtin_variables_json"));
        Long vid = r.get("vid") == null ? null : lnum(r.get("vid"));
        Integer vno = r.get("version_no") == null ? null : ((Number) r.get("version_no")).intValue();
        String protocolKey = r.get("protocol_fragment_key") == null ? null : str(r.get("protocol_fragment_key"));

        String contextUid = applyPersonal
                ? (learnerUid != null && !learnerUid.isBlank() ? learnerUid : CurrentUser.uidOrNull())
                : null;
        // 灰度发布（切片 17）：命中金丝雀的用户改用指定版本渲染（配置在系统参数，只切指针/清配置，不删历史版本）
        if (rolloutService != null && vid != null) {
            Long chosen = rolloutService.choosePromptVersion(slotKey, contextUid, vid);
            if (chosen != null && !chosen.equals(vid)) {
                List<Map<String, Object>> gv = jdbc.queryForList(
                        "SELECT id, version_no, content, user_template, variables_json FROM studio_ai_prompt_version WHERE id=? AND prompt_id=?",
                        chosen, lnum(r.get("pid")));
                if (!gv.isEmpty()) {
                    Map<String, Object> g = gv.get(0);
                    vid = lnum(g.get("id"));
                    vno = g.get("version_no") == null ? null : ((Number) g.get("version_no")).intValue();
                    content = str(g.get("content"));
                    if (g.get("user_template") != null) ut = str(g.get("user_template"));
                    if (g.get("variables_json") != null) varJson = str(g.get("variables_json"));
                }
            }
        }
        String extraInstruction = "";
        if (applyPersonal && contextUid != null && !contextUid.isBlank() && toBool(r.get("allow_personal"))) {
            List<Map<String, Object>> personal = jdbc.queryForList(
                    "SELECT p.override_enabled, p.extra_instruction, pv.id AS pvid, pv.version_no AS pvno, " +
                            "pv.content AS pcontent, pv.user_template AS put, pv.variables_json AS pvars " +
                            "FROM studio_prompt_personal p LEFT JOIN studio_prompt_personal_version pv ON pv.id=p.current_version_id AND pv.personal_id=p.id " +
                            "WHERE p.uid=? AND p.slot_key=?", contextUid, slotKey);
            if (!personal.isEmpty()) {
                Map<String, Object> pr = personal.get(0);
                extraInstruction = str(pr.get("extra_instruction")).trim();
                if (toBool(pr.get("override_enabled")) && pr.get("pvid") != null && !str(pr.get("pcontent")).isBlank()) {
                    content = str(pr.get("pcontent"));
                    ut = pr.get("put") != null ? str(pr.get("put")) : ut;
                    varJson = pr.get("pvars") != null ? str(pr.get("pvars")) : varJson;
                    vid = lnum(pr.get("pvid"));
                    vno = pr.get("pvno") == null ? null : ((Number) pr.get("pvno")).intValue();
                }
            }
        }
        return renderDraft(vid, vno, lnum(r.get("pid")), slotKey, content, ut, parseVariables(varJson),
                vars, contextUid, extraInstruction, protocolKey);
    }

    private RenderedPrompt renderDraft(Long versionId, Integer versionNo, long promptId, String slotKey,
                                       String systemTemplate, String userTemplate,
                                       List<Map<String, Object>> variableDefs, Map<String, Object> vars,
                                       String uid, String extraInstruction, String protocolKey) {
        Map<String, Object> safeVars = new LinkedHashMap<>();
        if (vars != null) safeVars.putAll(vars);
        if (!safeVars.containsKey("learnerContext") || str(safeVars.get("learnerContext")).isBlank()) {
            safeVars.put("learnerContext", buildLearnerContext(uid));
        }
        if (!safeVars.containsKey("subjectContext") || str(safeVars.get("subjectContext")).isBlank()) {
            String sc = resolveSubjectContext(uid, str(safeVars.get("subjectCode")));
            safeVars.put("subjectContext", sc.isBlank() ? "由题目与题干内容所属学科决定" : sc);
        }
        if (systemTemplate == null || systemTemplate.isBlank()) {
            throw new BizException("提示词「" + slotKey + "」System 正文不能为空");
        }
        String draftTemplateText = (systemTemplate == null ? "" : systemTemplate) + "\n" + (userTemplate == null ? "" : userTemplate);
        List<String> missing = new ArrayList<>();
        for (Map<String, Object> def : variableDefs) {
            String name = str(def.get("name"));
            if (name.isEmpty() || PromptDefaults.AUTO_CONTEXT_VARS.contains(name)) continue;
            boolean required = !def.containsKey("required") || toBool(def.get("required"));
            boolean usedInDraft = java.util.regex.Pattern.compile("\\{\\{\\s*" + java.util.regex.Pattern.quote(name) + "\\s*\\}\\}").matcher(draftTemplateText).find();
            if (required && usedInDraft && (!safeVars.containsKey(name) || safeVars.get(name) == null)) {
                missing.add(name);
            }
        }
        if (!missing.isEmpty()) {
            throw new BizException("提示词「" + slotKey + "」缺少必填变量：" + String.join("、", missing) + "，请传入对应数据后再调用");
        }
        String system = PromptTemplate.render(systemTemplate, safeVars, this::loadRawFragmentContent);
        String user = PromptTemplate.render(userTemplate == null ? "" : userTemplate, safeVars, this::loadRawFragmentContent);
        if (extraInstruction != null && !extraInstruction.isBlank()) {
            user = user + "\n\n【个人偏好与补充要求】\n" + extraInstruction.trim();
        }
        if (protocolKey != null && !protocolKey.isBlank()) {
            String protoText = renderProtocolFragment(protocolKey, safeVars);
            if (!protoText.isBlank() && !user.contains(protoText) && !system.contains(protoText)) {
                user = user + "\n\n" + protoText;
            }
        }
        return new RenderedPrompt(promptId, versionId, versionNo, slotKey, system, user);
    }

    private String renderProtocolFragment(String protocolKey, Map<String, Object> safeVars) {
        String raw = loadRawFragmentContent(protocolKey);
        return PromptTemplate.render(raw, safeVars, this::loadRawFragmentContent).trim();
    }

    /** 沙盒试运行 / 草稿预览：自动注入上下文变量并按数据库绑定的协议片段兜底（不信任外部传协议 key）。 */
    public RenderedPrompt renderDraftContent(String slotKey, String systemTemplate, String userTemplate,
                                             List<Map<String, Object>> variableDefs, Map<String, Object> vars) {
        String cleanKey = slotKey == null ? "" : slotKey.replaceAll("（.*$", "").trim();
        String protocolKey = protocolKeyOf(cleanKey);
        return renderDraft(null, null, 0L, slotKey, systemTemplate, userTemplate, variableDefs, vars,
                CurrentUser.uidOrNull(), null, protocolKey);
    }

    public RenderedPrompt previewPersonal(String slotKey, String uid, String systemTemplate, String userTemplate,
                                          List<Map<String, Object>> variableDefs, String extraInstruction, Map<String, Object> vars) {
        Map<String, Object> obj = requirePersonalSlot(slotKey);
        String protocolKey = obj.get("protocol_fragment_key") == null ? null : str(obj.get("protocol_fragment_key"));
        List<Map<String, Object>> defs = variableDefs == null || variableDefs.isEmpty()
                ? globalVariableDefs(lnum(obj.get("id"))) : variableDefs;
        return renderDraft(null, null, lnum(obj.get("id")), slotKey, systemTemplate, userTemplate, defs, vars,
                uid, extraInstruction, protocolKey);
    }

    private List<Map<String, Object>> globalVariableDefs(long pid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT v.variables_json, p.builtin_variables_json FROM studio_ai_prompt p LEFT JOIN studio_ai_prompt_version v ON v.id=p.current_version_id WHERE p.id=?", pid);
        if (rows.isEmpty()) return new ArrayList<>();
        Object vj = rows.get(0).get("variables_json") != null ? rows.get(0).get("variables_json") : rows.get(0).get("builtin_variables_json");
        return parseVariables(vj == null ? null : str(vj));
    }

    private String protocolKeyOf(String slotKey) {
        if (slotKey == null || slotKey.isBlank()) return null;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT protocol_fragment_key FROM studio_ai_prompt WHERE slot_key=?", slotKey);
        if (rows.isEmpty() || rows.get(0).get("protocol_fragment_key") == null) return null;
        String k = str(rows.get(0).get("protocol_fragment_key")).trim();
        return k.isEmpty() ? null : k;
    }

    /** 学习者备考背景上下文（来自 studio_profile，空档案优雅降级，绝不假定 408 或 2027）。 */
    public String buildLearnerContext(String uid) {
        if (uid == null || uid.isBlank()) {
            return "通用备考学习者（本次调用未绑定特定个人档案，请勿假定其目标院校、专业或具体考试科目）";
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT exam_name, target_school, target_major, target_code, target_type, degree, major, subjects_json " +
                        "FROM studio_profile WHERE user_id=?", uid);
        if (rows.isEmpty()) {
            return "一名备考学习者（尚未在个人档案中填写考试目标与科目，请勿假定其考试科目、考试年份或目标专业）";
        }
        Map<String, Object> p = rows.get(0);
        List<String> parts = new ArrayList<>();
        addCtxPart(parts, "目标考试", p.get("exam_name"));
        addCtxPart(parts, "报考类型", p.get("target_type"));
        String targetMajor = str(p.get("target_major")).trim();
        String targetCode = str(p.get("target_code")).trim();
        if (targetMajor.isEmpty()) targetMajor = targetCode;
        else if (!targetCode.isEmpty() && !targetMajor.contains(targetCode)) targetMajor = targetMajor + "（" + targetCode + "）";
        addCtxPart(parts, "目标专业", targetMajor);
        addCtxPart(parts, "目标院校", p.get("target_school"));
        addCtxPart(parts, "本科专业背景", p.get("major"));
        List<String> subNames = new ArrayList<>();
        String subJson = p.get("subjects_json") == null ? "" : str(p.get("subjects_json"));
        if (!subJson.isBlank() && !"[]".equals(subJson.trim())) {
            try {
                Object parsed = objectMapper.readValue(subJson, Object.class);
                if (parsed instanceof List<?> list) {
                    for (Object item : list) {
                        String code = item instanceof Map<?, ?> m ? str(m.get("code")) : str(item);
                        String name = resolveSubjectContext(uid, code);
                        if (!name.isEmpty() && !subNames.contains(name)) subNames.add(name);
                    }
                }
            } catch (Exception ignored) {}
        }
        if (!subNames.isEmpty()) addCtxPart(parts, "备考科目", String.join("、", subNames.stream().limit(12).toList()));
        if (parts.isEmpty()) {
            return "一名备考学习者（个人档案暂未填写考试目标与科目，请勿假定其考试科目、考试年份或目标专业）";
        }
        return "备考学习者个人档案：" + String.join("；", parts);
    }

    private static void addCtxPart(List<String> parts, String label, Object val) {
        if (val == null) return;
        String s = str(val).trim();
        if (!s.isEmpty() && !"null".equalsIgnoreCase(s) && !"[]".equals(s)) parts.add(label + "=" + s);
    }

    /** 按题目 subject_code 解析中文科目名：优先当前用户「我的科目」字典，再退标准兜底名。 */
    public String resolveSubjectContext(String uid, String rawCode) {
        String code = SubjectCodes.normalizeScopeFilter(rawCode);
        if (code == null || code.isBlank()) return "";
        if (uid != null && !uid.isBlank() && SubjectCodes.isValidCode(code)) {
            try {
                List<String> names = jdbc.queryForList("SELECT name FROM studio_user_subject WHERE uid=? AND code=? LIMIT 1", String.class, uid, code);
                if (!names.isEmpty() && names.get(0) != null && !names.get(0).isBlank()) return names.get(0).trim();
            } catch (Exception ignored) {}
        }
        Map<String, String> fallback = Map.of(
                "408", "计算机学科专业基础（408）",
                "302", "数学",
                "db", "数据库",
                "204", "英语");
        return fallback.getOrDefault(code, code);
    }

    private String fragmentTitleOf(String key) {
        try {
            List<String> t = jdbc.queryForList("SELECT title FROM studio_ai_prompt WHERE slot_key=?", String.class, key);
            return t.isEmpty() || t.get(0) == null ? key : t.get(0);
        } catch (Exception e) {
            return key;
        }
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
            case "protocol" -> "warning";
            default -> "info";
        };
    }

    /** 计算所有对象对共享片段的引用关系（同时考虑当前版本模板与内置默认模板，防止清空引用后误删默认模板依赖的片段）。 */
    private Map<String, List<String>> buildFragmentReferencers() {
        Map<String, LinkedHashSet<String>> refs = new HashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.id, p.title, p.slot_key, p.protocol_fragment_key, p.builtin_user_template, v.content, v.user_template " +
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
            String bound = r.get("protocol_fragment_key") == null ? "" : str(r.get("protocol_fragment_key")).trim();
            if (!bound.isEmpty() && !bound.equals(ownKey)) {
                refs.computeIfAbsent(bound, k -> new LinkedHashSet<>()).add("协议绑定：" + label);
            }
        }
        // 用户个人私有副本当前引用同样保护被引片段不被误删
        List<Map<String, Object>> personalRows = jdbc.queryForList(
                "SELECT p.uid, p.slot_key, v.content, v.user_template FROM studio_prompt_personal p " +
                        "JOIN studio_prompt_personal_version v ON v.id=p.current_version_id AND v.personal_id=p.id");
        for (Map<String, Object> r : personalRows) {
            Set<String> used = PromptTemplate.extractFragmentRefs(str(r.get("content")), str(r.get("user_template")));
            for (String fk : used) {
                refs.computeIfAbsent(fk, k -> new LinkedHashSet<>())
                        .add("用户个人私有模板（" + str(r.get("slot_key")) + " / " + str(r.get("uid")) + "）");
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
        m.put("allowPersonal", toBool(row.get("allow_personal")));
        String protoKeyVal = row.get("protocol_fragment_key") == null ? "" : str(row.get("protocol_fragment_key")).trim();
        m.put("protocolFragmentKey", protoKeyVal.isEmpty() ? null : protoKeyVal);
        m.put("protocolFragmentTitle", protoKeyVal.isEmpty() ? null : fragmentTitleOf(protoKeyVal));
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
        out.put("allowPersonal", s.get("allowPersonal"));
        out.put("protocolFragmentKey", s.get("protocolFragmentKey"));
        out.put("protocolFragmentTitle", s.get("protocolFragmentTitle"));
        String uid = CurrentUser.uidOrNull();
        String sourceLabel = "全局当前生效版";
        boolean overrideActive = false;
        String extraInstruction = "";
        if (uid != null && Boolean.TRUE.equals(s.get("allowPersonal"))) {
            List<Map<String, Object>> prs = jdbc.queryForList(
                    "SELECT p.override_enabled, p.extra_instruction, v.content AS pc, v.user_template AS pu, v.version_no AS pno " +
                            "FROM studio_prompt_personal p LEFT JOIN studio_prompt_personal_version v ON v.id=p.current_version_id " +
                            "WHERE p.uid=? AND p.slot_key=?", uid, slotKey);
            if (!prs.isEmpty()) {
                Map<String, Object> pr = prs.get(0);
                extraInstruction = pr.get("extra_instruction") == null ? "" : str(pr.get("extra_instruction")).trim();
                if (toBool(pr.get("override_enabled")) && pr.get("pc") != null && !str(pr.get("pc")).isBlank()) {
                    overrideActive = true;
                    out.put("content", pr.get("pc"));
                    out.put("userTemplate", pr.get("pu"));
                    sourceLabel = "我的私有副本 v" + pr.get("pno");
                } else if (!extraInstruction.isEmpty()) {
                    sourceLabel = "全局模板 + 我的个人偏好";
                }
            }
        }
        out.put("personalOverrideActive", overrideActive);
        out.put("extraInstruction", extraInstruction);
        out.put("sourceLabel", sourceLabel);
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
        if (body.get("allowPersonal") != null) {
            int ap = toBool(body.get("allowPersonal")) ? 1 : 0;
            if (ap == 1 && !"RUNTIME".equals(str(cur.get("object_type")))) {
                throw new BizException("只有业务接入（RUNTIME）槽位可开放个人定制");
            }
            jdbc.update("UPDATE studio_ai_prompt SET allow_personal=?, updated_by=? WHERE id=?", ap, uid, id);
        }
        if (body.containsKey("protocolFragmentKey")) {
            String pk = body.get("protocolFragmentKey") == null ? "" : str(body.get("protocolFragmentKey")).trim();
            if (pk.isEmpty()) {
                jdbc.update("UPDATE studio_ai_prompt SET protocol_fragment_key=NULL, updated_by=? WHERE id=?", uid, id);
            } else {
                List<String> types = jdbc.queryForList("SELECT object_type FROM studio_ai_prompt WHERE slot_key=?", String.class, pk);
                if (types.isEmpty()) throw new BizException("协议片段「" + pk + "」不存在");
                if (!"FRAGMENT".equals(types.get(0))) throw new BizException("协议绑定目标必须是共享片段（FRAGMENT）类型对象");
                jdbc.update("UPDATE studio_ai_prompt SET protocol_fragment_key=?, updated_by=? WHERE id=?", pk, uid, id);
            }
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

    /* ==================== 个人提示词定制（按 uid 隔离） ==================== */

    private Map<String, Object> requirePersonalSlot(String slotKey) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt WHERE slot_key=? AND object_type='RUNTIME'", slotKey);
        if (rows.isEmpty()) throw new BizException(404, "提示词槽位「" + slotKey + "」不存在");
        Map<String, Object> r = rows.get(0);
        if (!toBool(r.get("allow_personal"))) {
            throw new BizException("提示词「" + str(r.get("title")) + "」暂未开放个人定制，可联系管理员在提示词治理中开启");
        }
        return r;
    }

    private List<Map<String, Object>> loadPersonalRow(String uid, String slotKey) {
        return jdbc.queryForList("SELECT * FROM studio_prompt_personal WHERE uid=? AND slot_key=?", uid, slotKey);
    }

    private long ensurePersonalRow(String uid, String slotKey) {
        List<Map<String, Object>> rows = loadPersonalRow(uid, slotKey);
        if (!rows.isEmpty()) return lnum(rows.get(0).get("id"));
        jdbc.update("INSERT INTO studio_prompt_personal(uid, slot_key, override_enabled, extra_instruction) VALUES(?,?,0,'')", uid, slotKey);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    public Map<String, Object> personalOverview(String uid) {
        List<Map<String, Object>> slots = jdbc.queryForList(
                "SELECT p.*, v.version_no AS global_vno FROM studio_ai_prompt p " +
                        "LEFT JOIN studio_ai_prompt_version v ON v.id=p.current_version_id " +
                        "WHERE p.object_type='RUNTIME' AND p.allow_personal=1 ORDER BY p.group_sort, p.sort_order, p.id");
        List<Map<String, Object>> mine = jdbc.queryForList(
                "SELECT p.*, cv.version_no AS cur_pv_no, " +
                        "(SELECT COUNT(*) FROM studio_prompt_personal_version vc WHERE vc.personal_id=p.id) AS vcnt " +
                        "FROM studio_prompt_personal p LEFT JOIN studio_prompt_personal_version cv ON cv.id=p.current_version_id AND cv.personal_id=p.id " +
                        "WHERE p.uid=?", uid);
        Map<String, Map<String, Object>> mineByKey = new HashMap<>();
        for (Map<String, Object> m : mine) mineByKey.put(str(m.get("slot_key")), m);

        List<Map<String, Object>> items = new ArrayList<>();
        int customizedCount = 0;
        for (Map<String, Object> s : slots) {
            String key = str(s.get("slot_key"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", lnum(s.get("id")));
            item.put("slotKey", key);
            item.put("title", s.get("title"));
            item.put("summary", s.get("summary"));
            item.put("groupCode", s.get("group_code"));
            item.put("groupLabel", s.get("group_label"));
            item.put("groupTagType", groupTagTypeOf(str(s.get("group_code"))));
            item.put("groupSort", s.get("group_sort"));
            item.put("sortOrder", s.get("sort_order"));
            item.put("globalVersionNo", s.get("global_vno") == null ? null : inum(s.get("global_vno"), 1));
            String pk = s.get("protocol_fragment_key") == null ? "" : str(s.get("protocol_fragment_key")).trim();
            item.put("protocolFragmentKey", pk.isEmpty() ? null : pk);
            item.put("protocolFragmentTitle", pk.isEmpty() ? null : fragmentTitleOf(pk));

            boolean overrideOn = false;
            boolean hasPersonalVer = false;
            String extra = "";
            int vcnt = 0;
            Integer pvNo = null;
            Long pvId = null;
            if (mineByKey.containsKey(key)) {
                Map<String, Object> m = mineByKey.get(key);
                overrideOn = toBool(m.get("override_enabled")) && m.get("current_version_id") != null;
                hasPersonalVer = m.get("current_version_id") != null;
                extra = str(m.get("extra_instruction")).trim();
                vcnt = inum(m.get("vcnt"), 0);
                pvNo = m.get("cur_pv_no") == null ? null : inum(m.get("cur_pv_no"), 1);
                pvId = m.get("current_version_id") == null ? null : lnum(m.get("current_version_id"));
            }
            String mode = overrideOn ? (extra.isEmpty() ? "OVERRIDE" : "OVERRIDE_PREF") : (!extra.isEmpty() ? "PREF" : "GLOBAL");
            String modeLabel = switch (mode) {
                case "OVERRIDE" -> "私有副本生效";
                case "OVERRIDE_PREF" -> "私有副本+偏好";
                case "PREF" -> "偏好追加中";
                default -> "跟随全局";
            };
            if (!"GLOBAL".equals(mode)) customizedCount++;
            item.put("mode", mode);
            item.put("modeLabel", modeLabel);
            Map<String, Object> pInfo = new LinkedHashMap<>();
            pInfo.put("overrideEnabled", overrideOn);
            pInfo.put("hasCurrentVersion", hasPersonalVer);
            pInfo.put("currentVersionId", pvId);
            pInfo.put("currentVersionNo", pvNo);
            pInfo.put("extraInstruction", extra);
            pInfo.put("versionCount", vcnt);
            item.put("personal", pInfo);
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slots", items);
        out.put("customizedCount", customizedCount);
        out.put("totalCount", items.size());
        out.put("learnerContext", buildLearnerContext(uid));
        return out;
    }

    public Map<String, Object> personalDetail(String slotKey, String uid) {
        Map<String, Object> obj = requirePersonalSlot(slotKey);
        long pid = lnum(obj.get("id"));
        Map<String, Object> globalDetail = getDetail(pid);

        List<Map<String, Object>> prs = loadPersonalRow(uid, slotKey);
        Map<String, Object> personalOut = new LinkedHashMap<>();
        personalOut.put("id", null);
        personalOut.put("overrideEnabled", false);
        personalOut.put("extraInstruction", "");
        personalOut.put("currentVersionId", null);
        personalOut.put("currentVersionNo", null);
        personalOut.put("versions", List.of());

        if (!prs.isEmpty()) {
            Map<String, Object> pr = prs.get(0);
            Long ppid = lnum(pr.get("id"));
            personalOut.put("id", ppid);
            boolean hasVer = pr.get("current_version_id") != null;
            personalOut.put("overrideEnabled", hasVer && toBool(pr.get("override_enabled")));
            personalOut.put("extraInstruction", str(pr.get("extra_instruction")));
            personalOut.put("currentVersionId", hasVer ? lnum(pr.get("current_version_id")) : null);
            List<Map<String, Object>> vers = jdbc.queryForList(
                    "SELECT id, version_no, note, created_at, CHAR_LENGTH(content) AS clen, CHAR_LENGTH(COALESCE(user_template,'')) AS ulen " +
                            "FROM studio_prompt_personal_version WHERE personal_id=? ORDER BY version_no DESC", ppid);
            List<Map<String, Object>> vBrief = new ArrayList<>();
            for (Map<String, Object> v : vers) {
                Map<String, Object> vm = new LinkedHashMap<>();
                vm.put("id", lnum(v.get("id")));
                vm.put("versionNo", inum(v.get("version_no"), 1));
                vm.put("note", str(v.get("note")));
                vm.put("createdAt", fmtDateTime(v.get("created_at")));
                vm.put("clen", inum(v.get("clen"), 0));
                vm.put("ulen", inum(v.get("ulen"), 0));
                vm.put("isCurrent", hasVer && lnum(v.get("id")) == lnum(pr.get("current_version_id")));
                if (Boolean.TRUE.equals(vm.get("isCurrent"))) personalOut.put("currentVersionNo", vm.get("versionNo"));
                vBrief.add(vm);
            }
            personalOut.put("versions", vBrief);
        }

        String pk = obj.get("protocol_fragment_key") == null ? null : str(obj.get("protocol_fragment_key"));
        Map<String, Object> protocolInfo = new LinkedHashMap<>();
        protocolInfo.put("key", pk);
        protocolInfo.put("title", pk == null || pk.isBlank() ? null : fragmentTitleOf(pk));
        protocolInfo.put("content", pk == null || pk.isBlank() ? "" : loadRawFragmentContent(pk));
        protocolInfo.put("syntax", pk == null || pk.isBlank() ? "" : "{{frag:" + pk + "}}");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slotKey", slotKey);
        out.put("title", globalDetail.get("title"));
        out.put("summary", globalDetail.get("summary"));
        out.put("groupLabel", globalDetail.get("groupLabel"));
        out.put("groupTagType", globalDetail.get("groupTagType"));
        out.put("allowPersonal", true);
        out.put("global", globalDetail);
        out.put("personal", personalOut);
        out.put("protocol", protocolInfo);
        out.put("learnerContext", buildLearnerContext(uid));
        out.put("globalSubjectContextHint", "运行时按本题 subject_code 与「我的科目」字典自动注入 subjectContext；未传科目代码时按题干学科判断");
        List<Map<String, Object>> globalBases = new ArrayList<>();
        Map<String, Object> base0 = new LinkedHashMap<>();
        base0.put("versionId", 0L);
        base0.put("versionNo", 0);
        base0.put("label", "内置出厂默认模板");
        base0.put("content", str(obj.get("builtin_content")));
        base0.put("userTemplate", obj.get("builtin_user_template") == null ? "" : str(obj.get("builtin_user_template")));
        globalBases.add(base0);
        List<Map<String, Object>> gv = jdbc.queryForList(
                "SELECT id, version_no, note, content, user_template FROM studio_ai_prompt_version WHERE prompt_id=? ORDER BY version_no DESC LIMIT 20", pid);
        for (Map<String, Object> g : gv) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("versionId", lnum(g.get("id")));
            b.put("versionNo", inum(g.get("version_no"), 1));
            b.put("label", "全局 v" + inum(g.get("version_no"), 1) + (str(g.get("note")).isEmpty() ? "" : " · " + str(g.get("note"))));
            b.put("content", str(g.get("content")));
            b.put("userTemplate", g.get("user_template") == null ? "" : str(g.get("user_template")));
            globalBases.add(b);
        }
        out.put("globalBases", globalBases);
        return out;
    }

    @Transactional
    public Map<String, Object> savePersonalPref(String slotKey, String uid, String extraInstruction) {
        requirePersonalSlot(slotKey);
        String extra = extraInstruction == null ? "" : extraInstruction.trim();
        if (extra.length() > 4000) throw new BizException("个人偏好说明请控制在 4000 字以内");
        long ppid = ensurePersonalRow(uid, slotKey);
        jdbc.update("UPDATE studio_prompt_personal SET extra_instruction=? WHERE id=?", extra, ppid);
        cleanupEmptyPersonalRow(ppid, uid);
        return personalDetail(slotKey, uid);
    }

    private void cleanupEmptyPersonalRow(long ppid, String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT extra_instruction FROM studio_prompt_personal WHERE id=?", ppid);
        if (rows.isEmpty()) return;
        String extra = str(rows.get(0).get("extra_instruction")).trim();
        Integer vcnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_prompt_personal_version WHERE personal_id=?", Integer.class, ppid);
        if (extra.isEmpty() && (vcnt == null || vcnt == 0)) {
            jdbc.update("DELETE FROM studio_prompt_personal WHERE id=? AND uid=?", ppid, uid);
        }
    }

    @Transactional
    public Map<String, Object> setPersonalOverride(String slotKey, String uid, boolean enabled) {
        requirePersonalSlot(slotKey);
        List<Map<String, Object>> rows = loadPersonalRow(uid, slotKey);
        if (rows.isEmpty()) {
            if (enabled) throw new BizException("尚未保存个人私有副本版本，请先「保存为我的私有副本」后再开启覆盖");
            return personalDetail(slotKey, uid);
        }
        long ppid = lnum(rows.get(0).get("id"));
        if (enabled && rows.get(0).get("current_version_id") == null) {
            throw new BizException("当前还没有可用的个人私有副本版本，请先保存一个个人版本");
        }
        jdbc.update("UPDATE studio_prompt_personal SET override_enabled=? WHERE id=? AND uid=?", enabled ? 1 : 0, ppid, uid);
        cleanupEmptyPersonalRow(ppid, uid);
        return personalDetail(slotKey, uid);
    }

    private void validateProtocolReference(String slotKey, String protocolKey, String content, String userTemplate) {
        if (protocolKey == null || protocolKey.isBlank()) return;
        Set<String> refs = PromptTemplate.extractFragmentRefs(content, userTemplate);
        if (!refs.contains(protocolKey)) {
            throw new BizException("为保证程序能正确解析模型结果，个人私有副本必须保留系统协议引用 {{frag:" + protocolKey + "}}。" +
                    "请点击编辑区「插入协议引用」按钮加入后再保存；个人风格偏好建议直接写到「个人偏好追加」中。");
        }
    }

    @Transactional
    public Map<String, Object> savePersonalVersion(String slotKey, String uid, String content, String userTemplate,
                                                  Object variablesObj, String note, boolean activate) {
        Map<String, Object> obj = requirePersonalSlot(slotKey);
        if (content == null || content.isBlank()) throw new BizException("个人私有副本 System 正文不能为空");
        if (content.length() > 50000) throw new BizException("System 正文请控制在 50000 字以内");
        String ut = userTemplate == null ? "" : userTemplate;
        if (ut.length() > 50000) throw new BizException("User 模板请控制在 50000 字以内");
        String cleanNote = note == null ? "" : note.trim();
        if (cleanNote.length() > 200) throw new BizException("版本说明请控制在 200 字以内");
        String pk = obj.get("protocol_fragment_key") == null ? null : str(obj.get("protocol_fragment_key"));
        validateProtocolReference(slotKey, pk, content, ut);

        long ppid = ensurePersonalRow(uid, slotKey);
        Object varsToSave = variablesObj != null ? variablesObj : globalVariableDefs(lnum(obj.get("id")));
        String varsJson = toJson(normalizeVariables(varsToSave));
        Integer maxV = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM studio_prompt_personal_version WHERE personal_id=?", Integer.class, ppid);
        int nextV = (maxV == null ? 0 : maxV) + 1;
        jdbc.update("INSERT INTO studio_prompt_personal_version(personal_id, version_no, content, user_template, variables_json, note) VALUES(?,?,?,?,?,?)",
                ppid, nextV, content, ut, varsJson, cleanNote);
        Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (activate) {
            jdbc.update("UPDATE studio_prompt_personal SET current_version_id=?, override_enabled=1 WHERE id=?", vid, ppid);
        } else {
            // 草稿版本落库时若该用户还没有任何当前版本，也设为当前版本（开关不自动打开）
            List<Map<String, Object>> cur = jdbc.queryForList("SELECT current_version_id FROM studio_prompt_personal WHERE id=?", ppid);
            if (!cur.isEmpty() && cur.get(0).get("current_version_id") == null) {
                jdbc.update("UPDATE studio_prompt_personal SET current_version_id=? WHERE id=?", vid, ppid);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("versionId", vid);
        out.put("versionNo", nextV);
        out.put("activated", activate);
        return out;
    }

    private Map<String, Object> ownedPersonalVersion(long versionId, String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pv.*, p.uid AS owner_uid, p.slot_key, p.current_version_id, p.override_enabled FROM studio_prompt_personal_version pv " +
                        "JOIN studio_prompt_personal p ON p.id=pv.personal_id WHERE pv.id=?", versionId);
        if (rows.isEmpty() || !uid.equals(str(rows.get(0).get("owner_uid")))) {
            throw new BizException(404, "个人提示词版本不存在或无权访问");
        }
        return rows.get(0);
    }

    public Map<String, Object> getPersonalVersion(long versionId, String uid) {
        Map<String, Object> v = ownedPersonalVersion(versionId, uid);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", lnum(v.get("id")));
        out.put("personalId", lnum(v.get("personal_id")));
        out.put("slotKey", str(v.get("slot_key")));
        out.put("versionNo", inum(v.get("version_no"), 1));
        out.put("content", str(v.get("content")));
        out.put("userTemplate", v.get("user_template") == null ? "" : str(v.get("user_template")));
        out.put("variables", parseVariables(v.get("variables_json") == null ? null : str(v.get("variables_json"))));
        out.put("note", str(v.get("note")));
        out.put("createdAt", fmtDateTime(v.get("created_at")));
        out.put("isCurrent", v.get("current_version_id") != null && lnum(v.get("current_version_id")) == lnum(v.get("id")));
        return out;
    }

    @Transactional
    public String activatePersonalVersion(long versionId, String uid) {
        Map<String, Object> v = ownedPersonalVersion(versionId, uid);
        jdbc.update("UPDATE studio_prompt_personal SET current_version_id=?, override_enabled=1 WHERE id=?",
                versionId, lnum(v.get("personal_id")));
        return str(v.get("slot_key"));
    }

    @Transactional
    public String deletePersonalVersion(long versionId, String uid) {
        Map<String, Object> v = ownedPersonalVersion(versionId, uid);
        long ppid = lnum(v.get("personal_id"));
        String slotKey = str(v.get("slot_key"));
        boolean isCurrent = v.get("current_version_id") != null && lnum(v.get("current_version_id")) == lnum(v.get("id"));
        if (isCurrent) {
            if (toBool(v.get("override_enabled"))) {
                throw new BizException("该私有版本正在作为你的生效副本使用，请先切换到其它个人版本或关闭「启用私有副本」开关后再删除");
            }
            Long fallbackId = null;
            List<Long> others = jdbc.queryForList(
                    "SELECT id FROM studio_prompt_personal_version WHERE personal_id=? AND id<>? ORDER BY version_no DESC LIMIT 1", Long.class, ppid, versionId);
            if (!others.isEmpty()) fallbackId = ((Number) others.get(0)).longValue();
            jdbc.update("UPDATE studio_prompt_personal SET current_version_id=? WHERE id=?", fallbackId, ppid);
        }
        jdbc.update("DELETE FROM studio_prompt_personal_version WHERE id=?", versionId);
        cleanupEmptyPersonalRow(ppid, uid);
        return slotKey;
    }

    @Transactional
    public int resetAllPersonal(String slotKey, String uid) {
        requirePersonalSlot(slotKey);
        List<Map<String, Object>> rows = loadPersonalRow(uid, slotKey);
        if (rows.isEmpty()) return 0;
        long ppid = lnum(rows.get(0).get("id"));
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_prompt_personal_version WHERE personal_id=?", Integer.class, ppid);
        jdbc.update("DELETE FROM studio_prompt_personal_version WHERE personal_id=?", ppid);
        jdbc.update("DELETE FROM studio_prompt_personal WHERE id=? AND uid=?", ppid, uid);
        return cnt == null ? 0 : cnt;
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
