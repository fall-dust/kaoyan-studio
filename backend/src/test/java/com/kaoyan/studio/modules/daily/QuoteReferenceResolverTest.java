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
        assertEquals("", resolver.workLabel("wangzhe"));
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
}