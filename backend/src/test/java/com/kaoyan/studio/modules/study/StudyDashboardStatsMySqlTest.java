package com.kaoyan.studio.modules.study;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 统计大盘重构契约集成测试（默认跳过，KAOYAN_RUN_DB_TESTS=true 时在沙箱库执行）。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class StudyDashboardStatsMySqlTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired QuestionService questionService;
    @Autowired StudyInsightController insightController;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private final String uidA = "sda" + suffix;
    private final String uidB = "sdb" + suffix;
    private final String customSub = "sc" + suffix;
    private final List<Long> qIds = new ArrayList<>();
    private final List<Long> viewIds = new ArrayList<>();
    private final List<Long> sessionIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long sid : sessionIds) {
            jdbc.update("DELETE FROM studio_study_session_item WHERE session_id=?", sid);
            jdbc.update("DELETE FROM studio_study_session WHERE id=?", sid);
        }
        for (Long vid : viewIds) {
            jdbc.update("DELETE FROM studio_view_item WHERE view_id=?", vid);
            jdbc.update("DELETE FROM studio_view_def WHERE id=?", vid);
        }
        List<String> uids = List.of(uidA, uidB);
        jdbc.update("DELETE FROM studio_study_time_log WHERE uid IN (?,?)", uidA, uidB);
        jdbc.update("DELETE FROM studio_practice_attempt WHERE uid IN (?,?)", uidA, uidB);
        jdbc.update("DELETE FROM studio_drill_state WHERE uid IN (?,?)", uidA, uidB);
        jdbc.update("DELETE FROM studio_wrong_pool_item WHERE uid IN (?,?)", uidA, uidB);
        jdbc.update("DELETE FROM studio_answer_record WHERE uid IN (?,?)", uidA, uidB);
        jdbc.update("DELETE FROM studio_question_user_meta WHERE uid IN (?,?)", uidA, uidB);
        for (Long qid : qIds) jdbc.update("DELETE FROM studio_question WHERE id=?", qid);
        jdbc.update("DELETE FROM studio_user_subject WHERE uid IN (?,?)", uidA, uidB);
        jdbc.update("DELETE FROM studio_audit_log WHERE uid IN (?,?)", uidA, uidB);
        SecurityContextHolder.clearContext();
    }

    @Test
    @SuppressWarnings("unchecked")
    void dashboardSeparatesPastPapersMocksAndGeneralViewsWithStrictInvariants() {
        jdbc.update("INSERT INTO studio_user_subject(uid, code, name, sort_order) VALUES (?,?,?,10), (?,?,?,20)",
                uidA, "408", "408 测试科目", uidA, customSub, "自定义统计课");
        jdbc.update("INSERT INTO studio_user_subject(uid, code, name, sort_order) VALUES (?,?,?,10)",
                uidB, "408", "408 测试科目");

        as(uidA);
        // 3 道 2013 真题（subject 408，section/book/chapter 可分组）
        long q1 = createQ("真题一", "408", "模块甲", "ds", "极限", "{\"exam\":{\"year\":2013,\"kind\":\"PAST\"},\"secret\":\"s\"}", 10);
        long q2 = createQ("真题二", "408", "模块甲", "ds", "极限", "{\"exam\":{\"year\":2013,\"kind\":\"PAST\"}}", 10);
        long q3 = createQ("真题三", "408", "模块乙", "ds", "导数", "{\"exam\":{\"year\":2013,\"kind\":\"PAST\"}}", 10);
        // 2 道预测题（2027，kind=PREDICT）
        long q4 = createQ("预测一", customSub, "预测板块", "预测资料", "预测章", "{\"exam\":{\"year\":2027,\"kind\":\"PREDICT\"}}", 50);
        long q5 = createQ("预测二", customSub, "预测板块", "预测资料", "预测章", "{\"exam\":{\"year\":2027,\"kind\":\"PREDICT\"}}", 50);
        // 普通练习卷题目：无 exam 扩展，但标题故意含 2027（旧逻辑会误抠成 2027 年份）
        long q6 = createQ("一般题", customSub, "练习板块", "内部讲义", "一般章", null, 275);

        // 档案投影（每题一行）
        answer(uidA, q1, 8, 10, 0, "计算错误导致结果偏差");
        answer(uidA, q2, 10, 10, 1, null);
        answer(uidA, q3, 0, 10, 0, "概念模糊不理解定义");
        answer(uidA, q6, (double) 119.5f, 275, 0, null);
        // B 在 A 的私有题上伪造一条时间记录（隔离性测试用例）
        jdbc.update("INSERT INTO studio_study_time_log(uid, question_id, seconds, source) VALUES(?,?,?, 'TEST')", uidB, q6, 9999);
        jdbc.update("INSERT INTO studio_study_time_log(uid, question_id, seconds, source) VALUES(?,?,?, 'TEST')", uidA, q6, 60);

        // 错题池与复现四态：Q1 在池且复现 OK；Q2 判对但仍在池；Q3 在池未复现
        poolItem(uidA, q1); drill(uidA, q1, "OK");
        poolItem(uidA, q2);
        poolItem(uidA, q3);

        // 按次作答历史流水（近 30 天）
        attempt(uidA, q1, "FIRST", "OK");
        attempt(uidA, q1, "DRILL", "WRONG");
        attempt(uidA, q1, "STUDY", "OK");

        long vPast = view(uidA, "2013 真题整卷", List.of(q1, q2, q3));
        long sPast = session(uidA, vPast, "2013 真题整卷 · 首刷", "FIRST", 18, 30, List.of(q1, q2, q3));
        long vMock = view(uidA, "2027 预测专练", List.of(q4, q5));
        long sMock = session(uidA, vMock, "2027 预测专练 · 首刷", "FIRST", 80, 100, List.of(q4, q5));
        long vGen = view(uidA, "2027 阶段测验（无年份标记）", List.of(q6));
        long sGen = session(uidA, vGen, "2027 阶段测验（无年份标记） · 首刷", "FIRST", 119.5, 275, List.of(q6));

        Map<String, Object> d408 = dashboardOf("408");
        Map<String, Object> kpi408 = (Map<String, Object>) d408.get("kpi");
        assertEquals(3L, num(kpi408.get("totalQ")));
        assertEquals(3L, num(kpi408.get("gradedQ")));
        assertEquals(60.0, ((Number) kpi408.get("gradedScoreRate")).doubleValue(), 0.01);
        assertEquals(100.0, ((Number) kpi408.get("completionRate")).doubleValue(), 0.01);

        // 漏斗严格嵌套子集：408 下 Q1(错,在池,OK) Q2(对,在池) Q3(错,在池,未复现)
        Map<String, Object> funnel = (Map<String, Object>) d408.get("funnel");
        List<Map<String, Object>> steps = (List<Map<String, Object>>) funnel.get("steps");
        assertEquals(List.of(2L, 2L, 1L, 1L), steps.stream().map(s -> num(s.get("value"))).toList());
        assertEquals(1L, num(funnel.get("inPoolAlsoOk")));
        assertEquals(3L, num(funnel.get("poolTotal")));

        // 模块得分率不再塌缩，okRate 与 scoreRate 分母一致基于已判题
        Map<String, Object> mr = (Map<String, Object>) d408.get("moduleRates");
        assertEquals(2, ((List<?>) mr.get("section")).size());
        List<Map<String, Object>> bookRows = (List<Map<String, Object>>) mr.get("book");
        assertEquals(1, bookRows.size());
        assertEquals("数据结构", bookRows.get(0).get("label"));

        // 题型固定四协议（含 multi），标签来自字典
        List<Map<String, Object>> types = (List<Map<String, Object>>) d408.get("typeRates");
        assertEquals(List.of("choice", "multi", "fill", "essay"), types.stream().map(t -> String.valueOf(t.get("key"))).toList());
        assertEquals("多选题", types.get(1).get("label"));

        // 失分归因互斥完备：2 条有讲评的未判对题，归入值之和 = 2
        List<Map<String, Object>> loss = (List<Map<String, Object>>) d408.get("lossReasons");
        assertEquals(2L, num(d408.get("lossSampleCount")));
        assertEquals(2, loss.stream().mapToInt(x -> ((Number) x.get("value")).intValue()).sum());

        // 近 30 天节奏来自按次作答流水（首刷1 + 研习1 + 复现2（drill 外键夹具另插 1 次）= 4）
        List<Map<String, Object>> rhythm = (List<Map<String, Object>>) d408.get("dailyRhythm");
        assertEquals(30, rhythm.size());
        long sumCount = rhythm.stream().mapToLong(r -> num(r.get("count"))).sum();
        assertEquals(4L, sumCount);
        assertEquals(1L, rhythm.stream().mapToLong(r -> num(r.get("first"))).sum());
        assertEquals(2L, rhythm.stream().mapToLong(r -> num(r.get("drill"))).sum());
        assertEquals(1L, rhythm.stream().mapToLong(r -> num(r.get("study"))).sum());

        // examStats：tracks 只含 PAST 年份（2013），不含 2027；paperYears 含真题整卷
        Map<String, Object> examStats = (Map<String, Object>) d408.get("examStats");
        List<Map<String, Object>> tracks = (List<Map<String, Object>>) examStats.get("tracks");
        Map<String, Object> t408 = tracks.stream().filter(t -> "408".equals(t.get("subjectCode"))).findFirst().orElseThrow();
        assertEquals(List.of(2013), ((List<Map<String, Object>>) t408.get("sourceYears")).stream().map(y -> ((Number) y.get("year")).intValue()).toList());
        assertEquals(1, ((List<?>) t408.get("paperYears")).size());
        assertEquals(60.0, ((Number) ((List<Map<String, Object>>) t408.get("paperYears")).get(0).get("scoreRate")).doubleValue(), 0.01);

        // 单科目范围下 tracks 与 mockPapers 严格只含本科目：2027 预测专练属于 customSub，不能出现在 408 真题专区
        assertTrue(tracks.stream().allMatch(t -> "408".equals(t.get("subjectCode"))), "408 筛选下 tracks 只能有 408");
        List<Map<String, Object>> mocks = (List<Map<String, Object>>) examStats.get("mockPapers");
        assertTrue(mocks.stream().allMatch(m -> "408".equals(m.get("subjectCode"))) && mocks.isEmpty(),
                "2027 预测专练属于自定义科目 customSub，408 筛选下不得混入其它科目预测卷");
        Map<String, Object> dCustom = dashboardOf(customSub);
        Map<String, Object> customExam = (Map<String, Object>) dCustom.get("examStats");
        List<Map<String, Object>> customMocks = (List<Map<String, Object>>) customExam.get("mockPapers");
        assertTrue(customMocks.stream().anyMatch(m -> "2027 预测专练".equals(m.get("title")) && num(m.get("examYear")) == 2027L
                        && "PREDICT".equals(m.get("examKind")) && customSub.equals(m.get("subjectCode"))),
                "选到自定义科目 customSub 时必须能看到本科目的预测卷");
        assertTrue(((List<Map<String, Object>>) customExam.get("tracks")).isEmpty(), "customSub 无真题轨道时 tracks 应为空且不混入 408");
        List<Map<String, Object>> customTimeTop = (List<Map<String, Object>>) dCustom.get("timeTop");
        assertTrue(customTimeTop.stream().allMatch(r -> customSub.equals(r.get("subjectCode"))), "停留时长排名必须只含所选科目");
        List<Map<String, Object>> customRecent = (List<Map<String, Object>>) dCustom.get("recentJudge");
        assertTrue(customRecent.stream().allMatch(r -> customSub.equals(r.get("subjectCode"))), "最近判卷动态必须只含所选科目");

        // 全科目通用视图得分率：软件项目管理类无年份标记卷（满分 275）进 viewScores，且满分 275、得分率 43.5%；不含 V1/V2
        // 回归保护：插入一个更晚但只判了 1/10 题的局部研习会话（4/275），不得覆盖完整首刷 43.5% 或被除以整卷满分算成 1.5%
        long partialSid = session(uidA, vGen, "软件项目管理局部研习", "STUDY", 2, 275, List.of());
        jdbc.update("UPDATE studio_study_session SET item_count=10, graded_count=1 WHERE id=?", partialSid);
        Map<String, Object> dAll = dashboardOf("all");
        List<Map<String, Object>> vs = (List<Map<String, Object>>) dAll.get("viewScores");
        assertTrue(vs.stream().noneMatch(v -> num(v.get("viewId")) == vPast || num(v.get("viewId")) == vMock));
        assertTrue(((List<Map<String, Object>>) dCustom.get("viewScores")).stream().noneMatch(v -> num(v.get("viewId")) == vMock),
                "真题/预测专区排除集合不随 scope 缩小：customSub 下本科目预测卷也不得漏进一般练习视图");
        Map<String, Object> genRow = vs.stream().filter(v -> num(v.get("viewId")) == vGen).findFirst().orElseThrow();
        assertEquals(275.0, ((Number) genRow.get("fullScore")).doubleValue(), 0.001);
        assertEquals(43.5, ((Number) genRow.get("scoreRate")).doubleValue(), 0.01);
        assertEquals("SESSION", genRow.get("scoreSource"), "有覆盖率≥80%的完整会话时优先采用完整会话得分");
        assertFalse(dAll.containsKey("paperScores"), "旧 paperScores 混淆字段已移除");

        // archive 停留时长只统计本人：Q6 在 A 名下 60s，B 虽写 9999s 也不串入；B 不能读 A 的私有视图
        as(uidA);
        ApiResultWrapper wrap = new ApiResultWrapper(insightController.archive(null, vGen).data());
        List<Map<String, Object>> items = (List<Map<String, Object>>) wrap.body().get("items");
        assertEquals(60L, num(items.get(0).get("staySeconds")));

        as(uidB);
        assertThrows(BizException.class, () -> insightController.archive(null, vGen));
        Map<String, Object> bDash = insightController.statsDashboard("all").data();
        List<Map<String, Object>> bTracks = (List<Map<String, Object>>) ((Map<String, Object>) bDash.get("examStats")).get("tracks");
        assertTrue(bTracks.stream().noneMatch(t -> "408".equals(t.get("subjectCode")) && !((List<?>) t.get("sourceYears")).isEmpty()),
                "B 没有任何 2013 真题作答扩展题时不能继承 A 的真题统计");
    }

    @Test
    @SuppressWarnings("unchecked")
    void sourceYearsStayConsistentWithPaperFirstBrushAfterSealedBatchRegrade() {
        as(uidA);
        jdbc.update("INSERT INTO studio_user_subject(uid, code, name, sort_order) VALUES (?,?,?,10)",
                uidA, "408", "408 测试科目");

        // 3 道 2009 真题：首刷整卷会话（已封存）每题 2/2，合计 6/6 = 100%
        long q1 = createQ("2009 真题一", "408", "模块甲", "ds", "极限", "{\"exam\":{\"year\":2009,\"kind\":\"PAST\"}}", 2);
        long q2 = createQ("2009 真题二", "408", "模块甲", "ds", "极限", "{\"exam\":{\"year\":2009,\"kind\":\"PAST\"}}", 2);
        long q3 = createQ("2009 真题三", "408", "模块乙", "ds", "导数", "{\"exam\":{\"year\":2009,\"kind\":\"PAST\"}}", 2);
        answer(uidA, q1, 2, 2, 1, null);
        answer(uidA, q2, 2, 2, 1, null);
        answer(uidA, q3, 2, 2, 1, null);
        long vPaper = view(uidA, "2009 年 408 试卷", List.of(q1, q2, q3));
        session(uidA, vPaper, "2009 年 408 试卷 · 首刷", "FIRST", 6, 6, List.of(q1, q2, q3));

        // 封存后在无视图的局部小会话/错题复现里把 q2、q3 重判为 0：只覆盖全局 answer_record 投影，
        // 封存整卷快照不变（生产 2009 年 81% vs 85% 分叉的复现）。
        answer(uidA, q2, 0, 2, 0, "局部重判错误");
        answer(uidA, q3, 0, 2, 0, "局部重判错误");

        // 另一道 2010 来源题：没有任何整卷首刷会话，只有作答投影，应回退当前判分（1/2 = 50%）
        long q4 = createQ("2010 来源题", "408", "模块甲", "ds", "极限", "{\"exam\":{\"year\":2010,\"kind\":\"PAST\"}}", 2);
        answer(uidA, q4, 1, 2, 0, null);

        Map<String, Object> d = dashboardOf("408");
        Map<String, Object> examStats = (Map<String, Object>) d.get("examStats");
        List<Map<String, Object>> tracks = (List<Map<String, Object>>) examStats.get("tracks");
        Map<String, Object> t408 = tracks.stream().filter(t -> "408".equals(t.get("subjectCode"))).findFirst().orElseThrow();

        Map<Integer, Map<String, Object>> byYear = new LinkedHashMap<>();
        for (Map<String, Object> y : (List<Map<String, Object>>) t408.get("sourceYears")) {
            byYear.put(((Number) y.get("year")).intValue(), y);
        }

        Map<String, Object> y2009 = byYear.get(2009);
        assertNotNull(y2009, "2009 来源年份必须存在");
        assertEquals(100.0, ((Number) y2009.get("scoreRate")).doubleValue(), 0.01,
                "封存后局部重判不得把来源年份掌握度从首刷 100% 拉低");
        assertEquals(6.0, ((Number) y2009.get("got")).doubleValue(), 0.01);
        assertEquals(6.0, ((Number) y2009.get("full")).doubleValue(), 0.01);
        assertEquals(3L, num(y2009.get("snapshotCount")), "2009 三题全部走首刷封存快照");
        assertEquals(0L, num(y2009.get("projectionCount")));

        Map<String, Object> y2010 = byYear.get(2010);
        assertNotNull(y2010, "无整卷会话的零散来源题仍需保留");
        assertEquals(50.0, ((Number) y2010.get("scoreRate")).doubleValue(), 0.01, "无快照时回退当前判分投影");
        assertEquals(0L, num(y2010.get("snapshotCount")));
        assertEquals(1L, num(y2010.get("projectionCount")));

        List<Map<String, Object>> paperYears = (List<Map<String, Object>>) t408.get("paperYears");
        assertEquals(1, paperYears.size());
        assertEquals(100.0, ((Number) paperYears.get(0).get("scoreRate")).doubleValue(), 0.01,
                "来源年份图与整卷首刷图在整卷年份上必须一致");
    }

    private record ApiResultWrapper(Map<String, Object> body) {}

    private Map<String, Object> dashboardOf(String scope) {
        as(uidA);
        return insightController.statsDashboard(scope).data();
    }

    private long createQ(String stem, String subject, String section, String book, String chapter, String metaJson, double maxScore) {
        Question q = new Question();
        q.setQType("choice");
        q.setOpts(List.of("A. 甲", "B. 乙"));
        q.setAnswerMd("A");
        q.setStemMd(stem + suffix);
        q.setMaxScore(BigDecimal.valueOf(maxScore));
        q.setSubjectCode(subject);
        q.setSubjectCodeProvided(true);
        q.setSection(section);
        q.setBookName(book);
        q.setChapterName(chapter);
        if (metaJson != null) {
            try { q.setMeta(new com.fasterxml.jackson.databind.ObjectMapper().readValue(metaJson, Map.class)); }
            catch (Exception e) { throw new IllegalStateException(e); }
        }
        long id = questionService.saveQuestion(q, null, null).getId();
        qIds.add(id);
        return id;
    }

    private void answer(String uid, long qid, double got, double max, int ok, String note) {
        jdbc.update("INSERT INTO studio_answer_record(uid, question_id, got_score, max_score, is_ok, note_md, judged_at) VALUES(?,?,?,?,?,?,NOW(3)) " +
                        "ON DUPLICATE KEY UPDATE got_score=VALUES(got_score), is_ok=VALUES(is_ok), note_md=VALUES(note_md)",
                uid, qid, got, max, ok, note);
    }

    private void poolItem(String uid, long qid) {
        jdbc.update("INSERT INTO studio_wrong_pool_item(uid, question_id, status, source) VALUES(?,?,'IN','MANUAL') ON DUPLICATE KEY UPDATE status='IN'", uid, qid);
    }

    private void drill(String uid, long qid, String state) {
        jdbc.update("INSERT INTO studio_practice_attempt(uid, question_id, scene, verdict, score, created_at) VALUES(?,?,'DRILL',?,5,NOW(3))", uid, qid, state);
        Long attemptId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("INSERT INTO studio_drill_state(uid, question_id, state, last_attempt_id, record_count) VALUES(?,?,?,?,1) " +
                "ON DUPLICATE KEY UPDATE state=VALUES(state), last_attempt_id=VALUES(last_attempt_id)", uid, qid, state, attemptId);
    }

    private void attempt(String uid, long qid, String scene, String verdict) {
        jdbc.update("INSERT INTO studio_practice_attempt(uid, question_id, scene, verdict, score, created_at) VALUES(?,?,?,?,5,NOW(3))", uid, qid, scene, verdict);
    }

    private long view(String uid, String name, List<Long> qids) {
        jdbc.update("INSERT INTO studio_view_def(view_key, name, scope_type, uid, created_by) VALUES(?,?, 'USER', ?, ?)",
                "v" + suffix + "_" + (viewIds.size() + 1), name, uid, uid);
        Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        viewIds.add(vid);
        int i = 1;
        for (Long qid : qids) jdbc.update("INSERT INTO studio_view_item(view_id, question_id, sort_order) VALUES(?,?,?)", vid, qid, i++);
        return vid;
    }

    private long session(String uid, long viewId, String title, String kind, double earned, double max, List<Long> qids) {
        jdbc.update("INSERT INTO studio_study_session(uid, view_id, title, kind, status, sealed, total_score, max_score, item_count, graded_count) " +
                "VALUES(?,?,?,?,'GRADED',1,?,?,?,?)", uid, viewId, title, kind, earned, max, qids.size(), qids.size());
        Long sid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        sessionIds.add(sid);
        int i = 1;
        int n = qids.size();
        for (Long qid : qids) {
            double g = i == n ? earned - earned / n * (n - 1) : earned / n;
            double m = i == n ? max - max / n * (n - 1) : max / n;
            jdbc.update("INSERT INTO studio_study_session_item(session_id, question_id, seq_no, is_ok, got_score, max_score) VALUES(?,?,?,1,?,?)", sid, qid, i, g, m);
            i++;
        }
        return sid;
    }

    private void as(String uid) {
        List<String> auths = List.of("study:self", "library:own", "content:read");
        StudioPrincipal p = new StudioPrincipal(uid, "test-" + uid, uid, "", true, auths);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private static long num(Object o) {
        if (o instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(o)); } catch (Exception e) { return 0; }
    }
}
