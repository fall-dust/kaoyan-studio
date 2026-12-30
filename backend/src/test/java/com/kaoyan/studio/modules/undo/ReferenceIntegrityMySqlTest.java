package com.kaoyan.studio.modules.undo;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.governance.SharePackService;
import com.kaoyan.studio.modules.study.StudySessionService;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V57 活跃引用完整性（KAOYAN_RUN_DB_TESTS=true 时运行）。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class ReferenceIntegrityMySqlTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UndoService undoService;
    @Autowired private StudySessionService studySessionService;
    @Autowired private SharePackService sharePackService;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final String uid = "ric" + suffix;
    private final List<Long> qids = new ArrayList<>();
    private final List<Long> sessionIds = new ArrayList<>();
    private final List<Long> folderIds = new ArrayList<>();
    private final List<Long> noteIds = new ArrayList<>();
    private final List<Long> viewIds = new ArrayList<>();
    private final List<Long> bankIds = new ArrayList<>();
    private final List<Long> packIds = new ArrayList<>();
    private final List<Long> dailyLineIds = new ArrayList<>();
    private final List<Long> dailyDrawIds = new ArrayList<>();
    private final List<String> batchCodes = new ArrayList<>();
    private final List<Long> timeLogIds = new ArrayList<>();
    private final List<Long> stateLogIds = new ArrayList<>();

    @BeforeEach
    void login() {
        StudioPrincipal principal = new StudioPrincipal(uid, uid, uid, "", true,
                List.of("study:self", "content:read", "content:write", "library:own", "system:admin"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    @AfterEach
    void cleanup() {
        for (String batchCode : batchCodes) {
            jdbc.update("DELETE FROM studio_undo_batch WHERE batch_code=?", batchCode);
        }
        for (Long id : sessionIds) jdbc.update("DELETE FROM studio_study_session WHERE id=?", id);
        for (Long id : noteIds) jdbc.update("DELETE FROM studio_note WHERE id=?", id);
        for (Long id : folderIds) jdbc.update("DELETE FROM studio_fav_folder WHERE id=?", id);
        for (Long id : qids) jdbc.update("DELETE FROM studio_question WHERE id=?", id);
        for (Long id : bankIds) jdbc.update("DELETE FROM studio_bank WHERE id=?", id);
        for (Long id : viewIds) jdbc.update("DELETE FROM studio_view_def WHERE id=?", id);
        for (Long id : packIds) jdbc.update("DELETE FROM studio_share_pack WHERE id=?", id);
        for (Long id : dailyDrawIds) jdbc.update("DELETE FROM studio_daily_draw WHERE id=?", id);
        for (Long id : dailyLineIds) jdbc.update("DELETE FROM studio_daily_line WHERE id=?", id);
        for (Long id : timeLogIds) jdbc.update("DELETE FROM studio_study_time_log WHERE id=?", id);
        for (Long id : stateLogIds) jdbc.update("DELETE FROM studio_drill_state_log WHERE id=?", id);
        SecurityContextHolder.clearContext();
    }

    @Test
    void questionDeleteSnapshotsAndRestoresActiveLinksUnsealedSessionAndTutor() {
        long q = insertQuestion("main", uid);
        long qOther = insertQuestion("other", uid);
        long bankId = insertBank("b1", uid);
        jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id) VALUES(?,?)", bankId, q);

        jdbc.update("INSERT INTO studio_fav_folder(uid, name) VALUES(?,?)", uid, "外键测试收藏夹");
        long folderId = lastId();
        folderIds.add(folderId);
        jdbc.update("INSERT INTO studio_fav_item(folder_id, question_id) VALUES(?,?)", folderId, q);

        jdbc.update("INSERT INTO studio_note(uid, title, content_md) VALUES(?,?,?)", uid, "外键测试笔记", "正文");
        long noteId = lastId();
        noteIds.add(noteId);
        jdbc.update("INSERT INTO studio_note_question(note_id, question_id) VALUES(?,?)", noteId, q);

        long viewId = insertView("v1");
        jdbc.update("INSERT INTO studio_view_item(view_id, question_id) VALUES(?,?)", viewId, q);

        long sealedSession = insertSession("sealed", 1, "GRADED", 1);
        insertSessionItem(sealedSession, q, 1, "A", 2);
        long openSession = insertSession("open", 0, "IN_PROGRESS", 2);
        insertSessionItem(openSession, q, 1, "A", 2);
        insertSessionItem(openSession, qOther, 2, null, null);
        jdbc.update("UPDATE studio_study_session SET graded_count=1,total_score=2,max_score=4 WHERE id=?", openSession);

        jdbc.update("INSERT INTO studio_answer_record(uid, question_id, got_score, max_score, is_ok) VALUES(?,?,?,?,?)", uid, q, 2, 2, 1);
        jdbc.update("INSERT INTO studio_tutor_run(question_id, uid) VALUES(?,?)", q, uid);
        long runId = lastId();
        jdbc.update("INSERT INTO studio_tutor_doc(question_id, version_no, run_id, doc_json) VALUES(?,1,?,'{}')", q, runId);
        jdbc.update("INSERT INTO studio_tutor_step(run_id, step_key, title, step_order) VALUES(?,?,?,1)", runId, "plan", "规划");

        String packUid = "pk" + suffix + "a";
        long[] packIdsAndItem = insertPackMapping(packUid, bankId, q);
        packIds.add(packIdsAndItem[0]);

        Map<String, Object> preview = undoService.preview("QUESTION_DELETE", Map.of("questionIds", List.of(q)));
        String batchCode = String.valueOf(preview.get("batchCode"));
        batchCodes.add(batchCode);
        undoService.execute(batchCode);

        assertEquals(0, count("SELECT COUNT(*) FROM studio_question WHERE id=?", q));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_fav_item WHERE question_id=?", q));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note_question WHERE question_id=?", q));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_share_pack_import_item WHERE question_id=?", q));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_answer_record WHERE question_id=?", q));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_tutor_doc WHERE question_id=?", q));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_tutor_run WHERE id=?", runId));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_tutor_step WHERE run_id=?", runId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=? AND question_id=?", sealedSession, q), "封存快照必须保留");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=? AND question_id=?", openSession, q), "未封存批次应移出该题");
        assertEquals(1, intVal(openSession, "item_count"), "未封存批次 item_count 应重算");
        assertEquals(0, intVal(openSession, "graded_count"));

        undoService.undo(batchCode);

        assertEquals(1, count("SELECT COUNT(*) FROM studio_question WHERE id=?", q));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_fav_item WHERE folder_id=? AND question_id=?", folderId, q));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=? AND question_id=?", noteId, q));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_share_pack_import_item WHERE question_id=?", q));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_answer_record WHERE question_id=?", q));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_tutor_doc WHERE question_id=? AND run_id=?", q, runId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_tutor_run WHERE id=?", runId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_tutor_step WHERE run_id=?", runId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=? AND question_id=?", sealedSession, q));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=? AND question_id=?", openSession, q));
        assertEquals(2, intVal(openSession, "item_count"));
        assertEquals(1, intVal(openSession, "graded_count"));
        assertEquals(2, intVal(openSession, "total_score").intValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void questionDeleteRemovesNotesLosingAllLinksAndUndoRestoresThem() {
        long q1 = insertQuestion("note1", uid);
        long q2 = insertQuestion("note2", uid);

        // 只挂被删题的笔记：必须随题一并删除（笔记契约：一篇笔记至少关联一道题）
        long noteOnly = insertNote(uid, "只挂被删题", "正文-只挂");
        jdbc.update("INSERT INTO studio_note_question(note_id, question_id, sort_order) VALUES(?,?,10)", noteOnly, q1);
        // 同时挂存活题的笔记：保留，只去掉被删题的关联
        long noteKeep = insertNote(uid, "还挂存活题", "正文-保留");
        jdbc.update("INSERT INTO studio_note_question(note_id, question_id, sort_order) VALUES(?,?,10)", noteKeep, q1);
        jdbc.update("INSERT INTO studio_note_question(note_id, question_id, sort_order) VALUES(?,?,20)", noteKeep, q2);

        Map<String, Object> preview = undoService.preview("QUESTION_DELETE", Map.of("questionIds", List.of(q1)));
        Map<String, Object> impact = (Map<String, Object>) preview.get("impact");
        assertEquals(1, ((Number) impact.get("noteCount")).intValue(), "预演须报出只挂被删题的笔记数");
        String warning = String.valueOf(preview.get("warning"));
        assertTrue(warning.contains("1 篇") && warning.contains("笔记"), "预演提示须写明笔记影响：" + warning);
        String batch1 = String.valueOf(preview.get("batchCode"));
        batchCodes.add(batch1);
        undoService.execute(batch1);

        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE id=?", noteOnly), "零关联笔记必须随题删除，不能留下改不掉正文的空壳");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=?", noteOnly));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE id=?", noteKeep), "仍挂存活题的笔记必须保留");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=? AND question_id=?", noteKeep, q1));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=? AND question_id=?", noteKeep, q2));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note n WHERE NOT EXISTS (SELECT 1 FROM studio_note_question nq WHERE nq.note_id=n.id)"),
                "删题后全库不得残留任何零关联笔记");

        undoService.undo(batch1);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE id=? AND title=? AND content_md=?", noteOnly, "只挂被删题", "正文-只挂"),
                "撤回应完整恢复笔记标题与正文");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=? AND question_id=?", noteOnly, q1));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=? AND question_id=?", noteKeep, q1));

        // 同批删掉该笔记的全部关联题：也必须一并清空，不能只看「一开始还挂着别的题」漏判
        Map<String, Object> preview2 = undoService.preview("QUESTION_DELETE", Map.of("questionIds", List.of(q1, q2)));
        Map<String, Object> impact2 = (Map<String, Object>) preview2.get("impact");
        assertEquals(2, ((Number) impact2.get("noteCount")).intValue(), "同批删除后两篇笔记都会失去全部关联");
        String batch2 = String.valueOf(preview2.get("batchCode"));
        batchCodes.add(batch2);
        undoService.execute(batch2);
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE id IN (?,?)", noteOnly, noteKeep));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note n WHERE NOT EXISTS (SELECT 1 FROM studio_note_question nq WHERE nq.note_id=n.id)"));
        undoService.undo(batch2);
        assertEquals(2, count("SELECT COUNT(*) FROM studio_note WHERE id IN (?,?)", noteOnly, noteKeep));
        assertEquals(2, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=?", noteKeep), "该笔记两条题目关联都应恢复");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=?", noteOnly));
    }

    @Test
    @SuppressWarnings("unchecked")
    void questionDeleteClearsOtherUsersNotesOnlyWhenTheyLoseEveryLink() {
        String otherUid = "rno" + suffix;
        long qPublic = insertSystemQuestion("pub");
        long qAlive = insertSystemQuestion("alive");
        long otherOnly = insertNote(otherUid, "他人只挂被删题", "他人正文");
        jdbc.update("INSERT INTO studio_note_question(note_id, question_id, sort_order) VALUES(?,?,10)", otherOnly, qPublic);
        long otherKeep = insertNote(otherUid, "他人还挂存活题", "他人正文2");
        jdbc.update("INSERT INTO studio_note_question(note_id, question_id, sort_order) VALUES(?,?,10)", otherKeep, qPublic);
        jdbc.update("INSERT INTO studio_note_question(note_id, question_id, sort_order) VALUES(?,?,20)", otherKeep, qAlive);

        Map<String, Object> preview = undoService.preview("QUESTION_DELETE", Map.of("questionIds", List.of(qPublic)));
        assertEquals(1, ((Number) ((Map<String, Object>) preview.get("impact")).get("noteCount")).intValue(),
                "他人只关联被删题的笔记也要计入影响面");
        String batch = String.valueOf(preview.get("batchCode"));
        batchCodes.add(batch);
        undoService.execute(batch);

        assertEquals(0, count("SELECT COUNT(*) FROM studio_note WHERE id=?", otherOnly), "他人零关联笔记同样必须随题清空");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE id=?", otherKeep), "他人还挂存活题的笔记不受影响");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=? AND question_id=?", otherKeep, qPublic));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=? AND question_id=?", otherKeep, qAlive));

        undoService.undo(batch);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note WHERE id=? AND uid=?", otherOnly, otherUid), "撤回应恢复他人笔记");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_note_question WHERE note_id=? AND question_id=?", otherOnly, qPublic));
    }

    @Test
    @SuppressWarnings("unchecked")
    void questionDeleteDetachesTimeLogAndDeletesStateLogThenUndoRestoresBoth() {
        long q = insertQuestion("timelog", uid);
        long qAlive = insertQuestion("timelogAlive", uid);
        long attempt = insertAttempt(q);
        long timeDel1 = insertTimeLog(q, 120);
        long timeDel2 = insertTimeLog(q, 60);
        long timeAlive = insertTimeLog(qAlive, 30);
        long stateDel = insertStateLog(q, attempt);
        long stateAlive = insertStateLog(qAlive, null);

        Map<String, Object> preview = undoService.preview("QUESTION_DELETE", Map.of("questionIds", List.of(q)));
        assertEquals(2, ((Number) ((Map<String, Object>) preview.get("impact")).get("timeLogCount")).intValue(),
                "预演须报出会被解除题目关联的时长记录数");
        String warning = String.valueOf(preview.get("warning"));
        assertTrue(warning.contains("2 条学习时长") && warning.contains("时长本身保留"),
                "预演提示须写明时长记录只断开关联、时长保留：" + warning);
        String batch = String.valueOf(preview.get("batchCode"));
        batchCodes.add(batch);
        undoService.execute(batch);

        assertEquals(2, count("SELECT COUNT(*) FROM studio_study_time_log WHERE id IN (?,?) AND question_id IS NULL", timeDel1, timeDel2),
                "时长记录必须保留行、只把被删题的 question_id 置 NULL");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_study_time_log WHERE id=? AND question_id=?", timeAlive, qAlive),
                "存活题的时长记录不受影响");
        assertEquals(210, count("SELECT CAST(COALESCE(SUM(seconds),0) AS SIGNED) FROM studio_study_time_log WHERE id IN (?,?,?)",
                        timeDel1, timeDel2, timeAlive),
                "删题不得抹掉学习时长总量");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_drill_state_log WHERE id=?", stateDel),
                "复现流转日志随题删除，不能留下指向已删题目的悬挂行");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_drill_state_log WHERE id=? AND question_id=?", stateAlive, qAlive),
                "存活题的流转日志不受影响");

        undoService.undo(batch);
        assertEquals(2, count("SELECT COUNT(*) FROM studio_study_time_log WHERE id IN (?,?) AND question_id=?", timeDel1, timeDel2, q),
                "撤回应还原时长记录与题目的原关联");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_drill_state_log WHERE id=? AND question_id=? AND after_attempt_id=?", stateDel, q, attempt),
                "撤回应插回流转日志并保真其作答记录引用");
    }

    @Test
    void legacyOrphanInOpenSessionCannotWriteBackOrphanAnswerRecord() {
        long qMissing = insertQuestion("gone", uid);
        long qLive = insertQuestion("live", uid);
        long sessionId = insertSession("legacy-open", 0, "IN_PROGRESS", 2);
        insertSessionItem(sessionId, qMissing, 1, "B", null);
        insertSessionItem(sessionId, qLive, 2, "A", null);

        // 模拟 V57 前的直写/历史残留：session_item 自包含明细还在，但题目本体已不存在。
        jdbc.update("DELETE FROM studio_question WHERE id=?", qMissing);

        Map<String, Object> result = studySessionService.grade(sessionId, Map.of("useAi", false, "finish", false));
        assertNotNull(result);
        assertEquals(0, count("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=? AND question_id=?", sessionId, qMissing));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_answer_record WHERE question_id=?", qMissing));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_answer_record WHERE question_id=?", qLive), "存活题正常判分");
        assertEquals(1, intVal(sessionId, "item_count"));
        assertThrows(BizException.class, () -> studySessionService.ensureSingleItem(sessionId, qMissing));
    }

    @Test
    void directSqlQuestionDeleteCascadesMappingsAndShareImportStateUsesLiveQuestions() {
        long q = insertQuestion("imported", uid);
        long bankId = insertBank("imp-bank", uid);
        jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id) VALUES(?,?)", bankId, q);
        String packUid = "pk" + suffix + "s";
        long[] ids = insertPackMapping(packUid, bankId, q);
        long packId = ids[0];
        packIds.add(packId);

        Map<String, Object> before = sharePackService.detail(packUid);
        assertEquals(Boolean.TRUE, before.get("imported"));
        assertEquals(1, ((List<?>) before.get("myImports")).size());
        assertFalse(marketPackUids(true).contains(packUid), "有存活引入题时，隐藏已引入应隐藏该包");

        // 绕过 QUESTION_DELETE，直接删主表：FK 级联清映射，页面口径按存活题自动变回未引入。
        jdbc.update("DELETE FROM studio_question WHERE id=?", q);
        Map<String, Object> after = sharePackService.detail(packUid);
        assertEquals(Boolean.FALSE, after.get("imported"));
        assertEquals(List.of(), after.get("myImports"));
        assertTrue(marketPackUids(true).contains(packUid), "本地副本全删后，隐藏已引入不应再隐藏该包");

        jdbc.update("DELETE FROM studio_bank WHERE id=?", bankId);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_share_pack_import WHERE pack_id=? AND local_bank_id IS NULL", packId));
    }

    @Test
    void bankDeleteUndoRestoresImportLocalBankLinkAfterSetNullCascade() {
        long q = insertQuestion("bank-link", uid);
        long bankId = insertBank("link-bank", uid);
        jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id) VALUES(?,?)", bankId, q);
        long[] ids = insertPackMapping("pk" + suffix + "b", bankId, q);
        packIds.add(ids[0]);

        Map<String, Object> preview = undoService.preview("BANK_DELETE", Map.of("ids", List.of(bankId)));
        String batchCode = String.valueOf(preview.get("batchCode"));
        batchCodes.add(batchCode);
        undoService.execute(batchCode);
        assertEquals(0, count("SELECT COUNT(*) FROM studio_bank WHERE id=?", bankId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_share_pack_import WHERE local_bank_id IS NULL AND pack_id=?", ids[0]));

        undoService.undo(batchCode);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_bank WHERE id=?", bankId), "撤回应恢复题库");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_share_pack_import WHERE pack_id=? AND local_bank_id=?", ids[0], bankId),
                "SET NULL 外键引起的引入目标题库变更也必须随撤回恢复");
    }

    @Test
    void viewDeleteUndoRestoresSessionsAndTheirOriginalViewId() {
        long q = insertQuestion("view-delete", uid);
        long viewId = insertView("vd");
        jdbc.update("INSERT INTO studio_view_item(view_id, question_id) VALUES(?,?)", viewId, q);
        long sessionId = insertSession("vs", 1, "GRADED", 1);
        jdbc.update("UPDATE studio_study_session SET view_id=? WHERE id=?", viewId, sessionId);
        insertSessionItem(sessionId, q, 1, "A", 2);

        Map<String, Object> preview = undoService.preview("VIEW_DELETE", Map.of("ids", List.of(viewId)));
        String batchCode = String.valueOf(preview.get("batchCode"));
        batchCodes.add(batchCode);
        undoService.execute(batchCode);
        assertEquals(0, count("SELECT COUNT(*) FROM studio_view_def WHERE id=?", viewId));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_study_session WHERE id=?", sessionId));

        undoService.undo(batchCode);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_view_def WHERE id=?", viewId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_study_session WHERE id=? AND view_id=?", sessionId, viewId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_study_session_item WHERE session_id=?", sessionId));
    }

    @Test
    void drillStateAndAttemptParticipateInQuestionSnapshotUndoAndDirectSqlCascade() {
        long q = insertQuestion("drill-fk", uid);
        long attemptId = insertAttempt(q);
        jdbc.update("INSERT INTO studio_drill_state(uid, question_id, state, last_attempt_id, record_count) VALUES(?,?,'WRONG',?,1)",
                uid, q, attemptId);

        Map<String, Object> preview = undoService.preview("QUESTION_DELETE", Map.of("questionIds", List.of(q)));
        String batchCode = String.valueOf(preview.get("batchCode"));
        batchCodes.add(batchCode);
        undoService.execute(batchCode);
        assertEquals(0, count("SELECT COUNT(*) FROM studio_drill_state WHERE question_id=?", q));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_practice_attempt WHERE question_id=?", q));

        undoService.undo(batchCode);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_drill_state WHERE question_id=? AND last_attempt_id=?", q, attemptId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_practice_attempt WHERE id=? AND question_id=?", attemptId, q));

        // 绕过服务直写 SQL 时，新增外键同样清理两张活跃表
        jdbc.update("DELETE FROM studio_question WHERE id=?", q);
        assertEquals(0, count("SELECT COUNT(*) FROM studio_drill_state WHERE question_id=?", q));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_practice_attempt WHERE question_id=?", q));
    }

    @Test
    void dailyLineDeleteDetachesDrawPreservesCommentAndRestoresFeedbackOnUndo() {
        // 孤儿抽取（line_id 为 NULL）必须保留本体、不因删句子被波及。
        // 这里自造数据，不依赖生产库里某条特定 id 的存量行——空库/沙箱同样可跑。
        jdbc.update("INSERT INTO studio_daily_draw(uid, draw_date, seq, tick, line_id, comment, comment_tried) " +
                        "VALUES(?,CURDATE(),910002,?,NULL,'孤儿抽取评语',1)", uid, System.currentTimeMillis());
        long orphanDrawId = lastId();
        dailyDrawIds.add(orphanDrawId);

        jdbc.update("INSERT INTO studio_daily_line(uid, category_code, category_label, text, tags) VALUES(?,?,?,?,?)",
                uid, "test", "测试分类", "撤回完整性测试每日一句", "");
        long lineId = lastId();
        dailyLineIds.add(lineId);
        jdbc.update("INSERT INTO studio_daily_draw(uid, draw_date, seq, tick, line_id, comment, comment_tried) " +
                        "VALUES(?,CURDATE(),910001,? ,?,'保留的AI评语',1)", uid, System.currentTimeMillis(), lineId);
        long drawId = lastId();
        dailyDrawIds.add(drawId);
        jdbc.update("INSERT INTO studio_daily_line_feedback(line_id, uid, verdict, note, status, handle_note, created_at, updated_at) " +
                        "VALUES(?,?, 'ISSUE', '测试疑点', 'open', '', NOW(3), NOW(3))", lineId, "other" + suffix);

        Map<String, Object> preview = undoService.preview("OPS_DELETE", Map.of("kind", "daily-line", "id", lineId));
        String warning = String.valueOf(preview.get("warning"));
        assertTrue(warning.contains("1 条历史抽取记录") && warning.contains("1 条核对意见"), "预演须写明具体关联影响：" + warning);
        String batchCode = String.valueOf(preview.get("batchCode"));
        batchCodes.add(batchCode);
        undoService.execute(batchCode);

        assertEquals(0, count("SELECT COUNT(*) FROM studio_daily_line WHERE id=?", lineId));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_daily_line_feedback WHERE line_id=?", lineId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_daily_draw WHERE id=? AND line_id IS NULL AND comment='保留的AI评语'", drawId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_daily_draw WHERE id=? AND line_id IS NULL AND comment='孤儿抽取评语'", orphanDrawId),
                "删句子不得波及本就无关联的孤儿抽取：本体、NULL 关联与评语都要保留");

        undoService.undo(batchCode);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_daily_line WHERE id=?", lineId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_daily_line_feedback WHERE line_id=? AND note='测试疑点'", lineId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_daily_draw WHERE id=? AND line_id=?", drawId, lineId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_daily_draw WHERE id=? AND line_id IS NULL AND comment='孤儿抽取评语'", orphanDrawId),
                "撤回同样不应改动孤儿抽取");

        // 直写 SQL 删除句子同样保留抽取行并置空关联
        jdbc.update("DELETE FROM studio_daily_line WHERE id=?", lineId);
        assertEquals(1, count("SELECT COUNT(*) FROM studio_daily_draw WHERE id=? AND line_id IS NULL", drawId));
    }

    @Test
    void coreCheckConstraintsRejectOutOfRangeValues() {
        long q = insertQuestion("check", uid);
        long sessionId = insertSession("check-session", 0, "IN_PROGRESS", 1);
        insertSessionItem(sessionId, q, 1, "A", 1);

        assertCheckRejected(() -> jdbc.update("UPDATE studio_question SET max_score=-1 WHERE id=?", q));
        assertCheckRejected(() -> jdbc.update("UPDATE studio_study_session SET total_score=-1 WHERE id=?", sessionId));
        assertCheckRejected(() -> jdbc.update("UPDATE studio_study_session SET total_score=5 WHERE id=?", sessionId));
        assertCheckRejected(() -> jdbc.update("UPDATE studio_study_session SET graded_count=2 WHERE id=?", sessionId));
        assertCheckRejected(() -> jdbc.update("UPDATE studio_study_session_item SET got_score=3 WHERE session_id=?", sessionId));
        assertCheckRejected(() -> jdbc.update("INSERT INTO studio_daily_draw(uid, draw_date, seq, tick, line_id, comment_tried) " +
                "VALUES(?,CURDATE(),-1,1,NULL,0)", uid));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_daily_draw WHERE uid=? AND seq=-1", uid));
    }

    private void assertCheckRejected(Runnable action) {
        DataAccessException error = assertThrows(DataAccessException.class, action::run);
        boolean mysqlCheck3819 = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException se && se.getErrorCode() == 3819) mysqlCheck3819 = true;
        }
        assertTrue(mysqlCheck3819, "预期 MySQL CHECK 违规（错误码 3819），实际为：" + error);
    }

    private long insertAttempt(long questionId) {
        jdbc.update("INSERT INTO studio_practice_attempt(uid, question_id, scene, content_md, verdict, score) " +
                "VALUES(?,?,'DRILL','作答','WRONG',1.00)", uid, questionId);
        return lastId();
    }

    private long insertTimeLog(long questionId, int seconds) {
        jdbc.update("INSERT INTO studio_study_time_log(uid, question_id, seconds, source) VALUES(?,?,?,'manual')",
                uid, questionId, seconds);
        long id = lastId();
        timeLogIds.add(id);
        return id;
    }

    private long insertStateLog(long questionId, Long afterAttemptId) {
        jdbc.update("INSERT INTO studio_drill_state_log(uid, question_id, action, before_state, before_attempt_id, after_attempt_id, detail) " +
                "VALUES(?,?,'SKIP',NULL,NULL,?,'测试流转')", uid, questionId, afterAttemptId);
        long id = lastId();
        stateLogIds.add(id);
        return id;
    }

    private long insertQuestion(String tag, String owner) {
        String code = "QRI" + suffix + tag;
        jdbc.update("INSERT INTO studio_question(qid, q_type, stem_md, answer_md, subject_code, max_score, scope_type, uid, created_by) " +
                        "VALUES(?, 'choice', ?, 'A', '408', 2, 'USER', ?, ?)", code, "测试题干-" + tag, owner, owner);
        long id = jdbc.queryForObject("SELECT id FROM studio_question WHERE qid=?", Long.class, code);
        qids.add(id);
        return id;
    }

    private long insertSystemQuestion(String tag) {
        String code = "QRI" + suffix + tag;
        jdbc.update("INSERT INTO studio_question(qid, q_type, stem_md, answer_md, subject_code, max_score, scope_type, created_by) " +
                        "VALUES(?, 'choice', ?, 'A', '408', 2, 'SYSTEM', ?)", code, "测试题干-" + tag, uid);
        long id = jdbc.queryForObject("SELECT id FROM studio_question WHERE qid=?", Long.class, code);
        qids.add(id);
        return id;
    }

    private long insertNote(String owner, String title, String contentMd) {
        jdbc.update("INSERT INTO studio_note(uid, title, content_md) VALUES(?,?,?)", owner, title, contentMd);
        long id = lastId();
        noteIds.add(id);
        return id;
    }

    private long insertBank(String tag, String owner) {
        jdbc.update("INSERT INTO studio_bank(code, name, kind, scope_type, uid) VALUES(?,?,'CUSTOM','USER',?)",
                "B" + suffix + tag, "测试题库-" + tag, owner);
        long id = lastId();
        bankIds.add(id);
        return id;
    }

    private long insertView(String tag) {
        jdbc.update("INSERT INTO studio_view_def(view_key, name, scope_type, uid) VALUES(?,?,'USER',?)",
                "view-ri-" + suffix + "-" + tag, "测试视图", uid);
        long id = lastId();
        viewIds.add(id);
        return id;
    }

    private long insertSession(String title, int sealed, String status, int itemCount) {
        jdbc.update("INSERT INTO studio_study_session(uid, view_id, title, kind, status, sealed, item_count, max_score) " +
                "VALUES(?,NULL,?,'STUDY',?,?,?,4)", uid, title, status, sealed, itemCount);
        long id = lastId();
        sessionIds.add(id);
        return id;
    }

    private void insertSessionItem(long sessionId, long questionId, int seq, String answer, Integer got) {
        jdbc.update("INSERT INTO studio_study_session_item(session_id, question_id, seq_no, qid_text, q_type, stem_md, answer_md, max_score, user_answer, got_score) " +
                        "VALUES(?,?,?,?,?,?,?,2,?,?)", sessionId, questionId, seq, "Q" + questionId, "choice", "题干", "A", answer, got);
    }

    private long[] insertPackMapping(String packUid, long bankId, long questionId) {
        jdbc.update("INSERT INTO studio_share_pack(pack_uid, author_uid, title, status) VALUES(?,?,?,'PUBLISHED')", packUid, "author" + suffix, "测试共享包");
        long packId = lastId();
        jdbc.update("INSERT INTO studio_share_pack_item(pack_id, sort_order, q_type, body_json) VALUES(?,1,'choice','{\"stemMd\":\"题干\"}')", packId);
        long packItemId = lastId();
        jdbc.update("INSERT INTO studio_share_pack_import(uid, pack_id, local_bank_id) VALUES(?,?,?)", uid, packId, bankId);
        long importId = lastId();
        jdbc.update("INSERT INTO studio_share_pack_import_item(import_id, pack_item_id, question_id) VALUES(?,?,?)", importId, packItemId, questionId);
        return new long[]{packId, packItemId};
    }

    private List<String> marketPackUids(boolean hideImported) {
        Map<String, Object> market = sharePackService.market(null, null, null, hideImported, "latest", 1, 100);
        List<String> out = new ArrayList<>();
        for (Map<String, Object> row : (List<Map<String, Object>>) market.get("list")) out.add(String.valueOf(row.get("packUid")));
        return out;
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private Integer intVal(long sessionId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM studio_study_session WHERE id=?", Integer.class, sessionId);
    }

    private long lastId() {
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }
}
