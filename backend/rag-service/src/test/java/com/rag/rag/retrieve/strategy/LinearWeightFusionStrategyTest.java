package com.rag.rag.retrieve.strategy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 线性加权策略单测（P21 门禁④：打分计算）。
 * <p>覆盖 min-max 归一化、权重生效、关闭归一化、单路缺席不参与归一化。</p>
 */
class LinearWeightFusionStrategyTest {

    private final LinearWeightFusionStrategy strategy = new LinearWeightFusionStrategy();

    private static FusionParam param(double vw, double bw, boolean normalize) {
        return new FusionParam("linear-weight", 60, vw, bw, normalize, List.of());
    }

    private static FusedChunk byId(List<FusedChunk> chunks, String id) {
        return chunks.stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("归一化后两路各自 min-max，缺席分片记 0 分")
    void normalizesEachSideToUnitRange() {
        List<FusedChunk> out = strategy.fusion(
                List.of(new VectorChunk(1L, 0, 1.0d), new VectorChunk(2L, 0, 0.0d)),
                List.of(new Bm25Chunk(3L, 0, 10.0d), new Bm25Chunk(4L, 0, 0.0d)),
                param(0.5d, 0.5d, true));

        assertEquals(4, out.size());
        assertEquals(0.5d, byId(out, "1:0").fusedScore(), 1e-9);
        assertEquals(0.5d, byId(out, "3:0").fusedScore(), 1e-9);
        assertEquals(0.0d, byId(out, "2:0").fusedScore(), 1e-9);
        assertEquals(0.0d, byId(out, "4:0").fusedScore(), 1e-9);
        assertEquals("1:0", out.get(0).id(), "同分按 id 升序");
        assertEquals("3:0", out.get(1).id());
    }

    @Test
    @DisplayName("权重改变排序：向量权重高则向量首位靠前")
    void weightsShiftRanking() {
        List<VectorChunk> vectors = List.of(new VectorChunk(1L, 0, 1.0d), new VectorChunk(2L, 0, 0.0d));
        List<Bm25Chunk> bm25 = List.of(new Bm25Chunk(3L, 0, 10.0d), new Bm25Chunk(4L, 0, 0.0d));

        List<FusedChunk> vwHeavy = strategy.fusion(vectors, bm25, param(0.9d, 0.1d, true));
        assertEquals("1:0", vwHeavy.get(0).id());
        assertEquals(0.9d, byId(vwHeavy, "1:0").fusedScore(), 1e-9);

        List<FusedChunk> bwHeavy = strategy.fusion(vectors, bm25, param(0.1d, 0.9d, true));
        assertEquals("3:0", bwHeavy.get(0).id());
        assertEquals(0.9d, byId(bwHeavy, "3:0").fusedScore(), 1e-9);
    }

    @Test
    @DisplayName("normalize=false 时直接加权原始分（BM25 无界，量级主导）")
    void rawWeightingWhenNormalizeDisabled() {
        List<FusedChunk> out = strategy.fusion(
                List.of(new VectorChunk(1L, 0, 0.8d)),
                List.of(new Bm25Chunk(2L, 0, 4.0d)),
                param(0.5d, 0.5d, false));
        assertEquals("2:0", out.get(0).id());
        assertEquals(2.0d, out.get(0).fusedScore(), 1e-9);
        assertEquals(0.4d, byId(out, "1:0").fusedScore(), 1e-9);
    }

    @Test
    @DisplayName("单路只有一片时该路记满分 1.0；另一路缺席贡献 0")
    void singleChunkSideGetsFullScore() {
        List<FusedChunk> out = strategy.fusion(
                List.of(new VectorChunk(1L, 0, 0.7d), new VectorChunk(2L, 0, 0.1d)),
                List.of(new Bm25Chunk(2L, 0, 9.0d)),
                param(0.5d, 0.5d, true));

        FusedChunk both = byId(out, "2:0");
        assertEquals("both", both.source());
        assertEquals(0.5d, both.fusedScore(), 1e-9, "向量侧 min-max=0，BM25 侧单分片=1.0");
        assertEquals(0.5d, byId(out, "1:0").fusedScore(), 1e-9, "向量侧最大值得满分 1.0，×权重 0.5");
        assertEquals("1:0", out.get(0).id(), "同分按 id 升序");
        assertTrue(out.get(0).fusedScore() >= out.get(1).fusedScore());
    }
}
