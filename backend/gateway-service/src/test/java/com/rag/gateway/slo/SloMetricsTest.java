package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * SLO 指标单测（P31）：无 MeterRegistry 时不抛异常且保留内存计数；有注册表时产出约定的指标名与标签。
 */
@SuppressWarnings("unchecked")
class SloMetricsTest {

    private ObjectProvider<MeterRegistry> provider(MeterRegistry registry) {
        ObjectProvider<MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(registry);
        return provider;
    }

    @Test
    @DisplayName("无注册表时 breach 仍计数且不抛异常")
    void breachWithoutRegistry() {
        SloMetrics metrics = new SloMetrics(provider(null));
        metrics.breach("tenant", "tenant-a", "P95");
        metrics.breach("tenant", "tenant-a", "P95");
        metrics.request("tenant-a", null, null, null, 2, true, false, "success", 1200);
        metrics.slowQuery("tenant-a", null, null);
        metrics.hotkey("query", "tenant-a");
        metrics.poolGauge("rag.slo.pool.active", "normal", () -> 3);

        assertThat(metrics.breachSnapshot()).containsEntry("tenant|tenant-a|P95", 2L);
    }

    @Test
    @DisplayName("注册表存在时暴露 breach/request/slow/hotkey 与线程池 Gauge")
    void metricsRegistered() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SloMetrics metrics = new SloMetrics(provider(registry));

        metrics.breach("kb", "kb-1", "ERROR_RATE");
        metrics.request("tenant-a", "kb-1", "spring-ai-alibaba", "sa-main", 1, true, true, "success", 1500);
        metrics.slowQuery("tenant-a", "kb-1", "spring-ai-alibaba");
        metrics.hotkey("query", "tenant-a");
        metrics.poolGauge("rag.slo.pool.active", "normal", () -> 7);

        assertThat(registry.get("rag.slo.breach")
                .tag("dim_type", "kb").tag("dim_id", "kb-1").tag("reason", "ERROR_RATE")
                .counter().count()).isEqualTo(1d);
        assertThat(registry.get("rag.slo.request.duration")
                .tag("tenant_id", "tenant-a").tag("priority", "1")
                .tag("slow_flag", "true").tag("hotkey_flag", "true")
                .timer().count()).isEqualTo(1L);
        // 指标名与交付口径一致（Prometheus 侧带 _total 后缀）
        assertThat(registry.get("rag.slow.query").tag("engine_mode", "spring-ai-alibaba")
                .counter().count()).isEqualTo(1d);
        assertThat(registry.get("rag.hotkey.trigger").tag("key_type", "query")
                .counter().count()).isEqualTo(1d);
        assertThat(registry.get("rag.slo.pool.active").tag("pool", "normal").gauge().value()).isEqualTo(7d);
    }
}
