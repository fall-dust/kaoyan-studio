package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;

import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 统一提示词模板渲染规范（纯函数，便于单测）：
 * - {{变量名}}：从调用方传入的 vars 取值替换（支持 System 正文与 User 模板）；
 * - {{frag:片段slotKey}}：引用「共享片段」对象的当前生效正文，支持递归引用，最多 5 层并检测循环引用；
 * - 单花括号 JSON 示例（如 {"score":1}）不会被误识别为占位符。
 */
public final class PromptTemplate {
    private PromptTemplate() {}

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z_][a-zA-Z0-9_.:-]*)\\s*\\}\\}");

    public static String render(String template, Map<String, Object> vars, Function<String, String> fragmentResolver) {
        return renderInternal(template, vars == null ? Map.of() : vars, fragmentResolver, new HashSet<>(), 0);
    }

    private static String renderInternal(String template, Map<String, Object> vars, Function<String, String> resolver,
                                         Set<String> visitingFragments, int depth) {
        if (template == null || template.isEmpty()) return "";
        if (depth > 5) throw new BizException("提示词片段引用层级超过 5 层，请检查是否存在嵌套过深的共享片段");
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1);
            String replacement;
            if (key.startsWith("frag:")) {
                String fragKey = key.substring(5);
                if (visitingFragments.contains(fragKey)) {
                    throw new BizException("共享片段存在循环引用：「" + fragKey + "」被重复引用，请先解除片段间的循环引用");
                }
                String fragContent = resolver.apply(fragKey);
                Set<String> nextVisiting = new HashSet<>(visitingFragments);
                nextVisiting.add(fragKey);
                replacement = renderInternal(fragContent, vars, resolver, nextVisiting, depth + 1);
            } else {
                Object v = vars.get(key);
                replacement = v == null ? "" : String.valueOf(v);
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 提取模板中引用的普通变量名（不含 frag: 片段引用），按出现顺序去重。 */
    public static List<String> extractVariables(String... templates) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (templates == null) return new ArrayList<>();
        for (String t : templates) {
            if (t == null) continue;
            Matcher m = PLACEHOLDER.matcher(t);
            while (m.find()) {
                String key = m.group(1);
                if (!key.startsWith("frag:")) out.add(key);
            }
        }
        return new ArrayList<>(out);
    }

    /** 提取模板中引用的共享片段 slotKey，用于删除保护（查谁引用了该片段）。 */
    public static Set<String> extractFragmentRefs(String... templates) {
        Set<String> out = new LinkedHashSet<>();
        if (templates == null) return out;
        for (String t : templates) {
            if (t == null) continue;
            Matcher m = PLACEHOLDER.matcher(t);
            while (m.find()) {
                String key = m.group(1);
                if (key.startsWith("frag:") && key.length() > 5) out.add(key.substring(5));
            }
        }
        return out;
    }

    /** 校验变量名是否为合法标识符（与占位语法一致）。 */
    public static boolean isValidVariableName(String name) {
        return name != null && name.matches("^[a-zA-Z_][a-zA-Z0-9_]{0,63}$");
    }
}
