package com.kaoyan.studio.modules.study;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SubjectiveNoteComposeTest {
    @Test
    void combinesCommentAndSpecificLostPoints() {
        String note = StudySessionService.composeSubjectiveNote(Map.of(
                "comment", "总体方向对但限定词缺失。",
                "lostPoints", List.of("数据：未指出符号记录，扣1分", "数据库：未指出长期储存共享，扣1分")
        ));
        assertTrue(note.startsWith("总体方向对但限定词缺失。"));
        assertTrue(note.contains("1. 数据：未指出符号记录，扣1分"));
        assertTrue(note.contains("2. 数据库：未指出长期储存共享，扣1分"));
    }

    @Test
    void handlesBlankCommentAndEmptyLostPoints() {
        assertEquals("", StudySessionService.composeSubjectiveNote(Map.of("comment", "", "lostPoints", List.of())));
        String onlyLost = StudySessionService.composeSubjectiveNote(Map.of("lostPoints", List.of("漏答要点")));
        assertTrue(onlyLost.contains("漏答要点"));
    }

    @Test
    void extractsAndStripsAnswerImages() {
        String ua = "第一问推导过程……\n\n![作答图片](/uploads/answer/abc.png)\n![重复](/uploads/answer/abc.png)\n![图2](https://example.com/b.jpg)\n![内联](javascript:bad)";
        List<String> imgs = StudySessionService.extractAnswerImages(ua);
        assertEquals(List.of("/uploads/answer/abc.png", "https://example.com/b.jpg"), imgs);
        String text = StudySessionService.stripAnswerImages(ua);
        assertFalse(text.contains("![作答图片]"));
        assertTrue(text.contains("第一问推导过程"));
    }
}