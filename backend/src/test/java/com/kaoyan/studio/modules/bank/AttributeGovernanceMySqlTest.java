package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.entity.Tag;
import com.kaoyan.studio.modules.bank.entity.TagCategory;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V42「我的科目 + 固定题型 + 我的标签（按用户隔离）」真实 MySQL 验证（默认跳过，KAOYAN_RUN_DB_TESTS=true 时运行）。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class AttributeGovernanceMySqlTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private QuestionService questionService;
    @Autowired private TagService tagService;
    @Autowired private SubjectDictService subjectDictService;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String prefix = "ms" + suffix;
    private final String uidA = "ma" + suffix;
    private final String uidB = "mb" + suffix;

    @AfterEach
    void cleanup() {
        try {
            jdbc.update("DELETE FROM studio_subsystem WHERE uid IN (?,?)", uidA, uidB);
            jdbc.update("DELETE FROM studio_question_tag WHERE uid IN (?,?) OR tag_id IN (SELECT id FROM (SELECT id FROM studio_tag WHERE uid IN (?,?)) x)", uidA, uidB, uidA, uidB);
            jdbc.update("DELETE FROM studio_question WHERE uid IN (?,?)", uidA, uidB);
            jdbc.update("DELETE FROM studio_tag WHERE uid IN (?,?)", uidA, uidB);
            jdbc.update("DELETE FROM studio_tag_category WHERE uid IN (?,?)", uidA, uidB);
            jdbc.update("DELETE FROM studio_user_subject WHERE uid IN (?,?)", uidA, uidB);
            jdbc.update("DELETE FROM studio_audit_log WHERE uid IN (?,?)", uidA, uidB);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void myTagsStayInsideUidNamespaceAndReadableQuestionsCanBeTaggedBySelf() {
        subjectDictService.seedDefaultsForUser(uidA);
        subjectDictService.seedDefaultsForUser(uidB);
        assertEquals(0, count("SELECT COUNT(*) FROM studio_tag WHERE uid IN (?,?)", uidA, uidB), "新用户只播种默认科目，不预置任何标签");
        long qA = insertLocalQuestion(uidA, "A", "408");
        long qB = insertLocalQuestion(uidB, "B", "408");

        asUser(uidA);
        TagCategory catA = new TagCategory(); catA.setName("A的分类"); catA.setColor("#336699");
        Map<String, Object> savedCatA = tagService.saveCategory(catA);
        Tag tagA = new Tag(); tagA.setCategoryId(((Number) savedCatA.get("id")).longValue()); tagA.setName("同名标签");
        Map<String, Object> savedTagA = tagService.saveTag(tagA);
        long tagAId = ((Number) savedTagA.get("id")).longValue();
        tagService.replaceForQuestion(qA, List.of(tagAId));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_question_tag WHERE uid=? AND question_id=?", uidA, qA));

        asUser(uidB);
        Map<String, Object> catBMap = tagService.saveCategory(tagCategoryOf("B的分类", "#AA5500"));
        Tag tagB = new Tag(); tagB.setCategoryId(((Number) catBMap.get("id")).longValue()); tagB.setName("同名标签");
        Map<String, Object> savedTagB = tagService.saveTag(tagB);
        long tagBId = ((Number) savedTagB.get("id")).longValue();
        assertNotEquals(tagAId, tagBId, "不同用户允许同名标签且 id 不同");

        // B 不能修改 A 的标签或把 A 的标签挂到题上
        Tag renameA = new Tag(); renameA.setId(tagAId); renameA.setCategoryId(((Number) catBMap.get("id")).longValue()); renameA.setName("越权改名");
        assertThrows(BizException.class, () -> tagService.saveTag(renameA));
        assertThrows(BizException.class, () -> tagService.replaceForQuestion(qB, List.of(tagAId)), "不能挂别人的标签");

        // 普通用户 B 可给自己的私有题打自己的标签；A 和 B 对同一道题的标签互不影响
        tagService.replaceForQuestion(qB, List.of(tagBId));
        assertEquals(1, tagService.tagsOfQuestion(uidB, qB).size());
        assertEquals(0, tagService.tagsOfQuestion(uidA, qB).size(), "A 看不到 B 挂在自己题目上的标签");
        List<Map<String, Object>> catList = (List<Map<String, Object>>) tagService.catalog().get("tags");
        assertTrue(catList.stream().allMatch(r -> !tagAIdEquals(r.get("id"), tagAId)), "B 的标签目录不含 A 的标签 id");
    }

    private boolean tagAIdEquals(Object a, long b) { return ((Number) a).longValue() == b; }
    private TagCategory tagCategoryOf(String name, String color) { TagCategory c = new TagCategory(); c.setName(name); c.setColor(color); return c; }

    @Test
    @SuppressWarnings("unchecked")
    void mySubjectsHaveNoBuiltinPrivilegeAndOnlyBlockOnMyReferences() {
        subjectDictService.seedDefaultsForUser(uidA);
        subjectDictService.seedDefaultsForUser(uidB);
        asUser(uidA);

        // 初始 4 个默认科目只是普通本地行，本人无引用时可以删除（如英语 204）
        Map<String, Object> eng = manageRow("204");
        assertNotNull(eng);
        assertFalse(eng.containsKey("gradingProfile"));
        assertEquals(true, eng.get("canDelete"));
        subjectDictService.deleteSubject("english");
        assertNull(manageRow("204"), "英语默认科目在本人确认删除后应被删除且不复活");

        Map<String, Object> custom = subjectDictService.createSubject(Map.of("name", "我的嵌入式", "tagType", "warning"));
        Map<String, Object> engCustom = subjectDictService.createSubject(Map.of("name", "英语阅读专项", "tagType", "info"));
        assertTrue(subjectDictService.isEnglishSubject(uidA, String.valueOf(engCustom.get("code"))), "科目名含英语自动启用官方档位判分，无需手选判分规则");
        String code = String.valueOf(custom.get("code"));
        assertTrue(code.startsWith("s_"));
        assertFalse(subjectDictService.ownsCode(uidB, code), "A 的自定义科目不会自动出现在 B 的字典里");
        assertEquals("我的嵌入式", subjectDictService.labelOf(uidA, code));

        // 他人本地题引用同一 code 字符串也不阻塞 A 删 A 自己的科目定义，且不动他人题目
        long bQid = insertLocalQuestion(uidB, "B-uses", code);

        // 本人本地题引用时阻断，原因含题数与样例题号
        Question q = new Question();
        q.setQType("choice"); q.setStemMd("阻断删除测试题干"); q.setOpts(List.of("A. 1", "B. 2"));
        q.setAnswerMd("A"); q.setMaxScore(new BigDecimal("2"));
        q.setSubjectCode(code); q.setSubjectCodeProvided(true);
        Question saved = questionService.saveQuestion(q, null, null);
        String myQid = saved.getQid();

        Map<String, Object> blockedQ = manageRow(code);
        assertEquals(false, blockedQ.get("canDelete"));
        assertEquals(1, ((Number) blockedQ.get("localQuestionCount")).intValue());
        assertTrue(((Number) blockedQ.get("questionCount")).intValue() >= 1);
        String reasonsQ = String.join(" ", (List<String>) blockedQ.get("deleteBlockReasons"));
        assertTrue(reasonsQ.contains(myQid) && reasonsQ.contains("我的本地题目"), reasonsQ);
        BizException ex = assertThrows(BizException.class, () -> subjectDictService.deleteSubject(code));
        assertEquals(409, ex.getCode());

        // 本人的空间 env.scope 引用独立阻断
        jdbc.update("UPDATE studio_question SET subject_code='408' WHERE id=?", saved.getId());
        String spaceCode = prefix + "sp";
        jdbc.update("INSERT INTO studio_subsystem(code, name, uid, visibility, status, settings_json) VALUES (?,?,?, 'PRIVATE', 'ACTIVE', JSON_OBJECT('env', JSON_OBJECT('scope', ?)))",
                spaceCode, "嵌入式专题空间", uidA, code);
        Map<String, Object> blockedSpace = manageRow(code);
        assertEquals(false, blockedSpace.get("canDelete"));
        assertEquals(1, ((Number) blockedSpace.get("spaceCount")).intValue());
        assertEquals(1, ((Number) blockedSpace.get("mySpaceCount")).intValue());
        assertTrue(String.join(" ", (List<String>) blockedSpace.get("deleteBlockReasons")).contains("嵌入式专题空间"));

        jdbc.update("DELETE FROM studio_subsystem WHERE code=?", spaceCode);
        assertEquals(true, manageRow(code).get("canDelete"));
        subjectDictService.deleteSubject(code);
        assertNull(manageRow(code));
        // B 的题目行不被级联删除或改动
        assertEquals(code, jdbc.queryForObject("SELECT subject_code FROM studio_question WHERE id=?", String.class, bQid));
    }

    @Test
    void qtypesAreFixedAndLegacyTablesAreDropped() {
        asUser(uidA);
        assertEquals("choice", subjectDictService.normalizeAndRequireRegisteredQtype("choice"));
        assertEquals("multi", subjectDictService.normalizeAndRequireRegisteredQtype("MULTI"));
        assertEquals("fill", subjectDictService.normalizeAndRequireRegisteredQtype("fill"));
        assertEquals("essay", subjectDictService.normalizeAndRequireRegisteredQtype("essay"));
        for (String bad : List.of("judge", "custom_type", "computer", "")) {
            assertThrows(BizException.class, () -> subjectDictService.normalizeAndRequireRegisteredQtype(bad));
        }
        Map<String, Object> cat = subjectDictService.catalog();
        assertEquals(4, ((List<?>) cat.get("qtypes")).size());
        assertEquals(true, cat.get("canManage"));

        List<String> dropped = List.of("studio_subject_dict", "studio_qtype_dict", "studio_subject_proposal",
                "studio_question_release", "studio_question_import", "studio_bank_release", "studio_bank_release_item", "studio_bank_import",
                "studio_personal_category", "studio_question_personal_category");
        for (String table : dropped) {
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?", Integer.class, table);
            assertEquals(0, n == null ? 0 : n, "旧表应已被 V41 删除：" + table);
        }
        Integer userSubjTable = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='studio_user_subject'", Integer.class);
        assertEquals(1, userSubjTable);
        Integer profileCols = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND ((table_name='studio_user_subject' AND column_name='grading_profile') OR (table_name='studio_share_pack_item' AND column_name='subject_profile'))", Integer.class);
        assertEquals(0, profileCols);
    }

    @Test
    @SuppressWarnings("unchecked")
    void publicSpaceBoundSubjectIsAutoProvisionedAndCannotBeDeletedByUser() {
        subjectDictService.seedDefaultsForUser(uidA);
        String code = prefix + "pub";
        String spaceCode = prefix + "pubsp";
        String spaceName = "公共科目空间" + prefix;
        jdbc.update("INSERT INTO studio_subsystem(code, name, uid, visibility, status, settings_json) VALUES (?,?,NULL,'PUBLIC','ACTIVE', JSON_OBJECT('env', JSON_OBJECT('scope', ?)))",
                spaceCode, spaceName, code);
        try {
            asUser(uidA);
            assertFalse(subjectDictService.ownsCode(uidA, code), "前置：本人的科目表里没有该公共空间绑定的科目");

            // 读取「我的科目」时自动补齐，保证空间预设的科目一定有对应数据行
            Map<String, Object> row = manageRow(code);
            assertNotNull(row, "公共空间绑定的科目必须自动出现在我的科目中");
            assertEquals(true, row.get("boundByPublicSpace"));
            assertEquals(false, row.get("canDelete"));
            assertTrue(String.join(" ", (List<String>) row.get("deleteBlockReasons")).contains(spaceName));

            Map<String, Object> cat = subjectDictService.catalog();
            List<Map<String, Object>> subs = (List<Map<String, Object>>) cat.get("subjects");
            assertTrue(subs.stream().anyMatch(s -> code.equals(String.valueOf(s.get("code")))), "字典目录也必须含该科目");

            // 用户无权删除公共空间绑定的科目
            BizException ex = assertThrows(BizException.class, () -> subjectDictService.deleteSubject(code));
            assertEquals(409, ex.getCode());
            assertNotNull(manageRow(code));

            // 管理员把空间改为私有后，公共绑定解除，用户才能删除
            jdbc.update("UPDATE studio_subsystem SET visibility='PRIVATE', uid=? WHERE code=?", uidB, spaceCode);
            assertEquals(true, manageRow(code).get("canDelete"));
            subjectDictService.deleteSubject(code);
            assertNull(manageRow(code), "公共空间改为私有后，用户删除的科目不应被自动补齐复活");
        } finally {
            jdbc.update("DELETE FROM studio_subsystem WHERE code=?", spaceCode);
        }
    }

    private Map<String, Object> manageRow(String code) {
        return subjectDictService.manageList().stream().filter(r -> code.equals(String.valueOf(r.get("code")))).findFirst().orElse(null);
    }

    private long insertLocalQuestion(String ownerUid, String tag, String subjectCode) {
        String qid = "Q" + prefix + tag;
        jdbc.update("INSERT INTO studio_question(qid, q_type, stem_md, answer_md, subject_code, max_score, scope_type, uid, created_by) VALUES(?,?, '简答', 'A', ?, 2, 'USER', ?, ?)",
                qid, "choice", subjectCode, ownerUid, ownerUid);
        return jdbc.queryForObject("SELECT id FROM studio_question WHERE qid=?", Long.class, qid);
    }

    private void asUser(String uid) {
        StudioPrincipal p = new StudioPrincipal(uid, "test-" + uid, uid, "", true, List.of("study:self", "library:own", "content:read"));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private int count(String sql, Object... args) {
        Integer v = jdbc.queryForObject(sql, Integer.class, args);
        return v == null ? 0 : v;
    }
}


