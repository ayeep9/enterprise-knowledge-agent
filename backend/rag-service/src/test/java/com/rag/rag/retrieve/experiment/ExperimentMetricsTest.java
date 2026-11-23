package com.rag.rag.retrieve.experiment;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ExperimentMetrics 单测（P22 门禁⑥）：指标按 expId + version 标签聚合，基线可读。
 */
class ExperimentMetricsTest {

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

    private static ExperimentGroup group() {
        ExperimentGroup g = new ExperimentGroup();
        g.setVersion("variant-A");
        g.setFusionStrategy("linear-weight");
        return g;
    }

    @Test
    void countsGroupHitMissByExpIdAndVersion() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExperimentMetrics metrics = new ExperimentMetrics(provider(registry), true);
        ExperimentRoute route = new ExperimentRoute("exp1", "variant-A", false, group(), "sig1234567890");

        metrics.onGroup(route);
        metrics.onGroup(route);
        metrics.onHit(route);
        metrics.onMiss(route);
        metrics.onCost(route, 120L);

        Map<String, Object> snap = metrics.snapshot();
        assertThat(snap.get("available")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        Map<String, Long> group = (Map<String, Long>) snap.get("group");
        assertThat(group).containsEntry("exp1/variant-A", 2L);
        @SuppressWarnings("unchecked")
        Map<String, Long> hit = (Map<String, Long>) snap.get("hit");
        assertThat(hit).containsEntry("exp1/variant-A", 1L);
        assertThat(snap.get("hitRate")).isEqualTo(0.5d);
        assertThat(registry.find("kb.retrieval.experiment.cost").timers()).hasSize(1);
    }

    @Test
    void baselineRouteUsesBaselineTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExperimentMetrics metrics = new ExperimentMetrics(provider(registry), true);
        metrics.onGroup(ExperimentRoute.baselineRoute());
        @SuppressWarnings("unchecked")
        Map<String, Long> group = (Map<String, Long>) metrics.snapshot().get("group");
        assertThat(group).containsEntry("baseline/baseline", 1L);
    }
}
