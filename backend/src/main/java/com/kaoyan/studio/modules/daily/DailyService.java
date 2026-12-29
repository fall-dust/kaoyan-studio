package com.kaoyan.studio.modules.daily;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.AiServiceProviderHolder;
import com.kaoyan.studio.modules.ai.PromptService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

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

            // 换一句按「每 N 次」触发 AI 现写并入库（仅句库维护权限账号参与公共库 AI 入库）
            if (refresh && genEvery > 0 && nextTick % genEvery == 0 && hasAuthority("content:write")) {
                List<Map<String, Object>> genCats = jdbc.queryForList(
                        "SELECT id, label FROM studio_daily_category WHERE enabled=1 AND allow_gen=1 ORDER BY sort_order, id");
                if (!genCats.isEmpty()) {
                    int genCursor = inum(pref.get("genCursor"));
                    Map<String, Object> targetCat = genCats.get(Math.floorMod(genCursor, genCats.size()));
                    long catId = lnum(targetCat.get("id"));
                    jdbc.update("UPDATE studio_daily_user_pref SET gen_cursor=? WHERE uid=?", genCursor + 1, uid);
                    AiEngine.ProviderConfig cfg = safeActiveProvider();
                    if (cfg == null) {
                        genError = "未配置你自己的可用 AI 模型密钥，本次改从句库抽取";
                    } else {
                        try {
                            List<Long> ids = generateAndStore(uid, catId, 1, "", cfg);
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
                    genError = "当前没有开启「允许 AI 补句」的启用分类，本次改从句库抽取";
                }
            }

            if (chosenLineId == null) {
                chosenLineId = pickFromLibrary(uid, nextTick, refresh);
            }
            if (chosenLineId == null) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("line", null);
                empty.put("draw", null);
                empty.putAll(prefSummary(pref));
                empty.put("genError", "启用分类的句库为空，请先在句库中添加句子或启用其他分类");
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
            String user = "台词原文：" + str(r.get("text")) + "\n角色/作者：" + str(r.get("character_name")) + "\n出处：" + str(r.get("source"));
            String content = aiEngine.callRich(cfg, promptService.getActiveContent("daily_comment"), user, List.of(), false).content();
            String clean = content == null ? "" : content.trim();
            if (clean.startsWith("「") && clean.endsWith("」") && clean.length() > 2) clean = clean.substring(1, clean.length() - 1).trim();
            if (clean.startsWith("\"") && clean.endsWith("\"") && clean.length() > 2) clean = clean.substring(1, clean.length() - 1).trim();
            if (clean.length() > 120) clean = clean.substring(0, 120);
            if (!clean.isEmpty()) jdbc.update("UPDATE studio_daily_draw SET comment=?, comment_tried=1 WHERE id=?", clean, drawId);
            else jdbc.update("UPDATE studio_daily_draw SET comment_tried=1 WHERE id=?", drawId);
        } catch (Exception e) {
            jdbc.update("UPDATE studio_daily_draw SET comment_tried=1 WHERE id=?", drawId);
        }
    }

    private Long pickFromLibrary(String uid, long tick, boolean refresh) {
        List<Map<String, Object>> cats = new ArrayList<>(jdbc.queryForList(
                "SELECT id, label FROM studio_daily_category WHERE enabled=1 ORDER BY sort_order, id"));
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
        List<Long> allIds = new ArrayList<>();
        for (int i = 0; i < cats.size(); i++) {
            long cid = lnum(cats.get((start + i) % cats.size()).get("id"));
            List<Long> ids = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE category_id=?", Long.class, cid);
            poolByCat.put(cid, ids);
            allIds.addAll(ids);
        }

        // 三级回退：近 500 去重+今日去重 -> 仅今日去重 -> 排除当前句 -> 唯一句库保底
        for (int level = 0; level < 4; level++) {
            for (Map.Entry<Long, List<Long>> entry : poolByCat.entrySet()) {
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
        return allIds.isEmpty() ? null : allIds.get(0);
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
            out.put("line", lineDto(row));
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
        return m;
    }

    public Map<String, Object> savePrefs(String uid, Map<String, Object> body) {
        Map<String, Object> cur = getPrefs(uid);
        int genEvery = body.get("genEvery") != null ? clamp(inum(body.get("genEvery")), 0, 20) : inum(cur.get("genEvery"));
        boolean commentEnabled = body.get("commentEnabled") != null ? toBool(body.get("commentEnabled")) : Boolean.TRUE.equals(cur.get("commentEnabled"));
        int autoCheckDaily = body.get("autoCheckDaily") != null ? clamp(inum(body.get("autoCheckDaily")), 0, 10) : inum(cur.get("autoCheckDaily"));
        jdbc.update("UPDATE studio_daily_user_pref SET gen_every=?, comment_enabled=?, auto_check_daily=? WHERE uid=?",
                genEvery, commentEnabled ? 1 : 0, autoCheckDaily, uid);
        return getPrefs(uid);
    }

    /* ==================== 分类与句子库 ==================== */

    public List<Map<String, Object>> listCategories() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT c.*, COUNT(l.id) AS line_count, COALESCE(SUM(CASE WHEN l.verified=0 THEN 1 ELSE 0 END),0) AS pending_count " +
                        "FROM studio_daily_category c LEFT JOIN studio_daily_line l ON l.category_id=c.id GROUP BY c.id ORDER BY c.sort_order, c.id");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            int cnt = inum(r.get("line_count"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", lnum(r.get("id")));
            m.put("code", str(r.get("code")));
            m.put("label", str(r.get("label")));
            m.put("enabled", toBool(r.get("enabled")));
            m.put("allowGen", toBool(r.get("allow_gen")));
            m.put("sortOrder", inum(r.get("sort_order")));
            m.put("descr", str(r.get("descr")));
            m.put("lineCount", cnt);
            m.put("pendingCount", inum(r.get("pending_count")));
            m.put("canDelete", cnt == 0);
            m.put("deleteReason", cnt == 0 ? "" : "分类下还有 " + cnt + " 句，不能直接删除；可停用分类，或先移出/清空句子");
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
        return listCategories().stream().filter(c -> label.equals(c.get("label"))).findFirst().orElse(Map.of("label", label));
    }

    public Map<String, Object> listLines(Long categoryId, String status, String origin, String keyword, int page, int size) {
        int p = Math.max(1, page);
        int s = clamp(size, 1, 100);
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE 1=1 ");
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
                "SELECT l.*, c.label AS category_label FROM studio_daily_line l JOIN studio_daily_category c ON c.id=l.category_id" +
                        where + " ORDER BY l.id DESC LIMIT ? OFFSET ?", pageArgs.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) items.add(lineDto(r));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total == null ? 0 : total);
        out.put("page", p);
        out.put("size", s);
        out.put("pendingAll", jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line WHERE verified=0", Long.class));
        out.put("totalAll", jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line", Long.class));
        return out;
    }

    public Map<String, Object> saveLine(Map<String, Object> body) {
        long id = body.get("id") != null ? lnum(body.get("id")) : 0L;
        long catId = body.get("categoryId") != null ? lnum(body.get("categoryId")) : 0L;
        if (jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_category WHERE id=?", Integer.class, catId) == 0) {
            throw new BizException("请选择有效的所属分类");
        }
        String text = str(body.get("text")).trim();
        if (text.isEmpty()) throw new BizException("句子正文不能为空");
        if (text.length() > 1000) throw new BizException("单句请控制在 1000 字以内");
        String hash = DailyLibrarySeeder.hashText(text);
        List<Long> dup = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE text_hash=? AND id<>?", Long.class, hash, id);
        if (!dup.isEmpty()) throw new BizException("这句已在句库中（条目 #" + dup.get(0) + "），请勿重复录入");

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
            if (jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line WHERE id=?", Integer.class, id) == 0) {
                throw new BizException(404, "句子不存在或已被删除");
            }
            jdbc.update("UPDATE studio_daily_line SET category_id=?, text=?, character_name=?, source=?, note=?, original_text=?, tags=?, origin=?, verified=?, check_note=?, text_hash=? WHERE id=?",
                    catId, text, characterName, source, note, originalText, tags, origin, verified ? 1 : 0, checkNote, hash, id);
        } else {
            jdbc.update("INSERT INTO studio_daily_line(category_id, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    catId, text, characterName, source, note, originalText, tags, origin, verified ? 1 : 0, checkNote, hash);
            id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        }
        return getLineDto(id);
    }

    /** 候选采纳批量入库：按归一化哈希去重，跳过已存在句子，返回 saved/duplicates */
    public Map<String, Object> batchAddLines(Map<String, Object> body) {
        Object rawItems = body.get("items");
        List<?> list = rawItems instanceof List<?> l ? l : List.of();
        if (list.isEmpty()) throw new BizException("没有可入库的候选句子");
        if (list.size() > 100) throw new BizException("单次最多批量入库 100 条");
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
            List<Long> exist = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE text_hash=?", Long.class, hash);
            if (!exist.isEmpty()) { duplicates++; continue; }
            try {
                item.put("origin", origin);
                item.put("verified", item.get("verified") != null ? toBool(item.get("verified")) : defaultVerified);
                Map<String, Object> dto = saveLine(item);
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
                "SELECT l.*, c.label AS category_label FROM studio_daily_line l JOIN studio_daily_category c ON c.id=l.category_id WHERE l.id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        return lineDto(rows.get(0));
    }

    public List<Map<String, Object>> effectivePrompts() {
        List<Map<String, Object>> out = new ArrayList<>();
        String[] titles = {"每日一句 · 台词生成", "每日一句 · 出处核对", "每日一句 · 短评", "每日一句 · 原文拆条"};
        String[] keys = PROMPT_SLOTS.toArray(new String[0]);
        for (int i = 0; i < keys.length; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("slotKey", keys[i]);
            m.put("title", titles[i]);
            m.put("content", promptService.getActiveContent(keys[i]));
            out.add(m);
        }
        return out;
    }

    /* ==================== AI 生成 / 核对 / 拆条 ==================== */

    public Map<String, Object> previewGen(Map<String, Object> body) {
        long catId = resolveGenCategoryId(body.get("categoryId"));
        assertAllowGen(catId);
        int count = clamp(body.get("count") != null ? inum(body.get("count")) : 2, 1, 3);
        String theme = str(body.get("theme")).trim();
        AiEngine.ProviderConfig cfg = requireProvider();
        List<Map<String, Object>> items = generateCandidates(catId, count, theme, cfg);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("count", items.size());
        out.put("categoryId", catId);
        return out;
    }

    /** 内部自动出句：AI 生成后入库（origin=ai, verified=0），重复句子跳过并最多补试 1 次 */
    private List<Long> generateAndStore(String uid, long catId, int count, String theme, AiEngine.ProviderConfig cfg) {
        List<Long> createdIds = new ArrayList<>();
        for (int attempt = 0; attempt < 2 && createdIds.size() < count; attempt++) {
            List<Map<String, Object>> candidates = generateCandidates(catId, count, theme, cfg);
            for (Map<String, Object> c : candidates) {
                if (createdIds.size() >= count) break;
                if (Boolean.TRUE.equals(c.get("exists"))) continue;
                try {
                    String hash = DailyLibrarySeeder.hashText(str(c.get("text")));
                    jdbc.update("INSERT INTO studio_daily_line(category_id, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash) VALUES(?,?,?,?,?,?,?,'ai',0,'',?)",
                            catId, str(c.get("text")), cut(str(c.get("characterName")), 80), cut(str(c.get("source")), 120),
                            str(c.get("note")), str(c.get("originalText")), cut(str(c.get("tags")), 255), hash);
                    Long newId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                    createdIds.add(newId);
                } catch (DuplicateKeyException ignored) {
                    // 并发或哈希撞重，跳过
                }
            }
            if (createdIds.isEmpty() && !candidates.isEmpty()) {
                // 全部撞重，下一轮带排除上下文再试一次
                continue;
            }
            break;
        }
        return createdIds;
    }

    private List<Map<String, Object>> generateCandidates(long catId, int count, String theme, AiEngine.ProviderConfig cfg) {
        String sys = promptService.getActiveContent("daily_generate");
        String user = buildGenUserPrompt(catId, count, theme);
        String content = aiEngine.callRich(cfg, sys, user, List.of(), false).content();
        List<Map<String, Object>> raw = extractItems(content);
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> m : raw) {
            String text = str(m.get("text")).trim();
            if (text.isEmpty()) continue;
            String hash = DailyLibrarySeeder.hashText(text);
            if (!seen.add(hash)) continue;
            Map<String, Object> item = normalizeCandidate(m, catId);
            item.put("exists", !jdbc.queryForList("SELECT id FROM studio_daily_line WHERE text_hash=?", hash).isEmpty());
            out.add(item);
        }
        if (out.isEmpty()) throw new BizException("AI 未返回可解析的原句条目（请检查提示词是否要求输出 JSON 数组）");
        return out;
    }

    private String buildGenUserPrompt(long catId, int count, String theme) {
        List<Map<String, Object>> cats = jdbc.queryForList("SELECT label, descr FROM studio_daily_category WHERE id=?", catId);
        String label = cats.isEmpty() ? "" : str(cats.get(0).get("label"));
        String descr = cats.isEmpty() ? "" : str(cats.get(0).get("descr"));
        StringBuilder sb = new StringBuilder();
        sb.append("目标分类：").append(label).append("\n");
        sb.append("分类说明：").append(descr.isEmpty() ? "无" : descr).append("\n");
        sb.append("本次需要条数：").append(count).append("\n");
        if (!theme.isBlank()) sb.append("本次补充要求：").append(theme).append("\n");

        List<Map<String, Object>> dist = jdbc.queryForList(
                "SELECT COALESCE(NULLIF(character_name,''),'未标角色') AS who, COUNT(*) AS cnt FROM studio_daily_line WHERE category_id=? GROUP BY who ORDER BY cnt ASC, who ASC LIMIT 40", catId);
        StringBuilder distSb = new StringBuilder();
        for (Map<String, Object> d : dist) {
            if (distSb.length() > 0) distSb.append("、");
            distSb.append(d.get("who")).append("(").append(d.get("cnt")).append("条)");
        }
        sb.append("已有角色与条数：").append(distSb.length() == 0 ? "暂无" : distSb.toString()).append("\n");

        List<String> recentChars = jdbc.queryForList(
                "SELECT character_name FROM studio_daily_line WHERE category_id=? AND origin='ai' AND character_name<>'' GROUP BY character_name ORDER BY MAX(id) DESC LIMIT 15", String.class, catId);
        sb.append("最近刚写过的角色：").append(recentChars.isEmpty() ? "暂无" : String.join("、", recentChars)).append("\n");

        List<String> queue = jdbc.queryForList(
                "SELECT text FROM studio_daily_line WHERE category_id=? ORDER BY id DESC LIMIT 500", String.class, catId);
        sb.append("最近已出队列（最多 500 句，避免重复原文）：\n");
        for (int i = 0; i < queue.size(); i++) sb.append(i + 1).append(". ").append(queue.get(i)).append("\n");
        return sb.toString();
    }

    public Map<String, Object> previewParse(Map<String, Object> body) {
        String raw = str(body.get("text"));
        if (raw.isBlank()) throw new BizException("请提供要解析的原文文本");
        if (raw.length() > 12000) throw new BizException("原文请控制在 12000 字以内分批导入");
        long catId = body.get("categoryId") != null && lnum(body.get("categoryId")) > 0
                ? lnum(body.get("categoryId")) : defaultCategoryId();
        AiEngine.ProviderConfig cfg = requireProvider();
        String out = aiEngine.callRich(cfg, promptService.getActiveContent("daily_parse"), raw, List.of(), false).content();
        List<Map<String, Object>> rawItems = extractItems(out);
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> m : rawItems) {
            String text = str(m.get("text")).trim();
            if (text.isEmpty()) continue;
            String hash = DailyLibrarySeeder.hashText(text);
            if (!seen.add(hash)) continue;
            Map<String, Object> item = normalizeCandidate(m, catId);
            item.put("exists", !jdbc.queryForList("SELECT id FROM studio_daily_line WHERE text_hash=?", hash).isEmpty());
            items.add(item);
        }
        if (items.isEmpty()) throw new BizException("AI 未从文本中解析出原句条目，请检查原文或提示词");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("count", items.size());
        return result;
    }

    public Map<String, Object> checkLines(Map<String, Object> body, AiEngine.ProviderConfig cfgOverride) {
        AiEngine.ProviderConfig cfg = cfgOverride != null ? cfgOverride : requireProvider();
        List<Map<String, Object>> targets = new ArrayList<>();
        if (body != null && body.get("ids") instanceof List<?> ids && !ids.isEmpty()) {
            List<Long> cleanIds = new ArrayList<>();
            for (Object o : ids) {
                long id = lnum(o);
                if (id > 0 && !checkingLineIds.contains(id)) cleanIds.add(id);
            }
            if (cleanIds.isEmpty()) return checkSummary(0, 0, 0, 0, List.of());
            String placeholders = String.join(",", Collections.nCopies(cleanIds.size(), "?"));
            targets = jdbc.queryForList("SELECT l.*, c.label AS category_label FROM studio_daily_line l JOIN studio_daily_category c ON c.id=l.category_id WHERE l.id IN (" + placeholders + ") ORDER BY l.id ASC LIMIT 10", cleanIds.toArray());
        } else {
            int limit = clamp(body != null && body.get("limit") != null ? inum(body.get("limit")) : 5, 1, 10);
            Long catId = body != null && body.get("categoryId") != null ? lnum(body.get("categoryId")) : null;
            if (catId != null && catId > 0) {
                targets = jdbc.queryForList("SELECT l.*, c.label AS category_label FROM studio_daily_line l JOIN studio_daily_category c ON c.id=l.category_id WHERE l.verified=0 AND l.category_id=? ORDER BY l.id ASC LIMIT ?", catId, limit);
            } else {
                targets = jdbc.queryForList("SELECT l.*, c.label AS category_label FROM studio_daily_line l JOIN studio_daily_category c ON c.id=l.category_id WHERE l.verified=0 ORDER BY l.id ASC LIMIT ?", limit);
            }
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
            String user;
            try { user = "待核对清单（JSON）：\n" + objectMapper.writeValueAsString(payload); }
            catch (Exception e) { throw new BizException("构造核对请求失败"); }

            String out = aiEngine.callRich(cfg, promptService.getActiveContent("daily_check"), user, List.of(), false).content();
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

    public Map<String, Object> verifyManual(Map<String, Object> body) {
        long id = body.get("id") != null ? lnum(body.get("id")) : 0L;
        boolean verified = toBool(body.get("verified"));
        String note = verified ? "" : cut(str(body.get("checkNote")).isEmpty() ? "人工标记待复核" : str(body.get("checkNote")), 255);
        int n = jdbc.update("UPDATE studio_daily_line SET verified=?, check_note=? WHERE id=?", verified ? 1 : 0, note, id);
        if (n == 0) throw new BizException(404, "句子不存在");
        return getLineDto(id);
    }

    /* ==================== 后台自动核对 ==================== */

    private void maybeAutoCheck(String uid, Map<String, Object> pref) {
        int limit = inum(pref.get("autoCheckDaily"));
        if (limit <= 0 || !hasAuthority("content:write")) return;
        AiEngine.ProviderConfig cfg = safeActiveProvider();
        if (cfg == null) return;
        LocalDate today = LocalDate.now();
        int claimed = jdbc.update("UPDATE studio_daily_user_pref SET last_auto_check_date=? WHERE uid=? AND (last_auto_check_date IS NULL OR last_auto_check_date < ?)",
                today, uid, today);
        if (claimed == 0) return;
        CompletableFuture.runAsync(() -> {
            try { checkLines(Map.of("limit", limit), cfg); }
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
