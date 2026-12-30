package com.kaoyan.studio.modules.study;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 学习时长统一口径：时长是用户自己的行为事实，不随题目被删或不可见而消失。
 *
 * <p>历史上各统计入口都写成 {@code studio_study_time_log t JOIN studio_question q ON q.id=t.question_id}，
 * 题目一旦删除（删题时把 question_id 置 NULL，见 UndoService 的 QUESTION_DELETE），这些时长就被静默丢掉，
 * 与运维面板「按 uid 直接 SUM」的口径越差越远。此处统一成：</p>
 * <ul>
 *   <li>不按科目筛选（scope=all）：直接按 uid 汇总流水，已删题的记录（question_id 为 NULL）照常计入总时长；</li>
 *   <li>按科目筛选：LEFT JOIN 题目做归类，已删题没有科目，自然不落进任何单科口径；</li>
 *   <li>覆盖题数 timedQ 用 COUNT(DISTINCT question_id)，NULL 自动不计入。</li>
 * </ul>
 */
@Component
public class StudyTimeStats {
    private final JdbcTemplate jdbc;

    public StudyTimeStats(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record TimeKpi(long seconds, long timedQuestions) {}

    /** 累计学习时长与计时过的题数。subjectCond 形如 "" 或 " AND q.subject_code='ds'"。 */
    public TimeKpi total(String uid, String subjectCond) {
        return query(uid, "", subjectCond);
    }

    /** 今日学习时长与今日计时题数，口径同 {@link #total}。 */
    public TimeKpi today(String uid, String subjectCond) {
        return query(uid, " AND DATE(t.created_at)=CURDATE()", subjectCond);
    }

    private TimeKpi query(String uid, String extraWhere, String subjectCond) {
        boolean bySubject = subjectCond != null && !subjectCond.isBlank();
        String sql = "SELECT COALESCE(SUM(t.seconds),0) AS sec, COUNT(DISTINCT t.question_id) AS timedQ "
                + "FROM studio_study_time_log t"
                + (bySubject ? " LEFT JOIN studio_question q ON q.id=t.question_id" : "")
                + " WHERE t.uid=?" + extraWhere + (bySubject ? subjectCond : "");
        Map<String, Object> row = jdbc.queryForMap(sql, uid);
        return new TimeKpi(num(row.get("sec")), num(row.get("timedQ")));
    }

    private static long num(Object v) {
        return v == null ? 0L : ((Number) v).longValue();
    }
}
