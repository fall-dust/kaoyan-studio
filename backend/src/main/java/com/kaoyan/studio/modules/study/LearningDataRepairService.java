package com.kaoyan.studio.modules.study;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 复现跳过数据清理与修复（仅操作 studio_* 现行表；旧库 state_entry / question_time 补迁接口已随 V61 清除旧表退役）。
 */
@Service
public class LearningDataRepairService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;

    public LearningDataRepairService(JdbcTemplate jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.txTemplate = new TransactionTemplate(txManager);
    }

    /**
     * 跳过数据清理与修复（幂等，可重复执行）：
     * 1) 删除所有复现 SKIP 档案行（跳过不算作答、不写作答历史），并清掉状态日志里对已删档案的悬挂引用；
     * 2) 跳过态一律不挂作答档案（last_attempt_id=NULL）；
     * 3) 修正「最新状态操作是撤回跳过（UNSKIP），却因旧逻辑被恢复成对/错」的异常行：回到未复现（可作答）；
     * 4) 对/错态若 last_attempt_id 为空或与当前结论不匹配，指回该题最近一份对应结论的复现档案；
     * 5) 按非跳过档案数重算 record_count。
     */
    public Map<String, Object> cleanupSkipArtifacts(boolean dryRun) {
        List<Long> skipAttemptIds = jdbc.queryForList(
                "SELECT id FROM studio_practice_attempt WHERE scene='DRILL' AND verdict='SKIP'", Long.class);

        // 最新状态操作为 UNSKIP，但当前四态不是 UNSEEN（且该次撤回之后没有更新的判分提交）的异常行
        List<Map<String, Object>> unskipWrongRows = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT uid, question_id, state, last_attempt_id FROM studio_drill_state WHERE state <> 'UNSEEN'")) {
            String uid = String.valueOf(row.get("uid"));
            Long qid = ((Number) row.get("question_id")).longValue();
            List<Map<String, Object>> logs = jdbc.queryForList(
                    "SELECT action, created_at FROM studio_drill_state_log WHERE uid=? AND question_id=? ORDER BY id DESC LIMIT 1", uid, qid);
            if (logs.isEmpty() || !"UNSKIP".equals(String.valueOf(logs.get(0).get("action")))) continue;
            LocalDateTime logAt = toLdt(logs.get(0).get("created_at"));
            Integer newer = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_practice_attempt WHERE uid=? AND question_id=? AND scene='DRILL' AND verdict IN ('OK','WRONG') AND created_at > ?",
                    Integer.class, uid, qid, logAt != null ? Timestamp.valueOf(logAt) : new Timestamp(0));
            if (newer == null || newer == 0) unskipWrongRows.add(row);
        }

        // 对/错态但 last_attempt_id 缺失或指向非对应结论档案的行
        List<Map<String, Object>> brokenOkWrongRows = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT uid, question_id, state, last_attempt_id FROM studio_drill_state WHERE state IN ('OK','WRONG')")) {
            String uid = String.valueOf(row.get("uid"));
            Long qid = ((Number) row.get("question_id")).longValue();
            String st = String.valueOf(row.get("state"));
            Object lai = row.get("last_attempt_id");
            boolean mine = false;
            if (lai instanceof Number n) {
                Integer ok = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM studio_practice_attempt WHERE id=? AND uid=? AND question_id=? AND verdict=? AND scene='DRILL'",
                        Integer.class, n.longValue(), uid, qid, st);
                mine = ok != null && ok > 0;
            }
            if (mine) continue;
            Integer any = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM studio_practice_attempt WHERE uid=? AND question_id=? AND scene='DRILL' AND verdict=?",
                    Integer.class, uid, qid, st);
            if (any != null && any > 0) brokenOkWrongRows.add(row);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dryRun", dryRun);
        out.put("skipAttemptRows", skipAttemptIds.size());
        out.put("unskipWrongRows", unskipWrongRows.size());
        out.put("brokenOkWrongRows", brokenOkWrongRows.size());
        if (dryRun) return out;

        txTemplate.executeWithoutResult(st -> {
            // 1) 删除 SKIP 档案
            jdbc.update("DELETE FROM studio_practice_attempt WHERE scene='DRILL' AND verdict='SKIP'");
            // 清悬挂引用
            jdbc.update("UPDATE studio_drill_state_log SET after_attempt_id=NULL WHERE after_attempt_id IS NOT NULL AND after_attempt_id NOT IN (SELECT id FROM studio_practice_attempt)");
            jdbc.update("UPDATE studio_drill_state_log SET before_attempt_id=NULL WHERE before_attempt_id IS NOT NULL AND before_attempt_id NOT IN (SELECT id FROM studio_practice_attempt)");
            // 2) 跳过态不挂作答档案
            jdbc.update("UPDATE studio_drill_state SET last_attempt_id=NULL, draft_active=0, draft_answer=COALESCE(draft_answer,'') WHERE state='SKIP'");
            // 3) 撤回跳过异常行回到未复现
            for (Map<String, Object> row : unskipWrongRows) {
                jdbc.update("UPDATE studio_drill_state SET state='UNSEEN', last_attempt_id=NULL, draft_active=1, draft_answer=COALESCE(draft_answer,''), updated_at=NOW(3) WHERE uid=? AND question_id=?",
                        row.get("uid"), row.get("question_id"));
            }
            // 4) 对/错态指回最近一份对应结论的档案
            for (Map<String, Object> row : brokenOkWrongRows) {
                List<Long> ids = jdbc.query("SELECT id FROM studio_practice_attempt WHERE uid=? AND question_id=? AND scene='DRILL' AND verdict=? ORDER BY created_at DESC, id DESC LIMIT 1",
                        (rs, i) -> rs.getLong(1), row.get("uid"), row.get("question_id"), row.get("state"));
                if (!ids.isEmpty()) {
                    jdbc.update("UPDATE studio_drill_state SET last_attempt_id=?, draft_active=0, updated_at=NOW(3) WHERE uid=? AND question_id=?",
                            ids.get(0), row.get("uid"), row.get("question_id"));
                }
            }
            // 5) 重算 record_count（仅统计非跳过档案）
            jdbc.update("UPDATE studio_drill_state ds SET ds.record_count=(SELECT COUNT(*) FROM studio_practice_attempt pa WHERE pa.uid=ds.uid AND pa.question_id=ds.question_id AND pa.scene='DRILL' AND pa.verdict <> 'SKIP')");
        });

        out.put("stateCountsInDb", jdbc.queryForMap("SELECT SUM(state='UNSEEN') unseen, SUM(state='OK') ok, SUM(state='WRONG') wrong, SUM(state='SKIP') skip FROM studio_drill_state"));
        out.put("skipAttemptsLeft", jdbc.queryForObject("SELECT COUNT(*) FROM studio_practice_attempt WHERE scene='DRILL' AND verdict='SKIP'", Integer.class));
        return out;
    }

    /** 兼容驱动对 DATETIME 的两种返回类型（LocalDateTime / Timestamp） */
    private static LocalDateTime toLdt(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime ldt) return ldt;
        if (v instanceof Timestamp ts) return ts.toLocalDateTime();
        return null;
    }
}