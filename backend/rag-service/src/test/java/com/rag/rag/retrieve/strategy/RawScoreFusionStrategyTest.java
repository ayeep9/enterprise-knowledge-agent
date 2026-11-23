package com.rag.rag.retrieve.strategy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 原始分策略单测（P21 门禁④：打分计算）。
 */
class RawScoreFusionStrategyTest {

    private final RawScoreFusionStrategy strategy = new RawScoreFusionStrategy();

    @Test
    @DisplayName("score = vw*vector + bw*bm25，不做归一化")
    void weightedRawSum() {
        List<FusedChunk> out = strategy.fusion(
                List.of(new VectorChunk(1L, 0, 0.8d)),
                List.of(new Bm25Chunk(1L, 0, 4.0d)),
                new FusionParam("raw", 60, 0.5d, 0.5d, true, List.of()));
        assertEquals(1, out.size());
        assertEquals(2.4d, out.get(0).fusedScore(), 1e-9);
        assertEquals(0.8d, out.get(0).vectorScore(), 1e-9);
        assertEquals(4.0d, out.get(0).bm25Score(), 1e-9);
        assertEquals("both", out.get(0).source());
    }

    @Test
    @DisplayName("按加权原始分降序排序，单路分片同样参与")
    void ordersByRawWeightedScore() {
        List<FusedChunk> out = strategy.fusion(
                List.of(new VectorChunk(1L, 0, 0.9d), new VectorChunk(2L, 0, 0.1d)),
                List.of(new Bm25Chunk(3L, 0, 10.0d)),
                new FusionParam("raw", 60, 0.5d, 0.5d, true, List.of()));
        assertEquals(3, out.size());
        assertEquals("3:0", out.get(0).id());
        assertEquals("1:0", out.get(1).id());
        assertEquals("2:0", out.get(2).id());
    }
}
