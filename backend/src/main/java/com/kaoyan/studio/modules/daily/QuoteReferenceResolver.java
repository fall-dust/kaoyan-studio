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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 每日一句角色原台词参考检索（结构化版）。
 * 职责边界：
 * 1. 清洗用户输入的主题（去掉 Markdown 加粗/行内代码/外层书名号引号等噪声）；
 * 2. 在已登记的作品 Wiki（当前：原神 BWIKI）查找角色「语音」页，支持同音错字/别称容错（如 哥伦比亚 → 哥伦比娅）；
 * 3. 抽取纯中文原台词列表与规范角色名，供后端做「作品自动对齐分类」「逐字白名单校验」「未命中参考池兜底补足」；
 * 4. 任何网络/解析失败都返回 null（降级为纯模型知识生成），不阻塞主流程；未命中结果只缓存 10 分钟。
 */
@Component
public class QuoteReferenceResolver {
    private static final Logger LOG = LoggerFactory.getLogger(QuoteReferenceResolver.class);

    private record Wiki(String base, String workLabel, String categoryCode) {}

    /** 作品 categoryCode 与公共分类模板 code（yuanshen）保持一致，便于自动对齐到用户本人的同 code 分类。 */
    private static final Map<String, Wiki> WIKIS = new LinkedHashMap<>();
    static {
        WIKIS.put("yuanshen", new Wiki("https://wiki.biligame.com/ys", "原神", "yuanshen"));
    }

    private static final int MAX_THEME_LEN = 40;
    private static final int MAX_LINES = 90;
    private static final int MAX_BLOCK_CHARS = 7000;
    private static final long CACHE_TTL_MS = 6L * 60 * 60 * 1000;
    private static final long MISS_TTL_MS = 10L * 60 * 1000;
    private static final long ERR_TTL_MS = 30L * 1000; // 网络/WAF 临时失败只短暂缓存 30s，避免一次抖动卡用户 10 分钟
    private static final int MAX_CACHE_SIZE = 2000;
    /** 同步参考检索总时间预算：避免在请求线程内串行多轮 HTTP 超过 30 秒拖慢提交响应。 */
    private static final long LOOKUP_BUDGET_MS = 6500L;
    private static final long SINGLE_HTTP_TIMEOUT_MS = 6000L;

    private static final Pattern TYPE_LINE = Pattern.compile("^\\|\\s*语音类型\\s*=\\s*(.+)$");
    private static final Pattern CONTENT_LINE = Pattern.compile("^\\|\\s*语音内容\\s*=\\s*(.+)$");
    private static final Pattern WIKI_LINK = Pattern.compile("\\[\\[(?:[^\\]|]*\\|)?([^\\]]+)\\]\\]");
    private static final Pattern BR_TAG = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern SIMPLE_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern TEMPLATE_CALL = Pattern.compile("\\{\\{[^{}]*\\}\\}");

    /** 一条已核实角色原台词及其出处：lines 为纯净正文（不带语音类型前缀），promptBlock 供注入模型。 */
    public record CharacterReference(String categoryCode, String workLabel, String canonicalName,
                                     String pageTitle, List<String> lines, String promptBlock) {
        public String sourceLabel() {
            return workLabel + " BWIKI · " + pageTitle + "（" + lines.size() + " 句）";
        }
    }

    private record CachedRef(CharacterReference ref, long at, long ttlMs) {}

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, CachedRef> cache = new ConcurrentHashMap<>();

    /**
     * 清洗用户输入主题：去掉 Markdown 加粗/斜体/代码符号、行首 #、首尾空白与成对外层括号/引号。
     * 例：**哥伦比娅** → 哥伦比娅；「玛薇卡」→ 玛薇卡。
     */
    public static String cleanTheme(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || "无".equals(s)) return "";
        s = s.replace("*", "").replace("`", "").replace("~", "").trim();
        if (s.startsWith("#")) s = s.replaceAll("^#+\\s*", "");
        boolean changed = true;
        while (changed && s.length() >= 2) {
            changed = false;
            String[][] pairs = {{"「", "」"}, {"『", "』"}, {"《", "》"}, {"【", "】"}, {"[", "]"}, {"\"", "\""}, {"'", "'"}, {"“", "”"}};
            for (String[] p : pairs) {
                if (s.startsWith(p[0]) && s.endsWith(p[1]) && s.length() > p[0].length() + p[1].length()) {
                    s = s.substring(p[0].length(), s.length() - p[1].length()).trim();
                    changed = true;
                    break;
                }
            }
        }
        if (s.endsWith("语音") && s.length() > 2) s = s.substring(0, s.length() - 2).trim();
        return s.length() > MAX_THEME_LEN ? s.substring(0, MAX_THEME_LEN) : s;
    }

    /**
     * 跨已登记作品查找「单一角色」原台词参考；非角色/组合主题或查不到时返回 null。
     * 返回对象不依赖具体分类，调用方负责与目标分类对齐（自动切到角色所属作品分类）。
     */
    public CharacterReference lookupCharacter(String theme) {
        String core = normalizeTheme(theme);
        if (core.isEmpty()) return null;
        for (Wiki wiki : WIKIS.values()) {
            CharacterReference ref = lookupInWiki(wiki, core);
            if (ref != null) return ref;
        }
        return null;
    }

    /** 兼容原接口：返回可注入提示词的参考文本块，未命中返回「无」。 */
    public String referenceBlock(String catCode, String theme) {
        Wiki w = WIKIS.get(catCode == null ? "" : catCode.trim());
        if (w == null) return "无";
        String core = normalizeTheme(theme);
        if (core.isEmpty()) return "无";
        CharacterReference ref = lookupInWiki(w, core);
        return ref == null ? "无" : ref.promptBlock();
    }

    public String detectWorkCategory(String theme) {
        CharacterReference ref = lookupCharacter(theme);
        return ref == null ? "" : ref.categoryCode();
    }

    public String workLabel(String catCode) {
        Wiki w = WIKIS.get(catCode == null ? "" : catCode.trim());
        return w == null ? "" : w.workLabel();
    }

    private CharacterReference lookupInWiki(Wiki wiki, String core) {
        String cacheKey = wiki.base() + "|" + core;
        CachedRef hit = cache.get(cacheKey);
        if (hit != null) {
            if (System.currentTimeMillis() - hit.at() < hit.ttlMs()) return hit.ref();
            cache.remove(cacheKey, hit);
        }
        CharacterReference ref = null;
        long ttl = MISS_TTL_MS;
        try {
            ref = fetchCharacterRef(wiki, core);
        } catch (Exception e) {
            ttl = ERR_TTL_MS;
            LOG.warn("每日一句角色语音参考检索临时异常（30 秒后可重试，theme={}）：{}", core, e.getMessage());
        }
        if (cache.size() >= MAX_CACHE_SIZE) cache.clear();
        cache.put(cacheKey, new CachedRef(ref, System.currentTimeMillis(), ttl));
        return ref;
    }

    private CharacterReference fetchCharacterRef(Wiki wiki, String core) throws Exception {
        String base = wiki.base();
        long deadline = System.currentTimeMillis() + LOOKUP_BUDGET_MS;
        String target = core + "语音";
        for (String title : searchTitles(base, target, 10, deadline)) {
            if (timeLeft(deadline) < 300) break;
            if (target.equals(title) || target.equals(title.replace(' ', '_'))) {
                List<String> lines = extractPureLines(fetchWikitext(base, title, deadline));
                if (!lines.isEmpty()) return buildRef(wiki, title, canonicalFromPage(title, core), lines);
            }
        }
        // 同音错字容错：仅限短角色名（2–6 字）且候选标题与输入极接近（编辑距离 ≤1），
        // 避免普通主题词（如「下雨」搜到正文提到下雨的「班尼特」、「晚安」搜到「恩肖」）被误判成角色并强塞台词。
        if (core.length() < 2 || core.length() > 6) return null;
        int tried = 0;
        for (String title : searchTitles(base, core, 8, deadline)) {
            if (tried >= 2 || timeLeft(deadline) < 500) break;
            if (!isPlainCharacterTitle(title) || !isNearCharacterName(core, title)) continue;
            tried++;
            String candidate = title + "语音";
            List<String> lines = extractPureLines(fetchWikitext(base, candidate, deadline));
            if (lines.size() >= 5) return buildRef(wiki, candidate, canonicalFromPage(candidate, title), lines);
        }
        return null;
    }

    private static long timeLeft(long deadlineMs) {
        return deadlineMs - System.currentTimeMillis();
    }

    private static String canonicalFromPage(String pageTitle, String fallback) {
        if (pageTitle != null && pageTitle.endsWith("语音") && pageTitle.length() > 2) {
            return pageTitle.substring(0, pageTitle.length() - 2).trim().replace('_', ' ');
        }
        return fallback;
    }

    /**
     * 候选词条名与用户输入的角色名容错距离校验：要求极小编辑距离（同音/形近单字错字），
     * 纯子串包含或长距离模糊匹配一律拒绝（防止普通词义主题劫持到无关角色）。
     */
    static boolean isNearCharacterName(String core, String candidate) {
        if (core == null || candidate == null) return false;
        String a = core.trim(), b = candidate.trim();
        int minLen = Math.min(a.length(), b.length());
        if (minLen < 2) return false;
        if (Math.abs(a.length() - b.length()) > 1) return false;
        return editDistance(a, b) <= 1;
    }

    static int editDistance(String a, String b) {
        int m = a.length(), n = b.length();
        int[] prev = new int[n + 1], cur = new int[n + 1];
        for (int j = 0; j <= n; j++) prev[j] = j;
        for (int i = 1; i <= m; i++) {
            cur[0] = i;
            for (int j = 1; j <= n; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev; prev = cur; cur = tmp;
        }
        return prev[n];
    }

    private CharacterReference buildRef(Wiki wiki, String pageTitle, String canonicalName, List<String> pureLines) {
        List<String> dedup = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String s : pureLines) {
            if (s != null && !s.isBlank() && seen.add(DailyLibrarySeeder.normText(s))) dedup.add(s.trim());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("角色规范名：").append(canonicalName).append('\n');
        sb.append("所属作品：").append(wiki.workLabel()).append("（来源：BWIKI「").append(pageTitle).append("」中文语音页）\n");
        sb.append("以下是该角色真实原台词白名单，每条 text 必须完整、逐字取自以下某一行（不要只截取半句）：\n");
        int added = 0;
        for (String line : dedup) {
            if (added >= MAX_LINES || sb.length() + line.length() > MAX_BLOCK_CHARS) break;
            added++;
            sb.append(added).append(". ").append(line).append('\n');
        }
        return new CharacterReference(wiki.categoryCode(), wiki.workLabel(), canonicalName, pageTitle, dedup, sb.toString().trim());
    }

    private static String normalizeTheme(String theme) {
        String t = cleanTheme(theme);
        if (t.isEmpty() || "无".equals(t) || t.length() > MAX_THEME_LEN) return "";
        if (t.chars().anyMatch(ch -> Character.isWhitespace(ch) || "，,、/｜|".indexOf(ch) >= 0)) return "";
        return t;
    }

    private List<String> searchTitles(String base, String query, int limit, long deadlineMs) throws Exception {
        String url = base + "/api.php?action=query&list=search&format=json&formatversion=2&srlimit=" + limit + "&srsearch="
                + URLEncoder.encode(query, StandardCharsets.UTF_8);
        JsonNode arr = getJson(url, deadlineMs).path("query").path("search");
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

    private String fetchWikitext(String base, String page, long deadlineMs) throws Exception {
        String url = base + "/api.php?action=parse&prop=wikitext&format=json&formatversion=2&page="
                + URLEncoder.encode(page, StandardCharsets.UTF_8);
        return getJson(url, deadlineMs).path("parse").path("wikitext").asText("");
    }

    private JsonNode getJson(String url, long deadlineMs) throws Exception {
        long remain = timeLeft(deadlineMs);
        if (remain < 200) throw new IllegalStateException("角色参考检索超出时间预算");
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(Math.min(SINGLE_HTTP_TIMEOUT_MS, remain)))
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36")
                .header("Accept", "application/json")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        return objectMapper.readTree(resp.body());
    }

    /** 抽取纯中文原句列表（按语音类型出现顺序，去空白与模板标记）。 */
    static List<String> extractPureLines(String wikitext) {
        List<String> out = new ArrayList<>();
        if (wikitext == null || wikitext.isBlank()) return out;
        for (String raw : wikitext.split("\\r?\\n")) {
            Matcher cm = CONTENT_LINE.matcher(raw.trim());
            if (cm.matches()) {
                String content = clean(cm.group(1));
                if (!content.isEmpty()) out.add(content);
            }
        }
        return out;
    }

    /** 从角色语音页 wikitext 中按「语音类型 / 语音内容」成对抽取中文台词（保留类型标签，供测试与诊断）。 */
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
