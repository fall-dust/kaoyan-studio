package com.kaoyan.studio.modules.ops;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /api/ops/logs 的同族文件枚举、按名选读、路径穿越拒绝与活动文件缺失回退。
 * 直接调用 controller 方法，不启动 Spring 容器、不触库，避免污染生产数据。
 */
@SuppressWarnings("unchecked")
class OpsControllerLogFilesTest {

    private static final String ACTIVE = "backend-9.log";
    private static final String ARCHIVE_NEW = "backend-9.log.2026-12-29.0.log";
    private static final String ARCHIVE_OLD = "backend-9.log.2026-12-28.0.log";

    private OpsController controller(Path dir) {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("logging.file.name", dir.resolve(ACTIVE).toAbsolutePath().toString());
        env.setProperty("server.port", "9");
        return new OpsController(null, null, null, env);
    }

    private void write(Path dir, String name, int lines, long modMillis) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= lines; i++) {
            sb.append("line ").append(i).append('\n');
        }
        Path p = dir.resolve(name);
        Files.writeString(p, sb.toString(), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(p, FileTime.fromMillis(modMillis));
    }

    private Map<String, Object> call(OpsController c, int lines, String file) throws Exception {
        return (Map<String, Object>) c.runtimeLogs("app", lines, file).data();
    }

    @Test
    void listsActiveAndArchivesNewestFirst(@TempDir Path dir) throws Exception {
        long now = System.currentTimeMillis();
        write(dir, ACTIVE, 10, now);
        write(dir, ARCHIVE_NEW, 5, now - 60_000);
        write(dir, ARCHIVE_OLD, 3, now - 120_000);
        Files.writeString(dir.resolve("other.log"), "x\n", StandardCharsets.UTF_8);

        Map<String, Object> out = call(controller(dir), 2, null);

        assertEquals(ACTIVE, out.get("file"), "默认读当前活动文件");
        assertEquals(ACTIVE, out.get("activeFile"));
        assertEquals(2, out.get("count"), "只取尾部 N 行");
        List<Map<String, Object>> files = (List<Map<String, Object>>) out.get("files");
        assertEquals(3, files.size(), "同族文件共 3 个，other.log 不计入");
        assertEquals(ACTIVE, files.get(0).get("name"), "活动文件排在首位");
        assertEquals(Boolean.TRUE, files.get(0).get("active"));
        assertEquals(ARCHIVE_NEW, files.get(1).get("name"));
        assertEquals(Boolean.FALSE, files.get(1).get("active"));
        assertEquals(ARCHIVE_OLD, files.get(2).get("name"));
    }

    @Test
    void readsSelectedArchive(@TempDir Path dir) throws Exception {
        long now = System.currentTimeMillis();
        write(dir, ACTIVE, 10, now);
        write(dir, ARCHIVE_NEW, 5, now - 60_000);

        Map<String, Object> out = call(controller(dir), 10, ARCHIVE_NEW);

        assertEquals(ARCHIVE_NEW, out.get("file"), "按名选中归档文件后读该文件");
        assertEquals(5, out.get("count"));
        assertEquals(ACTIVE, out.get("activeFile"), "activeFile 仍指向当前写入文件");
    }

    @Test
    void rejectsPathTraversalAndUnknownName(@TempDir Path dir) throws Exception {
        long now = System.currentTimeMillis();
        write(dir, ACTIVE, 3, now);
        write(dir, ARCHIVE_NEW, 3, now - 60_000);

        assertEquals(ACTIVE, call(controller(dir), 10, "../../etc/passwd").get("file"), "路径穿越退回活动文件");
        assertEquals(ACTIVE, call(controller(dir), 10, "..\\win.ini").get("file"), "反斜杠同样拒绝");
        assertEquals(ACTIVE, call(controller(dir), 10, "backend-9.log.evil").get("file"), "不存在的同族名退回活动文件");
        assertEquals(ACTIVE, call(controller(dir), 10, "backend-other.log").get("file"), "异族名退回活动文件");
    }

    @Test
    void fallsBackToNewestArchiveWhenActiveMissing(@TempDir Path dir) throws Exception {
        long now = System.currentTimeMillis();
        write(dir, ACTIVE, 10, now);
        write(dir, ARCHIVE_NEW, 5, now - 60_000);
        Files.delete(dir.resolve(ACTIVE));

        Map<String, Object> out = call(controller(dir), 10, null);

        assertEquals(ARCHIVE_NEW, out.get("file"), "活动文件刚被轮转删除时退回最新归档");
        assertEquals(5, out.get("count"));
        assertEquals(Boolean.TRUE, out.get("exists"));
        List<Map<String, Object>> files = (List<Map<String, Object>>) out.get("files");
        assertEquals(1, files.size());
        assertFalse((Boolean) files.get(0).get("active"), "活动文件已不存在，不应有 active 标记");
        assertTrue(files.get(0).get("name").toString().startsWith("backend-9.log."));
    }

    @Test
    void emptyDirectoryReportsMissingFile(@TempDir Path dir) throws Exception {
        Map<String, Object> out = call(controller(dir), 10, null);

        assertEquals(ACTIVE, out.get("file"));
        assertEquals(Boolean.FALSE, out.get("exists"));
        assertEquals(0, out.get("count"));
        assertEquals(0, ((List<?>) out.get("files")).size());
    }
}
