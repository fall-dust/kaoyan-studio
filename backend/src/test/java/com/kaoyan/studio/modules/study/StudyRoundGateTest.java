package com.kaoyan.studio.modules.study;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StudyRoundGateTest {
    @Test
    void studyCannotStartBeforeFirstBrushSealed() {
        // 首刷未开始（无已封存首刷，且无未封存首刷行）
        assertNotNull(StudySessionService.studyStartBlockReason(false, 0, 0));
        // 存在未封存首刷行：即使另有已封存首刷，也要求先封存当前首刷
        assertNotNull(StudySessionService.studyStartBlockReason(false, 1, 0));
        assertNotNull(StudySessionService.studyStartBlockReason(true, 1, 0));
    }

    @Test
    void studyNextRoundBlockedUntilCurrentRoundSealed() {
        // 首刷已封存，但仍有未封存研习批次 -> 拦截下一轮
        assertNotNull(StudySessionService.studyStartBlockReason(true, 0, 1));
        assertNotNull(StudySessionService.studyStartBlockReason(true, 0, 2));
    }

    @Test
    void studyAllowedOnlyWhenFirstSealedAndNoOpenStudyRound() {
        assertNull(StudySessionService.studyStartBlockReason(true, 0, 0));
    }
}
