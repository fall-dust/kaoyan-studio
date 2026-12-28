package com.kaoyan.studio.modules.study;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StudySessionRoundTitleTest {
    private static Map<String, Object> row(long id, String kind) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("kind", kind);
        return m;
    }

    @Test
    void firstBatchDoesNotConsumeStudyRoundNumbers() {
        // 首刷 id=1 + 研习 id=2：研习是第 1 轮而不是第 2 轮（输入按 id DESC）
        List<Map<String, Object>> rows = new ArrayList<>(List.of(row(2L, "STUDY"), row(1L, "FIRST")));
        Map<Long, Integer> ranks = StudySessionService.computeKindRanks(rows);
        assertEquals(1, ranks.get(1L));
        assertEquals(1, ranks.get(2L));
    }

    @Test
    void deletingEarlierRoundCompactsRemainingRanks() {
        // 首刷 + 研习三轮（10、20、30），删掉第 1 轮研习（id=10）后，原第 2、3 轮递补为第 1、2 轮
        List<Map<String, Object>> remaining = new ArrayList<>(List.of(row(30L, "STUDY"), row(20L, "STUDY"), row(1L, "FIRST")));
        Map<Long, Integer> ranks = StudySessionService.computeKindRanks(remaining);
        assertEquals(1, ranks.get(20L));
        assertEquals(2, ranks.get(30L));
        assertEquals(1, ranks.get(1L));
    }

    @Test
    void defaultTitlesAreRenderedDynamicallyWhileCustomTitlesStayVerbatim() {
        assertEquals("2009 年 408 试卷 · 研习作答（第 1 轮）",
                StudySessionService.formatDefaultRoundTitle("2009 年 408 试卷 · 研习作答（第 3 轮）", 1));
        assertEquals("研习作答（第 2 轮）", StudySessionService.formatDefaultRoundTitle("研习作答", 2));
        assertEquals("test · 首刷作答（第 1 轮）", StudySessionService.formatDefaultRoundTitle("test · 首刷作答（第 1 轮）", 1));
        // 自定义/归档标题不改写
        assertEquals("2009 年 408 试卷 · 首刷作答档案（已封存）",
                StudySessionService.formatDefaultRoundTitle("2009 年 408 试卷 · 首刷作答档案（已封存）", 1));
        assertEquals("首刷批次（一刷）", StudySessionService.formatDefaultRoundTitle("首刷批次（一刷）", 1));
        assertEquals("第 1 次整卷重刷", StudySessionService.formatDefaultRoundTitle("第 1 次整卷重刷", 2));
    }
}
