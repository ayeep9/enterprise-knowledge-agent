package com.rag.gateway.ops;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StartupPreCheckServiceTest {

    private final DependencyProber prober = mock(DependencyProber.class);
    private final DeployProperties props = new DeployProperties();

    @Test
    void allUpMakesReady() {
        when(prober.probeAll()).thenReturn(List.of(
                ProbeResult.up("mysql", 1, "ok"), ProbeResult.up("redis", 1, "ok"),
                ProbeResult.up("milvus", 1, "ok"), ProbeResult.up("minio", 1, "ok"),
                ProbeResult.up("rabbitmq", 1, "ok"), ProbeResult.up("nacos", 1, "ok"),
                ProbeResult.up("flyway", 1, "version=18"), ProbeResult.up("config", 1, "ok")));
        StartupPreCheckService service = new StartupPreCheckService(props, prober);

        service.onReady();

        assertThat(service.isCompleted()).isTrue();
        assertThat(service.isReady()).isTrue();
        assertThat(service.status()).containsEntry("ok", true);
        assertThat(service.lastResults()).hasSize(8);
    }

    @Test
    void dependencyDownKeepsNotReadyButDoesNotFailFastByDefault() {
        when(prober.probeAll()).thenReturn(List.of(
                ProbeResult.up("mysql", 1, "ok"), ProbeResult.down("milvus", 2, "connection refused"),
                ProbeResult.up("flyway", 1, "version=18")));
        StartupPreCheckService service = new StartupPreCheckService(props, prober);

        service.onReady();

        assertThat(service.isCompleted()).isTrue();
        assertThat(service.isReady()).isFalse();
        assertThat(service.status().get("results").toString()).contains("milvus");
    }

    @Test
    void flywayMismatchFailsStartupAlways() {
        when(prober.probeAll()).thenReturn(List.of(
                ProbeResult.down("flyway", 1, "版本不一致 expected=99 actual=18")));
        StartupPreCheckService service = new StartupPreCheckService(props, prober);

        assertThatThrownBy(service::onReady)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Flyway");
    }

    @Test
    void failFastFailsStartupOnAnyDown() {
        props.getStartupCheck().setFailFast(true);
        when(prober.probeAll()).thenReturn(List.of(ProbeResult.down("redis", 1, "timeout")));
        StartupPreCheckService service = new StartupPreCheckService(props, prober);

        assertThatThrownBy(service::onReady).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fail-fast");
    }

    @Test
    void disabledSkipsProbingAndIsReady() {
        props.getStartupCheck().setEnabled(false);
        StartupPreCheckService service = new StartupPreCheckService(props, prober);

        service.onReady();

        verify(prober, never()).probeAll();
        assertThat(service.isReady()).isTrue();
        assertThat(service.status()).containsEntry("enabled", false);
    }
}
