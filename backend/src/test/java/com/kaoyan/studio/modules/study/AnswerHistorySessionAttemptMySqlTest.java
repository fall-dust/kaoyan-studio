package com.kaoyan.studio.modules.study;

import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 研习作答必须计入作答历史（默认跳过，KAOYAN_RUN_DB_TESTS=true 时执行）。
 *
 * 旧口径：只有复现（scene='DRILL'）写 studio_practice_attempt，研习批次的判分只覆盖
 * studio_answer_record 那一行「最近一次判分摘要投影」，题卡「历史」页签因此看不到研习作答，
 * 而且投影被当成「首刷」显示，语义也是错的。
 *
 * 新口径：FIRST / STUDY 批次每次真实作答都按次留档进 studio_practice_attempt，
 * 投影只在没有批次留档时兜底；同一份作答重复判分、手动改分、一键判卷重复调用不制造重复条目。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class AnswerHistorySessionAttemptMySqlTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired StudySessionService sessionService;
    @Autowired AnswerHistoryService historyService;

    final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    final String uid = "ah" + suffix;
    final long qid = 9_880_000_000L + Math.abs(suffix.hashCode() % 100_000);
    final long sid = 9_870_000_000L + Math.abs(suffix.hashCode() % 100_000);

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM studio_study_session_item WHERE session_id=?", sid);
        jdbc.update("DELETE FROM studio_study_session WHERE id=?", sid);
        jdbc.update("DELETE FROM studio_view_item WHERE question_id=?", qid);
        jdbc.update("DELETE FROM studio_view_def WHERE view_key=?", "ahview" + suffix);
        jdbc.update("DELETE FROM studio_practice_attempt WHERE question_id=?", qid);
        jdbc.update("DELETE FROM studio_answer_record WHERE question_id=?", qid);
        jdbc.update("DELETE FROM studio_wrong_pool_item WHERE question_id=?", qid);
        jdbc.update("DELETE FROM studio_question_user_meta WHERE question_id=?", qid);
        jdbc.update("DELETE FROM studio_question WHERE id=?", qid);
    }

    @Test
    void studyRoundAnswersBecomeHistoryEntries() {
        seed();
        auth();

        // ① 研习批次第一次作答：判分后必须留一条 scene='STUDY' 的作答档案
        sessionService.grade(sid, new LinkedHashMap<>(Map.of("questionIds", List.of(qid), "useAi", false)));
        assertEquals(1, attempts().size(), "研习作答应当写入 studio_practice_attempt");

        // ② 同一份作答原地重算（点判分 / 一键判卷重复调用）：不得制造重复历史
        sessionService.grade(sid, new LinkedHashMap<>(Map.of("questionIds", List.of(qid), "useAi", false)));
        assertEquals(1, attempts().size(), "同一份作答重复判分不应重复留档");

        // ③ 重新作答（saveAnswers 改作答原文后再判）：追加一条新留档
        jdbc.update("UPDATE studio_study_session_item SET user_answer='A' WHERE session_id=? AND question_id=?", sid, qid);
        sessionService.grade(sid, new LinkedHashMap<>(Map.of("questionIds", List.of(qid), "useAi", false)));
        List<Map<String, Object>> list = attempts();
        assertEquals(2, list.size(), "重新作答应追加一条留档");
        assertTrue(list.stream().allMatch(r -> "STUDY".equals(String.valueOf(r.get("scene")))), "研习批次的留档 scene 必须是 STUDY");

        // ④ 作答历史接口：两条都是「研习」，且没有任何「首刷」重复条目（投影已让位于批次留档）
        List<Map<String, Object>> hist = historyService.historyOf(uid, qid, 50);
        assertEquals(2, hist.size(), "作答历史应逐条列出研习作答，且不与投影重复");
        assertEquals(List.of("研习", "研习"), hist.stream().map(h -> String.valueOf(h.get("sourceLabel"))).toList(),
                "作答历史来源标签必须是「研习」，不能冒名「首刷」");
        assertEquals("A", String.valueOf(hist.get(0).get("contentMd")), "历史按时间倒序，最新一次作答在最前");
    }

    @Test
    void firstSealedBatchAnswersAlsoRecorded() {
        // 首刷批次同样按次留档（scene='FIRST'），历史里显示「首刷」而不是投影
        seed();
        jdbc.update("UPDATE studio_study_session SET kind='FIRST' WHERE id=?", sid);
        auth();

        sessionService.grade(sid, new LinkedHashMap<>(Map.of("questionIds", List.of(qid), "useAi", false)));
        List<Map<String, Object>> hist = historyService.historyOf(uid, qid, 50);
        assertEquals(1, hist.size());
        assertEquals("首刷", String.valueOf(hist.get(0).get("sourceLabel")));
    }

    @Test
    void emptySnapshotBatchIsHealedOnLoadAndSave() {
        // 历史异常版本产出过「批次存在但没有任何条目」的空批次：作答静默丢弃、判卷报未出分。
        // 载入详情与保存作答时必须按源视图题单自愈出快照条目。
        seed();
        long vid = 9_860_000_000L + Math.abs(suffix.hashCode() % 100_000);
        jdbc.update("INSERT INTO studio_view_def(id, view_key, name, scope_type, uid) VALUES(?,?,?,'USER',?)",
                vid, "ahview" + suffix, "批次自愈测试视图", uid);
        jdbc.update("INSERT INTO studio_view_item(view_id, question_id, sort_order) VALUES(?,?,?)", vid, qid, 10);
        jdbc.update("DELETE FROM studio_study_session_item WHERE session_id=?", sid);
        jdbc.update("UPDATE studio_study_session SET view_id=?, item_count=0 WHERE id=?", vid, sid);
        auth();

        Map<String, Object> d = sessionService.detail(sid);
        assertEquals(1, ((List<?>) d.get("items")).size(), "空快照批次载入详情时应按视图题单自愈出条目");

        sessionService.saveAnswers(sid, List.of(Map.of("questionId", qid, "userAnswer", "C")));
        assertEquals("C", jdbc.queryForObject(
                "SELECT user_answer FROM studio_study_session_item WHERE session_id=? AND question_id=?", String.class, sid, qid),
                "自愈后作答必须真正落库，不能静默丢失");
    }

    // ---------------- helpers ----------------

    private void seed() {
        jdbc.update("INSERT INTO studio_question(id, qid, q_type, max_score, stem_md, answer_md, scope_type, uid, created_by, qrev) VALUES(?,?,?,?,?,?,?,?,?,?)",
                qid, "ah-" + suffix, "choice", 2, "研习作答历史测试题干", "C", "USER", uid, uid, 1);
        jdbc.update("INSERT INTO studio_study_session(id, uid, title, kind, status, sealed, round_no, total_score, max_score, graded_count, item_count) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?,?)", sid, uid, "研习作答历史测试批次", "STUDY", "IN_PROGRESS", 0, 1, 0, 0, 0, 1);
        jdbc.update("INSERT INTO studio_study_session_item(session_id, question_id, seq_no, label, max_score, q_type, answer_md, stem_md, user_answer, is_ok) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?)", sid, qid, 1, "第1题", 2, "choice", "C", "研习作答历史测试题干", "C", 0);
    }

    private void auth() {
        StudioPrincipal p = new StudioPrincipal(uid, uid, "测试", "", true, List.of());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private List<Map<String, Object>> attempts() {
        return jdbc.queryForList("SELECT scene, content_md, score FROM studio_practice_attempt WHERE question_id=? ORDER BY id", qid);
    }
}
