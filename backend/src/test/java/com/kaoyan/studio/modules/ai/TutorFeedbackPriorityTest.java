package com.kaoyan.studio.modules.ai;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「用户特别要求」优先级与落实硬约束契约测试：
 * ① plan / write 模板必须显式声明优先级链（事实锚点与输出协议 &gt; 本次特别要求 &gt; 个人长期偏好与默认写作风格）；
 * ② review 必须带「特别要求落实核查」硬项，用户明确要求配图而全篇无对应原理图时必须报 issue；
 * ③ fixdia 必须接收 feedback，补图时不丢用户对图内容的具体要求；
 * ④ 程序兜底能识别 feedback 的配图意图，并只在「全篇无图且尚未补过图」时插入补图步骤。
 */
class TutorFeedbackPriorityTest {

    private static Map<String, String> fragments() {
        Map<String, String> m = new HashMap<>();
        for (PromptDefaults.Def d : PromptDefaults.ALL) {
            if ("FRAGMENT".equals(d.objectType())) m.put(d.key(), d.defaultContent());
        }
        return m;
    }

    /** 用变量契约里的默认示例值渲染整份模板（含 System 与 User、片段展开）。 */
    private static String rendered(String slotKey) {
        PromptDefaults.Def d = PromptDefaults.BY_KEY.get(slotKey);
        assertNotNull(d, "missing slot " + slotKey);
        Map<String, Object> vars = new HashMap<>();
        for (Map<String, Object> v : d.variables()) vars.put(String.valueOf(v.get("name")), "示例");
        Map<String, String> frags = fragments();
        return PromptTemplate.render(d.defaultContent(), vars, frags::get) + "\n"
                + PromptTemplate.render(d.defaultUserTemplate(), vars, frags::get);
    }

    @Test
    void planPutsFeedbackAboveDefaultsButBelowFactsAndProtocol() {
        String s = rendered("tutor_plan");
        assertTrue(s.contains("事实锚点与输出协议 > 本次特别要求"),
                "plan 模板必须声明事实锚点与输出协议高于本次特别要求");
        assertTrue(s.contains("本次特别要求 > 个人长期偏好与默认写作风格"),
                "plan 模板必须声明本次特别要求高于个人长期偏好与默认写作风格");
        assertTrue(s.contains("逐条落实"), "plan 模板必须要求把特别要求逐条落到块规划");
    }

    @Test
    void writePutsFeedbackAboveDefaultsButBelowFactsAndProtocol() {
        String s = rendered("tutor_write");
        assertTrue(s.contains("事实锚点与输出协议 > 本次特别要求"),
                "write 模板必须声明事实锚点与输出协议高于本次特别要求");
        assertTrue(s.contains("本次特别要求 > 个人长期偏好与默认写作风格"),
                "write 模板必须声明本次特别要求高于个人长期偏好与默认写作风格");
    }

    @Test
    void reviewCarriesHardComplianceCheckForFeedback() {
        String s = rendered("tutor_review");
        assertTrue(s.contains("特别要求落实核查"), "review 模板必须含「特别要求落实核查」硬核查项");
        assertTrue(s.contains("必须作为 issue 返回") || s.contains("作为 issue 返回"),
                "review 模板必须写明未落实的特别要求要作为 issue 返回");
        assertTrue(s.contains("svg"), "review 模板的缺图核查必须点明 svg 原理图");
    }

    @Test
    void fixdiaBindsFeedbackVariableAndTemplate() {
        PromptDefaults.Def d = PromptDefaults.BY_KEY.get("tutor_fixdia");
        assertNotNull(d);
        boolean declared = d.variables().stream()
                .anyMatch(v -> "feedback".equals(String.valueOf(v.get("name"))));
        assertTrue(declared, "tutor_fixdia 变量契约必须声明 feedback（补图不得丢用户对图的要求）");
        assertTrue(rendered("tutor_fixdia").contains("本次特别要求"), "tutor_fixdia 模板必须含本次特别要求段落");
    }

    @Test
    void detectsDiagramIntentInFeedback() {
        assertTrue(TutorService.feedbackRequiresDiagram("补一张受力分析示意图"));
        assertTrue(TutorService.feedbackRequiresDiagram("重点讲第二问的放缩，并配一张原理图"));
        assertTrue(TutorService.feedbackRequiresDiagram("画个链表指针重接图"));
        assertFalse(TutorService.feedbackRequiresDiagram("重点讲第二问的放缩"));
        assertFalse(TutorService.feedbackRequiresDiagram(""));
        assertFalse(TutorService.feedbackRequiresDiagram("无"));
    }

    @Test
    void fallbackOnlyWhenNoDiagramAnywhereAndNotYetCompensated() {
        assertTrue(TutorService.needsFeedbackDiagramFallback("补一张示意图", 0, false));
        assertFalse(TutorService.needsFeedbackDiagramFallback("补一张示意图", 1, false),
                "全篇已有图时不得重复补图");
        assertFalse(TutorService.needsFeedbackDiagramFallback("补一张示意图", 0, true),
                "已有补图步骤时不得重复插入");
        assertFalse(TutorService.needsFeedbackDiagramFallback("重点讲第二问", 0, false),
                "feedback 未要求配图时不触发兜底");
    }

    @Test
    void fixdiaSpecPrefersPlanButEscalatesExplicitUserDiagramRequest() {
        assertEquals("阴影区域与正负号标注",
                TutorService.resolveFixdiaSpec("阴影区域与正负号标注", "补一张受力分析示意图"),
                "计划已给出图上要素时保持计划口径");
        assertEquals("按用户特别要求绘制：必须补一张受力分析示意图",
                TutorService.resolveFixdiaSpec("", "必须补一张受力分析示意图"),
                "计划没给图要素而用户明确要图时，用户原话必须升格为「图上必须表达的内容」");
        assertEquals("本块核心几何/结构关系及关键标注",
                TutorService.resolveFixdiaSpec("  ", "重点讲第二问的放缩"),
                "无图要求时保持通用兜底");
    }

    @Test
    void picksCoreDerivationBlockForFeedbackDiagram() {
        List<Map<String, Object>> blocks = List.of(
                Map.of("key", "b1", "title", "审题锚点与突破口", "goal", "找入手点"),
                Map.of("key", "b2", "title", "核心推导全过程", "goal", "逐步推导出答案"));
        Map<String, Object> picked = TutorService.pickFeedbackDiagramBlock(blocks);
        assertNotNull(picked);
        assertEquals("b2", String.valueOf(picked.get("key")), "优先给核心推导块补图");
        assertEquals("b1", String.valueOf(TutorService.pickFeedbackDiagramBlock(
                List.of(Map.of("key", "b1", "title", "易错边界", "goal", "核对"))).get("key")));
        assertNull(TutorService.pickFeedbackDiagramBlock(List.of()));
    }
}
