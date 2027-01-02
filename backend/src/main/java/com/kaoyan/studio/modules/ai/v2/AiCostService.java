package com.kaoyan.studio.modules.ai.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;

/**
 * 模型调用成本换算（方案 14.1：「延迟、token、错误类别、重试次数和最终状态」都要能在 trace 里看到）。
 *
 * <p>本系统不内置任何厂商价目表：价格由管理员写入系统参数 {@code ai.cost.pricing}（JSON，≤500 字符），
 * 形如 {@code {"default":{"promptPer1k":0.002,"completionPer1k":0.008},
 * "models":{"deepseek-chat":{"promptPer1k":0.001,"completionPer1k":0.002}}}}，单位是「元 / 千 token」。
 * 未配置价格时返回 {@code UNPRICED}（成本留空），提供商没回报用量时返回 {@code NO_USAGE}——
 * 两种情况都不臆造数字，台账宁可缺也不撒谎。</p>
 */
@Service
public class AiCostService {

    /** 系统参数键；值必须是 ≤500 字符的 JSON。 */
    public static final String PRICING_KEY = "ai.cost.pricing";

    /** 价格配置缓存时长：管理员改价后最多 60 秒生效。 */
    private static final long CACHE_TTL_MS = 60_000L;

    public record Cost(Long costMicros, String status) {
        public static final Cost NO_USAGE = new Cost(null, "NO_USAGE");
        public static final Cost UNPRICED = new Cost(null, "UNPRICED");
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();

    private volatile Map<String, BigDecimal[]> prices = Map.of();
    private volatile long loadedAt = 0L;

    public AiCostService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 按模型名与用量换算成本。
     *
     * @return {@code PRICED} 带微元成本；无用量为 {@code NO_USAGE}；有用量但没配价格或价格不可解析为 {@code UNPRICED}
     */
    public Cost cost(String model, Integer promptTokens, Integer completionTokens) {
        if (promptTokens == null && completionTokens == null) return Cost.NO_USAGE;
        int p = promptTokens == null ? 0 : Math.max(0, promptTokens);
        int c = completionTokens == null ? 0 : Math.max(0, completionTokens);
        if (p == 0 && c == 0) return Cost.NO_USAGE;
        BigDecimal[] price = priceOf(model);
        if (price == null) return Cost.UNPRICED;
        // 元/千 token → 微元：tokens × price / 1000 × 1_000_000 = tokens × price × 1000
        BigDecimal micros = BigDecimal.valueOf(p).multiply(price[0])
                .add(BigDecimal.valueOf(c).multiply(price[1]))
                .multiply(BigDecimal.valueOf(1000L))
                .setScale(0, RoundingMode.HALF_UP);
        return new Cost(micros.longValue(), "PRICED");
    }

    /** 精确模型价优先，其次 default；都没有返回 null。 */
    BigDecimal[] priceOf(String model) {
        Map<String, BigDecimal[]> table = prices();
        BigDecimal[] byModel = model == null ? null : table.get(model.trim().toLowerCase());
        if (byModel != null) return byModel;
        return table.get("default");
    }

    private Map<String, BigDecimal[]> prices() {
        long now = System.currentTimeMillis();
        if (now - loadedAt < CACHE_TTL_MS) return prices;
        synchronized (this) {
            if (now - loadedAt < CACHE_TTL_MS) return prices;
            prices = load();
            loadedAt = now;
            return prices;
        }
    }

    private Map<String, BigDecimal[]> load() {
        String raw;
        try {
            var rows = jdbc.queryForList("SELECT setting_value FROM studio_sys_setting WHERE setting_key=?", PRICING_KEY);
            if (rows.isEmpty()) return Map.of();
            Object v = rows.get(0).get("setting_value");
            raw = v == null ? "" : String.valueOf(v);
        } catch (Exception e) {
            return Map.of(); // 读不到价格只影响成本字段，绝不影响模型调用
        }
        if (raw.isBlank()) return Map.of();
        try {
            JsonNode root = mapper.readTree(raw);
            Map<String, BigDecimal[]> out = new HashMap<>();
            BigDecimal[] def = parsePrice(root.path("default"));
            if (def != null) out.put("default", def);
            JsonNode models = root.path("models");
            if (models.isObject()) {
                models.fields().forEachRemaining(e -> {
                    BigDecimal[] price = parsePrice(e.getValue());
                    if (price != null) out.put(e.getKey().trim().toLowerCase(), price);
                });
            }
            return Map.copyOf(out);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private BigDecimal[] parsePrice(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        BigDecimal in = decimal(node.path("promptPer1k"));
        BigDecimal out = decimal(node.path("completionPer1k"));
        if (in == null && out == null) return null;
        return new BigDecimal[]{in == null ? BigDecimal.ZERO : in, out == null ? BigDecimal.ZERO : out};
    }

    private static BigDecimal decimal(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        try {
            String text = node.isNumber() ? node.decimalValue().toPlainString() : node.asText("").trim();
            if (text.isEmpty()) return null;
            BigDecimal d = new BigDecimal(text);
            return d.signum() < 0 ? null : d;
        } catch (Exception e) {
            return null;
        }
    }
}
