package com.kaoyan.studio.modules.ai.capability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.MemoryService;
import com.kaoyan.studio.modules.ai.v2.CapabilitySchemaValidator;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.governance.SharePackService;
import com.kaoyan.studio.modules.kb.KbIndexService;
import com.kaoyan.studio.modules.kb.KbSearchService;
import com.kaoyan.studio.modules.kb.KbService;
import com.kaoyan.studio.modules.kb.KbSourceExtractor;
import com.kaoyan.studio.modules.note.NoteService;
import com.kaoyan.studio.modules.subsystem.SubsystemService;
import com.kaoyan.studio.modules.undo.UndoService;
import com.kaoyan.studio.security.OwnershipGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 切片 14 能力描述 V2 的契约测试（方案 §8.1）：
 * 每条能力都有版本 / JSON Schema / 风险等级 / 副作用 / 幂等作用域 / 超时 / 审计策略；
 * 写入类能力带结果 Schema、后置校验与补偿器，且补偿器真的调用同一套业务 Service。
 */
class CapabilityRegistryV2Test {

    private CapabilityRegistry registry;
    private NoteService noteService;
    private KbService kbService;
    private MemoryService memoryService;
    private final CapabilitySchemaValidator validator = new CapabilitySchemaValidator(new ObjectMapper());

    @BeforeEach
    void setUp() {
        noteService = mock(NoteService.class);
        kbService = mock(KbService.class);
        memoryService = mock(MemoryService.class);
        registry = new CapabilityRegistry(mock(JdbcTemplate.class), mock(QuestionService.class), noteService,
                mock(SubsystemService.class), kbService, mock(KbIndexService.class), mock(KbSearchService.class),
                mock(KbSourceExtractor.class), memoryService, mock(SharePackService.class),
                mock(OwnershipGuard.class), mock(UndoService.class));
    }

    @Test
    void everyCapabilityCarriesCompleteV2Metadata() {
        assertTrue(registry.all().size() >= 30, "能力清单不应被本次改动缩减");
        for (Capability c : registry.all()) {
            assertEquals("2", c.version(), c.key() + " 必须声明 V2 版本");
            assertEquals("L" + c.risk(), c.riskLevel(), c.key() + " 风险等级标签");
            assertTrue(List.of("NONE", "WRITE", "EXTERNAL").contains(c.sideEffect()), c.key() + " 副作用口径");
            assertTrue(List.of("ARGS", "SESSION", "NONE").contains(c.idempotencyScope()), c.key() + " 幂等作用域");
            assertTrue(List.of("FULL", "METADATA").contains(c.auditPolicy()), c.key() + " 审计策略");
            assertTrue(c.timeoutMs() > 0, c.key() + " 超时预算");
            Map<String, Object> schema = c.jsonSchema();
            assertNotNull(schema, c.key() + " 必须下发 JSON Schema");
            assertEquals("object", schema.get("type"), c.key() + " 参数 Schema 根类型");
            assertNotNull(schema.get("properties"), c.key() + " 参数 Schema 必须声明 properties");
            assertEquals(c.needConfirm(), c.risk() >= 2, c.key() + " 确认口径与风险等级一致");
        }
    }

    @Test
    void noteDraftSchemaBoundsContentAndAssociations() {
        Capability cap = registry.find("note.create.confirmed");
        assertNotNull(cap);
        assertNotNull(cap.postcondition(), "保存笔记必须有后置校验");
        assertNotNull(cap.compensator(), "保存笔记必须有补偿器");
        String tooLong = "x".repeat(1901);
        String err = validator.validate(cap, Map.of("contentMd", tooLong, "questionIds", List.of(1)));
        assertTrue(err != null && err.contains("长度上限 1900"), String.valueOf(err));
        assertTrue(validator.validate(cap, Map.of("contentMd", "ok")).contains("缺少必填参数：questionIds"));
        assertTrue(validator.validate(cap, Map.of("contentMd", "ok", "questionIds", List.of())).contains("至少 1 项"));
        assertTrue(validator.validate(cap, Map.of("contentMd", "ok", "questionIds", List.of(1), "admin", true))
                .contains("未声明参数：admin"));
        assertNull(validator.validate(cap, Map.of("contentMd", "ok", "questionIds", List.of(1, 2))));
    }

    @Test
    void memoryAndTutorSchemasCarryEnumsRangesAndScopes() {
        Capability memory = registry.find("memory.remember");
        assertTrue(validator.validate(memory, Map.of("content", "x", "memoryType", "OTHER")).contains("只能是"));
        assertTrue(validator.validate(memory, Map.of("content", "x", "confidence", 101)).contains("超过上限 100"));
        assertNull(validator.validate(memory, Map.of("content", "x", "memoryType", "PREF", "confidence", 90)));
        assertEquals("EXTERNAL", registry.find("tutor.start").sideEffect(), "发起精讲会消耗模型额度");
        assertEquals("SESSION", registry.find("tutor.start").idempotencyScope(),
                "同一会话内同参数重复发起只应入队一次");
        assertEquals("L3", registry.find("share.publish").riskLevel());
    }

    @Test
    void compensatorsCallTheSameBusinessServices() {
        registry.find("note.create.confirmed").compensator().compensate(Map.of(), Map.of("id", 5));
        verify(noteService).delete(5L);

        registry.find("kb.doc.create").compensator().compensate(Map.of(), Map.of("id", 3));
        verify(kbService).delete(3L);

        registry.find("memory.remember").compensator().compensate(Map.of(), Map.of("id", 9));
        verify(memoryService).forget(9L);

        // 没有 id 时不臆造回滚动作
        Map<String, Object> none = registry.find("note.create.confirmed").compensator().compensate(Map.of(), Map.of());
        assertEquals(false, none.get("ok"));
        verifyNoMoreInteractions(noteService);
    }

    @Test
    void postconditionsDetectMissingId() {
        assertEquals(null, registry.find("note.create.confirmed").postcondition().check(Map.of("id", 11)));
        assertNotNull(registry.find("note.create.confirmed").postcondition().check(Map.of()));
        assertEquals(null, registry.find("memory.remember").postcondition().check(Map.of("id", 1L)));
    }

    /** 结果 Schema 只约束定位字段：真实业务实体自带 title / contentMd 等字段不得被判为「未声明参数」。 */
    @Test
    void resultSchemaOnlyRequiresLocatorAndToleratesEntityFields() {
        Capability note = registry.find("note.create.confirmed");
        Map<String, Object> savedNote = new LinkedHashMap<>();
        savedNote.put("id", 7L);
        savedNote.put("title", "进程调度笔记");
        savedNote.put("contentMd", "# 进程调度\nFCFS 与 RR 的区别。");
        savedNote.put("questionIds", List.of(1));
        assertNull(validator.validateSchema(note.resultSchema(), note.key() + ".result", savedNote),
                "笔记实体全字段必须能通过结果 Schema");
        assertTrue(validator.validateSchema(note.resultSchema(), note.key() + ".result", Map.of())
                .contains("缺少必填参数：id"), "结果缺少定位 id 必须被判为结构不符");
    }
}
