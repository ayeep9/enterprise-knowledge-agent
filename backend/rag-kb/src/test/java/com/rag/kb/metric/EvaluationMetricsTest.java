package com.rag.kb.metric;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评估指标单测（P23 交付物 6：采样/打分/坏样本/队列延迟）。
 */
class EvaluationMetricsTest {

    private static EvaluationMetrics metrics(SimpleMeterRegistry registry, boolean enabled) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("meterRegistry", registry);
        return new EvaluationMetrics(factory.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                enabled);
    }

    @Test
    void sampledCounterCarriesKbExpVersionTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EvaluationMetrics metrics = metrics(registry, true);
        metrics.onSampled("kb-a", "exp1", "variant-A");

        assertEquals(1.0, registry.get(EvaluationMetrics.METRIC_SAMPLED)
                .tags("kbId", "kb-a", "expId", "exp1", "version", "variant-A")
                .counter().count(), 1e-9);
    }

    @Test
    void scoreAndBadSampleCountersRecorded() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EvaluationMetrics metrics = metrics(registry, true);
        metrics.onScore("recall", 5);
        metrics.onScore("recall", 3);
        metrics.onBadSample(null);
        metrics.onBadSample("HALLUCINATION");

        assertEquals(1.0, registry.get(EvaluationMetrics.METRIC_SCORE)
                .tags("dimension", "recall", "score", "5").counter().count(), 1e-9);
        assertEquals(1.0, registry.get(EvaluationMetrics.METRIC_BAD_SAMPLE)
                .tags("badType", "UNKNOWN").counter().count(), 1e-9);
        assertEquals(1.0, registry.get(EvaluationMetrics.METRIC_BAD_SAMPLE)
                .tags("badType", "HALLUCINATION").counter().count(), 1e-9);
    }

    @Test
    void queueMetricsRecorded() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EvaluationMetrics metrics = metrics(registry, true);
        metrics.onQueueDelay(17L);
        metrics.onQueueDropped();
        metrics.onWriteFailed();
        metrics.onDedup();

        assertEquals(1L, registry.get(EvaluationMetrics.METRIC_QUEUE_DELAY).timer().count());
        assertEquals(1.0, registry.get(EvaluationMetrics.METRIC_QUEUE_DROP).counter().count(), 1e-9);
        assertEquals(1.0, registry.get(EvaluationMetrics.METRIC_WRITE_FAILED).counter().count(), 1e-9);
        assertEquals(1.0, registry.get(EvaluationMetrics.METRIC_DEDUP).counter().count(), 1e-9);
    }

    @Test
    void disabledMetricsAreNoOp() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EvaluationMetrics metrics = metrics(registry, false);
        metrics.onSampled("kb-a", "baseline", "baseline");
        metrics.onQueueDelay(9L);

        assertFalse(metrics.enabled());
        assertTrue(registry.getMeters().isEmpty());
        assertTrue(metrics.snapshot().isEmpty());
    }

    @Test
    void snapshotStartsWithEvaluationPrefix() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EvaluationMetrics metrics = metrics(registry, true);
        metrics.onSampled("kb-a", "baseline", "baseline");
        Map<String, Double> snapshot = metrics.snapshot();
        assertTrue(snapshot.containsKey(EvaluationMetrics.METRIC_SAMPLED));
    }

    @Test
    void missingRegistryDoesNotThrow() {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        EvaluationMetrics metrics = new EvaluationMetrics(
                factory.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class), true);
        metrics.onSampled("kb-a", "baseline", "baseline");
        assertTrue(metrics.snapshot().isEmpty());
    }
}
