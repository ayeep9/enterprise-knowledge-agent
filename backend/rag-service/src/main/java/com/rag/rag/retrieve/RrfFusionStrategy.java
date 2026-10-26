package com.rag.rag.retrieve;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * RRF 融合策略 RrfFusionStrategy（P8 新增，默认策略）
 * ----------------------------------------------------------------------------
 * 公式：score(d) = Σ 1 / (k + rank_i(d))，rank 从 0 起，k 默认 60。
 * 优点：对「COSINE 分」与「BM25 分」量纲差异不敏感，无需归一化，稳健；
 *   两路同时命中的片段自然获得双份贡献，天然提权。
 * ============================================================================
 */
@Component
public class RrfFusionStrategy implements FusionStrategy {

    /** {@inheritDoc} */
    @Override
    public String name() {
        return "rrf";
    }

    /** {@inheritDoc} */
    @Override
    public List<HybridChunk> fuse(Map<String, HybridChunk> pool, List<String> vectorIds, List<String> bm25Ids,
                                  RetrievalParams params) {
        if (pool == null || pool.isEmpty()) {
            return List.of();
        }
        int k = params == null ? RrfFusion.DEFAULT_K : params.rrfK();
        Map<String, Double> rrf = RrfFusion.fuse(List.of(vectorIds, bm25Ids), k);
        List<HybridChunk> fused = new ArrayList<>(rrf.size());
        for (Map.Entry<String, Double> e : rrf.entrySet()) {
            HybridChunk c = pool.get(e.getKey());
            if (c != null) {
                fused.add(new HybridChunk(c.docId(), c.chunkIndex(), c.title(), c.content(),
                        c.vectorScore(), c.bm25Score(), e.getValue(), c.source()));
            }
        }
        fused.sort(Comparator.comparingDouble(HybridChunk::rrfScore).reversed());
        return fused;
    }
}
