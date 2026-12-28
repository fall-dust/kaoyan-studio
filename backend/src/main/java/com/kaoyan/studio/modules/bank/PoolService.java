package com.kaoyan.studio.modules.bank;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 错题池成员唯一事实服务（V28）：
 * - 唯一事实表 studio_wrong_pool_item：status='IN' 在池 / 'OUT' 手动移出。
 * - 同步镜像旧 studio_question_user_meta（in_pool, pool_manual_out），保证老视图与题卡读取一致：
 *   在池 -> (in_pool=1, pool_manual_out=0)；手动移出 -> (in_pool=0, pool_manual_out=1)。
 * - 规则①：手动移出（OUT）的题后续判错不自动拉回，但返回 suppressedByManualOut=true 供前端提示并提供一键放回。
 * - 规则②：判对（满分）绝不自动把题移出错题池；只有用户显式移出/题库移除才会移出。
 */
@Service
public class PoolService {
    public static final String STATUS_IN = "IN";
    public static final String STATUS_OUT = "OUT";

    private final JdbcTemplate jdbc;

    public PoolService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Long> activeQuestionIds(String uid) {
        if (uid == null || uid.isBlank()) return List.of();
        return jdbc.queryForList(
                "SELECT question_id FROM studio_wrong_pool_item WHERE uid=? AND status='IN' ORDER BY added_at, question_id",
                Long.class, uid);
    }

    public Set<Long> activeQuestionIdSet(String uid) {
        return new HashSet<>(activeQuestionIds(uid));
    }

    public List<Long> activeQuestionIds(String uid, String subjectCode) {
        if (uid == null || uid.isBlank()) return List.of();
        String scope = SubjectCodes.normalizeScopeFilter(subjectCode);
        if (scope == null || !SubjectCodes.isValidCode(scope)) return List.of();
        return jdbc.queryForList("""
                SELECT p.question_id
                FROM studio_wrong_pool_item p
                JOIN studio_question q ON q.id = p.question_id
                WHERE p.uid=? AND p.status='IN' AND q.subject_code=?
                ORDER BY p.added_at, p.question_id
                """, Long.class, uid, scope);
    }

    public Map<Long, String> statusMap(String uid, Collection<Long> qids) {
        if (uid == null || uid.isBlank() || qids == null || qids.isEmpty()) return Map.of();
        List<Long> list = qids.stream().filter(Objects::nonNull).distinct().toList();
        if (list.isEmpty()) return Map.of();
        String in = String.join(",", Collections.nCopies(list.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(uid);
        args.addAll(list);
        Map<Long, String> map = new HashMap<>();
        jdbc.query("SELECT question_id, status FROM studio_wrong_pool_item WHERE uid=? AND question_id IN (" + in + ")",
                rs -> { while (rs.next()) { map.put(rs.getLong(1), rs.getString(2)); } return null; }, args.toArray());
        return map;
    }

    public Set<Long> activeQuestionIdsFromAny(String uid, Collection<Long> qids) {
        Set<Long> out = new HashSet<>();
        statusMap(uid, qids).forEach((k, v) -> { if (STATUS_IN.equals(v)) out.add(k); });
        return out;
    }

    public Map<String, Object> poolInfo(String uid, Long questionId) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("inPool", false);
        info.put("poolStatus", null);
        info.put("manualOut", false);
        info.put("source", null);
        info.put("wrongCount", 0);
        info.put("lastWrongAt", null);
        if (uid == null || questionId == null) return info;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status, source, wrong_count, last_wrong_at FROM studio_wrong_pool_item WHERE uid=? AND question_id=?",
                uid, questionId);
        if (!rows.isEmpty()) {
            Map<String, Object> r = rows.get(0);
            boolean inPool = STATUS_IN.equals(r.get("status"));
            info.put("inPool", inPool);
            info.put("poolStatus", r.get("status"));
            info.put("manualOut", !inPool);
            info.put("source", r.get("source"));
            info.put("wrongCount", r.get("wrong_count"));
            info.put("lastWrongAt", r.get("last_wrong_at"));
        } else {
            // 兼容极少数尚未同步的 meta.pool_manual_out=1
            List<Map<String, Object>> meta = jdbc.queryForList(
                    "SELECT pool_manual_out FROM studio_question_user_meta WHERE uid=? AND question_id=?", uid, questionId);
            if (!meta.isEmpty() && toInt(meta.get(0).get("pool_manual_out")) == 1) {
                info.put("poolStatus", STATUS_OUT);
                info.put("manualOut", true);
            }
        }
        return info;
    }

    public boolean isInPool(String uid, Long questionId) {
        return Boolean.TRUE.equals(poolInfo(uid, questionId).get("inPool"));
    }

    /** 手动加入或一键放回：清掉 OUT 状态，入池。 */
    @Transactional
    public void manualIn(String uid, Collection<Long> qids) {
        List<Long> list = cleanIds(qids);
        if (uid == null || list.isEmpty()) return;
        String placeholders = String.join(",", Collections.nCopies(list.size(), "?"));
        for (Long qid : list) {
            jdbc.update("""
                    INSERT INTO studio_wrong_pool_item(uid, question_id, status, source)
                    VALUES (?, ?, 'IN', 'MANUAL')
                    ON DUPLICATE KEY UPDATE status='IN',
                        source=IF(status='OUT', 'MANUAL_RESTORE', source),
                        updated_at=NOW(3)
                    """, uid, qid);
        }
        mirrorMeta(uid, list, 1, 0);
        // 同时补入该用户默认错题库的手工挂载行，保证快照/关联展示一致（检索仍只认 PoolService）
        List<Map<String, Object>> banks = jdbc.queryForList(
                "SELECT id FROM studio_bank WHERE kind='WRONG' AND uid=?", uid);
        for (Map<String, Object> b : banks) {
            Long bankId = ((Number) b.get("id")).longValue();
            for (Long qid : list) {
                jdbc.update("INSERT IGNORE INTO studio_bank_item(bank_id, question_id) VALUES (?, ?)", bankId, qid);
            }
        }
    }

    /** 手动移出（含从错题库移除成员）：置为 OUT，写 pool_manual_out=1，后续判错不再自动拉回。 */
    @Transactional
    public void manualOut(String uid, Collection<Long> qids) {
        manualOut(uid, qids, true);
    }

    @Transactional
    public void manualOut(String uid, Collection<Long> qids, boolean cleanBankItems) {
        List<Long> list = cleanIds(qids);
        if (uid == null || list.isEmpty()) return;
        // 只允许「在池(IN) -> 手动移出(OUT)」这一种合法迁移；从未入池的题绝不凭空写入 OUT 幽灵行
        List<Long> transitioned = new ArrayList<>();
        for (Long qid : list) {
            int n = jdbc.update("""
                    UPDATE studio_wrong_pool_item
                    SET status='OUT', source='MANUAL_OUT', updated_at=NOW(3)
                    WHERE uid=? AND question_id=? AND status='IN'
                    """, uid, qid);
            if (n > 0) transitioned.add(qid);
        }
        if (transitioned.isEmpty()) return;
        mirrorMeta(uid, transitioned, 0, 1);
        if (cleanBankItems) {
            // 清理错题库手工挂载行，避免 bank_item 残留造成“移除了又出现”（Undo 场景由调用方先快照再传 false）
            jdbc.update("DELETE bi FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id "
                    + "WHERE b.kind='WRONG' AND b.uid=? AND bi.question_id IN ("
                    + String.join(",", Collections.nCopies(transitioned.size(), "?")) + ")",
                    concatArgs(uid, transitioned));
        }
    }

    /**
     * 判错自动入池（首刷/研习/复现共用）：尊重手动移出 OUT 不自动拉回。
     * 返回 poolInfo + suppressedByManualOut 标记。
     */
    @Transactional
    public Map<String, Object> markWrong(String uid, Long questionId, String source, Long attemptId) {
        if (uid == null || questionId == null) return new LinkedHashMap<>();
        Map<String, Object> before = poolInfo(uid, questionId);
        boolean manualOutBefore = Boolean.TRUE.equals(before.get("manualOut"));
        if (manualOutBefore) {
            jdbc.update("""
                    INSERT INTO studio_wrong_pool_item(uid, question_id, status, source, last_wrong_at, last_attempt_id)
                    VALUES (?, ?, 'OUT', 'MANUAL_OUT', NOW(3), ?)
                    ON DUPLICATE KEY UPDATE last_wrong_at=NOW(3), last_attempt_id=COALESCE(?, last_attempt_id), updated_at=NOW(3)
                    """, uid, questionId, attemptId, attemptId);
            mirrorMeta(uid, List.of(questionId), 0, 1);
            Map<String, Object> info = poolInfo(uid, questionId);
            info.put("suppressedByManualOut", true);
            return info;
        }
        String src = (source == null || source.isBlank()) ? "AUTO_WRONG" : source;
        jdbc.update("""
                INSERT INTO studio_wrong_pool_item(uid, question_id, status, source, wrong_count, last_wrong_at, last_attempt_id)
                VALUES (?, ?, 'IN', ?, 1, NOW(3), ?)
                ON DUPLICATE KEY UPDATE status='IN', wrong_count=wrong_count+1,
                    last_wrong_at=NOW(3), last_attempt_id=COALESCE(?, last_attempt_id), updated_at=NOW(3)
                """, uid, questionId, src, attemptId, attemptId);
        mirrorMeta(uid, List.of(questionId), 1, 0);
        // 保证用户名下错题库 bank_item 也反映该成员（兼容所有按 bank_item 展示的抽屉）
        List<Map<String, Object>> banks = jdbc.queryForList("SELECT id FROM studio_bank WHERE kind='WRONG' AND uid=?", uid);
        for (Map<String, Object> b : banks) {
            jdbc.update("INSERT IGNORE INTO studio_bank_item(bank_id, question_id) VALUES (?, ?)",
                    ((Number) b.get("id")).longValue(), questionId);
        }
        Map<String, Object> info = poolInfo(uid, questionId);
        info.put("suppressedByManualOut", false);
        return info;
    }

    /** 判对不自动出池；判错自动入池（受规则①约束）。SKIP 不调用本方法。 */
    public Map<String, Object> onJudged(String uid, Long questionId, boolean fullScoreOk, String source, Long attemptId) {
        if (fullScoreOk) {
            Map<String, Object> info = poolInfo(uid, questionId);
            info.put("suppressedByManualOut", false);
            return info;
        }
        return markWrong(uid, questionId, source, attemptId);
    }

    /** 移除题目/移库清理用（非用户手动移出）：彻底删除池记录。 */
    public void purgeForQuestionIds(Collection<Long> qids) {
        List<Long> list = cleanIds(qids);
        if (list.isEmpty()) return;
        String in = String.join(",", Collections.nCopies(list.size(), "?"));
        jdbc.update("DELETE FROM studio_wrong_pool_item WHERE question_id IN (" + in + ")", list.toArray());
    }

    public Map<Long, Map<String, Object>> poolInfoMap(String uid, Collection<Long> qids) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        List<Long> list = cleanIds(qids);
        if (uid == null || list.isEmpty()) return out;
        String in = String.join(",", Collections.nCopies(list.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(uid);
        args.addAll(list);
        jdbc.query("SELECT question_id, status, source, wrong_count, last_wrong_at FROM studio_wrong_pool_item WHERE uid=? AND question_id IN (" + in + ")",
                rs -> {
                    while (rs.next()) {
                        long qid = rs.getLong("question_id");
                        Map<String, Object> m = new LinkedHashMap<>();
                        boolean inPool = STATUS_IN.equals(rs.getString("status"));
                        m.put("inPool", inPool);
                        m.put("poolStatus", rs.getString("status"));
                        m.put("manualOut", !inPool);
                        m.put("source", rs.getString("source"));
                        m.put("wrongCount", rs.getInt("wrong_count"));
                        m.put("lastWrongAt", rs.getString("last_wrong_at"));
                        out.put(qid, m);
                    }
                    return null;
                }, args.toArray());
        return out;
    }

    private void mirrorMeta(String uid, List<Long> qids, int inPool, int manualOut) {
        jdbc.batchUpdate("""
                INSERT INTO studio_question_user_meta(uid, question_id, in_pool, pool_manual_out)
                VALUES (?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE in_pool=VALUES(in_pool), pool_manual_out=VALUES(pool_manual_out)
                """, qids.stream().map(qid -> new Object[]{uid, qid, inPool, manualOut}).collect(Collectors.toList()));
    }

    private static List<Long> cleanIds(Collection<Long> qids) {
        if (qids == null) return List.of();
        return qids.stream().filter(Objects::nonNull).distinct().collect(Collectors.toList());
    }

    private static Object[] concatArgs(Object first, List<Long> rest) {
        List<Object> args = new ArrayList<>();
        args.add(first);
        args.addAll(rest);
        return args.toArray();
    }

    private static int toInt(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }
}
