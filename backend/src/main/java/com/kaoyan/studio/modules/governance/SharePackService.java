package com.kaoyan.studio.modules.governance;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.study.ChoiceAnswer;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.bank.TagService;
import com.kaoyan.studio.modules.bank.SubjectCodes;
import com.kaoyan.studio.modules.bank.entity.Bank;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.PreparedStatement;import java.sql.Statement;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 统一共享包：市场里只有共享包。一次发布 = 一个不可变包（标题、简介、包级标签、任意 1..N 道题）。
 * 引入 = 复制：默认开启防重（本包历史已引入项跨目标题库复用 + 题干/选项内容指纹相同的本地题复用），
 * 复用时只把已有本地题加入目标题库，不重复建题；本人本地私有题额外「只补不改」：补空出处字段、标签按并集补挂，
 * 答案/解析/满分有差异时仅在显式勾选后更新；引入复用仅限「目标题库内」的本人私有题（一题一库），其它题库的同内容题不复用也不移动，改为复制为本地副本。
 * 撤回只停止新引入与公开访问，不影响已复制题目。
 * 包的基本信息（标题、简介、包级标签）是展示元数据，作者可随时修改；题目快照本身不可变。
 * 撤回后允许原样重新上架（同一份不可变快照恢复公开）；想改题目内容只能以旧包为底新建新包（新 packUid）。
 * 已撤回包可归档（不再显示）：只从「我的发布」隐藏，不删包行与资产。
 */
@Service
public class SharePackService {
    private static final int MAX_ITEMS_PER_PACK = 2000;
    private static final Pattern HEX_COLOR = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final Pattern UPLOAD_URL = Pattern.compile("/uploads/[A-Za-z0-9_./-]+");
    private static final Pattern IMAGE_URL = Pattern.compile("!\\[[^\\]]*\\]\\s*\\(([^)\\s]+)\\)");

    private final JdbcTemplate jdbc;
    private final QuestionMapper questionMapper;
    private final QuestionService questionService;
    private final BankService bankService;
    private final SubjectDictService subjectDictService;
    private final TagService tagService;
    private final OwnershipGuard guard;
    private final AuditService auditService;
    private final AttributeGovernanceService governance;
    private final ObjectMapper objectMapper;
    private final String uploadDir;

    public SharePackService(JdbcTemplate jdbc, QuestionMapper questionMapper, QuestionService questionService,
                            BankService bankService, SubjectDictService subjectDictService, TagService tagService,
                            OwnershipGuard guard, AuditService auditService,
                            AttributeGovernanceService governance, ObjectMapper objectMapper,
                            @Value("${kaoyan.upload-dir}") String uploadDir) {
        this.jdbc = jdbc;
        this.questionMapper = questionMapper;
        this.questionService = questionService;
        this.bankService = bankService;
        this.subjectDictService = subjectDictService;
        this.tagService = tagService;
        this.guard = guard;
        this.auditService = auditService;
        this.governance = governance;
        this.objectMapper = objectMapper;
        this.uploadDir = uploadDir;
    }

    // ---------------- 查询：市场 / 我的发布 / 详情 ----------------

    public Map<String, Object> market(String keyword, String subjectName, int page, int size) {
        return market(keyword, subjectName, null, false, "latest", page, size);
    }

    public Map<String, Object> market(String keyword, String subjectName, String label, boolean hideImported, String sortBy, int page, int size) {
        int p = Math.max(1, page);
        int s = size <= 0 ? 24 : Math.min(size, 100);
        String uid = CurrentUser.uidOrNull();
        StringBuilder where = new StringBuilder(" WHERE p.status='PUBLISHED' ");
        List<Object> args = new ArrayList<>();
        if (keyword != null && !keyword.isBlank()) {
            String like = "%" + keyword.trim() + "%";
            // 包名 / 简介 / 包标签 / 包内题干内容 全文式模糊匹配，包名不叫关键词也能搜到包里的题
            where.append(" AND (p.title LIKE ? OR p.description LIKE ?")
                    // 包标签是 JSON 数组，用 JSON_SEARCH 匹配名字；不要用相关子查询 JSON_TABLE(p.labels_json,...)：MySQL 8 对依赖外层列的内联表直接返回空（筛选恒为 0 条）
                    .append(" OR JSON_SEARCH(JSON_EXTRACT(p.labels_json, '$[*].name'), 'one', ?) IS NOT NULL")
                    .append(" OR EXISTS (SELECT 1 FROM studio_share_pack_item si WHERE si.pack_id=p.id AND JSON_UNQUOTE(JSON_EXTRACT(si.body_json, '$.stemMd')) LIKE ?))");
            args.add(like); args.add(like); args.add(like); args.add(like);
        }
        if (subjectName != null && !subjectName.isBlank()) {
            where.append(" AND EXISTS (SELECT 1 FROM studio_share_pack_item si WHERE si.pack_id=p.id AND si.subject_name = ?)");
            args.add(subjectName.trim());
        }
        if (label != null && !label.isBlank()) {
            where.append(" AND JSON_CONTAINS(JSON_EXTRACT(p.labels_json, '$[*].name'), JSON_QUOTE(?))");
            args.add(label.trim());
        }
        if (hideImported) {
            if (uid == null) where.append(" AND 1=0");
            else {
                where.append(" AND NOT EXISTS (SELECT 1 FROM studio_share_pack_import i " +
                        "JOIN studio_share_pack_import_item ii ON ii.import_id=i.id " +
                        "WHERE i.pack_id=p.id AND i.uid=? AND " + LIVE_IMPORT_ITEM_SQL + ")");
                args.add(uid);
            }
        }
        // 「最新发布」按最近一次上架时间：撤回后原样重新上架的包回到最新，首发时间 published_at 仍保留
        String lastListed = "COALESCE(p.republished_at, p.published_at)";
        String orderBy = switch (sortBy == null ? "latest" : sortBy) {
            case "count" -> "p.item_count DESC, " + lastListed + " DESC, p.id DESC";
            case "title" -> "p.title ASC, " + lastListed + " DESC, p.id DESC";
            default -> lastListed + " DESC, p.id DESC";
        };
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM studio_share_pack p" + where, Integer.class, args.toArray());
        List<Object> listArgs = new ArrayList<>(args);
        listArgs.add(s); listArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.* FROM studio_share_pack p" + where + " ORDER BY " + orderBy + " LIMIT ? OFFSET ?", listArgs.toArray());
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> r : rows) list.add(summaryView(r, true, uid));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total == null ? 0 : total);
        out.put("page", p);
        out.put("size", s);
        out.put("list", list);
        return out;
    }

    /** 筛选项字典：当前公开包涉及的科目名（按包数降序）与热门包标签（最多 16 个），单独按需拉取避免翻页重复聚合。 */
    public Map<String, Object> marketFacets() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subjects", jdbc.queryForList(
                "SELECT si.subject_name AS name, COUNT(DISTINCT si.pack_id) AS packCount " +
                        "FROM studio_share_pack_item si JOIN studio_share_pack p ON p.id=si.pack_id " +
                        "WHERE p.status='PUBLISHED' AND si.subject_name IS NOT NULL AND si.subject_name<>'' " +
                        "GROUP BY si.subject_name ORDER BY packCount DESC, si.subject_name"));
        out.put("labels", jdbc.queryForList(
                "SELECT jt.lname AS name, MAX(jt.lcolor) AS color, COUNT(*) AS packCount " +
                        "FROM studio_share_pack p, JSON_TABLE(p.labels_json, '$[*]' COLUMNS (lname VARCHAR(30) PATH '$.name', lcolor VARCHAR(10) PATH '$.color')) jt " +
                        "WHERE p.status='PUBLISHED' AND jt.lname IS NOT NULL AND jt.lname<>'' " +
                        "GROUP BY jt.lname ORDER BY packCount DESC, jt.lname LIMIT 16"));
        return out;
    }

    public List<Map<String, Object>> mine() {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_share_pack WHERE author_uid=? AND archived_at IS NULL ORDER BY id DESC", uid);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(summaryView(r, false, uid));
        return out;
    }

    public Map<String, Object> detail(String packUid) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_share_pack WHERE pack_uid=?", packUid);
        if (rows.isEmpty()) throw new BizException(404, "共享包不存在：" + packUid);
        Map<String, Object> p = rows.get(0);
        String uid = CurrentUser.uid();
        boolean author = uid.equals(String.valueOf(p.get("author_uid")));
        if (!"PUBLISHED".equals(String.valueOf(p.get("status"))) && !author) {
            throw new BizException(404, "共享包已撤回或不可访问");
        }
        long packId = ((Number) p.get("id")).longValue();
        List<Map<String, Object>> items = jdbc.queryForList(
                "SELECT id, sort_order, subject_name, subject_tag_type, q_type, body_json, tags_json FROM studio_share_pack_item WHERE pack_id=? ORDER BY sort_order, id", packId);
        List<Map<String, Object>> itemViews = new ArrayList<>();
        for (Map<String, Object> it : items) {
            Map<String, Object> body = readMap(it.get("body_json"));
            Map<String, Object> subject = new LinkedHashMap<>();
            subject.put("name", it.get("subject_name"));
            subject.put("tagType", it.get("subject_tag_type"));
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("itemId", it.get("id"));
            v.put("sortOrder", it.get("sort_order"));
            v.put("subject", subject);
            v.put("qType", it.get("q_type"));
            v.put("tags", readTagList(it.get("tags_json")));
            v.put("stemBrief", brief(String.valueOf(body.getOrDefault("stemMd", "")), 140));
            v.put("body", body);
            itemViews.add(v);
        }
        Map<String, Object> out = summaryView(p, false, uid);
        Map<String, Object> authorInfo = authorOf(String.valueOf(p.get("author_uid")));
        out.put("authorName", authorInfo.get("name"));
        out.put("authorAvatar", authorInfo.get("avatar"));
        out.put("isAuthor", author);
        out.put("items", itemViews);
        List<Map<String, Object>> myImports = jdbc.queryForList(
                "SELECT i.local_bank_id AS bankId, COALESCE(b.name, '原题库已删除') AS bankName, COUNT(ii.id) AS copiedCount " +
                        "FROM studio_share_pack_import i " +
                        "JOIN studio_share_pack_import_item ii ON ii.import_id=i.id " +
                        "LEFT JOIN studio_bank b ON b.id=i.local_bank_id " +
                        "WHERE i.uid=? AND i.pack_id=? AND " + LIVE_IMPORT_ITEM_SQL + " " +
                        "GROUP BY i.id, i.local_bank_id, b.name ORDER BY MAX(i.id) DESC", uid, packId);
        out.put("myImports", myImports);
        return out;
    }

    // 引入项仍有效：引入指向的题仍是引入者本人的 USER 私有题，且仍挂在本人任一现存题库中（题目已全部私有化，无 SYSTEM 公共题）。
    private static final String LIVE_IMPORT_ITEM_SQL =
            "EXISTS (SELECT 1 FROM studio_question q JOIN studio_bank_item bi ON bi.question_id=q.id JOIN studio_bank b ON b.id=bi.bank_id " +
                    "WHERE q.id=ii.question_id AND q.scope_type='USER' AND q.uid=i.uid AND b.uid=i.uid)";

    /** 是否存在仍指向“引入者本人现存题库中题目”的有效引入；隐藏已引入、已引入标记、我的引入、复用对应同一口径。 */
    private boolean hasLiveImport(String uid, long packId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_share_pack_import i " +
                        "JOIN studio_share_pack_import_item ii ON ii.import_id=i.id " +
                        "WHERE i.uid=? AND i.pack_id=? AND " + LIVE_IMPORT_ITEM_SQL,
                Integer.class, uid, packId);
        return n != null && n > 0;
    }
    // 出处字段定义：body 字段名 / 本地列名 / 最大长度（与 studio_question 列宽一致，补空时截断保护）
    private static final String[][] SOURCE_COL_DEFS = {
            {"bookName", "book_name", "120"},
            {"chapterName", "chapter_name", "120"},
            {"section", "section", "60"},
            {"part", "part", "40"},
            {"subNo", "sub_no", "40"},
            {"sourceNote", "source_note", "200"}
    };

    /** 发布选题辅助：默认列我的本地题目；指定 bankId 时列该可读题库内题目。 */
    public List<Map<String, Object>> selectableQuestions(Long bankId, String keyword, String subjectCode) {
        String uid = CurrentUser.uid();
        List<Long> ids;
        if (bankId != null) {
            guard.assertBankReadable(bankId);
            ids = bankService.resolveMemberIds(bankId, uid);
        } else {
            ids = jdbc.queryForList("SELECT id FROM studio_question WHERE scope_type='USER' AND uid=? ORDER BY id DESC LIMIT 1000", Long.class, uid);
        }
        if (subjectCode != null && !subjectCode.isBlank()) {
            String sc = SubjectCodes.normalizeForWrite(subjectCode);
            ids = ids.stream().filter(id -> sc != null).toList();
            if (!ids.isEmpty()) {
                final String scFinal = sc;
                List<Map<String, Object>> all = questionService.listByIdsInOrder(ids.stream().limit(1000).toList(), true);
                return filterSelectable(all, keyword, scFinal, uid);
            }
        }
        List<Map<String, Object>> all = questionService.listByIdsInOrder(ids.stream().limit(1000).toList(), true);
        return filterSelectable(all, keyword, subjectCode, uid);
    }

    private List<Map<String, Object>> filterSelectable(List<Map<String, Object>> all, String keyword, String subjectCode, String uid) {
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        String sc = subjectCode == null || subjectCode.isBlank() ? null : SubjectCodes.normalizeForWrite(subjectCode);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> q : all) {
            if (sc != null && !sc.equals(String.valueOf(q.get("subjectCode")))) continue;
            String stem = String.valueOf(q.getOrDefault("stemMd", ""));
            String hay = (stem + " " + q.getOrDefault("qid", "") + " " + q.getOrDefault("bookName", "") + " " + q.getOrDefault("chapterName", "")).toLowerCase(Locale.ROOT);
            if (!kw.isEmpty() && !hay.contains(kw)) continue;
            out.add(toSelectableRow(q, uid));
            if (out.size() >= 300) break;
        }
        return out;
    }

    /** 发布选题行（selectableQuestions 与 forkDraft 共用同一套字段口径）。 */
    private Map<String, Object> toSelectableRow(Map<String, Object> q, String uid) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", q.get("id"));
        m.put("qid", q.get("qid"));
        m.put("stemBrief", brief(String.valueOf(q.getOrDefault("stemMd", "")), 120));
        m.put("qType", q.get("qType"));
        m.put("subjectCode", q.get("subjectCode"));
        m.put("subjectName", subjectDictService.labelOf(uid, q.get("subjectCode") == null ? null : String.valueOf(q.get("subjectCode"))));
        m.put("bookName", q.get("bookName"));
        m.put("chapterName", q.get("chapterName"));
        m.put("scopeType", q.get("scopeType"));
        m.put("tags", q.getOrDefault("tags", List.of()));
        return m;
    }

    private Map<String, Object> summaryView(Map<String, Object> p, boolean withPreview, String viewerUid) {
        long packId = ((Number) p.get("id")).longValue();
        String authorUid = String.valueOf(p.get("author_uid"));
        Map<String, Object> author = authorOf(authorUid);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("packUid", p.get("pack_uid"));
        m.put("title", p.get("title"));
        m.put("description", p.get("description") == null ? "" : p.get("description"));
        m.put("labels", readList(p.get("labels_json")));
        m.put("status", p.get("status"));
        m.put("itemCount", p.get("item_count"));
        m.put("publishedAt", p.get("published_at"));
        m.put("republishedAt", p.get("republished_at"));
        m.put("withdrawnAt", p.get("withdrawn_at"));
        m.put("authorUid", authorUid);
        m.put("authorName", author.get("name"));
        m.put("authorAvatar", author.get("avatar"));
        List<String> subjectNames = jdbc.queryForList("SELECT DISTINCT subject_name FROM studio_share_pack_item WHERE pack_id=? ORDER BY subject_name", String.class, packId);
        m.put("subjectNames", subjectNames);
        if (viewerUid != null) {
            m.put("imported", hasLiveImport(viewerUid, packId));
        } else {
            m.put("imported", false);
        }
        if (withPreview) {
            List<String> rawStems = jdbc.queryForList("SELECT JSON_UNQUOTE(JSON_EXTRACT(body_json, '$.stemMd')) FROM studio_share_pack_item WHERE pack_id=? ORDER BY sort_order, id LIMIT 3", String.class, packId);
            List<String> previews = rawStems.stream().map(s -> brief(s == null ? "" : s, 90)).toList();
            m.put("previewStems", previews);
        }
        m.put("fieldSummary", buildFieldSummary(packId));
        return m;
    }

    private Map<String, Object> authorOf(String authorUid) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT display_name, username, avatar_url FROM studio_sys_user WHERE id=?", authorUid);
        Map<String, Object> m = new LinkedHashMap<>();
        if (rows.isEmpty()) {
            // 作者账号已注销：包已撤回归档，署名退回中性文案而不是裸露墓碑 uid
            m.put("name", com.kaoyan.studio.modules.account.AccountCancelService.TOMBSTONE_AUTHOR_UID.equals(authorUid)
                    ? "已注销用户" : authorUid);
            m.put("avatar", null);
        } else {
            Map<String, Object> r = rows.get(0);
            String dn = r.get("display_name") == null ? "" : String.valueOf(r.get("display_name")).trim();
            m.put("name", dn.isEmpty() ? r.get("username") : dn);
            m.put("avatar", r.get("avatar_url"));
        }
        return m;
    }

    // ---------------- 发布：一次即一个不可变包 ----------------

    @Transactional
    public Map<String, Object> publish(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        if (!Boolean.TRUE.equals(toBool(body.get("confirmPublic")))) {
            throw new BizException(400, "发布共享包须确认公开：包内题目与科目名称快照将进入公共市场");
        }
        String title = text(body.get("title"), true, 120, "包名");
        String description = text(body.get("description"), false, 2000, "简介");
        List<Map<String, Object>> labels = normalizeLabels(body.get("labels"));
        Set<String> optionalApproved = validateOptionalFields(body.get("optionalFields"));
        List<Long> questionIds = parseLongList(body.get("questionIds"), true);
        if (questionIds.isEmpty()) throw new BizException(400, "共享包至少要选择一道题目");
        if (questionIds.size() > MAX_ITEMS_PER_PACK) throw new BizException(400, "单个共享包最多 " + MAX_ITEMS_PER_PACK + " 道题");

        List<Question> questions = new ArrayList<>();
        for (Long id : questionIds) {
            guard.assertQuestionReadable(id);
            Question q = questionMapper.selectById(id);
            if (q == null) throw new BizException(404, "题目不存在：" + id);
            questions.add(q);
        }

        String packUid = "pk" + UUID.randomUUID().toString().replace("-", "").substring(0, 22);
        List<Path> writtenFiles = new ArrayList<>();
        try {
            Map<String, Object> preparedPack = new LinkedHashMap<>();
            preparedPack.put("packUid", packUid);
            preparedPack.put("title", title);
            preparedPack.put("description", description);
            List<Map<String, Object>> itemRows = new ArrayList<>();
            for (Question q : questions) {
                String qType = subjectDictService.normalizeAndRequireRegisteredQtype(q.getQType());
                if (q.getStemMd() == null || q.getStemMd().isBlank()) throw new BizException(400, "存在题干为空的题目，不能发布");
                if (q.getMaxScore() == null || q.getMaxScore().signum() <= 0) throw new BizException(400, "存在满分不大于 0 的题目（题号 " + q.getQid() + "）");
                if (ChoiceAnswer.isChoiceType(qType) && ChoiceAnswer.standardLetters(q.getAnswerMd(), q.getAnalysisMd()).isEmpty()) {
                    throw new BizException(400, "选择题缺少可识别的标准选项字母（题号 " + q.getQid() + "）");
                }
                Map<String, Object> raw = new LinkedHashMap<>();
                raw.put("qid", q.getQid());
                raw.put("qType", qType);
                raw.put("correctLetters", ChoiceAnswer.isChoiceType(qType) ? ChoiceAnswer.standardLetters(q.getAnswerMd(), q.getAnalysisMd()) : null);
                raw.put("section", q.getSection());
                raw.put("part", q.getPart());
                raw.put("subNo", q.getSubNo());
                raw.put("chapterName", q.getChapterName());
                raw.put("bookName", q.getBookName());
                raw.put("maxScore", q.getMaxScore());
                raw.put("stemMd", q.getStemMd());
                raw.put("opts", q.getOpts());
                raw.put("answerMd", q.getAnswerMd());
                raw.put("analysisMd", q.getAnalysisMd());
                raw.put("figures", q.getFigures());
                raw.put("modules", q.getModules());
                raw.put("sourceNote", q.getSourceNote());
                raw.put("meta", q.getMeta());
                Map<String, Object> projected = governance.publicBodyProjection(raw, optionalApproved);
                Set<String> itemAssets = new TreeSet<>();
                Object rewritten = rewriteAssets(projected, packUid, writtenFiles, itemAssets);
                String bodyJson = json(rewritten);
                Map<String, Object> projectedBody = (Map<String, Object>) rewritten;
                Map<String, Object> subjectSnap = subjectDictService.subjectSnapshot(uid, q.getSubjectCode());

                Map<String, Object> ir = new LinkedHashMap<>();
                ir.put("subjectName", String.valueOf(subjectSnap.get("name")));
                ir.put("subjectTagType", String.valueOf(subjectSnap.get("tagType")));
                ir.put("qType", qType);
                ir.put("contentHash", contentHashOf(qType, projectedBody.get("stemMd"), projectedBody.get("opts")));
                ir.put("bodyJson", bodyJson);
                ir.put("tagsJson", json(tagService.tagSnapshotOfQuestion(uid, q.getId())));
                ir.put("assetsJson", json(itemAssets));
                itemRows.add(ir);
            }

            String finalDesc = description;
            String finalLabels = json(labels);
            String finalOptional = json(optionalApproved);
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO studio_share_pack(pack_uid, author_uid, title, description, labels_json, status, item_count, approved_optional_json, published_at) VALUES(?,?,?,?,?,'PUBLISHED',?,?,NOW(3))",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, packUid);
                ps.setString(2, uid);
                ps.setString(3, title);
                ps.setString(4, finalDesc);
                ps.setString(5, finalLabels);
                ps.setInt(6, itemRows.size());
                ps.setString(7, finalOptional);
                return ps;
            }, kh);
            long packId = kh.getKey().longValue();
            for (int i = 0; i < itemRows.size(); i++) {
                Map<String, Object> ir = itemRows.get(i);
                jdbc.update("INSERT INTO studio_share_pack_item(pack_id, sort_order, subject_name, subject_tag_type, q_type, content_hash, body_json, tags_json, asset_manifest_json) VALUES(?,?,?,?,?,?,?,?,?)",
                        packId, i, ir.get("subjectName"), ir.get("subjectTagType"), ir.get("qType"), ir.get("contentHash"), ir.get("bodyJson"), ir.get("tagsJson"), ir.get("assetsJson"));
            }
            auditService.record("share-pack.publish", "share_pack", packUid, Map.of("title", title, "itemCount", itemRows.size()));
            return detail(packUid);
        } catch (RuntimeException e) {
            cleanupFiles(writtenFiles);
            throw e;
        }
    }

    // ---------------- 引入：复制为本地题 + 科目匹配/新建 + 同目标幂等 ----------------

    @Transactional
    public Map<String, Object> importPack(String packUid, Map<String, Object> body) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> packs = jdbc.queryForList("SELECT * FROM studio_share_pack WHERE pack_uid=?", packUid);
        if (packs.isEmpty()) throw new BizException(404, "共享包不存在");
        Map<String, Object> pack = packs.get(0);
        if (!"PUBLISHED".equals(String.valueOf(pack.get("status")))) {
            throw new BizException(409, "共享包已撤回，停止新的引入；已复制到本地的题目不受影响");
        }
        long packId = ((Number) pack.get("id")).longValue();
        String packTitle = String.valueOf(pack.get("title"));
        String targetMode = body.get("targetMode") == null ? "NEW_BANK" : String.valueOf(body.get("targetMode")).trim().toUpperCase(Locale.ROOT);

        Long targetBankId;
        String targetBankName;
        if ("EXISTING_BANK".equals(targetMode)) {
            if (!(body.get("bankId") instanceof Number bn)) throw new BizException(400, "选择已有本地题库时须指定 bankId");
            targetBankId = bn.longValue();
            List<Map<String, Object>> banks = jdbc.queryForList("SELECT id, name, scope_type, uid, kind FROM studio_bank WHERE id=?", targetBankId);
            if (banks.isEmpty()) throw new BizException(404, "目标题库不存在");
            Map<String, Object> b = banks.get(0);
            guard.assertBankWritable(targetBankId);
            if (!"USER".equals(String.valueOf(b.get("scope_type"))) || !uid.equals(String.valueOf(b.get("uid")))) {
                throw new BizException(400, "共享包只能引入到「我自己的本地题库」，不能直接写入公共题库或他人题库");
            }
            if ("WRONG".equals(String.valueOf(b.get("kind")))) {
                throw new BizException(400, "错题总库由错题池规则自动维护，请另建普通本地题库接收共享题目");
            }
            targetBankName = String.valueOf(b.get("name"));
        } else if ("NEW_BANK".equals(targetMode)) {
            String bn = resolveNewBankName(body, packTitle);
            Bank nb = new Bank();
            nb.setName(bn);
            nb.setKind("CUSTOM");
            nb.setScopeType("USER");
            nb.setDescr("引入共享包「" + packTitle + "」");
            Bank saved = bankService.saveBank(nb, List.of());
            targetBankId = saved.getId();
            targetBankName = saved.getName();
        } else {
            throw new BizException(400, "targetMode 仅支持 NEW_BANK（新建本地题库）或 EXISTING_BANK（引入已有本地题库）");
        }

        String overrideSubject = null;
        if (body.get("subjectCode") != null && !String.valueOf(body.get("subjectCode")).isBlank()) {
            overrideSubject = subjectDictService.normalizeAndRequireRegistered(String.valueOf(body.get("subjectCode")));
        }

        boolean syncTags = body.get("syncTags") == null || toBool(body.get("syncTags"));
        boolean updateBodyDiff = body.get("updateBodyDiff") != null && toBool(body.get("updateBodyDiff"));
        boolean dedupe = body.get("dedupe") == null || toBool(body.get("dedupe"));
        Set<String> mySubjectNamesBefore = new HashSet<>(jdbc.queryForList("SELECT name FROM studio_user_subject WHERE uid=?", String.class, uid));
        List<Map<String, Object>> allItems = jdbc.queryForList(
                "SELECT id, subject_name, subject_tag_type, q_type, content_hash, body_json, tags_json FROM studio_share_pack_item WHERE pack_id=? ORDER BY sort_order, id", packId);
        List<Map<String, Object>> selected = resolveSelectedItems(allItems, body.get("itemIds"));
        if (selected.isEmpty()) throw new BizException(400, "请至少勾选一道要引入的题目");

        // 同一 uid + pack + localBank 的引入行加 FOR UPDATE 锁，串行化双击/并发重试
        jdbc.update("INSERT IGNORE INTO studio_share_pack_import(uid, pack_id, local_bank_id) VALUES(?,?,?)", uid, packId, targetBankId);
        Long importId = jdbc.queryForObject("SELECT id FROM studio_share_pack_import WHERE uid=? AND pack_id=? AND local_bank_id=? FOR UPDATE",
                Long.class, uid, packId, targetBankId);

        Map<Long, ItemPlan> plans = planImport(uid, packId, selected, dedupe, targetBankId);
        Map<Long, Long> mapRowByItem = new HashMap<>();
        for (Map<String, Object> m : jdbc.queryForList("SELECT id, pack_item_id FROM studio_share_pack_import_item WHERE import_id=?", importId)) {
            mapRowByItem.put(((Number) m.get("pack_item_id")).longValue(), ((Number) m.get("id")).longValue());
        }
        // 复用题的实际归属库：用于一题一库判断（在其它库则保留原归属，不迁入目标库；未归库则归入目标库）
        Map<Long, Set<Long>> homesByQid = new HashMap<>();
        for (ItemPlan p : plans.values()) {
            if (p.existingLocalId == null || homesByQid.containsKey(p.existingLocalId)) continue;
            homesByQid.put(p.existingLocalId, new HashSet<>(jdbc.queryForList(
                    "SELECT bank_id FROM studio_bank_item WHERE question_id=?", Long.class, p.existingLocalId)));
        }

        int createdCount = 0;
        int reusedCount = 0;
        int reusedImportedCount = 0;
        int reusedSimilarCount = 0;
        int reusedElsewhereCount = 0;
        int reusedUnassignedCount = 0;
        int sourceFilledCount = 0;
        int bodyUpdatedCount = 0;
        List<Long> localQuestionIds = new ArrayList<>();
        Set<Long> syncedTagIds = new LinkedHashSet<>();
        Set<Long> createdTagIds = new LinkedHashSet<>();
        Set<String> createdTagCategories = new LinkedHashSet<>();
        for (Map<String, Object> it : selected) {
            long itemId = ((Number) it.get("id")).longValue();
            ItemPlan plan = plans.get(itemId);
            Long mapRowId = mapRowByItem.get(itemId);
            try {
                if (plan != null && plan.existingLocalId != null) {
                    // 本地已有该题（可跨题库）：一题一库，题目保留原归属、不重复建题、不改题干/科目；
                    // 仅当该题尚未归属任何题库时，才归入本次目标题库
                    Long reuseQid = plan.existingLocalId;
                    Set<Long> homes = homesByQid.getOrDefault(reuseQid, Set.of());
                    if (homes.isEmpty()) {
                        bankService.addMembers(targetBankId, List.of(reuseQid));
                        reusedUnassignedCount++;
                    } else if (!homes.contains(targetBankId)) {
                        reusedElsewhereCount++;
                    }
                    if (mapRowId == null) {
                        jdbc.update("INSERT INTO studio_share_pack_import_item(import_id, pack_item_id, question_id) VALUES(?,?,?)",
                                importId, itemId, reuseQid);
                    } else {
                        jdbc.update("UPDATE studio_share_pack_import_item SET question_id=? WHERE id=?", reuseQid, mapRowId);
                    }
                    localQuestionIds.add(reuseQid);
                    reusedCount++;
                    if ("REUSE_IMPORTED".equals(plan.action)) reusedImportedCount++;
                    else reusedSimilarCount++;
                    if (plan.ownedUserQuestion && !plan.sourceFill.isEmpty()
                            && applyReuseSourceFill(uid, reuseQid, plan.sourceFill) > 0) {
                        sourceFilledCount++;
                    }
                    if (syncTags) {
                        applyPackTagsToLocal(uid, reuseQid, it.get("tags_json"), syncedTagIds, createdTagIds, createdTagCategories);
                    }
                    if (updateBodyDiff && plan.ownedUserQuestion && !plan.bodyDiffFields.isEmpty()
                            && applyReuseBodyUpdate(uid, reuseQid, readMap(it.get("body_json"))) > 0) {
                        bodyUpdatedCount++;
                    }
                    continue;
                }
                Long newLocalId = copyItemToLocal(uid, it, overrideSubject, targetBankId);
                if (syncTags) applyPackTagsToLocal(uid, newLocalId, it.get("tags_json"), syncedTagIds, createdTagIds, createdTagCategories);
                if (mapRowId == null) {
                    jdbc.update("INSERT INTO studio_share_pack_import_item(import_id, pack_item_id, question_id) VALUES(?,?,?)",
                            importId, itemId, newLocalId);
                } else {
                    jdbc.update("UPDATE studio_share_pack_import_item SET question_id=? WHERE id=?", newLocalId, mapRowId);
                }
                localQuestionIds.add(newLocalId);
                createdCount++;
            } catch (DuplicateKeyException e) {
                throw new BizException(409, "检测到并发引入同一包到同一题库，本次已整体回滚，请重试");
            }
        }
        auditService.record("share-pack.import", "share_pack", packUid, Map.of("bankId", targetBankId, "created", createdCount,
                "reused", reusedCount, "sourceFilled", sourceFilledCount, "bodyUpdated", bodyUpdatedCount));
        // 引入行只承载「同目标幂等 + 已引入资产授权」；没有任何引入项的空行（历史失败/回滚残留）直接清掉，
        // 否则 local_bank_id 为 NULL 时唯一键失效，会不断堆积无语义的空导入记录。
        jdbc.update("DELETE FROM studio_share_pack_import WHERE uid=? AND pack_id=? AND NOT EXISTS ("
                        + "SELECT 1 FROM studio_share_pack_import_item ii WHERE ii.import_id=studio_share_pack_import.id)",
                uid, packId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("packUid", packUid);
        out.put("localBankId", targetBankId);
        out.put("localBankName", targetBankName);
        out.put("createdCount", createdCount);
        out.put("reusedCount", reusedCount);
        out.put("reusedImportedCount", reusedImportedCount);
        out.put("reusedSimilarCount", reusedSimilarCount);
        out.put("reusedElsewhereCount", reusedElsewhereCount);
        out.put("reusedUnassignedCount", reusedUnassignedCount);
        // 目标题库最终包含的题数（保留在其它题库的复用题不计入）
        out.put("resultingBankCount", createdCount + (reusedCount - reusedElsewhereCount));
        out.put("sourceFilledCount", sourceFilledCount);
        out.put("bodyUpdatedCount", bodyUpdatedCount);
        out.put("updateBodyDiff", updateBodyDiff);
        out.put("dedupe", dedupe);
        out.put("totalRequested", selected.size());
        out.put("localQuestionIds", localQuestionIds);
        out.put("syncTags", syncTags);
        out.put("syncedTagCount", syncedTagIds.size());
        out.put("createdTagCount", createdTagIds.size());
        out.put("createdTagCategoryCount", createdTagCategories.size());
        int newSubjects = 0;
        for (String n : jdbc.queryForList("SELECT name FROM studio_user_subject WHERE uid=?", String.class, uid)) {
            if (!mySubjectNamesBefore.contains(n)) newSubjects++;
        }
        out.put("createdSubjectCount", newSubjects);
        return out;
    }

    // ---------------- 引入去重预览与统一去重计划（预览与实际引入同一算法） ----------------

    private static class ItemPlan {
        final String action; // CREATE / REUSE_IMPORTED（本包此前已引入过）/ REUSE_CONTENT（本地已有同内容题）
        final Long existingLocalId;
        final boolean ownedUserQuestion; // 本人 USER 私有题（题目已全部私有化）：可补空出处与按勾选更新答案解析
        final Map<String, String> sourceFill; // 本地为空、包内非空的出处字段 → 待补值
        final List<String> bodyDiffFields; // answer / analysis / score 中包内非空且与本地不同的项
        final int missingTagCount; // 包内标签中尚未挂到该本地题上的个数（并集补挂增量）

        ItemPlan(String action, Long existingLocalId, boolean ownedUserQuestion,
                 Map<String, String> sourceFill, List<String> bodyDiffFields, int missingTagCount) {
            this.action = action;
            this.existingLocalId = existingLocalId;
            this.ownedUserQuestion = ownedUserQuestion;
            this.sourceFill = sourceFill;
            this.bodyDiffFields = bodyDiffFields;
            this.missingTagCount = missingTagCount;
        }
    }

    /** 新建题库时的最终题库名：留空则按「包名 +（共享引入）」兜底（预览与正式引入同一口径）。 */
    private String resolveNewBankName(Map<String, Object> body, String packTitle) {
        String bn = body.get("bankName") == null ? "" : String.valueOf(body.get("bankName")).trim();
        if (bn.length() > 120) throw new BizException(400, "题库名称不能超过 120 字");
        if (bn.isEmpty()) bn = (packTitle.length() > 100 ? packTitle.substring(0, 100) : packTitle) + "（共享引入）";
        return bn;
    }

    public Map<String, Object> previewImport(String packUid, Map<String, Object> body) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> packs = jdbc.queryForList("SELECT * FROM studio_share_pack WHERE pack_uid=?", packUid);
        if (packs.isEmpty()) throw new BizException(404, "共享包不存在");
        Map<String, Object> pack = packs.get(0);
        if (!"PUBLISHED".equals(String.valueOf(pack.get("status"))) && !uid.equals(String.valueOf(pack.get("author_uid")))) {
            throw new BizException(404, "共享包已撤回或不可访问");
        }
        long packId = ((Number) pack.get("id")).longValue();
        List<Map<String, Object>> allItems = jdbc.queryForList(
                "SELECT id, subject_name, subject_tag_type, q_type, content_hash, body_json, tags_json FROM studio_share_pack_item WHERE pack_id=? ORDER BY sort_order, id", packId);
        boolean explicitEmpty = body.get("itemIds") instanceof List<?> l && l.isEmpty();
        List<Map<String, Object>> selected = explicitEmpty ? List.of() : resolveSelectedItems(allItems, body.get("itemIds"));
        boolean dedupe = body.get("dedupe") == null || toBool(body.get("dedupe"));
        boolean syncTags = body.get("syncTags") == null || toBool(body.get("syncTags"));
        // 预览目标库仅用于统计「已在目标库 / 复用题落在其它库」两类数量
        Long previewTargetBankId = null;
        String previewMode = body.get("targetMode") == null ? "NEW_BANK" : String.valueOf(body.get("targetMode")).trim().toUpperCase(Locale.ROOT);
        if ("EXISTING_BANK".equals(previewMode) && body.get("bankId") instanceof Number bn) {
            List<Long> ownBank = jdbc.queryForList("SELECT id FROM studio_bank WHERE id=? AND scope_type='USER' AND uid=?",
                    Long.class, bn.longValue(), uid);
            if (!ownBank.isEmpty()) previewTargetBankId = ownBank.get(0);
        }
        Map<Long, ItemPlan> plans = planImport(uid, packId, selected, dedupe, previewTargetBankId);

        // 复用题的实际归属库（可能没有），用于判断它是保留在原库、还是尚未归库
        Map<Long, Set<Long>> homesByQid = new HashMap<>();
        for (ItemPlan p : plans.values()) {
            if (p.existingLocalId == null || homesByQid.containsKey(p.existingLocalId)) continue;
            homesByQid.put(p.existingLocalId, new HashSet<>(jdbc.queryForList(
                    "SELECT bank_id FROM studio_bank_item WHERE question_id=?", Long.class, p.existingLocalId)));
        }

        int createCount = 0;
        int reusedImportedCount = 0;
        int reusedSimilarCount = 0;
        int alreadyInTargetCount = 0;
        int reusedElsewhereCount = 0;
        int reusedUnassignedCount = 0;
        int reuseSourceFillCount = 0;
        int bodyDiffCount = 0;
        int updateableBodyDiffCount = 0;
        int reuseTagAddCount = 0;
        List<Map<String, Object>> itemActions = new ArrayList<>();
        for (Map<String, Object> it : selected) {
            long itemId = ((Number) it.get("id")).longValue();
            ItemPlan p = plans.get(itemId);
            String action = p != null ? p.action : "CREATE";
            if ("REUSE_IMPORTED".equals(action)) reusedImportedCount++;
            else if ("REUSE_CONTENT".equals(action)) reusedSimilarCount++;
            else createCount++;
            Set<Long> homes = p == null || p.existingLocalId == null ? Set.of() : homesByQid.getOrDefault(p.existingLocalId, Set.of());
            boolean alreadyInTarget = p != null && p.existingLocalId != null && homes.contains(previewTargetBankId);
            boolean reusedElsewhere = p != null && p.existingLocalId != null && !homes.isEmpty() && !homes.contains(previewTargetBankId);
            boolean reusedUnassigned = p != null && p.existingLocalId != null && homes.isEmpty();
            if (alreadyInTarget) alreadyInTargetCount++;
            if (reusedElsewhere) reusedElsewhereCount++;
            if (reusedUnassigned) reusedUnassignedCount++;

            int sourceFillCount = p == null ? 0 : p.sourceFill.size();
            if (sourceFillCount > 0) reuseSourceFillCount++;
            boolean bodyDiff = p != null && !p.bodyDiffFields.isEmpty();
            if (bodyDiff) bodyDiffCount++;
            boolean canUpdateBody = p != null && p.ownedUserQuestion && bodyDiff;
            if (canUpdateBody) updateableBodyDiffCount++;
            int missingTagCount = p == null ? 0 : p.missingTagCount;
            if (syncTags) reuseTagAddCount += missingTagCount;

            Map<String, Object> a = new LinkedHashMap<>();
            a.put("itemId", itemId);
            a.put("action", action);
            a.put("existingQuestionId", p == null ? null : p.existingLocalId);
            a.put("alreadyInTarget", alreadyInTarget);
            a.put("reusedElsewhere", reusedElsewhere);
            a.put("reusedUnassigned", reusedUnassigned);
            a.put("sourceFillCount", sourceFillCount);
            a.put("bodyDiff", bodyDiff);
            a.put("bodyDiffFields", p == null ? List.of() : p.bodyDiffFields);
            a.put("canUpdateBody", canUpdateBody);
            a.put("missingTagCount", missingTagCount);
            itemActions.add(a);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dedupe", dedupe);
        out.put("syncTags", syncTags);
        out.put("selectedCount", selected.size());
        out.put("createCount", createCount);
        out.put("reuseCount", reusedImportedCount + reusedSimilarCount);
        out.put("reusedImportedCount", reusedImportedCount);
        out.put("reusedSimilarCount", reusedSimilarCount);
        out.put("alreadyInTargetCount", alreadyInTargetCount);
        out.put("reusedElsewhereCount", reusedElsewhereCount);
        out.put("reusedUnassignedCount", reusedUnassignedCount);
        // 引入后目标题库实际包含的题数：新建副本 + 已在目标库 + 尚未归库、将被归入目标库的复用题
        out.put("resultingBankCount", createCount + alreadyInTargetCount + reusedUnassignedCount);
        out.put("reuseSourceFillCount", reuseSourceFillCount);
        out.put("bodyDiffCount", bodyDiffCount);
        out.put("updateableBodyDiffCount", updateableBodyDiffCount);
        out.put("reuseTagAddCount", reuseTagAddCount);
        out.put("itemActions", itemActions);
        return out;
    }

    private List<Map<String, Object>> resolveSelectedItems(List<Map<String, Object>> allItems, Object rawItemIds) {
        Set<Long> wantedIds = new LinkedHashSet<>();
        for (Object o : listOf(rawItemIds)) {
            if (!(o instanceof Number n)) throw new BizException(400, "itemIds 须为包内题目项 id 列表");
            wantedIds.add(n.longValue());
        }
        Set<Long> validIds = new HashSet<>();
        for (Map<String, Object> it : allItems) validIds.add(((Number) it.get("id")).longValue());
        for (Long wid : wantedIds) {
            if (!validIds.contains(wid)) throw new BizException(400, "勾选的题目项不属于该共享包：" + wid);
        }
        List<Map<String, Object>> selected = new ArrayList<>();
        for (Map<String, Object> it : allItems) {
            if (wantedIds.isEmpty() || wantedIds.contains(((Number) it.get("id")).longValue())) selected.add(it);
        }
        return selected;
    }

    private Map<Long, ItemPlan> planImport(String uid, long packId, List<Map<String, Object>> selected, boolean dedupe, Long targetBankId) {
        Map<Long, Long> priorByItem = new LinkedHashMap<>();
        Map<String, List<Long>> localIdsByHash = new HashMap<>();
        Map<Long, Map<String, Object>> localRowById = new HashMap<>();
        // 一题一库：去重/复用的匹配范围严格限定在「目标题库内的本人私有题」。
        // 其它题库里的同内容题不跨库复用也不挪动，改为在目标库新建副本（新建题库等于空库，因而永远新建副本）。
        Set<Long> targetMembers = targetBankId == null ? Set.of()
                : new HashSet<>(jdbc.queryForList("SELECT question_id FROM studio_bank_item WHERE bank_id=?", Long.class, targetBankId));
        if (dedupe) {
            // 一级依据：当前用户此前从同一个包引入过、且该题当前仍有效（且仍在目标库内）
            for (Map<String, Object> r : jdbc.queryForList(
                    "SELECT ii.pack_item_id, ii.question_id FROM studio_share_pack_import i " +
                            "JOIN studio_share_pack_import_item ii ON ii.import_id=i.id " +
                            "WHERE i.uid=? AND i.pack_id=? AND " + LIVE_IMPORT_ITEM_SQL + " ORDER BY ii.id",
                    uid, packId)) {
                priorByItem.put(((Number) r.get("pack_item_id")).longValue(), ((Number) r.get("question_id")).longValue());
            }
            // 二级依据：本人全部 USER 私有题的内容指纹
            // 同时取出本体与出处列，供「只补空、差异提示」计算使用
            for (Map<String, Object> lr : jdbc.queryForList(
                    "SELECT q.id, q.scope_type, q.uid, q.q_type, q.stem_md, CAST(q.opts_json AS CHAR) AS opts_json, " +
                            "q.book_name, q.chapter_name, q.section, q.part, q.sub_no, q.source_note, " +
                            "q.answer_md, q.analysis_md, q.max_score FROM studio_question q WHERE q.scope_type='USER' AND q.uid=? " +
                            "ORDER BY q.id",
                    uid)) {
                String h = contentHashOf(String.valueOf(lr.get("q_type") == null ? "" : lr.get("q_type")), lr.get("stem_md"), parseJsonSafe(lr.get("opts_json")));
                localIdsByHash.computeIfAbsent(h, k -> new ArrayList<>()).add(((Number) lr.get("id")).longValue());
                localRowById.put(((Number) lr.get("id")).longValue(), lr);
            }
        }

        Set<Long> claimed = new HashSet<>();
        Map<Long, ItemPlan> out = new LinkedHashMap<>();
        for (Map<String, Object> it : selected) {
            long itemId = ((Number) it.get("id")).longValue();
            Long found = null;
            String action = "CREATE";
            if (dedupe) {
                Long priorQ = priorByItem.get(itemId);
                if (priorQ != null && targetMembers.contains(priorQ) && !claimed.contains(priorQ)) {
                    found = priorQ;
                    action = "REUSE_IMPORTED";
                }
                if (found == null) {
                    Map<String, Object> bm = readMap(it.get("body_json"));
                    Object qTypeObj = it.get("q_type") != null ? it.get("q_type") : bm.get("qType");
                    // 运行时按当前统一归一规则实时计算，兼容旧包落库的历史 content_hash
                    String h = contentHashOf(String.valueOf(qTypeObj == null ? "" : qTypeObj), bm.get("stemMd"), bm.get("opts"));
                    for (Long cand : localIdsByHash.getOrDefault(h, List.of())) {
                        if (targetMembers.contains(cand) && !claimed.contains(cand)) { found = cand; action = "REUSE_CONTENT"; break; }
                    }
                }
            }
            if (found != null) claimed.add(found);
            out.put(itemId, new ItemPlan(action, found, false, Map.of(), List.of(), 0));
        }

        // 对复用项计算补齐/差异信息（预览与实际引入完全同一口径）
        boolean hasReuse = out.values().stream().anyMatch(p -> p.existingLocalId != null);
        if (hasReuse) {
            Map<String, Long> tagIdByKey = new HashMap<>();
            for (Map<String, Object> t : jdbc.queryForList(
                    "SELECT t.id, t.name AS tname, c.name AS cname FROM studio_tag t JOIN studio_tag_category c ON c.id=t.category_id AND c.uid=t.uid WHERE t.uid=?", uid)) {
                tagIdByKey.put(String.valueOf(t.get("cname")) + "\n" + String.valueOf(t.get("tname")), ((Number) t.get("id")).longValue());
            }
            Map<Long, Set<Long>> linkedByQid = new HashMap<>();
            for (Map<String, Object> l : jdbc.queryForList("SELECT question_id, tag_id FROM studio_question_tag WHERE uid=?", uid)) {
                Long qidL = ((Number) l.get("question_id")).longValue();
                linkedByQid.computeIfAbsent(qidL, k -> new HashSet<>()).add(((Number) l.get("tag_id")).longValue());
            }
            for (Map<String, Object> it : selected) {
                long itemId = ((Number) it.get("id")).longValue();
                ItemPlan base = out.get(itemId);
                if (base == null || base.existingLocalId == null) continue;
                Map<String, Object> lr = localRowById.get(base.existingLocalId);
                boolean owned = lr != null && "USER".equals(String.valueOf(lr.get("scope_type"))) && uid.equals(String.valueOf(lr.get("uid")));
                Map<String, Object> bm = readMap(it.get("body_json"));
                Map<String, String> sourceFill = new LinkedHashMap<>();
                List<String> bodyDiff = new ArrayList<>();
                if (lr != null) {
                    if (owned) {
                        for (String[] def : SOURCE_COL_DEFS) {
                            Object localVal = lr.get(def[1]);
                            boolean localBlank = localVal == null || String.valueOf(localVal).trim().isEmpty();
                            if (localBlank && nonBlankText(bm.get(def[0]))) {
                                String v = String.valueOf(bm.get(def[0])).trim();
                                sourceFill.put(def[0], clipText(v, Integer.parseInt(def[2])));
                            }
                        }
                    }
                    if (nonBlankText(bm.get("answerMd"))
                            && !normHashText(String.valueOf(bm.get("answerMd"))).equals(normHashText(lr.get("answer_md") == null ? "" : String.valueOf(lr.get("answer_md"))))) {
                        bodyDiff.add("answer");
                    }
                    if (nonBlankText(bm.get("analysisMd"))
                            && !normHashText(String.valueOf(bm.get("analysisMd"))).equals(normHashText(lr.get("analysis_md") == null ? "" : String.valueOf(lr.get("analysis_md"))))) {
                        bodyDiff.add("analysis");
                    }
                    if (bm.get("maxScore") != null && !String.valueOf(bm.get("maxScore")).isBlank()
                            && (lr.get("max_score") == null || new BigDecimal(String.valueOf(bm.get("maxScore"))).compareTo(new BigDecimal(String.valueOf(lr.get("max_score")))) != 0)) {
                        bodyDiff.add("score");
                    }
                }
                Set<String> packTagKeys = new LinkedHashSet<>();
                for (Map<String, Object> t : readTagList(it.get("tags_json"))) {
                    String tn = packTagName(t.get("name"));
                    if (tn.isEmpty()) continue;
                    packTagKeys.add(packTagCat(t.get("categoryName")) + "\n" + tn);
                }
                Set<Long> linked = linkedByQid.getOrDefault(base.existingLocalId, Set.of());
                int missingTags = 0;
                for (String key : packTagKeys) {
                    Long tid = tagIdByKey.get(key);
                    if (tid == null || !linked.contains(tid)) missingTags++;
                }
                out.put(itemId, new ItemPlan(base.action, base.existingLocalId, owned, sourceFill, bodyDiff, missingTags));
            }
        }
        return out;
    }

    private static String packTagCat(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).trim();
        if (s.isEmpty()) s = "默认标签";
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    private static String packTagName(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).trim();
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    private static boolean nonBlankText(Object v) {
        if (v == null) return false;
        String s = String.valueOf(v).trim();
        return !s.isEmpty() && !"null".equals(s);
    }

    private static String clipText(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** 复用补空出处：SQL 层再次限定列当前为空才写入，不碰本地已有值；限定本人 USER 私有题。 */
    private int applyReuseSourceFill(String uid, long qid, Map<String, String> sourceFill) {
        if (sourceFill.isEmpty()) return 0;
        List<String> sets = new ArrayList<>();
        List<String> conds = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (String[] def : SOURCE_COL_DEFS) {
            String val = sourceFill.get(def[0]);
            if (val == null) continue;
            String col = def[1];
            sets.add(col + "=CASE WHEN (" + col + " IS NULL OR TRIM(" + col + ")='') THEN ? ELSE " + col + " END");
            conds.add("(" + col + " IS NULL OR TRIM(" + col + ")='')");
            args.add(val);
        }
        if (sets.isEmpty()) return 0;
        sets.add("qrev=COALESCE(qrev,1)+1");
        sets.add("updated_at=NOW(3)");
        args.add(qid);
        args.add(uid);
        return jdbc.update("UPDATE studio_question SET " + String.join(", ", sets)
                + " WHERE id=? AND scope_type='USER' AND uid=? AND (" + String.join(" OR ", conds) + ")", args.toArray());
    }

    /** 显式勾选后更新复用私有题的本体差异：题干、选项、科目与本地已有标签均不动，modules 随包内答案锚点同步。 */
    private int applyReuseBodyUpdate(String uid, long qid, Map<String, Object> bm) {
        List<String> sets = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        if (nonBlankText(bm.get("answerMd"))) { sets.add("answer_md=?"); args.add(String.valueOf(bm.get("answerMd"))); }
        if (nonBlankText(bm.get("analysisMd"))) { sets.add("analysis_md=?"); args.add(String.valueOf(bm.get("analysisMd"))); }
        if (bm.get("maxScore") != null && !String.valueOf(bm.get("maxScore")).isBlank()) {
            sets.add("max_score=?"); args.add(new BigDecimal(String.valueOf(bm.get("maxScore"))));
        }
        if (bm.get("modules") != null) { sets.add("modules_json=?"); args.add(json(bm.get("modules"))); }
        if (sets.isEmpty()) return 0;
        sets.add("qrev=COALESCE(qrev,1)+1");
        sets.add("updated_at=NOW(3)");
        args.add(qid);
        args.add(uid);
        return jdbc.update("UPDATE studio_question SET " + String.join(", ", sets) + " WHERE id=? AND scope_type='USER' AND uid=?", args.toArray());
    }

    private Object parseJsonSafe(Object raw) {
        if (raw == null) return List.of();
        try { return objectMapper.readValue(String.valueOf(raw), Object.class); }
        catch (Exception e) { return String.valueOf(raw); }
    }

    private String contentHashOf(String qType, Object stemMd, Object opts) {
        List<Object> normOptsList = new ArrayList<>();
        if (opts instanceof List<?> l) {
            for (Object o : l) {
                if (o == null) normOptsList.add("");
                else if (o instanceof Map<?, ?> || o instanceof List<?>) {
                    try { normOptsList.add(objectMapper.writeValueAsString(o)); }
                    catch (Exception e) { normOptsList.add(String.valueOf(o)); }
                } else normOptsList.add(String.valueOf(o));
            }
        } else if (opts != null && !String.valueOf(opts).isBlank() && !"[]".equals(String.valueOf(opts).trim())) {
            normOptsList.add(String.valueOf(opts));
        }
        String optsJson;
        try { optsJson = objectMapper.writeValueAsString(normOptsList); }
        catch (Exception e) { optsJson = "[]"; }
        String raw = (qType == null ? "" : qType.trim().toLowerCase(Locale.ROOT)) + "|"
                + normHashText(stemMd == null ? "" : String.valueOf(stemMd)) + "|" + normHashText(optsJson);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("无法计算题目内容指纹", e);
        }
    }

    private static String normHashText(String s) {
        String compact = s.replaceAll("\\s+", "").replace("　", "").toLowerCase(Locale.ROOT);
        // 发布会把图片复制为 /uploads/shared/<packUid>/<16位hash>-原名：统一只保留去掉前缀哈希后的文件名参与指纹，跨目录/跨包同一原图也能一致
        Matcher m = ASSET_URL_PATTERN.matcher(compact);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String u = m.group();
            String fn = u.substring(u.lastIndexOf('/') + 1).replaceFirst("^[0-9a-f]{16}-", "");
            m.appendReplacement(sb, Matcher.quoteReplacement("upload-file:" + fn));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 标签并集挂接：包内标签与本地已有标签取并集（只增不删），syncedTagIds 只统计本次实际新挂到题上的标签。 */
    private void applyPackTagsToLocal(String uid, long localQuestionId, Object tagsJsonRaw,
                                      Set<Long> syncedTagIds, Set<Long> createdTagIds, Set<String> createdTagCategories) {
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> t : readTagList(tagsJsonRaw)) {
            String name = t.get("name") == null ? "" : String.valueOf(t.get("name")).trim();
            if (name.isEmpty()) continue;
            String catName = t.get("categoryName") == null || String.valueOf(t.get("categoryName")).trim().isEmpty()
                    ? "默认标签" : String.valueOf(t.get("categoryName")).trim();
            String key = catName + "\n" + name;
            if (!seen.add(key)) continue;
            String catColor = t.get("categoryColor") == null ? null : String.valueOf(t.get("categoryColor"));
            TagService.MapOrCreateTagResult r = tagService.mapOrCreateMyTag(uid, name, catName, catColor);
            if (r.tagId() != null) {
                if (tagService.attachTagLink(uid, localQuestionId, r.tagId())) syncedTagIds.add(r.tagId());
                if (r.tagCreated()) createdTagIds.add(r.tagId());
                if (r.categoryCreated()) createdTagCategories.add(catName);
            }
        }
    }

    /** 汇总包内题目实际涉及的科目、题型、标签与已携带的来源字段值，供市场卡片、详情和引入弹窗展示。 */
    private Map<String, Object> buildFieldSummary(long packId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT subject_name, subject_tag_type, q_type, tags_json, " +
                        "JSON_UNQUOTE(JSON_EXTRACT(body_json, '$.bookName')) AS bookName, " +
                        "JSON_UNQUOTE(JSON_EXTRACT(body_json, '$.chapterName')) AS chapterName, " +
                        "JSON_UNQUOTE(JSON_EXTRACT(body_json, '$.section')) AS section, " +
                        "JSON_UNQUOTE(JSON_EXTRACT(body_json, '$.part')) AS part, " +
                        "JSON_UNQUOTE(JSON_EXTRACT(body_json, '$.subNo')) AS subNo, " +
                        "JSON_UNQUOTE(JSON_EXTRACT(body_json, '$.sourceNote')) AS sourceNote, " +
                        "JSON_EXTRACT(body_json, '$.meta.exam') AS metaExam " +
                        "FROM studio_share_pack_item WHERE pack_id=? ORDER BY sort_order, id", packId);
        Map<String, Map<String, Object>> subjMap = new LinkedHashMap<>();
        Map<String, Map<String, Object>> qtMap = new LinkedHashMap<>();
        Map<String, Map<String, Object>> tagMap = new LinkedHashMap<>();
        Map<String, Set<String>> sourceVals = new LinkedHashMap<>();
        String[][] sourceDefs = {
                {"bookName", "教材/资料"}, {"chapterName", "原资料章节"}, {"section", "原卷板块"},
                {"part", "原卷分部"}, {"subNo", "题号/小问"}, {"sourceNote", "出处备注"}
        };
        for (String[] sd : sourceDefs) sourceVals.put(sd[0], new LinkedHashSet<>());
        Set<String> examVals = new LinkedHashSet<>();

        for (Map<String, Object> r : rows) {
            String subjName = r.get("subject_name") == null ? "未命名科目" : String.valueOf(r.get("subject_name"));
            Map<String, Object> sm = subjMap.computeIfAbsent(subjName, k -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("name", k);
                x.put("tagType", r.get("subject_tag_type"));
                x.put("count", 0);
                return x;
            });
            sm.put("count", ((Number) sm.get("count")).intValue() + 1);

            String qt = r.get("q_type") == null ? "" : String.valueOf(r.get("q_type"));
            Map<String, Object> qm = qtMap.computeIfAbsent(qt, k -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("code", k);
                x.put("name", qTypeLabelOf(k));
                x.put("count", 0);
                return x;
            });
            qm.put("count", ((Number) qm.get("count")).intValue() + 1);

            for (Map<String, Object> t : readTagList(r.get("tags_json"))) {
                String tn = t.get("name") == null ? "" : String.valueOf(t.get("name")).trim();
                if (tn.isEmpty()) continue;
                String cn = t.get("categoryName") == null ? "默认标签" : String.valueOf(t.get("categoryName"));
                String key = cn + "\n" + tn;
                Map<String, Object> tm = tagMap.computeIfAbsent(key, k -> {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("name", tn);
                    x.put("categoryName", cn);
                    x.put("color", t.get("categoryColor") == null ? "#224D48" : t.get("categoryColor"));
                    x.put("count", 0);
                    return x;
                });
                tm.put("count", ((Number) tm.get("count")).intValue() + 1);
            }

            for (String[] sd : sourceDefs) {
                Object v = r.get(sd[0]);
                if (v != null && !String.valueOf(v).isBlank() && !"null".equals(String.valueOf(v))) {
                    sourceVals.get(sd[0]).add(String.valueOf(v).trim());
                }
            }
            Map<String, Object> exam = readExamObj(r.get("metaExam"));
            if (exam != null) {
                String kindLabel = switch (String.valueOf(exam.get("kind"))) {
                    case "PAST" -> "真题"; case "PREDICT" -> "预测卷"; default -> "模拟卷";
                };
                examVals.add(exam.get("year") + " · " + kindLabel);
            }
        }
        List<Map<String, Object>> sources = new ArrayList<>();
        for (String[] sd : sourceDefs) {
            Set<String> vals = sourceVals.get(sd[0]);
            if (vals.isEmpty()) continue;
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("field", sd[0]);
            sm.put("label", sd[1]);
            sm.put("totalDistinct", vals.size());
            sm.put("values", vals.stream().limit(8).toList());
            sources.add(sm);
        }
        if (!examVals.isEmpty()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("field", AttributeGovernanceService.META_EXAM_FIELD);
            sm.put("label", "真题/预测标记");
            sm.put("totalDistinct", examVals.size());
            sm.put("values", examVals.stream().limit(8).toList());
            sources.add(sm);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subjects", new ArrayList<>(subjMap.values()));
        out.put("qTypes", new ArrayList<>(qtMap.values()));
        out.put("tags", new ArrayList<>(tagMap.values()));
        out.put("sources", sources);
        return out;
    }

    private static String qTypeLabelOf(String code) {
        return switch (code) {
            case "choice" -> "选择题";
            case "multi" -> "多选题";
            case "fill" -> "填空题";
            case "essay" -> "解答/综合题";
            default -> code;
        };
    }

    private List<Map<String, Object>> readTagList(Object raw) {
        if (raw == null) return List.of();
        String s = String.valueOf(raw);
        if (s.isBlank() || "null".equals(s)) return List.of();
        try {
            List<Map<String, Object>> list = objectMapper.readValue(s, new TypeReference<List<Map<String, Object>>>() {});
            return list == null ? List.of() : list;
        } catch (Exception e) {
            return List.of();
        }
    }
    private Long copyItemToLocal(String uid, Map<String, Object> it, String overrideSubject, long targetBankId) {
        Map<String, Object> bodyMap = readMap(it.get("body_json"));
        String subjectCode = overrideSubject != null ? overrideSubject
                : subjectDictService.mapOrCreateMySubject(uid, String.valueOf(it.get("subject_name")),
                        String.valueOf(it.get("subject_tag_type")));
        String qType = subjectDictService.normalizeAndRequireRegisteredQtype(String.valueOf(it.get("q_type")));

        Question local = new Question();
        local.setQType(qType);
        local.setSubjectCode(subjectCode);
        local.setSubjectCodeProvided(true);
        local.setStemMd(bodyMap.get("stemMd") == null ? null : String.valueOf(bodyMap.get("stemMd")));
        local.setOpts(objectMapper.convertValue(bodyMap.get("opts"), new TypeReference<List<Object>>() {}));
        local.setFigures(objectMapper.convertValue(bodyMap.get("figures"), new TypeReference<List<Map<String, Object>>>() {}));
        local.setAnswerMd(bodyMap.get("answerMd") == null ? null : String.valueOf(bodyMap.get("answerMd")));
        local.setAnalysisMd(bodyMap.get("analysisMd") == null ? null : String.valueOf(bodyMap.get("analysisMd")));
        local.setModules(bodyMap.get("modules"));
        if (bodyMap.get("maxScore") != null) local.setMaxScore(new BigDecimal(String.valueOf(bodyMap.get("maxScore"))));
        local.setSection(bodyMap.get("section") == null ? null : String.valueOf(bodyMap.get("section")));
        local.setPart(bodyMap.get("part") == null ? null : String.valueOf(bodyMap.get("part")));
        local.setSubNo(bodyMap.get("subNo") == null ? null : String.valueOf(bodyMap.get("subNo")));
        local.setChapterName(bodyMap.get("chapterName") == null ? null : String.valueOf(bodyMap.get("chapterName")));
        local.setBookName(bodyMap.get("bookName") == null ? null : String.valueOf(bodyMap.get("bookName")));
        local.setSourceNote(bodyMap.get("sourceNote") == null ? null : String.valueOf(bodyMap.get("sourceNote")));
        local.setScopeType("USER");
        local.setUid(uid);
        local.setCreatedBy(uid);
        local.setQid(null);
        Map<String, Object> cleanExam = AttributeGovernanceService.sanitizeExamProvenance(bodyMap.get("meta"));
        local.setMeta(cleanExam != null ? Map.of("exam", cleanExam) : null);
        Question saved = questionService.saveQuestion(local, null, List.of(targetBankId));
        return saved.getId();
    }

    @Transactional
    public Map<String, Object> withdraw(String packUid) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, author_uid, status FROM studio_share_pack WHERE pack_uid=? FOR UPDATE", packUid);
        if (rows.isEmpty()) throw new BizException(404, "共享包不存在");
        Map<String, Object> r = rows.get(0);
        if (!uid.equals(String.valueOf(r.get("author_uid")))) throw new BizException(403, "只有发布者本人可以撤回该共享包");
        if (!"WITHDRAWN".equals(String.valueOf(r.get("status")))) {
            jdbc.update("UPDATE studio_share_pack SET status='WITHDRAWN', withdrawn_at=NOW(3) WHERE pack_uid=? AND status='PUBLISHED'", packUid);
            auditService.record("share-pack.withdraw", "share_pack", packUid, Map.of());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("withdrawn", true); out.put("packUid", packUid); out.put("status", "WITHDRAWN");
        return out;
    }

    // ---------------- 基本信息编辑 / 重新上架 / 归档 / 以旧包为底新建 ----------------

    /**
     * 修改包的基本信息（标题、简介、包级标签）：这些是展示元数据，不在题目快照与引入映射里，公开中或已撤回都可改。
     * 题目清单、题目正文、顺序与科目名称快照仍不可变。
     */
    @Transactional
    public Map<String, Object> updateBasicInfo(String packUid, Map<String, Object> body) {
        String uid = CurrentUser.uid();
        Map<String, Object> r = lockOwnedPack(packUid, uid);
        if (r.get("archived_at") != null) throw new BizException(409, "已归档的共享包不能再修改基本信息");
        String title = text(body.get("title"), true, 120, "包名");
        String description = text(body.get("description"), false, 2000, "简介");
        List<Map<String, Object>> labels = normalizeLabels(body.get("labels"));
        jdbc.update("UPDATE studio_share_pack SET title=?, description=?, labels_json=? WHERE pack_uid=?",
                title, description, json(labels), packUid);
        auditService.record("share-pack.update-meta", "share_pack", packUid, Map.of("title", title));
        return detail(packUid);
    }

    /**
     * 撤回后原样重新上架：题目快照、包 uid 与资产目录都不变，只把状态恢复为 PUBLISHED。
     * 已引入副本与资产授权照旧；想改题目内容必须用 forkDraft 另发新包（新 packUid），绝不原地改包。重复调用幂等。
     */
    @Transactional
    public Map<String, Object> republish(String packUid) {
        String uid = CurrentUser.uid();
        Map<String, Object> r = lockOwnedPack(packUid, uid);
        if (r.get("archived_at") != null) throw new BizException(409, "已归档的共享包不能重新发布");
        boolean changed = false;
        if (!"PUBLISHED".equals(String.valueOf(r.get("status")))) {
            jdbc.update("UPDATE studio_share_pack SET status='PUBLISHED', withdrawn_at=NULL, republished_at=NOW(3) WHERE pack_uid=? AND status='WITHDRAWN'", packUid);
            auditService.record("share-pack.republish", "share_pack", packUid, Map.of());
            changed = true;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("republished", changed); out.put("packUid", packUid); out.put("status", "PUBLISHED");
        return out;
    }

    /** 作者归档（不再显示）：只允许已撤回包；仅从「我的发布」隐藏，包行、快照、资产全部保留，已引入者不受影响。 */
    @Transactional
    public Map<String, Object> archive(String packUid) {
        String uid = CurrentUser.uid();
        Map<String, Object> r = lockOwnedPack(packUid, uid);
        if ("PUBLISHED".equals(String.valueOf(r.get("status")))) throw new BizException(409, "公开中的共享包请先撤回，再归档");
        if (r.get("archived_at") == null) {
            jdbc.update("UPDATE studio_share_pack SET archived_at=NOW(3) WHERE pack_uid=?", packUid);
            auditService.record("share-pack.archive", "share_pack", packUid, Map.of());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("archived", true); out.put("packUid", packUid);
        return out;
    }

    /**
     * 以旧包为底新建（只读草稿）：返回旧包基本信息和按内容指纹匹配到的作者当前本地 USER 题（与发布选题默认列表同口径）。
     * 只用于给「发布共享包」表单预填，不修改旧包；匹配不上的题计入 unmatchedCount，由作者手动补选。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> forkDraft(String packUid) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, author_uid, title, description, labels_json, approved_optional_json FROM studio_share_pack WHERE pack_uid=?", packUid);
        if (rows.isEmpty()) throw new BizException(404, "共享包不存在");
        Map<String, Object> p = rows.get(0);
        if (!uid.equals(String.valueOf(p.get("author_uid")))) throw new BizException(403, "只有发布者本人可以以该包为底新建");
        long packId = ((Number) p.get("id")).longValue();
        List<Map<String, Object>> items = jdbc.queryForList(
                "SELECT id, q_type, CAST(body_json AS CHAR) AS body_json FROM studio_share_pack_item WHERE pack_id=? ORDER BY sort_order, id", packId);

        Map<String, Map<String, Object>> rowByHash = new HashMap<>();
        List<Long> localIds = jdbc.queryForList(
                "SELECT id FROM studio_question WHERE scope_type='USER' AND uid=? ORDER BY id DESC LIMIT 1000", Long.class, uid);
        if (!localIds.isEmpty()) {
            for (Map<String, Object> q : questionService.listByIdsInOrder(localIds, true)) {
                String h = contentHashOf(q.get("qType") == null ? "" : String.valueOf(q.get("qType")), q.get("stemMd"), q.get("opts"));
                rowByHash.putIfAbsent(h, toSelectableRow(q, uid));
            }
        }
        List<Map<String, Object>> questions = new ArrayList<>();
        Set<String> usedHashes = new HashSet<>();
        int unmatched = 0;
        for (Map<String, Object> it : items) {
            Map<String, Object> bm = readMap(it.get("body_json"));
            Object qTypeObj = it.get("q_type") != null ? it.get("q_type") : bm.get("qType");
            String h = contentHashOf(String.valueOf(qTypeObj == null ? "" : qTypeObj), bm.get("stemMd"), bm.get("opts"));
            Map<String, Object> row = rowByHash.get(h);
            if (row == null || !usedHashes.add(h)) { unmatched++; continue; }
            questions.add(row);
        }
        List<String> optionalFields = new ArrayList<>();
        Object rawOpt = p.get("approved_optional_json");
        if (rawOpt != null) {
            try {
                for (Object o : objectMapper.readValue(String.valueOf(rawOpt), new TypeReference<List<Object>>() {})) optionalFields.add(String.valueOf(o));
            } catch (Exception ignored) { }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourcePackUid", packUid);
        out.put("title", p.get("title"));
        out.put("description", p.get("description") == null ? "" : p.get("description"));
        out.put("labels", readList(p.get("labels_json")));
        out.put("optionalFields", optionalFields);
        out.put("questions", questions);
        out.put("totalCount", items.size());
        out.put("unmatchedCount", unmatched);
        return out;
    }

    /** 作者本人包行加锁读取（修改基本信息 / 重新上架 / 归档共用同一套归属校验）。 */
    private Map<String, Object> lockOwnedPack(String packUid, String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, author_uid, status, archived_at FROM studio_share_pack WHERE pack_uid=? FOR UPDATE", packUid);
        if (rows.isEmpty()) throw new BizException(404, "共享包不存在");
        Map<String, Object> r = rows.get(0);
        if (!uid.equals(String.valueOf(r.get("author_uid")))) throw new BizException(403, "只有发布者本人可以操作该共享包");
        return r;
    }

    // ---------------- 资产复制与 URL 重写 ----------------

    @SuppressWarnings("unchecked")
    private Object rewriteAssets(Object node, String packUid, List<Path> writtenFiles, Set<String> itemAssets) {
        if (node == null) return null;
        if (node instanceof String s) return rewriteAssetString(s, packUid, writtenFiles, itemAssets);
        if (node instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), rewriteAssets(e.getValue(), packUid, writtenFiles, itemAssets));
            return out;
        }
        if (node instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object o : l) out.add(rewriteAssets(o, packUid, writtenFiles, itemAssets));
            return out;
        }
        return node;
    }

    private static final Pattern ASSET_URL_PATTERN = Pattern.compile("/uploads/[^\\s)<>\"'\\]]+");

    private String rewriteAssetString(String s, String packUid, List<Path> writtenFiles, Set<String> itemAssets) {
        if (s == null || !s.contains("/uploads/")) return s;
        Matcher m = ASSET_URL_PATTERN.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String replaced = copyOneAsset(m.group(), packUid, writtenFiles, itemAssets);
            m.appendReplacement(sb, Matcher.quoteReplacement(replaced));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String copyOneAsset(String url, String packUid, List<Path> writtenFiles, Set<String> itemAssets) {
        if (url.startsWith("/uploads/shared/" + packUid + "/")) {
            itemAssets.add(url);
            return url;
        }
        Path src = localAssetPath(url);
        if (!Files.isRegularFile(src)) {
            throw new BizException(400, "题图文件不存在，已阻止发布以免他人看到裂图：" + url);
        }
        String baseName = src.getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
        if (baseName.isEmpty()) baseName = "asset.png";
        if (baseName.length() > 80) baseName = baseName.substring(baseName.length() - 80);
        String fileName = sha256Hex(url).substring(0, 16) + "-" + baseName;
        Path dir = Path.of(uploadDir, "shared", packUid).toAbsolutePath().normalize();
        Path target = dir.resolve(fileName).normalize();
        try {
            Files.createDirectories(dir);
            Files.copy(src, target, StandardCopyOption.REPLACE_EXISTING);
            writtenFiles.add(target);
        } catch (IOException e) {
            throw new BizException(500, "复制共享包题图失败：" + baseName);
        }
        String publicUrl = "/uploads/shared/" + packUid + "/" + fileName;
        itemAssets.add(publicUrl);
        return publicUrl;
    }

    private Path localAssetPath(String url) {
        try {
            String clean = url;
            int qIdx = clean.indexOf('?');
            if (qIdx >= 0) clean = clean.substring(0, qIdx);
            int hIdx = clean.indexOf('#');
            if (hIdx >= 0) clean = clean.substring(0, hIdx);
            String rel = clean.substring("/uploads/".length());
            Path root = Path.of(uploadDir).toAbsolutePath().normalize();
            Path p = root.resolve(rel).normalize();
            if (!p.startsWith(root)) throw new BizException(400, "非法题图路径：" + url);
            if (!Files.isRegularFile(p)) {
                try {
                    String decoded = java.net.URLDecoder.decode(rel, StandardCharsets.UTF_8);
                    Path p2 = root.resolve(decoded).normalize();
                    if (p2.startsWith(root) && Files.isRegularFile(p2)) return p2;
                } catch (IllegalArgumentException ignored) { }
            }
            return p;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(400, "无法解析题图路径：" + url);
        }
    }

    private void cleanupFiles(List<Path> files) {
        Set<Path> packDirs = new LinkedHashSet<>();
        for (Path p : files) {
            try {
                Files.deleteIfExists(p);
                Path parent = p.getParent();
                if (parent != null && parent.getParent() != null && "shared".equals(parent.getParent().getFileName().toString())) {
                    packDirs.add(parent);
                }
            } catch (IOException ignored) { }
        }
        for (Path dir : packDirs) {
            try (var s = Files.list(dir)) {
                if (s.findAny().isEmpty()) Files.deleteIfExists(dir);
            } catch (IOException ignored) { }
        }
    }

    // ---------------- 工具 ----------------

    private Set<String> validateOptionalFields(Object raw) {
        Set<String> allowed = new HashSet<>();
        for (AttributeGovernanceService.FieldPolicy p : governance.fields()) {
            if ("OPTIONAL_REVIEW".equals(p.publishRule())) allowed.add(p.field());
        }
        Set<String> out = new LinkedHashSet<>();
        for (Object o : listOf(raw)) {
            String f = String.valueOf(o);
            if (!allowed.contains(f)) throw new BizException(400, "字段「" + f + "」不属于发布前可确认的来源字段");
            out.add(f);
        }
        return out;
    }

    private static List<Map<String, Object>> normalizeLabels(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object o : listOf(raw)) {
            String name; String color = "#224D48";
            if (o instanceof Map<?, ?> m) {
                name = m.get("name") == null ? "" : String.valueOf(m.get("name")).trim();
                if (m.get("color") != null) color = String.valueOf(m.get("color")).trim();
            } else {
                name = String.valueOf(o).trim();
            }
            if (name.isEmpty()) continue;
            if (name.length() > 30) throw new BizException(400, "包标签名不能超过 30 字");
            if (!HEX_COLOR.matcher(color).matches()) throw new BizException(400, "包标签颜色须为 #RRGGBB 格式");
            if (seen.add(name) && out.size() < 12) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", name); item.put("color", color);
                out.add(item);
            }
        }
        return out;
    }

    private static List<Long> parseLongList(Object raw, boolean distinct) {
        List<Long> out = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        for (Object o : listOf(raw)) {
            if (!(o instanceof Number n)) throw new BizException(400, "题目 id 列表格式不正确");
            Long v = n.longValue();
            if (distinct ? seen.add(v) : true) out.add(v);
        }
        return out;
    }

    private static String brief(String s, int max) {
        if (s == null) return "";
        String clean = s.replaceAll("!\\[[^\\]]*\\]\\([^\\)]*\\)", "[图]").replaceAll("\\s+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }

    private String json(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { throw new IllegalStateException("JSON 序列化失败", e); }
    }

    private Map<String, Object> readMap(Object o) {
        if (o == null) return new LinkedHashMap<>();
        try {
            if (o instanceof Map<?, ?> m) return new LinkedHashMap<>((Map<String, Object>) m);
            return objectMapper.readValue(String.valueOf(o), new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) { throw new IllegalStateException("包快照 JSON 解析失败", e); }
    }

    private Map<String, Object> readExamObj(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) return null;
        try {
            Map<String, Object> m = raw instanceof Map<?, ?> rm ? (Map<String, Object>) rm
                    : objectMapper.readValue(String.valueOf(raw), new TypeReference<Map<String, Object>>() {});
            return AttributeGovernanceService.sanitizeExamProvenance(Map.of("exam", m));
        } catch (Exception e) {
            return null;
        }
    }

    private List<Map<String, Object>> readList(Object o) {
        if (o == null) return new ArrayList<>();
        try {
            if (o instanceof List<?> l) return (List<Map<String, Object>>) l;
            return objectMapper.readValue(String.valueOf(o), new TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception e) { return new ArrayList<>(); }
    }

    private static List<Object> listOf(Object o) {
        if (o instanceof Collection<?> c) return new ArrayList<>(c);
        if (o != null && o.getClass().isArray()) return Arrays.asList((Object[]) o);
        return List.of();
    }

    private static String text(Object o, boolean required, int maxLen, String label) {
        String s = o == null ? "" : String.valueOf(o).trim();
        if (required && s.isEmpty()) throw new BizException(400, label + "不能为空");
        if (s.length() > maxLen) throw new BizException(400, label + "不能超过 " + maxLen + " 字");
        return s;
    }

    private static Boolean toBool(Object o) {
        if (o instanceof Boolean b) return b;
        return o != null && "true".equalsIgnoreCase(String.valueOf(o));
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest(s.getBytes(StandardCharsets.UTF_8))) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}

