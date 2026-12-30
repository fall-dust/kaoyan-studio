package com.kaoyan.studio.modules.study;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiService;
import com.kaoyan.studio.modules.bank.PoolService;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.security.OwnershipGuard;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 客观题判卷流程与手动分保护契约（研习卷与复现端同口径）：
 * - 图片 URL 绝不参与选项字母提取；纯图片客观题 AI 只识别、程序判分；
 * - 图片填空按 blanks/recognizedAnswer 走 gradeFill 判等，不信模型 score；识别不出则报错不记分；
 * - 有图有文字优先按剥离图片后的文字判；手动核定分数默认不被自动判分覆盖，显式 overwriteManual=true 才覆盖。
 */
class ObjectiveGradingFlowTest {

    private static final long SID = 9001L;
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final QuestionMapper questionMapper = mock(QuestionMapper.class);
    private final AiService aiService = mock(AiService.class);
    private final OwnershipGuard guard = mock(OwnershipGuard.class);
    private final PoolService poolService = mock(PoolService.class);
    private final PlatformTransactionManager ptm = mock(PlatformTransactionManager.class);
    private final SubjectDictService subjectDictService = mock(SubjectDictService.class);

    private final List<Object[]> itemScoreUpdates = new ArrayList<>();
    private PreparedStatement lastAttemptPs;

    private StudyService studyService;
    private StudySessionService sessionService;
    private DrillRoundService drillService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        StudioPrincipal principal = new StudioPrincipal("u_flow_test", "flowtest", "测试", "pw", true, List.of("study:self"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));

        studyService = new StudyService(jdbc, questionMapper, aiService, null, new ObjectMapper(), ptm,
                "", "", guard, null, subjectDictService);
        sessionService = new StudySessionService(jdbc, questionMapper, aiService, null, guard, new ObjectMapper(),
                ptm, studyService, "", poolService);
        drillService = new DrillRoundService(jdbc, questionMapper, aiService, studyService, null, null,
                guard, poolService, null, new ObjectMapper(), ptm, subjectDictService);

        itemScoreUpdates.clear();
        doAnswer(inv -> {
            Object[] all = inv.getArguments();
            String sql = all.length > 0 ? String.valueOf(all[0]) : "";
            if (sql.startsWith("UPDATE studio_study_session_item SET user_answer=")) {
                itemScoreUpdates.add(Arrays.copyOfRange(all, 1, all.length));
            }
            return 1;
        }).when(jdbc).update(anyString(), any(Object[].class));

        when(poolService.onJudged(anyString(), anyLong(), anyBoolean(), anyString(), any())).thenReturn(new HashMap<>());
        when(jdbc.update(any(PreparedStatementCreator.class), any(KeyHolder.class))).thenAnswer(inv -> {
            PreparedStatementCreator creator = inv.getArgument(0);
            Connection conn = mock(Connection.class);
            PreparedStatement ps = mock(PreparedStatement.class);
            try {
                when(conn.prepareStatement(anyString(), anyInt())).thenReturn(ps);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            lastAttemptPs = ps;
            ((GeneratedKeyHolder) inv.getArgument(1)).getKeyList().add(Map.of("id", 1L));
            try {
                creator.createPreparedStatement(conn);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return 1;
        });
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private Question q(String qType, String answerMd) {
        Question x = question(990L, qType, answerMd, 4.0);
        x.setAnalysisMd("");
        return x;
    }

    private Question question(long id, String qType, String answerMd, double max) {
        Question q = new Question();
        q.setId(id);
        q.setQType(qType);
        q.setAnswerMd(answerMd);
        q.setMaxScore(BigDecimal.valueOf(max));
        q.setStemMd("测试题干");
        q.setSubjectCode("MATH");
        return q;
    }

    private Map<String, Object> sessionItem(long qid, String qType, String ua, String answerMd, double max) {
        Map<String, Object> it = new LinkedHashMap<>();
        it.put("question_id", qid);
        it.put("seq_no", 1);
        it.put("q_type", qType);
        it.put("user_answer", ua);
        it.put("answer_md", answerMd);
        it.put("max_score", BigDecimal.valueOf(max));
        it.put("note_md", null);
        it.put("review_json", null);
        return it;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> runSessionGrade(List<Map<String, Object>> items, Map<String, Object> body) {
        Map<String, Object> sRow = new HashMap<>();
        sRow.put("id", SID);
        sRow.put("sealed", 0);
        sRow.put("kind", "STUDY");
        when(jdbc.queryForList(contains("FROM studio_study_session WHERE id=?"), any(Object[].class)))
                .thenReturn(List.of(sRow));
        when(jdbc.queryForList(contains("FROM studio_study_session_item WHERE session_id=?"), any(Object[].class)))
                .thenAnswer(inv -> items);
        itemScoreUpdates.clear();
        return sessionService.grade(SID, body);
    }

    private BigDecimal updatedScoreFor(long qid) {
        for (Object[] args : itemScoreUpdates) {
            // 末尾两个参数为 sessionId, questionId
            if (args.length >= 2 && ((Number) args[args.length - 1]).longValue() == qid) {
                return new BigDecimal(String.valueOf(args[1]));
            }
        }
        return null;
    }

    @Test
    void userLettersNeverExtractLettersFromImageUrl() {
        assertEquals("", ChoiceAnswer.userLetters("![答案](/uploads/2026/12/550e8400-e29b-41d4-a716.jpg)"));
        assertEquals("", ChoiceAnswer.userLetters("![](https://cdn.example.com/a8f2-b3c4.jpg)"));
        assertEquals("", ChoiceAnswer.userLetters("/uploads/uuid-e29b-a7.jpg"));
        assertEquals("AC", ChoiceAnswer.userLetters("AC"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionPureImageFillUsesAiRecognizedBlanksAndProgramGrades() {
        long qid = 501L;
        when(questionMapper.selectById(qid)).thenReturn(question(qid, "fill", "$\\dfrac{7}{12}$", 4));
        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("score", 0.0); // 模型给 0 分甚至 WRONG 也不能左右程序按空判分
        ai.put("maxScore", 4.0);
        ai.put("verdict", "WRONG");
        ai.put("recognizedAnswer", "\\frac{7}{12}");
        ai.put("blanks", List.of("\\frac{7}{12}"));
        when(aiService.gradeDrillImages(any(Question.class), anyList(), anyString())).thenReturn(ai);

        Map<String, Object> d = runSessionGrade(
                List.of(sessionItem(qid, "fill", "![作答](/uploads/2026/12/6ae-e29b-a7.jpg)", "$\\dfrac{7}{12}$", 4)),
                Map.of("questionIds", List.of(qid), "useAi", false));

        assertEquals(List.of(), d.get("errors"));
        assertEquals(0, updatedScoreFor(qid).compareTo(new BigDecimal("4.00")), "图片填空 7/12 应判满分而非 0 分或信 AI score");
        verify(aiService, times(1)).gradeDrillImages(any(Question.class), eq(List.of("/uploads/2026/12/6ae-e29b-a7.jpg")), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionPureImageFillUnreadableGoesToErrorsAndNeverScores() {
        long qid = 502L;
        when(questionMapper.selectById(qid)).thenReturn(question(qid, "fill", "$1$", 4));
        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("score", 4.0);
        ai.put("maxScore", 4.0);
        ai.put("verdict", "OK");
        ai.put("recognizedAnswer", "");
        ai.put("blanks", List.of()); // 整题看不清
        when(aiService.gradeDrillImages(any(Question.class), anyList(), anyString())).thenReturn(ai);

        Map<String, Object> d = runSessionGrade(
                List.of(sessionItem(qid, "fill", "![](/uploads/blur-a1b2.jpg)", "$1$", 4)),
                Map.of("questionIds", List.of(qid), "useAi", false));

        assertEquals(1, ((List<?>) d.get("errors")).size(), "识别不出填空必须进 errors");
        assertNull(updatedScoreFor(qid), "识别不出填空不得写 0 分或其它分数");
        verify(poolService, never()).onJudged(anyString(), eq(qid), anyBoolean(), anyString(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionPureImageChoiceJudgesByRecognizedLettersOnly() {
        long qid = 503L;
        when(questionMapper.selectById(qid)).thenReturn(question(qid, "choice", "B", 4));
        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("score", 0.0); // AI score=0 不影响字母 B 判对
        ai.put("verdict", "WRONG");
        ai.put("recognizedAnswer", "B");
        when(aiService.gradeDrillImages(any(Question.class), anyList(), anyString())).thenReturn(ai);

        Map<String, Object> d = runSessionGrade(
                List.of(sessionItem(qid, "choice", "![](/uploads/550e8400-e29b-41d4.jpg)", "B", 4)),
                Map.of("questionIds", List.of(qid), "useAi", false));

        assertEquals(List.of(), d.get("errors"));
        assertEquals(0, updatedScoreFor(qid).compareTo(new BigDecimal("4.00")));
        verify(aiService, times(1)).gradeDrillImages(any(Question.class), anyList(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionObjectiveWithBothTextAndImagePrefersTextWithoutAi() {
        long qid = 504L;
        when(questionMapper.selectById(qid)).thenReturn(question(qid, "fill", "7/12", 4));
        Map<String, Object> d = runSessionGrade(
                List.of(sessionItem(qid, "fill", "7/12 ![草稿](/uploads/filename-b2.jpg)", "7/12", 4)),
                Map.of("questionIds", List.of(qid), "useAi", false));
        assertEquals(List.of(), d.get("errors"));
        assertEquals(0, updatedScoreFor(qid).compareTo(new BigDecimal("4.00")), "剥离图片后文字为 7/12 应判对，不能混入 URL");
        verify(aiService, never()).gradeDrillImages(any(), anyList(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void drillPureImageFillUsesBlanksProgramScoreInsteadOfAiScore() throws Exception {
        long qid = 601L;
        when(questionMapper.selectById(qid)).thenReturn(question(qid, "fill", "$\\dfrac{7}{12}$", 4));
        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("score", 2.0); // AI 乱给过程分 2 分
        ai.put("maxScore", 4.0);
        ai.put("verdict", "WRONG");
        ai.put("recognizedAnswer", "\\dfrac{7}{12}");
        ai.put("blanks", List.of("\\dfrac{7}{12}"));
        when(aiService.gradeDrillImages(any(Question.class), anyList(), anyString())).thenReturn(ai);

        Map<String, Object> body = new HashMap<>();
        body.put("questionId", qid);
        body.put("userAnswer", "![](/uploads/drill-e29b-12.jpg)");
        drillService.submitLegacy(body, false);

        org.mockito.ArgumentCaptor<BigDecimal> cap = org.mockito.ArgumentCaptor.forClass(BigDecimal.class);
        verify(lastAttemptPs).setBigDecimal(eq(7), cap.capture());
        assertEquals(0, cap.getValue().compareTo(new BigDecimal("4.00")), "复现纯图片填空也须程序判满分，不信 AI 给的 2 分");

        // 识别为空：抛 BizException 且在写 attempt 前中止
        reset(jdbc);
        doAnswer(inv -> { Object[] a = inv.getArguments(); itemScoreUpdates.add(Arrays.copyOfRange(a, 1, a.length)); return 1; }).when(jdbc).update(anyString(), any(Object[].class));
        Map<String, Object> badAi = new LinkedHashMap<>(ai);
        badAi.put("blanks", List.of());
        badAi.put("recognizedAnswer", "");
        when(aiService.gradeDrillImages(any(Question.class), anyList(), anyString())).thenReturn(badAi);
        assertThrows(BizException.class, () -> drillService.submitLegacy(body, false));
        verify(jdbc, never()).update(any(PreparedStatementCreator.class), any(KeyHolder.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionManualScoreIsSkippedByDefaultAndKeptIntact() {
        long qid1 = 701L, qid2 = 702L, qid3 = 703L;
        Map<String, Object> legacyManual = sessionItem(qid1, "fill", "3", "3", 4);
        legacyManual.put("note_md", "手动核定：本轮得分 4.0/4.0");
        legacyManual.put("got_score", BigDecimal.valueOf(4));
        Map<String, Object> customNoteManual = sessionItem(qid2, "fill", "x", "x", 4);
        customNoteManual.put("note_md", "本人复核后给分，勿动");
        customNoteManual.put("review_json", "{\"manual\":true}");
        customNoteManual.put("got_score", BigDecimal.valueOf(4));
        Map<String, Object> normal = sessionItem(qid3, "fill", "7/12", "7/12", 4);

        Map<String, Object> d = runSessionGrade(List.of(legacyManual, customNoteManual, normal),
                Map.of("questionIds", List.of(qid1, qid2, qid3), "useAi", false));

        assertNull(updatedScoreFor(qid1), "历史「手动核定」前缀条目不得被普通判分覆盖");
        assertNull(updatedScoreFor(qid2), "带 review_json.manual=true 标记条目即使自定义备注也不得被覆盖");
        assertEquals(0, updatedScoreFor(qid3).compareTo(new BigDecimal("4.00")), "同批未手动核定题照常判分");
        List<?> skipped = (List<?>) d.get("skippedManual");
        assertNotNull(skipped, "返回体须带 skippedManual 列表供前端提示");
        assertEquals(2, skipped.size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionManualScoreCanBeOverwrittenOnlyWithExplicitFlagAndWritesManualMarker() {
        long qid = 704L;
        Map<String, Object> manual = sessionItem(qid, "fill", "7/12", "7/12", 4);
        manual.put("note_md", "手动核定得分：4/4");
        manual.put("got_score", BigDecimal.valueOf(4));
        Map<String, Object> d = runSessionGrade(List.of(manual),
                Map.of("questionIds", List.of(qid), "overwriteManual", true, "useAi", false));
        assertEquals(0, updatedScoreFor(qid).compareTo(new BigDecimal("4.00")));
        assertTrue(((List<?>) d.get("skippedManual")).isEmpty());

        // 手动核定本身写入 review_json.manual=true
        runSessionGrade(List.of(manual), Map.of("questionIds", List.of(qid), "score", new BigDecimal("2.5")));
        assertNotNull(updatedScoreFor(qid));
        boolean hasManualJson = false;
        for (Object[] args : itemScoreUpdates) {
            for (Object a : args) {
                if (a instanceof String s && s.contains("\"manual\":true")) hasManualJson = true;
            }
        }
        assertTrue(hasManualJson, "手动核定判分须写入 review_json.manual=true 结构化标记");
    }

    @Test
    void drillImageFillBlanksArrayKeepsBlankPositionsAndLatexSpacing() {
        // 多空 LaTeX 间距 \; 不被分号误切；第 2 空卷面空白为 ""，不得前移错位
        when(aiService.gradeDrillImages(any(Question.class), anyList(), anyString())).thenReturn(Map.of(
                "recognizedAnswer", "\\frac{1}{2}\\;x ; \\frac{1}{2}", "score", 10.0, "verdict", "OK",
                "blanks", List.of("\\frac{1}{2}\\;x", "")));
        double max = 4.0;
        Map<String, Object> r = studyService.gradeObjective(q("fill", "\\frac{x}{2}; 1/2"), "",
                null, List.of("/uploads/a.png"), "\\frac{x}{2}; 1/2", "", max);
        assertEquals(0, BigDecimal.valueOf(2.00).compareTo(BigDecimal.valueOf(((Number) r.get("got")).doubleValue())),
                "多空 blanks 第1空对第2空空，应按空给半分 2/4，got=" + r.get("got"));
        assertEquals(false, r.get("ok"));
        assertEquals("\\frac{1}{2}\\;x", ((List<?>) ((Map<?, ?>) r.get("review")).get("recognizedFill")).get(0));
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionImageOnlyChoiceUnreadableGoesToErrorsWithoutWritingScore() {
        long qid = 705L;
        Map<String, Object> it = sessionItem(qid, "choice", "![a](/uploads/2026/12/550e8400-e29b-41d4-a716.jpg)", "C", 5);
        when(questionMapper.selectById(qid)).thenReturn(q("choice", "C"));
        when(aiService.gradeDrillImages(any(Question.class), anyList(), anyString())).thenReturn(Map.of(
                "recognizedAnswer", "", "blanks", List.of(), "score", 5.0, "verdict", "OK"));
        Map<String, Object> d = runSessionGrade(List.of(it), Map.of("questionIds", List.of(qid)));
        assertEquals(1, ((List<?>) d.get("errors")).size(), "研习卷纯图识图失败须进 errors");
        assertNull(updatedScoreFor(qid), "识图失败绝不可按空串判 0 写库");
    }

    @Test
    @SuppressWarnings("unchecked")
    void overwriteManualWithFailingRecognitionPreservesExistingManualScore() {
        long qid = 706L;
        Map<String, Object> manual = sessionItem(qid, "choice", "![a](/uploads/2026/12/550e8400-e29b-41d4-a716.jpg)", "C", 4);
        manual.put("note_md", "手动核定：本轮得分 4.0/4.0");
        manual.put("got_score", BigDecimal.valueOf(4));
        when(questionMapper.selectById(qid)).thenReturn(q("choice", "C"));
        when(aiService.gradeDrillImages(any(Question.class), anyList(), anyString())).thenReturn(Map.of(
                "recognizedAnswer", "", "blanks", List.of(), "score", 0.0, "verdict", "WRONG"));
        Map<String, Object> d = runSessionGrade(List.of(manual),
                Map.of("questionIds", List.of(qid), "overwriteManual", true));
        assertEquals(1, ((List<?>) d.get("errors")).size());
        assertNull(updatedScoreFor(qid), "用户确认覆盖手动分后若新识别失败，须保留原手动分而不是覆盖成 0");
    }

    @Test
    void studyTextFillWithImageLinkStillProgramGradedWithoutAi() {
        long qid = 707L;
        String ua = "![草稿](/uploads/2026/12/550e8400-e29b-41d4-a716.jpg)\n$\\dfrac{7}{12}$";
        Map<String, Object> it = sessionItem(qid, "fill", ua, "\\frac{7}{12}", 4);
        when(questionMapper.selectById(qid)).thenReturn(q("fill", "\\frac{7}{12}"));
        Map<String, Object> d = runSessionGrade(List.of(it), Map.of("questionIds", List.of(qid)));
        assertEquals(0, updatedScoreFor(qid).compareTo(new BigDecimal("4.00")));
        assertTrue(((List<?>) d.get("errors")).isEmpty());
        verify(aiService, never()).gradeDrillImages(any(), anyList(), anyString());
    }

    @Test
    void choiceWithoutStandardLettersNeverScoresZeroSilently() {
        Question missingStd = q("choice", "");
        assertThrows(BizException.class,
                () -> studyService.gradeObjective(missingStd, "A", null, List.of(), "", "", 4.0));
        assertThrows(BizException.class,
                () -> studyService.gradeObjective(missingStd, "![](/uploads/a.png)", null, List.of("/uploads/a.png"), "", "", 4.0));
    }
}
