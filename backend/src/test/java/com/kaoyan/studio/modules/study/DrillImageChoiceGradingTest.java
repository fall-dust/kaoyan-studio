package com.kaoyan.studio.modules.study;

import com.kaoyan.studio.common.BizException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 复现端纯图片选择题：AI 只负责识别选项字母，程序用 ChoiceAnswer 判分。
 */
class DrillImageChoiceGradingTest {

    @Test
    void modelVerdictCannotOverrideRecognizedLetters() {
        // 即使外部想给 OK，只要识别出字母 B 而标准答案是 A，程序判 0 分
        assertEquals(0.0, DrillRoundService.gradeImageChoiceScore("B", "A", null, 5.0));
        assertEquals(5.0, DrillRoundService.gradeImageChoiceScore("a", "A", null, 5.0));
        assertEquals(4.0, DrillRoundService.gradeImageChoiceScore("AC", "CA", null, 4.0));
        assertEquals(0.0, DrillRoundService.gradeImageChoiceScore("A", "AC", null, 4.0));
    }

    @Test
    void unrecognizableLettersThrowBizExceptionInsteadOfGuessing() {
        assertThrows(BizException.class, () -> DrillRoundService.gradeImageChoiceScore("", "A", null, 4.0));
        assertThrows(BizException.class, () -> DrillRoundService.gradeImageChoiceScore(null, "A", null, 4.0));
        assertThrows(BizException.class, () -> DrillRoundService.gradeImageChoiceScore("看不清", "A", null, 4.0));
    }

    @Test
    void missingStandardAnswerLettersThrowsBizException() {
        assertThrows(BizException.class, () -> DrillRoundService.gradeImageChoiceScore("A", "", "只写了公式", 4.0));
    }
}
