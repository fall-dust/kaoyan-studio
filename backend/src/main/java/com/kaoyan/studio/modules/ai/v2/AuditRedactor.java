package com.kaoyan.studio.modules.ai.v2;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 审计、trace 与异常正文的统一脱敏入口。
 *
 * <p>数据分级里的 SECRET（API Key、密码、令牌、加密主密钥）永不进入模型上下文、
 * prompt、异常正文、trace、审计参数与前端日志。能力参数在落库前一律走
 * {@link #redact(Map)}，错误文本走 {@link #redactText(String)}。</p>
 */
public final class AuditRedactor {

    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "apikey", "apikeyinput", "apikeycipher", "apikeymasked", "accesstoken", "refreshtoken",
            "password", "passwd", "pwd", "secret", "cipher", "credential", "credentials",
            "authorization", "privatekey", "masterkey", "mastersecret", "accesskey", "sessiontoken");

    private static final Pattern SECRET_TEXT = Pattern.compile(
            "(?i)(sk-[A-Za-z0-9_\\-]{8,}|Bearer\\s+[A-Za-z0-9._\\-]{8,}"
                    + "|(?:api[_-]?key|token|password|secret|authorization)\\s*[:=]\\s*[^\\s,;]{4,})");

    private static final int MAX_TEXT = 500;
    private static final int MAX_ITEMS = 100;
    private static final int MAX_DEPTH = 6;
    public static final String MASK = "***";

    private AuditRedactor() {}

    public static boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String k = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return SENSITIVE_KEYS.contains(k) || k.contains("apikey") || k.contains("password")
                || k.contains("secret") || k.endsWith("token") || k.endsWith("cipher");
    }

    /** 递归脱敏：敏感键整值替换为掩码，长文本截断，超长数组/对象限量。 */
    public static Map<String, Object> redact(Map<String, Object> args) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (args == null) return out;
        int n = 0;
        for (Map.Entry<String, Object> e : args.entrySet()) {
            if (n++ >= MAX_ITEMS) break;
            out.put(e.getKey(), isSensitiveKey(e.getKey()) ? MASK : redactValue(e.getValue(), 0));
        }
        return out;
    }

    private static Object redactValue(Object v, int depth) {
        if (v == null || depth >= MAX_DEPTH) return depth >= MAX_DEPTH ? MASK : null;
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            int n = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (n++ >= MAX_ITEMS) break;
                String k = String.valueOf(e.getKey());
                out.put(k, isSensitiveKey(k) ? MASK : redactValue(e.getValue(), depth + 1));
            }
            return out;
        }
        if (v instanceof Collection<?> c) {
            List<Object> out = new ArrayList<>();
            int n = 0;
            for (Object o : c) {
                if (n++ >= MAX_ITEMS) break;
                out.add(redactValue(o, depth + 1));
            }
            return out;
        }
        if (v instanceof String s) return redactText(s);
        if (v instanceof Number || v instanceof Boolean) return v;
        return redactText(String.valueOf(v));
    }

    /** 去掉疑似密钥串并限长，用于 err_msg / 审计 detail / trace 备注。 */
    public static String redactText(String s) {
        if (s == null) return null;
        String t = redactSecrets(s);
        return t.length() > MAX_TEXT ? t.substring(0, MAX_TEXT) : t;
    }

    /**
     * 只替换疑似密钥串、不截断：用于要原样送给模型的提示词层（ContextAssembler / 模型网关）。
     * {@link #redactText(String)} 的 500 字上限只适用于审计展示，直接用在 prompt 上会把长提示词截断。
     */
    public static String redactSecrets(String s) {
        if (s == null) return null;
        return SECRET_TEXT.matcher(s).replaceAll(MASK);
    }

    /** 规范化参数 JSON / 确认令牌的 SHA-256（十六进制小写）。 */
    public static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
