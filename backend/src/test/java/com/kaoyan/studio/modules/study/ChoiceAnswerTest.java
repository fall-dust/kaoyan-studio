package com.kaoyan.studio.modules.study;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChoiceAnswerTest {

    @Test
    void pureLetterAnswerIsExtracted() {
        assertEquals("D", ChoiceAnswer.standardLetters("**答案 D** O(max(m,n))", ""));
        assertEquals("C", ChoiceAnswer.standardLetters("C", ""));
        assertEquals("D", ChoiceAnswer.standardLetters("**D**。", ""));
    }

    @Test
    void ignoresEnglishTokensLikeComplexityCpiUsb() {
        assertEquals("D", ChoiceAnswer.standardLetters("", "时间复杂度为 O(max(m,n))，空间复杂度 O(1)，涉及 CPI 与 USB 总线，故选 D。"));
        assertEquals("B", ChoiceAnswer.standardLetters("解析：CPI、CPU、I/O 均为英文缩写", "**答案：**B（30、32）"));
        // 不应把整串英文单词抓成多字母标准答案
        String std = ChoiceAnswer.standardLetters("", "本题涉及 CPU、CPI、DMA、USB 等概念");
        assertTrue(std.isEmpty() || std.length() == 1, "非答案英文词不应误抓为多字母标准答案，实际：" + std);
    }

    @Test
    void explicitStandardAnswerAnchorsTakePriority() {
        assertEquals("D", ChoiceAnswer.standardLetters("", "**标准答案：**D\n下文提到其他选项 A、B、C 的错误原因"));
        assertEquals("C", ChoiceAnswer.standardLetters("", "标准答案：**C**。故 C 项最恰当"));
        assertEquals("D", ChoiceAnswer.standardLetters("", "正确选项为 **D**，其余项不符合题意"));
        assertEquals("B", ChoiceAnswer.standardLetters("", "综合上述分析，故选 B。"));
    }

    @Test
    void multiSelectLettersAreNormalizedSortedUnique() {
        assertEquals("AC", ChoiceAnswer.standardLetters("A、C", ""));
        assertEquals("ABD", ChoiceAnswer.userLetters("d、a、b"));
        assertTrue(ChoiceAnswer.isChoiceType("multi"));
        assertTrue(ChoiceAnswer.isChoiceType("choice"));
        assertFalse(ChoiceAnswer.isChoiceType("essay"));
        assertFalse(ChoiceAnswer.isChoiceType("fill"));
        assertTrue(ChoiceAnswer.matches("C、A", "AC", ""));
        assertFalse(ChoiceAnswer.matches("A", "AC", ""));
    }

    @Test
    void userAnswerOnlyReadsAnswerNotTrailingExplanation() {
        assertEquals("B", ChoiceAnswer.userLetters("B（A不对）"));
        assertEquals("D", ChoiceAnswer.userLetters("选 D"));
        assertEquals("D", ChoiceAnswer.userLetters("答案：D"));
        assertEquals("A", ChoiceAnswer.userLetters("a"));
    }

    @Test
    void missingStandardAnswerNeverGuesses() {
        String std = ChoiceAnswer.standardLetters("", "这道题的推导过程包含若干数学符号与文字说明。");
        assertEquals("", std);
        assertFalse(ChoiceAnswer.matches("A", "", std));
    }
}
