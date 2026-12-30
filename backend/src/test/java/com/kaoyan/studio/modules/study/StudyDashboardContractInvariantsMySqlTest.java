package com.kaoyan.studio.modules.study;

import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 大盘跨视图契约不变量测试（可在空沙箱或带生产数据副本的沙箱库上运行，不依赖特定题目 ID）。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class StudyDashboardContractInvariantsMySqlTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired StudyInsightController controller;

    @Test
    @SuppressWarnings("unchecked")
    void globalInvariantsHoldOnCurrentDataset() {
        // 用库内第一个真实拥有作答记录的用户作为主身份验证（只读调用）
        String uid = jdbc.query("SELECT uid FROM studio_answer_record GROUP BY uid ORDER BY COUNT(*) DESC LIMIT 1",
                rs -> rs.next() ? rs.getString(1) : null);
        if (uid == null) uid = "nonexistent_probe_uid";
        List<String> auths = List.of("study:self", "library:own", "content:read");
        StudioPrincipal p = new StudioPrincipal(uid, uid, uid, "", true, auths);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
        try {
            Map<String, Object> d = controller.statsDashboard("all").data();
            assertFalse(d.containsKey("paperScores"), "不得再返回混淆真题/一般练习的 paperScores");

            Map<String, Object> funnel = (Map<String, Object>) d.get("funnel");
            List<Map<String, Object>> steps = (List<Map<String, Object>>) funnel.get("steps");
            assertEquals(4, steps.size());
            long prev = Long.MAX_VALUE;
            for (Map<String, Object> s : steps) {
                long v = ((Number) s.get("value")).longValue();
                assertTrue(v >= 0 && v <= prev, "漏斗必须逐级非负且单调不增");
                prev = v;
            }

            List<Map<String, Object>> typeRates = (List<Map<String, Object>>) d.get("typeRates");
            assertEquals(4, typeRates.size(), "题型得分率固定四类协议");
            assertEquals(4, typeRates.stream().map(t -> String.valueOf(t.get("key"))).distinct().count());

            if (d.get("lossSampleCount") != null) {
                int sum = ((List<Map<String, Object>>) d.get("lossReasons")).stream()
                        .mapToInt(x -> ((Number) x.get("value")).intValue()).sum();
                assertEquals(((Number) d.get("lossSampleCount")).intValue(), sum, "失分归因各类之和必须等于有效讲评总数");
            }

            Map<String, Object> examStats = (Map<String, Object>) d.get("examStats");
            List<Map<String, Object>> tracks = (List<Map<String, Object>>) examStats.get("tracks");
            java.util.Set<Long> dedicatedViewIds = new java.util.HashSet<>();
            for (Map<String, Object> t : tracks) {
                for (Map<String, Object> y : (List<Map<String, Object>>) t.get("sourceYears")) {
                    assertNotNull(y.get("year"));
                }
                for (Map<String, Object> py : (List<Map<String, Object>>) t.get("paperYears")) {
                    dedicatedViewIds.add(((Number) py.get("viewId")).longValue());
                    assertNotNull(py.get("scoreRate"));
                }
            }
            List<Map<String, Object>> mocks = (List<Map<String, Object>>) examStats.get("mockPapers");
            for (Map<String, Object> m : mocks) dedicatedViewIds.add(((Number) m.get("viewId")).longValue());

            List<Map<String, Object>> vs = (List<Map<String, Object>>) d.get("viewScores");
            for (Map<String, Object> row : vs) {
                assertFalse(dedicatedViewIds.contains(((Number) row.get("viewId")).longValue()), "真题/预测专区视图不得同时出现在一般练习视图得分率中");
                assertNotNull(row.get("fullScore"));
            }

            for (String sc : List.of("408", "302", "db")) {
                Map<String, Object> ds = controller.statsDashboard(sc).data();
                Map<String, Object> es = (Map<String, Object>) ds.get("examStats");
                for (Map<String, Object> t : (List<Map<String, Object>>) es.get("tracks")) {
                    assertEquals(sc, String.valueOf(t.get("subjectCode")), "单科目筛选下 tracks 不得混入其它科目");
                }
                for (Map<String, Object> m : (List<Map<String, Object>>) es.get("mockPapers")) {
                    assertEquals(sc, String.valueOf(m.get("subjectCode")), "单科目筛选下 mockPapers 不得混入其它科目");
                }
                for (Map<String, Object> r : (List<Map<String, Object>>) ds.get("timeTop")) {
                    assertEquals(sc, String.valueOf(r.get("subjectCode")), "停留时长 Top 10 必须严格属于所选科目");
                }
                for (Map<String, Object> r : (List<Map<String, Object>>) ds.get("recentJudge")) {
                    assertEquals(sc, String.valueOf(r.get("subjectCode")), "最近判卷动态必须严格属于所选科目");
                }
            }

            System.out.println("[DASHBOARD-INVARIANT-PROBE] tracks=" + tracks.size()
                    + " paperYears=" + tracks.stream().mapToInt(t -> ((List<?>) t.get("paperYears")).size()).sum()
                    + " mockPapers=" + mocks.size()
                    + " viewScores=" + vs.size()
                    + " funnel=" + steps.stream().map(s -> s.get("value")).toList()
                    + " lossSampleCount=" + d.get("lossSampleCount"));
            for (Map<String, Object> t : tracks) {
                System.out.println("[TRACK] " + t.get("subjectCode") + "/" + t.get("subjectName")
                        + " sourceYears=" + ((List<?>) t.get("sourceYears")).size()
                        + " paperYears=" + ((List<?>) t.get("paperYears")).size());
            }
            System.out.println("[MOCKS] " + mocks.stream().map(m -> m.get("title") + ":" + m.get("earned") + "/" + m.get("maxScore") + "(" + m.get("scoreRate") + "%)").limit(8).toList());
            System.out.println("[VIEW-SAMPLE] " + vs.stream().limit(6).map(v -> v.get("title") + ":" + v.get("earned") + "/" + v.get("fullScore")).toList());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
