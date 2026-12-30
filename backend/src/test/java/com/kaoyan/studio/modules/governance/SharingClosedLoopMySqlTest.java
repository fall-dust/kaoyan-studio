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

        // B 修改本地副本标签后重复引入：幂等复用，不覆盖 B 本地题干；标签按并集补挂（B 自加标签保留，被移除的包内标签补回）
        Long bCustomTag = createMyTag(uidB, "复习策略", "#3366AA", "B自己加的标签");
        tagService.replaceForQuestion(copiedIds.get(0), List.of(bCustomTag));
        jdbc.update("UPDATE studio_question SET stem_md='B本地改过的题干' WHERE id=?", copiedIds.get(0));
        Map<String, Object> impDup = packs.importPack(packUid, Map.of("targetMode", "EXISTING_BANK", "bankId", bankB));
        assertEquals(0, impDup.get("createdCount"));
        assertEquals(2, impDup.get("reusedCount"));
        assertEquals(2, impDup.get("syncedTagCount"));
        assertEquals(bankB, impDup.get("localBankId"));
        assertEquals("B本地改过的题干", jdbc.queryForObject("SELECT stem_md FROM studio_question WHERE id=?", String.class, copiedIds.get(0)));
        assertEquals(Set.of("B自己加的标签", "冲刺必背", "马原核心"), new HashSet<>(jdbc.queryForList("SELECT t.name FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id WHERE qt.uid=? AND qt.question_id=?", String.class, uidB, copiedIds.get(0))));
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
        assertEquals(3, count("SELECT COUNT(*) FROM studio_question_tag WHERE uid=? AND question_id=?", uidB, copiedIds.get(0)), "标签并集后 q1 副本为 B自己加的标签+冲刺必背+马原核心 共 3 个，撤回包也不动");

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
    void basicInfoEditableRepublishArchivableAndForkDraftMatchesLocal() {
        subjectDictService.seedDefaultsForUser(uidA);
        subjectDictService.seedDefaultsForUser(uidB);
        as(uidA, false);
        long q1 = createLocalQuestion(uidA, "基本信息可改测试题甲" + suffix, "A", "408", null);
        long q2 = createLocalQuestion(uidA, "基本信息可改测试题乙" + suffix, "A", "408", null);

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("title", "旧包名" + suffix); req.put("description", "旧简介"); req.put("questionIds", List.of(q1, q2));
        req.put("labels", List.of(Map.of("name", "旧标签", "color", "#336699")));
        req.put("optionalFields", List.of("bookName"));
        req.put("confirmPublic", true);
        Map<String, Object> pub = packs.publish(req);
        String packUid = String.valueOf(pub.get("packUid"));
        Object firstPublishedAt = pub.get("publishedAt");
        assertNotNull(firstPublishedAt);
        assertNull(pub.get("republishedAt"));
        String itemHashSql = "SELECT content_hash FROM studio_share_pack_item WHERE pack_id=(SELECT id FROM studio_share_pack WHERE pack_uid=?) ORDER BY sort_order LIMIT 1";
        String itemStemSql = "SELECT JSON_UNQUOTE(JSON_EXTRACT(body_json, '$.stemMd')) FROM studio_share_pack_item WHERE pack_id=(SELECT id FROM studio_share_pack WHERE pack_uid=?) ORDER BY sort_order LIMIT 1";
        String hashBefore = jdbc.queryForObject(itemHashSql, String.class, packUid);
        String stemBefore = jdbc.queryForObject(itemStemSql, String.class, packUid);

        // 1) 公开中也可改基本信息（标题/简介/包标签）：展示元数据立即生效，题目快照、指纹、题数完全不变
        Map<String, Object> metaReq = new LinkedHashMap<>();
        metaReq.put("title", "新包名" + suffix); metaReq.put("description", "新简介");
        metaReq.put("labels", List.of(Map.of("name", "新标签", "color", "#AA3366")));
        Map<String, Object> updated = packs.updateBasicInfo(packUid, metaReq);
        assertEquals("新包名" + suffix, updated.get("title"));
        assertEquals("新简介", updated.get("description"));
        assertEquals(List.of("新标签"), ((List<Map<String, Object>>) updated.get("labels")).stream().map(m -> m.get("name")).toList());
        assertEquals(2, ((List<?>) updated.get("items")).size());
        assertEquals(hashBefore, jdbc.queryForObject(itemHashSql, String.class, packUid), "基本信息编辑不得改题目快照指纹");
        assertEquals(stemBefore, jdbc.queryForObject(itemStemSql, String.class, packUid));
        BizException blankTitle = assertThrows(BizException.class, () -> {
            Map<String, Object> bad = new LinkedHashMap<>();
            bad.put("title", "   "); bad.put("description", "x");
            packs.updateBasicInfo(packUid, bad);
        });
        assertEquals(400, blankTitle.getCode());
        assertEquals(409, assertThrows(BizException.class, () -> packs.archive(packUid)).getCode(), "公开中的包必须先撤回才能归档");

        // 非作者不能编辑基本信息 / 重新上架 / 归档 / 取新建草稿
        as(uidB, false);
        assertEquals(403, assertThrows(BizException.class, () -> packs.updateBasicInfo(packUid, metaReq)).getCode());
        assertEquals(403, assertThrows(BizException.class, () -> packs.republish(packUid)).getCode());
        assertEquals(403, assertThrows(BizException.class, () -> packs.archive(packUid)).getCode());
        assertEquals(403, assertThrows(BizException.class, () -> packs.forkDraft(packUid)).getCode());

        // 2) 撤回后仍可改基本信息；已撤回时市场不可见
        as(uidA, false);
        packs.withdraw(packUid);
        Map<String, Object> metaReq2 = new LinkedHashMap<>();
        metaReq2.put("title", "撤回后改名" + suffix); metaReq2.put("description", "撤回后简介"); metaReq2.put("labels", List.of());
        assertEquals("撤回后改名" + suffix, packs.updateBasicInfo(packUid, metaReq2).get("title"));
        as(uidB, false);
        assertEquals(0, ((Number) packs.market("撤回后改名" + suffix, null, 1, 20).get("total")).intValue());

        // 3) 以旧包为底新建：带回基本信息与按内容指纹匹配的本地题（顺序一致）；本地题干改过后该题记为未匹配
        as(uidA, false);
        Map<String, Object> draft = packs.forkDraft(packUid);
        assertEquals("撤回后改名" + suffix, draft.get("title"));
        assertEquals("撤回后简介", draft.get("description"));
        assertEquals(List.of("bookName"), draft.get("optionalFields"));
        assertEquals(2, draft.get("totalCount"));
        assertEquals(0, draft.get("unmatchedCount"));
        List<Map<String, Object>> draftQs = (List<Map<String, Object>>) draft.get("questions");
        assertEquals(List.of(q1, q2), draftQs.stream().map(m -> ((Number) m.get("id")).longValue()).toList());
        jdbc.update("UPDATE studio_question SET stem_md=? WHERE id=?", "本地已改过题干的乙" + suffix, q2);
        Map<String, Object> draftAfterEdit = packs.forkDraft(packUid);
        assertEquals(1, draftAfterEdit.get("unmatchedCount"));
        assertEquals(List.of(q1), ((List<Map<String, Object>>) draftAfterEdit.get("questions")).stream().map(m -> ((Number) m.get("id")).longValue()).toList());

        // 4) 原样重新上架：状态恢复 PUBLIC、题目快照与指纹不变、publishedAt 保留首发时间、republishedAt 记录本次上架
        Map<String, Object> rep = packs.republish(packUid);
        assertEquals(true, rep.get("republished"));
        assertEquals("PUBLISHED", rep.get("status"));
        assertEquals(false, packs.republish(packUid).get("republished"), "重复重新发布幂等");
        Map<String, Object> mineRow = packs.mine().stream().filter(m -> packUid.equals(m.get("packUid"))).findFirst().orElseThrow();
        assertEquals("PUBLISHED", mineRow.get("status"));
        assertEquals(firstPublishedAt, mineRow.get("publishedAt"), "重新上架不改首发时间");
        assertNotNull(mineRow.get("republishedAt"));
        assertEquals(hashBefore, jdbc.queryForObject(itemHashSql, String.class, packUid));
        assertEquals(stemBefore, jdbc.queryForObject(itemStemSql, String.class, packUid));
        as(uidB, false);
        Map<String, Object> afterRepublish = packs.market("撤回后改名" + suffix, null, 1, 20);
        assertEquals(1, ((Number) afterRepublish.get("total")).intValue(), "重新上架后其他用户重新可见");
        assertEquals("撤回后改名" + suffix, packs.detail(packUid).get("title"));

        // 5) 再次撤回并归档（不再显示）：我的发布不再出现；归档后不能再编辑基本信息或重新发布，包行与快照仍保留
        as(uidA, false);
        packs.withdraw(packUid);
        assertEquals(true, packs.archive(packUid).get("archived"));
        assertTrue(packs.mine().stream().noneMatch(m -> packUid.equals(m.get("packUid"))), "已归档包不再显示在我的发布");
        assertEquals(409, assertThrows(BizException.class, () -> packs.republish(packUid)).getCode());
        assertEquals(409, assertThrows(BizException.class, () -> packs.updateBasicInfo(packUid, metaReq)).getCode());
        assertEquals(stemBefore, jdbc.queryForObject(itemStemSql, String.class, packUid), "归档不删包与题目快照");
        assertEquals("WITHDRAWN", packs.detail(packUid).get("status"));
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

        // 2. 标签精确筛选 + 关键词命中包标签 + 科目下拉精确匹配（部分名称不匹配）
        Map<String, Object> byLabel = packs.market(null, null, "基础巩固" + suffix, false, "latest", 1, 20);
        assertEquals(1, ((Number) byLabel.get("total")).intValue(), "按包标签精确筛选应命中 1 个包（不能静默返回 0 条）");
        assertTrue(((List<Map<String, Object>>) byLabel.get("list")).stream().anyMatch(p -> p2Uid.equals(p.get("packUid"))));
        assertTrue(((List<Map<String, Object>>) byLabel.get("list")).stream().noneMatch(p -> p1Uid.equals(p.get("packUid"))));
        Map<String, Object> byLabelKeyword = packs.market("基础巩固" + suffix, null, null, false, "latest", 1, 20);
        assertEquals(1, ((Number) byLabelKeyword.get("total")).intValue(), "关键词应能搜到包标签");
        assertEquals(p2Uid, ((Map<String, Object>) ((List<?>) byLabelKeyword.get("list")).get(0)).get("packUid"));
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

        // 复用 SYSTEM 公共题的引入同样算「已引入」：已引入标记、我的引入、隐藏已引入同一口径
        Map<String, Object> d = packs.detail(packUid);
        assertEquals(Boolean.TRUE, d.get("imported"), "复用的 SYSTEM 题仍在本人的现存题库里，应算已引入");
        List<Map<String, Object>> myImports = (List<Map<String, Object>>) d.get("myImports");
        assertEquals(1, myImports.size());
        assertEquals(1, ((Number) myImports.get(0).get("copiedCount")).intValue());
        String packTitle = "本人系统题复用测试" + suffix;
        Map<String, Object> shown = packs.market(packTitle, null, null, false, "latest", 1, 20);
        assertEquals(1, ((Number) shown.get("total")).intValue());
        assertEquals(0, ((Number) packs.market(packTitle, null, null, true, "latest", 1, 20).get("total")).intValue(),
                "只看未引入的：复用 SYSTEM 题的引入也要隐藏该包");

        // 另一位用户没引入过：照常显示，且被隐藏已引入过滤掉的是「引入者」而不是所有人
        as(uidB, false);
        assertEquals(Boolean.FALSE, packs.detail(packUid).get("imported"));
        assertEquals(1, ((Number) packs.market(packTitle, null, null, true, "latest", 1, 20).get("total")).intValue());

        // 本人两个题库里都不再包含该 SYSTEM 题后，才不再算已引入
        as(uidA, false);
        jdbc.update("DELETE FROM studio_bank_item WHERE question_id=? AND bank_id IN (?,?)", sysQid, sourceBankId, targetBankId);
        Map<String, Object> after = packs.detail(packUid);
        assertEquals(Boolean.FALSE, after.get("imported"));
        assertEquals(List.of(), after.get("myImports"));
        assertEquals(1, ((Number) packs.market(packTitle, null, null, true, "latest", 1, 20).get("total")).intValue(),
                "本地不再保留该题后，只看未引入的应重新显示");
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

    @Test
    @SuppressWarnings("unchecked")
    void reuseFillsBlankSourceMergesTagsAndOptionallyUpdatesBody() {
        subjectDictService.seedDefaultsForUser(uidA);
        subjectDictService.seedDefaultsForUser(uidB);

        // A 建两道本地私有题（初始 bookName 设为空占位），并打标签
        as(uidA, false);
        Question q1Obj = new Question();
        q1Obj.setQType("choice"); q1Obj.setStemMd("补空复用测试题甲" + suffix); q1Obj.setOpts(List.of("A. 甲", "B. 乙"));
        q1Obj.setAnswerMd("A"); q1Obj.setAnalysisMd("A初始解析"); q1Obj.setMaxScore(new BigDecimal("2"));
        q1Obj.setSubjectCode("408"); q1Obj.setSubjectCodeProvided(true); q1Obj.setBookName("");
        long q1 = questionService.saveQuestion(q1Obj, null, null).getId();

        Question q2Obj = new Question();
        q2Obj.setQType("choice"); q2Obj.setStemMd("补空复用测试题乙" + suffix); q2Obj.setOpts(List.of("A. 甲", "B. 乙"));
        q2Obj.setAnswerMd("A"); q2Obj.setAnalysisMd("二初始解析"); q2Obj.setMaxScore(new BigDecimal("2"));
        q2Obj.setSubjectCode("408"); q2Obj.setSubjectCodeProvided(true); q2Obj.setBookName("A初始资料");
        long q2 = questionService.saveQuestion(q2Obj, null, null).getId();
        jdbc.update("UPDATE studio_question SET chapter_name='A初始章节' WHERE id=?", q2);

        long tA1 = tagService.mapOrCreateMyTag(uidA, "甲旧标签", "共享考点", "#336699").tagId();
        long tA2 = tagService.mapOrCreateMyTag(uidA, "乙旧标签", "共享考点", "#336699").tagId();
        tagService.attachTagLink(uidA, q1, tA1);
        tagService.attachTagLink(uidA, q2, tA2);

        // 第一次发布：不附带出处信息
        as(uidA, false);
        Map<String, Object> p1Req = new LinkedHashMap<>();
        p1Req.put("title", "不带出处首包"); p1Req.put("questionIds", List.of(q1, q2));
        p1Req.put("optionalFields", List.of()); p1Req.put("confirmPublic", true);
        String p1Uid = String.valueOf(packs.publish(p1Req).get("packUid"));

        // B 引入包1：新建本地私有题，出处为空，拿到旧标签
        as(uidB, false);
        Map<String, Object> bImp1 = packs.importPack(p1Uid, Map.of("targetMode", "NEW_BANK", "bankName", "B首包库"));
        assertEquals(2, bImp1.get("createdCount"));
        List<Long> bIds = (List<Long>) bImp1.get("localQuestionIds");
        long b1 = bIds.get(0), b2 = bIds.get(1);
        long bankB1 = ((Number) bImp1.get("localBankId")).longValue();
        assertEquals("", jdbc.queryForObject("SELECT COALESCE(book_name,'') FROM studio_question WHERE id=?", String.class, b1), "不带出处引入后 book_name 为空串");

        // B 在本地自行修改：b1 保持出处空、答案仍为 A；给 b1 加本地独有标签；给 b2 填上 B 自己的教材与章节（不可被覆盖）
        jdbc.update("UPDATE studio_question SET book_name=NULL, chapter_name=NULL, source_note=NULL, answer_md='A', analysis_md='B的旧解析一', max_score=2 WHERE id=?", b1);
        jdbc.update("UPDATE studio_question SET book_name='B自己的教材', chapter_name='B本地章节', source_note=NULL WHERE id=?", b2);
        long bOnlyTag = tagService.mapOrCreateMyTag(uidB, "B独有标签", "B的分类", "#AA3366").tagId();
        tagService.attachTagLink(uidB, b1, bOnlyTag);

        // A 补齐出处、修改答案解析满分、新增标签后再发第二个包
        as(uidA, false);
        jdbc.update("UPDATE studio_question SET book_name='新版教材', chapter_name='新版第三章', section='选择题区', part='A卷', sub_no='1', source_note='新版出处说明', answer_md='B', analysis_md='新版解析一', max_score=5 WHERE id=?", q1);
        jdbc.update("UPDATE studio_question SET book_name='新版教材', chapter_name='新版第三章', section='选择题区', part='A卷', sub_no='2', source_note='新版出处说明', analysis_md='新版解析二', max_score=10 WHERE id=?", q2);
        long tA1New = tagService.mapOrCreateMyTag(uidA, "甲新标签", "共享考点", "#336699").tagId();
        long tA2New = tagService.mapOrCreateMyTag(uidA, "乙新标签", "共享考点", "#336699").tagId();
        tagService.attachTagLink(uidA, q1, tA1New);
        tagService.attachTagLink(uidA, q2, tA2New);

        Map<String, Object> p2Req = new LinkedHashMap<>();
        p2Req.put("title", "带出处与更新解析次包"); p2Req.put("questionIds", List.of(q1, q2));
        p2Req.put("optionalFields", List.of("bookName", "chapterName", "section", "part", "subNo", "sourceNote"));
        p2Req.put("confirmPublic", true);
        String p2Uid = String.valueOf(packs.publish(p2Req).get("packUid"));

        // 预览：跨包按内容指纹全部复用，能补齐出处的复用题=2，答案差异=2 且可更新=2，新增待补标签挂接数=2（旧标签已在本地不算增量）
        as(uidB, false);
        Map<String, Object> pv = packs.previewImport(p2Uid, Map.of("targetMode", "NEW_BANK", "syncTags", true));
        assertEquals(0, pv.get("createCount"));
        assertEquals(2, pv.get("reuseCount"));
        assertEquals(2, pv.get("reuseSourceFillCount"));
        assertEquals(2, pv.get("bodyDiffCount"));
        assertEquals(2, pv.get("updateableBodyDiffCount"));
        assertEquals(2, pv.get("reuseTagAddCount"));
        List<Map<String, Object>> acts = (List<Map<String, Object>>) pv.get("itemActions");
        assertEquals(6, acts.get(0).get("sourceFillCount"), "b1 六个出处字段全空均可补");
        assertEquals(4, acts.get(1).get("sourceFillCount"), "b2 仅板块/分部/小问/出处备注四列空可补，教材和章节已有值不覆盖");

        // 默认引入（不勾答案更新，勾标签同步）：补空出处 + 标签并集，但答案解析满分保持本地原样
        Map<String, Object> imp2 = packs.importPack(p2Uid, Map.of("targetMode", "NEW_BANK", "bankName", "B次包默认库", "syncTags", true));
        assertEquals(0, imp2.get("createdCount"));
        assertEquals(2, imp2.get("reusedCount"));
        assertEquals(2, imp2.get("sourceFilledCount"));
        assertEquals(0, imp2.get("bodyUpdatedCount"));
        assertEquals(2, count("SELECT COUNT(*) FROM studio_question WHERE uid=? AND scope_type='USER'", uidB), "复用不产生新本地题行");
        assertEquals(2, count("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=? AND question_id IN (?,?)", ((Number) imp2.get("localBankId")).longValue(), b1, b2), "复用题被加入新目标题库");

        Map<String, Object> b1Row = jdbc.queryForMap("SELECT book_name AS book, chapter_name AS ch, section AS sec, source_note AS sn, answer_md AS ans, analysis_md AS ana, max_score AS ms FROM studio_question WHERE id=?", b1);
        assertEquals("新版教材", b1Row.get("book"));
        assertEquals("新版第三章", b1Row.get("ch"));
        assertEquals("选择题区", b1Row.get("sec"));
        assertEquals("新版出处说明", b1Row.get("sn"));
        assertEquals("A", b1Row.get("ans"), "未勾选更新答案时本地答案不被覆盖");
        assertEquals("B的旧解析一", b1Row.get("ana"));
        assertEquals(0, ((BigDecimal) b1Row.get("ms")).compareTo(new BigDecimal("2")));

        Map<String, Object> b2Row = jdbc.queryForMap("SELECT book_name AS book, chapter_name AS ch, section AS sec, source_note AS sn, answer_md AS ans FROM studio_question WHERE id=?", b2);
        assertEquals("B自己的教材", b2Row.get("book"), "本地非空出处绝不被覆盖");
        assertEquals("B本地章节", b2Row.get("ch"));
        assertEquals("选择题区", b2Row.get("sec"), "本地空缺的板块补入");
        assertEquals("新版出处说明", b2Row.get("sn"), "本地空缺出处备注补入");

        assertEquals(Set.of("甲旧标签", "甲新标签", "B独有标签"), new HashSet<>(jdbc.queryForList("SELECT t.name FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id AND t.uid=qt.uid WHERE qt.uid=? AND qt.question_id=?", String.class, uidB, b1)));
        assertEquals(Set.of("乙旧标签", "乙新标签"), new HashSet<>(jdbc.queryForList("SELECT t.name FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id AND t.uid=qt.uid WHERE qt.uid=? AND qt.question_id=?", String.class, uidB, b2)));

        // 显式勾选 updateBodyDiff=true 再次引入：答案/解析/满分与模块快照更新，题干与标签并集保持不变
        Map<String, Object> imp3 = packs.importPack(p2Uid, Map.of("targetMode", "NEW_BANK", "bankName", "B次包更新答案库", "updateBodyDiff", true, "syncTags", true));
        assertEquals(2, imp3.get("reusedCount"));
        assertEquals(2, imp3.get("bodyUpdatedCount"));
        Map<String, Object> b1After = jdbc.queryForMap("SELECT stem_md AS stem, answer_md AS ans, analysis_md AS ana, max_score AS ms FROM studio_question WHERE id=?", b1);
        assertEquals("B", b1After.get("ans"));
        assertEquals("新版解析一", b1After.get("ana"));
        assertEquals(0, ((BigDecimal) b1After.get("ms")).compareTo(new BigDecimal("5")));
        assertEquals("补空复用测试题甲" + suffix, b1After.get("stem"));
        assertEquals(10, ((BigDecimal) jdbc.queryForObject("SELECT max_score FROM studio_question WHERE id=?", BigDecimal.class, b2)).intValue());
        assertEquals("B自己的教材", jdbc.queryForObject("SELECT book_name FROM studio_question WHERE id=?", String.class, b2));

        // SYSTEM 公共题安全边界：即使勾选 updateBodyDiff=true 也不原地改写公共题行；按用户 uid 补挂标签允许
        as(uidA, true);
        Question sysQ = new Question();
        sysQ.setQType("choice"); sysQ.setStemMd("公共题复用保护" + suffix); sysQ.setOpts(List.of("A. 甲", "B. 乙"));
        sysQ.setAnswerMd("B"); sysQ.setAnalysisMd("公共新版解析"); sysQ.setMaxScore(new BigDecimal("6"));
        sysQ.setBookName("公共题包内出处"); sysQ.setQid("SYS-REUSE-" + suffix);
        sysQ.setSubjectCode("408"); sysQ.setSubjectCodeProvided(true);
        long sysId = questionService.saveQuestion(sysQ, null, null).getId();
        jdbc.update("UPDATE studio_question SET scope_type='SYSTEM', uid=NULL WHERE id=?", sysId);
        long sysTag = tagService.mapOrCreateMyTag(uidA, "公共题包标签", "共享考点", "#336699").tagId();
        tagService.attachTagLink(uidA, sysId, sysTag);
        Map<String, Object> p3Req = new LinkedHashMap<>();
        p3Req.put("title", "公共题复用保护包"); p3Req.put("questionIds", List.of(sysId));
        p3Req.put("optionalFields", List.of("bookName")); p3Req.put("confirmPublic", true);
        String p3Uid = String.valueOf(packs.publish(p3Req).get("packUid"));

        // 模拟 B 题库里收录的 SYSTEM 题本地行比包快照旧（且 book_name 为空）
        jdbc.update("UPDATE studio_question SET book_name=NULL, answer_md='A', analysis_md='本地公共旧解析', max_score=2 WHERE id=?", sysId);
        as(uidB, false);
        jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id, sort_order, created_by) VALUES(?,?,90,?)", bankB1, sysId, uidB);
        Map<String, Object> pvSys = packs.previewImport(p3Uid, Map.of("targetMode", "NEW_BANK", "updateBodyDiff", true));
        assertEquals(1, pvSys.get("reuseCount"));
        assertEquals(0, pvSys.get("updateableBodyDiffCount"), "SYSTEM 题不计入可原地更新数");
        assertEquals(1, pvSys.get("bodyDiffCount"));
        Map<String, Object> impSys = packs.importPack(p3Uid, Map.of("targetMode", "NEW_BANK", "bankName", "B复用公共题库", "updateBodyDiff", true, "syncTags", true));
        assertEquals(0, impSys.get("sourceFilledCount"));
        assertEquals(0, impSys.get("bodyUpdatedCount"));
        Map<String, Object> sysAfter = jdbc.queryForMap("SELECT book_name AS book, answer_md AS ans, analysis_md AS ana, max_score AS ms FROM studio_question WHERE id=?", sysId);
        assertEquals(null, sysAfter.get("book"), "SYSTEM 题出处不被写回");
        assertEquals("A", sysAfter.get("ans"), "SYSTEM 公共题答案不被原地改写");
        assertEquals("本地公共旧解析", sysAfter.get("ana"));
        assertEquals(0, ((BigDecimal) sysAfter.get("ms")).compareTo(new BigDecimal("2")));
        assertEquals(1, count("SELECT COUNT(*) FROM studio_question_tag qt JOIN studio_tag t ON t.id=qt.tag_id WHERE qt.uid=? AND qt.question_id=? AND t.name=?", uidB, sysId, "公共题包标签"), "按接收者 uid 补挂标签到公共题是安全的个人级关系");
    }

    @Test
    @SuppressWarnings("unchecked")
    void metaExamProvenanceSharesOnlyWhitelistedSubobjectOnExplicitOptIn() {
        subjectDictService.seedDefaultsForUser(uidA);
        subjectDictService.seedDefaultsForUser(uidB);

        as(uidA, false);
        long qExam = createLocalQuestion(uidA, "带真题标记的选择题", "A", "408", "408来源");
        jdbc.update("UPDATE studio_question SET meta_json=CAST(? AS JSON) WHERE id=?",
                "{\"exam\":{\"year\":2013,\"kind\":\"PAST\",\"hack\":\"INNER\"},\"secret\":\"TOP_SECRET\",\"legacyPaperId\":99}", qExam);
        long qUnapproved = createLocalQuestion(uidA, "未勾选出处时的真题标记题", "A", "408", null);
        jdbc.update("UPDATE studio_question SET meta_json=CAST(? AS JSON) WHERE id=?",
                "{\"exam\":{\"year\":2014,\"kind\":\"PAST\"}}", qUnapproved);

        Map<String, Object> noOpt = packs.publish(Map.of(
                "title", "不带真题标记包", "questionIds", List.of(qUnapproved), "optionalFields", List.of(), "confirmPublic", true));
        Map<String, Object> noOptBody = (Map<String, Object>) ((List<Map<String, Object>>) noOpt.get("items")).get(0).get("body");
        assertFalse(noOptBody.containsKey("meta"), "未勾选附带出处时 meta.exam 也不得发布");

        Map<String, Object> pub = packs.publish(Map.of(
                "title", "带真题标记白名单包", "questionIds", List.of(qExam, qUnapproved),
                "optionalFields", List.of("meta.exam"), "confirmPublic", true));
        String packUid = String.valueOf(pub.get("packUid"));
        List<Map<String, Object>> items = (List<Map<String, Object>>) pub.get("items");
        Map<String, Object> body0 = (Map<String, Object>) items.get(0).get("body");
        assertEquals(Map.of("exam", Map.of("year", 2013, "kind", "PAST")), body0.get("meta"),
                "仅带出清洗后的 exam.year/kind，不泄漏 secret、legacyPaperId 或 exam.hack");
        assertFalse(((Map<String, Object>) body0.get("meta")).containsKey("secret"));

        Map<String, Object> fs = (Map<String, Object>) pub.get("fieldSummary");
        assertTrue(((List<Map<String, Object>>) fs.get("sources")).stream()
                .anyMatch(s -> "meta.exam".equals(s.get("field"))), "包摘要 sources 应展示 meta.exam 标记");

        as(uidB, false);
        Map<String, Object> imp = packs.importPack(packUid, Map.of("targetMode", "NEW_BANK"));
        List<Long> localIds = (List<Long>) imp.get("localQuestionIds");
        Map<String, Object> localQ0 = questionService.detail(localIds.get(0));
        assertEquals(Map.of("exam", Map.of("year", 2013, "kind", "PAST")), localQ0.get("meta"),
                "接收方本地题目只获得 exam 白名单子键");
        String rawMeta = jdbc.queryForObject("SELECT CAST(meta_json AS CHAR) FROM studio_question WHERE id=?",
                String.class, localIds.get(0));
        assertFalse(rawMeta.contains("TOP_SECRET"));
        assertFalse(rawMeta.contains("legacyPaperId"));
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


