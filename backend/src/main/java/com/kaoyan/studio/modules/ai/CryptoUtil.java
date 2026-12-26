package com.kaoyan.studio.modules.ai;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Arrays;

/** API Key 落库对称加密（AES-256-GCM，JDK 标准组件）。加密密钥优先取环境变量，未配置时生成持久化随机本机密钥文件，杜绝公开默认密钥。 */
@Component
public class CryptoUtil {
    private static final String LEGACY_DEFAULT_SECRET = "kaoyan-studio-local-dev-secret-2026";
    private final SecretKeySpec keySpec;
    private final SecretKeySpec fallbackKeySpec;

    public CryptoUtil(@Value("${kaoyan.ai.secret:}") String secret,
                      @Value("${kaoyan.data-dir:data}") String dataDir) {
        try {
            String effective = secret == null ? "" : secret.trim();
            if (effective.isEmpty()) {
                effective = loadOrCreateLocalSecret(new File(dataDir, ".ai-master-secret"));
            }
            this.keySpec = new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(effective.getBytes(StandardCharsets.UTF_8)), "AES");
            byte[] fb = MessageDigest.getInstance("SHA-256").digest(LEGACY_DEFAULT_SECRET.getBytes(StandardCharsets.UTF_8));
            SecretKeySpec legacy = new SecretKeySpec(fb, "AES");
            this.fallbackKeySpec = !Arrays.equals(fb, keySpec.getEncoded()) ? legacy : null;
        } catch (Exception e) {
            throw new IllegalStateException("初始化加密密钥失败", e);
        }
    }

    private String loadOrCreateLocalSecret(File f) throws Exception {
        if (f.exists()) {
            String s = Files.readString(f.toPath(), StandardCharsets.UTF_8).trim();
            if (s.length() >= 32) return s;
        }
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        String generated = Base64.getEncoder().encodeToString(raw);
        Files.writeString(f.toPath(), generated, StandardCharsets.UTF_8);
        // 尽力收紧文件读权限为仅当前用户可读
        try {
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
        } catch (Exception ignored) {}
        return generated;
    }

    private String decryptWith(SecretKeySpec ks, String cipherText) throws Exception {
        byte[] all = Base64.getDecoder().decode(cipherText);
        byte[] iv = new byte[12];
        byte[] body = new byte[all.length - 12];
        System.arraycopy(all, 0, iv, 0, 12);
        System.arraycopy(all, 12, body, 0, body.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, ks, new GCMParameterSpec(128, iv));
        return new String(c.doFinal(body), StandardCharsets.UTF_8);
    }

    public String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, iv));
            byte[] enc = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[iv.length + enc.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(enc, 0, all, iv.length, enc.length);
            return Base64.getEncoder().encodeToString(all);
        } catch (Exception e) {
            throw new IllegalStateException("密钥加密失败", e);
        }
    }

    public String decrypt(String cipherText) {
        if (cipherText == null || cipherText.isBlank()) return "";
        try {
            return decryptWith(keySpec, cipherText);
        } catch (Exception e1) {
            // 兼容环境变量轮换密钥后解密历史密文
            if (fallbackKeySpec != null) {
                try { return decryptWith(fallbackKeySpec, cipherText); } catch (Exception ignored) {}
            }
            return "";
        }
    }

    public String mask(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        if (plain.length() <= 8) return "****";
        return plain.substring(0, 4) + "****" + plain.substring(plain.length() - 4);
    }
}
