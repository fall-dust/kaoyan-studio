package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.modules.ai.capability.Capability;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import com.kaoyan.studio.modules.ai.capability.CapabilityToolBridge;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 无权限能力对模型完全不可见：决策提示词与目录片段只注入 listFor 返回的能力。 */
class CapabilityVisibilityTest {

    private final CapabilityRegistry registry = mock(CapabilityRegistry.class);
    private final CapabilityToolBridge bridge = new CapabilityToolBridge(registry);

    private final Capability cap = new Capability("note.delete", "删除笔记", "按 id 删除本人笔记",
            List.of("study:self"), 2, Map.of("ids", "array!"), null, null);

    @Test
    void unauthorizedCapabilityNeverAppearsInDecisionPrompt() {
        when(registry.listFor(any())).thenReturn(List.of());
        String decision = bridge.decisionSystemPrompt();
        assertFalse(decision.contains("note.delete"));
        assertFalse(decision.contains("删除笔记"));
        assertEquals("", bridge.catalogPrompt());
        verify(registry, atLeastOnce()).listFor(any());
    }

    @Test
    void authorizedCapabilityAppearsWithSchemaAndRisk() {
        when(registry.listFor(any())).thenReturn(List.of(cap));
        String decision = bridge.decisionSystemPrompt();
        assertTrue(decision.contains("note.delete"));
        assertTrue(decision.contains("ids:array(必填)"));
        assertTrue(decision.contains("风险：L2"));
        assertTrue(bridge.catalogPrompt().contains("note.delete"));
    }
}
