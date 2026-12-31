package com.kaoyan.studio.modules.daily;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.File;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 每日一句原台词参考检索（角色白名单 + 主题原句池）。
 * 职责边界：
 * 1. 清洗用户输入的主题（去掉 Markdown 加粗/行内代码/外层书名号引号等噪声）；
 * 2. 原神走 BWIKI「角色语音」页（含同音错字容错与防普通主题劫持闸门）；
 *    王者荣耀走腾讯官方世界观站「语音鉴赏」接口（heroList.json + herovoice/{id}.json），无第三方 WAF；
 * 3. 非角色主题词（如「下雨」「坚持自律」）按关键词检索官方原句构建多角色参考池，避免纯靠模型记忆盲写；
 * 4. 抽取纯净原句列表与真实角色归属，供后端做「分类自动对齐」「逐字白名单校验」「本地参考池兜底补足」；
 * 5. 检索失败/超时严格受总预算约束并返回 null 降级，绝不无限阻塞。
 */
@Component
public class QuoteReferenceResolver {
    private static final Logger LOG = LoggerFactory.getLogger(QuoteReferenceResolver.class);

    private record Wiki(String base, String workLabel, String categoryCode) {}

    private static final Map<String, Wiki> WIKIS = new LinkedHashMap<>();
    static {
        WIKIS.put("yuanshen", new Wiki("https://wiki.biligame.com/ys", "原神", "yuanshen"));
    }

    private static final Map<String, String> WORK_LABELS = new LinkedHashMap<>();
    static {
        WORK_LABELS.put("yuanshen", "原神");
        WORK_LABELS.put("wangzhe", "王者荣耀");
    }

    private static final String WZ_HERO_LIST_URL = "https://pvp.qq.com/zlkdatasys/yuzhouzhan/list/heroList.json";
    private static final String WZ_HERO_VOICE_URL = "https://pvp.qq.com/zlkdatasys/yuzhouzhan/herovoice/";
    private static final long WZ_POOL_TTL_MS = 12L * 60 * 60 * 1000;
    private static final long WZ_POOL_ERR_TTL_MS = 30L * 1000;
    private static final long WZ_POOL_BUILD_BUDGET_MS = 12000L;

    /** 原神本地语音语料：原句属于不随时间变化的事实，磁盘语料永久可作缓存兜底，仅每周后台增量刷新补充新角色。 */
    private static final long YS_CORPUS_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;
    private static final long YS_CORPUS_RETRY_INTERVAL_MS = 20L * 60 * 1000;
    private static final int YS_CORPUS_BATCH_SIZE = 5;

    private static final int MAX_THEME_LEN = 40;
    private static final int MAX_LINES = 90;
    private static final int MAX_BLOCK_CHARS = 7000;
    private static final int MAX_THEME_POOL_ENTRIES = 60;
    private static final int MAX_THEME_POOL_PER_CHAR = 12;
    private static final long CACHE_TTL_MS = 6L * 60 * 60 * 1000;
    private static final long MISS_TTL_MS = 10L * 60 * 1000;
    private static final long ERR_TTL_MS = 30L * 1000;
    private static final long THEME_POOL_TTL_MS = 30L * 60 * 1000;
    private static final int MAX_CACHE_SIZE = 2000;
    /** 角色语音检索总时间预算（同步调用，防拖慢提交响应）。 */
    private static final long LOOKUP_BUDGET_MS = 6500L;
    /** 非角色主题原句池检索总预算。 */
    private static final long THEME_POOL_BUDGET_MS = 6500L;
    private static final long SINGLE_HTTP_TIMEOUT_MS = 6000L;

    private static final Pattern TYPE_LINE = Pattern.compile("^\\|\\s*语音类型\\s*=\\s*(.+)$");
    private static final Pattern CONTENT_LINE = Pattern.compile("^\\|\\s*语音内容\\s*=\\s*(.+)$");
    private static final Pattern WIKI_LINK = Pattern.compile("\\[\\[(?:[^\\]|]*\\|)?([^\\]]+)\\]\\]");
    private static final Pattern BR_TAG = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern SIMPLE_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern TEMPLATE_CALL = Pattern.compile("\\{\\{[^{}]*\\}\\}");
    /** 官方语音文本尾部常见的出处注释（如「（改编自李白《将进酒·君不见》）」），剥离后保留纯台词原句。 */
    private static final Pattern TAIL_SOURCE_NOTE = Pattern.compile("（\\s*(?:选自|改编自|出自|化用自|灵感源于|化用)[^（）]*）\\s*$");

    /** 一条已核实角色原台词参考：lines 为纯净正文，promptBlock 供注入模型。 */
    public record CharacterReference(String categoryCode, String workLabel, String canonicalName,
                                     String pageTitle, List<String> lines, String promptBlock, String sourceLabel) {
        public CharacterReference(String categoryCode, String workLabel, String canonicalName,
                                  String pageTitle, List<String> lines, String promptBlock) {
            this(categoryCode, workLabel, canonicalName, pageTitle, lines, promptBlock,
                    workLabel + " BWIKI · " + pageTitle + "（" + lines.size() + " 句）");
        }
    }

    /** 主题参考池中的一句真实台词及其逐行归属角色与作品。 */
    public record ThemeLine(String text, String characterName, String source) {}

    /** 非角色主题词检索到的真实原台词池（跨多个角色/作者，逐行标注真实角色）。 */
    public record ThemeReference(String categoryCode, String workLabel, String theme,
                                 List<ThemeLine> entries, String promptBlock, String sourceLabel) {}

    private record CachedRef(Object ref, long at, long ttlMs) {}

    record WzHero(String id, String name, String defaultSkinName, List<String> defaultLines) {}

    private record WzPoolSnapshot(List<WzHero> heroes, long at, long ttlMs) {}

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, CachedRef> cache = new ConcurrentHashMap<>();
    private final Map<String, CachedRef> staleRefs = new ConcurrentHashMap<>();
    private final Object wzPoolLock = new Object();
    private volatile WzPoolSnapshot wzPoolCache;
    private final ExecutorService fetchExecutor = Executors.newFixedThreadPool(12, r -> {
        Thread t = new Thread(r, "quote-wz-fetch");
        t.setDaemon(true);
        return t;
    });

    @Value("${kaoyan.data-dir:data}")
    private String dataDir;

    private volatile List<CharacterReference> ysCorpus = List.of();
    private final Object ysCorpusLock = new Object();
    private final AtomicBoolean ysCorpusBuilding = new AtomicBoolean(false);
    private volatile long lastYsCorpusAttemptAt = 0L;
    private final ExecutorService ysCorpusExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "quote-ys-corpus-refresh");
        t.setDaemon(true);
        return t;
    });

    @jakarta.annotation.PostConstruct
    void initOnStartup() {
        try {
            loadYsCorpus();
        } catch (Exception e) {
            LOG.warn("启动加载本地原神语音语料失败（不影响主流程）：{}", e.getMessage());
        }
    }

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

    /** 跨已登记作品查找单一角色原台词参考。 */
    public CharacterReference lookupCharacter(String theme) {
        return lookupCharacter(theme, "");
    }

    /**
     * 查找单一角色原台词参考：preferredCatCode 对应作品优先（命中所选分类同作品角色时不跨作品误判），
     * 王者荣耀优先走官方英雄列表精确/近名匹配，再查原神语音页。
     */
    /** 仅精确角色名匹配（跨作品按偏好分类优先排序），不做编辑距离模糊匹配，供主题/角色分流第一层使用。 */
    public CharacterReference lookupCharacterExact(String theme, String preferredCatCode) {
        String core = normalizeTheme(theme);
        if (core.isEmpty()) return null;
        for (String code : workLookupOrder(preferredCatCode)) {
            if ("wangzhe".equals(code)) {
                CharacterReference ref = lookupWzHero(core, true);
                if (ref != null) return ref;
            } else {
                Wiki wiki = WIKIS.get(code);
                if (wiki != null) {
                    for (CharacterReference c : loadYsCorpus()) {
                        if (c.canonicalName().equals(core)) return c;
                    }
                    CharacterReference ref = lookupInWikiExactOnly(wiki, core);
                    if (ref != null) return ref;
                }
            }
        }
        return null;
    }

    public CharacterReference lookupCharacter(String theme, String preferredCatCode) {
        return lookupCharacter(theme, preferredCatCode, true);
    }

    /**
     * 只查本地已缓存参考资料（原神磁盘语料 + 王者官方缓存），不发起任何网络请求。
     * 供批量核对把「该角色真实原台词」注入模型，避免只靠模型记忆误杀新角色。
     */
    public CharacterReference lookupLocalCharacter(String name, String preferredCatCode) {
        String core = normalizeTheme(name);
        if (core.isEmpty()) return null;
        for (String code : workLookupOrder(preferredCatCode)) {
            if ("wangzhe".equals(code)) {
                try {
                    CharacterReference ref = lookupWzHero(core, true);
                    if (ref != null) return ref;
                } catch (Exception ignored) { /* 缓存不可用时继续试其它作品 */ }
            } else if (WIKIS.containsKey(code)) {
                for (CharacterReference c : loadYsCorpus()) {
                    if (c.canonicalName().equals(core) || isNearCharacterName(core, c.canonicalName())) return c;
                }
            }
        }
        return null;
    }

    /** 本地语料已知角色名（去重、按名称排序），供核对时告知模型「官方角色名册」。 */
    public List<String> localCharacterNames() {
        Set<String> names = new HashSet<>();
        for (CharacterReference c : loadYsCorpus()) {
            if (c.canonicalName() != null && !c.canonicalName().isBlank()) names.add(c.canonicalName());
        }
        List<String> out = new ArrayList<>(names);
        out.sort(String::compareTo);
        return out;
    }

    public CharacterReference lookupCharacter(String theme, String preferredCatCode, boolean allowFuzzy) {
        CharacterReference exact = lookupCharacterExact(theme, preferredCatCode);
        if (exact != null || !allowFuzzy) return exact;
        String core = normalizeTheme(theme);
        if (core.length() < 2 || core.length() > 6) return null;
        for (String code : workLookupOrder(preferredCatCode)) {
            if ("wangzhe".equals(code)) {
                CharacterReference ref = lookupWzHero(core, false);
                if (ref != null) return ref;
            } else {
                Wiki wiki = WIKIS.get(code);
                if (wiki != null) {
                    for (CharacterReference c : loadYsCorpus()) {
                        if (isNearCharacterName(core, c.canonicalName())) return c;
                    }
                    CharacterReference ref = lookupInWiki(wiki, core);
                    if (ref != null) return ref;
                }
            }
        }
        return null;
    }

    private List<String> workLookupOrder(String preferredCatCode) {
        String pref = preferredCatCode == null ? "" : preferredCatCode.trim();
        List<String> order = new ArrayList<>();
        if (WORK_LABELS.containsKey(pref)) order.add(pref);
        for (String code : WORK_LABELS.keySet()) if (!order.contains(code)) order.add(code);
        return order;
    }

    private CharacterReference lookupInWikiExactOnly(Wiki wiki, String core) {
        String cacheKey = "EXACT_ONLY|" + wiki.base() + "|" + core;
        CachedRef hit = cache.get(cacheKey);
        if (hit != null && System.currentTimeMillis() - hit.at() < CACHE_TTL_MS) return (CharacterReference) hit.ref();
        CharacterReference result = null;
        try {
            String target = core + "语音";
            for (String title : searchTitles(wiki.base(), target, 6, System.currentTimeMillis() + 4000)) {
                if (target.equals(title) || target.equals(title.replace(' ', '_'))) {
                    List<String> lines = extractPureLines(fetchWikitext(wiki.base(), title, System.currentTimeMillis() + 4000));
                    if (!lines.isEmpty()) {
                        result = buildRef(wiki, title, canonicalFromPage(title, core), lines);
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
            // 精确页查询失败时静默回退，由主题池或上层容错继续处理
        }
        cache.put(cacheKey, new CachedRef(result, System.currentTimeMillis(), result != null ? CACHE_TTL_MS : MISS_TTL_MS));
        return result;
    }

    public String referenceBlock(String catCode, String theme) {
        String cat = catCode == null ? "" : catCode.trim();
        if (!WORK_LABELS.containsKey(cat)) return "无";
        String core = normalizeTheme(theme);
        if (core.isEmpty()) return "无";
        CharacterReference ref;
        if ("wangzhe".equals(cat)) {
            ref = lookupWzHero(core, false);
        } else {
            ref = lookupInWiki(WIKIS.get("yuanshen"), core);
        }
        return ref == null ? "无" : ref.promptBlock();
    }

    public String detectWorkCategory(String theme) {
        CharacterReference ref = lookupCharacterExact(theme, "");
        return ref == null ? "" : ref.categoryCode();
    }

    public String workLabel(String catCode) {
        String label = WORK_LABELS.get(catCode == null ? "" : catCode.trim());
        return label == null ? "" : label;
    }

    private CharacterReference lookupInWiki(Wiki wiki, String core) {
        String cacheKey = wiki.base() + "|" + core;
        CachedRef hit = cache.get(cacheKey);
        if (hit != null) {
            if (System.currentTimeMillis() - hit.at() < hit.ttlMs()) return (CharacterReference) hit.ref();
        }
        CharacterReference ref = null;
        long ttl = MISS_TTL_MS;
        try {
            ref = fetchCharacterRef(wiki, core);
            if (ref != null) {
                staleRefs.put(cacheKey, new CachedRef(ref, System.currentTimeMillis(), CACHE_TTL_MS));
            }
        } catch (Exception e) {
            ttl = ERR_TTL_MS;
            LOG.warn("每日一句角色语音参考检索临时异常（30 秒后可重试，theme={}）：{}", core, e.getMessage());
        }
        if (ref == null) {
            // stale-if-error：网络/WAF 临时失败或短时未命中时优先复用历史成功缓存的原台词，绝不退回模型瞎编
            CachedRef stale = staleRefs.get(cacheKey);
            if (stale != null && stale.ref() != null) return (CharacterReference) stale.ref();
            putCache(cacheKey, null, ttl);
        } else {
            putCache(cacheKey, ref, ttl);
        }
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

    /** 王者荣耀官方英雄语音查找：官方英雄表只含真实英雄名，单字错字容错不会把普通词义劫持到无关角色。 */
    private CharacterReference lookupWzHero(String core, boolean strictExactOnly) {
        List<WzHero> heroes = loadWzPool();
        if (heroes.isEmpty()) return null;
        for (WzHero h : heroes) {
            if (h.name().equals(core) && h.defaultLines().size() >= 5) {
                return buildWzCharacterRef(h);
            }
        }
        if (strictExactOnly || core.length() < 2 || core.length() > 5) return null;
        WzHero best = null;
        for (WzHero h : heroes) {
            if (!isNearCharacterName(core, h.name()) || h.defaultLines().size() < 10) continue;
            if (best == null || h.name().length() < best.name().length()) best = h;
        }
        return best == null ? null : buildWzCharacterRef(best);
    }

    private CharacterReference buildWzCharacterRef(WzHero h) {
        String pageTitle = h.name() + " · " + (h.defaultSkinName().isEmpty() ? "原皮" : h.defaultSkinName());
        List<String> dedup = dedupKeepOrder(h.defaultLines());
        StringBuilder sb = new StringBuilder();
        sb.append("角色规范名：").append(h.name()).append('\n');
        sb.append("所属作品：王者荣耀（来源：王者荣耀官网语音鉴赏「").append(pageTitle).append("」）\n");
        sb.append("以下是该英雄官方原台词白名单，每条 text 必须完整、逐字取自以下某一行（不要只截取半句）：\n");
        int added = 0;
        for (String line : dedup) {
            if (added >= MAX_LINES || sb.length() + line.length() > MAX_BLOCK_CHARS) break;
            added++;
            sb.append(added).append(". ").append(line).append('\n');
        }
        return new CharacterReference("wangzhe", "王者荣耀", h.name(), pageTitle, dedup, sb.toString().trim(),
                "王者荣耀官网语音鉴赏 · " + pageTitle + "（" + dedup.size() + " 句）");
    }

    /**
     * 非角色主题原句池：从目标作品真实语音文本中检索含主题/关键词的原句，逐行绑定真实角色与作品。
     * 未配置检索源、未命中或检索异常时返回 null（调用方降级纯模型生成），不抛异常拖垮流程。
     */
    public ThemeReference lookupThemePool(String theme, String categoryCode) {
        String t = cleanTheme(theme);
        if (t.isEmpty() || t.length() > 20) return null;
        String cat = categoryCode == null ? "" : categoryCode.trim();
        String workLabel = WORK_LABELS.get(cat);
        if (workLabel == null) return null;
        String cacheKey = "THEME_POOL|" + cat + "|" + t;
        CachedRef hit = cache.get(cacheKey);
        if (hit != null) {
            if (System.currentTimeMillis() - hit.at() < hit.ttlMs()) return (ThemeReference) hit.ref();
            cache.remove(cacheKey, hit);
        }
        if ("yuanshen".equals(cat)) {
            List<CharacterReference> corpus = loadYsCorpus();
            if (corpus.size() >= 20) {
                List<String> keywords = themeKeywords(t);
                List<ScoredLine> matched = new ArrayList<>();
                for (CharacterReference c : corpus) {
                    for (String line : c.lines()) {
                        int score = scoreLineForTheme(line, t, keywords);
                        if (score > 0) matched.add(new ScoredLine(line, c.canonicalName(), c.workLabel(), score));
                    }
                }
                ThemeReference localRef = buildThemeReference(cat, workLabel, t, matched,
                        "原神 BWIKI 角色语音库 · 主题「" + t + "」关键词检索");
                if (localRef != null) {
                    cache.put(cacheKey, new CachedRef(localRef, System.currentTimeMillis(), THEME_POOL_TTL_MS));
                }
                return localRef;
            }
        }
        ThemeReference ref = null;
        long ttl = THEME_POOL_TTL_MS;
        try {
            ref = "wangzhe".equals(cat) ? fetchWzThemePool(t, cat, workLabel) : fetchYsThemePool(t, cat, workLabel);
        } catch (Exception e) {
            ttl = ERR_TTL_MS;
            LOG.warn("每日一句主题原句池检索临时异常（30 秒后可重试，theme={}）：{}", t, e.getMessage());
        }
        if (ref == null || ref.entries().isEmpty()) {
            ref = null;
            CachedRef stale = staleRefs.get(cacheKey);
            if (stale != null && stale.ref() != null) {
                ref = (ThemeReference) stale.ref();
                putCache(cacheKey, ref, THEME_POOL_TTL_MS);
                return ref;
            }
            ttl = MISS_TTL_MS;
        } else {
            staleRefs.put(cacheKey, new CachedRef(ref, System.currentTimeMillis(), THEME_POOL_TTL_MS));
        }
        putCache(cacheKey, ref, ttl);
        return ref;
    }

    private ThemeReference fetchWzThemePool(String theme, String cat, String workLabel) {
        List<WzHero> heroes = loadWzPool();
        if (heroes.isEmpty()) return null;
        List<String> keywords = themeKeywords(theme);
        List<ScoredLine> matched = new ArrayList<>();
        for (WzHero h : heroes) {
            for (String line : h.defaultLines()) {
                int score = scoreLineForTheme(line, theme, keywords);
                if (score > 0) matched.add(new ScoredLine(line, h.name(), workLabel, score));
            }
        }
        return buildThemeReference(cat, workLabel, theme, matched,
                "王者荣耀官网语音鉴赏 · 主题「" + theme + "」原句检索");
    }

    private ThemeReference fetchYsThemePool(String theme, String cat, String workLabel) throws Exception {
        Wiki wiki = WIKIS.get("yuanshen");
        String base = wiki.base();
        long deadline = System.currentTimeMillis() + THEME_POOL_BUDGET_MS;
        // insource:"语音内容" 限定只搜语音模板正文字段，避开正文顺带提到该词的非台词段落
        String safeQuery = theme.replace("\"", " ").replace(":", " ").replaceAll("\\s+", " ").trim();
        if (safeQuery.length() > 10) safeQuery = safeQuery.substring(0, 10);
        List<String> titles = searchTitles(base, safeQuery + " insource:\"语音内容\"", 14, deadline);
        List<String> voicePages = new ArrayList<>();
        for (String title : titles) {
            if (title == null) continue;
            String cleanTitle = title.replace('_', ' ').trim();
            if (!cleanTitle.endsWith("语音") || cleanTitle.length() > 10) continue;
            if (cleanTitle.startsWith("旧版") || cleanTitle.contains("旧语音") || cleanTitle.contains("/") || cleanTitle.contains("：")) continue;
            if (!voicePages.contains(cleanTitle)) voicePages.add(cleanTitle);
            if (voicePages.size() >= 8) break;
        }
        if (voicePages.isEmpty()) return null;
        // 一次 action=query&prop=revisions 批量拉取全部候选页源码，把请求数压到「1 次搜索 + 1 次批量内容」共 2 次，
        // 避免连续 8 次 action=parse 密集请求触发 EdgeOne 567 限流。
        Map<String, String> wikitexts = new LinkedHashMap<>();
        try {
            Thread.sleep(350);
            wikitexts.putAll(fetchBatchWikitexts(base, voicePages, deadline));
        } catch (Exception e) {
            LOG.warn("主题原句池批量抓取异常，降级慢速单页抓取：{}", e.getMessage());
        }
        if (wikitexts.isEmpty()) {
            for (String pageTitle : voicePages.subList(0, Math.min(3, voicePages.size()))) {
                if (timeLeft(deadline) < 700) break;
                try {
                    Thread.sleep(600);
                    wikitexts.put(pageTitle, fetchWikitext(base, pageTitle, deadline));
                } catch (Exception e) {
                    LOG.warn("主题原句池单页抓取跳过 {}：{}", pageTitle, e.getMessage());
                }
            }
        }

        List<String> keywords = themeKeywords(theme);
        List<ScoredLine> matched = new ArrayList<>();
        for (Map.Entry<String, String> en : wikitexts.entrySet()) {
            String pageTitle = en.getKey();
            String charName = canonicalFromPage(pageTitle, pageTitle);
            for (String line : extractPureLines(en.getValue())) {
                int score = scoreLineForTheme(line, theme, keywords);
                if (score > 0) matched.add(new ScoredLine(line, charName, workLabel, score));
            }
        }
        return buildThemeReference(cat, workLabel, theme, matched,
                "原神 BWIKI 语音关键词检索 · 主题「" + theme + "」");
    }

    /** MediaWiki 批量获取多页 wikitext（formatversion=2）：pageTitle -> 原始 wikitext。 */
    private Map<String, String> fetchBatchWikitexts(String base, List<String> titles, long deadlineMs) throws Exception {
        String joined = String.join("|", titles);
        String url = base + "/api.php?action=query&prop=revisions&rvprop=content&rvslots=main&format=json&formatversion=2&titles="
                + URLEncoder.encode(joined, StandardCharsets.UTF_8);
        JsonNode pages = getJson(url, deadlineMs).path("query").path("pages");
        Map<String, String> out = new LinkedHashMap<>();
        if (pages.isArray()) {
            for (JsonNode p : pages) {
                String title = p.path("title").asText("").trim();
                JsonNode rev = p.path("revisions").path(0);
                String wt = rev.path("slots").path("main").path("content").asText("");
                if (wt.isEmpty()) wt = rev.path("content").asText("");
                if (!title.isEmpty() && !wt.isEmpty()) out.put(title, wt);
            }
        }
        return out;
    }

    private record ScoredLine(String text, String character, String source, int score) {}

    private ThemeReference buildThemeReference(String cat, String workLabel, String theme,
                                               List<ScoredLine> matched, String sourceDesc) {
        matched.sort((a, b) -> Integer.compare(b.score(), a.score()));
        List<ThemeLine> entries = new ArrayList<>();
        Set<String> seenNorm = new HashSet<>();
        Map<String, Integer> perChar = new HashMap<>();
        // 两轮选取：第一轮优先不同角色各出佳句，第二轮放宽单角色上限补足
        for (int pass = 0; pass < 2 && entries.size() < MAX_THEME_POOL_ENTRIES; pass++) {
            for (ScoredLine m : matched) {
                if (entries.size() >= MAX_THEME_POOL_ENTRIES) break;
                if (m.text().length() < 6 || m.text().length() > 100) continue;
                String nh = DailyLibrarySeeder.normText(m.text());
                if (seenNorm.contains(nh)) continue;
                int used = perChar.getOrDefault(m.character(), 0);
                if (pass == 0 && used >= 2) continue;
                if (used >= MAX_THEME_POOL_PER_CHAR) continue;
                seenNorm.add(nh);
                perChar.put(m.character(), used + 1);
                entries.add(new ThemeLine(m.text().trim(), m.character(), m.source()));
            }
        }
        if (entries.size() < 2) return null;
        StringBuilder sb = new StringBuilder();
        sb.append("主题参考台词池（所属作品：").append(workLabel).append("；来源：").append(sourceDesc).append("）\n");
        sb.append("以下每行格式为「序号. 角色名｜真实原台词」，均是从作品语音资料中检索出的真实原句，且与本次主题「")
                .append(theme).append("」相关。\n");
        sb.append("本次各条的 text 必须完整、逐字照抄该行「｜」后的原台词（不改写、不截断），character 填该行「｜」前的角色名，source 填「")
                .append(workLabel).append("」：\n");
        int i = 1;
        int chars = 0;
        for (ThemeLine e : entries) {
            String row = i + ". " + e.characterName() + "｜" + e.text() + "\n";
            if (chars + row.length() > MAX_BLOCK_CHARS) break;
            sb.append(row);
            chars += row.length();
            i++;
        }
        List<ThemeLine> cappedEntries = entries.subList(0, i - 1);
        long distinctChars = cappedEntries.stream().map(ThemeLine::characterName).distinct().count();
        return new ThemeReference(cat, workLabel, theme, cappedEntries, sb.toString().trim(),
                sourceDesc + "（" + distinctChars + " 位角色 / " + cappedEntries.size() + " 句原台词）");
    }

    /**
     * 提取主题匹配关键词：短主题原样匹配；无空格的长主题词（如「坚持自律」）除整词外补充 2 字分词片段，
     * 兼顾原句整词命中与组合主题（「坚持」「自律」分别出现在不同英雄台词里）的召回。
     */
    static List<String> themeKeywords(String theme) {
        List<String> out = new ArrayList<>();
        String t = theme == null ? "" : theme.trim();
        if (t.isEmpty()) return out;
        out.add(t);
        String[] tokens = t.split("[\\s，,、/｜|。；;：:]+");
        List<String> atoms = new ArrayList<>();
        for (String tok : tokens) {
            if (tok.isBlank()) continue;
            if (tok.length() <= 2) {
                if (!out.contains(tok)) atoms.add(tok);
            } else {
                for (int i = 0; i + 2 <= tok.length(); i += 2) {
                    String pair = tok.substring(i, i + 2);
                    if (!atoms.contains(pair)) atoms.add(pair);
                }
                if (tok.length() % 2 == 1 && tok.length() >= 5) {
                    String tail = tok.substring(tok.length() - 2);
                    if (!atoms.contains(tail)) atoms.add(tail);
                }
            }
        }
        for (String a : atoms) if (!out.contains(a)) out.add(a);
        return out;
    }

    static int scoreLineForTheme(String line, String theme, List<String> keywords) {
        if (line == null || line.isBlank()) return 0;
        int score = 0;
        if (theme != null && theme.length() >= 1 && line.contains(theme)) score += 100;
        int kwHits = 0;
        for (String kw : keywords) {
            if (kw.length() >= 1 && line.contains(kw)) kwHits++;
        }
        if (score == 0 && kwHits == 0) return 0;
        score += kwHits * 10;
        if (line.length() >= 10 && line.length() <= 85) score += 5;
        return score;
    }

    private List<WzHero> loadWzPool() {
        WzPoolSnapshot snap = wzPoolCache;
        long now = System.currentTimeMillis();
        if (snap != null && now - snap.at() < snap.ttlMs()) return snap.heroes();
        synchronized (wzPoolLock) {
            snap = wzPoolCache;
            if (snap != null && System.currentTimeMillis() - snap.at() < snap.ttlMs()) return snap.heroes();
            try {
                List<WzHero> built = fetchAllWzHeroes();
                wzPoolCache = new WzPoolSnapshot(built, System.currentTimeMillis(), WZ_POOL_TTL_MS);
                LOG.info("王者荣耀官方英雄语音索引加载完成：{} 位英雄，共 {} 句原皮语音", built.size(),
                        built.stream().mapToInt(h -> h.defaultLines().size()).sum());
                return built;
            } catch (Exception e) {
                LOG.warn("王者荣耀官方英雄语音索引加载失败（30 秒后可重试）：{}", e.getMessage());
                wzPoolCache = new WzPoolSnapshot(List.of(), System.currentTimeMillis(), WZ_POOL_ERR_TTL_MS);
                return List.of();
            }
        }
    }

    private List<WzHero> fetchAllWzHeroes() throws Exception {
        String hlBody = fetchBody(WZ_HERO_LIST_URL, 6000);
        JsonNode arr = objectMapper.readTree(hlBody).path("yzzyxs_4880");
        if (!arr.isArray() || arr.isEmpty()) throw new IllegalStateException("heroList.json 结构异常");
        List<String[]> basics = new ArrayList<>();
        for (JsonNode n : arr) {
            String id = n.path("yzzyxi_2602").asText("").trim();
            String name = n.path("yzzyxm_4588").asText("").trim();
            if (!id.isEmpty() && !name.isEmpty()) basics.add(new String[]{id, name});
        }
        List<CompletableFuture<WzHero>> futures = new ArrayList<>();
        for (String[] b : basics) {
            String id = b[0], name = b[1];
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    String body = fetchBody(WZ_HERO_VOICE_URL + id + ".json", 4500);
                    return parseWzHeroVoice(id, name, body);
                } catch (Exception e) {
                    return new WzHero(id, name, "", List.of());
                }
            }, fetchExecutor));
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(WZ_POOL_BUILD_BUDGET_MS, TimeUnit.MILLISECONDS);
        List<WzHero> out = new ArrayList<>();
        for (CompletableFuture<WzHero> f : futures) {
            WzHero h = f.getNow(null);
            if (h != null && !h.defaultLines().isEmpty()) out.add(h);
        }
        if (out.size() < 10) throw new IllegalStateException("王者荣耀语音索引有效英雄过少：" + out.size());
        return out;
    }

    /** 解析官方 herovoice JSON：取默认皮肤（数组首项）语音列表，剥离尾部出处注释，输出纯原句。 */
    static QuoteReferenceResolver.WzHero parseWzHeroVoice(String id, String name, String jsonBody) throws Exception {
        if (jsonBody == null || jsonBody.isBlank()) return new WzHero(id, name, "", List.of());
        ObjectMapper om = new ObjectMapper();
        JsonNode skins = om.readTree(jsonBody).path("dqpfyy_5403");
        if (!skins.isArray() || skins.isEmpty()) return new WzHero(id, name, "", List.of());
        JsonNode skin0 = skins.get(0);
        String skinName = skin0.path("pfmczt_7754").asText("").trim();
        List<String> lines = new ArrayList<>();
        JsonNode groups = skin0.path("yylbzt_9132");
        if (groups.isArray()) {
            for (JsonNode g : groups) {
                String raw = g.path("yywbzt_1517").asText("");
                String cleaned = cleanWzLine(raw);
                if (!cleaned.isEmpty()) lines.add(cleaned);
            }
        }
        return new WzHero(id, name, skinName, dedupKeepOrder(lines));
    }

    static String cleanWzLine(String raw) {
        if (raw == null) return "";
        String v = raw.replaceAll("(?i)<br\\s*/?>", "");
        v = SIMPLE_TAG.matcher(v).replaceAll("");
        v = TAIL_SOURCE_NOTE.matcher(v.trim()).replaceAll("");
        return v.replaceAll("\\s+", " ").trim();
    }

    private String fetchBody(String url, int timeoutMs) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36")
                .header("Accept", "application/json, text/plain, */*")
                .GET().build();
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        return new String(resp.body(), StandardCharsets.UTF_8);
    }

    private static List<String> dedupKeepOrder(List<String> lines) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String s : lines) {
            if (s != null && !s.isBlank() && seen.add(DailyLibrarySeeder.normText(s))) out.add(s.trim());
        }
        return out;
    }

    /** 读取原神本地语音语料：内存未加载时读磁盘 JSON；语料为空或文件超 7 天时触发一次后台温和重建（不阻塞当前请求）。 */
    private List<CharacterReference> loadYsCorpus() {
        List<CharacterReference> cur = ysCorpus;
        if (!cur.isEmpty()) {
            if (System.currentTimeMillis() - lastYsCorpusAttemptAt > YS_CORPUS_RETRY_INTERVAL_MS
                    && ysCorpusFile().exists() && System.currentTimeMillis() - ysCorpusFile().lastModified() > YS_CORPUS_MAX_AGE_MS) {
                triggerYsCorpusRefreshAsync();
            }
            return cur;
        }
        synchronized (ysCorpusLock) {
            cur = ysCorpus;
            if (!cur.isEmpty()) return cur;
            File f = ysCorpusFile();
            if (f.exists()) {
                try {
                    JsonNode root = objectMapper.readTree(f);
                    JsonNode pages = root.path("pages");
                    List<CharacterReference> loaded = new ArrayList<>();
                    if (pages.isArray()) {
                        for (JsonNode p : pages) {
                            String pageTitle = p.path("pageTitle").asText("").trim();
                            String canonical = p.path("canonicalName").asText("").trim();
                            List<String> lines = new ArrayList<>();
                            for (JsonNode ln : p.path("lines")) lines.add(ln.asText(""));
                            if (!canonical.isEmpty() && !lines.isEmpty()) {
                                loaded.add(buildRef(WIKIS.get("yuanshen"), pageTitle, canonical, lines));
                            }
                        }
                    }
                    if (loaded.size() >= 20) {
                        ysCorpus = List.copyOf(loaded);
                        if (System.currentTimeMillis() - f.lastModified() > YS_CORPUS_MAX_AGE_MS) {
                            triggerYsCorpusRefreshAsync();
                        }
                        LOG.info("原神本地语音语料已从磁盘加载：{} 个角色", loaded.size());
                        return ysCorpus;
                    }
                } catch (Exception e) {
                    LOG.warn("读取原神语音语料缓存文件失败，准备后台重建：{}", e.getMessage());
                }
            }
            triggerYsCorpusRefreshAsync();
            return ysCorpus;
        }
    }

    private File ysCorpusFile() {
        String base = (dataDir == null || dataDir.isBlank()) ? "data" : dataDir.trim();
        return new File(new File(base, "quote-cache"), "yuanshen-voice-corpus.json");
    }

    void setDataDirForTest(String dir) {
        this.dataDir = dir;
    }

    private void triggerYsCorpusRefreshAsync() {
        if (dataDir == null || dataDir.isBlank()) return;
        long now = System.currentTimeMillis();
        if (now - lastYsCorpusAttemptAt < YS_CORPUS_RETRY_INTERVAL_MS) return;
        if (!ysCorpusBuilding.compareAndSet(false, true)) return;
        lastYsCorpusAttemptAt = now;
        try {
            ysCorpusExecutor.execute(() -> {
                try {
                    buildYsCorpusFromWiki();
                } catch (Exception e) {
                    LOG.warn("原神语音语料后台构建未完成（保留旧语料继续使用）：{}", e.getMessage());
                } finally {
                    ysCorpusBuilding.set(false);
                }
            });
        } catch (Exception e) {
            ysCorpusBuilding.set(false);
            LOG.warn("提交原神语料后台任务失败：{}", e.getMessage());
        }
    }

    /** 后台温和构建：1 次分类搜索拿语音页标题，每 5 页一次批量请求、批间休眠 1.5 秒，避免触发 EdgeOne 限流。 */
    private void buildYsCorpusFromWiki() throws Exception {
        Wiki wiki = WIKIS.get("yuanshen");
        String base = wiki.base();
        List<String> titles = searchTitles(base, "incategory:\"角色语音\"", 500, System.currentTimeMillis() + 12000);
        List<String> voiceTitles = new ArrayList<>();
        for (String title : titles) {
            if (title == null) continue;
            String ct = title.replace('_', ' ').trim();
            if (!ct.endsWith("语音") || ct.length() > 10) continue;
            if (ct.startsWith("旧版") || ct.contains("旧语音") || ct.contains("/") || ct.contains("：") || ct.contains(":")) continue;
            if (!voiceTitles.contains(ct)) voiceTitles.add(ct);
        }
        Map<String, CharacterReference> merged = new LinkedHashMap<>();
        for (CharacterReference c : ysCorpus) merged.put(c.canonicalName(), c);
        int okPagesThisRun = 0;
        for (int i = 0; i < voiceTitles.size(); i += YS_CORPUS_BATCH_SIZE) {
            List<String> batch = voiceTitles.subList(i, Math.min(i + YS_CORPUS_BATCH_SIZE, voiceTitles.size()));
            try {
                Thread.sleep(1500);
                Map<String, String> wts = fetchBatchWikitexts(base, batch, System.currentTimeMillis() + 15000);
                for (Map.Entry<String, String> en : wts.entrySet()) {
                    String pt = en.getKey();
                    if (!pt.endsWith("语音")) continue;
                    String canonical = canonicalFromPage(pt, pt);
                    List<String> lines = extractPureLines(en.getValue());
                    if (!lines.isEmpty()) {
                        merged.put(canonical, buildRef(wiki, pt, canonical, lines));
                        okPagesThisRun++;
                    }
                }
            } catch (Exception e) {
                LOG.warn("原神语料批次抓取跳过 [{}..{}]：{}", i, i + batch.size(), e.getMessage());
            }
        }
        if (merged.size() >= 20 && okPagesThisRun >= 20) {
            ysCorpus = List.copyOf(merged.values());
            saveYsCorpus(ysCorpus);
            LOG.info("原神本地语音语料已更新：{} 个角色，共 {} 句真实原句", ysCorpus.size(),
                    ysCorpus.stream().mapToInt(c -> c.lines().size()).sum());
        }
    }

    private void saveYsCorpus(List<CharacterReference> corpus) {
        try {
            File target = ysCorpusFile();
            File dir = target.getParentFile();
            if (!dir.exists()) dir.mkdirs();
            File tmp = new File(dir, target.getName() + ".tmp");
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("savedAt", System.currentTimeMillis());
            List<Map<String, Object>> pages = new ArrayList<>();
            for (CharacterReference c : corpus) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("pageTitle", c.pageTitle());
                p.put("canonicalName", c.canonicalName());
                p.put("lines", c.lines());
                pages.add(p);
            }
            root.put("pages", pages);
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp, root);
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception moveEx) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            LOG.warn("保存原神语音语料到磁盘失败：{}", e.getMessage());
        }
    }

    private void putCache(String key, Object ref, long ttl) {
        if (cache.size() >= MAX_CACHE_SIZE) cache.clear();
        cache.put(key, new CachedRef(ref, System.currentTimeMillis(), ttl));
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
        List<String> dedup = dedupKeepOrder(pureLines);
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
                .header("Referer", "https://wiki.biligame.com/ys/")
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        return objectMapper.readTree(resp.body());
    }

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
