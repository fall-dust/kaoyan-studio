package com.kaoyan.studio.modules.auth;

import com.kaoyan.studio.common.BizException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 自助注册输入规则的唯一服务端权威来源。 */
public final class RegistrationPolicy {
    private RegistrationPolicy() {}

    public static final Pattern USERNAME_PATTERN = Pattern.compile("^[\\u4e00-\\u9fa5A-Za-z0-9_-]{3,24}$");
    private static final Set<String> COMMON_WEAK_PASSWORDS = Set.of(
            "12345678", "123456789", "1234567890", "password", "password1", "qwertyui", "qwerty123",
            "11111111", "88888888", "00000000", "iloveyou", "admin123", "abc12345", "1q2w3e4r", "1qaz2wsx"
    );

    public record ValidatedRegistration(String username, String displayName, String password) {}

    public static ValidatedRegistration validate(String rawUsername, String rawDisplayName,
                                                 String password, String confirmPassword) {
        String username = validateUsername(rawUsername);
        String displayName = normalizeDisplayName(rawDisplayName, username);
        validatePassword(password);
        if (confirmPassword == null || !password.equals(confirmPassword)) {
            throw new BizException(400, "两次输入的密码不一致");
        }
        return new ValidatedRegistration(username, displayName, password);
    }

    public static String validateUsername(String rawUsername) {
        String username = rawUsername == null ? "" : rawUsername.trim();
        if (username.isEmpty()) throw new BizException(400, "请输入用户名");
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            throw new BizException(400, "用户名需为 3–24 位中文、字母、数字、下划线或短横线");
        }
        return username;
    }

    public static String normalizeDisplayName(String rawDisplayName, String username) {
        String displayName = rawDisplayName == null ? "" : rawDisplayName.trim();
        if (displayName.isEmpty()) return username;
        int codePoints = displayName.codePointCount(0, displayName.length());
        if (codePoints > 24) throw new BizException(400, "昵称最多 24 个字符");
        for (int i = 0; i < displayName.length(); i++) {
            char c = displayName.charAt(i);
            if (Character.isISOControl(c)) throw new BizException(400, "昵称不能包含控制字符或换行");
        }
        return displayName;
    }

    public static void validatePassword(String password) {
        if (password == null || password.isEmpty()) throw new BizException(400, "请设置登录密码");
        int length = password.codePointCount(0, password.length());
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        if (length < 8 || length > 64 || bytes > 72) {
            throw new BizException(400, "密码需为 8–64 位，且不超过 72 字节");
        }
        if (Character.isWhitespace(password.charAt(0)) || Character.isWhitespace(password.charAt(password.length() - 1))) {
            throw new BizException(400, "密码首尾不能包含空格");
        }
        boolean hasLetter = false;
        boolean hasDigit = false;
        for (int i = 0; i < password.length(); i++) {
            char c = password.charAt(i);
            if (Character.isLetter(c)) hasLetter = true;
            if (Character.isDigit(c)) hasDigit = true;
            if (Character.isISOControl(c)) throw new BizException(400, "密码不能包含控制字符");
        }
        if (!hasLetter || !hasDigit) throw new BizException(400, "密码需同时包含字母和数字");
        if (COMMON_WEAK_PASSWORDS.contains(password.toLowerCase(Locale.ROOT))) {
            throw new BizException(400, "密码过于常见，请换一组更不容易猜到的组合");
        }
    }
}
