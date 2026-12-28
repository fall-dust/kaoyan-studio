package com.kaoyan.studio.modules.governance;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.paper.ViewService;
import com.kaoyan.studio.security.OwnershipGuard;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 共享边界真实 MySQL 验证（默认跳过，KAOYAN_RUN_DB_TESTS=true 时运行）：
 * 1) 私有 USER 题不因挂载进公共库而跨用户可读；
 * 2) 挂载进本人视图的 SYSTEM 题在移出来源库后仍可读；
 * 3) 共享包发布强制 confirmPublic 与字段白名单、缺图拒绝发布并清理已复制文件、不可读题不能越权发布。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class ShareReadinessBoundaryMySqlTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private QuestionService questionService;
    @Autowired private BankService bankService;
    @Autowired private SubjectDictService subjectDictService;
    @Autowired private ViewService viewService;
    @Autowired private SharePackService packService;
    @Autowired private OwnershipGuard guard;
    @Value("${kaoyan.upload-dir}") private String uploadDir;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String prefix = "shr" + suffix;
    private final String uidA = "u" + suffix + "a";
    private final String uidB = "u" + suffix + "b";
    private final String adminUid = "adm" + suffix;

    @AfterEach
    void cleanup() {
        try {
            List<Long> packIds = jdbc.queryForList("SELECT id FROM studio_share_pack WHERE author_uid IN (?,?,?)", Long.class, uidA, uidB, adminUid);
            List<String> packUids = jdbc.queryForList("SELECT pack_uid FROM studio_share_pack WHERE author_uid IN (?,?,?)", String.class, uidA, uidB, adminUid);
            for (Long pid : packIds) {
                jdbc.update("DELETE FROM studio_share_pack_import_item WHERE import_id IN (SELECT id FROM studio_share_pack_import WHERE pack_id=?)", pid);
                jdbc.update("DELETE FROM studio_share_pack_import WHERE pack_id=?", pid);
                jdbc.update("DELETE FROM studio_share_pack_item WHERE pack_id=?", pid);
            }
            jdbc.update("DELETE FROM studio_share_pack WHERE author_uid IN (?,?,?)", uidA, uidB, adminUid);
            List<Long> qids = jdbc.queryForList("SELECT id FROM studio_question WHERE qid LIKE ? OR created_by IN (?,?,?)", Long.class, "Q" + prefix + "%", uidA, uidB, adminUid);
            List<Long> viewIds = jdbc.queryForList("SELECT id FROM studio_view_def WHERE view_key LIKE ? OR uid IN (?,?)", Long.class, prefix + "%", uidA, uidB);
            List<Long> bankIds = jdbc.queryForList("SELECT id FROM studio_bank WHERE code LIKE ? OR uid IN (?,?)", Long.class, prefix + "%", uidA, uidB);
            for (Long vid : viewIds) {
                jdbc.update("DELETE FROM studio_view_item WHERE view_id=?", vid);
                jdbc.update("DELETE FROM studio_view_source WHERE view_id=?", vid);
            }
            if (!viewIds.isEmpty()) jdbc.update("DELETE FROM studio_view_def WHERE id IN (" + marks(viewIds.size()) + ")", viewIds.toArray());
            for (Long qid : qids) {
                jdbc.update("DELETE FROM studio_view_item WHERE question_id=?", qid);
                jdbc.update("DELETE FROM studio_answer_record WHERE question_id=?", qid);
            }
            for (Long bid : bankIds) {
                jdbc.update("DELETE FROM studio_bank_item WHERE bank_id=?", bid);
                jdbc.update("DELETE FROM studio_view_source WHERE bank_id=?", bid);
                jdbc.update("DELETE FROM studio_bank WHERE id=?", bid);
            }
            jdbc.update("DELETE FROM studio_question WHERE qid LIKE ? OR created_by IN (?,?,?)", "Q" + prefix + "%", uidA, uidB, adminUid);
            jdbc.update("DELETE FROM studio_undo_batch WHERE uid IN (?,?)", uidA, uidB);
            jdbc.update("DELETE FROM studio_user_subject WHERE uid IN (?,?,?)", uidA, uidB, adminUid);
            jdbc.update("DELETE FROM studio_audit_log WHERE uid IN (?,?,?)", uidA, uidB, adminUid);

            Path uploadBase = Path.of(uploadDir).toAbsolutePath().normalize();
            for (String pu : packUids) deleteTree(uploadBase.resolve("shared").resolve(pu));
            deleteTree(uploadBase.resolve("reltest" + suffix));
        } catch (Exception ignored) {
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void privateUserQuestionNeverLeaksThroughBankMembership() {
        subjectDictService.seedDefaultsForUser(uidA);
        subjectDictService.seedDefaultsForUser(uidB);
        asUser(uidA);
        long qA = createPrivateQuestionAsA();

        long sysBank = insertBank("sysbank", "SYSTEM", null);
        asUser(adminUid, true);
        assertEquals(403, assertThrows(BizException.class, () -> bankService.addMembers(sysBank, List.of(qA))).getCode());
        assertThrows(BizException.class, () -> bankService.addMembers(sysBank, List.of(qA)));

        jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id, sort_order) VALUES(?,?,10)", sysBank, qA);
        asUser(uidB, false);
        assertThrows(BizException.class, () -> questionService.detail(qA));
        assertTrue(guard.filterReadableIds(List.of(qA)).isEmpty());
        List<Map<String, Object>> byBank = questionService.listByBank(sysBank, null, null, null, null);
        assertTrue(byBank.stream().noneMatch(r -> qA == ((Number) r.get("id")).longValue()));
    }

    @Test
    void viewMountedSystemQuestionSurvivesSourceRemovalAndBrokenSourceIsSkipped() {
        long sysQ = insertSystemQuestion("viewq", "408");
        long sysBank = insertBank("src-sysbank", "SYSTEM", null);
        jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id, sort_order) VALUES(?,?,10)", sysBank, sysQ);

        jdbc.update("INSERT INTO studio_view_def(view_key, name, scope_type, uid) VALUES(?,?, 'USER', ?)", prefix + "v1", "快照测试视图", uidA);
        Long viewId = jdbc.queryForObject("SELECT id FROM studio_view_def WHERE view_key=?", Long.class, prefix + "v1");
        jdbc.update("INSERT INTO studio_view_item(view_id, question_id, sort_order) VALUES(?,?,10)", viewId, sysQ);
        jdbc.update("INSERT INTO studio_view_source(view_id, bank_id) VALUES(?,?)", viewId, sysBank);

        asUser(uidA, false);
        assertTrue(guard.filterReadableIds(List.of(sysQ)).contains(sysQ));
        jdbc.update("DELETE FROM studio_bank WHERE id=?", sysBank);
        assertTrue(guard.filterReadableIds(List.of(sysQ)).contains(sysQ));
        assertEquals(1, viewService.listItems(viewId).size());

        long bPrivBank = insertBank("b-priv-for-src", "USER", uidB);
        jdbc.update("INSERT INTO studio_view_source(view_id, bank_id) VALUES(?,?)", viewId, bPrivBank);
        List<Map<String, Object>> srcs = viewService.sourceBanks(viewId);
        assertTrue(srcs.stream().noneMatch(s -> bPrivBank == ((Number) s.get("bankId")).longValue()));
        assertEquals(0, ((Number) viewService.syncCandidates(viewId, null).get("totalNew")).intValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void packPublishWhitelistBrokenAssetCleanupAndCrossUserPublishBoundary() throws Exception {
        subjectDictService.seedDefaultsForUser(uidA);
        subjectDictService.seedDefaultsForUser(uidB);
        subjectDictService.seedDefaultsForUser(adminUid);
        Path dir = Path.of(uploadDir).toAbsolutePath().normalize().resolve("reltest" + suffix);
        Files.createDirectories(dir);
        Files.write(dir.resolve("fig.png"), Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="));
        String imgUrl = "/uploads/reltest" + suffix + "/fig.png";

        asUser(uidA, false);
        Question body = new Question();
        body.setQType("choice"); body.setStemMd("包含快照图的私有题干 ![图](" + imgUrl + ")");
        body.setOpts(List.of("A. 甲", "B. 乙")); body.setAnswerMd("B"); body.setAnalysisMd("选 B");
        body.setSubjectCode("408"); body.setSubjectCodeProvided(true);
        body.setBookName("来源讲义"); body.setSourceNote("未审来源备注");
        body.setMeta(Map.of("notes", "TOP_SECRET_NOTE"));
        long qid = questionService.saveQuestion(body, null, null).getId();

        // 未确认来源字段时 bookName 也不进投影；确认后进入
        Map<String, Object> pub = packService.publish(Map.of(
                "title", "白名单测试包", "questionIds", List.of(qid), "confirmPublic", true));
        Map<String, Object> itemBody = (Map<String, Object>) ((List<Map<String, Object>>) pub.get("items")).get(0).get("body");
        assertFalse(itemBody.containsKey("bookName"));
        assertFalse(itemBody.containsKey("meta"));
        assertFalse(itemBody.containsKey("sourceNote"));
        assertFalse(itemBody.containsKey("subjectCode"));
        assertEquals("B", itemBody.get("correctLetters"));

        // B 不能发布 A 的私有题（即使知道 ID）
        asUser(uidB, false);
        assertThrows(BizException.class, () -> packService.publish(Map.of(
                "title", "越权包", "questionIds", List.of(qid), "confirmPublic", true)));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_share_pack WHERE title='越权包'"));

        // 坏图拒绝发布并清理本次已复制到新包目录的文件
        asUser(uidA, false);
        int sharedDirsBefore = countSharedDirs();
        jdbc.update("UPDATE studio_question SET stem_md=? WHERE id=?", "坏图 ![x](/uploads/reltest" + suffix + "/missing.png) 和 ![y](" + imgUrl + ")", qid);
        assertThrows(BizException.class, () -> packService.publish(Map.of(
                "title", "坏图包", "questionIds", List.of(qid), "confirmPublic", true)));
        assertEquals(sharedDirsBefore, countSharedDirs(), "发布失败不得残留新建的 shared/<packUid> 资产目录");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_share_pack WHERE title='坏图包'"));
    }

    private int countSharedDirs() throws Exception {
        Path shared = Path.of(uploadDir).toAbsolutePath().normalize().resolve("shared");
        if (!Files.exists(shared)) return 0;
        try (var s = Files.list(shared)) {
            return (int) s.filter(Files::isDirectory).count();
        }
    }

    private long createPrivateQuestionAsA() {
        Question q = new Question();
        q.setQType("choice"); q.setStemMd("A的私有题干-" + suffix); q.setOpts(List.of("A. 甲", "B. 乙"));
        q.setAnswerMd("A"); q.setSubjectCode("408"); q.setSubjectCodeProvided(true);
        q.setMeta(Map.of("notes", "A的私有批注")); q.setMaxScore(new BigDecimal("2"));
        return questionService.saveQuestion(q, null, null).getId();
    }

    private long insertSystemQuestion(String tag, String subjectCode) {
        String qid = "Q" + prefix + tag;
        jdbc.update("INSERT INTO studio_question(qid, q_type, stem_md, answer_md, subject_code, max_score, scope_type, created_by) VALUES(?,?,?, 'A', ?, 2, 'SYSTEM', ?)",
                qid, "choice", "SYSTEM-" + tag + "-" + suffix, subjectCode, adminUid);
        return jdbc.queryForObject("SELECT id FROM studio_question WHERE qid=?", Long.class, qid);
    }

    private long insertBank(String codeTag, String scope, String uid) {
        String code = prefix + "-" + codeTag;
        jdbc.update("INSERT INTO studio_bank(code, name, kind, scope_type, uid) VALUES(?,?, 'CUSTOM', ?, ?)", code, "测试库-" + codeTag, scope, uid);
        return jdbc.queryForObject("SELECT id FROM studio_bank WHERE code=?", Long.class, code);
    }

    private void asUser(String uid, boolean admin) {
        List<String> auths = admin ? List.of("study:self", "library:own", "content:read", "content:write") : List.of("study:self", "library:own", "content:read");
        StudioPrincipal p = new StudioPrincipal(uid, "test-" + uid, uid, "", true, auths);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private void asUser(String uid) { asUser(uid, false); }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir)) return;
        try (var s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
        } catch (Exception ignored) {}
    }

    private static String marks(int n) { return String.join(",", Collections.nCopies(n, "?")); }

    private int count(String sql, Object... args) {
        Integer v = jdbc.queryForObject(sql, Integer.class, args);
        return v == null ? 0 : v;
    }
}

