package com.rag.gateway.ops;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagHealthIndicatorTest {

    private final DependencyProber prober = mock(DependencyProber.class);
    private final DeployProperties props = new DeployProperties();
    private final StartupPreCheckService preCheck = mock(StartupPreCheckService.class);

    @Test
    void upWhenAllDependenciesUp() {
        when(prober.probeAll()).thenReturn(List.of(ProbeResult.up("mysql", 1, "ok"),
                ProbeResult.up("redis", 1, "ok"), ProbeResult.up("config", 1, "ok")));
        var health = new RagHealthIndicator(prober, props, preCheck).health();
        assertThat(health.getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void downListsFailedDependency() {
        when(prober.probeAll()).thenReturn(List.of(ProbeResult.up("mysql", 1, "ok"),
                ProbeResult.down("milvus", 2, "refused")));
        var health = new RagHealthIndicator(prober, props, preCheck).health();
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails().get("down").toString()).contains("milvus");
    }

    @Test
    void probeResultCachedWithinTtl() {
        props.getDependency().setCacheTtlMs(60_000);
        when(prober.probeAll()).thenReturn(List.of(ProbeResult.up("mysql", 1, "ok")));
        RagHealthIndicator indicator = new RagHealthIndicator(prober, props, preCheck);

        indicator.health();
        indicator.health();

        verify(prober, times(1)).probeAll();
    }

    @Test
    void hangsProbeReturnsDownWithinBudget() {
        props.getDependency().setProbeTimeoutMs(100);
        props.getDependency().setCacheTtlMs(0);
        when(prober.probeAll()).thenAnswer(invocation -> {
            Thread.sleep(2_000L);
            return List.of(ProbeResult.up("mysql", 1, "ok"));
        });
        RagHealthIndicator indicator = new RagHealthIndicator(prober, props, preCheck);

        long start = System.currentTimeMillis();
        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("reason", "dependency probe timeout");
        assertThat(System.currentTimeMillis() - start).isLessThan(1_500L);
    }
}
