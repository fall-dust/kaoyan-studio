package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.BizException;
import org.intellij.lang.annotations.Language;

import javax.annotation.Untainted;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 科目代码规范化与 SQL 条件工具。
 * V41 起科目归属「我的科目」（uid 命名空间）：去掉全局 STANDARD_CODES 白名单，
 * 保留原有历史别名、代码格式与推断规则；SQL 条件拼接前仍以严格正则校验防注入。
 */
public final class SubjectCodes {
    public static final String MATH = "302";
    public static final String CS408 = "408";
    public static final String DB = "db";
    public static final String ENGLISH = "204";

    private static final Map<String, String> LEGACY_ALIASES = Map.of(
            "math", "302", "english", "204", "eng", "204", "database", "db");
    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,31}$");

    private SubjectCodes() {
    }

    private static String canonical(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return "";
        return LEGACY_ALIASES.getOrDefault(s, s);
    }

    public static boolean isValidCode(String raw) {
        return raw != null && CODE_PATTERN.matcher(raw.trim()).matches();
    }

    public static String normalizeForWrite(String raw) {
        String s = canonical(raw);
        if (s.isEmpty()) return null;
        if (!CODE_PATTERN.matcher(s).matches()) throw new BizException("科目代码格式不合法：" + raw);
        return s;
    }

    public static String normalizeScopeFilter(String raw) {
        String s = canonical(raw);
        if (s.isEmpty() || "all".equals(s)) return null;
        return s;
    }

    /**
     * 科目范围 SQL 条件：科目代码严格限定 ^[a-z0-9][a-z0-9_-]{0,31}$（不含引号/空格/注释符），别名仅允许合法标识符，
     * 因此返回片段只含白名单常量与标识符、绝不含任意用户输入，标注 @Untainted 供 IDE SQL 污点分析验证。
     */
    @Untainted
    @Language("SQL")
    public static String sqlCondition(String scope, String alias) {
        if (alias != null && !alias.isBlank() && !alias.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("非法表别名：" + alias);
        }
        String norm = normalizeScopeFilter(scope);
        if (norm == null || !isValidCode(norm)) return "";
        String p = (alias == null || alias.isBlank() ? "" : alias + ".");
        return " AND " + p + "subject_code = '" + norm + "'";
    }

    public static String infer(String bookName, String qid, Map<String, Object> meta) {
        if (meta != null && meta.get("subject") != null && !String.valueOf(meta.get("subject")).isBlank()) {
            String s = normalizeScopeFilter(String.valueOf(meta.get("subject")));
            if (s != null && isValidCode(s)) return s;
        }
        String b = bookName == null ? "" : bookName.trim();
        String id = qid == null ? "" : qid.trim();
        if (List.of("ds", "co", "os", "net", "数据结构", "计算机组成原理", "组成原理", "操作系统", "计算机网络", "计网").contains(b)) return CS408;
        if (b.equals("数学") || b.startsWith("数学") || id.startsWith("M-")) return MATH;
        if (b.startsWith("数据库") || b.equals("db")) return DB;
        if (b.contains("英语")) return ENGLISH;
        if (meta != null && meta.get("legacySubject") != null) {
            String s = normalizeScopeFilter(String.valueOf(meta.get("legacySubject")));
            if (s != null && isValidCode(s)) return s;
        }
        return null;
    }
}
