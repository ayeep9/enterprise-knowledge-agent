package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P8 门禁⑤：加权融合专项单测。
 * 覆盖：min-max 归一后按 alpha/beta 加权、权重倾斜改变排序、常量分数（span≈0）不除零、
 * 单路命中保持原分归一为 1.0、空入参安全。
 */
class WeightedFusionStrategyTest {

    private final WeightedFusionStrategy strategy = new WeightedFusionStrategy();

    private Map<String, HybridChunk> pool() {
        Map<String, HybridChunk> pool = new LinkedHashMap<>();
        // 向量分高、BM25 分低
        pool.put("1:0", new HybridChunk(1L, 0, "a", "向量强", 0.90, 0.10, 0.0, "both"));
        // 向量分低、BM25 分高
        pool.put("2:0", new HybridChunk(2L, 0, "b", "关键词强", 0.20, 9.00, 0.0, "both"));
        return pool;
    }

    @Test
    void weighted_alphaFavoursVector() {
        RetrievalParams params = RetrievalParams.from(null, props(0.9, 0.1));
        List<HybridChunk> out = strategy.fuse(pool(), List.of("1:0", "2:0"), List.of("2:0", "1:0"), params);
        assertEquals(2, out.size());
        assertEquals(1L, out.get(0).docId(), "alpha 高时向量分高的片段应排前");
        assertEquals(0.9, out.get(0).rrfScore(), 1e-9, "alpha*1.0 + beta*0 = 0.9");
    }

    @Test
    void weighted_betaFavoursBm25() {
        RetrievalParams params = RetrievalParams.from(null, props(0.1, 0.9));
        List<HybridChunk> out = strategy.fuse(pool(), List.of("1:0", "2:0"), List.of("2:0", "1:0"), params);
        assertEquals(2L, out.get(0).docId(), "beta 高时 BM25 分高的片段应排前");
    }

    @Test
    void weighted_constantScoresDoNotDivideByZero() {
        Map<String, HybridChunk> same = new LinkedHashMap<>();
        same.put("9:0", new HybridChunk(9L, 0, "s", "同分A", 0.5, 2.0, 0.0, "both"));
        same.put("8:0", new HybridChunk(8L, 0, "s", "同分B", 0.5, 2.0, 0.0, "both"));
        RetrievalParams params = RetrievalParams.from(null, props(0.5, 0.5));
        List<HybridChunk> out = strategy.fuse(same, List.of("9:0", "8:0"), List.of("8:0", "9:0"), params);
        assertEquals(2, out.size(), "分差为 0 时不得抛异常/丢片段");
        assertTrue(out.stream().allMatch(c -> Double.isFinite(c.rrfScore()) && c.rrfScore() > 0), "分数应为有限正数");
    }

    @Test
    void weighted_singleChannelAndEmpty() {
        Map<String, HybridChunk> pool = new LinkedHashMap<>();
        pool.put("3:0", new HybridChunk(3L, 0, "c", "仅BM25", 0.0, 5.0, 0.0, "bm25"));
        List<HybridChunk> out = strategy.fuse(pool, List.of(), List.of("3:0"), RetrievalParams.from(null, props(0.5, 0.5)));
        assertEquals(1, out.size());
        assertEquals(0.5, out.get(0).rrfScore(), 1e-9, "单路命中归一为 1.0，加权后为 beta=0.5");

        assertTrue(strategy.fuse(Map.of(), List.of(), List.of(), RetrievalParams.from(null, props(0.5, 0.5))).isEmpty());
    }

    @Test
    void name_isWeighted() {
        assertEquals("weighted", strategy.name());
    }

    private RetrievalProperties props(double alpha, double beta) {
        RetrievalProperties p = new RetrievalProperties();
        p.getFusion().setStrategy("weighted");
        p.getFusion().setAlpha(alpha);
        p.getFusion().setBeta(beta);
        return p;
    }
}
