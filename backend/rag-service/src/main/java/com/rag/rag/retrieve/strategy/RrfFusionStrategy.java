package com.rag.rag.retrieve.strategy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * RRF（Reciprocal Rank Fusion）策略 RrfFusionStrategy（P21 基线策略）
 * ----------------------------------------------------------------------------
 * 公式：score(d) = Σ_lists 1 / (k + rank_list(d))，rank 从 1 开始。
 * 与 P8 基线 {@code com.rag.rag.retrieve.RrfFusionStrategy} 的排序语义一致，差异：
 *   - k 值来自 {@link FusionParam#rrfK()}（Nacos 热刷新，clamp 1..1000）；
 *   - 输出带原始双路得分，便于埋点与「分片打分日志」。
 * 因此把 {@code rag.retrieval.fusion.name} 设为 rrf 即为「回到基线排序」。
 * ============================================================================
 */
public class RrfFusionStrategy implements RetrievalFusionStrategy {

    /** 策略规范名。 */
    public static final String NAME = "rrf";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<FusedChunk> fusion(List<VectorChunk> vectorChunks, List<Bm25Chunk> bm25Chunks,
                                   FusionParam param) {
        int k = Math.max(1, param.rrfK());
        Map<String, double[]> scores = new LinkedHashMap<>();
        Map<String, VectorChunk> vMap = new LinkedHashMap<>();
        Map<String, Bm25Chunk> bMap = new LinkedHashMap<>();

        List<VectorChunk> vs = vectorChunks == null ? List.of() : vectorChunks;
        List<Bm25Chunk> bs = bm25Chunks == null ? List.of() : bm25Chunks;

        for (int i = 0; i < vs.size(); i++) {
            VectorChunk c = vs.get(i);
            vMap.put(c.id(), c);
            scores.computeIfAbsent(c.id(), x -> new double[2])[0] += 1.0d / (k + i + 1);
        }
        for (int i = 0; i < bs.size(); i++) {
            Bm25Chunk c = bs.get(i);
            bMap.put(c.id(), c);
            scores.computeIfAbsent(c.id(), x -> new double[2])[0] += 1.0d / (k + i + 1);
        }

        List<FusedChunk> out = new ArrayList<>(scores.size());
        for (Map.Entry<String, double[]> e : scores.entrySet()) {
            String id = e.getKey();
            VectorChunk v = vMap.get(id);
            Bm25Chunk b = bMap.get(id);
            long docId = v != null ? v.docId() : b.docId();
            int idx = v != null ? v.chunkIndex() : b.chunkIndex();
            out.add(new FusedChunk(docId, idx, e.getValue()[0],
                    v == null ? 0.0d : v.score(),
                    b == null ? 0.0d : b.score(),
                    v != null && b != null ? "both" : (v != null ? "vector" : "bm25")));
        }
        out.sort(FusionOrder.DESC);
        return out;
    }
}
