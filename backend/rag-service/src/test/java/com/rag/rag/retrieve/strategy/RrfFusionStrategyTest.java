package com.rag.rag.retrieve.strategy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RRF 融合策略单测（P21 门禁④：打分计算）。
 * <p>校验 Σ1/(k+rank) 的数值、双路累加、原始分透传与稳定排序。</p>
 */
class RrfFusionStrategyTest {

    private final RrfFusionStrategy strategy = new RrfFusionStrategy();

    private static FusionParam param(int k) {
        return new FusionParam("rrf", k, 0.5d, 0.5d, true, List.of());
    }

    @Test
    @DisplayName("双路命中累加 1/(k+rank)，原始分完整透传")
    void sumsReciprocalRankAcrossBothLists() {
        List<FusedChunk> out = strategy.fusion(
                List.of(new VectorChunk(1L, 0, 0.90d), new VectorChunk(2L, 0, 0.80d)),
                List.of(new Bm25Chunk(2L, 0, 5.0d), new Bm25Chunk(3L, 0, 4.0d)),
                param(60));

        assertEquals(3, out.size());
        assertEquals("2:0", out.get(0).id(), "两路都命中的分片得分最高");
        assertEquals(1.0d / 62 + 1.0d / 61, out.get(0).fusedScore(), 1e-9);
        assertEquals("both", out.get(0).source());
        assertEquals(0.80d, out.get(0).vectorScore(), 1e-9);
        assertEquals(5.0d, out.get(0).bm25Score(), 1e-9);
        assertEquals("1:0", out.get(1).id());
        assertEquals(1.0d / 61, out.get(1).fusedScore(), 1e-9);
        assertEquals("vector", out.get(1).source());
        assertEquals("3:0", out.get(2).id());
        assertEquals(1.0d / 62, out.get(2).fusedScore(), 1e-9);
        assertEquals("bm25", out.get(2).source());
    }

    @Test
    @DisplayName("k 越小头部权重越大；同分按分片 ID 升序稳定排序")
    void smallerKBoostsTopRankAndTieBreaksById() {
        double topK60 = strategy.fusion(List.of(new VectorChunk(1L, 0, 0.9d)), List.of(), param(60))
                .get(0).fusedScore();
        double topK1 = strategy.fusion(List.of(new VectorChunk(1L, 0, 0.9d)), List.of(), param(1))
                .get(0).fusedScore();
        assertTrue(topK1 > topK60, "k=1 时首位权重应大于 k=60");

        List<FusedChunk> tied = strategy.fusion(
                List.of(new VectorChunk(6L, 0, 0.9d)), List.of(new Bm25Chunk(5L, 0, 3.0d)), param(60));
        assertEquals(2, tied.size());
        assertEquals(tied.get(0).fusedScore(), tied.get(1).fusedScore(), 1e-12);
        assertEquals("5:0", tied.get(0).id(), "同分按 id 升序");
        assertEquals("6:0", tied.get(1).id());
    }
}
