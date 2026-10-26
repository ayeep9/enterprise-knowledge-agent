package com.rag.rag.retrieve;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 加权分数融合策略 WeightedFusionStrategy（P8 新增，可切换策略）
 * ----------------------------------------------------------------------------
 * 公式：score(d) = alpha * norm(vectorScore) + beta * norm(bm25Score)
 *   其中 norm 为该路在本次候选集内的 min-max 归一（消除量纲差异），
 *   未命中的一路记 0 分；alpha/beta 由 rag.retrieval.fusion.alpha/beta 配置。
 *
 * 与 RRF 的取舍：
 *   - RRF 只看排名，抗分数异常；加权融合保留分数幅度，命中强度差异更敏感，
 *     但依赖本次候选集的 min-max，候选集极小时（1 条）会退化为常数 0.5/1.0 归一，
 *     故实现里对 max==min 的情况按 1.0 处理并在 debug 日志标注。
 * ============================================================================
 */
@Slf4j
@Component
public class WeightedFusionStrategy implements FusionStrategy {

    /** {@inheritDoc} */
    @Override
    public String name() {
        return "weighted";
    }

    /** {@inheritDoc} */
    @Override
    public List<HybridChunk> fuse(Map<String, HybridChunk> pool, List<String> vectorIds, List<String> bm25Ids,
                                  RetrievalParams params) {
        if (pool == null || pool.isEmpty()) {
            return List.of();
        }
        double alpha = params == null ? 0.5 : params.alpha();
        double beta = params == null ? 0.5 : params.beta();
        Set<String> vIds = new HashSet<>(vectorIds == null ? List.of() : vectorIds);
        Set<String> bIds = new HashSet<>(bm25Ids == null ? List.of() : bm25Ids);

        double[] vRange = range(pool, vIds, true);
        double[] bRange = range(pool, bIds, false);

        Map<String, Double> scores = new HashMap<>();
        for (Map.Entry<String, HybridChunk> e : pool.entrySet()) {
            String id = e.getKey();
            HybridChunk c = e.getValue();
            double v = vIds.contains(id) ? norm(c.vectorScore(), vRange) : 0.0;
            double b = bIds.contains(id) ? norm(c.bm25Score(), bRange) : 0.0;
            scores.put(id, alpha * v + beta * b);
        }
        log.debug("[WeightedFusion] alpha={} beta={} vectorRange={} bm25Range={}", alpha, beta, vRange, bRange);

        List<HybridChunk> fused = new ArrayList<>(scores.size());
        for (Map.Entry<String, Double> e : scores.entrySet()) {
            HybridChunk c = pool.get(e.getKey());
            fused.add(new HybridChunk(c.docId(), c.chunkIndex(), c.title(), c.content(),
                    c.vectorScore(), c.bm25Score(), e.getValue(), c.source()));
        }
        fused.sort(Comparator.comparingDouble(HybridChunk::rrfScore).reversed()
                .thenComparing(HybridChunk::id));
        return fused;
    }

    /**
     * 计算某一路在本候选集内的分数区间。
     *
     * @param pool      片段池
     * @param ids       该路命中的 id 集合
     * @param useVector true=取向量分；false=取 BM25 分
     * @return [min, max]；无有效值时返回 [0, 0]
     */
    private double[] range(Map<String, HybridChunk> pool, Set<String> ids, boolean useVector) {
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (String id : ids) {
            HybridChunk c = pool.get(id);
            if (c == null) {
                continue;
            }
            double s = useVector ? c.vectorScore() : c.bm25Score();
            min = Math.min(min, s);
            max = Math.max(max, s);
        }
        if (min == Double.MAX_VALUE) {
            return new double[] {0, 0};
        }
        return new double[] {min, max};
    }

    /**
     * min-max 归一。
     *
     * @param s     原始分
     * @param range [min,max]
     * @return 0~1；区间退化时返回 1.0（该路仅一个候选或同分）
     */
    private double norm(double s, double[] range) {
        double span = range[1] - range[0];
        if (span <= 1e-9) {
            return 1.0;
        }
        return (s - range[0]) / span;
    }
}
