package com.kaoyan.studio.modules.daily;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.AiServiceProviderHolder;
import com.kaoyan.studio.modules.ai.PromptService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每日一句核心服务：全局共享句库 + 按账号隔离的今日句/换一句记录。
 * 提示词一律从 PromptService 读取并原样作为 system prompt 传入，不在代码里追加隐藏规则。
 */
@Service
public class DailyService {
    private static final Logger LOG = LoggerFactory.getLogger(DailyService.class);
    public static final List<String> PROMPT_SLOTS = List.of("daily_generate", "daily_check", "daily_comment", "daily_parse");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final PromptService promptService;
    private final AiEngine aiEngine;
    private final AiServiceProviderHolder providerHolder;

    private final Map<String, Object> userLocks = new ConcurrentHashMap<>();
    private final Set<Long> checkingLineIds = ConcurrentHashMap.newKeySet();

    public DailyService(JdbcTemplate jdbc, ObjectMapper objectMapper, PromptService promptService,
                        AiEngine aiEngine, AiServiceProviderHolder providerHolder) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.promptService = promptService;
        this.aiEngine = aiEngine;
        this.providerHolder = providerHolder;
    }

    /* ==================== 首页出句 ==================== */

    public Map<String, Object> today(String uid) {
        Map<String, Object> row = latestTodayRow(uid);
        if (row == null) {
            return next(uid, false);
        }
        return payloadOfRow(row, getPrefs(uid), "");
    }

    public Map<String, Object> next(String uid, boolean refresh) {
        Object lock = userLocks.computeIfAbsent(uid, k -> new Object());
        synchronized (lock) {
            if (!refresh) {
                Map<String, Object> exist = latestTodayRow(uid);
                if (exist != null) return payloadOfRow(exist, getPrefs(uid), "");
            }
            Map<String, Object> pref = getPrefs(uid);
            long nextTick = lnum(pref.get("drawTick")) + 1;
            int genEvery = inum(pref.get("genEvery"));
            boolean commentEnabled = Boolean.TRUE.equals(pref.get("commentEnabled"));

            Long chosenLineId = null;
            String fromSource = "library";
            String genError = "";

            // 换一句按「每 N 次」触发 AI 现写：凡有 ai:use 权限即可触发，产物一律写入本人私有句库（不污染公共库）
            if (refresh && genEvery > 0 && nextTick % genEvery == 0 && hasAuthority("ai:use")) {
                Set<Long> enabledCats = personalEnabledCatIds(pref);
                List<Map<String, Object>> genCats = jdbc.queryForList(
                        "SELECT id, label FROM studio_daily_category WHERE enabled=1 AND allow_gen=1 ORDER BY sort_order, id")
                        .stream().filter(c -> enabledCats.isEmpty() || enabledCats.contains(lnum(c.get("id")))).toList();
                if (!genCats.isEmpty()) {
                    int genCursor = inum(pref.get("genCursor"));
                    Map<String, Object> targetCat = genCats.get(Math.floorMod(genCursor, genCats.size()));
                    long catId = lnum(targetCat.get("id"));
                    jdbc.update("UPDATE studio_daily_user_pref SET gen_cursor=? WHERE uid=?", genCursor + 1, uid);
                    AiEngine.ProviderConfig cfg = safeActiveProvider();
                    if (cfg == null) {
                        genError = "未配置可用的 AI 模型密钥，本次改从句库抽取";
                    } else {
                        try {
                            List<Long> ids = generateAndStore(catId, 1, "", cfg, uid);
                            if (!ids.isEmpty()) {
                                chosenLineId = ids.get(0);
                                fromSource = "ai";
                            } else {
                                genError = "AI 本次未给出新的可用原句，已改从句库抽取";
                            }
                        } catch (Exception e) {
                            genError = "AI 生成未成功，已改从句库抽取：" + briefError(e);
                        }
                    }
                } else {
                    genError = "我勾选的分类中没有开启「允许 AI 补句」的分类，本次改从句库抽取";
                }
            }

            if (chosenLineId == null) {
                chosenLineId = pickFromLibrary(uid, nextTick, pref);
            }
            if (chosenLineId == null) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("line", null);
                empty.put("draw", null);
                empty.putAll(prefSummary(pref));
                empty.put("genError", "当前抽句范围内没有句子，请到「我的专属句库」添加句子、调整抽句来源或勾选更多分类");
                return empty;
            }

            jdbc.update("UPDATE studio_daily_user_pref SET draw_tick=? WHERE uid=?", nextTick, uid);
            Integer maxSeq = jdbc.queryForObject("SELECT COALESCE(MAX(seq),0) FROM studio_daily_draw WHERE uid=? AND draw_date=?",
                    Integer.class, uid, LocalDate.now());
            int seq = (maxSeq == null ? 0 : maxSeq) + 1;
            jdbc.update("INSERT INTO studio_daily_draw(uid, draw_date, seq, tick, line_id, from_source, comment, comment_tried) VALUES(?,?,?,?,?,?, '', 0)",
                    uid, LocalDate.now(), seq, nextTick, chosenLineId, fromSource);
            Long drawId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);

            if (commentEnabled) {
                ensureComment(drawId, chosenLineId, safeActiveProvider());
            }
            maybeAutoCheck(uid, pref);
            return payloadOfRow(drawRowById(uid, drawId), getPrefs(uid), genError);
        }
    }

    private void ensureComment(long drawId, long lineId, AiEngine.ProviderConfig cfg) {
        try {
            if (cfg == null) {
                jdbc.update("UPDATE studio_daily_draw SET comment_tried=1 WHERE id=?", drawId);
                return;
            }
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT text, character_name, source FROM studio_daily_line WHERE id=?", lineId);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            Map<String, Object> vars = new LinkedHashMap<>();
            vars.put("text", str(r.get("text")));
            vars.put("characterName", str(r.get("character_name")));
            vars.put("source", str(r.get("source")));
            PromptService.RenderedPrompt rp = promptService.render("daily_comment", vars);
            String content = aiEngine.callRich(cfg, rp.system(), rp.user(), List.of(), false).content();
            String clean = content == null ? "" : content.trim();
            if (clean.startsWith("「") && clean.endsWith("」") && clean.length() > 2) clean = clean.substring(1, clean.length() - 1).trim();
            if (clean.startsWith("\"") && clean.endsWith("\"") && clean.length() > 2) clean = clean.substring(1, clean.length() - 1).trim();
            if (clean.length() > 120) clean = clean.substring(0, 120);
            if (!clean.isEmpty()) jdbc.update("UPDATE studio_daily_draw SET comment=?, comment_tried=1 WHERE id=?", clean, drawId);
            else jdbc.update("UPDATE studio_daily_draw SET comment_tried=1 WHERE id=?", drawId);
        } catch (Exception e) {
            LOG.warn("每日一句短评生成失败 drawId={} lineId={}: {}", drawId, lineId, e.getMessage());
            jdbc.update("UPDATE studio_daily_draw SET comment_tried=1 WHERE id=?", drawId);
        }
    }

    private Long pickFromLibrary(String uid, long tick, Map<String, Object> pref) {
        String drawScope = String.valueOf(pref.getOrDefault("drawScope", "mix"));
        Set<Long> enabledSet = personalEnabledCatIds(pref);
        List<Map<String, Object>> cats = new ArrayList<>();
        for (Map<String, Object> c : jdbc.queryForList("SELECT id, label FROM studio_daily_category WHERE enabled=1 ORDER BY sort_order, id")) {
            if (enabledSet.isEmpty() || enabledSet.contains(lnum(c.get("id")))) cats.add(c);
        }
        if (cats.isEmpty()) return null;
        long epochDay = LocalDate.now().toEpochDay();
        // 按天+账号打散分类顺序，再按第几次出句轮转起点，避免连续换句总撞同一分类
        Collections.shuffle(cats, new Random(epochDay * 131L + uid.hashCode()));
        int start = Math.floorMod(tick, cats.size());

        List<Long> recentList = jdbc.queryForList(
                "SELECT line_id FROM (SELECT line_id, MAX(id) AS mid FROM studio_daily_draw WHERE uid=? GROUP BY line_id ORDER BY mid DESC LIMIT 500) t",
                Long.class, uid);
        Set<Long> recent = new HashSet<>(recentList);
        Set<Long> usedToday = new HashSet<>(jdbc.queryForList("SELECT DISTINCT line_id FROM studio_daily_draw WHERE uid=? AND draw_date=?",
                Long.class, uid, LocalDate.now()));
        Map<String, Object> last = latestTodayRow(uid);
        Long currentLineId = last == null ? null : lnum(last.get("id"));

        Map<Long, List<Long>> poolByCat = new LinkedHashMap<>();
        Map<Long, List<Long>> fallbackByCat = new LinkedHashMap<>();
        List<Long> allFallback = new ArrayList<>();
        for (int i = 0; i < cats.size(); i++) {
            long cid = lnum(cats.get((start + i) % cats.size()).get("id"));
            List<Long> ids;
            List<Long> fbIds;
            if ("mine".equals(drawScope)) {
                ids = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE category_id=? AND uid=?", Long.class, cid, uid);
                fbIds = ids;
            } else if ("public".equals(drawScope)) {
                ids = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE category_id=? AND uid='' AND verified=1", Long.class, cid);
                fbIds = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE category_id=? AND uid=''", Long.class, cid);
            } else {
                ids = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE category_id=? AND (uid=? OR (uid='' AND verified=1))", Long.class, cid, uid);
                fbIds = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE category_id=? AND (uid='' OR uid=?)", Long.class, cid, uid);
            }
            poolByCat.put(cid, ids);
            fallbackByCat.put(cid, fbIds);
            allFallback.addAll(fbIds);
        }

        // 主池（公共句仅已核 + 本人私有句）：近 500 去重+今日去重 -> 仅今日去重 -> 排除当前句 -> 主池保底
        // 只有主池完全为空（所选范围内公共句没有任何已核句）才下探未核兜底池
        Long picked = pickFromPools(poolByCat, 0, 3, recent, usedToday, currentLineId, epochDay, tick);
        if (picked != null) return picked;
        Long fb = pickFromPools(fallbackByCat, 0, 3, recent, usedToday, currentLineId, epochDay, tick);
        if (fb != null) return fb;
        return allFallback.isEmpty() ? null : allFallback.get(0);
    }

    private Long pickFromPools(Map<Long, List<Long>> pools, int minLevel, int maxLevel, Set<Long> recent,
                               Set<Long> usedToday, Long currentLineId, long epochDay, long tick) {
        for (int level = minLevel; level <= maxLevel; level++) {
            for (Map.Entry<Long, List<Long>> entry : pools.entrySet()) {
                List<Long> candidates = new ArrayList<>();
                for (Long id : entry.getValue()) {
                    if (level <= 0 && recent.contains(id)) continue;
                    if (level <= 1 && usedToday.contains(id)) continue;
                    if (level <= 2 && currentLineId != null && id.equals(currentLineId)) continue;
                    candidates.add(id);
                }
                if (!candidates.isEmpty()) {
                    Collections.shuffle(candidates, new Random(epochDay * 1000003L + tick * 31L + entry.getKey()));
                    return candidates.get(0);
                }
            }
        }
        return null;
    }

    /** 个人勾选的启用分类 id 集合；空集表示跟随全站默认启用分类（返回空集作为“不过滤”标记）。 */
    private Set<Long> personalEnabledCatIds(Map<String, Object> pref) {
        Object raw = pref.get("enabledCatIds");
        if (raw instanceof List<?> list) {
            Set<Long> out = new HashSet<>();
            for (Object o : list) { long v = lnum(o); if (v > 0) out.add(v); }
            return out;
        }
        String csv = pref.get("enabled_cat_ids") != null ? String.valueOf(pref.get("enabled_cat_ids")) : "";
        return parseIdCsv(csv);
    }

    private Set<Long> parseIdCsv(String csv) {
        if (csv == null || csv.isBlank()) return Set.of();
        Set<Long> out = new LinkedHashSet<>();
        for (String part : csv.split(",")) {
            String s = part.trim();
            if (!s.isEmpty()) { try { long v = Long.parseLong(s); if (v > 0) out.add(v); } catch (NumberFormatException ignored) {} }
        }
        return out;
    }

    private Map<String, Object> latestTodayRow(String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.id AS draw_id, d.draw_date, d.seq, d.tick, d.from_source, d.comment AS draw_comment, l.*, c.label AS category_label " +
                        "FROM studio_daily_draw d JOIN studio_daily_line l ON l.id=d.line_id JOIN studio_daily_category c ON c.id=l.category_id " +
                        "WHERE d.uid=? AND d.draw_date=? ORDER BY d.seq DESC, d.id DESC LIMIT 1",
                uid, LocalDate.now());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> drawRowById(String uid, Long drawId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.id AS draw_id, d.draw_date, d.seq, d.tick, d.from_source, d.comment AS draw_comment, l.*, c.label AS category_label " +
                        "FROM studio_daily_draw d JOIN studio_daily_line l ON l.id=d.line_id JOIN studio_daily_category c ON c.id=l.category_id " +
                        "WHERE d.uid=? AND d.id=? LIMIT 1", uid, drawId);
        return rows.isEmpty() ? latestTodayRow(uid) : rows.get(0);
    }

    private Map<String, Object> payloadOfRow(Map<String, Object> row, Map<String, Object> pref, String genError) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (row == null) {
            out.put("line", null);
            out.put("draw", null);
        } else {
            Map<String, Object> lineMap = lineDto(row);
            attachFeedback(List.of(lineMap));
            out.put("line", lineMap);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("id", lnum(row.get("draw_id")));
            d.put("date", String.valueOf(row.get("draw_date")));
            d.put("seq", inum(row.get("seq")));
            d.put("tick", lnum(row.get("tick")));
            d.put("from", str(row.get("from_source")));
            d.put("comment", str(row.get("draw_comment")));
            out.put("draw", d);
        }
        out.putAll(prefSummary(pref));
        out.put("genError", genError);
        return out;
    }

    /* ==================== 个人抽取偏好 ==================== */

    public Map<String, Object> getPrefs(String uid) {
        jdbc.update("INSERT IGNORE INTO studio_daily_user_pref(uid) VALUES(?)", uid);
        Map<String, Object> r = jdbc.queryForMap("SELECT * FROM studio_daily_user_pref WHERE uid=?", uid);
        Map<String, Object> out = prefSummary(r);
        out.put("drawTick", lnum(r.get("draw_tick")));
        return out;
    }

    private Map<String, Object> prefSummary(Map<String, Object> pref) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("genEvery", inum(pref.get("genEvery") != null ? pref.get("genEvery") : pref.get("gen_every")));
        Object ce = pref.containsKey("commentEnabled") ? pref.get("commentEnabled") : pref.get("comment_enabled");
        Object ac = pref.containsKey("autoCheckDaily") ? pref.get("autoCheckDaily") : pref.get("auto_check_daily");
        m.put("commentEnabled", toBool(ce));
        m.put("autoCheckDaily", ac == null ? 2 : inum(ac));
        Object ds = pref.get("drawScope") != null ? pref.get("drawScope") : pref.get("draw_scope");
        String drawScope = ds == null ? "mix" : String.valueOf(ds);
        if (!Set.of("mix", "mine", "public").contains(drawScope)) drawScope = "mix";
        m.put("drawScope", drawScope);

        Object rawEnabled = pref.get("enabledCatIds");
        List<Long> enabledList;
        if (rawEnabled instanceof List<?> list) {
            enabledList = list.stream().map(DailyService::lnum).filter(v -> v > 0).distinct().toList();
        } else {
            Object csvObj = pref.get("enabled_cat_ids");
            String csv = csvObj == null ? "" : String.valueOf(csvObj);
            Set<Long> fromCsv = parseIdCsv(csv);
            if (fromCsv.isEmpty()) {
                enabledList = jdbc.queryForList("SELECT id FROM studio_daily_category WHERE enabled=1 ORDER BY sort_order, id", Long.class);
            } else {
                List<Long> allIds = jdbc.queryForList("SELECT id FROM studio_daily_category WHERE enabled=1 ORDER BY sort_order, id", Long.class);
                enabledList = allIds.stream().filter(fromCsv::contains).toList();
            }
        }
        m.put("enabledCatIds", enabledList);
        return m;
    }

    public Map<String, Object> savePrefs(String uid, Map<String, Object> body) {
        Map<String, Object> cur = getPrefs(uid);
        int genEvery = body.get("genEvery") != null ? clamp(inum(body.get("genEvery")), 0, 20) : inum(cur.get("genEvery"));
        boolean commentEnabled = body.get("commentEnabled") != null ? toBool(body.get("commentEnabled")) : Boolean.TRUE.equals(cur.get("commentEnabled"));
        int autoCheckDaily = body.get("autoCheckDaily") != null ? clamp(inum(body.get("autoCheckDaily")), 0, 10) : inum(cur.get("autoCheckDaily"));
        String drawScope = body.get("drawScope") != null ? String.valueOf(body.get("drawScope")) : String.valueOf(cur.get("drawScope"));
        if (!Set.of("mix", "mine", "public").contains(drawScope)) drawScope = "mix";

        String csv = null;
        if (body.get("enabledCatIds") != null) {
            if (!(body.get("enabledCatIds") instanceof List<?> list)) throw new BizException("启用分类格式不正确");
            List<Long> cleanIds = list.stream().map(DailyService::lnum).filter(v -> v > 0).distinct().toList();
            if (cleanIds.isEmpty()) throw new BizException("请至少勾选一个个人抽句分类");
            String placeholders = String.join(",", Collections.nCopies(cleanIds.size(), "?"));
            Integer validCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_category WHERE id IN (" + placeholders + ")", Integer.class, cleanIds.toArray());
            if (validCnt == null || validCnt != cleanIds.size()) throw new BizException("勾选的分类中存在已不存在的分类，请刷新后重试");
            csv = cleanIds.stream().map(String::valueOf).reduce((a, b) -> a + "," + b).orElse("");
        }

        if (csv != null) {
            jdbc.update("UPDATE studio_daily_user_pref SET gen_every=?, comment_enabled=?, auto_check_daily=?, draw_scope=?, enabled_cat_ids=? WHERE uid=?",
                    genEvery, commentEnabled ? 1 : 0, autoCheckDaily, drawScope, csv, uid);
        } else {
            jdbc.update("UPDATE studio_daily_user_pref SET gen_every=?, comment_enabled=?, auto_check_daily=?, draw_scope=? WHERE uid=?",
                    genEvery, commentEnabled ? 1 : 0, autoCheckDaily, drawScope, uid);
        }
        return getPrefs(uid);
    }

    /* ==================== 分类与句子库 ==================== */

    public List<Map<String, Object>> listCategories(String uid) {
        String viewerUid = uid != null ? uid : "";
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT c.*, " +
                        "COALESCE(SUM(CASE WHEN l.uid='' THEN 1 ELSE 0 END),0) AS pub_count, " +
                        "COALESCE(SUM(CASE WHEN l.uid='' AND l.verified=0 THEN 1 ELSE 0 END),0) AS pub_pending, " +
                        "COALESCE(SUM(CASE WHEN l.uid=? AND l.uid<>'' THEN 1 ELSE 0 END),0) AS my_count, " +
                        "COUNT(l.id) AS total_count " +
                        "FROM studio_daily_category c LEFT JOIN studio_daily_line l ON l.category_id=c.id GROUP BY c.id ORDER BY c.sort_order, c.id",
                viewerUid);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            int pubCnt = inum(r.get("pub_count"));
            int totalCnt = inum(r.get("total_count"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", lnum(r.get("id")));
            m.put("code", str(r.get("code")));
            m.put("label", str(r.get("label")));
            m.put("enabled", toBool(r.get("enabled")));
            m.put("allowGen", toBool(r.get("allow_gen")));
            m.put("sortOrder", inum(r.get("sort_order")));
            m.put("descr", str(r.get("descr")));
            m.put("lineCount", pubCnt);
            m.put("pendingCount", inum(r.get("pub_pending")));
            m.put("myCount", inum(r.get("my_count")));
            m.put("totalCount", totalCnt);
            // 任何用户的私有句挂在该分类下时都禁止直接删分类，避免私有句失去分类归属后从查询中消失
            m.put("canDelete", totalCnt == 0);
            m.put("deleteReason", totalCnt == 0 ? "" : "分类下共有 " + totalCnt + " 句（公共 " + pubCnt + " 句、个人私有 " + (totalCnt - pubCnt) + " 句），不能直接删除；可停用分类，或先移出其中句子");
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> saveCategory(Map<String, Object> body) {
        String label = str(body.get("label")).trim();
        if (label.isEmpty()) throw new BizException("分类名称不能为空");
        if (label.length() > 80) throw new BizException("分类名称请控制在 80 字以内");
        String descr = str(body.get("descr"));
        boolean enabled = body.get("enabled") == null || toBool(body.get("enabled"));
        boolean allowGen = body.get("allowGen") == null || toBool(body.get("allowGen"));
        int sortOrder = body.get("sortOrder") != null ? inum(body.get("sortOrder")) : 99;

        if (body.get("id") != null) {
            long id = lnum(body.get("id"));
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT code FROM studio_daily_category WHERE id=?", id);
            if (rows.isEmpty()) throw new BizException(404, "分类不存在");
            String code = str(rows.get(0).get("code"));
            if ("real".equals(code) && allowGen) throw new BizException("「真实语录」内置分类保护原句真实性，不允许开启 AI 补句");
            Integer dup = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_category WHERE label=? AND id<>?", Integer.class, label, id);
            if (dup != null && dup > 0) throw new BizException("已有同名分类「" + label + "」");
            jdbc.update("UPDATE studio_daily_category SET label=?, descr=?, enabled=?, allow_gen=?, sort_order=? WHERE id=?",
                    label, descr, enabled ? 1 : 0, allowGen ? 1 : 0, sortOrder, id);
        } else {
            Integer dup = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_category WHERE label=?", Integer.class, label);
            if (dup != null && dup > 0) throw new BizException("已有同名分类「" + label + "」");
            String code = "cat-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            jdbc.update("INSERT INTO studio_daily_category(code, label, descr, enabled, allow_gen, sort_order) VALUES(?,?,?,?,?,?)",
                    code, label, descr, enabled ? 1 : 0, allowGen ? 1 : 0, sortOrder);
        }
        return listCategories(CurrentUser.uidOrNull()).stream().filter(c -> label.equals(c.get("label"))).findFirst().orElse(Map.of("label", label));
    }

    /** 归属作用域 SQL 片段：public=公共库(uid='')，mine=本人私有库(uid=当前用户)，inbox=他人投稿待收编（限 content:write）。 */
    private String scopeWhere(String scope, List<Object> args) {
        String s = scope == null || scope.isBlank() ? "public" : scope;
        if ("mine".equals(s)) {
            args.add(CurrentUser.uid());
            return " AND l.uid<>'' AND l.uid=? ";
        }
        if ("inbox".equals(s)) {
            if (!hasAuthority("content:write")) throw new BizException(403, "投稿收编列表仅内容管理员可查看");
            return " AND l.uid<>'' AND l.recommend_status='requested' ";
        }
        return " AND l.uid='' ";
    }

    private String targetOwnerUid(String targetScope) {
        String s = targetScope == null ? "" : targetScope.trim();
        if (s.isEmpty()) s = hasAuthority("content:write") ? "public" : "mine";
        if ("public".equals(s)) {
            if (!hasAuthority("content:write")) throw new BizException(403, "写入全站公共句库需要内容写入权限（content:write）；请写入「我的专属句库」");
            return "";
        }
        if ("mine".equals(s)) return CurrentUser.uid();
        throw new BizException("未知的句库目标类型：" + s);
    }

    public Map<String, Object> listLines(Long categoryId, String status, String origin, String keyword, String scope, int page, int size) {
        int p = Math.max(1, page);
        int s = clamp(size, 1, 100);
        List<Object> args = new ArrayList<>();
        String scopeSql = scopeWhere(scope, args);
        StringBuilder where = new StringBuilder(" WHERE 1=1 ").append(scopeSql);
        if (categoryId != null && categoryId > 0) { where.append(" AND l.category_id=? "); args.add(categoryId); }
        if ("pending".equals(status)) where.append(" AND l.verified=0 ");
        else if ("verified".equals(status)) where.append(" AND l.verified=1 ");
        if (origin != null && !origin.isBlank() && !"all".equals(origin)) { where.append(" AND l.origin=? "); args.add(origin); }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (l.text LIKE ? OR l.character_name LIKE ? OR l.source LIKE ? OR l.note LIKE ? OR l.tags LIKE ?) ");
            String like = "%" + keyword.trim() + "%";
            for (int i = 0; i < 5; i++) args.add(like);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line l" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT l.*, c.label AS category_label, u.display_name AS owner_name FROM studio_daily_line l JOIN studio_daily_category c ON c.id=l.category_id" +
                        " LEFT JOIN studio_sys_user u ON u.id=l.uid" + where + " ORDER BY l.id DESC LIMIT ? OFFSET ?", pageArgs.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) items.add(lineDto(r));
        attachFeedback(items);

        List<Object> statArgs = new ArrayList<>();
        String statScope = scopeWhere(scope, statArgs);
        Map<String, Object> totals = jdbc.queryForMap(
                "SELECT COUNT(*) AS all_cnt, COALESCE(SUM(CASE WHEN l.verified=0 THEN 1 ELSE 0 END),0) AS pend_cnt FROM studio_daily_line l WHERE 1=1" + statScope,
                statArgs.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total == null ? 0 : total);
        out.put("page", p);
        out.put("size", s);
        out.put("pendingAll", inum(totals.get("pend_cnt")));
        out.put("totalAll", inum(totals.get("all_cnt")));
        return out;
    }

    public Map<String, Object> saveLine(Map<String, Object> body, String targetScope) {
        String ownerUid = targetOwnerUid(targetScope);
        long id = body.get("id") != null ? lnum(body.get("id")) : 0L;
        long catId = body.get("categoryId") != null ? lnum(body.get("categoryId")) : 0L;
        if (jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_category WHERE id=?", Integer.class, catId) == 0) {
            throw new BizException("请选择有效的所属分类");
        }
        String text = str(body.get("text")).trim();
        if (text.isEmpty()) throw new BizException("句子正文不能为空");
        if (text.length() > 1000) throw new BizException("单句请控制在 1000 字以内");
        String hash = DailyLibrarySeeder.hashText(text);
        List<Long> dup = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE uid=? AND text_hash=? AND id<>?", Long.class, ownerUid, hash, id);
        if (!dup.isEmpty()) throw new BizException("这句已在当前句库中（条目 #" + dup.get(0) + "），请勿重复录入");

        String characterName = cut(str(body.get("characterName")), 80);
        String source = cut(str(body.get("source")), 120);
        String note = str(body.get("note"));
        String originalText = str(body.get("originalText"));
        String tags = cut(str(body.get("tags")), 255);
        String origin = body.get("origin") != null ? str(body.get("origin")) : "manual";
        if (!Set.of("seed", "library", "ai", "manual", "import").contains(origin)) origin = "manual";
        boolean verified = body.get("verified") != null ? toBool(body.get("verified")) : !"ai".equals(origin);
        String checkNote = verified ? "" : cut(str(body.get("checkNote")), 255);

        if (id > 0) {
            List<Map<String, Object>> curRows = jdbc.queryForList("SELECT uid FROM studio_daily_line WHERE id=?", id);
            if (curRows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
            String curOwner = str(curRows.get(0).get("uid"));
            if (!ownerUid.equals(curOwner)) {
                throw new BizException(403, curOwner.isEmpty() ? "该句属于全站公共句库，需内容管理员权限才能修改" : "只能修改自己私有句库里的句子，且句库归属不可转换");
            }
            jdbc.update("UPDATE studio_daily_line SET category_id=?, text=?, character_name=?, source=?, note=?, original_text=?, tags=?, origin=?, verified=?, check_note=?, text_hash=? WHERE id=?",
                    catId, text, characterName, source, note, originalText, tags, origin, verified ? 1 : 0, checkNote, hash, id);
        } else {
            jdbc.update("INSERT INTO studio_daily_line(uid, category_id, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    ownerUid, catId, text, characterName, source, note, originalText, tags, origin, verified ? 1 : 0, checkNote, hash);
            id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        }
        return getLineDto(id);
    }

    /** 候选采纳批量入库：按当前目标归属（公共或本人私有）归一化哈希去重，返回 saved/duplicates */
    public Map<String, Object> batchAddLines(Map<String, Object> body) {
        Object rawItems = body.get("items");
        List<?> list = rawItems instanceof List<?> l ? l : List.of();
        if (list.isEmpty()) throw new BizException("没有可入库的候选句子");
        if (list.size() > 100) throw new BizException("单次最多批量入库 100 条");
        Object tsRaw = body.get("targetScope");
        String targetScope = tsRaw != null && !String.valueOf(tsRaw).isBlank() ? String.valueOf(tsRaw)
                : (hasAuthority("content:write") ? "public" : "mine");
        String ownerUid = targetOwnerUid(targetScope);
        String origin = body.get("origin") != null ? str(body.get("origin")) : "ai";
        boolean defaultVerified = body.get("verified") != null ? toBool(body.get("verified")) : !"ai".equals(origin);
        Long defaultCat = body.get("categoryId") != null ? lnum(body.get("categoryId")) : null;

        int saved = 0, duplicates = 0;
        List<Map<String, Object>> savedItems = new ArrayList<>();
        Set<String> batchSeen = new HashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) item.put(String.valueOf(e.getKey()), e.getValue());
            long catId = item.get("categoryId") != null ? lnum(item.get("categoryId")) : (defaultCat != null ? defaultCat : 0L);
            String text = str(item.get("text")).trim();
            if (text.isEmpty() || catId <= 0) continue;
            String hash = DailyLibrarySeeder.hashText(text);
            if (!batchSeen.add(hash)) { duplicates++; continue; }
            List<Long> exist = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE uid=? AND text_hash=?", Long.class, ownerUid, hash);
            if (!exist.isEmpty()) { duplicates++; continue; }
            try {
                item.put("origin", origin);
                item.put("verified", item.get("verified") != null ? toBool(item.get("verified")) : defaultVerified);
                item.put("targetScope", targetScope);
                Map<String, Object> dto = saveLine(item, targetScope);
                savedItems.add(dto);
                saved++;
            } catch (BizException e) {
                duplicates++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("saved", saved);
        out.put("duplicates", duplicates);
        out.put("items", savedItems);
        return out;
    }

    public Map<String, Object> getLineDto(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT l.*, c.label AS category_label, u.display_name AS owner_name FROM studio_daily_line l JOIN studio_daily_category c ON c.id=l.category_id" +
                        " LEFT JOIN studio_sys_user u ON u.id=l.uid WHERE l.id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        Map<String, Object> dto = lineDto(rows.get(0));
        attachFeedback(List.of(dto));
        return dto;
    }

    /** 抽屉只读提示词卡：标题、正文、User 模板与拼装说明全部来自提示词治理对象元数据，消除双份维护。 */
    public List<Map<String, Object>> effectivePrompts() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String key : PROMPT_SLOTS) {
            out.add(promptService.publicPromptCard(key));
        }
        return out;
    }

    /* ==================== AI 生成 / 核对 / 拆条 ==================== */

    public Map<String, Object> previewGen(Map<String, Object> body, String targetScope) {
        String ownerUid = targetOwnerUid(targetScope);
        long catId = resolveGenCategoryId(body.get("categoryId"));
        assertAllowGen(catId);
        int count = clamp(body.get("count") != null ? inum(body.get("count")) : 2, 1, 3);
        String theme = str(body.get("theme")).trim();
        AiEngine.ProviderConfig cfg = requireProvider();
        List<Map<String, Object>> items = generateCandidates(catId, count, theme, cfg, ownerUid);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("count", items.size());
        out.put("categoryId", catId);
        return out;
    }

    /** 内部自动出句：AI 生成后写入指定归属句库（ownerUid='' 公共 / 非空个人私有，origin=ai, verified=0） */
    private List<Long> generateAndStore(long catId, int count, String theme, AiEngine.ProviderConfig cfg, String ownerUid) {
        List<Long> createdIds = new ArrayList<>();
        for (int attempt = 0; attempt < 2 && createdIds.size() < count; attempt++) {
            List<Map<String, Object>> candidates = generateCandidates(catId, count, theme, cfg, ownerUid);
            for (Map<String, Object> c : candidates) {
                if (createdIds.size() >= count) break;
                if (Boolean.TRUE.equals(c.get("exists"))) continue;
                try {
                    String hash = DailyLibrarySeeder.hashText(str(c.get("text")));
                    jdbc.update("INSERT INTO studio_daily_line(uid, category_id, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash) VALUES(?,?,?,?,?,?,?,?,'ai',0,'',?)",
                            ownerUid, catId, str(c.get("text")), cut(str(c.get("characterName")), 80), cut(str(c.get("source")), 120),
                            str(c.get("note")), str(c.get("originalText")), cut(str(c.get("tags")), 255), hash);
                    Long newId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                    createdIds.add(newId);
                } catch (DuplicateKeyException ignored) {
                    // 并发或同归属内哈希撞重，跳过
                }
            }
            if (createdIds.isEmpty() && !candidates.isEmpty()) {
                continue;
            }
            break;
        }
        return createdIds;
    }

    private List<Map<String, Object>> generateCandidates(long catId, int count, String theme, AiEngine.ProviderConfig cfg, String ownerUid) {
        Map<String, Object> vars = buildGenVariables(catId, count, theme, ownerUid);
        PromptService.RenderedPrompt rp = promptService.render("daily_generate", vars);
        String content = aiEngine.callRich(cfg, rp.system(), rp.user(), List.of(), false).content();
        List<Map<String, Object>> raw = extractItems(content);
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> m : raw) {
            String text = str(m.get("text")).trim();
            if (text.isEmpty()) continue;
            String hash = DailyLibrarySeeder.hashText(text);
            if (!seen.add(hash)) continue;
            Map<String, Object> item = normalizeCandidate(m, catId);
            List<Long> ex = (ownerUid == null || ownerUid.isEmpty())
                    ? jdbc.queryForList("SELECT id FROM studio_daily_line WHERE text_hash=? AND uid=''", Long.class, hash)
                    : jdbc.queryForList("SELECT id FROM studio_daily_line WHERE text_hash=? AND (uid='' OR uid=?)", Long.class, hash, ownerUid);
            item.put("exists", !ex.isEmpty());
            out.add(item);
        }
        if (out.isEmpty()) throw new BizException("AI 未返回可解析的原句条目（请检查提示词是否要求输出 JSON 数组）");
        return out;
    }

    private Map<String, Object> buildGenVariables(long catId, int count, String theme, String ownerUid) {
        List<Map<String, Object>> cats = jdbc.queryForList("SELECT label, descr FROM studio_daily_category WHERE id=?", catId);
        String label = cats.isEmpty() ? "" : str(cats.get(0).get("label"));
        String descr = cats.isEmpty() ? "" : str(cats.get(0).get("descr"));
        // 生成参考队列：个人生成参考「公共句库 + 本人私有句」可见池，公共生成只看公共库，避免给他人带入本人私有内容
        boolean priv = ownerUid != null && !ownerUid.isEmpty();
        List<Map<String, Object>> dist = priv
                ? jdbc.queryForList("SELECT COALESCE(NULLIF(character_name,''),'未标角色') AS who, COUNT(*) AS cnt FROM studio_daily_line WHERE category_id=? AND (uid='' OR uid=?) GROUP BY who ORDER BY cnt ASC, who ASC LIMIT 40", catId, ownerUid)
                : jdbc.queryForList("SELECT COALESCE(NULLIF(character_name,''),'未标角色') AS who, COUNT(*) AS cnt FROM studio_daily_line WHERE category_id=? AND uid='' GROUP BY who ORDER BY cnt ASC, who ASC LIMIT 40", catId);
        StringBuilder distSb = new StringBuilder();
        for (Map<String, Object> d : dist) {
            if (distSb.length() > 0) distSb.append("、");
            distSb.append(d.get("who")).append("(").append(d.get("cnt")).append("条)");
        }
        List<String> recentChars = priv
                ? jdbc.queryForList("SELECT character_name FROM studio_daily_line WHERE category_id=? AND (uid='' OR uid=?) AND origin='ai' AND character_name<>'' GROUP BY character_name ORDER BY MAX(id) DESC LIMIT 15", String.class, catId, ownerUid)
                : jdbc.queryForList("SELECT character_name FROM studio_daily_line WHERE category_id=? AND uid='' AND origin='ai' AND character_name<>'' GROUP BY character_name ORDER BY MAX(id) DESC LIMIT 15", String.class, catId);
        List<String> queue = priv
                ? jdbc.queryForList("SELECT text FROM studio_daily_line WHERE category_id=? AND (uid='' OR uid=?) ORDER BY id DESC LIMIT 500", String.class, catId, ownerUid)
                : jdbc.queryForList("SELECT text FROM studio_daily_line WHERE category_id=? AND uid='' ORDER BY id DESC LIMIT 500", String.class, catId);
        StringBuilder queueText = new StringBuilder();
        for (int i = 0; i < queue.size(); i++) queueText.append(i + 1).append(". ").append(queue.get(i)).append("\n");

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("categoryLabel", label);
        vars.put("categoryDescr", descr.isEmpty() ? "无" : descr);
        vars.put("count", String.valueOf(count));
        vars.put("theme", theme.isBlank() ? "无" : theme);
        vars.put("roleDistribution", distSb.length() == 0 ? "暂无" : distSb.toString());
        vars.put("recentRoles", recentChars.isEmpty() ? "暂无" : String.join("、", recentChars));
        vars.put("recentQueue", queueText.toString().trim());
        return vars;
    }

    public Map<String, Object> previewParse(Map<String, Object> body, String targetScope) {
        String ownerUid = targetOwnerUid(targetScope);
        String raw = str(body.get("text"));
        if (raw.isBlank()) throw new BizException("请提供要解析的原文文本");
        if (raw.length() > 12000) throw new BizException("原文请控制在 12000 字以内分批导入");
        long catId = body.get("categoryId") != null && lnum(body.get("categoryId")) > 0
                ? lnum(body.get("categoryId")) : defaultCategoryId();
        AiEngine.ProviderConfig cfg = requireProvider();
        PromptService.RenderedPrompt rp = promptService.render("daily_parse", Map.of("rawText", raw));
        String out = aiEngine.callRich(cfg, rp.system(), rp.user(), List.of(), false).content();
        List<Map<String, Object>> rawItems = extractItems(out);
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> m : rawItems) {
            String text = str(m.get("text")).trim();
            if (text.isEmpty()) continue;
            String hash = DailyLibrarySeeder.hashText(text);
            if (!seen.add(hash)) continue;
            Map<String, Object> item = normalizeCandidate(m, catId);
            boolean exists = ownerUid.isEmpty()
                    ? !jdbc.queryForList("SELECT id FROM studio_daily_line WHERE text_hash=? AND uid=''", Long.class, hash).isEmpty()
                    : !jdbc.queryForList("SELECT id FROM studio_daily_line WHERE text_hash=? AND (uid='' OR uid=?)", Long.class, hash, ownerUid).isEmpty();
            item.put("exists", exists);
            items.add(item);
        }
        if (items.isEmpty()) throw new BizException("AI 未从文本中解析出原句条目，请检查原文或提示词");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("count", items.size());
        return result;
    }

    public Map<String, Object> checkLines(Map<String, Object> body, AiEngine.ProviderConfig cfgOverride) {
        String scope = body != null && body.get("scope") != null ? String.valueOf(body.get("scope"))
                : (hasAuthority("content:write") ? "public" : "mine");
        String targetUid = null;
        if ("public".equals(scope)) {
            if (!hasAuthority("content:write")) throw new BizException(403, "直接改写公共句已核状态需内容写入权限（content:write）；你可以在公共句上点「核对这句」获取 AI 参考结论并提交核对意见，或在「我的专属句库」核对私有句");
        } else if ("mine".equals(scope)) {
            targetUid = CurrentUser.uid();
        } else if ("inbox".equals(scope)) {
            if (!hasAuthority("content:write")) throw new BizException(403, "无权核对投稿箱句子");
        } else {
            throw new BizException("未知的核对范围：" + scope);
        }
        return checkLinesInternal(body, cfgOverride, scope, targetUid);
    }

    /** 后台异步自动核对入口：明确锁定本人私有句（不依赖异步线程 SecurityContext）。 */
    private Map<String, Object> checkOwnLinesAsync(long limit, AiEngine.ProviderConfig cfg, String ownerUid) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("limit", limit);
        return checkLinesInternal(body, cfg, "mine", ownerUid);
    }

    private Map<String, Object> checkLinesInternal(Map<String, Object> body, AiEngine.ProviderConfig cfgOverride, String scope, String targetUid) {
        AiEngine.ProviderConfig cfg = cfgOverride != null ? cfgOverride : requireProvider();
        List<Object> ownerArgs = new ArrayList<>();
        String ownerSql;
        if ("mine".equals(scope)) {
            ownerSql = " AND l.uid<>'' AND l.uid=? ";
            ownerArgs.add(targetUid);
        } else if ("inbox".equals(scope)) {
            ownerSql = " AND l.uid<>'' AND l.recommend_status='requested' ";
        } else {
            ownerSql = " AND l.uid='' ";
        }
        List<Map<String, Object>> targets = new ArrayList<>();
        if (body != null && body.get("ids") instanceof List<?> ids && !ids.isEmpty()) {
            List<Long> cleanIds = new ArrayList<>();
            for (Object o : ids) {
                long id = lnum(o);
                if (id > 0 && !checkingLineIds.contains(id)) cleanIds.add(id);
            }
            if (cleanIds.isEmpty()) return checkSummary(0, 0, 0, 0, List.of());
            String placeholders = String.join(",", Collections.nCopies(cleanIds.size(), "?"));
            List<Object> qArgs = new ArrayList<>(cleanIds);
            qArgs.addAll(ownerArgs);
            targets = jdbc.queryForList("SELECT l.*, c.label AS category_label FROM studio_daily_line l JOIN studio_daily_category c ON c.id=l.category_id WHERE l.id IN (" + placeholders + ") " + ownerSql + " ORDER BY l.id ASC LIMIT 10", qArgs.toArray());
        } else {
            int limit = clamp(body != null && body.get("limit") != null ? inum(body.get("limit")) : 5, 1, 10);
            Long catId = body != null && body.get("categoryId") != null ? lnum(body.get("categoryId")) : null;
            List<Object> qArgs = new ArrayList<>(ownerArgs);
            String sql = "SELECT l.*, c.label AS category_label FROM studio_daily_line l JOIN studio_daily_category c ON c.id=l.category_id WHERE l.verified=0 " + ownerSql;
            if (catId != null && catId > 0) { sql += " AND l.category_id=?"; qArgs.add(catId); }
            sql += " ORDER BY l.id ASC LIMIT ?";
            qArgs.add(limit);
            targets = jdbc.queryForList(sql, qArgs.toArray());
            targets = targets.stream().filter(t -> !checkingLineIds.contains(lnum(t.get("id")))).toList();
        }
        if (targets.isEmpty()) return checkSummary(0, 0, 0, 0, List.of());

        List<Long> lockedIds = new ArrayList<>();
        for (Map<String, Object> t : targets) {
            Long id = lnum(t.get("id"));
            if (checkingLineIds.add(id)) lockedIds.add(id);
        }
        try {
            List<Map<String, Object>> payload = new ArrayList<>();
            for (Map<String, Object> t : targets) {
                if (!lockedIds.contains(lnum(t.get("id")))) continue;
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("id", lnum(t.get("id")));
                p.put("text", str(t.get("text")));
                p.put("character", str(t.get("character_name")));
                p.put("source", str(t.get("source")));
                payload.add(p);
            }
            if (payload.isEmpty()) return checkSummary(0, 0, 0, 0, List.of());
            String itemsJson;
            try { itemsJson = objectMapper.writeValueAsString(payload); }
            catch (Exception e) { throw new BizException("构造核对请求失败"); }
            PromptService.RenderedPrompt rp = promptService.render("daily_check", Map.of("itemsJson", itemsJson));

            String out = aiEngine.callRich(cfg, rp.system(), rp.user(), List.of(), false).content();
            List<Map<String, Object>> results = extractItems(out);
            Map<Long, Map<String, Object>> byId = new HashMap<>();
            for (Map<String, Object> r : results) {
                Object rid = r.get("id");
                if (rid != null) byId.put(lnum(rid), r);
            }
            int ok = 0, suspect = 0, skipped = 0;
            List<Map<String, Object>> updated = new ArrayList<>();
            for (Long id : lockedIds) {
                Map<String, Object> r = byId.get(id);
                if (r == null) { skipped++; continue; }
                String verdict = str(r.get("verdict")).trim().toLowerCase();
                String reason = str(r.get("reason")).trim();
                boolean pass = verdict.equals("ok") || verdict.contains("可信") || verdict.equals("true");
                if (pass) {
                    jdbc.update("UPDATE studio_daily_line SET verified=1, check_note='' WHERE id=?", id);
                    ok++;
                } else {
                    String note = reason.isEmpty() ? "核对存疑" : cut(reason, 255);
                    jdbc.update("UPDATE studio_daily_line SET verified=0, check_note=? WHERE id=?", note, id);
                    suspect++;
                }
                updated.add(getLineDto(id));
            }
            return checkSummary(ok + suspect, ok, suspect, skipped, updated);
        } finally {
            for (Long id : lockedIds) checkingLineIds.remove(id);
        }
    }

    private Map<String, Object> checkSummary(int checked, int ok, int suspect, int skipped, List<Map<String, Object>> items) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("checked", checked);
        m.put("ok", ok);
        m.put("suspect", suspect);
        m.put("skipped", skipped);
        m.put("items", items);
        return m;
    }

    /**
     * 普通用户对公共句提交核对意见（ok=确认无误 / suspect=存疑有误，附依据说明）。
     * 同一用户对同一句仅保留最新一条意见（可修改）；不直接改动公共句 verified 状态。
     */
    public Map<String, Object> submitPublicFeedback(long lineId, Map<String, Object> body) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT uid FROM studio_daily_line WHERE id=?", lineId);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        if (!str(rows.get(0).get("uid")).isEmpty()) {
            throw new BizException("公开核对意见仅针对全站公共句；你自己的私有句请直接点「AI 核对」或标记已核");
        }
        String verdict = body != null ? str(body.get("verdict")).trim().toLowerCase() : "";
        if (!verdict.equals("ok") && !verdict.equals("suspect")) {
            throw new BizException("核对结论只能是「确认无误」或「存疑有误」");
        }
        String note = cut(body != null ? str(body.get("note")).trim() : "", 500);
        if (verdict.equals("suspect") && note.isEmpty()) {
            throw new BizException("选择「存疑有误」时请简要填写具体疑点或正确出处，方便管理员核实处理");
        }
        jdbc.update("INSERT INTO studio_daily_line_feedback(line_id, uid, verdict, note) VALUES(?,?,?,?) " +
                        "ON DUPLICATE KEY UPDATE verdict=VALUES(verdict), note=VALUES(note)",
                lineId, CurrentUser.uid(), verdict, note);
        return getLineDto(lineId);
    }

    /**
     * 普通用户请求 AI 辅助核对公共句（仅返回参考结论与依据，不写入 studio_daily_line.verified/check_note）。
     */
    public Map<String, Object> aiCheckPublicAdvice(long lineId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, text, character_name, source, uid FROM studio_daily_line WHERE id=?", lineId);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        Map<String, Object> line = rows.get(0);
        if (!str(line.get("uid")).isEmpty()) {
            throw new BizException("AI 参考核对请用于公共句；你的私有句请使用「AI 核对」直接更新核对状态");
        }
        AiEngine.ProviderConfig cfg = requireProvider();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", lnum(line.get("id")));
        p.put("text", str(line.get("text")));
        p.put("character", str(line.get("character_name")));
        p.put("source", str(line.get("source")));
        String itemsJson;
        try { itemsJson = objectMapper.writeValueAsString(List.of(p)); }
        catch (Exception e) { throw new BizException("构造核对请求失败"); }
        PromptService.RenderedPrompt rp = promptService.render("daily_check", Map.of("itemsJson", itemsJson));
        String out = aiEngine.callRich(cfg, rp.system(), rp.user(), List.of(), false).content();
        List<Map<String, Object>> results = extractItems(out);
        Map<String, Object> hit = results.isEmpty() ? null : results.get(0);
        for (Map<String, Object> r : results) {
            if (lnum(r.get("id")) == lineId) { hit = r; break; }
        }
        if (hit == null) throw new BizException("模型未返回核对结论，请稍后重试");
        String verdict = str(hit.get("verdict")).trim().toLowerCase();
        String reason = str(hit.get("reason")).trim();
        boolean pass = verdict.equals("ok") || verdict.contains("可信") || verdict.equals("true");
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("lineId", lineId);
        res.put("pass", pass);
        res.put("verdict", pass ? "ok" : "suspect");
        res.put("reason", cut(reason, 300));
        return res;
    }

    /** 批量为公共句 DTO 附加用户核对反馈统计、本人意见与最新意见列表（无 N+1 查询，不暴露用户内部 uid）。 */
    private void attachFeedback(List<Map<String, Object>> dtos) {
        if (dtos == null || dtos.isEmpty()) return;
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> d : dtos) {
            d.put("feedbackOk", 0);
            d.put("feedbackSuspect", 0);
            d.put("myFeedbackVerdict", "");
            d.put("myFeedbackNote", "");
            d.put("feedbacks", List.of());
            if (str(d.get("uid")).isEmpty()) ids.add(lnum(d.get("id")));
        }
        if (ids.isEmpty()) return;
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Map<String, Object>> fbs = jdbc.queryForList(
                "SELECT f.line_id, f.uid, f.verdict, f.note, f.updated_at, u.display_name FROM studio_daily_line_feedback f " +
                        "LEFT JOIN studio_sys_user u ON u.id=f.uid WHERE f.line_id IN (" + placeholders + ") ORDER BY f.updated_at DESC",
                ids.toArray());
        String viewer = CurrentUser.uidOrNull();
        Map<Long, List<Map<String, Object>>> byLine = new HashMap<>();
        for (Map<String, Object> fb : fbs) {
            byLine.computeIfAbsent(lnum(fb.get("line_id")), k -> new ArrayList<>()).add(fb);
        }
        for (Map<String, Object> d : dtos) {
            List<Map<String, Object>> list = byLine.get(lnum(d.get("id")));
            if (list == null || list.isEmpty()) continue;
            int ok = 0, sus = 0;
            List<Map<String, Object>> recent = new ArrayList<>();
            for (Map<String, Object> fb : list) {
                String v = str(fb.get("verdict"));
                if ("ok".equals(v)) ok++; else if ("suspect".equals(v)) sus++;
                String fu = str(fb.get("uid"));
                if (viewer != null && viewer.equals(fu)) {
                    d.put("myFeedbackVerdict", v);
                    d.put("myFeedbackNote", str(fb.get("note")));
                }
                if (recent.size() < 20) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    String dn = str(fb.get("display_name")).trim();
                    item.put("userName", dn.isEmpty() ? "学习者" : cut(dn, 20));
                    item.put("verdict", v);
                    item.put("note", str(fb.get("note")));
                    String ts = str(fb.get("updated_at")).replace('T', ' ');
                    item.put("time", ts.length() >= 19 ? ts.substring(5, 16) : ts);
                    recent.add(item);
                }
            }
            d.put("feedbackOk", ok);
            d.put("feedbackSuspect", sus);
            d.put("feedbacks", recent);
        }
    }

    public Map<String, Object> verifyManual(Map<String, Object> body, String targetScope) {
        String ownerUid = targetOwnerUid(targetScope);
        long id = body.get("id") != null ? lnum(body.get("id")) : 0L;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT uid FROM studio_daily_line WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在");
        if (!ownerUid.equals(str(rows.get(0).get("uid")))) {
            throw new BizException(403, "句子归属与当前操作目标句库不一致（公共句库与私有句库不可跨库标记）");
        }
        boolean verified = toBool(body.get("verified"));
        String note = verified ? "" : cut(str(body.get("checkNote")).isEmpty() ? "人工标记待复核" : str(body.get("checkNote")), 255);
        jdbc.update("UPDATE studio_daily_line SET verified=?, check_note=? WHERE id=?", verified ? 1 : 0, note, id);
        return getLineDto(id);
    }

    /** 用户把自己的私有句推荐到公共库投稿箱（或撤回推荐）；私有原句始终保留。 */
    public Map<String, Object> recommendLine(long lineId, String action) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT uid, recommend_status FROM studio_daily_line WHERE id=?", lineId);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        String owner = str(rows.get(0).get("uid"));
        if (owner.isEmpty()) throw new BizException("这句已经在全站公共句库里了，无需推荐");
        if (!owner.equals(CurrentUser.uid())) throw new BizException(403, "只能推荐你自己私有句库里的句子");
        if ("cancel".equals(action)) {
            jdbc.update("UPDATE studio_daily_line SET recommend_status='none', recommended_at=NULL WHERE id=? AND recommend_status='requested'", lineId);
            return getLineDto(lineId);
        }
        if (!"request".equals(action)) throw new BizException("不支持的推荐操作");
        jdbc.update("UPDATE studio_daily_line SET recommend_status='requested', recommended_at=NOW(3) WHERE id=?", lineId);
        return getLineDto(lineId);
    }

    /** 管理员把用户推荐的私有句收编为独立公共行（uid=''），不改动作者私有原句；不重新调用模型。 */
    @Transactional
    public Map<String, Object> adoptLine(long lineId) {
        if (!hasAuthority("content:write")) throw new BizException(403, "收编进公共句库需要内容写入权限（content:write）");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_daily_line WHERE id=?", lineId);
        if (rows.isEmpty()) throw new BizException(404, "被推荐的句子不存在或已被作者删除");
        Map<String, Object> row = rows.get(0);
        String owner = str(row.get("uid"));
        if (owner.isEmpty()) throw new BizException("该句已是公共句库句子，无需收编");
        String hash = str(row.get("text_hash"));
        if (hash.isEmpty()) hash = DailyLibrarySeeder.hashText(str(row.get("text")));
        final String textHash = hash;
        List<Long> pubExist = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE uid='' AND text_hash=?", Long.class, textHash);
        jdbc.update("UPDATE studio_daily_line SET recommend_status='adopted' WHERE id=?", lineId);
        Map<String, Object> out = new LinkedHashMap<>();
        if (!pubExist.isEmpty()) {
            out.put("adopted", false);
            out.put("existed", true);
            out.put("publicId", pubExist.get(0));
            out.put("message", "全站公共句库已存在相同原句（条目 #" + pubExist.get(0) + "），未重复添加，已将该投稿标记为已处理");
            return out;
        }
        jdbc.update("INSERT INTO studio_daily_line(uid, category_id, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash) " +
                        "SELECT '', category_id, text, character_name, source, note, original_text, tags, origin, 0, '', text_hash FROM studio_daily_line WHERE id=?",
                lineId);
        Long publicId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        out.put("adopted", true);
        out.put("existed", false);
        out.put("publicId", publicId);
        out.put("message", "已收编进全站公共句库待核区（独立公共待核条目 #" + publicId + "，可点「AI 核对」转已核；作者私有原句保持不变）");
        return out;
    }

    /* ==================== 后台自动核对 ==================== */

    private void maybeAutoCheck(String uid, Map<String, Object> pref) {
        int limit = inum(pref.get("autoCheckDaily"));
        if (limit <= 0 || !hasAuthority("ai:use")) return;
        AiEngine.ProviderConfig cfg = safeActiveProvider();
        if (cfg == null) return;
        LocalDate today = LocalDate.now();
        int claimed = jdbc.update("UPDATE studio_daily_user_pref SET last_auto_check_date=? WHERE uid=? AND (last_auto_check_date IS NULL OR last_auto_check_date < ?)",
                today, uid, today);
        if (claimed == 0) return;
        CompletableFuture.runAsync(() -> {
            try { checkOwnLinesAsync(limit, cfg, uid); }
            catch (Exception ignored) { /* 后台核对失败不影响出句，条目保留待核 */ }
        });
    }

    /* ==================== 工具方法 ==================== */

    private long resolveGenCategoryId(Object rawId) {
        long catId = rawId != null ? lnum(rawId) : 0L;
        if (catId > 0) {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_category WHERE id=?", Integer.class, catId) == 0) {
                throw new BizException("目标分类不存在");
            }
            return catId;
        }
        List<Long> ids = jdbc.queryForList("SELECT id FROM studio_daily_category WHERE enabled=1 AND allow_gen=1 ORDER BY sort_order, id LIMIT 1", Long.class);
        if (!ids.isEmpty()) return ids.get(0);
        throw new BizException("没有允许 AI 补句的启用分类，请先开启分类的「允许 AI 补句」");
    }

    private void assertAllowGen(long catId) {
        Integer allow = jdbc.queryForObject("SELECT allow_gen FROM studio_daily_category WHERE id=?", Integer.class, catId);
        if (allow == null || allow == 0) throw new BizException("该分类未开启「允许 AI 补句」（真实语录库不生成）；可换分类或使用原文拆条导入");
    }

    private long defaultCategoryId() {
        List<Long> ids = jdbc.queryForList("SELECT id FROM studio_daily_category ORDER BY sort_order, id LIMIT 1", Long.class);
        if (ids.isEmpty()) throw new BizException("请先创建一个句子分类");
        return ids.get(0);
    }

    private AiEngine.ProviderConfig requireProvider() {
        AiEngine.ProviderConfig cfg = safeActiveProvider();
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) throw new BizException(AiEngine.NO_PRIVATE_KEY_MSG);
        return cfg;
    }

    private AiEngine.ProviderConfig safeActiveProvider() {
        try { return providerHolder.activeProvider(); } catch (Exception e) { return null; }
    }

    public static boolean hasAuthority(String auth) {
        var a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null) return false;
        for (GrantedAuthority ga : a.getAuthorities()) if (auth.equals(ga.getAuthority())) return true;
        return false;
    }

    private Map<String, Object> normalizeCandidate(Map<String, Object> m, long catId) {
        String charName = m.get("characterName") != null ? str(m.get("characterName"))
                : (m.get("character") != null ? str(m.get("character")) : str(m.get("author")));
        Object orig = m.get("originalText") != null ? m.get("originalText") : m.get("orig");
        Object tagsRaw = m.get("tags");
        String tags = tagsRaw instanceof List<?> l ? String.join("、", l.stream().map(String::valueOf).toList()) : str(tagsRaw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("categoryId", catId);
        out.put("text", str(m.get("text")).trim());
        out.put("characterName", charName.trim());
        out.put("source", str(m.get("source")).trim());
        out.put("note", str(m.get("note")).trim());
        out.put("originalText", str(orig).trim());
        out.put("tags", tags.trim());
        return out;
    }

    private List<Map<String, Object>> extractItems(String text) {
        if (text == null || text.isBlank()) return List.of();
        String s = text.trim();
        try {
            Object parsed = objectMapper.readValue(s, Object.class);
            List<Object> arr = findArray(parsed);
            if (arr != null) return toMapList(arr);
        } catch (Exception ignored) {}
        int a = s.indexOf('['), b = s.lastIndexOf(']');
        if (a >= 0 && b > a) {
            try {
                Object parsed = objectMapper.readValue(s.substring(a, b + 1), Object.class);
                List<Object> arr = findArray(parsed);
                if (arr != null) return toMapList(arr);
            } catch (Exception ignored) {}
        }
        int oa = s.indexOf('{'), ob = s.lastIndexOf('}');
        if (oa >= 0 && ob > oa) {
            try {
                Object parsed = objectMapper.readValue(s.substring(oa, ob + 1), Object.class);
                List<Object> arr = findArray(parsed);
                if (arr != null) return toMapList(arr);
            } catch (Exception ignored) {}
        }
        return List.of();
    }

    private List<Object> findArray(Object parsed) {
        if (parsed instanceof List<?> l) return new ArrayList<>(l);
        if (parsed instanceof Map<?, ?> m) {
            for (Object v : m.values()) if (v instanceof List<?> l) return new ArrayList<>(l);
        }
        return null;
    }

    private List<Map<String, Object>> toMapList(List<Object> arr) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : arr) {
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) row.put(String.valueOf(e.getKey()), e.getValue());
                out.add(row);
            }
        }
        return out;
    }

    private Map<String, Object> lineDto(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", lnum(r.get("id")));
        m.put("categoryId", r.get("category_id") == null ? null : lnum(r.get("category_id")));
        m.put("categoryLabel", r.get("category_label") != null ? str(r.get("category_label")) : "");
        m.put("text", str(r.get("text")));
        m.put("characterName", str(r.get("character_name")));
        m.put("source", str(r.get("source")));
        m.put("note", str(r.get("note")));
        m.put("originalText", str(r.get("original_text")));
        m.put("tags", str(r.get("tags")));
        m.put("origin", str(r.get("origin")).isEmpty() ? "library" : str(r.get("origin")));
        m.put("verified", toBool(r.get("verified")));
        m.put("checkNote", str(r.get("check_note")));
        String rowUid = str(r.get("uid"));
        String viewerUid = CurrentUser.uidOrNull();
        m.put("uid", rowUid);
        m.put("isPrivate", !rowUid.isEmpty());
        m.put("isMine", !rowUid.isEmpty() && rowUid.equals(viewerUid));
        m.put("ownerName", str(r.get("owner_name")));
        m.put("recommendStatus", str(r.get("recommend_status")).isEmpty() ? "none" : str(r.get("recommend_status")));
        m.put("recommendedAt", r.get("recommended_at") == null ? "" : String.valueOf(r.get("recommended_at")).replace('T', ' ').substring(0, 19));
        return m;
    }

    private String briefError(Exception e) {
        String msg = String.valueOf(e.getMessage());
        if (msg.isBlank() || "null".equals(msg)) return e.getClass().getSimpleName();
        return cut(msg.replaceAll("\\s+", " "), 120);
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static long lnum(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null || String.valueOf(o).isBlank()) return 0L;
        try { return Long.parseLong(String.valueOf(o).replaceAll("\\.0$", "")); } catch (Exception e) { return 0L; }
    }
    private static int inum(Object o) { return (int) lnum(o); }
    private static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }
    private static boolean toBool(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        return o != null && ("true".equalsIgnoreCase(String.valueOf(o)) || "1".equals(String.valueOf(o)));
    }
    private static String cut(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }
}
