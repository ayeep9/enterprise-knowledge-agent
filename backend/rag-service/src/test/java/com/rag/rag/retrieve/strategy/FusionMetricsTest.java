package com.rag.rag.retrieve.strategy;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FusionMetrics 单测（门禁④：策略使用计数/耗时/原始分分布可读）。
 */
class FusionMetricsTest {

    private static ObjectProvider<MeterRegistry> provider(MeterRegistry registry) {
        return new ObjectProvider<>() {
            @Override
            public MeterRegistry getObject() {
                return registry;
            }

            @Override
            public MeterRegistry getObject(Object... args) {
                return registry;
            }

            @Override
            public MeterRegistry getIfAvailable() {
                return registry;
            }

            @Override
            public MeterRegistry getIfUnique() {
                return registry;
            }
        };
    }

    private static FusedChunk chunk(long docId, double v, double b) {
        return new FusedChunk(docId, 0, v + b, v, b, "both");
    }

    @Test
    void snapshotReflectsUsedDegradedCostAndScore() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FusionMetrics metrics = new FusionMetrics(provider(registry), true);
        metrics.onFusion("rrf", false, 2_000_000L, List.of(chunk(1, 0.5, 1.5), chunk(2, 0.25, 0.5)));
        metrics.onFusion("rrf", false, 4_000_000L, List.of(chunk(3, 0.1, 0.2)));
        metrics.onFusion("rrf", true, 1_000_000L, List.of());

        Map<String, Object> snap = metrics.snapshot();
        assertThat(snap.get("available")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        Map<String, Long> used = (Map<String, Long>) snap.get("strategyUsed");
        @SuppressWarnings("unchecked")
        Map<String, Long> degraded = (Map<String, Long>) snap.get("strategyDegraded");
        assertThat(used).containsEntry("rrf", 2L);
        assertThat(degraded).containsEntry("rrf", 1L);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cost = (List<Map<String, Object>>) snap.get("cost");
        assertThat(cost).hasSize(1);
        assertThat(cost.get(0).get("strategy")).isEqualTo("rrf");
        assertThat(((Number) cost.get(0).get("count")).longValue()).isEqualTo(3L);
        assertThat(((Number) cost.get(0).get("maxMs")).doubleValue()).isGreaterThan(0.0);

        @SuppressWarnings("unchecked")
        Map<String, Object> score = (Map<String, Object>) snap.get("scoreVector");
        assertThat(((Number) score.get("count")).longValue()).isEqualTo(3L);
        assertThat(((Number) score.get("max")).doubleValue()).isEqualTo(0.5);
    }

    @Test
    void disabledRecordsNothing() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FusionMetrics metrics = new FusionMetrics(provider(registry), false);
        metrics.onFusion("raw", false, 1_000_000L, List.of(chunk(1, 0.2, 0.3)));
        @SuppressWarnings("unchecked")
        Map<String, Long> used = (Map<String, Long>) metrics.snapshot().get("strategyUsed");
        assertThat(used).isEmpty();
        assertThat(registry.find(FusionMetrics.METRIC_USED).counters()).isEmpty();
    }

    @Test
    void snapshotWithoutRegistryIsUnavailable() {
        FusionMetrics metrics = new FusionMetrics(null, true);
        assertThat(metrics.snapshot()).containsEntry("available", false);
        assertThat(metrics.enabled()).isTrue();
    }
}
