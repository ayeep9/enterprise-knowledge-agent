package com.rag.gateway.ops;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StartupProbeHealthIndicatorTest {

    private final StartupPreCheckService preCheck = mock(StartupPreCheckService.class);
    private final DeployProperties props = new DeployProperties();

    @Test
    void downWhilePreCheckRunning() {
        when(preCheck.isCompleted()).thenReturn(false);
        var health = new StartupProbeHealthIndicator(preCheck, props).health();
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("startupCheck", "running");
    }

    @Test
    void downWhenPreCheckFailed() {
        when(preCheck.isCompleted()).thenReturn(true);
        when(preCheck.isReady()).thenReturn(false);
        when(preCheck.status()).thenReturn(java.util.Map.of("ok", false));
        var health = new StartupProbeHealthIndicator(preCheck, props).health();
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("startupCheck", "failed");
    }

    @Test
    void upWhenPassed() {
        when(preCheck.isCompleted()).thenReturn(true);
        when(preCheck.isReady()).thenReturn(true);
        when(preCheck.status()).thenReturn(java.util.Map.of("checkedAt", "2026-11-27T00:00:00Z"));
        var health = new StartupProbeHealthIndicator(preCheck, props).health();
        assertThat(health.getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void upWhenDisabled() {
        props.getStartupCheck().setEnabled(false);
        var health = new StartupProbeHealthIndicator(preCheck, props).health();
        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("startupCheck", "disabled");
    }
}
