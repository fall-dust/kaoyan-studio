package com.kaoyan.studio.modules.governance;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class AttributeGovernanceServiceTest {
    @Test
    void contractCoversEveryPersistedQuestionFieldExactlyOnceAndNeverPublishesPrivateFields() {
        AttributeGovernanceService service = new AttributeGovernanceService();
        List<AttributeGovernanceService.FieldPolicy> fields = service.fields();
        Set<String> keys = new HashSet<>();
        for (var p : fields) {
            assertTrue(keys.add(p.field()), "字段规则重复：" + p.field());
            assertNotNull(p.layer());
            assertNotNull(p.owner());
            assertNotNull(p.namespace());
            assertNotNull(p.writer());
            assertNotNull(p.publishRule());
            assertNotNull(p.importRule());
            assertNotNull(p.updateRule());
        }
        Set<String> persistedFields = Set.of(
                "id", "qid", "qType", "section", "part", "subNo", "chapterName", "bookName", "subjectCode",
                "maxScore", "stemMd", "opts", "answerMd", "analysisMd", "figures", "modules", "meta", "sourceNote",
                "scopeType", "uid", "qrev", "createdBy", "createdAt", "updatedAt");
        assertTrue(keys.containsAll(persistedFields), "缺少题目持久化字段治理规则");

        Map<String, Object> dirty = new HashMap<>();
        dirty.put("stemMd", "题干");
        dirty.put("subjectCode", "408");
        dirty.put("qType", "choice");
        dirty.put("id", 999L);
        dirty.put("uid", "other-user");
        dirty.put("meta", Map.of("legacyPaperId", 42));
        dirty.put("myMeta.starred", true);
        dirty.put("answerRecord", Map.of("userAnswer", "私人作答"));

        Map<String, Object> projected = service.publicBodyProjection(dirty);
        assertEquals(Map.of("stemMd", "题干", "qType", "choice"), projected);
        assertTrue(Boolean.TRUE.equals(service.contract().get("sharingEnabled")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void publicBodyProjectionDeepCopiesNestedValuesAndOnlyAllowsApprovedOptionalReview() {
        AttributeGovernanceService service = new AttributeGovernanceService();
        List<Object> opts = new ArrayList<>(List.of("A. 甲", "B. 乙"));
        Map<String, Object> fig = new LinkedHashMap<>();
        fig.put("url", "/uploads/a.png");
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("stemMd", "题干");
        source.put("opts", opts);
        source.put("figures", new ArrayList<>(List.of(fig)));
        source.put("bookName", "原始卷出处");
        source.put("sourceNote", "未审备注");
        source.put("meta", Map.of("secret", "TOP_SECRET"));

        Map<String, Object> plain = service.publicBodyProjection(source);
        assertFalse(plain.containsKey("bookName"), "OPTIONAL_REVIEW 默认不放行");
        assertFalse(plain.containsKey("sourceNote"));

        ((List<Object>) plain.get("opts")).add("C. 丙");
        ((List<Map<String, Object>>) plain.get("figures")).get(0).put("url", "/uploads/changed.png");
        assertEquals(2, opts.size(), "修改投影的 opts 不得污染源 List");
        assertEquals("/uploads/a.png", fig.get("url"), "修改投影的 figures 不得污染源 Map");

        Map<String, Object> reviewed = service.publicBodyProjection(source, Set.of("bookName", "meta", "uid"));
        assertEquals("原始卷出处", reviewed.get("bookName"), "显式审核放行的 OPTIONAL_REVIEW 字段应进入投影");
        assertFalse(reviewed.containsKey("sourceNote"), "未显式放行的来源字段不得进入投影");
        assertFalse(reviewed.containsKey("meta"), "NEVER 字段即使传入审核放行名单也绝不放行");
    }

    @Test
    void mySubjectAndMyTagRulesAreExplicitlySeparatedAndPersonalCategoryRemoved() {
        AttributeGovernanceService service = new AttributeGovernanceService();
        var subject = service.fields().stream().filter(f -> f.field().equals("subjectCode")).findFirst().orElseThrow();
        var tags = service.fields().stream().filter(f -> f.field().equals("tags")).findFirst().orElseThrow();
        assertEquals("MY_SUBJECT_PROTOCOL", subject.layer());
        assertEquals("MAP_OR_CREATE_MY_SUBJECT", subject.importRule());
        assertEquals("MY_TAG_PROTOCOL", tags.layer());
        assertEquals("UID_TAGS", tags.namespace());
        assertEquals("MAP_OR_CREATE_MY_TAG", tags.importRule());
        assertEquals("NEVER_OVERWRITE_LOCAL", tags.updateRule());
        assertTrue(service.fields().stream().noneMatch(f -> f.field().contains("personalCategory")), "个人分类字段已从治理契约移除");
        assertEquals(4, service.contract().get("contractVersion"));
    }

    @Test
    void metaExamWhitelistOnlyPublishesSanitizedSubobjectWhenExplicitlyApproved() {
        AttributeGovernanceService service = new AttributeGovernanceService();

        // meta 整包仍为 NEVER，即使批准 meta.exam 也不能连带泄漏其它 meta 键
        Map<String, Object> dirtyExam = new LinkedHashMap<>();
        dirtyExam.put("year", 2013L);
        dirtyExam.put("kind", "PAST");
        dirtyExam.put("hack", "PAYLOAD");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("exam", dirtyExam);
        meta.put("secret", "TOP_SECRET");
        meta.put("legacyPaperId", 99);
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("stemMd", "题干");
        source.put("meta", meta);

        Map<String, Object> plain = service.publicBodyProjection(source);
        assertFalse(plain.containsKey("meta"), "未批准 meta.exam 时不得携带 meta");

        Map<String, Object> approved = service.publicBodyProjection(source, Set.of("meta.exam", "meta"));
        assertEquals(Map.of("exam", Map.of("year", 2013, "kind", "PAST")), approved.get("meta"),
                "批准 meta.exam 时只能带出校验后的 year/kind 两个键");

        // 非法 kind / 越界或非整数年份一律不发布
        for (Map<String, Object> badExam : List.<Map<String, Object>>of(
                Map.of("year", 2013, "kind", "UNKNOWN"),
                Map.of("year", 1800, "kind", "PAST"),
                Map.of("year", 2200, "kind", "PAST"),
                Map.of("year", "abc", "kind", "PAST"),
                Map.of("year", 2013.5, "kind", "PAST"))) {
            Map<String, Object> badSource = new LinkedHashMap<>();
            badSource.put("meta", Map.of("exam", badExam, "secret", "X"));
            assertFalse(service.publicBodyProjection(badSource, Set.of("meta.exam")).containsKey("meta"),
                    "非法 exam 扩展不得进入投影：" + badExam);
        }

        // 注册表中 meta.exam 必须是可选审核来源字段，且 meta 本身仍是 NEVER
        var policy = service.fields().stream().filter(f -> f.field().equals("meta.exam")).findFirst().orElseThrow();
        assertEquals("OPTIONAL_REVIEW", policy.publishRule());
        assertEquals("SOURCE_PROVENANCE", policy.layer());
    }
}

