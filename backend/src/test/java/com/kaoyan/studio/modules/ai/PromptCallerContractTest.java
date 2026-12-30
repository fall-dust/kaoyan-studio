package com.kaoyan.studio.modules.ai;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 服务调用方与内置默认提示词契约一致性测试：
 * 防止修改 PromptDefaults 模板或协议片段时出现变量名与 Java 调用方 vars.put 键不一致
 * （如 daily_generate 传 categoryLabel 而模板要 direction、daily_comment 传 characterName 而模板要 character），
 * 以及输出 JSON 协议字段与解析代码不匹配。
 */
class PromptCallerContractTest {

    /** 各 RUNTIME 槽位 Java 调用方实际传入的 vars 键集合（不含系统注入的 learnerContext / subjectContext）。 */
    private static final Map<String, Set<String>> CALLER_VARS = new HashMap<>();
    static {
        CALLER_VARS.put("provider_ping", Set.of());
        CALLER_VARS.put("chat", Set.of());
        CALLER_VARS.put("daily_generate", Set.of("categoryLabel", "categoryDescr", "count", "theme", "referenceLines", "roleDistribution", "recentRoles", "recentQueue"));
        CALLER_VARS.put("daily_comment", Set.of("text", "characterName", "source"));
        CALLER_VARS.put("daily_check", Set.of("itemsJson"));
        CALLER_VARS.put("daily_parse", Set.of("rawText"));
        Set<String> gradeVars = Set.of("maxScore", "qType", "stem", "answer", "analysis", "answerText", "imageNote", "subjectCode");
        CALLER_VARS.put("grade_subjective", gradeVars);
        CALLER_VARS.put("grade_english", gradeVars);
        CALLER_VARS.put("drill_vision", Set.of("maxScore", "qType", "stem", "answer", "answerText", "subjectCode"));
        CALLER_VARS.put("tutor_facts", Set.of("subjectCode", "questionContext", "stem"));
        CALLER_VARS.put("tutor_plan", Set.of("subjectCode", "questionContext", "stem", "officialAnswer", "factsJson", "personalCtx", "feedback", "imageUrlsJson"));
        CALLER_VARS.put("tutor_write", Set.of("subjectCode", "questionContext", "stem", "officialAnswer", "factsJson", "derivedAnswer", "imageUrlsJson", "prevSummary", "personalCtx", "feedback", "title", "goal", "qTypeLabel", "needDiagram", "diagramReason", "diagramSpec"));
        CALLER_VARS.put("tutor_review", Set.of("subjectCode", "stem", "officialAnswer", "derivedJson", "factsJson", "feedback", "blocksBrief"));
        CALLER_VARS.put("tutor_fix", Set.of("subjectCode", "stem", "officialAnswer", "derivedJson", "factsJson", "feedback", "imageUrlsJson", "title", "needDiagram", "instruction", "oldDiagramCount", "oldBody"));
        CALLER_VARS.put("tutor_fixdia", Set.of("subjectCode", "questionContext", "stem", "factsJson", "title", "goal", "diagramReason", "diagramSpec", "body", "feedback"));
    }

    private static Map<String, String> fragmentMap() {
        Map<String, String> m = new HashMap<>();
        for (PromptDefaults.Def d : PromptDefaults.ALL) {
            if ("FRAGMENT".equals(d.objectType())) m.put(d.key(), d.defaultContent());
        }
        return m;
    }

    /** 收集模板与递归片段中引用的全部普通变量名（不含 frag: 引用键）。 */
    private static Set<String> collectVars(String sys, String user, Map<String, String> frags) {
        Set<String> out = new LinkedHashSet<>();
        out.addAll(PromptTemplate.extractVariables(sys, user));
        Deque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.addAll(PromptTemplate.extractFragmentRefs(sys, user));
        while (!queue.isEmpty()) {
            String fk = queue.poll();
            if (!seen.add(fk)) continue;
            String fc = frags.get(fk);
            assertNotNull(fc, "missing fragment " + fk);
            for (String var : PromptTemplate.extractVariables(fc)) out.add(var);
            queue.addAll(PromptTemplate.extractFragmentRefs(fc));
        }
        return out;
    }

    @Test
    void everyRuntimeSlotHasCallerContractMapping() {
        Set<String> runtimeKeys = new HashSet<>();
        for (PromptDefaults.Def d : PromptDefaults.ALL) {
            if ("RUNTIME".equals(d.objectType())) runtimeKeys.add(d.key());
        }
        assertEquals(runtimeKeys, CALLER_VARS.keySet(), "CALLER_VARS must cover every RUNTIME slot exactly once");
    }

    @Test
    void defaultTemplatesOnlyUseVariablesProvidedByCallers() {
        Map<String, String> frags = fragmentMap();
        for (PromptDefaults.Def d : PromptDefaults.ALL) {
            if (!"RUNTIME".equals(d.objectType())) continue;
            Set<String> allowed = new HashSet<>(CALLER_VARS.get(d.key()));
            allowed.addAll(PromptDefaults.AUTO_CONTEXT_VARS);
            Set<String> used = collectVars(d.defaultContent(), d.defaultUserTemplate(), frags);
            for (String name : used) {
                assertTrue(allowed.contains(name), d.key() + " template uses variable {{" + name + "}} not supplied by caller or AUTO_CONTEXT_VARS");
            }

            // 模拟 PromptService.renderDraft 必填变量缺失判定：调用方实传值全部非空
            Map<String, Object> vars = new HashMap<>();
            for (String k : allowed) vars.put(k, "sample");
            for (Map<String, Object> def : d.variables()) {
                String name = String.valueOf(def.get("name"));
                boolean required = !def.containsKey("required") || Boolean.TRUE.equals(def.get("required"));
                boolean inTemplate = d.defaultContent().contains("{{" + name + "}}") || d.defaultUserTemplate().contains("{{" + name + "}}");
                if (required && inTemplate) {
                    assertTrue(allowed.contains(name) || !PromptDefaults.AUTO_CONTEXT_VARS.contains(name),
                            d.key() + " required variable " + name + " must be caller-provided or auto context");
                }
            }

            // 实际用真实片段表渲染一遍（支持嵌套片段），确保片段链可展开且不留 {{...}} 未替换普通变量
            String sys = PromptTemplate.render(d.defaultContent(), vars, frags::get);
            String user = PromptTemplate.render(d.defaultUserTemplate(), vars, frags::get);
            for (String name : collectVars(sys, user, frags)) {
                assertFalse(sys.contains("{{" + name + "}}") || user.contains("{{" + name + "}}"), d.key() + " unrendered variable " + name);
            }
        }
    }

    @Test
    void machineParsedOutputProtocolsMatchServiceParsers() {
        Map<String, String> frags = fragmentMap();
        Map<String, List<String>> expectedMarkers = Map.of(
                "daily_generate", List.of("\"text\"", "\"character\"", "\"source\"", "\"note\""),
                "daily_check", List.of("\"id\"", "\"verdict\"", "\"reason\"", "suspect"),
                "daily_parse", List.of("\"text\"", "\"characterName\"", "\"source\""),
                "tutor_facts", List.of("\"facts\"", "\"figureFacts\"", "\"figureClear\"", "\"conflicts\""),
                "tutor_plan", List.of("\"derivedAnswer\"", "\"officialMatch\"", "\"verifyNote\"", "\"blocks\"", "\"needsDiagram\"", "\"diagramSpec\""),
                "tutor_write", List.of("needDiagram", "```svg", "viewBox"),
                "tutor_review", List.of("\"pass\"", "\"issues\"", "\"blockKey\"", "\"instruction\""),
                "tutor_fix", List.of("自动保留", "```svg"),
                "tutor_fixdia", List.of("```svg", "viewBox")
        );
        for (Map.Entry<String, List<String>> e : expectedMarkers.entrySet()) {
            PromptDefaults.Def d = PromptDefaults.BY_KEY.get(e.getKey());
            assertNotNull(d, "missing slot " + e.getKey());
            Map<String, Object> vars = new HashMap<>();
            for (String k : CALLER_VARS.get(e.getKey())) vars.put(k, "x");
            vars.put("learnerContext", "备考学习者");
            vars.put("subjectContext", "测试学科");
            String sys = PromptTemplate.render(d.defaultContent(), vars, frags::get);
            String user = PromptTemplate.render(d.defaultUserTemplate(), vars, frags::get);
            String combined = sys + "\n" + user;
            for (String marker : e.getValue()) {
                assertTrue(combined.contains(marker), e.getKey() + " rendered prompt missing parser marker: " + marker);
            }
            // 个人副本协议保护依赖 protocolKey 的显式原位引用
            String proto = PromptDefaults.PROTOCOL_BY_SLOT.get(e.getKey());
            assertNotNull(proto);
            assertTrue(PromptTemplate.extractFragmentRefs(d.defaultContent(), d.defaultUserTemplate()).contains(proto),
                    e.getKey() + " must explicitly reference its bound protocol fragment");
        }
    }
}
