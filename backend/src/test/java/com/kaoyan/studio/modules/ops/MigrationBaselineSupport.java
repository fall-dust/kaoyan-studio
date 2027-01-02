package com.kaoyan.studio.modules.ops;

import org.springframework.core.io.ClassPathResource;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 迁移测试共用的「基线版本 / 迁移文件清单」读取工具。
 *
 * <p>快照基线会随每个迁移上移（V90 → V91 → …），迁移测试不应把基线版本与迁移条数写死，
 * 否则每次上移都要改一批断言。这里直接读仓库里的真实事实：
 * 基线版本取自 {@code db/init/01-schema.sql} 末尾写入的 Flyway baseline 记录，
 * 迁移清单取自 {@code db/migration} 目录的文件名。</p>
 */
final class MigrationBaselineSupport {

    private static final Pattern BASELINE_INSERT = Pattern.compile(
            "\\(\\s*\\d+,\\s*'(\\d+)',\\s*'<< Flyway Baseline >>'");

    private MigrationBaselineSupport() {
    }

    /** 当前快照基线版本（如 91）。 */
    static String baselineVersion() {
        try {
            String sql = Files.readString(new ClassPathResource("db/init/01-schema.sql").getFile().toPath(),
                    StandardCharsets.UTF_8);
            Matcher m = BASELINE_INSERT.matcher(sql);
            if (m.find()) return m.group(1);
        } catch (Exception ignored) {
            // 回落到下面的行内标记解析
        }
        try {
            String sql = new String(new ClassPathResource("db/init/01-schema.sql").getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            Matcher m = BASELINE_INSERT.matcher(sql);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 版本号大于 {@code version} 的迁移文件版本列表（升序）。 */
    static List<Integer> migrationsAfter(String version) {
        int from = version == null ? 0 : Integer.parseInt(version);
        return Arrays.stream(migrationDir().listFiles((d, name) -> name.matches("V\\d+__.*\\.sql")))
                .map(f -> Integer.parseInt(f.getName().substring(1, f.getName().indexOf("__"))))
                .filter(v -> v > from)
                .sorted()
                .toList();
    }

    /** 在 {@code version} 之上还需要执行的迁移条数。 */
    static int countAfter(String version) {
        return migrationsAfter(version).size();
    }

    private static File migrationDir() {
        try {
            return new ClassPathResource("db/migration").getFile();
        } catch (Exception e) {
            throw new IllegalStateException("找不到 db/migration 目录（迁移测试需在 backend 目录下运行）", e);
        }
    }

    /**
     * 模拟「停在 V91 之前」的存量库：移除 V91 给模型调用台账加的 12 列与 1 个索引。
     *
     * <p>各版本迁移测试回拨基线后会让 Flyway 重放其后的全部迁移，因此后续每新增一个迁移，
     * 都要在这里补上「该迁移新增的结构如何移除」，否则重放会撞上重复列/重复索引。
     * 目前覆盖：V91（trace 用量与检索补全）、V92（会话纪元）、V93（知识库共享与发布审核表）。</p>
     */
    static void stripV91(Statement st) throws SQLException {
        st.execute("ALTER TABLE studio_ai_model_call_ledger DROP INDEX idx_aimcl_run, "
                + "DROP COLUMN prompt_tokens, DROP COLUMN completion_tokens, DROP COLUMN total_tokens, "
                + "DROP COLUMN cost_micros, DROP COLUMN cost_status, DROP COLUMN retry_count, "
                + "DROP COLUMN retrieval_id, DROP COLUMN retrieval_degraded, DROP COLUMN retrieval_reason, "
                + "DROP COLUMN citation_count, DROP COLUMN citation_refs, DROP COLUMN active_revision");
    }

    /** 模拟「停在 V92 之前」的存量库：移除 V92 给 studio_sys_user 加的会话纪元列。 */
    static void stripV92(Statement st) throws SQLException {
        st.execute("ALTER TABLE studio_sys_user DROP COLUMN session_epoch");
    }

    /** 模拟「停在 V93 之前」的存量库：移除 V93 新增的知识库协同两张表。 */
    static void stripV93(Statement st) throws SQLException {
        st.execute("DROP TABLE IF EXISTS studio_kb_share");
        st.execute("DROP TABLE IF EXISTS studio_kb_publish_request");
    }

    /** 模拟「停在 V94 之前」的存量库：移除 V94 新增的 AI 全维度灰度版本表。 */
    static void stripV94(Statement st) throws SQLException {
        st.execute("DROP TABLE IF EXISTS studio_ai_rollout_version");
    }
}