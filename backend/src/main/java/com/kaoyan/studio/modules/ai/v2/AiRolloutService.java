package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 灰度发布与回滚（方案 14.3，切片 17）。
 *
 * <p>已落地运行时的灰度维度：**提示词（PROMPT）**。每个提示词本来就有独立版本表
 * （{@code studio_ai_prompt_version}）与激活指针 {@code current_version_id}：
 * - {@link #startPromptCanary} 把某个版本设为金丝雀：写入系统参数 {@code ai.rollout.prompt.<slotKey>}
 *   （JSON：versionId / percent / canaryUids），按 uid 哈希分桶 + 显式白名单命中灰度；其余用户仍走当前激活版本；
 * - {@link #switchPromptPointer} 用于「提升为正式」与「回滚到旧版本」：动作完全一样——只切换
 *   {@code current_version_id} 指针并清掉金丝雀配置，**不删除任何历史版本**，随时可再切回。</p>
 *
 * <p>其余维度（模型 / Embedding / 检索策略 / 能力 Schema）的版本盘点在 {@link #overview} 中只读展示：
 * Embedding 换模型走配置切换 + {@code /api/kb/v2/reindex} 重建（buildKey 含 embeddingModel，旧版本索引保留），
 * 不在请求级灰度（同一查询向量必须与文档索引模型一致）。</p>
 */
@Service
public class AiRolloutService {

    public static final String PROMPT_CANARY_PREFIX = "ai.rollout.prompt.";

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final EmbeddingService embedding;

    public AiRolloutService(JdbcTemplate jdbc, ObjectMapper om, EmbeddingService embedding) {
        this.jdbc = jdbc;
        this.om = om;
        this.embedding = embedding;
    }

    public record PromptCanary(Long versionId, int percent, List<String> canaryUids) {}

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

    /** 稳定分桶：0–99。 */
    public static int bucket(String uid, String slotKey) {
        return Math.floorMod((uid + "|" + slotKey).hashCode(), 100);
    }

    /** 开启/调整提示词金丝雀。percent=0 且白名单为空时不改指针（仍按激活版本）。 */
    public Map<String, Object> startPromptCanary(String slotKey, Long versionId, Integer percent, List<String> canaryUids, String operatorUid) {
        long promptId = requirePrompt(slotKey, versionId);
        int p = percent == null ? 0 : Math.max(0, Math.min(100, percent));
        List<String> uids = new ArrayList<>();
        if (canaryUids != null) for (String u : canaryUids) if (u != null && !u.isBlank()) uids.add(u.trim());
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

    /** 停止金丝雀（不切指针）：灰度立即回落到当前激活版本，历史版本保留。 */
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

    /** 全部维度的版本盘点（只读）。 */
    public Map<String, Object> overview() {
        Map<String, Object> out = new LinkedHashMap<>();

        // 提示词：逐对象列版本与金丝雀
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

        // Embedding：版本=模型标识（buildKey 含 embeddingModel，切换后重建不影响旧版本查询）
        Map<String, Object> emb = new LinkedHashMap<>();
        emb.put("currentModel", embedding.model());
        emb.put("dim", embedding.dim());
        emb.put("knownModels", List.of("local-hash-v1", "bge-m3"));
        emb.put("rollbackNote", "切换 KAOYAN_KB_EMBEDDING_PROVIDER 重启后调用 POST /api/kb/v2/reindex 重建；旧模型版本索引与历史版本保留，切回原模型即恢复原指针");
        out.put("embedding", emb);

        // 检索策略：版本常量
        Map<String, Object> retrieval = new LinkedHashMap<>();
        retrieval.put("strategyVersion", "hybrid-rrf-v1");
        retrieval.put("rrfK", com.kaoyan.studio.modules.kb.v2.RrfFusion.DEFAULT_K);
        retrieval.put("note", "关键词 + 向量 RRF 融合；向量服务不可用时自动降级为关键词检索并标注 degradation");
        out.put("retrieval", retrieval);

        // 能力 Schema：校验器版本
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("schemaVersion", "capability-schema-v2");
        schema.put("validator", "CapabilitySchemaValidator");
        out.put("capabilitySchema", schema);

        // 模型：当前已启用的提供商（只读）
        try {
            List<Map<String, Object>> providers = new ArrayList<>();
            for (Map<String, Object> r : jdbc.queryForList(
                    "SELECT name, model, enabled FROM studio_ai_provider ORDER BY id")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", r.get("name"));
                m.put("model", r.get("model"));
                m.put("enabled", r.get("enabled"));
                providers.add(m);
            }
            out.put("models", providers);
        } catch (Exception e) {
            out.put("models", List.of());
        }
        return out;
    }

    // ---------------- 内部 ----------------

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

    private String writeJson(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (Exception e) {
            throw new BizException(500, "灰度配置序列化失败");
        }
    }
}
