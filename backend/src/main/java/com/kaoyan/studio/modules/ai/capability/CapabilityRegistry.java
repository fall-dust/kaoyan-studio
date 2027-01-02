package com.kaoyan.studio.modules.ai.capability;

import com.kaoyan.studio.modules.ai.MemoryService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.kb.KbIndexService;
import com.kaoyan.studio.modules.kb.KbSearchService;
import com.kaoyan.studio.modules.kb.KbService;
import com.kaoyan.studio.modules.kb.KbSourceExtractor;
import com.kaoyan.studio.modules.note.NoteService;
import com.kaoyan.studio.modules.subsystem.SubsystemService;
import com.kaoyan.studio.modules.subsystem.entity.MenuNode;
import com.kaoyan.studio.modules.undo.UndoService;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.security.PermissionCatalog;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.*;

/**
 * 能力注册表：系统内所有「用户能做、AI 也能做」的操作在这里登记。
 * - 只登记业务能力；提权类（角色/权限/系统设置/AI 密钥）**永不登记**，从机制上杜绝越权；
 * - 每个能力复用既有 Service，权限与归属校验和界面完全同构；
 * - listFor 只返回当前账号有权调用的能力，无权能力对模型完全不可见。
 */
@Service
public class CapabilityRegistry {

    private final Map<String, Capability> all = new LinkedHashMap<>();
    private final JdbcTemplate jdbc;
    // 切片 14：补偿器需要在能力执行后反向调用同一批业务 Service（删除刚写入的笔记 / 文档、失效记忆）
    private final NoteService noteService;
    private final KbService kbService;
    private final MemoryService memoryService;

    // 切片 4 新增领域依赖：setter 注入保持原构造器签名不变；能力执行前 Spring 已完成注入
    private com.kaoyan.studio.modules.study.v2.StudyPlanService studyPlanService;
    private com.kaoyan.studio.modules.governance.ShareQualityAdvisor shareQualityAdvisor;
    private com.kaoyan.studio.modules.ai.TutorService tutorService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTutorService(com.kaoyan.studio.modules.ai.TutorService tutorService) {
        this.tutorService = tutorService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStudyPlanService(com.kaoyan.studio.modules.study.v2.StudyPlanService studyPlanService) {
        this.studyPlanService = studyPlanService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShareQualityAdvisor(com.kaoyan.studio.modules.governance.ShareQualityAdvisor shareQualityAdvisor) {
        this.shareQualityAdvisor = shareQualityAdvisor;
    }

    public CapabilityRegistry(JdbcTemplate jdbc,
                              QuestionService questionService,
                              NoteService noteService,
                              SubsystemService subsystemService,
                              KbService kbService,
                              KbIndexService kbIndexService,
                              KbSearchService kbSearchService,
                              KbSourceExtractor extractor,
                              MemoryService memoryService,
                              com.kaoyan.studio.modules.governance.SharePackService sharePackService,
                              com.kaoyan.studio.security.OwnershipGuard ownershipGuard,
                              UndoService undoService) {
        this.jdbc = jdbc;
        this.noteService = noteService;
        this.kbService = kbService;
        this.memoryService = memoryService;

        // ==================== L0 只读 ====================
        reg(new Capability("kb.search", "检索知识库",
                "在知识库（文档/题目/笔记/学习画像）中检索，返回命中的片段与来源编号",
                List.of(PermissionCatalog.KB_READ), 0,
                params("q", "string!", "scope", "string", "limit", "number"),
                args -> kbSearchService.search(str(args, "q"), str(args, "scope"),
                        num(args, "subsystemId") == null ? null : num(args, "subsystemId"),
                        num(args, "limit") == null ? 8 : num(args, "limit").intValue())
                        .stream().map(KbSearchService.Hit::toMap).toList(),
                null));

        reg(new Capability("question.get", "查看题目",
                "按题目主键读取题干、答案、解析、章节与科目",
                List.of(PermissionCatalog.STUDY_SELF, PermissionCatalog.CONTENT_READ), 0,
                params("id", "number!"),
                args -> questionService.detail(requireLong(args, "id")),
                null));

        reg(new Capability("note.list", "列出我的笔记",
                "按关键词列出本人笔记（标题、正文摘要、关联题号）",
                List.of(PermissionCatalog.STUDY_SELF), 0,
                params("keyword", "string"),
                args -> noteService.list(Map.of("keyword", str(args, "keyword") == null ? "" : str(args, "keyword"))),
                null));

        reg(new Capability("menu.list", "列出菜单",
                "列出当前账号可见的空间与菜单清单（含 viewKey 与排序）",
                List.of(), 0, Map.of(),
                args -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    List<Map<String, Object>> spaces = new ArrayList<>();
                    for (var s : subsystemService.listVisible(CurrentUser.uidOrNull())) {
                        spaces.add(Map.of("id", s.getId(), "code", s.getCode(), "name", s.getName(), "sortOrder", s.getSortOrder()));
                    }
                    List<Map<String, Object>> menus = new ArrayList<>();
                    for (var m : subsystemService.listCurrentUserVisibleMenus()) {
                        menus.add(Map.of("id", m.getId(), "subsystemId", m.getSubsystemId(), "title", m.getTitle(),
                                "viewKey", m.getViewKey() == null ? "" : m.getViewKey(), "sortOrder", m.getSortOrder(),
                                "nodeType", m.getNodeType()));
                    }
                    out.put("spaces", spaces);
                    out.put("menus", menus);
                    return out;
                },
                null));

        reg(new Capability("stats.summary", "我的学习画像",
                "读取本人作答统计、错题池规模与薄弱章节 Top5",
                List.of(PermissionCatalog.STUDY_SELF), 0, Map.of(),
                args -> extractor.collectStats(CurrentUser.uid()).text(),
                null));

        reg(new Capability("question.list", "检索我的题目",
                "按关键词 / 章节在「我能看到的题目」里搜索，返回题号、题型、章节与题干摘要（可见性与题库完全一致）",
                List.of(PermissionCatalog.STUDY_SELF, PermissionCatalog.CONTENT_READ), 0,
                params("keyword", "string", "chapter", "string", "limit", "number"),
                args -> {
                    com.kaoyan.studio.security.OwnershipGuard.SqlCondition rc = ownershipGuard.readableQuestionsCondition("q");
                    StringBuilder where = new StringBuilder(rc.sql());
                    List<Object> params = new ArrayList<>(rc.args());
                    String kw = str(args, "keyword");
                    if (kw != null && !kw.isBlank()) {
                        where.append(" AND (q.qid LIKE ? OR q.stem_md LIKE ? OR q.chapter_name LIKE ?) ");
                        String like = "%" + kw.trim() + "%";
                        params.add(like);
                        params.add(like);
                        params.add(like);
                    }
                    String chapter = str(args, "chapter");
                    if (chapter != null && !chapter.isBlank()) {
                        where.append(" AND q.chapter_name LIKE ? ");
                        params.add("%" + chapter.trim() + "%");
                    }
                    Long limit = num(args, "limit");
                    params.add(limit == null ? 8 : Math.min(20, Math.max(1, limit.intValue())));
                    return jdbc.queryForList(
                            "SELECT q.id, q.qid, q.q_type AS qType, q.chapter_name AS chapterName, " +
                                    "q.subject_code AS subjectCode, LEFT(q.stem_md, 160) AS stem " +
                                    "FROM studio_question q WHERE " + where + " ORDER BY q.id DESC LIMIT ?",
                            params.toArray());
                },
                null));

        // ==================== L1 本人数据新增/小改 ====================
        reg(new Capability("note.create", "新建笔记",
                "新建一篇本人笔记，必须关联至少一道题目",
                List.of(PermissionCatalog.STUDY_SELF), 1,
                params("title", "string", "contentMd", "string!", "questionIds", "array!"),
                args -> noteService.save(new LinkedHashMap<>(Map.of(
                        "title", str(args, "title") == null ? "" : str(args, "title"),
                        "contentMd", str(args, "contentMd") == null ? "" : str(args, "contentMd"),
                        "questionIds", args.get("questionIds")))),
                null));

        // 切片 3：AI 运行保存笔记草稿必须走显式确认卡。note.create 是 L1（preview 即签发令牌、
        // 状态直接 CONFIRMED），若被 AI 运行复用，用户确认时 confirm 会因非 PENDING 被拒。
        // 故注册 L2 包装能力：executor 复用同一个 NoteService.save，仅风险口径不同、强制走确认卡。
        reg(new Capability("note.create.confirmed", "保存 AI 笔记草稿（需确认）",
                "将 AI 生成的笔记草稿保存为本人笔记，必须关联至少一道题目；保存前需用户确认",
                List.of(PermissionCatalog.STUDY_SELF), 2,
                params("title", "string", "contentMd", "string!", "questionIds", "array!"),
                args -> noteService.save(new LinkedHashMap<>(Map.of(
                        "title", str(args, "title") == null ? "" : str(args, "title"),
                        "contentMd", str(args, "contentMd") == null ? "" : str(args, "contentMd"),
                        "questionIds", args.get("questionIds")))),
                args -> {
                    int n = args.get("questionIds") instanceof List<?> l ? l.size() : 0;
                    String title = str(args, "title");
                    return Map.of("summary", "新建 1 篇本人笔记，关联 " + n + " 道题目",
                            "title", title == null ? "" : title);
                }));

        reg(new Capability("note.update", "修改笔记",
                "修改本人已有笔记的标题、正文或关联题目",
                List.of(PermissionCatalog.STUDY_SELF), 1,
                params("id", "number!", "title", "string", "contentMd", "string", "questionIds", "array"),
                args -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("id", requireLong(args, "id"));
                    if (args.containsKey("title")) body.put("title", str(args, "title"));
                    if (args.containsKey("contentMd")) body.put("contentMd", str(args, "contentMd"));
                    if (args.containsKey("questionIds")) body.put("questionIds", args.get("questionIds"));
                    return noteService.save(body);
                },
                null));

        reg(new Capability("question.create", "新建题目",
                "新建一道题目（题号、题干必填），写入后可在题库中管理",
                List.of(PermissionCatalog.LIBRARY_OWN, PermissionCatalog.CONTENT_WRITE), 1,
                params("qid", "string!", "stemMd", "string!", "qType", "string", "chapterName", "string",
                        "subjectCode", "string", "answerMd", "string", "analysisMd", "string", "maxScore", "number",
                        "bankIds", "array"),
                args -> {
                    Question q = new Question();
                    q.setQid(str(args, "qid"));
                    q.setStemMd(str(args, "stemMd"));
                    q.setQType(str(args, "qType") == null ? "choice" : str(args, "qType"));
                    q.setChapterName(str(args, "chapterName"));
                    q.setSubjectCode(str(args, "subjectCode"));
                    q.setAnswerMd(str(args, "answerMd"));
                    q.setAnalysisMd(str(args, "analysisMd"));
                    if (num(args, "maxScore") != null) q.setMaxScore(new BigDecimal(String.valueOf(num(args, "maxScore"))));
                    return questionService.saveQuestion(q, null, longList(args.get("bankIds")));
                },
                null));

        reg(new Capability("question.update", "修改题目字段",
                "按题目主键改题干/答案/解析/章节/科目/题型/满分等字段（只改传入的字段）",
                List.of(PermissionCatalog.LIBRARY_OWN, PermissionCatalog.CONTENT_WRITE), 1,
                params("id", "number!", "qid", "string", "stemMd", "string", "answerMd", "string", "analysisMd", "string",
                        "chapterName", "string", "subjectCode", "string", "qType", "string", "maxScore", "number"),
                args -> {
                    Long id = requireLong(args, "id");
                    Question q = new Question();
                    q.setId(id);
                    if (args.containsKey("qid")) q.setQid(str(args, "qid"));
                    if (args.containsKey("stemMd")) q.setStemMd(str(args, "stemMd"));
                    if (args.containsKey("answerMd")) q.setAnswerMd(str(args, "answerMd"));
                    if (args.containsKey("analysisMd")) q.setAnalysisMd(str(args, "analysisMd"));
                    if (args.containsKey("chapterName")) q.setChapterName(str(args, "chapterName"));
                    if (args.containsKey("subjectCode")) {
                        q.setSubjectCode(str(args, "subjectCode"));
                        q.setSubjectCodeProvided(true);
                    }
                    if (args.containsKey("qType")) q.setQType(str(args, "qType"));
                    if (num(args, "maxScore") != null) q.setMaxScore(new BigDecimal(String.valueOf(num(args, "maxScore"))));
                    return questionService.saveQuestion(q, null, null);
                },
                null));

        reg(new Capability("kb.doc.update", "修改知识文档",
                "修改本人知识文档的标题或 Markdown 正文，并重建分块索引",
                List.of(PermissionCatalog.KB_WRITE), 1,
                params("id", "number!", "title", "string", "contentMd", "string"),
                args -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    if (args.containsKey("title")) body.put("title", str(args, "title"));
                    if (args.containsKey("contentMd")) body.put("contentMd", str(args, "contentMd"));
                    return kbService.update(requireLong(args, "id"), body);
                },
                null));

        reg(new Capability("memory.forget", "忘掉一条记忆",
                "让本人的一条长期记忆立即失效（保留谱系留痕，不再进入任何提示词；按记忆 id）",
                List.of(PermissionCatalog.AI_MEMORY), 1,
                params("id", "number!"),
                args -> {
                    memoryService.forget(requireLong(args, "id"));
                    return Map.of("forgotten", true, "id", requireLong(args, "id"));
                },
                null));

        reg(new Capability("menu.create", "新建菜单",
                "在指定空间下新建菜单或分组（空间编辑权由服务端校验）",
                List.of(), 1,
                params("subsystemId", "number!", "title", "string!", "icon", "string", "viewKey", "string",
                        "nodeType", "string", "parentId", "number", "shortLabel", "string"),
                args -> {
                    MenuNode node = new MenuNode();
                    node.setSubsystemId(requireLong(args, "subsystemId"));
                    node.setTitle(str(args, "title"));
                    node.setIcon(str(args, "icon") == null ? "Circle" : str(args, "icon"));
                    node.setViewKey(str(args, "viewKey"));
                    node.setNodeType(str(args, "nodeType") == null ? "PAGE" : str(args, "nodeType"));
                    node.setParentId(num(args, "parentId"));
                    node.setShortLabel(str(args, "shortLabel"));
                    return subsystemService.saveMenuNode(node);
                },
                null));

        reg(new Capability("menu.update", "修改菜单",
                "改名、换图标、改短标签或隐藏指定菜单（空间编辑权由服务端校验）",
                List.of(), 1,
                params("id", "number!", "title", "string", "icon", "string", "shortLabel", "string", "hidden", "bool"),
                args -> {
                    MenuNode node = new MenuNode();
                    Long id = requireLong(args, "id");
                    List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_menu_node WHERE id=?", id);
                    if (rows.isEmpty()) throw new BizException(404, "菜单不存在");
                    Map<String, Object> exist = rows.get(0);
                    node.setId(id);
                    node.setSubsystemId(((Number) exist.get("subsystem_id")).longValue());
                    node.setTitle(args.containsKey("title") ? str(args, "title") : String.valueOf(exist.get("title")));
                    node.setIcon(args.containsKey("icon") ? str(args, "icon")
                            : exist.get("icon") == null ? "Circle" : String.valueOf(exist.get("icon")));
                    node.setShortLabel(args.containsKey("shortLabel") ? str(args, "shortLabel")
                            : exist.get("short_label") == null ? null : String.valueOf(exist.get("short_label")));
                    if (args.containsKey("hidden")) node.setHidden(Boolean.parseBoolean(String.valueOf(args.get("hidden"))));
                    return subsystemService.saveMenuNode(node);
                },
                null));

        reg(new Capability("memory.remember", "记住这件事",
                "把用户明确要求长期记住的信息写入个人 AI 记忆（默认 PREF/PROFILE 等类型，立即生效；"
                        + "replaceId 可指定被替代的旧记忆，旧条保留谱系但立即失效）",
                List.of(PermissionCatalog.AI_MEMORY), 1,
                params("content", "string!", "memoryType", "string", "kind", "string", "confidence", "number",
                        "purposeMask", "string", "supersedes", "number"),
                args -> memoryService.remember(new LinkedHashMap<>(args)),
                null));

        reg(new Capability("kb.doc.create", "新建知识文档",
                "以 Markdown 正文新建一篇本人知识文档并自动分块索引",
                List.of(PermissionCatalog.KB_WRITE), 1,
                params("title", "string!", "contentMd", "string!"),
                args -> kbService.createText(new LinkedHashMap<>(args)),
                null));

        // ==================== L2 破坏性或影响面大（必须确认） ====================
        reg(new Capability("menu.reorder", "调整菜单顺序",
                "把某空间下的菜单按给定 id 顺序重排（与界面拖拽同款语义）",
                List.of(), 2,
                params("subsystemId", "number!", "orderedIds", "array!"),
                args -> {
                    Long subId = requireLong(args, "subsystemId");
                    List<Long> ids = longList(args.get("orderedIds"));
                    if (ids.isEmpty()) throw new BizException(400, "请提供菜单顺序列表");
                    subsystemService.reorderMenus(subId, ids);
                    return Map.of("subsystemId", subId, "ordered", ids.size());
                },
                args -> Map.of("summary", "将调整空间 #" + num(args, "subsystemId") + " 下 " + longList(args.get("orderedIds")).size() + " 个菜单的顺序",
                        "count", longList(args.get("orderedIds")).size())));

        reg(new Capability("menu.move", "移动菜单",
                "改菜单的父子关系（挂到新的分组或空间顶层），与界面拖拽改层级同款语义",
                List.of(), 2,
                params("id", "number!", "parentId", "number", "subsystemId", "number"),
                args -> {
                    Long id = requireLong(args, "id");
                    List<Map<String, Object>> payload = new ArrayList<>();
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", id);
                    if (args.containsKey("parentId")) item.put("parentId", num(args, "parentId"));
                    if (args.containsKey("subsystemId")) item.put("subsystemId", num(args, "subsystemId"));
                    payload.add(item);
                    subsystemService.moveMenuItems(payload);
                    return Map.of("moved", true, "id", id);
                },
                args -> Map.of("summary", "将移动菜单 #" + num(args, "id")
                        + (num(args, "parentId") == null ? " 到顶层" : (" 到分组 #" + num(args, "parentId"))),
                        "count", 1)));

        reg(new Capability("menu.delete", "删除菜单",
                "删除指定菜单节点（可撤回）",
                List.of(), 2,
                params("id", "number!"),
                args -> {
                    Long id = requireLong(args, "id");
                    subsystemService.deleteMenuNode(id);
                    return Map.of("deleted", true, "id", id);
                },
                args -> Map.of("summary", "将删除菜单 #" + num(args, "id"), "count", 1)));

        reg(new Capability("note.delete", "删除笔记",
                "删除本人笔记并生成可撤回批次",
                List.of(PermissionCatalog.STUDY_SELF), 2,
                params("id", "number!"),
                args -> noteService.delete(requireLong(args, "id")),
                args -> Map.of("summary", "将删除笔记 #" + num(args, "id") + "（含题目关联）", "count", 1)));

        reg(new Capability("question.delete", "删除题目",
                "删除题目并生成可撤回批次（同时清理关联作答与笔记归属）",
                List.of(PermissionCatalog.CONTENT_WRITE, PermissionCatalog.LIBRARY_OWN), 2,
                params("ids", "array!"),
                args -> {
                    List<Long> ids = longList(args.get("ids"));
                    if (ids.isEmpty()) throw new BizException(400, "请提供要删除的题目 id");
                    return undoService.executeDirect("QUESTION_DELETE", Map.of("ids", ids));
                },
                args -> {
                    List<Long> ids = longList(args.get("ids"));
                    int cnt = ids.isEmpty() ? 0 : jdbc.queryForObject(
                            "SELECT COUNT(*) FROM studio_question WHERE id IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")",
                            Integer.class, ids.toArray());
                    return Map.of("summary", "将删除 " + ids.size() + " 道题目（实际命中 " + cnt + " 道），并同步清理关联数据", "count", cnt);
                }));

        reg(new Capability("kb.sync", "重建知识索引",
                "把题目/笔记/学习画像重新编入知识库索引（增量或全量）",
                List.of(PermissionCatalog.KB_SYNC), 2,
                params("kind", "string"),
                args -> kbIndexService.sync(str(args, "kind") == null ? "INCR" : str(args, "kind")),
                args -> Map.of("summary", "将重建本人业务数据知识索引（" + ("FULL".equalsIgnoreCase(str(args, "kind")) ? "全量" : "增量") + "）", "count", 1)));

        reg(new Capability("kb.doc.delete", "删除知识文档",
                "删除本人知识文档及其全部分块",
                List.of(PermissionCatalog.KB_WRITE), 2,
                params("id", "number!"),
                args -> {
                    kbService.delete(requireLong(args, "id"));
                    return Map.of("deleted", true);
                },
                args -> Map.of("summary", "将删除知识文档 #" + num(args, "id") + " 及其分块", "count", 1)));

        // ==================== L3 管理级 / 对外可见（双重确认） ====================
        reg(new Capability("share.publish", "发布共享题包",
                "把本人题目发布为公共共享包（包内题目与科目快照将进入公共市场，不可撤销为私有）",
                List.of(), 3,
                params("title", "string!", "questionIds", "array!", "description", "string",
                        "labels", "array", "confirmPublic", "bool!"),
                args -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("title", str(args, "title"));
                    body.put("questionIds", args.get("questionIds"));
                    body.put("description", str(args, "description") == null ? "" : str(args, "description"));
                    body.put("labels", args.get("labels"));
                    // 对外公开必须由用户在参数里显式声明，模型不能替用户「默认同意」
                    body.put("confirmPublic", Boolean.parseBoolean(String.valueOf(args.get("confirmPublic"))));
                    return sharePackService.publish(body);
                },
                args -> {
                    Map<String, Object> rev = new LinkedHashMap<>();
                    rev.put("summary", "将把 " + longList(args.get("questionIds")).size()
                            + " 道题以《" + str(args, "title") + "》发布到公共共享市场（对外可见，需再次确认）");
                    rev.put("count", longList(args.get("questionIds")).size());
                    if (shareQualityAdvisor != null) {
                        // 只读质检建议（方案 10.5）：只给建议不自动发布，发布本身仍由 L3 确认后走原 Service
                        rev.put("qualityAdvice", shareQualityAdvisor.precheck(CurrentUser.uid(),
                                longList(args.get("questionIds")), str(args, "title"), str(args, "description")));
                    }
                    return rev;
                }));

        reg(new Capability("share.withdraw", "撤回共享题包",
                "下架本人已发布的共享包，市场将不再可见（已下载副本不受影响，可再用 share.republish 恢复上架）",
                List.of(), 3,
                params("packUid", "string!"),
                args -> {
                    String packUid = requireStr(args, "packUid");
                    Map<String, Object> r = sharePackService.withdraw(packUid);
                    Map<String, Object> out = new LinkedHashMap<>(r == null ? Map.of() : r);
                    // 补偿动作：下架属于「对外可见性」变更，用重新上架补偿，而不是快照回滚
                    out.put("revert", Map.of("key", "share.republish", "label", "恢复上架",
                            "args", Map.of("packUid", packUid)));
                    return out;
                },
                args -> Map.of("summary", "将下架共享包 " + str(args, "packUid") + "，市场不再可见", "count", 1)));

        reg(new Capability("share.republish", "重新上架共享包",
                "把本人已下架的共享包重新发布到公共市场（内容不变）",
                List.of(), 3,
                params("packUid", "string!"),
                args -> sharePackService.republish(requireStr(args, "packUid")),
                args -> Map.of("summary", "将把共享包 " + str(args, "packUid") + " 重新上架到公共市场", "count", 1)));

        reg(new Capability("share.updateInfo", "修改共享包信息",
                "修改本人共享包的名称、简介与标签（不影响包内题目）",
                List.of(), 2,
                params("packUid", "string!", "title", "string", "description", "string"),
                args -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    if (args.containsKey("title")) body.put("title", str(args, "title"));
                    if (args.containsKey("description")) body.put("description", str(args, "description"));
                    return sharePackService.updateBasicInfo(requireStr(args, "packUid"), body);
                },
                args -> Map.of("summary", "将修改共享包 " + str(args, "packUid") + " 的名称/简介", "count", 1)));

        // ==================== 切片 4：学习闭环、候选导入与共享质检 ====================
        reg(new Capability("share.quality.check", "共享题包质量预检建议",
                "只读检查题目归属、参考答案缺失与敏感信息（密钥/证件号/手机号等），只给建议绝不自动发布",
                List.of(), 0,
                params("questionIds", "array!", "title", "string", "description", "string"),
                args -> shareQualityAdvisor == null ? Map.of("summary", "预检服务未就绪") : shareQualityAdvisor.precheck(
                        CurrentUser.uid(), longList(args.get("questionIds")), str(args, "title"), str(args, "description")),
                null));

        reg(new Capability("study.plan.activate", "确认并生效学习计划",
                "把预演的练习推荐计划保存为用户当前生效计划（写本人学习空间，可周期复评）",
                List.of(PermissionCatalog.STUDY_SELF), 2,
                params("runId", "number", "title", "string!", "goal", "string", "items", "array!", "diagnosisSummary", "string"),
                args -> {
                    if (studyPlanService == null) throw new BizException(500, "学习计划服务未就绪");
                    String uid = CurrentUser.uid();
                    List<Map<String, Object>> items = new ArrayList<>();
                    if (args.get("items") instanceof List<?> list) {
                        for (Object o : list) if (o instanceof Map<?, ?> m) {
                            Map<String, Object> im = new LinkedHashMap<>();
                            m.forEach((k, v) -> im.put(String.valueOf(k), v));
                            items.add(im);
                        }
                    }
                    return studyPlanService.activate(uid,
                            num(args, "runId"), str(args, "title"), str(args, "goal") == null ? "" : str(args, "goal"),
                            items, str(args, "diagnosisSummary") == null ? "" : str(args, "diagnosisSummary"));
                },
                args -> {
                    int cnt = args.get("items") instanceof List<?> l ? l.size() : 0;
                    return Map.of("summary", "将把《 " + str(args, "title") + " 》中的 " + cnt
                            + " 道推荐练习确认为生效学习计划（保留推荐理由与证据）", "count", cnt);
                }));

        reg(new Capability("question.import.confirmed", "确认导入候选题目",
                "把经 Schema 校验与查重的候选题目写入本人私有题库（底层复用 QuestionService.saveQuestion，按题干防重复写）",
                List.of(PermissionCatalog.LIBRARY_OWN, PermissionCatalog.CONTENT_WRITE), 2,
                params("runId", "number", "items", "array!", "includeDuplicates", "bool"),
                args -> {
                    String uid = CurrentUser.uid();
                    // 已有题干规范化哈希集合：确认重放/批次重试/批次内重复均不会二次写入同一题
                    Set<String> ownedHashes = new HashSet<>();
                    for (Map<String, Object> row : jdbc.queryForList(
                            "SELECT stem_md FROM studio_question WHERE uid=? AND scope_type='USER'", uid)) {
                        ownedHashes.add(com.kaoyan.studio.modules.kb.v2.EmbeddingService.sha256(
                                com.kaoyan.studio.modules.ai.run.QuestionImportScenario.normStemPublic(s(row.get("stem_md")))));
                    }
                    List<Long> createdIds = new ArrayList<>();
                    List<Map<String, Object>> failed = new ArrayList<>();
                    int skippedExisting = 0;
                    Object rawItems = args.get("items");
                    List<?> list = rawItems instanceof List<?> l ? l : List.of();
                    int idx = 0;
                    for (Object o : list) {
                        idx++;
                        if (!(o instanceof Map<?, ?> m0)) continue;
                        Map<String, Object> m = new LinkedHashMap<>();
                        m0.forEach((k, v) -> m.put(String.valueOf(k), v));
                        String stem = s(m.get("stemMd"));
                        String hash = com.kaoyan.studio.modules.kb.v2.EmbeddingService.sha256(
                                com.kaoyan.studio.modules.ai.run.QuestionImportScenario.normStemPublic(stem));
                        if (ownedHashes.contains(hash)) {
                            // 题干幂等护栏：同一用户已存在的规范化题干直接跳过，重试/重放绝不重复写
                            skippedExisting++;
                            continue;
                        }
                        Question q = new Question();
                        q.setQid(s(m.get("qid")) == null ? "" : s(m.get("qid")));
                        q.setStemMd(stem);
                        q.setQType(s(m.get("qType")) == null || s(m.get("qType")).isBlank() ? "choice" : s(m.get("qType")));
                        q.setChapterName(s(m.get("chapterName")));
                        if (s(m.get("subjectCode")) != null && !s(m.get("subjectCode")).isBlank()) {
                            q.setSubjectCode(s(m.get("subjectCode")));
                        }
                        q.setAnswerMd(s(m.get("answerMd")) == null ? "" : s(m.get("answerMd")));
                        q.setAnalysisMd(s(m.get("analysisMd")) == null ? "" : s(m.get("analysisMd")));
                        if (num(m, "maxScore") != null) q.setMaxScore(new BigDecimal(String.valueOf(num(m, "maxScore"))));
                        try {
                            Question saved = questionService.saveQuestion(q, null, longList(m.get("bankIds")));
                            ownedHashes.add(hash);
                            if (saved != null && saved.getId() != null) createdIds.add(saved.getId());
                        } catch (Exception e) {
                            Map<String, Object> f = new LinkedHashMap<>();
                            f.put("index", idx);
                            f.put("stemBrief", stem.length() > 40 ? stem.substring(0, 40) : stem);
                            f.put("error", e.getMessage() == null ? "入库失败" : e.getMessage());
                            failed.add(f);
                        }
                    }
                    if (createdIds.isEmpty() && skippedExisting == 0 && !failed.isEmpty()) {
                        throw new BizException(400, "候选题目全部入库失败（首题原因：" + failed.get(0).get("error") + "）");
                    }
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("createdIds", createdIds);
                    out.put("createdCount", createdIds.size());
                    out.put("skippedExistingCount", skippedExisting);
                    out.put("failedCount", failed.size());
                    out.put("failed", failed);
                    out.put("partial", !failed.isEmpty() && (!createdIds.isEmpty() || skippedExisting > 0));
                    return out;
                },
                args -> {
                    int cnt = args.get("items") instanceof List<?> l ? l.size() : 0;
                    return Map.of("summary", "将导入 " + cnt + " 道通过校验的候选题目到你的私有题库（重复题干会自动跳过）", "count", cnt);
                }));

        // 切片 11：Copilot「发起后台任务」复用后台任务中心与 TutorService 既有入队逻辑，
        // 1 题为单题 AI 精讲、多题为批量 AI 精讲；经 L2 确认后入队，进度/取消/结果全部走后台任务中心。
        reg(new Capability("tutor.start", "发起 AI 精讲后台任务（需确认）",
                "为 1 道或多道本人可读题目发起 AI 精讲后台任务（1 题为单题精讲，多题为批量精讲，最多 100 题；后台执行、消耗模型额度、可在后台任务中心取消）",
                List.of(PermissionCatalog.AI_USE, PermissionCatalog.STUDY_SELF), 2,
                params("questionIds", "array!", "feedback", "string", "force", "bool"),
                args -> {
                    if (tutorService == null) throw new BizException(500, "AI 精讲服务未就绪");
                    List<Long> ids = longList(args.get("questionIds"));
                    if (ids.isEmpty()) throw new BizException(400, "请至少关联一道本人题目");
                    if (ids.size() > 100) throw new BizException(400, "单次最多为 100 道题发起 AI 精讲后台任务");
                    String feedback = str(args, "feedback");
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("feedback", feedback == null ? "" : feedback);
                    if (ids.size() == 1) {
                        return tutorService.startRun(ids.get(0), body);
                    }
                    body.put("questionIds", ids);
                    body.put("force", Boolean.parseBoolean(String.valueOf(args.get("force"))));
                    return tutorService.startBatch(body);
                },
                args -> {
                    int cnt = args.get("questionIds") instanceof List<?> l ? l.size() : 0;
                    String summary = cnt <= 1
                            ? "将为 1 道题发起 AI 精讲后台任务（后台执行、消耗模型额度，可在后台任务中心取消）"
                            : "将为 " + cnt + " 道题发起批量 AI 精讲后台任务（后台执行、消耗模型额度，可在后台任务中心取消）";
                    return Map.of("summary", summary, "count", cnt);
                }));

        // 切片 14：能力描述 V2（方案 §8.1）
        upgradeV2();
    }

    /**
     * 写入类能力的 V2 显式声明：完整 JSON Schema（类型 / 必填 / 枚举 / 长度 / 范围 / 数组上限 /
     * additionalProperties=false）、结果 Schema、后置校验与补偿器、审计策略、超时预算与幂等作用域。
     * 其余能力沿用按参数契约推导的默认 V2 元数据，因此全部能力都受 V2 合同约束。
     */
    private void upgradeV2() {
        // ---- 笔记：AI 生成草稿保存 / 新建 / 修改 ----
        upgrade("note.create", CapabilityMeta.v2(CapabilityMeta.SideEffect.WRITE, "ARGS", 60_000, "FULL",
                noteSchema(false, true), noteResultSchema(),
                CapabilityRegistry::notePostcondition,
                (args, result) -> deleteNoteCompensation(result)));
        upgrade("note.create.confirmed", CapabilityMeta.v2(CapabilityMeta.SideEffect.WRITE, "ARGS", 60_000, "FULL",
                noteSchema(false, true), noteResultSchema(),
                CapabilityRegistry::notePostcondition,
                (args, result) -> deleteNoteCompensation(result)));
        upgrade("note.update", CapabilityMeta.v2(CapabilityMeta.SideEffect.WRITE, "ARGS", 60_000, "FULL",
                noteSchema(true, false), noteResultSchema(),
                CapabilityRegistry::notePostcondition, null));

        // ---- 知识文档 ----
        Map<String, Object> kbProps = new LinkedHashMap<>();
        kbProps.put("id", Map.of("type", "number", "minimum", 1));
        kbProps.put("title", Map.of("type", "string", "minLength", 1, "maxLength", 200));
        kbProps.put("contentMd", Map.of("type", "string", "minLength", 1, "maxLength", 20_000));
        upgrade("kb.doc.create", CapabilityMeta.v2(CapabilityMeta.SideEffect.WRITE, "ARGS", 120_000, "FULL",
                objectSchema(kbProps, List.of("title", "contentMd"), false), idResultSchema("id"),
                CapabilityRegistry::idPostcondition,
                (args, result) -> compensateKbDoc(result)));
        upgrade("kb.doc.update", CapabilityMeta.v2(CapabilityMeta.SideEffect.WRITE, "ARGS", 120_000, "FULL",
                objectSchema(kbProps, List.of("id"), false), idResultSchema("id"),
                CapabilityRegistry::idPostcondition, null));

        // ---- AI 记忆：记住 / 忘掉 ----
        Map<String, Object> memProps = new LinkedHashMap<>();
        // 内容长度沿用 MemoryService 的既有语义（超 400 截断，不报错），只保留全局 2000 护栏
        memProps.put("content", Map.of("type", "string", "minLength", 1));
        memProps.put("memoryType", Map.of("type", "string",
                "enum", List.of("PREF", "PROFILE", "LEARNING_STATE", "EPISODE_SUMMARY")));
        memProps.put("kind", Map.of("type", "string"));
        memProps.put("confidence", Map.of("type", "number", "minimum", 0, "maximum", 100));
        memProps.put("purposeMask", Map.of("type", "string", "maxLength", 64));
        memProps.put("supersedes", Map.of("type", "number", "minimum", 1));
        upgrade("memory.remember", CapabilityMeta.v2(CapabilityMeta.SideEffect.WRITE, "ARGS", 30_000, "FULL",
                objectSchema(memProps, List.of("content"), false), idResultSchema("id"),
                CapabilityRegistry::idPostcondition,
                (args, result) -> compensateMemory(result)));
        upgrade("memory.forget", CapabilityMeta.v2(CapabilityMeta.SideEffect.WRITE, "ARGS", 30_000, "FULL",
                objectSchema(Map.of("id", Map.of("type", "number", "minimum", 1)), List.of("id"), false),
                objectSchema(Map.of("forgotten", Map.of("type", "boolean")), List.of(), true),
                null, null));

        // ---- 后台任务与内容生产 ----
        Map<String, Object> tutorProps = new LinkedHashMap<>();
        tutorProps.put("questionIds", Map.of("type", "array", "minItems", 1, "maxItems", 100,
                "items", Map.of("type", "integer", "minimum", 1)));
        tutorProps.put("feedback", Map.of("type", "string", "maxLength", 2000));
        tutorProps.put("force", Map.of("type", "boolean"));
        upgrade("tutor.start", CapabilityMeta.v2(CapabilityMeta.SideEffect.EXTERNAL, "SESSION", 120_000, "FULL",
                objectSchema(tutorProps, List.of("questionIds"), false), null, null, null));

        Map<String, Object> publishProps = new LinkedHashMap<>();
        publishProps.put("title", Map.of("type", "string", "minLength", 1, "maxLength", 100));
        publishProps.put("questionIds", Map.of("type", "array", "minItems", 1, "maxItems", 200,
                "items", Map.of("type", "integer", "minimum", 1)));
        publishProps.put("description", Map.of("type", "string", "maxLength", 2000));
        publishProps.put("labels", Map.of("type", "array", "maxItems", 20, "items", Map.of("type", "string", "maxLength", 24)));
        publishProps.put("confirmPublic", Map.of("type", "boolean"));
        upgrade("share.publish", CapabilityMeta.v2(CapabilityMeta.SideEffect.EXTERNAL, "ARGS", 120_000, "FULL",
                objectSchema(publishProps, List.of("title", "questionIds", "confirmPublic"), false), null, null, null));

        Map<String, Object> importProps = new LinkedHashMap<>();
        importProps.put("runId", Map.of("type", "number", "minimum", 1));
        importProps.put("items", Map.of("type", "array", "minItems", 1, "maxItems", 200, "items", Map.of("type", "object")));
        importProps.put("includeDuplicates", Map.of("type", "boolean"));
        upgrade("question.import.confirmed", CapabilityMeta.v2(CapabilityMeta.SideEffect.WRITE, "ARGS", 120_000, "FULL",
                objectSchema(importProps, List.of("items"), false), null, null, null));
    }

    private void upgrade(String key, CapabilityMeta meta) {
        Capability c = all.get(key);
        if (c == null) return;
        all.put(key, c.withMeta(meta));
    }

    /** 笔记类参数 Schema：create 要求正文与至少一道关联题，update 要求 id。 */
    private static Map<String, Object> noteSchema(boolean requireId, boolean requireAssociations) {
        Map<String, Object> props = new LinkedHashMap<>();
        if (requireId) props.put("id", Map.of("type", "number", "minimum", 1));
        props.put("title", Map.of("type", "string", "maxLength", 200));
        // AI 草稿保护：正文上限 1900 字（与 Copilot 保存笔记护栏一致）
        props.put("contentMd", Map.of("type", "string", "maxLength", 1900));
        props.put("questionIds", Map.of("type", "array", "minItems", 1, "maxItems", 100,
                "items", Map.of("type", "integer", "minimum", 1)));
        List<String> required = new ArrayList<>();
        if (requireId) required.add("id");
        else {
            required.add("contentMd");
            if (requireAssociations) required.add("questionIds");
        }
        return objectSchema(props, required, false);
    }

    private static Map<String, Object> noteResultSchema() {
        return idResultSchema("id");
    }

    /** 结果 Schema 只约束「必须给出定位字段」，业务实体自带的其他字段一律放行（不做结果裁剪）。 */
    private static Map<String, Object> idResultSchema(String idField) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put(idField, Map.of("type", "number", "minimum", 1));
        return objectSchema(props, List.of(idField), true);
    }

    private static Map<String, Object> objectSchema(Map<String, Object> props, List<String> required,
                                                    boolean additionalProperties) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("additionalProperties", additionalProperties);
        s.put("properties", props);
        if (required != null && !required.isEmpty()) s.put("required", required);
        return s;
    }

    /** 通用后置校验：写操作必须返回新记录的 id，缺 id 说明没真正落库。 */
    private static String idPostcondition(Map<String, Object> result) {
        Object id = result.get("id");
        if (id instanceof Number) return null;
        if (id != null && !String.valueOf(id).isBlank() && !"null".equals(String.valueOf(id))) return null;
        return "执行返回缺少 id，真实状态未确认（未确认落库）";
    }

    private static String notePostcondition(Map<String, Object> result) {
        Object id = result.get("id");
        return id == null ? "笔记未落库：执行结果缺少 id" : null;
    }

    /** 补偿：删除刚写入的笔记（走撤回中心，可恢复）。 */
    private Map<String, Object> deleteNoteCompensation(Map<String, Object> result) {
        Object id = result.get("id");
        if (!(id instanceof Number n)) return Map.of("ok", false, "error", "没有可回滚的笔记 id");
        Object receipt = noteService.delete(n.longValue());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("action", "NOTE_DELETE");
        out.put("receipt", receipt);
        return out;
    }

    /** 补偿：删除刚写入的知识文档与其分块。 */
    private Map<String, Object> compensateKbDoc(Map<String, Object> result) {
        Object id = result.get("id");
        if (!(id instanceof Number n)) return Map.of("ok", false, "error", "没有可回滚的文档 id");
        kbService.delete(n.longValue());
        return Map.of("ok", true, "action", "KB_DOC_DELETE", "id", n.longValue());
    }

    /** 补偿：让刚写入的记忆立即失效（保留谱系）。 */
    private Map<String, Object> compensateMemory(Map<String, Object> result) {
        Object id = result.get("id");
        if (!(id instanceof Number n)) return Map.of("ok", false, "error", "没有可失效的记忆 id");
        memoryService.forget(n.longValue());
        return Map.of("ok", true, "action", "MEMORY_INVALIDATE", "id", n.longValue());
    }

    private void reg(Capability c) {
        all.put(c.key(), c);
    }

    public Capability find(String key) {
        return key == null ? null : all.get(key.trim());
    }

    /** 只返回当前账号有权调用的能力（无权能力连定义都不下发）。 */
    public List<Capability> listFor(Collection<String> authorities) {
        boolean admin = authorities != null && authorities.contains(PermissionCatalog.SYSTEM_ADMIN);
        List<Capability> out = new ArrayList<>();
        for (Capability c : all.values()) {
            if (c.perms().isEmpty() || admin || c.perms().stream().anyMatch(authorities::contains)) out.add(c);
        }
        return out;
    }

    public List<Capability> all() {
        return List.copyOf(all.values());
    }

    // ==================== 参数工具 ====================

    private static Map<String, String> params(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static String s(Object o) { return o == null ? "" : String.valueOf(o); }

    public static String str(Map<String, Object> args, String key) {
        Object v = args.get(key);
        return v == null ? null : String.valueOf(v);
    }

    public static Long num(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static Long requireLong(Map<String, Object> args, String key) {
        Long v = num(args, key);
        if (v == null) throw new BizException(400, "缺少必填参数：" + key);
        return v;
    }

    public static String requireStr(Map<String, Object> args, String key) {
        String v = str(args, key);
        if (v == null || v.isBlank()) throw new BizException(400, "缺少必填参数：" + key);
        return v;
    }

    public static List<Long> longList(Object raw) {
        List<Long> out = new ArrayList<>();
        if (raw == null) return out;
        if (raw instanceof Collection<?> c) {
            for (Object o : c) {
                Long v = o instanceof Number n ? n.longValue() : parseLong(o);
                if (v != null) out.add(v);
            }
            return out;
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return out;
        for (String part : s.split("[,\\s]+")) {
            Long v = parseLong(part);
            if (v != null) out.add(v);
        }
        return out;
    }

    private static Long parseLong(Object o) {
        try {
            return Long.valueOf(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
