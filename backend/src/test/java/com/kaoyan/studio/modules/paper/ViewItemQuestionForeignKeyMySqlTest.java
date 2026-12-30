package com.kaoyan.studio.modules.paper;

import com.kaoyan.studio.modules.undo.UndoService;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * V56 视图题单引用题目的真实 MySQL 约束验证（KAOYAN_RUN_DB_TESTS=true 时运行）。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class ViewItemQuestionForeignKeyMySqlTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UndoService undoService;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final String ownerUid = "vfku" + suffix;
    private final String qidPattern = "QVFK" + suffix + "%";
    private final String viewKeyPattern = "vfk-" + suffix + "-%";
    private final List<String> batchCodes = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String batchCode : batchCodes) {
            jdbc.update("DELETE FROM studio_undo_batch WHERE batch_code=?", batchCode);
        }
        jdbc.update("DELETE FROM studio_view_item WHERE view_id IN " +
                "(SELECT id FROM studio_view_def WHERE view_key LIKE ?)", viewKeyPattern);
        jdbc.update("DELETE FROM studio_question WHERE qid LIKE ?", qidPattern);
        jdbc.update("DELETE FROM studio_view_def WHERE view_key LIKE ?", viewKeyPattern);
        SecurityContextHolder.clearContext();
    }

    @Test
    void questionForeignKeyIsCascadeAndOrphanCountIsZero() {
        Integer cascadeFks = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE kcu " +
                "JOIN information_schema.REFERENTIAL_CONSTRAINTS rc " +
                "ON rc.CONSTRAINT_SCHEMA=kcu.CONSTRAINT_SCHEMA AND rc.CONSTRAINT_NAME=kcu.CONSTRAINT_NAME " +
                "WHERE kcu.TABLE_SCHEMA=DATABASE() AND kcu.TABLE_NAME='studio_view_item' " +
                "AND kcu.COLUMN_NAME='question_id' AND kcu.REFERENCED_TABLE_NAME='studio_question' " +
                "AND kcu.REFERENCED_COLUMN_NAME='id' AND rc.DELETE_RULE='CASCADE'", Integer.class);
        assertEquals(1, cascadeFks == null ? 0 : cascadeFks, "应有且仅有预期方向的题目级联外键");

        Integer orphans = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_item vi " +
                "LEFT JOIN studio_question q ON q.id=vi.question_id WHERE q.id IS NULL", Integer.class);
        assertEquals(0, orphans == null ? -1 : orphans);
    }

    @Test
    void directSqlDeleteCascadesViewItemsButKeepsViewDefinitions() {
        long qid = insertQuestion("1");
        long viewA = insertView("a", "外键测试视图A");
        long viewB = insertView("b", "外键测试视图B");
        jdbc.update("INSERT INTO studio_view_item(view_id, question_id, sort_order) VALUES(?,?,?)", viewA, qid, 10);
        jdbc.update("INSERT INTO studio_view_item(view_id, question_id, sort_order) VALUES(?,?,?)", viewB, qid, 20);

        // 故意绕过 QUESTION_DELETE 服务，直接删主表，验证数据库兜底而非应用层清理。
        jdbc.update("DELETE FROM studio_question WHERE id=?", qid);

        Integer remainingItems = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_view_item WHERE question_id=?", Integer.class, qid);
        Integer remainingViews = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_view_def WHERE id IN (?,?)", Integer.class, viewA, viewB);
        assertEquals(0, remainingItems == null ? -1 : remainingItems, "所有视图中的该题引用都应被级联清除");
        assertEquals(2, remainingViews == null ? -1 : remainingViews, "视图定义本身不得被级联删除");

        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM studio_view_def WHERE id IN (?,?) ORDER BY id", Long.class, viewA, viewB);
        assertEquals(List.of(viewA, viewB), ids);
    }

    @Test
    void serviceDeleteThenUndoRestoresQuestionAndViewItemUnderForeignKey() {
        asAdmin();
        long qid = insertQuestion("undo");
        long viewId = insertView("undo", "删除撤回测试视图");
        jdbc.update("INSERT INTO studio_view_item(view_id, question_id, sort_order) VALUES(?,?,?)", viewId, qid, 30);

        Map<String, Object> preview = undoService.preview("QUESTION_DELETE", Map.of("questionIds", List.of(qid)));
        String batchCode = String.valueOf(preview.get("batchCode"));
        batchCodes.add(batchCode);
        undoService.execute(batchCode);

        assertEquals(0, count("SELECT COUNT(*) FROM studio_question WHERE id=?", qid));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_view_item WHERE question_id=?", qid));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_view_def WHERE id=?", viewId));

        undoService.undo(batchCode);

        assertEquals(1, count("SELECT COUNT(*) FROM studio_question WHERE id=?", qid), "撤回应恢复题目本体");
        assertEquals(1, count("SELECT COUNT(*) FROM studio_view_item WHERE view_id=? AND question_id=? AND sort_order=30", viewId, qid),
                "撤回应先恢复题目、再恢复视图题单行，满足外键约束");
    }

    private long insertQuestion(String tag) {
        String qid = "QVFK" + suffix + tag;
        jdbc.update("INSERT INTO studio_question(qid, q_type, stem_md, answer_md, subject_code, max_score, scope_type, uid, created_by) " +
                        "VALUES(?, 'choice', '外键测试题干', 'A', '408', 2, 'USER', ?, ?)", qid, ownerUid, ownerUid);
        return jdbc.queryForObject("SELECT id FROM studio_question WHERE qid=?", Long.class, qid);
    }

    private long insertView(String tag, String name) {
        String viewKey = "vfk-" + suffix + "-" + tag;
        jdbc.update("INSERT INTO studio_view_def(view_key, name, scope_type, uid) VALUES(?, ?, 'USER', ?)", viewKey, name, ownerUid);
        return jdbc.queryForObject("SELECT id FROM studio_view_def WHERE view_key=?", Long.class, viewKey);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private void asAdmin() {
        String uid = ownerUid;
        StudioPrincipal principal = new StudioPrincipal(uid, "fk-test-admin", uid, "", true,
                List.of("study:self", "content:read", "content:write", "system:admin"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}
