package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.AiService;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.PoolService;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.bank.SubjectCodes;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.modules.paper.ViewService;
import com.kaoyan.studio.security.OwnershipGuard;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.File;
import java.io.FileOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 错题复现全局进度服务（V34 起取消轮次概念）：
 * - 每题全局仅一份进度：唯一事实表 studio_drill_state（主键 uid + question_id），四态 UNSEEN / OK / WRONG / SKIP。
 *   错题池、研习卷只是「从哪里选题」的入口，所有入口读写同一题的同一份全局四态（池管理、题卡角标、数据模块天然同步）。
 * - 提交即锁档、不可更改作答原文：每次「提交判分」向 studio_practice_attempt（scene='DRILL'）追加一条不可变作答留档（＝作答历史），
 *   studio_drill_state.last_attempt_id 指向当前状态对应的那次留档；未提交草稿单独存 draft_answer 列，绝不覆盖已提交原文。
 * - 重新作答（单题）：只把作答框暂时清空并置 draft_active=1（草稿态），提交前四态保持不变；提交后才写入新留档并更新四态。
 *   取消重答只丢掉未提交草稿，同样不改四态、不删历史。
 * - 选题重刷（批量）：只针对已复现（OK/WRONG/SKIP）的题，显式重置为「未复现」，作答历史保留不删。
 * - 跳过只针对未复现题：不算作答、不写作答历史、不计入已复现进度；撤回跳过回到「未复现」可继续作答（不复活旧判分）。
 * - 四态「对」=得满分，未满分一律「错」；选择题只判选项字母、填空按空判分；手动核定作为追加改判记录保留原判讲评。
 * - 错题池联动不变：判错自动入池、判对不自动移出、手动移出后答错不自动拉回、跳过不动池；全程不写首刷成绩。
 * - PDF：随时按当前范围/选中题目导出全局进度报告并归档（408→报告/考研408，math→报告/考研数学，english→报告/考研英语，db→报告/考研数据库）。
 * - 批次/轮次功能已下线：不再提供轮次列表或快照接口；作答历史由 AnswerHistoryService 合并首刷与复现。
 */
@Service
public class DrillRoundService {
    private static final List<String> SOURCE_TYPES = List.of("POOL", "VIEW", "BANK");
    private static final List<String> FOUR_STATES = List.of("UNSEEN", "OK", "WRONG", "SKIP");
    private static final Pattern IMG_MD = Pattern.compile("!\\[[^\\]]*\\]\\s*\\(([^)\\s]+)\\)");

    private final JdbcTemplate jdbc;
    private final QuestionMapper questionMapper;
    private final AiService aiService;
    private final StudyService studyService;
    private final ViewService viewService;
    private final BankService bankService;
    private final OwnershipGuard guard;
    private final PoolService poolService;
    private final SubjectDictService subjectDictService;
    private final AnswerHistoryService answerHistoryService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;

    @Value("${kaoyan.report-dir:报告}")
    private String reportDir;

    @Value("${kaoyan.upload-dir:data/uploads}")
    private String uploadDir;

    public DrillRoundService(JdbcTemplate jdbc, QuestionMapper questionMapper, AiService aiService,
                             StudyService studyService, ViewService viewService, BankService bankService,
                             OwnershipGuard guard, PoolService poolService, AnswerHistoryService answerHistoryService,
                             ObjectMapper objectMapper, PlatformTransactionManager transactionManager,
                             SubjectDictService subjectDictService) {
        this.jdbc = jdbc;
        this.questionMapper = questionMapper;
        this.aiService = aiService;
        this.studyService = studyService;
        this.viewService = viewService;
        this.bankService = bankService;
        this.guard = guard;
        this.poolService = poolService;
        this.subjectDictService = subjectDictService;
        this.answerHistoryService = answerHistoryService;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    // ==================== 范围与全局题单查询 ====================

    public Map<String, Object> candidates(String subjectScope, String sourceType, Long sourceId) {
        String uid = CurrentUser.uid();
        String st = normalizeSourceType(sourceType);
        boolean sealedFirst = st.equals("VIEW") ? hasSealedFirst(uid, requireSourceId(st, sourceId)) : true;
        LinkedHashMap<Long, BigDecimal> queue = resolveQueueNoSubject(uid, st, sourceId);
        Set<Long> ids = queue.keySet();
        Map<Long, String> subById = subjectMap(ids);
        Map<String, Integer> counts = new TreeMap<>();
        for (Long qid : ids) {
            String sc = subById.get(qid);
            if (sc == null) continue;
            counts.merge(sc, 1, Integer::sum);
        }
        String scopeFilter = SubjectCodes.normalizeScopeFilter(subjectScope);
        List<Map<String, Object>> subjects = new ArrayList<>();
        LinkedHashSet<String> orderedCodes = new LinkedHashSet<>(subjectDictService.codesOf(uid));
        orderedCodes.addAll(counts.keySet());
        for (String code : orderedCodes) {
            int c = counts.getOrDefault(code, 0);
            if (c == 0) continue;
            if (scopeFilter != null && !scopeFilter.equals(code)) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("subjectCode", code);
            m.put("label", subjectDictService.labelOf(uid, code));
            m.put("count", c);
            subjects.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourceType", st);
        out.put("sourceId", sourceId);
        out.put("sourceLabel", sourceLabelOf(st, sourceId));
        out.put("hasSealedFirst", sealedFirst);
        if (!sealedFirst) out.put("lockReason", "首刷未封存：请先完成并封存本卷首刷，再开启本卷错题复现");
        out.put("subjects", subjects);
        return out;
    }

    /** 当前来源范围内的全局进度题单（不做服务端四态筛选，便于前端 KPI 与筛选联动实时计算）。 */
    public Map<String, Object> items(Map<String, String> q) {
        String uid = CurrentUser.uid();
        String st = normalizeSourceType(q.get("sourceType"));
        Long sourceId = parseLongOrNull(q.get("sourceId"));
        String sourceLabel = sourceLabelOf(st, sourceId);
        boolean sealedFirst = st.equals("VIEW") ? hasSealedFirst(uid, requireSourceId(st, sourceId)) : true;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourceType", st);
        out.put("sourceId", sourceId);
        out.put("sourceLabel", sourceLabel);
        out.put("hasSealedFirst", sealedFirst);
        if (!sealedFirst) {
            out.put("lockReason", "首刷未封存：请先完成并封存本卷首刷，再开启本卷错题复现");
            out.put("items", List.of());
            out.put("summary", emptySummary());
            return out;
        }

        String subject = null;
        if (notBlank(q.get("subject"))) {
            subject = SubjectCodes.normalizeScopeFilter(q.get("subject"));
            if (subject == null || !SubjectCodes.isValidCode(subject)) {
                throw new BizException("科目代码格式不合法：" + q.get("subject"));
            }
        }

        List<Map<String, Object>> list = loadScopeItemViews(uid, st, sourceId, subject, null);
        out.put("subjectCode", subject);
        out.put("subjectLabel", subject != null ? subjectDictService.labelOf(uid, subject) : "");
        out.put("summary", summaryOfItems(list));
        out.put("items", list);
        return out;
    }

    private List<Map<String, Object>> loadScopeItemViews(String uid, String st, Long sourceId, String subject, List<Long> restrictIds) {
        LinkedHashMap<Long, BigDecimal> rawQueue = resolveQueueNoSubject(uid, st, sourceId);
        LinkedHashMap<Long, BigDecimal> queue = new LinkedHashMap<>();
        Map<Long, String> subMap = subjectMap(rawQueue.keySet());
        for (Map.Entry<Long, BigDecimal> e : rawQueue.entrySet()) {
            Long qid = e.getKey();
            if (subject != null && !subject.equals(subMap.get(qid))) continue;
            queue.put(qid, e.getValue());
        }
        if (restrictIds != null) {
            if (restrictIds.isEmpty()) return new ArrayList<>();
            Set<Long> allow = new HashSet<>(restrictIds);
            queue.keySet().removeIf(k -> !allow.contains(k));
        }
        if (queue.isEmpty()) return new ArrayList<>();

        List<Long> qids = new ArrayList<>(queue.keySet());
        String in = String.join(",", Collections.nCopies(qids.size(), "?"));

        Map<Long, Map<String, Object>> qRowMap = new HashMap<>();
        List<Object> qArgs = new ArrayList<>();
        qArgs.add(uid);
        qArgs.addAll(qids);
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT q.id, q.qid, q.q_type, q.sub_no, q.chapter_name, q.book_name, q.stem_md, q.subject_code, q.max_score, " +
                        "m.chapter_override, m.starred " +
                        "FROM studio_question q LEFT JOIN studio_question_user_meta m ON m.uid=? AND m.question_id=q.id " +
                        "WHERE q.id IN (" + in + ")", qArgs.toArray())) {
            qRowMap.put(num(r.get("id")).longValue(), r);
        }

        Map<Long, Map<String, Object>> progMap = progressRowMap(uid, qids);
        Map<Long, Map<String, Object>> pInfo = poolService.poolInfoMap(uid, qids);
        Map<Long, List<Map<String, Object>>> tagMap = tagsFor(qids);
        Map<Long, List<String>> bankMap = bankNamesFor(uid, qids);

        // VIEW 研习卷原题序号保留（题面号 · qid）
        Map<Long, Integer> viewItemNo = new HashMap<>();
        if (st.equals("VIEW") && sourceId != null) {
            jdbc.query("SELECT question_id, item_no FROM studio_view_item WHERE view_id=? AND item_no IS NOT NULL",
                    rs -> { while (rs.next()) { viewItemNo.put(rs.getLong(1), rs.getInt(2)); } return null; }, sourceId);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        int seq = 1;
        for (Long qid : qids) {
            Map<String, Object> qr = qRowMap.get(qid);
            if (qr == null) continue;
            String labelNo;
            if (st.equals("VIEW") && viewItemNo.get(qid) != null && viewItemNo.get(qid) > 0) {
                labelNo = String.valueOf(viewItemNo.get(qid));
            } else {
                labelNo = String.valueOf(seq);
            }
            String qidText = notBlank(qr.get("qid")) ? str(qr.get("qid")) : ("Q-" + qid);
            String label = labelNo + "·" + qidText;
            if (label.length() > 40) label = label.substring(0, 40);

            BigDecimal max = queue.get(qid) != null ? queue.get(qid)
                    : (qr.get("max_score") != null ? dec(qr.get("max_score")) : BigDecimal.TEN);

            Map<String, Object> im = baseItemFields(qid, qr, label, seq, max, pInfo.get(qid), tagMap.getOrDefault(qid, List.of()));
            im.put("bankNames", bankMap.getOrDefault(qid, List.of()));
            applyProgressToItem(im, progMap.get(qid), max);
            out.add(im);
            seq++;
        }
        return out;
    }

    private Map<String, Object> baseItemFields(Long qid, Map<String, Object> qr, String label, int seqNo, BigDecimal max,
                                               Map<String, Object> pi, List<Map<String, Object>> tags) {
        Map<String, Object> im = new LinkedHashMap<>();
        im.put("id", qid);
        im.put("questionId", qid);
        im.put("seqNo", seqNo);
        im.put("label", label);
        im.put("qid", str(qr.get("qid")));
        im.put("qType", str(qr.get("q_type")));
        im.put("subNo", qr.get("sub_no"));
        im.put("chapterName", notBlank(qr.get("chapter_override")) ? str(qr.get("chapter_override")) : str(qr.get("chapter_name")));
        im.put("bookName", str(qr.get("book_name")));
        im.put("subjectCode", str(qr.get("subject_code")));
        im.put("maxScore", max);
        String stemBrief = stripImageMarkdown(str(qr.get("stem_md"))).replaceAll("\\s+", " ").trim();
        im.put("stemBrief", stemBrief.length() > 120 ? stemBrief.substring(0, 120) : stemBrief);
        im.put("tags", tags);

        boolean inPool = pi != null && Boolean.TRUE.equals(pi.get("inPool"));
        boolean manualOut = pi != null && Boolean.TRUE.equals(pi.get("manualOut"));
        Map<String, Object> myMeta = new LinkedHashMap<>();
        myMeta.put("inPool", inPool);
        myMeta.put("poolManualOut", manualOut);
        myMeta.put("manualOut", manualOut);
        myMeta.put("starred", qr.get("starred") != null && num(qr.get("starred")).intValue() == 1);
        if (pi != null) {
            myMeta.put("poolSource", pi.get("source"));
            myMeta.put("poolWrongCount", pi.get("wrongCount"));
        }
        im.put("myMeta", myMeta);
        Map<String, Object> poolBrief = new LinkedHashMap<>();
        poolBrief.put("inPool", inPool);
        poolBrief.put("manualOut", manualOut);
        poolBrief.put("poolStatus", inPool ? "IN" : (manualOut ? "OUT" : null));
        im.put("poolInfo", poolBrief);
        im.put("hasAi", true);
        return im;
    }

    /** 将全局进度行（ds LEFT JOIN pa）填充到题目对象上：四态、得分、讲评均严格取当前状态对应的那次留档。 */
    private void applyProgressToItem(Map<String, Object> im, Map<String, Object> pr, BigDecimal fallbackMax) {
        String state = pr != null ? str(pr.get("state")) : "UNSEEN";
        if (!FOUR_STATES.contains(state)) state = "UNSEEN";
        Long lastAttemptId = pr != null && pr.get("last_attempt_id") != null ? num(pr.get("last_attempt_id")).longValue() : null;
        BigDecimal got = null;
        String archiveAnswer = "";
        Map<String, Object> review = new LinkedHashMap<>();
        String noteMd = "";
        List<String> images = new ArrayList<>();
        Object judgedAt = null;
        Object attemptId = null;

        if ("OK".equals(state) || "WRONG".equals(state) || "SKIP".equals(state)) {
            if (pr != null && pr.get("pa_id") != null) {
                attemptId = pr.get("pa_id");
                archiveAnswer = str(pr.get("pa_content"));
                images = extractImages(pr.get("pa_images"), archiveAnswer);
                review = readJsonMap(pr.get("pa_review"));
                noteMd = firstNonBlank(review.get("noteMd"), review.get("comment"));
                judgedAt = formatTime(pr.get("pa_created"));
                if (!"SKIP".equals(state) && pr.get("pa_score") != null) got = dec(pr.get("pa_score"));
            }
            if ("SKIP".equals(state)) {
                got = null;
                if (noteMd.isBlank()) noteMd = "已跳过（不算作答、不写作答历史；可撤回跳过回到未复现继续作答）";
                if (review.isEmpty()) {
                    review.put("verdict", "SKIP");
                    review.put("noteMd", noteMd);
                    review.put("comment", noteMd);
                }
            }
        }

        // 可写作答态：未复现天然可写；已复现题只有在「重新作答」草稿态（draft_active=1）时才可写，且提交前四态不变
        boolean draftActive = "UNSEEN".equals(state) || (pr != null && num(pr.get("draft_active")).intValue() == 1);
        im.put("state", state);
        im.put("drillState", state);
        im.put("gotScore", got);
        im.put("isOk", "OK".equals(state));
        // userAnswer 恒为「当前已提交存档原文」（提交后只读展示，绝不放未提交草稿）；草稿走 draftAnswer
        im.put("userAnswer", archiveAnswer);
        im.put("draftAnswer", pr != null ? str(pr.get("draft_answer")) : "");
        im.put("draftActive", draftActive);
        im.put("noteMd", noteMd);
        im.put("review", review);
        im.put("images", images);
        im.put("attemptId", attemptId);
        im.put("lastAttemptId", lastAttemptId);
        im.put("recordCount", pr != null ? num(pr.get("record_count")).intValue() : 0);
        im.put("judgedAt", judgedAt);
    }

    private Map<Long, Map<String, Object>> progressRowMap(String uid, List<Long> qids) {
        if (qids == null || qids.isEmpty()) return Map.of();
        String in = String.join(",", Collections.nCopies(qids.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(uid);
        args.addAll(qids);
        Map<Long, Map<String, Object>> map = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT ds.question_id AS qid, ds.state, ds.last_attempt_id, ds.draft_answer, ds.draft_active, ds.record_count,
                       pa.id AS pa_id, pa.verdict AS pa_verdict, pa.score AS pa_score, pa.content_md AS pa_content,
                       pa.images_json AS pa_images, pa.ai_review_json AS pa_review, pa.created_at AS pa_created
                FROM studio_drill_state ds
                LEFT JOIN studio_practice_attempt pa ON pa.id = ds.last_attempt_id AND pa.uid = ds.uid
                WHERE ds.uid=? AND ds.question_id IN (""" + in + ")", args.toArray())) {
            map.put(num(r.get("qid")).longValue(), r);
        }
        return map;
    }

    private Map<String, Object> progressRowFor(String uid, Long questionId) {
        return progressRowMap(uid, List.of(questionId)).get(questionId);
    }

    // ==================== 草稿（与已提交存档物理隔离） ====================

    /**
     * 保存未提交草稿文字：只写 draft_answer，绝不触碰 state / last_attempt_id。
     * 收稿条件：未复现（UNSEEN）或已复现但点了「重新作答」处于重答草稿态（draft_active=1）；
     * 已提交锁定（OK/WRONG/SKIP 且 draft_active=0）一律拒写，杜绝迟到防抖或绕过前端的篡改。
     * baseAttemptId 乐观校验：若客户端草稿基于的 last_attempt_id 已被更新的提交推进，直接拒写陈旧草稿。
     */
    @Transactional
    public Map<String, Object> saveDraft(Long questionId, String userAnswer, Long baseAttemptId) {
        String uid = CurrentUser.uid();
        guard.assertQuestionReadable(questionId);
        jdbc.update("INSERT IGNORE INTO studio_drill_state(uid, question_id, state, draft_active, updated_at) VALUES(?,?,'UNSEEN',1,NOW(3))", uid, questionId);
        Map<String, Object> cur = jdbc.queryForList("SELECT last_attempt_id, state, draft_active FROM studio_drill_state WHERE uid=? AND question_id=? FOR UPDATE",
                uid, questionId).stream().findFirst().orElse(null);
        boolean editable = cur != null && ("UNSEEN".equals(str(cur.get("state"))) || num(cur.get("draft_active")).intValue() == 1);
        if (!editable) {
            return Map.of("saved", false, "stale", true, "locked", true);
        }
        if (baseAttemptId != null && cur.get("last_attempt_id") != null
                && !baseAttemptId.equals(num(cur.get("last_attempt_id")).longValue())) {
            return Map.of("saved", false, "stale", true);
        }
        jdbc.update("UPDATE studio_drill_state SET draft_answer=?, updated_at=NOW(3) WHERE uid=? AND question_id=?",
                userAnswer != null ? userAnswer : "", uid, questionId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("saved", true);
        out.put("draftAnswer", userAnswer != null ? userAnswer : "");
        return out;
    }

    /**
     * 重新作答（单题）：只暂时清空作答框并进入重答草稿态（draft_active=1，draft_answer=''），
     * 不改四态、不改 last_attempt_id、不写状态日志——只要未提交，全局四态保持原状（对/错/跳过）。
     */
    public Map<String, Object> startReanswer(Long questionId) {
        String uid = CurrentUser.uid();
        guard.assertQuestionReadable(questionId);
        return Objects.requireNonNull(txTemplate.execute(tx -> {
            jdbc.update("INSERT IGNORE INTO studio_drill_state(uid, question_id, state, draft_active, updated_at) VALUES(?,?,'UNSEEN',1,NOW(3))", uid, questionId);
            Map<String, Object> cur = jdbc.queryForList(
                    "SELECT state, last_attempt_id, draft_active FROM studio_drill_state WHERE uid=? AND question_id=? FOR UPDATE", uid, questionId)
                    .stream().findFirst().orElse(null);
            String st = cur == null ? "UNSEEN" : str(cur.get("state"));
            if ("UNSEEN".equals(st)) {
                jdbc.update("UPDATE studio_drill_state SET draft_active=1, draft_answer=COALESCE(draft_answer,''), updated_at=NOW(3) WHERE uid=? AND question_id=?", uid, questionId);
            } else {
                jdbc.update("UPDATE studio_drill_state SET draft_active=1, draft_answer='', updated_at=NOW(3) WHERE uid=? AND question_id=?", uid, questionId);
            }
            Map<String, Object> res = progressPatch(questionId);
            res.put("poolInfo", poolService.poolInfo(uid, questionId));
            res.put("reanswerStarted", true);
            res.put("heldState", st);
            return res;
        }));
    }

    /** 取消重新作答：放弃未提交的重答草稿，恢复已提交锁定展示；不改四态、不删任何作答历史。 */
    public Map<String, Object> cancelReanswer(Long questionId) {
        String uid = CurrentUser.uid();
        guard.assertQuestionReadable(questionId);
        return Objects.requireNonNull(txTemplate.execute(tx -> {
            List<Map<String, Object>> cur = jdbc.queryForList(
                    "SELECT state FROM studio_drill_state WHERE uid=? AND question_id=? FOR UPDATE", uid, questionId);
            if (cur.isEmpty()) throw new BizException("本题还没有作答进度，无需取消重答");
            String st = str(cur.get(0).get("state"));
            if ("UNSEEN".equals(st)) throw new BizException("「未复现」题本身就在待作答状态，没有可取消的重答");
            jdbc.update("UPDATE studio_drill_state SET draft_active=0, draft_answer=NULL, updated_at=NOW(3) WHERE uid=? AND question_id=?", uid, questionId);
            Map<String, Object> res = progressPatch(questionId);
            res.put("poolInfo", poolService.poolInfo(uid, questionId));
            res.put("reanswerCancelled", true);
            return res;
        }));
    }

    /**
     * 选题重刷（批量）：只针对已复现（OK/WRONG/SKIP）的题，把全局四态显式重置为「未复现」（UNSEEN），
     * 清空作答框进入可写态；完整保留历史作答记录。未复现题跳过不动。
     */
    public Map<String, Object> openReanswer(List<Long> questionIds) {
        String uid = CurrentUser.uid();
        List<Long> ids = questionIds == null ? List.of() : questionIds.stream().filter(Objects::nonNull).distinct().limit(1000).collect(Collectors.toList());
        if (ids.isEmpty()) throw new BizException("请先选择要重刷的题目");
        List<Long> resetIds = new ArrayList<>();
        List<Long> skippedUnseen = new ArrayList<>();

        txTemplate.executeWithoutResult(st -> {
            for (Long qid : ids) {
                guard.assertQuestionReadable(qid);
                jdbc.update("INSERT IGNORE INTO studio_drill_state(uid, question_id, state, draft_active, updated_at) VALUES(?,?,'UNSEEN',0,NOW(3))", uid, qid);
                List<Map<String, Object>> cur = jdbc.queryForList(
                        "SELECT state, last_attempt_id FROM studio_drill_state WHERE uid=? AND question_id=? FOR UPDATE", uid, qid);
                if (cur.isEmpty()) continue;
                String beforeState = str(cur.get(0).get("state"));
                if ("UNSEEN".equals(beforeState)) {
                    skippedUnseen.add(qid);
                    continue;
                }
                Long beforeAttemptId = cur.get(0).get("last_attempt_id") != null ? num(cur.get(0).get("last_attempt_id")).longValue() : null;
                jdbc.update("UPDATE studio_drill_state SET state='UNSEEN', last_attempt_id=NULL, draft_active=1, draft_answer='', updated_at=NOW(3) WHERE uid=? AND question_id=?",
                        uid, qid);
                jdbc.update("""
                        INSERT INTO studio_drill_state_log(uid, question_id, action, before_state, before_attempt_id, after_attempt_id, detail)
                        VALUES(?, ?, 'RESET_UNSEEN', ?, ?, NULL, ?)
                        """, uid, qid, beforeState, beforeAttemptId, "选题重刷：重置为未复现（历史保留）");
                resetIds.add(qid);
            }
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("count", resetIds.size());
        out.put("questionIds", resetIds);
        out.put("skippedUnseenIds", skippedUnseen);
        return out;
    }

    // ==================== 提交判分 / 跳过 / 手动核定 / 撤回跳过 ====================

    public Map<String, Object> gradeGlobal(Long questionId, Map<String, Object> body) {
        return gradeInternal(questionId, body);
    }

    /**
     * 跳过本题：只对「未复现」的题开放。跳过不是作答——不写 studio_practice_attempt、不计入作答历史、
     * 不计入已复现进度、不动错题池；仅把四态标为 SKIP 并保留草稿文字，撤回跳过时回到「未复现」继续作答。
     */
    public Map<String, Object> skipItem(Long questionId, String userAnswer) {
        String uid = CurrentUser.uid();
        guard.assertQuestionReadable(questionId);
        return Objects.requireNonNull(txTemplate.execute(tx -> {
            jdbc.update("INSERT IGNORE INTO studio_drill_state(uid, question_id, state, draft_active, updated_at) VALUES(?,?,'UNSEEN',1,NOW(3))", uid, questionId);
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT state, last_attempt_id, draft_answer FROM studio_drill_state WHERE uid=? AND question_id=? FOR UPDATE", uid, questionId);
            String beforeState = rows.isEmpty() ? "UNSEEN" : str(rows.get(0).get("state"));
            if (!FOUR_STATES.contains(beforeState)) beforeState = "UNSEEN";
            if ("SKIP".equals(beforeState)) throw new BizException("本题已是「跳过」状态，无需重复跳过");
            if (!"UNSEEN".equals(beforeState)) {
                throw new BizException("只有未复现的题可以跳过；已判对/错的题想再练请点「重新作答」");
            }
            String keepDraft = userAnswer != null ? userAnswer : (rows.isEmpty() ? "" : str(rows.get(0).get("draft_answer")));
            jdbc.update("UPDATE studio_drill_state SET state='SKIP', last_attempt_id=NULL, draft_active=0, draft_answer=?, updated_at=NOW(3) WHERE uid=? AND question_id=?",
                    keepDraft, uid, questionId);
            jdbc.update("""
                    INSERT INTO studio_drill_state_log(uid, question_id, action, before_state, before_attempt_id, after_attempt_id, detail)
                    VALUES(?, ?, 'SKIP', 'UNSEEN', NULL, NULL, '标记跳过（不算作答、不写作答历史，可撤回跳过）')
                    """, uid, questionId);
            Map<String, Object> res = progressPatch(questionId);
            res.put("poolInfo", poolService.poolInfo(uid, questionId));
            res.put("suppressedByManualOut", false);
            return res;
        }));
    }

    /** 兼容旧 /api/drill/submit、/api/drill/skip 调用：直接写全局进度与作答留档，不再落到任何轮次。 */
    public Map<String, Object> submitLegacy(Map<String, Object> body, boolean forceSkip) {
        if (body == null || body.get("questionId") == null) throw new BizException("缺少 questionId");
        Long questionId = Long.parseLong(String.valueOf(body.get("questionId")));
        if (forceSkip) {
            Object ua = body.get("userAnswer") != null ? body.get("userAnswer") : body.get("contentMd");
            return skipItem(questionId, ua != null ? String.valueOf(ua) : null);
        }
        Map<String, Object> b = new LinkedHashMap<>(body);
        if (b.get("userAnswer") == null && b.get("contentMd") != null) b.put("userAnswer", b.get("contentMd"));
        return gradeInternal(questionId, b);
    }

    private Map<String, Object> gradeInternal(Long questionId, Map<String, Object> body) {
        String uid = CurrentUser.uid();
        guard.assertQuestionReadable(questionId);
        Question q = questionMapper.selectById(questionId);
        if (q == null) throw new BizException(404, "题目不存在：" + questionId);

        String sourceType = body.get("sourceType") != null ? String.valueOf(body.get("sourceType")).toUpperCase(Locale.ROOT) : "";
        Long viewId = null;
        if ("VIEW".equals(sourceType)) {
            Object vraw = body.get("sourceId") != null ? body.get("sourceId") : body.get("viewId");
            if (vraw != null && notBlank(vraw)) {
                viewId = Long.parseLong(String.valueOf(vraw));
                viewService.assertViewReadable(viewId);
                if (!hasSealedFirst(uid, viewId)) throw new BizException(403, "首刷未封存：请先完成并封存本卷首刷，再开启本卷错题复现");
            }
        }

        BigDecimal maxBd = resolveMaxScore(q, viewId);
        double max = maxBd.doubleValue();
        q.setMaxScore(maxBd);

        Map<String, Object> curDs = jdbc.queryForList("SELECT * FROM studio_drill_state WHERE uid=? AND question_id=?", uid, questionId)
                .stream().findFirst().orElse(null);

        boolean manualScore = body.get("score") != null || body.get("manualResult") != null;
        // 提交锁档硬保护：已复现题必须先点「重新作答」进入重答草稿态（draft_active=1）才允许提交新作答；手动核定除外
        if (!manualScore && curDs != null && !"UNSEEN".equals(str(curDs.get("state"))) && num(curDs.get("draft_active")).intValue() != 1) {
            throw new BizException("本题已提交锁定，若要再答请先点上方「重新作答」");
        }

        String ua;
        if (body.get("userAnswer") != null) {
            ua = String.valueOf(body.get("userAnswer"));
        } else if (body.get("contentMd") != null) {
            ua = String.valueOf(body.get("contentMd"));
        } else if (manualScore) {
            // 手动核定针对最近一次提交原文（优先取 last_attempt_id 留档，绝不用未提交草稿偷换原文）
            ua = lastAttemptContent(curDs);
            if (ua.isEmpty() && curDs != null) ua = str(curDs.get("draft_answer"));
        } else {
            ua = curDs != null ? str(curDs.get("draft_answer")) : "";
        }

        List<String> images = extractImages(ua, ua);
        if (body.get("images") instanceof List<?> list && !manualScore) {
            for (Object o : list) if (o != null && notBlank(o)) images.add(String.valueOf(o));
        }
        images = images.stream().distinct().collect(Collectors.toList());

        String state;
        BigDecimal gotScore;
        String noteMd;
        Map<String, Object> review;

        if (manualScore) {
            if (body.get("score") != null) {
                try {
                    gotScore = BigDecimal.valueOf(Double.parseDouble(String.valueOf(body.get("score"))));
                } catch (Exception e) {
                    throw new BizException("手动分数格式不正确：" + body.get("score"));
                }
            } else {
                gotScore = "OK".equals(String.valueOf(body.get("manualResult"))) ? maxBd : BigDecimal.ZERO;
            }
            if (gotScore.compareTo(BigDecimal.ZERO) < 0) gotScore = BigDecimal.ZERO;
            if (gotScore.compareTo(maxBd) > 0) gotScore = maxBd;
            state = gotScore.compareTo(maxBd) >= 0 ? "OK" : "WRONG";

            // 保留原判讲评，追加手动核定记录（作答原文不改，改判信息独立成一条新档案）
            Map<String, Object> prevReview = new LinkedHashMap<>();
            Object prevAttemptId = curDs != null ? curDs.get("last_attempt_id") : null;
            Object prevVerdict = curDs != null ? curDs.get("state") : null;
            Object prevScore = null;
            if (prevAttemptId != null) {
                List<Map<String, Object>> prevRows = jdbc.queryForList("SELECT score, verdict, ai_review_json FROM studio_practice_attempt WHERE id=? AND uid=?", prevAttemptId, uid);
                if (!prevRows.isEmpty()) {
                    Map<String, Object> pr = prevRows.get(0);
                    prevVerdict = pr.get("verdict");
                    prevScore = pr.get("score");
                    prevReview = readJsonMap(pr.get("ai_review_json"));
                }
            }
            String manualHead = "手动核定：" + gotScore.stripTrailingZeros().toPlainString() + " / " + maxBd.stripTrailingZeros().toPlainString()
                    + " 分（" + ("OK".equals(state) ? "对（满分）" : "错（未满分）") + "；作答原文未改动）";
            String prevNote = firstNonBlank(prevReview.get("noteMd"), prevReview.get("comment"));
            noteMd = manualHead + (prevNote.isBlank() ? "" : "\n\n---\n\n**原判讲评留存：**\n\n" + prevNote);

            review = new LinkedHashMap<>(prevReview);
            review.put("score", gotScore);
            review.put("maxScore", maxBd);
            review.put("verdict", state);
            review.put("isOk", "OK".equals(state));
            review.put("manual", true);
            review.put("manualHead", manualHead);
            if (prevAttemptId != null) review.put("adjustOf", prevAttemptId);
            if (prevVerdict != null) review.put("originalVerdict", prevVerdict);
            if (prevScore != null) review.put("originalScore", prevScore);
            review.put("noteMd", noteMd);
            review.put("comment", noteMd);
        } else {
            String textOnly = stripImageMarkdown(ua).trim();
            boolean useAi = !"false".equals(String.valueOf(body.getOrDefault("useAi", "true")));
            boolean hasImages = !images.isEmpty();
            boolean isChoice = ChoiceAnswer.isChoiceType(q.getQType());
            boolean isFill = isFillType(q.getQType());
            review = new LinkedHashMap<>();

            if (isChoice && !hasImages) {
                // 选择题只判选项字母，不拆过程给分点
                String std = ChoiceAnswer.standardLetters(q.getAnswerMd(), q.getAnalysisMd());
                if (std.isEmpty() && !textOnly.isBlank()) {
                    throw new BizException("本题未登记明确的标准选项字母，请上传图片用 AI 判本题或手动核定分数");
                }
                boolean ok = ChoiceAnswer.matches(textOnly, q.getAnswerMd(), q.getAnalysisMd());
                gotScore = ok ? maxBd : BigDecimal.ZERO;
                state = ok ? "OK" : "WRONG";
                noteMd = ok ? "选项字母判定：对（与标准答案 " + std + " 一致）"
                        : "选项字母判定：错（你的答案：" + (textOnly.isBlank() ? "（空）" : ChoiceAnswer.userLetters(textOnly))
                        + "，标准答案：" + (std.isEmpty() ? q.getAnswerMd() : std) + "）";
                review.put("recognizedAnswer", ChoiceAnswer.userLetters(textOnly));
            } else if (isFill && !hasImages) {
                // 填空按空判分：ratio * 满分，只有满分才是四态「对」
                double ratio = studyService.gradeFill(body.get("userBlanks"), textOnly, q.getAnswerMd());
                gotScore = BigDecimal.valueOf(Math.round(Math.min(max, Math.max(0, ratio * max)) * 100.0) / 100.0);
                state = gotScore.compareTo(maxBd) >= 0 ? "OK" : "WRONG";
                noteMd = "填空按空判分（对=满分，未满分即错）：正确比例 " + Math.round(ratio * 100) + "%，得分 "
                        + gotScore.stripTrailingZeros().toPlainString() + " / " + maxBd.stripTrailingZeros().toPlainString() + " 分\n\n你的作答："
                        + (textOnly.isBlank() ? "（空）" : textOnly) + "\n\n参考答案：" + (q.getAnswerMd() == null ? "" : q.getAnswerMd());
                review.put("fillRatio", ratio);
            } else if (!isChoice && !isFill && !useAi && !hasImages) {
                throw new BizException("主观题离线模式不估分，请点击「AI 判本题」或在题卡内手动核定分数");
            } else if (hasImages && (isChoice || isFill) && textOnly.isBlank()) {
                Map<String, Object> ai = aiService.gradeDrillImages(q, images, ua);
                review.putAll(ai);
                if (isChoice) {
                    // AI 只负责识别选项字母，程序用 ChoiceAnswer 判分；识别不出字母时抛 BizException 不记分
                    gotScore = BigDecimal.valueOf(gradeImageChoiceScore(ai.get("recognizedAnswer"), q.getAnswerMd(), q.getAnalysisMd(), max));
                    state = gotScore.compareTo(maxBd) >= 0 ? "OK" : "WRONG";
                    String letters = ChoiceAnswer.userLetters(String.valueOf(ai.get("recognizedAnswer")));
                    String std = ChoiceAnswer.standardLetters(q.getAnswerMd(), q.getAnalysisMd());
                    review.put("recognizedAnswer", letters);
                    String note = "图片选项字母判定：识别为 " + letters + "，标准答案 " + std
                            + ("OK".equals(state) ? "，对（满分）" : "，错（0 分）") + "（AI 仅识别字母，程序判分）";
                    review.put("noteMd", note);
                    review.put("comment", note);
                } else {
                    double s = ai.get("score") instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(ai.get("score")));
                    gotScore = BigDecimal.valueOf(Math.round(Math.max(0, Math.min(max, s)) * 100.0) / 100.0);
                    state = gotScore.compareTo(maxBd) >= 0 ? "OK" : "WRONG";
                }
            } else if (hasImages && isChoice && !textOnly.isBlank()) {
                boolean ok = ChoiceAnswer.matches(textOnly, q.getAnswerMd(), q.getAnalysisMd());
                gotScore = ok ? maxBd : BigDecimal.ZERO;
                state = ok ? "OK" : "WRONG";
                noteMd = ok ? "选项字母判定：对" : "选项字母判定：错（只判选项字母）";
                review.put("recognizedAnswer", ChoiceAnswer.userLetters(textOnly));
            } else {
                Map<String, Object> ai = aiService.gradeSubjective(q, textOnly, studyService.isEnglish(q), images);
                review.putAll(ai);
                double s = ai.get("score") instanceof Number n ? n.doubleValue() : 0;
                gotScore = BigDecimal.valueOf(Math.round(Math.max(0, Math.min(max, s)) * 100.0) / 100.0);
                state = gotScore.compareTo(maxBd) >= 0 ? "OK" : "WRONG";
            }

            if (!notBlank(review.get("noteMd"))) {
                review.put("score", gotScore);
                review.put("maxScore", maxBd);
                review.put("verdict", state);
                review.put("isOk", "OK".equals(state));
                noteMd = notBlank(review.get("comment")) && !isChoice
                        ? String.valueOf(review.get("comment"))
                        : StudySessionService.composeSubjectiveNote(review);
            } else {
                noteMd = String.valueOf(review.get("noteMd"));
            }
            if (noteMd == null || noteMd.isBlank()) noteMd = "本次复现判分为" + ("OK".equals(state) ? "对" : "错") + "。";
            review.put("score", gotScore);
            review.put("maxScore", maxBd);
            review.put("verdict", state);
            review.put("isOk", "OK".equals(state));
            review.put("noteMd", noteMd);
            review.put("comment", firstNonBlank(review.get("comment"), noteMd));
        }

        final String finalState = state;
        final BigDecimal finalGot = gotScore;
        final String finalNote = noteMd;
        final Map<String, Object> finalReview = review;
        final String finalUa = ua;
        final List<String> finalImages = images;
        final Long finalViewId = viewId;
        final BigDecimal finalMax = maxBd;
        String src = "VIEW".equals(sourceType) ? "DRILL_WRONG_VIEW" : "DRILL_WRONG";

        Map<String, Object> out = txTemplate.execute(tx -> {
            // 事务内行锁读取提交前的最新状态（AI 判分耗时较长，不能用在事务外读到的旧快照）
            jdbc.queryForList("SELECT state, last_attempt_id FROM studio_drill_state WHERE uid=? AND question_id=? FOR UPDATE", uid, questionId);

            String reviewJson = writeJson(finalReview);
            String imgJson = writeJson(finalImages);
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO studio_practice_attempt(uid, question_id, drill_view_id, scene, content_md, images_json, verdict, score, ai_review_json)
                        VALUES (?, ?, ?, 'DRILL', ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, uid);
                ps.setLong(2, questionId);
                if (finalViewId != null) ps.setLong(3, finalViewId); else ps.setNull(3, java.sql.Types.BIGINT);
                ps.setString(4, finalUa);
                ps.setString(5, imgJson);
                ps.setString(6, finalState);
                if (finalGot != null) ps.setBigDecimal(7, finalGot); else ps.setNull(7, java.sql.Types.DECIMAL);
                ps.setString(8, reviewJson);
                return ps;
            }, kh);
            long attemptId = Objects.requireNonNull(kh.getKey()).longValue();

            jdbc.update("""
                    INSERT INTO studio_drill_state(uid, question_id, state, last_attempt_id, draft_answer, draft_active, record_count, updated_at)
                    VALUES(?, ?, ?, ?, NULL, 0, 1, NOW(3))
                    ON DUPLICATE KEY UPDATE state=VALUES(state), last_attempt_id=VALUES(last_attempt_id),
                        draft_answer=NULL, draft_active=0, record_count=record_count+1, updated_at=NOW(3)
                    """, uid, questionId, finalState, attemptId);

            Map<String, Object> poolRes = poolService.onJudged(uid, questionId, "OK".equals(finalState), src, attemptId);

            Map<String, Object> res = progressPatch(questionId);
            res.put("poolInfo", poolRes);
            if (poolRes != null) {
                res.put("suppressedByManualOut", Boolean.TRUE.equals(poolRes.get("suppressedByManualOut")));
            }
            return res;
        });
        return Objects.requireNonNull(out);
    }

    /**
     * 撤回跳过：跳过不是作答、不占任何作答档案，撤回后直接回到「未复现」（可继续作答，草稿文字原样保留）；
     * 绝不回到历史里的旧对/错判定（否则会出现「跳过→撤回跳过→直接变对」的状态异常）。
     */
    public Map<String, Object> unskip(Long questionId) {
        String uid = CurrentUser.uid();
        guard.assertQuestionReadable(questionId);

        return Objects.requireNonNull(txTemplate.execute(tx -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT state FROM studio_drill_state WHERE uid=? AND question_id=? FOR UPDATE", uid, questionId);
            if (rows.isEmpty() || !"SKIP".equals(str(rows.get(0).get("state")))) {
                throw new BizException("该题当前不是「跳过」状态，无需撤回跳过");
            }
            jdbc.update("""
                    UPDATE studio_drill_state SET state='UNSEEN', last_attempt_id=NULL, draft_active=1,
                        draft_answer=COALESCE(draft_answer,''), updated_at=NOW(3)
                    WHERE uid=? AND question_id=?
                    """, uid, questionId);

            jdbc.update("""
                    INSERT INTO studio_drill_state_log(uid, question_id, action, before_state, before_attempt_id, after_attempt_id, detail)
                    VALUES(?, ?, 'UNSKIP', 'SKIP', NULL, NULL, '撤回跳过，回到未复现（可继续作答）')
                    """, uid, questionId);

            Map<String, Object> res = progressPatch(questionId);
            res.put("poolInfo", poolService.poolInfo(uid, questionId));
            res.put("unskipTo", "UNSEEN");
            return res;
        }));
    }

    /** 重置为未复现：清当前四态指向，不删历史作答档案，进入可写草稿模式。 */
    public Map<String, Object> resetLatestProjection(Long questionId) {
        String uid = CurrentUser.uid();
        guard.assertQuestionReadable(questionId);
        return Objects.requireNonNull(txTemplate.execute(tx -> {
            jdbc.update("INSERT IGNORE INTO studio_drill_state(uid, question_id, state, updated_at) VALUES(?,?,'UNSEEN',NOW(3))", uid, questionId);
            List<Map<String, Object>> cur = jdbc.queryForList("SELECT state, last_attempt_id FROM studio_drill_state WHERE uid=? AND question_id=? FOR UPDATE", uid, questionId);
            String bs = cur.isEmpty() ? "UNSEEN" : str(cur.get(0).get("state"));
            Long ba = !cur.isEmpty() && cur.get(0).get("last_attempt_id") != null ? num(cur.get(0).get("last_attempt_id")).longValue() : null;
            jdbc.update("""
                    UPDATE studio_drill_state SET state='UNSEEN', last_attempt_id=NULL, draft_answer='', draft_active=1, updated_at=NOW(3)
                    WHERE uid=? AND question_id=?
                    """, uid, questionId);
            jdbc.update("""
                    INSERT INTO studio_drill_state_log(uid, question_id, action, before_state, before_attempt_id, after_attempt_id, detail)
                    VALUES(?, ?, 'RESET_UNSEEN', ?, ?, NULL, '手动重置为未复现（历史留档保留）')
                    """, uid, questionId, bs, ba);
            Map<String, Object> res = progressPatch(questionId);
            res.put("poolInfo", poolService.poolInfo(uid, questionId));
            return res;
        }));
    }

    private Map<String, Object> progressPatch(Long questionId) {
        String uid = CurrentUser.uid();
        BigDecimal qMax = BigDecimal.TEN;
        try {
            BigDecimal m = jdbc.queryForObject("SELECT max_score FROM studio_question WHERE id=?", BigDecimal.class, questionId);
            if (m != null) qMax = m;
        } catch (Exception ignored) {}
        Map<String, Object> pr = progressRowFor(uid, questionId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("questionId", questionId);
        applyProgressToItem(m, pr, qMax);
        m.put("maxScore", qMax);
        return m;
    }

    private String lastAttemptContent(Map<String, Object> curDs) {
        if (curDs == null || curDs.get("last_attempt_id") == null) return "";
        List<String> list = jdbc.queryForList("SELECT content_md FROM studio_practice_attempt WHERE id=? AND uid=?",
                String.class, curDs.get("last_attempt_id"), CurrentUser.uid());
        return list.isEmpty() || list.get(0) == null ? "" : list.get(0);
    }

    private BigDecimal resolveMaxScore(Question q, Long viewId) {
        if (viewId != null) {
            List<BigDecimal> ms = jdbc.queryForList("SELECT max_score FROM studio_view_item WHERE view_id=? AND question_id=? AND max_score IS NOT NULL",
                    BigDecimal.class, viewId, q.getId());
            if (!ms.isEmpty() && ms.get(0) != null) return ms.get(0);
        }
        return q.getMaxScore() != null ? q.getMaxScore() : BigDecimal.TEN;
    }

    // ==================== 作答留档历史 ====================

    /** 每题作答历史：首刷与复现合并流水（复现抽屉与题卡历史页签同源）。 */
    public List<Map<String, Object>> attemptsOf(Long questionId) {
        return answerHistoryService.historyOf(CurrentUser.uid(), questionId, 200);
    }

    // ==================== PDF 报告（按当前范围或选中题目导出，无轮次） ====================

    public Map<String, Object> exportGlobalPdf(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        String st = normalizeSourceType(body != null ? (body.get("sourceType") != null ? String.valueOf(body.get("sourceType")) : null) : null);
        Long sourceId = body != null && body.get("sourceId") != null ? Long.parseLong(String.valueOf(body.get("sourceId"))) : null;
        String subject = body != null && notBlank(body.get("subject")) ? SubjectCodes.normalizeScopeFilter(String.valueOf(body.get("subject"))) : null;
        List<Long> restrictIds = null;
        if (body != null && body.get("questionIds") instanceof List<?> l) {
            restrictIds = l.stream().filter(Objects::nonNull).map(x -> Long.parseLong(String.valueOf(x))).collect(Collectors.toList());
        }
        if (st.equals("VIEW") && sourceId != null) {
            viewService.assertViewReadable(sourceId);
            if (!hasSealedFirst(uid, sourceId)) throw new BizException(403, "首刷未封存：请先完成并封存本卷首刷");
        }

        List<Map<String, Object>> items = loadScopeItemViews(uid, st, sourceId, subject, restrictIds);
        if (items.isEmpty()) throw new BizException("当前导出范围内没有题目");

        String sourceLabel = sourceLabelOf(st, sourceId);
        String subjName = subject != null ? subjectDictService.labelOf(uid, subject) : "多科目汇总";
        boolean isEngSubject = subject != null && subjectDictService.isEnglishSubject(uid, subject);
        String rangeLabel = (subject != null ? subjName + " · " : "") + sourceLabel
                + (restrictIds != null ? " · 选定 " + items.size() + " 题" : " · 全部范围");

        Map<String, Object> summary = summaryOfItems(items);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        String subjFolder = switch (subject == null ? "" : subject) {
            case SubjectCodes.CS408 -> "考研408";
            case SubjectCodes.MATH -> "考研数学";
            case SubjectCodes.DB -> "考研数据库";
            default -> isEngSubject ? "考研英语" : "考研通用";
        };
        File dir = new File(reportDir, subjFolder);
        if (!dir.exists() && !dir.mkdirs()) throw new BizException("无法创建报告目录：" + dir.getAbsolutePath());

        String baseName = "复现报告_" + subjName + "_" + safeFilePart(sourceLabel) + "_进度快照_" + stamp;
        File file = new File(dir, baseName + ".pdf");

        // 补齐 PDF 所需的题干/答案全文
        List<Long> qids = items.stream().map(x -> num(x.get("id")).longValue()).collect(Collectors.toList());
        String in = String.join(",", Collections.nCopies(qids.size(), "?"));
        Map<Long, Map<String, Object>> fullQ = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, stem_md, answer_md FROM studio_question WHERE id IN (" + in + ")", qids.toArray())) {
            fullQ.put(num(r.get("id")).longValue(), r);
        }
        List<Map<String, Object>> pdfRows = new ArrayList<>();
        for (Map<String, Object> it : items) {
            Long qid = num(it.get("id")).longValue();
            Map<String, Object> fq = fullQ.getOrDefault(qid, Map.of());
            Map<String, Object> row = new LinkedHashMap<>(it);
            row.put("label", it.get("label"));
            row.put("q_type", it.get("qType"));
            row.put("chapter_name", it.get("chapterName"));
            row.put("max_score", it.get("maxScore"));
            row.put("got_score", it.get("gotScore"));
            row.put("stem_md", fq.get("stem_md"));
            row.put("answer_md", fq.get("answer_md"));
            row.put("user_answer", it.get("userAnswer"));
            row.put("images_json", writeJson(it.get("images") instanceof List<?> ? it.get("images") : List.of()));
            row.put("note_md", it.get("noteMd"));
            row.put("review_json", writeJson(it.get("review")));
            pdfRows.add(row);
        }

        String html = buildDrillReportHtml(pdfRows, summary, rangeLabel);
        writePdf(html, file);

        String relPath = subjFolder + "/" + baseName + ".pdf";
        String relWeb = "/reports/" + subjFolder + "/" + baseName + ".pdf";
        final String kind = isEngSubject ? "english" : "grading";
        final String title = isEngSubject ? "英语错题复现批改报告" : "错题复现批改报告";
        final String scopeLabel = subjName + " · " + sourceLabel + " · 全局进度快照";
        final Map<String, Object> metaBase = Map.of("subjectCode", subject == null ? "" : subject, "sourceType", st,
                "sourceId", sourceId == null ? 0 : sourceId, "mode", "GLOBAL_PROGRESS", "count", items.size());
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO studio_report_file(uid, title, kind, rel_path, scope_label, meta_json) VALUES (?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, uid);
            ps.setString(2, title);
            ps.setString(3, kind);
            ps.setString(4, relPath);
            ps.setString(5, scopeLabel);
            ps.setString(6, writeJson(metaBase));
            return ps;
        }, kh);
        long reportFileId = Objects.requireNonNull(kh.getKey()).longValue();

        String downloadUrl = "/api/reports/" + reportFileId + "/download";
        Map<String, Object> meta = new LinkedHashMap<>(metaBase);
        meta.put("url", downloadUrl);
        meta.put("directUrl", relWeb);
        jdbc.update("UPDATE studio_report_file SET meta_json=? WHERE id=?", writeJson(meta), reportFileId);
        return Map.of("pdfUrl", downloadUrl, "count", items.size(), "relPath", relPath);
    }

    private String buildDrillReportHtml(List<Map<String, Object>> items, Map<String, Object> summary, String titleSub) {
        StringBuilder sb = new StringBuilder();
        sb.append("<html><head><meta charset='utf-8'/><style>")
                .append("body{font-family:ReportSong, serif; color:#22302e; font-size:12px; line-height:1.75; margin:0;}")
                .append("h1{font-family:ReportHei, sans-serif; font-size:20px; margin:0 0 8px; color:#173c3b;}")
                .append(".meta{font-size:12px; color:#445; background:#f3f7f7; padding:10px 14px; border:1px solid #d9e4e3; border-radius:6px; margin-bottom:14px;}")
                .append(".foot{font-size:11px; color:#667; margin:12px 0 18px;}")
                .append(".card{border:1px solid #d8e2e1; border-radius:6px; padding:12px 14px; margin-bottom:14px; page-break-inside:avoid;}")
                .append(".ch{font-family:ReportHei, sans-serif; font-size:13px; font-weight:bold; margin-bottom:6px;}")
                .append(".tag{display:inline-block; padding:1px 7px; border-radius:4px; font-size:11px; margin-left:6px;}")
                .append(".ok{background:#e6f5ee; color:#1a7a4c;} .bad{background:#fdecec; color:#c0392b;}")
                .append(".skip{background:#fff4e0; color:#b37700;} .muted{background:#eef1f3; color:#677;}")
                .append(".sec-title{font-weight:bold; margin:8px 0 3px; color:#173c3b; font-size:12px;}")
                .append("img{max-width:100%; max-height:420px; margin:4px 0; border:1px solid #eee;}")
                .append("pre{background:#f6f8f8; padding:8px; font-size:11px; white-space:pre-wrap;}")
                .append("</style></head><body>");
        sb.append("<h1>考研书斋 · 错题复现批改报告</h1>");
        sb.append("<div class='meta'>范围：").append(esc(titleSub))
                .append("<br/>口径：全局进度实时快照（每题一份全局四态，取当前最新提交存档，无轮次）")
                .append("<br/>生成时间：").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .append("<br/>题数：").append(summary.get("totalCount"))
                .append(" ｜ 四态：对 ").append(summary.get("okCount"))
                .append(" · 错 ").append(summary.get("wrongCount"))
                .append(" · 跳过 ").append(summary.get("skipCount"))
                .append(" · 未复现 ").append(summary.get("unseenCount"))
                .append("<br/>已判分题得分合计：").append(dec(summary.get("earnedScore")).toPlainString())
                .append(" / ").append(dec(summary.get("fullScore")).toPlainString()).append(" 分")
                .append("</div>");

        int seq = 0;
        for (Map<String, Object> it : items) {
            seq++;
            String state = str(it.get("state"));
            String stateLabel = switch (state) {
                case "OK" -> "对"; case "WRONG" -> "错"; case "SKIP" -> "跳过"; default -> "未复现";
            };
            String cls = switch (state) {
                case "OK" -> "ok"; case "WRONG" -> "bad"; case "SKIP" -> "skip"; default -> "muted";
            };
            sb.append("<div class='card'>");
            sb.append("<div class='ch'>").append(seq).append(". ").append(esc(str(it.get("label"))))
                    .append(" ｜ ").append(esc(str(it.get("q_type"))))
                    .append(" ｜ ").append(esc(str(it.get("chapter_name"))))
                    .append("<span class='tag ").append(cls).append("'>").append(stateLabel).append("</span>");
            if (it.get("got_score") != null) {
                sb.append(" <span class='tag muted'>得分 ").append(dec(it.get("got_score")).toPlainString()).append(" / ")
                        .append(dec(it.get("max_score")).toPlainString()).append("</span>");
            }
            sb.append("</div>");
            sb.append("<div class='sec-title'>题干</div>").append(localizeImgSrc(MarkdownHtml.toHtmlSafe(str(it.get("stem_md")))));

            String ua = str(it.get("user_answer"));
            List<String> images = extractImages(it.get("images_json"), ua);
            String uaText = stripImageMarkdown(ua).trim();
            sb.append("<div class='sec-title'>已提交作答存档</div>");
            if ("UNSEEN".equals(state)) sb.append("<div style='color:#888'>（当前未复现，无有效提交存档）</div>");
            else if ("SKIP".equals(state)) sb.append("<div style='color:#888'>（本题已跳过：跳过不算作答，不写作答历史）</div>");
            else if (uaText.isEmpty() && images.isEmpty()) sb.append("<div style='color:#888'>（本次提交无文字作答）</div>");
            else {
                if (!uaText.isEmpty()) sb.append(MarkdownHtml.toHtmlSafe(uaText));
                for (String u : images) {
                    String local = toLocalFileUri(u);
                    if (local != null) sb.append("<div><img src='").append(local).append("'/></div>");
                }
            }

            String note = str(it.get("note_md"));
            if (note.isBlank()) {
                Map<String, Object> rev = readJsonMap(it.get("review_json"));
                note = firstNonBlank(rev.get("noteMd"), rev.get("comment"));
            }
            if (!note.isBlank() && !"UNSEEN".equals(state) && !"SKIP".equals(state)) {
                sb.append("<div class='sec-title'>复现讲评</div>").append(MarkdownHtml.toHtmlSafe(note));
            }
            if ("OK".equals(state) || "WRONG".equals(state)) {
                sb.append("<div class='sec-title'>参考答案</div>").append(MarkdownHtml.toHtmlSafe(str(it.get("answer_md"))));
            }
            sb.append("</div>");
        }
        sb.append("<div class='foot'>复现说明：四态「对」=得满分，未满分即「错」；选择题只判选项字母，填空题按空判分。每次提交均独立写入作答历史、作答原文锁定不可更改；重新作答只暂时清空作答框，提交前四态不变；跳过不算作答、不写作答历史，撤回跳过回到未复现。判对不自动移出错题池；手动移出池的题目再答错不会自动拉回。</div>");
        sb.append("</body></html>");
        return sb.toString();
    }

    private void writePdf(String html, File file) {
        try {
            File song = new File("C:/Windows/Fonts/STSONG.TTF");
            if (!song.exists()) song = new File("C:/Windows/Fonts/Deng.ttf");
            File hei = new File("C:/Windows/Fonts/simhei.ttf");
            if (!hei.exists()) hei = song;
            try (FileOutputStream fos = new FileOutputStream(file)) {
                PdfRendererBuilder builder = new PdfRendererBuilder();
                if (song.exists()) builder.useFont(song, "ReportSong");
                if (hei.exists()) builder.useFont(hei, "ReportHei");
                builder.withHtmlContent(html, null);
                builder.toStream(fos);
                builder.run();
            }
        } catch (Exception e) {
            throw new BizException("PDF 报告生成失败：" + e.getMessage());
        }
    }

    // ==================== 内部工具与队列解析 ====================

    private Map<String, Object> summaryOfItems(List<Map<String, Object>> items) {
        int ok = 0, wrong = 0, skip = 0, unseen = 0;
        BigDecimal earned = BigDecimal.ZERO, gradedFull = BigDecimal.ZERO;
        for (Map<String, Object> it : items) {
            String st = str(it.get("state"));
            if ("OK".equals(st)) ok++;
            else if ("WRONG".equals(st)) wrong++;
            else if ("SKIP".equals(st)) skip++;
            else unseen++;
            if ("OK".equals(st) || "WRONG".equals(st)) {
                if (it.get("gotScore") != null) earned = earned.add(dec(it.get("gotScore")));
                if (it.get("maxScore") != null) gradedFull = gradedFull.add(dec(it.get("maxScore")));
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalCount", items.size());
        m.put("okCount", ok);
        m.put("wrongCount", wrong);
        m.put("skipCount", skip);
        m.put("unseenCount", unseen);
        // 已复现 = 判过对/错；跳过是「先放一放」不算已复现，单列一格
        m.put("handledCount", ok + wrong);
        m.put("gradedCount", ok + wrong);
        m.put("earnedScore", earned);
        m.put("fullScore", gradedFull);
        return m;
    }

    private Map<String, Object> emptySummary() {
        return summaryOfItems(List.of());
    }

    private boolean hasSealedFirst(String uid, Long viewId) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_session WHERE uid=? AND view_id=? AND kind='FIRST' AND sealed=1",
                Integer.class, uid, viewId);
        return c != null && c > 0;
    }

    private String normalizeSourceType(String st) {
        if (st == null || st.isBlank()) return "POOL";
        String u = st.trim().toUpperCase(Locale.ROOT);
        if (!SOURCE_TYPES.contains(u)) throw new BizException("不支持的复现来源类型：" + st);
        return u;
    }

    private Long requireSourceId(String st, Long sourceId) {
        if (sourceId == null) {
            if ("BANK".equals(st)) throw new BizException("请先选择题库");
            if ("VIEW".equals(st)) throw new BizException("请先指定研习卷");
            throw new BizException("请指定复现来源");
        }
        return sourceId;
    }

    /** 来源选题范围（题库/研习卷与错题池取交集），只决定「选哪些题进来刷」，不隔离四态。 */
    private LinkedHashMap<Long, BigDecimal> resolveQueueNoSubject(String uid, String st, Long sourceId) {
        LinkedHashMap<Long, BigDecimal> out = new LinkedHashMap<>();
        if (st.equals("POOL")) {
            for (Long qid : poolService.activeQuestionIds(uid)) out.put(qid, null);
            return out;
        }
        Set<Long> poolSet = poolService.activeQuestionIdSet(uid);
        if (st.equals("VIEW")) {
            Long vid = requireSourceId(st, sourceId);
            viewService.assertViewReadable(vid);
            Map<Long, BigDecimal> overrides = new HashMap<>();
            jdbc.query("SELECT question_id, max_score FROM studio_view_item WHERE view_id=?", rs -> {
                while (rs.next()) {
                    if (rs.getBigDecimal(2) != null) overrides.put(rs.getLong(1), rs.getBigDecimal(2));
                }
                return null;
            }, vid);
            for (Long qid : viewService.resolveQuestionIds(vid)) {
                if (poolSet.contains(qid)) out.put(qid, overrides.get(qid));
            }
            return out;
        }
        Long bid = requireSourceId(st, sourceId);
        for (Long qid : bankService.resolveMemberIds(bid, uid)) {
            if (poolSet.contains(qid)) out.put(qid, null);
        }
        return out;
    }

    private Map<Long, String> subjectMap(Collection<Long> qids) {
        if (qids == null || qids.isEmpty()) return Map.of();
        List<Long> list = new ArrayList<>(qids);
        String in = String.join(",", Collections.nCopies(list.size(), "?"));
        Map<Long, String> m = new HashMap<>();
        jdbc.query("SELECT id, subject_code FROM studio_question WHERE id IN (" + in + ")",
                rs -> { while (rs.next()) { m.put(rs.getLong(1), rs.getString(2)); } return null; }, list.toArray());
        return m;
    }

    private Map<Long, List<String>> bankNamesFor(String uid, List<Long> qids) {
        Map<Long, List<String>> out = new HashMap<>();
        if (uid == null || qids == null || qids.isEmpty()) return out;
        String in = String.join(",", Collections.nCopies(qids.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(uid);
        args.addAll(qids);
        jdbc.query("SELECT bi.question_id, b.name FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id " +
                        "WHERE b.uid=? AND b.kind <> 'WRONG' AND bi.question_id IN (" + in + ") ORDER BY b.id",
                rs -> {
                    while (rs.next()) out.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getString(2));
                    return null;
                }, args.toArray());
        return out;
    }

    private Map<Long, List<Map<String, Object>>> tagsFor(List<Long> qids) {
        Map<Long, List<Map<String, Object>>> out = new HashMap<>();
        if (qids.isEmpty()) return out;
        String in = String.join(",", Collections.nCopies(qids.size(), "?"));
        List<Object> tagArgs = new ArrayList<>();
        tagArgs.add(com.kaoyan.studio.common.CurrentUser.uidOrNull() == null ? "" : com.kaoyan.studio.common.CurrentUser.uidOrNull());
        tagArgs.addAll(qids);
        jdbc.query("SELECT qt.question_id, t.id, t.name, c.color FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id AND t.uid=qt.uid JOIN studio_tag_category c ON c.id=t.category_id WHERE qt.uid=? AND qt.question_id IN (" + in + ") ORDER BY c.sort_order, t.id",
                rs -> {
                    while (rs.next()) {
                        long qid = rs.getLong(1);
                        out.computeIfAbsent(qid, k -> new ArrayList<>()).add(Map.of("id", rs.getLong(2), "name", rs.getString(3), "color", rs.getString(4)));
                    }
                    return null;
                }, tagArgs.toArray());
        return out;
    }

    private String sourceLabelOf(String st, Long sourceId) {
        if (st.equals("POOL")) return "错题池";
        if (st.equals("VIEW")) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT name FROM studio_view_def WHERE id=?", sourceId);
            return rows.isEmpty() ? ("研习卷 #" + sourceId) : str(rows.get(0).get("name"));
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT name FROM studio_bank WHERE id=?", sourceId);
        return rows.isEmpty() ? ("题库 #" + sourceId) : str(rows.get(0).get("name"));
    }

    public static String subjectShortName(String code) {
        return switch (code == null ? "" : code) {
            case SubjectCodes.CS408 -> "考研408";
            case SubjectCodes.MATH -> "考研数学";
            case SubjectCodes.ENGLISH -> "考研英语";
            case SubjectCodes.DB -> "考研数据库";
            default -> code == null ? "" : code;
        };
    }

    private boolean isFillType(String qType) {
        return qType != null && qType.toLowerCase(Locale.ROOT).contains("fill");
    }

    private static String stripImageMarkdown(String md) {
        if (md == null) return "";
        return IMG_MD.matcher(md).replaceAll(" ").replaceAll("[ \\t]{2,}", " ").trim();
    }

    private String toLocalFileUri(String url) {
        if (url == null || url.isBlank() || url.startsWith("data:")) return null;
        try {
            if (url.startsWith("file:")) return url;
            String path = url;
            int idx = path.indexOf("/uploads/");
            if (idx >= 0) path = path.substring(idx + "/uploads/".length());
            else return url.startsWith("http://") || url.startsWith("https://") ? url : null;
            int qm = path.indexOf('?'); if (qm >= 0) path = path.substring(0, qm);
            File f = new File(uploadDir, path);
            if (!f.exists()) return null;
            return f.toURI().toString();
        } catch (Exception e) {
            return null;
        }
    }

    private String localizeImgSrc(String html) {
        if (html == null) return "";
        java.util.regex.Matcher m = Pattern.compile("src=\"(/uploads/[^\"]+)\"").matcher(html);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String uri = toLocalFileUri(m.group(1));
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement("src=\"" + (uri != null ? uri : m.group(1)) + "\""));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public static List<String> extractImages(Object imagesJson, String contentMd) {
        Set<String> urls = new LinkedHashSet<>();
        if (imagesJson != null) {
            try {
                String s = String.valueOf(imagesJson).trim();
                if (s.startsWith("[")) {
                    List<Object> arr = new ObjectMapper().readValue(s, List.class);
                    for (Object o : arr) if (o != null && !String.valueOf(o).isBlank()) urls.add(String.valueOf(o));
                }
            } catch (Exception ignored) {}
        }
        if (contentMd != null) {
            java.util.regex.Matcher m = IMG_MD.matcher(contentMd);
            while (m.find()) urls.add(m.group(1));
        }
        return new ArrayList<>(urls);
    }

    private Map<String, Object> readJsonMap(Object json) {
        if (json == null || String.valueOf(json).isBlank()) return new LinkedHashMap<>();
        try { return objectMapper.readValue(String.valueOf(json), new TypeReference<Map<String, Object>>() {}); }
        catch (Exception e) { return new LinkedHashMap<>(Map.of("comment", String.valueOf(json))); }
    }

    private String writeJson(Object v) {
        try { return objectMapper.writeValueAsString(v); }
        catch (Exception e) { return "{}"; }
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String safeFilePart(String s) {
        String clean = (s == null ? "" : s).replaceAll("[\\\\/:*?\"<>|\\r\\n]", "").trim();
        if (clean.length() > 40) clean = clean.substring(0, 40);
        return clean.isBlank() ? "复现" : clean;
    }

    private static Long parseLongOrNull(String s) {
        if (s == null || s.isBlank()) return null;
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return null; }
    }

    private static String formatTime(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp ts) return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(ts);
        return String.valueOf(o).replace('T', ' ');
    }

    private static String firstNonBlank(Object... vals) {
        for (Object v : vals) if (notBlank(v)) return String.valueOf(v);
        return "";
    }

    /** 纯图片选择题判分：只按识别出的选项字母用 ChoiceAnswer 判分，绝不采信模型 verdict；无有效字母或标准字母时抛错。 */
    static double gradeImageChoiceScore(Object recognizedAnswer, String answerMd, String analysisMd, double maxScore) {
        String letters = ChoiceAnswer.userLetters(recognizedAnswer == null ? null : String.valueOf(recognizedAnswer));
        if (letters.isEmpty()) {
            throw new BizException("未能从作答图片中识别出有效选项字母，本题未记分，请重新拍摄清晰图片或手动核定分数");
        }
        String std = ChoiceAnswer.standardLetters(answerMd, analysisMd);
        if (std.isEmpty()) {
            throw new BizException("本题未登记明确的标准选项字母，请手动核定分数");
        }
        return ChoiceAnswer.matches(letters, answerMd, analysisMd) ? maxScore : 0.0;
    }

    private static boolean notBlank(Object v) {
        return v != null && !String.valueOf(v).trim().isEmpty() && !"null".equalsIgnoreCase(String.valueOf(v));
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    private static Number num(Object o) {
        if (o instanceof Number n) return n;
        if (o instanceof Boolean b) return b ? 1 : 0;
        if (o != null) {
            try { return Double.parseDouble(String.valueOf(o)); } catch (Exception ignored) {}
        }
        return 0;
    }

    private static BigDecimal dec(Object o) {
        if (o == null) return BigDecimal.ZERO;
        if (o instanceof BigDecimal b) return b;
        if (o instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        try { return new BigDecimal(String.valueOf(o)); } catch (Exception e) { return BigDecimal.ZERO; }
    }
}

