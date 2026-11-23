package com.rag.rag.retrieve.strategy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 线性加权策略 LinearWeightFusionStrategy（P21）
 * ----------------------------------------------------------------------------
 * 公式（normalize=true，默认）：
 *   score(d) = vw * minMax(vectorScore_d) + bw * minMax(bm25Score_d)
 * 其中 minMax 按**单路召回集内**做 (s - min) / (max - min)（max==min 时记 1.0，
 * 单分片场景等价「该路满分」）。两路量纲不同（COSINE∈[0,1]、BM25 无界），
 * 因此默认必须归一化后相加，权重才可比。
 *
 * normalize=false：跳过归一化直接加权（等价原始分加权，调试/对照用）。
 * 某文档未出现在某一路时，该路贡献固定为 0（**不参与**该路 min-max 归一化），
 * 避免「缺席分片因归一化反而拿到 0.5 分」这类失真。
 * ============================================================================
 */
public class LinearWeightFusionStrategy implements RetrievalFusionStrategy {

    /** 策略规范名。 */
    public static final String NAME = "linear-weight";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<FusedChunk> fusion(List<VectorChunk> vectorChunks, List<Bm25Chunk> bm25Chunks,
                                   FusionParam param) {
        List<VectorChunk> vs = vectorChunks == null ? List.of() : vectorChunks;
        List<Bm25Chunk> bs = bm25Chunks == null ? List.of() : bm25Chunks;

        Map<String, VectorChunk> vMap = indexVector(vs);
        Map<String, Bm25Chunk> bMap = indexBm25(bs);

        double vMin = vs.stream().mapToDouble(VectorChunk::score).min().orElse(0.0d);
        double vMax = vs.stream().mapToDouble(VectorChunk::score).max().orElse(0.0d);
        double bMin = bs.stream().mapToDouble(Bm25Chunk::score).min().orElse(0.0d);
        double bMax = bs.stream().mapToDouble(Bm25Chunk::score).max().orElse(0.0d);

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
            double rawV = e.getValue()[0];
            double rawB = e.getValue()[1];
            boolean hasV = vMap.containsKey(id);
            boolean hasB = bMap.containsKey(id);
            double vPart = hasV ? (param.normalize() ? minMax(rawV, vMin, vMax) : rawV) : 0.0d;
            double bPart = hasB ? (param.normalize() ? minMax(rawB, bMin, bMax) : rawB) : 0.0d;
            out.add(new FusedChunk(vMap.containsKey(id) ? vMap.get(id).docId() : bMap.get(id).docId(),
                    vMap.containsKey(id) ? vMap.get(id).chunkIndex() : bMap.get(id).chunkIndex(),
                    vw * vPart + bw * bPart, rawV, rawB,
                    hasV && hasB ? "both" : (hasV ? "vector" : "bm25")));
        }
        out.sort(FusionOrder.DESC);
        return out;
    }

    private static Map<String, VectorChunk> indexVector(List<VectorChunk> vs) {
        Map<String, VectorChunk> m = new LinkedHashMap<>();
        for (VectorChunk c : vs) {
            m.putIfAbsent(c.id(), c);
        }
        return m;
    }

    private static Map<String, Bm25Chunk> indexBm25(List<Bm25Chunk> bs) {
        Map<String, Bm25Chunk> m = new LinkedHashMap<>();
        for (Bm25Chunk c : bs) {
            m.putIfAbsent(c.id(), c);
        }
        return m;
    }

    /** min-max 归一化；区间为 0 时返回 1.0（单分片=该路满分）。 */
    private static double minMax(double v, double min, double max) {
        if (max - min <= 1e-12) {
            return 1.0d;
        }
        return (v - min) / (max - min);
    }
}
