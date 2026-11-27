package com.rag.gateway.slo;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * ============================================================================
 * SLO 指标 SloMetrics（P31）
 * ----------------------------------------------------------------------------
 * 指标名（Prometheus 暴露为下划线形式）：
 *   rag.slo.breach          → rag_slo_breach_total{dim_type,dim_id,reason}
 *   rag.slo.request.duration→ rag_slo_request_duration_seconds{tenant_id,kb_id,
 *                              engine_mode,model_id,priority,slow_flag,hotkey_flag,outcome}
 *   rag.slow.query          → rag_slow_query_total{tenant_id,kb_id,engine_mode}
 *   rag.hotkey.trigger      → rag_hotkey_trigger_total{key_type,tenant_id}
 *   rag.slo.pool.active / rag.slo.pool.queue → 线程池水位
 * ============================================================================
 */
@Component
public class SloMetrics {

    private final ObjectProvider<MeterRegistry> registryProvider;

    private final Map<String, AtomicLong> breachCounts = new ConcurrentHashMap<>();

    private final Map<String, AtomicLong> gaugeHolders = new ConcurrentHashMap<>();

    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    public SloMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this.registryProvider = registryProvider;
    }

    /**
     * SLO 违规计数。
     *
     * @param dimType 维度类型
     * @param dimId   维度值
     * @param reason  原因
     */
    public void breach(String dimType, String dimId, String reason) {
        String key = nz(dimType) + "|" + nz(dimId) + "|" + nz(reason);
        breachCounts.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
        MeterRegistry registry = registry();
        if (registry == null) {
            return;
        }
        Counter c = counters.computeIfAbsent("breach|" + key, k -> Counter.builder("rag.slo.breach")
                .tag("dim_type", nz(dimType)).tag("dim_id", nz(dimId)).tag("reason", nz(reason))
                .register(registry));
        c.increment();
    }

    /** 记录请求耗时与标签。 */
    public void request(String tenantId, String kbId, String engineMode, String modelId,
                        int priority, boolean slow, boolean hotkey, String outcome, long durationMs) {
        MeterRegistry registry = registry();
        if (registry == null) {
            return;
        }
        Timer.builder("rag.slo.request.duration")
                .tag("tenant_id", nz(tenantId)).tag("kb_id", nz(kbId))
                .tag("engine_mode", nz(engineMode)).tag("model_id", nz(modelId))
                .tag("priority", String.valueOf(priority))
                .tag("slow_flag", String.valueOf(slow)).tag("hotkey_flag", String.valueOf(hotkey))
                .tag("outcome", nz(outcome))
                .register(registry)
                .record(Duration.ofMillis(Math.max(0, durationMs)));
    }

    /** 慢查询采样计数。 */
    public void slowQuery(String tenantId, String kbId, String engineMode) {
        MeterRegistry registry = registry();
        if (registry == null) {
            return;
        }
        Counter c = counters.computeIfAbsent("slow|" + nz(tenantId) + "|" + nz(kbId) + "|" + nz(engineMode),
                k -> Counter.builder("rag.slow.query")
                        .tag("tenant_id", nz(tenantId)).tag("kb_id", nz(kbId))
                        .tag("engine_mode", nz(engineMode)).register(registry));
        c.increment();
    }

    /** 热点触发计数。 */
    public void hotkey(String keyType, String tenantId) {
        MeterRegistry registry = registry();
        if (registry == null) {
            return;
        }
        Counter c = counters.computeIfAbsent("hotkey|" + nz(keyType) + "|" + nz(tenantId),
                k -> Counter.builder("rag.hotkey.trigger")
                        .tag("key_type", nz(keyType)).tag("tenant_id", nz(tenantId))
                        .register(registry));
        c.increment();
    }

    /**
     * 注册保持引用的 Gauge（Micrometer 弱引用，必须由本类强持有 AtomicLong）。
     */
    public void poolGauge(String metric, String pool, Supplier<Number> supplier) {
        MeterRegistry registry = registry();
        if (registry == null) {
            return;
        }
        String key = metric + "|" + pool;
        AtomicLong holder = gaugeHolders.computeIfAbsent(key, k -> {
            AtomicLong value = new AtomicLong();
            Gauge.builder(metric, value, AtomicLong::doubleValue).tag("pool", pool).register(registry);
            return value;
        });
        holder.set(supplier.get().longValue());
    }

    /** 违规计数快照：dimType|dimId|reason → count。 */
    public Map<String, Long> breachSnapshot() {
        Map<String, Long> out = new LinkedHashMap<>();
        breachCounts.forEach((k, v) -> out.put(k, v.get()));
        return out;
    }

    private MeterRegistry registry() {
        return registryProvider.getIfAvailable();
    }

    private static String nz(String value) {
        return value == null || value.isBlank() ? "none" : value;
    }
}
