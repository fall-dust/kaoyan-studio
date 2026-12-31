package com.kaoyan.studio.modules.ai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 结构化配图契约校验：只有通过 normalizeDiagramSpec 的 spec 才会被存进讲义并被前端渲染，
 * 因此这里覆盖「合法图型保留、非法/残缺图型整张丢弃、键名漂移兼容、白名单防注入」四类边界。
 */
class TutorDiagramSpecTest {

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    private static Map<String, Object> sequenceSpec(Map<String, Object>... steps) {
        return map("type", "sequence", "title", "三步握手", "steps", new ArrayList<>(List.of(steps)));
    }

    @Test
    void acceptsValidSequence() {
        Map<String, Object> raw = sequenceSpec(
                map("label", "第1步：发送 SYN", "note", "客户端主动发起", "items", List.of("SYN=1，seq=x")),
                map("label", "第2步：回 SYN+ACK", "items", List.of("ACK=x+1")));
        Map<String, Object> spec = TutorService.normalizeDiagramSpec(raw);
        assertNotNull(spec);
        assertEquals("sequence", spec.get("type"));
        assertEquals("三步握手", spec.get("title"));
        assertEquals(2, ((List<?>) spec.get("steps")).size());
        assertFalse(spec.containsKey("caption"));
    }

    @Test
    void dropsSequenceWithLessThanTwoSteps() {
        assertNull(TutorService.normalizeDiagramSpec(sequenceSpec(map("label", "只有一步"))));
        assertNull(TutorService.normalizeDiagramSpec(sequenceSpec(map("label", "第1步"), map("note", "没有 label 的步骤会被丢弃"))));
    }

    @Test
    void toleratesKeyDriftAndTypeAliases() {
        Map<String, Object> raw = map("kind", "分步过程",
                "steps", List.of(map("title", "初始状态"), map("title", "指针后移")));
        Map<String, Object> spec = TutorService.normalizeDiagramSpec(raw);
        assertNotNull(spec);
        assertEquals("sequence", spec.get("type"));
        assertEquals(2, ((List<?>) spec.get("steps")).size());
    }

    @Test
    void infersTypeFromPayloadWhenTypeMissing() {
        Map<String, Object> raw = map("nodes", List.of(map("id", "a", "label", "根"), map("id", "b", "label", "左孩子")),
                "edges", List.of(map("from", "a", "to", "b", "label", "左")));
        Map<String, Object> spec = TutorService.normalizeDiagramSpec(raw);
        assertNotNull(spec);
        assertEquals("flow", spec.get("type"));
    }

    @Test
    void flowDropsUnknownEdgeTargetsAndSelfLoops() {
        Map<String, Object> raw = map("type", "flow",
                "nodes", List.of(map("id", "a", "label", "根", "tone", "main"),
                        map("id", "b", "label", "左孩子"),
                        map("id", "c", "label", "右孩子")),
                "edges", List.of(map("from", "a", "to", "b"),
                        map("from", "a", "to", "zzz"),
                        map("from", "b", "to", "b"),
                        map("from", "a", "to", "c", "label", "右旋")));
        Map<String, Object> spec = TutorService.normalizeDiagramSpec(raw);
        assertNotNull(spec);
        List<?> edges = (List<?>) spec.get("edges");
        assertEquals(2, edges.size());
    }

    @Test
    void flowRequiresAtLeastTwoNodesAndOneEdge() {
        assertNull(TutorService.normalizeDiagramSpec(map("type", "flow",
                "nodes", List.of(map("id", "a", "label", "独苗"))
        )));
        assertNull(TutorService.normalizeDiagramSpec(map("type", "flow",
                "nodes", List.of(map("id", "a", "label", "根"), map("id", "b", "label", "子")),
                "edges", List.of()
        )));
    }

    @Test
    void clipsLongTextAndCapsItems() {
        StringBuilder longLabel = new StringBuilder();
        for (int i = 0; i < 40; i++) longLabel.append("长");
        Map<String, Object> raw = sequenceSpec(
                map("label", longLabel.toString(), "items", List.of("1", "2", "3", "4", "5", "6")),
                map("label", "第二步"));
        Map<String, Object> spec = TutorService.normalizeDiagramSpec(raw);
        assertNotNull(spec);
        Map<?, ?> first = (Map<?, ?>) ((List<?>) spec.get("steps")).get(0);
        assertTrue(String.valueOf(first.get("label")).length() <= 41);
        assertEquals(4, ((List<?>) first.get("items")).size());
    }

    @Test
    void rejectsUnknownTypeWithoutPayload() {
        assertNull(TutorService.normalizeDiagramSpec(map("type", "pie", "data", List.of(1, 2))));
        assertNull(TutorService.normalizeDiagramSpec(map()));
        assertNull(TutorService.normalizeDiagramSpec(null));
    }

    @Test
    void writeContractRequiresBodyAndDiagram() {
        assertNull(TutorService.validateWriteBody("第一段正文", false, 0));
        assertEquals("正文为空", TutorService.validateWriteBody("   ", true, 1));
        assertTrue(TutorService.validateWriteBody("# 标题\n正文", false, 0).contains("# 标题"));
        assertTrue(TutorService.validateWriteBody("正文", true, 0).contains("必要配图块"));
    }

    @Test
    void keepsStructuredDiagramWhenFixIsTextOnly() {
        assertTrue(TutorService.keepOldStructuredDiagram(true, false, "第三个数字应改为 20581"));
        assertFalse(TutorService.keepOldStructuredDiagram(true, false, "图里第 3 步的窗口值画错了"));
        assertFalse(TutorService.keepOldStructuredDiagram(true, true, "数字写错了"));
        assertFalse(TutorService.keepOldStructuredDiagram(false, false, "数字写错了"));
    }

    @Test
    void diagramOnlyContract() {
        assertEquals("没有输出任何配图（```diagram 或 ```svg）", TutorService.validateDiagramOnly(0));
        assertNull(TutorService.validateDiagramOnly(1));
    }
}
