package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PromptTemplateTest {

    @Test
    void rendersVariablesAndPreservesJsonSingleBraces() {
        String tpl = "题目：{{stem}}，JSON 输出格式：{\"score\":1}，占位变量 {{ empty_var }}，未传 {{missing}}";
        String out = PromptTemplate.render(tpl, Map.of("stem", "求 $x^2$ 导数", "empty_var", ""), k -> "");
        assertEquals("题目：求 $x^2$ 导数，JSON 输出格式：{\"score\":1}，占位变量 ，未传 ", out);
    }

    @Test
    void resolvesNestedFragmentsAndDetectsCycles() {
        Map<String, String> frags = Map.of(
                "a", "片段A[{{var}} -> {{frag:b}}]",
                "b", "片段B",
                "loop1", "X{{frag:loop2}}",
                "loop2", "Y{{frag:loop1}}"
        );
        String out = PromptTemplate.render("开头 {{frag:a}}", Map.of("var", "值"), frags::get);
        assertEquals("开头 片段A[值 -> 片段B]", out);

        BizException ex = assertThrows(BizException.class,
                () -> PromptTemplate.render("{{frag:loop1}}", Map.of(), frags::get));
        assertTrue(ex.getMessage().contains("循环引用"));
    }

    @Test
    void extractsVariablesAndFragmentRefsDistinctly() {
        String tpl = "{{ stem }} 与 {{stem}} 和 {{frag:svg_spec}} 以及 {{frag:other}}";
        assertEquals(List.of("stem"), PromptTemplate.extractVariables(tpl));
        assertEquals(Set.of("svg_spec", "other"), PromptTemplate.extractFragmentRefs(tpl));
        assertTrue(PromptTemplate.isValidVariableName("maxScore"));
        assertFalse(PromptTemplate.isValidVariableName("1abc"));
        assertFalse(PromptTemplate.isValidVariableName("a-b"));
    }
}
