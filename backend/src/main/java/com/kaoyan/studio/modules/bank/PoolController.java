package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.text.SimpleDateFormat;
import java.sql.Timestamp;
import java.util.*;

/**
 * 错题池管理模块接口（/pool）：按科目（subject_code）管理池成员、查看四态、区分手动移出。
 */
@RestController
public class PoolController {
    private final JdbcTemplate jdbc;
    private final PoolService poolService;
    private final OwnershipGuard guard;
    private final SubjectDictService dictService;

    public PoolController(JdbcTemplate jdbc, PoolService poolService, OwnershipGuard guard, SubjectDictService dictService) {
        this.jdbc = jdbc;
        this.poolService = poolService;
        this.guard = guard;
        this.dictService = dictService;
    }

    /** 错题池只展示当前账号真正可读的题目：手动移出后若题目本身已不可读（如私有题/未挂载题），不能出现在列表中导致点开 403。 */
    private OwnershipGuard.SqlCondition readableCond() {
        return guard.readableQuestionsCondition("q");
    }

    @GetMapping("/api/pool/summary")
    public ApiResult<Map<String, Object>> summary(@RequestParam(required = false) String scope) {
        String uid = CurrentUser.uid();
        String subject = SubjectCodes.normalizeScopeFilter(scope);
        boolean hasSub = SubjectCodes.isValidCode(subject);
        String subCond = hasSub ? " AND q.subject_code=?" : "";
        OwnershipGuard.SqlCondition rc = readableCond();
        // 占位符顺序：p.uid → 可读条件内部 ? → subCond 科目 ?
        List<Object> baseArgList = new ArrayList<>();
        baseArgList.add(uid);
        baseArgList.addAll(rc.args());
        if (hasSub) baseArgList.add(subject);
        Object[] args = baseArgList.toArray();

        Long inPool = jdbc.queryForObject("SELECT COUNT(*) FROM studio_wrong_pool_item p JOIN studio_question q ON q.id=p.question_id WHERE p.uid=? AND p.status='IN' AND " + rc.sql() + subCond, Long.class, args);
        Long manualOut = jdbc.queryForObject("SELECT COUNT(*) FROM studio_wrong_pool_item p JOIN studio_question q ON q.id=p.question_id WHERE p.uid=? AND p.status='OUT' AND " + rc.sql() + subCond, Long.class, args);

        Map<String, Integer> stateCnt = new LinkedHashMap<>();
        for (String s : List.of("UNSEEN", "OK", "WRONG", "SKIP")) stateCnt.put(s, 0);
        jdbc.query("""
                SELECT COALESCE(d.state, 'UNSEEN') AS st, COUNT(*) AS c
                FROM studio_wrong_pool_item p
                JOIN studio_question q ON q.id = p.question_id
                LEFT JOIN studio_drill_state d ON d.uid = p.uid AND d.question_id = p.question_id
                WHERE p.uid=? AND p.status='IN' AND
                """ + rc.sql() + subCond + " GROUP BY COALESCE(d.state, 'UNSEEN')",
                rs -> { while (rs.next()) { stateCnt.put(rs.getString(1), rs.getInt(2)); } return null; }, args);

        List<Map<String, Object>> bySubject = new ArrayList<>();
        LinkedHashSet<String> codes = new LinkedHashSet<>(dictService.codesOf(uid));
        codes.addAll(jdbc.queryForList("SELECT DISTINCT q.subject_code FROM studio_wrong_pool_item p JOIN studio_question q ON q.id=p.question_id WHERE p.uid=? AND p.status='IN' AND q.subject_code IS NOT NULL", String.class, uid));
        for (String code : codes) {
            if (!SubjectCodes.isValidCode(code)) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            // 占位符顺序：p.uid → q.subject_code → 可读条件内部 ?
            List<Object> subArgs = new ArrayList<>(List.of(uid, code));
            subArgs.addAll(rc.args());
            Long cIn = jdbc.queryForObject("SELECT COUNT(*) FROM studio_wrong_pool_item p JOIN studio_question q ON q.id=p.question_id WHERE p.uid=? AND p.status='IN' AND q.subject_code=? AND " + rc.sql(), Long.class, subArgs.toArray());
            Long cOut = jdbc.queryForObject("SELECT COUNT(*) FROM studio_wrong_pool_item p JOIN studio_question q ON q.id=p.question_id WHERE p.uid=? AND p.status='OUT' AND q.subject_code=? AND " + rc.sql(), Long.class, subArgs.toArray());
            m.put("subjectCode", code);
            m.put("subjectName", dictService.labelOf(uid, code));
            m.put("inPool", cIn);
            m.put("manualOut", cOut);
            bySubject.add(m);
        }
        // 科目为 NULL 的题目兜底展示（不计入科目分类页时仍可在全部查看）
        List<Object> nullSubArgs = new ArrayList<>(List.of(uid));
        nullSubArgs.addAll(rc.args());
        Long nullSub = jdbc.queryForObject("SELECT COUNT(*) FROM studio_wrong_pool_item p JOIN studio_question q ON q.id=p.question_id WHERE p.uid=? AND p.status='IN' AND q.subject_code IS NULL AND " + rc.sql(), Long.class, nullSubArgs.toArray());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("inPool", inPool);
        out.put("manualOut", manualOut);
        out.put("fourState", stateCnt);
        out.put("bySubject", bySubject);
        out.put("nullSubjectInPool", nullSub);
        return ApiResult.ok(out);
    }

    @GetMapping("/api/pool/items")
    public ApiResult<Map<String, Object>> items(@RequestParam(required = false) String scope,
                                               @RequestParam(required = false, defaultValue = "IN") String status,
                                               @RequestParam(required = false) String state,
                                               @RequestParam(required = false) String kw,
                                               @RequestParam(required = false, defaultValue = "1") int page,
                                               @RequestParam(required = false, defaultValue = "30") int size) {
        String uid = CurrentUser.uid();
        List<Object> args = new ArrayList<>();
        OwnershipGuard.SqlCondition rc = readableCond();
        StringBuilder where = new StringBuilder(" WHERE p.uid=? AND ").append(rc.sql());
        args.add(uid);
        args.addAll(rc.args());
        String subject = SubjectCodes.normalizeScopeFilter(scope);
        if (SubjectCodes.isValidCode(subject)) {
            where.append(" AND q.subject_code=?"); args.add(subject);
        }
        String stFilter = status == null ? "IN" : status.toUpperCase();
        if ("IN".equals(stFilter) || "OUT".equals(stFilter)) {
            where.append(" AND p.status=?"); args.add(stFilter);
        }
        if (state != null && List.of("UNSEEN", "OK", "WRONG", "SKIP").contains(state)) {
            where.append(" AND COALESCE(d.state,'UNSEEN')=?"); args.add(state);
        }
        if (kw != null && !kw.trim().isBlank()) {
            String k = "%" + kw.trim().replace("%", "").replace("_", "") + "%";
            where.append(" AND (q.qid LIKE ? OR q.stem_md LIKE ? OR q.chapter_name LIKE ? OR m.chapter_override LIKE ?)");
            args.add(k); args.add(k); args.add(k); args.add(k);
        }
        Long total = jdbc.queryForObject("""
                SELECT COUNT(*) FROM studio_wrong_pool_item p
                JOIN studio_question q ON q.id=p.question_id
                LEFT JOIN studio_question_user_meta m ON m.uid=p.uid AND m.question_id=p.question_id
                LEFT JOIN studio_drill_state d ON d.uid=p.uid AND d.question_id=p.question_id
                """ + where, Long.class, args.toArray());

        int pg = Math.max(1, page);
        int sz = Math.max(1, Math.min(100, size));
        List<Object> pArgs = new ArrayList<>(args);
        pArgs.add(sz); pArgs.add((pg - 1) * sz);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT p.question_id, p.status AS pool_status, p.source, p.wrong_count, p.last_wrong_at, p.added_at,
                       q.qid, q.q_type, q.sub_no, q.subject_code, q.book_name, q.max_score, q.chapter_name, q.stem_md,
                       m.chapter_override, m.starred, COALESCE(d.state, 'UNSEEN') AS last_drill_state
                FROM studio_wrong_pool_item p
                JOIN studio_question q ON q.id=p.question_id
                LEFT JOIN studio_question_user_meta m ON m.uid=p.uid AND m.question_id=p.question_id
                LEFT JOIN studio_drill_state d ON d.uid=p.uid AND d.question_id=p.question_id
                """ + where + " ORDER BY p.status='OUT', p.updated_at DESC, p.question_id DESC LIMIT ? OFFSET ?", pArgs.toArray());

        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("question_id"));
            m.put("questionId", r.get("question_id"));
            m.put("qid", r.get("qid"));
            m.put("qType", r.get("q_type"));
            m.put("subNo", r.get("sub_no"));
            m.put("subjectCode", r.get("subject_code"));
            m.put("bookName", r.get("book_name"));
            m.put("maxScore", r.get("max_score"));
            m.put("chapterName", r.get("chapter_override") != null && !String.valueOf(r.get("chapter_override")).isBlank()
                    ? r.get("chapter_override") : r.get("chapter_name"));
            String stem = String.valueOf(r.get("stem_md") == null ? "" : r.get("stem_md"))
                    .replaceAll("!\\[[^\\]]*\\]\\s*\\([^)]+\\)", " ").replaceAll("\\s+", " ").trim();
            m.put("stemBrief", stem.length() > 90 ? stem.substring(0, 90) : stem);
            m.put("inPool", "IN".equals(r.get("pool_status")));
            m.put("poolStatus", r.get("pool_status"));
            m.put("source", r.get("source"));
            m.put("wrongCount", r.get("wrong_count"));
            m.put("lastWrongAt", fmt(r.get("last_wrong_at")));
            m.put("addedAt", fmt(r.get("added_at")));
            m.put("starred", r.get("starred") instanceof Number n && n.intValue() == 1);
            m.put("drillState", r.get("last_drill_state"));
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("page", pg);
        out.put("size", sz);
        out.put("list", list);
        return ApiResult.ok(out);
    }

    private static String fmt(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp ts) return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(ts);
        return String.valueOf(o).replace('T', ' ');
    }
}
