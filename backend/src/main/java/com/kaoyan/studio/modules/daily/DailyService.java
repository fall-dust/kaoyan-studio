package com.kaoyan.studio.modules.daily;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.AiEngine;
import com.kaoyan.studio.modules.ai.AiServiceProviderHolder;
import com.kaoyan.studio.modules.ai.PromptService;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import jakarta.annotation.PreDestroy;

/**
 * 每日一句核心服务：全局共享句库（uid=''） + 按账号隔离的私有句库。
 * 句子分类完全对齐「我的科目 / 我的标签」范式：
 * - 分类是个人命名空间字典（studio_daily_category.uid = 归属人），每人独立 CRUD、改色、启停；
 * - 句子通过 category_code 字符串关联分类（类似 subject_code），并冗余 category_label 快照；
 * - 共享同步时按 (code, 名称快照) 在接收方本地匹配或自动新建（mapOrCreateMyCategory），绝不把作者本地分类 id 写给别人。
 * 提示词一律从 PromptService 读取并原样作为 system prompt 传入，不在代码里追加隐藏规则。
 */
@Service
public class DailyService {
    private static final Logger LOG = LoggerFactory.getLogger(DailyService.class);
    public static final List<String> PROMPT_SLOTS = List.of("daily_generate", "daily_check", "daily_comment", "daily_parse");
    private static final String DEFAULT_COLOR = "#224D48";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final PromptService promptService;
    private final AiModelGateway gateway;
    private final AiServiceProviderHolder providerHolder;
    private final TransactionTemplate txTemplate;
    private final QuoteReferenceResolver quoteReferenceResolver;

    private final Map<String, Object> userLocks = new ConcurrentHashMap<>();
    private final Set<Long> checkingLineIds = ConcurrentHashMap.newKeySet();
    /** 后台自动核对已持久化在 studio_daily_auto_check_job（替代纯内存 Map），此锁串行化本用户核对启动防并发重复。 */
    private final Object autoCheckStartLock = new Object();
    /** 候选生成任务的提交互斥锁（任务状态本身持久化在 studio_daily_gen_job，重启不丢、历史可查） */
    private final Map<String, Object> genSubmitLocks = new ConcurrentHashMap<>();
    /** 僵尸 RUNNING 任务收割节流时间戳（避免每次轮询都执行 UPDATE） */
    private final Map<String, Long> lastGenReapAt = new ConcurrentHashMap<>();
    /** 公共句查重索引缓存：列表翻页、查重、投稿校验共用，按 (COUNT, MAX(id)) 签名复用，避免每次全量重算。 */
    private final Object publicIndexLock = new Object();
    private volatile PublicDedupIndex publicIndexCache;
    private volatile String publicIndexSig = "";
    private volatile long publicIndexBuiltAt;
    private final ExecutorService genExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "daily-gen-worker");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService autoCheckExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "daily-auto-check-worker");
        t.setDaemon(true);
        return t;
    });
    /** 首页 AI 短评专用线程池：短评是装饰性产物，绝不阻塞「换一句」请求。 */
    private final ExecutorService commentExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "daily-comment-worker");
        t.setDaemon(true);
        return t;
    });
    /** 正在后台生成短评的抽取记录 id，避免同一 draw 被重复提交两次 AI 调用。 */
    private final Set<Long> commentingDrawIds = ConcurrentHashMap.newKeySet();
    /** 首页「每 N 次 AI 现写」专用线程池：与用户主动提交的生成任务隔离，互不抢占。 */
    private final ExecutorService homeGenExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "daily-home-gen-worker");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void shutdownExecutors() {
        genExecutor.shutdownNow();
        autoCheckExecutor.shutdownNow();
        commentExecutor.shutdownNow();
        homeGenExecutor.shutdownNow();
    }

    public DailyService(JdbcTemplate jdbc, ObjectMapper objectMapper, PromptService promptService,
                        AiModelGateway gateway, AiServiceProviderHolder providerHolder,
                        PlatformTransactionManager txManager, QuoteReferenceResolver quoteReferenceResolver) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.promptService = promptService;
        this.gateway = gateway;
        this.providerHolder = providerHolder;
        this.txTemplate = new TransactionTemplate(txManager);
        this.quoteReferenceResolver = quoteReferenceResolver;
    }

    /** 服务重启后，把上次进程中未跑完的 RUNNING 任务标记为失败并置为未读，让用户能看到原因并重试，绝不悄悄消失。 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterruptedGenJobs() {
        try {
            jdbc.update("UPDATE studio_daily_gen_job SET status='FAILED', percent=0, "
                    + "detail='后端服务重启导致任务中断', error_message='后端服务重启导致任务中断，未产生结果，请点击「重试」重新生成', "
                    + "finished_at=NOW(3), updated_at=NOW(3), seen=0 WHERE status='RUNNING'");
        } catch (Exception e) {
            LOG.warn("恢复中断的每日一句生成任务时跳过：{}", e.getMessage());
        }
        recoverInterruptedAutoCheckJobs();
    }

    /** 服务重启后把未跑完的自动核对 RUNNING 标为 FAILED 并写明原因，绝不悄悄消失或吞掉。 */
    public void recoverInterruptedAutoCheckJobs() {
        try {
            jdbc.update("UPDATE studio_daily_auto_check_job SET status='FAILED', percent=0, "
                    + "detail='后端服务重启导致核对中断', error_message='后端服务重启导致核对中断，尚未完成，可点击「重试」重新核对', "
                    + "finished_at=NOW(3), updated_at=NOW(3) WHERE status='RUNNING'");
        } catch (Exception e) {
            LOG.warn("恢复中断的每日一句自动核对任务时跳过：{}", e.getMessage());
        }
    }

    /**
     * 运行中核对任务兜底：线程异常中断且服务未重启时，RUNNING 超过 30 分钟自动置 FAILED，
     * 避免 studio_daily_auto_check_job 的「每用户唯一 RUNNING」约束长期挡住后续核对。
     */
    private void reapStaleAutoChecks(String uid) {
        if (uid == null || uid.isEmpty()) return;
        try {
            jdbc.update("UPDATE studio_daily_auto_check_job SET status='FAILED', percent=0, detail='核对超时中断', "
                    + "error_message='核对超时中断（可能服务重启或线程异常），可点击「重试」重新核对', finished_at=NOW(3), updated_at=NOW(3) "
                    + "WHERE uid=? AND status='RUNNING' AND updated_at < DATE_SUB(NOW(3), INTERVAL 30 MINUTE)", uid);
        } catch (Exception e) {
            LOG.warn("清理超时自动核对任务时跳过：{}", e.getMessage());
        }
    }

    /* ==================== 首页出句 ==================== */

    public Map<String, Object> today(String uid) {
        Map<String, Object> row = latestTodayRow(uid);
        if (row == null) {
            return next(uid, false);
        }
        Map<String, Object> pref = getPrefs(uid);
        // 服务重启或线程异常导致短评遗留在「未尝试」状态时，重新补派一次后台生成，避免首页永久空着
        if (Boolean.TRUE.equals(pref.get("commentEnabled")) && str(row.get("draw_comment")).isEmpty()
                && inum(row.get("comment_tried")) == 0) {
            Long drawId = lnum(row.get("draw_id"));
            Long lineId = lnum(row.get("id"));
            if (drawId > 0 && lineId > 0) enqueueComment(uid, drawId, lineId);
        }
        return payloadOfRow(row, pref, "");
    }

    /**
     * 「换一句」：只在请求线程里做本地句库抽取与落库（毫秒级）。
     * AI 短评与「每 N 次 AI 现写」一律转后台任务，既不把模型延迟压到出句请求上，
     * 也不在用户级锁内等待模型返回，避免一次慢调用阻塞该用户后续所有出句。
     */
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

            Long chosenLineId = pickFromLibrary(uid, nextTick, pref);
            if (chosenLineId == null) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("line", null);
                empty.put("draw", null);
                empty.putAll(prefSummary(pref));
                empty.put("genError", "当前抽句范围内没有句子，请到「我的专属句库」添加句子、调整抽句来源或启用更多我的分类");
                return empty;
            }

            jdbc.update("UPDATE studio_daily_user_pref SET draw_tick=? WHERE uid=?", nextTick, uid);
            Integer maxSeq = jdbc.queryForObject("SELECT COALESCE(MAX(seq),0) FROM studio_daily_draw WHERE uid=? AND draw_date=?",
                    Integer.class, uid, LocalDate.now());
            int seq = (maxSeq == null ? 0 : maxSeq) + 1;
            jdbc.update("INSERT INTO studio_daily_draw(uid, draw_date, seq, tick, line_id, from_source, comment, comment_tried) VALUES(?,?,?,?,?,?, '', 0)",
                    uid, LocalDate.now(), seq, nextTick, chosenLineId, "library");
            Long drawId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);

            // 到「每 N 次」轮次时排队一次后台 AI 现写：本轮仍先给句库原句，AI 产物异步写入私有句库
            boolean genQueued = refresh && genEvery > 0 && nextTick % genEvery == 0
                    && hasAuthority("ai:use") && enqueueHomeGenSupplement(uid, pref);
            if (commentEnabled) enqueueComment(uid, drawId, chosenLineId);
            maybeAutoCheck(uid, pref);

            Map<String, Object> payload = payloadOfRow(drawRowById(uid, drawId), getPrefs(uid), "");
            payload.put("genQueued", genQueued);
            if (genQueued) {
                payload.put("genQueuedHint", "AI 正在后台为你新写 1 句到「我的专属句库」，不阻塞本次出句，稍后可到句库查看");
            }
            return payload;
        }
    }

    /**
     * 首页「每 N 次 AI 现写」的后台任务：先同步占用分类轮换游标（保证多次点击轮换一致），
     * 再把生成流水线丢给后台线程执行，产物以 origin=ai / verified=0 写入本人私有句库。
     * 返回是否成功排队（未配置模型或抛出异常时返回 false，不影响本次出句）。
     */
    private boolean enqueueHomeGenSupplement(String uid, Map<String, Object> pref) {
        try {
            ensureSeeded(uid);
            List<Map<String, Object>> genCats = jdbc.queryForList(
                    "SELECT code, label FROM studio_daily_category WHERE uid=? AND enabled=1 AND allow_gen=1 ORDER BY sort_order, id", uid);
            if (genCats.isEmpty()) return false;
            int genCursor = inum(pref.get("genCursor"));
            Map<String, Object> targetCat = genCats.get(Math.floorMod(genCursor, genCats.size()));
            String catCode = str(targetCat.get("code"));
            String catLabel = str(targetCat.get("label"));
            jdbc.update("UPDATE studio_daily_user_pref SET gen_cursor=? WHERE uid=?", genCursor + 1, uid);
            homeGenExecutor.execute(() -> {
                try {
                    AiEngine.ProviderConfig cfg = safeProviderFor(uid);
                    if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) return;
                    generateAndStore(catCode, catLabel, 1, "", cfg, uid);
                } catch (Exception e) {
                    LOG.warn("首页每日一句后台补句失败 uid={} cat={}: {}", uid, catCode, e.getMessage());
                }
            });            return true;
        } catch (Exception e) {
            LOG.warn("首页每日一句补句排队失败 uid={}: {}", uid, e.getMessage());
            return false;
        }
    }

    /** 把某次抽取的 AI 短评丢到后台生成；同一 draw 只会有一个在途任务，失败也会写 comment_tried=1 不永久挂起。 */
    private void enqueueComment(String uid, long drawId, long lineId) {
        if (!commentingDrawIds.add(drawId)) return;
        try {
            commentExecutor.execute(() -> {
                try {
                    ensureComment(uid, drawId, lineId, safeProviderFor(uid));
                } catch (Exception e) {
                    LOG.warn("每日一句短评后台生成失败 drawId={}: {}", drawId, e.getMessage());
                    try {
                        jdbc.update("UPDATE studio_daily_draw SET comment_tried=1 WHERE id=?", drawId);
                    } catch (Exception ignored) { /* 落库失败只影响短评展示 */ }
                } finally {
                    commentingDrawIds.remove(drawId);
                }
            });
        } catch (Exception rejected) {
            commentingDrawIds.remove(drawId);
            try {
                jdbc.update("UPDATE studio_daily_draw SET comment_tried=1 WHERE id=?", drawId);
            } catch (Exception ignored) { /* 线程池已关闭（停机中）时静默跳过 */ }
        }
    }

    private void ensureComment(String uid, long drawId, long lineId, AiEngine.ProviderConfig cfg) {
        try {
            List<Map<String, Object>> draws = jdbc.queryForList(
                    "SELECT comment, comment_tried FROM studio_daily_draw WHERE id=?", drawId);
            if (draws.isEmpty()) return;
            // 幂等：已有短评或已尝试过（成功/失败）都不再重复调用模型
            if (!str(draws.get(0).get("comment")).isEmpty() || inum(draws.get(0).get("comment_tried")) == 1) return;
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
            PromptService.RenderedPrompt rp = promptService.renderForLearner("daily_comment", vars, uid, true);
            String content = callDailyAi(uid, cfg, rp);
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
        ensureSeeded(uid);
        String drawScope = String.valueOf(pref.getOrDefault("drawScope", "mix"));
        List<Map<String, Object>> cats = new ArrayList<>();
        if ("public".equals(drawScope)) {
            // 只抽公共句库：按公共库实际出现的所有分类代码抽取（含未同步到本地的分类代码）
            cats.addAll(jdbc.queryForList("SELECT DISTINCT category_code AS code, MAX(category_label) AS label FROM studio_daily_line WHERE uid='' GROUP BY category_code ORDER BY category_code"));
        } else {
            cats.addAll(jdbc.queryForList("SELECT code, label FROM studio_daily_category WHERE uid=? AND enabled=1 ORDER BY sort_order, id", uid));
        }
        cats.removeIf(c -> str(c.get("code")).isEmpty());
        if (cats.isEmpty()) return null;
        long epochDay = LocalDate.now().toEpochDay();
        Collections.shuffle(cats, new Random(epochDay * 131L + uid.hashCode()));
        int start = Math.floorMod(tick, cats.size());

        // 近期/今日已抽按文本指纹排重：同一句的公共版与私有原句不会被当成两句反复抽到
        Set<String> recentNorm = new HashSet<>(jdbc.queryForList(
                "SELECT DISTINCT COALESCE(NULLIF(l.norm_hash,''), l.text_hash) FROM studio_daily_draw d " +
                "INNER JOIN studio_daily_line l ON l.id=d.line_id WHERE d.uid=? AND d.id IN (" +
                "SELECT id FROM (SELECT d2.id FROM studio_daily_draw d2 WHERE d2.uid=? ORDER BY d2.id DESC LIMIT 500) t)",
                String.class, uid, uid));
        Set<String> usedTodayNorm = new HashSet<>(jdbc.queryForList(
                "SELECT DISTINCT COALESCE(NULLIF(l.norm_hash,''), l.text_hash) FROM studio_daily_draw d " +
                "INNER JOIN studio_daily_line l ON l.id=d.line_id WHERE d.uid=? AND d.draw_date=?",
                String.class, uid, LocalDate.now()));
        Map<String, Object> last = latestTodayRow(uid);
        Long currentLineId = last == null ? null : lnum(last.get("id"));
        String currentNorm = currentLineId == null ? "" : str(jdbc.queryForObject(
                "SELECT COALESCE(NULLIF(norm_hash,''), text_hash) FROM studio_daily_line WHERE id=?", String.class, currentLineId));

        Map<Long, String> normById = new HashMap<>();
        Map<String, List<Long>> poolByCat = new LinkedHashMap<>();
        Map<String, List<Long>> fallbackByCat = new LinkedHashMap<>();
        Set<String> seenPrimaryNorm = new HashSet<>();
        Set<String> seenFallbackNorm = new HashSet<>();
        List<Long> allFallback = new ArrayList<>();
        for (int i = 0; i < cats.size(); i++) {
            String code = str(cats.get((start + i) % cats.size()).get("code"));
            // 先放公共已核版，再放私有句：相同文本指纹只进池一次，优先抽已核公共版
            if ("mine".equals(drawScope)) {
                addRowsToPool("SELECT id, COALESCE(NULLIF(norm_hash,''), text_hash) AS nh FROM studio_daily_line WHERE category_code=? AND uid=?",
                        new Object[]{code, uid}, poolByCat, code, seenPrimaryNorm, normById);
            } else if ("public".equals(drawScope)) {
                addRowsToPool("SELECT id, COALESCE(NULLIF(norm_hash,''), text_hash) AS nh FROM studio_daily_line WHERE category_code=? AND uid='' AND verified=1",
                        new Object[]{code}, poolByCat, code, seenPrimaryNorm, normById);
            } else {
                addRowsToPool("SELECT id, COALESCE(NULLIF(norm_hash,''), text_hash) AS nh FROM studio_daily_line WHERE category_code=? AND uid='' AND verified=1",
                        new Object[]{code}, poolByCat, code, seenPrimaryNorm, normById);
                addRowsToPool("SELECT id, COALESCE(NULLIF(norm_hash,''), text_hash) AS nh FROM studio_daily_line WHERE category_code=? AND uid=?",
                        new Object[]{code, uid}, poolByCat, code, seenPrimaryNorm, normById);
            }
            seenFallbackNorm.addAll(seenPrimaryNorm);
            addRowsToPool("SELECT id, COALESCE(NULLIF(norm_hash,''), text_hash) AS nh FROM studio_daily_line WHERE category_code=? AND uid=''",
                    new Object[]{code}, fallbackByCat, code, seenFallbackNorm, normById);
            if ("mix".equals(drawScope) || "mine".equals(drawScope)) {
                addRowsToPool("SELECT id, COALESCE(NULLIF(norm_hash,''), text_hash) AS nh FROM studio_daily_line WHERE category_code=? AND uid=?",
                        new Object[]{code, uid}, fallbackByCat, code, seenFallbackNorm, normById);
            }
            allFallback.addAll(fallbackByCat.getOrDefault(code, List.of()));
        }

        Long picked = pickFromPools(poolByCat, 0, 3, recentNorm, usedTodayNorm, currentLineId, currentNorm, normById, epochDay, tick);
        if (picked != null) return picked;
        Long fb = pickFromPools(fallbackByCat, 0, 3, recentNorm, usedTodayNorm, currentLineId, currentNorm, normById, epochDay, tick);
        if (fb != null) return fb;
        return allFallback.isEmpty() ? null : allFallback.get(0);
    }

    private void addRowsToPool(String sql, Object[] args, Map<String, List<Long>> poolByCat, String code,
                               Set<String> seenNorm, Map<Long, String> normById) {
        List<Long> bucket = poolByCat.computeIfAbsent(code, k -> new ArrayList<>());
        for (Map<String, Object> r : jdbc.queryForList(sql, args)) {
            Long id = lnum(r.get("id"));
            String nh = str(r.get("nh"));
            if (nh.isEmpty()) nh = "id:" + id;
            if (!seenNorm.add(nh)) continue;
            normById.put(id, nh);
            bucket.add(id);
        }
    }

    private Long pickFromPools(Map<String, List<Long>> pools, int minLevel, int maxLevel, Set<String> recentNorm,
                               Set<String> usedTodayNorm, Long currentLineId, String currentNorm,
                               Map<Long, String> normById, long epochDay, long tick) {
        for (int level = minLevel; level <= maxLevel; level++) {
            for (Map.Entry<String, List<Long>> entry : pools.entrySet()) {
                List<Long> candidates = new ArrayList<>();
                for (Long id : entry.getValue()) {
                    String nh = normById.getOrDefault(id, "id:" + id);
                    if (level <= 0 && recentNorm.contains(nh)) continue;
                    if (level <= 1 && usedTodayNorm.contains(nh)) continue;
                    if (level <= 2 && (id.equals(currentLineId) || (!currentNorm.isEmpty() && currentNorm.equals(nh)))) continue;
                    candidates.add(id);
                }
                if (!candidates.isEmpty()) {
                    Collections.shuffle(candidates, new Random(epochDay * 1000003L + tick * 31L + entry.getKey().hashCode()));
                    return candidates.get(0);
                }
            }
        }
        return null;
    }

    private Map<String, Object> latestTodayRow(String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.id AS draw_id, d.draw_date, d.seq, d.tick, d.from_source, d.comment AS draw_comment, l.* " +
                        "FROM studio_daily_draw d JOIN studio_daily_line l ON l.id=d.line_id " +
                        "WHERE d.uid=? AND d.draw_date=? ORDER BY d.seq DESC, d.id DESC LIMIT 1",
                uid, LocalDate.now());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> drawRowById(String uid, Long drawId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.id AS draw_id, d.draw_date, d.seq, d.tick, d.from_source, d.comment AS draw_comment, l.* " +
                        "FROM studio_daily_draw d JOIN studio_daily_line l ON l.id=d.line_id " +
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
            attachCategoryLabels(List.of(lineMap));
            attachFeedback(List.of(lineMap));
            out.put("line", lineMap);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("id", lnum(row.get("draw_id")));
            d.put("date", String.valueOf(row.get("draw_date")));
            d.put("seq", inum(row.get("seq")));
            d.put("tick", lnum(row.get("tick")));
            d.put("from", str(row.get("from_source")));
            d.put("comment", str(row.get("draw_comment")));
            // 短评已改为后台生成：前端据此做有限次轻量轮询，不用整页刷新
            d.put("commentPending", Boolean.TRUE.equals(pref.get("commentEnabled"))
                    && str(row.get("draw_comment")).isEmpty() && inum(row.get("comment_tried")) == 0);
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
        return m;
    }

    public Map<String, Object> savePrefs(String uid, Map<String, Object> body) {
        Map<String, Object> cur = getPrefs(uid);
        int genEvery = body.get("genEvery") != null ? clamp(inum(body.get("genEvery")), 0, 20) : inum(cur.get("genEvery"));
        boolean commentEnabled = body.get("commentEnabled") != null ? toBool(body.get("commentEnabled")) : Boolean.TRUE.equals(cur.get("commentEnabled"));
        int autoCheckDaily = body.get("autoCheckDaily") != null ? clamp(inum(body.get("autoCheckDaily")), 0, 10) : inum(cur.get("autoCheckDaily"));
        String drawScope = body.get("drawScope") != null ? String.valueOf(body.get("drawScope")) : String.valueOf(cur.get("drawScope"));
        if (!Set.of("mix", "mine", "public").contains(drawScope)) drawScope = "mix";

        jdbc.update("UPDATE studio_daily_user_pref SET gen_every=?, comment_enabled=?, auto_check_daily=?, draw_scope=? WHERE uid=?",
                genEvery, commentEnabled ? 1 : 0, autoCheckDaily, drawScope, uid);
        return getPrefs(uid);
    }

    /* ==================== 我的分类（个人命名空间，按 uid 隔离） ==================== */

    /** 首次初始化播种系统默认分类模板（uid='' 的 real/wangzhe/yuanshen），只播一次，用户主动删除后不复活。 */
    public void ensureSeeded(String uid) {
        if (uid == null || uid.isBlank()) return;
        jdbc.update("INSERT IGNORE INTO studio_daily_user_pref(uid, cat_seeded) VALUES(?, 0)", uid);
        Integer seeded = jdbc.queryForObject("SELECT cat_seeded FROM studio_daily_user_pref WHERE uid=?", Integer.class, uid);
        if (seeded != null && seeded == 1) return;
        synchronized (("daily-cat-seed:" + uid).intern()) {
            Integer again = jdbc.queryForObject("SELECT cat_seeded FROM studio_daily_user_pref WHERE uid=?", Integer.class, uid);
            if (again != null && again == 1) return;
            jdbc.update("INSERT IGNORE INTO studio_daily_category(uid, code, label, enabled, allow_gen, descr, color, sort_order) " +
                            "SELECT ?, code, label, enabled, allow_gen, descr, color, sort_order FROM studio_daily_category WHERE uid=''",
                    uid);
            jdbc.update("UPDATE studio_daily_user_pref SET cat_seeded=1 WHERE uid=?", uid);
        }
    }

    private Map<String, Object> categoryRow(long catId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_daily_category WHERE id=?", catId);
        if (rows.isEmpty()) throw new BizException(404, "分类不存在或已被删除");
        return rows.get(0);
    }

    private Map<String, Object> myCategoryByCode(String uid, String code) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_daily_category WHERE uid=? AND code=? LIMIT 1", uid, code);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static String validColor(Object raw, String fallback) {
        String s = str(raw).trim();
        return s.matches("#[0-9a-fA-F]{6}") ? s : fallback;
    }

    private static String validCodeToken(Object raw) {
        String s = str(raw).trim();
        return s.matches("[a-zA-Z0-9_-]{1,64}") ? s : "";
    }

    public List<Map<String, Object>> listCategories(String uid) {
        ensureSeeded(uid);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT c.* FROM studio_daily_category c WHERE c.uid=? ORDER BY c.sort_order, c.id", uid);
        // 聚合统计：我的私有句按 (uid, category_code) 计数，公共句按 category_code 计数（避免 N+1 查询）
        Map<String, Integer> myCntMap = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT category_code, COUNT(*) AS cnt FROM studio_daily_line WHERE uid=? GROUP BY category_code", uid)) {
            myCntMap.put(str(r.get("category_code")), inum(r.get("cnt")));
        }
        Map<String, Integer> pubCntMap = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT category_code, COUNT(*) AS cnt FROM studio_daily_line WHERE uid='' GROUP BY category_code")) {
            pubCntMap.put(str(r.get("category_code")), inum(r.get("cnt")));
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String code = str(r.get("code"));
            int myCnt = myCntMap.getOrDefault(code, 0);
            int pubCnt = pubCntMap.getOrDefault(code, 0);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", lnum(r.get("id")));
            m.put("code", code);
            m.put("label", str(r.get("label")));
            m.put("color", str(r.get("color")).isEmpty() ? DEFAULT_COLOR : str(r.get("color")));
            m.put("enabled", toBool(r.get("enabled")));
            m.put("allowGen", toBool(r.get("allow_gen")));
            m.put("sortOrder", inum(r.get("sort_order")));
            m.put("descr", str(r.get("descr")));
            m.put("lineCount", pubCnt);
            m.put("myCount", myCnt);
            m.put("canEdit", true);
            // 删除阻断只算本人挂在该分类下的私有句（对齐我的科目经验：不拿公共对象剥夺个人删除权）
            m.put("canDelete", myCnt == 0);
            m.put("deleteReason", myCnt == 0 ? "" : "该分类下还有你的 " + myCnt + " 句私有句，请先移出到其他分类或删除这些句子后再删分类（也可先关闭「我抽这一类」）");
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> saveCategory(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        ensureSeeded(uid);
        String label = str(body.get("label")).trim();
        if (label.isEmpty()) throw new BizException("分类名称不能为空");
        if (label.length() > 80) throw new BizException("分类名称请控制在 80 字以内");
        String descr = str(body.get("descr"));
        boolean enabled = body.get("enabled") == null || toBool(body.get("enabled"));
        boolean allowGen = body.get("allowGen") == null || toBool(body.get("allowGen"));
        int sortOrder = body.get("sortOrder") != null ? inum(body.get("sortOrder")) : 100;
        String color = validColor(body.get("color"), DEFAULT_COLOR);

        long id = body.get("id") != null ? lnum(body.get("id")) : 0L;
        long savedId;
        if (id > 0) {
            Map<String, Object> cur = categoryRow(id);
            if (!uid.equals(str(cur.get("uid")))) throw new BizException(403, "只能修改你自己名下的分类");
            String code = str(cur.get("code"));
            if ("real".equals(code) && allowGen) throw new BizException("「真实语录」内置保护原句真实性，不允许开启 AI 补句");
            Integer dup = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_category WHERE uid=? AND label=? AND id<>?",
                    Integer.class, uid, label, id);
            if (dup != null && dup > 0) throw new BizException("你的分类里已存在同名「" + label + "」");
            jdbc.update("UPDATE studio_daily_category SET label=?, descr=?, color=?, enabled=?, allow_gen=?, sort_order=? WHERE id=? AND uid=?",
                    label, descr, color, enabled ? 1 : 0, allowGen ? 1 : 0, sortOrder, id, uid);
            savedId = id;
        } else {
            Integer dup = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_category WHERE uid=? AND label=?",
                    Integer.class, uid, label);
            if (dup != null && dup > 0) throw new BizException("你的分类里已存在同名「" + label + "」");
            String code = newLocalCode();
            if ("real".equals(code)) allowGen = false;
            jdbc.update("INSERT INTO studio_daily_category(uid, code, label, descr, color, enabled, allow_gen, sort_order) VALUES(?,?,?,?,?,?,?,?)",
                    uid, code, label, descr, color, enabled ? 1 : 0, allowGen ? 1 : 0, sortOrder);
            savedId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        }
        final long fid = savedId;
        return listCategories(uid).stream().filter(c -> fid == lnum(c.get("id"))).findFirst().orElse(Map.of("id", fid, "label", label));
    }

    public List<Map<String, Object>> batchSetCategoryEnabled(Map<String, Object> body) {
        String uid = CurrentUser.uid();
        ensureSeeded(uid);
        if (!(body.get("ids") instanceof List<?> list) || list.isEmpty()) throw new BizException("请至少勾选一个个人抽句分类");
        List<Long> ids = list.stream().map(DailyService::lnum).filter(v -> v > 0).distinct().toList();
        String in = "(" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
        List<Object> args = new ArrayList<>();
        args.add(uid);
        args.addAll(ids);
        Integer own = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_category WHERE uid=? AND id IN " + in, Integer.class, args.toArray());
        if (own == null || own != ids.size()) throw new BizException(403, "只能设置自己名下的分类");
        List<Object> uargs = new ArrayList<>(ids);
        uargs.add(uid);
        jdbc.update("UPDATE studio_daily_category SET enabled = IF(id IN " + in + ", 1, 0) WHERE uid=?",
                uargs.toArray());
        return listCategories(uid);
    }

    public List<Map<String, Object>> publicCategoryTags(String uid) {
        Map<String, String> myCodes = new HashMap<>();
        Map<String, String> myLabels = new HashMap<>();
        if (uid != null && !uid.isBlank()) {
            for (Map<String, Object> r : jdbc.queryForList("SELECT code, label FROM studio_daily_category WHERE uid=?", uid)) {
                myCodes.put(str(r.get("code")), str(r.get("label")));
                myLabels.put(str(r.get("label")), str(r.get("code")));
            }
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT category_code AS code, MAX(category_label) AS label, COUNT(*) AS lineCount FROM studio_daily_line WHERE uid='' GROUP BY category_code ORDER BY lineCount DESC, category_code");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String code = str(r.get("code"));
            String label = str(r.get("label"));
            String localCode = myCodes.containsKey(code) ? code : myLabels.get(label);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", code);
            m.put("label", label);
            m.put("lineCount", inum(r.get("lineCount")));
            m.put("inMyCats", localCode != null);
            m.put("localCode", localCode != null ? localCode : "");
            out.add(m);
        }
        return out;
    }

    /** 把公共句库中出现而本人尚未有的分类，按快照同步到本人分类字典（缺则自动新建，已存在则复用）。 */
    public Map<String, Object> syncPublicCategories(String uid) {
        ensureSeeded(uid);
        int created = 0, existed = 0;
        for (Map<String, Object> tag : publicCategoryTags(uid)) {
            if (Boolean.TRUE.equals(tag.get("inMyCats"))) { existed++; continue; }
            Map<String, Object> r = mapOrCreateMyCategory(uid, str(tag.get("code")), str(tag.get("label")), DEFAULT_COLOR, "");
            if (Boolean.TRUE.equals(r.get("created"))) created++; else existed++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        out.put("existed", existed);
        out.put("items", listCategories(uid));
        return out;
    }

    /**
     * 共享同步核心（对标 TagService.mapOrCreateMyTag / SubjectDictService.labelOf）：
     * 按目标用户本地字典的 code 或名称匹配；匹配不到则在 targetUid 名下新建。
     * 返回本地 {code, label, created}——绝不返回或写入作者本地的分类行 id。
     */
    public Map<String, Object> mapOrCreateMyCategory(String targetUid, String rawCode, String rawLabel, String rawColor, String rawDescr) {
        ensureSeeded(targetUid);
        String label = rawLabel == null ? "" : rawLabel.trim();
        if (label.length() > 80) label = label.substring(0, 80);
        if (label.isEmpty()) label = "默认分类";
        String color = validColor(rawColor, DEFAULT_COLOR);
        String descr = rawDescr == null ? "" : cut(rawDescr, 300);

        String inCode = validCodeToken(rawCode);
        if (!inCode.isEmpty()) {
            Map<String, Object> byCode = myCategoryByCode(targetUid, inCode);
            if (byCode != null) return mapOfCat(str(byCode.get("code")), str(byCode.get("label")), false);
        }
        List<Map<String, Object>> byName = jdbc.queryForList("SELECT code, label FROM studio_daily_category WHERE uid=? AND label=? LIMIT 1", targetUid, label);
        if (!byName.isEmpty()) return mapOfCat(str(byName.get(0).get("code")), str(byName.get(0).get("label")), false);

        String newCode = !inCode.isEmpty() && myCategoryByCode(targetUid, inCode) == null ? inCode : newLocalCode();
        boolean allowGen = !"real".equals(newCode);
        Integer maxOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 100) FROM studio_daily_category WHERE uid=?", Integer.class, targetUid);
        jdbc.update("INSERT INTO studio_daily_category(uid, code, label, descr, color, enabled, allow_gen, sort_order) VALUES(?,?,?,?,?,1,?,?)",
                targetUid, newCode, label, descr, color, allowGen ? 1 : 0, (maxOrder == null ? 100 : maxOrder) + 10);
        return mapOfCat(newCode, label, true);
    }

    private static Map<String, Object> mapOfCat(String code, String label, boolean created) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("label", label);
        m.put("created", created);
        return m;
    }

    private String newLocalCode() {
        return "c-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private String defaultCategoryCode(String ownerUid) {
        List<String> ids = jdbc.queryForList("SELECT code FROM studio_daily_category WHERE uid=? ORDER BY sort_order, id LIMIT 1", String.class, ownerUid);
        if (!ids.isEmpty()) return ids.get(0);
        ensureSeeded(ownerUid);
        List<String> retry = jdbc.queryForList("SELECT code FROM studio_daily_category WHERE uid=? ORDER BY sort_order, id LIMIT 1", String.class, ownerUid);
        if (!retry.isEmpty()) return retry.get(0);
        throw new BizException("请先创建一个我的分类");
    }

    /** 解析写入目标句库时的分类（code, label）：公共句使用执行管理员本人分类字典，私有句使用归属人本人分类字典。 */
    private Map<String, String> resolveCatForWrite(String ownerUid, Map<String, Object> body) {
        String editorUid = ownerUid != null && !ownerUid.isEmpty() ? ownerUid : CurrentUser.uid();
        String code = str(body.get("categoryCode")).trim();
        if (code.isEmpty()) code = defaultCategoryCode(editorUid);
        Map<String, Object> myCat = myCategoryByCode(editorUid, code);
        if (myCat != null) return mapOfStrings(myCat);

        // 分类不在本地字典（例如直接编辑一条外部 code 的公共句）：按快照映射/新建到本人字典
        String label = str(body.get("categoryLabel")).trim();
        if (label.isEmpty()) {
            List<String> labels = jdbc.queryForList("SELECT category_label FROM studio_daily_line WHERE category_code=? LIMIT 1", String.class, code);
            label = labels.isEmpty() || labels.get(0).isEmpty() ? code : labels.get(0);
        }
        Map<String, Object> mapped = mapOrCreateMyCategory(editorUid, code, label, DEFAULT_COLOR, "");
        return mapOfStrings(str(mapped.get("code")), str(mapped.get("label")));
    }

    private static Map<String, String> mapOfStrings(Map<String, Object> row) {
        return mapOfStrings(str(row.get("code")), str(row.get("label")));
    }

    private static Map<String, String> mapOfStrings(String code, String label) {
        Map<String, String> m = new HashMap<>();
        m.put("code", code);
        m.put("label", label);
        return m;
    }

    /* ==================== 句子库 CRUD ==================== */

    private String scopeWhere(String scope, List<Object> args) {
        String s = scope == null || scope.isBlank() ? "public" : scope;
        if ("mine".equals(s)) {
            args.add(CurrentUser.uid());
            return " AND l.uid<>'' AND l.uid=? ";
        }
        if ("inbox".equals(s)) {
            if (!hasAuthority("content:write") && !hasAuthority("system:admin")) throw new BizException(403, "投稿收编列表仅内容管理员可查看");
            return " AND l.uid<>'' AND l.recommend_status='requested' ";
        }
        return " AND l.uid='' ";
    }

    private String targetOwnerUid(String targetScope) {
        return targetOwnerUid(targetScope, CurrentUser.uidOrNull(),
                hasAuthority("content:write") || hasAuthority("system:admin"));
    }

    /** 显式传入请求人 uid 与权限，供后台线程在无 SecurityContext 时复用请求上下文。 */
    private String targetOwnerUid(String targetScope, String requesterUid, boolean canWrite) {
        String s = targetScope == null ? "" : targetScope.trim();
        if (s.isEmpty()) s = canWrite ? "public" : "mine";
        if ("public".equals(s)) {
            if (!canWrite) throw new BizException(403, "写入全站公共句库需要内容写入权限（content:write）；请写入「我的专属句库」");
            return "";
        }
        if ("mine".equals(s)) return requesterUid;
        throw new BizException("未知的句库目标类型：" + s);
    }

    public Map<String, Object> listLines(String categoryCode, String status, String origin, String keyword, String scope, int page, int size) {
        int p = Math.max(1, page);
        int s = clamp(size, 1, 100);
        List<Object> args = new ArrayList<>();
        String scopeSql = scopeWhere(scope, args);
        StringBuilder where = new StringBuilder(" WHERE 1=1 ").append(scopeSql);

        String codeFilter = categoryCode != null ? categoryCode.trim() : "";
        if (!codeFilter.isEmpty()) { where.append(" AND l.category_code=? "); args.add(codeFilter); }
        if ("pending".equals(status)) where.append(" AND l.verified=0 ");
        else if ("verified".equals(status)) where.append(" AND l.verified=1 ");
        else if ("suspect".equals(status)) where.append(" AND l.verified=0 AND l.check_note IS NOT NULL AND l.check_note<>'' ");
        else if ("feedback".equals(status)) where.append(" AND EXISTS (SELECT 1 FROM studio_daily_line_feedback f WHERE f.line_id=l.id AND f.status='open') ");
        if (origin != null && !origin.isBlank() && !"all".equals(origin)) { where.append(" AND l.origin=? "); args.add(origin); }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (l.text LIKE ? OR l.character_name LIKE ? OR l.source LIKE ? OR l.note LIKE ? OR l.tags LIKE ? OR l.category_label LIKE ?) ");
            String like = "%" + keyword.trim() + "%";
            for (int i = 0; i < 6; i++) args.add(like);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line l" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT l.*, u.display_name AS owner_name FROM studio_daily_line l LEFT JOIN studio_sys_user u ON u.id=l.uid" + where + " ORDER BY l.id DESC LIMIT ? OFFSET ?",
                pageArgs.toArray());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) items.add(lineDto(r));
        attachCategoryLabels(items);
        attachFeedback(items);
        if ("mine".equals(scope) || "inbox".equals(scope)) attachPublicMatches(items);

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
        if (id > 0) {
            List<Map<String, Object>> curRows = jdbc.queryForList("SELECT uid FROM studio_daily_line WHERE id=?", id);
            if (curRows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
            String curOwner = str(curRows.get(0).get("uid"));
            if (!ownerUid.equals(curOwner)) {
                throw new BizException(403, curOwner.isEmpty() ? "该句属于全站公共句库，需内容管理员权限才能修改" : "只能修改自己私有句库里的句子，且句库归属不可转换");
            }
        }
        Map<String, String> cat = resolveCatForWrite(ownerUid, body);
        String text = str(body.get("text")).trim();
        if (text.isEmpty()) throw new BizException("句子正文不能为空");
        if (text.length() > 1000) throw new BizException("单句请控制在 1000 字以内");
        String hash = DailyLibrarySeeder.hashText(text);
        String normHash = DailyLibrarySeeder.normHash(text);
        List<Long> dup = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE uid=? AND (norm_hash=? OR (norm_hash IS NULL AND text_hash=?)) AND id<>?", Long.class, ownerUid, normHash, hash, id);
        if (!dup.isEmpty()) throw new BizException("这句已在当前句库中（条目 #" + dup.get(0) + "，忽略标点/空白后正文相同），请勿重复录入");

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
            jdbc.update("UPDATE studio_daily_line SET category_code=?, category_label=?, text=?, character_name=?, source=?, note=?, original_text=?, tags=?, origin=?, verified=?, check_note=?, text_hash=?, norm_hash=? WHERE id=?",
                    cat.get("code"), cat.get("label"), text, characterName, source, note, originalText, tags, origin, verified ? 1 : 0, checkNote, hash, normHash, id);
        } else {
            jdbc.update("INSERT INTO studio_daily_line(uid, category_code, category_label, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash, norm_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    ownerUid, cat.get("code"), cat.get("label"), text, characterName, source, note, originalText, tags, origin, verified ? 1 : 0, checkNote, hash, normHash);
            id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        }
        if (ownerUid.isEmpty()) invalidatePublicIndex();
        return getLineDto(id);
    }

    /**
     * 采纳/批量入库前的相似句预检：在目标句库（我的私有 / 全站公共）里找近似已存在句，
     * 命中时由前端弹确认让用户决定是否仍然入库，避免「只差几个字」的重复句悄悄进来。
     */
    public Map<String, Object> similarPreview(Map<String, Object> body) {
        String targetScope = body != null && body.get("targetScope") != null ? str(body.get("targetScope")) : "mine";
        List<?> texts = body != null && body.get("texts") instanceof List<?> l ? l : List.of();
        String ownerUid = targetOwnerUid(targetScope);
        PublicDedupIndex idx = ownerUid.isEmpty() ? publicIndex()
                : new PublicDedupIndex(jdbc.queryForList(
                    "SELECT id, text, character_name, source, verified, norm_hash, category_label FROM studio_daily_line WHERE uid=?", ownerUid));
        List<Map<String, Object>> items = new ArrayList<>();
        int hits = 0;
        for (Object o : texts) {
            String text = str(o).trim();
            if (text.isEmpty()) continue;
            List<Map<String, Object>> sims = idx.similarsOf(DailyLibrarySeeder.normText(text), 3);
            boolean exists = idx.exactOf(DailyLibrarySeeder.normHash(text)) != null;
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("text", text);
            it.put("exists", exists);
            it.put("similars", sims);
            if (exists || !sims.isEmpty()) hits++;
            items.add(it);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("similarCount", hits);
        out.put("hasSimilar", hits > 0);
        return out;
    }

    /** AI 的存疑理由是否属于「角色不存在 / 非官方角色」这类会因模型记忆滞后而误判的类型。 */
    private static boolean isRoleDoubt(String reason) {
        if (reason == null || reason.isBlank()) return false;
        return reason.contains("已知角色") || reason.contains("角色不存在") || reason.contains("查无此角色")
                || reason.contains("非原神") || reason.contains("疑似同人") || reason.contains("非官方角色")
                || (reason.contains("角色") && reason.contains("不存在"));
    }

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
        String defaultCode = str(body.get("categoryCode")).trim();

        int saved = 0, duplicates = 0, skipped = 0;
        List<Map<String, Object>> savedItems = new ArrayList<>();
        List<String> skipReasons = new ArrayList<>();
        Set<String> batchSeen = new HashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) { skipped++; skipReasons.add("条目格式无效已跳过"); continue; }
            Map<String, Object> item = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) item.put(String.valueOf(e.getKey()), e.getValue());
            String itemCode = str(item.get("categoryCode")).trim();
            if (itemCode.isEmpty()) itemCode = defaultCode;
            item.put("categoryCode", itemCode);
            String text = str(item.get("text")).trim();
            if (text.isEmpty()) { skipped++; skipReasons.add("存在正文为空的条目，已跳过"); continue; }
            // 批量入库只写入已存在分类，绝不因脏 code 静默新建个人分类（mapOrCreateMyCategory 会造出垃圾分类）
            boolean catExists = ownerUid.isEmpty()
                    ? (myCategoryByCode(CurrentUser.uid(), itemCode) != null || myCategoryByCode("", itemCode) != null)
                    : myCategoryByCode(ownerUid, itemCode) != null;
            if (!catExists) {
                skipped++;
                skipReasons.add("分类「" + cut(itemCode, 20) + "」不存在，未自动新建");
                continue;
            }
            String hash = DailyLibrarySeeder.normHash(text);
            if (!batchSeen.add(hash)) { duplicates++; continue; }
            List<Long> exist = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE uid=? AND norm_hash=?", Long.class, ownerUid, hash);
            if (!exist.isEmpty()) { duplicates++; continue; }
            item.put("origin", origin);
            item.put("verified", item.get("verified") != null ? toBool(item.get("verified")) : defaultVerified);
            item.put("targetScope", targetScope);
            try {
                Map<String, Object> dto = saveLine(item, targetScope);
                savedItems.add(dto);
                saved++;
            } catch (DuplicateKeyException dupEx) {
                // 并发下唯一键兜底：按「重复跳过」计数，不再冒泡成 500
                duplicates++;
            } catch (BizException ex) {
                // 单条格式/分类校验问题只跳过该条并给出原因，不拖累整批正常句入库
                skipped++;
                skipReasons.add(cut(str(item.get("characterName")) + "：", 20) + cut(ex.getMessage(), 60));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("saved", saved);
        out.put("duplicates", duplicates);
        out.put("skipped", skipped);
        out.put("skipReasons", skipReasons);
        out.put("items", savedItems);
        return out;
    }

    public Map<String, Object> getLineDto(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT l.*, u.display_name AS owner_name FROM studio_daily_line l LEFT JOIN studio_sys_user u ON u.id=l.uid WHERE l.id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        Map<String, Object> dto = lineDto(rows.get(0));
        attachCategoryLabels(List.of(dto));
        attachFeedback(List.of(dto));
        if (Boolean.TRUE.equals(dto.get("isPrivate"))) attachPublicMatches(List.of(dto));
        return dto;
    }

    /** 批量取句子 DTO（一次主查询 + 分类名 + 反馈各一次），避免核对循环里逐条查库。 */
    private List<Map<String, Object>> lineDtos(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        String in = "(" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT l.*, u.display_name AS owner_name FROM studio_daily_line l LEFT JOIN studio_sys_user u ON u.id=l.uid WHERE l.id IN " + in,
                ids.toArray());
        Map<Long, Map<String, Object>> byId = new HashMap<>();
        List<Map<String, Object>> dtos = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> dto = lineDto(r);
            byId.put(lnum(dto.get("id")), dto);
            dtos.add(dto);
        }
        attachCategoryLabels(dtos);
        attachFeedback(dtos);
        List<Map<String, Object>> ordered = new ArrayList<>();
        for (Long id : ids) {
            Map<String, Object> dto = byId.get(id);
            if (dto != null) ordered.add(dto);
        }
        return ordered;
    }

    /** 带查看权限的详情查询：公共句所有人可读，私有句仅本人可读。 */
    public Map<String, Object> getVisibleLine(long id) {
        List<String> owners = jdbc.queryForList("SELECT uid FROM studio_daily_line WHERE id=?", String.class, id);
        if (owners.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        String owner = str(owners.get(0));
        if (!owner.isEmpty() && !owner.equals(CurrentUser.uid())) throw new BizException(403, "无权查看他人的私有句");
        return getLineDto(id);
    }

    /** 文本预检：返回公共库完全命中句、疑似近似公共句列表，以及本人库是否已收。 */
    public Map<String, Object> precheckText(String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) throw new BizException("请先输入句子正文再查重");
        String nh = DailyLibrarySeeder.normHash(t);
        PublicDedupIndex pubIdx = publicIndex();
        List<Long> mine = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE uid=? AND norm_hash=? ORDER BY id DESC LIMIT 1", Long.class, CurrentUser.uid(), nh);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pubExact", pubIdx.exactOf(nh));
        out.put("similars", pubIdx.similarsOf(DailyLibrarySeeder.normText(t), 3));
        out.put("mineExactId", mine.isEmpty() ? null : mine.get(0));
        return out;
    }

    /** 显示分类名称/颜色：本人本地有该 category_code 的分类则用本人定义的名称与颜色（同 SubjectDictService.labelOf），否则回退句子快照。 */
    private void attachCategoryLabels(List<Map<String, Object>> dtos) {
        if (dtos == null || dtos.isEmpty()) return;
        String viewerUid = CurrentUser.uidOrNull();
        Map<String, Map<String, Object>> localByCode = new HashMap<>();
        Set<String> codes = new LinkedHashSet<>();
        for (Map<String, Object> d : dtos) {
            d.put("categoryColor", DEFAULT_COLOR);
            d.put("categoryId", null);
            String c = str(d.get("categoryCode"));
            if (!c.isEmpty()) codes.add(c);
        }
        if (viewerUid != null && !viewerUid.isBlank() && !codes.isEmpty()) {
            List<String> codeList = new ArrayList<>(codes);
            String in = "(" + String.join(",", Collections.nCopies(codeList.size(), "?")) + ")";
            List<Object> args = new ArrayList<>();
            args.add(viewerUid);
            args.addAll(codeList);
            for (Map<String, Object> r : jdbc.queryForList("SELECT id, code, label, color FROM studio_daily_category WHERE uid=? AND code IN " + in, args.toArray())) {
                localByCode.put(str(r.get("code")), r);
            }
        }
        for (Map<String, Object> d : dtos) {
            Map<String, Object> local = localByCode.get(str(d.get("categoryCode")));
            if (local != null) {
                d.put("categoryLabel", str(local.get("label")));
                d.put("categoryColor", str(local.get("color")).isEmpty() ? DEFAULT_COLOR : str(local.get("color")));
                d.put("categoryId", lnum(local.get("id")));
            }
        }
    }

    /* ==================== AI 生成 / 核对 / 拆条 ==================== */

    public List<Map<String, Object>> effectivePrompts() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String key : PROMPT_SLOTS) {
            out.add(promptService.publicPromptCard(key));
        }
        return out;
    }

    /** 生成前置准备结果：主题清洗、角色参考解析、分类自动对齐与权限校验全部在请求线程同步完成。 */
    record PreparedGen(String requesterUid, String ownerUid, String targetScope,
                               Map<String, String> selectedCat, Map<String, String> effectiveCat,
                               int count, String themeInput, String themeClean,
                               QuoteReferenceResolver.CharacterReference charRef,
                               String referenceSource, String notice) {}

    private QuoteReferenceResolver.CharacterReference resolveGroundedCharacter(String themeClean, String selectedCatCode) {
        if (themeClean == null || themeClean.isEmpty()) return null;
        QuoteReferenceResolver.CharacterReference exact = quoteReferenceResolver.lookupCharacterExact(themeClean, selectedCatCode);
        if (exact != null) return exact;
        // 非精确角色名先查主题原句池：主题词命中 ≥2 句真实原台词即按主题处理，
        // 严禁把普通主题词因只差 1 个字劫持成近名角色（如下雨→甘雨、可乐→可莉）。
        QuoteReferenceResolver.ThemeReference pool = quoteReferenceResolver.lookupThemePool(themeClean, selectedCatCode);
        if (pool != null && pool.entries() != null && pool.entries().size() >= 2) return null;
        // 主题词命中极少（如错字「哥伦比亚」基本不出现在台词正文），再启用编辑距离容错纠正角色名。
        return quoteReferenceResolver.lookupCharacter(themeClean, selectedCatCode);
    }

    PreparedGen prepareGen(String requesterUid, Map<String, Object> body, String targetScope) {
        boolean canWrite = hasAuthority("content:write") || hasAuthority("system:admin");
        String ownerUid = targetOwnerUid(targetScope, requesterUid, canWrite);
        Map<String, String> selectedCat = resolveCatForWrite(requesterUid, body);
        int count = clamp(body.get("count") != null ? inum(body.get("count")) : 2, 1, 3);
        String themeInput = cut(str(body.get("theme")).trim(), 255);
        String themeClean = QuoteReferenceResolver.cleanTheme(themeInput);
        QuoteReferenceResolver.CharacterReference charRef = resolveGroundedCharacter(themeClean, str(selectedCat.get("code")));

        Map<String, String> effectiveCat = selectedCat;
        String referenceSource = "";
        String notice = "";
        if (charRef != null) {
            referenceSource = charRef.sourceLabel();
            if (!charRef.categoryCode().equals(str(selectedCat.get("code")))) {
                Map<String, Object> targetCatRow = myCategoryByCode(requesterUid, charRef.categoryCode());
                if (targetCatRow == null) {
                    throw new BizException("「" + charRef.canonicalName() + "」是《" + charRef.workLabel()
                            + "》的角色，但你的分类列表中没有「" + charRef.workLabel() + "」分类；请先在分类管理中新建该分类并开启 AI 补句");
                }
                if (!toBool(targetCatRow.get("allow_gen")) || "real".equals(str(targetCatRow.get("code")))) {
                    throw new BizException("你的「" + targetCatRow.get("label") + "」分类未开启「允许 AI 补句」，请先在分类设置中开启后再生成");
                }
                effectiveCat = mapOfStrings(targetCatRow);
                notice = "已识别为《" + charRef.workLabel() + "》角色「" + charRef.canonicalName() + "」，目标分类已自动由「"
                        + selectedCat.get("label") + "」调整为「" + effectiveCat.get("label") + "」";
            }
            if (!themeClean.equals(charRef.canonicalName())) {
                notice = (notice.isEmpty() ? "" : notice + "；") + "已将「" + themeClean + "」识别为角色「" + charRef.canonicalName() + "」";
            }
        }
        assertAllowGen(str(effectiveCat.get("code")), requesterUid);
        return new PreparedGen(requesterUid, ownerUid, ownerUid == null || ownerUid.isEmpty() ? "public" : "mine",
                selectedCat, effectiveCat, count, themeInput, themeClean, charRef, referenceSource, notice);
    }

    /** 同步生成预览（走与后台任务完全相同的流水线，不再维护两套生成逻辑）。 */
    public Map<String, Object> previewGen(Map<String, Object> body, String targetScope) {
        String requesterUid = CurrentUser.uid();
        PreparedGen prep = prepareGen(requesterUid, body, targetScope);
        AiEngine.ProviderConfig cfg = requireProvider();
        return executeGenPipeline(prep, cfg, null);
    }

    /**
     * 启动「AI 生成候选句」后台任务（数据库持久化版）：
     * 1. 提交前同步完成主题清洗、角色原台词检索、分类自动对齐与可生成性校验，参数问题立即在页面上反馈；
     * 2. 任务写入 studio_daily_gen_job 后由独立线程池执行，关闭抽屉/刷新页面/切换路由均不中断；
     * 3. 结果与失败原因持久保留并支持历史查看，重启后也不会静默丢失。
     */
    public Map<String, Object> startGenJob(Map<String, Object> body, String targetScope) {
        String requesterUid = CurrentUser.uid();
        Object lock = genSubmitLocks.computeIfAbsent(requesterUid, k -> new Object());
        String reqThemeClean = QuoteReferenceResolver.cleanTheme(str(body.get("theme")).trim());
        String reqScope = "public".equalsIgnoreCase(str(targetScope)) ? "public" : "mine";
        String reqCatCode = str(body.get("categoryCode")).trim();
        synchronized (lock) {
            reapStaleGenJobs(requesterUid, true);
            List<Map<String, Object>> running = jdbc.queryForList(
                    "SELECT * FROM studio_daily_gen_job WHERE uid=? AND status='RUNNING' ORDER BY id DESC LIMIT 1", requesterUid);
            if (!running.isEmpty()) {
                Map<String, Object> r = running.get(0);
                String runningCat = str(r.get("category_code"));
                String runningEffCat = str(r.get("effective_category_code"));
                boolean catMatch = !reqCatCode.isEmpty() && (reqCatCode.equals(runningCat) || reqCatCode.equals(runningEffCat));
                boolean same = catMatch && reqThemeClean.equals(str(r.get("theme_clean")))
                        && reqScope.equals(str(r.get("target_scope")));
                if (same) {
                    Map<String, Object> view = jobView(r);
                    view.put("reused", true);
                    return view;
                }
                String runningLabel = str(r.get("effective_category_label")).isEmpty()
                        ? str(r.get("category_label")) : str(r.get("effective_category_label"));
                String runningTheme = str(r.get("theme_clean"));
                throw new BizException(409, "已有生成任务正在运行（" + runningLabel
                        + (runningTheme.isEmpty() ? "" : " · 主题：" + runningTheme)
                        + "），不同分类/主题的参数不能同时生成，请到后台任务中心取消旧任务后再提交");
            }
            PreparedGen prep = prepareGen(requesterUid, body, targetScope);
            AiEngine.ProviderConfig cfg = requireProvider();
            String jobKey = UUID.randomUUID().toString().replace("-", "");
            String initDetail = prep.charRef() != null
                    ? "已获取「" + prep.charRef().canonicalName() + "」" + prep.charRef().lines().size() + " 句原台词参考，准备挑选…"
                    : "正在准备提示词与学习者偏好…";
            jdbc.update("INSERT INTO studio_daily_gen_job(job_key, uid, owner_uid, target_scope, category_code, category_label, "
                            + "effective_category_code, effective_category_label, want_count, theme_input, theme_clean, status, percent, detail, "
                            + "reference_source, notice) VALUES(?,?,?,?,?,?,?,?,?,?,?,'RUNNING',10,?,?,?)",
                    jobKey, requesterUid, prep.ownerUid(), prep.targetScope(), prep.selectedCat().get("code"), prep.selectedCat().get("label"),
                    prep.effectiveCat().get("code"), prep.effectiveCat().get("label"), prep.count(), prep.themeInput(), prep.themeClean(),
                    initDetail, prep.referenceSource(), prep.notice());
            try {
                final String finalJobKey = jobKey;
                genExecutor.execute(() -> runGenJob(finalJobKey, prep, cfg));
            } catch (Exception e) {
                jdbc.update("UPDATE studio_daily_gen_job SET status='FAILED', error_message=?, detail='提交失败', finished_at=NOW(3), seen=0 WHERE job_key=?",
                        "任务排队失败：" + briefError(e), jobKey);
                throw new BizException("生成任务排队失败，请稍后重试");
            }
            Map<String, Object> view = getGenJob(jobKey);
            view.put("reused", false);
            return view;
        }
    }

    /** 取消本人正在运行的生成任务：主行原子置 CANCELLED 防在途结果回写，查询侧统一排除，回到发起前状态。 */
    public Map<String, Object> cancelGenJob(String jobKey) {
        String uid = CurrentUser.uid();
        String key = jobKey == null ? "" : jobKey.trim();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status FROM studio_daily_gen_job WHERE uid=? AND job_key=? LIMIT 1", uid, key);
        if (rows.isEmpty()) throw new BizException(404, "生成任务不存在");
        int updated = jdbc.update("UPDATE studio_daily_gen_job SET status='CANCELLED', percent=0, finished_at=NOW(3), updated_at=NOW(3), seen=1 "
                + "WHERE uid=? AND job_key=? AND status='RUNNING'", uid, key);
        if (updated == 0) throw new BizException(409, "生成任务已结束，无需取消");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", key);
        out.put("status", "CANCELLED");
        return out;
    }

    public static class TaskCancelledException extends RuntimeException {
        public TaskCancelledException(String message) { super(message); }
    }

    private boolean isGenJobRunning(String jobKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status FROM studio_daily_gen_job WHERE job_key=? LIMIT 1", jobKey);
        return !rows.isEmpty() && "RUNNING".equals(str(rows.get(0).get("status")));
    }

    void runGenJob(String jobKey, PreparedGen prep, AiEngine.ProviderConfig cfg) {
        try {
            int started = jdbc.update("UPDATE studio_daily_gen_job SET started_at=NOW(3), updated_at=NOW(3) WHERE job_key=? AND status='RUNNING'", jobKey);
            if (started == 0) return;
            Map<String, Object> result = executeGenPipeline(prep, cfg,
                    (p, msg) -> updateGenJobProgress(jobKey, p, msg),
                    () -> !isGenJobRunning(jobKey));
            int count = inum(result.get("count"));
            String noticeText = str(result.get("notice"));
            String detail = count > 0
                    ? "已生成 " + count + " 条新候选，全部经句库去重与逐字核验"
                    : cut(noticeText.isEmpty() ? "本次未产出新的未收录原句，可换个主题重试" : "本次无新增候选：" + noticeText, 255);
            jdbc.update("UPDATE studio_daily_gen_job SET status='SUCCESS', percent=100, detail=?, reference_source=?, notice=?, "
                            + "result_json=?, finished_at=NOW(3), updated_at=NOW(3), seen=0 WHERE job_key=? AND status='RUNNING'",
                    detail, cut(str(result.get("referenceSource")), 255), cut(noticeText, 500),
                    objectMapper.writeValueAsString(result), jobKey);
        } catch (TaskCancelledException ce) {
            LOG.info("每日一句生成任务已按取消回退 job={}", jobKey);
        } catch (Exception e) {
            LOG.warn("每日一句 AI 候选后台生成失败 job={}: {}", jobKey, e.getMessage());
            String err = e instanceof BizException ? cut(e.getMessage(), 480) : cut(briefError(e), 480);
            jdbc.update("UPDATE studio_daily_gen_job SET status='FAILED', percent=0, detail=?, error_message=?, "
                    + "finished_at=NOW(3), updated_at=NOW(3), seen=0 WHERE job_key=? AND status='RUNNING'",
                    cut("生成失败：" + err, 255), err, jobKey);
        }
    }

    private void updateGenJobProgress(String jobKey, int percent, String detail) {
        jdbc.update("UPDATE studio_daily_gen_job SET percent=?, detail=?, updated_at=NOW(3) WHERE job_key=? AND status='RUNNING'",
                clamp(percent, 0, 95), cut(detail, 255), jobKey);
    }

    /**
     * 超时兜底：超过 10 分钟仍为 RUNNING 的任务自动标 FAILED。
     * 即使不重新提交、只是打开抽屉或轮询顶栏进度，僵尸 RUNNING 也会被清理，不会永远转圈/卡在 2 秒高频轮询。
     */
    private void reapStaleGenJobs(String uid, boolean force) {
        if (uid == null || uid.isEmpty()) return;
        long now = System.currentTimeMillis();
        Long prev = lastGenReapAt.get(uid);
        if (!force && prev != null && now - prev < 15000L) return;
        lastGenReapAt.put(uid, now);
        jdbc.update("UPDATE studio_daily_gen_job SET status='FAILED', percent=0, detail='生成超时未完成', "
                        + "error_message='生成任务超过 10 分钟未完成，已自动标记失败，请点击重试', finished_at=NOW(3), updated_at=NOW(3), seen=0 "
                        + "WHERE uid=? AND status='RUNNING' AND updated_at < DATE_SUB(NOW(3), INTERVAL 10 MINUTE)", uid);
    }

    /** 最近一次生成任务（含 RUNNING/SUCCESS/FAILED 全部状态，绝不因失败自动删除导致回到页面空白）。 */
    public Map<String, Object> latestGenJob() {
        reapStaleGenJobs(CurrentUser.uid(), false);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_daily_gen_job WHERE uid=? AND status<>'CANCELLED' ORDER BY id DESC LIMIT 1", CurrentUser.uid());
        return rows.isEmpty() ? null : jobView(rows.get(0));
    }

    public List<Map<String, Object>> listGenJobs(int limit) {
        reapStaleGenJobs(CurrentUser.uid(), false);
        int n = clamp(limit, 1, 20);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_daily_gen_job WHERE uid=? AND status<>'CANCELLED' ORDER BY id DESC LIMIT " + n, CurrentUser.uid());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(jobView(r));
        return out;
    }

    public Map<String, Object> getGenJob(String jobKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_daily_gen_job WHERE uid=? AND job_key=? LIMIT 1", CurrentUser.uid(), jobKey == null ? "" : jobKey);
        if (rows.isEmpty()) throw new BizException(404, "生成任务不存在或已被删除");
        return jobView(rows.get(0));
    }

    public void markGenJobSeen(String jobKey) {
        jdbc.update("UPDATE studio_daily_gen_job SET seen=1 WHERE uid=? AND job_key=? AND status<>'RUNNING'", CurrentUser.uid(), jobKey);
    }

    /** 采纳/编辑候选后把状态持久化回任务快照，重开页面或后端重启后仍保持「已采纳入库」。 */
    public void patchGenJob(String jobKey, Map<String, Object> body) {
        String uid = CurrentUser.uid();
        if (jobKey == null || jobKey.isBlank() || body == null) return;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_daily_gen_job WHERE uid=? AND job_key=? LIMIT 1", uid, jobKey);
        if (rows.isEmpty()) return;
        Map<String, Object> row = rows.get(0);
        if (!"SUCCESS".equals(str(row.get("status")))) return;
        try {
            Object parsed = objectMapper.readValue(str(row.get("result_json")), Map.class);
            if (!(parsed instanceof Map<?, ?> pm) || !(pm.get("items") instanceof List<?> items)) return;
            Object updatesObj = body.get("updates");
            if (!(updatesObj instanceof List<?> updates)) return;
            for (Object u : updates) {
                if (!(u instanceof Map<?, ?> up)) continue;
                String orig = DailyLibrarySeeder.normText(str(up.get("origText")));
                String newText = str(up.get("text")).trim();
                boolean adopted = Boolean.TRUE.equals(up.get("adopted"));
                boolean exists = Boolean.TRUE.equals(up.get("exists"));
                for (Object itObj : items) {
                    if (itObj instanceof Map<?, ?> itm) {
                        // 优先按固定 origText 匹配，避免第一次修改 text 后第二次采纳/编辑失配
                        String key = str(itm.get("origText"));
                        if (key.isEmpty()) key = str(itm.get("text"));
                        if (orig.equals(DailyLibrarySeeder.normText(key))) {
                            @SuppressWarnings("unchecked") Map<String, Object> it = (Map<String, Object>) itObj;
                            it.put("origText", key);
                            if (!newText.isEmpty()) it.put("text", newText);
                            it.put("adopted", adopted);
                            it.put("exists", exists && !adopted);
                            it.put("checked", false);
                            break;
                        }
                    }
                }
            }
            jdbc.update("UPDATE studio_daily_gen_job SET result_json=?, updated_at=NOW(3) WHERE id=?",
                    objectMapper.writeValueAsString(pm), lnum(row.get("id")));
        } catch (Exception e) {
            LOG.warn("回写每日一句生成任务采纳状态失败：{}", e.getMessage());
        }
    }

    public void deleteGenJob(String jobKey) {
        jdbc.update("DELETE FROM studio_daily_gen_job WHERE uid=? AND job_key=? AND status<>'RUNNING'", CurrentUser.uid(), jobKey);
    }

    /**
     * 顶栏「最近完成」列表数据（带 seen 未读标记、参数、结果摘要，供点击直达恢复）。
     * 状态条件下推到 SQL（先筛再 LIMIT），避免「只看失败」时被大量成功的近期任务挤占窗口。
     */
    public List<Map<String, Object>> recentGenTasks(int fetchLimit, String statusFilter) {
        int n = clamp(fetchLimit, 1, 50);
        String sf = statusFilter == null ? "" : statusFilter.trim().toUpperCase();
        List<Map<String, Object>> rows;
        if ("SUCCESS".equals(sf) || "FAILED".equals(sf)) {
            rows = jdbc.queryForList(
                    "SELECT * FROM studio_daily_gen_job WHERE uid=? AND status=? ORDER BY id DESC LIMIT " + n,
                    CurrentUser.uid(), sf);
        } else {
            rows = jdbc.queryForList(
                    "SELECT * FROM studio_daily_gen_job WHERE uid=? AND status IN ('SUCCESS','FAILED') ORDER BY id DESC LIMIT " + n,
                    CurrentUser.uid());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String scopeLabel = "public".equals(str(r.get("target_scope"))) ? "公共句库" : "我的私有句库";
            String theme = str(r.get("theme_clean"));
            int want = inum(r.get("want_count"));
            String status = str(r.get("status"));
            String err = str(r.get("error_message"));
            int rc = 0;
            if (!str(r.get("result_json")).isEmpty()) {
                try {
                    Map<?, ?> res = objectMapper.readValue(str(r.get("result_json")), Map.class);
                    rc = inum(res.get("count"));
                } catch (Exception ignored) {}
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("key", "daily-gen-" + str(r.get("job_key")));
            t.put("kind", "daily_gen_preview");
            t.put("taskId", str(r.get("job_key")));
            t.put("jobId", str(r.get("job_key")));
            t.put("status", status);
            t.put("seen", toBool(r.get("seen")));
            t.put("title", "每日一句 · AI 生成候选");
            t.put("subtitle", scopeLabel + " · " + str(r.get("effective_category_label")) + " · 请求 " + want + " 条"
                    + (theme.isEmpty() ? "" : " · 主题：" + cut(theme, 24)));
            t.put("detail", "SUCCESS".equals(status)
                    ? (rc > 0
                        ? "生成 " + rc + " 条候选" + (str(r.get("reference_source")).isEmpty() ? "" : " · 参考：" + str(r.get("reference_source")))
                        : (str(r.get("notice")).isEmpty() ? "本次无新增候选（相关原句均已收录）" : cut(str(r.get("notice")), 120)))
                    : err);
            t.put("notice", str(r.get("notice")));
            t.put("error", err);
            t.put("percent", "SUCCESS".equals(status) ? 100 : 0);
            t.put("startedAt", fmtDbTime(r.get("started_at")));
            t.put("finishedAt", fmtDbTime(r.get("finished_at")));
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("targetScope", str(r.get("target_scope")));
            params.put("categoryCode", str(r.get("effective_category_code")));
            params.put("count", want);
            params.put("theme", theme);
            t.put("params", params);
            out.add(t);
        }
        return out;
    }

    private Map<String, Object> jobView(Map<String, Object> r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", str(r.get("job_key")));
        out.put("status", str(r.get("status")));
        out.put("percent", inum(r.get("percent")));
        out.put("detail", str(r.get("detail")));
        out.put("error", str(r.get("error_message")));
        out.put("referenceSource", str(r.get("reference_source")));
        out.put("notice", str(r.get("notice")));
        out.put("seen", toBool(r.get("seen")));
        out.put("createdAt", fmtDbTime(r.get("created_at")));
        out.put("startedAt", fmtDbTime(r.get("started_at")));
        out.put("finishedAt", fmtDbTime(r.get("finished_at")));
        out.put("updatedAt", fmtDbTime(r.get("updated_at")));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("targetScope", str(r.get("target_scope")));
        params.put("categoryCode", str(r.get("category_code")));
        params.put("categoryLabel", str(r.get("category_label")));
        params.put("effectiveCategoryCode", str(r.get("effective_category_code")));
        params.put("effectiveCategoryLabel", str(r.get("effective_category_label")));
        params.put("count", inum(r.get("want_count")));
        // theme 给前端输入框恢复用纯净主题，避免 **加粗** 残留
        params.put("theme", str(r.get("theme_clean")));
        params.put("themeInput", str(r.get("theme_input")));
        out.put("params", params);
        Object result = null;
        if (!str(r.get("result_json")).isEmpty()) {
            try { result = objectMapper.readValue(str(r.get("result_json")), Map.class); } catch (Exception ignored) {}
        }
        out.put("result", result);
        return out;
    }

    private static String fmtDbTime(Object v) {
        if (v == null) return "";
        String s = String.valueOf(v).replace('T', ' ');
        return s.length() >= 19 ? s.substring(0, 19) : s;
    }

    private static String cleanCandidateText(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replaceAll("^\\d+[.、)）]\\s*", "");
        String[][] pairs = {{"「", "」"}, {"『", "』"}, {"“", "”"}, {"\"", "\""}};
        boolean again = true;
        while (again && s.length() > 2) {
            again = false;
            for (String[] p : pairs) {
                if (s.startsWith(p[0]) && s.endsWith(p[1])) {
                    s = s.substring(p[0].length(), s.length() - p[1].length()).trim();
                    again = true;
                    break;
                }
            }
        }
        return s;
    }

    private List<Long> generateAndStore(String catCode, String catLabel, int count, String theme, AiEngine.ProviderConfig cfg, String ownerUid) {
        List<Long> createdIds = new ArrayList<>();
        String cleanTheme = QuoteReferenceResolver.cleanTheme(theme);
        QuoteReferenceResolver.CharacterReference charRef = resolveGroundedCharacter(cleanTheme, catCode);
        String editorUid = ownerUid == null || ownerUid.isEmpty() ? CurrentUser.uid() : ownerUid;
        Map<String, String> selCat = new LinkedHashMap<>();
        selCat.put("code", catCode);
        selCat.put("label", catLabel);
        Map<String, String> effCat = selCat;
        if (charRef != null && !charRef.categoryCode().equals(catCode)) {
            Map<String, Object> row = myCategoryByCode(editorUid, charRef.categoryCode());
            if (row != null && toBool(row.get("allow_gen")) && !"real".equals(str(row.get("code")))) effCat = mapOfStrings(row);
        }
        String effCode = effCat.get("code");
        String effLabel = effCat.get("label");
        PreparedGen prep = new PreparedGen(editorUid, ownerUid == null ? "" : ownerUid, ownerUid == null || ownerUid.isEmpty() ? "public" : "mine",
                selCat, effCat, count, theme, cleanTheme, charRef, charRef == null ? "" : charRef.sourceLabel(), "");
        try {
            List<Map<String, Object>> candidates = (List<Map<String, Object>>) executeGenPipeline(prep, cfg, null).get("items");
            for (Map<String, Object> c : candidates) {
                if (createdIds.size() >= count) break;
                if (Boolean.TRUE.equals(c.get("exists")) || Boolean.TRUE.equals(c.get("inPublic"))) continue;
                try {
                    String text = str(c.get("text"));
                    String hash = DailyLibrarySeeder.hashText(text);
                    jdbc.update("INSERT INTO studio_daily_line(uid, category_code, category_label, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash, norm_hash) VALUES(?,?,?,?,?,?,?,?,?,'ai',0,'',?,?)",
                            ownerUid, effCode, effLabel, text, cut(str(c.get("characterName")), 80), cut(str(c.get("source")), 120),
                            str(c.get("note")), str(c.get("originalText")), cut(str(c.get("tags")), 255), hash, DailyLibrarySeeder.normHash(text));
                    Long newId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                    createdIds.add(newId);
                } catch (DuplicateKeyException ignored) {
                    // 并发或同归属内哈希撞重，跳过
                }
            }
        } catch (Exception e) {
            LOG.warn("首页句库不足自动补句跳过：{}", e.getMessage());
        }
        return createdIds;
    }

    private record GroundedLine(String text, String characterName, String source) {}

    private static final ScheduledExecutorService GEN_HEARTBEAT_EXEC = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "daily-gen-heartbeat");
        t.setDaemon(true);
        return t;
    });

    /** AI 调用期间按已等待秒数轻量推进进度与说明，消除长时间卡在固定百分比的「假死」观感。 */
    private ScheduledFuture<?> startAiProgressHeartbeat(BiConsumer<Integer, String> progress, boolean hasPool, long aiStart) {
        if (progress == null) return null;
        AtomicInteger pct = new AtomicInteger(45);
        return GEN_HEARTBEAT_EXEC.scheduleAtFixedRate(() -> {
            try {
                long sec = (System.currentTimeMillis() - aiStart) / 1000;
                int p = Math.min(80, pct.getAndAdd(2));
                String prefix = hasPool ? "AI 正从原台词参考池挑选并撰写点题" : "AI 正在构思与核对原句";
                progress.accept(p, prefix + "（已等待 " + sec + " 秒）…");
            } catch (Exception ignored) {}
        }, 4, 4, TimeUnit.SECONDS);
    }

    /**
     * 统一生成流水线：AI 负责选句与点题，代码负责真实性兜底、规范角色/出处覆写、去重与条数硬上限。
     * 白名单来源两类：① 单一角色原台词参考（原神 BWIKI / 王者荣耀官网语音）；② 非角色主题检索到的多角色真实原句池。
     * 有参考池时：非池内原句一律剔除、角色与出处按池内逐行真实归属覆写、池内未收录句不足时本地补足，绝不交白卷；
     * AI 调用统一走低思考强度、有 maxTokens 与超时边界的短结构化参数，避免模型长考一分钟以上。
     */
    private Map<String, Object> executeGenPipeline(PreparedGen prep, AiEngine.ProviderConfig cfg, BiConsumer<Integer, String> progress) {
        return executeGenPipeline(prep, cfg, progress, null);
    }

    private Map<String, Object> executeGenPipeline(PreparedGen prep, AiEngine.ProviderConfig cfg,
                                                   BiConsumer<Integer, String> progress, Supplier<Boolean> cancelCheck) {
        throwIfCancelled(cancelCheck);
        String catCode = prep.effectiveCat().get("code");
        String catLabel = prep.effectiveCat().get("label");
        QuoteReferenceResolver.CharacterReference charRef = prep.charRef();

        QuoteReferenceResolver.ThemeReference themePool = null;
        if (charRef == null && !prep.themeClean().isEmpty()) {
            if (progress != null) progress.accept(22, "正在检索与主题相关的真实原句参考…");
            themePool = quoteReferenceResolver.lookupThemePool(prep.themeClean(), catCode);
        }

        throwIfCancelled(cancelCheck);
        List<GroundedLine> pool = new ArrayList<>();
        String referenceBlock = "无";
        String referenceSource = prep.referenceSource();
        List<String> extraNotes = new ArrayList<>();
        if (!prep.notice().isEmpty()) extraNotes.add(prep.notice());

        if (charRef != null) {
            for (String s : charRef.lines()) pool.add(new GroundedLine(s, charRef.canonicalName(), charRef.workLabel()));
            referenceBlock = charRef.promptBlock();
            if (referenceSource == null || referenceSource.isEmpty()) referenceSource = charRef.sourceLabel();
        } else if (themePool != null && !themePool.entries().isEmpty()) {
            for (QuoteReferenceResolver.ThemeLine e : themePool.entries()) {
                pool.add(new GroundedLine(e.text(), e.characterName(), e.source()));
            }
            referenceBlock = themePool.promptBlock();
            referenceSource = themePool.sourceLabel();
            extraNotes.add("已从" + themePool.workLabel() + "语音资料检索到 " + pool.size() + " 句主题相关真实原句作为选句依据");
        }

        String varsTheme = charRef != null ? charRef.canonicalName() : prep.themeClean();
        Map<String, Object> vars = buildGenVariables(catCode, prep.count(), varsTheme, prep.ownerUid(), prep.requesterUid(), referenceBlock);
        PromptService.RenderedPrompt rp = promptService.renderForLearner("daily_generate", vars, prep.requesterUid(), true);

        long aiStart = System.currentTimeMillis();
        ScheduledFuture<?> heartbeat = startAiProgressHeartbeat(progress, !pool.isEmpty(), aiStart);
        if (progress != null) progress.accept(45, pool.isEmpty()
                ? "AI 正在构思并核对原句（最多 " + prep.count() + " 条）…"
                : "AI 正在从参考池挑选原句与撰写点题（最多 " + prep.count() + " 条）…");
        List<Map<String, Object>> raw = List.of();
        boolean aiFailed = false;
        String aiErrorMsg = "";
        try {
            throwIfCancelled(cancelCheck);
            String content = callDailyAi(prep.requesterUid(), cfg, rp);
            throwIfCancelled(cancelCheck);
            raw = extractItems(content);
        } catch (Exception e) {
            if (e instanceof TaskCancelledException tce) throw tce;
            throwIfCancelled(cancelCheck);
            if (pool.isEmpty()) {
                if (e instanceof BizException be) throw be;
                throw new BizException("AI 调用失败：" + briefError(e));
            }
            aiFailed = true;
            aiErrorMsg = briefError(e);
            LOG.warn("每日一句 AI 选句接口异常，改用本地参考池直选（theme={}）：{}", prep.themeClean(), e.getMessage());
        } finally {
            if (heartbeat != null) heartbeat.cancel(false);
        }
        if (progress != null) progress.accept(82, "正在核对原台词逐字一致性并过滤句库已有句…");

        PublicDedupIndex pubIdx = publicIndex();
        Set<String> ownedHashes = ownedNormHashes(prep.ownerUid());
        Set<String> seenBatch = new HashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        int rejected = 0;
        int ownedSkipped = 0;
        int toppedUp = 0;

        if (!pool.isEmpty()) {
            Map<String, GroundedLine> byNorm = new LinkedHashMap<>();
            for (GroundedLine gl : pool) byNorm.putIfAbsent(DailyLibrarySeeder.normText(gl.text()), gl);
            for (Map<String, Object> m : raw) {
                if (out.size() >= prep.count()) break;
                String cand = cleanCandidateText(str(m.get("text")));
                GroundedLine canonical = byNorm.get(DailyLibrarySeeder.normText(cand));
                if (canonical == null) { rejected++; continue; }
                String nh = DailyLibrarySeeder.normHash(canonical.text());
                if (!seenBatch.add(nh)) continue;
                if (ownedHashes.contains(nh)) { ownedSkipped++; continue; }
                Map<String, Object> item = normalizeCandidate(m, catCode);
                item.put("text", canonical.text());
                item.put("origText", canonical.text());
                item.put("characterName", canonical.characterName());
                item.put("source", canonical.source());
                item.put("grounded", true);
                annotateCandidateDup(item, canonical.text(), nh, prep.ownerUid(), pubIdx);
                out.add(item);
            }
            if (out.size() < prep.count()) {
                List<GroundedLine> ordered = new ArrayList<>(pool);
                if (charRef != null) Collections.shuffle(ordered);
                Set<String> usedChars = new HashSet<>();
                for (Map<String, Object> it : out) usedChars.add(str(it.get("characterName")));
                for (int pass = 0; pass < 2 && out.size() < prep.count(); pass++) {
                    for (GroundedLine gl : ordered) {
                        if (out.size() >= prep.count()) break;
                        if (gl.text().length() < 8 || gl.text().length() > 95) {
                            if (pass == 0) continue;
                        }
                        String nh = DailyLibrarySeeder.normHash(gl.text());
                        if (!seenBatch.add(nh) || ownedHashes.contains(nh)) continue;
                        if (pass == 0 && usedChars.contains(gl.characterName())) continue;
                        usedChars.add(gl.characterName());
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("text", gl.text());
                        m.put("characterName", gl.characterName());
                        m.put("source", gl.source());
                        m.put("note", "");
                        Map<String, Object> item = normalizeCandidate(m, catCode);
                        item.put("origText", gl.text());
                        item.put("grounded", true);
                        annotateCandidateDup(item, gl.text(), nh, prep.ownerUid(), pubIdx);
                        out.add(item);
                        toppedUp++;
                    }
                }
            }
        } else {
            for (Map<String, Object> m : raw) {
                if (out.size() >= prep.count()) break;
                String text = cleanCandidateText(str(m.get("text")));
                if (text.isEmpty()) continue;
                String normHash = DailyLibrarySeeder.normHash(text);
                if (!seenBatch.add(normHash)) continue;
                if (ownedHashes.contains(normHash)) { ownedSkipped++; continue; }
                Map<String, Object> item = normalizeCandidate(m, catCode);
                item.put("text", text);
                item.put("origText", text);
                annotateCandidateDup(item, text, normHash, prep.ownerUid(), pubIdx);
                out.add(item);
            }
        }

        LOG.info("每日一句选句统计 theme={} raw={} pool={} rejected={} toppedUp={} out={} aiMs={}",
                prep.themeClean(), raw.size(), pool.size(), rejected, toppedUp, out.size(), System.currentTimeMillis() - aiStart);
        if (out.isEmpty()) {
            String libWord = (prep.ownerUid() == null || prep.ownerUid().isEmpty()) ? "句库" : "你的句库";
            String msg;
            if (!pool.isEmpty() || ownedSkipped > 0) {
                msg = "检索到的相关原台词均已收录在" + libWord + "，本次没有更多新句；可换个主题词再生成";
            } else {
                msg = "AI 未返回确信准确且切题的原句，本次未产出候选；建议换更具体的角色名或经典主题词重试";
            }
            List<String> notes = new ArrayList<>(extraNotes);
            notes.add(msg);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("items", List.of());
            result.put("count", 0);
            result.put("categoryCode", catCode);
            result.put("categoryLabel", catLabel);
            result.put("selectedCategoryCode", prep.selectedCat().get("code"));
            result.put("selectedCategoryLabel", prep.selectedCat().get("label"));
            result.put("themeClean", charRef != null ? charRef.canonicalName() : prep.themeClean());
            result.put("referenceSource", referenceSource == null ? "" : referenceSource);
            result.put("notice", String.join("；", notes));
            return result;
        }

        if (charRef != null && (toppedUp > 0 || aiFailed || rejected > 0)) {
            extraNotes.add("已自动剔除不在角色原台词清单或你已收录的句子，并直接从「" + charRef.canonicalName() + "」参考池补足未收录的真实原句");
        } else if (themePool != null && (toppedUp > 0 || rejected > 0)) {
            extraNotes.add("已逐字校验参考池并跳过句库已有句，部分候选由参考池直接精选补足");
        }
        if (aiFailed && !aiErrorMsg.isEmpty()) {
            extraNotes.add("本次 AI 选句接口异常（" + aiErrorMsg + "），候选由系统直接从原台词池精选");
        }
        throwIfCancelled(cancelCheck);
        if (progress != null) progress.accept(94, "正在整理候选结果…");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", out);
        result.put("count", out.size());
        result.put("categoryCode", catCode);
        result.put("categoryLabel", catLabel);
        result.put("selectedCategoryCode", prep.selectedCat().get("code"));
        result.put("selectedCategoryLabel", prep.selectedCat().get("label"));
        result.put("themeClean", charRef != null ? charRef.canonicalName() : prep.themeClean());
        result.put("referenceSource", referenceSource == null ? "" : referenceSource);
        result.put("notice", String.join("；", extraNotes));
        return result;
    }

    private static void throwIfCancelled(Supplier<Boolean> cancelCheck) {
        if (cancelCheck != null && Boolean.TRUE.equals(cancelCheck.get())) throw new TaskCancelledException("生成任务已取消");
    }

    private Set<String> ownedNormHashes(String ownerUid) {
        Set<String> set = new HashSet<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT norm_hash, text FROM studio_daily_line WHERE uid=?", ownerUid)) {
            String nh = str(r.get("norm_hash"));
            if (nh.isEmpty()) nh = DailyLibrarySeeder.normHash(str(r.get("text")));
            set.add(nh);
        }
        return set;
    }

    /** 候选句重复标注：本库是否已收（exists）、公共库是否已有（inPublic / pubExact）、与公共库疑似近似（similars）。 */
    private void annotateCandidateDup(Map<String, Object> item, String text, String normHash, String ownerUid, PublicDedupIndex pubIdx) {
        Map<String, Object> pubExact = pubIdx.exactOf(normHash);
        item.put("inPublic", pubExact != null);
        item.put("pubExact", pubExact);
        if (ownerUid == null || ownerUid.isEmpty()) {
            item.put("exists", pubExact != null);
        } else {
            List<Long> mine = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE uid=? AND (norm_hash=? OR (norm_hash IS NULL AND text_hash=?)) LIMIT 1",
                    Long.class, ownerUid, normHash, DailyLibrarySeeder.hashText(text));
            item.put("exists", !mine.isEmpty());
        }
        item.put("similars", pubIdx.similarsOf(DailyLibrarySeeder.normText(text), 3));
    }

    private Map<String, Object> buildGenVariables(String catCode, int count, String theme, String ownerUid, String requesterUid, String referenceBlock) {
        String editorUid = requesterUid != null && !requesterUid.isEmpty() ? requesterUid : CurrentUser.uid();
        List<Map<String, Object>> cats = jdbc.queryForList("SELECT label, descr FROM studio_daily_category WHERE uid=? AND code=?", editorUid, catCode);
        String label = cats.isEmpty() ? catCode : str(cats.get(0).get("label"));
        String descr = cats.isEmpty() ? "" : str(cats.get(0).get("descr"));
        boolean priv = ownerUid != null && !ownerUid.isEmpty();
        List<Map<String, Object>> dist = priv
                ? jdbc.queryForList("SELECT COALESCE(NULLIF(character_name,''),'未标角色') AS who, COUNT(*) AS cnt FROM studio_daily_line WHERE category_code=? AND (uid='' OR uid=?) GROUP BY who ORDER BY cnt ASC, who ASC LIMIT 40", catCode, ownerUid)
                : jdbc.queryForList("SELECT COALESCE(NULLIF(character_name,''),'未标角色') AS who, COUNT(*) AS cnt FROM studio_daily_line WHERE category_code=? AND uid='' GROUP BY who ORDER BY cnt ASC, who ASC LIMIT 40", catCode);
        StringBuilder distSb = new StringBuilder();
        for (Map<String, Object> d : dist) {
            if (distSb.length() > 0) distSb.append("、");
            distSb.append(d.get("who")).append("(").append(d.get("cnt")).append("条)");
        }
        List<String> recentChars = priv
                ? jdbc.queryForList("SELECT character_name FROM studio_daily_line WHERE category_code=? AND (uid='' OR uid=?) AND origin='ai' AND character_name<>'' GROUP BY character_name ORDER BY MAX(id) DESC LIMIT 15", String.class, catCode, ownerUid)
                : jdbc.queryForList("SELECT character_name FROM studio_daily_line WHERE category_code=? AND uid='' AND origin='ai' AND character_name<>'' GROUP BY character_name ORDER BY MAX(id) DESC LIMIT 15", String.class, catCode);
        List<String> queue = priv
                ? jdbc.queryForList("SELECT text FROM studio_daily_line WHERE category_code=? AND (uid='' OR uid=?) ORDER BY id DESC LIMIT 60", String.class, catCode, ownerUid)
                : jdbc.queryForList("SELECT text FROM studio_daily_line WHERE category_code=? AND uid='' ORDER BY id DESC LIMIT 60", String.class, catCode);
        StringBuilder queueText = new StringBuilder();
        for (int i = 0; i < queue.size(); i++) queueText.append(i + 1).append(". ").append(queue.get(i)).append("\n");

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("categoryLabel", label);
        vars.put("categoryDescr", descr.isEmpty() ? "无" : descr);
        vars.put("count", String.valueOf(count));
        vars.put("theme", theme == null || theme.isBlank() ? "无" : theme);
        vars.put("referenceLines", referenceBlock == null || referenceBlock.isBlank() ? "无" : referenceBlock);
        vars.put("roleDistribution", distSb.length() == 0 ? "暂无" : distSb.toString());
        vars.put("recentRoles", recentChars.isEmpty() ? "暂无" : String.join("、", recentChars));
        vars.put("recentQueue", queueText.toString().trim());
        return vars;
    }

    public Map<String, Object> previewParse(Map<String, Object> body, String targetScope) {
        String ownerUid = targetOwnerUid(targetScope);
        Map<String, String> cat = resolveCatForWrite(ownerUid, body);
        String raw = str(body.get("text"));
        if (raw.isBlank()) throw new BizException("请提供要解析的原文文本");
        if (raw.length() > 12000) throw new BizException("原文请控制在 12000 字以内分批导入");
        AiEngine.ProviderConfig cfg = requireProvider();
        PromptService.RenderedPrompt rp = promptService.render("daily_parse", Map.of("rawText", raw));
        String out = callDailyAi(CurrentUser.uidOrNull(), cfg, rp);
        List<Map<String, Object>> rawItems = extractItems(out);
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        PublicDedupIndex pubIdx = publicIndex();
        for (Map<String, Object> m : rawItems) {
            String text = str(m.get("text")).trim();
            if (text.isEmpty()) continue;
            String normHash = DailyLibrarySeeder.normHash(text);
            if (!seen.add(normHash)) continue;
            Map<String, Object> item = normalizeCandidate(m, cat.get("code"));
            item.put("categoryLabel", cat.get("label"));
            annotateCandidateDup(item, text, normHash, ownerUid, pubIdx);
            items.add(item);
        }
        if (items.isEmpty()) throw new BizException("AI 未从文本中解析出原句条目，请检查原文或提示词");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("count", items.size());
        result.put("categoryCode", cat.get("code"));
        return result;
    }

    public Map<String, Object> checkLines(Map<String, Object> body, AiEngine.ProviderConfig cfgOverride) {
        Object rawScope = body == null ? null : (body.get("scope") != null ? body.get("scope") : body.get("targetScope"));
        String scope = rawScope != null ? String.valueOf(rawScope)
                : (hasAuthority("content:write") ? "public" : "mine");
        String targetUid = null;
        if ("public".equals(scope)) {
            if (!hasAuthority("content:write") && !hasAuthority("system:admin")) throw new BizException(403, "直接改写公共句已核状态需内容写入权限（content:write）；你可以在公共句上点「核对这句」获取 AI 参考结论并提交核对意见，或在「我的专属句库」核对私有句");
        } else if ("mine".equals(scope)) {
            targetUid = CurrentUser.uid();
        } else if ("inbox".equals(scope)) {
            if (!hasAuthority("content:write") && !hasAuthority("system:admin")) throw new BizException(403, "无权核对投稿箱句子");
        } else {
            throw new BizException("未知的核对范围：" + scope);
        }
        return checkLinesInternal(body, cfgOverride, scope, targetUid);
    }

    private Map<String, Object> checkOwnLinesAsync(long limit, AiEngine.ProviderConfig cfg, String ownerUid, BooleanSupplier stopBeforeApply) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("limit", limit);
        return checkLinesInternal(body, cfg, "mine", ownerUid, stopBeforeApply);
    }

    private Map<String, Object> checkLinesInternal(Map<String, Object> body, AiEngine.ProviderConfig cfgOverride, String scope, String targetUid) {
        return checkLinesInternal(body, cfgOverride, scope, targetUid, null);
    }

    private Map<String, Object> checkLinesInternal(Map<String, Object> body, AiEngine.ProviderConfig cfgOverride, String scope, String targetUid, BooleanSupplier stopBeforeApply) {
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
            targets = jdbc.queryForList("SELECT l.* FROM studio_daily_line l WHERE l.id IN (" + placeholders + ") " + ownerSql + " ORDER BY l.id ASC LIMIT 10", qArgs.toArray());
        } else {
            int limit = clamp(body != null && body.get("limit") != null ? inum(body.get("limit")) : 5, 1, 10);
            String catCode = body != null ? str(body.get("categoryCode")).trim() : "";
            List<Object> qArgs = new ArrayList<>(ownerArgs);
            String sql = "SELECT l.* FROM studio_daily_line l WHERE l.verified=0 " + ownerSql;
            if (!catCode.isEmpty()) { sql += " AND l.category_code=?"; qArgs.add(catCode); }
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
            Map<Long, String> charById = new HashMap<>();
            Map<String, List<String>> refLinesByChar = new HashMap<>();
            for (Map<String, Object> t : targets) {
                long tid = lnum(t.get("id"));
                if (!lockedIds.contains(tid)) continue;
                Map<String, Object> p = new LinkedHashMap<>();
                String character = str(t.get("character_name"));
                String catCode = str(t.get("category_code"));
                p.put("id", tid);
                p.put("text", str(t.get("text")));
                p.put("character", character);
                p.put("source", str(t.get("source")));
                p.put("categoryCode", catCode);
                charById.put(tid, character);
                // 把本地官方语料里该角色的真实原台词注入请求：让模型对照事实判断，
                // 而不是只靠自身记忆（新角色如「沃雅妮莎」模型可能不认识，但本地语料里有）
                if (!character.isEmpty()) {
                    List<String> refLines = refLinesByChar.computeIfAbsent(character, k -> {
                        QuoteReferenceResolver.CharacterReference ref = quoteReferenceResolver.lookupLocalCharacter(k, catCode);
                        return ref == null || ref.lines() == null ? List.of() : ref.lines();
                    });
                    if (!refLines.isEmpty()) {
                        p.put("referenceLines", refLines.subList(0, Math.min(6, refLines.size())));
                    } else {
                        p.put("referenceMissing", true);
                    }
                }
                payload.add(p);
            }
            if (payload.isEmpty()) return checkSummary(0, 0, 0, 0, List.of());
            String itemsJson;
            try { itemsJson = objectMapper.writeValueAsString(payload); }
            catch (Exception e) { throw new BizException("构造核对请求失败"); }
            Map<String, Object> checkVars = new LinkedHashMap<>();
            checkVars.put("itemsJson", itemsJson);
            List<String> roster = quoteReferenceResolver.localCharacterNames();
            if (!roster.isEmpty()) {
                checkVars.put("roster", String.join("、", roster.subList(0, Math.min(120, roster.size()))));
                checkVars.put("rosterNote", "以上名册来自本地官方语音语料，可能滞后于最新版本；不在名册中的角色也可能是官方新角色，不得仅凭名册缺失判为伪造或同人。");
            }
            PromptService.RenderedPrompt rp = promptService.render("daily_check", checkVars);

            checkStopBeforeApply(stopBeforeApply);
            String checkUid = targetUid != null && !targetUid.isBlank() ? targetUid : CurrentUser.uidOrNull();
            String out = callDailyAi(checkUid, cfg, rp);
            checkStopBeforeApply(stopBeforeApply);
            List<Map<String, Object>> results = extractItems(out);
            Map<Long, Map<String, Object>> byId = new HashMap<>();
            for (Map<String, Object> r : results) {
                Object rid = r.get("id");
                if (rid != null) byId.put(lnum(rid), r);
            }
            int ok = 0, suspect = 0, skipped = 0;
            List<Long> changedIds = new ArrayList<>();
            for (Long id : lockedIds) {
                Map<String, Object> r = byId.get(id);
                if (r == null) { skipped++; continue; }
                String verdict = str(r.get("verdict")).trim().toLowerCase();
                String reason = str(r.get("reason")).trim();
                boolean pass = verdict.equals("ok") || verdict.contains("可信") || verdict.equals("true");
                // 事实兜底：模型记忆滞后会把新角色判成「非已知角色」，本地官方语料里确有该角色就按事实改判通过
                if (!pass && isRoleDoubt(reason)) {
                    String ch = charById.getOrDefault(id, "");
                    boolean known = !ch.isEmpty() && !refLinesByChar.getOrDefault(ch, List.of()).isEmpty();
                    if (known) {
                        pass = true;
                        reason = "";
                    } else if (!ch.isEmpty()) {
                        reason = "角色「" + ch + "」未收录于本地参考资料（可能是最新角色），建议人工核对后标为已核";
                    }
                }
                if (pass) {
                    jdbc.update("UPDATE studio_daily_line SET verified=1, check_note='' WHERE id=?", id);
                    ok++;
                } else {
                    String note = reason.isEmpty() ? "核对存疑" : cut(reason, 255);
                    jdbc.update("UPDATE studio_daily_line SET verified=0, check_note=? WHERE id=?", note, id);
                    suspect++;
                }
                changedIds.add(id);
            }
            if ("public".equals(scope)) invalidatePublicIndex();
            return checkSummary(ok + suspect, ok, suspect, skipped, lineDtos(changedIds));
        } finally {
            for (Long id : lockedIds) checkingLineIds.remove(id);
        }
    }

    private static void checkStopBeforeApply(BooleanSupplier stopBeforeApply) {
        if (stopBeforeApply != null && stopBeforeApply.getAsBoolean()) throw new TaskCancelledException("核对任务已取消");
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

    /** 独立存疑人数达到该阈值时，公共句自动由已核降级为待核（保护抽句池，裁决与恢复仍归管理员）。 */
    private static final int SUSPECT_AUTO_UNVERIFY_THRESHOLD = 2;

    @Transactional
    public Map<String, Object> submitPublicFeedback(long lineId, Map<String, Object> body) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT uid, verified FROM studio_daily_line WHERE id=?", lineId);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        if (!str(rows.get(0).get("uid")).isEmpty()) {
            throw new BizException("公开核对意见仅针对全站公共句；你自己的私有句请直接点「AI 核对」或标记已核");
        }
        String verdict = body != null ? str(body.get("verdict")).trim().toLowerCase() : "";
        if (!verdict.equals("ok") && !verdict.equals("suspect")) {
            throw new BizException("核对结论只能是「确认无误」或「存疑有误」");
        }
        String note = cut(body != null ? str(body.get("note")).trim() : "", 500);
        if (verdict.equals("suspect")) {
            String alnum = note.replaceAll("[^\\p{L}\\p{N}]", "");
            boolean onlyDigits = !alnum.isEmpty() && alnum.chars().allMatch(Character::isDigit);
            if (alnum.length() < 3 || note.length() < 4 || onlyDigits) {
                throw new BizException("选择「存疑有误」时请写明具体疑点或正确出处（至少 4 个字，不能只是数字或符号），方便管理员核实处理");
            }
        }
        // 重新提交视为重新发起核对意见：即使曾被驳回或结案，也重置回待处理状态进入管理员队列
        jdbc.update("INSERT INTO studio_daily_line_feedback(line_id, uid, verdict, note, status) VALUES(?,?,?,?,'open') " +
                        "ON DUPLICATE KEY UPDATE verdict=VALUES(verdict), note=VALUES(note), status='open', handled_at=NULL, handle_note=''",
                lineId, CurrentUser.uid(), verdict, note);
        if (verdict.equals("suspect")) protectPublicLineOnSuspect(lineId);
        return getLineDto(lineId);
    }

    private void protectPublicLineOnSuspect(long lineId) {
        Integer openSuspects = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT uid) FROM studio_daily_line_feedback WHERE line_id=? AND verdict='suspect' AND status='open'",
                Integer.class, lineId);
        int n = openSuspects == null ? 0 : openSuspects;
        if (n >= SUSPECT_AUTO_UNVERIFY_THRESHOLD) {
            jdbc.update("UPDATE studio_daily_line SET verified=0, check_note=? WHERE id=? AND verified=1",
                    cut("收到 " + n + " 位用户反馈存疑，已自动转为待核，待管理员复核", 255), lineId);
        }
    }

    /** 撤回本人对某公共句的核对意见（只删本人行，不影响其他用户反馈与公共句状态）。 */
    public Map<String, Object> withdrawMyFeedback(long lineId) {
        jdbc.update("DELETE FROM studio_daily_line_feedback WHERE line_id=? AND uid=?", lineId, CurrentUser.uid());
        return getLineDto(lineId);
    }

    /**
     * 管理员处置某公共句的全部待处理核对意见：
     * - adopt：采纳疑点，公共句标回待核并汇总疑点写入 check_note，本句待处理意见全部结案（resolved）；
     * - reject：驳回误报，本句待处理意见标为已驳回（rejected），不改公共句 verified（也不自动升回已核）；
     * - close：管理员已通过编辑/复核处理完毕，仅将待处理意见结案，保持当前 verified 不变。
     */
    @Transactional
    public Map<String, Object> resolvePublicFeedback(long lineId, Map<String, Object> body) {
        targetOwnerUid("public");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT uid, verified FROM studio_daily_line WHERE id=?", lineId);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        if (!str(rows.get(0).get("uid")).isEmpty()) throw new BizException("核对意见处理仅针对全站公共句");
        String action = body != null ? str(body.get("action")).trim().toLowerCase() : "";
        List<String> openNotes = jdbc.queryForList(
                "SELECT note FROM studio_daily_line_feedback WHERE line_id=? AND status='open' AND verdict='suspect' AND note<>'' ORDER BY updated_at DESC LIMIT 5",
                String.class, lineId);
        if ("adopt".equals(action)) {
            String custom = body != null ? str(body.get("checkNote")).trim() : "";
            String joined = String.join("；", openNotes.stream().filter(s -> s != null && !s.isBlank()).limit(4).toList());
            String checkNote = !custom.isEmpty() ? custom : (!joined.isEmpty() ? "用户存疑反馈：" + joined : "管理员采纳用户反馈，标回待核");
            jdbc.update("UPDATE studio_daily_line SET verified=0, check_note=? WHERE id=?", cut(checkNote, 255), lineId);
            jdbc.update("UPDATE studio_daily_line_feedback SET status='resolved', handled_at=NOW(3), handle_note=? WHERE line_id=? AND status='open'",
                    cut("已采纳并转为待核处理", 255), lineId);
        } else if ("reject".equals(action)) {
            String reason = body != null && !str(body.get("reason")).isBlank() ? str(body.get("reason")).trim() : "经管理员核实为误报，已驳回";
            jdbc.update("UPDATE studio_daily_line_feedback SET status='rejected', handled_at=NOW(3), handle_note=? WHERE line_id=? AND status='open'",
                    cut(reason, 255), lineId);
        } else if ("close".equals(action)) {
            String note = body != null && !str(body.get("note")).isBlank() ? str(body.get("note")).trim() : "管理员已核实处理";
            jdbc.update("UPDATE studio_daily_line_feedback SET status='resolved', handled_at=NOW(3), handle_note=? WHERE line_id=? AND status='open'",
                    cut(note, 255), lineId);
        } else {
            throw new BizException("未知的反馈处置方式：" + action);
        }
        return getLineDto(lineId);
    }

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
        String out = callDailyAi(CurrentUser.uidOrNull(), cfg, rp);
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

    private void attachFeedback(List<Map<String, Object>> dtos) {
        if (dtos == null || dtos.isEmpty()) return;
        boolean viewerIsAdmin = hasAuthority("content:write") || hasAuthority("system:admin");
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> d : dtos) {
            d.put("feedbackOk", 0);
            d.put("feedbackSuspect", 0);
            d.put("myFeedbackVerdict", "");
            d.put("myFeedbackNote", "");
            d.put("myFeedbackStatus", "");
            d.put("myFeedbackTime", "");
            d.put("feedbacks", List.of());
            if (str(d.get("uid")).isEmpty()) ids.add(lnum(d.get("id")));
        }
        if (ids.isEmpty()) return;
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Map<String, Object>> fbs = jdbc.queryForList(
                "SELECT f.id, f.line_id, f.uid, f.verdict, f.note, f.status, f.handle_note, f.updated_at, u.display_name FROM studio_daily_line_feedback f " +
                        "LEFT JOIN studio_sys_user u ON u.id=f.uid WHERE f.line_id IN (" + placeholders + ") " +
                        "ORDER BY (f.status='open') DESC, f.updated_at DESC",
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
            List<Map<String, Object>> visible = new ArrayList<>();
            for (Map<String, Object> fb : list) {
                String v = str(fb.get("verdict"));
                String st = str(fb.get("status"));
                if ("open".equals(st)) {
                    if ("ok".equals(v)) ok++; else if ("suspect".equals(v)) sus++;
                }
                String fu = str(fb.get("uid"));
                boolean mine = viewer != null && viewer.equals(fu);
                String ts = str(fb.get("updated_at")).replace('T', ' ');
                String timeShort = ts.length() >= 19 ? ts.substring(5, 16) : ts;
                if (mine) {
                    d.put("myFeedbackVerdict", v);
                    d.put("myFeedbackNote", str(fb.get("note")));
                    d.put("myFeedbackStatus", st);
                    d.put("myFeedbackTime", timeShort);
                }
                // 隐私边界：核对意见是纠错工单而非公开评论——普通用户只下发本人意见（用于撤回与查看处理状态），完整名单仅管理员可见
                if (viewerIsAdmin || mine) {
                    if (visible.size() < 50) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", lnum(fb.get("id")));
                        item.put("userName", viewerIsAdmin ? displayNameOf(fb) : "我");
                        item.put("verdict", v);
                        item.put("note", str(fb.get("note")));
                        item.put("status", st);
                        item.put("handleNote", str(fb.get("handle_note")));
                        item.put("mine", mine);
                        item.put("time", timeShort);
                        visible.add(item);
                    }
                }
            }
            d.put("feedbackOk", ok);
            d.put("feedbackSuspect", sus);
            d.put("feedbacks", visible);
        }
    }

    private static String displayNameOf(Map<String, Object> fb) {
        String dn = str(fb.get("display_name")).trim();
        return dn.isEmpty() ? "学习者" : cut(dn, 20);
    }

    public Map<String, Object> verifyManual(Map<String, Object> body, String targetScope) {
        String ownerUid = targetOwnerUid(targetScope);        long id = body.get("id") != null ? lnum(body.get("id")) : 0L;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT uid FROM studio_daily_line WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在");
        if (!ownerUid.equals(str(rows.get(0).get("uid")))) {
            throw new BizException(403, "句子归属与当前操作目标句库不一致（公共句库与私有句库不可跨库标记）");
        }
        boolean verified = toBool(body.get("verified"));
        String note = verified ? "" : cut(str(body.get("checkNote")).isEmpty() ? "人工标记待复核" : str(body.get("checkNote")), 255);
        jdbc.update("UPDATE studio_daily_line SET verified=?, check_note=? WHERE id=?", verified ? 1 : 0, note, id);
        if (ownerUid.isEmpty()) invalidatePublicIndex();
        return getLineDto(id);
    }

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
        Map<String, Object> full = jdbc.queryForMap("SELECT text, norm_hash FROM studio_daily_line WHERE id=?", lineId);
        String nh = str(full.get("norm_hash")).isEmpty() ? DailyLibrarySeeder.normHash(str(full.get("text"))) : str(full.get("norm_hash"));
        PublicDedupIndex pubIdx = publicIndex();
        Map<String, Object> pubExact = pubIdx.exactOf(nh);
        if (pubExact != null) {
            throw new BizException(409, "全站公共句库已有这句原句（条目 #" + pubExact.get("id") + "，忽略标点/空格后正文相同），无需重复投稿。若公共版出处或原文有误，可在公共句库该句点「核对 / 反馈」提交修正意见");
        }
        jdbc.update("UPDATE studio_daily_line SET recommend_status='requested', recommended_at=NOW(3) WHERE id=?", lineId);
        return getLineDto(lineId);
    }

    /**
     * 内容管理员把私有句直接发布到公共句库（同时用于投稿收编与专属句库直发）。
     * 分类同步：若指定 publicCategoryCode 则用执行管理员分类字典中的该分类；未指定则把源分类快照 mapOrCreate 到执行管理员本地分类字典（不带作者分类 id）。
     * 公共副本默认落待核（verified=0），可选立即 AI 核对；源私有原句保留不变。
     */
    public Map<String, Object> publishToPublic(long lineId, String publicCategoryCode, boolean autoCheck, boolean forceNew) {
        if (!hasAuthority("content:write") && !hasAuthority("system:admin")) {
            throw new BizException(403, "直接写入全站公共句库需要内容写入权限（content:write）；你可以使用「推荐到公共库」投稿给管理员收编");
        }
        // 事务内只做纯数据库写入；AI 核对放到事务外，避免长事务持锁等待模型返回
        Map<String, Object> out = txTemplate.execute(st -> publishToPublicDb(lineId, publicCategoryCode, forceNew));
        if (out == null) throw new BizException("入公共句库失败，请稍后重试");

        long publicId = lnum(out.get("publicId"));
        boolean checkedPass = false;
        String autoCheckError = "";
        if (autoCheck && publicId > 0 && !Boolean.TRUE.equals(out.get("needConfirm"))
                && !toBool(out.get("publicVerified")) && hasAuthority("ai:use")) {
            try {
                Map<String, Object> q = new LinkedHashMap<>();
                q.put("ids", List.of(publicId));
                q.put("scope", "public");
                Map<String, Object> cr = checkLines(q, null);
                checkedPass = inum(cr.get("ok")) > 0;
            } catch (Exception e) {
                autoCheckError = briefError(e);
            }
        }
        if (publicId > 0) {
            invalidatePublicIndex();
            out.put("autoChecked", checkedPass);
            out.put("autoCheckError", autoCheckError);
            out.put("publicLine", getLineDto(publicId));
            out.put("message", publishResultMessage(out, checkedPass, autoCheckError));
        }
        return out;
    }

    private Map<String, Object> publishToPublicDb(long lineId, String publicCategoryCode, boolean forceNew) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_daily_line WHERE id=?", lineId);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        Map<String, Object> src = rows.get(0);
        if (str(src.get("uid")).isEmpty()) throw new BizException("这句已经在全站公共句库里了");

        Map<String, String> pubCat;
        if (publicCategoryCode != null && !publicCategoryCode.trim().isEmpty()) {
            Map<String, Object> myCat = myCategoryByCode(CurrentUser.uid(), publicCategoryCode.trim());
            if (myCat != null) pubCat = mapOfStrings(myCat);
            else pubCat = mapOfStrings(mapOrCreateMyCategory(CurrentUser.uid(), publicCategoryCode, str(src.get("category_label")), DEFAULT_COLOR, ""));
        } else {
            pubCat = mapOfStrings(mapOrCreateMyCategory(CurrentUser.uid(), str(src.get("category_code")), str(src.get("category_label")), DEFAULT_COLOR, ""));
        }

        String srcText = str(src.get("text"));
        String nh = DailyLibrarySeeder.normHash(srcText);
        String nt = DailyLibrarySeeder.normText(srcText);
        PublicDedupIndex pubIdx = publicIndex();
        Map<String, Object> pubExact = pubIdx.exactOf(nh);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("needConfirm", false);
        out.put("categoryCode", pubCat.get("code"));

        if (pubExact != null) {
            long publicId = lnum(pubExact.get("id"));
            List<Map<String, Object>> pubRows = jdbc.queryForList("SELECT character_name, source, note, original_text, tags, verified, norm_hash FROM studio_daily_line WHERE id=?", publicId);
            Map<String, Object> pub = pubRows.get(0);
            String newChar = str(pub.get("character_name")).isBlank() ? str(src.get("character_name")) : str(pub.get("character_name"));
            String newSrc = str(pub.get("source")).isBlank() ? str(src.get("source")) : str(pub.get("source"));
            String newNote = str(pub.get("note")).isBlank() ? str(src.get("note")) : str(pub.get("note"));
            String newOrig = str(pub.get("original_text")).isBlank() ? str(src.get("original_text")) : str(pub.get("original_text"));
            String mergedTags = mergeTagsUnion(str(pub.get("tags")), str(src.get("tags")));
            List<String> enrichedFields = new ArrayList<>();
            if (!newChar.equals(str(pub.get("character_name")))) enrichedFields.add("角色/作者");
            if (!newSrc.equals(str(pub.get("source")))) enrichedFields.add("出处");
            if (!newNote.equals(str(pub.get("note")))) enrichedFields.add("背景解读");
            if (!newOrig.equals(str(pub.get("original_text")))) enrichedFields.add("原文");
            if (!mergedTags.equals(str(pub.get("tags")))) enrichedFields.add("标签");
            jdbc.update("UPDATE studio_daily_line SET character_name=?, source=?, note=?, original_text=?, tags=?, norm_hash=? WHERE id=?",
                    newChar, newSrc, newNote, newOrig, mergedTags, nh, publicId);
            jdbc.update("UPDATE studio_daily_line SET recommend_status='adopted', adopted_public_id=? WHERE id=?", publicId, lineId);

            out.put("existed", true);
            out.put("adopted", false);
            out.put("merged", !enrichedFields.isEmpty());
            out.put("enrichedFields", enrichedFields);
            out.put("publicId", publicId);
            out.put("publicVerified", toBool(pub.get("verified")));
            return out;
        }

        List<Map<String, Object>> similars = pubIdx.similarsOf(nt, 3);
        if (!similars.isEmpty() && !forceNew) {
            out.put("needConfirm", true);
            out.put("existed", false);
            out.put("adopted", false);
            out.put("similars", similars);
            out.put("message", "发现 " + similars.size() + " 条疑似相似的公共句，请先对照确认是否属于同一句的不同版本");
            return out;
        }

        String hash = str(src.get("text_hash"));
        if (hash.isEmpty()) hash = DailyLibrarySeeder.hashText(srcText);
        jdbc.update("INSERT INTO studio_daily_line(uid, category_code, category_label, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash, norm_hash) " +
                        "VALUES('', ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, '', ?, ?)",
                pubCat.get("code"), pubCat.get("label"), srcText, str(src.get("character_name")), str(src.get("source")),
                str(src.get("note")), str(src.get("original_text")), str(src.get("tags")), str(src.get("origin")), hash, nh);
        Long publicId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("UPDATE studio_daily_line SET recommend_status='adopted', adopted_public_id=? WHERE id=?", publicId, lineId);

        out.put("existed", false);
        out.put("adopted", true);
        out.put("merged", false);
        out.put("publicId", publicId);
        out.put("publicVerified", false);
        return out;
    }

    /** 入公共库结果文案：数据库写入完成后统一拼装（AI 核对结果由外层传入，避免文案与事务外结果不一致）。 */
    private static String publishResultMessage(Map<String, Object> out, boolean checkedPass, String autoCheckError) {
        long publicId = lnum(out.get("publicId"));
        if (Boolean.TRUE.equals(out.get("existed"))) {
            String msg = "全站公共句库已有相同原句（条目 #" + publicId + "，忽略标点/空格后正文一致），未重复新建；已关联你的私有原句";
            @SuppressWarnings("unchecked")
            List<String> enriched = (List<String>) out.getOrDefault("enrichedFields", List.of());
            if (!enriched.isEmpty()) msg += "，并把更完整的" + String.join("、", enriched) + "补进了公共句";
            msg += checkedPass ? "，公共句已通过 AI 核对转为「已核」" : "（你的私有原句保持不变）";
            return msg;
        }
        return checkedPass
                ? "已直接入公共句库并通过 AI 核对转为「已核」（你的私有原句保持不变，已关联公共句 #" + publicId + "）"
                : ("已直接入公共句库（当前为「待核」" + (autoCheckError.isEmpty()
                    ? "，可在公共句库点「AI 核对」或「标为已核」" : "，自动 AI 核对未成功：" + autoCheckError) + "）");
    }

    /**
     * 批量入公共库（管理员在「我的专属句库」勾选多句一次提交）：
     * 每句独立事务处理，结果分为 created（新建）、merged（归并到已有公共句）、needConfirm（疑似近似待确认，未入库）、failed（失败）；
     * forceNew=true 时对确认过的近似句强制作为新句入库；
     * autoCheck=true 且本轮新建/归并后公共句仍为待核时，按每批最多 10 句补做 AI 核对。
     */
    public Map<String, Object> batchPublishToPublic(Map<String, Object> body) {
        if (!hasAuthority("content:write") && !hasAuthority("system:admin")) {
            throw new BizException(403, "直接写入全站公共句库需要内容写入权限（content:write）");
        }
        List<Long> ids = new ArrayList<>();
        if (body != null && body.get("ids") instanceof List<?> raw) {
            for (Object o : raw) {
                long id = lnum(o);
                if (id > 0 && !ids.contains(id)) ids.add(id);
            }
        }
        if (ids.isEmpty()) throw new BizException("请先勾选要加入公共库的私有句");
        if (ids.size() > 100) throw new BizException("单次最多批量处理 100 句，请分批提交");
        String catCode = body != null && body.get("categoryCode") != null ? String.valueOf(body.get("categoryCode")).trim() : "";
        if (catCode.isEmpty()) catCode = null;
        boolean autoCheck = body == null || body.get("autoCheck") == null || !"false".equals(String.valueOf(body.get("autoCheck")));
        boolean forceNew = body != null && "true".equals(String.valueOf(body.get("forceNew")));
        final String pubCatCode = catCode;

        List<Map<String, Object>> results = new ArrayList<>();
        List<Map<String, Object>> needConfirm = new ArrayList<>();
        List<Map<String, Object>> failed = new ArrayList<>();
        List<Long> touchedPublicIds = new ArrayList<>();
        int created = 0, merged = 0, enrichedCount = 0;
        for (Long id : ids) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            try {
                Map<String, Object> r = txTemplate.execute(st -> publishToPublic(id, pubCatCode, false, forceNew));
                if (r == null) throw new BizException("处理失败");
                if (Boolean.TRUE.equals(r.get("needConfirm"))) {
                    List<Map<String, Object>> srcRows = jdbc.queryForList(
                            "SELECT text, category_label, character_name, source FROM studio_daily_line WHERE id=?", id);
                    Map<String, Object> src = srcRows.isEmpty() ? Map.of() : srcRows.get(0);
                    item.put("outcome", "needConfirm");
                    item.put("text", str(src.get("text")));
                    item.put("categoryLabel", str(src.get("category_label")));
                    item.put("characterName", str(src.get("character_name")));
                    item.put("source", str(src.get("source")));
                    item.put("similars", r.get("similars"));
                    item.put("message", str(r.get("message")));
                    needConfirm.add(item);
                    results.add(item);
                    continue;
                }
                long publicId = lnum(r.get("publicId"));
                boolean existed = Boolean.TRUE.equals(r.get("existed"));
                if (existed) {
                    merged++;
                    if (Boolean.TRUE.equals(r.get("merged"))) enrichedCount++;
                    item.put("outcome", "merged");
                    item.put("enrichedFields", r.get("enrichedFields"));
                } else {
                    created++;
                    item.put("outcome", "created");
                }
                item.put("publicId", publicId);
                item.put("message", str(r.get("message")));
                if (publicId > 0 && !touchedPublicIds.contains(publicId)) touchedPublicIds.add(publicId);
                results.add(item);
            } catch (Exception e) {
                item.put("outcome", "failed");
                item.put("message", e instanceof BizException ? e.getMessage() : briefError(e));
                failed.add(item);
                results.add(item);
            }
        }

        Map<String, Object> autoCheckOut = new LinkedHashMap<>();
        boolean checkRequested = autoCheck && hasAuthority("ai:use");
        autoCheckOut.put("requested", checkRequested);
        int checkChecked = 0, checkOk = 0, checkSuspect = 0, checkSkipped = 0;
        String checkError = "";
        if (checkRequested && !touchedPublicIds.isEmpty()) {
            try {
                String ph = String.join(",", Collections.nCopies(touchedPublicIds.size(), "?"));
                List<Long> pendingIds = jdbc.queryForList(
                        "SELECT id FROM studio_daily_line WHERE uid='' AND verified=0 AND id IN (" + ph + ") ORDER BY id ASC",
                        Long.class, touchedPublicIds.toArray());
                for (int i = 0; i < pendingIds.size(); i += 10) {
                    List<Long> chunk = new ArrayList<>(pendingIds.subList(i, Math.min(i + 10, pendingIds.size())));
                    Map<String, Object> q = new LinkedHashMap<>();
                    q.put("ids", chunk);
                    q.put("scope", "public");
                    Map<String, Object> cr = checkLines(q, null);
                    checkChecked += inum(cr.get("checked"));
                    checkOk += inum(cr.get("ok"));
                    checkSuspect += inum(cr.get("suspect"));
                    checkSkipped += inum(cr.get("skipped"));
                }
            } catch (Exception e) {
                checkError = briefError(e);
            }
        }
        autoCheckOut.put("checked", checkChecked);
        autoCheckOut.put("ok", checkOk);
        autoCheckOut.put("suspect", checkSuspect);
        autoCheckOut.put("skipped", checkSkipped);
        autoCheckOut.put("error", checkError);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", ids.size());
        out.put("created", created);
        out.put("merged", merged);
        out.put("enriched", enrichedCount);
        out.put("needConfirmCount", needConfirm.size());
        out.put("failedCount", failed.size());
        out.put("needConfirm", needConfirm);
        out.put("failed", failed);
        out.put("results", results);
        out.put("autoCheck", autoCheckOut);
        return out;
    }

    /** 把公共句「收进我的句库」：复制为本人私有句并关联源公共句 id，分类按 code/名称快照同步进本人分类字典。 */
    @Transactional
    public Map<String, Object> forkToMine(long lineId) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_daily_line WHERE id=?", lineId);
        if (rows.isEmpty()) throw new BizException(404, "句子不存在或已被删除");
        Map<String, Object> src = rows.get(0);
        if (!str(src.get("uid")).isEmpty() && !uid.equals(str(src.get("uid")))) {
            throw new BizException(403, "只能把全站公共句库的句子收进我的句库");
        }
        if (uid.equals(str(src.get("uid")))) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("forked", false);
            out.put("existed", true);
            out.put("line", getLineDto(lineId));
            out.put("message", "这句已经在你的专属句库里了");
            return out;
        }
        ensureSeeded(uid);
        Map<String, Object> cat = mapOrCreateMyCategory(uid, str(src.get("category_code")), str(src.get("category_label")), DEFAULT_COLOR, "");
        String text = str(src.get("text")).trim();
        String hash = str(src.get("text_hash"));
        if (hash.isEmpty()) hash = DailyLibrarySeeder.hashText(text);
        String nh = DailyLibrarySeeder.normHash(text);
        List<Long> mineExist = jdbc.queryForList("SELECT id FROM studio_daily_line WHERE uid=? AND norm_hash=?", Long.class, uid, nh);
        Map<String, Object> out = new LinkedHashMap<>();
        if (!mineExist.isEmpty()) {
            Long mineId = mineExist.get(0);
            jdbc.update("UPDATE studio_daily_line SET adopted_public_id=COALESCE(adopted_public_id, ?), norm_hash=? WHERE id=?", lineId, nh, mineId);
            out.put("forked", false);
            out.put("existed", true);
            out.put("line", getLineDto(mineId));
            out.put("message", "你的专属句库已有这句（已复用原私有句并关联公共句），未重复复制");
            return out;
        }
        String origin = str(src.get("origin"));
        if (origin.isEmpty()) origin = "library";
        boolean inheritVerified = toBool(src.get("verified"));
        jdbc.update("INSERT INTO studio_daily_line(uid, category_code, category_label, text, character_name, source, note, original_text, tags, origin, verified, check_note, text_hash, norm_hash, adopted_public_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,'',?,?,?)",
                uid, str(cat.get("code")), str(cat.get("label")), text, str(src.get("character_name")), str(src.get("source")),
                str(src.get("note")), str(src.get("original_text")), str(src.get("tags")), origin, inheritVerified ? 1 : 0, hash, nh, lineId);
        Long newId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        out.put("forked", true);
        out.put("existed", false);
        out.put("categoryCreated", Boolean.TRUE.equals(cat.get("created")));
        out.put("categoryLabel", str(cat.get("label")));
        out.put("line", getLineDto(newId));
        out.put("message", "已收进我的专属句库，归入分类「" + cat.get("label") + "」" + (Boolean.TRUE.equals(cat.get("created")) ? "（已在你的分类里自动新建同名分类）" : "") + (inheritVerified ? "" : "（原公共句尚未已核，已标待核）"));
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
        Integer c = null;
        try {
            c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line WHERE uid=? AND verified=0", Integer.class, uid);
        } catch (Exception ignored) {}
        if (c == null || c <= 0) return;
        try {
            startAutoCheckJob(limit, cfg, uid);
        } catch (Exception e) {
            LOG.warn("触发每日一句后台自动核对未启动：{}", e.getMessage());
        }
    }

    /** 启动一个持久化自动核对任务（每天自动触发与任务中心手动重试共用同一执行方法）。 */
    public Map<String, Object> startAutoCheckJob(long limit, AiEngine.ProviderConfig cfg, String uid) {
        if (uid == null || uid.isEmpty()) throw new BizException(401, "请先登录");
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) throw new BizException(AiEngine.NO_PRIVATE_KEY_MSG);
        long effLimit = limit > 0 ? limit : 5;
        synchronized (autoCheckStartLock) {
            reapStaleAutoChecks(uid);
            List<Map<String, Object>> running = jdbc.queryForList(
                    "SELECT id FROM studio_daily_auto_check_job WHERE uid=? AND status='RUNNING' LIMIT 1", uid);
            if (!running.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("id", running.get(0).get("id"));
                out.put("reused", true);
                return out;
            }
            try {
                jdbc.update("INSERT INTO studio_daily_auto_check_job(uid, status, total, percent, detail, started_at) "
                        + "VALUES(?, 'RUNNING', 0, 5, '准备核对原句…', NOW(3))", uid);
            } catch (DuplicateKeyException dup) {
                List<Map<String, Object>> concurrent = jdbc.queryForList(
                        "SELECT id FROM studio_daily_auto_check_job WHERE uid=? AND status='RUNNING' LIMIT 1", uid);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("id", concurrent.isEmpty() ? null : concurrent.get(0).get("id"));
                out.put("reused", true);
                return out;
            }
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            final long jobId = id == null ? 0L : id.longValue();
            try {
                autoCheckExecutor.execute(() -> runAutoCheckJob(jobId, effLimit, cfg, uid));
            } catch (Exception e) {
                jdbc.update("UPDATE studio_daily_auto_check_job SET status='FAILED', percent=0, error_message='核对任务排队失败', finished_at=NOW(3) WHERE id=? AND status='RUNNING'", jobId);
                throw new BizException("核对任务排队失败，请稍后重试");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", jobId);
            out.put("reused", false);
            return out;
        }
    }

    public Map<String, Object> cancelAutoCheck(long jobId) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status FROM studio_daily_auto_check_job WHERE id=? AND uid=? LIMIT 1", jobId, uid);
        if (rows.isEmpty()) throw new BizException(404, "核对任务不存在");
        int updated = jdbc.update("UPDATE studio_daily_auto_check_job SET status='CANCELLED', finished_at=NOW(3), updated_at=NOW(3) "
                + "WHERE id=? AND uid=? AND status='RUNNING'", jobId, uid);
        if (updated == 0) throw new BizException(409, "核对任务已结束，无需取消");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", jobId);
        out.put("status", "CANCELLED");
        return out;
    }

    public Map<String, Object> retryAutoCheck(long jobId) {
        String uid = CurrentUser.uid();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM studio_daily_auto_check_job WHERE id=? AND uid=? LIMIT 1", jobId, uid);
        if (rows.isEmpty()) throw new BizException(404, "核对任务不存在");
        Map<String, Object> row = rows.get(0);
        String st = str(row.get("status"));
        if ("CANCELLED".equals(st)) throw new BizException(400, "已取消的任务不可直接重试");
        if ("RUNNING".equals(st)) throw new BizException(409, "该核对任务正在运行中");
        AiEngine.ProviderConfig cfg = safeActiveProvider();
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) throw new BizException(AiEngine.NO_PRIVATE_KEY_MSG);
        long lim = inum(row.get("total")) > 0 ? inum(row.get("total")) : 5;
        return startAutoCheckJob(lim, cfg, uid);
    }

    private boolean isAutoCheckRunning(long jobId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status FROM studio_daily_auto_check_job WHERE id=? LIMIT 1", jobId);
        return !rows.isEmpty() && "RUNNING".equals(str(rows.get(0).get("status")));
    }

    void runAutoCheckJob(long jobId, long limit, AiEngine.ProviderConfig cfg, String ownerUid) {
        try {
            Integer pendingObj = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line WHERE uid=? AND verified=0", Integer.class, ownerUid);
            int pending = pendingObj == null ? 0 : pendingObj;
            int batchTotal = Math.min(clamp((int) limit, 1, 10), pending);
            if (batchTotal <= 0) {
                jdbc.update("UPDATE studio_daily_auto_check_job SET status='SUCCESS', total=0, done=0, percent=100, detail='当前没有待核对句子', finished_at=NOW(3), updated_at=NOW(3) WHERE id=? AND status='RUNNING'", jobId);
                return;
            }
            int updated = jdbc.update("UPDATE studio_daily_auto_check_job SET total=?, percent=15, detail=?, updated_at=NOW(3) WHERE id=? AND status='RUNNING'",
                    batchTotal, "正在核对 " + batchTotal + " 句原句…", jobId);
            if (updated == 0) return;
            Map<String, Object> summary = checkOwnLinesAsync(limit, cfg, ownerUid, () -> !isAutoCheckRunning(jobId));
            int checked = inum(summary.get("checked"));
            int ok = inum(summary.get("ok"));
            int suspect = inum(summary.get("suspect"));
            jdbc.update("UPDATE studio_daily_auto_check_job SET status='SUCCESS', done=?, percent=100, detail=?, finished_at=NOW(3), updated_at=NOW(3) WHERE id=? AND status='RUNNING'",
                    checked, "核对 " + checked + " 句：通过 " + ok + (suspect > 0 ? " · 存疑 " + suspect : ""), jobId);
        } catch (TaskCancelledException ce) {
            jdbc.update("UPDATE studio_daily_auto_check_job SET status='CANCELLED', finished_at=NOW(3), updated_at=NOW(3) WHERE id=?", jobId);
        } catch (Exception e) {
            LOG.warn("每日一句后台自动核对失败 jobId={}: {}", jobId, e.getMessage());
            String msg = e instanceof BizException ? cut(e.getMessage(), 480) : cut(briefError(e), 480);
            try {
                jdbc.update("UPDATE studio_daily_auto_check_job SET status='FAILED', percent=0, detail='自动核对未完成', error_message=?, finished_at=NOW(3), updated_at=NOW(3) WHERE id=? AND status='RUNNING'",
                        msg, jobId);
            } catch (Exception ignored) {}
        }
    }

    /** 当前用户正在运行的每日一句后台任务（生成 + 持久化自动核对，供任务中心聚合展示）。 */
    public List<Map<String, Object>> activeBackgroundTasks() {
        String uid = CurrentUser.uid();
        reapStaleGenJobs(uid, false);
        reapStaleAutoChecks(uid);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT * FROM studio_daily_gen_job WHERE uid=? AND status='RUNNING' ORDER BY id DESC LIMIT 5", uid)) {
            String scopeLabel = "public".equals(str(r.get("target_scope"))) ? "公共句库" : "我的私有句库";
            String theme = str(r.get("theme_clean")).trim();
            String subtitle = scopeLabel + " · " + str(r.get("effective_category_label")) + " · 生成 " + inum(r.get("want_count")) + " 条"
                    + (theme.isEmpty() ? "" : " · 主题：" + cut(theme, 24));
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("key", "daily-gen-" + str(r.get("job_key")));
            t.put("kind", "daily_gen_preview");
            t.put("taskId", str(r.get("job_key")));
            t.put("jobId", str(r.get("job_key")));
            t.put("title", "每日一句 · AI 生成候选");
            t.put("subtitle", subtitle);
            t.put("detail", str(r.get("detail")));
            t.put("done", 0);
            t.put("total", 0);
            t.put("percent", inum(r.get("percent")));
            t.put("startedAt", fmtDbTime(r.get("started_at")));
            out.add(t);
        }
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT * FROM studio_daily_auto_check_job WHERE uid=? AND status='RUNNING' ORDER BY id DESC LIMIT 5", uid)) {
            long cid = lnum(r.get("id"));
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("key", "daily-check-" + cid);
            task.put("kind", "daily_auto_check");
            task.put("taskId", String.valueOf(cid));
            task.put("title", "每日一句 · 自动核对");
            task.put("subtitle", "正在用 AI 核对你的专属句库");
            task.put("detail", str(r.get("detail")));
            task.put("done", inum(r.get("done")));
            task.put("total", inum(r.get("total")));
            task.put("percent", inum(r.get("percent")));
            task.put("startedAt", fmtDbTime(r.get("started_at")));
            out.add(task);
        }
        return out;
    }

    /* ==================== 工具方法 ==================== */

    private void assertAllowGen(String catCode, String editorUid) {
        Map<String, Object> myCat = myCategoryByCode(editorUid, catCode);
        if (myCat == null || !toBool(myCat.get("allow_gen")) || "real".equals(catCode)) {
            throw new BizException("该分类未开启「允许 AI 补句」（真实语录库不生成）；可换分类或使用原文拆条导入");
        }
    }

    private AiEngine.ProviderConfig requireProvider() {
        AiEngine.ProviderConfig cfg = safeActiveProvider();
        if (cfg == null || cfg.apiKey() == null || cfg.apiKey().isBlank()) throw new BizException(AiEngine.NO_PRIVATE_KEY_MSG);
        return cfg;
    }

    private AiEngine.ProviderConfig safeActiveProvider() {
        try { return providerHolder.activeProvider(); } catch (Exception e) { return null; }
    }

    /** 后台任务取模型：按 uid 显式解析，不依赖后台线程里并不存在的 SecurityContext。 */
    private AiEngine.ProviderConfig safeProviderFor(String uid) {
        try {
            AiEngine.ProviderConfig cfg = providerHolder.activeProviderForUid(uid);
            return cfg != null ? cfg : providerHolder.activeProvider();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 切片 6：每日一句所有 AI 调用统一经模型网关（purpose=DAILY，structuredFast 短 JSON 任务）。
     * 后台任务线程没有 SecurityContext，提供商配置由调用方显式传入（已在请求线程/按 owner uid 解析）。
     */
    private String callDailyAi(String uid, AiEngine.ProviderConfig cfg, PromptService.RenderedPrompt rp) {
        String ledgerUid = uid != null && !uid.isBlank() ? uid : CurrentUser.uidOrNull();
        AiModelGateway.ModelCallRequest req = AiModelGateway.legacyRequest(
                ledgerUid, "DAILY", cfg, rp.system(), rp.user(), List.of());
        return gateway.callRich(req, AiEngine.RichCallOptions.structuredFast(), cfg).content();
    }

    public static boolean hasAuthority(String auth) {
        var a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null) return false;
        for (GrantedAuthority ga : a.getAuthorities()) if (auth.equals(ga.getAuthority())) return true;
        return false;
    }

    private Map<String, Object> normalizeCandidate(Map<String, Object> m, String catCode) {
        String charName = m.get("characterName") != null ? str(m.get("characterName"))
                : (m.get("character") != null ? str(m.get("character")) : str(m.get("author")));
        Object orig = m.get("originalText") != null ? m.get("originalText") : m.get("orig");
        Object tagsRaw = m.get("tags");
        String tags = tagsRaw instanceof List<?> l ? String.join("、", l.stream().map(String::valueOf).toList()) : str(tagsRaw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("categoryCode", catCode);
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
        m.put("categoryCode", str(r.get("category_code")));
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
        m.put("adoptedPublicId", r.get("adopted_public_id") == null ? null : lnum(r.get("adopted_public_id")));
        m.put("pubExact", null);
        m.put("similars", List.of());
        m.put("recommendedAt", r.get("recommended_at") == null ? "" : String.valueOf(r.get("recommended_at")).replace('T', ' ').substring(0, 19));
        return m;
    }

    /* ==================== 跨库重复识别：强指纹精确判重 + 本地相似度疑似判重 ==================== */

    /** 为「我的专属句库」「投稿收编箱」的私有行批量挂上公共库完全命中句（pubExact）与疑似相似句（similars，最多 3 条）。 */
    private void attachPublicMatches(List<Map<String, Object>> dtos) {
        List<Map<String, Object>> privates = new ArrayList<>();
        for (Map<String, Object> d : dtos) {
            if (Boolean.TRUE.equals(d.get("isPrivate")) || !str(d.get("uid")).isEmpty()) privates.add(d);
        }
        if (privates.isEmpty()) return;
        PublicDedupIndex pubIdx = publicIndex();
        for (Map<String, Object> d : privates) {
            String text = str(d.get("text"));
            d.put("pubExact", pubIdx.exactOf(DailyLibrarySeeder.normHash(text)));
            d.put("similars", pubIdx.similarsOf(DailyLibrarySeeder.normText(text), 3));
        }
    }

    private static String mergeTagsUnion(String a, String b) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String s : (a + "、" + b).split("[、,，;；\\s]+")) {
            String t = s.trim();
            if (!t.isEmpty()) set.add(t);
        }
        return cut(String.join("、", set), 255);
    }

    /**
     * 取公共句查重索引：命中缓存时只有一次轻量 COUNT/MAX 校验。
     * 写入路径会显式失效；删除走撤销服务（本类感知不到）时由签名变化自动失效，不会长期脏读。
     */
    private PublicDedupIndex publicIndex() {
        PublicDedupIndex cached = publicIndexCache;
        if (cached != null && System.currentTimeMillis() - publicIndexBuiltAt < 120_000L) {
            String sig = publicIndexSignature();
            if (sig.isEmpty() || sig.equals(publicIndexSig)) return cached;
        }
        synchronized (publicIndexLock) {
            PublicDedupIndex cur = publicIndexCache;
            String sig = publicIndexSignature();
            if (cur != null && System.currentTimeMillis() - publicIndexBuiltAt < 120_000L
                    && (sig.isEmpty() || sig.equals(publicIndexSig))) {
                return cur;
            }
            PublicDedupIndex built = new PublicDedupIndex();
            publicIndexCache = built;
            publicIndexSig = sig;
            publicIndexBuiltAt = System.currentTimeMillis();
            return built;
        }
    }

    private String publicIndexSignature() {
        try {
            Map<String, Object> r = jdbc.queryForMap(
                    "SELECT COUNT(*) AS c, COALESCE(MAX(id),0) AS m FROM studio_daily_line WHERE uid=''");
            return r == null ? "" : str(r.get("c")) + ":" + str(r.get("m"));
        } catch (Exception e) {
            return "";
        }
    }

    private void invalidatePublicIndex() {
        publicIndexCache = null;
        publicIndexSig = "";
    }

    /** 公共句库查重索引：每次批量操作加载一次，先按规范化指纹秒查精确项，再用二元字组预筛 + 编辑距离找疑似近似句。 */
    private class PublicDedupIndex {
        private final List<Map<String, Object>> rows = new ArrayList<>();
        private final Map<String, Map<String, Object>> byHash = new HashMap<>();
        private final Map<Long, Set<String>> bigrams = new HashMap<>();

        PublicDedupIndex() {
            this(jdbc.queryForList("SELECT id, text, character_name, source, verified, norm_hash, category_label FROM studio_daily_line WHERE uid=''"));
        }

        PublicDedupIndex(List<Map<String, Object>> source) {
            for (Map<String, Object> r : source) {
                String text = str(r.get("text"));
                String nt = DailyLibrarySeeder.normText(text);
                String nh = str(r.get("norm_hash"));
                if (nh.isEmpty()) nh = DailyLibrarySeeder.normHash(text);
                Map<String, Object> row = new HashMap<>();
                row.put("id", lnum(r.get("id")));
                row.put("text", text);
                row.put("characterName", str(r.get("character_name")));
                row.put("source", str(r.get("source")));
                row.put("categoryLabel", str(r.get("category_label")));
                row.put("verified", toBool(r.get("verified")));
                row.put("norm", nt);
                rows.add(row);
                bigrams.put(lnum(r.get("id")), bigramsOf(nt));
                Map<String, Object> prev = byHash.get(nh);
                if (prev == null || (!Boolean.TRUE.equals(prev.get("verified")) && Boolean.TRUE.equals(row.get("verified")))) {
                    byHash.put(nh, row);
                }
            }
        }

        private Map<String, Object> brief(Map<String, Object> r) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("text", r.get("text"));
            m.put("characterName", r.get("characterName"));
            m.put("source", r.get("source"));
            m.put("verified", r.get("verified"));
            return m;
        }

        Map<String, Object> exactOf(String normHash) {
            Map<String, Object> hit = byHash.get(normHash);
            return hit == null ? null : brief(hit);
        }

        List<Map<String, Object>> similarsOf(String normText, int limit) {
            List<Map<String, Object>> hits = new ArrayList<>();
            if (normText == null || normText.length() < 5) return hits;
            Set<String> tb = bigramsOf(normText);
            for (Map<String, Object> r : rows) {
                String rn = str(r.get("norm"));
                if (rn.isEmpty() || rn.equals(normText)) continue;
                int minLen = Math.min(rn.length(), normText.length());
                int maxLen = Math.max(rn.length(), normText.length());
                int sim = -1;
                String relation = null;
                if (minLen >= 6 && (normText.contains(rn) || rn.contains(normText))) {
                    int ratio = (int) Math.round(100.0 * minLen / maxLen);
                    if (ratio >= 45 || minLen >= 12) {
                        sim = Math.max(ratio, 50);
                        relation = "contain";
                    }
                }
                if (sim < 0) {
                    if (minLen < 5 || maxLen > 300 || (double) minLen / maxLen < 0.78) continue;
                    Set<String> rb = bigrams.get(r.get("id"));
                    int overlap = 0;
                    for (String g : tb) if (rb.contains(g)) overlap++;
                    if (overlap < 3 || (2.0 * overlap / (tb.size() + rb.size())) < 0.30) continue;
                    int dist = levenshtein(rn, normText);
                    double s = 1.0 - dist / (double) maxLen;
                    if (s >= 0.85) {
                        sim = (int) Math.round(s * 100);
                        relation = "similar";
                    }
                }
                if (sim >= 0) {
                    Map<String, Object> m = brief(r);
                    m.put("similarity", sim);
                    m.put("relation", relation);
                    hits.add(m);
                }
            }
            hits.sort((a, b) -> {
                int c = Integer.compare(inum(b.get("similarity")), inum(a.get("similarity")));
                return c != 0 ? c : Long.compare(lnum(a.get("id")), lnum(b.get("id")));
            });
            return hits.size() > limit ? new ArrayList<>(hits.subList(0, limit)) : hits;
        }

        private static Set<String> bigramsOf(String s) {
            Set<String> set = new HashSet<>();
            for (int i = 0; i + 2 <= s.length(); i++) set.add(s.substring(i, i + 2));
            if (s.length() == 1) set.add(s);
            return set;
        }

        private static int levenshtein(String a, String b) {
            int[] prev = new int[b.length() + 1];
            int[] cur = new int[b.length() + 1];
            for (int j = 0; j <= b.length(); j++) prev[j] = j;
            for (int i = 1; i <= a.length(); i++) {
                cur[0] = i;
                char ca = a.charAt(i - 1);
                for (int j = 1; j <= b.length(); j++) {
                    int cost = ca == b.charAt(j - 1) ? 0 : 1;
                    cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                }
                int[] tmp = prev; prev = cur; cur = tmp;
            }
            return prev[b.length()];
        }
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
