package com.kaoyan.studio.modules.governance;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.bank.TagService;
import com.kaoyan.studio.modules.bank.entity.Bank;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.note.NoteService;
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
 * V41 统一共享包真实闭环验证（默认跳过，KAOYAN_RUN_DB_TESTS=true 时执行）：
 * 一次发布一个任意题量的不可变包；复制引入生成接收方本地题与本地科目；同目标重复引入幂等；撤回不影响已复制题。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class SharingClosedLoopMySqlTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired QuestionService questionService;
    @Autowired BankService bankService;
    @Autowired SubjectDictService subjectDictService;
    @Autowired TagService tagService;
    @Autowired NoteService noteService;
    @Autowired SharePackService packs;
    @Value("${kaoyan.upload-dir}") String uploadDir;

    final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    final String uidA = "sa" + suffix;
    final String uidB = "sb" + suffix;
    final String uidC = "sc" + suffix;

    @AfterEach
    void cleanup() {
        try {
            List<Long> packIds = jdbc.queryForList("SELECT id FROM studio_share_pack WHERE author_uid IN (?,?,?)", Long.class, uidA, uidB, uidC);
            List<String> packUids = jdbc.queryForList("SELECT pack_uid FROM studio_share_pack WHERE author_uid IN (?,?,?)", String.class, uidA, uidB, uidC);
            for (Long pid : packIds) {
                jdbc.update("DELETE FROM studio_share_pack_import_item WHERE import_id IN (SELECT id FROM studio_share_pack_import WHERE pack_id=?)", pid);
                jdbc.update("DELETE FROM studio_share_pack_import WHERE pack_id=?", pid);
                jdbc.update("DELETE FROM studio_share_pack_item WHERE pack_id=?", pid);
            }
            jdbc.update("DELETE FROM studio_share_pack WHERE author_uid IN (?,?,?)", uidA, uidB, uidC);
            List<Long> bankIds = jdbc.queryForList("SELECT id FROM studio_bank WHERE uid IN (?,?,?)", Long.class, uidA, uidB, uidC);
            for (Long bid : bankIds) jdbc.update("DELETE FROM studio_bank_item WHERE bank_id=?", bid);
            jdbc.update("DELETE FROM studio_bank WHERE uid IN (?,?,?)", uidA, uidB, uidC);
            List<Long> nIds = jdbc.queryForList("SELECT id FROM studio_note WHERE uid IN (?,?,?)", Long.class, uidA, uidB, uidC);
            for (Long nid : nIds) jdbc.update("DELETE FROM studio_note_question WHERE note_id=?", nid);
            jdbc.update("DELETE FROM studio_note WHERE uid IN (?,?,?)", uidA, uidB, uidC);
            jdbc.update("DELETE FROM studio_question_tag WHERE uid IN (?,?,?)", uidA, uidB, uidC);
            jdbc.update("DELETE FROM studio_tag WHERE uid IN (?,?,?)", uidA, uidB, uidC);
            jdbc.update("DELETE FROM studio_tag_category WHERE uid IN (?,?,?)", uidA, uidB, uidC);
            jdbc.update("DELETE FROM studio_question WHERE created_by IN (?,?,?) OR uid IN (?,?,?)", uidA, uidB, uidC, uidA, uidB, uidC);
            jdbc.update("DELETE FROM studio_user_subject WHERE uid IN (?,?,?)", uidA, uidB, uidC);
            jdbc.update("DELETE FROM studio_audit_log WHERE uid IN (?,?,?)", uidA, uidB, uidC);
            Path base = Path.of(uploadDir).toAbsolutePath().normalize();
            for (String id : packUids) deleteTree(base.resolve("shared").resolve(id));
            deleteTree(base.resolve("packtest" + suffix));
        } finally { SecurityContextHolder.clearContext(); }
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishArbitraryPackImportCopyIdempotentAndWithdrawKeepsCopies() throws Exception {
        subjectDictService.seedDefaultsForUser(uidA);
        subjectDictService.seedDefaultsForUser(uidB);
        subjectDictService.seedDefaultsForUser(uidC);
        Path sourceDir = Path.of(uploadDir).toAbsolutePath().normalize().resolve("packtest" + suffix);
        Files.createDirectories(sourceDir);
        Files.write(sourceDir.resolve("q.png"), new byte[]{1, 2, 3, 4, 5});
        String sourceImgUrl = "/uploads/packtest" + suffix + "/q.png";

        // A 新建两个 B 没有的科目（政治经济学专题、考研英语翻译）和三个我的标签
        as(uidA, false);
        Map<String, Object> subjA = subjectDictService.createSubject(Map.of("name", "政治经济学专题", "tagType", "warning"));
        String customCodeA = String.valueOf(subjA.get("code"));
        Map<String, Object> subjEngA = subjectDictService.createSubject(Map.of("name", "考研英语翻译", "tagType", "info"));
        String engCodeA = String.valueOf(subjEngA.get("code"));
        assertTrue(subjectDictService.isEnglishSubject(uidA, engCodeA), "名称含英语的自定义科目自动识别英语档位判分");
        long q1 = createLocalQuestion(uidA, "第一道结构题 ![图](" + sourceImgUrl + ")", "A", customCodeA, "内部讲义");
        long q2 = createLocalQuestion(uidA, "第二道英语翻译题", "略", engCodeA, null, "essay");

        long catKaodian = createMyTag(uidA, "考点精练", "#AA3366", "马原核心");
        createMyTag(uidA, "考点精练", "#AA3366", "长难句");
        long catChongci = createMyTag(uidA, "复习策略", "#3366AA", "冲刺必背");
        tagService.replaceForQuestion(q1, List.of(jdbc.queryForObject("SELECT id FROM studio_tag WHERE uid=? AND name='马原核心'", Long.class, uidA), catChongci));
        tagService.replaceForQuestion(q2, List.of(jdbc.queryForObject("SELECT id FROM studio_tag WHERE uid=? AND name='长难句'", Long.class, uidA)));

        // 未确认公开拒绝发布；单题也合法；同次组两题生成一个包
        Map<String, Object> badReq = new HashMap<>();
        badReq.put("title", "未确认包"); badReq.put("questionIds", List.of(q1));
        assertThrows(BizException.class, () -> packs.publish(badReq));

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("title", "计算机与英语混合包"); req.put("description", "两道题组合介绍"); req.put("questionIds", List.of(q1, q2));
        req.put("optionalFields", List.of("bookName"));
        req.put("labels", List.of(Map.of("name", "冲刺包", "color", "#336699")));
        req.put("confirmPublic", true);
        Map<String, Object> published = packs.publish(req);
        String packUid = String.valueOf(published.get("packUid"));
        assertEquals("计算机与英语混合包", published.get("title"));
        assertEquals(2, ((List<?>) published.get("items")).size());
        assertEquals(List.of("冲刺包"), ((List<Map<String, Object>>) published.get("labels")).stream().map(m -> m.get("name")).toList());

        List<Map<String, Object>> items = (List<Map<String, Object>>) published.get("items");
        Map<String, Object> item1Body = (Map<String, Object>) items.get(0).get("body");
        assertTrue(String.valueOf(item1Body.get("stemMd")).contains("/uploads/shared/" + packUid + "/"));
        assertFalse(String.valueOf(item1Body.get("stemMd")).contains(sourceImgUrl));
        assertFalse(item1Body.containsKey("meta"));
        assertFalse(item1Body.containsKey("subjectCode"), "包项 body 不携带作者本地科目代码");
        assertEquals("内部讲义", item1Body.get("bookName"));
        Map<String, Object> snapSubject = (Map<String, Object>) items.get(0).get("subject");
        assertEquals("政治经济学专题", snapSubject.get("name"));
        assertFalse(snapSubject.containsKey("profile"));
        Map<String, Object> fieldSummary = (Map<String, Object>) published.get("fieldSummary");
        assertEquals(2, ((List<?>) fieldSummary.get("subjects")).size());
        assertEquals(3, ((List<?>) fieldSummary.get("tags")).size(), "fieldSummary 汇总包内全部题目标签");
        assertTrue(((List<Map<String, Object>>) fieldSummary.get("sources")).stream().anyMatch(s -> "bookName".equals(s.get("field"))));
        String packAssetUrl = String.valueOf(item1Body.get("stemMd")).replaceAll(".*\\((/uploads/[^)]+)\\).*", "$1");
        Path packAssetPath = Path.of(uploadDir).toAbsolutePath().normalize().resolve(packAssetUrl.substring(9));
        assertTrue(Files.isRegularFile(packAssetPath));

        // 市场里 B、C 可发现该包，但 B 仍不可读 A 的原私有题
        as(uidB, false);
        Map<String, Object> market = packs.market("混合包", null, 1, 20);
        assertTrue(((List<Map<String, Object>>) market.get("list")).stream().anyMatch(p -> packUid.equals(p.get("packUid"))));
        assertThrows(BizException.class, () -> questionService.detail(q1));
        assertThrows(BizException.class, () -> packs.withdraw(packUid), "非作者不能撤回他人共享包");

        // B 引入前没有这些科目和标签；引入后自动在我的科目与我的标签里新建并挂到 B 的本地副本上
        assertEquals(0, count("SELECT COUNT(*) FROM studio_user_subject WHERE uid=? AND name IN ('政治经济学专题','考研英语翻译')", uidB));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_tag WHERE uid=?", uidB));
        Map<String, Object> imp1 = packs.importPack(packUid, Map.of("targetMode", "NEW_BANK"));
        assertEquals(2, imp1.get("createdCount"));
        assertEquals(0, imp1.get("reusedCount"));
        long bankB = ((Number) imp1.get("localBankId")).longValue();
        assertEquals(uidB, jdbc.queryForObject("SELECT uid FROM studio_bank WHERE id=?", String.class, bankB));

        assertTrue(((Number) imp1.get("createdSubjectCount")).intValue() >= 2);
        assertEquals(3, imp1.get("createdTagCount"));
        assertEquals(2, imp1.get("createdTagCategoryCount"));

        String codeB1 = jdbc.queryForObject("SELECT subject_code FROM studio_question WHERE uid=? AND stem_md LIKE '第一道%'", String.class, uidB);
        String codeB2 = jdbc.queryForObject("SELECT subject_code FROM studio_question WHERE uid=? AND stem_md LIKE '第二道%'", String.class, uidB);
        assertEquals("政治经济学专题", subjectDictService.labelOf(uidB, codeB1));
        assertEquals("考研英语翻译", subjectDictService.labelOf(uidB, codeB2));
        assertTrue(subjectDictService.isEnglishSubject(uidB, codeB2), "引入后英语科目按名称自动启用官方档位判分");

        List<Long> copiedIds = (List<Long>) imp1.get("localQuestionIds");
        Map<String, Object> local1 = questionService.detail(copiedIds.get(0));
        assertEquals(uidB, local1.get("uid"));
        assertEquals("USER", local1.get("scopeType"));
        assertNull(local1.get("meta"));
        assertTrue(local1.get("myMeta").toString().indexOf("personal") < 0);
        List<String> bTagsOnQ1 = jdbc.queryForList("SELECT t.name FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id AND t.uid=qt.uid WHERE qt.uid=? AND qt.question_id=? ORDER BY t.name", String.class, uidB, copiedIds.get(0));
        assertEquals(List.of("冲刺必背", "马原核心"), bTagsOnQ1);
        assertEquals(0, count("SELECT COUNT(*) FROM studio_question_tag WHERE uid=? AND tag_id IN (SELECT id FROM studio_tag WHERE uid=?)", uidB, uidA), "B 的映射只挂 B 自己的 tag id");

        // B 修改本地副本标签后重复引入：幂等复用，不覆盖 B 本地题干也不覆盖 B 改过的标签
        Long bCustomTag = createMyTag(uidB, "复习策略", "#3366AA", "B自己加的标签");
        tagService.replaceForQuestion(copiedIds.get(0), List.of(bCustomTag));
        jdbc.update("UPDATE studio_question SET stem_md='B本地改过的题干' WHERE id=?", copiedIds.get(0));
        Map<String, Object> impDup = packs.importPack(packUid, Map.of("targetMode", "EXISTING_BANK", "bankId", bankB));
        assertEquals(0, impDup.get("createdCount"));
        assertEquals(2, impDup.get("reusedCount"));
        assertEquals(0, impDup.get("syncedTagCount"));
        assertEquals(bankB, impDup.get("localBankId"));
        assertEquals("B本地改过的题干", jdbc.queryForObject("SELECT stem_md FROM studio_question WHERE id=?", String.class, copiedIds.get(0)));
        assertEquals(List.of("B自己加的标签"), jdbc.queryForList("SELECT t.name FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id WHERE qt.uid=? AND qt.question_id=?", String.class, uidB, copiedIds.get(0)));
        assertEquals(2, count("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=?", bankB), "同一题库成员不重复膨胀");

        // C 引入时选择 syncTags=false：只同步科目，不同步标签
        as(uidC, false);
        Map<String, Object> impCNoTags = packs.importPack(packUid, Map.of("targetMode", "NEW_BANK", "bankName", "C无标签引入", "syncTags", false));
        List<Long> cLocalIds = (List<Long>) impCNoTags.get("localQuestionIds");
        assertEquals(0, count("SELECT COUNT(*) FROM studio_question_tag WHERE uid=? AND question_id IN (?,?)", uidC, cLocalIds.get(0), cLocalIds.get(1)));

        // C 分两次勾选引入（先第1项再第2项）到同一目标库：逐项幂等，不同题目不串用
        as(uidC, false);
        long itemId0 = ((Number) items.get(0).get("itemId")).longValue();
        long itemId1 = ((Number) items.get(1).get("itemId")).longValue();
        Map<String, Object> cFirst = packs.importPack(packUid, Map.of("targetMode", "NEW_BANK", "bankName", "C的引入库", "itemIds", List.of(itemId0)));
        long bankC = ((Number) cFirst.get("localBankId")).longValue();
        // 默认开启跨题库防重：itemId0 已被 C 引入过，即使换新建题库也直接复用原本地副本，不重复建题
        assertEquals(0, cFirst.get("createdCount"));
        assertEquals(1, cFirst.get("reusedCount"));
        assertEquals(cLocalIds.get(0), jdbc.queryForObject("SELECT question_id FROM studio_bank_item WHERE bank_id=? LIMIT 1", Long.class, bankC));
        Map<String, Object> cSecond = packs.importPack(packUid, Map.of("targetMode", "EXISTING_BANK", "bankId", bankC, "itemIds", List.of(itemId0, itemId1)));
        assertEquals(0, cSecond.get("createdCount"), "itemId1 此前在 C无标签引入 库已建过本地题，跨库默认复用");
        assertEquals(2, cSecond.get("reusedCount"));
        assertEquals(2, count("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=?", bankC), "C的引入库应装入复用的两道题");
        assertEquals(2, count("SELECT COUNT(*) FROM studio_question WHERE uid=? AND scope_type='USER'", uidC), "C 跨库重复引入后总本地题数仍为 2，未膨胀");

        // 显式 dedupe=false 时允许强制再复制一份新题；预览接口与实际引入一致
        as(uidB, false);
        Map<String, Object> crossBankPreview = packs.previewImport(packUid, Map.of("targetMode", "NEW_BANK", "bankName", "B第二库"));
        assertEquals(0, crossBankPreview.get("createCount"), "B 已引入过整包，换库预览新建数应为 0");
        assertEquals(2, crossBankPreview.get("reuseCount"), "B 换库预览应全部复用已有本地副本");
        long totalBeforeB2 = count("SELECT COUNT(*) FROM studio_question WHERE uid=?", uidB);
        Map<String, Object> bCrossBank = packs.importPack(packUid, Map.of("targetMode", "NEW_BANK", "bankName", "B第二库"));
        assertEquals(0, bCrossBank.get("createdCount"));
        assertEquals(2, bCrossBank.get("reusedCount"));
        assertEquals(totalBeforeB2, count("SELECT COUNT(*) FROM studio_question WHERE uid=?", uidB), "跨库默认复用不得新建重复本地题");
        Map<String, Object> bForceCopy = packs.importPack(packUid, Map.of("targetMode", "EXISTING_BANK", "bankId", bankB, "dedupe", false));
        assertEquals(2, bForceCopy.get("createdCount"), "显式关闭去重时才允许强制新建副本");
        Map<String, Object> emptyPreview = packs.previewImport(packUid, Map.of("targetMode", "NEW_BANK", "itemIds", List.of()));
        assertEquals(0, emptyPreview.get("selectedCount"));

        // 跨包同内容去重（含带图题图片被复制到不同 packUid 目录的场景）：C 原封不动引入过两题，
        // A 把同样两题另发一个新包后，C 引入新包应全部按内容指纹复用，不新建本地题
        as(uidA, false);
        Map<String, Object> pub2 = new LinkedHashMap<>();
        pub2.put("title", "同题补发新包"); pub2.put("questionIds", List.of(q1, q2)); pub2.put("confirmPublic", true);
        Map<String, Object> pack2 = packs.publish(pub2);
        as(uidC, false);
        Map<String, Object> preview2 = packs.previewImport(String.valueOf(pack2.get("packUid")), Map.of("targetMode", "NEW_BANK"));
        assertEquals(0, preview2.get("createCount"));
        assertEquals(2, preview2.get("reusedSimilarCount"), "不同包（含不同共享目录题图）里的同内容题应识别为本地同内容复用");
        Map<String, Object> imp2 = packs.importPack(String.valueOf(pack2.get("packUid")), Map.of("targetMode", "NEW_BANK", "bankName", "C跨包同题库"));
        assertEquals(0, imp2.get("createdCount"));
        assertEquals(2, imp2.get("reusedSimilarCount"));
        assertEquals(List.of(cLocalIds.get(0), cLocalIds.get(1)), imp2.get("localQuestionIds"));

        // 已删除题库的残留题本体（仍留有 studio_question 行、供撤回恢复用，但已不属于任何现存题库）不算「本地已有题」
        as(uidC, false);
        long orphanSourceQ = createLocalQuestion(uidC, "孤儿题内容去重测试题干", "A", "408", null, "choice");
        Map<String, Object> pubOrphan = new LinkedHashMap<>();
        pubOrphan.put("title", "孤儿题验证包"); pubOrphan.put("questionIds", List.of(orphanSourceQ)); pubOrphan.put("confirmPublic", true);
        Map<String, Object> packOrphan = packs.publish(pubOrphan);
        Map<String, Object> impOrphan1 = packs.importPack(String.valueOf(packOrphan.get("packUid")), Map.of("targetMode", "NEW_BANK", "bankName", "C孤儿题源库", "syncTags", false));
        long bankOrphan = ((Number) impOrphan1.get("localBankId")).longValue();
        // 模拟删除题库：只删题库成员关系，保留本地题本体（与 BANK_DELETE 一致）
        jdbc.update("DELETE FROM studio_bank_item WHERE bank_id=?", bankOrphan);
        Map<String, Object> prevAfterBankDeleted = packs.previewImport(String.valueOf(packOrphan.get("packUid")), Map.of("targetMode", "NEW_BANK"));
        assertEquals(1, prevAfterBankDeleted.get("createCount"), "本地题已不属于任何现存题库时，去重预览不得误判为已有题复用");
        assertEquals(0, prevAfterBankDeleted.get("reuseCount"));
        Map<String, Object> impAfterBankDeleted = packs.importPack(String.valueOf(packOrphan.get("packUid")), Map.of("targetMode", "NEW_BANK", "bankName", "C孤儿题新库", "syncTags", false));
        assertEquals(1, impAfterBankDeleted.get("createdCount"), "已删题库的残留题本体不应被复用进新题库");
        assertFalse(((List<Long>) impAfterBankDeleted.get("localQuestionIds")).contains(impOrphan1.get("localQuestionIds") instanceof List<?> l ? l.get(0) : null));

        // 作者撤回后：包从市场消失、非作者不可看详情、新用户不可再引入；已复制题与图片文件保持不变
        as(uidA, false);
        packs.withdraw(packUid);
        // 撤回不触碰作者本地源题上的标签，也不动 B 已同步的标签
        assertEquals(2, count("SELECT COUNT(*) FROM studio_question_tag WHERE uid=? AND question_id=?", uidA, q1));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_question_tag WHERE uid=? AND question_id=?", uidB, copiedIds.get(0)));

        as(uidC, false);
        assertTrue(((List<Map<String, Object>>) packs.market("混合包", null, 1, 20).get("list")).isEmpty());
        BizException detailEx = assertThrows(BizException.class, () -> packs.detail(packUid));
        assertEquals(404, detailEx.getCode());
        BizException importEx = assertThrows(BizException.class, () -> packs.importPack(packUid, Map.of("targetMode", "NEW_BANK")));
        assertEquals(409, importEx.getCode());

        as(uidB, false);
        assertEquals("B本地改过的题干", jdbc.queryForObject("SELECT stem_md FROM studio_question WHERE id=?", String.class, copiedIds.get(0)));
        assertTrue(Files.isRegularFile(packAssetPath), "撤回后共享包资产文件保留，供已引入者阅读");
        // 已引入者在撤回包资产授权 SQL 下命中（author 或 PUBLISHED 或存在引入记录）
        Integer assetAllowed = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_share_pack p JOIN studio_share_pack_item pi ON pi.pack_id=p.id WHERE p.pack_uid=? AND pi.asset_manifest_json LIKE ? AND (p.author_uid=? OR p.status='PUBLISHED' OR EXISTS(SELECT 1 FROM studio_share_pack_import i WHERE i.pack_id=p.id AND i.uid=?))",
                Integer.class, packUid, "%" + packAssetUrl + "%", uidB, uidB);
        assertEquals(1, assetAllowed);
    }

    @Test
    @SuppressWarnings("unchecked")
    void marketSearchAcrossStemsLabelsHideImportedAndSort() {
        subjectDictService.seedDefaultsForUser(uidA);
        subjectDictService.seedDefaultsForUser(uidB);
        as(uidA, false);
        String subjCode = String.valueOf(subjectDictService.createSubject(Map.of("name", "链式专项科目" + suffix, "tagType", "info")).get("code"));
        String subjName = "链式专项科目" + suffix;
        long q1 = createLocalQuestion(uidA, "链式栈结构特异词" + suffix + "甲", "A", subjCode, null);
        long q2 = createLocalQuestion(uidA, "链式栈结构特异词" + suffix + "乙", "A", subjCode, null);
        long q3 = createLocalQuestion(uidA, "平衡二叉树旋转特异词" + suffix, "A", subjCode, null);

        String descToken = "组卷筛选测试" + suffix;
        Map<String, Object> r1 = new LinkedHashMap<>();
        r1.put("title", "Beta组卷精选" + suffix); r1.put("description", descToken); r1.put("questionIds", List.of(q1, q2));
        r1.put("labels", List.of(Map.of("name", "冲刺周练" + suffix, "color", "#336699")));
        r1.put("confirmPublic", true);
        String p1Uid = String.valueOf(packs.publish(r1).get("packUid"));

        Map<String, Object> r2 = new LinkedHashMap<>();
        r2.put("title", "Alpha组卷精选" + suffix); r2.put("description", descToken); r2.put("questionIds", List.of(q3));
        r2.put("labels", List.of(Map.of("name", "基础巩固" + suffix, "color", "#AA3366")));
        r2.put("confirmPublic", true);
        String p2Uid = String.valueOf(packs.publish(r2).get("packUid"));

        as(uidB, false);
        // 1. 关键词命中包内题干（标题和简介里都没有这个词）
        Map<String, Object> byStem = packs.market("链式栈结构特异词" + suffix, null, null, false, "latest", 1, 20);
        assertEquals(1, ((Number) byStem.get("total")).intValue());
        assertEquals(p1Uid, ((Map<String, Object>) ((List<?>) byStem.get("list")).get(0)).get("packUid"));

        // 2. 标签精确筛选 + 科目下拉精确匹配（部分名称不匹配）
        Map<String, Object> byLabel = packs.market(null, null, "基础巩固" + suffix, false, "latest", 1, 20);
        assertTrue(((List<Map<String, Object>>) byLabel.get("list")).stream().anyMatch(p -> p2Uid.equals(p.get("packUid"))));
        assertTrue(((List<Map<String, Object>>) byLabel.get("list")).stream().noneMatch(p -> p1Uid.equals(p.get("packUid"))));
        assertEquals(2, ((Number) packs.market(null, subjName, null, false, "latest", 1, 20).get("total")).intValue());
        assertEquals(0, ((Number) packs.market(null, "链式专项科目", null, false, "latest", 1, 20).get("total")).intValue());

        // 3. 排序：题数最多与标题升序
        List<Map<String, Object>> byCount = (List<Map<String, Object>>) packs.market(descToken, null, null, false, "count", 1, 20).get("list");
        assertEquals(2, byCount.size());
        assertEquals(p1Uid, byCount.get(0).get("packUid"), "2 题的包排在 1 题的包之前");
        List<Map<String, Object>> byTitle = (List<Map<String, Object>>) packs.market(descToken, null, null, false, "title", 1, 20).get("list");
        assertEquals("Alpha组卷精选" + suffix, byTitle.get(0).get("title"));

        // 4. 只看未引入过的：引入 p1 后隐藏 p1、保留 p2
        Map<String, Object> allBefore = packs.market(descToken, null, null, true, "latest", 1, 20);
        assertEquals(2, ((Number) allBefore.get("total")).intValue());
        packs.importPack(p1Uid, Map.of("targetMode", "NEW_BANK"));
        Map<String, Object> unimported = packs.market(descToken, null, null, true, "latest", 1, 20);
        assertEquals(1, ((Number) unimported.get("total")).intValue());
        assertEquals(p2Uid, ((Map<String, Object>) ((List<?>) unimported.get("list")).get(0)).get("packUid"));

        // 5. 筛选项字典与撤回联动
        Map<String, Object> facetsBefore = packs.marketFacets();
        assertTrue(((List<Map<String, Object>>) facetsBefore.get("labels")).stream().anyMatch(l -> ("冲刺周练" + suffix).equals(l.get("name"))));
        assertTrue(((List<Map<String, Object>>) facetsBefore.get("subjects")).stream().anyMatch(s -> subjName.equals(s.get("name"))));
        as(uidA, false);
        packs.withdraw(p1Uid);
        Map<String, Object> facetsAfter = packs.marketFacets();
        assertFalse(((List<Map<String, Object>>) facetsAfter.get("labels")).stream().anyMatch(l -> ("冲刺周练" + suffix).equals(l.get("name"))), "撤回包后其包标签不再出现在筛选字典");
    }

    @Test
    @SuppressWarnings("unchecked")
    void importDedupeReusesSystemQuestionAlreadyInUserBank() {
        subjectDictService.seedDefaultsForUser(uidA);
        as(uidA, false);
        Map<String, Object> sysRow = jdbc.queryForList("SELECT id, stem_md FROM studio_question WHERE scope_type='SYSTEM' AND stem_md NOT LIKE '%/uploads/%' ORDER BY id LIMIT 1").get(0);
        long sysQid = ((Number) sysRow.get("id")).longValue();

        jdbc.update("INSERT INTO studio_bank(name, code, kind, scope_type, uid, builtin) VALUES(?, ?, 'CUSTOM', 'USER', ?, 0)",
                "本人系统题源库" + suffix, "sb" + suffix, uidA);
        long sourceBankId = jdbc.queryForObject("SELECT id FROM studio_bank WHERE code=?", Long.class, "sb" + suffix);
        jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id, sort_order, created_by) VALUES(?, ?, 1, ?)", sourceBankId, sysQid, uidA);

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("title", "本人系统题复用测试" + suffix);
        req.put("questionIds", List.of(sysQid));
        req.put("confirmPublic", true);
        String packUid = String.valueOf(packs.publish(req).get("packUid"));

        Map<String, Object> plan = packs.previewImport(packUid, Map.of("targetMode", "NEW_BANK", "dedupe", true));
        assertEquals(0, ((Number) plan.get("createCount")).intValue(), "本人名下题库已收录的 SYSTEM 原题不应再提示复制新建");
        assertEquals(1, ((Number) plan.get("reuseCount")).intValue());
        assertEquals(sysQid, ((Map<String, Object>) ((List<?>) plan.get("itemActions")).get(0)).get("existingQuestionId"));

        Map<String, Object> imp = packs.importPack(packUid, Map.of("targetMode", "NEW_BANK"));
        assertEquals(0, ((Number) imp.get("createdCount")).intValue());
        assertEquals(1, ((Number) imp.get("reusedCount")).intValue());
        long targetBankId = ((Number) imp.get("localBankId")).longValue();
        assertEquals(1, count("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=? AND question_id=?", targetBankId, sysQid));
        assertEquals(0, count("SELECT COUNT(*) FROM studio_question WHERE scope_type='USER' AND uid=?", uidA), "不应额外生成 USER 副本题行");
    }

    @Test
    void privateNotesAndNoSocialTablesAfterV45() {
        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='studio_note' AND COLUMN_NAME='is_public'"));
        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='studio_tutor_doc' AND COLUMN_NAME='is_public'"));
        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('studio_social_like','studio_social_comment')"));

        as(uidA, false);
        subjectDictService.seedDefaultsForUser(uidA);
        long qA = createLocalQuestion(uidA, "私有笔记关联题" + suffix, "A", "408", "DS");
        Map<String, Object> saved = noteService.save(Map.of("title", "私有笔记" + suffix, "contentMd", "只给自己看的内容", "questionIds", List.of(qA)));
        long noteId = ((Number) saved.get("id")).longValue();
        assertFalse(saved.containsKey("isPublic"));
        assertFalse(saved.containsKey("likeCount"));

        as(uidB, false);
        BizException ex = assertThrows(BizException.class, () -> noteService.detail(noteId));
        assertTrue(ex.getMessage().contains("只能查看本人的笔记"));
        Map<String, Object> bList = noteService.list(Map.of("keyword", "私有笔记" + suffix));
        assertEquals(0, ((Number) bList.get("total")).intValue());

        as(uidA, false);
        assertEquals("只给自己看的内容", noteService.detail(noteId).get("contentMd"));
        assertTrue(noteService.byQuestion(qA).stream().anyMatch(r -> ((Number) r.get("id")).longValue() == noteId));
    }

    private long createLocalQuestion(String uid, String stem, String answer, String subjectCode, String book) {
        return createLocalQuestion(uid, stem, answer, subjectCode, book, "choice");
    }

    private long createLocalQuestion(String uid, String stem, String answer, String subjectCode, String book, String qType) {
        Question q = new Question();
        q.setQType(qType); q.setStemMd(stem);
        if ("choice".equals(qType)) q.setOpts(List.of("A. 甲", "B. 乙"));
        q.setAnswerMd(answer); q.setMaxScore(new BigDecimal("2"));
        q.setSubjectCode(subjectCode); q.setSubjectCodeProvided(true);
        if (book != null) q.setBookName(book);
        return questionService.saveQuestion(q, null, null).getId();
    }

    private Long createMyTag(String uid, String categoryName, String color, String tagName) {
        jdbc.update("INSERT INTO studio_tag_category(uid, name, color, sort_order) VALUES(?, ?, ?, 1) ON DUPLICATE KEY UPDATE color=VALUES(color)", uid, categoryName, color);
        Long cid = jdbc.queryForObject("SELECT id FROM studio_tag_category WHERE uid=? AND name=?", Long.class, uid, categoryName);
        jdbc.update("INSERT INTO studio_tag(uid, category_id, name, sort_order) VALUES(?, ?, ?, 1) ON DUPLICATE KEY UPDATE name=VALUES(name)", uid, cid, tagName);
        return jdbc.queryForObject("SELECT id FROM studio_tag WHERE uid=? AND category_id=? AND name=?", Long.class, uid, cid, tagName);
    }

    private void as(String uid, boolean admin) {
        List<String> auths = admin ? List.of("study:self", "library:own", "content:read", "content:write") : List.of("study:self", "library:own", "content:read");
        StudioPrincipal p = new StudioPrincipal(uid, "test-" + uid, uid, "", true, auths);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir)) return;
        try (var s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
        } catch (Exception ignored) {}
    }

    private int count(String sql, Object... args) {
        Integer v = jdbc.queryForObject(sql, Integer.class, args);
        return v == null ? 0 : v;
    }
}


