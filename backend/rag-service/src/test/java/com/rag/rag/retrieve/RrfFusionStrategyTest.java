package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P8 门禁⑤：RRF 融合专项单测。
 * 覆盖：双路命中同片段（source=both）、RRF 分数等于 1/(k+rank) 之和、按融合分降序、
 * 单路命中（source=vector / bm25）与空入参不抛异常。
 */
class RrfFusionStrategyTest {

    private final RrfFusionStrategy strategy = new RrfFusionStrategy();

    /**
     * 构造片段池与两路排名。
     *
     * @return {@code [pool, vectorIds, bm25Ids]}
     */
    private Object[] fixture() {
        Map<String, HybridChunk> pool = new LinkedHashMap<>();
        pool.put("1:0", new HybridChunk(1L, 0, "a", "向量第一", 0.9, 0.0, 0.0, "vector"));
        pool.put("2:0", new HybridChunk(2L, 0, "b", "双路命中", 0.8, 4.0, 0.0, "both"));
        pool.put("3:0", new HybridChunk(3L, 0, "c", "仅BM25", 0.0, 3.0, 0.0, "bm25"));
        List<String> vectorIds = List.of("1:0", "2:0");
        List<String> bm25Ids = List.of("2:0", "3:0");
        return new Object[]{pool, vectorIds, bm25Ids};
    }

    @Test
    void fuse_scoresEqualReciprocalRankSum() {
        Object[] f = fixture();
        @SuppressWarnings("unchecked")
        Map<String, HybridChunk> pool = (Map<String, HybridChunk>) f[0];
        @SuppressWarnings("unchecked")
        List<String> vectorIds = (List<String>) f[1];
        @SuppressWarnings("unchecked")
        List<String> bm25Ids = (List<String>) f[2];

        RetrievalParams params = RetrievalParams.from(null, new RetrievalProperties());
        List<HybridChunk> out = strategy.fuse(pool, vectorIds, bm25Ids, params);
        assertEquals(3, out.size(), "融合结果应覆盖两路并集");

        // 双路命中片段：1/(60+2) + 1/(60+1) —— 排名从 1 起算，与 RrfFusion 保持一致
        HybridChunk both = out.stream().filter(c -> c.docId() == 2L).findFirst().orElseThrow();
        double expectBoth = 1.0 / (60 + 2) + 1.0 / (60 + 1);
        assertEquals(expectBoth, both.rrfScore(), 1e-9, "双路命中应为两路倒数排名之和");
        assertEquals("both", both.source());

        // 融合分降序：both(两路命中) 必须排第一
        assertEquals(2L, out.get(0).docId(), "双路命中片段应排首位");
        for (int i = 1; i < out.size(); i++) {
            assertTrue(out.get(i - 1).rrfScore() >= out.get(i).rrfScore(), "融合分必须单调不增");
        }
    }

    @Test
    void fuse_rrfKFromParams() {
        Object[] f = fixture();
        @SuppressWarnings("unchecked")
        Map<String, HybridChunk> pool = (Map<String, HybridChunk>) f[0];
        RetrievalParams params = RetrievalParams.from(null, kProps(10));

        List<HybridChunk> out = strategy.fuse(pool, List.of("1:0"), List.of("1:0"), params);
        assertEquals(1, out.size());
        assertEquals(2.0 / (10 + 1), out.get(0).rrfScore(), 1e-9, "rrf-k 应由参数快照决定");
    }

    @Test
    void fuse_emptyAndSingleChannelAreSafe() {
        assertTrue(strategy.fuse(Map.of(), List.of(), List.of(), RetrievalParams.from(null, new RetrievalProperties())).isEmpty());

        Map<String, HybridChunk> pool = new LinkedHashMap<>();
        pool.put("5:0", new HybridChunk(5L, 0, "t", "仅向量", 0.7, 0, 0, "vector"));
        List<HybridChunk> onlyVector = strategy.fuse(pool, List.of("5:0"), List.of(), RetrievalParams.from(null, new RetrievalProperties()));
        assertEquals(1, onlyVector.size());
        assertEquals(1.0 / 61, onlyVector.get(0).rrfScore(), 1e-9);
        assertEquals("vector", onlyVector.get(0).source(), "仅向量路命中应保持 source=vector");
    }

    @Test
    void name_isRrf() {
        assertEquals("rrf", strategy.name());
    }

    /**
     * 构造指定 rrf-k 的配置。
     *
     * @param k RRF 常数
     * @return 配置对象
     */
    private RetrievalProperties kProps(int k) {
        RetrievalProperties p = new RetrievalProperties();
        p.setRrfK(k);
        return p;
    }
}
