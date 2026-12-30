package com.kaoyan.studio.modules.study;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 选择题/多选题选项字母统一解析（只按选项字母判分，绝不把解析中的英文单词字母抓作答案）。
 * 标准答案按显式锚点优先级提取；用户作答仅提取作答字母序列。
 */
public final class ChoiceAnswer {
    private ChoiceAnswer() {}

    private static final Pattern PURE_ANSWER = Pattern.compile("^[*＊\\s]*([A-J]{1,5})[*＊.\\s。、]*$");
    private static final Pattern PURE_MULTI_SEP = Pattern.compile("^[*＊\\s]*([A-J](?:\\s*[、,，]\\s*[A-J]){1,4})[*＊.\\s。、]*$");
    private static final Pattern LABEL_STD = Pattern.compile("(?:标准答案|参考答案|正确答案|正确选项)\\s*[是为]?\\s*[\\s*＊:：]*([A-J](?:[、,，]\\s*[A-J]|[A-J]){0,5})(?![A-Za-z])");
    private static final Pattern LABEL_ANS = Pattern.compile("答案\\s*[是为]?\\s*[\\s*＊:：]*([A-J](?:[、,，]\\s*[A-J]|[A-J]){0,5})(?![A-Za-z])");
    private static final Pattern STRONG_TAIL = Pattern.compile("(?:故选|答案选|【结论】|结论[】\\]\\s:：]*)\\s*[\\s*＊]*([A-J]{1,5})(?![A-Za-z])");
    private static final Pattern CHOOSE_TAIL = Pattern.compile("(?:选)\\s*[\\s*＊]*([A-J]{1,5})(?![A-Za-z])");
    private static final Pattern GU_TAIL = Pattern.compile("故\\s*([A-J])(?=\\s*[。．.,，、])");
    private static final Pattern USER_LETTER_TOKEN = Pattern.compile("(?<![A-Za-z])([A-Ja-j]{1,5})(?![A-Za-z])");

    public static boolean isChoiceType(String qType) {
        return "choice".equals(qType) || "multi".equals(qType);
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace("$", "").replaceAll("<[^>]+>", " ");
    }

    private static String normalizeLetters(String raw) {
        if (raw == null) return "";
        TreeSet<Character> set = new TreeSet<>();
        for (char c : raw.toUpperCase().toCharArray()) {
            if (c >= 'A' && c <= 'J') set.add(c);
        }
        StringBuilder sb = new StringBuilder();
        for (Character c : set) sb.append(c.charValue());
        return sb.toString();
    }

    private static String fromLabel(String src, Pattern p) {
        if (src == null || src.isBlank()) return "";
        Matcher m = p.matcher(clean(src));
        if (m.find()) return normalizeLetters(m.group(1));
        return "";
    }

    private static String lastMatchGroup(String src, Pattern p) {
        if (src == null || src.isBlank()) return "";
        Matcher m = p.matcher(clean(src));
        String found = "";
        while (m.find()) found = normalizeLetters(m.group(1));
        return found;
    }

    /** 从标准答案字段（answer_md）与解析字段（analysis_md）提取标准选项字母（排序去重），找不到返回空串。 */
    public static String standardLetters(String answerMd, String analysisMd) {
        String cleanAm = clean(answerMd).trim();
        Matcher pure = PURE_ANSWER.matcher(cleanAm);
        if (pure.matches()) return normalizeLetters(pure.group(1));
        Matcher pureMulti = PURE_MULTI_SEP.matcher(cleanAm);
        if (pureMulti.matches()) return normalizeLetters(pureMulti.group(1));

        for (String src : new String[]{answerMd, analysisMd}) {
            String r = fromLabel(src, LABEL_STD);
            if (!r.isEmpty()) return r;
        }
        for (String src : new String[]{answerMd, analysisMd}) {
            String r = fromLabel(src, LABEL_ANS);
            if (!r.isEmpty()) return r;
        }
        for (String src : new String[]{answerMd, analysisMd}) {
            String r = lastMatchGroup(src, STRONG_TAIL);
            if (!r.isEmpty()) return r;
            r = lastMatchGroup(src, CHOOSE_TAIL);
            if (!r.isEmpty()) return r;
            r = lastMatchGroup(src, GU_TAIL);
            if (!r.isEmpty()) return r;
        }
        return "";
    }

    private static final Pattern MD_IMAGE_LINK = Pattern.compile("!\\[[^\\]]*\\]\\s*\\([^)]*\\)");
    private static final Pattern UPLOAD_URL_TOKEN = Pattern.compile("/uploads/[^\\s)]+");

    /** 提取用户作答中的选项字母（只取作答本身，不扫解析长文，不扫图片链接 URL）。 */
    public static String userLetters(String userAnswer) {
        if (userAnswer == null) return "";
        String s = clean(userAnswer)
                .replaceAll("(?i)" + MD_IMAGE_LINK.pattern(), " ")
                .replaceAll("(?i)" + UPLOAD_URL_TOKEN.pattern(), " ")
                .trim()
                .replaceFirst("^(?:答案|正确选项)\\s*[:：]?\\s*", "")
                .replaceFirst("^选\\s*", "")
                .trim();
        String compact = s.replaceAll("[\\s、,，/．.。*＊]+", "");
        if (compact.matches("(?i)^[a-z]{1,6}$")) return normalizeLetters(compact);
        Matcher m = USER_LETTER_TOKEN.matcher(s);
        if (m.find()) return normalizeLetters(m.group(1));
        return "";
    }

    public static boolean matches(String userAns, String answerMd, String analysisMd) {
        String std = standardLetters(answerMd, analysisMd);
        String u = userLetters(userAns);
        return !std.isEmpty() && !u.isEmpty() && std.equals(u);
    }
}
