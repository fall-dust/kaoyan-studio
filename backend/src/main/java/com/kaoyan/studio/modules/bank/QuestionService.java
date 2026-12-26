package com.kaoyan.studio.modules.bank;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.entity.*;
import com.kaoyan.studio.modules.bank.mapper.*;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class QuestionService {
    private final QuestionMapper questionMapper;
    private final TagMapper tagMapper;
    private final TagCategoryMapper tagCategoryMapper;
    private final QuestionTagMapper questionTagMapper;
    private final QuestionUserMetaMapper metaMapper;
    private final BankService bankService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final OwnershipGuard guard;

    public QuestionService(QuestionMapper questionMapper, TagMapper tagMapper, TagCategoryMapper tagCategoryMapper,
                           QuestionTagMapper questionTagMapper, QuestionUserMetaMapper metaMapper,
                           BankService bankService, JdbcTemplate jdbc, ObjectMapper objectMapper,
                           OwnershipGuard guard) {
        this.questionMapper = questionMapper;
        this.tagMapper = tagMapper;
        this.tagCategoryMapper = tagCategoryMapper;
        this.questionTagMapper = questionTagMapper;
        this.metaMapper = metaMapper;
        this.bankService = bankService;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.guard = guard;
    }

    /** 列表/卡片统一富化：tags、用户meta、首刷结果、复现四态、题库归属（不含来源试卷列） */
    public List<Map<String, Object>> enrich(List<Question> questions, boolean withAnswer) {
        if (questions == null || questions.isEmpty()) return List.of();
        String uid = CurrentUser.uidOrNull();
        List<Long> ids = questions.stream().map(Question::getId).toList();
        String in = "(" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";

        Map<Long, List<Map<String, Object>>> tagMap = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT qt.question_id AS qid, t.id AS id, t.name AS name, t.category_id AS categoryId, c.name AS categoryName, c.color AS color " +
                        "FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id JOIN studio_tag_category c ON c.id=t.category_id " +
                        "WHERE qt.question_id IN " + in + " ORDER BY c.sort_order, t.id", ids.toArray())) {
            Map<String, Object> tag = new LinkedHashMap<>();
            tag.put("id", row.get("id"));
            tag.put("name", row.get("name"));
            tag.put("categoryId", row.get("categoryId"));
            tag.put("categoryName", row.get("categoryName"));
            tag.put("color", row.get("color"));
            tagMap.computeIfAbsent(((Number) row.get("qid")).longValue(), k -> new ArrayList<>()).add(tag);
        }

        Map<Long, Map<String, Object>> metaMap = new HashMap<>();
        Map<Long, Map<String, Object>> firstMap = new HashMap<>();
        Map<Long, Map<String, Object>> drillMap = new HashMap<>();
        if (uid != null && !uid.isBlank()) {
            List<Object> args = new ArrayList<>();
            args.add(uid);
            args.addAll(ids);
            String argsIn = " WHERE question_id IN " + in;
            for (Map<String, Object> m : jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid = ? AND question_id IN " + in, args.toArray())) {
                metaMap.put(((Number) m.get("question_id")).longValue(), m);
            }
            List<Object> fargs = new ArrayList<>(args);
            for (Map<String, Object> f : jdbc.queryForList("SELECT * FROM studio_answer_record WHERE uid = ? AND question_id IN " + in, fargs.toArray())) {
                firstMap.put(((Number) f.get("question_id")).longValue(), f);
            }
            for (Map<String, Object> d : jdbc.queryForList("SELECT * FROM studio_drill_state WHERE uid = ? AND question_id IN " + in, fargs.toArray())) {
                drillMap.put(((Number) d.get("question_id")).longValue(), d);
            }
        }

        Map<Long, List<Map<String, Object>>> bankMap = new HashMap<>();
        List<Object> bankArgs = new ArrayList<>();
        bankArgs.add(uid != null ? uid : "");
        bankArgs.addAll(Arrays.asList(ids.toArray()));
        for (Map<String, Object> b : jdbc.queryForList(
                "SELECT bi.question_id AS qid, b.id AS id, b.name AS name, b.kind AS kind FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id WHERE (b.scope_type='SYSTEM' OR (b.scope_type='USER' AND b.uid=?)) AND bi.question_id IN " + in,
                bankArgs.toArray())) {
            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("id", b.get("id"));
            ref.put("name", b.get("name"));
            ref.put("kind", b.get("kind"));
            bankMap.computeIfAbsent(((Number) b.get("qid")).longValue(), k -> new ArrayList<>()).add(ref);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Question q : questions) {
            out.add(toView(q, tagMap.getOrDefault(q.getId(), List.of()), metaMap.get(q.getId()),
                    firstMap.get(q.getId()), drillMap.get(q.getId()), bankMap.getOrDefault(q.getId(), List.of()), withAnswer));
        }
        return out;
    }

    private Map<String, Object> toView(Question q, List<Map<String, Object>> tags, Map<String, Object> meta,
                                      Map<String, Object> first, Map<String, Object> drill, List<Map<String, Object>> banks, boolean withAnswer) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", q.getId());
        m.put("qid", q.getQid());
        m.put("qType", q.getQType());
        m.put("section", q.getSection());
        m.put("part", q.getPart());
        m.put("subNo", q.getSubNo());
        m.put("chapterName", q.getChapterName());
        m.put("bookName", q.getBookName());
        m.put("maxScore", q.getMaxScore());
        m.put("stemMd", q.getStemMd());
        m.put("opts", q.getOpts());
        m.put("answerMd", withAnswer ? q.getAnswerMd() : null);
        m.put("analysisMd", withAnswer ? q.getAnalysisMd() : null);
        m.put("figures", q.getFigures());
        m.put("modules", q.getModules());
        m.put("meta", q.getMeta());
        m.put("sourceNote", q.getSourceNote());
        m.put("scopeType", q.getScopeType());
        m.put("uid", q.getUid());
        m.put("mine", q.getUid() != null && q.getUid().equals(CurrentUser.uidOrNull()));
        m.put("qrev", q.getQrev());
        m.put("updatedAt", q.getUpdatedAt());
        m.put("tags", tags);
        Map<String, Object> myMeta = new LinkedHashMap<>();
        myMeta.put("starred", meta != null && Boolean.TRUE.equals(toBool(meta.get("starred"))));
        myMeta.put("inPool", meta != null && Boolean.TRUE.equals(toBool(meta.get("in_pool"))));
        myMeta.put("poolManualOut", meta != null && Boolean.TRUE.equals(toBool(meta.get("pool_manual_out"))));
        myMeta.put("personalNote", meta != null ? meta.get("personal_note") : null);
        myMeta.put("chapterOverride", meta != null ? meta.get("chapter_override") : null);
        m.put("myMeta", myMeta);

        Map<String, Object> firstOut = new LinkedHashMap<>();
        if (first != null) {
            firstOut.put("graded", true);
            firstOut.put("isOk", toBool(first.get("is_ok")));
            firstOut.put("score", first.get("got_score"));
            firstOut.put("userAnswer", first.get("user_answer"));
            firstOut.put("gradedAt", first.get("judged_at"));
        } else {
            firstOut.put("graded", false);
        }
        m.put("first", firstOut);

        String drillStatus = "UNSEEN";
        if (drill != null && drill.get("state") != null) drillStatus = String.valueOf(drill.get("state"));
        m.put("drillStatus", drillStatus); // UNSEEN / OK / WRONG / SKIP
        m.put("bankRefs", banks);
        return m;
    }

    private Boolean toBool(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean b) return b;
        return "1".equals(String.valueOf(o)) || "true".equalsIgnoreCase(String.valueOf(o));
    }

    public List<Map<String, Object>> listByIdsInOrder(List<Long> ids, boolean withAnswer) {
        if (ids.isEmpty()) return List.of();
        Set<Long> readable = guard.filterReadableIds(ids);
        List<Long> safeIds = ids.stream().filter(readable::contains).distinct().toList();
        if (safeIds.isEmpty()) return List.of();
        Map<Long, Question> map = questionMapper.selectBatchIds(safeIds).stream().collect(Collectors.toMap(Question::getId, q -> q));
        List<Question> ordered = safeIds.stream().map(map::get).filter(Objects::nonNull).toList();
        return enrich(ordered, withAnswer);
    }

    public List<Map<String, Object>> listByBank(long bankId, String keyword, String qType) {
        List<Long> ids = bankService.resolveMemberIds(bankId, CurrentUser.uidOrNull());
        return filter(listByIdsInOrder(ids, true), keyword, qType, null, null, null);
    }

    public List<Map<String, Object>> search(Long bankId, String keyword, String qType, Long tagId, Boolean starred, Boolean inPool) {
        List<Long> baseIds = null;
        if (bankId != null) baseIds = bankService.resolveMemberIds(bankId, CurrentUser.uidOrNull());
        LambdaQueryWrapper<Question> q = new LambdaQueryWrapper<>();
        if (baseIds != null) {
            if (baseIds.isEmpty()) return List.of();
            q.in(Question::getId, baseIds);
        }
        if (!guard.canManageContent()) {
            String uid = CurrentUser.uidOrNull();
            String safeUid = (uid != null && uid.matches("[A-Za-z0-9_-]+")) ? uid : "__none__";
            q.inSql(Question::getId, "(SELECT bi.question_id FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id WHERE b.scope_type='SYSTEM' OR (b.scope_type='USER' AND b.uid='" + safeUid + "') UNION ALL SELECT id FROM studio_question WHERE uid='" + safeUid + "')");
        }
        q.orderByAsc(Question::getQid);
        return filter(enrich(questionMapper.selectList(q), true), keyword, qType, tagId, starred, inPool);
    }

    private List<Map<String, Object>> filter(List<Map<String, Object>> rows, String keyword, String qType, Long tagId, Boolean starred, Boolean inPool) {
        String uid = CurrentUser.uidOrNull();
        Set<Long> tagQids = tagId != null
                ? new HashSet<>(jdbc.queryForList("SELECT question_id FROM studio_question_tag WHERE tag_id=?", Long.class, tagId))
                : null;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (qType != null && !qType.isBlank() && !"all".equals(qType) && !qType.equals(r.get("qType"))) continue;
            if (tagQids != null && !tagQids.contains(r.get("id"))) continue;
            if (Boolean.TRUE.equals(starred) && !Boolean.TRUE.equals(((Map<?, ?>) r.get("myMeta")).get("starred"))) continue;
            if (Boolean.TRUE.equals(inPool)) {
                boolean eff = isInPoolEffective(r, uid);
                if (!eff) continue;
            }
            if (keyword != null && !keyword.isBlank()) {
                String k = keyword.toLowerCase(Locale.ROOT);
                String text = (String.valueOf(r.get("stemMd")) + " " + r.get("qid") + " " + r.get("chapterName")).toLowerCase(Locale.ROOT);
                if (!text.contains(k)) continue;
            }
            out.add(r);
        }
        return out;
    }

    private boolean isInPoolEffective(Map<String, Object> row, String uid) {
        if (uid == null) return false;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> bankRefs = (List<Map<String, Object>>) row.get("bankRefs");
        for (Map<String, Object> br : bankRefs) if ("WRONG".equals(br.get("kind"))) return true;
        List<Integer> cnt = jdbc.queryForList("SELECT COUNT(*) FROM studio_question_user_meta WHERE uid=? AND question_id=? AND in_pool=1 AND (pool_manual_out=0 OR pool_manual_out IS NULL)", Integer.class, uid, row.get("id"));
        return cnt.get(0) > 0;
    }

    /** 题目全量详情：所有字段 + 标签 + 个人备注 + 首刷档案 + 复现状态 + AI 版本 + 所属题库 + 被挂载视图 */
    public Map<String, Object> detail(long id) {
        guard.assertQuestionReadable(id);
        Question q = questionMapper.selectById(id);
        if (q == null) throw new BizException(404, "题目不存在：" + id);
        Map<String, Object> m = enrich(List.of(q), true).get(0);
        String uid = CurrentUser.uidOrNull();
        if (uid != null) {
            List<Map<String, Object>> recs = jdbc.queryForList("SELECT * FROM studio_answer_record WHERE uid=? AND question_id=?", uid, id);
            m.put("answerRecord", recs.isEmpty() ? null : unwrapJsonColumns(recs.get(0), "points_json"));
            List<Map<String, Object>> drills = jdbc.queryForList("SELECT * FROM studio_drill_state WHERE uid=? AND question_id=?", uid, id);
            m.put("drillState", drills.isEmpty() ? null : drills.get(0));
            List<Map<String, Object>> attempts = jdbc.queryForList("SELECT * FROM studio_practice_attempt WHERE uid=? AND question_id=? ORDER BY id DESC LIMIT 20", uid, id);
            m.put("recentAttempts", attempts);
        }
        List<Map<String, Object>> aiVersions = jdbc.queryForList("SELECT id, version_code, label, model, is_active, created_by, created_at FROM studio_ai_answer_version WHERE question_id=? ORDER BY is_active DESC, id DESC", id);
        m.put("aiVersions", aiVersions);
        List<Map<String, Object>> activeVersion = jdbc.queryForList("SELECT id, version_code, label, model, blocks_json, created_at FROM studio_ai_answer_version WHERE question_id=? AND is_active=1 ORDER BY id DESC LIMIT 1", id);
        if (!activeVersion.isEmpty()) {
            Map<String, Object> av = new LinkedHashMap<>(activeVersion.get(0));
            av.put("blocks", parseJson(String.valueOf(av.remove("blocks_json")), new TypeReference<List<Map<String, Object>>>() {}));
            m.put("activeAiVersion", av);
        }
        String viewerUid = CurrentUser.uidOrNull();
        m.put("mountedViews", jdbc.queryForList("SELECT DISTINCT v.id, v.view_key AS viewKey, v.name, (CASE WHEN v.id IN (SELECT view_id FROM studio_view_question WHERE question_id=?) THEN 1 ELSE 0 END) AS directMount FROM studio_view_def v WHERE (v.scope_type='SYSTEM' OR (v.scope_type='USER' AND v.uid=?)) AND (v.id IN (SELECT view_id FROM studio_view_question WHERE question_id=?) OR v.id IN (SELECT vb.view_id FROM studio_view_bank vb JOIN studio_bank_item bi ON bi.bank_id=vb.bank_id WHERE bi.question_id=?)) ORDER BY v.id", id, viewerUid == null ? "" : viewerUid, id, id));
        m.put("allFields", true);
        return m;
    }

    private Map<String, Object> unwrapJsonColumns(Map<String, Object> row, String... cols) {
        Map<String, Object> out = new LinkedHashMap<>(row);
        for (String c : cols) {
            if (out.containsKey(c) && out.get(c) instanceof String s) out.put(c, parseJson(s, new TypeReference<Object>() {}));
        }
        return out;
    }

    private Object parseJson(String s, TypeReference<?> type) {
        try {
            return objectMapper.readValue(s, type);
        } catch (Exception e) {
            return null;
        }
    }

    @Transactional
    public Question saveQuestion(Question body, List<Long> tagIds, List<Long> bankIds) {
        if (body.getStemMd() == null || body.getStemMd().isBlank()) throw new BizException("题干不能为空");
        if (body.getQType() == null || body.getQType().isBlank()) body.setQType("choice");
        if (body.getMaxScore() == null) body.setMaxScore("choice".equals(body.getQType()) || "fill".equals(body.getQType()) ? new BigDecimal("2") : new BigDecimal("10"));
        String uid = CurrentUser.uidOrNull();
        boolean sysWriter = guard.canManageContent();
        boolean isInsert = body.getId() == null;

        if (isInsert) {
            if (sysWriter) {
                if (body.getScopeType() == null || body.getScopeType().isBlank()) body.setScopeType("SYSTEM");
                if (!"USER".equals(body.getScopeType())) body.setUid(null);
                else if (body.getUid() == null) body.setUid(uid);
                if (body.getQid() == null || body.getQid().isBlank()) {
                    body.setQid("q-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));
                }
                Long exists = questionMapper.selectCount(new LambdaQueryWrapper<Question>().eq(Question::getQid, body.getQid()));
                if (exists > 0) throw new BizException("题目编号 " + body.getQid() + " 已存在，请换一个编号");
            } else {
                body.setScopeType("USER");
                body.setUid(uid);
                body.setQid(privateQid(uid, body.getQid() == null ? "" : body.getQid().trim()));
            }
            body.setQrev(1L);
            body.setCreatedBy(uid);
            questionMapper.insert(body);
        } else {
            guard.assertQuestionWritable(body.getId());
            Question old = questionMapper.selectById(body.getId());
            if (old == null) throw new BizException(404, "题目不存在");
            if (body.getQid() == null || body.getQid().isBlank()) body.setQid(old.getQid());
            if (questionMapper.selectCount(new LambdaQueryWrapper<Question>().eq(Question::getQid, body.getQid()).ne(Question::getId, body.getId())) > 0) {
                throw new BizException("题目编号 " + body.getQid() + " 与其他题目重复");
            }
            body.setScopeType(old.getScopeType());
            body.setUid(old.getUid());
            body.setQrev((old.getQrev() == null ? 1L : old.getQrev()) + 1);
            body.setCreatedBy(old.getCreatedBy());
            questionMapper.updateById(body);
        }

        if (tagIds != null && (isInsert || sysWriter)) replaceTags(body.getId(), tagIds);
        if (bankIds != null) {
            for (Long bid : new HashSet<>(bankIds)) {
                if (bid != null) bankService.addMembers(bid, List.of(body.getId()));
            }
        }
        return body;
    }

    /** 私有题 qid 加归属前缀，避免不同用户自定义编号撞全局 UNIQUE 约束 */
    private String privateQid(String uid, String custom) {
        String cleanUid = (uid == null ? "anon" : uid).replaceAll("[^A-Za-z0-9]", "");
        String prefix = "u" + cleanUid.substring(0, Math.min(8, cleanUid.length())) + "-";
        String base = custom.isEmpty() ? "q" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) : custom;
        for (int i = 0; i < 10; i++) {
            String suffix = i == 0 ? "" : "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 4);
            int maxBase = Math.max(8, 80 - prefix.length() - suffix.length());
            String cand = prefix + base.substring(0, Math.min(base.length(), maxBase)) + suffix;
            Long exists = questionMapper.selectCount(new LambdaQueryWrapper<Question>().eq(Question::getQid, cand));
            if (exists == 0) return cand;
        }
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    @Transactional
    public void replaceTags(Long questionId, List<Long> tagIds) {
        questionTagMapper.delete(new LambdaQueryWrapper<QuestionTag>().eq(QuestionTag::getQuestionId, questionId));
        if (tagIds != null) for (Long tid : new LinkedHashSet<>(tagIds)) questionTagMapper.link(questionId, tid);
    }

    public void setMeta(Long questionId, Map<String, Object> patch) {
        String uid = CurrentUser.uidOrNull();
        if (uid == null) throw new BizException(401, "请先登录");
        guard.assertQuestionReadable(questionId);
        List<Map<String, Object>> exist = jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id=?", uid, questionId);
        QuestionUserMeta meta = new QuestionUserMeta();
        meta.setUid(uid);
        meta.setQuestionId(questionId);
        if (!exist.isEmpty()) {
            Map<String, Object> e = exist.get(0);
            meta.setStarred(toBool(e.get("starred")));
            meta.setPersonalNote(e.get("personal_note") != null ? String.valueOf(e.get("personal_note")) : null);
            meta.setChapterOverride(e.get("chapter_override") != null ? String.valueOf(e.get("chapter_override")) : null);
            meta.setInPool(toBool(e.get("in_pool")));
            meta.setPoolManualOut(toBool(e.get("pool_manual_out")));
        } else {
            meta.setStarred(false);
            meta.setInPool(false);
            meta.setPoolManualOut(false);
        }
        if (patch.containsKey("starred")) meta.setStarred(Boolean.parseBoolean(String.valueOf(patch.get("starred"))));
        if (patch.containsKey("personalNote")) meta.setPersonalNote(patch.get("personalNote") == null ? null : String.valueOf(patch.get("personalNote")));
        if (patch.containsKey("chapterOverride")) meta.setChapterOverride(patch.get("chapterOverride") == null ? null : String.valueOf(patch.get("chapterOverride")));
        if (patch.containsKey("inPool")) {
            meta.setInPool(Boolean.parseBoolean(String.valueOf(patch.get("inPool"))));
            meta.setPoolManualOut(!meta.getInPool());
        }
        meta.setUpdatedAt(LocalDateTime.now());
        metaMapper.upsert(meta);
    }

    /** 切换错题池成员：加入错题库 / 从错题库移出（非破坏性，不删 bank_item 之外的题目数据） */
    public void setPoolState(Long questionId, String action) {
        String uid = CurrentUser.uidOrNull();
        if (uid == null) throw new BizException(401, "请先登录");
        guard.assertQuestionReadable(questionId);
        switch (action) {
            case "in" -> setMeta(questionId, Map.of("inPool", true));
            case "out" -> setMeta(questionId, Map.of("inPool", false));
            case "restore" -> jdbc.update("UPDATE studio_question_user_meta SET pool_manual_out=0, in_pool=1 WHERE uid=? AND question_id=?", uid, questionId);
            default -> throw new BizException("不支持的错题池动作：" + action);
        }
    }
}
