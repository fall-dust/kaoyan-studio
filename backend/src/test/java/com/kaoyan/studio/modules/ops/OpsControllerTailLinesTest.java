package com.kaoyan.studio.modules.ops;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖运行日志「读文件尾部 N 行」的边界：空文件、末尾无换行、跨 64KB 块的大文件、
 * UTF-8 中文、超过单块大小的超长单行、limit 大于总行数。
 * 这些行为是日志面板“最近 N 行”的直接依据，改动读取逻辑时必须保持。
 */
class OpsControllerTailLinesTest {

    @TempDir
    Path dir;

    private Path write(String name, String content) throws Exception {
        Path p = dir.resolve(name);
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    @Test
    void emptyFileReturnsEmptyList() throws Exception {
        Path p = write("empty.log", "");
        assertTrue(OpsController.tailLines(p, 300).isEmpty());
    }

    @Test
    void returnsLastNLines() throws Exception {
        Path p = write("a.log", "1\n2\n3\n4\n5\n");
        assertEquals(List.of("4", "5"), OpsController.tailLines(p, 2));
    }

    @Test
    void trailingLineWithoutNewlineIsKept() throws Exception {
        Path p = write("b.log", "a\nb\nc");
        assertEquals(List.of("b", "c"), OpsController.tailLines(p, 2));
    }

    @Test
    void keepsUtf8ChineseIntact() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) sb.append("第").append(i).append("行：中文日志内容\n");
        Path p = write("c.log", sb.toString());
        List<String> r = OpsController.tailLines(p, 3);
        assertEquals(3, r.size());
        assertEquals("第7行：中文日志内容", r.get(0));
        assertEquals("第9行：中文日志内容", r.get(2));
    }

    @Test
    void handlesLargeFileSpanningManyChunks() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20000; i++) {
            sb.append("line-").append(i).append("-0123456789012345678901234567890123456789\n");
        }
        Path p = write("d.log", sb.toString());
        List<String> r = OpsController.tailLines(p, 300);
        assertEquals(300, r.size());
        assertEquals("line-19700-0123456789012345678901234567890123456789", r.get(0));
        assertEquals("line-19999-0123456789012345678901234567890123456789", r.get(299));
    }

    @Test
    void singleVeryLongLineLargerThanChunk() throws Exception {
        String longLine = "x".repeat(200_000);
        Path p = write("e.log", longLine + "\n");
        List<String> r = OpsController.tailLines(p, 1);
        assertEquals(1, r.size());
        assertEquals(200_000, r.get(0).length());
    }

    @Test
    void limitGreaterThanTotalReturnsAll() throws Exception {
        Path p = write("f.log", "x\ny\nz\n");
        assertEquals(List.of("x", "y", "z"), OpsController.tailLines(p, 100));
    }
}
