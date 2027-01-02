package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 灰度发布与回滚（方案 14.3，切片 17 提示词，切片 21 全维度请求级灰度）。
 *
 * <p>五个独立维度，各自独立版本、独立激活指针与独立金丝雀配置，互不影响：
 * <ul>
 *   <li><b>PROMPT</b>：复用 {@code studio_ai_prompt_version} 与 {@code current_version_id}；</li>
 *   <li><b>MODEL</b>：版本 config 描述 providerName / model（API Key 始终取用户自己的私有 provider，不共享密钥）；</li>
 *   <li><b>EMBEDDING</b>：版本 config 描述 model / provider / dim；查询侧按模型路由并保留旧模型索引版本，未建对应索引时安全回落并显式标注；</li>
 *   <li><b>RETRIEVAL</b>：版本 config 描述 rrfK / lexicalWeight / semanticWeight / candidateMultiplier；</li>
 *   <li><b>CAPABILITY_SCHEMA</b>：版本 config 描述校验严格度（未知字段、空必填、危险键、嵌套深度）。</li>
 * </ul>
 * 激活指针与金丝雀配置存 {@code studio_sys_setting}（key = {@code ai.rollout.<dim>.active / .canary}）；
 * 版本定义存 {@code studio_ai_rollout_version}。回滚/切换只改指针并清金丝雀，不删除任何历史版本。</p>
 */
@Service
public class AiRolloutService {

    public static final String PROMPT_CANARY_PREFIX = "ai.rollout.prompt.";
    public static final String ACTIVE_PREFIX = "ai.rollout.";
    public static final String ACTIVE_SUFFIX = ".active";
    public static final String CANARY_SUFFIX = ".canary";
    public static final Set<String> DIMENSIONS = Set.of("MODEL", "EMBEDDING", "RETRIEVAL", "CAPABILITY_SCHEMA");

    public static final String DIM_MODEL = "MODEL";
    public static final String DIM_EMBEDDING = "EMBEDDING";
    public static final String DIM_RETRIEVAL = "RETRIEVAL";
    public static final String DIM_CAPABILITY_SCHEMA = "CAPABILITY_SCHEMA";

    public record PromptCanary(Long versionId, int percent, List<String> canaryUids) {}

    /** 通用维度金丝雀配置。 */
    public record CanaryConfig(String versionKey, int percent, List<String> canaryUids) {}

    /** 一次请求级选择结果：activeVersion 为当前激活指针，chosenVersion 为本次请求实际命中的版本。 */
    public record Decision(String dimension, String activeVersion, String chosenVersion, boolean canaryHit,
                           Map<String, Object> config) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dimension", dimension);
            m.put("activeVersion", activeVersion);
            m.put("chosenVersion", chosenVersion);
            m.put("canaryHit", canaryHit);
            m.put("config", config == null ? Map.of() : config);
            return m;
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final EmbeddingService embedding;

    public AiRolloutService(JdbcTemplate jdbc, ObjectMapper om, EmbeddingService embedding) {
        this.jdbc = jdbc;
        this.om = om;
        this.embedding = embedding;
    }

    /** 启动时幂等补齐内置版本（兼容空库初始化快照跳过迁移的场景；不覆盖管理员新增或修改的版本）。 */
    @jakarta.annotation.PostConstruct
    public void ensureBuiltinVersions() {
        seed("MODEL", "default", "跟随用户当前激活模型", Map.of(), "默认版本：使用用户自己的激活 provider 与模型");
        seed("MODEL", "deepseek-flash", "DeepSeek 官方 · deepseek-flash",
                Map.of("providerName", "DeepSeek 官方", "model", "deepseek-flash"), "需用户已配置同名提供商");
        seed("MODEL", "doubao-seed-2-1-pro-260915", "火山方舟（豆包 Doubao）",
                Map.of("providerName", "火山方舟（豆包 Doubao）", "model", "doubao-seed-2-1-pro-260915"), "需用户已配置同名提供商");
        seed("EMBEDDING", "bge-m3", "BGE-M3（1024 维语义向量）",
                Map.of("model", "bge-m3", "provider", "bge-m3", "dim", 1024), "生产默认语义向量模型");
        seed("EMBEDDING", "local-hash-1024-v1", "本地哈希 1024 维（同维灰度候选）",
                Map.of("model", "local-hash-1024-v1", "provider", "hash", "dim", 1024), "与 1024 维索引同维，可用于无外发灰度测试");
        seed("RETRIEVAL", "hybrid-rrf-v1", "混合检索 RRF v1（等权）",
                Map.of("mode", "hybrid", "rrfK", 60, "lexicalWeight", 1.0, "semanticWeight", 1.0, "candidateMultiplier", 3), "默认策略");
        seed("RETRIEVAL", "weighted-rrf-v2", "加权 RRF v2（语义优先）",
                Map.of("mode", "hybrid", "rrfK", 40, "lexicalWeight", 0.6, "semanticWeight", 1.4, "candidateMultiplier", 4), "候选放大 4 倍、语义权重更高");
        seed("CAPABILITY_SCHEMA", "capability-schema-v2", "能力 Schema v2（默认）",
                Map.of("closedByDefault", false, "rejectEmptyRequired", false, "rejectDangerousKeys", false, "maxDepth", 32), "现有校验规则");
        seed("CAPABILITY_SCHEMA", "capability-schema-v3", "能力 Schema v3（严格）",
                Map.of("closedByDefault", true, "rejectEmptyRequired", true, "rejectDangerousKeys", true, "maxDepth", 8), "默认禁止未声明字段，拒绝空必填/危险键/过深嵌套");
    }

    private void seed(String dimension, String key, String title, Map<String, Object> config, String note) {
        try {
            jdbc.update("INSERT IGNORE INTO studio_ai_rollout_version(dimension, version_key, title, config_json, note, created_by) "
                    + "VALUES(?,?,?,?,?,?)", dimension, key, title, writeJson(config), note, "system");
        } catch (Exception ignored) {
            // 旧库未迁移时不影响其它业务；迁移完成后下次启动补齐
        }
    }

    // ==================== 提示词（原有维度，行为保持不变） ====================

    /** 读取某提示词的金丝雀配置；未配置或配置损坏返回 null（回落到当前激活版本）。 */
    public PromptCanary promptCanary(String slotKey) {
        String raw = setting(PROMPT_CANARY_PREFIX + slotKey);
        if (raw == null || raw.isBlank()) return null;
        try {
            Map<String, Object> m = om.readValue(raw, new TypeReference<Map<String, Object>>() {});
            Long vid = m.get("versionId") instanceof Number n ? n.longValue() : null;
            int percent = m.get("percent") instanceof Number n ? Math.max(0, Math.min(100, n.intValue())) : 0;
            List<String> uids = new ArrayList<>();
            if (m.get("canaryUids") instanceof List<?> l) {
                for (Object o : l) if (o != null && !String.valueOf(o).isBlank()) uids.add(String.valueOf(o));
            }
            return new PromptCanary(vid, percent, uids);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 运行时选择提示词版本：当前激活版本 vs 金丝雀版本。按 uid 稳定分桶（同一用户同一 slotKey 结果稳定），
     * 无 uid（公共渲染）或未配置金丝雀时返回激活版本。
     */
    public Long choosePromptVersion(String slotKey, String uid, Long activeVersionId) {
        PromptCanary c = promptCanary(slotKey);
        if (c == null || c.versionId() == null || c.versionId().equals(activeVersionId)) return activeVersionId;
        if (uid == null || uid.isBlank()) return activeVersionId;
        if (c.canaryUids().contains(uid)) return c.versionId();
        if (c.percent() > 0 && bucket(uid, slotKey) < c.percent()) return c.versionId();
        return activeVersionId;
    }

    /** 开启/调整提示词金丝雀。percent=0 且白名单为空时不改指针（仍按激活版本）。 */
    public Map<String, Object> startPromptCanary(String slotKey, Long versionId, Integer percent, List<String> canaryUids, String operatorUid) {
        long promptId = requirePrompt(slotKey, versionId);
        int p = percent == null ? 0 : Math.max(0, Math.min(100, percent));
        List<String> uids = cleanUids(canaryUids);
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("versionId", versionId);
        cfg.put("percent", p);
        cfg.put("canaryUids", uids);
        putSetting(PROMPT_CANARY_PREFIX + slotKey, writeJson(cfg), operatorUid);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slotKey", slotKey);
        out.put("promptId", promptId);
        out.put("canaryVersionId", versionId);
        out.put("percent", p);
        out.put("canaryUids", uids);
        out.put("note", "只在灰度命中用户上生效；其余用户与公共渲染仍使用当前激活版本");
        return out;
    }

    /** 停止提示词金丝雀（不切指针）：灰度立即回落到当前激活版本，历史版本保留。 */
    public Map<String, Object> stopPromptCanary(String slotKey) {
        requirePromptExists(slotKey);
        jdbc.update("DELETE FROM studio_sys_setting WHERE setting_key=?", PROMPT_CANARY_PREFIX + slotKey);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slotKey", slotKey);
        out.put("canaryStopped", true);
        out.put("activeVersionId", activeVersion(slotKey));
        return out;
    }

    /**
     * 切换提示词激活指针（提升与回滚共用）：只改 current_version_id 并清金丝雀，不删除历史版本。
     *
     * @param action "PROMOTE"（金丝雀转正）或 "ROLLBACK"（回滚到旧版本）
     */
    public Map<String, Object> switchPromptPointer(String slotKey, Long versionId, String action, String operatorUid) {
        long promptId = requirePrompt(slotKey, versionId);
        Long before = activeVersion(slotKey);
        jdbc.update("UPDATE studio_ai_prompt SET current_version_id=? WHERE slot_key=?", versionId, slotKey);
        jdbc.update("DELETE FROM studio_sys_setting WHERE setting_key=?", PROMPT_CANARY_PREFIX + slotKey);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slotKey", slotKey);
        out.put("promptId", promptId);
        out.put("action", action == null ? "SWITCH" : action);
        out.put("previousVersionId", before);
        out.put("activeVersionId", versionId);
        out.put("note", "只切换激活版本指针并清掉金丝雀配置，历史版本全部保留，可随时再次切回");
        return out;
    }

    // ==================== 通用维度：模型 / Embedding / 检索策略 / 能力 Schema ====================

    /** 使用通用维度校验，兼容空值。 */
    public static String normalizeDimension(String dimension) {
        String d = dimension == null ? "" : dimension.trim().toUpperCase(Locale.ROOT);
        if (!DIMENSIONS.contains(d)) throw new BizException(400, "不支持的灰度维度：" + dimension + "（支持 " + DIMENSIONS + "）");
        return d;
    }

    public static String keyPrefix(String dimension) {
        return ACTIVE_PREFIX + normalizeDimension(dimension).toLowerCase(Locale.ROOT);
    }

    public static int bucket(String uid, String salt) {
        return Math.floorMod((uid + "|" + salt).hashCode(), 100);
    }

    /** 维度默认激活版本（未配置或有配置时）：模型跟随用户激活 provider、Embedding 跟随当前配置模型。 */
    public String defaultActive(String dimension) {
        return switch (normalizeDimension(dimension)) {
            case DIM_MODEL -> "default";
            case DIM_EMBEDDING -> embedding.model();
            case DIM_RETRIEVAL -> "hybrid-rrf-v1";
            case DIM_CAPABILITY_SCHEMA -> "capability-schema-v2";
            default -> "";
        };
    }

    /** 当前激活版本 key（设置值缺失/失效时回落默认）。 */
    public String activeVersionKey(String dimension) {
        String dim = normalizeDimension(dimension);
        String fallback = defaultActive(dim);
        String raw = setting(keyPrefix(dim) + ACTIVE_SUFFIX);
        if (raw == null || raw.isBlank()) return fallback;
        String key = raw.trim();
        if (DIM_EMBEDDING.equals(dim)) {
            // Embedding 允许动态跟随配置模型；若显式设置了版本则必须存在版本定义
            return existsVersion(dim, key) ? key : fallback;
        }
        return existsVersion(dim, key) ? key : fallback;
    }

    /** 读取通用维度金丝雀配置；损坏/不存在返回 null。 */
    public CanaryConfig canaryConfig(String dimension) {
        String dim = normalizeDimension(dimension);
        String raw = setting(keyPrefix(dim) + CANARY_SUFFIX);
        if (raw == null || raw.isBlank()) return null;
        try {
            Map<String, Object> m = om.readValue(raw, new TypeReference<Map<String, Object>>() {});
            String vk = m.get("versionKey") == null ? null : String.valueOf(m.get("versionKey")).trim();
            int percent = m.get("percent") instanceof Number n ? Math.max(0, Math.min(100, n.intValue())) : 0;
            List<String> uids = new ArrayList<>();
            if (m.get("canaryUids") instanceof List<?> l) {
                for (Object o : l) if (o != null && !String.valueOf(o).isBlank()) uids.add(String.valueOf(o));
            }
            if (vk == null || vk.isBlank()) return null;
            return new CanaryConfig(vk, percent, uids);
        } catch (Exception e) {
            return null;
        }
    }

    /** 请求级选择：金丝雀命中（白名单优先，否则按 uid+维度稳定分桶）返回金丝雀版本，否则当前激活版本。 */
    public Decision choose(String dimension, String uid) {
        String dim = normalizeDimension(dimension);
        String active = activeVersionKey(dim);
        CanaryConfig c = canaryConfig(dim);
        if (c != null && !c.versionKey().equals(active) && existsVersion(dim, c.versionKey())
                && uid != null && !uid.isBlank()) {
            boolean hit = c.canaryUids().contains(uid)
                    || (c.percent() > 0 && bucket(uid, "rollout:" + dim) < c.percent());
            if (hit) {
                return new Decision(dim, active, c.versionKey(), true, versionConfig(dim, c.versionKey()));
            }
        }
        return new Decision(dim, active, active, false, versionConfig(dim, active));
    }

    /** 版本 config（不存在或损坏返回空 Map）。 */
    public Map<String, Object> versionConfig(String dimension, String versionKey) {
        String dim = normalizeDimension(dimension);
        if (versionKey == null || versionKey.isBlank()) return Map.of();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT config_json FROM studio_ai_rollout_version WHERE dimension=? AND version_key=?", dim, versionKey);
        if (rows.isEmpty()) return Map.of();
        return parseMap(rows.get(0).get("config_json"));
    }

    public boolean existsVersion(String dimension, String versionKey) {
        if (versionKey == null || versionKey.isBlank()) return false;
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_ai_rollout_version WHERE dimension=? AND version_key=?",
                Long.class, normalizeDimension(dimension), versionKey);
        return n != null && n > 0;
    }

    public Map<String, Object> startGenericCanary(String dimension, String versionKey, Integer percent,
                                                  List<String> canaryUids, String operatorUid) {
        String dim = normalizeDimension(dimension);
        if (versionKey == null || versionKey.isBlank()) throw new BizException(400, "versionKey 不能为空");
        if (!existsVersion(dim, versionKey)) throw new BizException(404, "版本不存在：" + dim + "/" + versionKey);
        int p = percent == null ? 0 : Math.max(0, Math.min(100, percent));
        List<String> uids = cleanUids(canaryUids);
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("versionKey", versionKey.trim());
        cfg.put("percent", p);
        cfg.put("canaryUids", uids);
        putSetting(keyPrefix(dim) + CANARY_SUFFIX, writeJson(cfg), operatorUid);
        if (DIM_EMBEDDING.equals(dim)) {
            Map<String, Object> vc = versionConfig(dim, versionKey.trim());
            String model = vc.get("model") == null ? versionKey.trim() : String.valueOf(vc.get("model"));
            // Embedding 灰度需要对应模型的索引版本；未建索引时请求侧安全回落（不会把不同模型向量混查）
            Long indexed = null;
            try {
                indexed = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM studio_kb_document_revision WHERE embedding_model=? AND state IN ('ACTIVE','READY','RETIRED') "
                                + "AND activated_at IS NOT NULL", Long.class, model);
            } catch (Exception ignored) {
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("dimension", dim);
            out.put("canaryVersionKey", versionKey.trim());
            out.put("percent", p);
            out.put("canaryUids", uids);
            out.put("embeddingModel", model);
            out.put("indexedRevisions", indexed == null ? 0 : indexed);
            out.put("note", indexed == null || indexed == 0
                    ? "当前没有该 Embedding 模型的已激活历史版本索引；灰度请求会安全回落到现有索引模型并标注 embeddingGrayFallback"
                    : "已有该 Embedding 模型的历史版本索引；灰度请求将按该模型查询，未命中索引的请求回落当前激活模型");
            return out;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dimension", dim);
        out.put("canaryVersionKey", versionKey.trim());
        out.put("percent", p);
        out.put("canaryUids", uids);
        out.put("note", "只在灰度命中用户上生效；其余用户仍使用当前激活版本；回滚只切指针不删除历史版本");
        return out;
    }

    public Map<String, Object> stopGenericCanary(String dimension) {
        String dim = normalizeDimension(dimension);
        jdbc.update("DELETE FROM studio_sys_setting WHERE setting_key=?", keyPrefix(dim) + CANARY_SUFFIX);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dimension", dim);
        out.put("canaryStopped", true);
        out.put("activeVersionKey", activeVersionKey(dim));
        return out;
    }

    public Map<String, Object> switchGenericPointer(String dimension, String versionKey, String action, String operatorUid) {
        String dim = normalizeDimension(dimension);
        if (versionKey == null || versionKey.isBlank()) throw new BizException(400, "versionKey 不能为空");
        if (!existsVersion(dim, versionKey)) throw new BizException(404, "版本不存在：" + dim + "/" + versionKey);
        String before = activeVersionKey(dim);
        putSetting(keyPrefix(dim) + ACTIVE_SUFFIX, versionKey.trim(), operatorUid);
        jdbc.update("DELETE FROM studio_sys_setting WHERE setting_key=?", keyPrefix(dim) + CANARY_SUFFIX);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dimension", dim);
        out.put("action", action == null ? "SWITCH" : action);
        out.put("previousVersionKey", before);
        out.put("activeVersionKey", versionKey.trim());
        out.put("note", "只切换激活版本指针并清掉金丝雀配置，历史版本全部保留，可随时再次切回");
        return out;
    }

    public Map<String, Object> createVersion(String dimension, String versionKey, String title,
                                             Map<String, Object> config, String note, String operatorUid) {
        String dim = normalizeDimension(dimension);
        String key = versionKey == null ? "" : versionKey.trim();
        if (!key.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")) {
            throw new BizException(400, "versionKey 只能包含字母、数字、下划线、点和连字符，长度 1–80");
        }
        Map<String, Object> cfg = config == null ? Map.of() : config;
        try {
            jdbc.update("INSERT INTO studio_ai_rollout_version(dimension, version_key, title, config_json, note, created_by) "
                            + "VALUES(?,?,?,?,?,?)",
                    dim, key, title == null || title.isBlank() ? key : title.trim(),
                    writeJson(cfg), note == null ? "" : String.valueOf(note).trim(), operatorUid);
        } catch (DuplicateKeyException e) {
            throw new BizException(400, "版本已存在：" + dim + "/" + key);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dimension", dim);
        out.put("versionKey", key);
        out.put("title", title == null || title.isBlank() ? key : title.trim());
        out.put("config", cfg);
        out.put("note", note);
        return out;
    }

    public List<Map<String, Object>> versions(String dimension) {
        String dim = normalizeDimension(dimension);
        String active = activeVersionKey(dim);
        CanaryConfig canary = canaryConfig(dim);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT id, version_key, title, config_json, note, created_by, created_at "
                        + "FROM studio_ai_rollout_version WHERE dimension=? ORDER BY id DESC", dim)) {
            Map<String, Object> m = new LinkedHashMap<>();
            String vk = String.valueOf(r.get("version_key"));
            m.put("id", r.get("id"));
            m.put("dimension", dim);
            m.put("versionKey", vk);
            m.put("title", r.get("title"));
            m.put("config", parseMap(r.get("config_json")));
            m.put("note", r.get("note"));
            m.put("createdBy", r.get("created_by"));
            m.put("createdAt", String.valueOf(r.get("created_at")));
            m.put("active", vk.equals(active));
            m.put("canary", canary != null && vk.equals(canary.versionKey()));
            out.add(m);
        }
        return out;
    }

    // ==================== 概览（全部维度版本盘点，只读） ====================

    /** 全部维度的版本盘点（只读）。保留旧字段兼容旧前端，并追加通用维度结构。 */
    public Map<String, Object> overview() {
        Map<String, Object> out = new LinkedHashMap<>();

        // 提示词：逐对象列版本与金丝雀（原有）
        List<Map<String, Object>> prompts = new ArrayList<>();
        for (Map<String, Object> p : jdbc.queryForList(
                "SELECT p.id, p.slot_key, p.title, p.current_version_id, v.version_no AS active_version_no, "
                        + "(SELECT COUNT(*) FROM studio_ai_prompt_version x WHERE x.prompt_id=p.id) AS version_count "
                        + "FROM studio_ai_prompt p LEFT JOIN studio_ai_prompt_version v ON v.id=p.current_version_id ORDER BY p.id")) {
            Map<String, Object> m = new LinkedHashMap<>();
            String slot = String.valueOf(p.get("slot_key"));
            m.put("promptId", p.get("id"));
            m.put("slotKey", slot);
            m.put("title", p.get("title"));
            m.put("activeVersionId", p.get("current_version_id"));
            m.put("activeVersionNo", p.get("active_version_no"));
            m.put("versionCount", p.get("version_count"));
            PromptCanary c = promptCanary(slot);
            m.put("canary", c == null ? null : Map.of("versionId", c.versionId() == null ? 0 : c.versionId(),
                    "percent", c.percent(), "canaryUids", c.canaryUids()));
            prompts.add(m);
        }
        out.put("prompts", prompts);

        // 通用维度结构：MODEL / EMBEDDING / RETRIEVAL / CAPABILITY_SCHEMA
        Map<String, Object> dimensions = new LinkedHashMap<>();
        for (String dim : List.of(DIM_MODEL, DIM_EMBEDDING, DIM_RETRIEVAL, DIM_CAPABILITY_SCHEMA)) {
            dimensions.put(dim, dimensionOverview(dim));
        }
        out.put("dimensions", dimensions);

        // 兼容旧字段（前端旧卡片 + 回归测试）
        Map<String, Object> emb = new LinkedHashMap<>((Map<String, Object>) dimensions.get(DIM_EMBEDDING));
        emb.put("currentModel", embedding.model());
        emb.put("dim", embedding.dim());
        emb.put("knownModels", List.of("bge-m3", "local-hash-1024-v1"));
        emb.put("rollbackNote", "切换激活版本只改指针并保留历史模型版本索引；未建对应模型索引时查询回落当前索引模型并显式标注");
        out.put("embedding", emb);

        Map<String, Object> retrieval = new LinkedHashMap<>((Map<String, Object>) dimensions.get(DIM_RETRIEVAL));
        retrieval.put("strategyVersion", activeVersionKey(DIM_RETRIEVAL));
        retrieval.put("rrfK", intCfg(versionConfig(DIM_RETRIEVAL, activeVersionKey(DIM_RETRIEVAL)), "rrfK", 60));
        retrieval.put("note", "关键词 + 向量 RRF 融合；可按用户灰度到加权 RRF 策略，向量不可用时自动降级关键词并标注 degradation");
        out.put("retrieval", retrieval);

        Map<String, Object> schema = new LinkedHashMap<>((Map<String, Object>) dimensions.get(DIM_CAPABILITY_SCHEMA));
        schema.put("schemaVersion", activeVersionKey(DIM_CAPABILITY_SCHEMA));
        schema.put("validator", "CapabilitySchemaValidator");
        out.put("capabilitySchema", schema);

        // 模型：当前已启用的提供商（只读）+ MODEL 维度灰度
        try {
            List<Map<String, Object>> providers = new ArrayList<>();
            for (Map<String, Object> r : jdbc.queryForList(
                    "SELECT uid, name, model, enabled, is_active FROM studio_ai_provider ORDER BY id")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("uid", r.get("uid"));
                m.put("name", r.get("name"));
                m.put("model", r.get("model"));
                m.put("enabled", r.get("enabled"));
                m.put("isActive", r.get("is_active"));
                providers.add(m);
            }
            out.put("models", providers);
        } catch (Exception e) {
            out.put("models", List.of());
        }
        out.put("modelRollout", dimensions.get(DIM_MODEL));
        return out;
    }

    private Map<String, Object> dimensionOverview(String dimension) {
        String dim = normalizeDimension(dimension);
        String active = activeVersionKey(dim);
        CanaryConfig canary = canaryConfig(dim);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dimension", dim);
        m.put("activeVersionKey", active);
        m.put("activeConfig", versionConfig(dim, active));
        m.put("canary", canary == null ? null : Map.of("versionKey", canary.versionKey(),
                "percent", canary.percent(), "canaryUids", canary.canaryUids()));
        m.put("versions", versions(dim));
        if (DIM_EMBEDDING.equals(dim)) {
            try {
                List<String> indexedModels = jdbc.queryForList(
                        "SELECT DISTINCT embedding_model FROM studio_kb_document_revision r "
                                + "JOIN studio_kb_document d ON d.active_revision_id=r.id "
                                + "WHERE d.delete_state='NORMAL' AND d.status='READY' ORDER BY embedding_model", String.class);
                m.put("indexedActiveModels", indexedModels);
            } catch (Exception e) {
                m.put("indexedActiveModels", List.of());
            }
        }
        return m;
    }

    // ==================== 内部 ====================

    private long requirePrompt(String slotKey, Long versionId) {
        if (slotKey == null || slotKey.isBlank()) throw new BizException(400, "slotKey 不能为空");
        if (versionId == null) throw new BizException(400, "versionId 不能为空");
        List<Map<String, Object>> prompts = jdbc.queryForList(
                "SELECT id FROM studio_ai_prompt WHERE slot_key=?", slotKey);
        if (prompts.isEmpty()) throw new BizException(404, "提示词不存在：" + slotKey);
        long pid = ((Number) prompts.get(0).get("id")).longValue();
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_ai_prompt_version WHERE id=? AND prompt_id=?", Long.class, versionId, pid);
        if (n == null || n == 0) throw new BizException(400, "版本 " + versionId + " 不属于提示词 " + slotKey);
        return pid;
    }

    private void requirePromptExists(String slotKey) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_prompt WHERE slot_key=?", Long.class, slotKey);
        if (n == null || n == 0) throw new BizException(404, "提示词不存在：" + slotKey);
    }

    private Long activeVersion(String slotKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT current_version_id FROM studio_ai_prompt WHERE slot_key=?", slotKey);
        if (rows.isEmpty() || rows.get(0).get("current_version_id") == null) return null;
        return ((Number) rows.get(0).get("current_version_id")).longValue();
    }

    private String setting(String key) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT setting_value FROM studio_sys_setting WHERE setting_key=?", key);
        return rows.isEmpty() || rows.get(0).get("setting_value") == null ? null : String.valueOf(rows.get(0).get("setting_value"));
    }

    private void putSetting(String key, String value, String operatorUid) {
        jdbc.update("INSERT INTO studio_sys_setting(setting_key, setting_value, updated_by) VALUES(?,?,?) "
                + "ON DUPLICATE KEY UPDATE setting_value=VALUES(setting_value), updated_by=VALUES(updated_by)", key, value, operatorUid);
    }

    private Map<String, Object> parseMap(Object raw) {
        if (raw == null) return Map.of();
        try {
            String s = String.valueOf(raw);
            if (s.isBlank()) return Map.of();
            Map<String, Object> m = om.readValue(s, new TypeReference<Map<String, Object>>() {});
            return m == null ? Map.of() : m;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static List<String> cleanUids(List<String> canaryUids) {
        List<String> uids = new ArrayList<>();
        if (canaryUids != null) for (String u : canaryUids) if (u != null && !u.isBlank()) uids.add(u.trim());
        return uids;
    }

    private static int intCfg(Map<String, Object> cfg, String key, int def) {
        Object v = cfg == null ? null : cfg.get(key);
        return v instanceof Number n ? n.intValue() : def;
    }

    private String writeJson(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (Exception e) {
            throw new BizException(500, "灰度配置序列化失败");
        }
    }
}
