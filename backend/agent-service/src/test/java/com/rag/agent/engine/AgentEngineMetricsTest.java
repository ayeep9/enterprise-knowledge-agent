package com.rag.agent.engine;

import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P26 门禁⑦：双引擎独立埋点单测（无 MeterRegistry 时内存视图仍可用）。
 */
class AgentEngineMetricsTest {

    private AgentEngineMetrics metrics;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectProvider<MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        metrics = new AgentEngineMetrics(provider);
    }

    @Test
    void snapshot_aggregatesRunsFailuresAndAverageLatency() {
        metrics.recordRun("spring-ai-alibaba", 10, true);
        metrics.recordRun("spring-ai-alibaba", 20, true);
        metrics.recordRun("spring-ai-alibaba", 30, false);

        Map<String, Object> snap = metrics.snapshot();
        @SuppressWarnings("unchecked")
        Map<String, Object> item = (Map<String, Object>) snap.get("spring-ai-alibaba");
        assertEquals(3L, item.get("runs"));
        assertEquals(1L, item.get("failures"));
        assertEquals(20L, item.get("avgLatencyMs"));
    }

    @Test
    void snapshot_separatesEnginesAndNullEngine() {
        metrics.recordRun("self-built", 5, true);
        metrics.recordRun(null, 7, true);

        Map<String, Object> snap = metrics.snapshot();
        assertEquals(2, snap.size());
        @SuppressWarnings("unchecked")
        Map<String, Object> self = (Map<String, Object>) snap.get("self-built");
        assertEquals(1L, self.get("runs"));
        assertEquals(0L, self.get("failures"));
        @SuppressWarnings("unchecked")
        Map<String, Object> unknown = (Map<String, Object>) snap.get("unknown");
        assertEquals(1L, unknown.get("runs"));
    }

    @Test
    void negativeLatencyIsClampedToZero() {
        metrics.recordRun("spring-ai-alibaba", -5, true);
        @SuppressWarnings("unchecked")
        Map<String, Object> item = (Map<String, Object>) metrics.snapshot().get("spring-ai-alibaba");
        assertEquals(0L, item.get("avgLatencyMs"));
    }
}
