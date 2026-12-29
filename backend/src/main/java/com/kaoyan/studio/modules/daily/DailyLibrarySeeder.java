package com.kaoyan.studio.modules.daily;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * 每日一句内置真实语录补种器：把本工程自带 classpath:/daily-library.json（404 条可核对原句）
 * 幂等补入「真实语录」分类，并只补缺回填原文/标签，绝不覆盖用户后续修改。
 */
@Component
@Order(20)
public class DailyLibrarySeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DailyLibrarySeeder.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public DailyLibrarySeeder(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        seedCategoriesIfNeeded();
        ClassPathResource res = new ClassPathResource("daily-library.json");
        if (!res.exists()) return;
        JsonNode root = objectMapper.readTree(res.getInputStream());
        JsonNode quotes = root.path("quotes");
        if (!quotes.isArray() || quotes.isEmpty()) return;

        if (categoryTemplateId("real") == null) {
            jdbc.update("INSERT INTO studio_daily_category(uid, code, label, enabled, allow_gen, sort_order, descr) VALUES('', 'real', '真实语录', 1, 0, 1, ?)",
                    "有作者、作品与年代可核对的真实语句（AI 不生成）");
        }

        // 兜底回填所有 text_hash 为空的存量行
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, text FROM studio_daily_line WHERE text_hash IS NULL")) {
            jdbc.update("UPDATE studio_daily_line SET text_hash=? WHERE id=?", hashText(String.valueOf(r.get("text"))), r.get("id"));
        }

        Map<String, Map<String, Object>> byHash = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, text, text_hash, original_text, tags FROM studio_daily_line WHERE uid=''")) {
            byHash.put(String.valueOf(r.get("text_hash")), r);
        }

        int inserted = 0, enriched = 0;
        Set<String> seen = new HashSet<>();
        for (JsonNode q : quotes) {
            String text = q.path("text").asText("").trim();
            if (text.isEmpty()) continue;
            String hash = hashText(text);
            if (!seen.add(hash)) continue;
            Map<String, Object> exist = byHash.get(hash);
            if (exist != null) {
                String orig = q.path("orig").asText("");
                String tags = joinTags(q.path("tags"));
                boolean dirty = false;
                String newOrig = exist.get("original_text") == null ? "" : String.valueOf(exist.get("original_text"));
                String newTags = exist.get("tags") == null ? "" : String.valueOf(exist.get("tags"));
                if (newOrig.isBlank() && !orig.isBlank()) { newOrig = orig; dirty = true; }
                if (newTags.isBlank() && !tags.isBlank()) { newTags = tags; dirty = true; }
                if (dirty) {
                    jdbc.update("UPDATE studio_daily_line SET original_text=?, tags=? WHERE id=?", newOrig, newTags, exist.get("id"));
                    enriched++;
                }
                continue;
            }
            String author = q.path("author").asText("");
            String work = q.path("work").asText("");
            String era = q.path("era").asText("");
            String source = !work.isEmpty() && !era.isEmpty() ? era + " · " + work : (work.isEmpty() ? era : work);
            String note = q.path("note").asText("");
            String orig = q.path("orig").asText("");
            jdbc.update("INSERT INTO studio_daily_line(uid, category_code, category_label, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash) " +
                            "VALUES('', 'real', '真实语录', ?, ?, ?, ?, ?, ?, 'seed', 1, '', ?)",
                    text, author, source, note, orig, joinTags(q.path("tags")), hash);
            inserted++;
        }
        if (inserted > 0 || enriched > 0) {
            log.info("DailyLibrarySeeder: inserted {} real quotes, enriched {} existing rows", inserted, enriched);
        }
    }

    private void seedCategoriesIfNeeded() {
        if (categoryTemplateId("real") == null) {
            jdbc.update("INSERT INTO studio_daily_category(uid, code, label, enabled, allow_gen, sort_order, descr) VALUES('', 'real', '真实语录', 1, 0, 1, ?)",
                    "有作者、作品与年代可核对的真实语句（AI 不生成）");
        }
        if (categoryTemplateId("wangzhe") == null) {
            jdbc.update("INSERT INTO studio_daily_category(uid, code, label, enabled, allow_gen, sort_order, descr) VALUES('', 'wangzhe', '王者荣耀', 1, 1, 2, ?)",
                    "英雄原台词，标角色与皮肤/语音出处");
        }
        if (categoryTemplateId("yuanshen") == null) {
            jdbc.update("INSERT INTO studio_daily_category(uid, code, label, enabled, allow_gen, sort_order, descr) VALUES('', 'yuanshen', '原神', 1, 1, 3, ?)",
                    "角色原台词，标角色与语音出处");
        }
    }

    private Long categoryTemplateId(String code) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM studio_daily_category WHERE uid='' AND code=? LIMIT 1", Long.class, code);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private String joinTags(JsonNode tags) {
        if (tags == null || !tags.isArray()) return "";
        List<String> list = new ArrayList<>();
        for (JsonNode t : tags) {
            String s = t.asText("").trim();
            if (!s.isEmpty() && !list.contains(s)) list.add(s);
        }
        String joined = String.join("、", list);
        return joined.length() > 255 ? joined.substring(0, 255) : joined;
    }

    /** 与 V46 SQL REGEXP_REPLACE 完全一致的归一化：只去空白与外层引号字符，不改正文 */
    public static String hashText(String text) {
        String norm = text == null ? "" : text.replaceAll("[\\s\\u3000「」『』“”\"‘’']", "");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(norm.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
