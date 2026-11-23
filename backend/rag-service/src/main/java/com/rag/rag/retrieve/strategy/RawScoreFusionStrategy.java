package com.rag.rag.retrieve.strategy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 原始分策略 RawScoreFusionStrategy（P21）
 * ----------------------------------------------------------------------------
 * 公式：score(d) = vw * vectorScore_d + bw * bm25Score_d（**不做 RRF、不做归一化**）。
 * 适用场景：单路检索（hybrid=false 时只有一路有分）、或权重已按业务经验手工标定、
 * 明确要求「分数可解释、与原始相似度线性相关」的离线评测。
 *
 * 注意：BM25 原始分无上界，跨 query 不可比，故本策略**不承诺**分数可跨请求比较；
 * 生产默认仍为 rrf（见 RetrievalFusionSettings 默认值）。
 * ============================================================================
 */
public class RawScoreFusionStrategy implements RetrievalFusionStrategy {

    /** 策略规范名。 */
    public static final String NAME = "raw";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<FusedChunk> fusion(List<VectorChunk> vectorChunks, List<Bm25Chunk> bm25Chunks,
                                   FusionParam param) {
        List<VectorChunk> vs = vectorChunks == null ? List.of() : vectorChunks;
        List<Bm25Chunk> bs = bm25Chunks == null ? List.of() : bm25Chunks;

        Map<String, VectorChunk> vMap = new LinkedHashMap<>();
        for (VectorChunk c : vs) {
            vMap.putIfAbsent(c.id(), c);
        }
        Map<String, Bm25Chunk> bMap = new LinkedHashMap<>();
        for (Bm25Chunk c : bs) {
            bMap.putIfAbsent(c.id(), c);
        }

        Map<String, double[]> union = new LinkedHashMap<>();
        for (VectorChunk c : vs) {
            union.computeIfAbsent(c.id(), x -> new double[2])[0] = c.score();
        }
        for (Bm25Chunk c : bs) {
            union.computeIfAbsent(c.id(), x -> new double[2])[1] = c.score();
        }

        double vw = param.vectorWeight();
        double bw = param.bm25Weight();
        List<FusedChunk> out = new ArrayList<>(union.size());
        for (Map.Entry<String, double[]> e : union.entrySet()) {
            String id = e.getKey();
            VectorChunk v = vMap.get(id);
            Bm25Chunk b = bMap.get(id);
            double rawV = e.getValue()[0];
            double rawB = e.getValue()[1];
            out.add(new FusedChunk(v != null ? v.docId() : b.docId(),
                    v != null ? v.chunkIndex() : b.chunkIndex(),
                    vw * rawV + bw * rawB, rawV, rawB,
                    v != null && b != null ? "both" : (v != null ? "vector" : "bm25")));
        }
        out.sort(FusionOrder.DESC);
        return out;
    }
}
