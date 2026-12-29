package com.kaoyan.studio.modules.ai;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PromptDefaultsIntegrityTest {

    @Test
    void builtinKeysAreUniqueAndProtocolBindingsResolveToFragments() {
        Set<String> keys = new HashSet<>();
        for (PromptDefaults.Def d : PromptDefaults.ALL) {
            assertTrue(keys.add(d.key()), "duplicate builtin key: " + d.key());
        }
        assertEquals(PromptDefaults.ALL.size(), PromptDefaults.BY_KEY.size());
        for (Map.Entry<String, String> e : PromptDefaults.PROTOCOL_BY_SLOT.entrySet()) {
            PromptDefaults.Def target = PromptDefaults.BY_KEY.get(e.getKey());
            assertNotNull(target, "slot missing for protocol binding: " + e.getKey());
            assertEquals("RUNTIME", target.objectType());
            PromptDefaults.Def frag = PromptDefaults.BY_KEY.get(e.getValue());
            assertNotNull(frag, "protocol fragment missing: " + e.getValue());
            assertEquals("FRAGMENT", frag.objectType());
        }
        assertFalse(PromptDefaults.PERSONAL_DEFAULT_SLOTS.contains("provider_ping"));
    }

    @Test
    void defaultRuntimeTemplatesDoNotHardcodePersonalExamYearOr408Major() {
        for (PromptDefaults.Def d : PromptDefaults.ALL) {
            if (!"RUNTIME".equals(d.objectType()) || "grade_english".equals(d.key())) continue;
            assertFalse(d.defaultContent().contains("2027"), d.key() + " hardcodes year 2027");
            assertFalse(d.defaultUserTemplate().contains("2027"), d.key() + " user template hardcodes year 2027");
            assertFalse(d.defaultContent().contains("408 计算机专硕"), d.key() + " hardcodes 408 major");
            assertFalse(d.defaultContent().contains("数学与 408"), d.key() + " hardcodes 408 subject scope");
        }
    }

    @Test
    void defaultProtocolReferencesAreExpandable() {
        for (PromptDefaults.Def d : PromptDefaults.ALL) {
            if (!"RUNTIME".equals(d.objectType())) continue;
            Set<String> refs = PromptTemplate.extractFragmentRefs(d.defaultContent(), d.defaultUserTemplate());
            for (String ref : refs) {
                assertTrue(PromptDefaults.BY_KEY.containsKey(ref), d.key() + " references missing fragment " + ref);
            }
            String proto = PromptDefaults.PROTOCOL_BY_SLOT.get(d.key());
            if (proto != null) {
                assertTrue(refs.contains(proto), d.key() + " default template should reference its bound protocol fragment");
            }
        }
    }
}
