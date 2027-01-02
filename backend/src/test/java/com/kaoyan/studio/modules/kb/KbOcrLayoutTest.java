package com.kaoyan.studio.modules.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 切片 21：OCR 行坐标版面重建（段落 / 表格 / 公式块）单测。 */
class KbOcrLayoutTest {

    private JsonNode lines(String json) throws Exception {
        return new ObjectMapper().readTree("{\"lines\":" + json + "}").path("lines");
    }

    private String box(double x, double y, double w, double h) {
        return "[[%s,%s],[%s,%s],[%s,%s],[%s,%s]]".formatted(x, y, x + w, y, x + w, y + h, x, y + h);
    }

    @Test
    void rowsWithLargeColumnGapsBecomeMarkdownTable() throws Exception {
        String json = "["
                + "{\"text\":\"算法\",\"score\":0.9,\"box\":" + box(20, 20, 40, 18) + "},"
                + "{\"text\":\"时间复杂度\",\"score\":0.9,\"box\":" + box(220, 20, 90, 18) + "},"
                + "{\"text\":\"冒泡排序\",\"score\":0.9,\"box\":" + box(20, 60, 80, 18) + "},"
                + "{\"text\":\"O(n^2)\",\"score\":0.9,\"box\":" + box(220, 60, 70, 18) + "},"
                + "{\"text\":\"快速排序\",\"score\":0.9,\"box\":" + box(20, 100, 80, 18) + "},"
                + "{\"text\":\"O(n log n)\",\"score\":0.9,\"box\":" + box(220, 100, 90, 18) + "}"
                + "]";
        String md = KbOcrService.formatOcrLayout(lines(json), "fallback");
        assertTrue(md.contains("| 算法 | 时间复杂度 |"), md);
        assertTrue(md.contains("| --- | --- |"), md);
        assertTrue(md.contains("| 冒泡排序 | O(n^2) |"), md);
        assertTrue(md.contains("| 快速排序 | O(n log n) |"), md);
    }

    @Test
    void standaloneFormulaIsWrappedAndParagraphsMergeByLineGap() throws Exception {
        String json = "["
                + "{\"text\":\"设函数 f(x) 在区间上连续，\",\"score\":0.9,\"box\":" + box(20, 20, 220, 18) + "},"
                + "{\"text\":\"且满足如下等式：\",\"score\":0.9,\"box\":" + box(20, 40, 120, 18) + "},"
                + "{\"text\":\"lim_{x→0} sin(x)/x = 1\",\"score\":0.9,\"box\":" + box(90, 80, 180, 20) + "},"
                + "{\"text\":\"因此该极限成立。\",\"score\":0.9,\"box\":" + box(20, 130, 150, 18) + "}"
                + "]";
        String md = KbOcrService.formatOcrLayout(lines(json), "fallback");
        assertTrue(md.contains("设函数 f(x) 在区间上连续，且满足如下等式："), md);
        assertTrue(md.contains("$$\nlim_{x→0} sin(x)/x = 1\n$$"), md);
        assertTrue(md.indexOf("$$") < md.indexOf("因此该极限成立"), "公式块与后续段落顺序应保持：" + md);
    }

    @Test
    void missingBoxesFallBackToPlainText() throws Exception {
        String json = "[{\"text\":\"第一行\",\"score\":0.9},{\"text\":\"第二行\",\"score\":0.8}]";
        assertEquals("第一行\n第二行", KbOcrService.formatOcrLayout(lines(json), "fallback"));
        assertEquals("纯文本回退", KbOcrService.formatOcrLayout(null, "纯文本回退"));
    }
}
