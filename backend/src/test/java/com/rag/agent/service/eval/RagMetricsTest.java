package com.rag.agent.service.eval;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * RagMetrics 纯函数聚合单元测试：recall@k / precision@k / MRR / 幻觉率。
 */
class RagMetricsTest {

    @Test
    void compute_averagesKbMetricsAndHallucinationRate() {
        // 用例1：KB 命中 rank1（recall=1, precision=0.5, RR=1），无幻觉
        // 用例2：KB 未命中（recall=0, precision=0, RR=0），零命中强行作答=幻觉
        // 用例3：天气类（不参与 KB 指标），无幻觉
        List<RagMetrics.CaseStat> stats = List.of(
                new RagMetrics.CaseStat(true, 1.0, 0.5, 1.0, false),
                new RagMetrics.CaseStat(true, 0.0, 0.0, 0.0, true),
                new RagMetrics.CaseStat(false, 0.0, 0.0, 0.0, false));

        RagMetrics m = RagMetrics.compute(stats);

        assertEquals(0.5, m.recallAtK(), 1e-6);       // (1+0)/2
        assertEquals(0.25, m.precisionAtK(), 1e-6); // (0.5+0)/2
        assertEquals(0.5, m.mrr(), 1e-6);            // (1+0)/2
        assertEquals(0.333, m.hallucinationRate(), 1e-3); // 1/3
    }

    @Test
    void compute_empty_returnsZero() {
        RagMetrics m = RagMetrics.compute(List.of());
        assertEquals(0.0, m.recallAtK(), 1e-9);
        assertEquals(0.0, m.mrr(), 1e-9);
        assertEquals(0.0, m.hallucinationRate(), 1e-9);
    }

    @Test
    void compute_onlyNonKb_crossMetricsZero() {
        List<RagMetrics.CaseStat> stats = List.of(
                new RagMetrics.CaseStat(false, 0, 0, 0, false));
        RagMetrics m = RagMetrics.compute(stats);
        assertEquals(0.0, m.recallAtK(), 1e-9);
        assertEquals(0.0, m.hallucinationRate(), 1e-9);
    }
}
