package com.kaoyan.studio.modules.kb.v2;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RRF 融合（方案 9.5）：不直接相加不同量纲的原始分数，只按各路候选的名次融合。
 * score = Σ 1 / (k + rank)，rank 从 1 开始。
 */
public final class RrfFusion {

    public static final int DEFAULT_K = 60;

    private RrfFusion() {
    }

    /** 返回按融合分数降序排列的 chunkId → score；同分时保持关键词路优先的插入顺序。 */
    public static Map<Long, Double> fuse(List<Long> lexicalIds, List<Long> vectorIds, int k) {
        return fuseWeighted(lexicalIds, vectorIds, k, 1.0, 1.0);
    }

    /**
     * 加权 RRF（检索策略灰度版本使用）：关键词路权重 lexicalWeight、向量路权重 semanticWeight。
     * 两路各按名次贡献 weight/(k+rank)；权重相同退化为标准 RRF。
     */
    public static Map<Long, Double> fuseWeighted(List<Long> lexicalIds, List<Long> vectorIds, int k,
                                                 double lexicalWeight, double semanticWeight) {
        int kk = Math.max(1, k);
        double lw = Double.isFinite(lexicalWeight) && lexicalWeight >= 0 ? lexicalWeight : 1.0;
        double sw = Double.isFinite(semanticWeight) && semanticWeight >= 0 ? semanticWeight : 1.0;
        Map<Long, Double> scored = new LinkedHashMap<>();
        accumulate(scored, lexicalIds, kk, lw);
        accumulate(scored, vectorIds, kk, sw);
        return scored.entrySet().stream()
                .sorted((a, b) -> {
                    int cmp = Double.compare(b.getValue(), a.getValue());
                    return cmp != 0 ? cmp : Long.compare(a.getKey(), b.getKey());
                })
                .collect(LinkedHashMap::new, (m, e) -> m.put(e.getKey(), e.getValue()), LinkedHashMap::putAll);
    }

    private static void accumulate(Map<Long, Double> scored, List<Long> ids, int k, double weight) {
        if (ids == null || weight <= 0) return;
        int rank = 1;
        for (Long id : ids) {
            if (id == null) continue;
            scored.merge(id, weight / (k + rank), Double::sum);
            rank++;
        }
    }
}
