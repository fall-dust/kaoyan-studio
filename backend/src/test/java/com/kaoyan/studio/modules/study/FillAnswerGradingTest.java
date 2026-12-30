package com.kaoyan.studio.modules.study;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * 填空程序判分契约（rules §1.6：对=满分/错=0，多空按比例）：
 * 数学等价写法与常见 LaTeX 排版写法必须判对，不同值/开闭区间不同绝不能误判等价。
 */
class FillAnswerGradingTest {

    private StudyService newService() {
        return new StudyService(null, null, null, null, null, mock(PlatformTransactionManager.class),
                "", "", null, null, null);
    }

    /** 42 组库内真实假阴性样例（2026-12-30 从 studio_study_session_item 抽取）+ 已核正的 2011-填空13。 */
    static Stream<Arguments> equivalentPairs() {
        return Stream.of(
                Arguments.of("y=x−1", "$y=x-1$"),
                Arguments.of("2−π/2−ln2", "$-\\ln 2+2-\\frac{\\pi}{2}$"),
                Arguments.of("$C_1\\cos x+C_2\\sin x+C_3e^{2x}$", "$y=C_1e^{2x}+C_2\\cos x+C_3\\sin x$"),
                Arguments.of("$\\sqrt{2}(e^{\\pi}-1)$", "$\\sqrt2\\,(e^\\pi-1)$"),
                Arguments.of("$3$", "$3\\,\\mathrm{cm/s}$"),
                Arguments.of("$e^{\\frac{\\ln 2}{2}}$", "$\\sqrt2$"),
                Arguments.of("$\\ln(\\sqrt2+1)$", "$\\ln(1+\\sqrt2)$"),
                Arguments.of("$\\dfrac{7}{12}$", "$\\dfrac7{12}$"),
                Arguments.of("$\\frac{3\\pi}{8}$", "$\\dfrac{3\\pi}{8}$"),
                Arguments.of("$-\\frac12dx-\\frac12dy$", "$-\\dfrac12(dx+dy)$"),
                Arguments.of("$y=\\frac\\pi2-\\frac2\\pi x$", "$y=-\\dfrac{2}{\\pi}x+\\dfrac{\\pi}{2}$"),
                Arguments.of("$\\frac{11}{20}$", "$\\dfrac{11}{20}$"),
                Arguments.of("$-2\\le a\\le2$", "$[-2,2]$"),
                Arguments.of("$\\frac{n!(\\ln 2)^{n-2}}{(n-2)!}$", "$n(n-1)(\\ln2)^{n-2}$"),
                Arguments.of("2", "$2$"),
                Arguments.of("$2e^x+e^{-2x}$", "$e^{-2x}+2e^x$"),
                Arguments.of("$-\\frac13dx-\\frac23dy$", "$-\\dfrac13dx-\\dfrac23dy$"),
                Arguments.of("$y=x+\\tfrac\\pi2$", "$y=x+\\dfrac\\pi2$"),
                Arguments.of("$-\\tfrac18$", "$-\\dfrac18$"),
                Arguments.of("$-\\ln\\cos1$", "$-\\ln(\\cos1)$"),
                Arguments.of("$\\tfrac12\\ln2$", "$\\dfrac{\\ln2}{2}$"),
                Arguments.of("$\\tfrac23$", "$\\dfrac23$"),
                Arguments.of("$\\tfrac14$", "$\\dfrac14$"),
                Arguments.of("4e$^2$ $", "$4e^2$"),
                Arguments.of("$y\\,f(y^2/x)$ $", "$yf\\left(\\dfrac{y^2}{x}\\right)$"),
                Arguments.of("$\\ln\\sqrt3$ $", "$\\dfrac12\\ln3$"),
                Arguments.of("$\\tfrac14(\\cos 1-1)$ $", "$\\dfrac14(\\cos1-1)$"),
                Arguments.of("$-4$ $", "$-4$"),
                Arguments.of("$-\\sqrt2$ $", "$-\\sqrt2$"),
                Arguments.of("$\\tfrac29(2\\sqrt2-1)$ $", "$\\dfrac{4\\sqrt2}9-\\dfrac29$"),
                Arguments.of("$(\\pi-1)dx-dy$ $", "$(\\pi-1)dx-dy$"),
                Arguments.of("$1$ $", "$1$"),
                Arguments.of("$\\sqrt{e}$", "$e^{\\frac12}$"),
                Arguments.of("$\\pi/12$", "$\\frac{\\pi}{12}$"),
                Arguments.of("$-\\frac{11}{9}$", "$-\\dfrac{11}{9}$"),
                Arguments.of("0<p<2", "$(0,2)$"),
                Arguments.of("1/2", "$\\dfrac12$"),
                Arguments.of("−2π", "$-2\\pi$"),
                Arguments.of("3ln2−1", "$3\\ln2-1$"),
                Arguments.of("$e^{\\frac12}$", "$\\sqrt e$"),
                Arguments.of("$x+y=\\dfrac{\\ln 2}{2}+\\dfrac{\\pi}{4}$", "$x+y=\\dfrac{\\pi}{4}+\\dfrac12\\ln2$"),
                Arguments.of("7/12", "$\\dfrac7{12}$")
            );
    }

    @ParameterizedTest(name = "等价判对 [{index}] UA={0} SA={1}")
    @MethodSource("equivalentPairs")
    void equivalentAnswersShouldBeFullMarks(String ua, String sa) {
        assertEquals(1.0, newService().gradeFill(null, ua, sa), 1e-9, () -> "等价答案被判错: UA=" + ua + " SA=" + sa);
    }

    @ParameterizedTest(name = "不等/不可误判 [{index}] UA={0} SA={1}")
    @CsvSource(delimiter = '|', value = {
        "\\frac{1}{23} | \\frac{12}{3}",
        "1/12 | $\\dfrac{7}{12}$",
        "$\\dfrac{1}{12}$ | $\\dfrac7{12}$",
        "2 | 2.1",
        "1 | 2",
        "| $1$",
        "   | $3$",
        "-2\\le a\\le 2 | (-2,2)",
        "0<p<2 | $[0,2]$",
        "(0,2) | (2,0)",
        "x | 2x",
        "\\sin x | \\cos x",
        "y=x+1 | y=x+2",
        "\\frac12 | \\frac13"
    })
    void nonEquivalentAnswersMustNotBeFalsePositives(String ua, String sa) {
        assertEquals(0.0, newService().gradeFill(null, ua, sa), 1e-9, () -> "不等答案被误判等价: UA=" + ua + " SA=" + sa);
    }

    @Test
    void multiBlankRatioAndBlanksListContractPreserved() {
        StudyService s = newService();
        assertEquals(0.5, s.gradeFill(null, "1; 3", "1; 2"), 1e-9);
        assertEquals(1.0, s.gradeFill(List.of("1", "2"), null, "1; 2"), 1e-9);
        assertEquals(0.0, s.gradeFill(null, null, "1"), 1e-9);
        assertEquals(0.0, s.gradeFill(List.of(""), null, "1"), 1e-9);
    }
}
