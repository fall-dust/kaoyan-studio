package com.kaoyan.studio.modules.daily;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class QuoteReferenceResolverTest {

    @Test
    void extractLinesParsesTypeAndContentPairs() {
        String wikitext = """
                {{角色/语音1
                |语音类型=初次见面…
                |语音文件=player1-玛薇卡_初次见面…
                |语音内容=现任火神玛薇卡，助你的视野中再无漆黑。
                |语音内容日语=ignore
                }}
                {{角色/语音1
                |语音类型=元素爆发·其一
                |语音文件=player1-玛薇卡_元素爆发1
                |语音内容=恭听太阳的轰鸣！
                }}
                """;
        List<String> lines = QuoteReferenceResolver.extractLines(wikitext);
        assertEquals(2, lines.size());
        assertEquals("（初次见面…）现任火神玛薇卡，助你的视野中再无漆黑。", lines.get(0));
        assertEquals("（元素爆发·其一）恭听太阳的轰鸣！", lines.get(1));
    }

    @Test
    void extractLinesStripsMarkupAndKeepsPairedOrder() {
        String wikitext = """
                |语音类型=闲聊·循光
                |语音内容=许多昆虫有循光而行的本能，<br>人类也是如此，只是我们称那道光为「[[希望]]」。
                |语音类型=未闭合类型
                |语音内容=
                """;
        List<String> lines = QuoteReferenceResolver.extractLines(wikitext);
        assertEquals(1, lines.size());
        assertFalse(lines.get(0).contains("<br>"));
        assertFalse(lines.get(0).contains("[["));
        assertTrue(lines.get(0).contains("希望"));
    }

    @Test
    void cleanThemeStripsMarkdownAndOuterWrappers() {
        assertEquals("哥伦比娅", QuoteReferenceResolver.cleanTheme("**哥伦比娅**"));
        assertEquals("哥伦比娅", QuoteReferenceResolver.cleanTheme("  「哥伦比娅」 "));
        assertEquals("玛薇卡", QuoteReferenceResolver.cleanTheme("《玛薇卡》"));
        assertEquals("钟离", QuoteReferenceResolver.cleanTheme("# 钟离语音"));
        assertEquals("玛薇卡", QuoteReferenceResolver.cleanTheme("`玛薇卡`"));
        assertEquals("", QuoteReferenceResolver.cleanTheme(null));
        assertEquals("", QuoteReferenceResolver.cleanTheme("  无  "));
        assertEquals("", QuoteReferenceResolver.cleanTheme("***"));
    }

    @Test
    void referenceBlockFallsBackToNoneForUnknownCategoryOrBlankTheme() {
        QuoteReferenceResolver resolver = new QuoteReferenceResolver();
        assertEquals("无", resolver.referenceBlock("real", "玛薇卡"));
        assertEquals("无", resolver.referenceBlock("yuanshen", ""));
        assertEquals("无", resolver.referenceBlock("yuanshen", "玛薇卡 原神"));
        assertEquals("原神", resolver.workLabel("yuanshen"));
        assertEquals("王者荣耀", resolver.workLabel("wangzhe"));
        assertEquals("", resolver.workLabel("real"));
        assertEquals("", resolver.detectWorkCategory("  "));
    }

    @Test
    void nearCharacterNameAllowsSingleTypoButRejectsThemeWordsHijack() {
        // 同音/单字错字容错保留
        assertTrue(QuoteReferenceResolver.isNearCharacterName("哥伦比亚", "哥伦比娅"));
        assertTrue(QuoteReferenceResolver.isNearCharacterName("玛维卡", "玛薇卡"));
        assertTrue(QuoteReferenceResolver.isNearCharacterName("哥伦比娅", "哥伦比娅"));
        // 普通主题词/长词绝不劫持到无关角色（实测线上曾发生「下雨」→「班尼特」）
        assertFalse(QuoteReferenceResolver.isNearCharacterName("下雨", "班尼特"));
        assertFalse(QuoteReferenceResolver.isNearCharacterName("晚安", "恩肖"));
        assertFalse(QuoteReferenceResolver.isNearCharacterName("可爱", "可爱玩偶"));
        assertFalse(QuoteReferenceResolver.isNearCharacterName("可", "可莉"));
        assertFalse(QuoteReferenceResolver.isNearCharacterName("勇气", "勇气戴于心上"));
    }

    @Test
    void wzLineCleaningAndVoiceParsingKeepVerbatimQuoteAndDefaultSkin() throws Exception {
        assertEquals("大河之剑天上来！",
                QuoteReferenceResolver.cleanWzLine("大河之剑天上来！（改编自李白《将进酒·君不见》）"));
        assertEquals("今朝有酒今朝醉！", QuoteReferenceResolver.cleanWzLine("今朝有酒今朝醉！（选自罗隐《自遣》）"));
        assertEquals("一篇诗，一斗酒", QuoteReferenceResolver.cleanWzLine("一篇诗，<br>一斗酒"));

        String json = """
                {"dqpfyy_5403":[
                  {"pfmczt_7754":"青莲剑仙","yylbzt_9132":[
                    {"yygn_8632":"大厅语音","yywbzt_1517":"一篇诗，一斗酒，一曲长歌，一剑天涯。"},
                    {"yygn_8632":"大厅语音","yywbzt_1517":"但愿长醉不复醒！（选自李白《将进酒·君不见》）"}
                  ]},
                  {"pfmczt_7754":"千年之狐","yylbzt_9132":[
                    {"yygn_8632":"大厅语音","yywbzt_1517":"狐鸣风啸！皮肤台词不应混入默认池"}
                  ]}
                ]}
                """;
        QuoteReferenceResolver.WzHero hero = QuoteReferenceResolver.parseWzHeroVoice("131", "李白", json);
        assertEquals("李白", hero.name());
        assertEquals("青莲剑仙", hero.defaultSkinName());
        assertEquals(List.of("一篇诗，一斗酒，一曲长歌，一剑天涯。", "但愿长醉不复醒！"), hero.defaultLines());
    }

    @Test
    void themeKeywordsAndScoringHandleShortAndCompoundThemes() {
        List<String> shortKw = QuoteReferenceResolver.themeKeywords("下雨");
        assertEquals(List.of("下雨"), shortKw);
        List<String> compound = QuoteReferenceResolver.themeKeywords("坚持自律");
        assertTrue(compound.contains("坚持自律"));
        assertTrue(compound.contains("坚持"));
        assertTrue(compound.contains("自律"));
        // 复合主题：整词命中得分显著高于单个分词命中；完全不含关键词的原句得 0
        int fullHit = QuoteReferenceResolver.scoreLineForTheme("下雨天最适合在家睡觉了。", "下雨", shortKw);
        int bigramHit = QuoteReferenceResolver.scoreLineForTheme("唯有坚持，方能走到最后。", "坚持自律", compound);
        assertTrue(fullHit > bigramHit);
        assertEquals(0, QuoteReferenceResolver.scoreLineForTheme("今天天气真晴朗", "下雨", shortKw));
        assertFalse(QuoteReferenceResolver.isNearCharacterName("坚持自律", "百里守约"));
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path tempDir;

    @Test
    void localCorpusSeparatesExactCharacterFromNearNameThemeAndTypo() throws Exception {
        java.nio.file.Path cacheDir = tempDir.resolve("quote-cache");
        java.nio.file.Files.createDirectories(cacheDir);
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        java.util.List<java.util.Map<String, Object>> pages = new java.util.ArrayList<>();
        java.util.List<String> rainLines = new java.util.ArrayList<>(List.of("下雨的时候我会安静地待在家里。", "下雨天最适合睡觉和休息。", "雨天路滑大家走路要小心。"));
        pages.add(new java.util.LinkedHashMap<>() {{ put("pageTitle", "甘雨语音"); put("canonicalName", "甘雨"); put("lines", rainLines); }});
        pages.add(new java.util.LinkedHashMap<>() {{ put("pageTitle", "哥伦比娅语音"); put("canonicalName", "哥伦比娅"); put("lines", List.of("愿月光照亮你的前路。", "黑夜里也有温柔的歌声。", "别担心，我一直都在这里。")); }});
        for (int i = 2; i < 22; i++) {
            List<String> ls = new java.util.ArrayList<>(List.of("我们一起努力向前走吧。", "今天也是充满希望的一天。"));
            if (i % 2 == 0) ls.add("外面又下起雨来了，记得带伞呀。");
            String name = "角色甲" + (char) ('A' + i);
            pages.add(new java.util.LinkedHashMap<>() {{ put("pageTitle", name + "语音"); put("canonicalName", name); put("lines", ls); }});
        }
        java.util.Map<String, Object> root = new java.util.LinkedHashMap<>();
        root.put("pages", pages);
        om.writeValue(cacheDir.resolve("yuanshen-voice-corpus.json").toFile(), root);

        QuoteReferenceResolver r = new QuoteReferenceResolver();
        r.setDataDirForTest(tempDir.toString());

        assertNull(r.lookupCharacterExact("下雨", "yuanshen"), "「下雨」不能因与「甘雨」差 1 字被精确匹配命中");
        assertNotNull(r.lookupCharacterExact("甘雨", "yuanshen"));
        assertEquals("甘雨", r.lookupCharacterExact("甘雨", "yuanshen").canonicalName());

        QuoteReferenceResolver.ThemeReference pool = r.lookupThemePool("下雨", "yuanshen");
        assertNotNull(pool);
        assertTrue(pool.entries().size() >= 2);
        assertTrue(pool.entries().stream().anyMatch(e -> e.text().contains("下雨") || e.text().contains("雨")));

        assertNull(r.lookupCharacter("哥伦比亚", "yuanshen", false), "禁模糊时不应命中错字角色");
        assertEquals("哥伦比娅", r.lookupCharacter("哥伦比亚", "yuanshen", true).canonicalName(), "开启模糊后错字可纠正为哥伦比娅");
    }
}