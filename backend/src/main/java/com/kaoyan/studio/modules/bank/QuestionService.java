package com.kaoyan.studio.modules.bank;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.entity.*;
import com.kaoyan.studio.modules.bank.mapper.*;
import com.kaoyan.studio.modules.study.ChoiceAnswer;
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
    private final QuestionUserMetaMapper metaMapper;
    private final BankService bankService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final OwnershipGuard guard;
    private final com.kaoyan.studio.modules.undo.UndoService undoService;
    private final PoolService poolService;
    private final com.kaoyan.studio.modules.study.AnswerHistoryService answerHistoryService;
    private final SubjectDictService subjectDictService;
    private final TagService tagService;

    /** 业务来源进 outbox（切片 16）：setter 注入保持构造器兼容；未注入（非 Spring 单测）时跳过。 */
    private com.kaoyan.studio.modules.kb.v2.KbBusinessSourceService kbBusinessSources;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setKbBusinessSources(com.kaoyan.studio.modules.kb.v2.KbBusinessSourceService kbBusinessSources) {
        this.kbBusinessSources = kbBusinessSources;
    }

    public QuestionService(QuestionMapper questionMapper, QuestionUserMetaMapper metaMapper,
                           BankService bankService, JdbcTemplate jdbc, ObjectMapper objectMapper,
                           OwnershipGuard guard, com.kaoyan.studio.modules.undo.UndoService undoService,
                           PoolService poolService, com.kaoyan.studio.modules.study.AnswerHistoryService answerHistoryService,
                           SubjectDictService subjectDictService, TagService tagService) {
        this.questionMapper = questionMapper;
        this.metaMapper = metaMapper;
        this.bankService = bankService;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.guard = guard;
        this.undoService = undoService;
        this.poolService = poolService;
        this.answerHistoryService = answerHistoryService;
        this.subjectDictService = subjectDictService;
        this.tagService = tagService;
    }

    /** 列表/卡片统一富化：tags、用户meta、首刷结果、复现四态、题库归属（不含来源试卷列） */
    public List<Map<String, Object>> enrich(List<Question> questions, boolean withAnswer) {
        if (questions == null || questions.isEmpty()) return List.of();
        String uid = CurrentUser.uidOrNull();
        List<Long> ids = questions.stream().map(Question::getId).toList();
        String in = "(" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";

        Map<Long, List<Map<String, Object>>> tagMap = new HashMap<>();
        List<Object> tagArgs = new ArrayList<>();
        tagArgs.add(uid == null ? "" : uid);
        tagArgs.addAll(ids);
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT qt.question_id AS qid, t.id AS id, t.name AS name, t.category_id AS categoryId, c.name AS categoryName, c.color AS color " +
                        "FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id AND t.uid=qt.uid JOIN studio_tag_category c ON c.id=t.category_id " +
                        "WHERE qt.uid=? AND qt.question_id IN " + in + " ORDER BY c.sort_order, t.id", tagArgs.toArray())) {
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
        Map<Long, Integer> noteCountMap = new HashMap<>();
        if (uid != null && !uid.isBlank()) {
            List<Object> args = new ArrayList<>();
            args.add(uid);
            args.addAll(ids);
            String argsIn = " WHERE question_id IN " + in;
            for (Map<String, Object> m : jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid = ? AND question_id IN " + in, args.toArray())) {
                metaMap.put(((Number) m.get("question_id")).longValue(), m);
            }
            // 个人笔记数（笔记统一存储于 studio_note ↔ studio_note_question，与题目绑定）
            for (Map<String, Object> nc : jdbc.queryForList(
                    "SELECT nq.question_id AS qid, COUNT(*) AS cnt FROM studio_note n JOIN studio_note_question nq ON nq.note_id=n.id WHERE n.uid=? AND nq.question_id IN " + in + " GROUP BY nq.question_id",
                    args.toArray())) {
                noteCountMap.put(((Number) nc.get("qid")).longValue(), ((Number) nc.get("cnt")).intValue());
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
                "SELECT bi.question_id AS qid, b.id AS id, b.name AS name, b.kind AS kind FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id WHERE b.kind<>'WRONG' AND b.scope_type='USER' AND b.uid=? AND bi.question_id IN " + in,
                bankArgs.toArray())) {
            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("id", b.get("id"));
            ref.put("name", b.get("name"));
            ref.put("kind", b.get("kind"));
            bankMap.computeIfAbsent(((Number) b.get("qid")).longValue(), k -> new ArrayList<>()).add(ref);
        }

        // AI 精讲角标：只认本人生效的个人精讲（题目私有，精讲不存在全站共享形态；与 TutorService.overview 的 effective 口径一致）
        Set<Long> aiQids = new HashSet<>();
        List<Object> aiArgs = new ArrayList<>();
        aiArgs.add(uid != null ? uid : "__anon__");
        aiArgs.addAll(ids);
        for (Long qid : jdbc.queryForList(
                "SELECT DISTINCT question_id FROM studio_tutor_doc WHERE is_active=1 AND scope='USER' AND uid=? AND question_id IN " + in,
                Long.class, aiArgs.toArray())) {
            if (qid != null) aiQids.add(qid);
        }

        Map<Long, Map<String, Object>> pMap = uid != null ? poolService.poolInfoMap(uid, ids) : Map.of();

        List<Map<String, Object>> out = new ArrayList<>();
        for (Question q : questions) {
            Map<String, Object> row = toView(q, tagMap.getOrDefault(q.getId(), List.of()), metaMap.get(q.getId()),
                    firstMap.get(q.getId()), drillMap.get(q.getId()), bankMap.getOrDefault(q.getId(), List.of()), withAnswer,
                    noteCountMap.getOrDefault(q.getId(), 0));
            row.put("hasAi", aiQids.contains(q.getId()));
            Map<String, Object> mm = (Map<String, Object>) row.get("myMeta");
            if (mm != null) {
                Map<String, Object> pi = pMap.get(q.getId());
                boolean inPool = pi != null && Boolean.TRUE.equals(pi.get("inPool"));
                boolean manualOut = pi != null && Boolean.TRUE.equals(pi.get("manualOut"));
                mm.put("inPool", inPool);
                mm.put("poolManualOut", manualOut);
                mm.put("manualOut", manualOut);
            }

            out.add(row);
        }
        return out;
    }

    private Map<String, Object> toView(Question q, List<Map<String, Object>> tags, Map<String, Object> meta,
                                      Map<String, Object> first, Map<String, Object> drill, List<Map<String, Object>> banks, boolean withAnswer,
                                      int noteCount) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", q.getId());
        m.put("qid", q.getQid());
        m.put("qType", q.getQType());
        m.put("section", q.getSection());
        m.put("part", q.getPart());
        m.put("subNo", q.getSubNo());
        m.put("chapterName", q.getChapterName());
        m.put("bookName", q.getBookName());
        m.put("subjectCode", q.getSubjectCode());
        m.put("maxScore", q.getMaxScore());
        m.put("stemMd", q.getStemMd());
        m.put("opts", q.getOpts());
        if (ChoiceAnswer.isChoiceType(q.getQType()) && withAnswer) {
            m.put("correctLetters", ChoiceAnswer.standardLetters(q.getAnswerMd(), q.getAnalysisMd()));
        }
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
        myMeta.put("chapterOverride", meta != null ? meta.get("chapter_override") : null);
        myMeta.put("starredAt", meta != null ? meta.get("starred_at") : null);
        myMeta.put("noteCount", noteCount);
        myMeta.put("hasNote", noteCount > 0);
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
        Map<Long, Question> map = questionMapper.selectByIds(safeIds).stream().collect(Collectors.toMap(Question::getId, q -> q));
        List<Question> ordered = safeIds.stream().map(map::get).filter(Objects::nonNull).toList();
        return enrich(ordered, withAnswer);
    }

    public List<Map<String, Object>> listByBank(long bankId, String keyword, String qType) {
        return listByBank(bankId, keyword, qType, null);
    }

    /** 题库题目列表，支持与多个其它题库取交集（逐库走 resolveMemberIds，已校验可读权限且兼容错题库动态成员）。 */
    public List<Map<String, Object>> listByBank(long bankId, String keyword, String qType, List<Long> intersectBankIds) {
        return listByBank(bankId, keyword, qType, intersectBankIds, null);
    }

    /** 题库题目列表：支持按题目自身 subject_code 科目筛选（题库容器本身不挂科目属性）。 */
    public List<Map<String, Object>> listByBank(long bankId, String keyword, String qType, List<Long> intersectBankIds, String subject) {
        List<Long> ids = new ArrayList<>(bankService.resolveMemberIds(bankId, CurrentUser.uidOrNull()));
        if (intersectBankIds != null && !intersectBankIds.isEmpty()) {
            Set<Long> keep = new HashSet<>(ids);
            for (Long otherId : new LinkedHashSet<>(intersectBankIds)) {
                if (otherId == null || otherId.longValue() == bankId) continue;
                Set<Long> otherMembers = new HashSet<>(bankService.resolveMemberIds(otherId, CurrentUser.uidOrNull()));
                keep.retainAll(otherMembers);
            }
            ids = ids.stream().filter(keep::contains).toList();
        }
        List<Map<String, Object>> base = listByIdsInOrder(ids, true);
        String sub = subjectDictService.normalizeAndRequireScopeFilter(subject);
        if (sub != null) {
            base = base.stream().filter(r -> sub.equals(r.get("subjectCode"))).toList();
        }
        return filter(base, keyword, qType, null, null, null);
    }

    public List<Map<String, Object>> search(Long bankId, String keyword, String qType, Long tagId, Boolean starred, Boolean inPool) {
        return search(bankId, keyword, qType, tagId, starred, inPool, null);
    }

    public List<Map<String, Object>> search(Long bankId, String keyword, String qType, Long tagId, Boolean starred, Boolean inPool, String scope) {
        List<Long> baseIds = null;
        if (bankId != null) baseIds = bankService.resolveMemberIds(bankId, CurrentUser.uidOrNull());
        LambdaQueryWrapper<Question> q = new LambdaQueryWrapper<>();
        String subjectScope = subjectDictService.normalizeAndRequireScopeFilter(scope);
        if (subjectScope != null) q.eq(Question::getSubjectCode, subjectScope);
        if (baseIds != null) {
            if (baseIds.isEmpty()) return List.of();
            q.in(Question::getId, baseIds);
        }
        // 题目彻底私有化：一律叠加本人私有题可读条件（内容管理员同样不跨用户读题）
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("studio_question");
        // 未登录/会话失效时可读条件恒假（1=0）：直接返回空结果，
        // 不能把无 {0} 占位符的片段交给 Wrapper.apply（会抛 sql not contains: "{0}" 变成 500）
        if (rc.matchesNothing()) return List.of();
        // 注意：rc.sql() 是 JDBC ? 占位符，直接传 Wrapper.apply 会报 sql not contains: "{0}"，须先转换
        OwnershipGuard.MpApply mp = rc.toMpApply();
        q.apply("studio_question.id IN (SELECT id FROM studio_question WHERE " + mp.sql() + ")", mp.args());
        q.orderByAsc(Question::getQid);
        return filter(enrich(questionMapper.selectList(q), true), keyword, qType, tagId, starred, inPool);
    }

    private List<Map<String, Object>> filter(List<Map<String, Object>> rows, String keyword, String qType, Long tagId,
                                             Boolean starred, Boolean inPool) {
        String uid = CurrentUser.uidOrNull();
        Set<Long> tagQids = tagId != null
                ? new HashSet<>(jdbc.queryForList("SELECT question_id FROM studio_question_tag WHERE tag_id=? AND uid=?", Long.class, tagId, uid == null ? "" : uid))
                : null;
        Set<Long> activePoolSet = Boolean.TRUE.equals(inPool) && uid != null
                ? poolService.activeQuestionIdSet(uid) : null;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (qType != null && !qType.isBlank() && !"all".equals(qType) && !qType.equals(r.get("qType"))) continue;
            if (tagQids != null && !tagQids.contains(r.get("id"))) continue;
            if (Boolean.TRUE.equals(starred) && !Boolean.TRUE.equals(((Map<?, ?>) r.get("myMeta")).get("starred"))) continue;
            if (activePoolSet != null && !activePoolSet.contains(r.get("id"))) continue;

            if (keyword != null && !keyword.isBlank()) {
                String k = keyword.toLowerCase(Locale.ROOT);
                String text = (String.valueOf(r.get("stemMd")) + " " + r.get("qid") + " " + r.get("chapterName")).toLowerCase(Locale.ROOT);
                if (!text.contains(k)) continue;
            }
            out.add(r);
        }
        return out;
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
            m.put("recentAttempts", answerHistoryService.historyOf(uid, id, 50));

            m.put("poolInfo", poolService.poolInfo(uid, id));
        }
        String viewerUid = CurrentUser.uidOrNull();
        m.put("mountedViews", jdbc.queryForList("SELECT DISTINCT v.id, v.view_key AS viewKey, v.name FROM studio_view_def v JOIN studio_view_item vi ON vi.view_id=v.id WHERE vi.question_id=? AND v.scope_type='USER' AND v.uid=? ORDER BY v.id", id, viewerUid == null ? "" : viewerUid));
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
        boolean isInsert = body.getId() == null;
        Question old = null;
        if (!isInsert) {
            guard.assertQuestionWritable(body.getId());
            old = questionMapper.selectById(body.getId());
            if (old == null) throw new BizException(404, "题目不存在");
            if (body.getStemMd() == null) body.setStemMd(old.getStemMd());
            if (body.getQType() == null || body.getQType().isBlank()) body.setQType(old.getQType());
            if (body.getBookName() == null) body.setBookName(old.getBookName());
        }
        if (body.getStemMd() == null || body.getStemMd().isBlank()) throw new BizException("题干不能为空");
        if (body.getQType() == null || body.getQType().isBlank()) body.setQType("choice");
        if (isInsert || !body.getQType().equals(old.getQType())) {
            body.setQType(subjectDictService.normalizeAndRequireRegisteredQtype(body.getQType()));
        }
        if (body.getMaxScore() == null) body.setMaxScore("choice".equals(body.getQType()) || "fill".equals(body.getQType()) ? new BigDecimal("2") : new BigDecimal("10"));
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        // 一题一库：一道题全局只属于一个普通题库，保存时最多只能选择 1 个目标题库（不选=未分库）
        List<Long> selectedBankIds = bankIds == null ? null
                : bankIds.stream().filter(Objects::nonNull).distinct().toList();
        if (selectedBankIds != null && selectedBankIds.size() > 1) {
            throw new BizException(400, "一题只能属于一个普通题库，请只选择一个所属题库（如需换库请使用「移至题库」）");
        }

// 科目代码：显式传值必须是「我的科目」；未传时按推断回落到我的已有科目（不会写入未登记代码）
        if (isInsert) {
            if (body.isSubjectCodeProvided() && body.getSubjectCode() != null && !body.getSubjectCode().isBlank()) {
                body.setSubjectCode(subjectDictService.normalizeAndRequireRegistered(body.getSubjectCode()));
            } else {
                body.setSubjectCode(subjectDictService.resolveDefaultSubjectForInsert(uid, body.getBookName(), body.getQid(), body.getMeta()));
            }
        } else if (body.isSubjectCodeProvided()) {
            body.setSubjectCode(body.getSubjectCode() == null || body.getSubjectCode().isBlank()
                    ? subjectDictService.resolveDefaultSubjectForInsert(uid, body.getBookName(), body.getQid(), body.getMeta())
                    : subjectDictService.normalizeAndRequireRegistered(body.getSubjectCode()));
        } else {
            body.setSubjectCode(old.getSubjectCode() != null
                    ? SubjectCodes.normalizeForWrite(old.getSubjectCode())
                    : subjectDictService.resolveDefaultSubjectForInsert(uid, body.getBookName(), body.getQid(), body.getMeta()));
            if (old.getSubjectCode() == null && body.getSubjectCode() != null) {
                body.setSubjectCode(subjectDictService.normalizeAndRequireRegistered(body.getSubjectCode()));
            }
        }
        String resolvedSubjectCode = body.getSubjectCode();

        if (isInsert) {
            // V74 起题目彻底私有化：任何账号新建的题都是归属本人的 USER 私有题，不再产生 SYSTEM 公共题
            body.setScopeType("USER");
            body.setUid(uid);
            body.setQid(privateQid(uid, body.getQid() == null ? "" : body.getQid().trim()));
            body.setQrev(1L);
            body.setCreatedBy(uid);
            questionMapper.insert(body);
        } else {
            if (body.getQid() == null || body.getQid().isBlank()) body.setQid(old.getQid());
            if (questionMapper.selectCount(new LambdaQueryWrapper<Question>().eq(Question::getQid, body.getQid()).ne(Question::getId, body.getId())) > 0) {
                throw new BizException("题目编号 " + body.getQid() + " 与其他题目重复");
            }
            body.setScopeType("USER");
            body.setUid(old.getUid());
            body.setQrev((old.getQrev() == null ? 1L : old.getQrev()) + 1);
            body.setCreatedBy(old.getCreatedBy());
            questionMapper.updateById(body);
            // MyBatis updateById 忽略 null，显式用参数更新确保清空/覆盖 subject_code 生效
            jdbc.update("UPDATE studio_question SET subject_code=? WHERE id=?", resolvedSubjectCode, body.getId());
        }

        if (tagIds != null) tagService.replaceForQuestion(body.getId(), tagIds);
        if (selectedBankIds != null) {
            // 单选语义：传了 bankIds 即以该题的唯一归属替换原归属（空数组=移出为「未分库」）
            bankService.replaceMembership(body.getId(), selectedBankIds.isEmpty() ? null : selectedBankIds.get(0));
        }
        // 同一事务内把题目来源变更排进 outbox，由知识 Worker 版本化重建题目索引
        if (kbBusinessSources != null) {
            kbBusinessSources.enqueueCurrentUser(uid, com.kaoyan.studio.modules.kb.v2.KbBusinessSourceService.TYPE_QUESTION);
        }
        return body;
    }

    /**
     * 批量修改科目：只作用于本人的私有题，目标科目必须是「我的科目」中已存在的代码。
     * 返回实际更新数与因非本人题目被跳过的数量，供前端给出准确提示。
     */
    @Transactional
    public Map<String, Object> changeSubjectBatch(List<Long> ids, String rawSubjectCode) {
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        String code = subjectDictService.normalizeAndRequireRegistered(rawSubjectCode);
        List<Long> targets = ids == null ? List.of()
                : ids.stream().filter(Objects::nonNull).distinct().toList();
        if (targets.isEmpty()) throw new BizException(400, "请先勾选要修改科目的题目");
        if (targets.size() > 500) throw new BizException(400, "一次最多批量修改 500 道题，请分批处理");
        String in = "(" + String.join(",", Collections.nCopies(targets.size(), "?")) + ")";
        List<Object> args = new ArrayList<>();
        args.add(code);
        args.add(uid);
        args.addAll(targets);
        int updated = jdbc.update("UPDATE studio_question SET subject_code=?, qrev=qrev+1 WHERE scope_type='USER' AND uid=? AND id IN " + in,
                args.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subjectCode", code);
        out.put("subjectName", subjectDictService.labelOf(uid, code));
        out.put("updated", updated);
        out.put("skipped", targets.size() - updated);
        return out;
    }

    /** 私有题 qid 加归属前缀，避免不同用户自定义编号撞全局 UNIQUE 约束 */
    private String privateQid(String uid, String custom) {        String cleanUid = (uid == null ? "anon" : uid).replaceAll("[^A-Za-z0-9]", "");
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
        tagService.replaceForQuestion(questionId, tagIds);
    }

    @Transactional
    public Map<String, Object> setMeta(Long questionId, Map<String, Object> patch) {
        String uid = CurrentUser.uidOrNull();
        if (uid == null) throw new BizException(401, "请先登录");
        guard.assertQuestionReadable(questionId);
        List<Map<String, Object>> exist = jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id=?", uid, questionId);
        QuestionUserMeta meta = new QuestionUserMeta();
        meta.setUid(uid);
        meta.setQuestionId(questionId);
        LocalDateTime prevStarredAt = null;
        if (!exist.isEmpty()) {
            Map<String, Object> e = exist.get(0);
            meta.setStarred(toBool(e.get("starred")));
            Object sa = e.get("starred_at");
            if (sa instanceof LocalDateTime ldt) prevStarredAt = ldt;
            else if (sa != null) prevStarredAt = java.sql.Timestamp.valueOf(String.valueOf(sa)).toLocalDateTime();
            meta.setChapterOverride(e.get("chapter_override") != null ? String.valueOf(e.get("chapter_override")) : null);
            meta.setInPool(toBool(e.get("in_pool")));
            meta.setPoolManualOut(toBool(e.get("pool_manual_out")));
        } else {
            meta.setStarred(false);
            meta.setInPool(false);
            meta.setPoolManualOut(false);
        }

        // 取消加星：走 FAV_UNSTAR 撤销批次，同时清理该题在所有收藏夹中的挂载（快照保存取消前的星标与归属）
        boolean unstar = patch.containsKey("starred") && !Boolean.parseBoolean(String.valueOf(patch.get("starred")));
        if (unstar && Boolean.TRUE.equals(meta.getStarred())) {
            undoService.executeDirect("FAV_UNSTAR", Map.of("questionIds", List.of(questionId)));
            meta.setStarred(false);
            meta.setStarredAt(null);
        }

        if (patch.containsKey("starred") && Boolean.parseBoolean(String.valueOf(patch.get("starred")))) {
            meta.setStarred(true);
            meta.setStarredAt(prevStarredAt != null ? prevStarredAt : LocalDateTime.now());
        } else if (unstar) {
            meta.setStarred(false);
            meta.setStarredAt(null);
        } else {
            meta.setStarredAt(prevStarredAt);
        }
        if (patch.containsKey("chapterOverride")) meta.setChapterOverride(cleanOptionalText(patch.get("chapterOverride")));
        if (!patch.containsKey("inPool")) {
            // 未改池状态时，始终以唯一事实表 pool_item 的最新状态写镜像，避免 star/chapter 保存覆盖池状态
            Map<String, Object> curPool = poolService.poolInfo(uid, questionId);
            boolean curIn = Boolean.TRUE.equals(curPool.get("inPool"));
            meta.setInPool(curIn);
            meta.setPoolManualOut(!curIn && "OUT".equals(curPool.get("poolStatus")));
        }
        meta.setUpdatedAt(LocalDateTime.now());
        metaMapper.upsert(meta);
        if (patch.containsKey("inPool")) {
            boolean wantIn = Boolean.parseBoolean(String.valueOf(patch.get("inPool")));
            if (wantIn) poolService.manualIn(uid, List.of(questionId));
            else poolService.manualOut(uid, List.of(questionId));
            // 以唯一事实表回写镜像：未入池的题请求 inPool=false 时 manualOut 不会凭空产出行，镜像保持 0/0
            Map<String, Object> curPool = poolService.poolInfo(uid, questionId);
            boolean curIn = Boolean.TRUE.equals(curPool.get("inPool"));
            meta.setInPool(curIn);
            meta.setPoolManualOut(!curIn && "OUT".equals(curPool.get("poolStatus")));
            meta.setUpdatedAt(LocalDateTime.now());
            metaMapper.upsert(meta);
        }

        return getMyMeta(questionId, uid);
    }

    private String cleanOptionalText(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o);
        return s.trim().isEmpty() ? null : s;
    }

    public Map<String, Object> getMyMeta(long questionId, String uid) {
        List<Map<String, Object>> rows = uid == null ? List.of()
                : jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id=?", uid, questionId);
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> meta = rows.isEmpty() ? null : rows.get(0);
        m.put("starred", meta != null && toBool(meta.get("starred")));
        m.put("starredAt", meta != null ? meta.get("starred_at") : null);
        m.put("inPool", meta != null && toBool(meta.get("in_pool")));
        m.put("poolManualOut", meta != null && toBool(meta.get("pool_manual_out")));
        m.put("chapterOverride", meta != null ? meta.get("chapter_override") : null);
        Long noteCnt = uid == null ? 0L : jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_note n JOIN studio_note_question nq ON nq.note_id=n.id WHERE n.uid=? AND nq.question_id=?",
                Long.class, uid, questionId);
        int nc = noteCnt == null ? 0 : noteCnt.intValue();
        m.put("noteCount", nc);
        m.put("hasNote", nc > 0);

        return m;
    }

    /** 切换错题池成员：加入错题库 / 从错题库移出（非破坏性，不删 bank_item 之外的题目数据） */
    public void setPoolState(Long questionId, String action) {
        String uid = CurrentUser.uidOrNull();
        if (uid == null) throw new BizException(401, "请先登录");
        guard.assertQuestionReadable(questionId);
        String act = action == null ? "" : action;
        switch (act) {
            case "in", "restore" -> poolService.manualIn(uid, List.of(questionId));
            case "out" -> poolService.manualOut(uid, List.of(questionId));
            case "manual" -> {
                if (poolService.isInPool(uid, questionId)) poolService.manualOut(uid, List.of(questionId));
                else poolService.manualIn(uid, List.of(questionId));
            }
            default -> throw new BizException("不支持的错题池动作：" + action);
        }
    }
}

