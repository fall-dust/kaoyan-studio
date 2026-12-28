package com.kaoyan.studio.modules.bank;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 错题池铁律单测：①手动移出后答错不自动拉回；②复现/首刷判对不自动移出池。 */
class PoolServiceTest {
    private JdbcTemplate jdbc;
    private PoolService poolService;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        poolService = new PoolService(jdbc);
    }

    @Test
    void manualOutSuppressesAutoPullBackWhenJudgedWrongAgain() {
        Map<String, Object> outRow = new HashMap<>();
        outRow.put("status", "OUT");
        outRow.put("source", "MANUAL_OUT");
        outRow.put("wrong_count", 3);
        outRow.put("last_wrong_at", null);
        when(jdbc.queryForList(contains("FROM studio_wrong_pool_item WHERE uid=? AND question_id=?"), eq("u1"), eq(10L)))
                .thenReturn(List.of(outRow));

        Map<String, Object> info = poolService.onJudged("u1", 10L, false, "DRILL", 777L);

        assertEquals(true, info.get("suppressedByManualOut"));
        assertEquals(false, info.get("inPool"));
        // 不允许执行把状态改回 IN、wrong_count+1 的 SQL
        verify(jdbc, never()).update(contains("status='IN', wrong_count=wrong_count+1"), any(Object[].class));
        // meta 镜像保持 in_pool=0 / pool_manual_out=1
        @SuppressWarnings({"rawtypes", "unchecked"})
        org.mockito.ArgumentCaptor<java.util.List> cap = org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        verify(jdbc, atLeastOnce()).batchUpdate(contains("studio_question_user_meta"), cap.capture());
        Object[] row = (Object[]) cap.getValue().get(0);
        assertArrayEquals(new Object[]{"u1", 10L, 0, 1}, row);
    }

    @Test
    void normalWrongWithoutManualOutIsAddedToPool() {
        when(jdbc.queryForList(contains("FROM studio_wrong_pool_item WHERE uid=? AND question_id=?"), eq("u1"), eq(11L)))
                .thenReturn(List.of());
        when(jdbc.queryForList(contains("SELECT pool_manual_out FROM studio_question_user_meta"), eq("u1"), eq(11L)))
                .thenReturn(List.of(Map.of("pool_manual_out", 0)));
        when(jdbc.queryForList(contains("SELECT id FROM studio_bank WHERE kind='WRONG'"), eq("u1")))
                .thenReturn(List.of(Map.of("id", 5L)));

        Map<String, Object> info = poolService.markWrong("u1", 11L, "DRILL", 888L);

        assertEquals(false, info.get("suppressedByManualOut"));
        verify(jdbc, times(1)).update(contains("status='IN', wrong_count=wrong_count+1"),
                eq("u1"), eq(11L), eq("DRILL"), eq(888L), eq(888L));
        verify(jdbc, times(1)).update("INSERT IGNORE INTO studio_bank_item(bank_id, question_id) VALUES (?, ?)", 5L, 11L);
    }

    @Test
    void judgingFullScoreNeverChangesPoolMembership() {
        Map<String, Object> inRow = new HashMap<>();
        inRow.put("status", "IN");
        inRow.put("source", "FIRST_WRONG");
        inRow.put("wrong_count", 2);
        when(jdbc.queryForList(contains("FROM studio_wrong_pool_item WHERE uid=? AND question_id=?"), eq("u1"), eq(12L)))
                .thenReturn(List.of(inRow));

        Map<String, Object> info = poolService.onJudged("u1", 12L, true, "DRILL", 999L);

        assertEquals(true, info.get("inPool"));
        assertEquals(false, info.get("suppressedByManualOut"));
        // 判对只读池信息，绝不写池表、meta 或错题库成员
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
}
