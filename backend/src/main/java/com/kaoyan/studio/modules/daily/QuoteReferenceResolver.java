package com.kaoyan.studio.modules.daily;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 每日一句 AI 生成的「角色语音参考」联网检索。
 * 当本次补充主题是具体角色名、且目标分类登记了对应的作品维基时，抓取该角色「<角色>语音」页的中文原台词，
 * 作为 referenceLines 注入 daily_generate，让模型只从真实原台词中挑选，避免小模型因记忆不足而输出空结果或编造台词。
 * 任何网络/解析失败都降级为「无」，不阻塞、不影响原有生成链路。
 */
@Component
public class QuoteReferenceResolver {
    private static final Logger LOG = LoggerFactory.getLogger(QuoteReferenceResolver.class);

    /** 分类 code → 登记的作品维基（新增作品时在此登记）。 */
    private record Wiki(String base, String workLabel) {}
    private static final Map<String, Wiki> WIKIS = Map.of(
            "yuanshen", new Wiki("https://wiki.biligame.com/ys", "原神")
    );
    private static final int MAX_THEME_LEN = 20;
    private static final int MAX_LINES = 90;
    private static final int MAX_BLOCK_CHARS = 7000;
    private static final long CACHE_TTL_MS = 6L * 60 * 60 * 1000;
    private static final long MISS_TTL_MS = 10L * 60 * 1000;

    private static final Pattern TYPE_LINE = Pattern.compile("^\\|\\s*语音类型\\s*=\\s*(.+)$");
    private static final Pattern CONTENT_LINE = Pattern.compile("^\\|\\s*语音内容\\s*=\\s*(.+)$");
    private static final Pattern WIKI_LINK = Pattern.compile("\\[\\[(?:[^\\]|]*\\|)?([^\\]]+)\\]\\]");
    private static final Pattern BR_TAG = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern SIMPLE_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern TEMPLATE_CALL = Pattern.compile("\\{\\{[^{}]*\\}\\}");

    private record Cached(String block, long at) {}
    private record VoicePage(String pageTitle, String canonicalName, List<String> lines) {}

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    /**
     * 返回可注入提示词的参考台词清单；未命中/失败时返回字符串「无」。
     * 只对「单一角色名」类主题生效（含空格、标点或过长的组合主题不按角色页面硬猜）。
     */
    public String referenceBlock(String catCode, String theme) {
        Wiki wiki = WIKIS.get(catCode == null ? "" : catCode.trim());
        if (wiki == null) return "无";
        String base = wiki.base();
        String core = normalizeTheme(theme);
        if (core.isEmpty()) return "无";
        String cacheKey = base + "|" + core;
        Cached hit = cache.get(cacheKey);
        if (hit != null) {
            long ttl = "无".equals(hit.block()) ? MISS_TTL_MS : CACHE_TTL_MS;
            if (System.currentTimeMillis() - hit.at() < ttl) return hit.block();
        }
        String block = "无";
        try {
            VoicePage page = findVoicePage(base, core);
            if (page != null) {
                StringBuilder sb = new StringBuilder();
                sb.append("（来源：").append(wiki.workLabel()).append(" BWIKI 角色语音页「").append(page.pageTitle())
                        .append("」；角色规范名：").append(page.canonicalName())
                        .append("；以下均为该角色中文原台词，text 必须逐字取自本清单）\n");
                int added = 0;
                for (String line : page.lines()) {
                    if (added >= MAX_LINES || sb.length() + line.length() > MAX_BLOCK_CHARS) break;
                    added++;
                    sb.append(added).append(". ").append(line).append('\n');
                }
                block = sb.toString().trim();
            }
        } catch (Exception e) {
            LOG.warn("每日一句角色语音参考检索失败（category={}, theme={}）：{}", catCode, theme, e.getMessage());
            block = "无";
        }
        cache.put(cacheKey, new Cached(block, System.currentTimeMillis()));
        return block;
    }

    /**
     * 在已登记的作品维基中查找主题角色实际所属的分类 code（用于主题与目标分类不匹配时给出明确提示）；
     * 未登记或查无此角色返回空串。结果同样走 6 小时缓存。
     */
    public String detectWorkCategory(String theme) {
        String core = normalizeTheme(theme);
        if (core.isEmpty()) return "";
        for (String catCode : WIKIS.keySet()) {
            if (!"无".equals(referenceBlock(catCode, core))) return catCode;
        }
        return "";
    }

    /** 已登记分类对应的作品官方名称；未登记返回空串。 */
    public String workLabel(String catCode) {
        Wiki w = WIKIS.get(catCode == null ? "" : catCode.trim());
        return w == null ? "" : w.workLabel();
    }

    private static String normalizeTheme(String theme) {
        String t = theme == null ? "" : theme.trim();
        if (t.isEmpty() || "无".equals(t)) return "";
        if (t.endsWith("语音")) t = t.substring(0, t.length() - 2).trim();
        if (t.isEmpty() || t.length() > MAX_THEME_LEN) return "";
        if (t.chars().anyMatch(ch -> Character.isWhitespace(ch) || "，,、/｜|".indexOf(ch) >= 0)) return "";
        return t;
    }

    private VoicePage findVoicePage(String base, String core) throws Exception {
        String target = core + "语音";
        List<String> titles = searchTitles(base, target, 10);
        for (String title : titles) {
            if (target.equals(title) || target.equals(title.replace(' ', '_'))) {
                List<String> lines = extractLines(fetchWikitext(base, title));
                if (!lines.isEmpty()) return new VoicePage(title, core, lines);
            }
        }
        // 容错：用户写了同音错字/别称（如「哥伦比亚」→「哥伦比娅」）时，用角色名本身再搜一次，尝试候选条目的「<标题>语音」子页
        int tried = 0;
        for (String title : searchTitles(base, core, 8)) {
            if (tried >= 3 || !isPlainCharacterTitle(title)) continue;
            tried++;
            String candidate = title + "语音";
            List<String> lines = extractLines(fetchWikitext(base, candidate));
            if (!lines.isEmpty()) return new VoicePage(candidate, title, lines);
        }
        return null;
    }

    private List<String> searchTitles(String base, String query, int limit) throws Exception {
        String url = base + "/api.php?action=query&list=search&format=json&formatversion=2&srlimit=" + limit + "&srsearch="
                + URLEncoder.encode(query, StandardCharsets.UTF_8);
        JsonNode arr = getJson(url).path("query").path("search");
        List<String> out = new ArrayList<>();
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                String title = n.path("title").asText("").trim();
                if (!title.isEmpty()) out.add(title);
            }
        }
        return out;
    }

    private static boolean isPlainCharacterTitle(String t) {
        if (t == null || t.isBlank() || t.length() > 12) return false;
        if (t.endsWith("语音") || t.endsWith("攻略") || t.endsWith("家园")) return false;
        for (String bad : List.of("/", "：", ":", "·", "卡牌", "糖雕", "贺卡", "送给")) {
            if (t.contains(bad)) return false;
        }
        return true;
    }

    private String fetchWikitext(String base, String page) throws Exception {
        String url = base + "/api.php?action=parse&prop=wikitext&format=json&formatversion=2&page="
                + URLEncoder.encode(page, StandardCharsets.UTF_8);
        return getJson(url).path("parse").path("wikitext").asText("");
    }

    private JsonNode getJson(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(6))
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36")
                .header("Accept", "application/json")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        return objectMapper.readTree(resp.body());
    }

    /** 从角色语音页 wikitext 中按「语音类型 / 语音内容」成对抽取中文台词。 */
    static List<String> extractLines(String wikitext) {
        List<String> out = new ArrayList<>();
        if (wikitext == null || wikitext.isBlank()) return out;
        String curType = null;
        for (String raw : wikitext.split("\\r?\\n")) {
            String line = raw.trim();
            Matcher tm = TYPE_LINE.matcher(line);
            if (tm.matches()) {
                curType = clean(tm.group(1));
                continue;
            }
            Matcher cm = CONTENT_LINE.matcher(line);
            if (cm.matches()) {
                String content = clean(cm.group(1));
                if (curType != null && !curType.isEmpty() && !content.isEmpty()) {
                    out.add("（" + curType + "）" + content);
                }
                curType = null;
            }
        }
        return out;
    }

    private static String clean(String s) {
        if (s == null) return "";
        String v = BR_TAG.matcher(s).replaceAll(" ");
        v = SIMPLE_TAG.matcher(v).replaceAll("");
        v = WIKI_LINK.matcher(v).replaceAll("$1");
        v = TEMPLATE_CALL.matcher(v).replaceAll("");
        v = v.replace("'''", "").replace("''", "");
        return v.replaceAll("\\s+", " ").trim();
    }
}